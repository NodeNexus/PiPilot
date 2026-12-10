import { z } from 'zod';
import { ok } from '../plugins.js';

export default async function fileRoutes(app, { files, audit, config }) {
  const Loc = z.object({ root: z.string().max(32), path: z.string().max(4096).default('') });

  app.get('/files/roots', { config: { cap: 'files:read' }, schema: { tags: ['files'] } }, async () => ok(files.roots()));

  app.get('/files/list', { config: { cap: 'files:read' }, schema: { tags: ['files'], querystring: Loc } },
    async (req) => ok(files.list(req.query.root, req.query.path)));

  app.get('/files/stat', { config: { cap: 'files:read' }, schema: { tags: ['files'], querystring: Loc } },
    async (req) => ok(files.stat(req.query.root, req.query.path)));

  app.get('/files/content', { config: { cap: 'files:read' }, schema: { tags: ['files'], querystring: Loc } }, async (req) => {
    const res = files.read(req.query.root, req.query.path);
    audit.fromRequest(req, 'files.read', { resource: `${req.query.root}:${res.path}` });
    return ok(res);
  });

  app.put('/files/content', {
    config: { cap: 'files:write', idempotent: true },
    schema: {
      tags: ['files'],
      body: Loc.extend({
        content: z.string().max(4 * 1024 * 1024),
        encoding: z.enum(['utf8', 'base64']).default('utf8'),
        expectedSha256: z.string().regex(/^[a-f0-9]{64}$/).nullable().default(null),
        createOnly: z.boolean().default(false),
      }),
    },
  }, async (req) => {
    const { root, path, ...rest } = req.body;
    const res = files.write(root, path, rest);
    audit.fromRequest(req, 'files.write', { resource: `${root}:${res.path}`, detail: { size: res.size } });
    return ok(res);
  });

  app.post('/files/mkdir', { config: { cap: 'files:write' }, schema: { tags: ['files'], body: Loc } }, async (req) => {
    const res = files.mkdir(req.body.root, req.body.path);
    audit.fromRequest(req, 'files.mkdir', { resource: `${req.body.root}:${res.path}` });
    return ok(res);
  });

  app.post('/files/rename', {
    config: { cap: 'files:write' },
    schema: { tags: ['files'], body: z.object({ root: z.string().max(32), from: z.string().min(1).max(4096), to: z.string().min(1).max(4096) }) },
  }, async (req) => {
    const res = files.rename(req.body.root, req.body.from, req.body.to);
    audit.fromRequest(req, 'files.rename', { resource: `${req.body.root}:${req.body.from}`, detail: { to: res.path } });
    return ok(res);
  });

  app.delete('/files', {
    config: { cap: 'files:write' },
    schema: { tags: ['files'], body: z.object({ root: z.string().max(32), path: z.string().min(1).max(4096), confirm: z.string().min(1).max(255) }) },
  }, async (req) => {
    const res = files.remove(req.body.root, req.body.path, req.body.confirm);
    audit.fromRequest(req, 'files.delete', { resource: `${req.body.root}:${res.path}` });
    return ok(res);
  });

  // Raw body upload: PUT /files/upload?root=x&path=dir/name.ext  (Content-Type: application/octet-stream)
  app.put('/files/upload', {
    config: { cap: 'files:write' },
    bodyLimit: config.files.maxUploadBytes,
    schema: { tags: ['files'], querystring: Loc.extend({ overwrite: z.enum(['true', 'false']).default('false') }) },
  }, async (req) => {
    const res = await files.upload(req.query.root, req.query.path, req.body, { overwrite: req.query.overwrite === 'true' });
    audit.fromRequest(req, 'files.upload', { resource: `${req.query.root}:${res.path}`, detail: { size: res.size, sha256: res.sha256 } });
    return ok(res);
  });

  app.get('/files/download', { config: { cap: 'files:read' }, schema: { tags: ['files'], querystring: Loc } }, async (req, reply) => {
    const { stream, size, name } = files.openDownload(req.query.root, req.query.path);
    audit.fromRequest(req, 'files.download', { resource: `${req.query.root}:${req.query.path}` });
    reply.header('content-type', 'application/octet-stream')
      .header('content-length', size)
      .header('content-disposition', `attachment; filename="${name.replace(/[^\w.-]/g, '_')}"`);
    return reply.send(stream);
  });
}
