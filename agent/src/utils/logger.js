import pino from 'pino';
import { PINO_REDACT_PATHS } from '../security/redact.js';

export function createLogger(config) {
  const opts = {
    level: config.env === 'test' ? 'silent' : config.logLevel,
    redact: { paths: PINO_REDACT_PATHS, censor: '[REDACTED]' },
    base: { svc: 'pipilot-agent', node: config.nodeId },
    timestamp: pino.stdTimeFunctions.isoTime,
  };
  // systemd/journald captures stdout; optional file destination for the log viewer.
  if (config.logFile) {
    return pino(opts, pino.multistream([
      { stream: process.stdout },
      { stream: pino.destination({ dest: config.logFile, mkdir: true, sync: false }) },
    ]));
  }
  return pino(opts);
}
