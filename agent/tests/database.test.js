import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { openDatabase, checkIntegrity } from '../src/database/db.js';
import { runMigrations, MIGRATIONS_DIR } from '../src/database/migrate.js';
import { tmpDir } from './helpers.js';

const REQUIRED = ['devices', 'sessions', 'conversations', 'messages', 'ai_tasks', 'task_steps', 'tool_executions', 'approvals',
  'deployments', 'deployment_events', 'system_metrics', 'service_registry', 'container_registry', 'backup_records',
  'audit_logs', 'notification_rules', 'app_settings'];

test('migrations create every required table, WAL enabled, integrity ok', () => {
  const dir = tmpDir();
  const db = openDatabase(path.join(dir, 'pipilot.db'));
  const tables = db.prepare("SELECT name FROM sqlite_master WHERE type='table'").all().map((r) => r.name);
  for (const t of REQUIRED) assert.ok(tables.includes(t), `missing table ${t}`);
  assert.equal(db.pragma('journal_mode', { simple: true }), 'wal');
  assert.equal(db.pragma('foreign_keys', { simple: true }), 1);
  assert.equal(checkIntegrity(db).ok, true);
  db.close();
});

test('migrations are idempotent and detect tampering', () => {
  const dir = tmpDir();
  const migDir = path.join(dir, 'migrations');
  fs.mkdirSync(migDir);
  fs.copyFileSync(path.join(MIGRATIONS_DIR, '001_initial.sql'), path.join(migDir, '001_initial.sql'));
  const db = openDatabase(path.join(dir, 'x.db'), { migrate: false });
  assert.deepEqual(runMigrations(db, migDir), ['001_initial.sql']);
  assert.deepEqual(runMigrations(db, migDir), []);
  fs.appendFileSync(path.join(migDir, '001_initial.sql'), '\n-- edited\n');
  assert.throws(() => runMigrations(db, migDir), /checksum mismatch/);
  db.close();
});

test('a failing migration rolls back completely', () => {
  const dir = tmpDir();
  const migDir = path.join(dir, 'migrations');
  fs.mkdirSync(migDir);
  fs.writeFileSync(path.join(migDir, '001_bad.sql'), 'CREATE TABLE ok_table (x INTEGER);\nTHIS IS NOT SQL;');
  const db = openDatabase(':memory:', { migrate: false });
  assert.throws(() => runMigrations(db, migDir));
  const t = db.prepare("SELECT name FROM sqlite_master WHERE name='ok_table'").get();
  assert.equal(t, undefined);
  db.close();
});

test('foreign keys are enforced', () => {
  const db = openDatabase(':memory:');
  assert.throws(() => db.prepare("INSERT INTO sessions (id, device_id, family_id, refresh_token_hash, created_at, expires_at) VALUES ('s','nope','f','h',1,2)").run(), /FOREIGN KEY/);
  db.close();
});
