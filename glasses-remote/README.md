# glasses-remote

Telecomando di Jarvis per il Meta Ray-Ban Display. Sugli occhiali c'è una Web App
"Jarvis" (icona nella griglia delle app) con pulsanti grandi: **Chiedi** (un turno
classico), **Live** (sessione live), **Casa** (il menu della casa sulla lente, senza
microfono), **Stop**. Il pulsante arriva a questo servizio,
che sveglia l'app Android Jarvis (flavor `glasses`) sul telefono con un messaggio
Firebase Cloud Messaging (FCM) ad alta priorità. Il telefono risponde (ack) al servizio
in HTTP dentro Tailscale. Da lì l'app apre la sessione DAT e parla con orchestrator e
hub come sempre. Niente connessione persistente né servizio sempre acceso sul
telefono (TELECOMANDO.md, sezione 11).

Accanto alla pagina con i pulsanti ci sono quattro Web App a un'icona, una per azione
(`/chiedi/`, `/live/`, `/casa/`, `/stop/`, GESTI-ATTIVAZIONE.md 1.3): ognuna ha il suo manifest e
la sua icona nella griglia e manda il comando appena si apre (vedi "Web App a
un'icona").

L'orchestrator e l'hub non si toccano e restano privati: la superficie pubblica è
solo questo processo, con una lista chiusa di percorsi e di comandi.

Lo stesso servizio porta anche **"mostra sugli occhiali"** fuori dalla live
(DESIGN-fase3-4.md, sezione 5): l'orchestrator chiama `POST /svc/show` su
`127.0.0.1:5013`, il servizio sveglia il telefono con un FCM `show` senza contenuto, il
telefono scarica il contenuto in tailnet, lo mostra sulla lente e risponde con un ack
(vedi "Mostra sugli occhiali").

## Come è fatto

```
occhiali (Web App)  --HTTPS-->  Cloudflare  --tunnel-->  127.0.0.1:5011  glasses-remote
                                                                              |
                         Google FCM  <--HTTPS (HTTP v1, service account)------+
                              |                                               |
                              v                                               |
telefono (app Jarvis)  --HTTP in Tailscale (Bearer)-->  tailscale serve :5012 -> 127.0.0.1:5012
```

Un solo processo aiohttp, due porte:

| Porta | Chi la raggiunge | Cosa serve |
|:-|:-|:-|
| 5011 | solo cloudflared (loopback) | `GET /`, `/app.js`, `/style.css`, `/icon.svg`, `/.well-known/meta-wearables-manifest.json` e, per ogni cartella `chiedi`, `live`, `casa`, `stop`, `/<cartella>/`, `/<cartella>/icon.svg`, `/<cartella>/.well-known/meta-wearables-manifest.json`; `POST /api/pair/start`, `/api/pair/poll`, `/api/v1/cmd` |
| 5012 | solo la tailnet (`tailscale serve --tcp`) | `/phone/*` in HTTP con `Authorization: Bearer <PHONE_TOKEN>` (vedi "Canale del telefono") |
| 5013 | solo l'orchestrator (loopback, rete dell'host); aperta solo con `SHOW_TOKEN` | `POST /svc/show` con `Authorization: Bearer <SHOW_TOKEN>` (vedi "Mostra sugli occhiali") |

| File | Contenuto |
|:-|:-|
| `glasses_remote/app.py` | configurazione, controllo dell'`Host`, intestazioni di sicurezza, statici con lista chiusa, handler dell'API |
| `glasses_remote/auth.py` | firma HMAC (`jr1`), finestra di 30 s, nonce monouso, limiti per IP e per dispositivo, blocco IP crescente, contatori degli avvisi |
| `glasses_remote/pairing.py` | finestra di abbinamento, codice di 6 cifre, consegna unica della chiave |
| `glasses_remote/phone.py` | canale del telefono: registrazione FCM, comandi con attesa dell'ack, stato, abbinamento, dispositivi, avvisi, prova |
| `glasses_remote/show.py` | "mostra sugli occhiali": validazione di `LensContent` v1, contenuti in attesa (60 s in memoria), invio FCM `show` con attesa dell'ack, app `/svc` |
| `glasses_remote/fcm.py` | invio FCM HTTP v1: JWT RS256 del service account, token OAuth in memoria rinnovato in background, errori, firma dei messaggi |
| `glasses_remote/store.py` | `data/devices.json` e `data/phone.json` (0600, scrittura atomica, lock condiviso con la CLI) |
| `glasses_remote/cli.py` | `list`, `revoke`, `disable`, `enable` |
| `web/` | la Web App con i pulsanti e, in `chiedi/`, `live/`, `casa/`, `stop/`, le Web App a un'icona (stesso `app.js` e `style.css`; meno di 20 KB per apertura). Le pagine caricano `/app.js?v=<versione>`: Cloudflare tiene `/app.js` in cache per ore (`max-age=14400` visto il 13/12) con la query nella chiave, quindi a ogni modifica di `app.js` si cambia `?v=` in tutte e cinque le pagine (un test controlla che sia uguale ovunque) |

## Sicurezza in breve

- **Nessun segreto nell'URL né nel repo.** Hostname, token e chiavi stanno nel `.env`
  e in `data/` sul server.
- **Abbinamento.** Si apre dal telefono ("Abbina telecomando", finestra di 5 minuti).
  A finestra chiusa `pair/start` risponde sempre 403. Gli occhiali mostrano un codice
  di 6 cifre che il telefono non mostra: Marco lo scrive sul telefono (due codici
  sbagliati negano la richiesta) e approva con l'impronta. Così una richiesta altrui
  che occupa il posto non si approva per distrazione. La chiave (256 bit) viene
  consegnata una sola volta e la finestra si chiude.
