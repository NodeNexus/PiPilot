// Serves a real PiPilot agent (fake Linux host underneath, temp data dir) on loopback for the
// Android end-to-end test. Writes {url, code} to the file given as argv[2]; stops after 240 s.
// Development only: never run against a real host.
import fs from 'node:fs';
import { buildTestApp } from '../tests/helpers.js';

const out = process.argv[2];
if (!out) { console.error('usage: node scripts/e2e-server.mjs <out.json> [port]'); process.exit(2); }
const port = Number(process.argv[3] ?? 7399);
const t = await buildTestApp();
await t.app.listen({ host: '127.0.0.1', port });
t.ctx.startBackground();
const codes = Array.from({ length: Number(process.env.E2E_CODES ?? 1) }, () => t.ctx.auth.createPairingCode({ role: 'owner' }).code);
fs.writeFileSync(out, JSON.stringify({ url: `http://127.0.0.1:${port}`, code: codes[0], codes }));
console.log('E2E agent ready on port', port);
const stop = async () => { await t.close(); process.exit(0); };
setTimeout(stop, Number(process.env.E2E_TTL_MS ?? 240_000));
process.on('SIGTERM', stop); process.on('SIGINT', stop);
