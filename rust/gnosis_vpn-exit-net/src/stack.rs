//! One client's network: ends its TCP, UDP and ping flows and carries them on through sockets of this device.
//!
//! TCP runs on smoltcp. A connection is opened to the destination first; only then does the client get its SYN answered,
//! so a refused or unreachable destination looks refused or unreachable to the client too. Backpressure goes all the way:
//! a full queue towards the client stops smoltcp, which stops reading the socket; a socket that takes nothing closes the
//! client's window.

use std::collections::{HashMap, HashSet, VecDeque};
use std::net::{Ipv4Addr, SocketAddr, SocketAddrV4};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use smoltcp::iface::{Interface, SocketHandle, SocketSet};
use smoltcp::phy::{self, DeviceCapabilities, Medium};
use smoltcp::socket::tcp;
use smoltcp::wire::{HardwareAddress, IpAddress, IpCidr, IpListenEndpoint};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpStream, UdpSocket};
use tokio::sync::{Notify, mpsc};
use tokio::task::AbortHandle;
use tokio::time::Instant;

use crate::packet::{self, Ipv4};
use crate::policy::Policy;
use crate::shaper::Shaper;
use crate::wg::{GATEWAY, MTU};

const MAX_TCP: usize = 512;
const MAX_UDP: usize = 512;
/// Destinations one UDP port of the client may talk to at a time; more start over.
const MAX_UDP_PEERS: usize = 256;
const MAX_PINGS: usize = 32;
/// Buffers towards and from the client, by how many connections it already has: the first get the window for 10 Mbit/s at
/// 400 ms, later ones less, so that all MAX_TCP together stay under about 40 MB.
fn tcp_buffers(open: usize) -> (usize, usize) {
    match open {
        0..8 => (512 * 1024, 128 * 1024),
        8..64 => (64 * 1024, 32 * 1024),
        _ => (16 * 1024, 16 * 1024),
    }
}
/// Chunks between a socket and the stack, per direction.
const CHUNKS: usize = 2;
const MAX_CHUNK: usize = 32 * 1024;
const DIAL_TIMEOUT: Duration = Duration::from_secs(20);
/// An idle connection is probed, and dropped when the client has been silent for TCP_TIMEOUT.
const TCP_KEEPALIVE: Duration = Duration::from_secs(60);
const TCP_TIMEOUT: Duration = Duration::from_secs(180);
/// A destination that takes nothing for so long is given up.
const WRITE_TIMEOUT: Duration = Duration::from_secs(120);
const UDP_IDLE: Duration = Duration::from_secs(120);
const PING_IDLE: Duration = Duration::from_secs(20);
const SWEEP: Duration = Duration::from_secs(10);

/// The client's two queues: smoltcp's packets and everything else.
pub struct Out {
    pub tcp: mpsc::Sender<Vec<u8>>,
    pub datagrams: mpsc::Sender<Vec<u8>>,
}

type TcpKey = (u16, SocketAddrV4);

struct Device {
    rx: VecDeque<Vec<u8>>,
    tx: mpsc::Sender<Vec<u8>>,
    /// smoltcp had a packet and the queue to the client was full.
    blocked: bool,
}

struct RxToken(Vec<u8>);
struct TxToken<'a>(mpsc::Permit<'a, Vec<u8>>);

impl phy::RxToken for RxToken {
    fn consume<R, F: FnOnce(&[u8]) -> R>(self, f: F) -> R {
        f(&self.0)
    }
}

impl phy::TxToken for TxToken<'_> {
    fn consume<R, F: FnOnce(&mut [u8]) -> R>(self, len: usize, f: F) -> R {
        let mut p = vec![0; len];
        let r = f(&mut p);
        self.0.send(p);
        r
    }
}

impl phy::Device for Device {
    type RxToken<'a> = RxToken;
    type TxToken<'a> = TxToken<'a>;

    fn receive(&mut self, now: smoltcp::time::Instant) -> Option<(RxToken, TxToken<'_>)> {
        if self.rx.is_empty() {
            return None;
        }
        let packet = self.rx.pop_front()?;
        match self.tx.try_reserve() {
            Ok(permit) => Some((RxToken(packet), TxToken(permit))),
            Err(_) => {
                let _ = now;
                self.rx.push_front(packet);
                self.blocked = true;
                None
            }
        }
    }

