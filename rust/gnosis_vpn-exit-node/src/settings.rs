//! `exit.properties`: how this exit is set up. Nothing turns exit mode on but `enabled=true` in this file.

use std::collections::HashMap;
use std::path::{Path, PathBuf};

use anyhow::{Context, bail, ensure};

const TEMPLATE: &str = include_str!("hoprd.cfg.yaml");

#[derive(Clone, Debug, PartialEq)]
pub struct Settings {
    pub enabled: bool,
    /// The folder of the node whose identity the exit uses (the app's own VPN node); unset, the exit has its own in `home`.
    pub node_dir: Option<PathBuf>,
    /// The node's Safe and its module; unset, the indexer knows them.
    pub safe: Option<(String, String)>,
    pub blokli_url: String,
    /// Clients at once.
    pub slots: u8,
    /// Each client's rate per direction.
    pub rate_kbit: u32,
    /// Payment channels to relays, over which the exit pays for what it sends back to clients, and the traffic each is
    /// funded for. More channels spread the traffic over more relays and bind more of the Safe's wxHOPR.
    pub channels: u8,
    pub channel_mib: u32,
    /// Relays this exit opens no channels to.
    pub relay_blocklist: Vec<[u8; 20]>,
}

fn address(text: &str) -> anyhow::Result<[u8; 20]> {
    let hex = text.strip_prefix("0x").unwrap_or(text);
    ensure!(hex.len() == 40 && hex.is_ascii(), "not an address: {text}");
    let mut out = [0; 20];
    for (i, b) in out.iter_mut().enumerate() {
        *b = u8::from_str_radix(&hex[2 * i..2 * i + 2], 16).with_context(|| format!("not an address: {text}"))?;
    }
    Ok(out)
}

impl Settings {
    pub fn read(file: &Path) -> anyhow::Result<Self> {
        Self::parse(&std::fs::read_to_string(file).with_context(|| file.display().to_string())?)
    }

    pub fn parse(text: &str) -> anyhow::Result<Self> {
        let mut values: HashMap<&str, &str> = text
            .lines()
            .map(str::trim)
            .filter(|l| !l.is_empty() && !l.starts_with('#'))
            .map(|l| l.split_once('=').map(|(k, v)| (k.trim(), v.trim())).with_context(|| format!("not key=value: {l}")))
            .collect::<anyhow::Result<_>>()?;
        let mut take = |key: &str| values.remove(key).filter(|v| !v.is_empty());
        let enabled = take("enabled") == Some("true");
        let node_dir = take("node_dir").map(PathBuf::from);
        let safe = match (take("safe"), take("module")) {
            (None, None) => None,
            (Some(safe), Some(module)) => {
                address(safe)?;
                address(module)?;
                Some((safe.to_owned(), module.to_owned()))
            }
            _ => bail!("safe and module go together"),
        };
        let blokli_url = take("blokli_url").context("blokli_url is missing")?.to_owned();
        ensure!(blokli_url.starts_with("https://") && !blokli_url.contains(['"', '\'', ' ', '#']), "blokli_url is not an https URL");
        let slots = take("slots").unwrap_or("1").parse().context("slots")?;
        ensure!((1..=20).contains(&slots), "slots must be 1 to 20");
        let rate_kbit = take("rate_kbit").unwrap_or("10000").parse().context("rate_kbit")?;
        ensure!(rate_kbit >= 100, "rate_kbit must be at least 100");
        let channels = take("channels").unwrap_or("4").parse().context("channels")?;
        ensure!((1..=20).contains(&channels), "channels must be 1 to 20");
        let channel_mib = take("channel_mib").unwrap_or("512").parse().context("channel_mib")?;
        ensure!((64..=10_240).contains(&channel_mib), "channel_mib must be 64 to 10240");
        let relay_blocklist = take("relay_blocklist").unwrap_or_default().split(',').map(str::trim).filter(|a| !a.is_empty()).map(address).collect::<Result<_, _>>()?;
        if let Some(key) = values.keys().next() {
            bail!("unknown setting {key}");
        }
        Ok(Self { enabled, node_dir, safe, blokli_url, slots, rate_kbit, channels, channel_mib, relay_blocklist })
    }

    pub fn network(&self) -> gnosis_vpn_exit_net::Config {
        gnosis_vpn_exit_net::Config { slots: self.slots, rate_kbit: self.rate_kbit, ..Default::default() }
    }

