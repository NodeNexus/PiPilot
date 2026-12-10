# PiPilot AI — Architecture

## 1. Components

```
┌──────────────────────── Android (Kotlin / Compose) ───────────────────────┐
│  UI (Compose, Material 3) → ViewModels (StateFlow) → Repositories          │
│  Retrofit/OkHttp (REST) · OkHttp WebSocket · Room cache · DataStore        │
│  Keystore: token encryption + biometric approval key · WorkManager alerts │
└───────────────────────────────┬───────────────────────────────────────────┘
                                │ HTTPS / WSS over the tailnet only
                                │ (Tailscale Serve → 127.0.0.1:7310)
┌───────────────────────────────▼──── Raspberry Pi: pipilot-agent ──────────┐
│ Fastify API (/api/v1) ── auth ── authorization (capabilities) ── audit    │
│      │                                                                     │
│      ├─ collectors (/proc, /sys)  → sampler → WS hub + metrics history     │
│      ├─ adapters: systemd · PM2 · Docker Engine API (unix socket)          │
│      ├─ file manager (path guard, allow-listed roots)                      │
│      ├─ logs (journal, PM2, Docker, PiPilot, kernel)                       │
│      ├─ job queue (durable, SQLite)                                        │
│      ├─ approvals (plan-hash bound, ECDSA device signatures)               │
│      ├─ ai/ (provider adapter, context, 26 tools, orchestrator)            │
│      ├─ deployment/ (templates, admission, Docker + native engines)        │
│      ├─ backup/ (online DB backup, SHA-256 manifests, staged restore)      │
│      ├─ terminal (PTY bridge, owner-only, off by default)                  │
│      └─ scheduler (daily backups, retention, expiry, watchdog alerts)      │
│                                                                            │
│ SQLite /var/lib/pipilot/pipilot.db (WAL)   — PiPilot's own DB only         │
└────────────────────────────────────────────────────────────────────────────┘
            │ HTTPS (outbound only)
            ▼
   Cloud LLM provider (OpenAI-compatible) — gets proposed-tool-call role only
```

The agent runs as an unprivileged `pipilot` system user under systemd.
Every privileged operation goes through a narrow, pre-defined adapter.

## 2. Process & filesystem layout on the Pi

| Path | Purpose | Owner / mode |
|---|---|---|
| `/opt/pipilot/agent` | Application code (read-only at runtime) | root:root 0755 |
| `/etc/pipilot/config.json` | Configuration (no secrets) | root:pipilot 0640 |
| `/var/lib/pipilot/` | Database, secrets/, backups/, deployments/ | pipilot:pipilot 0750 |
| `/var/lib/pipilot/secrets/token.key` | Token signing key (auto-generated) | pipilot 0600 |
| `/var/lib/pipilot/secrets/llm-api-key.secret` | LLM API key (set from the app, write-only API) | pipilot 0600 |
| `/var/lib/pipilot/backups/` | Backup snapshots, restore staging | pipilot 0750 |
| `/var/lib/pipilot/deployments/<name>/` | Bind-mounted data of PiPilot Docker apps | pipilot |
| `/var/lib/pipilot-<name>/` | State of native apps (`DynamicUser`) | dynamic |
| `/usr/local/lib/pipilot/pipilot-unit-helper` | Reviewed root helper for native units | root 0755 |
| `/etc/systemd/system/pipilot-unit-{install,remove,snapshot}@.service` | Root oneshot units that run the helper | root 0644 |
| `/usr/local/bin/pipilot-pair` | Pairing-code CLI | root 0755 |
| `/var/log/pipilot/` | Agent logs (if file logging enabled) | pipilot 0750 |

UniStick.Co paths, its database, PM2 home, Cloudflare Tunnel and existing
containers are **never written**. They may only be observed, and only when the
owner registers them (always registered as `protected`, i.e. read-only).

## 3. Network design

* Agent binds **127.0.0.1:7310** (configurable; installer verifies the port is free).
* `tailscale serve --bg --https=7443 http://127.0.0.1:7310` publishes it only to
  the tailnet with a Tailscale-managed TLS certificate. No Funnel, no public port,
  no Cloudflare route.
* Android connects to `https://<pi-hostname>.<tailnet>.ts.net:7443`.
* Docker socket is accessed only by the agent process (member of `docker` group),
  never proxied to clients.

## 4. Request flow

1. `onRequest`: request ID (`X-Request-Id` honoured if well-formed), rate limiting.
2. `preValidation`: bearer access token verified (HMAC-SHA256 JWT, ≤15 min) and the
   session/device is checked as not revoked (immediate revocation).
3. Zod validation of params / query / body.
4. `preHandler`: capability check (`requireCap`) and idempotency-key replay.
5. Handler → adapter (argument arrays, validated identifiers, registry checks).
6. Audit record for every mutating or denied operation.
7. Uniform envelope: `{ ok: true, data, meta }` or `{ ok: false, error: { code, message, requestId } }`.

## 5. Telemetry pipeline