    fn transmit(&mut self, _: smoltcp::time::Instant) -> Option<TxToken<'_>> {
        match self.tx.try_reserve() {
            Ok(permit) => Some(TxToken(permit)),
            Err(_) => {
                self.blocked = true;
                None
            }
        }
    }

    fn capabilities(&self) -> DeviceCapabilities {
        let mut c = DeviceCapabilities::default();
        c.medium = Medium::Ip;
        c.max_transmission_unit = MTU;
        c
    }
}

struct TcpFlow {
    socket: SocketHandle,
    /// None once the client has finished sending.
    to_net: Option<mpsc::Sender<Vec<u8>>>,
    from_net: mpsc::Receiver<Vec<u8>>,
    /// Read from the socket, not yet taken by smoltcp.
    pending: (Vec<u8>, usize),
    net_done: bool,
    reader: AbortHandle,
}

struct UdpFlow {
    socket: Arc<UdpSocket>,
    /// Where the client has sent to: only those may answer.
    peers: Arc<Mutex<HashSet<SocketAddrV4>>>,
    used: Arc<Mutex<Instant>>,
    task: AbortHandle,
}

impl UdpFlow {
    /// Not tokio's try_send_to: that refuses the first datagram of a new socket, which isn't polled for readiness yet.
    fn send(&self, data: &[u8], to: SocketAddrV4) {
        let _ = socket2::SockRef::from(&*self.socket).send_to(data, &to.into());
    }
}

impl Drop for UdpFlow {
    fn drop(&mut self) {
        self.task.abort();
    }
}

impl Drop for TcpFlow {
    fn drop(&mut self) {
        // the writer ends by itself: it may still have the client's last data
        self.reader.abort();
    }
}

enum Dialed {
    Open(TcpKey, Vec<u8>, TcpStream),
    Refused(TcpKey, Vec<u8>),
    Lost(TcpKey),
}

struct Stack {
    client: Ipv4Addr,
    policy: Arc<Policy>,
    datagrams: mpsc::Sender<Vec<u8>>,
    wake: Arc<Notify>,
    dialed_tx: mpsc::Sender<Dialed>,
    started: std::time::Instant,
    device: Device,
    iface: Interface,
    sockets: SocketSet<'static>,
    dialing: HashMap<TcpKey, AbortHandle>,
    tcp: HashMap<TcpKey, TcpFlow>,
    udp: HashMap<u16, UdpFlow>,
    pings: HashMap<(u16, Ipv4Addr), UdpFlow>,
}

impl Drop for Stack {
    fn drop(&mut self) {
        self.dialing.values().for_each(|t| t.abort());
    }
}

pub async fn run(client: Ipv4Addr, policy: Arc<Policy>, rate_kbit: u32, mut input: mpsc::Receiver<Vec<u8>>, out: Out, flows: Arc<AtomicU64>) {
    let (dialed_tx, mut dialed) = mpsc::channel(64);
    let mut stack = Stack::new(client, policy, &out, dialed_tx);
    let wake = stack.wake.clone();
    let mut shaper = Shaper::new(rate_kbit);
    let mut sweep = tokio::time::interval(SWEEP);
    loop {
        let timer = stack.pump();
        flows.store((stack.tcp.len() + stack.udp.len()) as u64, Ordering::Relaxed);
        let blocked = std::mem::take(&mut stack.device.blocked);
        tokio::select! {
            p = async { shaper.ready().await; input.recv().await } => {
                let Some(p) = p else { return };
                shaper.take(p.len());
                stack.from_client(p);
            }
            // One listening socket at a time: with a SYN still waiting in a blocked stack, a second connection to the
            // same place could be given the first one's socket.
            Some(d) = dialed.recv(), if stack.device.rx.is_empty() => stack.dialed(d),
            () = wake.notified() => {}
            // room again in the queue to the client
            Ok(permit) = out.tcp.reserve(), if blocked => drop(permit),
            // a blocked stack is not due, it waits for room
            () = tokio::time::sleep(timer.unwrap_or(SWEEP)), if !blocked => {}
            _ = sweep.tick() => stack.sweep(),
        }
    }
}

