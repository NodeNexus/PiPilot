import crypto from 'node:crypto';
import { EventEmitter } from 'node:events';

const METRICS = {
  cpu_pct: (s) => s.summary.cpuPercent,
  temp_c: (s) => s.summary.tempC,
  mem_used_pct: (s) => s.summary.memUsedPercent,
  disk_used_pct: (s) => s.summary.rootDiskUsedPercent,
  swap_used_pct: (s) => (s.memory?.swap?.total ? (s.memory.swap.used / s.memory.swap.total) * 100 : null),
};
const CMP = { '>': (a, b) => a > b, '>=': (a, b) => a >= b, '<': (a, b) => a < b, '<=': (a, b) => a <= b };

/**
 * Evaluates notification_rules against telemetry samples. A rule fires once its
 * condition has held for duration_sec, and resolves when it no longer holds.
 * Emits 'alert' ({type:'opened'|'resolved', alert}).
 */
export class AlertEngine extends EventEmitter {
  constructor({ db, clock = () => Date.now() }) {
    super();
    this.db = db;
    this.clock = clock;
    this.since = new Map(); // ruleId -> first breach ts
    this.reload();
  }

  reload() {
    this.rules = this.db.prepare('SELECT * FROM notification_rules WHERE enabled = 1').all().filter((r) => METRICS[r.metric]);
  }

  openAlert(ruleId) {
    return this.db.prepare('SELECT * FROM alerts WHERE rule_id = ? AND resolved_at IS NULL').get(ruleId);
  }

  evaluate(sample) {
    const t = this.clock();
    for (const r of this.rules) {
      const v = METRICS[r.metric](sample);
      const breached = v != null && CMP[r.comparator](v, r.threshold);
      const open = this.openAlert(r.id);
      if (breached) {
        if (!this.since.has(r.id)) this.since.set(r.id, t);
        if (!open && t - this.since.get(r.id) >= r.duration_sec * 1000) {
          const alert = {
            id: crypto.randomUUID(), rule_id: r.id, kind: r.metric, severity: r.severity,
            message: `${r.metric} ${r.comparator} ${r.threshold} (current ${v.toFixed(1)})`, started_at: t,
          };
          this.db.prepare('INSERT INTO alerts (id, rule_id, kind, severity, message, started_at) VALUES (@id, @rule_id, @kind, @severity, @message, @started_at)').run(alert);
          this.emit('alert', { type: 'opened', alert });
        }
      } else {
        this.since.delete(r.id);
        if (open) {
          this.db.prepare('UPDATE alerts SET resolved_at = ? WHERE id = ?').run(t, open.id);
          this.emit('alert', { type: 'resolved', alert: { ...open, resolved_at: t } });
        }
      }
    }
  }

  /** Raise an alert from another subsystem (service failure, backup failure, ...). */
  raise({ kind, severity, message }) {
    const alert = { id: crypto.randomUUID(), rule_id: null, kind, severity, message, started_at: this.clock() };
    this.db.prepare('INSERT INTO alerts (id, rule_id, kind, severity, message, started_at) VALUES (@id, @rule_id, @kind, @severity, @message, @started_at)').run(alert);
    this.emit('alert', { type: 'opened', alert });
    return alert;
  }

  list({ open = false, limit = 100 } = {}) {
    return this.db.prepare(`SELECT * FROM alerts ${open ? 'WHERE resolved_at IS NULL' : ''} ORDER BY started_at DESC LIMIT ?`).all(limit);
  }
}
