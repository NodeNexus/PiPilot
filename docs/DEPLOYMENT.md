# PiPilot AI: deployments

PiPilot installs **new** applications next to your existing services. It never modifies
UniStick.Co, its PM2 process, Cloudflare Tunnel, existing containers or existing systemd units.
Every deployment follows the same path, whether started from the Deploy screen or proposed by the assistant:

```
CREATED → INSPECTING → PLANNING → VALIDATING → AWAITING_APPROVAL ─(fingerprint)→ EXECUTING → VERIFYING → COMPLETED
     any non-terminal ──► FAILED | CANCELLED
     EXECUTING / VERIFYING failure ──► ROLLING_BACK ──► ROLLED_BACK | AWAITING_MANUAL_RECOVERY
```

Every transition is a row in `deployment_events` and an event on the `deployments.progress`
WebSocket topic. Each phase runs inside a durable job, so a deployment continues if the phone
disconnects. After an agent restart, interrupted deployments are moved to a safe state
(`FAILED`, or `AWAITING_MANUAL_RECOVERY` when the host may have been changed).

## Templates

| Template | Engines | Notes |
|---|---|---|
| `minecraft-java` | docker, native | Exact Minecraft version is verified against Mojang's manifest; EULA must be accepted; Java major version derived from the version |
| `gitea` | native | Official signed release binary; SHA-256 verified |
| `uptime-kuma` | docker | |
| `node-red` | docker | |
| `nginx-static` | docker | |
| `generic-docker` | docker | Generic image; digest pinned at plan time |

Parameters are a JSON Schema per template (`GET /deployments/templates`). The Android form is
generated from that schema and validated with the same rules before it is sent.

## Planning

1. **Version check.** The exact version must exist upstream (Mojang version manifest, Docker Hub
   tag + multi-arch digest for `linux/arm64`, GitHub release with SHA-256 asset). A missing
   version fails the plan and lists available versions. PiPilot never silently substitutes another version.
2. **Manifest.** A canonical manifest is built: name, engine, image digest or artifact URL + SHA-256,
   ports, memory/CPU limits, data paths, health check, backup schedule.
3. **Admission control** (`src/deployment/admission.js`), shown as pass/warn/fail checks:
   * memory: limit ≤ MemAvailable − `resources.reserveMemoryMb` (default 2048 MiB), and the
     sum of all PiPilot deployments ≤ `resources.maxDeploymentMemoryPct` of RAM (default 50 %);
   * disk: estimate ≤ free − `resources.reserveDiskMb` (default 4096 MiB);
   * ports: not listening, not published by a container, not used by another deployment,
     and not a protected port (22, 53, 80, 443, 7310, 7443, 41641);
   * CPU load and temperature: warnings;
   * Docker reachable (Docker engine only).
4. **Plan hash.** SHA-256 of the canonical manifest. The approval is bound to it. Any change creates a new plan.

## Approval

`AWAITING_APPROVAL` creates an approval (`deployment.execute`, capability
`deployments:approve`). The phone shows the summary (version, engine, memory, network
exposure, files, rollback plan) and signs the decision with its biometric-bound key. The agent
checks signature, plan hash, expiry (`approvals.ttlSec`, default 30 min) and single use.

## Docker engine

* Exactly one container `pipilot-<name>`, labelled `ai.pipilot.managed=true`, `ai.pipilot.deployment=<id>`, `ai.pipilot.app`, `ai.pipilot.template`, `ai.pipilot.version`.
* Image pulled **by digest**. Memory and CPU limits, restart policy `unless-stopped`, bounded JSON logs,
  `no-new-privileges`.
* Data bind-mounted from `/var/lib/pipilot/deployments/<name>/<volume>` so backups can read it.
* Ports published only on the selected exposure (`lan` = `0.0.0.0`, `localhost` = `127.0.0.1`).
  Nothing is exposed to the internet: there is no router, Funnel or Cloudflare configuration.
* Upgrades: the previous PiPilot container is renamed aside, the new one is started and health
  checked, and the old one is removed only after success. On failure the old one is restored.

## Native engine (no Docker)

* Artifact downloaded to staging and verified by SHA-256. Java apps need the matching
  `openjdk-<N>-jre-headless` (the installer checks; PiPilot does not install packages).
* A unit `pipilot-<name>.service` is **generated** from the validated manifest
  (`DynamicUser=yes`, `ProtectSystem=strict`, `NoNewPrivileges`, memory/CPU limits, state dir).
  No free text from the assistant reaches it.
* Installation is the only privileged step. The agent itself has no sudo and runs under
  `NoNewPrivileges`. It starts the root oneshot unit `pipilot-unit-install@<name>.service`
  through polkit, which may only start `pipilot-*` units. That unit runs
  `/usr/local/lib/pipilot/pipilot-unit-helper`, which re-validates the staged unit against an
  allow-list (name `pipilot-*.service`, marker comment, `DynamicUser=yes`, no `User=`, no `+`/`!`
  exec prefixes, no capabilities) before copying it to `/etc/systemd/system` and enabling it.
  The names `agent` and `unit-*` are reserved and cannot be deployed.
* Removal and state snapshots use `pipilot-unit-remove@` and `pipilot-unit-snapshot@` the same way.

## Verification and rollback

* After start, a TCP or HTTP health check must pass within the template's timeout. Otherwise the
  deployment rolls back automatically: the new container/unit is removed and the previous version
  restored. Data directories are kept.
* Manual rollback: **Deploy → app → Roll back…** creates a `deployment.rollback` approval. If the
  deployment was the first version, rollback removes it (data is kept).
* `AWAITING_MANUAL_RECOVERY` means automatic rollback could not finish. The event timeline says what
  is left; nothing else on the host is touched.

## Data backups

Each deployment has `backup: daily | none`. Daily backups copy the data directory with a
SHA-256 manifest (see [BACKUPS.md](BACKUPS.md)); **Back up data** on the deployment screen creates one on demand.

## API

`GET /deployments/templates` · `GET /deployments/version-check?template&version` ·
`POST /deployments` (plan, 202) · `GET /deployments` · `GET /deployments/{id}` ·
`GET /deployments/{id}/events?afterSeq` · `POST /deployments/{id}/cancel` ·
`POST /deployments/{id}/rollback-request` · `POST /approvals/{id}/decision`. See [API.md](API.md).
