import { AppError } from '../utils/errors.js';

/**
 * Provider adapter interface:
 *   chat({ messages, tools, signal, onDelta }) → { content, toolCalls: [{id, name, arguments}], finishReason, usage }
 * Implemented for OpenAI-compatible Chat Completions (OpenAI, Azure-compatible gateways,
 * OpenRouter, vLLM, llama.cpp server, Ollama's /v1 endpoint, …). Other providers plug in
 * by implementing the same function.
 */
/** "1m30.5s" / "250ms" / "12" (seconds) → seconds, or null. */
export function parseDurationSec(v) {
  if (v == null || v === '') return null;
  if (/^\d+(\.\d+)?$/.test(String(v).trim())) return Number(v);
  let total = 0; let any = false;
  for (const [, n, u] of String(v).matchAll(/(\d+(?:\.\d+)?)(ms|s|m|h|d)/g)) {
    any = true; total += Number(n) * { ms: 0.001, s: 1, m: 60, h: 3600, d: 86400 }[u];
  }
  return any ? total : null;
}

/** Rate-limit headers (OpenAI-style, also sent by Groq and OpenRouter). Missing headers → nulls. */
export function parseRateLimit(headers) {
  const num = (k) => { const v = headers.get(k); return v != null && v !== '' && Number.isFinite(Number(v)) ? Number(v) : null; };
  return {
    remainingTokens: num('x-ratelimit-remaining-tokens'),
    remainingRequests: num('x-ratelimit-remaining-requests'),
    resetTokensSec: parseDurationSec(headers.get('x-ratelimit-reset-tokens')),
    retryAfterSec: parseDurationSec(headers.get('retry-after')),
  };
}

export function createOpenAICompatibleProvider({ getConfig, getApiKey, fetchImpl = globalThis.fetch, timeoutMs = 120_000 }) {
  return {
    name: 'openai-compatible',
    isConfigured() {
      const cfg = getConfig();
      const local = /^http:\/\/(127\.0\.0\.1|localhost)/.test(cfg.baseUrl);
      return Boolean(cfg.baseUrl && cfg.model && (getApiKey() || local));
    },
    /** `target` ({baseUrl, model, key, temperature}) overrides the single configured provider (model router). */
    async chat({ messages, tools, signal, onDelta, target = null, onRateLimit = null }) {
      const cfg = target ?? getConfig();
      const key = target ? target.key : getApiKey();
      const body = {
        model: cfg.model,
        messages,
        temperature: cfg.temperature ?? 0.2,
        stream: true,
        ...(tools?.length ? { tools, tool_choice: 'auto', parallel_tool_calls: false } : {}),
      };
      const res = await fetchImpl(`${cfg.baseUrl.replace(/\/$/, '')}/chat/completions`, {
        method: 'POST',
        headers: { 'content-type': 'application/json', accept: 'text/event-stream', ...(key ? { authorization: `Bearer ${key}` } : {}) },
        body: JSON.stringify(body),
        signal: signal ? AbortSignal.any([signal, AbortSignal.timeout(timeoutMs)]) : AbortSignal.timeout(timeoutMs),
      }).catch((err) => {
        if (signal?.aborted) throw err;
        throw Object.assign(new AppError(503, 'AI_UNAVAILABLE', `AI provider unreachable: ${err.cause?.code ?? err.message}`), { providerStatus: 0 });
      });
      onRateLimit?.(parseRateLimit(res.headers));
      if (!res.ok) {
        const text = await res.text().catch(() => '');
        let msg = text.slice(0, 300);
        try { msg = JSON.parse(text).error?.message ?? msg; } catch { /* plain text */ }
        throw Object.assign(new AppError(res.status === 401 || res.status === 403 ? 502 : 503, 'AI_PROVIDER_ERROR', `AI provider error ${res.status}: ${msg}`), { providerStatus: res.status });
      }
      const ctype = res.headers.get('content-type') ?? '';
      if (!ctype.includes('text/event-stream')) {
        // Non-streaming fallback.
        const j = await res.json();
        const msg = j.choices?.[0]?.message ?? {};
        if (msg.content) onDelta?.(msg.content);
        return {
          content: msg.content ?? '',
          toolCalls: (msg.tool_calls ?? []).map((t) => ({ id: t.id, name: t.function.name, arguments: t.function.arguments ?? '{}' })),
          finishReason: j.choices?.[0]?.finish_reason ?? null, usage: j.usage ?? null,
        };
      }
      let content = '';
      let finishReason = null;
      let usage = null;
      const calls = new Map();
      const decoder = new TextDecoder();
      let buf = '';
      for await (const chunk of res.body) {
        buf += decoder.decode(chunk, { stream: true });
        let nl;
        while ((nl = buf.indexOf('\n')) >= 0) {
          const line = buf.slice(0, nl).trim();
          buf = buf.slice(nl + 1);
          if (!line.startsWith('data:')) continue;
          const data = line.slice(5).trim();
          if (data === '[DONE]') continue;
          let j;
          try { j = JSON.parse(data); } catch { continue; }
          if (j.usage) usage = j.usage;
          const choice = j.choices?.[0];
          if (!choice) continue;
          if (choice.finish_reason) finishReason = choice.finish_reason;
          const d = choice.delta ?? {};
          if (d.content) { content += d.content; onDelta?.(d.content); }
          for (const tc of d.tool_calls ?? []) {
            const cur = calls.get(tc.index ?? 0) ?? { id: null, name: '', arguments: '' };
            if (tc.id) cur.id = tc.id;
            if (tc.function?.name) cur.name += tc.function.name;
            if (tc.function?.arguments) cur.arguments += tc.function.arguments;
            calls.set(tc.index ?? 0, cur);
          }
        }
      }
      return { content, toolCalls: [...calls.values()].map((c, i) => ({ ...c, id: c.id ?? `call_${i}` })), finishReason, usage };
    },
  };
}
