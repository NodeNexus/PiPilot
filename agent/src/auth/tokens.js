import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';

const b64u = (buf) => Buffer.from(buf).toString('base64url');
const HEADER = b64u(JSON.stringify({ alg: 'HS256', typ: 'JWT' }));

/** Load (or create on first start) the 256-bit token signing key. Never stored in the DB. */
export function loadSigningKey(secretsDir) {
  const file = path.join(secretsDir, 'token.key');
  fs.mkdirSync(secretsDir, { recursive: true, mode: 0o700 });
  if (!fs.existsSync(file)) {
    // 'wx' fails if another process created it in between.
    try {
      fs.writeFileSync(file, crypto.randomBytes(32).toString('base64'), { mode: 0o600, flag: 'wx' });
    } catch (err) {
      if (err.code !== 'EEXIST') throw err;
    }
  }
  const key = Buffer.from(fs.readFileSync(file, 'utf8').trim(), 'base64');
  if (key.length < 32) throw new Error(`Signing key ${file} is too short`);
  return key;
}

export function signToken(claims, key) {
  const payload = b64u(JSON.stringify(claims));
  const sig = crypto.createHmac('sha256', key).update(`${HEADER}.${payload}`).digest('base64url');
  return `${HEADER}.${payload}.${sig}`;
}

/** Returns the claims, or null for any malformed / forged / expired token. */
export function verifyToken(token, key, { nowSec = Math.floor(Date.now() / 1000), typ = 'access' } = {}) {
  if (typeof token !== 'string' || token.length > 4096) return null;
  const parts = token.split('.');
  if (parts.length !== 3 || parts[0] !== HEADER) return null;
  const expected = crypto.createHmac('sha256', key).update(`${parts[0]}.${parts[1]}`).digest();
  let given;
  try { given = Buffer.from(parts[2], 'base64url'); } catch { return null; }
  if (given.length !== expected.length || !crypto.timingSafeEqual(given, expected)) return null;
  let claims;
  try { claims = JSON.parse(Buffer.from(parts[1], 'base64url').toString('utf8')); } catch { return null; }
  if (claims.iss !== 'pipilot' || claims.typ !== typ) return null;
  if (typeof claims.exp !== 'number' || claims.exp <= nowSec) return null;
  return claims;
}

export const sha256 = (s) => crypto.createHash('sha256').update(s).digest('hex');

/** Human-friendly pairing code: 8 chars of Crockford base32 (40 bits), shown as XXXX-XXXX. */
const ALPHABET = '0123456789ABCDEFGHJKMNPQRSTVWXYZ';
export function generatePairingCode() {
  const bytes = crypto.randomBytes(8);
  let s = '';
  for (let i = 0; i < 8; i++) s += ALPHABET[bytes[i] & 31];
  return `${s.slice(0, 4)}-${s.slice(4)}`;
}
export function normalizePairingCode(code) {
  return String(code).toUpperCase().replace(/[^0-9A-Z]/g, '').replace(/O/g, '0').replace(/[IL]/g, '1');
}
