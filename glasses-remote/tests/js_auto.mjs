// Web App a un'icona per azione (web/<cartella>/index.html, <body data-cmd>): comando
// all'apertura, una sola volta entro AUTO_MS, stessa intenzione (once) nel nuovo tentativo
// dopo un errore di rete, pulsante Riprova, uscita dopo l'esito (window.close() e pagina
// nera). fetch, DOM e storage finti.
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

function makeCtx({ cmd, replies = [], local, session, hidden = false, search = '' }) {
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
  // le pagine d'azione non hanno i pulsanti ask/live/casa
  const absent = new Set(['ask', 'live', 'casa']);
  const document = {
    hidden, body: { getAttribute: (n) => (n === 'data-cmd' ? cmd : null) }, activeElement: null,
    getElementById: (id) => (absent.has(id) ? null : (els[id] ||= el())),
    querySelector: () => null,
    addEventListener(ev, fn) { docListeners[ev] = fn; },
  };
  const fetch = async (path, opt) => {
    calls.push({ path, body: opt.body, nonce: opt.headers['X-JR-Nonce'] });
    const r = replies.shift() || { status: 200, body: { ok: true, result: 'status', state: {} } };
    if (r.after) ctx.__shift += r.after;  // tempo passato con la pagina ferma
    if (r.throw) throw new TypeError('Failed to fetch');
    return { status: r.status, headers: { get: (n) => (n === 'Date' && r.date) || null }, json: async () => r.body };
  };
  // timer veri solo per le attese brevi (nuovo tentativo dopo 1 s); quelli lunghi
  // (polling, uscita) restano in `timers` e partono solo se il test li chiama
  const timers = new Map();
  let tid = 0;
  const waits = [];
  const setTimeout = (fn, ms) => {
    waits.push(ms);
    if (ms <= 1000) return globalThis.setTimeout(fn, 5);
    timers.set(++tid, { fn, ms });
    return tid;
  };
  const clearTimeout = (id) => { if (typeof id === 'number') timers.delete(id); };
  // fa partire il timer lungo di durata ms (deve essercene esattamente uno)
  const fire = (ms) => {
    const hit = [...timers].filter(([, t]) => t.ms === ms);
    if (hit.length !== 1) fail(`timer ${ms} ms: ${hit.length} invece di 1`);
    timers.delete(hit[0][0]);
    hit[0][1].fn();
  };
  const has = (ms) => [...timers.values()].some((t) => t.ms === ms);
  const win = { closed: 0 };
  const g = {
    crypto: globalThis.crypto, TextEncoder, btoa, atob, document, fetch,
    AbortController, setTimeout, clearTimeout, console,
    location: { search },
  };
  if (local) g.localStorage = local;
  if (session) g.sessionStorage = session;
  const ctx = vm.createContext(g);
  ctx.window = ctx;
  ctx.addEventListener = (ev, fn) => { winListeners[ev] = fn; };
  ctx.close = () => { win.closed += 1; };
  // orologio spostabile per simulare il tempo che passa (ctx.__shift in ms)
  ctx.__shift = 0;
  vm.runInContext('{ const n = Date.now; Date.now = () => n() + globalThis.__shift; }', ctx);
  vm.runInContext(src, ctx, { filename: 'app.js' });
  return { ctx, calls, els, docListeners, winListeners, fire, has, win, waits };
}

const dev = JSON.stringify({ device_id: 'A'.repeat(22), key: 'B'.repeat(43) });
const settle = () => new Promise((r) => globalThis.setTimeout(r, 200));
const started = (state = { phone: 'registered', remote_on: true, mode: 'live' }) =>
  ({ status: 200, body: { ok: true, result: 'started', state } });
const parse = (c) => JSON.parse(c.body);
// stato letto dal servizio (status): modalità del telefono
const statusOf = (mode) => ({ status: 200, body: { ok: true, result: 'status',
  state: { phone: 'registered', remote_on: true, mode } } });
