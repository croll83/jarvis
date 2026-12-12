// Web App a un'icona per azione (web/<cartella>/index.html, <body data-cmd>): comando
// all'apertura, una sola volta entro AUTO_MS, stessa intenzione (once) nel nuovo tentativo
// dopo un errore di rete, pulsante Riprova. fetch, DOM e storage finti.
// Uso: node tests/js_auto.mjs <app.js>
import fs from 'node:fs';
import vm from 'node:vm';

const appPath = process.argv[2];
const src = fs.readFileSync(appPath, 'utf8');
const fail = (m) => { console.error(m); process.exit(1); };

function memStore(data, { failWrites = false } = {}) {
  return {
    data,
    getItem: (k) => (k in data ? data[k] : null),
    setItem: (k, v) => {
      if (failWrites) throw new Error('QuotaExceededError');
      data[k] = String(v);
    },
    removeItem: (k) => { delete data[k]; },
  };
}

function makeCtx({ cmd, replies = [], local, session, hidden = false }) {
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
  const docListeners = {};
  const winListeners = {};
  // le pagine d'azione non hanno i pulsanti ask/live
  const absent = new Set(['ask', 'live']);
  const document = {
    hidden, body: { getAttribute: (n) => (n === 'data-cmd' ? cmd : null) }, activeElement: null,
    getElementById: (id) => (absent.has(id) ? null : (els[id] ||= el())),
    querySelector: () => null,
    addEventListener(ev, fn) { docListeners[ev] = fn; },
  };
  const fetch = async (path, opt) => {
    calls.push({ path, body: opt.body, nonce: opt.headers['X-JR-Nonce'] });
    const r = replies.shift() || { status: 200, body: { ok: true, result: 'status', state: {} } };
    if (r.throw) throw new TypeError('Failed to fetch');
    return { status: r.status, headers: { get: () => null }, json: async () => r.body };
  };
  // timer veri solo per le attese brevi (nuovo tentativo dopo 1 s), il polling resta fermo
  const setTimeout = (fn, ms) => (ms <= 1000 ? globalThis.setTimeout(fn, 5) : 0);
  const g = {
    crypto: globalThis.crypto, TextEncoder, btoa, atob, document, fetch,
    AbortController, setTimeout, clearTimeout() {}, console,
  };
  if (local) g.localStorage = local;
  if (session) g.sessionStorage = session;
  const ctx = vm.createContext(g);
  ctx.window = ctx;
  ctx.addEventListener = (ev, fn) => { winListeners[ev] = fn; };
  // orologio spostabile per simulare il tempo che passa (ctx.__shift in ms)
  ctx.__shift = 0;
  vm.runInContext('{ const n = Date.now; Date.now = () => n() + globalThis.__shift; }', ctx);
  vm.runInContext(src, ctx, { filename: 'app.js' });
  return { ctx, calls, els, docListeners, winListeners };
}

const dev = JSON.stringify({ device_id: 'A'.repeat(22), key: 'B'.repeat(43) });
const settle = () => new Promise((r) => globalThis.setTimeout(r, 200));
const started = (state = { phone: 'registered', remote_on: true, mode: 'live' }) =>
  ({ status: 200, body: { ok: true, result: 'started', state } });
const parse = (c) => JSON.parse(c.body);

// 1) prima apertura: un solo comando, con once, marcatore salvato
let firstOnce;
const local = memStore({ 'jr.dev': dev });
{
  const { calls, els } = makeCtx({ cmd: 'live', replies: [started()], local });
  await settle();
  if (calls.length !== 1) fail(`apertura: ${calls.length} richieste invece di 1`);
  const b = parse(calls[0]);
  if (b.cmd !== 'live' || !/^[A-Za-z0-9_-]{22}$/.test(b.once || '')) fail(`apertura: corpo ${calls[0].body}`);
  firstOnce = b.once;
  if (els.status.textContent !== 'Live avviata') fail(`apertura: "${els.status.textContent}"`);
  if (els.retry.hidden) fail('apertura: Riprova nascosto');
  if (els.stop.hidden) fail('apertura: Stop nascosto con la live in corso');
  const m = JSON.parse(local.data['jr.auto.live']);
  if (m.txt !== 'Live avviata' || Math.abs(Date.now() - m.t) > 2000) fail(`marcatore: ${local.data['jr.auto.live']}`);
}

