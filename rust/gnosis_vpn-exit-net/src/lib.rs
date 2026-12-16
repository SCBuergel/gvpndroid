//! The VPN half of a Gnosis VPN exit, without root and without a tun: what gnosis_vpn-server, the kernel's WireGuard and
//! iptables do on the exit OS. Clients reach it through hoprd's session forwarder, on two loopback addresses:
//! - [`api`]: the registration API (HTTP), as gnosis_vpn-server 0.7;
//! - [`wg`]: a WireGuard server for all registered clients; each client's packets go to its own [`stack`], which ends
//!   its TCP, UDP and ping flows and carries them on through ordinary sockets of this device.

pub mod api;
mod packet;
pub mod policy;
mod shaper;
mod stack;
pub mod wg;

use std::net::SocketAddr;
use std::sync::Arc;

#[derive(Clone)]
pub struct Config {
    /// Where the registration API listens; port 0 picks one.
    pub api: SocketAddr,
    /// Where the WireGuard server listens; port 0 picks one.
    pub wg: SocketAddr,
    /// How many clients at once; they get 10.128.0.2 and up, as on the exit OS.
    pub slots: u8,
    /// Each client's rate per direction, kbit/s.
    pub rate_kbit: u32,
    /// Where clients may go. The caller runs [`policy::Policy::watch`] on it, or nothing is ever open.
    pub policy: Arc<policy::Policy>,
}

impl Default for Config {
    fn default() -> Self {
        Self { api: ([127, 0, 0, 1], 0).into(), wg: ([127, 0, 0, 1], 0).into(), slots: 5, rate_kbit: 10_000, policy: Arc::default() }
    }
}

/// A running exit network; dropping it stops everything.
pub struct ExitNet {
    pub api: SocketAddr,
    pub wg: SocketAddr,
    pub server: Arc<wg::Server>,
    tasks: Vec<tokio::task::JoinHandle<()>>,
}

impl ExitNet {
    pub async fn start(cfg: Config) -> std::io::Result<Self> {
        let server = wg::Server::bind(&cfg).await?;
        let listener = tokio::net::TcpListener::bind(cfg.api).await?;
        let (api, wg) = (listener.local_addr()?, server.local_addr()?);
        let router = api::router(server.clone());
        let serve = tokio::spawn(async move {
            if let Err(error) = axum::serve(listener, router).await {
                tracing::error!(%error, "registration API stopped");
            }
        });
        tracing::info!(%api, %wg, slots = cfg.slots, rate_kbit = cfg.rate_kbit, "exit network up");
        let mut tasks = server.clone().run();
        tasks.push(serve);
        Ok(Self { api, wg, server, tasks })
    }
}

impl Drop for ExitNet {
    fn drop(&mut self) {
        self.tasks.iter().for_each(|t| t.abort());
        self.server.remove_all();
    }
}

#[cfg(test)]
mod tests {
    /// Owner rule (2026-12-16): an exit's users are not tracked. The code that sees where their traffic goes has no way to
    /// say it: no log macro, no print.
    #[test]
    fn what_clients_reach_is_never_logged() {
        for (name, code) in [("stack", include_str!("stack.rs")), ("packet", include_str!("packet.rs")), ("policy", include_str!("policy.rs"))] {
            for word in ["tracing", "println!", "print!(", "dbg!", "log::"] {
                assert!(!code.contains(word), "{name}.rs contains {word}");
            }
        }
    }
}