// comandi veri, senza le letture dello stato
const sent = (calls) => calls.map(parse).filter((b) => b.cmd !== 'status');
const dark = (t) => !!(t.els.app && t.els.app.hidden);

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
  // la live è ancora in corso secondo il servizio
  const { calls, els } = makeCtx({ cmd: 'live', replies: [statusOf('live'), started()], local });
  await settle();
  if (sent(calls).length !== 0) fail(`ricarica: ${sent(calls).length} comandi invece di 0`);
  if (calls.length !== 1) fail(`ricarica: ${calls.length} richieste invece di 1 (stato)`);
  if (!/Live avviata, \d+ s fa\. Riprova/.test(els.status.textContent)) fail(`ricarica: "${els.status.textContent}"`);
  if (els.retry.hidden) fail('ricarica: Riprova nascosto');
  els.retry.listeners.click();
  await settle();
  if (sent(calls).length !== 1 || sent(calls)[0].cmd !== 'live') fail('Riprova: comando non inviato');
  if (sent(calls)[0].once === firstOnce) fail('Riprova: once riusato per una nuova intenzione');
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
  // stato non leggibile (rete ancora giù): resta bloccato
  const again = makeCtx({ cmd: 'live', local: st, replies: [{ throw: true }] });
  await settle();
  if (sent(again.calls).length !== 0) fail('rete giù: la ricarica rimanda il comando');
  // il comando era arrivato lo stesso (live in corso): resta bloccato
  const busyNow = makeCtx({ cmd: 'live', local: st, replies: [statusOf('live')] });
  await settle();
  if (sent(busyNow.calls).length !== 0) fail('rete giù: comando rimandato con la live in corso');
}

// 7) Resume (visibilitychange) e ritorno dalla cache: mai un secondo comando entro la finestra
{
  const st = memStore({ 'jr.dev': dev });
  const { ctx, calls, docListeners, winListeners } = makeCtx({ cmd: 'live',
    replies: [started(), statusOf('live'), statusOf('live')], local: st });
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
  const again = makeCtx({ cmd: 'live', local: ro, session, replies: [statusOf('live')] });
  await settle();
  if (sent(again.calls).length !== 0) fail('sessionStorage: la ricarica rimanda il comando');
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
  const reload = makeCtx({ cmd: 'live', local: st, replies: [statusOf('live')] });
  await settle();
  if (sent(reload.calls).length !== 0) fail('ricarica della live: comando rimandato');
}
// 13) uscita dopo l'esito positivo: esito visibile CLOSE_MS, poi window.close() e pagina
//     nera, polling fermo; Resume la lascia nera; un input la riaccende senza comandi
//     (solo stato) e dopo IDLE_MS senza input torna nera senza un'altra chiusura
{
  const t = makeCtx({ cmd: 'live', replies: [started()], local: memStore({ 'jr.dev': dev }) });
  await settle();
  if (t.els.status.textContent !== 'Live avviata') fail(`uscita: "${t.els.status.textContent}"`);
  if (dark(t)) fail('uscita: nera prima del tempo');
  if (!t.has(1500)) fail('uscita: chiusura non programmata');
  t.fire(1500);
  if (t.win.closed !== 1) fail(`uscita: window.close() chiamata ${t.win.closed} volte`);
  if (!dark(t)) fail('uscita: pagina non nera');
  if (t.has(3000) || t.has(15000)) fail('uscita: polling ancora attivo a pagina nera');
  const n = t.calls.length;
  t.docListeners.visibilitychange();
  await settle();
  if (t.calls.length !== n) fail('uscita: Resume a pagina nera manda richieste');
  if (!dark(t)) fail('uscita: Resume riaccende la pagina');
  let stopped = false;
  t.docListeners.keydown({ preventDefault() {}, stopPropagation() { stopped = true; } });
  await settle();
  if (dark(t)) fail('uscita: input non riaccende');
  if (!stopped) fail('uscita: l\'input che riaccende passa ai pulsanti');
  const cmds = t.calls.slice(n).map((c) => parse(c).cmd);
  if (cmds.join() !== 'status') fail(`uscita: dopo l'input ${cmds}`);
  // il resto del gesto (click dopo pointerdown) non arriva ai pulsanti appena riaccesi
  let eaten = false;
  t.docListeners.click({ stopPropagation() { eaten = true; } });
  if (!eaten) fail('uscita: il click del gesto che riaccende arriva ai pulsanti');
  t.ctx.__shift = 1000;
  eaten = false;
  t.docListeners.click({ stopPropagation() { eaten = true; } });
  if (eaten) fail('uscita: un tocco dopo il risveglio non arriva ai pulsanti');
  // input a pagina accesa: rinvia il nero (un solo timer)
  t.docListeners.keydown({});
  t.fire(20000);
  if (!dark(t)) fail('uscita: inattività senza nero');
  if (t.win.closed !== 1) fail('uscita: inattività chiama window.close()');
}

