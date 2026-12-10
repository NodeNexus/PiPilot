import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import Database from 'better-sqlite3';
import { badRequest, conflict, notFound } from '../utils/errors.js';
import { canonicalJson } from '../deployment/stateMachine.js';

/**
 * Backups are immutable snapshot directories:
 *   <backupDir>/<yyyymmdd-hhmmss>-<kind>-<id8>/
 *       MANIFEST.json   { id, kind, source, createdAt, files:[{path,size,sha256}] }
 *       data/...        copied files
 * - The PiPilot DB is copied with SQLite's online backup API (consistent under WAL).
 * - Directories are created with mkdir (fails if present): nothing is ever overwritten.
 * - Verification re-hashes every file and integrity-checks database copies.
 * - Restores always land in an isolated staging directory first and are verified there.
 */
export const KINDS = ['database', 'config', 'manifests', 'deployment-data'];

async function hashFile(file) {
  const h = crypto.createHash('sha256');
  await new Promise((res, rej) => fs.createReadStream(file).on('data', (c) => h.update(c)).on('end', res).on('error', rej));
  return h.digest('hex');
}

function walk(dir, base = dir) {
  const out = [];
  for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
    const p = path.join(dir, e.name);
    if (e.isSymbolicLink()) continue; // never follow links out of the source
    if (e.isDirectory()) out.push(...walk(p, base));
    else if (e.isFile()) out.push(path.relative(base, p));
  }
  return out;
}

async function copyTree(src, dst, { signal } = {}) {
  const files = walk(src);
  for (const rel of files) {
    signal?.throwIfAborted();
    const to = path.join(dst, rel);
    fs.mkdirSync(path.dirname(to), { recursive: true });
    fs.copyFileSync(path.join(src, rel), to, fs.constants.COPYFILE_EXCL);
  }
  return files;
}