impl Stack {
    fn new(client: Ipv4Addr, policy: Arc<Policy>, out: &Out, dialed_tx: mpsc::Sender<Dialed>) -> Self {
        let mut device = Device { rx: VecDeque::new(), tx: out.tcp.clone(), blocked: false };
        let mut cfg = smoltcp::iface::Config::new(HardwareAddress::Ip);
        cfg.random_seed = rand::random();
        let mut iface = Interface::new(cfg, &mut device, smoltcp::time::Instant::ZERO);
        // Answers for every destination: the default route leads to the interface's own address.
        iface.set_any_ip(true);
        iface.update_ip_addrs(|a| a.push(IpCidr::new(IpAddress::Ipv4(GATEWAY), 0)).unwrap());
        iface.routes_mut().add_default_ipv4_route(GATEWAY).unwrap();
        Self {
            client,
            policy,
            datagrams: out.datagrams.clone(),
            wake: Arc::new(Notify::new()),
            dialed_tx,
            started: std::time::Instant::now(),
            device,
            iface,
            sockets: SocketSet::new(Vec::new()),
            dialing: HashMap::new(),
            tcp: HashMap::new(),
            udp: HashMap::new(),
            pings: HashMap::new(),
        }
    }

    fn from_client(&mut self, packet: Vec<u8>) {
        let Some(ip) = Ipv4::parse(&packet) else { return };
        if ip.src != self.client {
            return;
        }
        match ip.protocol {
            packet::TCP => self.tcp_packet(packet),
            packet::UDP => self.udp_packet(&ip),
            packet::ICMP => self.ping(&ip),
            _ => {}
        }
    }

    fn send(&self, packets: Vec<Vec<u8>>) {
        for p in packets {
            let _ = self.datagrams.try_send(p);
        }
    }

    // ---- TCP

    fn tcp_packet(&mut self, packet: Vec<u8>) {
        let ip = Ipv4::parse(&packet).expect("checked");
        let (Some((src, dst_port)), Some(flags)) = (ip.ports(), ip.payload.get(13).copied()) else { return };
        let dst = SocketAddrV4::new(ip.dst, dst_port);
        let key = (src, dst);
        let syn = flags & 0x12 == 0x02; // SYN without ACK
        if syn && !ip.tcp_checksum_ok() {
            return;
        }
        if self.tcp.contains_key(&key) {
            self.device.rx.push_back(packet);
        } else if !syn {
            // Nothing known about it (this exit restarted): end it, unless it is itself the end.
            if flags & 0x04 == 0
                && let Some(rst) = packet::refuse(&ip)
            {
                self.send(vec![rst]);
            }
        } else if self.dialing.contains_key(&key) {
            // a repeated SYN; the answer comes when the destination has answered
        } else if !self.policy.may_open(ip.dst, dst_port) || self.tcp.len() + self.dialing.len() >= MAX_TCP {
            self.send(packet::refuse(&ip).into_iter().collect());
        } else {
            let done = self.dialed_tx.clone();
            let task = tokio::spawn(async move {
                let result = match tokio::time::timeout(DIAL_TIMEOUT, TcpStream::connect(SocketAddr::V4(dst))).await {
                    Ok(Ok(stream)) => Dialed::Open(key, packet, stream),
                    Ok(Err(e)) if e.kind() == std::io::ErrorKind::ConnectionRefused => Dialed::Refused(key, packet),
                    _ => Dialed::Lost(key),
                };
                let _ = done.send(result).await;
            });
            self.dialing.insert(key, task.abort_handle());
        }
    }

