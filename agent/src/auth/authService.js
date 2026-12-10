import crypto from 'node:crypto';
import { signToken, verifyToken, sha256, generatePairingCode, normalizePairingCode } from './tokens.js';
import { effectiveCapabilities } from './capabilities.js';
import { unauthorized, notFound, badRequest } from '../utils/errors.js';
import { fromJson, toJson } from '../database/db.js';

export function createAuthService({ db, config, signingKey, audit, clock = () => Date.now() }) {
  const accessTtl = config.auth.accessTokenTtlSec;
  const reuseGraceMs = (config.auth.refreshReuseGraceSec ?? 0) * 1000;
  const refreshTtlMs = config.auth.refreshTokenTtlDays * 86_400_000;

  const q = {
    insertCode: db.prepare(`INSERT INTO pairing_codes (id, code_hash, role, created_by, created_at, expires_at)
      VALUES (?, ?, ?, ?, ?, ?)`),
    findCode: db.prepare('SELECT * FROM pairing_codes WHERE code_hash = ?'),
    useCode: db.prepare('UPDATE pairing_codes SET used_at = ?, used_by = ? WHERE id = ? AND used_at IS NULL'),
    insertDevice: db.prepare(`INSERT INTO devices (id, name, platform, role, capabilities, created_at, last_seen_at)
      VALUES (?, ?, ?, ?, ?, ?, ?)`),
    insertSession: db.prepare(`INSERT INTO sessions (id, device_id, family_id, refresh_token_hash, created_at, expires_at, ip, user_agent)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?)`),
    liveInFamily: db.prepare('SELECT id FROM sessions WHERE family_id = ? AND rotated_at IS NULL AND revoked_at IS NULL'),
    sessionByHash: db.prepare('SELECT * FROM sessions WHERE refresh_token_hash = ?'),
    activeSession: db.prepare(`SELECT s.id, s.revoked_at, s.expires_at, d.id AS device_id, d.role, d.capabilities, d.revoked_at AS device_revoked_at, d.name
      FROM sessions s JOIN devices d ON d.id = s.device_id WHERE s.id = ?`),
    rotate: db.prepare('UPDATE sessions SET rotated_at = ? WHERE id = ? AND rotated_at IS NULL AND revoked_at IS NULL'),
    revokeFamily: db.prepare('UPDATE sessions SET revoked_at = ?, revoked_reason = ? WHERE family_id = ? AND revoked_at IS NULL'),
    revokeSession: db.prepare('UPDATE sessions SET revoked_at = ?, revoked_reason = ? WHERE id = ? AND revoked_at IS NULL'),
    revokeDeviceSessions: db.prepare('UPDATE sessions SET revoked_at = ?, revoked_reason = ? WHERE device_id = ? AND revoked_at IS NULL'),
    revokeDevice: db.prepare('UPDATE devices SET revoked_at = ? WHERE id = ? AND revoked_at IS NULL'),
    touchDevice: db.prepare('UPDATE devices SET last_seen_at = ? WHERE id = ?'),
    listDevices: db.prepare('SELECT id, name, platform, role, created_at, last_seen_at, revoked_at FROM devices ORDER BY created_at'),
    listSessions: db.prepare(`SELECT id, device_id, family_id, created_at, expires_at, ip, user_agent FROM sessions
      WHERE device_id = ? AND revoked_at IS NULL AND rotated_at IS NULL AND expires_at > ? ORDER BY created_at DESC`),
  };

  /** Create a single-use pairing code. Returns the plaintext code exactly once. */
  function createPairingCode({ role = 'owner', createdBy = null } = {}) {
    if (!['owner', 'operator', 'viewer'].includes(role)) throw badRequest('Invalid role');
    const code = generatePairingCode();
    const t = clock();
    const expiresAt = t + config.auth.pairingCodeTtlSec * 1000;
    q.insertCode.run(crypto.randomUUID(), sha256(normalizePairingCode(code)), role, createdBy, t, expiresAt);
    return { code, role, expiresAt };
  }

  function issueSession(deviceId, familyId, meta) {
    const sessionId = crypto.randomUUID();
    const refreshToken = `${sessionId}.${crypto.randomBytes(32).toString('base64url')}`;
    const t = clock();
    q.insertSession.run(sessionId, deviceId, familyId, sha256(refreshToken), t, t + refreshTtlMs, meta.ip ?? null, meta.userAgent?.slice(0, 200) ?? null);
    return { sessionId, refreshToken, refreshExpiresAt: t + refreshTtlMs };
  }

  function issueAccessToken(device, sessionId) {
    const iat = Math.floor(clock() / 1000);
    return signToken({ iss: 'pipilot', typ: 'access', sub: device.id, sid: sessionId, role: device.role, iat, exp: iat + accessTtl, jti: crypto.randomUUID() }, signingKey);
  }

  /** Exchange a pairing code for a registered device + token pair. */
  function pair({ code, deviceName, platform = 'android' }, meta = {}) {
    const row = q.findCode.get(sha256(normalizePairingCode(code)));
    const t = clock();
    if (!row || row.used_at || row.expires_at <= t) {
      audit.record({ actorType: 'device', action: 'auth.pair', outcome: 'denied', ip: meta.ip, requestId: meta.requestId, detail: { reason: !row ? 'unknown' : row.used_at ? 'used' : 'expired' } });
      throw unauthorized('Invalid or expired pairing code');
    }
    const device = { id: crypto.randomUUID(), name: deviceName, role: row.role };
    const result = db.transaction(() => {
      q.insertDevice.run(device.id, deviceName, platform, row.role, null, t, t);
      // Single-use guard: rolls back the device insert if a concurrent request consumed the code.
      if (q.useCode.run(t, device.id, row.id).changes !== 1) throw unauthorized('Invalid or expired pairing code');
      return issueSession(device.id, crypto.randomUUID(), meta);
    })();
    audit.record({ actorType: 'device', actorId: device.id, action: 'auth.pair', resource: `device:${device.id}`, ip: meta.ip, requestId: meta.requestId, detail: { role: row.role, deviceName } });
    return {
      device: { id: device.id, name: deviceName, role: row.role, capabilities: effectiveCapabilities(row.role, null) },
      accessToken: issueAccessToken(device, result.sessionId),
      accessTokenExpiresIn: accessTtl,
      refreshToken: result.refreshToken,
      refreshTokenExpiresAt: result.refreshExpiresAt,
    };
  }

  /** Rotate a refresh token. Reuse of an already-rotated token revokes the whole family. */
  function refresh(refreshToken, meta = {}) {
    if (typeof refreshToken !== 'string' || refreshToken.length > 200) throw unauthorized('Invalid refresh token');
    const t = clock();
    const outcome = db.transaction(() => {
      const s = q.sessionByHash.get(sha256(refreshToken));
      if (!s) return { error: 'unknown' };
      if (s.revoked_at) return { error: 'revoked', s };
      const dev = q.activeSession.get(s.id);
      if (s.rotated_at) {
        // Recent replay = the client lost our last response. Supersede the unused successor and issue a fresh one.
        const recent = reuseGraceMs > 0 && t - s.rotated_at <= reuseGraceMs && s.expires_at > t && dev && !dev.device_revoked_at;
        const live = recent ? q.liveInFamily.all(s.family_id) : [];
        if (!recent || live.length === 0) {
          q.revokeFamily.run(t, 'refresh_token_reuse', s.family_id);
          return { error: 'reuse', s };
        }
        for (const l of live) q.rotate.run(t, l.id);
        const next = issueSession(s.device_id, s.family_id, meta);
        q.touchDevice.run(t, s.device_id);
        return { next, device: { id: dev.device_id, role: dev.role }, recovered: true };
      }
      if (s.expires_at <= t) return { error: 'expired', s };
      if (!dev || dev.device_revoked_at) return { error: 'device_revoked', s };
      if (q.rotate.run(t, s.id).changes !== 1) return { error: 'race', s };
      const next = issueSession(s.device_id, s.family_id, meta);
      q.touchDevice.run(t, s.device_id);
      return { next, device: { id: dev.device_id, role: dev.role } };
    })();
    if (outcome.error) {
      audit.record({ actorType: 'device', actorId: outcome.s?.device_id ?? null, action: 'auth.refresh', outcome: 'denied', ip: meta.ip, requestId: meta.requestId, detail: { reason: outcome.error } });
      throw unauthorized('Invalid refresh token');
    }
    return {
      accessToken: issueAccessToken(outcome.device, outcome.next.sessionId),
      accessTokenExpiresIn: accessTtl,
      refreshToken: outcome.next.refreshToken,
      refreshTokenExpiresAt: outcome.next.refreshExpiresAt,
    };
  }

  /** Verify an access token and that its session/device are still active. */
  function authenticate(accessToken) {
    const claims = verifyToken(accessToken, signingKey, { nowSec: Math.floor(clock() / 1000) });
    if (!claims) return null;
    const s = q.activeSession.get(claims.sid);
    if (!s || s.revoked_at || s.device_revoked_at || s.device_id !== claims.sub) return null;
    return {
      type: 'device',
      deviceId: s.device_id,
      deviceName: s.name,
      sessionId: s.id,
      role: s.role,
      capabilities: effectiveCapabilities(s.role, fromJson(s.capabilities)),
      exp: claims.exp,
    };
  }

  function revokeSession(sessionId, reason = 'logout') {
    return q.revokeSession.run(clock(), reason, sessionId).changes > 0;
  }

  function revokeDevice(deviceId) {
    const t = clock();
    const changed = db.transaction(() => {
      const r = q.revokeDevice.run(t, deviceId).changes;
      q.revokeDeviceSessions.run(t, 'device_revoked', deviceId);
      return r;
    })();
    if (!changed) throw notFound('Device not found or already revoked');
  }

  return {
    createPairingCode, pair, refresh, authenticate, revokeSession, revokeDevice,
    listDevices: () => q.listDevices.all(),
    listSessions: (deviceId) => q.listSessions.all(deviceId, clock()),
    restrictDevice: (deviceId, caps) => db.prepare('UPDATE devices SET capabilities = ? WHERE id = ?').run(toJson(caps), deviceId),
  };
}
