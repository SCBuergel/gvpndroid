//! `status.json`: what the exit is doing, for the app's screen and for tests. It names no client and no destination.

use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::sync::atomic::Ordering::Relaxed;
use std::time::{Duration, Instant};

use gnosis_vpn_exit_net::wg::{PeerState, Server};
use hoprd::config::HoprdConfig;
use serde_json::{Value, json};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::sync::mpsc::UnboundedReceiver;

use crate::ledger::{Channel, Ledger, Money, Reading, amount, now};

pub const FILE: &str = "status.json";
const EVERY: Duration = Duration::from_secs(3);

fn write(home: &Path, value: &Value) {
    // renamed into place, so that a reader never sees half a file
    let part = home.join("status.json.part");
    if let Err(error) = std::fs::write(&part, value.to_string()).and_then(|()| std::fs::rename(&part, home.join(FILE))) {
        tracing::warn!(%error, "status.json");
    }
}

static HOME: std::sync::OnceLock<PathBuf> = std::sync::OnceLock::new();

/// From the panic hook: the process is about to end.
#[cfg_attr(not(target_os = "android"), allow(dead_code))]
pub fn panicked(at: &str) {
    if let Some(home) = HOME.get() {
        failed(home, &format!("internal error at {at}"));
    }
}

pub fn starting(home: &Path) {
    let _ = HOME.set(home.to_owned());
    write(home, &json!({ "state": "starting" }));
}

pub fn failed(home: &Path, error: &str) {
    write(home, &json!({ "state": "failed", "error": error }));
}

/// hoprd's REST API, on a loopback port and with a token that only this process knows.
#[derive(Clone)]
pub struct Rest {
    port: u16,
    token: String,
}

impl Rest {
    pub fn enable(cfg: &mut HoprdConfig) -> anyhow::Result<Self> {
        let port = std::net::TcpListener::bind(("127.0.0.1", 0))?.local_addr()?.port();
        let token = format!("{:032x}{:032x}", rand::random::<u128>(), rand::random::<u128>());
        cfg.api.enable = true;
        cfg.api.auth = hoprd_api::config::Auth::Token(token.clone());
        cfg.api.host.port = port;
        Ok(Self { port, token })
    }

    async fn get(&self, path: &str) -> Option<Value> {
        let ask = async {
            let mut s = tokio::net::TcpStream::connect(("127.0.0.1", self.port)).await.ok()?;
            let request = format!(
                "GET /api/v4/{path} HTTP/1.0\r\nHost: 127.0.0.1\r\nAccept: application/json\r\nX-Auth-Token: {}\r\n\r\n",
                self.token
            );
            s.write_all(request.as_bytes()).await.ok()?;
            let mut reply = Vec::new();
            s.read_to_end(&mut reply).await.ok()?;
            let reply = String::from_utf8_lossy(&reply).into_owned();
            let (head, body) = reply.split_once("\r\n\r\n")?;
            head.lines().next()?.contains(" 200").then(|| serde_json::from_str(body).ok()).flatten()
        };
        tokio::time::timeout(Duration::from_secs(5), ask).await.ok().flatten()
    }
}

/// The node's balances and channels, for the ledger; None if one of them cannot be read.
async fn reading(rest: &Rest) -> Option<(Reading, Value)> {
    let (balances, channels) = tokio::join!(rest.get("account/balances"), rest.get("channels"));
    let balances = balances?;
    let channels = channels?["outgoing"]
        .as_array()?
        .iter()
        .map(|c| {
            let closing = !c["status"].as_str()?.to_lowercase().contains("open");
            Some((c["peerAddress"].as_str()?.to_owned(), Channel { balance: amount(c["balance"].as_str()?)?, closing }))
        })
        .collect::<Option<_>>()?;
    Some((Reading { safe: amount(balances["safeHopr"].as_str()?)?, channels }, balances))
}

pub async fn report(home: PathBuf, server: Arc<Server>, rest: Rest, slots: u8, mut ledger: Ledger, mut revenue: UnboundedReceiver<Money>) {
    let started = Instant::now();
    let mut node = json!({});
    let mut round = 0u32;
    let mut before = (Instant::now(), 0u64, 0u64);
    loop {
        while let Ok(money) = revenue.try_recv() {
            ledger.revenue(now(), money);
        }
        if round.is_multiple_of(5) {
            let (addresses, connected, money) = tokio::join!(rest.get("account/addresses"), rest.get("network/connected"), reading(&rest));
            let balances = money.map(|(reading, balances)| {
                ledger.reading(now(), reading);
                balances
            });
            node = json!({
                "up": addresses.is_some(),
                "address": addresses.as_ref().and_then(|a| a.get("native")),
                "balances": balances,
                "peers": connected.as_ref().and_then(Value::as_array).map(Vec::len),
            });
        }
        round = round.wrapping_add(1);
        let all = server.all();
        let sum = |f: fn(&gnosis_vpn_exit_net::wg::Peer) -> u64| all.iter().map(|p| f(p)).sum::<u64>();
        let up = node["up"] == true;
        let (from, to) = (server.from_clients.load(Relaxed), server.to_clients.load(Relaxed));
        let rate = |new: u64, old: u64| (new.saturating_sub(old) as f64 * 8.0 / before.0.elapsed().as_secs_f64().max(0.1)) as u64;
        let rates = (rate(from, before.1), rate(to, before.2));
        before = (Instant::now(), from, to);
        write(
            &home,
            &json!({
                "state": if up { "running" } else { "starting" },
                "uptime_s": started.elapsed().as_secs(),
                "node": node,
                "slots": slots,
                "open": server.policy.ready(),
                "registered": all.len(),
                "connected": all.iter().filter(|p| p.state() == PeerState::Connected).count(),
                "flows": sum(|p| p.flows.load(Relaxed)),
                "bytes_from_clients": from,
                "bytes_to_clients": to,
                "bps_from_clients": rates.0,
                "bps_to_clients": rates.1,
                "money": ledger.json(now()),
            }),
        );
        tokio::time::sleep(EVERY).await;
    }
}
