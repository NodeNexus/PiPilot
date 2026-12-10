#!/usr/bin/env node
// Database maintenance from the Pi console (run as the pipilot user):
//   sudo -u pipilot PIPILOT_CONFIG=/etc/pipilot/config.json node /opt/pipilot/agent/src/database/cli.js migrate
//   ... cli.js check     → PRAGMA integrity_check + foreign_key_check (read-only)
import { loadConfig } from '../config.js';
import { openDatabase, checkIntegrity } from './db.js';
import { runMigrations } from './migrate.js';

const [, , cmd] = process.argv;
if (cmd !== 'migrate' && cmd !== 'check') {
  console.error('Usage: cli.js migrate | check');
  process.exit(2);
}
const config = loadConfig();
const db = openDatabase(config.dbPath, { migrate: false });
try {
  if (cmd === 'migrate') {
    const applied = runMigrations(db);
    console.log(applied.length ? `Applied migrations: ${applied.join(', ')}` : 'Database schema is up to date.');
  }
  const res = checkIntegrity(db);
  console.log(`Integrity: ${res.integrity}; foreign key violations: ${res.foreignKeyViolations}`);
  process.exitCode = res.ok ? 0 : 1;
} finally {
  db.close();
}
