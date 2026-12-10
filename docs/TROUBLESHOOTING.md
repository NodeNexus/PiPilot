# PiPilot AI: troubleshooting

Commands here only **read** state unless they say otherwise. Never change UniStick.Co, its PM2
process, Cloudflare Tunnel or existing containers to fix a PiPilot problem.

## Agent

| Symptom | Check / fix |
|---|---|
| Service does not start | `journalctl -u pipilot-agent -n 100`. Exit code **78** means `/etc/pipilot/config.json` is invalid: the log names the field. |
| `GET /health` shows `database` not `ok` | `sudo -u pipilot PIPILOT_CONFIG=/etc/pipilot/config.json node /opt/pipilot/agent/src/database/cli.js check` |
| Port 7310 in use | `ss -ltnp 'sport = :7310'`. Pick another `port` in config.json (or `install.sh --port`) and update the Tailscale Serve target. |
| `better-sqlite3` fails to load after a Node upgrade | `cd /opt/pipilot/agent && sudo npm rebuild better-sqlite3` |
| Telemetry values are `null` | Expected for sources the host lacks (e.g. no `vcgencmd`/throttling node). Rates are `null` on the first sample only. |
| Agent using too much memory | It is capped by `MemoryMax=1G`, which includes Quick Deploy apps and tunnels. Check `systemctl status pipilot-agent` and reduce `telemetry.retentionDays` in config.json. |

## Connecting from the phone

| Symptom | Check / fix |
|---|---|
| **Test connection** fails | Tailscale is on, on the phone and the Pi (`tailscale status`). `tailscale serve status` shows `:7443 → 127.0.0.1:7310`. The URL uses `https://` and the full `*.ts.net` name. |
| `Invalid or expired pairing code` | Codes last 10 minutes and work once. Run `sudo pipilot-pair owner` again. |
| `RATE_LIMITED` while pairing | 5 attempts per minute. Wait a minute. |
| Sent back to pairing with "session ended" | The session was revoked (logout elsewhere, device revoked, or a refresh-token reuse detected). Pair again. A reuse revoke means a token was copied, so review **Security → Audit**. |
| Live data stops, "Reconnecting…" | The app reconnects with backoff (1–30 s) and resumes topics. If it stays down, check the agent log for `ws` errors. |
| No alert notifications | Android 13+: allow notifications. The background check runs every 15 minutes when online, and live alerts arrive while the app is open. Check that rules are enabled in **Settings → Alert rules**. |

## Approvals

| Message | Meaning / fix |
|---|---|
| `This device has no registered approval key` | **More → Security → Approval key → Create**. Needs a screen lock. |
| `NO_SECURE_LOCK` / `NO_BIOMETRIC` (app) | Set a PIN/pattern/password in Android settings. Optionally add a fingerprint. |
| `KEY_INVALIDATED` (app) | New fingerprints were enrolled, so Android destroyed the key. Use **Replace key** in Security. |
| `Approval signature is invalid` | The key on the Pi is not this phone's current key. Replace the key. |
| `The plan changed since you reviewed it` / `does not match the current plan` | The host or plan changed after the request (e.g. a port got taken). Open the item again and request a new approval. |
| `Approval is expired` | The default TTL is 30 minutes (`approvals.ttlSec`). Request it again. |
| `Missing capability …` | Your role cannot decide this subject (e.g. restore needs owner). |

## AI assistant

| Message | Meaning / fix |
|---|---|
| `AI provider is not configured` | **Settings → AI assistant**: set the base URL, model and API key. |
| `AI_PROVIDER_ERROR 401/403` | Wrong API key or model not allowed. Replace the key. |
| `AI_UNAVAILABLE` | The Pi cannot reach the provider (DNS/egress). Test with `curl -sI <base url>` on the Pi. |
| `AI_STOPPED` | Emergency stop is active. An owner clears it in Settings. |
| `AI_DISABLED` | `ai.enabled` is off in Settings. |
| `AI_STEP_LIMIT` | The model kept calling tools. Ask a narrower question or raise max steps (≤ 16). |
| A task shows "interrupted" | The agent restarted during the task. Tap **Retry**. Nothing is re-executed automatically. |

## Deployments

| Symptom | Check / fix |
|---|---|
| Version check fails | Use an exact version that exists upstream. The error lists available versions. PiPilot never substitutes one. |
| Plan check `memory` / `disk` fails | Free resources or lower the limits. Reserves are in **Settings → Resources**. |
| Plan check `port` fails | The port is listening, published, used by another deployment or protected (22, 53, 80, 443, 7310, 7443, 41641). |
| Docker engine `UNAVAILABLE` | Install with `--with-docker`, then `ls -l /var/run/docker.sock` and `id pipilot`. |
| Native install fails with `access denied` | The polkit rule `/etc/polkit-1/rules.d/60-pipilot.rules` or the helper units are missing. Re-run the installer. `journalctl -u 'pipilot-unit-install@*'` shows helper refusals. |
| Native Minecraft refused: Java | Install the matching JRE yourself (e.g. `sudo apt install openjdk-21-jre-headless`). PiPilot does not install packages. |
| `AWAITING_MANUAL_RECOVERY` | Automatic rollback could not finish. The timeline lists what is left (`docker ps -a --filter label=ai.pipilot.managed=true`, `systemctl status pipilot-<name>`). |

## Services, logs, files, terminal

| Symptom | Check / fix |
|---|---|
| Service action refused | Only registered, unprotected services with that action permitted. Existing services are protected (observe-only) by design. |
| systemd action `ADAPTER_ERROR … access denied` | polkit allows only `pipilot-*` units plus `EXTRA_UNITS` in the rule. Enable/disable is not granted. |
| PM2 list empty | Set `pm2.enabled` and `pm2.home` in config.json and give `pipilot` read access (INSTALLATION.md §4). |
| File write `read-only` | The root has `"mode": "ro"` (the default) in `files.roots`, or is under `/home` (`ProtectHome=read-only`). Add `ReadWritePaths=` in a drop-in to allow writes. |
| File save `409 CONFLICT` | The file changed on the Pi since you opened it. Reload it. |
| Terminal `TERMINAL_DISABLED` | **Settings → Terminal** (owner). It is off by default. |
| Terminal unavailable | `python3` is missing on the Pi (`command -v python3`). |

## Backups

| Symptom | Check / fix |
|---|---|
| Verify reports problems | A file changed on disk after the backup. Do not restore from it. Create a new one. |
| Database restore "pending" | It is applied at the next agent start: `sudo systemctl restart pipilot-agent`. The old DB is kept as `pipilot.db.pre-restore-<ts>`. |
| Native app restore "staged only" | Apply by hand as described in [BACKUPS.md](BACKUPS.md#restoring). |

## Getting logs for a bug report

```bash
journalctl -u pipilot-agent --since '1 hour ago' > pipilot.log     # values are redacted by the agent
sudo -u pipilot sqlite3 -readonly /var/lib/pipilot/pipilot.db \
  "SELECT datetime(ts/1000,'unixepoch'), action, outcome, detail FROM audit_logs ORDER BY id DESC LIMIT 50;"
```
