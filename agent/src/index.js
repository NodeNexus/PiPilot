#!/usr/bin/env node
import { loadConfig } from './config.js';
import { createLogger } from './utils/logger.js';
import { buildApp } from './app.js';
import { applyPendingRestore } from './backup/backupService.js';

let config;
try {
  config = loadConfig();
} catch (err) {
  console.error(err.message);
  process.exit(78); // EX_CONFIG: systemd will not hot-loop on bad config (see RestartPreventExitStatus)
}

const logger = createLogger(config);
// An approved database restore is staged as pipilot.db.restore-pending; swap it in before opening.
try {
  const kept = applyPendingRestore(config.dbPath);
  if (kept) logger.warn({ previousDatabase: kept }, 'applied pending database restore');
} catch (err) {
  logger.error({ err }, 'could not apply pending database restore; continuing with the current database');
}
const app = await buildApp(config, { logger });

let shuttingDown = false;
async function shutdown(signal) {
  if (shuttingDown) return;
  shuttingDown = true;
  logger.info({ signal }, 'shutting down');
  const force = setTimeout(() => {
    logger.error('graceful shutdown timed out; exiting');
    process.exit(1);
  }, 10_000);
  force.unref();
  try {
    await app.close();
    logger.info('shutdown complete');
    process.exit(0);
  } catch (err) {
    logger.error({ err }, 'error during shutdown');
    process.exit(1);
  }
}
process.on('SIGTERM', () => shutdown('SIGTERM'));
process.on('SIGINT', () => shutdown('SIGINT'));
process.on('unhandledRejection', (err) => logger.error({ err }, 'unhandled promise rejection'));

try {
  await app.listen({ host: config.host, port: config.port });
  await app.pipilot.lan.start(); // no-op unless lan.enabled; never fatal
  app.pipilot.startBackground();
  logger.info({ host: config.host, port: config.port, db: config.dbPath }, 'PiPilot agent started');
} catch (err) {
  logger.fatal({ err }, 'failed to start');
  process.exit(1);
}
