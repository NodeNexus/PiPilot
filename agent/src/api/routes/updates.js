import { z } from 'zod';
import { ok } from '../plugins.js';

/** In-app update channel for the Android app (see src/updates/updateService.js). */
export default async function updateRoutes(app, { updates, audit }) {
  const view = (m) => m && { appId: m.appId, versionCode: m.versionCode, versionName: m.versionName, sha256: m.sha256, size: m.size, notes: m.notes, publishedAt: m.publishedAt };

  app.get('/updates/android', { config: { cap: 'system:read' }, schema: { tags: ['updates'] } }, async () => ok({ latest: view(updates.latest()) }));

  app.get('/updates/android/apk', { config: { cap: 'system:read' }, schema: { tags: ['updates'] } }, async (req, reply) => {
    const { meta, size, stream } = updates.openApk();
    audit.fromRequest(req, 'updates.download', { resource: `android:${meta.versionCode}` });
    reply.header('content-type', 'application/vnd.android.package-archive')
      .header('content-length', size)
      .header('x-sha256', meta.sha256)
      .header('content-disposition', `attachment; filename="pipilot-${meta.versionCode}.apk"`);
    return reply.send(stream);
  });

  // PUT /updates/android?versionCode=2&versionName=1.0.1&notes=…   body: the APK (application/octet-stream)
  app.put('/updates/android', {
    config: { cap: 'settings:write', rateLimit: { max: 10, timeWindow: 60_000 } },
    bodyLimit: 210 * 1024 * 1024,
    schema: {
      tags: ['updates'],
      querystring: z.object({ versionCode: z.coerce.number().int(), versionName: z.string().max(32), notes: z.string().max(2000).default('') }),
    },
  }, async (req, reply) => {
    const meta = await updates.publish(req.body, req.query);
    audit.fromRequest(req, 'updates.publish', { resource: `android:${meta.versionCode}`, detail: { versionName: meta.versionName, size: meta.size, sha256: meta.sha256 } });
    reply.code(201);
    return ok({ latest: view(meta) });
  });
}
