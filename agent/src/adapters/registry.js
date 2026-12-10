import crypto from 'node:crypto';
import { forbidden, notFound, conflict, badRequest } from '../utils/errors.js';
import { SYSTEMD_UNIT_RE, PM2_NAME_RE, DOCKER_REF_RE } from './exec.js';

export const ACTIONS = {
  systemd: ['start', 'stop', 'restart', 'enable', 'disable'],
  pm2: ['start', 'stop', 'restart'],
  docker: ['start', 'stop', 'restart'],
};
const REF_RE = { systemd: SYSTEMD_UNIT_RE, pm2: PM2_NAME_RE, docker: DOCKER_REF_RE };

/**
 * Service registry: the only way a service/container becomes controllable.
 * - Resources owned by something else (UniStick.Co etc.) are `owner=external` and
 *   are forced to `protected=1` (observe-only) unless the owner explicitly unprotects them.
 * - Mutating actions require: registered, not protected, action in permissions.
 */
export function createServiceRegistry(db, { nodeId = 'local' } = {}) {
  const row2obj = (r) => r && ({
    id: r.id, kind: r.kind, ref: r.ref, displayName: r.display_name, owner: r.owner,
    protected: Boolean(r.protected), permissions: JSON.parse(r.permissions), notes: r.notes,
    createdAt: r.created_at, updatedAt: r.updated_at,
  });

  function register({ kind, ref, displayName, owner = 'external', permissions = [], protected: prot, notes = null }) {
    if (!ACTIONS[kind]) throw badRequest('Invalid kind');
    if (!REF_RE[kind].test(ref)) throw badRequest(`Invalid ${kind} reference`);
    const bad = permissions.filter((p) => !ACTIONS[kind].includes(p));
    if (bad.length) throw badRequest(`Unsupported actions for ${kind}: ${bad.join(', ')}`);
    // External resources default to protected; the default can only be lifted explicitly.
    const isProtected = prot ?? owner === 'external';
    const t = Date.now();
    const id = crypto.randomUUID();
    try {
      db.prepare(`INSERT INTO service_registry (id, node_id, kind, ref, display_name, owner, protected, permissions, notes, created_at, updated_at)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`).run(id, nodeId, kind, ref, displayName ?? ref, owner, isProtected ? 1 : 0, JSON.stringify(permissions), notes, t, t);
    } catch (err) {
      if (String(err.code).startsWith('SQLITE_CONSTRAINT')) throw conflict(`${kind}:${ref} is already registered`);
      throw err;
    }
    return get(id);
  }

  function get(id) {
    const r = row2obj(db.prepare('SELECT * FROM service_registry WHERE id = ? AND node_id = ?').get(id, nodeId));
    if (!r) throw notFound('Service not registered');
    return r;
  }

  function findByRef(kind, ref) {
    return row2obj(db.prepare('SELECT * FROM service_registry WHERE node_id = ? AND kind = ? AND ref = ?').get(nodeId, kind, ref));
  }

  function update(id, patch) {
    const cur = get(id);
    const permissions = patch.permissions ?? cur.permissions;
    const bad = permissions.filter((p) => !ACTIONS[cur.kind].includes(p));
    if (bad.length) throw badRequest(`Unsupported actions for ${cur.kind}: ${bad.join(', ')}`);
    db.prepare('UPDATE service_registry SET display_name = ?, protected = ?, permissions = ?, notes = ?, updated_at = ? WHERE id = ?')
      .run(patch.displayName ?? cur.displayName, (patch.protected ?? cur.protected) ? 1 : 0, JSON.stringify(permissions), patch.notes ?? cur.notes, Date.now(), id);
    return get(id);
  }

  function remove(id) {
    get(id);
    db.prepare('DELETE FROM service_registry WHERE id = ?').run(id);
  }

  /** Throws unless `action` is allowed on the registered resource. */
  function authorize(kind, ref, action) {
    const entry = findByRef(kind, ref);
    if (!entry) throw forbidden(`${kind}:${ref} is not registered with PiPilot`);
    if (entry.protected) throw forbidden(`${kind}:${ref} is protected (observe-only)`);
    if (!entry.permissions.includes(action)) throw forbidden(`Action ${action} is not permitted on ${kind}:${ref}`);
    return entry;
  }

  return {
    register, get, findByRef, update, remove, authorize,
    list: (kind) => db.prepare(`SELECT * FROM service_registry WHERE node_id = ? ${kind ? 'AND kind = ?' : ''} ORDER BY kind, ref`)
      .all(...(kind ? [nodeId, kind] : [nodeId])).map(row2obj),
  };
}
