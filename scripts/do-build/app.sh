#!/bin/bash
# Build, lint and unit-test the app (Gradle) on a throwaway DigitalOcean droplet instead of this
# machine, then copy the APK and reports back and delete the droplet on every exit path.
# A deadline (systemd user timer, 1 h by default) deletes the droplet even if this script dies.
# Usage: scripts/do-build/app.sh [GRADLE TASKS...]   (default: assembleDebug lintDebug testDebugUnitTest)
# Env: SIZE (s-8vcpu-16gb, $0.143/h), REGION (fra1), DEADLINE_S (3600)
# Uploads: the working tree without build output, VCS data, session notes or secret-looking files;
# the log relay's topic and PUBLIC key only; and ~/.android/debug.keystore, deliberately: it signs
# the debug APK, and only an APK with the same signature updates the installed app in place (and
# keeps its node identity). The droplet is deleted afterwards; never use this for a release key.
# Results: app/build/outputs/apk/debug/app-debug.apk (checked with scripts/check-apk.sh),
#          app/build/remote/{test-results,reports}, app/build/remote/build.log
set -euo pipefail
cd "$(dirname "$0")/../.."
. scripts/do-build/lib.sh
REPO=$(pwd)
DO_TOKEN_FILE=$(token_file); export DO_TOKEN_FILE   # one token file for create, teardown and the deadline
SIZE=${SIZE:-s-8vcpu-16gb}; REGION=${REGION:-fra1}; DEADLINE_S=${DEADLINE_S:-3600}
DEADLINE=${DEADLINE:-$(deadline_script)}
[ -f "$DEADLINE" ] || { echo "no deadline script found (the ephemeral-cloud-run plugin): not renting a droplet without one" >&2; exit 1; }
TASKS=${*:-assembleDebug lintDebug testDebugUnitTest}
ST=$HOME/.local/state/gvpndroid-do; mkdir -p "$ST"; chmod 700 "$ST"
NAME=gvpndroid-app-$(date +%s)
W=$ST/$NAME; mkdir -p "$W"; chmod 700 "$W"     # under /home: /tmp is a small tmpfs here
[ -f "$ST/id_ed25519" ] || ssh-keygen -q -t ed25519 -N '' -C gvpndroid-build -f "$ST/id_ed25519"
t0=$(date +%s); t=$t0
step() { n=$(date +%s); echo "STEP $1 $((n - t))"; t=$n; }
id=""; cpid=""; creating=""; armed=""
teardown() {
    rc=$?
    trap '' INT TERM HUP   # a second Ctrl-C must not cut the recovery or the delete short
    # Interrupted while the create ran: its droplet may exist without an id here.
    if [ -z "$id" ] && [ -n "$creating" ]; then id=$(recover_id "$W/create" "$cpid" "$NAME"); fi
    if [ -n "$id" ]; then
        if python3 -I scripts/do-build/droplet.py delete "$id"; then
            python3 "$DEADLINE" cancel "$NAME" >/dev/null 2>&1 || true
        else
            if [ -n "$armed" ]; then echo "!!! droplet $id NOT verified deleted; its deadline stays armed. Check https://cloud.digitalocean.com/droplets !!!" >&2
            else echo "!!! droplet $id NOT verified deleted and NO deadline is armed for it: delete it by hand at https://cloud.digitalocean.com/droplets !!!" >&2; fi
        fi
        echo "STEP lifetime $(( $(date +%s) - t0 ))"
    fi
    rm -f "$W/src.tgz"
    exit $rc
}
trap teardown EXIT
trap 'exit 130' INT TERM HUP

creating=1   # from here on teardown recovers a droplet whose id it does not know yet
python3 -I scripts/do-build/droplet.py create "$NAME" "$SIZE" "$REGION" "$ST/id_ed25519.pub" > "$W/create" &
cpid=$!
id=$(await_id "$W/create" $cpid)   # as long as the create runs: a late id still gets a deadline
[ -n "$id" ] || { wait $cpid || true; creating=""; echo "droplet creation failed" >&2; exit 1; }   # create looked it up by name already
python3 "$DEADLINE" start "$NAME" "$DEADLINE_S" -- env "DO_TOKEN_FILE=$DO_TOKEN_FILE" python3 -I "$REPO/scripts/do-build/droplet.py" delete "$id"
armed=1
wait $cpid
ip=$(sed -n 2p "$W/create" | cut -d' ' -f1)
echo "droplet $id at $ip ($SIZE, \$$(sed -n 2p "$W/create" | cut -d' ' -f2)/h)"
step create