`Sampler` reads `/proc/stat`, `/proc/meminfo`, `/proc/loadavg`, `/proc/uptime`,
`/proc/net/dev`, `/proc/diskstats`, `/proc/mounts` (+ `statfs`),
`/sys/class/thermal`, `/sys/devices/system/cpu/*/cpufreq` and the Raspberry Pi
firmware `get_throttled` node every 2 s. Rates (CPU %, network and disk
throughput) are computed from deltas between consecutive samples using the
measured elapsed time. The first sample reports rates as `null` instead of
inventing values. Unavailable sources are reported as `null`/`available:false`.

Every snapshot is published on the `system.metrics` WebSocket topic.
Every 60 s a compact row is written to `system_metrics`; rows older than the
retention window (default 7 days) are pruned hourly.

## 6. WebSocket hub

Single endpoint `/api/v1/ws` (authenticated during the HTTP upgrade).
Per-topic monotonically increasing sequence numbers and a bounded ring buffer
per topic allow clients to resume after reconnecting
(`{op:"subscribe", topics:[...], resume:{topic: lastSeq}}`). When the gap is no
longer in the buffer, the server sends `resync` and the client refetches via REST.
Backpressure: lossy topics (metrics, logs) are dropped for a slow client when its
socket buffer exceeds 1 MiB; if it exceeds 4 MiB the socket is closed (1013) and
the client resumes. Heartbeat ping every 30 s; access-token expiry closes the
socket with 4001 so the client refreshes and reconnects.

## 7. Durable jobs & deployment lifecycle

Long-running work is persisted in the `jobs` table and executed by the in-process
`JobQueue`. Jobs survive client disconnects and agent restarts; on startup any job
left `running` is marked `interrupted` (non-idempotent handlers) or re-queued
(idempotent handlers). Every job may carry a unique idempotency key.

Deployment states (persisted, one `deployment_events` row per transition):

```
CREATED → INSPECTING → PLANNING → VALIDATING → AWAITING_APPROVAL → EXECUTING → VERIFYING → COMPLETED
   any non-terminal ──► FAILED | CANCELLED
   EXECUTING/VERIFYING/FAILED ──► ROLLING_BACK ──► ROLLED_BACK | AWAITING_MANUAL_RECOVERY
   AWAITING_APPROVAL ──► PLANNING (plan changed → approval invalidated)
```

Approvals bind to the SHA-256 of the canonical (key-sorted) manifest JSON.
Any change to the manifest changes the hash and invalidates the approval.

## 8. AI architecture

Each user message creates a durable `ai.respond` job. The orchestrator builds a minimal, redacted
context, calls an OpenAI-compatible provider (SSE streaming), validates each proposed tool call
(Zod `strict` schema + fixed AI capability set + target authorisation), runs read tools and creates
**pending approvals** for change tools, then loops (≤ `maxSteps`). Deltas, tool activity and messages
stream on `ai.stream`. Cancel, retry and emergency stop are supported. Details: [docs/AI_AGENT.md](docs/AI_AGENT.md).

## 9. Approvals

`approvals` rows bind a subject (`deployment.execute`, `deployment.rollback`, `backup.restore`,
`service.action`) to a plan hash, an expiry and a required capability. The phone signs
`pipilot-approval:v1:<id>:<planHash>:<decision>` with a biometric-bound Keystore key. The agent
verifies it, consumes the approval once, re-hashes the current plan and only then executes.
See [docs/SECURITY.md](docs/SECURITY.md).

## 10. Deployment engines

* **Docker:** one digest-pinned container per app with labels, limits and bind-mounted data. Upgrade
  keeps the old container aside until the new one is healthy.
* **Native:** verified artifact + generated `DynamicUser` unit, installed by a root oneshot helper
  unit that the agent may only *start* via polkit.
Both share planning, admission control, health verification and automatic rollback. See [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md).

## 11. Android app

```
:app ──► :feature-{dashboard, ai, deployments, services, docker, logs, terminal, files,
                   backups, network, processes, security, settings}
           │            each: ViewModel (StateFlow) + Compose screens, unit-tested with :testing fakes
           ▼
        :core (theme, components, charts, Markdown, Loadable/state helpers)
        :data (Retrofit/OkHttp REST, OkHttp WebSocket client with resume, SessionManager with
               token refresh, Keystore-encrypted DataStore, Room cache, repositories)
        :domain (models + repository interfaces, pure Kotlin)
```

* Manual DI (`AppContainer`). One `WsRealtimeClient` per session, started while the app is in the foreground.
* `BiometricApprovalSigner` implements `ApprovalSigner` with the Keystore EC key and `BiometricPrompt`.
* `AlertSyncWorker` (WorkManager, every 15 min, network required) shows alert notifications in the background.
  Live alerts arrive over the WebSocket while the app is open.
* Details: [docs/ANDROID.md](docs/ANDROID.md).

## 12. Multi-node readiness

Tables that describe infrastructure carry `node_id` (default `local`), and the
`nodes` table describes known nodes. Only the local node is implemented.