// 14) esito negativo: niente chiusura, testo leggibile, nero dopo IDLE_MS
{
  const t = makeCtx({ cmd: 'ask', local: memStore({ 'jr.dev': dev }),
    replies: [{ status: 200, body: { ok: false, reason: 'no_phone', state: {} } }] });
  await settle();
  if (t.has(1500)) fail('errore: chiusura programmata');
  if (dark(t)) fail('errore: pagina già nera');
  t.fire(20000);
  if (!dark(t) || t.win.closed !== 0) fail('errore: nero o chiusura sbagliati');
}

// 15) Stop: esce anche lui; "già inviato" (ricarica nella finestra) resta acceso IDLE_MS
{
  const st = memStore({ 'jr.dev': dev });
  const s = makeCtx({ cmd: 'stop', local: st, replies: [{ status: 200, body: { ok: true,
    result: 'stopped', state: { phone: 'registered', remote_on: true, mode: 'idle' } } }] });
  await settle();
  s.fire(1500);
  if (s.win.closed !== 1 || !dark(s)) fail('stop: non esce');
  const a = makeCtx({ cmd: 'ask', local: st, replies: [started()] });
  await settle();
  const again = makeCtx({ cmd: 'ask', local: st, replies: [statusOf('turn')] });
  await settle();
  if (sent(again.calls).length !== 0) fail('già inviato: comando rimandato');
  if (again.has(1500)) fail('già inviato: chiusura programmata');
  if (!again.has(20000)) fail('già inviato: nero non programmato');
  if (a.win.closed !== 0) fail('chiedi: chiusa prima del tempo');
}

// 16) ?resta (prove dal PC): nessuna uscita
{
  const t = makeCtx({ cmd: 'live', search: '?resta', replies: [started()],
    local: memStore({ 'jr.dev': dev }) });
  await settle();
  if (t.has(1500) || t.has(20000)) fail('resta: uscita programmata');
}

// 17) non abbinato: mai nera (serve il pulsante Abbina)
{
  const t = makeCtx({ cmd: 'live', local: memStore({}) });
  await settle();
  if (t.has(1500) || t.has(20000)) fail('non abbinato: uscita programmata');
}

// 18) storage per Web App (Display): Chiedi riaperta entro la finestra a turno finito
//     manda di nuovo; con il turno in corso o senza esito (invio interrotto) no
{
  const chiedi = memStore({ 'jr.dev': dev });
  const turn = () => started({ phone: 'registered', remote_on: true, mode: 'turn' });
  const a1 = makeCtx({ cmd: 'ask', replies: [turn()], local: chiedi });
  await settle();
  if (sent(a1.calls).length !== 1) fail('chiedi di nuovo: primo comando mancante');
  // turno ancora in corso: bloccata, con il motivo
  const a2 = makeCtx({ cmd: 'ask', replies: [statusOf('turn')], local: chiedi });
  await settle();
  if (sent(a2.calls).length !== 0) fail('chiedi di nuovo: inviata con il turno in corso');
  if (!/Parla pure, \d+ s fa/.test(a2.els.status.textContent)) fail(`chiedi di nuovo: "${a2.els.status.textContent}"`);
  // turno finito (lo Stop di un'altra icona non si vede da qui): comando nuovo, once nuovo
  const a3 = makeCtx({ cmd: 'ask', replies: [statusOf('idle'), turn()], local: chiedi });
  await settle();
  const c3 = sent(a3.calls);
  if (c3.length !== 1 || c3[0].cmd !== 'ask') fail('chiedi di nuovo: turno finito ma comando bloccato');
  if (c3[0].once === sent(a1.calls)[0].once) fail('chiedi di nuovo: once riusato');
  if (a3.els.status.textContent !== 'Parla pure') fail(`chiedi di nuovo: "${a3.els.status.textContent}"`);
  if (!a3.has(1500)) fail('chiedi di nuovo: uscita non programmata');
  // stato non disponibile: resta bloccata
  const a4 = makeCtx({ cmd: 'ask', replies: [{ status: 503, body: null }], local: chiedi });
  await settle();
  if (sent(a4.calls).length !== 0) fail('chiedi di nuovo: inviata senza stato');
  // invio senza esito (pagina chiusa durante l'invio): bloccata senza chiedere lo stato
  chiedi.data['jr.auto.ask'] = JSON.stringify({ t: Date.now(), txt: '' });
  const a5 = makeCtx({ cmd: 'ask', replies: [statusOf('idle')], local: chiedi });
  await settle();
  if (a5.calls.length !== 0) fail(`invio senza esito: ${a5.calls.length} richieste invece di 0`);
}

