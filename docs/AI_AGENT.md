# PiPilot AI: the assistant

The assistant answers questions about the Pi from **real telemetry** and can **propose**
changes. It can never execute a change by itself: every deployment, rollback, restore or
service restart becomes a pending approval that a human signs with their fingerprint on a
paired phone.

```
Android chat ──POST /ai/conversations/{id}/messages──► ai.respond job (durable)
      ▲                                                     │
      │ ai.stream (WS): task · delta · tool · message       ▼
      └───────────────────────────────────────────── orchestrator loop (≤ maxSteps)
                                                       │  1. build minimal, redacted context
                                                       │  2. call LLM (OpenAI-compatible, SSE)
                                                       │  3. validate each proposed tool call
                                                       │  4. run read tools / create approvals
                                                       ▼
                                              tool registry (26 typed tools)
```

## Provider

* Any **OpenAI-compatible** `/chat/completions` endpoint with tool calling (OpenAI, Azure OpenAI
  compatible gateways, OpenRouter, a local llama.cpp / Ollama / vLLM server, …).
* Configure it in **Settings → AI assistant** (owner): base URL (HTTPS, or HTTP only to
  `127.0.0.1`/`localhost`), model, temperature (0–2), max tool steps (1–16).
* **API key:** entered once in the app, sent to the Pi over the tailnet, stored in
  `/var/lib/pipilot/secrets/llm-api-key.secret` (mode 0600, readable only by the `pipilot` user).
  The API only reports `configured: true|false`, so the key is never returned to any client.
  It is not in the APK, Android source, SQLite, git-tracked config or logs.
  Alternatively set `PIPILOT_LLM_API_KEY` in `/etc/pipilot/secrets.env` (0600), which takes precedence.
* Streaming is used when available (Server-Sent Events). Otherwise the agent falls back to a single response.

## What the model sees

`contextManager.js` sends:
* a fixed system prompt (rules: inspect before answering, never invent numbers, no shell,
  changes are proposals only, protected production services, exact versions only);
* a short host summary (board, OS, memory, root disk, CPU load and temperature,
  number of registered services, PiPilot deployments);
* the conversation history (bounded: 30 messages / 60 000 characters);
* tool results, **redacted** (bearer tokens, JWTs, `key=value` secrets, private keys and
  cloud keys are masked) and truncated to 12 000 characters.

It never sees tokens, API keys, environment variables, file contents or full log files.

## Tools

The AI actor has a fixed capability set defined in code (`AI_CAPABILITIES` in
`src/auth/capabilities.js`): the read capabilities plus `backups:create`. No API call can widen it.
Every call is checked for its JSON schema (Zod, `strict`), its capability and its target, and is
recorded in `tool_executions` and `audit_logs` (actor `ai`).

| Kind | Tools |
|---|---|
| read | `get_system_overview`, `get_cpu_stats`, `get_memory_stats`, `get_disk_stats`, `get_network_stats`, `get_process_list`, `inspect_host`, `list_services`, `get_service_status`, `get_service_logs`, `list_docker_containers`, `inspect_container`, `get_container_logs`, `list_deployment_templates`, `check_application_version`, `validate_deployment_plan`, `execute_deployment`¹, `verify_deployment`, `list_backups`, `verify_backup`, `get_alerts` |
| write (non-destructive) | `create_backup` (always a new backup, never overwrites) |
| approval (creates a pending approval, changes nothing) | `request_deployment_approval`, `rollback_deployment`, `request_restore_approval`, `restart_service` |

¹ `execute_deployment` only **reports** whether the human has approved. It cannot start execution.

There is **no** shell, exec, file-write, settings, authorization or device tool.

## Approvals created by the assistant

When an approval tool runs, the orchestrator posts an `approval` card into the chat. It shows
the plan summary, a countdown and Approve/Reject buttons. Approve triggers the biometric prompt, and the
phone signs `pipilot-approval:v1:<approvalId>:<planHash>:approve` with its Keystore key. The
agent verifies the signature, the plan hash, expiry and single use before executing. If the plan
changes, the hash changes and the old approval is invalid. See [SECURITY.md](SECURITY.md).

## Tasks, streaming, cancel, retry

* Each message creates an `ai_tasks` row and an `ai.respond` job: it keeps running if the
  phone disconnects. Reopening the conversation shows `meta.activeTask` and resumes the live view.
* WS topic `ai.stream` events: `task` (queued/running/completed/failed/cancelled), `delta`
  (streamed text), `tool` (running → succeeded/failed/denied/rejected with duration),
  `message` (persisted message), `emergency-stop`.
* **Cancel:** `POST /ai/tasks/{id}/cancel` aborts the LLM request and any running tool.
* **Retry:** `POST /ai/tasks/{id}/retry` re-runs a failed task.
* On agent restart, tasks that were running are marked failed ("interrupted"); nothing is silently re-executed.

## Emergency stop

`Settings → AI assistant → STOP` (or `POST /ai/emergency-stop {active:true}`) cancels every
running AI task and refuses new ones until an owner clears it. The terminal, deployments and
approvals made by humans keep working.

## Testing without a real LLM

`agent/tests/ai.test.js` runs the whole loop against a real local HTTP server that speaks
the OpenAI streaming protocol (tool calls, deltas, errors), with no network access.
On Android, `feature-ai` tests cover the stream reducer and the chat ViewModel.
