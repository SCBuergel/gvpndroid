//! The exit on Linux, the same code as in the app: `gvpn-exit HOME PROVING_FILES`. For tests.

fn main() -> anyhow::Result<()> {
    use tracing_subscriber::prelude::*;
    let filter = tracing_subscriber::EnvFilter::try_from_default_env().unwrap_or_else(|_| "info".into());
    tracing_subscriber::registry()
        .with(tracing_subscriber::fmt::layer().with_filter(filter))
        .with(gvpnexit::Revenue.with_filter(gvpnexit::revenue_filter()))
        .init();
    let args: Vec<_> = std::env::args_os().skip(1).map(std::path::PathBuf::from).collect();
    let [home, proving_files] = &args[..] else { anyhow::bail!("usage: gvpn-exit HOME PROVING_FILES") };
    gvpnexit::run(home, proving_files)
}
