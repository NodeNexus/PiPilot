import { ok } from '../plugins.js';
import { listeningPorts, parsePasswd } from '../../collectors/network.js';
import { readText } from '../../collectors/procfs.js';

/** Network overview: interfaces and rates, Tailscale state, listening sockets (read-only). */
export default async function networkRoutes(app, { sampler, config, exec, lan }) {
  async function tailscale() {
    try {
      const r = await exec('tailscale', ['status', '--json'], { timeoutMs: 5000 });
      if (r.code !== 0) return { available: true, error: r.stderr.trim().slice(0, 200) || `exit ${r.code}` };
      const j = JSON.parse(r.stdout);
      const peers = Object.values(j.Peer ?? {});
      return {
        available: true, backendState: j.BackendState, version: j.Version ?? null,
        self: j.Self ? { hostName: j.Self.HostName, dnsName: j.Self.DNSName, ips: j.Self.TailscaleIPs ?? [], online: j.Self.Online ?? null } : null,
        tailnet: j.CurrentTailnet?.Name ?? null, magicDnsSuffix: j.MagicDNSSuffix ?? null,
        peers: { total: peers.length, online: peers.filter((p) => p.Online).length },
      };
    } catch (err) {
      return { available: false, error: err.message };
    }
  }

  /** How to reach this agent directly over the local network. The app stores this and pins the certificate. */
  app.get('/network/lan', { config: { cap: 'system:read' }, schema: { tags: ['network'] } }, async () => ok(lan.info()));

  app.get('/network/overview', { config: { cap: 'system:read' }, schema: { tags: ['network'] } }, async () => {
    const n = (sampler.latest ?? sampler.tick()).network;
    const users = parsePasswd(readText(config.etcRoot, 'passwd'));
    const ports = listeningPorts(config.procRoot).map((p) => ({ ...p, user: users.get(p.uid) ?? String(p.uid) }));
    return ok({ ...n, tailscale: await tailscale(), listening: ports });
  });
}
