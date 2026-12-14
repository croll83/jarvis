// Solo pagina principale. sendCmd firma anche il parametro Companion.
(function () {
  const open = $('companion'), menu = open.parentNode, key = 'companion.launch';
  const pad = document.createElement('div');
  pad.id = 'pad';
  pad.hidden = true;
  menu.after(pad);
  let digits = '', sending = false;
  function finish(msg) {
    holdUntil = Date.now() + 6000;
    say(msg);
    busy = false;
    pad.hidden = true;
    menu.hidden = false;
    open.focus();
  }
  function keyboard() {
    menu.hidden = true;
    pad.hidden = false;
    digits = '';
    say('Codice da Companion sul telefono');
    pad.firstChild.focus();
  }
  async function launch(pin) {
    if (sending) return;
    sending = true;
    say('Connessione a Companion…');
    try {
      let token = localStorage.getItem(key);
      if (pin) {
        const pair = await sendCmd({ pair: pin });
        if (pair.status !== 200) return finish(failText(pair));
        if (pair.data.status !== 200) {
          digits = '';
          return say('Codice non valido o scaduto');
        }
        token = pair.data.token;
        localStorage.setItem(key, token);
      }
      if (!token) return keyboard();
      const r = await sendCmd({ open: token });
      if (r.status !== 200) return finish(failText(r));
      if (r.data.status === 401) {
        localStorage.removeItem(key);
        return keyboard();
      }
      finish(r.data.status === 202 ? 'Companion richiesto' : 'Riprova tra poco');
    } catch (e) { finish('Companion non raggiungibile'); }
    finally { sending = false; }
  }
  for (const k of '123456789←0✓') {
    const b = document.createElement('button');
    b.textContent = k;
    b.onclick = () => {
      if (sending) return;
      if (k === '✓') return digits.length === 8 ? launch(digits) : say('Inserisci 8 cifre');
      if (k === '←' && !digits) return finish('Jarvis');
      digits = k === '←' ? digits.slice(0, -1) : (digits + k).slice(0, 8);
      say(digits.padEnd(8, '·'));
    };
    pad.append(b);
  }
  open.onclick = () => {
    if (busy) return;
    if (!dev || needPair) return say('Prima abbina Jarvis');
    busy = true;
    launch();
  };
})();
