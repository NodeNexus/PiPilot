import { describe, it, before } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { renderUnit } from '../src/deployment/nativeEngine.js';
import { tmpDir } from './helpers.js';

const HELPER = path.join(path.dirname(fileURLToPath(import.meta.url)), '..', '..', 'deployment', 'scripts', 'pipilot-unit-helper');
const hasBash = spawnSync('bash', ['--version']).status === 0;

/**
 * Runs the real root helper's validate_unit() against rendered units. The copy under
 * test only differs in: staging root → temp dir, owner check → current user, and the
 * install action stops after validation (no systemctl, no /etc writes).
 */
describe('privileged unit helper validation', { skip: hasBash ? false : 'bash not available' }, () => {
  let dir; let script;
  const toBash = (p) => p.replace(/\\/g, '/').replace(/^([A-Za-z]):/, (_, d) => `/${d.toLowerCase()}`);
  before(() => {
    dir = tmpDir('pipilot-helper-');
    const src = fs.readFileSync(HELPER, 'utf8');
    const staging = toBash(path.join(dir, 'native'));
    script = path.join(dir, 'helper-under-test.sh');
    const patched = src
      .replace('STAGING_ROOT=/var/lib/pipilot/native', `STAGING_ROOT=${staging}`)
      .replace('[[ "$(stat -c %U "$f")" == "pipilot" ]] || die "staged unit not owned by pipilot"', ': # owner check needs the pipilot user')
      .replace('    validate_unit "$SRC"\n', '    validate_unit "$SRC"; echo valid; exit 0\n');
    assert.notEqual(patched, src);
    assert.match(patched, /echo valid; exit 0/);
    fs.writeFileSync(script, patched);
    return staging;
  });

  const check = (name, unitText) => {
    const d = path.join(dir, 'native', name);
    fs.mkdirSync(d, { recursive: true });
    fs.writeFileSync(path.join(d, `pipilot-${name}.service`), unitText);
    return spawnSync('bash', [toBash(script), 'install', `pipilot-${name}.service`], { encoding: 'utf8' });
  };
  const m = (name, extra = {}) => ({ name, template: 'minecraft-java', version: '1.21.4', native: { exec: ['/usr/bin/java', '-Xmx1024M', '-jar', '/opt/app/server.jar', 'nogui'], env: { HOME: `/var/lib/pipilot-${name}` }, files: { 'eula.txt': 'eula=true\n' }, restart: 'always' }, resources: { memoryMb: 1536, cpus: 2 }, ...extra });

  it('accepts units rendered by the agent (with and without seed files)', () => {
    const r1 = check('mc', renderUnit(m('mc'), { dataDir: '/var/lib/pipilot' }).replaceAll('/var/lib/pipilot/native', toBash(path.join(dir, 'native'))));
    assert.equal(r1.status, 0, r1.stderr);
    assert.equal(r1.stdout.trim(), 'valid');
    const r2 = check('gitea', renderUnit({ ...m('gitea'), native: { ...m('gitea').native, files: {} } }, { dataDir: '/var/lib/pipilot' }).replaceAll('/var/lib/pipilot/native', toBash(path.join(dir, 'native'))));
    assert.equal(r2.status, 0, r2.stderr);
  });

  it('rejects privilege escalation and foreign units', () => {
    const good = () => renderUnit(m('svc'), { dataDir: '/var/lib/pipilot' }).replaceAll('/var/lib/pipilot/native', toBash(path.join(dir, 'native')));
    const cases = {
      user: good().replace('DynamicUser=yes', 'DynamicUser=yes\nUser=root'),
      noDynamic: good().replace('DynamicUser=yes\n', ''),
      plusExec: good().replace('ExecStart=/usr/bin/java', 'ExecStart=+/usr/bin/java'),
      caps: good().replace('NoNewPrivileges=yes', 'AmbientCapabilities=CAP_SYS_ADMIN'),
      rwPaths: good().replace('PrivateTmp=yes', 'ReadWritePaths=/etc'),
      unknownDirective: good().replace('PrivateTmp=yes', 'ExecStopPost=/bin/rm -rf /'),
      noMarker: good().replace('# managed-by: pipilot\n', ''),
      otherBind: good().replace(/BindReadOnlyPaths=.*$/m, 'BindReadOnlyPaths=/etc:/opt/app'),
      otherState: good().replace('StateDirectory=pipilot-svc', 'StateDirectory=unistick'),
    };
    for (const [label, text] of Object.entries(cases)) {
      const r = check('svc', text);
      assert.equal(r.status, 2, `${label} should be rejected: ${r.stdout}`);
    }
  });

  it('rejects bad unit names and the agent unit before reading anything', () => {
    for (const unit of ['nginx.service', 'pipilot-agent.service', 'pipilot-../x.service', 'pipilot-A.service']) {
      const r = spawnSync('bash', [toBash(script), 'install', unit], { encoding: 'utf8' });
      assert.equal(r.status, 2, unit);
    }
  });
});
