# PiPilot Agent API (v1)

Base URL (over the tailnet): `https://<pi>.<tailnet>.ts.net:7443/api/v1`
Machine-readable schema: [`openapi.json`](openapi.json) (regenerate with `npm run openapi` in `agent/`).

## Conventions

| Topic | Rule |
|---|---|
| Auth | `Authorization: Bearer <accessToken>` on every route except `/health`, `/auth/pair` and `/auth/refresh`. |
| Success | `{ "ok": true, "data": …, "meta"?: { … } }` |
| Error | `{ "ok": false, "error": { "code", "message", "details"?, "requestId" } }` |
| Error codes | `VALIDATION_ERROR` 400 · `UNAUTHORIZED` 401 · `FORBIDDEN` 403 · `NOT_FOUND` 404 · `CONFLICT` / `IN_PROGRESS` 409 · `PAYLOAD_TOO_LARGE` 413 · `IDEMPOTENCY_MISMATCH` 422 · `RATE_LIMITED` 429 · `ADAPTER_ERROR` / `DOCKER_ERROR` 502 · `UNAVAILABLE` 503 · `TIMEOUT` 504 |
| Request IDs | Send `X-Request-Id` (8–64 chars `[A-Za-z0-9_-]`) or one is generated; always echoed in the response header and error body. |
| Idempotency | Mutating routes marked ⓘ accept `Idempotency-Key` (8–128 chars). Same key + same request ⇒ the original response is replayed (`Idempotent-Replayed: true`); same key + different request ⇒ 422. Keys expire after 24 h. |
| Pagination | Cursor-based where lists can grow without bound (`/audit`: `?limit&before`, `meta.nextCursor`). |
| Rate limits | 300 req/min per token (global); `/auth/pair` 5/min; `/auth/refresh` 30/min; control actions 20/min. |
| Timestamps | Unix epoch milliseconds. |

## Authentication flow

1. On the Pi: `sudo pipilot-pair owner` (or `operator`/`viewer`) → code `XXXX-XXXX` (10 min, single use; case and `O`/`0`, `I`/`L`/`1` are normalised).
2. `POST /auth/pair` `{ code, deviceName, platform:"android" }` →
   `{ device{id,name,role,capabilities}, accessToken, accessTokenExpiresIn, refreshToken, refreshTokenExpiresAt }`
3. Use the access token (15 min). Before expiry: `POST /auth/refresh` `{ refreshToken }` → new pair. **Always store the new refresh token**; reusing an old one revokes the whole session family.

## Endpoints

Capability shown in brackets. ⓘ = supports `Idempotency-Key`.

### System
| Method | Path | Notes |
|---|---|---|
| GET | `/health` | public; `{status, version, uptimeSec, database}` |
| GET | `/system/overview` [system:read] | dashboard summary |
| GET | `/system/snapshot` [system:read] | full latest telemetry sample |
| GET | `/system/cpu` · `/system/memory` · `/system/thermal` · `/system/storage` · `/system/network` · `/system/info` [system:read] | sections of the snapshot |
| GET | `/network/overview` [system:read] | interfaces, default route, Tailscale status, listening ports with owning process |
| GET | `/system/processes?limit=50&sort=cpu\|memory` [system:read] | CPU % computed between calls |
| GET | `/system/metrics/history?from&to&limit` [system:read] | 60 s resolution, retention 7 days |
| GET | `/system/database/integrity` [audit:read] | `PRAGMA integrity_check` + FK check |

Telemetry snapshot shape (abridged): `{ ts, intervalSec, system{hostname,arch,kernel,os,board,cpuModel,uptimeSec,bootTime,processes}, cpu{usagePercent,perCore[{core,usagePercent,mhz}],iowaitPercent,load{load1,load5,load15}}, memory{total,available,used,cached,usedPercent,swap{total,used}}, thermal{cpuCelsius,zones[],throttling{underVoltageNow,throttledNow,…}}, storage{filesystems[{mountpoint,fstype,total,used,available,usedPercent}],io[{device,readBps,writeBps}],health}, network{hasDefaultRoute,tailscaleUp,interfaces[{name,addresses,rxBps,txBps,…}],totals{rxBps,txBps}}, summary{cpuPercent,memUsedPercent,tempC,rootDiskUsedPercent,netRxBps,netTxBps} }`. Any value the host cannot provide is `null`; rate values are `null` on the first sample.