// 19) Web App Casa: comando `casa` all'apertura, attesa più lunga (il servizio risponde a menu
//     sulla lente), uscita come le altre; riaperta manda sempre, anche con una live in corso
{
  const st = memStore({ 'jr.dev': dev });
  const open = () => started({ phone: 'registered', remote_on: true, mode: 'live' });
  const c1 = makeCtx({ cmd: 'casa', replies: [open()], local: st });
  await settle();
  if (sent(c1.calls).length !== 1 || sent(c1.calls)[0].cmd !== 'casa') fail('casa: comando non inviato');
  if (!/^[A-Za-z0-9_-]{22}$/.test(sent(c1.calls)[0].once || '')) fail('casa: senza once');
  if (c1.els.status.textContent !== 'Casa aperta') fail(`casa: "${c1.els.status.textContent}"`);
  if (!c1.waits.includes(15000)) fail('casa: attesa della risposta non allungata');
  c1.fire(1500);
  if (c1.win.closed !== 1 || !dark(c1)) fail('casa: non esce');
  const c2 = makeCtx({ cmd: 'casa', replies: [open()], local: st });
  await settle();
  if (sent(c2.calls).length !== 1) fail('casa riaperta: comando bloccato');
  if (sent(c2.calls)[0].once === sent(c1.calls)[0].once) fail('casa riaperta: once riusato');
}

// 20) motivi del menu Casa; app o servizio più vecchi: una frase chiara, non "Errore"
{
  const say = async (reply) => {
    const t = makeCtx({ cmd: 'casa', replies: [reply], local: memStore({ 'jr.dev': dev }) });
    await settle();
    if (t.has(1500)) fail('casa negata: uscita programmata');
    if (t.els.retry.hidden) fail('casa negata: Riprova nascosto');
    return t.els.status.textContent;
  };
  const no = (reason) => ({ status: 200, body: { ok: false, reason, state: {} } });
  const want = [
    [no('home_off'), 'Casa sugli occhiali è spenta nelle impostazioni di Jarvis'],
    [no('lens_failed'), 'La lente non si è aperta: forse è occupata, riprova'],
    [no('glasses_disconnected'), 'Occhiali non collegati al telefono'],
    [no('tap_needed'), 'Premi Casa nella notifica sul telefono'],
    [no('unknown_cmd'), 'Aggiorna Jarvis sul telefono'],
    [{ status: 400, body: { err: 'bad_request' } }, 'Comando non ancora attivo sul servizio'],
  ];
  for (const [reply, txt] of want) {
    const got = await say(reply);
    if (got !== txt) fail(`casa negata: "${got}" invece di "${txt}"`);
  }
}

// 21) richiesta persa mentre la pagina era ferma sotto la lente: dopo RETRY_MS non si ripete,
//     riaprirebbe il menu appena chiuso. Prima di RETRY_MS si ripete con lo stesso once
{
  const late = makeCtx({ cmd: 'casa', replies: [{ throw: true, after: 180_000 }], local: memStore({ 'jr.dev': dev }) });
  await settle();
  if (sent(late.calls).length !== 1) fail('ferma sotto la lente: comando ripetuto');
  if (late.els.status.textContent !== 'Esito non ricevuto') fail(`ferma sotto la lente: "${late.els.status.textContent}"`);
  const soon = makeCtx({ cmd: 'casa', replies: [{ throw: true, after: 15_000 }, started()], local: memStore({ 'jr.dev': dev }) });
  await settle();
  const c = sent(soon.calls);
  if (c.length !== 2 || c[0].once !== c[1].once) fail('scadenza della pagina: nuovo tentativo sbagliato');
}

// 22) la risposta di casa arriva dopo secondi: l'ora del servizio nell'intestazione Date è quella
//     della fine, e misurata a metà strada sposterebbe l'orologio. Una risposta rapida lo corregge
{
  const at = (after, off) => ({ ...started(), after, date: new Date(Date.now() + after + off).toUTCString() });
  const slow = memStore({ 'jr.dev': dev });
  makeCtx({ cmd: 'casa', replies: [at(9_000, 0)], local: slow });
  await settle();
  if (Math.abs(Number(slow.getItem('jr.skew'))) > 2_000) fail(`orologio spostato da una risposta lenta: ${slow.getItem('jr.skew')}`);
  const fast = memStore({ 'jr.dev': dev });
  makeCtx({ cmd: 'casa', replies: [at(0, 30_000)], local: fast });
  await settle();
  if (Math.abs(Number(fast.getItem('jr.skew')) - 30_000) > 2_000) fail(`orologio non corretto: ${fast.getItem('jr.skew')}`);
}
console.log('ok');
