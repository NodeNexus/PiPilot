# PiPilot AI — Security

## 1. Threat model

| Asset | Threat | Mitigation |
|---|---|---|
| Management API | Internet exposure | Bound to 127.0.0.1; reached via Tailscale Serve (tailnet ACLs + TLS). Optional opt-in LAN listener (`--with-lan`): HTTPS only, private peers only, forwarded headers stripped, same device tokens; the app trusts only the exact certificate fingerprint it learned over the trusted connection. No Funnel, no Cloudflare route. |
| Device credentials | Stolen phone / token theft | 15-min access tokens; refresh tokens rotated on every use; reuse of a rotated token revokes the whole token family; tokens encrypted (AES-256-GCM) with a non-exportable Android Keystore key; every approval needs a biometric-bound signature. |
| Pairing | Brute force of pairing code | 40-bit single-use code, 10-min expiry, stored as SHA-256, 5 attempts/min/IP rate limit, generated only from the Pi console. |
| Host (UniStick.Co) | Accidental or malicious disruption | Service/container registry; unregistered resources are invisible to control actions; existing resources can only be registered as `protected` (read-only); no generic shell. |
| Docker socket | Root-equivalent access | Socket never proxied; only fixed Engine API calls with validated IDs; control limited to PiPilot-managed or explicitly authorised containers. |
| Filesystem | Traversal, symlink escape, secret reads | Allow-listed roots, `realpath` containment check, `O_NOFOLLOW`, deny-list for credential files, read-only roots by default, size limits, atomic writes. |
| Approvals | Forged or replayed approvals, plan swapped after approval | ECDSA P-256 signature from a hardware-backed Keystore key usable only after biometric/device-credential auth; payload binds approval id + plan hash + decision; single use; expiry; the plan is re-hashed before execution. |
| Cloud LLM | Prompt injection / over-reach | Model only proposes tool calls; agent validates schema, capability and resource authorisation; sensitive tools require plan-hash-bound human approval; AI capability set is fixed in code. |
| Logs | Secret leakage | Pino redaction of auth fields + regex redaction (bearer tokens, JWTs, key=value secrets, private keys, cloud keys) on every log line streamed to clients or the LLM. |
| Database | Tampering / leakage | Dedicated DB, 0750 data dir; tokens and pairing codes stored only as SHA-256 hashes; no plaintext secrets in SQLite. |

## 2. Authentication

* **Pairing:** `sudo pipilot-pair owner` on the Pi prints a
  one-time code. Android posts it to `POST /api/v1/auth/pair` and receives an
  access token and a refresh token.
* **Access token:** HS256 JWT (`iss=pipilot`, `typ=access`, `sub=deviceId`,
  `sid=sessionId`, `role`, `exp ≤ 15 min`). Signed with a 256-bit key in
  `/var/lib/pipilot/secrets/token.key` (0600, generated on first start, never in the DB).
  Every request also checks that the session and device are still active.
* **Refresh token:** `<sessionId>.<256-bit random>`; only its SHA-256 is stored.
  Each refresh creates a new session row in the same *family* and marks the old
  one rotated. Presenting a rotated token ⇒ the family is revoked (theft signal).
* **Revocation:** logout, per-session revoke, and device revoke (all sessions).

## 3. Authorization

Roles map to capability sets (`src/auth/capabilities.js`):

| Capability | owner | operator | viewer | ai (fixed) |
|---|:-:|:-:|:-:|:-:|
| system:read, services:read, docker:read, logs:read, deployments:read, backups:read | ✓ | ✓ | ✓ | ✓ |
| services:control, docker:control | ✓ | ✓ | | via approval |
| files:read | ✓ | ✓ | | |
| files:write | ✓ | | | |
| terminal:use | ✓ | | | never |
| ai:use, deployments:approve, backups:create | ✓ | ✓ | | |
| backups:restore, services:register, devices:manage, settings:write, audit:read | ✓ | | | never |

Resource authorisation is separate from capabilities: a `services:control`
request still fails unless the target is in the registry, not `protected`, and
the action is in its permitted action list.

## 4. Human approvals

Every destructive or host-changing action (`deployment.execute`, `deployment.rollback`,
`backup.restore`, `service.action` proposed by the assistant) is an **approval**:

1. The agent computes a SHA-256 *plan hash* over the canonical plan and stores a pending approval
   (expiry `approvals.ttlSec`, default 30 min).
2. After pairing, the phone creates a P-256 key in the Android Keystore (alias `pipilot.approval.v1`,
   hardware-backed (TEE) where the device supports it, non-exportable). The key requires user authentication for **every**
   use (biometric strong or device credential, timeout 0) and is invalidated when new biometrics are
   enrolled. Its SPKI public key is registered with `PUT /auth/device-key`.
3. To decide, the phone shows the summary and a `BiometricPrompt` bound to a `Signature` object, then
   signs `pipilot-approval:v1:<approvalId>:<planHash>:<approve|reject>`.
