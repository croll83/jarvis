'use strict';
// Telecomando Jarvis per Meta Ray-Ban Display (firma: glasses_remote/auth.py). Pagina
// con i pulsanti (/) e Web App a un'icona (<body data-cmd>): comando all'apertura, poi
// uscita (README).
var DEV_KEY = 'jr.dev';
var SKEW_KEY = 'jr.skew';
// marcatore dell'ultimo invio di ogni comando: niente secondo invio automatico entro
// AUTO_MS (Restart, ricarica, cache), solo con Riprova. Non vale dopo un altro comando,
// per stop e casa, e con l'esito già arrivato se il telefono è di nuovo a riposo (README).
var MARK_KEY = 'jr.auto.';
var LAST = 'last';
var AUTO_MS = 20000;
// esito positivo visibile CLOSE_MS, poi window.close() e pagina nera (il nero non accende
// la lente); altri esiti: nera dopo IDLE_MS senza input. ?resta: sempre accesa.
var CLOSE_MS = 1500;
var IDLE_MS = 20000;
// oltre, un comando rimasto senza risposta non si ripete più da solo
var RETRY_MS = 20000;
// risposta più lenta di così: niente misura dell'orologio
var SKEW_MS = 4000;
var enc = new TextEncoder();

function b64u(buf) {
  var b = new Uint8Array(buf), s = '';
  for (var i = 0; i < b.length; i++) s += String.fromCharCode(b[i]);
  return btoa(s).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}
