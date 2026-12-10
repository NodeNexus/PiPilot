import { describe, it, before, after } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { EventEmitter } from 'node:events';
import { PassThrough } from 'node:stream';
import { spawn as realSpawn, spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { buildTestApp, wsConnect, waitFor, fakeSystemd } from './helpers.js';
import { parseProcNet, listeningPorts, parsePasswd } from '../src/collectors/network.js';

/** A child-process double: echoes stdin to stdout like a shell would. */
function fakeSpawn() {
  const spawned = [];
  const fn = (cmd, args, opts) => {
    const child = new EventEmitter();
    child.stdin = new PassThrough();
    child.stdout = new PassThrough();
    child.stderr = new PassThrough();
    child.control = new PassThrough();
    child.stdio = [child.stdin, child.stdout, child.stderr, child.control];
    child.controlData = '';
    child.control.on('data', (d) => { child.controlData += d; });
    child.stdin.on('data', (d) => {
      if (d.toString() === 'exit\r') { child.emit('exit', 0); return; }
      child.stdout.write(Buffer.concat([Buffer.from('echo:'), d]));
    });
    child.killed = [];
    child.kill = (sig) => { child.killed.push(sig); };
    spawned.push({ cmd, args, opts, child });
    setImmediate(() => child.stdout.write('$ '));
    return child;
  };
  fn.spawned = spawned;
  return fn;
}

describe('terminal (human-only, opt-in)', () => {
  let t; let url; let owner; let operator; let spawn;
  before(async () => {
    spawn = fakeSpawn();
    t = await buildTestApp({ overrides: { spawn } });
    await t.app.listen({ host: '127.0.0.1', port: 0 });
    url = `ws://127.0.0.1:${t.app.server.address().port}/api/v1/ws`;
    owner = await t.pair('owner');
    operator = await t.pair('operator');
  });
  after(() => t.close());

  it('is disabled by default', async () => {
    const ws = await wsConnect(url, owner.headers);
    ws.send(JSON.stringify({ op: 'terminal.open', cols: 100, rows: 30 }));
    const e = await ws.next((m) => m.op === 'error');
    assert.equal(e.code, 'TERMINAL_DISABLED');
    assert.equal(spawn.spawned.length, 0);
    ws.close();
  });

  it('operators cannot open a terminal even when enabled', async () => {
    t.ctx.settings.set('terminal.enabled', true);
    const ws = await wsConnect(url, operator.headers);
    ws.send(JSON.stringify({ op: 'terminal.open' }));
    assert.equal((await ws.next((m) => m.op === 'error')).code, 'FORBIDDEN');
    ws.close();
  });

  it('owner session: output, input, resize, close; audited without keystrokes', async () => {
    t.ctx.settings.set('terminal.enabled', true);
    const ws = await wsConnect(url, owner.headers);
    ws.send(JSON.stringify({ op: 'terminal.open', cols: 120, rows: 40 }));
    const opened = await ws.next((m) => m.op === 'terminal.opened');
    assert.equal(opened.cols, 120);
    const child = spawn.spawned.at(-1);
    assert.equal(child.cmd, 'python3');
    assert.match(child.args[0], /pty_helper\.py$/);
    assert.equal(child.opts.env.PIPILOT_COLS, '120');
    assert.equal(child.opts.env.PIPILOT_LLM_API_KEY, undefined, 'agent environment is not inherited');
    const prompt = await ws.next((m) => m.op === 'terminal.output');
    assert.equal(Buffer.from(prompt.data, 'base64').toString(), '$ ');

    ws.send(JSON.stringify({ op: 'terminal.input', sessionId: opened.sessionId, data: Buffer.from('ls -la\r').toString('base64') }));
    const out = await ws.next((m) => m.op === 'terminal.output' && Buffer.from(m.data, 'base64').toString().startsWith('echo:'));
    assert.equal(Buffer.from(out.data, 'base64').toString(), 'echo:ls -la\r');

    ws.send(JSON.stringify({ op: 'terminal.resize', sessionId: opened.sessionId, cols: 9999, rows: 2 }));
    await waitFor(() => child.child.controlData.includes('resize'));
    assert.equal(child.child.controlData, 'resize 500 5\n');

    const sessions = (await t.app.inject({ method: 'GET', url: '/api/v1/terminal/sessions', headers: owner.headers })).json().data;
    assert.equal(sessions.sessions.length, 1);

    ws.send(JSON.stringify({ op: 'terminal.close', sessionId: opened.sessionId }));
    const exit = await ws.next((m) => m.op === 'terminal.exit');
    assert.equal(exit.reason, 'closed by user');
    assert.deepEqual(child.child.killed, ['SIGHUP']);
    const rows = t.db.prepare("SELECT action, detail FROM audit_logs WHERE action LIKE 'terminal.%' ORDER BY rowid").all();
    assert.deepEqual(rows.map((r) => r.action), ['terminal.open', 'terminal.close']);
    assert.doesNotMatch(JSON.stringify(rows), /ls -la/);
    assert.equal(JSON.parse(rows[1].detail).bytesIn, 7);
    ws.close();
  });

  it('another client cannot write to someone else’s session', async () => {
    const a = await wsConnect(url, owner.headers);
    a.send(JSON.stringify({ op: 'terminal.open' }));
    const opened = await a.next((m) => m.op === 'terminal.opened');
    const owner2 = await t.pair('owner', 'second-phone');
    const b = await wsConnect(url, owner2.headers);
    b.send(JSON.stringify({ op: 'terminal.input', sessionId: opened.sessionId, data: Buffer.from('rm -rf /\r').toString('base64') }));
    assert.equal((await b.next((m) => m.op === 'error')).code, 'BAD_REQUEST');
    a.close();
    b.close();
  });

  it('shell exit and disconnect both end the session; disabling the setting closes sessions', async () => {
    const ws = await wsConnect(url, owner.headers);
    ws.send(JSON.stringify({ op: 'terminal.open' }));
    const o1 = await ws.next((m) => m.op === 'terminal.opened');
    ws.send(JSON.stringify({ op: 'terminal.input', sessionId: o1.sessionId, data: Buffer.from('exit\r').toString('base64') }));
    assert.match((await ws.next((m) => m.op === 'terminal.exit')).reason, /shell exited/);

    ws.send(JSON.stringify({ op: 'terminal.open' }));
    await ws.next((m) => m.op === 'terminal.opened');
    await t.app.inject({ method: 'PUT', url: '/api/v1/settings/terminal.enabled', headers: owner.headers, payload: { value: false } });
    assert.match((await ws.next((m) => m.op === 'terminal.exit')).reason, /disabled/);
    ws.close();
    await waitFor(() => t.ctx.terminal.list().length === 0);
  });
});

describe('pty helper (real PTY; Linux/macOS only)', { skip: process.platform === 'win32' || spawnSync('python3', ['--version']).status !== 0 ? 'needs python3 with the pty module (Linux/macOS)' : false }, () => {
  it('runs a shell in a PTY, honours resize, and exits with the shell', async () => {
    const helper = path.join(path.dirname(fileURLToPath(import.meta.url)), '..', 'src', 'terminal', 'pty_helper.py');
    const child = realSpawn('python3', [helper, '/bin/sh'], { stdio: ['pipe', 'pipe', 'pipe', 'pipe'], env: { PATH: '/usr/bin:/bin', PIPILOT_COLS: '80', PIPILOT_ROWS: '24' } });
    let out = '';
    child.stdout.on('data', (d) => { out += d; });
    child.stdio[3].write('resize 132 43\n');
    child.stdin.write('stty size; echo marker-$((40+2))\n');
    await waitFor(() => out.includes('marker-42'), { timeoutMs: 5000 });
    assert.match(out, /43 132/);
    child.stdin.write('exit\n');
    const code = await new Promise((r) => child.on('exit', r));
    assert.equal(code, 0);
  });
});

describe('network and processes', () => {
  let t; let owner;
  before(async () => {
    t = await buildTestApp({
      overrides: {
        exec: async (bin, args) => {
          assert.equal(bin, 'tailscale');
          assert.deepEqual(args, ['status', '--json']);
          return { code: 0, stderr: '', stdout: JSON.stringify({ BackendState: 'Running', Version: '1.76.6', Self: { HostName: 'pi', DNSName: 'pi.tail1234.ts.net.', TailscaleIPs: ['100.64.0.5'], Online: true }, MagicDNSSuffix: 'tail1234.ts.net', Peer: { a: { Online: true }, b: { Online: false } } }) };
        },
      },
    });
    const put = (rel, text) => { const p = path.join(t.host.proc, rel); fs.mkdirSync(path.dirname(p), { recursive: true }); fs.writeFileSync(p, text); };
    const hdr = '  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode\n';
    put('net/tcp', `${hdr}   0: 00000000:0016 00000000:0000 0A 00000000:00000000 00:00000000 00000000     0        0 1001 1 0000000000000000 100 0 0 10 0\n   1: 0100007F:1C8E 00000000:0000 0A 00000000:00000000 00:00000000 00000000   999        0 1002 1 0000000000000000 100 0 0 10 0\n   2: 0500A8C0:0016 0200A8C0:D431 01 00000000:00000000 02:000A7214 00000000     0        0 1003 4 0000000000000000 20 4 30 10 -1\n`);
    put('net/tcp6', `${hdr}   0: 00000000000000000000000000000000:0050 00000000000000000000000000000000:0000 0A 00000000:00000000 00:00000000 00000000    33        0 1004 1 0000000000000000 100 0 0 10 0\n`);
    put('net/udp', `${hdr}   0: 00000000:A1BC 00000000:0000 07 00000000:00000000 00:00000000 00000000     0        0 1005 2 0000000000000000 0\n`);
    fs.writeFileSync(path.join(t.host.etc, 'passwd'), 'root:x:0:0:root:/root:/bin/bash\nwww-data:x:33:33::/var/www:/usr/sbin/nologin\npipilot:x:999:999::/var/lib/pipilot:/usr/sbin/nologin\npi:x:1000:1000::/home/pi:/bin/bash\n');
    owner = await t.pair('owner');
  });
  after(() => t.close());

  it('parses /proc/net sockets (IPv4/IPv6, LISTEN only for TCP)', () => {
    const ports = listeningPorts(t.host.proc);
    assert.deepEqual(ports.map((p) => `${p.proto}:${p.address}:${p.port}`), ['tcp:0.0.0.0:22', 'tcp6::::80', 'tcp:127.0.0.1:7310', 'udp:0.0.0.0:41404']);
    assert.equal(parseProcNet('', 'tcp').length, 0);
    assert.equal(parsePasswd('a:x:5:5::/:/bin/sh').get(5), 'a');
  });

  it('network overview: interfaces, Tailscale status and port owners', async () => {
    const r = await t.app.inject({ method: 'GET', url: '/api/v1/network/overview', headers: owner.headers });
    assert.equal(r.statusCode, 200, r.body);
    const n = r.json().data;
    assert.equal(n.tailscale.backendState, 'Running');
    assert.deepEqual(n.tailscale.self.ips, ['100.64.0.5']);
    assert.deepEqual(n.tailscale.peers, { total: 2, online: 1 });
    assert.equal(n.listening.find((p) => p.port === 7310).user, 'pipilot');
    assert.equal(n.listening.find((p) => p.port === 80).user, 'www-data');
    assert.ok(n.interfaces.some((i) => i.name === 'eth0'));
  });

  it('process list includes user names, start time and command line', async () => {
    fs.writeFileSync(path.join(t.host.proc, '4242', 'cmdline'), 'node\0/srv/unistick/server.js\0');
    const r = (await t.app.inject({ method: 'GET', url: '/api/v1/system/processes?sort=memory', headers: owner.headers })).json().data;
    const node = r.processes.find((p) => p.pid === 4242);
    assert.equal(node.user, 'pi');
    assert.equal(node.command, 'node /srv/unistick/server.js');
    assert.ok(node.startTime > 0 && node.startTime < Date.now());
    assert.equal(r.processes.find((p) => p.pid === 1).user, 'root');
  });
});

describe('maintenance scheduler', () => {
  let t; let systemd;
  before(async () => {
    systemd = fakeSystemd();
    const status = systemd.status;
    systemd.failing = new Set();
    systemd.status = async (unit) => (systemd.failing.has(unit) ? { unit, activeState: 'failed', subState: 'failed' } : status(unit));
    t = await buildTestApp({ systemd });
  });
  after(() => t.close());

  it('schedules a daily database backup once and applies retention', async () => {
    t.ctx.maintenance.scheduleBackups();
    t.ctx.maintenance.scheduleBackups(); // de-duplicated while queued
    const job = await waitFor(() => t.ctx.jobs.list({ limit: 20 }).find((j) => j.kind === 'backup.create' && j.status === 'succeeded'));
    assert.equal(job.payload.kind, 'database');
    assert.equal(t.ctx.jobs.list({ limit: 50 }).filter((j) => j.kind === 'backup.create').length, 1);
    t.ctx.maintenance.scheduleBackups(); // a recent backup exists → nothing new
    assert.equal(t.ctx.jobs.list({ limit: 50 }).filter((j) => j.kind === 'backup.create').length, 1);
  });

  it('raises one alert when a registered service fails, and re-arms after recovery', async () => {
    t.ctx.registry.register({ kind: 'systemd', ref: 'nginx.service', owner: 'external' });
    systemd.failing.add('nginx.service');
    await t.ctx.maintenance.watchServices();
    await t.ctx.maintenance.watchServices();
    const count = () => t.ctx.alerts.list({ limit: 100 }).filter((a) => a.kind === 'service_failure').length;
    assert.equal(count(), 1);
    assert.equal(t.ctx.alerts.list({ limit: 1 })[0].severity, 'critical'); // external services are protected → critical
    systemd.failing.delete('nginx.service');
    await t.ctx.maintenance.watchServices();
    systemd.failing.add('nginx.service');
    await t.ctx.maintenance.watchServices();
    assert.equal(count(), 2);
  });

  it('alerts when Tailscale goes down', () => {
    t.ctx.sampler.latest = { network: { tailscaleUp: true } };
    t.ctx.maintenance.watchTailscale();
    t.ctx.sampler.latest = { network: { tailscaleUp: false } };
    t.ctx.maintenance.watchTailscale();
    assert.ok(t.ctx.alerts.list({ open: true }).some((a) => a.kind === 'tailscale_down'));
  });

  it('swap usage is an alert metric', () => {
    const rule = t.db.prepare("SELECT * FROM notification_rules WHERE metric = 'swap_used_pct'").get();
    assert.ok(rule);
    t.ctx.alerts.reload();
    assert.ok(t.ctx.alerts.rules.some((r) => r.metric === 'swap_used_pct'));
  });
});
