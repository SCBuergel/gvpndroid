//! A WireGuard server in userspace: one UDP socket, one [`Tunn`] per registered client. Peers live only as long as the
//! process, like on the exit OS; a client that lost its registration registers again.

use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, RwLock};
use std::time::{Duration, Instant};

use neptun::noise::handshake::parse_handshake_anon;
use neptun::noise::rate_limiter::RateLimiter;
use neptun::noise::{Packet, Tunn, TunnResult};
use neptun::x25519::{PublicKey, StaticSecret};
use tokio::net::UdpSocket;
use tokio::sync::mpsc;
use tokio::task::JoinHandle;

use crate::Config;
use crate::policy::Policy;
use crate::shaper::Shaper;
use crate::stack;

pub type Key = [u8; 32];

/// The exit's address in the tunnel; the client pings it to see that the exit serves it.
pub const GATEWAY: Ipv4Addr = Ipv4Addr::new(10, 128, 0, 1);
const FIRST_CLIENT: u8 = 2;
/// Inner MTU, as on the exit OS.
pub const MTU: usize = 1420;
const MAX_DATAGRAM: usize = 2048;
/// A client silent for so long is gone (exit OS: GVPN_CLIENT_HANDSHAKE_TIMEOUT_S).
const CLIENT_TIMEOUT: Duration = Duration::from_secs(300);
/// A registration nobody ever connected with is dropped after this (exit OS: two cleanup runs of 180 s).
const NEVER_CONNECTED_TIMEOUT: Duration = Duration::from_secs(360);
const TIMER_TICK: Duration = Duration::from_millis(250);
const HANDSHAKES_PER_S: u64 = 50;
/// Packets waiting per direction and client: about 0.3 s at 10 Mbit/s, then drop, so that TCP sees loss and not seconds of delay.
const QUEUE: usize = 256;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PeerState {
    Connected,
    Expired,
    NeverConnected,
}

pub struct Peer {
    pub key: Key,
    pub ip: Ipv4Addr,
    preshared: Key,
    index: u32,
    tunn: Mutex<Tunn>,
    /// Where its datagrams come from: the forwarder's socket for its current session.
    endpoint: Mutex<Option<SocketAddr>>,
    registered: Instant,
    /// The last datagram that was really the client's.
    seen: Mutex<Option<Instant>>,
    to_stack: mpsc::Sender<Vec<u8>>,
    pub from_client: AtomicU64,
    pub to_client: AtomicU64,
    pub flows: Arc<AtomicU64>,
    tasks: Mutex<Vec<JoinHandle<()>>>,
}

impl Peer {
    pub fn preshared_key(&self) -> Key {
        self.preshared
    }

    pub fn state(&self) -> PeerState {
        match *self.seen.lock().unwrap() {
            None => PeerState::NeverConnected,
            Some(at) if at.elapsed() > CLIENT_TIMEOUT => PeerState::Expired,
            Some(_) => PeerState::Connected,
        }
    }

    fn heard_from(&self, from: SocketAddr) {
        *self.endpoint.lock().unwrap() = Some(from);
        *self.seen.lock().unwrap() = Some(Instant::now());
    }

    fn gone(&self) -> bool {
        match self.state() {
            PeerState::Connected => false,
            PeerState::Expired => true,
            PeerState::NeverConnected => self.registered.elapsed() > NEVER_CONNECTED_TIMEOUT,
        }
    }
}

impl Drop for Peer {
    fn drop(&mut self) {
        self.tasks.lock().unwrap().iter().for_each(|t| t.abort());
    }
}

#[derive(Default)]
struct Peers {
    by_key: HashMap<Key, Arc<Peer>>,
    by_index: HashMap<u32, Arc<Peer>>,
    next_index: u32,
}

pub struct Server {
    secret: StaticSecret,
    public: PublicKey,
    limiter: Arc<RateLimiter>,
    socket: Arc<UdpSocket>,
    peers: RwLock<Peers>,
    slots: u8,
    rate_kbit: u32,
    pub policy: Arc<Policy>,
    /// Of all clients since the start.
    pub from_clients: AtomicU64,
    pub to_clients: Arc<AtomicU64>,
}

