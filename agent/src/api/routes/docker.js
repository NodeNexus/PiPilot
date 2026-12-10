import { z } from 'zod';
import { ok } from '../plugins.js';
import { unavailable, forbidden } from '../../utils/errors.js';
import { redactText } from '../../security/redact.js';

export default async function dockerRoutes(app, { docker, registry, audit, hub }) {
  const d = () => {
    if (!docker) throw unavailable('Docker management is disabled');
    return docker;
  };
  const read = { config: { cap: 'docker:read' }, schema: { tags: ['docker'] } };
  const Ref = z.object({ ref: z.string().regex(/^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$/) });

  app.get('/docker/info', read, async () => ok(await d().info()));

  app.get('/docker/containers', read, async () => {
    const list = await d().listContainers();
    return ok(list.map((c) => {
      const reg = registry.findByRef('docker', c.name);
      return { ...c, registered: Boolean(reg), protected: reg ? reg.protected : true, permissions: reg?.permissions ?? [] };
    }));
  });

  app.get('/docker/containers/:ref', { ...read, schema: { tags: ['docker'], params: Ref } }, async (req) => {
    const c = await d().inspectContainer(req.params.ref);
    const reg = registry.findByRef('docker', c.name);
    return ok({ ...c, registered: Boolean(reg), protected: reg ? reg.protected : true, permissions: reg?.permissions ?? [] });
  });

  app.get('/docker/containers/:ref/stats', { ...read, schema: { tags: ['docker'], params: Ref } }, async (req) => ok(await d().stats(req.params.ref)));

  app.get('/docker/containers/:ref/logs', {
    config: { cap: 'logs:read' },
    schema: { tags: ['docker'], params: Ref, querystring: z.object({ lines: z.coerce.number().int().min(1).max(5000).default(200), since: z.coerce.number().int().optional() }) },
  }, async (req) => {
    // Same rule as every other log source: only registered resources (protected is fine for reading).
    const c = await d().inspectContainer(req.params.ref);
    if (!registry.findByRef('docker', c.name)) throw forbidden(`docker:${c.name} is not registered with PiPilot`);
    const lines = await d().logs(c.id, req.query);
    return ok(lines.map((l) => ({ ...l, message: redactText(l.message) })));
  });

  app.post('/docker/containers/:ref/actions', {
    config: { cap: 'docker:control', idempotent: true, rateLimit: { max: 20, timeWindow: 60_000 } },
    schema: { tags: ['docker'], params: Ref, body: z.object({ action: z.enum(['start', 'stop', 'restart']) }) },
  }, async (req) => {
    // Resolve IDs to the canonical container name; authorisation is by registered name.
    const c = await d().inspectContainer(req.params.ref);
    const resource = `docker:${c.name}`;
    try {
      registry.authorize('docker', c.name, req.body.action);
    } catch (err) {
      audit.fromRequest(req, `docker.${req.body.action}`, { resource, outcome: 'denied', detail: { reason: err.message } });
      throw err;
    }
    try {
      await d().action(c.id, req.body.action);
    } catch (err) {
      audit.fromRequest(req, `docker.${req.body.action}`, { resource, outcome: 'failure', detail: { error: err.message } });
      throw err;
    }
    audit.fromRequest(req, `docker.${req.body.action}`, { resource });
    const after = await d().inspectContainer(c.id);
    hub.publish('services.status', { kind: 'docker', ref: c.name, action: req.body.action, status: after.state });
    return ok(after);
  });

  app.get('/docker/images', read, async () => ok(await d().listImages()));
  app.get('/docker/images/:ref', { ...read, schema: { tags: ['docker'], params: z.object({ ref: z.string().max(256) }) } }, async (req) => ok(await d().inspectImage(req.params.ref)));
  app.get('/docker/volumes', read, async () => ok(await d().listVolumes()));
  app.get('/docker/networks', read, async () => ok(await d().listNetworks()));
}
