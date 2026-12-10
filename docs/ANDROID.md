# PiPilot AI: Android app

Package `ai.pipilot.app`, version 1.0.0. Min SDK 26 (Android 8.0), target SDK 36, Kotlin + Jetpack Compose (Material 3).

## Requirements on the phone

* The Tailscale app, signed in to the same tailnet as the Pi.
* A screen lock (PIN, pattern or password). Without one the approval key cannot be created, and the app
  stays read-only for approvals. Fingerprint or face (Class 3) is recommended.
* Android 13+: allow notifications for alerts.

## Install

The debug APK is built at `android/app/build/outputs/apk/debug/app-debug.apk` and signed with the Android debug certificate.

```bash
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
```
Or copy the file to the phone and open it (allow "install unknown apps" for the file manager).

## First start

1. **Onboarding**: four pages explaining what PiPilot does and its safety model.
2. **Pairing**: enter the URL (`https://<pi>.<tailnet>.ts.net:7443`) → **Test connection** (calls `/health`).
   On the Pi run `sudo pipilot-pair owner` and type the code. Lowercase and the `O/0`, `I/L/1` mix-ups are accepted.
3. **Approval key**: tap **Create key**, then confirm with fingerprint/face/PIN. The public key is registered with the Pi.
   You can skip this and do it later in **More → Security**.

## Screens

| Tab / entry | What it does |
|---|---|
| Dashboard | Live gauges (CPU, memory, temperature, disk), trend charts (live / 1 h / 24 h / 7 d from stored history), load, network, swap, throttling flags, open alerts, pending approvals, system info |
| AI | Conversations with the assistant. Streamed answers, tool activity, approval cards (biometric), cancel, retry |
| Deploy | Installed apps (state, timeline, roll back, back up data), template catalog with a schema-generated form and exact-version check, pending approvals with plan, checks and conflicts |
| Services | Registered systemd/PM2/Docker services: status, start/stop/restart (only if permitted and not protected), logs, discover and register |
| More → Docker | Containers (stats every 3 s, details, mounts, logs, actions on registered ones), images, volumes |
| More → Logs | PiPilot, kernel, journal, PM2 and Docker sources. Level filter, search, live follow |
| More → Terminal | Owner only, off by default (enable in Settings). VT100 emulator with colours, alternate screen, special-key bar |
| More → Files | Allow-listed roots: browse, view, edit (conflict-safe save), upload (≤ 50 MiB), download, mkdir, rename, delete (type-name confirm) |
| More → Backups | List, create, verify, restore plan, request restore (approval) |
| More → Network | Interfaces, Tailscale status, listening ports with exposure (localhost / LAN / all) |
| More → Processes | Top processes by CPU or memory, every 5 s, details |
| More → Security | This device and its capabilities, approval key, pairing codes for new devices, devices and sessions (revoke), audit log |
| More → Settings | AI provider (URL, model, temperature, steps, write-only API key), AI enable and emergency stop, terminal, backup retention, resource reserves, alert rules, sign out |

Everything shown comes from the agent. There is no demo data. When a source is unavailable the screen says so.

## Architecture