    fn dialed(&mut self, result: Dialed) {
        let (key, syn, stream) = match result {
            Dialed::Open(key, syn, stream) => (key, syn, stream),
            Dialed::Refused(key, syn) => {
                self.dialing.remove(&key);
                return self.send(Ipv4::parse(&syn).and_then(|ip| packet::refuse(&ip)).into_iter().collect());
            }
            Dialed::Lost(key) => {
                self.dialing.remove(&key);
                return;
            }
        };
        self.dialing.remove(&key);
        let (to_client, from_client) = tcp_buffers(self.tcp.len());
        let chunk = (to_client / 4).min(MAX_CHUNK);
        let mut socket = tcp::Socket::new(tcp::SocketBuffer::new(vec![0; from_client]), tcp::SocketBuffer::new(vec![0; to_client]));
        socket.set_nagle_enabled(false);
        socket.set_congestion_control(tcp::CongestionControl::Cubic);
        socket.set_keep_alive(Some(TCP_KEEPALIVE.into()));
        socket.set_timeout(Some(TCP_TIMEOUT.into()));
        let at = IpListenEndpoint { addr: Some(IpAddress::Ipv4(*key.1.ip())), port: key.1.port() };
        if socket.listen(at).is_err() {
            return;
        }
        let socket = self.sockets.add(socket);
        let _ = stream.set_nodelay(true);
        let (mut read, mut write) = stream.into_split();
        let (to_net, mut from_client) = mpsc::channel::<Vec<u8>>(CHUNKS);
        let (to_client, from_net) = mpsc::channel::<Vec<u8>>(CHUNKS);
        let wake = self.wake.clone();
        tokio::spawn(async move {
            while let Some(data) = from_client.recv().await {
                wake.notify_one();
                if !matches!(tokio::time::timeout(WRITE_TIMEOUT, write.write_all(&data)).await, Ok(Ok(()))) {
                    return;
                }
            }
            let _ = write.shutdown().await;
        });
        let wake = self.wake.clone();
        let reader = tokio::spawn(async move {
            while let Ok(permit) = to_client.reserve().await {
                let mut data = Vec::with_capacity(chunk);
                match read.read_buf(&mut data).await {
                    Ok(n) if n > 0 => permit.send(data),
                    _ => break,
                }
                wake.notify_one();
            }
            drop(to_client);
            wake.notify_one();
        });
        let flow = TcpFlow {
            socket,
            to_net: Some(to_net),
            from_net,
            pending: (Vec::new(), 0),
            net_done: false,
            reader: reader.abort_handle(),
        };
        self.tcp.insert(key, flow);
        // Only this socket listens, and it takes the SYN in this poll: the next connection to the same place gets its own.
        self.device.rx.push_back(syn);
    }

    /// Moves everything that can move; returns when smoltcp wants to run again.
    fn pump(&mut self) -> Option<Duration> {
        loop {
            let now = smoltcp::time::Instant::from_micros(self.started.elapsed().as_micros() as i64);
            self.iface.poll(now, &mut self.device, &mut self.sockets);
            let mut moved = false;
            let syn_waits = !self.device.rx.is_empty();
            let sockets = &mut self.sockets;
            self.tcp.retain(|_, flow| {
                let socket = sockets.get_mut::<tcp::Socket>(flow.socket);
                moved |= flow.pump(socket);
                // A closed socket still has its remote end until its RST is out. One that still listens after this poll
                // refused its SYN, unless the SYN is waiting for room.
                let open = socket.remote_endpoint().is_some() || (socket.state() == tcp::State::Listen && syn_waits);
                let unread = flow.to_net.is_some() && socket.can_recv();
                let keep = open && socket.state() != tcp::State::TimeWait || unread;
                if !keep {
                    sockets.remove(flow.socket);
                }
                keep
            });
            if !moved || self.device.blocked {
                return self.iface.poll_delay(now, &self.sockets).map(Into::into);
            }
        }
    }

    // ---- UDP

    fn udp_packet(&mut self, ip: &Ipv4) {
        let Some((src, dst_port)) = ip.ports() else { return };
        let Some(data) = ip.payload.get(8..) else { return };
        if !self.policy.may_open(ip.dst, dst_port) {
            return;
        }
        let dst = SocketAddrV4::new(ip.dst, dst_port);
        if !self.udp.contains_key(&src) {
            if self.udp.len() >= MAX_UDP {
                return;
            }
            let Some(flow) = self.udp_flow(src) else { return };
            self.udp.insert(src, flow);
        }
        let flow = &self.udp[&src];
        {
            let mut peers = flow.peers.lock().unwrap();
            if peers.len() >= MAX_UDP_PEERS && !peers.contains(&dst) {
                peers.clear();
            }
            peers.insert(dst);
        }
        *flow.used.lock().unwrap() = Instant::now();
        flow.send(data, dst);
    }

    fn udp_flow(&self, src: u16) -> Option<UdpFlow> {
        let std = std::net::UdpSocket::bind((Ipv4Addr::UNSPECIFIED, 0)).ok()?;
        std.set_nonblocking(true).ok()?;
        let client = SocketAddrV4::new(self.client, src);
        Some(self.datagram_flow(std, move |from, data| packet::udp(from, client, data, MTU)))
    }

