import fs from 'node:fs';
import path from 'node:path';
import { forbidden, badRequest, notFound } from '../utils/errors.js';

/** Credential / secret files that are never readable or writable, even inside an allowed root. */
const DENY = [
  /(^|\/)\.ssh(\/|$)/i, /(^|\/)\.gnupg(\/|$)/i, /(^|\/)\.aws(\/|$)/i, /(^|\/)\.docker\/config\.json$/i,
  /(^|\/)\.env(\..*)?$/i, /(^|\/)\.netrc$/i, /(^|\/)\.git-credentials$/i, /(^|\/)\.npmrc$/i, /(^|\/)\.pgpass$/i,
  /\.(pem|key|p12|pfx|jks|keystore|kdbx)$/i, /(^|\/)id_(rsa|dsa|ecdsa|ed25519)(\.pub)?$/i,
  /(^|\/)(shadow|gshadow|sudoers)(\.d)?(\/|$)/i, /(^|\/)secrets?(\/|$)/i, /(^|\/)credentials?(\.json)?$/i,
  /(^|\/)\.cloudflared(\/|$)/i, /(^|\/)tailscaled\.state$/i, /pipilot\.db(-wal|-shm)?$/i,
];

export function isDenied(relPosix) {
  return DENY.some((re) => re.test(relPosix));
}

const toPosix = (p) => p.split(path.sep).join('/');

/**
 * Resolves (rootName, relativePath) to an absolute path guaranteed to be inside
 * the configured root after resolving symlinks. Throws on traversal / escape / deny-list.
 */
export function createPathGuard(roots) {
  const resolvedRoots = new Map();
  for (const r of roots) {
    let real;
    try { real = fs.realpathSync(r.path); } catch { continue; } // missing roots are skipped
    resolvedRoots.set(r.name, { ...r, real });
  }

  function root(name) {
    const r = resolvedRoots.get(name);
    if (!r) throw notFound(`Unknown file root: ${name}`);
    return r;
  }

  function within(base, target) {
    return target === base || target.startsWith(base.endsWith(path.sep) ? base : base + path.sep);
  }

  /**
   * @param {object} o
   * @param {boolean} o.mustExist  target must exist (read/list/stat)
   * @param {boolean} o.write      requires an rw root
   */
  function resolve(rootName, rel = '', { mustExist = true, write = false } = {}) {
    const r = root(rootName);
    if (typeof rel !== 'string' || rel.includes('\0') || rel.length > 4096) throw badRequest('Invalid path');
    if (path.isAbsolute(rel) || /^[a-zA-Z]:/.test(rel) || rel.startsWith('\\')) throw badRequest('Path must be relative to the root');
    if (write && r.mode !== 'rw') throw forbidden(`Root ${rootName} is read-only`);
    const lexical = path.resolve(r.real, rel);
    if (!within(r.real, lexical)) throw forbidden('Path escapes the permitted root');
    const relPosix = toPosix(path.relative(r.real, lexical));
    if (isDenied(relPosix)) throw forbidden('Access to this file is not permitted');

    let real;
    if (fs.existsSync(lexical)) {
      real = fs.realpathSync(lexical);
    } else {
      if (mustExist) throw notFound('File not found');
      // New file: its parent must exist and resolve inside the root.
      const parentReal = fs.realpathSync(path.dirname(lexical));
      real = path.join(parentReal, path.basename(lexical));
    }
    if (!within(r.real, real)) throw forbidden('Path escapes the permitted root (symlink)');
    if (isDenied(toPosix(path.relative(r.real, real)))) throw forbidden('Access to this file is not permitted');
    return { abs: real, rel: relPosix === '' ? '' : relPosix, root: r };
  }

  return {
    resolve,
    list: () => [...resolvedRoots.values()].map(({ name, mode, path: p }) => ({ name, mode, path: p })),
  };
}
