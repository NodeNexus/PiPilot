import crypto from 'node:crypto';
import { conflict, forbidden, notFound, badRequest } from '../utils/errors.js';

/**
 * Human approvals for sensitive operations.
 *  - bound to an exact plan hash (SHA-256 of the canonical plan);
 *  - expire; single use (consumed atomically);
 *  - approving requires an ECDSA P-256 signature from the device's biometric-bound
 *    Keystore key over "pipilot-approval:v1:<approvalId>:<planHash>:<decision>"
 *    (unless signatures are disabled for tests/headless use).
 * The AI can request approvals but can never decide them.
 */
export const SUBJECTS = ['deployment.execute', 'deployment.rollback', 'backup.restore', 'service.action', 'project.deploy'];

export function signingPayload(approvalId, planHash, decision) {
  return `pipilot-approval:v1:${approvalId}:${planHash}:${decision}`;
}

export function createApprovals({ db, settings, audit, requireSignature = true, clock = () => Date.now(), onChange }) {
  const decode = (r) => r && { ...r, summary: r.summary ? JSON.parse(r.summary) : null };
  const get = (id) => {
    const r = decode(db.prepare('SELECT * FROM approvals WHERE id = ?').get(id));
    if (!r) throw notFound('Approval not found');
    return r;
  };

  function expireStale() {
    const n = db.prepare("UPDATE approvals SET status = 'expired' WHERE status IN ('pending','approved') AND expires_at <= ?").run(clock()).changes;
    return n;
  }

  function request({ subject, planHash, deploymentId = null, taskId = null, targetId = null, summary, requestedBy }) {
    if (!SUBJECTS.includes(subject)) throw badRequest('Unknown approval subject');
    if (!/^[a-f0-9]{64}$/.test(planHash)) throw badRequest('Invalid plan hash');
    // One open approval per subject+target: older pending ones are superseded.
    db.prepare("UPDATE approvals SET status = 'invalidated' WHERE subject = ? AND COALESCE(deployment_id, target_id) = ? AND status = 'pending'")
      .run(subject, deploymentId ?? targetId);
    const id = crypto.randomUUID();
    const t = clock();
    db.prepare(`INSERT INTO approvals (id, task_id, deployment_id, target_id, subject, plan_hash, status, requested_at, expires_at, summary, requested_by)
      VALUES (?, ?, ?, ?, ?, ?, 'pending', ?, ?, ?, ?)`)
      .run(id, taskId, deploymentId, targetId, subject, planHash, t, t + settings.get('approvals.ttlSec') * 1000, JSON.stringify(summary ?? {}), requestedBy ?? null);
    const a = get(id);
    onChange?.(a);
    return a;
  }

  function verifySignature(deviceId, approval, decision, signature) {
    if (!requireSignature) return;
    const row = db.prepare('SELECT public_key FROM devices WHERE id = ?').get(deviceId);
    if (!row?.public_key) throw forbidden('This device has no registered approval key; register one with biometric confirmation first');
    if (typeof signature !== 'string' || signature.length > 512) throw forbidden('Approval signature required');
    let ok = false;
    try {
      const key = crypto.createPublicKey({ key: Buffer.from(row.public_key, 'base64'), format: 'der', type: 'spki' });
      ok = crypto.verify('sha256', Buffer.from(signingPayload(approval.id, approval.plan_hash, decision)), key, Buffer.from(signature, 'base64'));
    } catch { ok = false; }
    if (!ok) throw forbidden('Approval signature is invalid');
  }

  /** decision: 'approve' | 'reject'. planHash must match what the user reviewed. */
  function decide(id, { decision, planHash, signature, principal, reason = null, requiredCap }) {
    expireStale();
    const a = get(id);
    if (principal.type !== 'device') throw forbidden('Only a human on a paired device can decide approvals');
    if (requiredCap && !principal.capabilities.includes(requiredCap)) throw forbidden(`Missing capability ${requiredCap}`);
    if (a.status !== 'pending') throw conflict(`Approval is ${a.status}`);
    if (a.plan_hash !== planHash) {
      audit?.record({ actorId: principal.deviceId, action: 'approval.decide', resource: `approval:${id}`, outcome: 'denied', detail: { reason: 'plan_hash_mismatch' } });
      throw conflict('The plan changed since you reviewed it; review the new plan');
    }
    verifySignature(principal.deviceId, a, decision, signature);
    const status = decision === 'approve' ? 'approved' : 'rejected';
    const changed = db.prepare("UPDATE approvals SET status = ?, decided_at = ?, decided_by = ?, reason = ? WHERE id = ? AND status = 'pending'")
      .run(status, clock(), principal.deviceId, reason, id).changes;
    if (!changed) throw conflict('Approval was decided concurrently');
    audit?.record({ actorId: principal.deviceId, action: `approval.${decision}`, resource: `approval:${id}`, detail: { subject: a.subject, planHash } });
    const updated = get(id);
    onChange?.(updated);
    return updated;
  }

  /** Atomically consume an approved approval for the expected subject and hash. */
  function consume(id, { subject, planHash }) {
    expireStale();
    const a = get(id);
    if (a.subject !== subject) throw forbidden('Approval is for a different operation');
    if (a.plan_hash !== planHash) throw forbidden('Approval does not match the current plan');
    if (a.status !== 'approved') throw forbidden(`Approval is ${a.status}`);
    const changed = db.prepare("UPDATE approvals SET status = 'consumed' WHERE id = ? AND status = 'approved'").run(id).changes;
    if (!changed) throw conflict('Approval already used');
    const updated = get(id);
    onChange?.(updated);
    return updated;
  }

  function list({ status, limit = 50 } = {}) {
    expireStale();
    return db.prepare(`SELECT * FROM approvals ${status ? 'WHERE status = ?' : ''} ORDER BY requested_at DESC LIMIT ?`)
      .all(...(status ? [status, limit] : [limit])).map(decode);
  }

  function registerDeviceKey(deviceId, spkiBase64) {
    let key;
    try { key = crypto.createPublicKey({ key: Buffer.from(spkiBase64, 'base64'), format: 'der', type: 'spki' }); } catch { throw badRequest('Invalid public key'); }
    if (key.asymmetricKeyType !== 'ec' || key.asymmetricKeyDetails?.namedCurve !== 'prime256v1') throw badRequest('Approval key must be EC P-256');
    db.prepare('UPDATE devices SET public_key = ? WHERE id = ?').run(spkiBase64, deviceId);
  }

  const deviceKey = (deviceId) => db.prepare('SELECT public_key FROM devices WHERE id = ?').get(deviceId)?.public_key ?? null;

  return { request, decide, consume, get, list, expireStale, registerDeviceKey, deviceKey, requireSignature };
}
