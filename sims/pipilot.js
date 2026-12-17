// PiPilot: how a change gets its approval. The checks, their order and their answers are those of agent/src/security/approvals.js.
const LIFE_S = 30 * 60; // approvals.ttlSec
const STEP_S = 75;

const WISHES = {
  gitea: { subject: 'deployment.execute', title: 'Install Gitea', plan: { name: 'gitea', version: '1.22.6', port: 3000, memoryMb: 512, exposure: 'lan', backup: 'daily' },
    steps: ['Download Gitea 1.22.6 and compare its checksum', 'Run it as a service of its own, with at most 512 MB of memory', 'Open port 3000 inside your own network', 'Ask it whether it is well, and go back if it is not'] },
  restart: { subject: 'service.action', title: 'Restart the web page', plan: { serviceId: 'homepage', action: 'restart' }, steps: ['Restart the service homepage'] },
  restore: { subject: 'backup.restore', title: 'Restore the Minecraft world', plan: { backup: 'last night', target: 'minecraft' },
    steps: ['Copy the backup to a separate place and check it', 'Stop Minecraft', 'Move the present world aside, without deleting it', 'Put the checked world in its place', 'Start Minecraft again'] },
};

/** SHA-256 of a text, as hexadecimal digits. */
export function sha256(text) {
  const bytes = new TextEncoder().encode(text), size = (bytes.length + 9 + 63) & ~63, data = new DataView(new ArrayBuffer(size));
  bytes.forEach((byte, i) => data.setUint8(i, byte));
  data.setUint8(bytes.length, 0x80);
  data.setUint32(size - 4, bytes.length * 8);
  const turn = (x, n) => (x >>> n) | (x << (32 - n)), root = (x) => Math.floor((x % 1) * 2 ** 32) | 0, primes = [];
  for (let n = 2; primes.length < 64; n += 1) if (primes.every((p) => n % p)) primes.push(n);
  const K = primes.map((p) => root(Math.cbrt(p))), h = primes.slice(0, 8).map((p) => root(Math.sqrt(p))), w = new Int32Array(64);
  for (let block = 0; block < size; block += 64) {
    for (let i = 0; i < 64; i += 1) {
      if (i < 16) { w[i] = data.getInt32(block + i * 4); continue; }
      const a = w[i - 15], b = w[i - 2];
      w[i] = w[i - 16] + (turn(a, 7) ^ turn(a, 18) ^ (a >>> 3)) + w[i - 7] + (turn(b, 17) ^ turn(b, 19) ^ (b >>> 10));
    }
    let [a, b, c, d, e, f, g, k] = h;
    for (let i = 0; i < 64; i += 1) {
      const one = (k + (turn(e, 6) ^ turn(e, 11) ^ turn(e, 25)) + ((e & f) ^ (~e & g)) + K[i] + w[i]) | 0;
      const two = ((turn(a, 2) ^ turn(a, 13) ^ turn(a, 22)) + ((a & b) ^ (a & c) ^ (b & c))) | 0;
      [k, g, f, e, d, c, b, a] = [g, f, e, (d + one) | 0, c, b, a, (one + two) | 0];
    }
    [a, b, c, d, e, f, g, k].forEach((value, i) => { h[i] = (h[i] + value) | 0; });
  }
  return h.map((value) => (value >>> 0).toString(16).padStart(8, '0')).join('');
}
const planHash = (plan) => sha256(JSON.stringify(Object.fromEntries(Object.entries(plan).sort(([a], [b]) => (a < b ? -1 : 1)))));

// Stands for the key in the phone's secure chip, which only a fingerprint unlocks. The real one signs with ECDSA P-256.
const sign = (key, approval, hash, decision) => sha256(`${key}|pipilot-approval:v1:${approval.id}:${hash}:${decision}`);

/** The phone shows a copy. What the Pi has may change afterwards. */
const show = (s) => { s.shown = structuredClone({ title: s.approval.title, steps: s.approval.steps, hash: s.approval.hash }); };

function request(s, wish) {
  if (s.approval?.status === 'pending') s.approval.status = 'invalidated'; // a newer request replaces an open one
  s.count += 1;
  s.approval = { id: s.count, ...structuredClone(WISHES[wish]), status: 'pending', expires: s.now + LIFE_S };
  s.approval.hash = planHash(s.approval.plan);
  s.work = null;
  show(s);
  s.log.push(`Request ${s.count}: ${s.approval.title.toLowerCase()}. It waits for an approval.`);
}

function decide(s, { decision, key = 'your phone', type = 'device' }) {
  const a = s.approval;
  if (type !== 'device') throw new Error('Only a human on a paired device can decide approvals');
  if (a.status !== 'pending') throw new Error(`Approval is ${a.status}`);
  if (a.hash !== s.shown.hash) throw new Error('The plan changed since you reviewed it; review the new plan');
  if (sign(key, a, s.shown.hash, decision) !== sign('your phone', a, a.hash, decision)) throw new Error('Approval signature is invalid');
  a.status = decision === 'approve' ? 'approved' : 'rejected';
}

function consume(s, approval) {
  if (approval.status !== 'approved') throw new Error(`Approval is ${approval.status}`);
  if (approval.hash !== planHash(approval.plan)) throw new Error('Approval does not match the current plan');
  approval.status = 'consumed';
  s.used = approval;
}

/** Runs one attempt and writes down what the agent answers. */
function attempt(s, who, what) {
  try { what(); return true; } catch (error) { s.log.push(`${who}: refused. ${error.message}.`); s.refused += 1; return false; }
}