- **Ogni comando è firmato.** HMAC-SHA256 su
  `"jr1\nPOST\n/api/v1/cmd\n" + ts + "\n" + nonce + "\n" + hex(SHA-256(corpo))`, con
  orario entro 30 s e nonce di 16 byte mai visto. La chiave non viaggia più dopo
  l'abbinamento: Cloudflare vede solo firme monouso.
- **Una sola esecuzione per intenzione.** Il corpo può portare `once` (16 byte
  base64url, scelto dalla pagina a ogni apertura o tocco): un secondo comando dello
  stesso dispositivo con lo stesso `once` entro 120 s, sempre con firma e nonce nuovi,
  non arriva al telefono e riceve l'esito del primo (`"dup":true`).
- **Comandi chiusi:** `ask`, `live`, `casa`, `stop`, `status`. Un comando vale 4 s
  sull'orologio del servizio (`exp`), il servizio aspetta l'ack 6 s (invio FCM
  compreso) e a un ack arrivato dopo risponde `{"keep":false}`: il telefono chiude il
  comando appena avviato, così un comando che la lente ha dato per fallito non lascia
  il microfono acceso. Nessuna coda. Si assume l'orologio di telefono e server
  allineato entro 1 s (NTP); il telefono rifiuta un `exp` più avanti di 15 s.
- **`casa`** apre il menu Casa sulla lente (app 0.10.2): mai il microfono, mai `busy` (con
  un turno, una live o la navigazione si apre sopra). L'ack positivo arriva quando il menu è
  davvero sulla lente, quindi il servizio lo aspetta 12 s invece di 6; il telefono rinuncia 6 s
  dopo `exp`, toglie il menu e manda il motivo. Un ack in ritardo non chiude il menu: non c'è
  un microfono acceso e Marco lo vede. Non cambia `mode`.
- **Messaggi FCM firmati.** Google vede solo il tipo, una parola di comando, un id
  casuale, un orario e una firma: niente testo, hostname o codici di abbinamento. La
  firma usa una chiave derivata da `PHONE_TOKEN`, che Google e il service account non
  conoscono: chi ruba il JSON del service account può solo mandare messaggi che il
  telefono scarta.
- **Limiti** (per IP, IPv6 per /64): 20 richieste al minuto su `pair/start` e `cmd`,
  40 al minuto su `pair/poll` (la pagina interroga ogni 2 s), 8 `pair/start` all'ora
  e 10 in tutto, contati solo a finestra aperta. 8 per IP perché ogni Web App a
  un'icona può avere lo storage suo e chiedere il suo abbinamento: 5 icone (`/`,
  `/chiedi/`, `/live/`, `/casa/`, `/stop/`), con qualche tentativo sbagliato. Dopo 5 errori di autenticazione in
  10 minuti l'IP è bloccato per un'ora, poi 2, 4, fino a 24 ore. Una firma valida con
  l'orario fuori finestra (orologio degli occhiali sfasato) non conta come errore.
  Per dispositivo: un `ask`/`live`/`casa` ogni 2 s, uno `status` al secondo; `stop` passa
  sempre, anche a telecomando spento e subito dopo un `ask`. Se il telefono ha detto
  per ultimo di essere a riposo (`mode` `idle`) lo `stop` risponde `stopped` senza
  messaggio FCM; altrimenti ha un suo limite di uno ogni 2 s. Nessun blocco per
  dispositivo, così nessuno può bloccare Marco mandando firme sbagliate col suo id.
- **Avvisi** sul telefono (FCM a priorità normale) per errori di firma, tentativi di
  abbinamento e IP bloccati, al massimo uno per tipo ogni 5 minuti.
- **Segreti sul server:** `.env` (`PHONE_TOKEN`) e `secrets/fcm-sa.json` (service
  account FCM, solo ruolo "Firebase Cloud Messaging API Admin"), entrambi 0600, fuori
  dal repo (`.gitignore`). Il JSON entra nel container in sola lettura.
- **Interruttori:** "Telecomando attivo" nell'app, `REMOTE_ENABLED=0` nel `.env`,
  `cli disable`, revoca del singolo dispositivo, rimozione dell'hostname dal tunnel.
- **Mostra sugli occhiali:** la porta 5013 è pubblicata solo su `127.0.0.1` e vuole un
  token suo (`SHOW_TOKEN`, diverso da `PHONE_TOKEN`), confrontato a tempo costante.
  Nessuna regola WAF: la porta non passa dal tunnel. Il contenuto non va mai a Google
  (FCM con solo id, orario e firma), resta in memoria al più 60 s e si cancella al
  primo ack. Nei log solo tipo, titolo accorciato a 30 caratteri e dimensioni. Al più
  10 invii al minuto. Immagini solo JPEG o PNG, al più 256000 byte, magic byte
  controllati.
- Intestazioni: CSP rigida (`default-src 'self'`, niente script esterni), `no-referrer`,
  `nosniff`, `frame-ancestors 'none'`; `Cache-Control: no-store` sull'API.

## Prove in locale

```bash
cd glasses-remote
uv venv ~/.cache/glasses-remote-venv -p 3.12
uv pip install -p ~/.cache/glasses-remote-venv/bin/python -r requirements-dev.txt
~/.cache/glasses-remote-venv/bin/python -m pytest -q
```