### Auth
| Method | Path | Notes |
|---|---|---|
| POST | `/auth/pair` | public |
| POST | `/auth/refresh` | public |
| POST | `/auth/logout` | revokes current session |
| GET | `/auth/me` | principal + capabilities |
| GET | `/auth/sessions` | own active sessions |
| DELETE | `/auth/sessions/:id` | own session, or any with devices:manage |
| GET | `/auth/devices` [devices:manage] | |
| DELETE | `/auth/devices/:id` [devices:manage] | revokes device and all its sessions |
| POST | `/auth/pairing-codes` [devices:manage] | `{role}` → invite another device |

### Services (systemd · PM2 · Docker via registry)
| Method | Path | Notes |
|---|---|---|
| GET | `/services?kind=` [services:read] | registered services with live status |
| GET | `/services/discover?kind=systemd\|pm2\|docker` [services:read] | what exists on the host (read-only) |
| POST | `/services/registry` [services:register] ⓘ | `{kind, ref, displayName?, owner:"pipilot"\|"external", permissions[], protected?, notes?}`; external ⇒ protected by default |
| PATCH | `/services/registry/:id` [services:register] | change permissions / protection |
| DELETE | `/services/registry/:id` [services:register] | |
| GET | `/services/:id` [services:read] | |
| POST | `/services/:id/actions` [services:control] ⓘ | `{action: start\|stop\|restart\|enable\|disable}`; refused unless registered, unprotected and permitted |
| GET | `/services/:id/logs?lines=` [logs:read] | redacted |

### Docker
| Method | Path | Notes |
|---|---|---|
| GET | `/docker/info` · `/docker/images` · `/docker/volumes` · `/docker/networks` [docker:read] | |
| GET | `/docker/containers` [docker:read] | includes `registered`, `protected`, `permissions` |
| GET | `/docker/containers/:ref` [docker:read] | env vars stripped (`envVarCount` only) |
| GET | `/docker/containers/:ref/stats` [docker:read] | cpuPercent, memory, net, pids |
| GET | `/docker/containers/:ref/logs?lines&since` [logs:read] | registered containers only; redacted |
| POST | `/docker/containers/:ref/actions` [docker:control] ⓘ | `{action: start\|stop\|restart}`; authorised by registered name |
| GET | `/docker/images/:ref` [docker:read] | architecture/variant for compatibility checks |

### Files (allow-listed roots)
| Method | Path | Notes |
|---|---|---|
| GET | `/files/roots` [files:read] | |
| GET | `/files/list?root&path` · `/files/stat` [files:read] | |
| GET | `/files/content?root&path` [files:read] | ≤ 2 MiB; `{content, encoding: utf8\|base64, sha256, mtime}` |
| PUT | `/files/content` [files:write] ⓘ | `{root, path, content, encoding?, expectedSha256?, createOnly?}`; atomic; 409 if file changed |
| POST | `/files/mkdir` · `/files/rename` [files:write] | |
| PUT | `/files/upload?root&path&overwrite=false` [files:write] | raw `application/octet-stream`, size-capped |
| GET | `/files/download?root&path` [files:read] | stream |

### Logs, notifications, tasks, deployments, audit
| Method | Path | Notes |
|---|---|---|
| GET | `/logs/sources` [logs:read] | |
| GET | `/logs?source=pipilot\|kernel\|journal\|pm2\|docker&ref&lines&level&q` [logs:read] | non-PiPilot sources need a registered `ref` |
| GET | `/notifications/alerts?open=true` [notifications:read] | |
| POST | `/notifications/alerts/:id/ack` [notifications:read] | |
| GET | `/notifications/rules` · PUT `/notifications/rules/:id` [settings:write] | thresholds for cpu_pct, temp_c, mem_used_pct, disk_used_pct |
| GET | `/tasks?status` · `/tasks/:id` [deployments:read] | durable background jobs |
| POST | `/tasks` [audit:read] ⓘ | `{kind:"maintenance.db_integrity"}` |
| POST | `/tasks/:id/cancel` [deployments:approve] | running tasks stop at a safe point; completed steps are not undone |
| GET | `/audit?limit&before` [audit:read] | |

