import { z } from 'zod';
import { ok } from '../plugins.js';
import { checkIntegrity } from '../../database/db.js';

export default async function systemRoutes(app, { sampler, collector, db, version, startedAt }) {
  const snap = () => sampler.latest ?? sampler.tick();
  const read = { config: { cap: 'system:read' }, schema: { tags: ['system'] } };

  app.get('/health', { config: { public: true }, schema: { tags: ['system'] } }, async () => {
    let dbOk = false;
    try { dbOk = db.prepare('SELECT 1 AS x').get().x === 1; } catch { /* db down */ }
    return ok({ status: dbOk ? 'ok' : 'degraded', version, uptimeSec: Math.round((Date.now() - startedAt) / 1000), database: dbOk ? 'ok' : 'error' });
  });

  app.get('/system/overview', read, async () => {
    const s = snap();
    return ok({ ts: s.ts, system: s.system, summary: s.summary, cpu: s.cpu && { usagePercent: s.cpu.usagePercent, cores: s.cpu.cores, load: s.cpu.load }, memory: s.memory, thermal: s.thermal, network: s.network?.totals ?? null });
  });
  app.get('/system/snapshot', read, async () => ok(snap()));
  app.get('/system/cpu', read, async () => ok(snap().cpu));
  app.get('/system/memory', read, async () => ok(snap().memory));
  app.get('/system/thermal', read, async () => ok(snap().thermal));
  app.get('/system/storage', read, async () => ok(snap().storage));
  app.get('/system/network', read, async () => ok(snap().network));
  app.get('/system/info', read, async () => ok(snap().system));

  app.get('/system/processes', {
    config: { cap: 'system:read' },
    schema: { tags: ['system'], querystring: z.object({ limit: z.coerce.number().int().min(1).max(500).default(50), sort: z.enum(['cpu', 'memory']).default('cpu') }) },
  }, async (req) => ok(collector.processes(req.query)));

  app.get('/system/metrics/history', {
    config: { cap: 'system:read' },
    schema: {
      tags: ['system'],
      querystring: z.object({
        from: z.coerce.number().int().optional(),
        to: z.coerce.number().int().optional(),
        limit: z.coerce.number().int().min(1).max(10_000).default(1440),
      }),
    },
  }, async (req) => {
    const to = req.query.to ?? Date.now();
    const from = req.query.from ?? to - 86_400_000;
    return ok(sampler.history({ from, to, limit: req.query.limit }), { from, to });
  });

  app.get('/system/database/integrity', { config: { cap: 'audit:read' }, schema: { tags: ['system'] } }, async () => ok(checkIntegrity(db)));
}
