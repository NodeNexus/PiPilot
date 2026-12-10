import crypto from 'node:crypto';
import { conflict, notFound } from '../utils/errors.js';

export const STATES = Object.freeze([
  'CREATED', 'INSPECTING', 'PLANNING', 'VALIDATING', 'AWAITING_APPROVAL', 'EXECUTING', 'VERIFYING',
  'COMPLETED', 'FAILED', 'CANCELLED', 'ROLLING_BACK', 'ROLLED_BACK', 'AWAITING_MANUAL_RECOVERY',
]);

export const TERMINAL = new Set(['COMPLETED', 'CANCELLED', 'ROLLED_BACK']);

const T = {
  CREATED: ['INSPECTING', 'FAILED', 'CANCELLED'],
  INSPECTING: ['PLANNING', 'FAILED', 'CANCELLED'],
  PLANNING: ['VALIDATING', 'FAILED', 'CANCELLED'],
  VALIDATING: ['AWAITING_APPROVAL', 'PLANNING', 'FAILED', 'CANCELLED'],
  AWAITING_APPROVAL: ['EXECUTING', 'PLANNING', 'FAILED', 'CANCELLED'],
  // Once execution starts, cancellation goes through rollback (or manual recovery), never a silent CANCELLED.
  EXECUTING: ['VERIFYING', 'FAILED', 'ROLLING_BACK', 'AWAITING_MANUAL_RECOVERY'],
  VERIFYING: ['COMPLETED', 'FAILED', 'ROLLING_BACK'],
  FAILED: ['ROLLING_BACK', 'AWAITING_MANUAL_RECOVERY'],
  ROLLING_BACK: ['ROLLED_BACK', 'AWAITING_MANUAL_RECOVERY'],
  AWAITING_MANUAL_RECOVERY: ['ROLLING_BACK', 'ROLLED_BACK', 'COMPLETED'],
  COMPLETED: ['ROLLING_BACK'], // user-requested rollback of a completed deployment
  CANCELLED: [],
  ROLLED_BACK: [],
};

export function canTransition(from, to) {
  return Boolean(T[from]?.includes(to));
}

/** Deterministic JSON (sorted keys) so equal manifests always hash equally. */
export function canonicalJson(v) {
  if (Array.isArray(v)) return `[${v.map(canonicalJson).join(',')}]`;
  if (v && typeof v === 'object') return `{${Object.keys(v).sort().filter((k) => v[k] !== undefined).map((k) => `${JSON.stringify(k)}:${canonicalJson(v[k])}`).join(',')}}`;
  return JSON.stringify(v);
}
export const planHash = (manifest) => crypto.createHash('sha256').update(canonicalJson(manifest)).digest('hex');

/**
 * Persisted deployment lifecycle. Every transition is validated and recorded in
 * deployment_events inside the same transaction as the state change.
 */
