import { z } from 'zod';
import { ok } from '../plugins.js';
import { KINDS } from '../../backup/backupService.js';
import { planHash } from '../../deployment/stateMachine.js';

/** PiPilot-managed backups. Creating/verifying run as durable jobs; restoring needs a signed approval. */
export default async function backupRoutes(app, { backups, approvals, jobs, audit }) {
  const Id = z.object({ id: z.uuid() });
  const view = (b) => ({ ...b, path: undefined, directory: b.path?.split(/[\\/]/).pop() ?? null });

  app.get('/backups', {
    config: { cap: 'backups:read' },
    schema: { tags: ['backups'], querystring: z.object({ kind: z.enum(KINDS).optional(), limit: z.coerce.number().int().min(1).max(500).default(100) }) },
  }, async (req) => ok(backups.list(req.query).map(view)));

  app.get('/backups/:id', { config: { cap: 'backups:read' }, schema: { tags: ['backups'], params: Id } }, async (req) => ok(view(backups.get(req.params.id))));

  app.post('/backups', {
    config: { cap: 'backups:create', idempotent: true, rateLimit: { max: 10, timeWindow: 60_000 } },
    schema: { tags: ['backups'], body: z.object({ kind: z.enum(KINDS), deploymentId: z.uuid().optional(), label: z.string().max(100).optional() }) },
  }, async (req, reply) => {
    const job = jobs.enqueue({ kind: 'backup.create', payload: { kind: req.body.kind, deploymentId: req.body.deploymentId ?? null, label: req.body.label ?? 'manual' }, createdBy: req.principal.deviceId, idempotencyKey: req.headers['idempotency-key'] ? `bk:${req.headers['idempotency-key']}` : null });
    audit.fromRequest(req, 'backups.create', { resource: `job:${job.id}`, detail: { kind: req.body.kind } });
    return reply.status(202).send(ok(job));
  });

  app.post('/backups/:id/verify', { config: { cap: 'backups:read' }, schema: { tags: ['backups'], params: Id } }, async (req, reply) => {
    backups.get(req.params.id);
    const job = jobs.enqueue({ kind: 'backup.verify', payload: { backupId: req.params.id }, createdBy: req.principal.deviceId });
    return reply.status(202).send(ok(job));
  });

  app.get('/backups/:id/restore-plan', { config: { cap: 'backups:read' }, schema: { tags: ['backups'], params: Id } }, async (req) => ok(backups.restorePlan(req.params.id)));

  app.post('/backups/:id/restore-request', { config: { cap: 'backups:restore' }, schema: { tags: ['backups'], params: Id } }, async (req, reply) => {
    const plan = backups.restorePlan(req.params.id);
    const a = approvals.request({ subject: 'backup.restore', targetId: req.params.id, requestedBy: req.principal.deviceId, planHash: planHash(plan), summary: { title: `Restore ${plan.kind} backup`, ...plan } });
    audit.fromRequest(req, 'backups.restore.request', { resource: `backup:${req.params.id}`, detail: { approvalId: a.id } });
    return reply.status(201).send(ok(a));
  });
}
