/**
 * Capability model. Roles map to capability sets; a device may be further
 * restricted (never expanded) by an explicit capability list.
 * The AI actor's capabilities are fixed here in code and cannot be changed via API.
 */
export const CAPABILITIES = Object.freeze([
  'system:read', 'services:read', 'services:control', 'services:register',
  'docker:read', 'docker:control', 'files:read', 'files:write', 'logs:read',
  'terminal:use', 'ai:use', 'deployments:read', 'deployments:approve',
  'backups:read', 'backups:create', 'backups:restore',
  'devices:manage', 'settings:write', 'audit:read', 'notifications:read',
]);

const READ = ['system:read', 'services:read', 'docker:read', 'logs:read', 'deployments:read', 'backups:read', 'notifications:read'];

export const ROLE_CAPABILITIES = Object.freeze({
  owner: Object.freeze([...CAPABILITIES]),
  operator: Object.freeze([...READ, 'services:control', 'docker:control', 'files:read', 'ai:use', 'deployments:approve', 'backups:create']),
  viewer: Object.freeze([...READ]),
});

/** The AI may read and create (non-destructive) backups; every change runs through human-approved requests. */
export const AI_CAPABILITIES = Object.freeze([...READ, 'backups:create']);

export function effectiveCapabilities(role, restriction) {
  const base = ROLE_CAPABILITIES[role] ?? [];
  if (!Array.isArray(restriction)) return [...base];
  return base.filter((c) => restriction.includes(c));
}

export function hasCapability(caps, cap) {
  return Array.isArray(caps) && caps.includes(cap);
}
