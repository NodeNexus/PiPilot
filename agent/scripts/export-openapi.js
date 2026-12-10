// Writes the generated OpenAPI document to docs/openapi.json without touching the host.
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { fileURLToPath } from 'node:url';
import { loadConfig } from '../src/config.js';
import { openDatabase } from '../src/database/db.js';
import { buildApp } from '../src/app.js';

const here = path.dirname(fileURLToPath(import.meta.url));
const config = loadConfig({ file: null, env: {}, overrides: { env: 'test', dataDir: path.join(here, '.tmp') } });
const app = await buildApp(config, { db: openDatabase(':memory:'), signingKey: crypto.randomBytes(32), docker: null });
await app.ready();
const out = path.resolve(here, '../../docs/openapi.json');
fs.writeFileSync(out, JSON.stringify(app.swagger(), null, 2) + '\n');
console.log(`wrote ${out} (${Object.keys(app.swagger().paths).length} paths)`);
await app.close();
