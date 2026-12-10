import { redactText } from './redact.js';

export function createAuditLog(db, logger) {
  const insert = db.prepare(`INSERT INTO audit_logs (ts, request_id, actor_type, actor_id, action, resource, outcome, detail, ip)
    VALUES (@ts, @requestId, @actorType, @actorId, @action, @resource, @outcome, @detail, @ip)`);

  function record({ requestId = null, actorType = 'device', actorId = null, action, resource = null, outcome = 'success', detail = null, ip = null }) {
    const row = {
      ts: Date.now(), requestId, actorType, actorId, action, resource, outcome, ip,
      detail: detail == null ? null : redactText(JSON.stringify(detail)),
    };
    try {
      insert.run(row);
    } catch (err) {
      // Auditing must never take the API down, but failures are loud.
      logger?.error({ err, action }, 'failed to write audit record');
    }
  }

  /** Convenience: derive actor/request fields from a Fastify request. */
  function fromRequest(req, action, { resource = null, outcome = 'success', detail = null } = {}) {
    record({
      requestId: req.id,
      actorType: req.principal?.type ?? 'device',
      actorId: req.principal?.deviceId ?? null,
      action, resource, outcome, detail, ip: req.ip,
    });
  }

  function list({ limit = 100, before = null } = {}) {
    return db.prepare(`SELECT * FROM audit_logs WHERE (@before IS NULL OR id < @before) ORDER BY id DESC LIMIT @limit`)
      .all({ limit, before });
  }

  return { record, fromRequest, list };
}