impl Server {
    pub async fn bind(cfg: &Config) -> std::io::Result<Arc<Self>> {
        let socket = UdpSocket::bind(cfg.wg).await?;
        // a client's whole window can arrive at once
        let _ = socket2::SockRef::from(&socket).set_recv_buffer_size(1 << 20);
        let _ = socket2::SockRef::from(&socket).set_send_buffer_size(1 << 20);
        let secret = StaticSecret::from(rand::random::<Key>());
        let public = PublicKey::from(&secret);
        Ok(Arc::new(Self {
            limiter: Arc::new(RateLimiter::new(&public, HANDSHAKES_PER_S)),
            secret,
            public,
            socket: Arc::new(socket),
            peers: RwLock::default(),
            slots: cfg.slots.min(250),
            rate_kbit: cfg.rate_kbit,
            policy: cfg.policy.clone(),
            from_clients: AtomicU64::new(0),
            to_clients: Arc::default(),
        }))
    }

    pub fn local_addr(&self) -> std::io::Result<SocketAddr> {
        self.socket.local_addr()
    }

    pub fn public_key(&self) -> Key {
        self.public.to_bytes()
    }

    pub fn peer(&self, key: &Key) -> Option<Arc<Peer>> {
        self.peers.read().unwrap().by_key.get(key).cloned()
    }

    pub fn all(&self) -> Vec<Arc<Peer>> {
        self.peers.read().unwrap().by_key.values().cloned().collect()
    }

    /// (total, available, connected)
    pub fn slots(&self) -> (usize, usize, usize) {
        let all = self.all();
        let connected = all.iter().filter(|p| p.state() == PeerState::Connected).count();
        let total = usize::from(self.slots);
        (total, total.saturating_sub(all.len()), connected)
    }

    /// The client's registration, new or the one it already has; None when every slot is taken.
    pub fn register(&self, key: Key) -> Option<(Arc<Peer>, bool)> {
        let mut peers = self.peers.write().unwrap();
        if let Some(peer) = peers.by_key.get(&key) {
            return Some((peer.clone(), false));
        }
        let ip = (FIRST_CLIENT..FIRST_CLIENT + self.slots)
            .map(|last| Ipv4Addr::new(10, 128, 0, last))
            .find(|ip| peers.by_key.values().all(|p| p.ip != *ip))?;
        // 24 bits: the index is the upper part of WireGuard's receiver index
        peers.next_index = (peers.next_index + 1) & 0xff_ffff;
        let index = peers.next_index;
        let preshared: Key = rand::random();
        let tunn = Tunn::new(
            self.secret.clone(),
            PublicKey::from(key),
            Some(preshared),
            None,
            index,
            Some(self.limiter.clone()),
        )
        .ok()?;
        let (to_stack, from_wg) = mpsc::channel(QUEUE);
        let (to_client, outgoing) = mpsc::channel(QUEUE);
        let (datagrams, outgoing_datagrams) = mpsc::channel(QUEUE);
        let flows = Arc::new(AtomicU64::new(0));
        let peer = Arc::new(Peer {
            key,
            ip,
            preshared,
            index,
            tunn: Mutex::new(tunn),
            endpoint: Mutex::new(None),
            registered: Instant::now(),
            seen: Mutex::new(None),
            to_stack,
            from_client: AtomicU64::new(0),
            to_client: AtomicU64::new(0),
            flows: flows.clone(),
            tasks: Mutex::default(),
        });
        let stack = tokio::spawn(stack::run(ip, self.policy.clone(), self.rate_kbit, from_wg, stack::Out { tcp: to_client, datagrams }, flows));
        let egress = tokio::spawn(egress(Arc::downgrade(&peer), self.socket.clone(), self.to_clients.clone(), Shaper::new(self.rate_kbit), outgoing, outgoing_datagrams));
        peer.tasks.lock().unwrap().extend([stack, egress]);
        peers.by_key.insert(key, peer.clone());
        peers.by_index.insert(index, peer.clone());
        tracing::info!(clients = peers.by_key.len(), "client registered");
        Some((peer, true))
    }

