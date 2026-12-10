import fs from 'node:fs';
import path from 'node:path';
import Database from 'better-sqlite3';
import { runMigrations } from './migrate.js';

/**
 * Open PiPilot's own SQLite database (never another application's).
 * WAL mode, foreign keys, sane busy timeout; migrations applied on open.
 */
export function openDatabase(dbPath, { migrate = true, logger } = {}) {
  if (dbPath !== ':memory:') fs.mkdirSync(path.dirname(dbPath), { recursive: true, mode: 0o750 });
  const db = new Database(dbPath);
  if (dbPath !== ':memory:') {
    const mode = db.pragma('journal_mode = WAL', { simple: true });
    if (mode !== 'wal') throw new Error(`Could not enable WAL mode (got ${mode})`);
  }
  db.pragma('foreign_keys = ON');
  db.pragma('busy_timeout = 5000');
  db.pragma('synchronous = NORMAL');
  if (migrate) {
    const applied = runMigrations(db);
    if (applied.length && logger) logger.info({ applied }, 'database migrations applied');
  }
  return db;
}

/** Returns 'ok' or a list of problems from PRAGMA integrity_check / foreign_key_check. */
export function checkIntegrity(db) {
  const integrity = db.pragma('integrity_check', { simple: true });
  const fk = db.pragma('foreign_key_check');
  return { ok: integrity === 'ok' && fk.length === 0, integrity, foreignKeyViolations: fk.length };
}

export const now = () => Date.now();
export const toJson = (v) => (v === undefined || v === null ? null : JSON.stringify(v));
export const fromJson = (s) => (s == null ? null : JSON.parse(s));