    /// Answers on `socket` from places the client has sent to go to the client as `wrap` makes them.
    fn datagram_flow(&self, socket: std::net::UdpSocket, wrap: impl Fn(SocketAddrV4, &[u8]) -> Vec<Vec<u8>> + Send + 'static) -> UdpFlow {
        let socket = Arc::new(UdpSocket::from_std(socket).expect("in a runtime"));
        let peers: Arc<Mutex<HashSet<SocketAddrV4>>> = Arc::default();
        let used = Arc::new(Mutex::new(Instant::now()));
        let (s, p, u, out) = (socket.clone(), peers.clone(), used.clone(), self.datagrams.clone());
        let task = tokio::spawn(async move {
            let mut buf = vec![0u8; 65536];
            loop {
                match s.recv_from(&mut buf).await {
                    Ok((n, SocketAddr::V4(from))) if p.lock().unwrap().contains(&from) => {
                        *u.lock().unwrap() = Instant::now();
                        for packet in wrap(from, &buf[..n]) {
                            let _ = out.try_send(packet);
                        }
                    }
                    Ok(_) => {}
                    // an ICMP error of an earlier send; never spin on a lasting one
                    Err(_) => tokio::time::sleep(Duration::from_millis(50)).await,
                }
            }
        });
        UdpFlow { socket, peers, used, task: task.abort_handle() }
    }

    // ---- ping

    fn ping(&mut self, ip: &Ipv4) {
        let p = ip.payload;
        if p.len() < 8 || p[0] != 8 {
            return;
        }
        let id = u16::from_be_bytes([p[4], p[5]]);
        if ip.dst == GATEWAY {
            return self.send(packet::ipv4(GATEWAY, self.client, packet::ICMP, &echo_reply(p, id), MTU));
        }
        if !self.policy.may_reach(ip.dst) {
            return;
        }
        let dst = SocketAddrV4::new(ip.dst, 0);
        let key = (id, ip.dst);
        if !self.pings.contains_key(&key) {
            // The unprivileged ping socket: Android allows it to apps. The kernel writes its own id, the reply gets ours.
            let socket = socket2::Socket::new(socket2::Domain::IPV4, socket2::Type::DGRAM, Some(socket2::Protocol::ICMPV4));
            let Some(socket) = socket.ok().filter(|s| s.set_nonblocking(true).is_ok()) else { return };
            if self.pings.len() >= MAX_PINGS {
                return;
            }
            let client = self.client;
            let flow = self.datagram_flow(socket.into(), move |from, data| {
                if data.len() < 8 || data[0] != 0 { Vec::new() } else { packet::ipv4(*from.ip(), client, packet::ICMP, &echo_reply(data, id), MTU) }
            });
            flow.peers.lock().unwrap().insert(dst);
            self.pings.insert(key, flow);
        }
        let flow = &self.pings[&key];
        *flow.used.lock().unwrap() = Instant::now();
        flow.send(p, dst);
    }

    fn sweep(&mut self) {
        self.udp.retain(|_, f| f.used.lock().unwrap().elapsed() < UDP_IDLE);
        self.pings.retain(|_, f| f.used.lock().unwrap().elapsed() < PING_IDLE);
    }
}

/// The echo message `p` as a reply with `id`.
fn echo_reply(p: &[u8], id: u16) -> Vec<u8> {
    let mut r = p.to_vec();
    r[..4].fill(0);
    r[4..6].copy_from_slice(&id.to_be_bytes());
    let sum = packet::checksum(&[&r]);
    r[2..4].copy_from_slice(&sum.to_be_bytes());
    r
}

