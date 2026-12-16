//! Where a VPN client may go: the public IPv4 internet. Never this device, its LAN, the router or the carrier's network.

use std::future::Future;
use std::net::{IpAddr, Ipv4Addr};
use std::pin::Pin;
use std::sync::{Arc, RwLock};
use std::time::Duration;

use tokio::time::Instant;

/// Ranges that are not the public internet (RFC 6890), as the exit OS's GVPN_PRIVATE chain drops them.
const CLOSED: &[(Ipv4Addr, u8)] = &[
    (Ipv4Addr::new(0, 0, 0, 0), 8),
    (Ipv4Addr::new(10, 0, 0, 0), 8),
    (Ipv4Addr::new(100, 64, 0, 0), 10),
    (Ipv4Addr::new(127, 0, 0, 0), 8),
    (Ipv4Addr::new(169, 254, 0, 0), 16),
    (Ipv4Addr::new(172, 16, 0, 0), 12),
    (Ipv4Addr::new(192, 0, 0, 0), 24),
    (Ipv4Addr::new(192, 0, 2, 0), 24),
    (Ipv4Addr::new(192, 168, 0, 0), 16),
    (Ipv4Addr::new(198, 18, 0, 0), 15),
    (Ipv4Addr::new(198, 51, 100, 0), 24),
    (Ipv4Addr::new(203, 0, 113, 0), 24),
    (Ipv4Addr::new(224, 0, 0, 0), 3),
];

/// Mail submission between servers: the one port a home connection must never open to strangers (spam).
const SMTP: u16 = 25;

const INTERFACES_EVERY: Duration = Duration::from_secs(5);
/// A router that reconnects gets a new public address without any change on this device: only asking shows it.
const PUBLIC_IP_EVERY: Duration = Duration::from_secs(60);
const PUBLIC_IP_RETRY: Duration = Duration::from_secs(15);
/// Unconfirmed for so long, the public address counts as unknown, and the exit closes.
const PUBLIC_IP_VALID: Duration = Duration::from_secs(180);

type Net = (Ipv4Addr, u8);

fn within(ip: Ipv4Addr, (net, bits): Net) -> bool {
    let mask = if bits == 0 { 0 } else { u32::MAX << (32 - bits) };
    u32::from(ip) & mask == u32::from(net) & mask
}

pub fn is_public(ip: Ipv4Addr) -> bool {
    !CLOSED.iter().any(|net| within(ip, *net))
}

/// Asks a service on the internet for this connection's public IPv4 address.
pub type AskPublicIp = Arc<dyn Fn() -> Pin<Box<dyn Future<Output = Option<Ipv4Addr>> + Send>> + Send + Sync>;

/// What this device is right now. Closed to everything until it is known: without the public address a client could reach
/// the router behind it, because a connection from inside the LAN to the LAN's own public address ends at the router.
#[derive(Default)]
struct Here {
    /// The interfaces' networks, and this device's own addresses; None while they cannot be read.
    on_link: Option<Vec<Net>>,
    public: Option<Ipv4Addr>,
}

#[derive(Default)]
pub struct Policy {
    here: RwLock<Here>,
    /// Tests only: the local test server.
    #[cfg(test)]
    pub(crate) test_open: RwLock<Vec<Ipv4Addr>>,
}

impl Policy {
    /// A policy that does not wait for the public address: for a device that is not behind NAT, and for tests.
    pub fn without_public_ip() -> Arc<Self> {
        let p = Self::default();
        *p.here.write().unwrap() = Here { on_link: interfaces(), public: Some(Ipv4Addr::UNSPECIFIED) };
        Arc::new(p)
    }

    /// Whether clients are served yet.
    pub fn ready(&self) -> bool {
        let here = self.here.read().unwrap();
        here.on_link.is_some() && here.public.is_some()
    }

    pub fn may_reach(&self, ip: Ipv4Addr) -> bool {
        #[cfg(test)]
        if self.test_open.read().unwrap().contains(&ip) {
            return true;
        }
        let here = self.here.read().unwrap();
        match (&here.on_link, here.public) {
            (Some(nets), Some(public)) => is_public(ip) && ip != public && !nets.iter().any(|n| within(ip, *n)),
            _ => false,
        }
    }

    pub fn may_open(&self, ip: Ipv4Addr, port: u16) -> bool {
        port != 0 && port != SMTP && self.may_reach(ip)
    }