See [ARCHITECTURE.md](../ARCHITECTURE.md#11-android-app). Modules: `app`, `core`, `domain`, `data`, `testing`
and 13 `feature-*` modules. Dependency injection is manual (`AppContainer`).

* REST: Retrofit + OkHttp. `SessionManager` refreshes the access token, rotates and stores the refresh token,
  and a reuse-detection revoke returns you to pairing with the reason.
* Realtime: one OkHttp WebSocket with resume sequence numbers. It reconnects with backoff and runs while the app is in the foreground.
* Storage: tokens in Keystore-encrypted DataStore. A Room cache is used for notified alert ids and snapshots. No API keys are stored on the phone.
* Background: `AlertSyncWorker` every 15 minutes (network required) posts notifications on the
  `alerts.critical` / `alerts.warning` channels.

## Building

Requires JDK 21+ (Android Studio's bundled JBR works) and Android SDK 37.

```bash
cd android
export JAVA_HOME="/c/Program Files/Android/Android Studio/jbr"   # Windows / Git Bash example
./gradlew :app:assembleDebug          # APK
./gradlew test                        # all JVM unit tests
```

For a release build, create your own keystore, configure `signingConfigs` locally (never commit it)
and run `./gradlew :app:assembleRelease`.

### End-to-end test against a real agent

```bash
cd agent && node scripts/e2e-server.mjs /tmp/e2e.json &   # test agent on 127.0.0.1:7399 (fake host, temp data); writes {url, code}
cd android && PIPILOT_E2E=/tmp/e2e.json ./gradlew :data:testDebugUnitTest --tests '*LiveAgentE2ETest*'
```
The test pairs, reads telemetry and templates, subscribes over the WebSocket, registers a key, creates a
real backup, signs a rejection, checks that a forged signature is refused, and logs out. It is skipped when `PIPILOT_E2E` is not set.
`agent/scripts/e2e-server.mjs` uses `buildTestApp()` from `agent/tests/helpers.js` and stops by itself after 4 minutes.

## Using the emulator

The emulator reaches the host as `10.0.2.2`. Cleartext HTTP is allowed only for `10.0.2.2`, `127.0.0.1` and
`localhost`, so you can pair with a development agent at `http://10.0.2.2:7399`. Every other address must use HTTPS.

## In-app updates (no more manual APK installs)

The Pi hosts the newest APK. Phones check it on every start, every 15 minutes in the background
(notification "PiPilot x.y.z is available"), and on demand in **More → App updates**.

**What the phone checks before installing.** The download is streamed and SHA-256-hashed. The app refuses to install unless all of these are true:
* the hash matches the published one;
* the package is `ai.pipilot.app`;
* the APK's versionCode equals the published one and is higher than the installed version;
* the APK is signed with the **same certificate** as the installed app.

Android enforces the last rule again itself. Installation uses `PackageInstaller`.
Android asks once to allow **Install unknown apps** for PiPilot. The first update after a manual install shows Android's
confirmation dialog. After that PiPilot is the installer of record, and Android 12+ can update without a prompt.

**Publishing a release (from this PC):**
1. Once: on the Pi run `sudo pipilot-pair owner`, then
   `node android/scripts/publish-update.mjs --pair https://<pi>.<tailnet>.ts.net:7443 XXXX-XXXX`.
   This saves a rotating refresh token in `~/.pipilot/publisher.json` (0600). The device appears as "Update publisher (…)"
   in the Security center, and revoking it there stops publishing.
2. Each release: raise `versionCode` (and `versionName`) in `android/version.properties`, run `./gradlew :app:assembleDebug`, then
   `node android/scripts/publish-update.mjs --notes "What changed"`.

Alternatively, on the Pi: `sudo -u pipilot PIPILOT_CONFIG=/etc/pipilot/config.json node /opt/pipilot/agent/src/updates/cli.js publish /tmp/app.apk --version-code 3 --version-name 1.0.2 --notes "…"`.

**Signing key.** Every update must be signed with the key of the installed app. The build uses
`android/keystore/pipilot-update.keystore`, configured in `android/keystore.properties`. Both are git-ignored and are a copy of the
debug key the first APKs were signed with. **Back up `android/keystore/`**: if it is lost, phones cannot be updated and must
uninstall and re-pair. Without `keystore.properties` the build falls back to the machine's own debug key.

The agent keeps the newest and the previous APK in `/var/lib/pipilot/updates/android/`. API:
`GET /updates/android` · `GET /updates/android/apk` (any paired device) · `PUT /updates/android?versionCode&versionName&notes` (owner).

## Design system (console UI)

All colours, radii and spacing come from tokens in `core/designsystem/Theme.kt` (`PiColors`, `PiDims`); screens must not declare their own. Palette follows the infrastructure-console spec (charcoal `#000000` page, `#0C0E11` panels, blue primary actions, cyan for active/live, green/amber/red status).

- **Shell** (`app/ui/AppNav.kt`, `ShellViewModel`): header with breadcrumb, navigation search, notification panel (open alerts + pending approvals) and connection badge; grouped sidebar (Dashboard, AI Console, System, Services, Management, Security); bottom status bar (server, connection, Tailscale, agent version, last telemetry, active tasks). At 840 dp and wider the sidebar is permanent and collapsible to an icon rail with tooltips; below that it is a drawer. Every status value is read from the agent; unknown values show "—", never a made-up one.
- **Components** (`Panel`, `PageHeader`, `ResourceBar`, `StatusBadge`, `TableHeader`/`TableRow`/`Cell`, `Sidebar`, `ShellHeader`, `NotificationPanel`, `BottomStatusBar`): reuse these instead of ad-hoc cards.
- **Screens**: Dashboard (panels for CPU, memory, temperature, network, storage, services, Docker, alerts, recent events), new Storage screen (capacity, filesystems, disk I/O, backup locations; no ZFS/RAID claims), Processes as a table. Services, Docker, Deployments and the rest inherit the tokens and compact badges but still use list cards.
- Icons are Material Icons (already bundled; Lucide is not available offline).

## Multiple AI models and Auto
Settings → AI models: add as many models as you like (name, OpenAI-compatible base URL, model name, optional daily token budget). Each has its **own API key**, stored write-only on the Pi. In the AI chat box, the **Model** chip switches between **Auto** and a specific model; the list shows what is left for each ("12.5k tokens left", "cooling down 30s", "no API key"). Auto picks the usable model with the most tokens available and fails over to the next one when a model is rate limited or down; a named model never fails over. Replies show "via <model>". How availability is measured, and its limits, are described in docs/API.md ("Multiple AI models and Auto").
