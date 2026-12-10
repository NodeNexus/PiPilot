import { AppError, badRequest } from '../utils/errors.js';

const dayKey = (t) => new Date(t).toISOString().slice(0, 10);
const isLocal = (url) => /^http:\/\/(127\.0\.0\.1|localhost)/.test(url);
export const secretName = (id) => `llm-key-${id}`;

/**
 * Chooses which configured model answers. "auto" = the usable model with the most tokens still available,
 * with failover to the next one on rate limits / outages. Availability comes from the provider's own
 * rate-limit headers, minus an optional per-model daily budget that PiPilot tracks itself.
 * Keys are read from the secret store per call and never leave this module.
 */
export function createModelRouter({ settings, secrets, provider, db, clock = () => Date.now() }) {
  const STATE_KEY = 'ai.modelState';
  let state = { day: dayKey(clock()), models: {} };
  try {
    const row = db.prepare('SELECT value FROM app_settings WHERE key = ?').get(STATE_KEY);
    if (row) state = JSON.parse(row.value);
  } catch { /* fresh */ }
  const persist = () => {
    try {
      db.prepare('INSERT INTO app_settings (key, value, updated_at) VALUES (?, ?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value, updated_at = excluded.updated_at')
        .run(STATE_KEY, JSON.stringify(state), clock());
    } catch { /* state is advisory */ }
  };
  const st = (id) => {
    if (state.day !== dayKey(clock())) { state = { day: dayKey(clock()), models: Object.fromEntries(Object.entries(state.models).map(([k, v]) => [k, { ...v, usedToday: 0 }])) }; }
    return (state.models[id] ??= { usedToday: 0, remainingTokens: null, remainingRequests: null, tokensResetAt: null, cooldownUntil: 0, lastError: null });
  };

  /** Configured models, including the legacy single provider when no list exists. */
  function entries() {
    const list = settings.get('ai.models');
    if (list.length) {
      return list.map((m) => {
        const key = secrets.get(secretName(m.id));
        return { ...m, local: isLocal(m.baseUrl), keyConfigured: Boolean(key), usable: m.enabled && Boolean(key || isLocal(m.baseUrl)), legacy: false };
      });
    }
    if (!provider.isConfigured()) return [];
    const cfg = settings.get('ai.provider');
    return [{ id: 'default', label: cfg.model, baseUrl: cfg.baseUrl, model: cfg.model, dailyTokens: null, enabled: true, local: isLocal(cfg.baseUrl), keyConfigured: true, usable: true, legacy: true }];
  }

  /** Tokens still available to this model: the tighter of provider-reported and budget-based figures; null if unknown. */
  function available(e) {
    if (e.local) return Infinity;
    const s = st(e.id);
    const known = [];
    if (s.remainingTokens != null && !(s.tokensResetAt && s.tokensResetAt <= clock())) known.push(s.remainingTokens);
    if (e.dailyTokens) known.push(Math.max(0, e.dailyTokens - s.usedToday));
    return known.length ? Math.min(...known) : null;
  }

  function view() {
    return entries().map((e) => {
      const s = st(e.id);
      return {
        id: e.id, label: e.label, model: e.model, host: new URL(e.baseUrl).host, enabled: e.enabled, usable: e.usable, keyConfigured: e.keyConfigured,
        availableTokens: (() => { const a = available(e); return a === Infinity ? null : a; })(), unlimited: e.local,
        remainingRequests: s.remainingRequests, usedToday: s.usedToday, dailyTokens: e.dailyTokens,
        cooldownUntil: s.cooldownUntil > clock() ? s.cooldownUntil : null, lastError: s.lastError,
      };
    });
  }

  /** Models to try, best first. 'auto' sorts by available tokens; a named model is tried alone. */
  function candidates(requested) {
    const all = entries();
    const want = requested || settings.get('ai.defaultModel') || 'auto';
    if (want !== 'auto') {
      const e = all.find((m) => m.id === want);
      if (!e) throw badRequest(`Unknown model "${want}"`);
      if (!e.usable) throw new AppError(409, 'AI_MODEL_UNAVAILABLE', `Model "${e.label}" is disabled or has no API key`);
      return [e];
    }
    const usable = all.filter((e) => e.usable);
    const ready = usable.filter((e) => st(e.id).cooldownUntil <= clock());
    const cooling = usable.filter((e) => st(e.id).cooldownUntil > clock()).sort((a, b) => st(a.id).cooldownUntil - st(b.id).cooldownUntil);
    const score = (e) => { const a = available(e); return a == null ? -1 : a; };
    const ranked = ready.map((e, i) => ({ e, i })).sort((x, y) => (score(y.e) - score(x.e)) || x.i - y.i).map((x) => x.e);
    return [...ranked, ...cooling];
  }

  function noteRateLimit(e, rl) {
    const s = st(e.id);
    if (rl.remainingTokens != null) { s.remainingTokens = rl.remainingTokens; s.tokensResetAt = rl.resetTokensSec != null ? clock() + rl.resetTokensSec * 1000 : null; }
    if (rl.remainingRequests != null) s.remainingRequests = rl.remainingRequests;
  }

  function noteSuccess(e, res, messages) {
    const s = st(e.id);
    const total = res.usage?.total_tokens ?? Math.ceil((JSON.stringify(messages).length + (res.content?.length ?? 0)) / 4);
    s.usedToday += total;
    if (s.remainingTokens != null) s.remainingTokens = Math.max(0, s.remainingTokens - total);
    s.lastError = null; s.cooldownUntil = 0;
    persist();
  }

  function noteFailure(e, err, retryAfterSec) {
    const s = st(e.id);
    const status = err.providerStatus ?? 0;
    // Rate limited: wait what the provider says (or a minute). Bad key/model: sit out longer. Outage: short pause.
    const wait = status === 429 ? (retryAfterSec ?? 60) : (status === 401 || status === 403 || status === 404) ? 300 : 30;
    s.cooldownUntil = clock() + wait * 1000;
    if (status === 429) s.remainingTokens = 0;
    s.lastError = `${status || 'network'}: ${String(err.message).slice(0, 120)}`;
    persist();
  }

  async function chat({ messages, tools, signal, onDelta }, { requested = null, onModel = null } = {}) {
    const order = candidates(requested);
    if (!order.length) throw new AppError(503, 'AI_UNAVAILABLE', 'No AI model is configured and usable');
    let lastErr;
    for (const e of order) {
      let delivered = false;
      let retryAfter = null;
      const target = e.legacy ? null : { baseUrl: e.baseUrl, model: e.model, key: secrets.get(secretName(e.id)), temperature: settings.get('ai.provider').temperature };
      try {
        onModel?.({ id: e.id, label: e.label });
        const res = await provider.chat({
          messages, tools, signal, target,
          onDelta: (t) => { delivered = true; onDelta?.(t); },
          onRateLimit: (rl) => { retryAfter = rl.retryAfterSec; noteRateLimit(e, rl); },
        });
        noteSuccess(e, res, messages);
        return { ...res, modelId: e.id, modelLabel: e.label };
      } catch (err) {
        if (signal?.aborted) throw err;
        lastErr = err;
        // Only AI-provider failures trigger failover, and never after text already streamed to the user.
        if (err.providerStatus === undefined || delivered || order.length === 1) { if (err.providerStatus !== undefined) noteFailure(e, err, retryAfter); throw err; }
        noteFailure(e, err, retryAfter);
      }
    }
    throw lastErr;
  }

  return { entries, view, candidates, chat, isConfigured: () => entries().some((e) => e.usable) };
}
