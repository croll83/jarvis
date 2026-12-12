// Comportamento di web/app.js sui 401 (review, punto 2), con fetch, DOM e localStorage finti.
// Uso: node tests/js_flow.mjs <app.js>
import fs from 'node:fs';
import vm from 'node:vm';

const appPath = process.argv[2];
const fail = (m) => { console.error(m); process.exit(1); };

function makeCtx(replies, store) {
  const el = () => ({ hidden: false, textContent: '', addEventListener() {}, focus() {} });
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
    calls.push({ path, ts: Number(opt.headers['X-JR-Ts']) });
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
console.log('ok');
