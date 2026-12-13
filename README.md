# PiPilot AI

An Android console for managing a home Raspberry Pi privately over Tailscale. It includes an AI assistant
that can inspect the host and **propose** changes. Every change is executed only after a human
approves it with a biometric-bound signature on a paired phone.

**[Try the approval in your browser](https://nodenexus.github.io/PiPilot/)**

[![A plan of the assistant waits for the fingerprint, with the answers of the agent below](https://nodenexus.github.io/PiPilot/preview.png)](https://nodenexus.github.io/PiPilot/)

> **Status:** in daily use on my own Raspberry Pi 4 since December 2026. Built for my home setup and
> shared in case it is useful to someone else.

## Quick start

You need a Raspberry Pi running 64-bit Raspberry Pi OS (or Debian) with Node.js 22+, and
[Tailscale](https://tailscale.com) on both the Pi and your phone.

1. **On the Pi**, install the agent:
   ```bash
   git clone https://github.com/NodeNexus/PiPilot.git ~/pipilot-ai && cd ~/pipilot-ai
   sudo ./deployment/scripts/install.sh --dry-run          # shows every step, changes nothing
   sudo ./deployment/scripts/install.sh --tailscale-serve  # installs and publishes it on your tailnet only
   ```
2. **On your phone**, install the APK from the [latest release](https://github.com/NodeNexus/PiPilot/releases/latest).
3. **Pair them:** run `sudo pipilot-pair owner` on the Pi and enter the code in the app, with your Pi's
   address `https://<pi-name>.<your-tailnet>.ts.net:7443`.

Details, options (`--with-docker`, `--port`) and uninstalling: [docs/INSTALLATION.md](docs/INSTALLATION.md).

## Features

* **Dashboard:** real telemetry from `/proc` and `/sys` (CPU, cores, frequency, load, memory, swap, temperature,
  Raspberry Pi throttling, disks, network, processes), live charts and 1 h / 24 h / 7 d history, alerts.
* **AI assistant:** any OpenAI-compatible provider, streamed answers, 26 typed tools, durable tasks,
  cancel/retry, emergency stop. No shell access. Changes become approval requests.
* **Deployments:** Minecraft Java (Docker or native), Gitea (native), Uptime Kuma, Node-RED, Nginx,
  generic Docker image. Exact upstream versions, admission control (RAM/disk/ports), signed approvals,
  health checks, automatic and manual rollback.
* **Backups:** PiPilot database, config, manifests and app data with SHA-256 manifests, verification,
  daily schedule, retention, and approval-gated staged restores.
* **Management:** systemd / PM2 / Docker through an explicit registry (existing services are observe-only),
  logs with live follow, sandboxed file manager, owner-only terminal (off by default), network and
  listening ports, processes, devices/sessions, audit log, notifications.

## Architecture

```
Android (Compose) ──HTTPS/WSS over tailnet──► Tailscale Serve :7443 ──► 127.0.0.1:7310 pipilot-agent (Fastify, SQLite WAL)
   Keystore: tokens + approval key                                        ├─ /proc, /sys collectors
                                                                          ├─ systemd · PM2 · Docker adapters (registry-gated)
                                                                          ├─ deployments (Docker + native engines), backups
                                                                          └─ AI orchestrator ─► LLM provider (proposals only)
```
[ARCHITECTURE.md](ARCHITECTURE.md) · [docs/SECURITY.md](docs/SECURITY.md) · [docs/API.md](docs/API.md) ·
[docs/DATABASE.md](docs/DATABASE.md) · [docs/AI_AGENT.md](docs/AI_AGENT.md) · [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md) ·
[docs/BACKUPS.md](docs/BACKUPS.md) · [docs/ANDROID.md](docs/ANDROID.md) · [docs/INSTALLATION.md](docs/INSTALLATION.md) ·
[docs/TROUBLESHOOTING.md](docs/TROUBLESHOOTING.md)

## Repository

| Path | Contents |
|---|---|
| `agent/` | Node.js 22+ agent (`src/`, `migrations/`, `tests/`, `scripts/`) |
| `android/` | Android app: `app`, `core`, `domain`, `data`, `testing`, 13 `feature-*` modules |
| `deployment/` | systemd units, polkit rule, root helper, `pipilot-pair`, config template, installer |
| `docs/` | documentation and `openapi.json` |

## Development

```bash
cd agent
npm install
npm test                       # fakes only: never touches a real host
PIPILOT_CONFIG=none PIPILOT_ENV=development PIPILOT_DATA_DIR=./.tmp PIPILOT_PORT=7399 npm start
npm run openapi                # regenerate docs/openapi.json

cd ../android
./gradlew :app:assembleDebug test   # APK → app/build/outputs/apk/debug/app-debug.apk
```
On non-Linux machines telemetry values are `null`. The agent never invents data.

## Installation on the Pi

See [docs/INSTALLATION.md](docs/INSTALLATION.md). Short version:
`sudo ./deployment/scripts/install.sh --dry-run`, then run it without `--dry-run`, then
`sudo tailscale serve --bg --https=7443 http://127.0.0.1:7310`, then `sudo pipilot-pair owner` and pair the app.

## Safety

PiPilot never modifies UniStick.Co, its database, its PM2 process, Cloudflare Tunnel, existing containers,
existing Tailscale settings (only the Serve entry for port 7443 is added, by you or `--tailscale-serve`) or the existing backup jobs. The management API is bound to localhost and published
only on the tailnet. Credentials are never hardcoded, and the LLM API key never leaves the Pi.

## Creator

Built by **Vaishnav Balpande**.

## License

[MIT](LICENSE)