function b64uDec(s) {
  s = s.replace(/-/g, '+').replace(/_/g, '/');
  while (s.length % 4) s += '=';
  var bin = atob(s), out = new Uint8Array(bin.length);
  for (var i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}
function hex(buf) {
  return Array.from(new Uint8Array(buf), (b) => b.toString(16).padStart(2, '0')).join('');
}
function importKey(raw) {
  return crypto.subtle.importKey('raw', raw, { name: 'HMAC', hash: 'SHA-256' }, false, ['sign']);
}
async function signCmd(key, ts, nonce, body) {
  var h = hex(await crypto.subtle.digest('SHA-256', enc.encode(body)));
  var msg = 'jr1\nPOST\n/api/v1/cmd\n' + ts + '\n' + nonce + '\n' + h;
  return b64u(await crypto.subtle.sign('HMAC', key, enc.encode(msg)));
}

var dev = null, skew = 0, busy = false, polling = false, needPair = false;
var AUTO = autoCmd();
var state = null, fastUntil = 0, holdUntil = 0, timer = 0;
var dark = false, darkTimer = 0, swallowUntil = 0;
var STAY = typeof location !== 'undefined' && /[?&]resta(=|&|$)/.test(location.search || '');

var REASONS = {
  no_phone: 'Apri Jarvis sul telefono', push_failed: 'Servizio push non disponibile',
  phone_timeout: 'Il telefono non risponde', tap_needed: 'Premi Parla o Live nella notifica sul telefono',
  mic_denied: 'Microfono negato sul telefono', notifications_off: 'Notifiche di Jarvis spente sul telefono',
  glasses_disconnected: 'Occhiali non collegati al telefono',
  busy: 'Jarvis è già attivo', disabled: 'Telecomando spento', rate: 'Piano, riprova tra poco',
  phone_error: 'Errore sul telefono', expired: 'Comando scaduto, riprova',
  unknown_cmd: 'Aggiorna Jarvis sul telefono',
  home_off: 'Casa sugli occhiali è spenta nelle impostazioni di Jarvis',
  lens_failed: 'La lente non si è aperta: forse è occupata, riprova',
  'casa:tap_needed': 'Premi Casa nella notifica sul telefono'
};
var DONE = { ask: 'Parla pure', live: 'Live avviata', casa: 'Casa aperta', stop: 'Fermato' };

function $(id) { return document.getElementById(id); }
function show(id, on) { var e = $(id); if (e) e.hidden = !on; }
function autoCmd() {
  var b = typeof document !== 'undefined' && document.body;
  var c = b && b.getAttribute ? b.getAttribute('data-cmd') : '';
  return ['ask', 'live', 'casa', 'stop'].indexOf(c) >= 0 ? c : '';
}
function say(t) { $('status').textContent = t; }
function sleep(ms) { return new Promise((r) => setTimeout(r, ms)); }

// ---- uscita delle Web App a un'icona -------------------------------------------------
// close: true dopo un esito positivo (prova anche window.close()), false per l'inattività
function armAway(ms, close) {
  clearTimeout(darkTimer);
  darkTimer = 0;
  if (!AUTO || STAY) return;
  darkTimer = setTimeout(() => goAway(close), ms);
}
function goAway(close) {
  darkTimer = 0;
  // mai durante un invio o un abbinamento (il codice deve restare leggibile)
  if (busy || !dev || needPair) return;
  if (close) {
    // Chromium la concede con una sola voce di storia; se l'host la ignora resta il nero
    try { if (typeof window !== 'undefined' && window.close) window.close(); } catch (e) { /* niente */ }
  }
  setDark(true);
}
function setDark(on) {
  dark = on;
  var a = $('app');
  if (a) a.hidden = on;
  if (on) {
    clearTimeout(timer);
    // niente fuoco su un pulsante nascosto: il primo input riaccende soltanto
    var f = document.activeElement;
    if (f && f.blur && f !== document.body) f.blur();
  }
}
// input: a pagina nera riaccende (senza agire), altrimenti rinvia il nero
function onInput(e) {
  if (!AUTO) return;
  // il resto del gesto che ha riacceso (keyup, click dopo pointerdown) non tocca i pulsanti
  var eat = dark || Date.now() < swallowUntil;
  if (eat && e && e.preventDefault) e.preventDefault();
  if (eat && e && e.stopPropagation) e.stopPropagation();
  if (dark) {
    swallowUntil = Date.now() + 600;
    setDark(false);
    render();
    refresh().then(schedule);
    armAway(IDLE_MS, false);
    return;
  }
  if (darkTimer && !busy) armAway(IDLE_MS, false);
}

// scarto d'orologio col servizio, ricordato tra un'apertura e l'altra
function setSkew(v) {
  if (!isFinite(v)) return;
  skew = Math.round(v);
  try { localStorage.setItem(SKEW_KEY, String(skew)); } catch (e) { /* storage pieno */ }
}
function loadSkew() {
  var v = Number(localStorage.getItem(SKEW_KEY));
  skew = isFinite(v) ? v : 0;
}
// Marcatore in localStorage (sopravvive al Restart), sessionStorage (localStorage pieno o
// negato) e in memoria. Vale il più recente.
var memMark = {};
function stores() {
  var out = [];
  try { if (typeof localStorage !== 'undefined') out.push(localStorage); } catch (e) { /* negato */ }
  try { if (typeof sessionStorage !== 'undefined') out.push(sessionStorage); } catch (e) { /* negato */ }
  return out;
}
function markGet(cmd) {
  var best = memMark[cmd] || null;
  stores().forEach((s) => {
    try {
      var m = JSON.parse(s.getItem(MARK_KEY + cmd) || 'null');
      if (m && typeof m.t === 'number' && (!best || m.t > best.t)) best = m;
    } catch (e) { /* illeggibile */ }
  });
  return best;
}
function markSet(cmd, m) {
  memMark[cmd] = m;
  var v = JSON.stringify(m);
  stores().forEach((s) => { try { s.setItem(MARK_KEY + cmd, v); } catch (e) { /* pieno */ } });
}

// chiave rifiutata (revocata): si dimentica, altrimenti ogni apertura conta per il blocco dell'IP
function forgetKey() {
  try { localStorage.removeItem(DEV_KEY); } catch (e) { /* niente */ }
  dev = null;
  needPair = true;
}

// stato senza presenza: il telefono si sveglia solo al comando (FCM)
function describe(s) {
  if (!s || s.phone !== 'registered') return 'Apri Jarvis sul telefono';
  if (s.remote_on === false) return 'Telecomando spento';
  var t = s.mode === 'turn' ? 'Turno in corso' : s.mode === 'live' ? 'Live in corso' : 'Pronto';
  if (s.glasses === 'disconnected') t += ', occhiali non collegati';
  if (s.audio === 'phone') t += ', audio dal telefono';
  return t;
}

function render() {
  var active = !!state && (state.mode === 'turn' || state.mode === 'live');
  var ok = !!dev && !needPair;
  show('ask', ok);
  show('live', ok);
  show('casa', ok);
  show('retry', ok);
  show('stop', ok && active && AUTO !== 'stop');
  show('pair', !ok);
  var a = document.activeElement;
  if (!a || a === document.body || a.hidden) {
    var b = document.querySelector('button:not([hidden])');
    if (b) b.focus();
  }
}

async function post(path, body, headers, ms) {
  var ctl = new AbortController(), to = setTimeout(() => ctl.abort(), ms || 10000);
  var h = { 'Content-Type': 'application/json' };
  for (var k in headers || {}) h[k] = headers[k];
  var t0 = Date.now();
  try {
    var res = await fetch(path, { method: 'POST', headers: h, body: body, signal: ctl.signal,
      cache: 'no-store', credentials: 'omit' });
    var t1 = Date.now(), d = Date.parse(res.headers.get('Date') || '');
    // Date ha la risoluzione del secondo: se ne prende il centro. Una risposta lenta (casa, pagina
    // ferma sotto la lente) non dice quando è partita: sposterebbe l'orologio
    if (!isNaN(d) && t1 - t0 < SKEW_MS) setSkew(d + 500 - (t0 + t1) / 2);
    var data = null;
    try { data = await res.json(); } catch (e) { /* non JSON */ }
    // 401 "ts": firma buona ma orario fuori finestra; "now" = ora del servizio
    if (res.status === 401 && data && data.err === 'ts' && typeof data.now === 'number') {
      setSkew(data.now - (t0 + t1) / 2);
    }
    return { status: res.status, data: data };
  } finally { clearTimeout(to); }
}

// once: id dell'intenzione, riusato solo nel nuovo tentativo dopo un errore di rete
async function sendCmd(cmd, retried, once) {
  var body = JSON.stringify(once ? { cmd: cmd, once: once } : { cmd: cmd });
  var ts = String(Math.round(Date.now() + skew));
  var nonce = b64u(crypto.getRandomValues(new Uint8Array(16)));
  var sig = await signCmd(dev.key, ts, nonce, body);
  var r = await post('/api/v1/cmd', body,
    { 'X-JR-Device': dev.id, 'X-JR-Ts': ts, 'X-JR-Nonce': nonce, 'X-JR-Sig': sig },
    // casa: il servizio risponde quando il menu è sulla lente, al più dopo 12 s
    cmd === 'casa' ? 15000 : 0);
  if (r.status === 401) {
    var tsErr = r.data && r.data.err === 'ts';
    // orologio: un solo nuovo tentativo con lo scarto corretto
    if (tsErr && !retried) return sendCmd(cmd, true, once);
    if (!tsErr) forgetKey();
    render();
  }
  return r;
}

function failText(r) {
  if (r.status === 401 && r.data && r.data.err === 'ts') return 'Orologio non allineato, riprova';
  if (r.status === 401) return 'Chiave non valida: abbina di nuovo';
  if (r.status === 400) return 'Comando non ancora attivo sul servizio';
  if (r.status === 429) return 'Troppe richieste, aspetta un momento';
  return 'Errore ' + r.status;
}

async function act(cmd) {
  if (busy || !dev) return;
  busy = true;
  var once = b64u(crypto.getRandomValues(new Uint8Array(16)));
  var mine = cmd === AUTO;
  var t0 = Date.now();
  markSet(LAST, { t: t0, cmd: cmd });
  if (mine) markSet(cmd, { t: t0, txt: '' });
  say(cmd === 'stop' ? 'Inviato' : 'Inviato, sveglio il telefono');
  var txt, ok = false, late = false;
  try {
    var r;
    try { r = await sendCmd(cmd, false, once); } catch (e) {
      // rete: stessa intenzione con firma e nonce nuovi, il telefono la riceve una volta
      say('Rete instabile, riprovo');
      await sleep(1000);
      // pagina rimasta ferma sotto la lente (menu Casa aperto a lungo): adesso lo riaprirebbe
      late = Date.now() - t0 > RETRY_MS;
      if (late) throw e;
      r = await sendCmd(cmd, false, once);
    }
    if (r.status === 200 && r.data) {
      if (r.data.state) state = r.data.state;
      ok = !!r.data.ok;
      txt = ok ? DONE[cmd] : (REASONS[cmd + ':' + r.data.reason] || REASONS[r.data.reason] || 'Errore');
    } else txt = failText(r);
  } catch (e) { txt = late ? 'Esito non ricevuto' : 'Rete non disponibile'; }
  say(txt);
  if (mine) markSet(cmd, { t: Date.now(), txt: txt });
  busy = false;
  holdUntil = Date.now() + 4000;
  fastUntil = Date.now() + 30000;
  render();
  schedule();
  armAway(ok ? CLOSE_MS : IDLE_MS, ok);
}

// Invio di AUTO negli ultimi AUTO_MS e nessun altro comando dopo. Stop e casa non si
// bloccano mai: ripeterli non fa danni (a menu aperto il telefono risponde solo ok)
function recentlySent() {
  if (AUTO === 'stop' || AUTO === 'casa') return null;
  var m = markGet(AUTO), age = m ? Date.now() - m.t : Infinity;
  if (!(age >= 0 && age < AUTO_MS)) return null;
  var last = markGet(LAST);
  if (last && last.cmd !== AUTO && last.t >= m.t) return null;
  return m;
}

// telefono in un turno o in una live per il servizio; null = non si sa
async function phoneBusy() {
  try {
    var r = await sendCmd('status', false);
    if (r.status !== 200 || !r.data) return null;
    if (r.data.state) state = r.data.state;
    var mode = r.data.state && r.data.state.mode;
    return mode === 'turn' || mode === 'live';
  } catch (e) { return null; }
}

// Web App a un'icona: comando all'apertura, salvo un invio recente (recentlySent) con il
// telefono occupato o stato ignoto. Senza esito (txt vuoto) blocca e basta.
async function autoRun() {
  if (!AUTO || !dev || needPair || busy) return false;
  var m = recentlySent();
  if (m && m.txt) {
    busy = true;
    var b;
    try { b = await phoneBusy(); } finally { busy = false; }
    if (!dev || needPair) { render(); return false; }
    if (b === false) m = null;
  }
  if (m) {
    var age = Date.now() - m.t;
    var s = Math.max(1, Math.round(age / 1000)) + ' s fa';
    say((m.txt ? m.txt + ', ' + s : 'Già inviato ' + s) + '. Riprova per mandarlo di nuovo');
    holdUntil = Date.now() + 6000;
    fastUntil = Date.now() + 30000;
    armAway(IDLE_MS, false);
    return false;
  }
  await act(AUTO);
  return true;
}

async function refresh() {
  if (!dev || needPair || polling) return;
  polling = true;
  try {
    var r = await sendCmd('status', false);
    var show = !busy && Date.now() > holdUntil;
    if (r.status === 200 && r.data) {
      if (r.data.state) state = r.data.state;
      if (show) say(r.data.ok ? describe(state) : (REASONS[r.data.reason] || 'Errore'));
    } else if (show || r.status === 401) say(failText(r));
  } catch (e) { if (!busy) say('Rete non disponibile'); }
  polling = false;
  render();
}

function schedule() {
  clearTimeout(timer);
  if (!dev || needPair || document.hidden || dark) return;
  timer = setTimeout(() => refresh().then(schedule), Date.now() < fastUntil ? 3000 : 15000);
}

async function loadDev() {
  dev = null;
  var j = null;
  try { j = JSON.parse(localStorage.getItem(DEV_KEY) || 'null'); } catch (e) { j = null; }
  if (!j || typeof j.device_id !== 'string' || typeof j.key !== 'string') return;
  dev = { id: j.device_id, key: await importKey(b64uDec(j.key)) };
}

async function pair() {
  if (busy) return;
  busy = true;
  var code = $('code');
  try {
    say('Abbinamento');
    var r = await post('/api/pair/start', '{}');
    if (r.status === 403) { say('Apri "Abbina telecomando" sul telefono, poi riprova'); return; }
    if (r.status === 409) { say('Abbinamento già in corso, riprova tra poco'); return; }
    if (r.status !== 200 || !r.data) { say(failText(r)); return; }
    var p = r.data;
    code.textContent = p.code.slice(0, 3) + ' ' + p.code.slice(3);
    code.hidden = false;
    say('Scrivi questo codice sul telefono e approva');
    var end = Date.now() + (p.ttl_s + 5) * 1000;
    while (Date.now() < end) {
      await sleep(2000);
      var q;
      try { q = await post('/api/pair/poll', JSON.stringify({ pair_id: p.pair_id, poll_secret: p.poll_secret })); }
      catch (e) { continue; }
      if (q.status === 429) continue;
      var st = q.data && q.data.status;
      if (st === 'pending') continue;
      if (st === 'approved') {
        localStorage.setItem(DEV_KEY, JSON.stringify({ device_id: q.data.device_id, key: q.data.key }));
        await loadDev();
        needPair = false;
        say('Abbinato');
      } else say(st === 'denied' ? 'Abbinamento negato' : 'Abbinamento scaduto');
      return;
    }
    say('Abbinamento scaduto');
  } catch (e) {
    say('Rete non disponibile');
  } finally {
    code.hidden = true;
    busy = false;
    render();
    if (dev && !needPair) {
      holdUntil = Date.now() + 3000;
      refresh().then(schedule);
      armAway(IDLE_MS, false);
    }
  }
}

async function init() {
  if (!window.crypto || !crypto.subtle) { say('Browser senza WebCrypto'); return; }
  ['ask', 'live', 'casa', 'stop'].forEach((c) => { if ($(c)) $(c).addEventListener('click', () => act(c)); });
  if ($('retry')) $('retry').addEventListener('click', () => act(AUTO));
  $('pair').addEventListener('click', pair);
  // Resume o ritorno dopo la lente: solo lo stato, mai un comando; nera resta nera
  document.addEventListener('visibilitychange', () => {
    if (document.hidden || dark) clearTimeout(timer);
    else refresh().then(schedule);
  });
  if (AUTO) {
    // fase di cattura: a pagina nera l'input riaccende e basta
    ['keydown', 'keyup', 'pointerdown', 'pointerup', 'click'].forEach((ev) => document.addEventListener(ev, onInput, true));
  }
  // ritorno dalla cache avanti/indietro: è una nuova apertura, con il marcatore
  if (AUTO && typeof window !== 'undefined' && window.addEventListener) {
    window.addEventListener('pageshow', (e) => {
      if (!e || !e.persisted) return;
      setDark(false);
      render();
      autoRun().then((sent) => { if (!sent) render(); schedule(); });
    });
  }
  try { loadSkew(); } catch (e) { skew = 0; }
  try { await loadDev(); } catch (e) { dev = null; }
  render();
  if (!dev) { say('Non abbinato: premi Abbina'); return; }
  if (AUTO) {
    if (!(await autoRun())) { render(); schedule(); }
    return;
  }
  say('Collegamento');
  await refresh();
  schedule();
}

if (typeof document !== 'undefined') init();
