# PiPilot AI — Development Status

_Last updated: 2026-12-10 · Pi agent and Android app complete and tested · running on a real Raspberry Pi 4 since 2026-12-07 (app 1.0.13)._

## Legend
✅ implemented and covered by automated tests · 🟡 implemented, needs real hardware/Linux to verify · ⏳ in progress · ⛔ blocked

## Pi agent (`agent/`)

| Area | Status | Notes |
|---|---|---|
| Milestone 1 core (config, SQLite, auth, telemetry, adapters, registry, files, REST, WS, jobs) | ✅ | preserved; all Milestone 1 tests still green |
| Settings (typed, validated) + secret store (0600 files, write-only API) | ✅ | LLM key never in DB, logs or responses |
| Human approvals: plan-hash bound, single use, expiring, ECDSA P-256 device signatures | ✅ | `pipilot-approval:v1:<id>:<hash>:<decision>`; per-subject capability |
| AI provider adapter (OpenAI-compatible, SSE streaming, non-stream fallback) | ✅ | tested against a real local HTTP SSE server |
| AI context manager (minimal, redacted) + 26 typed tools, fixed AI capability set | ✅ | no shell/exec tool; approval tools only create pending approvals |
| AI orchestrator: durable tasks, streaming, persistence, retry, cancel, emergency stop | ✅ | |
| Deployment templates (Minecraft Java docker/native, Gitea native, Uptime Kuma, Node-RED, Nginx, generic Docker) | ✅ | |
| Upstream version verification (Mojang, Docker Hub digest/platforms, GitHub release + SHA-256) | ✅ 🟡 | tested with recorded-format fakes; live network not called in tests |
| Admission control (RAM reserve, deployment budget, disk, ports, protected ports, Docker) | ✅ | |
| Docker engine (digest-pinned, labels, limits, bind data, upgrade aside, auto-rollback) | ✅ 🟡 | real engine code vs in-memory Docker |
| Native engine (verified download, generated DynamicUser unit, root helper via polkit-started oneshot units) | ✅ 🟡 | helper validation tested with real bash; systemd install needs Linux |
| Deployment service: plan → approval → execute → verify → register; cancel; rollback; restart recovery | ✅ | |
| Backups: DB online backup, config, manifests, deployment data; SHA-256 manifest; verify; staged restore; retention | ✅ | DB restore applied at next start, old DB kept |
| Native app data backups via the root `pipilot-unit-snapshot@` helper unit; scheduled daily for both engines | ✅ 🟡 | snapshot flow tested with a fake helper; the real unit needs Linux |
| Maintenance: daily backups, retention, approval expiry, service-failure / Tailscale-down / swap alerts | ✅ | |
| Terminal: PTY bridge (python stdlib), owner only, off by default, idle timeout, audited without keystrokes | ✅ 🟡 | WS protocol tested with a process double; real PTY test runs on Linux only |
| Network overview (interfaces, Tailscale status, listening ports with owners); processes with user/start/cmd | ✅ | |
| File delete (file / empty dir, name confirmation) | ✅ | |
| OpenAPI | ✅ | `docs/openapi.json`, 88 paths |
| Installer: helper + template units, `pipilot-pair` CLI, python3/java checks, no sudo rights for the agent | 🟡 | `bash -n` passes; not run on the Pi (as instructed) |
| DB CLI (`src/database/cli.js migrate\|check`) | ✅ | run against a temp DB |

**Agent test results (Windows 11, Node 24.22, 2026-12-06):** `npm test` → **151 tests, 150 pass, 0 fail, 1 skipped**. The skipped test is the file-symlink escape test: creating file symlinks needs admin on Windows, and the directory-junction escape test does run. The real-PTY case runs only on Linux.

Design change during Stage 2: native installs originally used `sudo` to run the helper. That cannot work under the agent's `NoNewPrivileges=true` / `ProtectSystem=strict` sandbox, so the helper now runs in root-owned oneshot units (`pipilot-unit-install@<name>.service`). The agent may only *start* those through polkit. `sudo` was removed from the exec allow-list.

## Android (`android/`)

