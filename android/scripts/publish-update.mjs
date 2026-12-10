#!/usr/bin/env node
// Publishes the APK you just built to your Pi so paired phones can update in-app.
//
//   First time (pairs this PC as an owner "publisher" device; run `sudo pipilot-pair owner` on the Pi):
//     node scripts/publish-update.mjs --pair https://<pi>.<tailnet>.ts.net:7443 XXXX-XXXX
//   Every release (after ./gradlew :app:assembleRelease, with a higher versionCode in version.properties):
//     node scripts/publish-update.mjs [--notes "What changed"] [--apk path/to/app.apk]
//
// Credentials: a refresh token stored in ~/.pipilot/publisher.json (mode 0600, outside the repo).
// It is rotated on every run. Revoke the device in the app's Security center to disable publishing.
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const credFile = path.join(os.homedir(), '.pipilot', 'publisher.json');
const args = process.argv.slice(2);
const opt = (n) => { const i = args.indexOf(n); return i >= 0 ? args[i + 1] : undefined; };

async function call(url, init = {}) {
  const res = await fetch(url, init);
  const body = await res.json().catch(() => ({}));
  if (!res.ok || body.ok === false) throw new Error(`${res.status} ${body.error?.code ?? ''} ${body.error?.message ?? res.statusText}`);
  return body.data;
}
function save(cred) {
  fs.mkdirSync(path.dirname(credFile), { recursive: true });
  fs.writeFileSync(credFile, JSON.stringify(cred, null, 2), { mode: 0o600 });
}
const base = (u) => `${u.replace(/\/+$/, '')}/api/v1`;

if (args[0] === '--pair') {
  const [, url, code] = args;
  if (!url || !code) { console.error('usage: --pair <url> <code>'); process.exit(2); }
  const d = await call(`${base(url)}/auth/pair`, {
    method: 'POST', headers: { 'content-type': 'application/json' },
    body: JSON.stringify({ code, deviceName: `Update publisher (${os.hostname()})`, platform: 'cli' }),
  });
  if (!d.device.capabilities.includes('settings:write')) console.warn('Warning: this device is not an owner; publishing will be refused.');
  save({ url, refreshToken: d.refreshToken });
  console.log(`Paired as ${d.device.name} (${d.device.role}). Credentials saved to ${credFile}`);
  process.exit(0);
}

if (!fs.existsSync(credFile)) { console.error(`Not paired. Run: node scripts/publish-update.mjs --pair <url> <code>`); process.exit(2); }
const cred = JSON.parse(fs.readFileSync(credFile, 'utf8'));

const apk = opt('--apk') ?? path.join(here, '..', 'app', 'build', 'outputs', 'apk', 'release', 'app-release.apk');
const metaFile = path.join(path.dirname(apk), 'output-metadata.json');
if (!fs.existsSync(apk) || !fs.existsSync(metaFile)) { console.error(`APK or output-metadata.json not found next to ${apk}. Build first.`); process.exit(2); }
const meta = JSON.parse(fs.readFileSync(metaFile, 'utf8'));
const el = meta.elements?.[0];
if (meta.applicationId !== 'ai.pipilot.app' || !el?.versionCode) { console.error('Unexpected output-metadata.json'); process.exit(2); }

// Rotate the refresh token first and store the new one immediately (reusing an old one revokes the session).
const tokens = await call(`${base(cred.url)}/auth/refresh`, {
  method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify({ refreshToken: cred.refreshToken }),
});
save({ ...cred, refreshToken: tokens.refreshToken });

const q = new URLSearchParams({ versionCode: String(el.versionCode), versionName: el.versionName, notes: opt('--notes') ?? '' });
const size = fs.statSync(apk).size;
console.log(`Uploading ${path.basename(apk)} ${el.versionName} (${el.versionCode}), ${(size / 1048576).toFixed(1)} MiB …`);
const out = await call(`${base(cred.url)}/updates/android?${q}`, {
  method: 'PUT',
  headers: { authorization: `Bearer ${tokens.accessToken}`, 'content-type': 'application/octet-stream', 'content-length': String(size) },
  body: fs.createReadStream(apk), duplex: 'half',
});
console.log(`Published ${out.latest.versionName} (${out.latest.versionCode}) sha256 ${out.latest.sha256}`);
console.log('Phones will offer the update on next start, from Settings → App updates, or via the background check (≤ 15 min).');
