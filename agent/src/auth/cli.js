#!/usr/bin/env node
// Console-only pairing: run on the Pi as the pipilot user.
//   sudo -u pipilot node /opt/pipilot/agent/src/auth/cli.js pair --role owner
import { loadConfig } from '../config.js';
import { openDatabase } from '../database/db.js';
import { createAuthService } from './authService.js';
import { createAuditLog } from '../security/audit.js';

const [, , cmd, ...rest] = process.argv;
const roleIdx = rest.indexOf('--role');
const role = roleIdx >= 0 ? rest[roleIdx + 1] : 'owner';

if (cmd !== 'pair') {
  console.error('Usage: cli.js pair [--role owner|operator|viewer]');
  process.exit(2);
}

const config = loadConfig();
const db = openDatabase(config.dbPath);
const audit = createAuditLog(db);
// Pairing-code creation needs no signing key.
const auth = createAuthService({ db, config, signingKey: Buffer.alloc(32), audit });
const { code, expiresAt } = auth.createPairingCode({ role });
audit.record({ actorType: 'console', action: 'auth.pairing_code.create', detail: { role } });
db.close();

console.log(`\nPiPilot pairing code (${role}):\n\n    ${code}\n\nExpires ${new Date(expiresAt).toLocaleString()}. Single use. Enter it in the PiPilot Android app.\n`);