impl TcpFlow {
    /// True if something moved, so that smoltcp has new work.
    fn pump(&mut self, socket: &mut tcp::Socket) -> bool {
        let mut moved = false;
        // client -> internet
        if let Some(to_net) = self.to_net.clone() {
            while socket.can_recv() {
                match to_net.try_reserve() {
                    Ok(permit) => {
                        let data = socket.recv(|b| { let n = b.len().min(MAX_CHUNK); (n, b[..n].to_vec()) }).unwrap_or_default();
                        permit.send(data);
                        moved = true;
                    }
                    Err(mpsc::error::TrySendError::Full(())) => break,
                    Err(mpsc::error::TrySendError::Closed(())) => {
                        // The destination takes no more. What the client sent and nobody reads must not keep the flow.
                        socket.abort();
                        self.to_net = None;
                        return true;
                    }
                }
            }
            let finished = matches!(
                socket.state(),
                tcp::State::CloseWait | tcp::State::LastAck | tcp::State::Closing | tcp::State::TimeWait | tcp::State::Closed
            );
            if finished && !socket.can_recv() {
                self.to_net = None;
            }
        }
        // internet -> client
        while socket.can_send() {
            if self.pending.1 == self.pending.0.len() {
                match self.from_net.try_recv() {
                    Ok(data) => self.pending = (data, 0),
                    Err(mpsc::error::TryRecvError::Empty) => break,
                    Err(mpsc::error::TryRecvError::Disconnected) => {
                        if !self.net_done {
                            self.net_done = true;
                            socket.close();
                            moved = true;
                        }
                        break;
                    }
                }
            }
            let n = socket.send_slice(&self.pending.0[self.pending.1..]).unwrap_or(0);
            self.pending.1 += n;
            moved |= n > 0;
        }
        moved
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::net::{TcpListener, UdpSocket as TokioUdp};

    const CLIENT: Ipv4Addr = Ipv4Addr::new(10, 128, 0, 2);
    const LOCAL: Ipv4Addr = Ipv4Addr::LOCALHOST;

    /// A client's side of the tunnel: packets go in and come out, as after WireGuard.
    struct Tunnel {
        to_exit: mpsc::Sender<Vec<u8>>,
        tcp: mpsc::Receiver<Vec<u8>>,
        datagrams: mpsc::Receiver<Vec<u8>>,
        flows: Arc<AtomicU64>,
        task: tokio::task::JoinHandle<()>,
    }

    impl Tunnel {
        /// `open`: the one address outside the public internet that this exit may reach (the test's server).
        fn new(open: Option<Ipv4Addr>) -> Self {
            let policy = Policy::without_public_ip();
            policy.test_open.write().unwrap().extend(open);
            let (to_exit, input) = mpsc::channel(256);
            let (tcp_tx, tcp) = mpsc::channel(256);
            let (datagrams_tx, datagrams) = mpsc::channel(256);
            let flows = Arc::new(AtomicU64::new(0));
            let task = tokio::spawn(run(CLIENT, policy, 1_000_000, input, Out { tcp: tcp_tx, datagrams: datagrams_tx }, flows.clone()));
            Self { to_exit, tcp, datagrams, flows, task }
        }

        async fn next(rx: &mut mpsc::Receiver<Vec<u8>>) -> Option<Vec<u8>> {
            tokio::time::timeout(Duration::from_millis(500), rx.recv()).await.ok().flatten()
        }

        async fn flows_end(&self) -> bool {
            for _ in 0..100 {
                if self.flows.load(Ordering::Relaxed) == 0 {
                    return true;
                }
                tokio::time::sleep(Duration::from_millis(100)).await;
            }
            false
        }
    }

    fn segment(from: (Ipv4Addr, u16), to: SocketAddrV4, seq: u32, ack: u32, flags: u8, data: &[u8]) -> Vec<u8> {
        let mut p = vec![0u8; 20];
        p[..2].copy_from_slice(&from.1.to_be_bytes());
        p[2..4].copy_from_slice(&to.port().to_be_bytes());
        p[4..8].copy_from_slice(&seq.to_be_bytes());
        p[8..12].copy_from_slice(&ack.to_be_bytes());
        p[12] = 5 << 4;
        p[13] = flags;
        p[14..16].copy_from_slice(&60_000u16.to_be_bytes());
        p.extend(data);
        let sum = packet::tcp_checksum(from.0, *to.ip(), &p);
        p[16..18].copy_from_slice(&sum.to_be_bytes());
        packet::ipv4(from.0, *to.ip(), packet::TCP, &p, 1500).remove(0)
    }

    const SYN: u8 = 0x02;
    const RST: u8 = 0x04;
    const ACK: u8 = 0x10;
    const FIN: u8 = 0x01;

    fn tcp_header(p: &[u8]) -> (u32, u32, u8) {
        let t = Ipv4::parse(p).unwrap().payload;
        (u32::from_be_bytes(t[4..8].try_into().unwrap()), u32::from_be_bytes(t[8..12].try_into().unwrap()), t[13])
    }

    /// Opens a connection; returns the sequence and acknowledgement numbers to go on with.
    async fn open(t: &mut Tunnel, port: u16, to: SocketAddrV4) -> (u32, u32) {
        t.to_exit.send(segment((CLIENT, port), to, 1000, 0, SYN, b"")).await.unwrap();
        let (seq, ack, flags) = tcp_header(&Tunnel::next(&mut t.tcp).await.expect("an answer to the SYN"));
        assert_eq!((ack, flags & (SYN | ACK)), (1001, SYN | ACK));
        t.to_exit.send(segment((CLIENT, port), to, 1001, seq + 1, ACK, b"")).await.unwrap();
        (1001, seq + 1)
    }

    #[tokio::test]
    async fn the_phone_and_its_lan_are_refused() {
        let server = TcpListener::bind((LOCAL, 0)).await.unwrap();
        let port = server.local_addr().unwrap().port();
        let udp = TokioUdp::bind((LOCAL, 0)).await.unwrap();
        let mut t = Tunnel::new(None);
        for ip in ["127.0.0.1", "192.168.1.1", "10.128.0.1", "172.30.0.1", "169.254.169.254"] {
            let to = SocketAddrV4::new(ip.parse().unwrap(), port);
            t.to_exit.send(segment((CLIENT, 4000), to, 1000, 0, SYN, b"")).await.unwrap();
            let (_, ack, flags) = tcp_header(&Tunnel::next(&mut t.datagrams).await.expect("a refusal"));
            assert_eq!((ack, flags), (1001, RST | ACK), "{ip}");
        }
        assert!(tokio::time::timeout(Duration::from_millis(300), server.accept()).await.is_err(), "nothing reached the phone");
        let to = SocketAddrV4::new(LOCAL, udp.local_addr().unwrap().port());
        t.to_exit.send(packet::udp(SocketAddrV4::new(CLIENT, 4001), to, b"x", MTU).remove(0)).await.unwrap();
        let mut buf = [0; 10];
        assert!(tokio::time::timeout(Duration::from_millis(300), udp.recv_from(&mut buf)).await.is_err());
        assert_eq!(t.flows.load(Ordering::Relaxed), 0);
    }

    #[tokio::test]
    async fn only_the_clients_own_address_may_send() {
        let server = TcpListener::bind((LOCAL, 0)).await.unwrap();
        let to = SocketAddrV4::new(LOCAL, server.local_addr().unwrap().port());
        let mut t = Tunnel::new(Some(LOCAL));
        t.to_exit.send(segment((Ipv4Addr::new(10, 128, 0, 3), 4000), to, 1000, 0, SYN, b"")).await.unwrap();
        assert!(Tunnel::next(&mut t.datagrams).await.is_none() && Tunnel::next(&mut t.tcp).await.is_none());
        assert!(tokio::time::timeout(Duration::from_millis(100), server.accept()).await.is_err());
    }

    #[tokio::test]
    async fn carries_a_connection_both_ways_and_lets_go_of_it() {
        let server = TcpListener::bind((LOCAL, 0)).await.unwrap();
        let to = SocketAddrV4::new(LOCAL, server.local_addr().unwrap().port());
        let mut t = Tunnel::new(Some(LOCAL));
        let (seq, ack) = open(&mut t, 4000, to).await;
        let (mut s, _) = server.accept().await.unwrap();
        t.to_exit.send(segment((CLIENT, 4000), to, seq, ack, ACK, b"ping")).await.unwrap();
        let mut got = [0; 4];
        s.read_exact(&mut got).await.unwrap();
        assert_eq!(&got, b"ping");
        s.write_all(b"pong").await.unwrap();
        drop(s);
        let (mut data, mut ack) = (Vec::<u8>::new(), ack);
        while let Some(p) = Tunnel::next(&mut t.tcp).await {
            let (from, _, flags) = tcp_header(&p);
            let body = &Ipv4::parse(&p).unwrap().payload[20..];
            if from == ack {
                data.extend(body);
                ack += body.len() as u32 + u32::from(flags & FIN != 0);
            }
            t.to_exit.send(segment((CLIENT, 4000), to, seq + 4, ack, ACK, b"")).await.unwrap();
            if flags & FIN != 0 {
                t.to_exit.send(segment((CLIENT, 4000), to, seq + 4, ack, FIN | ACK, b"")).await.unwrap();
            }
        }
        assert_eq!(data, b"pong");
        assert!(t.flows_end().await, "the flow is kept");
    }

    /// A destination that closes while the client still sends used to leave the stack spinning for good.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_destination_that_stops_reading_does_not_hang_the_stack() {
        let server = TcpListener::bind((LOCAL, 0)).await.unwrap();
        let to = SocketAddrV4::new(LOCAL, server.local_addr().unwrap().port());
        let mut t = Tunnel::new(Some(LOCAL));
        let (mut seq, ack) = open(&mut t, 4000, to).await;
        let (mut s, _) = server.accept().await.unwrap();
        t.to_exit.send(segment((CLIENT, 4000), to, seq, ack, ACK, &[1; 1000])).await.unwrap();
        s.read_exact(&mut [0; 4]).await.unwrap();
        drop(s);
        for _ in 0..200 {
            seq += 1000;
            let _ = t.to_exit.send_timeout(segment((CLIENT, 4000), to, seq, ack, ACK, &[1; 1000]), Duration::from_secs(1)).await;
        }
        assert!(t.flows_end().await, "the flow is kept");
        // and it still answers
        while Tunnel::next(&mut t.datagrams).await.is_some() {}
        let ping = [8, 0, 0, 0, 0, 7, 0, 1];
        t.to_exit.send(packet::ipv4(CLIENT, GATEWAY, packet::ICMP, &ping, MTU).remove(0)).await.unwrap();
        let reply = Tunnel::next(&mut t.datagrams).await.expect("a ping reply");
        assert_eq!(Ipv4::parse(&reply).unwrap().payload[0], 0);
        t.task.abort();
    }

