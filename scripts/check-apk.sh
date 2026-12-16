#!/bin/sh
# Smoke-check the built debug APK: native libs (ARM + x86_64), the Gnosis core and data files,
# 16 KB alignment, permissions, no secrets.
# Usage: scripts/check-apk.sh [APK]
set -eu
cd "$(dirname "$0")/.."
. "$HOME/android/env.sh"
apk=${1:-app/build/outputs/apk/debug/app-debug.apk}
bt="$ANDROID_HOME/build-tools/35.0.0"
fail=0
err() { echo "FAIL: $*" >&2; fail=1; }

[ -s "$apk" ] || { echo "FAIL: no APK at $apk" >&2; exit 1; }
listing=$(unzip -l "$apk")
abis="arm64-v8a armeabi-v7a x86_64"; [ "${PHONE_ONLY:-0}" = 1 ] && abis="arm64-v8a armeabi-v7a"
for abi in $abis; do
    echo "$listing" | grep -q "lib/$abi/libwg-go.so" || err "lib/$abi/libwg-go.so missing"
done
# x86_64 is for redroid (debug builds); 32-bit x86 has no use here.
echo "$listing" | grep -qE 'lib/x86/' && err "32-bit x86 libraries present (abiFilters not applied)"
echo "$listing" | grep -qiE '\.(conf|key)$' && err "a .conf or .key file is packaged"
"$bt/zipalign" -c -P 16 4 "$apk" || err "not 16 KB zip-aligned"

# The Gnosis backend: the Rust core per ABI and the data files (both gitignored local inputs, so
# a build without them must fail here, not on the phone). GNOSIS=0 for a WireGuard-only APK.
if [ "${GNOSIS:-1}" = 1 ]; then
    gabis="arm64-v8a x86_64"; [ "${PHONE_ONLY:-0}" = 1 ] && gabis="arm64-v8a"
    for abi in $gabis; do
        echo "$listing" | grep -q "lib/$abi/libgnosisvpn.so" || err "lib/$abi/libgnosisvpn.so missing (scripts/do-build/run.sh)"
    done
    for f in config.toml gnosis.properties geoip.mmdb curvy-zk/verifyPixAggregationBound_2_9_30-final.zkey curvy-zk/pix-aggregation-bound-2-9-30.signet.zst; do
        echo "$listing" | grep -q "assets/gnosis/$f" || err "assets/gnosis/$f missing (scripts/gnosis-assets.sh)"
    done
fi

# Classes the QR scanner needs at runtime but does not declare (crashed 0.2.1 when missing).
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
unzip -q -o "$apk" 'classes*.dex' -d "$tmp"
# Match class definitions (dexdump), not references: zxing's own code references them anyway.
defined=$(for d in "$tmp"/classes*.dex; do "$bt/dexdump" "$d" 2>/dev/null; done | grep "Class descriptor")
for c in androidx/core/content/ContextCompat androidx/core/app/ActivityCompat; do
    echo "$defined" | grep -qF "'L$c;'" || err "class $c not defined in the APK"
done

# DEBUG ONLY (remove with the log relay): a debug build made where the relay's topic exists must
# carry the relay and its splash notice; one without the topic must not show the notice.
# grep -f reads the topic from its file, so it never appears on a command line.
topicf=${GVPNDROID_SECRETS:-$HOME/.config/gvpndroid-secrets}/ntfy-topic
if [ -f "$topicf" ] && [ "${RELAY:-1}" = 1 ]; then
    grep -qaF -f "$topicf" "$tmp"/classes*.dex || err "debug log relay: topic not built in"
    echo "$defined" | grep -qF "'Lorg/gnosisvpn/stub/DebugLogRelayCore;'" || err "debug log relay: DebugLogRelayCore missing"
    echo "$listing" | grep -q 'splash_debug_notice.png' || err "debug log relay: splash notice missing"
elif echo "$listing" | grep -q 'splash_debug_notice.png'; then
    err "splash notice about the log relay, but the relay is not built in"
fi
# RELAY=0 (the release workflow's no-logging APK, built with -PnoRelay): none of the relay's code,
# its crypto library or its topic may be in the APK.
if [ "${RELAY:-1}" = 0 ]; then
    echo "$defined" | grep -qF "'Lorg/gnosisvpn/stub/DebugLogRelayCore;'" && err "no-logging APK: DebugLogRelayCore is built in"
    echo "$defined" | grep -q "'Lorg/bouncycastle/" && err "no-logging APK: the relay's crypto library is built in"
    grep -qa 'ntfy.sh' "$tmp"/classes*.dex && err "no-logging APK: ntfy.sh is referenced"
    if [ -f "$topicf" ]; then grep -qaF -f "$topicf" "$tmp"/classes*.dex && err "no-logging APK: the relay topic is built in"; fi
fi

# A build with exit mode says so in its version, and one that says so has it (owner rule, 2026-12-16).
version=$("$bt/aapt2" dump badging "$apk" | sed -n "s/^package:.* versionName='\([^']*\)'.*/\1/p")
exit_files() { echo "$listing" | grep -cE "$1" || true; }
case "$version" in
*-dgen)
    [ "$(exit_files 'assets/gnosis-exit/proving/.*(zkey|zst)')" = 2 ] || err "version $version, but the exit's proving files are missing"
    for abi in $(echo "$listing" | sed -n 's#.*lib/\([^/]*\)/libgnosisvpn\.so.*#\1#p'); do
        [ "$(exit_files "lib/$abi/libgvpnexit\.so")" = 1 ] || err "version $version, but the exit's library for $abi is missing"
    done ;;
*) [ "$(exit_files 'libgvpnexit\.so|assets/gnosis-exit')" = 0 ] || err "exit mode is built in, but the version does not say -dgen (remove jniLibs/*/libgvpnexit.so and assets/gnosis-exit)" ;;
esac

perms=$("$bt/aapt2" dump permissions "$apk")
for p in INTERNET ACCESS_NETWORK_STATE FOREGROUND_SERVICE FOREGROUND_SERVICE_SPECIAL_USE POST_NOTIFICATIONS CAMERA; do
    echo "$perms" | grep -q "android.permission.$p'" || err "permission $p missing"
done

[ "$fail" = 0 ] && echo "APK check ok: $apk ($(du -k "$apk" | cut -f1) KB, sha256 $(sha256sum "$apk" | cut -c1-16)...)"
exit "$fail"
