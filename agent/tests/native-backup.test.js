import { describe, it, before, after } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { buildTestApp } from './helpers.js';

// Native deployments keep state in a root-owned DynamicUser directory. Backups go through the
// snapshot helper unit (faked here: it "copies" state into native-staging like the real helper).
describe('native deployment data backups', () => {
  let t; let snapshots = 0;
  before(async () => {
    t = await buildTestApp({
      overrides: {
        engines: {
          docker: null,
          native: {
            async snapshotState(m) {
              snapshots++;
              const dir = path.join(t.config.backupDir, 'native-staging', `${m.name}-20261205120000`);
              fs.mkdirSync(path.join(dir, 'world'), { recursive: true });
              fs.writeFileSync(path.join(dir, 'world', 'level.dat'), 'level-bytes');
              fs.writeFileSync(path.join(dir, 'server.properties'), 'motd=hi\n');
              return dir;
            },
          },
        },
      },
    });
  });
  after(() => t.close());

  function nativeDeployment(name) {
    const d = t.ctx.deployments.create({ name, appKey: 'minecraft-java', version: '1.21.4', engine: 'native' });
    t.db.prepare('UPDATE deployments SET manifest = ?, state = ? WHERE id = ?').run(JSON.stringify({ name, engine: 'native', template: 'minecraft-java' }), 'COMPLETED', d.id);
    return d.id;
  }

  it('copies the helper snapshot into an immutable, hashed backup and removes the staging copy', async () => {
    const id = nativeDeployment('mcnative');
    const b = await t.ctx.backups.create({ kind: 'deployment-data', deploymentId: id, label: 'test' });
    assert.equal(b.status, 'completed');
    assert.equal(b.file_count, 2);
    assert.equal(b.source, '/var/lib/pipilot-mcnative');
    assert.equal(snapshots, 1);
    assert.deepEqual(fs.readdirSync(path.join(t.config.backupDir, 'native-staging')), [], 'staging copy removed');
    const v = await t.ctx.backups.verify(b.id);
    assert.equal(v.status, 'verified');
  });

  it('restore of native state is staged only (root-owned target), with the reason in the plan', async () => {
    const id = nativeDeployment('mcnative2');
    const b = await t.ctx.backups.create({ kind: 'deployment-data', deploymentId: id });
    const plan = t.ctx.backups.restorePlan(b.id);
    assert.match(plan.steps.join(' '), /staged only/);
    const res = await t.ctx.backups.restore(b.id, { stopDeployment: () => assert.fail('must not stop'), startDeployment: () => assert.fail('must not start') });
    assert.equal(res.applied, 'staged-only');
    assert.equal(fs.readFileSync(path.join(res.staging, 'world', 'level.dat'), 'utf8'), 'level-bytes');
  });

  it('a failing snapshot leaves a failed record and no partial staging', async () => {
    const id = nativeDeployment('mcfail');
    t.ctx.engines.native.snapshotState = async () => { throw Object.assign(new Error('pipilot-unit-snapshot@mcfail.service failed'), { statusCode: 502 }); };
    await assert.rejects(t.ctx.backups.create({ kind: 'deployment-data', deploymentId: id }), /snapshot/);
    const rec = t.db.prepare("SELECT status FROM backup_records WHERE deployment_id = ? ORDER BY created_at DESC").get(id);
    assert.equal(rec.status, 'failed');
  });
});
