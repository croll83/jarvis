# glasses-remote

Telecomando di Jarvis per il Meta Ray-Ban Display. Sugli occhiali c'è una Web App
"Jarvis" (icona nella griglia delle app) con pulsanti grandi: **Chiedi** (un turno
classico), **Live** (sessione live), **Stop**. Il pulsante arriva a questo servizio,
che sveglia l'app Android Jarvis (flavor `glasses`) sul telefono con un messaggio
Firebase Cloud Messaging (FCM) ad alta priorità. Il telefono risponde (ack) al servizio
in HTTP dentro Tailscale. Da lì l'app apre la sessione DAT e parla con orchestrator e
hub come sempre. Niente connessione persistente né servizio sempre acceso sul
telefono (TELECOMANDO.md, sezione 11).

L'orchestrator e l'hub non si toccano e restano privati: la superficie pubblica è
solo questo processo, con una lista chiusa di percorsi e di comandi.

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
| 5011 | solo cloudflared (loopback) | `GET /`, `/app.js`, `/style.css`, `/icon.svg`, `/.well-known/meta-wearables-manifest.json`; `POST /api/pair/start`, `/api/pair/poll`, `/api/v1/cmd` |
| 5012 | solo la tailnet (`tailscale serve --tcp`) | `/phone/*` in HTTP con `Authorization: Bearer <PHONE_TOKEN>` (vedi "Canale del telefono") |

| File | Contenuto |
|:-|:-|
| `glasses_remote/app.py` | configurazione, controllo dell'`Host`, intestazioni di sicurezza, statici con lista chiusa, handler dell'API |
| `glasses_remote/auth.py` | firma HMAC (`jr1`), finestra di 30 s, nonce monouso, limiti per IP e per dispositivo, blocco IP crescente, contatori degli avvisi |
| `glasses_remote/pairing.py` | finestra di abbinamento, codice di 6 cifre, consegna unica della chiave |
| `glasses_remote/phone.py` | canale del telefono: registrazione FCM, comandi con attesa dell'ack, stato, abbinamento, dispositivi, avvisi, prova |
| `glasses_remote/fcm.py` | invio FCM HTTP v1: JWT RS256 del service account, token OAuth in memoria rinnovato in background, errori, firma dei messaggi |
| `glasses_remote/store.py` | `data/devices.json` e `data/phone.json` (0600, scrittura atomica, lock condiviso con la CLI) |
| `glasses_remote/cli.py` | `list`, `revoke`, `disable`, `enable` |
| `web/` | la Web App (meno di 12 KB in tutto) |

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
- **Comandi chiusi:** `ask`, `live`, `stop`, `status`. Un comando vale 4 s
  sull'orologio del servizio (`exp`), il servizio aspetta l'ack 6 s (invio FCM
  compreso) e a un ack arrivato dopo risponde `{"keep":false}`: il telefono chiude il
  comando appena avviato, così un comando che la lente ha dato per fallito non lascia
  il microfono acceso. Nessuna coda. Si assume l'orologio di telefono e server
  allineato entro 1 s (NTP); il telefono rifiuta un `exp` più avanti di 15 s.
- **Messaggi FCM firmati.** Google vede solo il tipo, una parola di comando, un id
  casuale, un orario e una firma: niente testo, hostname o codici di abbinamento. La
  firma usa una chiave derivata da `PHONE_TOKEN`, che Google e il service account non
  conoscono: chi ruba il JSON del service account può solo mandare messaggi che il
  telefono scarta.
- **Limiti** (per IP, IPv6 per /64): 20 richieste al minuto su `pair/start` e `cmd`,
  40 al minuto su `pair/poll` (la pagina interroga ogni 2 s), 3 `pair/start` all'ora
  e 10 in tutto, contati solo a finestra aperta. Dopo 5 errori di autenticazione in
  10 minuti l'IP è bloccato per un'ora, poi 2, 4, fino a 24 ore. Una firma valida con
  l'orario fuori finestra (orologio degli occhiali sfasato) non conta come errore.
  Per dispositivo: un `ask`/`live` ogni 2 s, uno `status` al secondo; `stop` passa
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

**Cloudflare** (dal pannello):