SSH_OPTS=(-i "$ST/id_ed25519" -o StrictHostKeyChecking=accept-new -o "UserKnownHostsFile=$W/known_hosts"
          -o BatchMode=yes -o ConnectTimeout=5 -o ServerAliveInterval=30)
ssh_() { ssh "${SSH_OPTS[@]}" "root@$ip" "$@"; }
for _ in $(seq 1 60); do ssh_ true 2>/dev/null && break; sleep 2; done
step ssh

tar -C "$REPO" -czf "$W/src.tgz" --exclude=./build --exclude=./app/build --exclude=.gradle --exclude=.kotlin \
    --exclude=.git --exclude=.claude --exclude=local.properties --exclude='*.conf' --exclude='*.key' \
    --exclude=.session-brief.md --exclude=.start-session.sh \
    --exclude='*.keystore' --exclude='*.jks' --exclude='rust/*/target' .
ssh_ 'mkdir -p /root/src /root/.android /root/relay && chmod 700 /root/relay'
ssh_ 'tar -C /root/src -xzf -' < "$W/src.tgz"
ssh_ 'cat > /root/.android/debug.keystore' < "$HOME/.android/debug.keystore"
for f in ntfy-topic log-x25519.pub; do   # DEBUG ONLY log relay: topic and public key, never the private key
    [ -f "$HOME/.config/gvpndroid-secrets/$f" ] && ssh_ "cat > /root/relay/$f" < "$HOME/.config/gvpndroid-secrets/$f"
done
step upload

ssh_ 'bash -s' > "$W/setup.log" 2>&1 <<'EOF'
set -e
export DEBIAN_FRONTEND=noninteractive NEEDRESTART_SUSPEND=1
cloud-init status --wait >/dev/null 2>&1 || true
apt-get update -qq && apt-get install -y -qq openjdk-17-jdk-headless unzip >/dev/null
mkdir -p /opt/sdk/cmdline-tools && cd /tmp
curl -fsSLo clt.zip https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip
unzip -q clt.zip -d /opt/sdk/cmdline-tools && mv /opt/sdk/cmdline-tools/cmdline-tools /opt/sdk/cmdline-tools/latest
yes | /opt/sdk/cmdline-tools/latest/bin/sdkmanager --sdk_root=/opt/sdk --licenses >/dev/null
/opt/sdk/cmdline-tools/latest/bin/sdkmanager --sdk_root=/opt/sdk "platforms;android-35" "build-tools;35.0.0" "build-tools;34.0.0" >/dev/null
echo SETUP-DONE
EOF
grep -q SETUP-DONE "$W/setup.log" || { tail -20 "$W/setup.log"; exit 1; }
step setup

# Detached on the droplet so a dropped SSH connection does not kill the build.
ssh_ "cd /root/src && nohup bash -c 'ANDROID_HOME=/opt/sdk GVPNDROID_SECRETS=/root/relay ./gradlew --no-daemon $TASKS; echo JOB-EXIT \$?' > /root/build.log 2>&1 &"
# Bounded: stop before the deadline deletes the droplet, or when it stops answering.
await_job $(( t0 + DEADLINE_S - 300 ))
mkdir -p app/build/remote
ssh_ 'cat /root/build.log' > app/build/remote/build.log
grep -E 'BUILD|^e: |FAILED|JOB-EXIT|tests completed' app/build/remote/build.log | tail -8
step build

fetch_app_results "$W"
step download
grep -q '^JOB-EXIT 0' app/build/remote/build.log
if [ -f app/build/outputs/apk/debug/app-debug.apk ]; then scripts/check-apk.sh; fi
