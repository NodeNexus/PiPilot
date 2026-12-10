/**
 * Deployment admission control for a Pi shared with production services.
 * Pure function: every input is passed in, so the decision is testable and auditable.
 *
 * Rules:
 *  - memory: requested limit ≤ MemAvailable − reserve, and the sum of all PiPilot
 *    deployment limits ≤ maxDeploymentMemoryPct of total RAM (never the full 8 GB);
 *  - disk: estimate ≤ free − reserve on the data filesystem;
 *  - ports: not listening on the host, not published by any container, not reserved
 *    by another PiPilot deployment, not a protected management port;
 *  - CPU load / temperature: warnings, not blockers;
 *  - Docker must be reachable for Docker deployments.
 */
export const PROTECTED_PORTS = new Set([22, 53, 80, 443, 7310, 7443, 41641]);

export function checkAdmission(manifest, ctx) {
  const { snapshot, settings, listening = [], dockerPorts = [], reservations = [], dockerAvailable, dataDirFree } = ctx;
  const checks = [];
  const push = (name, status, detail) => checks.push({ name, status, detail });
  const mb = (b) => Math.round(b / 1048576);

  // Memory
  const mem = snapshot?.memory;
  const want = manifest.resources.memoryMb;
  if (!mem?.available) push('memory', 'fail', 'Available memory could not be measured; refusing to deploy blind');
  else {
    const reserve = settings.get('resources.reserveMemoryMb');
    const headroom = mb(mem.available) - reserve;
    if (want > headroom) push('memory', 'fail', `Needs ${want} MiB but only ${Math.max(0, headroom)} MiB is available after keeping ${reserve} MiB reserved for the OS and existing services`);
    else push('memory', 'pass', `${want} MiB limit; ${mb(mem.available)} MiB available, ${reserve} MiB reserved`);
    const cap = Math.floor(mb(mem.total) * settings.get('resources.maxDeploymentMemoryPct') / 100);
    const reserved = reservations.reduce((a, r) => a + (r.memoryMb ?? 0), 0);
    if (reserved + want > cap) push('memory-budget', 'fail', `PiPilot deployments would total ${reserved + want} MiB; budget is ${cap} MiB (${settings.get('resources.maxDeploymentMemoryPct')}% of RAM)`);
    else push('memory-budget', 'pass', `${reserved + want}/${cap} MiB of the PiPilot deployment budget`);
  }

  // Disk
  const reserveDisk = settings.get('resources.reserveDiskMb');
  if (dataDirFree == null) push('disk', 'fail', 'Free disk space could not be measured');
  else {
    const free = mb(dataDirFree) - reserveDisk;
    if (manifest.resources.diskMb > free) push('disk', 'fail', `Needs ~${manifest.resources.diskMb} MiB; ${Math.max(0, free)} MiB free after ${reserveDisk} MiB reserve`);
    else push('disk', 'pass', `~${manifest.resources.diskMb} MiB needed; ${mb(dataDirFree)} MiB free`);
  }

  // Ports
  const ports = manifest.docker?.ports?.map((p) => ({ port: p.host, protocol: p.protocol }))
    ?? (manifest.health?.port ? [{ port: manifest.health.port, protocol: 'tcp' }] : []);
  for (const { port, protocol } of ports) {
    const busy = listening.find((s) => s.port === port && s.proto.startsWith(protocol));
    const pub = dockerPorts.find((p) => p.port === port);
    const res = reservations.find((r) => r.ports?.includes(port) && r.name !== manifest.name);
    if (PROTECTED_PORTS.has(port)) push(`port ${port}`, 'fail', `Port ${port} is reserved for system/management use`);
    else if (busy) push(`port ${port}`, 'fail', `Port ${port}/${protocol} is already listening on ${busy.address}`);
    else if (pub) push(`port ${port}`, 'fail', `Port ${port} is published by container ${pub.container}`);
    else if (res) push(`port ${port}`, 'fail', `Port ${port} is reserved by PiPilot deployment ${res.name}`);
    else push(`port ${port}`, 'pass', `Port ${port}/${protocol} is free`);
  }

  // Engine availability
  if (manifest.engine === 'docker') push('docker', dockerAvailable ? 'pass' : 'fail', dockerAvailable ? 'Docker Engine reachable' : 'Docker is not available (install with --with-docker)');

  // Load and temperature: warnings only
  const cores = snapshot?.cpu?.cores || 1;
  const load1 = snapshot?.cpu?.load?.load1;
  if (load1 != null) push('cpu-load', load1 / cores > 0.8 ? 'warn' : 'pass', `load ${load1.toFixed(2)} on ${cores} cores`);
  const temp = snapshot?.thermal?.cpuCelsius;
  if (temp != null) push('temperature', temp >= 75 ? 'warn' : 'pass', `${temp.toFixed(1)} °C`);
  if (snapshot?.thermal?.throttling?.underVoltageNow) push('power', 'warn', 'Under-voltage detected now; deployments may be unstable');

  return {
    ok: !checks.some((c) => c.status === 'fail'),
    checks,
    estimate: { memoryMb: want, cpus: manifest.resources.cpus, diskMb: manifest.resources.diskMb },
  };
}
