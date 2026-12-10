# PiPilot AI: backups

PiPilot backs up **its own** data and the data of applications **it deployed**. It does not
touch, replace or schedule anything for the existing backup infrastructure on the Pi, and it never
backs up or restores the UniStick.Co database.

## Layout

Backups are immutable directories under `<dataDir>/backups` (default `/var/lib/pipilot/backups`):

```
/var/lib/pipilot/backups/
  20261205-031500-database-1a2b3c4d/
    MANIFEST.json        { id, kind, source, createdAt, files: [{ path, size, sha256 }] }
    data/pipilot.db
  20261205-031502-deployment-data-9f8e7d6c/
    MANIFEST.json
    data/...
  restores/              isolated staging for restores
  native-staging/        temporary copies made by the native snapshot helper
```

* Directories are created with `mkdir` and files copied with `COPYFILE_EXCL`, so an existing backup is never overwritten.
* Symlinks in a source are skipped and never followed.
* `backup_records` stores kind, status, file count, size, the SHA-256 of `MANIFEST.json` and
  `retention_until`. The on-disk path is never returned by the API.

## Kinds

| Kind | Source | How |
|---|---|---|
| `database` | `pipilot.db` | SQLite **online backup API**: a consistent copy while the agent runs (WAL) |
| `config` | `/etc/pipilot/config.json` | File copy. Secrets are **not** included (`secrets/`, `secrets.env`) |
| `manifests` | `deployments` table | JSON export of all deployment manifests and plan hashes |
| `deployment-data` (Docker) | `/var/lib/pipilot/deployments/<name>/` | Tree copy of the bind-mounted data |
| `deployment-data` (native) | `/var/lib/pipilot-<name>/` (root-owned `DynamicUser` state) | The agent starts `pipilot-unit-snapshot@<name>.service` through polkit. The root helper copies the state to `native-staging/<name>-<ts>`, the agent copies that into the backup and deletes the staging copy |

## Creating

* **App:** Backups → **New backup** (kind; deployment for `deployment-data`), or **Back up data** on a deployment.
* **Assistant:** `create_backup`. This is the only write tool the AI has. It always creates a new backup.
* **API:** `POST /backups {kind, deploymentId?, label?}` returns a `backup.create` job (202). Progress is reported on the `jobs` topic.
* Capability: `backups:create` (owner, operator, AI).

## Schedule and retention

The maintenance loop (every 5 minutes) enqueues durable jobs:

* `database` daily when `backups.dailyDatabase` is on (default on);
* `deployment-data` daily for each deployment whose manifest has `backup.schedule = daily` (both engines).

Retention: backups older than `backups.retentionDays` (default 14) are deleted. The newest
`backups.minKeep` (default 3) per kind/deployment are **always** kept. A failed backup raises an alert.

## Verifying

`POST /backups/{id}/verify` (Backups → Verify) re-hashes every file against `MANIFEST.json`
and checks the manifest hash, and for database copies runs `PRAGMA integrity_check`.

## Restoring

A restore is destructive, so it always needs a **signed human approval** (`backup.restore`, capability `backups:restore`, owner only by default):

1. `GET /backups/{id}/restore-plan` shows the target and the steps. The plan hash is bound into the approval.
2. `POST /backups/{id}/restore-request` creates the approval. The AI tool `request_restore_approval` does the same and never applies anything.
3. The owner approves with biometrics. Then the agent:
   * copies the backup into `backups/restores/<id>-<ts>` and **re-verifies every hash**. On any mismatch nothing is applied.
   * **database:** stages the copy as `pipilot.db.restore-pending`. At the next agent start, before the database is opened, the current file (with `-wal`/`-shm`) is kept as `pipilot.db.pre-restore-<ts>` and the restored one is swapped in. Restart with `sudo systemctl restart pipilot-agent`.
   * **deployment-data (Docker):** stops the deployment, moves the current data to `<dir>.pre-restore-<ts>` (not deleted), moves the verified data into place, and starts the deployment.
   * **deployment-data (native), config, manifests:** **staged only** in `backups/restores/…`. Apply by hand, for example for a native app:
     ```bash
     sudo systemctl stop pipilot-<name>.service
     sudo cp -a /var/lib/pipilot-<name> /var/lib/pipilot-<name>.pre-restore-$(date +%s)   # DynamicUser state (may be /var/lib/private/…)
     sudo rsync -a --delete /var/lib/pipilot/backups/restores/<id>-<ts>/ /var/lib/pipilot-<name>/
     sudo systemctl start pipilot-<name>.service
     ```

## Off-device copies

PiPilot keeps backups on the Pi only. To copy them elsewhere, include `/var/lib/pipilot/backups`
in your **existing** backup job. PiPilot does not change that job.