    pub fn remove(&self, key: &Key) -> bool {
        let mut peers = self.peers.write().unwrap();
        let Some(peer) = peers.by_key.remove(key) else { return false };
        peers.by_index.remove(&peer.index);
        peer.tasks.lock().unwrap().iter().for_each(|t| t.abort());
        tracing::info!(clients = peers.by_key.len(), "client removed");
        true
    }

    pub fn remove_all(&self) {
        for peer in self.all() {
            self.remove(&peer.key);
        }
    }

    pub fn run(self: Arc<Self>) -> Vec<JoinHandle<()>> {
        vec![tokio::spawn(receive(self.clone())), tokio::spawn(timers(self))]
    }

    fn find(&self, datagram: &[u8]) -> Option<Arc<Peer>> {
        let word = |at: usize| datagram.get(at..at + 4).map(|b| u32::from_le_bytes(b.try_into().unwrap()));
        match Tunn::parse_incoming_packet(datagram).ok()? {
            Packet::HandshakeInit(init) => {
                let half = parse_handshake_anon(&self.secret, &self.public, &init).ok()?;
                self.peer(&half.peer_static_public)
            }
            // the receiver index follows the sender's in a response, and the type in the other two
            packet => {
                let receiver = word(if matches!(packet, Packet::HandshakeResponse(_)) { 8 } else { 4 })?;
                self.peers.read().unwrap().by_index.get(&(receiver >> 8)).cloned()
            }
        }
    }
}

async fn receive(server: Arc<Server>) {
    let mut datagram = [0u8; MAX_DATAGRAM];
    let mut out = [0u8; MAX_DATAGRAM];
    loop {
        let (n, from) = match server.socket.recv_from(&mut datagram).await {
            Ok(x) => x,
            // Linux reports an ICMP error of an earlier send here (a session that just ended)
            Err(error) => {
                tracing::debug!(%error, "WireGuard socket");
                continue;
            }
        };
        let Some(peer) = server.find(&datagram[..n]) else {
            tracing::debug!(bytes = n, "datagram of no registered client");
            continue;
        };
        let mut input = &datagram[..n];
        loop {
            // the lock is not held over the send
            let reply = {
                let mut tunn = peer.tunn.lock().unwrap();
                match tunn.decapsulate(Some(from.ip()), input, &mut out) {
                    TunnResult::WriteToNetwork(p) => {
                        peer.heard_from(from);
                        Some(p.len())
                    }
                    TunnResult::WriteToTunnel(p, src) => {
                        peer.heard_from(from);
                        // cryptokey routing: a client may only send from its own address
                        if src == IpAddr::V4(peer.ip) {
                            peer.from_client.fetch_add(p.len() as u64, Ordering::Relaxed);
                            server.from_clients.fetch_add(p.len() as u64, Ordering::Relaxed);
                            let _ = peer.to_stack.try_send(p.to_vec());
                        }
                        None
                    }
                    TunnResult::Done => {
                        if !input.is_empty() {
                            peer.heard_from(from);
                        }
                        None
                    }
                    TunnResult::Err(error) => {
                        tracing::debug!(?error, "datagram refused");
                        None
                    }
                }
            };
            let Some(len) = reply else { break };
            let _ = server.socket.send_to(&out[..len], from).await;
            // neptun: call again with nothing until it has nothing more to send
            input = &[];
        }
    }
}

async fn timers(server: Arc<Server>) {
    let mut out = [0u8; MAX_DATAGRAM];
    let mut tick = tokio::time::interval(TIMER_TICK);
    tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    let mut ticks = 0u32;
    loop {
        tick.tick().await;
        ticks = ticks.wrapping_add(1);
        if ticks.is_multiple_of(4) {
            server.limiter.reset_count();
        }
        for peer in server.all() {
            let due = match peer.tunn.lock().unwrap().update_timers(&mut out) {
                TunnResult::WriteToNetwork(p) => Some(p.len()),
                _ => None,
            };
            let endpoint = *peer.endpoint.lock().unwrap();
            if let (Some(len), Some(to)) = (due, endpoint) {
                let _ = server.socket.send_to(&out[..len], to).await;
            }
            if ticks.is_multiple_of(40) && peer.gone() {
                server.remove(&peer.key);
            }
        }
    }
}

