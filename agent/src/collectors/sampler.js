import { EventEmitter } from 'node:events';

/**
 * Periodically samples telemetry, publishes it, stores bounded history and
 * prunes rows older than the retention window.
 */
export class MetricsSampler extends EventEmitter {
  constructor({ collector, db, config, logger, clock = () => Date.now() }) {
    super();
    Object.assign(this, { collector, db, config, logger, clock });
    this.latest = null;
    this.timer = null;
    this.lastPersist = 0;
    this.lastPrune = 0;
    this.insert = db.prepare(`INSERT INTO system_metrics (node_id, ts, cpu_pct, load1, mem_used, mem_total, swap_used, temp_c, disk_used_pct, net_rx_bps, net_tx_bps)
      VALUES (@node, @ts, @cpu, @load1, @memUsed, @memTotal, @swapUsed, @temp, @disk, @rx, @tx)`);
    this.prune = db.prepare('DELETE FROM system_metrics WHERE ts < ?');
  }

  start() {
    if (this.timer) return;
    this.tick();
    this.timer = setInterval(() => this.tick(), this.config.telemetry.intervalMs);
    this.timer.unref?.();
  }

  stop() {
    clearInterval(this.timer);
    this.timer = null;
  }

  tick() {
    let snap;
    try {
      snap = this.collector.sample();
    } catch (err) {
      this.logger?.error({ err }, 'telemetry sample failed');
      return null;
    }
    this.latest = snap;
    this.emit('sample', snap);
    const t = snap.ts;
    if (snap.intervalSec != null && t - this.lastPersist >= this.config.telemetry.historyIntervalMs) {
      this.lastPersist = t;
      this.persist(snap);
    }
    if (t - this.lastPrune >= 3_600_000) {
      this.lastPrune = t;
      const cutoff = t - this.config.telemetry.retentionDays * 86_400_000;
      const { changes } = this.prune.run(cutoff);
      if (changes) this.logger?.debug({ changes }, 'pruned metric history');
    }
    return snap;
  }

  persist(s) {
    this.insert.run({
      node: this.config.nodeId, ts: s.ts,
      cpu: s.summary.cpuPercent, load1: s.cpu?.load?.load1 ?? null,
      memUsed: s.memory?.used ?? null, memTotal: s.memory?.total ?? null, swapUsed: s.memory?.swap?.used ?? null,
      temp: s.summary.tempC, disk: s.summary.rootDiskUsedPercent,
      rx: s.summary.netRxBps, tx: s.summary.netTxBps,
    });
  }

  history({ from, to, limit = 1440 }) {
    return this.db.prepare(`SELECT ts, cpu_pct, load1, mem_used, mem_total, swap_used, temp_c, disk_used_pct, net_rx_bps, net_tx_bps
      FROM system_metrics WHERE node_id = ? AND ts >= ? AND ts <= ? ORDER BY ts DESC LIMIT ?`)
      .all(this.config.nodeId, from, to, limit).reverse();
  }
}