const STATUS = { pending: 'waits for you', approved: 'given', consumed: 'given and used up', rejected: 'rejected', expired: 'too late', invalidated: 'replaced' };
const pending = (s) => s.approval?.status === 'pending';
const clock = (seconds) => `${Math.floor(seconds / 60)}:${String(Math.floor(seconds % 60)).padStart(2, '0')}`;

export default {
  speed: 60,
  note: 'Time runs 60 times faster here, so the 30 minutes of a request pass in 30 seconds.',
  controls: [
    { type: 'choice', id: 'wish', label: 'Ask the assistant to', value: 'gitea', options: [['gitea', 'install Gitea'], ['restart', 'restart the web page'], ['restore', 'restore the Minecraft world']] },
    { type: 'buttons', id: 'ask', label: 'Assistant', items: [['send', 'Send']] },
    { type: 'buttons', id: 'cheat', label: 'Try to cheat', items: [['self', 'Let the assistant approve it'], ['swap', 'Change the plan in secret'], ['fake', 'Sign with another phone'], ['replay', 'Use an old approval again']] },
  ],
  create: () => ({ now: 0, count: 0, refused: 0, approval: null, shown: null, used: null, work: null, log: ['The agent is ready. The assistant may ask, but it may not decide.'] }),
  act: {
    ask: (s, c) => request(s, c.wish),
    decide(s, c, decision) {
      if (!s.approval) return;
      const done = attempt(s, 'Your phone', () => decide(s, { decision }));
      if (!done) { if (pending(s)) show(s); return; }
      if (decision === 'reject') { s.log.push('You rejected it. Nothing was changed.'); return; }
      s.log.push('The signature is yours and fits this plan.');
      if (attempt(s, 'Agent', () => consume(s, s.approval))) s.work = { at: 0, since: 0 };
    },
    cheat(s, c, how) {
      if (how === 'replay') {
        if (!s.used) s.log.push('There is no used approval yet. Approve something first.');
        else attempt(s, 'Old approval', () => consume(s, s.used));
        return;
      }
      if (!pending(s)) { s.log.push('No request is waiting. Send one first.'); return; }
      if (how === 'self') attempt(s, 'Assistant', () => decide(s, { decision: 'approve', type: 'ai' }));
      if (how === 'fake') attempt(s, 'Other phone', () => decide(s, { decision: 'approve', key: 'another phone' }));
      if (how === 'swap') {
        if (s.approval.plan.openPort) { s.log.push('The plan has been changed already. Try to approve it.'); return; }
        s.approval.plan.openPort = 22;
        s.approval.steps.push('Open port 22 to the whole internet');
        s.approval.hash = planHash(s.approval.plan);
        s.log.push('Somebody added a step to the plan. Your phone still shows the old one.');
      }
    },
  },
  step(s, c, dt) {
    s.now += dt;
    if (pending(s) && s.now >= s.approval.expires) { s.approval.status = 'expired'; s.log.push('Nobody answered within 30 minutes. The request is void.'); }
    if (!s.work || s.work.at >= s.shown.steps.length || (s.work.since += dt) < STEP_S) return;
    s.work.since = 0;
    s.log.push(s.shown.steps[s.work.at]);
    s.work.at += 1;
    if (s.work.at === s.shown.steps.length) s.log.push('Done, and nothing else was touched.');
  },
  outputs: (s) => [
    ['Approval', s.approval ? STATUS[s.approval.status] : 'none'],
    ['Valid for', pending(s) ? clock(Math.max(0, s.approval.expires - s.now)) : '-'],
    ['Checksum of the plan', s.approval ? s.approval.hash.slice(0, 8) : '-'],
    ['Attempts refused', String(s.refused)],
  ],
  mount(stage, { serial, el }, s, c, act) {
    const card = el('section', { className: 'ask', tabIndex: -1 }), box = el('div', { className: 'short-serial' });
    card.setAttribute('aria-label', 'Your phone');
    card.setAttribute('aria-live', 'polite');
    stage.append(card, box);
    const print = serial(box, { title: 'What the agent on the Pi writes down' });
    const button = (text, decision, className) => {
      const b = el('button', { type: 'button', className }, text);
      b.onclick = () => { act('decide', decision); card.focus({ preventScroll: true }); };
      return b;
    };
    const content = () => {
      if (!s.approval) return [el('h3', {}, 'Nothing waits for you'), el('p', {}, 'Send the assistant a wish. Its plan appears here.')];
      const { status } = s.approval, working = status === 'consumed', done = working && s.work?.at >= s.shown.steps.length;
      const steps = el('ol', {}, ...s.shown.steps.map((text, i) => el('li', { className: working && i < (s.work?.at ?? 0) ? 'done' : '' }, text)));
      const foot = status === 'pending'
        ? el('div', { className: 'ask-row' }, button('Approve with your fingerprint', 'approve', 'pill dark'), button('Reject', 'reject', 'pill'))
        : el('p', {}, { consumed: done ? 'Done.' : 'The Pi is working on it.', rejected: 'You rejected it. Nothing was changed.', expired: 'Too late. Ask again.', invalidated: 'Replaced by a newer request.', approved: '' }[status]);
      return [el('h3', {}, s.shown.title), steps, el('code', {}, `Plan ${s.shown.hash.slice(0, 32)}…`), foot];
    };
    let shown = null;
    return () => {
      const view = JSON.stringify([s.shown, s.approval?.status, s.work?.at]);
      if (view !== shown) { shown = view; card.replaceChildren(...content()); }
      while (s.log.length) print(s.log.shift());
    };
  },
};