| Area | Status | Notes |
|---|---|---|
| Toolchain (AGP 9.5.3, Kotlin 2.4.21, Compose BOM 2026.12, compileSdk 37, minSdk 26, targetSdk 36) | ✅ | |
| Modules: app, core, domain, data, testing + 13 features; manual DI | ✅ | |
| Data layer: Retrofit/OkHttp, token refresh + rotation, Keystore-encrypted DataStore, WS client with resume/backoff, Room cache, repositories | ✅ | contract tests use fixtures exported from the real agent |
| Splash, onboarding, pairing (code normalisation), approval-key setup | ✅ | |
| Dashboard with live + historical charts, alerts, approvals | ✅ | |
| AI chat: streaming, tool activity, approval cards, cancel/retry, resume of running tasks | ✅ | |
| Deployments: catalog, schema-generated form + validation, version check, plan/approval view, timeline, rollback, data backup | ✅ | |
| Services, Docker, Logs (follow), Terminal (VT100 emulator), Files (edit/upload/download), Backups, Network, Processes, Security center, Settings | ✅ | |
| Biometric approval signer (Keystore EC P-256, per-use auth, invalidated on enrolment) | ✅ 🟡 | needs a real device; JVM tests use an identical software signer |
| Notifications: live alerts + WorkManager sync, channels by severity | ✅ 🟡 | logic unit-tested; on-device delivery not observed |
| Dashboard crash fix (Vico "x-values are too precise") | ✅ | reproduced on the emulator; charts now use whole-number x buckets (`toChartData`, 4 tests); verified on the emulator against a live agent |
| In-app updates: Pi-hosted APK channel, startup/background checks, SHA-256 + package + version + signing-certificate verification, PackageInstaller | ✅ | agent 5 tests, app 4 tests; full flow verified on the emulator (1.0.1 → 1.0.2 published with `scripts/publish-update.mjs`) |
| Debug APK | ✅ | `android/app/build/outputs/apk/debug/app-debug.apk` (`ai.pipilot.app` 1.0.2, versionCode 3, signed with `android/keystore/pipilot-update.keystore`) |
| Android lint | ⛔ | the lint tool JARs could not be downloaded (dl.google.com timed out from this machine) |
| Instrumented/UI tests on a device or emulator | ⛔ | no device/emulator session was available; JVM unit tests only |

**Android test results (2026-12-06):** `./gradlew :app:assembleDebug test` → **87 tests, 0 failures** (adds chart-data and update-verification tests to the earlier 79). Per module: app 3, core 8, data 22,
ai 8, backups 1, dashboard 5, deployments 7, docker 1, files 3, logs 2, network 1, processes 1, security 1, services 3, settings 2, terminal 11.
`LiveAgentE2ETest` (data) ran against a real agent (`agent/scripts/e2e-server.mjs`) and **passed** (1/1). It covered pairing, telemetry, WebSocket, key
registration, a real backup, a signed rejection, refusal of a forged-key approval, and logout revocation. Without `PIPILOT_E2E` it is skipped (that is the one skip in the 79).

## Security checks

* APK scan: no API keys, tokens, private keys or JWTs. The only URL is the placeholder hint `https://raspberrypi.tailnet.ts.net:7443`.
* Merged manifest: `allowBackup=false`, data-extraction rules exclude everything, cleartext only for emulator/localhost.
* Sources: no hardcoded credentials, no `android.util.Log`, no HTTP body logging.
* The LLM key is stored only in `/var/lib/pipilot/secrets/llm-api-key.secret` (0600) or `secrets.env`. It is never in the DB, logs or API responses (agent tests).
* Agent security tests: auth rotation/reuse, capabilities, registry protection, path guard, approval signature/plan/expiry/single use, AI tool limits, helper validation, redaction.

## Blocked / constraints

* ⛔ No Linux (no WSL/Docker) on this workstation. These still need a Linux machine or the Pi itself (with your authorization):
  * real `/proc` data;
  * a real PTY;
  * systemd unit installation and the native helper units;
  * the Docker Engine;
  * running the installer.
* ⛔ Android lint (network) and on-device testing (biometric prompt, notifications, Tailscale reachability).
* Nothing has been installed on or run against the real Pi (as instructed).

## Exact next task
With your authorization: follow docs/INSTALLATION.md on the Pi (dry run first), pair the phone, then run the checklist in docs/INSTALLATION.md §11.

## Console UI redesign (Android 1.0.3, versionCode 4)
- Done and verified on the emulator against the test agent: design tokens, shell (sidebar/drawer, header, search, notification panel, status bar), dashboard panels, Storage screen, Processes table, terminal colour token. Android unit tests: 95 pass, 0 fail. APK built.
- Not done: Services, Docker, Deployments, Backups, Security, Settings, Files, Logs and AI screens were restyled only through shared tokens and components (radius, badges, colours); they were not rebuilt as sortable/filterable/paginated tables with context menus. Tablet/permanent-sidebar layout is implemented but was only checked on a phone-size emulator.
- Not published to the Pi (needs explicit authorization).