// 2) ricarica (Restart) entro la finestra: nessun comando, stato visibile, Riprova manda di nuovo
{
  const { calls, els } = makeCtx({ cmd: 'live', replies: [started()], local });
  await settle();
  if (calls.length !== 0) fail(`ricarica: ${calls.length} richieste invece di 0`);
  if (!/Live avviata, \d+ s fa\. Riprova/.test(els.status.textContent)) fail(`ricarica: "${els.status.textContent}"`);
  if (els.retry.hidden) fail('ricarica: Riprova nascosto');
  els.retry.listeners.click();
  await settle();
  if (calls.length !== 1 || parse(calls[0]).cmd !== 'live') fail('Riprova: comando non inviato');
  if (parse(calls[0]).once === firstOnce) fail('Riprova: once riusato per una nuova intenzione');
}

// 3) altra Web App dello stesso host (chiedi): il marcatore è per comando
{
  const { calls } = makeCtx({ cmd: 'ask', replies: [started()], local });
  await settle();
  if (calls.length !== 1 || parse(calls[0]).cmd !== 'ask') fail('chiedi: comando non inviato');
}

// 4) marcatore scaduto: si invia di nuovo
{
  const m = JSON.parse(local.data['jr.auto.live']);
  m.t = Date.now() - 25_000;
  local.data['jr.auto.live'] = JSON.stringify(m);
  const { calls } = makeCtx({ cmd: 'live', replies: [started()], local });
  await settle();
  if (calls.length !== 1) fail(`scaduto: ${calls.length} richieste invece di 1`);
}

// 5) errore di rete: un nuovo tentativo con lo stesso once e un nonce nuovo
{
  const st = memStore({ 'jr.dev': dev });
  const { calls, els } = makeCtx({ cmd: 'live', replies: [{ throw: true }, started()], local: st });
  await settle();
  if (calls.length !== 2) fail(`rete: ${calls.length} richieste invece di 2`);
  if (parse(calls[0]).once !== parse(calls[1]).once) fail('rete: once diverso nel nuovo tentativo');
  if (calls[0].nonce === calls[1].nonce) fail('rete: nonce riusato');
  if (!els.status.said.includes('Rete instabile, riprovo')) fail('rete: nessun avviso');
  if (els.status.textContent !== 'Live avviata') fail(`rete: "${els.status.textContent}"`);
}

// 6) due errori di rete: si ferma, dice perché, e il marcatore blocca la ricarica
{
  const st = memStore({ 'jr.dev': dev });
  const { calls, els } = makeCtx({ cmd: 'live', replies: [{ throw: true }, { throw: true }], local: st });
  await settle();
  if (calls.length !== 2) fail(`rete giù: ${calls.length} richieste invece di 2`);
  if (els.status.textContent !== 'Rete non disponibile') fail(`rete giù: "${els.status.textContent}"`);
  const again = makeCtx({ cmd: 'live', local: st });
  await settle();
  if (again.calls.length !== 0) fail('rete giù: la ricarica rimanda il comando');
}

// 7) Resume (visibilitychange) e ritorno dalla cache: mai un secondo comando entro la finestra
{
  const st = memStore({ 'jr.dev': dev });
  const { ctx, calls, docListeners, winListeners } = makeCtx({ cmd: 'live', replies: [started()], local: st });
  await settle();
  docListeners.visibilitychange();
  await settle();
  winListeners.pageshow({ persisted: true });
  await settle();
  const cmds = calls.map((c) => parse(c).cmd);
  if (cmds.filter((c) => c === 'live').length !== 1) fail(`resume: comandi ${cmds}`);
  if (!cmds.includes('status')) fail('resume: stato non aggiornato');
  // ritorno dalla cache dopo la finestra: è una nuova apertura
  ctx.__shift = 25_000;
  winListeners.pageshow({ persisted: true });
  await settle();
  if (calls.map((c) => parse(c).cmd).filter((c) => c === 'live').length !== 2) fail('pageshow: nessun nuovo comando dopo la finestra');
  // pageshow del primo caricamento (persisted=false): niente
  winListeners.pageshow({ persisted: false });
  await settle();
  if (calls.map((c) => parse(c).cmd).filter((c) => c === 'live').length !== 2) fail('pageshow: comando sul primo caricamento');
}