    /// Keeps [`Here`] up to date. A new network closes the exit until its public address is known.
    pub async fn watch(self: Arc<Self>, ask: AskPublicIp) {
        let mut next_ask = Instant::now();
        let mut confirmed = Instant::now();
        loop {
            let now = interfaces();
            let changed = {
                let mut here = self.here.write().unwrap();
                let changed = here.on_link != now;
                if changed {
                    *here = Here { on_link: now, public: None };
                }
                changed
            };
            if changed || Instant::now() >= next_ask {
                let answer = ask().await;
                if answer.is_some() {
                    confirmed = Instant::now();
                    self.here.write().unwrap().public = answer;
                } else if confirmed.elapsed() > PUBLIC_IP_VALID {
                    self.here.write().unwrap().public = None;
                }
                next_ask = Instant::now() + if answer.is_some() { PUBLIC_IP_EVERY } else { PUBLIC_IP_RETRY };
            }
            tokio::time::sleep(INTERFACES_EVERY).await;
        }
    }
}

/// Every interface's network and own address; None if they cannot be read.
fn interfaces() -> Option<Vec<Net>> {
    let mut nets: Vec<Net> = if_addrs::get_if_addrs()
        .ok()?
        .into_iter()
        .filter_map(|i| match (i.ip(), i.addr) {
            // a netmask shorter than /8 is no network of this device but a catch-all
            (IpAddr::V4(ip), if_addrs::IfAddr::V4(a)) => Some((ip, if a.prefixlen >= 8 { a.prefixlen } else { 32 })),
            _ => None,
        })
        .collect();
    nets.sort();
    nets.dedup();
    Some(nets)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn here(nets: &[(&str, u8)], public: Option<&str>) -> Policy {
        let p = Policy::default();
        *p.here.write().unwrap() =
            Here { on_link: Some(nets.iter().map(|(ip, n)| (ip.parse().unwrap(), *n)).collect()), public: public.map(|p| p.parse().unwrap()) };
        p
    }

    #[test]
    fn only_the_public_internet_is_open() {
        for ip in ["1.1.1.1", "8.8.8.8", "172.15.0.1", "172.32.0.1", "100.128.0.1", "193.0.0.1", "223.255.255.1"] {
            assert!(is_public(ip.parse().unwrap()), "{ip}");
        }
        for ip in [
            "0.0.0.0", "10.128.0.1", "100.64.0.1", "100.127.255.255", "127.0.0.1", "169.254.169.254", "172.16.0.1",
            "172.30.0.1", "172.31.255.255", "192.168.1.1", "198.19.0.1", "224.0.0.251", "240.0.0.1", "255.255.255.255",
        ] {
            assert!(!is_public(ip.parse().unwrap()), "{ip}");
        }
    }

    #[test]
    fn mail_relaying_and_port_zero_are_closed() {
        let p = here(&[], Some("81.2.69.142"));
        let ip = Ipv4Addr::new(1, 1, 1, 1);
        assert!(p.may_open(ip, 443) && p.may_open(ip, 587));
        assert!(!p.may_open(ip, 25) && !p.may_open(ip, 0));
    }

    #[test]
    fn the_router_and_the_neighbours_are_closed() {
        let p = here(&[("192.168.1.20", 24), ("62.40.1.18", 28)], Some("81.2.69.142"));
        assert!(!p.may_reach("81.2.69.142".parse().unwrap()), "the router, seen from its own LAN");
        assert!(!p.may_reach("62.40.1.18".parse().unwrap()), "this device");
        assert!(!p.may_reach("62.40.1.30".parse().unwrap()), "a neighbour with a public address");
        assert!(p.may_reach("62.40.1.33".parse().unwrap()) && p.may_reach("81.2.69.143".parse().unwrap()));
    }

    #[test]
    fn closed_until_it_knows_where_it_is() {
        let ip = Ipv4Addr::new(1, 1, 1, 1);
        assert!(!Policy::default().may_reach(ip), "interfaces unreadable");
        assert!(!here(&[], None).may_reach(ip), "public address unknown");
        assert!(!here(&[], None).ready() && here(&[], Some("81.2.69.142")).ready());
    }

    #[tokio::test(start_paused = true)]
    async fn opens_while_the_public_address_is_known() {
        let p = Arc::new(Policy::default());
        let n = Arc::new(std::sync::atomic::AtomicU32::new(0));
        let ask: AskPublicIp = {
            let n = n.clone();
            Arc::new(move || {
                // not the first time, then for 5 minutes, then never again
                let n = n.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
                Box::pin(async move { (1..6).contains(&n).then_some(Ipv4Addr::new(81, 2, 69, 142)) })
            })
        };
        let t = tokio::spawn(p.clone().watch(ask));
        tokio::time::sleep(Duration::from_secs(1)).await;
        assert!(!p.ready());
        tokio::time::sleep(Duration::from_secs(30)).await;
        assert!(p.ready() && !p.may_reach(Ipv4Addr::new(81, 2, 69, 142)));
        tokio::time::sleep(Duration::from_secs(240)).await;
        assert!(p.ready());
        tokio::time::sleep(Duration::from_secs(300)).await;
        assert!(!p.ready(), "closed again when nobody confirms the address");
        t.abort();
    }
}