    pub fn hoprd_config(&self, data: &Path, (safe, module): &(String, String)) -> String {
        // hoprd reads an address in this list as its 20 bytes
        let blocklist: Vec<String> = self.relay_blocklist.iter().map(|a| format!("{a:?}")).collect();
        TEMPLATE
            .replace("@BLOKLI_URL@", &self.blokli_url)
            .replace("@SAFE@", safe)
            .replace("@MODULE@", module)
            .replace("@DATA@", &data.to_string_lossy())
            .replace("@CHANNELS@", &self.channels.to_string())
            .replace("@CHANNEL_MIB@", &self.channel_mib.to_string())
            .replace("@CHANNEL_LOW_MIB@", &(self.channel_mib / 4).to_string())
            .replace("@RELAY_BLOCKLIST@", &blocklist.join(", "))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use hoprd::config::HoprdConfig;
    use validator::Validate;

    const MINIMAL: &str = "enabled=true\nsafe=0x00000000000000000000000000000000000005af\nmodule=0x00000000000000000000000000000000000000d1\nblokli_url=https://blokli.example.org\n";

    #[test]
    fn the_rendered_configuration_is_hoprds_and_unannounced() {
        let s = Settings::parse(&format!("{MINIMAL}relay_blocklist=0x000000000000000000000000000000000000beef, 0x000000000000000000000000000000000000cafe\n")).unwrap();
        assert_eq!((s.slots, s.rate_kbit, s.relay_blocklist.len()), (1, 10_000, 2));
        let text = s.hoprd_config(Path::new("/data/x"), s.safe.as_ref().unwrap());
        assert!(!text.contains('@'), "{text}");
        let mut cfg: HoprdConfig = serde_saphyr::from_str(&text).unwrap();
        cfg.identity.file = "x".into();
        cfg.identity.password = "y".into();
        cfg.validate().unwrap();
        assert!(!cfg.hopr.announce);
        assert_eq!(cfg.hopr.safe_module.safe_address.to_string().to_lowercase(), "0x00000000000000000000000000000000000005af");
        // only the VPN targets and the payment relayer, and the VPN is paid for from the first packet
        assert!(cfg.session_ip_forwarding.use_target_allow_list);
        assert_eq!(cfg.session_ip_forwarding.target_allow_list.len(), 3);
        let rules = &cfg.session_ip_forwarding.session_admission_rules;
        let free: Vec<String> = rules.iter().filter(|r| r.enforce_pix != Some(true)).map(|r| r.target.to_string()).collect();
        assert_eq!(free, ["tcp:172.30.0.1:8000", "tcp:api.curvy.box:443"]);
        let last = rules.last().unwrap();
        assert_eq!((last.target.to_string().as_str(), last.enforce_pix), ("*", Some(true)), "whatever else a client names pays");
        assert_eq!(cfg.hopr.network.incoming_session_pix.max_predeposit_packets, 0);
    }

    #[test]
    fn exit_mode_is_off_unless_enabled() {
        assert!(!Settings::parse(&MINIMAL.replace("enabled=true", "")).unwrap().enabled);
        assert!(!Settings::parse(&MINIMAL.replace("enabled=true", "enabled=1")).unwrap().enabled);
    }

    #[test]
    fn mistakes_are_refused() {
        for bad in ["slots=0", "slots=21", "rate_kbit=1", "channels=0", "channel_mib=1", "relay_blocklist=0x12", "announce=true", "nonsense"] {
            assert!(Settings::parse(&format!("{MINIMAL}{bad}\n")).is_err(), "{bad}");
        }
        assert!(Settings::parse(&MINIMAL.replace("https://", "http://")).is_err());
        assert!(Settings::parse(&MINIMAL.replace("safe=0x", "safe=0xzz")).is_err());
        assert!(Settings::parse(&MINIMAL.replace("safe=0x", "#")).is_err(), "a module without its Safe");
    }

    #[test]
    fn the_apps_own_node_needs_no_safe_in_the_file() {
        let s = Settings::parse("enabled=true\nblokli_url=https://blokli.example.org\nnode_dir=/data/node\n").unwrap();
        assert_eq!((s.safe, s.node_dir), (None, Some("/data/node".into())));
    }
}
