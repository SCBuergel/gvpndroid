# AGENTS.md: maintaining and developing gvpndroid

Guide for coding agents and maintainers. `README.md` is the human introduction; keep it in
sync when behaviour it describes changes, but put implementation detail here.

## Hard rules

- **Real core only.** The APK has no demo engine or demo controls. Every value on screen is what
  the core reports, and what it doesn't report isn't shown. Fakes belong in `app/src/test`
  only; `DemoEngine` exists only there.
- **No secrets in the repo, in commits or on command lines.** WireGuard configs, keys, the ntfy
  topic and the log keys live in `~/.config/gvpndroid-secrets/` (mode 600). `.gitignore` blocks
  `*.conf`, `*.key`, `*.keystore` and `*.jks`, and `scripts/check-apk.sh` rejects secrets in
  the APK. Never print key material.
- **Funds are real.** The node identity controls a Safe with wxHOPR on Gnosis Chain. Never
  delete or overwrite `no_backup/gnosis/`. Back up the identity before funding. Never move
  funds or redeem funding codes without the owner's explicit approval of the exact amount, and
  never write funding codes into files.
- **The debug log relay must never reach release builds**, and it sends only sealed
  (encrypted) parts. Keep the `DEBUG ONLY` blocks intact; see [Debug log relay](#debug-log-relay).
- **Rented machines are always deleted.** Every DigitalOcean script deletes its droplet on every
  exit path and arms a deletion deadline first. Don't weaken that, and verify that the droplet
  is gone after a run.
- **Push only when asked.** `origin` is `git@github.com:SCBuergel/gvpndroid.git`; local `ui` is
  pushed as `main`.
- **Versions stay at 0.0.x** until the owner says otherwise (owner decision, 2026-11-19).
  `versionName` is `0.0.N`; `versionCode` only ever rises (an update must install over the
  previous build), so it does not follow the name. `VersionPolicyTest` and the release workflow
  both enforce the 0.0.x rule.

## Tests: what to run

| What changed | Run |
|---|---|
| Anything (the gate) | `. ~/android/env.sh && ./gradlew --no-daemon --max-workers=1 testDebugUnitTest lintDebug` |
| A full build with the APK check | `scripts/build.sh` (assembleDebug, lint, unit tests, `scripts/check-apk.sh`) |
| Anything under `rust/` | `scripts/do-build/run.sh` on a droplet: the contract tests (`cargo test -p gnosis_vpn-android`), then the core build |
| The droplet-id wait in `scripts/do-build/lib.sh` | `scripts/do-build/test-await-id.sh` (about 35 s, manual) |
| VPN behaviour end to end | redroid, see [Testing in redroid](#testing-in-redroid) |
| Lifecycle on a phone (network loss, Doze, process kill, background kill) | `scripts/gnosis-emulator.sh resilience` on a real emulator (a DO droplet with KVM; it pays the exit about 3 times) |

- **Rust is not in the local gate.** The gate never compiles the Rust crate; its tests need the
  full upstream workspace, which is too heavy for this machine. Run `run.sh` before merging Rust
  changes, and after every change under `rust/`, because the libraries in `jniLibs/` are not
  tracked.
- **Test inputs:** the unit tests also run the scripts' regression tests:
  - `scripts/test_r6_1_relay_attachment.py` and `scripts/test_r6_2_relay_follow.py`;
  - `scripts/do-build/test-await-job.sh`;
  - the R7_* script tests.

  `rust/gnosis_vpn-android/tests/protocol.json`, the patch and `scripts/` are declared as test
  inputs in `app/build.gradle.kts`. So are `app/src/main` and `app/src/debugRelay`. A test that reads any other file must declare it
  there, or Gradle reports the tests up to date and skips them (`R7_12TestInputsTest` checks
  this).
- **Test naming:** regression tests are named after their finding, for example
  `R2_4StartRetryTest.kt`, one file per finding.
- **Contract tests:**
  - `GnosisLiveDataTest` checks the parsers against client 9c5464d's IPC v11 types;
  - `GnosisEngineTest` drives the engine over a fake tunnel;
  - `EngineTest` keeps the shared state machine on the UI prototype's rules.

## Memory limits

Build only through `scripts/build.sh`, or through Gradle with the flags above. The script:
- refuses to start with less than 2200 MB available, or while another build holds
  `~/android/.build.lock`;
- runs Gradle without a daemon, with one worker and a 1.5 GB heap (`gradle.properties`);
- caps the build with a systemd scope at 2300 MB, so an overshoot kills the build and not
  other processes.

A full build peaks at about 1.7 GB resident. Don't run a Gradle build and redroid together on a
low-memory machine. If local memory is short, build on a droplet (`scripts/do-build/app.sh`)
instead of waiting.

## Architecture

### Tunnel interface

The UI talks to one interface, `Tunnel` (`app/src/main/java/org/gnosisvpn/stub/Tunnel.kt`):
- **Core members:** connect, disconnect, state, stats and listeners.
- **Optional capabilities**, with "unsupported" defaults: locations, the selected location,
  `selectLocation`, the funding request, the log level and `shutdown`.

The UI never needs to know which backend it talks to.

- **`GnosisTunnel.kt`: the Gnosis backend.**
  - It starts the core with the app and polls its status (locations, funding needs).
  - It answers the core's tun requests and keeps the tun across reconnects and location
    switches, so no traffic leaves outside the VPN (one exception: a restart of the app's process, below).
  - `shutdown` stops the core.
  - The helper classes `ConnectIntent`, `TunnelSequence`, `TunSlot`, `StartRetry`, `CoreExit`,
    `StuckConnect`, `DeadCore`, `TunFailure` and `TunnelCommand` hold its ordering rules. These rules cover connect during
    a disconnect, a switch racing a disconnect, refusing a tun request after a stop, and
    bounded core restarts. Change them together with their R*-tests.
- **`GnosisProtocol.kt`: the JSON contract with the core** (commands, status parsing). It is
  pure code, unit tested against `rust/gnosis_vpn-android/tests/protocol.json`, the fixture the
  Rust side is tested against too.
- **`GnosisNative.kt`:** the JNI functions of `libgnosisvpn.so`.
- **`GnosisVpnService.kt`:** the Gnosis backend's VpnService. It builds the tun and handles the
  Always-on start.
- **`GnosisSetup.kt`:** "Use Gnosis VPN" copies the bundled data files to app storage and
  writes the device settings. "Export identity" saves the node key file through the system file
  picker.
- **`WireGuardTunnel.kt`, `ConfigStore.kt`:** the WireGuard backend and its QR-imported config.
- **`TunnelService.kt`:** the foreground service with its notification and Disconnect action.
  It decides whether to stop from the tunnel's current state, not from a posted event.
- **`App.kt`:** picks the backend and enables exactly one of the two VpnServices, so Always-on
  VPN starts the backend in use.
- **`IdleCore.kt`:** stops the Gnosis core (`GnosisTunnel.stopIdle`) 30 s after the app left the
  screen with no VPN wanted, and starts it again (`prestart`) when an activity starts (R10-1).
  Android 15+ blocks the network of a background app that has no foreground service
  (netpolicy `APP_BACKGROUND`, sends fail with EPERM); a core left running then saw every peer
  go silent and tried to close channels after 3 strategy ticks (Android 17 emulator,
  2026-12-04). While connected, `TunnelService` is a foreground service and the block does not
  apply. `stopIdle` keeps the tunnel's state, and the event loop ignores the stopped core's exit.
- **`ExitReasons.kt`:** on start, `App` logs how earlier processes ended (Android's
  ApplicationExitInfo: low memory, swiped away, native crash with its abort message), each once.
  A killed process leaves no crash file.
- **`LogBuffer.kt`, `LogLevel.kt`:** the on-screen log, which includes the core's lines because
  a phone has no logcat to read them from. Levels are normal, verbose, paths (verbose plus the path planner) and debug.
- **`MainActivity.kt`:** the original stub screen, now Settings → Developer screen. It has the
  backend switch, Gnosis setup, identity export, the log level, "Send logs now" (debug relay,
  `DebugLogRelay.sendNow`), the lab-exit toggle, the funding QR code and the raw log.
- **`LabExits.kt`:** the developer toggle that pins the vpn-lab's unannounced exits into
  `gnosis.toml` as `[destinations.lab*]` (1 hop, a name, nothing else: no relay allowlist), in a
  marked block it can remove again, then restarts the core. `GnosisSetup.enable` re-applies it.
  The exits are temporary; drop them from `EXITS` once the lab machines are gone. `EXITS` is empty
  now: the toggle is hidden, and every core start removes a lab block an earlier version wrote.

A fresh install sets up the Gnosis backend by itself, using the data files from the APK. A
WireGuard choice on the developer screen is kept across restarts. The Gnosis backend is used
when `no_backup/gnosis.properties` exists in the app's private storage.

### UI (`app/src/main/java/org/gnosisvpn/stub/ui/`)

The UI implements the design of a separate HTML prototype (`~/mobile-UI`, not in this repo) on
top of the real core.

- **`Engine.kt`: the UI's state machine**, ported from the prototype's `engine.js`. It covers
  navigation, sheets, messages, notification rules and route grades. The UI reads its fields
  and calls `act(name, args)`. Every change bumps `rev`, which recomposes the UI from the root;
  for that reason strong skipping is off in `app/build.gradle.kts`.
- **`GnosisEngine.kt`: the engine the app runs**, fed from `Tunnel`. It handles:
  - **Start-up:** the funding gate (run mode `preparing_safe`: the funding site, and the node
    address as a QR code with a GnosisScan link), then the core's real start-up stages, or the
    failure page.
  - **Exits:** the core's destinations with route health, quick-check latency, slots and load.
    Route health is the core's quality score (`quality.score`, 0-100 on one absolute scale from the
    path, the round trip, the last session's speed and the exit's load), graded into bars as
    gnosis_vpn-app's `barsFor()` does: 80, 60 and 40. A running quick check is `quick_probing_since`.
  - **The session:** connect phases, connected, reconnecting and stalls. A core `stall` is a
    suspicion it probes with pings, so it stays Connected; only the core's `reconnecting` is shown
    as Reconnecting, and the session's time runs on through it (R8-2). An unanswered gateway ping
    (`tunnel_unverified`) is not shown while paying (the exit answers only after it sees the deposit),
    and a wait for the exit to see a sent payment gets its own hint after 90 s, since the core
    reports no issue then (R9-1, R9-2). It also tracks the
    data bought for the session (PIX chunks of 660 MB): data left, renewals, pending or failed
    payments, and an exit that went away. The core renews by itself, so there is no Auto-renew
    switch.
  - **The wallet:** `balance` every 20 s. It shows the core's data figure
    (`exit_traffic.total_bytes_at_pix_price`: all wxHOPR, channels included, less the Activation Fee,
    which buys no data), or without one the Safe's wxHOPR at the configured `price_per_byte`, the node's xDAI, and the core's low and empty levels. A rise in the
    balance is "Payment received". The funding gate's "node is funded" note fires only when the
    core itself reports leaving the funding step.
  - **Live traffic and Lockdown:** live traffic comes from WireGuard's counters (`nerd_stats`),
    and Lockdown is shown as Android reports it.
- **`Moments.kt`:** the main screen's messages, the screen codes and the ongoing notification.
- **`Home.kt`, `Pages.kt`, `Sheets.kt`:** the screens. **`Graphics.kt`:** the animations.
- **`Theme.kt`:** the light and dark color roles and the type. The colors are the brand's, the launcher
  icon's navy #1A1751 and pink #FF4288 (owner decision 2026-12-16): pink for the one main action, the route
  and the traffic, with navy on it; navy (light) or lavender (dark) for the other buttons; green only for
  "connected" and "good". `BrandColorsTest` checks the contrasts. The owl in `ic_launcher_fg.xml` and
  `ic_owl.xml` (notifications, Quick Settings tile) is the logo's path, `LogoPaths.P2`. The fonts in `res/font` are
  Inter, JetBrains Mono and Doto from google/fonts, under the SIL OFL 1.1.
- **`Platform.kt`:** notifications with actions (balance low or empty, payment received,
  internet pauses soon, exit went offline), the Quick Settings tile, and the debug-only adb
  hook.
  - Notification actions that need a screen go through the activity. Android 12+ blocks
    activity starts from receivers and from backgrounded activities.
  - The ongoing VPN notification belongs to `TunnelService`, with the app's text and actions.

Lockdown is Android's Always-on VPN with "Block connections without VPN". The app can't set it,
so every Lockdown control opens `Settings.ACTION_VPN_SETTINGS` and reads the state on return.

Debug builds (whose receiver needs adb's DUMP permission) can open pages directly:

```sh
adb shell am broadcast -n org.gnosisvpn.stub.debug/org.gnosisvpn.stub.ui.DebugActReceiver --es a go --es v settings
adb logcat -s GnosisUi    # "screen F2 Auto: Current Best Location", "notify u4 ..."
```

### Rust core and bridge

- **`rust/gnosis_vpn-android/`: the JNI bridge crate.** It is built as `libgnosisvpn.so` inside
  a gnosis_vpn-client checkout (`CLIENT_REPO` and `CLIENT_REV` in `scripts/do-build/run.sh`)
  with `rust/patches/0001-android-target.patch` applied. It plays the part of the
  desktop root process:
  - the tun comes from `GnosisVpnService`;
  - the system kill switch is Android's Always-on VPN;
  - the in-tunnel ping and the killswitch's tunnel stages act on the core's own pump
    (`wg_tunnel::tap`, from the patch), because the app is excluded from its own VPN and has no
    packet filter.

  Tun file descriptors go only to the core that asked for one. Descriptors no core took are
  closed when the tun is closed for good (`dropQueuedTuns`), and the core's receive gives up
  after 5 s.
- **The patch:**
  - It adds Android support: the `cfg` lines for `target_os = "android"`, and
    `killswitch/android.rs` (no-op policies).
  - It adds `gnosis_vpn-lib/src/wg_tunnel/tap.rs`, which wraps the pump's tun reader and writer
    on Android (`connection/up/runner.rs`, step 7). `tap::ping` injects ICMP echo requests to the
    WireGuard gateway into the pump and takes the replies out before they reach Android.
    `tap::set_access` applies the killswitch stages: while `GatewayOnly`, packets from Android to
    anyone but the gateway are dropped. The bridge routes the core's `Ping` and
    `KillswitchLockdown` requests to them.
  - It turns the relayer side-car off on Android (`Hopr::open_relayer_sidecar` returns none,
    the PIX pool gets no `relayer_via`, and `pix_deposits_held` never holds deposits): the app is
    excluded from its own VPN, so it reaches the Curvy relayer directly. On 2026-11-28 the
    production exits accepted the side-car session but returned nothing through it (the client
    sent its TLS hello, 0 bytes came back; GVPN-LT-1, GVPN-FRA-1, Bonnie Prince Charlie), so every
    payment through it failed and the exit kept holding traffic.
  - It makes `Core::start` shut the node down on every return, because in the app no process
    exit does that.
  - Its `Cargo.lock` adds the bridge crate's entry, and nothing else (`build-remote.sh` builds `--locked`).
- **The client commit (since 0.0.15-dgen):** upstream gnosis/gnosis_vpn-client main `9c5464d` (v1.5.1
  plus docs, 2026-12-18, IPC v11), with no fork commits; the gnosisvpn package is 1.5.0. It contains the fixes we drafted for payment
  stalls in their merged form:
  - **The relayer side-car (#1089):** each connect first opens a free session to the Curvy
    relayer through the same exit, and the PIX pool sends its relayer calls there (edgli
    `relayer_via`). Deposits are held until it is open. An exit that refuses the relayer as a
    target fails the attempt (issue `payment_route_unavailable`). Off on Android (the patch).
  - **The payment hold (#1090):** after the pump is up only the gateway gets through; the core
    pings it until the exit answers (phase `awaiting_payment`/`verify_ping`, step `paying`), which
    under strict prepay means it has seen the deposit. Then user traffic is let through. An exit
    without strict prepay answers at once on its free allowance and asks for the payment a few
    seconds later. On Android the ping and the gateway-only stage run through the tap above, so
    the app shows the core's `step` and `issue` and counts the session as connected only from
    `adjust_to_main` on. Since IPC v7 an issue carries a typed reason (`registration_failed`,
    `internal`) and the raw error as `message`; the app words the kind and reason and leaves the
    message to the core's log.
  - **The probe session's SURB balancing and ACK retransmission (#1085).** Don't add
    retransmission to `[connection.bridge] capabilities` in the config: in the lab it starved the
    exit's probe sessions of SURBs and stalled all of the exit's egress for 1 s at a time.

  hopr-strategy has our note-lookup retry since 10.0.0 (hoprnet/hopr-strategy#170); the client is on 12.0.0.

  What the bump from `d43e49f` (0.0.14-dgen) changed for us:
  - **Exits are scored (#1161, #1178).** `route_health.percent_of_best` became `quality` (score, confidence and
    the inputs), present only in the phases that can lead to a connect; the quick check's `checking` state became
    `quick_probing_since`, with the last result kept in `quick_probe`.
  - **The Activation Fee (#1166, #1171)** is wxHOPR that buys no data (`kept_from_data` in the balance and in the
    funding recommendation); the core's data figure already leaves it out. The levels moved with it: `empty` is
    5 GiB of data and less, `low` 10 GiB and less, and the core pays on until the figure is 0 (then it holds
    deposits and the exit stops carrying traffic). So the app takes its balance from the figure, and counts as out of
    data only `empty` with less than a chunk left (`GnosisEngine.outOfData`).
  - **CoW Protocol trades both ways (#1149):** besides the refuel, the core sells node xDAI above 1 xDAI for Safe
    wxHOPR, without the refuel's only-while-connected rule. The bridge turns both off (below), so a node funded
    with xDAI alone does not start in the app.

  What the bump from `82f159b6` (0.0.10) changed for us:
  - **A connect needs a ready probe session (#1145).** The core opens that probe itself after `connect`
    and answers `waiting_to_connect`; meanwhile the connection is `connecting` in step `checking_exit`.
    The app sends no probe command. An exit's route health is one phase (`not_allowed` to `ready`); only
    `not_allowed` and `incompatible` refuse a connect. A full exit is waited for without an issue, so
    `GnosisProtocol.fullExit` says it. The core then forgets such a connect: a slot that frees later doesn't
    start it (upstream bug, 2026-12-15; a probe result moves a waiting connect only when the probe *becomes*
    ready). `StuckConnect` notices the ready exit and sends the connect again (R11-1).
  - **A node may stay cut off after a bad network** (seen once, emulator, 2026-12-16: after 12 min of UDP
    loss and reordering, 10 min of `exit_unreachable` on a clean network; a new process connected in 71 s; not reproduced
    in 3 rounds of the same network without the watchdog, so the evidence for it is thin).
    `DeadCore` watches for 3 min of `exit_unreachable`, `registration_failed` or `peers_unavailable` while
    Android reports working internet. It then sends quick checks to the two best other exits: if one
    answers, only the chosen exit is down and the core keeps its paid session; if none does within 45 s,
    or none has a route (also when the config has one exit only), the core is restarted (R11-2), which
    costs a new chunk. Then it waits 6, 12, 24 and 30 min. The tun
    stays, and these restarts neither count towards `CoreExit.MAX_RESTARTS` nor give up.
  - **A core's end does not always end its node.** After a final connection error the core exits ("restarting connection
    worker process"), which on the desktop ends the process. In the app a task of the old node may live on and keep
    `tickets.redb` locked; every later core then failed with "Database already open" (2026-12-16). `startCore` now checks the
    lock first, and after 30 s the app restarts its process (`CoreStart.kt`, `App.restartProcess`). That is the one case in
    which a core's replacement drops the tun: without Lockdown, traffic goes out unprotected until the service has
    reconnected, and a notification ("VPN interrupted") says so.
  - **The node runs on libp2p 0.57 (#1146)**, with new hoprnet, edgli and neptun revisions.

  What the bump from `1eb6e6ec` (0.0.9) changed for us:
  - **The PIX counters moved** from the connection in `status` to `nerd_stats` (`conn.pix`): bytes
    spent, cost and the time left. `GnosisProtocol.withCounters` merges them into the session.
  - **The WireGuard session opens beside the registration (#1125)**, and a failed registration drops
    it. So the patch holds the PIX deposit on Android until the registration is in
    (`pix_deposits_held`); upstream also waits for the side-car, which Android has none of.
  - **The gas refuel (#867) and the wxHOPR purchase (#1149) are off in the app.** Upstream sells wxHOPR from
    the Safe on CoW Protocol when the node's xDAI is empty, only while connected, so that CoW doesn't see the
    user's address next to the Safe. The app is excluded from its own VPN, so CoW would see it; the bridge sets
    `cowswap.wxhopr2xdai.enabled` and `cowswap.xdai2wxhopr.enabled` to false.
  - **The check for other VPNs (#1134)** is a stub on Android, which runs one VPN at a time.
- **Bumping the client:**
  1. Regenerate the patch against the new commit.
  2. Update `CLIENT_REV`, and `CLIENT_REPO` if the commit is not on gnosis/gnosis_vpn-client.
  3. Update `tests/protocol.json` and the Kotlin parsers together.
  4. Run `run.sh`.
- **Device settings, outside the repo:**
  - `gnosis.properties`: `blokli_url`, `network`, `destination` (an exit address or id) and
    `mode` (`normal` or `bootstrap`, with `destination_normal` / `destination_bootstrap` keeping
    each mode's exit while the other one is used).
  - `gnosis.toml`: the packaged v7 config plus `geoip_db` and `curvy_zk_dir`. Both point at
    `no_backup/gnosis-share/`, whose files come from the official gnosisvpn package via
    `scripts/gnosis-assets.sh UNPACKED_DEB_ROOT`.
  - **After an app update** the first core start copies the new APK's config and data files
    again (`GnosisSetup.refreshIfUpdated`, keyed by `gnosis-share/app-version`, the versionCode
    `enable` last ran under). gnosis.properties and the identity stay.
- **Bootstrap mode (`BootstrapMode.kt`):** the client's `Mode::Bootstrap` uses only the config's
  `[bootstrap]` exits and keeps channels only to its bootstrap relays. On the desktop, root
  restarts the worker on `SetMode`; in the app, Settings → "Bootstrap mode" (shown when the config
  has a `[bootstrap]` section, switchable only while disconnected) saves `mode` and restarts the
  core, and `startCore` takes the mode and applies `Config::in_mode` before `Core::init`.
- **Identity:** the node identity lives in `no_backup/gnosis/`. A new node shows its address as
  a QR code while it waits for funds.

Not covered yet: 32-bit ARM phones get no Rust core (WireGuard only).

## Building

The toolchain lives outside the repo, under `~/android`:
- `jdk`: Temurin JDK 17;
- `sdk`: cmdline-tools, platform-tools, platforms;android-35 and build-tools;35.0.0;
- `env.sh`: sets `JAVA_HOME`, `ANDROID_HOME` and `PATH`.

    scripts/build.sh                             # assembleDebug, lint, unit tests, check-apk.sh
    scripts/build.sh assembleDebug               # only the given Gradle tasks
    scripts/build.sh assembleDebug -PphoneOnly   # ARM-only APK, then PHONE_ONLY=1 scripts/check-apk.sh

The output is `app/build/outputs/apk/debug/app-debug.apk` (package
`org.gnosisvpn.stub.debug`). The debug APK carries wireguard-go for arm64-v8a, armeabi-v7a and
x86_64, so the same file runs on a phone and in redroid. Release builds are ARM only.
`check-apk.sh` requires those three ABIs and rejects 32-bit x86. It also checks native
libraries (including the Rust core), data files, 16 KB alignment, permissions and secrets.

### Rust core on a droplet

    scripts/do-build/run.sh                      # both ABIs, fast profile, about 13 min
    ABIS=arm64-v8a scripts/do-build/run.sh       # phone only
    KEEP=1 scripts/do-build/run.sh               # keep the droplet: rebuild.sh, then down.sh
    scripts/do-build/app.sh                      # the APK on a droplet (~15 min, 1 h deadline)

`run.sh` does the following:
1. It rents a DigitalOcean c-32 droplet (about $1/h).
2. It runs the contract tests. A failing test stops the build; `TESTS=0` skips them.
3. It builds the core and copies the libraries into `app/src/main/jniLibs/`, which is
   gitignored.
4. It deletes the droplet on every exit path.

Several safeguards back up the delete:
- **The deadline:** a deletion deadline is armed as a backstop, 6 h by default (`DEADLINE_S`).
  The owner's standing rule is a 1 h emergency kill, so pass `DEADLINE_S=3600`.
- **Lost create reply:** a create whose reply is lost is found again by name.
- **Interrupted create:** a Ctrl-C during the create recovers the droplet id before teardown.
- **Retries:** DELETE retries on timeouts, 429 and 5xx responses.
- **Kept droplets:** only one droplet may be kept at a time (`~/.local/state/gvpndroid-do/current`).

`droplet.py` reads the token from `$DO_TOKEN_FILE` (default `~/do-api-token`). The
deadline gets the file's path, never the token. `PROFILE=release` uses the client's fat LTO
profile, which takes about 18 min for two ABIs, mostly single-threaded.

## Testing in redroid

This machine has no KVM, so the Android emulator can't run. Instead, redroid runs Android 14
(x86_64) as a Docker container on the host kernel, using its binder and tun. adb reaches it at
the container's own address (`adb -s "$(scripts/emulator.sh serial)"`). Don't also connect to
`localhost:5555`: two transports to one adbd drop each other.

    scripts/emulator.sh start     # start or create the container, wait for boot, adb connect
    scripts/emulator.sh status    # state, memory use, adb
    scripts/emulator.sh stop      # stop it; image and data stay
    scripts/e2e-emulator.sh ~/.config/gvpndroid-secrets/gvpndroid-emu.conf   # WireGuard backend e2e

    scripts/gnosis-emulator.sh setup CONF_DIR SHARE_DIR
    scripts/gnosis-emulator.sh connect
    scripts/gnosis-emulator.sh log
    scripts/gnosis-emulator.sh e2e     # Gnosis backend PASS/FAIL; manual only: each run pays the exit (PIX)

**WireGuard e2e (`e2e-emulator.sh`).**

Setup:
- It installs the debug APK.
- It grants the notification permission and VPN consent without UI (`pm grant`,
  `appops set ... ACTIVATE_VPN allow`).
- It copies the config into the app's `no_backup/tunnel.conf` with `run-as`.
- It taps through the UI with `uiautomator dump` and `input tap`.

Checks, each printed as PASS or FAIL:
- the tunnel is connected and the app's stats show a handshake;
- `dumpsys connectivity` shows a VPN network;
- the default route goes via tun0;
- the public IP, seen from inside Android;
- the HTTP reply arrived through tun0;
- after the process is killed, the system restarts the service and the tunnel;
- the notification's Disconnect action works;
- after Disconnect, the route and the IP return to their pre-connect state.

It stops the container at the end; `KEEP=1` keeps it. `EXPECT_IP` overrides the expected tunnel
IP (default: the config's Endpoint host).

Use a router peer reserved for the container, never the phone's: one key in two places breaks
both. On this LAN the machine already exits through the router's public IP, so the before and
after IP are the same. The tun0 route and byte counters are what prove the tunnel.

Details:
- **Image:** `redroid/redroid:14.0.0-latest`, about 870 MB to download and 2.1 GB on disk.
  Docker's data-root is `/home/user/.build-host/docker`. Android's `/data` is
  `~/android/redroid-data`.
- **Boot and memory:** boot takes about 15 to 25 s. The container uses about 700 to 760 MB and
  is capped at 2 GB. `emulator.sh start` wants 1500 MB available (`FORCE=1` overrides).
- **Binder:** redroid mounts binderfs itself, and the container runs `--privileged`.
- **tun:**
  - `VpnService` opens `/dev/tun`, which redroid lacks (only `/dev/net/tun`), so `establish()`
    fails until the node exists.
  - `emulator.sh start` creates the node and loads the tun module on every start.
- **netd:**
  - It needs the legacy iptables tables and xt modules; without them adb goes offline once the
    tunnel is up.
  - `emulator.sh start` loads them with `sudo modprobe`. They are lost on reboot, so always
    start through the script.
  - `quota2` stays missing, which affects only data-usage alerts.
- **VPN consent:** the consent from `appops` doesn't survive a container restart; the e2e
  scripts set it on every run.
- **Pitfalls:**
  - Reinstalling or force-stopping the app while its VPN is up can break networking until
    `emulator.sh stop`/`start`.
  - Never `adb root` while the VPN is up: adb goes offline.
  - redroid's lmkd floods logcat, so `emulator.sh` stops it.
  - Each `uiautomator dump` costs about 100 file descriptors.
  - On host kernel 6.18, `system_server` leaks Unix-socket fds minutes after boot and then
    restarts about every 2 min. Run e2e tests right after a fresh start.

### Load and stability results (0.0.11, 2026-12-15/16)

Android 14 emulators on DigitalOcean with a Linux 1.4.2 client as the control:
- **The exits cap each client at 10 Mbit/s** (`GVPN_PEER_RATE_KBIT` in gnosis_vpn-exit_os). The app
  reaches it for 30 min without a reconnect, so a test reading of about 10 Mbit/s is the ceiling.
- **An idle connected tunnel moves about 2 GB/h on the wire** and uses 0.46 GB/h of the paid chunk
  (the exit's fill); 10 Mbit/s of download costs about 43 Mbit/s on the wire. Linux is the same.
- **Light traffic suffers most from a bad relay:** the node benches it for 30 s at a time, and a lost
  packet holds back what follows for 3 s (hoprnet `max_frame_timeout`; 256 later frames end it
  sooner, so a busy tunnel hides it). A ping staircase down from 3.1 s is this, not the app.
- **CPU:** about 2 cores at 10 Mbit/s on the emulator, mostly per-packet public-key crypto. Fat LTO
  saves about 10 percent.
- **Test traps:** speed-test hosts answer 429 to a shared exit address; the tun may be `tun1`; a fetch
  between disconnect and connect goes around the VPN, so check `ip route get` first.

## Exit mode (experimental, only in `-dgen` builds)

The phone serves other Gnosis VPN clients instead of being one. It lives on the branch `exit-mode`, not on `main`.

- **Switch:** Settings → Experimental → "Exit mode" writes `enabled=true` into `no_backup/gnosis-exit/exit.properties`
  (`ExitMode.kt`). The first time, `ExitMode.prepare` makes the app's own VPN node the exit (`node_dir`) and copies 100 MB of
  proving files out of the APK. An exit with its own node has `safe`, `module` and `hopr.id`/`hopr.pass` in that folder instead.
  **Turning it on puts real wxHOPR into payment channels** (4 of 512 MiB, about 7.5 wxHOPR each).
- **Never announced** (`announce: false`, refused otherwise): a client needs the exit's node address. In the app: Settings →
  "Use a private exit" (`PrivateExit.kt`, a `[destinations.private]` block in `gnosis.toml`).
- **One node, two users, never at once:** the exit uses the VPN node's identity and ticket store. `GnosisTunnel.startCoreOnce`
  is the one gate for the client core: it refuses while exit mode is on, and waits until the `:exit` process is gone. The other
  way, `wait_for_node` (Rust) waits for the lock on `tickets.redb`.
- **`rust/gnosis_vpn-exit-node/`** (`libgvpnexit.so`): hoprd 5.0.9 as a library, unmodified, in the process `:exit`
  (`ExitService.kt`). hoprd saves its state on SIGTERM and dies of it, so the process is the exit's lifetime. Its
  `hoprd.cfg.yaml` is the exit OS's with the differences listed at its top. `status.json` is all it tells the app.
- **`rust/gnosis_vpn-exit-net/`:** what gnosis_vpn-server, the kernel's WireGuard and iptables do on the exit OS, in
  userspace and without root: the registration API, WireGuard for several clients, and per client a stack (smoltcp) that ends
  its TCP, UDP and ping flows and carries them on through ordinary sockets. `cargo test` there needs no HOPR code;
  `examples/serve.rs` serves an ordinary WireGuard client. `policy.rs` decides where clients may go: public IPv4 only, not
  port 25, not this device, its LAN or the connection's own public address (that is the router, seen from inside), and nothing
  at all until those are known.
- **`rust/patches/0002-exit-forwarder-local-targets.patch`:** sessions for the client's built-in target 172.30.0.1 end on
  loopback ports. An app cannot add that address; the allow list and the payment rules still see what the client named.
- **The exit's users are not tracked** (owner rule, 2026-12-16): no destination, name lookup, client or amount of traffic may
  reach the log, the relay or logcat. `ExitMode.logLine` is all the app's log says; the native log filter is closed for every
  module that sees clients; a crash of `:exit` is logged without its text. Tests: `ExitModeTest`, `what_clients_reach_is_never_logged`.
- **The operator's books** (`rust/gnosis_vpn-exit-node/src/ledger.rs`, shown by `ExitScreen.kt`): revenue comes from two log
  events of hoprd's payment code (a tracing layer takes the amounts; `exit.sh test` checks that the pinned version still has
  them), the rest from the difference between readings of the balances and channels. Kept in `data/ledger.json`, never logged.
  Measured for one paid chunk of 660 MB: 5.92 wxHOPR earned, 5.00 cashed in by relays, and 5.4 GB on the phone's own
  connection for 738 MB carried.
- **Build and test:** `scripts/do-build/exit.sh test|android` (about 10 min per ABI here; `rust/exit-Cargo.lock` is the lock
  file, refresh it with `LOCKED=`), `scripts/exit-proving-files.sh` for the assets. `check-apk.sh` refuses an exit in a version
  without `-dgen`, and the label without an exit: for an ordinary build remove `jniLibs/*/libgvpnexit.so` and `assets/gnosis-exit`.
- **Measured** (2026-12-16, Android 14 emulator, official Linux client 1.4.2): 9.8 Mbit/s for 30 min (the rate limit is 10
  per client), 225 of 225 page loads, 1 percent of pings lost, about 1.5 of 8 CPU cores and 585 MB of memory after the first payment proof.

## Debug log relay

DEBUG BUILDS ONLY; remove before production. This section covers the implementation; the README
describes its behaviour for users.

- **Code:**
  - `app/src/debug/java/.../DebugLogRelay.kt` and `DebugLogRelayCore.kt`;
  - the splash notice in `app/src/debugRelay/res`, added only when the topic and key are
    present;
  - the `DEBUG ONLY` blocks in `app/build.gradle.kts` and `scripts/check-apk.sh`.

  Release builds get the no-op `app/src/release/.../DebugLogRelay.kt`.
- **Format:**
  - Parts are gzipped and sealed to the developer's X25519 key, with the same construction as
    gvpndows' identity backup (tag `gvpndroid-log-v1`). They are posted to a private ntfy.sh
    topic.
  - Anonymous ntfy.sh allows 250 messages a day per IP. A token bucket (32 messages, refilled
    at 210 a day) covers the start window and stays under that limit.
  - A backlog of more than one message goes as one sealed attachment (up to 2 MB, kept 3 h).
  - When a stall or reconnect starts, the app logs the core's connection state and
    `nerd_stats`.
  - Unsent lines are kept in `no_backup/debug-log-relay-unsent.txt`, rewritten every tick; the
    next process sends them first under a marker line, so a killed process loses at most 10 s.
- **Topic and public key:** read at build time from `~/.config/gvpndroid-secrets/` (`ntfy-topic`,
  `log-x25519.pub`). Without them the relay is off and hidden.
- **Reading:** `scripts/relay-read.py [SINCE]`, or `-f` to follow; it needs `log-x25519.key`
  from the same folder.
  - It fetches only `https://ntfy.sh/file/<id>` links, with size and time limits, and strips
    control characters.
  - In follow mode it reconnects and resumes after the last message shown.
- **Building without it:** `-PnoRelay` compiles the debug APK with the release no-op stub instead
  (no relay code, topic, key, crypto library or splash notice); `RELAY=0 scripts/check-apk.sh`
  verifies that. The release workflow publishes such an APK next to the logging one.
- **Removing it:** delete those files and the `DEBUG ONLY` blocks, then delete the calls the
  compiler reports.

## Releases (GitHub Actions)

`.github/workflows/release.yml` builds the phone APK on a GitHub runner and publishes it as a
GitHub pre-release:

1. Bump `versionCode` (+1) and `versionName` (`0.0.N`) in `app/build.gradle.kts`, run the gate,
   commit and push.
   A build with exit mode is `0.0.N-dgen`, released from the branch `exit-mode` (tag `v0.0.N-dgen`); the workflow then also
   builds the exit, and title, notes and file names say so.
2. Push the tag: `git tag v0.0.N && git push origin v0.0.N`. The workflow refuses a tag that
   does not equal `v` + `versionName`, and any `versionName` outside 0.0.x.
3. It clones `CLIENT_REPO` at `CLIENT_REV` (both read from `scripts/do-build/run.sh`), runs
   `scripts/do-build/build-remote.sh` there for arm64-v8a (the Rust contract tests, then the
   core), unpacks the pinned official package (`GNOSISVPN_DEB`, checked by SHA-256) through
   `scripts/gnosis-assets.sh`, then runs assembleDebug, lint, the unit tests and
   `PHONE_ONLY=1 scripts/check-apk.sh`.
4. It publishes `gvpndroid-0.0.N-debug-logging.apk` (with the debug log relay; the file name and the
   release title must say so, owner rule 2026-11-23) and `gvpndroid-0.0.N-debug-no-logging.apk` (the
   same build with `-PnoRelay`, checked with `RELAY=0`; owner rule 2026-12-03), each with a `.sha256`
   file. Same package and key: either installs over the other. `ReleaseNamingTest` enforces this. A rebuild
   of a tag first deletes that tag's earlier release. "Run workflow" by hand builds the
   same APK as a workflow artifact without publishing.

Repository secrets (Settings → Secrets and variables → Actions):

- `ANDROID_DEBUG_KEYSTORE_B64` (required): `base64 -w0 ~/.android/debug.keystore` of the
  maintainer's machine. Every release must be signed with this one key: a different key means
  the update does not install over the previous one, and uninstalling deletes the node identity.
- The debug log relay (always on in releases since 0.0.4, owner decision 2026-11-22). The
  workflow takes the topic and public key from the secrets `GVPNDROID_NTFY_TOPIC` and
  `GVPNDROID_LOG_X25519_PUB` if both exist, otherwise from `.github/relay/`:
  `log-x25519.pub` as is, and `ntfy-topic.enc`, the topic encrypted with the SHA-256 of the
  signing keystore file (`openssl enc -aes-256-cbc -pbkdf2 -iter 200000 -a`, key from a file,
  never a command line). It refuses to build without a relay. A new keystore or a new topic means
  re-encrypting `ntfy-topic.enc`. Published APKs are public if the repository is, and so is the
  topic inside them.

When the client or the gnosisvpn package moves: update `CLIENT_REV` (and `CLIENT_REPO`) in `run.sh` (the workflow
follows it) and `GNOSISVPN_DEB` / `GNOSISVPN_DEB_SHA256` in the workflow. The apt pool keeps only
the current package, so an old pin stops downloading once a new package is out.

## Installing on the maintainer's phone

The maintainer's main phone profile blocks sideloaded apps (Google Advanced Protection), so
builds are tested in a separate Android profile without a Google account. That profile has no
access to agent sessions, so builds reach it through a short-lived public link:
litterbox.catbox.moe, with a 1 h expiry.

1. Note the APK's `sha256sum` before uploading.
2. Upload it:

        curl -F reqtype=fileupload -F time=1h -F fileToUpload=@app/build/outputs/apk/debug/app-debug.apk \
            https://litterbox.catbox.moe/resources/internals/api.php

3. Download it back and compare the checksum.
4. Give the owner the URL together with a QR code image, never an ASCII QR code.

Bump `versionCode` and `versionName` (0.0.N) in `app/build.gradle.kts` for every build handed out, so
it installs over the previous one.

Alternatively, use adb over Wi-Fi. This is untested and may be blocked:

    . ~/android/env.sh
    adb pair PHONE_IP:PAIR_PORT       # code from Developer options > Wireless debugging > Pair
    adb connect PHONE_IP:PORT
    adb install -r --user USER_ID app/build/outputs/apk/debug/app-debug.apk

## WireGuard configs

Keep peer configs outside the repo (`~/.config/gvpndroid-secrets/`, mode 600).
`scripts/show-config-qr.sh PEER.conf` shows one as a QR code on screen for the app to scan.
