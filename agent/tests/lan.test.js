import { describe, it, before, after } from 'node:test';
import assert from 'node:assert/strict';
import https from 'node:https';
import crypto from 'node:crypto';
import path from 'node:path';
import { execFileSync } from 'node:child_process';
import { buildTestApp, tmpDir } from './helpers.js';
import { isLocalAddress, lanAddresses } from '../src/lan/lanListener.js';
import { loadConfig } from '../src/config.js';

let haveOpenssl = true;
try { execFileSync('openssl', ['version'], { stdio: 'ignore' }); } catch { haveOpenssl = false; }

describe('LAN address filtering', () => {
  it('accepts only private, link-local and loopback peers', () => {
    for (const a of ['192.168.1.20', '10.0.0.5', '172.16.4.1', '172.31.255.1', '127.0.0.1', '::1', 'fe80::1', 'fd12::5', '::ffff:192.168.0.2']) assert.ok(isLocalAddress(a), a);
    for (const a of ['8.8.8.8', '172.32.0.1', '172.15.0.1', '100.64.1.2', '192.169.0.1', '2001:db8::1', '', undefined]) assert.ok(!isLocalAddress(a), String(a));
  });

  it('advertises Wi-Fi/Ethernet addresses only', () => {
    const v4 = (address) => [{ address, family: 'IPv4', internal: false }];
    assert.deepEqual(lanAddresses({ lo: [{ address: '127.0.0.1', family: 'IPv4', internal: true }], wlan0: v4('192.168.1.50'), docker0: v4('172.17.0.1'), tailscale0: v4('100.101.1.1'), eth0: v4('10.1.1.9') }), ['192.168.1.50', '10.1.1.9']);
  });

  it('is off by default and the main listener still refuses a non-loopback address', () => {
    assert.equal(loadConfig({ file: null, env: {} }).lan.enabled, false);
    assert.equal(loadConfig({ file: null, env: { PIPILOT_LAN: '1' } }).lan.enabled, true);
    assert.throws(() => loadConfig({ file: null, env: { PIPILOT_HOST: '0.0.0.0', PIPILOT_LAN: '1' } }), /non-loopback/);
  });
});

describe('LAN listener', { skip: haveOpenssl ? false : 'openssl not available' }, () => {
  let t; let owner; let port; let fingerprint; let dir;
  before(async () => {
    dir = tmpDir();
    const certFile = path.join(dir, 'cert.pem'); const keyFile = path.join(dir, 'key.pem');
    execFileSync('openssl', ['req', '-x509', '-newkey', 'ec', '-pkeyopt', 'ec_paramgen_curve:prime256v1', '-nodes', '-days', '2', '-subj', '//CN=pipilot', '-keyout', keyFile, '-out', certFile], { stdio: 'ignore' });
    t = await buildTestApp({ configExtra: { lan: { enabled: true, host: '127.0.0.1', port: 0, certFile, keyFile } }, overrides: { interfaces: () => ({ wlan0: [{ address: '192.168.1.50', family: 'IPv4', internal: false }] }) } });
    await t.app.listen({ host: '127.0.0.1', port: 0 });
    await t.ctx.lan.start();
    owner = await t.pair('owner');
    port = t.ctx.lan.port();
  });
  after(() => t?.close());

  const call = (url, headers = {}) => new Promise((resolve, reject) => {
    const req = https.get({ host: '127.0.0.1', port, path: url, headers, rejectUnauthorized: false, agent: false }, (res) => {
      const peer = crypto.createHash('sha256').update(res.socket.getPeerCertificate().raw).digest('hex');
      let body = ''; res.on('data', (d) => { body += d; }); res.on('end', () => resolve({ status: res.statusCode, body, peer }));
    });
    req.on('error', reject);
  });

  it('serves the same authenticated API over TLS and reports its fingerprint', async () => {
    assert.equal((await call('/api/v1/system/snapshot')).status, 401, 'no token, no data');
    const info = await call('/api/v1/network/lan', owner.headers);
    assert.equal(info.status, 200, info.body);
    const data = JSON.parse(info.body).data;
    fingerprint = data.fingerprint;
    assert.equal(fingerprint, info.peer, 'the advertised fingerprint is the certificate actually served');
    assert.deepEqual(data.urls, [`https://192.168.1.50:${port}`]);
  });

  it('upgrades the WebSocket over the LAN listener', async () => {
    const status = await new Promise((resolve, reject) => {
      const req = https.request({ host: '127.0.0.1', port, path: '/api/v1/ws', rejectUnauthorized: false, agent: false, headers: { ...owner.headers, connection: 'Upgrade', upgrade: 'websocket', 'sec-websocket-version': '13', 'sec-websocket-key': crypto.randomBytes(16).toString('base64') } });
      req.on('upgrade', (res, socket) => { socket.destroy(); resolve(res.statusCode); });
      req.on('response', (res) => resolve(res.statusCode));
      req.on('error', reject);
      req.end();
    });
    assert.equal(status, 101);
  });

  it('ignores forged forwarding headers, so pairing rate limits cannot be dodged', async () => {
    const seen = [];
    t.app.server.prependListener('request', (req) => seen.push(Object.keys(req.headers)));
    await call('/api/v1/health', { 'x-forwarded-for': '1.2.3.4', 'x-real-ip': '1.2.3.4', forwarded: 'for=1.2.3.4' });
    assert.ok(!seen.at(-1).some((h) => h.startsWith('x-forwarded') || h === 'x-real-ip' || h === 'forwarded'), seen.at(-1).join());
  });
});