export function createDeploymentStore(db, { clock = () => Date.now(), onEvent } = {}) {
  function get(id) {
    const r = db.prepare('SELECT * FROM deployments WHERE id = ?').get(id);
    if (!r) throw notFound('Deployment not found');
    const j = (s) => (s ? JSON.parse(s) : null);
    return { ...r, manifest: j(r.manifest), plan: j(r.plan), request: j(r.request), result: j(r.result) };
  }

  function create({ name, appKey, version = null, engine, idempotencyKey = null, createdBy = null }) {
    if (idempotencyKey) {
      const ex = db.prepare('SELECT id FROM deployments WHERE idempotency_key = ?').get(idempotencyKey);
      if (ex) return get(ex.id);
    }
    const id = crypto.randomUUID();
    const t = clock();
    db.transaction(() => {
      db.prepare(`INSERT INTO deployments (id, name, app_key, version, engine, state, idempotency_key, created_by, created_at, updated_at)
        VALUES (?, ?, ?, ?, ?, 'CREATED', ?, ?, ?, ?)`).run(id, name, appKey, version, engine, idempotencyKey, createdBy, t, t);
      db.prepare('INSERT INTO deployment_events (deployment_id, seq, from_state, to_state, message, created_at) VALUES (?, 1, NULL, ?, ?, ?)')
        .run(id, 'CREATED', 'Deployment created', t);
    })();
    return get(id);
  }

  function transition(id, to, { message = null, data = null, expectedFrom = null } = {}) {
    const t = clock();
    const event = db.transaction(() => {
      const cur = db.prepare('SELECT state FROM deployments WHERE id = ?').get(id);
      if (!cur) throw notFound('Deployment not found');
      if (expectedFrom && cur.state !== expectedFrom) throw conflict(`Deployment is ${cur.state}, expected ${expectedFrom}`);
      if (!canTransition(cur.state, to)) throw conflict(`Illegal deployment transition ${cur.state} → ${to}`);
      const seq = db.prepare('SELECT COALESCE(MAX(seq), 0) + 1 AS n FROM deployment_events WHERE deployment_id = ?').get(id).n;
      db.prepare('UPDATE deployments SET state = ?, updated_at = ?, completed_at = CASE WHEN ? IN (\'COMPLETED\',\'ROLLED_BACK\',\'CANCELLED\') THEN ? ELSE completed_at END WHERE id = ?')
        .run(to, t, to, t, id);
      db.prepare('INSERT INTO deployment_events (deployment_id, seq, from_state, to_state, message, data, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)')
        .run(id, seq, cur.state, to, message, data == null ? null : JSON.stringify(data), t);
      return { deploymentId: id, seq, from: cur.state, to, message, ts: t };
    })();
    onEvent?.(event);
    return event;
  }

  /** Progress event without a state change (e.g. "pulling image"). */
  function note(id, message, data = null) {
    const t = clock();
    const event = db.transaction(() => {
      const cur = db.prepare('SELECT state FROM deployments WHERE id = ?').get(id);
      if (!cur) throw notFound('Deployment not found');
      const seq = db.prepare('SELECT COALESCE(MAX(seq), 0) + 1 AS n FROM deployment_events WHERE deployment_id = ?').get(id).n;
      db.prepare('INSERT INTO deployment_events (deployment_id, seq, from_state, to_state, message, data, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)')
        .run(id, seq, cur.state, cur.state, String(message).slice(0, 1000), data == null ? null : JSON.stringify(data), t);
      return { deploymentId: id, seq, from: cur.state, to: cur.state, message, ts: t, progress: true };
    })();
    onEvent?.(event);
    return event;
  }

  function update(id, fields) {
    const allowed = ['plan', 'request', 'result', 'error', 'job_id', 'previous_deployment_id', 'version'];
    const sets = Object.keys(fields).filter((k) => allowed.includes(k));
    if (!sets.length) return;
    db.prepare(`UPDATE deployments SET ${sets.map((k) => `${k} = @${k}`).join(', ')}, updated_at = @t WHERE id = @id`)
      .run({ ...Object.fromEntries(sets.map((k) => [k, typeof fields[k] === 'object' && fields[k] !== null ? JSON.stringify(fields[k]) : fields[k]])), t: clock(), id });
  }

  /** Setting a manifest changes the plan hash, which invalidates any pending/approved approval. */
  function setManifest(id, manifest) {
    const hash = planHash(manifest);
    db.transaction(() => {
      db.prepare('UPDATE deployments SET manifest = ?, plan_hash = ?, updated_at = ? WHERE id = ?').run(JSON.stringify(manifest), hash, clock(), id);
      db.prepare("UPDATE approvals SET status = 'invalidated' WHERE deployment_id = ? AND status IN ('pending','approved') AND plan_hash <> ?").run(id, hash);
    })();
    return hash;
  }

  return {
    get, create, transition, setManifest, note, update,
    events: (id, afterSeq = 0) => db.prepare('SELECT * FROM deployment_events WHERE deployment_id = ? AND seq > ? ORDER BY seq').all(id, afterSeq),
    list: ({ limit = 50 } = {}) => db.prepare('SELECT id, name, app_key, version, engine, state, created_at, updated_at, completed_at FROM deployments ORDER BY created_at DESC LIMIT ?').all(limit),
  };
}