4. The agent checks the capability for the subject, the device key, the signature, the plan hash,
   status `pending`, and expiry. Then it marks the approval consumed (single use) and re-computes the plan hash
   from current state before executing. If anything changed, the approval is invalidated.

The E2E test (`LiveAgentE2ETest`) checks against a live agent that a signature from a different key is refused.

## 5. Execution isolation

* No shell: `child_process.execFile`/`spawn` with argument arrays only, binaries
  from a fixed allow-list (`systemctl`, `journalctl`, `pm2`).
* Identifiers (unit names, container IDs, PM2 names) are validated with strict
  regexes and may not begin with `-` (option injection).
* The agent runs as `pipilot`; systemd unit control is granted by a polkit rule
  limited to start/stop/restart of `pipilot-*` units and units the owner lists explicitly
  (`deployment/templates/60-pipilot.rules`). Enable/disable is **not** granted, because
  polkit's `manage-unit-files` action carries no unit name and cannot be scoped; those
  API actions fail with a permission error unless the owner configures it deliberately.
* Docker socket access is opt-in (`install.sh --with-docker`). Membership of the
  `docker` group is root-equivalent on the host; PiPilot limits what it *does* with it
  through fixed Engine API calls and the registry, but a compromise of the agent
  process itself would be a host compromise. Without the opt-in, Docker features
  report `UNAVAILABLE`.
* The service has a resource ceiling (`MemoryMax=1G`, `CPUQuota=200%`, shared with Quick Deploy apps and tunnels) so it cannot
  starve UniStick.Co.
* The systemd unit uses `NoNewPrivileges`, `ProtectSystem=strict`,
  `ProtectHome=read-only`, `PrivateTmp` and explicit `ReadWritePaths`. The agent has **no sudo rights**.
* **Native deployments** need root only to install, remove or snapshot a unit. The agent starts
  root oneshot template units (`pipilot-unit-install@<name>`, `-remove@`, `-snapshot@`, allowed by
  the `pipilot-*` polkit rule). These run the reviewed helper `/usr/local/lib/pipilot/pipilot-unit-helper`,
  which re-validates the generated unit against an allow-list (`DynamicUser=yes`, no `User=`, no
  capabilities, no `+`/`!` exec prefixes, `pipilot-` name, marker comment). Deployed apps run as
  `DynamicUser` with `ProtectSystem=strict` and memory/CPU limits.
* **Terminal:** human-only (`terminal:use`, owner), **off by default** (`terminal.enabled`), max sessions
  per device, idle timeout (`terminal.idleTimeoutSec`). The shell runs as the unprivileged `pipilot` user
  inside the agent's sandbox, so it cannot sudo. Open/close and byte counts are audited, keystrokes are not.
  The AI has no access to it.

## 6. Secrets management

* No credentials in the repository; `.gitignore` excludes keys, DBs and env files.
* LLM API key: set from the app (Settings → AI assistant, owner only) through the write-only
  `PUT /settings/secrets/llm-api-key`. It is stored in `/var/lib/pipilot/secrets/llm-api-key.secret`
  (mode 0600, owner `pipilot`). It is **not** encrypted at rest: file permissions protect it, like
  `token.key`. The API only reports `configured: true|false`. Alternatively `PIPILOT_LLM_API_KEY`
  in `/etc/pipilot/secrets.env` (0600, systemd `EnvironmentFile`) takes precedence.
* The key is never in the APK, Android source, SQLite, git-tracked config, logs, audit details or
  LLM context (redaction also masks key-like strings).
* Android: access and refresh tokens are stored in DataStore, encrypted with AES-256-GCM using a
  Keystore key (`pipilot.tokens.v1`). `allowBackup=false` and data-extraction rules exclude all
  app data from cloud backup and device transfer. Cleartext HTTP is allowed only to emulator/localhost
  addresses (network security config).

## 7. Auditing

`audit_logs` records auth events, every mutating request, every denied request,
every approval decision and execution, terminal open/close, and every AI tool execution (actor `ai`): time, request ID, actor, action, resource,
outcome, redacted detail.

## 8. AI boundaries

The assistant's capability set is fixed in code (`AI_CAPABILITIES`: read capabilities + `backups:create`).
It has no shell, exec, file-write, settings, terminal, device or authorization tool. Approval tools only
create **pending** approvals. Only a human with the right capability and a biometric signature can execute them.
Emergency stop (any `ai:use` user) cancels all AI tasks; only an owner can clear it. See [AI_AGENT.md](AI_AGENT.md).

## 9. Security test evidence

* Agent: `npm test` covers token rotation and reuse detection, capability and registry denials, path traversal and
  symlink escapes, approval signature/plan-hash/expiry/single-use checks, AI tool denial, helper unit validation,
  redaction, and terminal gating.
* Android: `LiveAgentE2ETest` runs against a real agent: pairing, a signed rejection, a forged-key approval refused,
  and logout revoking the session.
* APK scan: no API keys, tokens or secrets in the APK. Debug logging interceptors and `android.util.Log` are not used.