1. Zero Trust, Networks, Tunnels, il tunnel già presente su CT 100, Public hostnames,
   Add: sottodominio dal nome neutro e poco indovinabile, tipo **HTTP**, URL
   **`127.0.0.1:5011`**. Meglio `127.0.0.1` di `localhost`: Docker pubblica la porta
   solo su IPv4 e `localhost` potrebbe risolversi prima in `::1`.
2. Security, WAF, Custom rules, azione **Block**:
   ```
   (http.host eq "<host>" and not (
     (http.request.method eq "GET" and http.request.uri.path in {"/" "/app.js" "/style.css" "/icon.svg" "/.well-known/meta-wearables-manifest.json"})
     or (http.request.method eq "POST" and http.request.uri.path in {"/api/pair/start" "/api/pair/poll" "/api/v1/cmd"})
   ))
   ```
3. Facoltativo: rate limiting sull'edge per `starts_with(http.request.uri.path, "/api/")`
   su quell'hostname. Il servizio ha comunque i suoi limiti.

**App Meta AI** (Developer Mode): Impostazioni app, Apps, Web Apps, Connect Web App,
URL `https://<host>/` con la barra finale. Dopo un aggiornamento della pagina: menu
universale degli occhiali, Restart.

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
`{"cmd":"ask"}`. Controlli in quest'ordine: limite per IP, dispositivo, firma (a tempo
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

`reason`:
- `no_phone`: nessuna registrazione FCM, oppure Google l'ha data per non valida
  (`UNREGISTERED`): la pagina dice "Apri Jarvis sul telefono";
- `push_failed`: credenziali FCM assenti o sbagliate, errore di Google;
- `phone_timeout`: nessun ack in 6 s;
- `tap_needed`: il telefono ha mostrato la notifica "Tocca per parlare";
- `mic_denied`: Android ha rifiutato il microfono e la notifica non si poteva mostrare;
- `notifications_off`: servirebbe la notifica "Tocca per parlare", ma le notifiche di
  Jarvis (o il canale "Comandi del telecomando") sono spente;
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
(senza: 401 `{"err":"auth"}`), corpi JSON di al massimo 2 KB.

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
| `POST /phone/test` | `{}` | `{"ok":true}` se Google ha accettato il messaggio `test`, altrimenti `{"ok":false,"err":"no_phone\|push_failed"}` |

`remote_on` (interruttore "Telecomando attivo" dell'app) e la registrazione stanno in
`data/phone.json` e sopravvivono ai riavvii del servizio. Con `remote_on` falso i
comandi rispondono `disabled` senza chiamare Google.

### Messaggi FCM (servizio -> telefono)

HTTP v1, `POST https://fcm.googleapis.com/v1/projects/<id>/messages:send`, solo
`data` (valori stringa), `android.restricted_package_name` `com.jarvis.voice`,
`direct_boot_ok` falso. La registrazione va nel campo `fid` (`FCM_TARGET_FIELD=token`
per il campo deprecato).

| `t` | Priorità, ttl | `data` | Sul telefono |
|:-|:-|:-|:-|
| `cmd` | alta, 10 s | `v`, `cmd` (`ask`, `live`, `stop`), `id` (nonce della pagina), `exp` (ms epoch, ora + 4 s), `sig` | controllo di firma, `exp` e id già visti, poi il comando e l'ack |
| `pair` | alta, 120 s | `v`, `id` = `pair_id`, `exp`, `sig` | notifica "Richiesta di abbinamento"; i dettagli da `GET /phone/pair/pending` |
| `alert` | normale, 24 h, `collapse_key` `alert_<kind>` | `v`, `kind` (`bad_sig`, `pair_attempt`, `ip_blocked`), `n`, `id`, `exp`, `sig` | notifica di riepilogo a bassa importanza |
| `test` | alta, 10 s | `v`, `id`, `exp`, `sig` | notifica "Telecomando: prova riuscita" e ack (risposta `keep:false`) |

Firma (vettore in `tests/push_vector.json`):

```
K_push = HMAC-SHA256(key = PHONE_TOKEN in UTF-8, msg = "jr-push-v1")
sig    = base64url senza padding di HMAC-SHA256(K_push, "jrp1\n" + t + "\n" + a + "\n" + id + "\n" + exp)
a      = cmd per "cmd", kind per "alert", stringa vuota per "pair" e "test"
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