I test coprono firma, nonce, orario, host, finestra chiusa, consegna unica della
chiave, revoca, limiti e blocco IP, e il percorso FCM con un server finto
(`tests/conftest.py`, `FakeFcm`): JWT del service account verificato con la chiave
pubblica, token in cache, formato del messaggio, ack, `phone_timeout` con ack in
ritardo (`keep:false`), `UNREGISTERED`, `INVALID_ARGUMENT`, 403, 429, 503 con un nuovo
tentativo, timeout, credenziali assenti, endpoint `/phone/*` con e senza Bearer.
`tests/test_action_apps.py` copre le Web App a un'icona (pagine, manifest e icone
risolti come fa il Display, file di `web/` tutti in lista, espressione WAF di questo
README uguale alla lista dei GET) e `once`; `tests/js_auto.mjs` il comportamento della
pagina (un comando all'apertura, ricarica e Resume senza secondo invio, stesso `once`
dopo un errore di rete, Riprova, ripiego su `sessionStorage`, uscita dopo l'esito).
Vettori condivisi: `tests/hmac_vector.json` (firma della pagina; `tests/js_vector.mjs`
controlla che `web/app.js` firmi come `auth.py`, serve `node`, altrimenti il test
viene saltato) e `tests/push_vector.json` (firma dei messaggi FCM, da usare anche nei
test Kotlin di `RemotePush`).

Avvio a mano, con la pagina su `http://localhost:5011/` (localhost è un contesto
sicuro, quindi WebCrypto funziona anche senza HTTPS):

```bash
PUBLIC_HOST=localhost PUBLIC_ORIGIN=http://localhost:5011 \
PHONE_TOKEN=$(openssl rand -hex 32) DATA_DIR=/tmp/gr-data \
~/.cache/glasses-remote-venv/bin/python -m glasses_remote
```

Senza `FCM_CREDENTIALS` il servizio parte lo stesso e i comandi rispondono
`push_failed`. Senza registrazione del telefono la pagina dice "Apri Jarvis sul
telefono" e "Abbina" risponde che la finestra è chiusa. Per simulare il telefono
bastano due `curl`:

```bash
T=<token>
curl -s -H "Authorization: Bearer $T" -d '{"fid":"cZ1yGkX4Tg2Wb3hD5nQ7pL","app":"prova"}' http://127.0.0.1:5012/phone/fcm-token
curl -s -H "Authorization: Bearer $T" -d '{"open":true}' http://127.0.0.1:5012/phone/pair/window
curl -s -H "Authorization: Bearer $T" http://127.0.0.1:5012/phone/pair/pending
```

## Deploy su CT 100

Il deploy e la configurazione Cloudflare li fa Marco, oppure vengono fatti solo dopo
il suo via libera esplicito.

1. Copiare la cartella in `/opt/glasses-remote`.
2. `cp .env.example .env && chmod 600 .env`, poi compilare `PUBLIC_HOST`,
   `PHONE_TOKEN=$(openssl rand -hex 32)` e `REMOTE_ENABLED=1`. `FCM_CREDENTIALS`
   resta `/run/secrets/fcm-sa.json`.
3. `mkdir -p data && sudo chown 10011:10011 data && sudo chmod 700 data` (il container
   gira come utente 10011, con filesystem in sola lettura tranne `data/`).
   Service account FCM (creato da Marco, TELECOMANDO.md 11.10), copiato senza passare
   da chat o repo:
   ```bash
   sudo install -d -m 700 -o 10011 -g 10011 /opt/glasses-remote/secrets
   sudo install -m 600 -o 10011 -g 10011 /tmp/fcm-sa.json /opt/glasses-remote/secrets/fcm-sa.json && rm /tmp/fcm-sa.json
   ```
   Il container deve raggiungere `oauth2.googleapis.com` e `fcm.googleapis.com` in
   HTTPS. All'avvio il log deve dire `fcm: token OAuth ottenuto`.
4. `docker compose up -d --build`, poi `docker compose ps` (healthcheck) e
   `curl -s -H "Host: <host>" http://127.0.0.1:5011/ | head -3`.
5. `tailscale serve --bg --tcp 5012 tcp://127.0.0.1:5012`. Se le ACL Tailscale sono
   restrittive, permettere il telefono verso CT 100 porta 5012.
6. Facoltativo, "mostra sugli occhiali": `SHOW_TOKEN` nel `.env`, generato sul server
   senza stamparlo:
   ```bash
   grep -q '^SHOW_TOKEN=.' .env || { sed -i '/^SHOW_TOKEN=/d' .env; printf 'SHOW_TOKEN=%s\n' "$(openssl rand -hex 32)" >> .env; }
   ```
   poi `docker compose up -d --build`. Nel log: `mostra sugli occhiali: /svc/show su
   0.0.0.0:5013`. Lo stesso valore va in `GLASSES_SHOW_TOKEN` nel `.env`
   dell'orchestrator (TELECOMANDO.md 11.14). Prova senza token, deve rispondere 401:
   `curl -s -o /dev/null -w '%{http_code}\n' -X POST http://127.0.0.1:5013/svc/show`.
   Mai `tailscale serve` né tunnel sulla 5013. Per spegnere: `SHOW_TOKEN=` vuoto e
   `docker compose up -d`.

**Cloudflare** (dal pannello):

1. Zero Trust, Networks, Tunnels, il tunnel già presente su CT 100, Public hostnames,
   Add: sottodominio dal nome neutro e poco indovinabile, tipo **HTTP**, URL
   **`127.0.0.1:5011`**. Meglio `127.0.0.1` di `localhost`: Docker pubblica la porta
   solo su IPv4 e `localhost` potrebbe risolversi prima in `::1`.
2. Security, WAF, Custom rules, azione **Block**:
   ```
   (http.host eq "<host>" and not (
     (http.request.method eq "GET" and http.request.uri.path in {"/" "/app.js" "/style.css" "/icon.svg" "/.well-known/meta-wearables-manifest.json"
       "/chiedi/" "/chiedi/icon.svg" "/chiedi/.well-known/meta-wearables-manifest.json"
       "/live/" "/live/icon.svg" "/live/.well-known/meta-wearables-manifest.json"
       "/casa/" "/casa/icon.svg" "/casa/.well-known/meta-wearables-manifest.json"
       "/stop/" "/stop/icon.svg" "/stop/.well-known/meta-wearables-manifest.json"})
     or (http.request.method eq "POST" and http.request.uri.path in {"/api/pair/start" "/api/pair/poll" "/api/v1/cmd"})
   ))
   ```
   Il test `test_readme_waf_allowlist_matches_static_files` controlla che questa lista
   coincida con quella del servizio: se cambia una, va cambiata l'altra (e la regola su
   Cloudflare). La regola guarda metodo e percorso (`uri.path`, senza la query): cambiare
   `?v=` di `app.js` non la tocca. La riga `/casa/` serve solo all'icona "Jarvis Casa", che è
   facoltativa: con la regola di prima quell'icona riceve 403, il pulsante Casa della pagina
   principale funziona lo stesso (stessa pagina, stesso `POST /api/v1/cmd`).
