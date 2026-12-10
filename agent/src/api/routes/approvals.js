import { z } from 'zod';
import { ok } from '../plugins.js';
import { signingPayload } from '../../security/approvals.js';
import { planHash } from '../../deployment/stateMachine.js';
import { badRequest, forbidden } from '../../utils/errors.js';

/** Capability a human needs to decide each approval subject. */
const DECIDE_CAP = {
  'deployment.execute': 'deployments:approve',
  'deployment.rollback': 'deployments:approve',
  'backup.restore': 'backups:restore',
  'service.action': 'services:control',
  'project.deploy': 'deployments:approve',
};

/**
 * Human approvals. Approving is the only path to execute an AI- or user-requested
 * sensitive operation: the decision is signed by the device's biometric-bound key,
 * bound to the plan hash, and the operation runs immediately after (single use).
 */
export default async function approvalRoutes(app, { approvals, deploymentService, projects, backups, jobs, registry, adapters, hub, audit }) {
  const Id = z.object({ id: z.uuid() });
  const view = (a) => ({
    ...a,
    requiredCapability: DECIDE_CAP[a.subject],
    signing: a.status === 'pending' ? { approve: signingPayload(a.id, a.plan_hash, 'approve'), reject: signingPayload(a.id, a.plan_hash, 'reject') } : undefined,
  });

  app.get('/approvals', {
    config: { cap: 'deployments:read' },
    schema: { tags: ['approvals'], querystring: z.object({ status: z.enum(['pending', 'approved', 'rejected', 'expired', 'consumed', 'invalidated']).optional(), limit: z.coerce.number().int().min(1).max(200).default(50) }) },
  }, async (req) => ok(approvals.list(req.query).map(view)));

  app.get('/approvals/:id', { config: { cap: 'deployments:read' }, schema: { tags: ['approvals'], params: Id } }, async (req) => ok(view(approvals.get(req.params.id))));

  /** Run the approved operation. Each branch consumes the approval atomically for its exact plan. */
  async function executeApproved(a, principal) {
    switch (a.subject) {
      case 'deployment.execute':
        return { deployment: deploymentService.execute(a.deployment_id, a.id, principal) };
      case 'deployment.rollback':
        return { deployment: deploymentService.rollback(a.deployment_id, a.id, principal) };
      case 'backup.restore': {
        // Recomputing the plan proves the backup is unchanged since the user reviewed it.
        approvals.consume(a.id, { subject: 'backup.restore', planHash: planHash(backups.restorePlan(a.target_id)) });
        return { job: jobs.enqueue({ kind: 'backup.restore', payload: { backupId: a.target_id }, idempotencyKey: `restore:${a.id}`, createdBy: principal.deviceId }) };
      }
      case 'project.deploy':
        return { project: projects.execute(a.target_id, a.id, principal) };
      case 'service.action': {
        const action = a.summary?.action;
        if (!['start', 'stop', 'restart'].includes(action)) throw badRequest('Unsupported service action');
        approvals.consume(a.id, { subject: 'service.action', planHash: planHash({ serviceId: a.target_id, action }) });
        const e = registry.get(a.target_id);
        registry.authorize(e.kind, e.ref, action); // protected / permission checks still apply
        const adapter = adapters[e.kind];
        if (!adapter) throw badRequest(`${e.kind} management is disabled`);
        await adapter.action(e.ref, action);
        hub.publish('services.status', { id: e.id, kind: e.kind, ref: e.ref, action });
        return { service: { id: e.id, ref: e.ref, action, done: true } };
      }
      default:
        throw badRequest('Unknown approval subject');
    }
  }

  app.post('/approvals/:id/decision', {
    config: { cap: 'deployments:read', rateLimit: { max: 30, timeWindow: 60_000 } },
    schema: {
      tags: ['approvals'], params: Id,
      body: z.object({
        decision: z.enum(['approve', 'reject']),
        planHash: z.string().regex(/^[a-f0-9]{64}$/),
        signature: z.string().max(512).optional(), // base64 DER ECDSA-SHA256 over the signing payload
        reason: z.string().max(300).optional(),
      }),
    },
  }, async (req) => {
    const current = approvals.get(req.params.id);
    const requiredCap = DECIDE_CAP[current.subject];
    const decided = approvals.decide(req.params.id, { ...req.body, principal: req.principal, requiredCap });
    if (decided.status !== 'approved') return ok({ approval: view(decided) });
    try {
      const outcome = await executeApproved(decided, req.principal);
      audit.fromRequest(req, `approval.execute.${decided.subject}`, { resource: `approval:${decided.id}` });
      return ok({ approval: view(approvals.get(decided.id)), ...outcome });
    } catch (err) {
      audit.fromRequest(req, `approval.execute.${decided.subject}`, { resource: `approval:${decided.id}`, outcome: 'failure', detail: { error: err.message } });
      throw err;
    }
  });

  // ---------- Device approval key (registered once after biometric enrolment) ----------
  app.get('/auth/device-key', { schema: { tags: ['auth'] } }, async (req) => {
    const row = approvals.deviceKey(req.principal.deviceId);
    return ok({ registered: Boolean(row), signatureRequired: approvals.requireSignature });
  });

  app.put('/auth/device-key', {
    config: { rateLimit: { max: 5, timeWindow: 60_000 } },
    schema: { tags: ['auth'], body: z.object({ publicKey: z.string().min(80).max(400) }) },
  }, async (req) => {
    if (req.principal.type !== 'device') throw forbidden();
    // Replacing an existing key requires the current session to be an owner (a stolen
    // operator token must not be able to swap in its own approval key).
    if (approvals.deviceKey(req.principal.deviceId) && req.principal.role !== 'owner') throw forbidden('Only an owner can replace an approval key; re-pair the device instead');
    approvals.registerDeviceKey(req.principal.deviceId, req.body.publicKey);
    audit.fromRequest(req, 'auth.device_key.register', { resource: `device:${req.principal.deviceId}` });
    return ok({ registered: true });
  });
}
