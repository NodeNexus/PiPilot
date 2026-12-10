# PiPilot AI: database

PiPilot has its **own** SQLite database. It never opens, reads or writes the
UniStick.Co database.

| | |
|---|---|
| File | `/var/lib/pipilot/pipilot.db` (`<dataDir>/pipilot.db`) |
| Driver | `better-sqlite3` (synchronous, in-process) |
| Pragmas | `journal_mode=WAL`, `foreign_keys=ON`, `busy_timeout=5000`, `synchronous=NORMAL` |
| Migrations | `agent/migrations/NNN_name.sql`, applied in order at startup inside one transaction each, tracked in `schema_migrations` |
| Time | All timestamps are Unix epoch **milliseconds** (`INTEGER`) |
| JSON | JSON columns are `TEXT` with a `json_valid()` `CHECK` constraint |
| Multi-node | Infrastructure tables carry `node_id` (default `local`); only the local node exists today |

Migrations also run automatically at every start. Manually (applies pending migrations, then an integrity check):
`sudo -u pipilot PIPILOT_CONFIG=/etc/pipilot/config.json node /opt/pipilot/agent/src/database/cli.js migrate` (or `check` for the read-only integrity check).

## What is never stored in the database

* Plaintext tokens or pairing codes: only SHA-256 hashes (`sessions.refresh_token_hash`, `pairing_codes.code_hash`).
* The token signing key: it lives in `secrets/token.key` (0600).
* The LLM API key: it lives in `secrets/llm-api-key.secret` (0600, readable only by the `pipilot` user) or `/etc/pipilot/secrets.env`.
  The settings API only reports `configured: true|false`.
* Environment variable values of containers (only a count is returned to clients).

## Tables

### Identity and sessions
| Table | Purpose | Key columns |
|---|---|---|
| `nodes` | Known hosts (multi-node ready) | `id` (`local`), `is_local` |
| `devices` | Paired phones | `role` (owner/operator/viewer), optional `capabilities` restriction, `public_key` (SPKI base64 approval key), `revoked_at` |
| `pairing_codes` | One-time codes | `code_hash` (unique), `expires_at`, `used_at`, `used_by` |
| `sessions` | Refresh-token sessions | `family_id` (rotation family), `refresh_token_hash`, `rotated_at`, `revoked_at`, `revoked_reason` |
| `idempotency_keys` | Replay protection for mutating requests | (`actor_id`, `key`), `request_hash`, stored response |

### AI
| Table | Purpose |
|---|---|
| `conversations` | Chat threads per device (`archived_at`, `last_task_id`) |
| `messages` | `role` user/assistant/tool/system; `kind` text, tool_call, tool_result, approval, error; `metadata` JSON (tool calls, approval id, task id) |
| `ai_tasks` | One durable task per user message: status, `cancel_requested`, error |
| `task_steps` | Ordered steps of a task (LLM calls, tool executions) |
| `tool_executions` | Every tool call: **redacted** arguments, status, duration, linked approval |

### Operations
| Table | Purpose |
|---|---|
| `jobs` | Durable background queue (`queued → running → succeeded/failed/cancelled/interrupted`), idempotency key, attempts |
| `approvals` | Human approvals: `subject`, `plan_hash`, `status` (pending/approved/rejected/expired/consumed/invalidated), `expires_at`, `summary`, `requested_by`, `target_id` |
| `deployments` | One row per deployment attempt: `state`, `manifest`, `plan`, `request`, `result`, `error`, `previous_deployment_id` (for rollback) |
| `deployment_events` | Append-only state transitions and progress (`seq` unique per deployment) |
| `service_registry` | Services PiPilot may see or control: `kind`, `ref`, `owner` (pipilot/external), `protected`, `permissions` |
| `container_registry` | Containers created by PiPilot (`managed_by`, `deployment_id`) |
| `backup_records` | Backups: `kind`, `path` (never returned by the API), `sha256` of the manifest, `status`, `file_count`, `retention_until` |

### Telemetry, alerts, audit, settings
| Table | Purpose |
|---|---|
| `system_metrics` | One compact row per minute (CPU, load, memory, swap, temperature, disk, network). Pruned after `telemetry.retentionDays` (default 7). |
| `notification_rules` | Alert thresholds (`metric`, `comparator`, `threshold`, `duration_sec`, `severity`, `enabled`) |
| `alerts` | Raised alerts (`resolved_at`, `acknowledged_at`) |
| `audit_logs` | Every auth event, mutating request, denial and AI tool call: actor, action, resource, outcome, redacted detail, IP |
| `app_settings` | Typed settings (validated by Zod on read and write); see `agent/src/settings/settings.js` |

## Default rows

* `nodes`: `local`.
* `notification_rules`: CPU, memory, temperature and disk defaults (migration 001), plus `swap_used_pct >= 80 for 300 s` (migration 002).

## Backups and restore

* `backup.create` (kind `database`) uses SQLite's **online backup API**, so the agent keeps running and the copy is consistent.
* Restoring the database never overwrites the live file while it is open. The verified copy is staged as
  `pipilot.db.restore-pending`. At the next agent start `applyPendingRestore()` keeps the old database as
  `pipilot.db.pre-restore-<timestamp>` (with its `-wal`/`-shm` files) and swaps the new one in **before** opening it. See [BACKUPS.md](BACKUPS.md).

## Inspecting by hand (read-only)

```bash
sudo -u pipilot sqlite3 -readonly /var/lib/pipilot/pipilot.db '.tables'
sudo -u pipilot sqlite3 -readonly /var/lib/pipilot/pipilot.db \
  "SELECT datetime(ts/1000,'unixepoch'), actor_type, action, outcome FROM audit_logs ORDER BY id DESC LIMIT 20;"
```