/// Encrypts and sends what the client's stack has for it, at the client's rate. TCP keeps its queue full by design, so
/// datagrams (DNS, calls, pings) have their own and the two take turns; in one queue a download would starve them.
async fn egress(
    peer: std::sync::Weak<Peer>,
    socket: Arc<UdpSocket>,
    total: Arc<AtomicU64>,
    mut shaper: Shaper,
    mut tcp: mpsc::Receiver<Vec<u8>>,
    mut datagrams: mpsc::Receiver<Vec<u8>>,
) {
    let mut out = [0u8; MAX_DATAGRAM];
    let mut tcp_first = false;
    loop {
        let next = if tcp_first {
            tokio::select! { biased; p = tcp.recv() => p, p = datagrams.recv() => p }
        } else {
            tokio::select! { biased; p = datagrams.recv() => p, p = tcp.recv() => p }
        };
        let Some(packet) = next else { return };
        tcp_first = !tcp_first;
        shaper.take(packet.len());
        let sealed = {
            let Some(peer) = peer.upgrade() else { return };
            let endpoint = *peer.endpoint.lock().unwrap();
            let sealed = match peer.tunn.lock().unwrap().encapsulate(&packet, &mut out) {
                TunnResult::WriteToNetwork(p) => Some(p.len()),
                _ => None,
            };
            peer.to_client.fetch_add(packet.len() as u64, Ordering::Relaxed);
            total.fetch_add(packet.len() as u64, Ordering::Relaxed);
            sealed.zip(endpoint)
        };
        if let Some((len, to)) = sealed {
            let _ = socket.send_to(&out[..len], to).await;
        }
        shaper.ready().await;
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::packet::{ICMP, Ipv4, ipv4};

    /// A client over the real socket: registers, shakes hands, and pings the gateway; then the exit forgets it.
    #[tokio::test]
    async fn serves_a_registered_client_and_no_other() {
        let cfg = Config { slots: 1, policy: Policy::without_public_ip(), ..Config::default() };
        let server = Server::bind(&cfg).await.unwrap();
        let tasks = server.clone().run();
        let secret = StaticSecret::from([7; 32]);
        let key = PublicKey::from(&secret).to_bytes();
        let (peer, new) = server.register(key).unwrap();
        assert!(new && !server.register(key).unwrap().1, "registering again gives the same");
        assert!(server.register([9; 32]).is_none(), "one slot only");
        assert_eq!((peer.ip, peer.state()), (Ipv4Addr::new(10, 128, 0, 2), PeerState::NeverConnected));

        let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        socket.connect(server.local_addr().unwrap()).await.unwrap();
        let mut me = Tunn::new(secret, PublicKey::from(server.public_key()), Some(peer.preshared_key()), None, 1, None).unwrap();
        let (mut out, mut buf) = ([0u8; MAX_DATAGRAM], [0u8; MAX_DATAGRAM]);
        let ping = ipv4(peer.ip, GATEWAY, ICMP, &[8, 0, 0, 0, 0, 1, 0, 1], MTU).remove(0);
        let TunnResult::WriteToNetwork(p) = me.encapsulate(&ping, &mut out) else { panic!("no handshake") };
        socket.send(p).await.unwrap();
        let answer = async {
            loop {
                let n = socket.recv(&mut buf).await.unwrap();
                let mut input = &buf[..n];
                loop {
                    match me.decapsulate(None, input, &mut out) {
                        TunnResult::WriteToNetwork(p) => drop(socket.send(p).await),
                        TunnResult::WriteToTunnel(p, _) => return p.to_vec(),
                        _ => break,
                    }
                    input = &[];
                }
            }
        };
        let reply = tokio::time::timeout(Duration::from_secs(5), answer).await.expect("a ping reply");
        assert_eq!(Ipv4::parse(&reply).unwrap().src, GATEWAY);
        assert_eq!((peer.state(), server.slots()), (PeerState::Connected, (1, 0, 1)));

        socket.send(&[4, 0, 0, 0, 0, 0, 0, 0]).await.unwrap();   // garbage of nobody: ignored
        assert!(server.remove(&key) && !server.remove(&key) && server.slots() == (1, 1, 0));
        tasks.iter().for_each(|t| t.abort());
    }
}