3. Facoltativo: rate limiting sull'edge per `starts_with(http.request.uri.path, "/api/")`
   su quell'hostname. Il servizio ha comunque i suoi limiti.

**App Meta AI** (Developer Mode): Impostazioni app, Apps, Web Apps, Connect Web App,
URL `https://<host>/` con la barra finale. Dopo un aggiornamento della pagina: menu
universale degli occhiali, Restart. Le Web App a un'icona si aggiungono allo stesso
modo, una per URL, sempre con la barra finale: `https://<host>/chiedi/`,
`https://<host>/live/`, `https://<host>/casa/`, `https://<host>/stop/` (oppure con il link
`fb-viewapp://web_app_deep_link?appName=...&appUrl=...`). Poi si fissano in cima alla
griglia.

## Web App a un'icona

Ogni cartella è una Web App indipendente: il Display cerca il manifest in
`.well-known/` accanto alla cartella dell'URL di lancio, e l'icona `../icon.svg` si
risolve in `/<cartella>/icon.svg`. Nomi: "Jarvis Chiedi", "Jarvis Live", "Jarvis Casa",
"Jarvis Stop". La pagina ha `<body data-cmd="ask|live|casa|stop">`, carica `/app.js` e `/style.css` della
radice e mostra solo lo stato, **Riprova** (manda di nuovo il comando), **Stop** se è
in corso un turno o una live (non nella Web App Stop) e **Abbina** senza chiave.

