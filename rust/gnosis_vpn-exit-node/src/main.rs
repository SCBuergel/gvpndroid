//! The exit on Linux, the same code as in the app: `gvpn-exit HOME PROVING_FILES`. For tests.

fn main() -> anyhow::Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(tracing_subscriber::EnvFilter::try_from_default_env().unwrap_or_else(|_| "info".into()))
        .init();
    let args: Vec<_> = std::env::args_os().skip(1).map(std::path::PathBuf::from).collect();
    let [home, proving_files] = &args[..] else { anyhow::bail!("usage: gvpn-exit HOME PROVING_FILES") };
    gvpnexit::run(home, proving_files)
}