// 8) localStorage in sola lettura (pieno): marcatore in sessionStorage
{
  const ro = memStore({ 'jr.dev': dev }, { failWrites: true });
  const session = memStore({});
  const first = makeCtx({ cmd: 'live', replies: [started()], local: ro, session });
  await settle();
  if (first.calls.length !== 1) fail('sessionStorage: primo comando mancante');
  if (!('jr.auto.live' in session.data)) fail('sessionStorage: marcatore non salvato');
  const again = makeCtx({ cmd: 'live', local: ro, session });
  await settle();
  if (again.calls.length !== 0) fail('sessionStorage: la ricarica rimanda il comando');
}

// 9) non abbinato: nessuna richiesta, Abbina visibile
{
  const { calls, els } = makeCtx({ cmd: 'live', local: memStore({}) });
  await settle();
  if (calls.length !== 0) fail('non abbinato: richieste inviate');
  if (els.pair.hidden || !els.retry.hidden) fail('non abbinato: pulsanti sbagliati');
}

// 10) Web App Stop: solo Riprova (che è lo stop), niente secondo pulsante Stop
{
  const { calls, els } = makeCtx({ cmd: 'stop', local: memStore({ 'jr.dev': dev }),
    replies: [{ status: 200, body: { ok: true, result: 'stopped',
      state: { phone: 'registered', remote_on: true, mode: 'live' } } }] });
  await settle();
  if (calls.length !== 1 || parse(calls[0]).cmd !== 'stop') fail('stop: comando non inviato');
  if (els.status.textContent !== 'Fermato') fail(`stop: "${els.status.textContent}"`);
  if (!els.stop.hidden) fail('stop: pulsante Stop doppio');
  if (els.retry.hidden) fail('stop: Riprova nascosto');
}

// 11) doppione riconosciuto dal servizio: esito normale
{
  const { els } = makeCtx({ cmd: 'ask', local: memStore({ 'jr.dev': dev }),
    replies: [{ status: 200, body: { ok: false, reason: 'busy', dup: true, state: {} } }] });
  await settle();
  if (els.status.textContent !== 'Jarvis è già attivo') fail(`doppione: "${els.status.textContent}"`);
}
// 12) Live, poi Stop, poi di nuovo Live entro la finestra: un altro comando dopo il marcatore
//     lo annulla, e lo Stop riaperto entro la finestra manda di nuovo (sempre sicuro)
{
  const st = memStore({ 'jr.dev': dev });
  const stopped = { status: 200, body: { ok: true, result: 'stopped',
    state: { phone: 'registered', remote_on: true, mode: 'idle' } } };
  const live1 = makeCtx({ cmd: 'live', replies: [started()], local: st });
  await settle();
  if (live1.calls.length !== 1) fail('live-stop-live: prima live non inviata');
  const stop1 = makeCtx({ cmd: 'stop', replies: [stopped], local: st });
  await settle();
  if (stop1.calls.length !== 1 || parse(stop1.calls[0]).cmd !== 'stop') fail('live-stop-live: stop non inviato');
  const live2 = makeCtx({ cmd: 'live', replies: [started()], local: st });
  await settle();
  if (live2.calls.length !== 1 || parse(live2.calls[0]).cmd !== 'live') fail('live-stop-live: seconda live bloccata');
  const stop2 = makeCtx({ cmd: 'stop', replies: [stopped], local: st });
  await settle();
  if (stop2.calls.length !== 1 || parse(stop2.calls[0]).cmd !== 'stop') fail('stop di nuovo entro la finestra: non inviato');
  if (stop2.els.status.textContent !== 'Fermato') fail(`stop di nuovo: "${stop2.els.status.textContent}"`);
  // Ricarica della live subito dopo la sua apertura (nessun altro comando): resta bloccata
  const live3 = makeCtx({ cmd: 'live', replies: [started()], local: st });
  await settle();
  if (live3.calls.length !== 1) fail('live dopo stop: non inviata');
  const reload = makeCtx({ cmd: 'live', local: st });
  await settle();
  if (reload.calls.length !== 0) fail('ricarica della live: comando rimandato');
}
console.log('ok');