Quando manda il comando:
- **all'apertura** (caricamento, anche dopo Restart) e al ritorno dalla cache
  avanti/indietro (`pageshow` con `persisted`), **salvo** un invio dello stesso comando
  negli ultimi 20 s senza un altro comando dopo, con il telefono ancora occupato o in uno
  stato che non si conosce: allora dice "Live avviata, 5 s fa. Riprova per mandarlo di
  nuovo". Con l'esito di quell'invio già arrivato la pagina legge prima lo stato
  (`status`, senza svegliare il telefono): se il servizio dice `mode: idle` (turno o live
  finiti, anche con lo Stop di un'altra icona) manda il comando nuovo. Un invio rimasto
  senza esito (pagina chiusa durante l'invio) blocca sempre, senza leggere lo stato.
  Live, Stop e di nuovo Live entro 20 s mandano tutti e tre; le Web App Stop e Casa mandano
  sempre (si possono ripetere senza danni: a menu aperto il telefono risponde solo ok);
- **mai** su Resume o quando la pagina torna visibile (`visibilitychange`): lì aggiorna
  solo lo stato. Il ritorno in primo piano non si distingue dal ritorno dopo la sessione
  della lente, e una live non voluta è peggio di un tocco su Riprova (che ha già il
  fuoco).

Contro i doppi invii, due livelli:
1. **Marcatore** `jr.auto.<cmd>` (`{"t":<ms>,"txt":"<esito>"}`) scritto prima dell'invio
   e aggiornato con l'esito, in `localStorage` e in `sessionStorage` (se `localStorage`
   è pieno o negato), e in memoria; vale il più recente. `jr.auto.last`
   (`{"t":<ms>,"cmd":"<cmd>"}`) ricorda l'ultimo comando mandato da qualunque pagina: un
   marcatore più vecchio di un comando diverso non blocca.
   Isolato per Web App (vedi sotto), questo controllo non vede i comandi delle altre icone:
   per questo, con l'esito già noto, decide lo stato del telefono (`mode`), che il
   telefono manda al servizio a ogni cambio (al più uno al secondo) e che il servizio
   aggiorna già all'ack (`turn` o `live`).
2. **`once` sul servizio**: la pagina sceglie un `once` per ogni intenzione. Dopo un
   errore di rete ripete la richiesta una volta, dopo 1 s, con lo stesso `once` e firma
   e nonce nuovi; se la prima era arrivata, il servizio risponde con il suo esito senza
   un secondo messaggio al telefono. Riprova è un'intenzione nuova (`once` nuovo). Oltre
   20 s dall'invio non si ripete più: la pagina può restare ferma sotto la sessione della
   lente, e al ritorno riaprirebbe un menu o una live già chiusi: dice "Esito non ricevuto".

**Uscita dopo l'esito (0.6.3).** Una Web App a un'icona non serve più dopo l'invio, e
restava sulla lente finché Marco non la chiudeva a mano (Back due volte: menu del
sistema, poi uscita). Ora:
- **esito positivo** (`ok: true`: "Parla pure", "Live avviata", "Casa aperta", "Fermato"): il testo
  resta 1,5 s, poi la pagina chiama `window.close()` e diventa nera (`#app` nascosto,
  polling fermo). Il display è additivo: il nero non emette luce, quindi la lente resta
  spenta anche se l'host ignora la chiusura;
- **ogni altro esito** (errore, "già inviato N s fa", stato dopo un abbinamento): il
  testo resta leggibile, e la pagina diventa nera dopo 20 s senza input. Nessuna
  `window.close()`: Riprova o Stop restano a un tocco;
- **pagina nera**: Resume e `visibilitychange` la lasciano nera e non interrogano il
  servizio (non si distingue il ritorno dopo la sessione della lente). Il primo input
  (swipe o tocco: `keydown`, `pointerdown`, `click`, in fase di cattura) la riaccende
  con lo stato aggiornato e i pulsanti, senza comandi; dopo 20 s senza input torna nera;
- mai durante un invio o un abbinamento, mai senza chiave (serve **Abbina**);
- `?resta` nell'URL (prove dal PC) lascia la pagina sempre accesa: Chrome chiude
  davvero una scheda con una sola voce di storia.

Le doc Meta Web Apps v1.1 (indice `llms.txt` di wearables.developer.meta.com, guide
Input and navigation, Test, Display and layout, e la ricerca del Wearables Developer MCP
Server) non hanno un'API per uscire né citano `window.close()`. Back è del sistema:
con storia fa `history.back()`, senza storia apre il menu di navigazione del sistema e
un secondo Back esce (è il doppio pizzico di Marco). Il menu universale (tocco centrale)
ha solo Restart, Resume e Permissions. `window.close()` in Chromium è concessa a una
finestra con una sola voce di storia, il caso delle Web App; se l'host la inoltra
(WebView `onCloseWindow`) l'app si chiude davvero, altrimenti resta la pagina nera.
Prova del 13/12 (0.6.3): dopo l'esito la Web App resta in primo piano, nera, e servono
comunque i due Back, quindi l'host non inoltra la chiusura (conferma definitiva con lo
Stop a riposo, senza la lente DAT sopra). La chiamata resta perché è innocua. Nessun
altro modo di uscire: storia, `location.replace()`, schemi e `intent://`, manifest e
SDK DAT del telefono non portano alla home (ricerca del 13/12, WEBAPP-USCITA.md). Per
restare sulla home si avvia Jarvis dal telefono o dall'orologio; dalla Web App si fanno
i due Back appena compare l'esito.

**Chiave per Web App.** `localStorage` sarebbe per origine, ma il runtime del Display
lo isola per singola Web App (visto da Marco il 13/12): `/`, `/chiedi/`, `/live/`,
`/casa/` e `/stop/` hanno ognuna la sua chiave (`jr.dev`) e il suo abbinamento, e sono
dispositivi separati nella lista del telefono, revocabili uno per uno. Per questo il limite è
di 8 `pair/start` all'ora per IP. Isolato anche il marcatore: il blocco dei 20 s di
un'icona non vede i comandi delle altre, quindi, con l'esito già noto, vale solo se il
telefono risulta ancora in un turno o in una live (Chiedi riaperta subito dopo un turno
breve, o Chiedi, Stop, Chiedi, mandano il comando). Lo Stop manda sempre.

## Operazioni

```bash
docker compose exec glasses-remote python -m glasses_remote.cli list
docker compose exec glasses-remote python -m glasses_remote.cli revoke <device_id>
docker compose exec glasses-remote python -m glasses_remote.cli disable   # o enable
docker compose logs -f --tail 100
```

`list` mostra anche la registrazione FCM del telefono (`data/phone.json`).
Il servizio vede subito le modifiche della CLI (rilegge `devices.json` quando cambia).
Le chiavi non vengono mai stampate. Il log di accesso riporta l'IP reale
(`CF-Connecting-IP`), il percorso e il codice di risposta, mai firme o chiavi.

## Protocollo

### Comando firmato (`POST /api/v1/cmd`)

Intestazioni `X-JR-Device` (22 caratteri base64url), `X-JR-Ts` (millisecondi epoch),
`X-JR-Nonce` (16 byte, base64url), `X-JR-Sig` (base64url senza padding), corpo
`{"cmd":"ask"}` oppure `{"cmd":"ask","once":"<16 byte base64url>"}` (`once` vale per
`ask`, `live`, `casa`, `stop`, non per `status`; altri campi danno 400). Controlli in
quest'ordine: limite per IP, dispositivo, firma (a tempo
costante), orario, nonce, poi (tranne `stop`) telecomando acceso e limite per
dispositivo. Ogni errore di autenticazione risponde 401 `{"err":"auth"}` senza
dettagli e conta per il blocco dell'IP; la pagina allora dimentica la chiave e mostra
"Abbina". Solo con una firma valida e l'orario fuori dai 30 s (o precedente all'avvio
del servizio, perché la cache dei nonce riparte vuota) la risposta è 401
`{"err":"ts","now":<ms>}`, che non conta: la pagina corregge lo scarto, lo ricorda in
`localStorage` e riprova una volta. Lo scarto si ricava anche dall'intestazione `Date`.

