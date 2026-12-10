import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { pipeline } from 'node:stream/promises';
import { badRequest, conflict, notFound } from '../utils/errors.js';

/**
 * Android app update channel. The Pi hosts the newest APK so paired phones can update in-app.
 *
 *   <dataDir>/updates/android/latest.json            { appId, versionCode, versionName, sha256, size, notes, publishedAt, file }
 *   <dataDir>/updates/android/pipilot-<code>.apk     the newest and the previous APK are kept
 *
 * Trust model: the agent only stores and serves bytes plus their SHA-256. The phone refuses to
 * install unless the hash matches, the package is ai.pipilot.app with a higher versionCode, and the
 * APK is signed with the same certificate as the installed app (Android enforces this as well).
 * Publishing needs settings:write (owner).
 */
export const APP_ID = 'ai.pipilot.app';
const ZIP_MAGIC = Buffer.from([0x50, 0x4b, 0x03, 0x04]);
const VERSION_NAME = /^[0-9A-Za-z][0-9A-Za-z.+_-]{0,31}$/;

export function createUpdateService({ config, clock = () => Date.now(), maxApkBytes = 200 * 1024 * 1024 }) {
  const dir = path.join(config.dataDir, 'updates', 'android');
  const metaFile = path.join(dir, 'latest.json');

  function latest() {
    if (!fs.existsSync(metaFile)) return null;
    const meta = JSON.parse(fs.readFileSync(metaFile, 'utf8'));
    if (!fs.existsSync(path.join(dir, meta.file))) return null;
    return meta;
  }

  function openApk() {
    const meta = latest();
    if (!meta) throw notFound('No app update has been published');
    const file = path.join(dir, meta.file);
    return { meta, size: fs.statSync(file).size, stream: fs.createReadStream(file) };
  }

  /** Stores a new APK from a stream. Nothing replaces the current release unless every check passes. */
  async function publish(stream, { versionCode, versionName, notes = '' }) {
    if (!Number.isInteger(versionCode) || versionCode < 1 || versionCode > 2_100_000_000) throw badRequest('versionCode must be a positive integer');
    if (!VERSION_NAME.test(versionName ?? '')) throw badRequest('versionName is invalid');
    if (typeof notes !== 'string' || notes.length > 2000) throw badRequest('notes must be at most 2000 characters');
    const current = latest();
    if (current && versionCode <= current.versionCode) throw conflict(`versionCode must be greater than the published ${current.versionCode}`);

    fs.mkdirSync(dir, { recursive: true, mode: 0o750 });
    const file = `pipilot-${versionCode}.apk`;
    const tmp = path.join(dir, `.upload-${crypto.randomBytes(6).toString('hex')}`);
    const hash = crypto.createHash('sha256');
    let size = 0;
    let head = Buffer.alloc(0);
    try {
      await pipeline(stream, async function* check(src) {
        for await (const chunk of src) {
          size += chunk.length;
          if (size > maxApkBytes) throw badRequest(`APK exceeds ${maxApkBytes} bytes`);
          if (head.length < 4) head = Buffer.concat([head, chunk.subarray(0, 4 - head.length)]);
          hash.update(chunk);
          yield chunk;
        }
      }, fs.createWriteStream(tmp, { flags: 'wx', mode: 0o640 }));
      if (size < 1024 || !head.equals(ZIP_MAGIC)) throw badRequest('The upload is not an APK (zip) file');
      fs.renameSync(tmp, path.join(dir, file));
    } catch (err) {
      fs.rmSync(tmp, { force: true });
      throw err;
    }
    const meta = { appId: APP_ID, versionCode, versionName, sha256: hash.digest('hex'), size, notes, publishedAt: clock(), file };
    const metaTmp = `${metaFile}.tmp`;
    fs.writeFileSync(metaTmp, JSON.stringify(meta, null, 2), { mode: 0o640 });
    fs.renameSync(metaTmp, metaFile);
    // Keep the new release and the one before it; remove older APKs.
    const keep = new Set([file, current?.file].filter(Boolean));
    for (const f of fs.readdirSync(dir)) {
      if (/^pipilot-\d+\.apk$/.test(f) && !keep.has(f)) fs.rmSync(path.join(dir, f), { force: true });
    }
    return meta;
  }

  return { latest, openApk, publish, dir };
}