export function createBackupService({ db, config, settings, deployments, alerts, logger, clock = () => Date.now(), configFile = process.env.PIPILOT_CONFIG, nativeSnapshot = null }) {
  const root = config.backupDir;
  const decode = (r) => r && { ...r };

  const get = (id) => {
    const r = decode(db.prepare('SELECT * FROM backup_records WHERE id = ?').get(id));
    if (!r) throw notFound('Backup not found');
    return r;
  };

  function insideRoot(p) {
    const rel = path.relative(root, p);
    return rel && !rel.startsWith('..') && !path.isAbsolute(rel);
  }

  /** Create a backup. Returns the completed record. */
  async function create({ kind, deploymentId = null, label = null, signal } = {}) {
    if (!KINDS.includes(kind)) throw badRequest('Unknown backup kind');
    fs.mkdirSync(root, { recursive: true, mode: 0o750 });
    const id = crypto.randomUUID();
    const stamp = new Date(clock()).toISOString().replace(/[-:]/g, '').replace('T', '-').slice(0, 15);
    const dir = path.join(root, `${stamp}-${kind}-${id.slice(0, 8)}`);
    fs.mkdirSync(dir, { mode: 0o750 }); // throws EEXIST rather than overwriting
    const dataDir = path.join(dir, 'data');
    fs.mkdirSync(dataDir);
    let source;
    db.prepare(`INSERT INTO backup_records (id, node_id, kind, source, path, status, created_at, label, deployment_id)
      VALUES (?, ?, ?, ?, ?, 'running', ?, ?, ?)`).run(id, config.nodeId, kind, kind, dir, clock(), label, deploymentId);
    try {
      switch (kind) {
        case 'database': {
          source = config.dbPath;
          await db.backup(path.join(dataDir, 'pipilot.db'));
          break;
        }
        case 'config': {
          source = configFile ?? '(none)';
          if (configFile && fs.existsSync(configFile)) fs.copyFileSync(configFile, path.join(dataDir, 'config.json'), fs.constants.COPYFILE_EXCL);
          fs.writeFileSync(path.join(dataDir, 'settings.json'), JSON.stringify(db.prepare('SELECT key, value FROM app_settings').all(), null, 2));
          fs.writeFileSync(path.join(dataDir, 'service_registry.json'), JSON.stringify(db.prepare('SELECT * FROM service_registry').all(), null, 2));
          break;
        }
        case 'manifests': {
          source = 'deployments';
          const rows = db.prepare('SELECT id, name, app_key, version, engine, state, manifest, plan_hash, created_at FROM deployments').all();
          fs.writeFileSync(path.join(dataDir, 'deployments.json'), JSON.stringify(rows.map((r) => ({ ...r, manifest: r.manifest ? JSON.parse(r.manifest) : null })), null, 2));
          break;
        }
        case 'deployment-data': {
          if (!deploymentId) throw badRequest('deploymentId is required');
          const d = deployments.get(deploymentId);
          if (!d.manifest) throw badRequest('Deployment has no manifest');
          if (d.engine === 'native') {
            // Native state lives in a root-owned DynamicUser directory: the snapshot helper copies it out.
            if (!nativeSnapshot) throw badRequest('Native state snapshots are not available');
            const snap = await nativeSnapshot(d.manifest);
            source = `/var/lib/pipilot-${d.manifest.name}`;
            try { await copyTree(snap, dataDir, { signal }); } finally { fs.rmSync(snap, { recursive: true, force: true }); }
            break;
          }
          const src = path.join(config.dataDir, 'deployments', d.manifest.name);
          if (!fs.existsSync(src)) throw badRequest('Deployment has no persistent data directory');
          source = src;
          await copyTree(src, dataDir, { signal });
          break;
        }
      }
      const files = [];
      for (const rel of walk(dataDir)) {
        const abs = path.join(dataDir, rel);
        files.push({ path: rel.split(path.sep).join('/'), size: fs.statSync(abs).size, sha256: await hashFile(abs) });
      }
      const manifest = { version: 1, id, kind, source, deploymentId, createdAt: clock(), files };
      fs.writeFileSync(path.join(dir, 'MANIFEST.json'), JSON.stringify(manifest, null, 2), { flag: 'wx' });
      const size = files.reduce((a, f) => a + f.size, 0);
      const manifestSha = crypto.createHash('sha256').update(canonicalJson(manifest)).digest('hex');
      db.prepare("UPDATE backup_records SET status = 'completed', source = ?, size_bytes = ?, sha256 = ?, file_count = ?, retention_until = ? WHERE id = ?")
        .run(source, size, manifestSha, files.length, clock() + settings.get('backups.retentionDays') * 86_400_000, id);
      return get(id);
    } catch (err) {
      db.prepare("UPDATE backup_records SET status = 'failed', error = ? WHERE id = ?").run(String(err.message).slice(0, 500), id);
      alerts?.raise({ kind: 'backup_failure', severity: 'warning', message: `Backup (${kind}) failed: ${err.message}` });
      throw err;
    }
  }

  function readManifest(rec) {
    const p = path.join(rec.path, 'MANIFEST.json');
    if (!insideRoot(rec.path) || !fs.existsSync(p)) return null;
    return JSON.parse(fs.readFileSync(p, 'utf8'));
  }

  /** Re-hash every file and, for databases, run integrity_check on the copy. */
  async function verify(id) {
    const rec = get(id);
    if (!['completed', 'verified', 'corrupt'].includes(rec.status)) throw conflict(`Backup is ${rec.status}`);
    const problems = [];
    const manifest = readManifest(rec);
    if (!manifest) problems.push('MANIFEST.json missing');
    else {
      const sha = crypto.createHash('sha256').update(canonicalJson(manifest)).digest('hex');
      if (sha !== rec.sha256) problems.push('manifest checksum mismatch');
      for (const f of manifest.files) {
        const abs = path.join(rec.path, 'data', f.path);
        if (!fs.existsSync(abs)) { problems.push(`missing ${f.path}`); continue; }
        if ((await hashFile(abs)) !== f.sha256) problems.push(`hash mismatch ${f.path}`);
      }
      if (rec.kind === 'database') {
        try {
          const copy = new Database(path.join(rec.path, 'data', 'pipilot.db'), { readonly: true, fileMustExist: true });
          const r = copy.pragma('integrity_check', { simple: true });
          copy.close();
          if (r !== 'ok') problems.push(`sqlite integrity: ${r}`);
        } catch (err) { problems.push(`sqlite open failed: ${err.message}`); }
      }
    }
    const status = problems.length ? 'corrupt' : 'verified';
    db.prepare('UPDATE backup_records SET status = ?, verified_at = ?, error = ? WHERE id = ?').run(status, clock(), problems.length ? problems.join('; ').slice(0, 500) : null, id);
    if (problems.length) alerts?.raise({ kind: 'backup_failure', severity: 'critical', message: `Backup ${id.slice(0, 8)} failed verification` });
    return { ...get(id), problems };
  }

  /** Plan for a restore: what will happen, bound into the approval hash. */
  function restorePlan(id) {
    const rec = get(id);
    if (rec.status !== 'verified' && rec.status !== 'completed') throw conflict(`Backup is ${rec.status}; verify it first`);
    const manifest = readManifest(rec);
    if (!manifest) throw conflict('Backup manifest missing');
    let target, steps;
    switch (rec.kind) {
      case 'database':
        target = `${config.dbPath} (swapped in on next agent start; current DB kept as .pre-restore)`;
        steps = ['Copy to isolated staging and verify hashes', 'Stage as pipilot.db.restore-pending', 'Agent swaps it in at next restart, keeping the current DB'];
        break;
      case 'deployment-data': {
        const d = deployments.get(rec.deployment_id);
        if (d.engine === 'native') {
          target = path.join(root, 'restores', id);
          steps = ['Copy to isolated staging and verify hashes', `Native service state is root-owned, so files are staged only: stop pipilot-${d.manifest.name}.service and copy them back as root (docs/BACKUPS.md)`];
          break;
        }
        target = path.join(config.dataDir, 'deployments', d.manifest.name);
        steps = ['Copy to isolated staging and verify hashes', `Stop PiPilot deployment ${d.manifest.name}`, 'Move current data aside to data.pre-restore-<time> (not deleted)', 'Move verified data into place', 'Start the deployment again'];
        break;
      }
      default:
        target = path.join(root, 'restores', id);
        steps = ['Copy to isolated staging and verify hashes (files are not applied automatically)'];
    }
    return { backupId: id, kind: rec.kind, manifestSha256: rec.sha256, fileCount: manifest.files.length, sizeBytes: rec.size_bytes, target, steps, overwrites: false };
  }

  /** Execute an approved restore. `stopDeployment`/`startDeployment` come from the deployment service. */
  async function restore(id, { stopDeployment, startDeployment, signal } = {}) {
    const rec = get(id);
    const plan = restorePlan(id);
    const staging = path.join(root, 'restores', `${id}-${clock()}`);
    fs.mkdirSync(staging, { recursive: true });
    await copyTree(path.join(rec.path, 'data'), staging, { signal });
    const manifest = readManifest(rec);
    for (const f of manifest.files) {
      if ((await hashFile(path.join(staging, f.path))) !== f.sha256) throw conflict(`Staged file ${f.path} failed verification; nothing was applied`);
    }
    if (rec.kind === 'database') {
      const pending = `${config.dbPath}.restore-pending`;
      if (fs.existsSync(pending)) throw conflict('A database restore is already pending');
      fs.copyFileSync(path.join(staging, 'pipilot.db'), pending, fs.constants.COPYFILE_EXCL);
      return { ...plan, staging, applied: 'pending-restart' };
    }
    if (rec.kind === 'deployment-data' && deployments.get(rec.deployment_id).engine !== 'native') {
      const target = plan.target;
      await stopDeployment?.(rec.deployment_id);
      const aside = `${target}.pre-restore-${clock()}`;
      if (fs.existsSync(target)) fs.renameSync(target, aside);
      fs.renameSync(staging, target);
      await startDeployment?.(rec.deployment_id);
      return { ...plan, applied: 'restored', previousDataKeptAt: aside };
    }
    return { ...plan, staging, applied: 'staged-only' };
  }

  /** Retention: delete expired PiPilot backups but always keep `minKeep` newest per kind/deployment. */
  function applyRetention() {
    const minKeep = settings.get('backups.minKeep');
    const rows = db.prepare("SELECT * FROM backup_records WHERE status IN ('completed','verified','corrupt','failed') ORDER BY created_at DESC").all();
    const seen = new Map();
    let removed = 0;
    for (const r of rows) {
      const key = `${r.kind}:${r.deployment_id ?? ''}`;
      const n = (seen.get(key) ?? 0) + 1;
      seen.set(key, n);
      if (n <= minKeep || !r.retention_until || r.retention_until > clock()) continue;
      if (insideRoot(r.path)) fs.rmSync(r.path, { recursive: true, force: true });
      db.prepare("UPDATE backup_records SET status = 'deleted' WHERE id = ?").run(r.id);
      removed++;
    }
    if (removed) logger?.info({ removed }, 'backup retention applied');
    return removed;
  }

  return {
    create, verify, restorePlan, restore, applyRetention, get,
    list: ({ limit = 100, kind } = {}) => db.prepare(`SELECT * FROM backup_records WHERE status <> 'deleted' ${kind ? 'AND kind = ?' : ''} ORDER BY created_at DESC LIMIT ?`).all(...(kind ? [kind, limit] : [limit])),
    lastFor: (kind, deploymentId = null) => db.prepare("SELECT * FROM backup_records WHERE kind = ? AND COALESCE(deployment_id,'') = ? AND status IN ('completed','verified') ORDER BY created_at DESC LIMIT 1").get(kind, deploymentId ?? ''),
  };
}

/** Startup helper used by index.js before opening the DB. */
export function applyPendingRestore(dbPath) {
  const pending = `${dbPath}.restore-pending`;
  if (!fs.existsSync(pending)) return null;
  const keep = `${dbPath}.pre-restore-${Date.now()}`;
  for (const sfx of ['', '-wal', '-shm']) if (fs.existsSync(dbPath + sfx)) fs.renameSync(dbPath + sfx, keep + sfx);
  fs.renameSync(pending, dbPath);
  return keep;
}