```json
{"ok":true,"result":"started","state":{"phone":"registered","remote_on":true,"seen_s":3,"mode":"idle"}}
{"ok":false,"reason":"no_phone","state":{"phone":"none","remote_on":true}}
```

Con `once` già visto (stesso dispositivo, 120 s) la risposta è quella del primo comando
più `"dup":true` e lo stato aggiornato; se il primo è ancora in attesa dell'ack, la si
aspetta. Un `rate` non si ricorda: la stessa intenzione si può ripetere.

`reason`:
- `no_phone`: nessuna registrazione FCM, oppure Google l'ha data per non valida
  (`UNREGISTERED`): la pagina dice "Apri Jarvis sul telefono";
- `push_failed`: credenziali FCM assenti o sbagliate, errore di Google;
- `phone_timeout`: nessun ack in 6 s (12 s per `casa`);
- `tap_needed`: il telefono ha mostrato la notifica "Tocca per parlare";
- `mic_denied`: Android ha rifiutato il microfono e la notifica non si poteva mostrare;
- `notifications_off`: servirebbe la notifica "Tocca per parlare", ma le notifiche di
  Jarvis (o il canale "Comandi del telecomando") sono spente;
- `home_off`: "Casa sugli occhiali" è spenta nelle impostazioni dell'app (solo `casa`);
- `lens_failed`: la lente non si è aperta in tempo, di solito perché è occupata (solo `casa`);
- `unknown_cmd`: l'app non conosce il comando, va aggiornata (`casa` prima della 0.10.2). Al
  contrario, un servizio che non conosce `casa` risponde 400 senza svegliare il telefono;
- `glasses_disconnected`, `busy`, `disabled`, `rate`, `expired` (il telefono ha
  scartato un comando scaduto), `phone_error` (motivo sconosciuto dal telefono).