### AI assistant [ai:use]
| Method | Path | Notes |
|---|---|---|
| GET | `/ai/status` | `{enabled, emergencyStop, providerConfigured, provider, defaultModel, models}` |
| GET | `/ai/models` | `{defaultModel, models:[{id,label,model,host,usable,availableTokens,unlimited,remainingRequests,usedToday,dailyTokens,cooldownUntil,lastError}]}`; never any key |
| GET | `/ai/tools` | the 26 tools with kind and capability |
| GET/POST | `/ai/conversations` | own conversations; POST `{title?}` |
| GET/DELETE | `/ai/conversations/:id` | DELETE archives |
| GET | `/ai/conversations/:id/messages?after&limit` | `meta.activeTask` when a task is running |
| POST | `/ai/conversations/:id/messages` ⓘ | `{content, model?}` (`model` = a model id or `auto`; default is the `ai.defaultModel` setting) → 202 `{message, task}`; the answer streams on `ai.stream` |
| GET | `/ai/tasks/:id` · POST `/ai/tasks/:id/cancel` · POST `/ai/tasks/:id/retry` | |
| POST | `/ai/emergency-stop` | `{active}`; clearing needs settings:write (owner) |

### Deployments
| Method | Path | Notes |
|---|---|---|
| GET | `/deployments/templates` [deployments:read] | templates with JSON-Schema parameters and engines |
| GET | `/deployments/version-check?template&version` [deployments:read] | checks the exact version upstream |
| GET | `/deployments/host` [deployments:read] | admission inputs (memory, disk, ports, Docker) |
| POST | `/deployments` [deployments:approve] ⓘ | `{template, engine, params}` → 202, plans and ends in `AWAITING_APPROVAL` |
| GET | `/deployments` · `/deployments/:id` · `/deployments/:id/events?afterSeq` [deployments:read] | |
| POST | `/deployments/:id/cancel` [deployments:approve] | before execution |
| POST | `/deployments/:id/rollback-request` [deployments:approve] | creates a `deployment.rollback` approval |

### Approvals
| Method | Path | Notes |
|---|---|---|
| GET | `/approvals?status&limit` · `/approvals/:id` [deployments:read] | |
| POST | `/approvals/:id/decision` | `{decision: approve\|reject, planHash, signature, reason?}`. Capability by subject: `deployment.*` → deployments:approve, `backup.restore` → backups:restore, `service.action` → services:control. `signature` = base64 DER ECDSA P-256/SHA-256 over `pipilot-approval:v1:<id>:<planHash>:<decision>` with the device's registered key. Approve executes the action. |
| GET/PUT | `/auth/device-key` | `{publicKey}` (SPKI DER base64, P-256). Replacing the key invalidates nothing already decided |

### Backups
| Method | Path | Notes |
|---|---|---|
| GET | `/backups?kind&limit` · `/backups/:id` [backups:read] | the on-disk path is never returned |
| POST | `/backups` [backups:create] ⓘ | `{kind: database\|config\|manifests\|deployment-data, deploymentId?, label?}` → 202 job |
| POST | `/backups/:id/verify` [backups:read] | 202 job: re-hash and integrity check |
| GET | `/backups/:id/restore-plan` [backups:read] | |
| POST | `/backups/:id/restore-request` [backups:restore] | creates a `backup.restore` approval |

### App updates
| Method | Path | Notes |
|---|---|---|
| GET | `/updates/android` [system:read] | `{latest: {appId, versionCode, versionName, sha256, size, notes, publishedAt} \| null}` |
| GET | `/updates/android/apk` [system:read] | the APK; `x-sha256` header |
| PUT | `/updates/android?versionCode&versionName&notes` [settings:write] | raw APK body (≤ 200 MiB); versionCode must increase; 201 |

### Settings and terminal
| Method | Path | Notes |
|---|---|---|
| GET | `/settings` [system:read] | typed values, defaults, descriptions; `secrets.llmApiKey.configured` only |
| PUT | `/settings/:key` [settings:write] | `{value}` validated per key |
| PUT/DELETE | `/settings/secrets/llm-api-key` [settings:write] | write-only: `{value}`; never returned (legacy single provider) |
| PUT/DELETE | `/settings/secrets/llm-key/:id` [settings:write] | per-model key, write-only; the model must already exist in `ai.models` |
| GET | `/terminal/sessions` [terminal:use] | open sessions. The terminal itself runs over the WebSocket (below) |
| DELETE | `/files` [files:write] | `{root, path, confirm}`: a file or an empty directory; `confirm` must equal the name |

