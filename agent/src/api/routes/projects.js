import { z } from 'zod';
import { ok } from '../plugins.js';
import { REPO_RE } from '../../projects/github.js';

/** Connect GitHub, deploy a repository on the Pi, and expose it through a Cloudflare quick tunnel. */
export default async function projectRoutes(app, { github, secrets, projects, tunnels, audit }) {
  const Id = z.object({ id: z.uuid() });

  app.get('/github/status', { config: { cap: 'deployments:read' }, schema: { tags: ['github'] } }, async () => ok(await github.status()));

  app.put('/github/token', {
    config: { cap: 'settings:write', rateLimit: { max: 10, timeWindow: 60_000 } },
    schema: { tags: ['github'], body: z.object({ value: z.string().min(20).max(300).regex(/^\S+$/) }) },
  }, async (req) => {
    const who = await github.whoami(req.body.value); // validated with GitHub before it is stored
    secrets.set('github-token', req.body.value);
    audit.fromRequest(req, 'github.connect', { resource: `github:${who.login}` });
    return ok({ connected: true, ...who });
  });

  app.delete('/github/token', { config: { cap: 'settings:write' }, schema: { tags: ['github'] } }, async (req) => {
    secrets.delete('github-token');
    audit.fromRequest(req, 'github.disconnect');
    return ok({ connected: false });
  });

  app.get('/github/repos', { config: { cap: 'deployments:read', rateLimit: { max: 20, timeWindow: 60_000 } }, schema: { tags: ['github'] } }, async () => ok(await github.repos()));

  app.get('/projects', { config: { cap: 'deployments:read' }, schema: { tags: ['projects'] } }, async () => ok(projects.list()));
  app.get('/projects/:id', { config: { cap: 'deployments:read' }, schema: { tags: ['projects'], params: Id } }, async (req) => ok(projects.get(req.params.id)));
  app.get('/projects/:id/logs', { config: { cap: 'logs:read' }, schema: { tags: ['projects'], params: Id } }, async (req) => ok({ lines: projects.logs(req.params.id) }));

  app.post('/projects', {
    config: { cap: 'deployments:approve', rateLimit: { max: 6, timeWindow: 60_000 } },
    schema: { tags: ['projects'], body: z.object({ repo: z.string().regex(REPO_RE), ref: z.string().max(200).optional(), tunnel: z.boolean().default(true) }) },
  }, async (req, reply) => {
    const out = await projects.requestPlan(req.body, req.principal);
    audit.fromRequest(req, 'project.plan', { resource: `project:${out.project.id}`, detail: { repo: out.project.repo, sha: out.project.sha } });
    reply.code(202);
    return ok(out);
  });

  app.post('/projects/:id/start', { config: { cap: 'deployments:approve' }, schema: { tags: ['projects'], params: Id } }, async (req) => {
    const p = await projects.start(req.params.id);
    audit.fromRequest(req, 'project.start', { resource: `project:${p.id}` });
    return ok(p);
  });
  app.post('/projects/:id/stop', { config: { cap: 'deployments:approve' }, schema: { tags: ['projects'], params: Id } }, async (req) => {
    const p = await projects.stop(req.params.id);
    audit.fromRequest(req, 'project.stop', { resource: `project:${p.id}` });
    return ok(p);
  });
  app.post('/projects/:id/cancel', { config: { cap: 'deployments:approve' }, schema: { tags: ['projects'], params: Id } }, async (req) => {
    const p = projects.cancelPlan(req.params.id);
    audit.fromRequest(req, 'project.cancel', { resource: `project:${p.id}` });
    return ok(p);
  });
  app.delete('/projects/:id', { config: { cap: 'deployments:approve' }, schema: { tags: ['projects'], params: Id } }, async (req) => {
    await projects.remove(req.params.id);
    audit.fromRequest(req, 'project.remove', { resource: `project:${req.params.id}` });
    return ok({ removed: true });
  });

  app.post('/projects/:id/tunnel', { config: { cap: 'deployments:approve', rateLimit: { max: 10, timeWindow: 60_000 } }, schema: { tags: ['projects'], params: Id } }, async (req, reply) => {
    const t = await projects.openTunnel(req.params.id);
    audit.fromRequest(req, 'tunnel.start', { resource: `tunnel:${t.id}`, detail: { projectId: req.params.id } });
    reply.code(201);
    return ok(t);
  });

  app.get('/tunnels', { config: { cap: 'deployments:read' }, schema: { tags: ['projects'] } }, async () => ok(tunnels.list()));
  app.delete('/tunnels/:id', { config: { cap: 'deployments:approve' }, schema: { tags: ['projects'], params: Id } }, async (req) => {
    const t = tunnels.stop(req.params.id);
    audit.fromRequest(req, 'tunnel.stop', { resource: `tunnel:${t.id}` });
    return ok(t);
  });
}