`status` non sveglia il telefono: `phone` (`registered` o `none`), `remote_on`,
`seen_s` (secondi dall'ultima richiesta del telefono), `mode` (`idle`, `turn`,
`live`; `idle` se l'ultimo `POST /phone/state` ha più di 30 s) e, se recenti,
`glasses` e `audio`. La pagina mostra "Inviato, sveglio il telefono" appena preme un
pulsante, poi l'esito dell'ack o il motivo.

### Abbinamento

- `POST /api/pair/start` con corpo `{}`: `{"pair_id","poll_secret","code","ttl_s":120}`,
  oppure 403 `closed`, 409 `busy` (c'è già una richiesta in sospeso), 429 `rate`.
- `POST /api/pair/poll` con `{"pair_id","poll_secret"}`: `pending`, `denied`,
  `expired`, oppure una sola volta `{"status":"approved","device_id","key"}`.

### Canale del telefono (`/phone/*`, porta 5012)

HTTP semplice dentro Tailscale, sempre con `Authorization: Bearer <PHONE_TOKEN>`
(senza: 401 `{"err":"auth"}`), corpi JSON di al massimo 2 KB (16 KB solo per
`/phone/diary`).

| Metodo e percorso | Corpo | Risposta |
|:-|:-|:-|
| `POST /phone/fcm-token` | `{"fid","app":"0.6.1-glasses","remote_on":true}` | `{"ok":true}`; l'ultimo telefono che si registra vince |
| `POST /phone/ack` | `{"id","ok":true,"result":"started\|stopped","prio":"high\|normal","lat_ms"}` o `{"id","ok":false,"reason"}` | `{"keep":true\|false}`: `false` se l'attesa è finita, il telefono chiude il comando |
| `POST /phone/state` | `{"mic","glasses","audio","mode","remote_on"}` | 204 (solo mentre il foreground service è acceso) |
| `POST /phone/config` | `{"remote_on":bool}` | `{"ok":true}` |
| `POST /phone/pair/window` | `{"open":bool}` | `{"ok":true}` (finestra di 5 minuti) |
| `GET /phone/pair/pending` | | `{"pair_id","code","ua","ip","exp"}` oppure 204 |
| `POST /phone/pair/approve` | `{"pair_id","name"}` | `{"ok":bool,"list":[...]}` |
| `POST /phone/pair/deny` | `{"pair_id"}` | `{"ok":bool}` |
| `GET /phone/devices` | | `{"list":[{"device_id","name","created","last_used"}]}` |
| `POST /phone/devices/revoke` | `{"device_id"}` | `{"list":[...]}` |
| `GET /phone/show/<id>` | | `{"id","content":LensContent}` oppure 404 `{"err":"gone"}` (scaduto, già confermato o sconosciuto) |
| `POST /phone/show/ack` | `{"id","ok":true,"result":"shown\|deferred\|done","lat_ms","prio","nav"?}` o `{"id","ok":false,"reason","nav"?}` | sempre `{"ok":true}`, anche in ritardo |
| `POST /phone/test` | `{}` | `{"ok":true}` se Google ha accettato il messaggio `test`, altrimenti `{"ok":false,"err":"no_phone\|push_failed"}` |
| `POST /phone/diary` | `{"v":1,"app","events":[{"t","seq","k","d"}]}` (vedi sotto) | `{"ok":true,"n","last_seq"}`, 400 `{"err":"bad_request","why"}`, 413 `too_large`, 429 `{"err":"rate","retry_s"}` |

`remote_on` (interruttore "Telecomando attivo" dell'app) e la registrazione stanno in
`data/phone.json` e sopravvivono ai riavvii del servizio. Con `remote_on` falso i
comandi rispondono `disabled` senza chiamare Google.

### Diario dell'app (`POST /phone/diary`)

Eventi brevi dell'app (canale delle invocazioni, `LaunchApp`, `sendSuccess`/`sendFailure`,
`RouteGuard`, rotta audio della live) per incrociare l'ora di una prova con quello che
l'app ha visto, senza adb (DIAGNOSI-066.md, sezione 7). Il servizio scrive solo una riga
di log per evento (logger `glasses_remote.diario`) e non tiene stato:

```
diario seq=7 k=voice_channel t=2026-12-14T17:30:29.772Z rit_s=5 app=0.6.7-glasses state="open" n=3 ok=true
```

`rit_s` sono i secondi fra l'evento e l'arrivo. Regole (`glasses_remote/diary.py`):

- corpo al massimo 16 KB, con esattamente `v` (1), `app` (`[A-Za-z0-9._+-]{1,40}`) ed
  `events` (da 1 a 50); ogni evento con `t` (epoch in ms, intero), `seq` (intero >= 0),
  `k` (`[a-z_]{1,24}`) e facoltativo `d`, piatto, al massimo 16 campi con chiavi
  `[a-z_]{1,24}` e valori stringa, numero o booleano (niente `null`, liste, oggetti);
- stringhe senza caratteri di controllo, tagliate a 120 caratteri; decimali a 3 cifre;
  coppie di decimali che sembrano coordinate e sequenze lunghe di lettere e cifre (token,
  FID) diventano `[redatto]`;
- chiavi di coordinate, segreti o trascrizioni (`lat`, `lon`, `lng`, `location`, `gps`,
  `token`, `secret`, `auth`, `fid`, `transcript`, `utterance`, `stt`, ... anche come parte
  separata da `_`) rifiutano il lotto; `lat_ms` (latenza) è ammesso;
- qualunque altra forma: 400 con `why` (`bad_shape`, `bad_version`, `bad_app`,
  `bad_events`, `too_many_events`, `bad_event`, `bad_time`, `bad_seq`, `bad_kind`,
  `bad_fields`, `bad_key`, `forbidden_key`, `bad_value`) e nessuna riga scritta. Il
  telefono scarta il lotto, ripeterlo non serve;
- al massimo 12 richieste al minuto e 600 eventi in 10 minuti: oltre, 429 con `retry_s` e
  il telefono tiene il lotto. Rifiuti e 429 lasciano al più un avviso al minuto.

L'app non deve mai mandare coordinate, token o testi detti dall'utente: i filtri del
servizio sono una seconda difesa, non la regola.

Leggere il diario: `docker logs glasses_remote 2>&1 | grep ' diario '`.

### Messaggi FCM (servizio -> telefono)

HTTP v1, `POST https://fcm.googleapis.com/v1/projects/<id>/messages:send`, solo
`data` (valori stringa), `android.restricted_package_name` `com.jarvis.voice`,
`direct_boot_ok` falso. La registrazione va nel campo `fid` (`FCM_TARGET_FIELD=token`
per il campo deprecato).

| `t` | Priorità, ttl | `data` | Sul telefono |
|:-|:-|:-|:-|
| `cmd` | alta, 10 s | `v`, `cmd` (`ask`, `live`, `casa`, `stop`), `id` (nonce della pagina), `exp` (ms epoch, ora + 4 s), `sig` | controllo di firma, `exp` e id già visti, poi il comando e l'ack |
| `pair` | alta, 120 s | `v`, `id` = `pair_id`, `exp`, `sig` | notifica "Richiesta di abbinamento"; i dettagli da `GET /phone/pair/pending` |
| `alert` | normale, 24 h, `collapse_key` `alert_<kind>` | `v`, `kind` (`bad_sig`, `pair_attempt`, `ip_blocked`), `n`, `id`, `exp`, `sig` | notifica di riepilogo a bassa importanza |
| `test` | alta, 10 s | `v`, `id`, `exp`, `sig` | notifica "Telecomando: prova riuscita" e ack (risposta `keep:false`) |
| `show` | alta, 20 s, senza `collapse_key` | `v`, `id` (16 byte casuali), `exp` (ora + 20 s), `sig` | scarica `GET /phone/show/<id>`, mostra sulla lente, `POST /phone/show/ack` |

Firma (vettore in `tests/push_vector.json`):

```
K_push = HMAC-SHA256(key = PHONE_TOKEN in UTF-8, msg = "jr-push-v1")
sig    = base64url senza padding di HMAC-SHA256(K_push, "jrp1\n" + t + "\n" + a + "\n" + id + "\n" + exp)
a      = cmd per "cmd", kind per "alert", stringa vuota per "pair", "test" e "show"
```

`n` degli avvisi non è firmato: è solo un contatore da mostrare.

Errori di Google: `UNREGISTERED` (404 con quell'`errorCode`) e `INVALID_ARGUMENT` sulla
registrazione cancellano la registrazione (`no_phone`); un 404 senza `UNREGISTERED`
(progetto o endpoint sbagliati), `INVALID_ARGUMENT` sul payload, 401, 403
(`SENDER_ID_MISMATCH`, `PERMISSION_DENIED`) e 429 danno `push_failed` con un ERROR nel
log; 500 e 503 (e i timeout di rete) hanno un solo nuovo tentativo dopo 300 ms, se
`exp` lo permette. Il token OAuth (JWT RS256 del service account, scope
`firebase.messaging`) si ottiene all'avvio e si rinnova in background 5 minuti prima
della scadenza.

### Mostra sugli occhiali (`POST /svc/show`, porta 5013)

Solo per l'orchestrator, su `127.0.0.1:5013`, con `Authorization: Bearer <SHOW_TOKEN>`
(senza o sbagliato: 401 `{"err":"auth"}`), corpo al più 512 KB (oltre: 413).

```json
{"content": {"v":1,"kind":"card","title":"Lista della spesa","body":"Latte, pane","icon":"spesa","ttl_s":20},
 "source": "hermes-marco:glasses-display"}
```

`LensContent` v1 (DESIGN-fase3-4.md 7.3): `v` sempre 1; `kind` `card`, `list` o
`text`; `title` 1-60 caratteri, obbligatorio per `card` e `list` (per `text` vale
"Jarvis"); `body` 1-1200 caratteri per `card` e `text`, vietato per `list`; `items` 1-10
voci di 1-80 caratteri, solo per `list`; `icon` tra `info`, `meteo`, `casa`,
`calendario`, `posto`, `auto`, `attenzione`, `ok`, `musica`, `cibo`, `spesa`, `persona`
(default `info`); `image` `{"mime":"image/jpeg"|"image/png","b64"}` solo per `card`, al
più 256000 byte decodificati con i magic byte giusti; `ttl_s` intero 5-120 (default 20).
Niente caratteri di controllo tranne `\n`, nessuna chiave sconosciuta: altrimenti 400
`{"err":"bad_request"}`. Oltre 10 invii al minuto: 429 `{"err":"rate"}`.

Risposta 200:

```json
{"delivered":true,"result":"shown","lat_ms":1840}
{"delivered":false,"reason":"not_worn"}
```

`reason` dal telefono: `disabled`, `expired`, `fetch_failed`, `bad_content`,
`glasses_disconnected`, `not_worn`, `folded`, `lens_failed`, `fgs_denied` (sconosciuto:
`phone_error`); dal servizio: `no_phone`, `push_failed`, `phone_timeout` (nessun ack in
12 s, invio FCM compreso). Il telefono rinuncia alla lente 10 s dopo aver ricevuto il
messaggio FCM, così di norma risponde prima; dopo `phone_timeout` il contenuto resta
scaricabile fino ai 60 s, e un telefono che riceve il messaggio molto in ritardo può ancora
mostrarlo (il suo ack riceve `{"ok":true}`). L'ack del telefono porta anche `prio` (come FCM
ha consegnato il messaggio) e `fcm_lat_ms`, che finiscono nel log.

#### Navigazione (`kind:"nav"`, dal 15/12/2026)

Hermes avvia la navigazione sugli occhiali con lo stesso canale (ai-glasses/DESIGN-nav-voce.md
3.3). Il contenuto ha solo `nav` e, facoltativo, `ttl_s` (TTL della lista, default 45 s
applicato dall'app); `title`, `body`, `items`, `icon` e `image` sono vietati, e `nav` è vietato
con gli altri `kind`:

```json
{"v":1,"kind":"nav","nav":{"op":"search","query":"farmacia","nearby":true,"open_now":true},"ttl_s":45}
```

| `op` | campi ammessi |
|:-|:-|
| `search` | `query` (1-120 caratteri, obbligatoria, nessun carattere di controllo), `mode`, `nearby`, `open_now` (booleani) |
| `choose` | `n` (1-4), `mode`, `pick` (`^[a-z0-9]{6}$`); almeno uno tra `n` e `mode` |
| `start` | `n`, `mode`, `pick` |
| `stop`, `status` | nessuno |

`mode` è `driving`, `walking` o `cycling`. Il telefono fa la ricerca Places prima di guardare
gli occhiali e risponde nell'ack con il blocco `nav` (esito, fase, risultati con nome,
indirizzo, distanza, mezzo, minuti stimati e `place_id`, mai coordinate). Il servizio lo
ripulisce (`clean_nav`: chiavi note, tipi controllati, stringhe tagliate a 80/120 caratteri,
al più 4 risultati validi, `place_id` con la sua regex; un blocco illeggibile si toglie senza
rifiutare l'ack) e lo restituisce:

```json
{"delivered":true,"result":"shown","lat_ms":2310,"nav":{"op":"search","status":"ok","stage":"list","lens":"shown","pick":"k3f9a2","results":[...]}}
{"delivered":false,"reason":"not_worn","nav":{"op":"search","status":"ok","stage":"none","lens":"none","results":[...]}}
{"delivered":false,"reason":"nav_failed","nav":{"op":"search","status":"no_location","stage":"none","lens":"none"}}
{"delivered":true,"result":"done","lat_ms":40,"nav":{"op":"status","status":"ok","stage":"none","lens":"none","state":{...}}}
```

`result` vale `shown` (lista, conferma o "Cambio destinazione?" sulla lente), `deferred` (in
coda dietro una manovra della navigazione in corso) o `done` (`start`, `stop`, `status`
eseguiti, senza lente). Motivo nuovo del telefono: `nav_failed` (`nav.status` diverso da `ok`).
Nei log solo `nav op=... query=<lunghezza>` per il contenuto e `op`, `status`, `stage`, `lens`
e numero di risultati per l'esito: mai la query, i nomi o gli indirizzi.
