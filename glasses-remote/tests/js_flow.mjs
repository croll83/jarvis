// Comportamento di web/app.js sui 401 (review, punto 2) e sugli esiti dei comandi (FCM),
// con fetch, DOM e localStorage finti.
// Uso: node tests/js_flow.mjs <app.js>
import fs from 'node:fs';
import vm from 'node:vm';

const appPath = process.argv[2];
const fail = (m) => { console.error(m); process.exit(1); };

function makeCtx(replies, store) {
  const el = () => {
    const e = { hidden: false, said: [], listeners: {}, focus() {},
      addEventListener(ev, fn) { this.listeners[ev] = fn; } };
    let text = '';
    Object.defineProperty(e, 'textContent', {
      get: () => text, set: (v) => { text = v; e.said.push(v); } });
    return e;
  };
  const els = {};
  const calls = [];
  const document = {
    hidden: false, body: {}, activeElement: null,
    getElementById: (id) => (els[id] ||= el()),
    querySelector: () => null, addEventListener() {},
  };
  const localStorage = {
    getItem: (k) => (k in store ? store[k] : null),
    setItem: (k, v) => { store[k] = String(v); },
    removeItem: (k) => { delete store[k]; },
  };
  const fetch = async (path, opt) => {
    calls.push({ path, ts: Number(opt.headers['X-JR-Ts']), body: opt.body });
    const r = replies.shift() || { status: 200, body: { ok: true, result: 'status', state: {} } };
    return {
      status: r.status,
      headers: { get: () => null },
      json: async () => r.body,
    };
  };
  const ctx = vm.createContext({
    crypto: globalThis.crypto, TextEncoder, btoa, atob, document, localStorage, fetch,
    AbortController, setTimeout: () => 0, clearTimeout() {}, console,
  });
  ctx.window = ctx;
  vm.runInContext(fs.readFileSync(appPath, 'utf8'), ctx, { filename: 'app.js' });
  return { ctx, calls, els };
}

const dev = JSON.stringify({ device_id: 'A'.repeat(22), key: 'B'.repeat(43) });
const settle = () => new Promise((r) => setTimeout(r, 300));

// 1) chiave revocata: un solo tentativo, chiave dimenticata, niente retry
{
  const store = { 'jr.dev': dev };
  const { calls, els } = makeCtx([{ status: 401, body: { err: 'auth' } }], store);
  await settle();
  if (calls.length !== 1) fail(`revoca: ${calls.length} richieste invece di 1`);
  if ('jr.dev' in store) fail('revoca: chiave non cancellata');
  if (els.pair.hidden) fail('revoca: pulsante Abbina nascosto');
  // una seconda apertura non manda nulla
  const again = makeCtx([], store);
  await settle();
  if (again.calls.length !== 0) fail('revoca: la seconda apertura firma ancora');
}

// 2) orologio sfasato: un retry con l'ora del servizio, scarto ricordato, chiave tenuta
{
  const store = { 'jr.dev': dev };
  const serverNow = Date.now() + 120_000;
  const { calls } = makeCtx([{ status: 401, body: { err: 'ts', now: serverNow } }], store);
  await settle();
  if (calls.length !== 2) fail(`orologio: ${calls.length} richieste invece di 2`);
  if (Math.abs(calls[1].ts - (serverNow)) > 2_000) fail('orologio: retry senza scarto');
  if (!('jr.dev' in store)) fail('orologio: chiave cancellata');
  const skew = Number(store['jr.skew']);
  if (!(Math.abs(skew - 120_000) < 2_000)) fail(`orologio: scarto non salvato (${store['jr.skew']})`);
  // apertura successiva: la prima firma è già con lo scarto
  const next = makeCtx([], store);
  await settle();
  if (Math.abs(next.calls[0].ts - (Date.now() + 120_000)) > 2_000) fail('orologio: scarto non riusato');
}

// 3) comando: "Inviato" subito, poi l'esito dell'ack o il motivo
{
  const store = { 'jr.dev': dev };
  const ready = { status: 200, body: { ok: true, result: 'status',
    state: { phone: 'registered', remote_on: true, seen_s: 5, mode: 'idle' } } };
  const replies = [ready, { status: 200, body: { ok: false, reason: 'tap_needed', state: ready.body.state } }];
  const { calls, els } = makeCtx(replies, store);
  await settle();
  if (els.status.textContent !== 'Pronto') fail(`stato: "${els.status.textContent}" invece di Pronto`);
  if (!els.stop.hidden) fail('stato: Stop visibile senza turno');
  els.ask.listeners.click();
  await settle();
  const sent = JSON.parse(calls[1].body);
  if (sent.cmd !== 'ask' || !/^[A-Za-z0-9_-]{22}$/.test(sent.once || '')) fail(`comando: corpo sbagliato ${calls[1].body}`);
  if (!els.status.said.includes('Inviato, sveglio il telefono')) fail('comando: niente "Inviato"');
  if (els.status.textContent !== 'Premi Parla o Live nella notifica sul telefono') fail(`comando: "${els.status.textContent}"`);
}

// 4) nessuna registrazione del telefono
{
  const store = { 'jr.dev': dev };
  const { els } = makeCtx([{ status: 200, body: { ok: true, result: 'status',
    state: { phone: 'none', remote_on: true } } }], store);
  await settle();
  if (els.status.textContent !== 'Apri Jarvis sul telefono') fail(`nessun telefono: "${els.status.textContent}"`);
}

// 5) pulsante Casa della pagina principale: comando `casa`, esito, pagina ancora accesa
{
  const store = { 'jr.dev': dev };
  const state = { phone: 'registered', remote_on: true, seen_s: 5, mode: 'idle' };
  const { calls, els } = makeCtx([{ status: 200, body: { ok: true, result: 'status', state } },
    { status: 200, body: { ok: true, result: 'started', state } }], store);
  await settle();
  if (els.casa.hidden) fail('casa: pulsante nascosto');
  els.casa.listeners.click();
  await settle();
  const sent = JSON.parse(calls[1].body);
  if (sent.cmd !== 'casa' || !/^[A-Za-z0-9_-]{22}$/.test(sent.once || '')) fail(`casa: corpo ${calls[1].body}`);
  if (els.status.textContent !== 'Casa aperta') fail(`casa: "${els.status.textContent}"`);
  if (els.app && els.app.hidden) fail('casa: la pagina principale si è spenta');
  if (!els.stop.hidden) fail('casa: Stop visibile senza turno');
  // senza chiave il pulsante non c'è
  const no = makeCtx([], {});
  await settle();
  if (!no.els.casa.hidden) fail('casa: visibile senza chiave');
}
console.log('ok');
