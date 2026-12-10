/**
 * Secret redaction for free text (log lines, command output, AI context).
 * Conservative: prefers false positives over leaking credentials.
 */
const RULES = [
  // PEM private keys (multi-line)
  [/-----BEGIN [A-Z ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z ]*PRIVATE KEY-----/g, '[REDACTED PRIVATE KEY]'],
  // Authorization headers / bearer tokens
  [/\b(Bearer|Basic)\s+[A-Za-z0-9._~+/=-]{8,}/gi, '$1 [REDACTED]'],
  // JWTs
  [/\beyJ[A-Za-z0-9_-]{5,}\.[A-Za-z0-9_-]{5,}\.[A-Za-z0-9_-]{5,}\b/g, '[REDACTED JWT]'],
  // Provider keys
  [/\bsk-[A-Za-z0-9_-]{16,}\b/g, '[REDACTED KEY]'],
  [/\b(AKIA|ASIA)[A-Z0-9]{16}\b/g, '[REDACTED AWS KEY]'],
  [/\bgh[pousr]_[A-Za-z0-9]{30,}\b/g, '[REDACTED GITHUB TOKEN]'],
  [/\bxox[abposr]-[A-Za-z0-9-]{10,}\b/g, '[REDACTED SLACK TOKEN]'],
  [/\btskey-[A-Za-z0-9-]{10,}\b/g, '[REDACTED TAILSCALE KEY]'],
  // URLs with embedded credentials
  [/(\b[a-z][a-z0-9+.-]*:\/\/)[^\s:/@]+:[^\s@/]+@/gi, '$1[REDACTED]@'],
  // key=value / key: value / "key":"value" for sensitive key names
  [/((?:["']?)(?:[A-Za-z0-9_.-]*?)(?:password|passwd|pwd|secret|token|api[_-]?key|apikey|access[_-]?key|private[_-]?key|client[_-]?secret|auth|credential|cookie|session[_-]?id)(?:["']?)\s*[:=]\s*)(["']?)([^\s"',;&]{3,})\2/gi, '$1$2[REDACTED]$2'],
];

export function redactText(input) {
  if (input == null) return input;
  let s = String(input);
  for (const [re, rep] of RULES) s = s.replace(re, rep);
  return s;
}

/** Field names that pino must always censor in structured logs. */
export const PINO_REDACT_PATHS = [
  'req.headers.authorization',
  'req.headers.cookie',
  'req.headers["idempotency-key"]',
  'headers.authorization',
  '*.password', '*.token', '*.accessToken', '*.refreshToken', '*.apiKey', '*.secret', '*.code',
  'body.refreshToken', 'body.code', 'body.password',
];