## No automatic sign-out (Android 1.0.4, versionCode 5)
- App: a refused token refresh no longer wipes the session or returns to the pairing screen. Tokens stay stored, a banner offers a manual "Pair again", and refresh retries back off 30 s. Only Settings -> Sign out (or that button) clears tokens.
- Agent (needs deploying to the Pi to take effect; not deployed): a just-rotated refresh token replayed within `auth.refreshReuseGraceSec` (default 600 s) is recovered instead of revoking the device's session family (lost response / app killed mid-refresh was the likely cause of surprise sign-outs); replays after the window still revoke. Refresh token lifetime default is now 180 days (was 30; an existing config file keeps its own value).
- Tests: agent 151 pass / 1 skipped; Android 95 pass / 0 fail.


## Multiple AI models + Auto (Android 1.0.6, versionCode 7)
- Agent: `ai.models` / `ai.defaultModel` settings, per-model write-only keys (`/settings/secrets/llm-key/:id`), `GET /ai/models`, `model` on message send, `src/ai/modelRouter.js` (Auto = most tokens available using provider rate-limit headers and optional daily budgets, failover + cooldowns). Legacy single provider still works. New tests (6) in `tests/ai-models.test.js`; agent suite 157 pass / 1 skipped / 0 fail.
- App: Model picker in the chat box, "via <model>" on replies, Settings -> AI models (add, key, enable, delete, default). Android tests: 101 pass / 0 fail. APK built.
- Not verified: the new chat picker and Settings dialogs were compiled and unit-tested but not viewed on an emulator this round, and nothing was run against a real provider (the router was tested with simulated HTTPS providers). Requires deploying the new agent to the Pi (not done).
- Known limits: "tokens available" is only as good as what the provider reports. Groq reports per-minute tokens, so a model's number can swing; set a daily budget to make Auto steadier. Providers that send no headers rank after ones that do until a budget is set.

## Quick Deploy: GitHub repo to Pi to public quick-tunnel link (Android 1.0.7, versionCode 8)
* Agent: `src/projects/` (GitHub client, project service, tunnel service), routes `/github/*`, `/projects*`, `/tunnels*`,
  migration `003_projects.sql`, approval subject `project.deploy`, WS topics `projects.update` / `tunnels.update`.
  Exec allowlist gained `tar`, `npm`, `cloudflared`, each with an exact argument shape (see `docs/TUNNELS.md`).
* Android: **Quick Deploy** screen (connect GitHub token, repo picker, plan + biometric approval, project cards with
  public link copy/open/close, start/stop/log/remove). Sidebar route `quick`.
* Verified: agent suite (`tests/projects.test.js`, 9 tests: token validation, refusal of unrunnable repos, pinned-commit plan,
  signed approval, real static server over a real tar extraction, path-traversal 404s, tunnel start/stop with a fake cloudflared,
  tampered download refused, allowlist denials, restart recovery). Android unit tests: 9 new, all green.
* NOT verified: real GitHub, real `cloudflared`, real `npm install`/`npm start` (Node path), the new screen on an emulator.
  Not deployed to the Pi; `cloudflared` must be installed by the owner. The agent needs updating on the Pi for this to work.


## Empty services and "Route not found" (Android 1.0.9, versionCode 10)
* Also 1.0.8: AMOLED black theme.
* Services shows only registered services; the empty state now says so and offers "Add my apps (PM2 + Docker)" (view-only).
  The dashboard panel says "None added yet".
* Any unknown-route 404 now explains that the Pi's agent is older than the app. Not checked on an emulator or the real Pi.

## Same-network (Wi-Fi) access (Android 1.0.10, versionCode 11)
* Agent: opt-in HTTPS LAN listener (`src/lan/lanListener.js`, port 7843, `PIPILOT_LAN=1`), `GET /network/lan`.
  Installer `--with-lan`; also fixed: the installer refused to upgrade because the running agent held its own port.
* App: `LanRouter` picks Tailscale or LAN per request, pins the LAN certificate, learns it on foreground.
* Verified: agent TLS/WebSocket/header-stripping tests; app tests against a real self-signed TLS server.
  NOT verified: on a phone, on the Pi, or the installer run (syntax check only).
* Fixed a flaky `RealtimeClientTest` (test race on a duplicate initial subscribe).


## 120 Hz and release build (Android 1.0.12, versionCode 13)
* App requests the panel's fastest refresh rate; updates are now the minified release build (`:app:assembleRelease`).
* 1.0.11 release build: paired and all screens opened on an emulator. Chart label colour fix (1.0.12) not checked on screen.
