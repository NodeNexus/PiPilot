import { redactText } from '../security/redact.js';
import { TEMPLATES } from '../deployment/templates.js';

const MB = 1048576;

/**
 * Builds the minimal, redacted context sent to the cloud model.
 * Only aggregate host facts go in the system prompt; details are fetched on demand
 * through tools. Never includes tokens, keys, env vars, file contents or full logs.
 */
export function createContextManager({ sampler, registry, db, maxHistory = 30, maxChars = 60_000 }) {
  function hostSummary() {
    const s = sampler.latest;
    if (!s) return 'Host telemetry not yet available.';
    const root = s.storage?.filesystems?.find((f) => f.mountpoint === '/');
    const parts = [
      `board: ${s.system?.board ?? 'unknown'}; arch: ${s.system?.arch}; os: ${s.system?.os?.prettyName ?? 'unknown'}`,
      s.memory ? `memory: ${Math.round(s.memory.total / MB)} MiB total, ${Math.round(s.memory.available / MB)} MiB available` : 'memory: unknown',
      root ? `root disk: ${Math.round(root.available / MB)} MiB free of ${Math.round(root.total / MB)} MiB` : 'disk: unknown',
      `cpu: ${s.cpu?.cores ?? '?'} cores, load ${s.cpu?.load?.load1 ?? '?'}; temp ${s.thermal?.cpuCelsius ?? '?'} °C`,
    ];
    const active = db.prepare("SELECT name, app_key, engine, state FROM deployments WHERE state IN ('COMPLETED','EXECUTING','VERIFYING','AWAITING_APPROVAL') ORDER BY created_at DESC LIMIT 10").all();
    parts.push(`registered services: ${registry.list().length}; PiPilot deployments: ${active.map((d) => `${d.name}(${d.app_key},${d.engine},${d.state})`).join(', ') || 'none'}`);
    return parts.join('\n');
  }

  function systemPrompt() {
    return [
      'You are PiPilot, an infrastructure assistant for a Raspberry Pi that also runs a production web shop (UniStick.Co).',
      'Rules you must follow:',
      '- Inspect real state with tools before answering questions about the server or proposing changes. Never invent numbers.',
      '- You cannot run shell commands. You can only use the provided tools.',
      '- Changes (deployments, rollbacks, restores, service restarts) are only ever PROPOSED by you via request_* tools; a human approves them on their phone. Never claim a change happened unless a tool result says it completed.',
      '- Never restart, stop or modify services you did not deploy unless the user explicitly asks; existing production services are protected.',
      '- If a requested software version does not exist, say so and list available versions. Never substitute a different version without asking.',
      '- Keep resource use conservative: the Pi is shared with production services.',
      '- Structure answers with short sections: "Observed" (facts from tools), "Proposed" (actions awaiting approval), "Done" (completed actions). Use Markdown.',
      `Deployment templates available: ${TEMPLATES.map((t) => `${t.key} (${t.engines.join('/')})`).join(', ')}.`,
      '',
      'Current host summary:',
      hostSummary(),
    ].join('\n');
  }

  /** Convert stored messages to provider format, newest last, within budget. */
  function history(conversationId) {
    const rows = db.prepare('SELECT * FROM messages WHERE conversation_id = ? ORDER BY created_at DESC, rowid DESC LIMIT ?').all(conversationId, maxHistory * 3).reverse();
    const out = [];
    for (const r of rows) {
      const meta = r.metadata ? JSON.parse(r.metadata) : {};
      if (r.role === 'user') out.push({ role: 'user', content: r.content });
      else if (r.role === 'assistant' && r.kind !== 'approval' && r.kind !== 'error') {
        const m = { role: 'assistant', content: r.content || null };
        if (meta.toolCalls?.length) m.tool_calls = meta.toolCalls.map((t) => ({ id: t.id, type: 'function', function: { name: t.name, arguments: t.arguments } }));
        out.push(m);
      } else if (r.role === 'tool') out.push({ role: 'tool', tool_call_id: r.tool_call_id, content: r.content });
    }
    // Trim from the front by size, never starting with an orphan tool message.
    let size = out.reduce((a, m) => a + (m.content?.length ?? 0) + JSON.stringify(m.tool_calls ?? '').length, 0);
    while ((size > maxChars || out.length > maxHistory * 2) && out.length > 1) {
      const m = out.shift();
      size -= (m.content?.length ?? 0) + JSON.stringify(m.tool_calls ?? '').length;
    }
    while (out.length && (out[0].role === 'tool' || (out[0].role === 'assistant' && out[0].tool_calls))) out.shift();
    return out.map((m) => ({ ...m, content: m.content == null ? m.content : redactText(m.content) }));
  }

  return { systemPrompt, history, hostSummary };
}