    #[tokio::test]
    async fn a_broken_syn_opens_nothing() {
        let server = TcpListener::bind((LOCAL, 0)).await.unwrap();
        let to = SocketAddrV4::new(LOCAL, server.local_addr().unwrap().port());
        let t = Tunnel::new(Some(LOCAL));
        let mut syn = segment((CLIENT, 4000), to, 1000, 0, SYN, b"");
        syn[36] ^= 0xff;
        t.to_exit.send(syn).await.unwrap();
        assert!(tokio::time::timeout(Duration::from_millis(300), server.accept()).await.is_err());
        assert_eq!(t.flows.load(Ordering::Relaxed), 0);
    }

    #[tokio::test]
    async fn only_whom_the_client_asked_may_answer() {
        let (server, stranger) = (TokioUdp::bind((LOCAL, 0)).await.unwrap(), TokioUdp::bind((LOCAL, 0)).await.unwrap());
        let to = SocketAddrV4::new(LOCAL, server.local_addr().unwrap().port());
        let mut t = Tunnel::new(Some(LOCAL));
        t.to_exit.send(packet::udp(SocketAddrV4::new(CLIENT, 5353), to, b"question", MTU).remove(0)).await.unwrap();
        let mut buf = [0; 100];
        let (n, from) = server.recv_from(&mut buf).await.unwrap();
        assert_eq!(&buf[..n], b"question");
        stranger.send_to(b"spoofed", from).await.unwrap();
        server.send_to(b"answer", from).await.unwrap();
        let p = Tunnel::next(&mut t.datagrams).await.unwrap();
        let ip = Ipv4::parse(&p).unwrap();
        assert_eq!((ip.dst, ip.ports(), &ip.payload[8..]), (CLIENT, Some((to.port(), 5353)), &b"answer"[..]));
        assert!(Tunnel::next(&mut t.datagrams).await.is_none());
    }

    #[test]
    fn all_connections_of_a_client_together_stay_small() {
        let total: usize = (0..MAX_TCP).map(|n| { let (a, b) = tcp_buffers(n); a + b + 2 * CHUNKS * (a / 4).min(MAX_CHUNK) }).sum();
        assert!(total < 45 << 20, "{total}");
    }
}
