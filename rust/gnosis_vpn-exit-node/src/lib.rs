//! Exit mode: this device serves other Gnosis VPN clients. hoprd, unmodified, accepts their HOPR sessions and takes their
//! payments; `gnosis_vpn-exit-net` is the VPN server behind it. One exit per process, which ends with it: hoprd saves its
//! ticket indices on SIGTERM and then lets the signal kill the process.
//!
//! `home` is the exit's folder:
//! - `exit.properties`: see [`Settings`];
//! - `hopr.id`, `hopr.pass`: the keystore and password of an exit with its own node; with `node_dir` they, and the ticket
//!   store, are that node's. Two processes on one identity would corrupt its payments: the app never runs both, and
//!   [`wait_for_node`] makes sure of it;
//! - `data/`: ticket indices and payment state, which must survive restarts;
//! - `status.json`: written here every few seconds, see [`status`].

#[cfg(target_os = "android")]
mod android;
mod ledger;
mod settings;
mod status;

use std::net::Ipv4Addr;
use std::path::Path;
use std::sync::Arc;
use std::time::Duration;

use anyhow::{Context, ensure};
use gnosis_vpn_exit_net::ExitNet;
use blokli_client::api::{BlokliQueryClient, SafeSelector};
use blokli_client::{BlokliClient, BlokliClientConfig};
use hopr_lib::api::types::crypto::prelude::Keypair;
use hopr_lib::{HoprKeys, IdentityRetrievalModes};
use hoprd::config::HoprdConfig;
use validator::Validate;

pub use settings::Settings;
pub use ledger::{Revenue, revenue_filter};
pub use status::FILE as STATUS_FILE;

/// The session targets built into the Gnosis VPN client.
const API_TARGET: ([u8; 4], u16) = ([172, 30, 0, 1], 8000);
const WG_TARGET: ([u8; 4], u16) = ([172, 30, 0, 1], 51820);

/// Runs the exit until the process gets SIGTERM; returns only if it fails.
pub fn run(home: &Path, proving_files: &Path) -> anyhow::Result<()> {
    let result = start(home, proving_files);
    if let Err(error) = &result {
        tracing::error!(?error, "exit stopped");
        status::failed(home, &format!("{error:#}"));
    }
    result
}

fn start(home: &Path, proving_files: &Path) -> anyhow::Result<()> {
    status::starting(home);
    let settings = Settings::read(&home.join("exit.properties"))?;
    ensure!(settings.enabled, "exit.properties does not say enabled=true");
    let data = home.join("data");
    std::fs::create_dir_all(&data)?;
    let node = settings.node_dir.as_deref().unwrap_or(home);
    let tickets = if settings.node_dir.is_some() { node.join("tickets.redb") } else { data.join("tickets.redb") };
    ensure!(node.join("hopr.id").is_file(), "no node identity yet");
    let password = std::fs::read_to_string(node.join("hopr.pass")).context("hopr.pass")?.trim_end().to_owned();
    wait_for_node(&tickets)?;
    // hoprd opens its keystore for writing: it gets a copy, as on the exit OS.
    let identity = data.join("hopr.id.run");
    std::fs::copy(node.join("hopr.id"), &identity)?;
    ensure!(
        proving_files.join("verifyPixMultiOwnerWithdrawalBound_10_30-final.zkey").is_file(),
        "the exit's proving files are missing in {}",
        proving_files.display()
    );

    // hoprd keeps its copy of the chain in temporary files. Rust's own choice on Android, where TMPDIR is not set (as under
    // ARM translation), is a folder no app may write to. What an earlier process left there goes.
    let tmp = home.join("tmp");
    let _ = std::fs::remove_dir_all(&tmp);
    std::fs::create_dir_all(&tmp)?;

    // SAFETY: nothing else runs in this process yet that reads the environment.
    unsafe {
        std::env::set_var("TMPDIR", &tmp);
        std::env::set_var("HOPRD_PASSWORD", &password);
        std::env::set_var("CURVY_ZK_KEYS_DIR", proving_files);
    }
    let identity = identity.to_string_lossy().into_owned();
    let keys: HoprKeys = IdentityRetrievalModes::FromFile { password: &password, id_path: &identity }
        .try_into()
        .map_err(|e| anyhow::anyhow!("the node identity does not open: {e}"))?;

    hopr_lib::prepare_tokio_runtime(None, None, None)?.block_on(async move {
        let safe = match &settings.safe {
            Some(safe) => safe.clone(),
            None => safe_of(&settings.blokli_url, keys.chain_key.public().to_address().into()).await?,
        };
        let mut cfg: HoprdConfig = serde_saphyr::from_str(&settings.hoprd_config(&data, &safe)).context("hoprd configuration")?;
        cfg.db.data = data.to_string_lossy().into_owned();
        cfg.hopr.ticket_storage_file = Some(tickets.to_string_lossy().into_owned());
        cfg.identity.file = identity;
        cfg.identity.password = password;
        let rest = status::Rest::enable(&mut cfg)?;
        cfg.validate().context("hoprd configuration")?;
        ensure!(!cfg.hopr.announce, "an exit of this app is never announced");
        // Until the public address is known, nothing is open to clients (policy::Policy).
        let network = settings.network();
        tokio::spawn(network.policy.clone().watch(Arc::new(|| Box::pin(public_ip()))));
        let net = ExitNet::start(network).await.context("exit network")?;
        hopr_session_server_forwarder::set_local_targets(vec![(API_TARGET.into(), net.api), (WG_TARGET.into(), net.wg)]);
        tokio::spawn(status::report(home.to_owned(), net.server.clone(), rest, settings.slots, ledger::Ledger::open(&data), ledger::listen()));
        hoprd::main_inner(cfg, keys).await
    })
}

/// This connection's public address, from the services the exit OS asks (GVPN_PUBLIC_IP_URLS).
async fn public_ip() -> Option<Ipv4Addr> {
    // a new client each time: the network may have changed
    let http = reqwest::Client::builder().timeout(Duration::from_secs(10)).build().ok()?;
    for url in ["https://checkip.amazonaws.com", "https://api.ipify.org", "https://ipv4.icanhazip.com"] {
        let text = async { http.get(url).send().await?.error_for_status()?.text().await }.await;
        if let Ok(Ok(ip)) = text.map(|t| t.trim().parse()) {
            return Some(ip);
        }
    }
    None
}

/// Waits until no other process has the node's ticket store open, that is until the VPN client's node has stopped.
fn wait_for_node(tickets: &Path) -> anyhow::Result<()> {
    use std::os::fd::AsRawFd;
    let Ok(file) = std::fs::File::open(tickets) else { return Ok(()) };   // a node that never issued a ticket
    let until = std::time::Instant::now() + Duration::from_secs(60);
    // SAFETY: a valid descriptor; closing the file drops the lock, and redb then takes its own.
    while unsafe { libc::flock(file.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) } != 0 {
        ensure!(std::time::Instant::now() < until, "the VPN's node is still running");
        std::thread::sleep(Duration::from_millis(500));
    }
    Ok(())
}

/// The Safe and module the node is registered with, from the indexer.
async fn safe_of(blokli_url: &str, node: [u8; 20]) -> anyhow::Result<(String, String)> {
    let client = BlokliClient::new(blokli_url.parse()?, BlokliClientConfig::default());
    let found = client.query_safe(SafeSelector::RegisteredNode(node)).await.map_err(|e| anyhow::anyhow!("asking for the node's Safe: {e}"))?;
    let safe = found.into_iter().next().context("the node has no Safe yet: fund it and connect the VPN once")?;
    Ok((safe.address, safe.module_address))
}
