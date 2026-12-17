#!/bin/bash
# Builds the exit mode's library (experimental; rust/gnosis_vpn-exit-node) from a hoprd checkout at HOPRD_REV.
# Usage: scripts/do-build/exit.sh test | linux | android
#   test     the crates' unit tests                    linux    the test binary -> $WORK/out/gvpn-exit
#   android  libgvpnexit.so for ABIS -> app/src/main/jniLibs/<abi>/
# Runs on this machine (6 cores, 10 GB of memory: about 10 min the first time) or on a build droplet.
# Env: WORK (~/.cache/gvpndroid-exit), ABIS ("x86_64"; "arm64-v8a x86_64"), ANDROID_NDK_HOME, OUT (the jniLibs folder)
set -euo pipefail
HOPRD_REPO=https://github.com/hoprnet/hoprd HOPRD_REV=36b9c3396f8983f611b6b7b9cdb2c022b845c675   # 5.0.9
FORWARDER=hopr-session-server-forwarder-0.9.0
cd "$(dirname "$0")/../.."; R=$PWD
WORK=${WORK:-$HOME/.cache/gvpndroid-exit}; ABIS=${ABIS:-x86_64}; OUT=${OUT:-$R/app/src/main/jniLibs}
S=$WORK/hoprd; mkdir -p "$WORK/out"
# not a clone: the folder may already hold a restored target/ (the release workflow's cache)
[ -d "$S/.git" ] || { git init -q "$S"; git -C "$S" remote add origin "$HOPRD_REPO"; }
git -C "$S" cat-file -e "$HOPRD_REV^{commit}" 2>/dev/null || git -C "$S" fetch -q origin
git -C "$S" checkout -q -f "$HOPRD_REV"
# our crates and the adapted forwarder, new each time; the build cache in target/ stays
rm -rf "$S"/gnosis_vpn-exit-{net,node} "$S/forwarder"
cp -r rust/gnosis_vpn-exit-net rust/gnosis_vpn-exit-node "$S/"
rm -rf "$S/gnosis_vpn-exit-net/target"; sed -i '/^\[workspace\]$/d' "$S/gnosis_vpn-exit-net/Cargo.toml"
[ -f "$WORK/$FORWARDER.crate" ] || curl -sSfLo "$WORK/$FORWARDER.crate" "https://static.crates.io/crates/${FORWARDER%-*}/$FORWARDER.crate"
# the checksum hoprd's own Cargo.lock has for it
sum=$(awk -v n="\"${FORWARDER%-*}\"" '$1=="name"{f=($3==n)} f&&$1=="checksum"{gsub(/"/,"",$3);print $3}' "$S/Cargo.lock")
echo "$sum  $WORK/$FORWARDER.crate" | sha256sum -c --quiet
tar xzf "$WORK/$FORWARDER.crate" -C "$WORK"; mv "$WORK/$FORWARDER" "$S/forwarder"
patch -s -d "$S/forwarder" -p1 < rust/patches/0002-exit-forwarder-local-targets.patch
sed -i 's/^members = \[.*/members = ["hoprd", "rest-api", "gnosis_vpn-exit-net", "gnosis_vpn-exit-node"]\nexclude = ["forwarder"]/' "$S/Cargo.toml"
printf '\n[patch.crates-io]\nhopr-session-server-forwarder = { path = "forwarder" }\n' >> "$S/Cargo.toml"
cp rust/exit-Cargo.lock "$S/Cargo.lock" 2>/dev/null || echo "no rust/exit-Cargo.lock yet: resolving"
cd "$S"
export CARGO_PROFILE_RELEASE_LTO=false CARGO_PROFILE_RELEASE_CODEGEN_UNITS=16 CARGO_PROFILE_RELEASE_STRIP=${STRIP:-true}
# hoprd's release profile aborts on a panic: the process ends, says where in status.json, and Android starts it again
case ${1:?test, linux or android} in
test)
    # the two log events the ledger reads the revenue from (gnosis_vpn-exit-node/src/ledger.rs)
    cargo fetch ${LOCKED---locked} -q
    h=${CARGO_HOME:-$HOME/.cargo}
    has() { grep -rqF "$@" || { echo "error: no log event $1 in this hoprd: the exit's revenue would stay 0, see ledger.rs" >&2; exit 1; }; }
    has '"swept a Curvy PIX allocation"' "$h"/registry/src/*/hopr-strategy-13.0.0/src/pix/pools/curvy/mod.rs
    has '"ssa deposit confirmed"' "$h"/git/checkouts/hoprnet-*/e884807/transport/session/src/manager.rs
    cargo test ${LOCKED---locked} --release -p gnosis_vpn-exit-net -p gnosis_vpn-exit-node ;;
linux) cargo build ${LOCKED---locked} --release -p gnosis_vpn-exit-node --bin gvpn-exit; cp target/release/gvpn-exit "$WORK/out/" ;;
android)
    rustup target add x86_64-linux-android aarch64-linux-android >/dev/null 2>&1   # for the toolchain hoprd pins
    t=""; for a in $ABIS; do t="$t -t $a"; done
    # shellcheck disable=SC2086
    cargo ndk $t -P 26 -o "$WORK/out" build ${LOCKED---locked} --release -p gnosis_vpn-exit-node --lib
    for a in $ABIS; do mkdir -p "$OUT/$a"; cp "$WORK/out/$a/libgvpnexit.so" "$OUT/$a/"; ls -l "$OUT/$a/libgvpnexit.so"; done ;;
esac
