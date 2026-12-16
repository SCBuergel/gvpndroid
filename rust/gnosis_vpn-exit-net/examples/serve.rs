//! The exit's network alone, without HOPR: `serve [SLOTS] [RATE_KBIT]`. For tests with an ordinary WireGuard client.
use gnosis_vpn_exit_net::{Config, ExitNet};

#[tokio::main]
async fn main() -> std::io::Result<()> {
    let arg = |n: usize, d: u32| std::env::args().nth(n).and_then(|a| a.parse().ok()).unwrap_or(d);
    let cfg = Config { api: ([127, 0, 0, 1], 18000).into(), wg: ([127, 0, 0, 1], 15820).into(), slots: arg(1, 5) as u8, rate_kbit: arg(2, 10_000), policy: gnosis_vpn_exit_net::policy::Policy::without_public_ip() };
    let net = ExitNet::start(cfg).await?;
    println!("api {} wg {}", net.api, net.wg);
    loop {
        tokio::time::sleep(std::time::Duration::from_secs(5)).await;
        for p in net.server.all() {
            use std::sync::atomic::Ordering::Relaxed;
            println!("{} {:?} from {} to {} flows {}", p.ip, p.state(), p.from_client.load(Relaxed), p.to_client.load(Relaxed), p.flows.load(Relaxed));
        }
    }
}