### GitHub quick deploy and quick tunnels
`/github/status|token|repos`, `/projects`, `/projects/{id}/(start|stop|cancel|tunnel|logs)`, `/tunnels`. A deploy is planned
by `POST /projects` and executes only after the `project.deploy` approval is signed. Full flow and safety notes: [TUNNELS.md](TUNNELS.md).

## WebSocket — `GET /api/v1/ws`

Authenticate the upgrade request with the same `Authorization: Bearer` header (401 otherwise).

Client → server:
```json
{"op":"subscribe","topics":["system.metrics","tasks.progress"],"resume":{"tasks.progress":41}}
{"op":"unsubscribe","topics":["system.metrics"]}
{"op":"ping"}
{"op":"logs.follow","id":"s1","source":"journal|kernel|pipilot|docker|pm2","ref":"pipilot-x.service"}
{"op":"logs.stop","id":"s1"}
{"op":"terminal.open","id":"t1","cols":80,"rows":24}          // owner, terminal.enabled
{"op":"terminal.input","sessionId":"…","data":"<base64>"}
{"op":"terminal.resize","sessionId":"…","cols":100,"rows":30}
{"op":"terminal.close","sessionId":"…"}
```
Server → client:
```json
{"op":"hello","ts":…,"topics":[…allowed topics…]}
{"op":"subscribed","topics":[…],"seqs":{"tasks.progress":44}}
{"op":"event","topic":"system.metrics","seq":1234,"ts":…,"data":{…snapshot…}}
{"op":"event","topic":"logs.stream","stream":"s1","data":{"ts","level","source","message"}}
{"op":"resync","topic":"tasks.progress","seq":44}   // gap too old: refetch via REST
{"op":"error","ref":"<msg id>","code":"FORBIDDEN|UNKNOWN_TOPIC|BAD_MESSAGE|TERMINAL_DISABLED|…","message":"…"}
{"op":"terminal.opened","sessionId":"…","cols":80,"rows":24,"idleTimeoutSec":900}  · {"op":"terminal.output","sessionId":"…","data":"<base64>"}  · {"op":"terminal.exit","sessionId":"…","reason":"…"}
{"op":"pong","ts":…}
```

| Topic | Capability | Delivery |
|---|---|---|
| `system.metrics` | system:read | every 2 s; lossy under backpressure |
| `system.alerts` | notifications:read | reliable (`{type: opened\|resolved, alert}`) |
| `services.status` | services:read | after control actions |
| `docker.events` | docker:read | container lifecycle events |
| `logs.stream` | logs:read | via `logs.follow`; lossy; redacted |
| `ai.stream` | ai:use | own conversations: `task`, `delta`, `tool`, `message`, `emergency-stop` |
| `tasks.progress` | deployments:read | job state changes |
| `deployments.progress` | deployments:read | each lifecycle transition |

Close codes: `4001` token expired / session revoked → refresh, reconnect, resubscribe with `resume`. `1013` client too slow → reconnect with `resume`. `1001` agent shutting down. Server pings every 30 s.

### Multiple AI models and Auto
Settings `ai.models` (up to 12: `{id,label,baseUrl,model,dailyTokens?,enabled}`) and `ai.defaultModel` (`auto` or an id). Each model has its own key. **Auto** tries usable models best-first by tokens still available: the provider's `x-ratelimit-remaining-tokens` header (Groq, OpenRouter, OpenAI-style), minus nothing else, or the optional `dailyTokens` budget minus tokens PiPilot used today (UTC); the tighter figure wins, local models count as unlimited, models with no known figure rank after those with one. On 429/5xx/network/auth errors Auto fails over to the next model (only if no text was streamed yet) and benches the failed one (`retry-after`, else 60 s for 429, 5 min for a bad key/model, 30 s for outages). A named model never fails over. The model that answered is stored in the message metadata. With no `ai.models`, the legacy `ai.provider` + `llm-api-key` still works as a single model named `default`.

