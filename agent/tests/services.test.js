import { test, describe, before, after } from 'node:test';
import assert from 'node:assert/strict';
import { buildTestApp } from './helpers.js';
import { createSystemdAdapter, parseShow, parseListUnits, parseJournal } from '../src/adapters/systemd.js';
import { createPm2Adapter, mapJlist } from '../src/adapters/pm2.js';
import { safeExec } from '../src/adapters/exec.js';

describe('service control through the registry', () => {
  let t, owner, operator;
  before(async () => {
    t = await buildTestApp();
    owner = await t.pair('owner');
    operator = await t.pair('operator');
  });
  after(async () => { await t.close(); });

  const register = (payload) => t.app.inject({ method: 'POST', url: '/api/v1/services/registry', headers: owner.headers, payload });
  const act = (id, action, who = operator) => t.app.inject({ method: 'POST', url: `/api/v1/services/${id}/actions`, headers: who.headers, payload: { action } });

  test('external (e.g. UniStick.Co) services are protected by default and cannot be controlled', async () => {
    const r = await register({ kind: 'pm2', ref: 'unistick', permissions: ['restart'] });
    assert.equal(r.statusCode, 201);
    assert.equal(r.json().data.protected, true);
    const a = await act(r.json().data.id, 'restart', owner);
    assert.equal(a.statusCode, 403);
    assert.match(a.json().error.message, /protected/);
    assert.equal(t.ctx.adapters.pm2.calls.length, 0, 'adapter never invoked');
  });

  test('a PiPilot-owned service with permission can be restarted; disallowed actions are refused', async () => {
    const r = await register({ kind: 'systemd', ref: 'pipilot-minecraft.service', owner: 'pipilot', permissions: ['restart'] });
    const id = r.json().data.id;
    assert.equal(r.json().data.protected, false);
    const ok = await act(id, 'restart');
    assert.equal(ok.statusCode, 200);
    assert.deepEqual(t.ctx.adapters.systemd.calls.filter((c) => c[0] === 'restart'), [['restart', 'pipilot-minecraft.service']]);
    const no = await act(id, 'stop');
    assert.equal(no.statusCode, 403);
    const audit = t.db.prepare("SELECT action, outcome FROM audit_logs WHERE resource = 'systemd:pipilot-minecraft.service' ORDER BY id").all();
    assert.deepEqual(audit.map((a) => `${a.action}:${a.outcome}`), ['services.register:success', 'services.restart:success', 'services.stop:denied']);
  });

  test('registration rejects injection-shaped references', async () => {
    for (const ref of ['-x.service', 'a;rm -rf /.service', 'foo.service --now', '$(id).service', 'unit', '../etc/passwd.service']) {
      const r = await register({ kind: 'systemd', ref });
      assert.equal(r.statusCode, 400, ref);
    }
    for (const ref of ['--help', 'app name', 'a|b']) {
      assert.equal((await register({ kind: 'pm2', ref })).statusCode, 400, ref);
    }
  });

  test('duplicate registration conflicts; unknown action enum is a validation error', async () => {
    await register({ kind: 'systemd', ref: 'dup.service' });
    assert.equal((await register({ kind: 'systemd', ref: 'dup.service' })).statusCode, 409);
    const r = await t.app.inject({ method: 'POST', url: `/api/v1/services/${'0'.repeat(8)}-0000-4000-8000-${'0'.repeat(12)}/actions`, headers: operator.headers, payload: { action: 'exec' } });
    assert.equal(r.statusCode, 400);
    assert.equal(r.json().error.code, 'VALIDATION_ERROR');
  });

  test('service logs are redacted', async () => {
    const list = await t.app.inject({ method: 'GET', url: '/api/v1/services?kind=systemd', headers: owner.headers });
    const id = list.json().data.find((s) => s.ref === 'pipilot-minecraft.service').id;
    const r = await t.app.inject({ method: 'GET', url: `/api/v1/services/${id}/logs`, headers: operator.headers });
    assert.equal(r.statusCode, 200);
    assert.ok(!r.body.includes('supersecretvalue123'));
    assert.ok(r.body.includes('[REDACTED]'));
  });

  test('log endpoint refuses unregistered units', async () => {
    const r = await t.app.inject({ method: 'GET', url: '/api/v1/logs?source=journal&ref=ssh.service', headers: owner.headers });
    assert.equal(r.statusCode, 403);
  });
});

describe('adapters build exact argument arrays (no shell)', () => {
  test('systemd adapter', async () => {
    const calls = [];
    const exec = async (bin, args) => { calls.push([bin, args]); return { stdout: 'Id=x.service\nActiveState=active\nNRestarts=3\nResult=success\n', stderr: '', code: 0 }; };
    const s = createSystemdAdapter({ exec });
    await s.action('pipilot-app.service', 'restart');
    await s.status('pipilot-app.service');
    await s.logs('pipilot-app.service', { lines: 999999 });
    assert.deepEqual(calls[0], ['systemctl', ['restart', '--no-ask-password', 'pipilot-app.service']]);
    assert.equal(calls[1][1][0], 'show');
    assert.deepEqual(calls[2][1].slice(0, 5), ['--no-pager', '-o', 'json', '-n', '5000']);
    await assert.rejects(s.action('x.service; reboot', 'restart'), /Invalid systemd unit/);
    await assert.rejects(s.action('-H.service', 'restart'), /Invalid systemd unit/);
    await assert.rejects(s.action('ok.service', 'mask'), /Invalid action/);
  });

  test('pm2 adapter strips env and refuses unsupported actions', async () => {
    const exec = async () => ({ stdout: 'warn\n' + JSON.stringify([{ name: 'unistick', pm_id: 0, pid: 10, pm2_env: { status: 'online', restart_time: 2, env: { DB_PASSWORD: 'x' } }, monit: { cpu: 1, memory: 2 } }]), stderr: '', code: 0 });
    const p = createPm2Adapter({ exec });
    const list = await p.discover();
    assert.equal(list[0].name, 'unistick');
    assert.ok(!JSON.stringify(list).includes('DB_PASSWORD'));
    await assert.rejects(p.action('unistick', 'delete'), /not supported/);
    await assert.rejects(p.action('--force', 'restart'), /Invalid PM2/);
  });

  test('safeExec only runs allow-listed binaries', async () => {
    await assert.rejects(safeExec('bash', ['-c', 'id']), /not allowed/);
    await assert.rejects(safeExec('/bin/sh', []), /not allowed/);
    await assert.rejects(safeExec('systemctl', ['a\0b']), /Invalid command arguments/);
  });

  test('parsers', () => {
    const s = parseShow('Id=a.service\nActiveState=failed\nResult=exit-code\nNRestarts=4\nMainPID=0\n');
    assert.equal(s.unexpectedExit, true);
    assert.equal(s.restarts, 4);
    assert.equal(s.mainPid, null);
    assert.equal(parseListUnits('● bad.service loaded failed failed Bad thing\nssh.service loaded active running OpenSSH\n').length, 2);
    const j = parseJournal('{"MESSAGE":"hi","PRIORITY":"3","__REALTIME_TIMESTAMP":"1700000000000000","SYSLOG_IDENTIFIER":"x"}\nnot json\n');
    assert.deepEqual(j, [{ ts: 1700000000000, level: 'error', source: 'x', message: 'hi' }]);
    assert.equal(mapJlist([{ name: 'a', pm2_env: { status: 'errored', restart_time: 5 } }])[0].unexpectedExit, true);
  });
});
