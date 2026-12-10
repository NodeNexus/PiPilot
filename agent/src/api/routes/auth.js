import { z } from 'zod';
import { ok } from '../plugins.js';
import { forbidden } from '../../utils/errors.js';
import { hasCapability } from '../../auth/capabilities.js';

export default async function authRoutes(app, { auth, audit, config }) {
  const meta = (req) => ({ ip: req.ip, userAgent: req.headers['user-agent'], requestId: req.id });

  app.post('/auth/pair', {
    config: { public: true, rateLimit: { max: config.rateLimit.pairMax, timeWindow: 60_000 } },
    schema: { tags: ['auth'], body: z.object({ code: z.string().min(8).max(16), deviceName: z.string().min(1).max(64), platform: z.enum(['android', 'cli']).default('android') }) },
  }, async (req) => ok(auth.pair(req.body, meta(req))));

  app.post('/auth/refresh', {
    config: { public: true, rateLimit: { max: 30, timeWindow: 60_000 } },
    schema: { tags: ['auth'], body: z.object({ refreshToken: z.string().min(10).max(200) }) },
  }, async (req) => ok(auth.refresh(req.body.refreshToken, meta(req))));

  app.post('/auth/logout', { schema: { tags: ['auth'] } }, async (req) => {
    auth.revokeSession(req.principal.sessionId, 'logout');
    audit.fromRequest(req, 'auth.logout');
    return ok({ loggedOut: true });
  });

  app.get('/auth/me', { schema: { tags: ['auth'] } }, async (req) => {
    const { deviceId, deviceName, role, capabilities, sessionId } = req.principal;
    return ok({ deviceId, deviceName, role, capabilities, sessionId });
  });

  app.get('/auth/sessions', { schema: { tags: ['auth'] } }, async (req) => ok(auth.listSessions(req.principal.deviceId)));

  app.delete('/auth/sessions/:id', { schema: { tags: ['auth'], params: z.object({ id: z.uuid() }) } }, async (req) => {
    const own = auth.listSessions(req.principal.deviceId).some((s) => s.id === req.params.id);
    if (!own && !hasCapability(req.principal.capabilities, 'devices:manage')) throw forbidden();
    const revoked = auth.revokeSession(req.params.id, 'revoked_by_user');
    audit.fromRequest(req, 'auth.session.revoke', { resource: `session:${req.params.id}` });
    return ok({ revoked });
  });

  app.get('/auth/devices', { config: { cap: 'devices:manage' }, schema: { tags: ['auth'] } }, async () => ok(auth.listDevices()));

  app.delete('/auth/devices/:id', { config: { cap: 'devices:manage' }, schema: { tags: ['auth'], params: z.object({ id: z.uuid() }) } }, async (req) => {
    auth.revokeDevice(req.params.id);
    audit.fromRequest(req, 'auth.device.revoke', { resource: `device:${req.params.id}` });
    return ok({ revoked: true });
  });

  app.post('/auth/pairing-codes', {
    config: { cap: 'devices:manage' },
    schema: { tags: ['auth'], body: z.object({ role: z.enum(['owner', 'operator', 'viewer']).default('viewer') }) },
  }, async (req) => {
    const res = auth.createPairingCode({ role: req.body.role, createdBy: req.principal.deviceId });
    audit.fromRequest(req, 'auth.pairing_code.create', { detail: { role: req.body.role } });
    return ok(res);
  });
}
