import { z } from 'zod';
import { ok } from '../plugins.js';
import { describeTemplates } from '../../deployment/templates.js';

/**
 * Deployment lifecycle (write side). Reads (list/get/events) live in ops.js.
 *   POST /deployments            → plan job (inspect → resolve version → admission) → AWAITING_APPROVAL
 *   POST /approvals/:id/decision → approve executes (see approvals.js)
 *   POST /deployments/:id/cancel, /deployments/:id/rollback-request
 */
export default async function deploymentRoutes(app, { deploymentService, tools, audit }) {
  const Id = z.object({ id: z.uuid() });

  app.get('/deployments/templates', { config: { cap: 'deployments:read' }, schema: { tags: ['deployments'] } }, async () => ok(describeTemplates()));

  /** Check an upstream version without planning anything (same verified lookup the AI tool uses). */
  app.get('/deployments/version-check', {
    config: { cap: 'deployments:read', rateLimit: { max: 30, timeWindow: 60_000 } },
    schema: { tags: ['deployments'], querystring: z.object({ template: z.string().max(40), version: z.string().min(1).max(64), image: z.string().max(128).optional() }) },
  }, async (req) => {
    const { args } = tools.validate('check_application_version', JSON.stringify({ ...req.query }));
    return ok(await tools.get('check_application_version').handler(args));
  });

  app.get('/deployments/host', { config: { cap: 'deployments:read' }, schema: { tags: ['deployments'] } }, async () => {
    const h = await deploymentService.inspectHost({ needJava: true });
    return ok({
      arch: h.hostArch, javaMajor: h.hostJavaMajor, dockerAvailable: h.dockerAvailable, dataDirFreeBytes: h.dataDirFree,
      memory: h.snapshot?.memory ? { total: h.snapshot.memory.total, available: h.snapshot.memory.available } : null,
      usedPorts: [...new Set([...h.listening.map((l) => l.port), ...h.dockerPorts.map((p) => p.port)])].sort((a, b) => a - b),
      reservations: deploymentService.reservations(),
    });
  });

  app.post('/deployments', {
    config: { cap: 'deployments:approve', idempotent: true, rateLimit: { max: 10, timeWindow: 60_000 } },
    schema: {
      tags: ['deployments'],
      body: z.object({ template: z.string().max(40), engine: z.enum(['docker', 'native']), params: z.record(z.string(), z.unknown()).default({}) }),
    },
  }, async (req, reply) => {
    const d = deploymentService.requestPlan({ ...req.body, idempotencyKey: req.headers['idempotency-key'] ?? null }, req.principal);
    audit.fromRequest(req, 'deployments.plan', { resource: `deployment:${d.id}`, detail: { template: req.body.template, engine: req.body.engine } });
    return reply.status(202).send(ok(d));
  });

  app.post('/deployments/:id/cancel', { config: { cap: 'deployments:approve' }, schema: { tags: ['deployments'], params: Id } }, async (req) => {
    const r = deploymentService.cancel(req.params.id);
    audit.fromRequest(req, 'deployments.cancel', { resource: `deployment:${req.params.id}`, detail: { state: r.state } });
    return ok(r);
  });

  app.post('/deployments/:id/rollback-request', { config: { cap: 'deployments:approve' }, schema: { tags: ['deployments'], params: Id } }, async (req, reply) => {
    const a = deploymentService.requestRollback(req.params.id, req.principal);
    audit.fromRequest(req, 'deployments.rollback.request', { resource: `deployment:${req.params.id}`, detail: { approvalId: a.id } });
    return reply.status(201).send(ok(a));
  });
}
