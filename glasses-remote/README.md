# glasses-remote

Telecomando di Jarvis per il Meta Ray-Ban Display. Sugli occhiali c'è una Web App
"Jarvis" (icona nella griglia delle app) con pulsanti grandi: **Chiedi** (un turno
classico), **Live** (sessione live), **Stop**. Il pulsante arriva a questo servizio,
che lo passa all'app Android Jarvis (flavor `glasses`) sul telefono attraverso una
WebSocket persistente dentro Tailscale. Da lì l'app apre la sessione DAT e parla con
orchestrator e hub come sempre.

L'orchestrator e l'hub non si toccano e restano privati: la superficie pubblica è
solo questo processo, con una lista chiusa di percorsi e di comandi.

## Come è fatto

```
occhiali (Web App)  --HTTPS-->  Cloudflare  --tunnel-->  127.0.0.1:5011  glasses-remote
                                                                              |
telefono (app Jarvis)  --WS in Tailscale-->  tailscale serve :5012 -> 127.0.0.1:5012
```

Un solo processo aiohttp, due porte:

| Porta | Chi la raggiunge | Cosa serve |
|:-|:-|:-|
| 5011 | solo cloudflared (loopback) | `GET /`, `/app.js`, `/style.css`, `/icon.svg`, `/.well-known/meta-wearables-manifest.json`; `POST /api/pair/start`, `/api/pair/poll`, `/api/v1/cmd` |
| 5012 | solo la tailnet (`tailscale serve --tcp`) | WebSocket `GET /phone` con `Authorization: Bearer <PHONE_TOKEN>` |

| File | Contenuto |
|:-|:-|
| `glasses_remote/app.py` | configurazione, controllo dell'`Host`, intestazioni di sicurezza, statici con lista chiusa, handler dell'API |
| `glasses_remote/auth.py` | firma HMAC (`jr1`), finestra di 30 s, nonce monouso, limiti per IP e per dispositivo, blocco IP crescente, contatori degli avvisi |
| `glasses_remote/pairing.py` | finestra di abbinamento, codice di 6 cifre, consegna unica della chiave |
| `glasses_remote/phone.py` | WebSocket del telefono: stato, comandi con attesa dell'ack, abbinamento, dispositivi, avvisi |
| `glasses_remote/store.py` | `data/devices.json` (0600, scrittura atomica, lock condiviso con la CLI) |
| `glasses_remote/cli.py` | `list`, `revoke`, `disable`, `enable` |
| `web/` | la Web App (meno di 10 KB in tutto) |

## Sicurezza in breve

- **Nessun segreto nell'URL né nel repo.** Hostname, token e chiavi stanno nel `.env`
  e in `data/` sul server.
- **Abbinamento.** Si apre dal telefono ("Abbina telecomando", finestra di 5 minuti).
  A finestra chiusa `pair/start` risponde sempre 403. Gli occhiali mostrano un codice
  di 6 cifre, il telefono lo stesso: Marco li confronta e approva con l'impronta. La
  chiave (256 bit) viene consegnata una sola volta e la finestra si chiude.
- **Ogni comando è firmato.** HMAC-SHA256 su
  `"jr1\nPOST\n/api/v1/cmd\n" + ts + "\n" + nonce + "\n" + hex(SHA-256(corpo))`, con
  orario entro 30 s e nonce di 16 byte mai visto. La chiave non viaggia più dopo
  l'abbinamento: Cloudflare vede solo firme monouso.
- **Comandi chiusi:** `ask`, `live`, `stop`, `status`. Il telefono scarta i comandi
  più vecchi di 10 s; nessuna coda.
- **Limiti** (per IP, IPv6 per /64): 20 richieste al minuto su `pair/start` e `cmd`,
  40 al minuto su `pair/poll` (la pagina interroga ogni 2 s), 3 `pair/start` all'ora
  e 10 in tutto, contati solo a finestra aperta. Dopo 5 errori di autenticazione in
  10 minuti l'IP è bloccato per un'ora, poi 2, 4, fino a 24 ore. Per dispositivo: un
  `ask`/`live`/`stop` ogni 2 s, uno `status` al secondo. Nessun blocco per
  dispositivo, così nessuno può bloccare Marco mandando firme sbagliate col suo id.
- **Avvisi** sul telefono per errori di firma, tentativi di abbinamento e IP bloccati,
  al massimo uno per tipo ogni 5 minuti.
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
chiave, `phone_offline`, `phone_timeout`, revoca, limiti e blocco IP. Il file
`tests/hmac_vector.json` è un vettore di prova condiviso: `tests/js_vector.mjs`
controlla che `web/app.js` firmi esattamente come `auth.py` (serve `node`, altrimenti
il test viene saltato).

Avvio a mano, con la pagina su `http://localhost:5011/` (localhost è un contesto
sicuro, quindi WebCrypto funziona anche senza HTTPS):

```bash
PUBLIC_HOST=localhost PUBLIC_ORIGIN=http://localhost:5011 \
PHONE_TOKEN=$(openssl rand -hex 32) DATA_DIR=/tmp/gr-data \
~/.cache/glasses-remote-venv/bin/python -m glasses_remote
```

Senza telefono collegato la pagina dice "Telefono non pronto" e "Abbina" risponde
che la finestra è chiusa. Per simulare il telefono basta un client WebSocket su
`ws://127.0.0.1:5012/phone` con l'intestazione `Authorization: Bearer <token>` che
manda `{"t":"hello","v":1,"app":"prova"}` e `{"t":"pair_window","open":true}`.

## Deploy su CT 100

Il deploy e la configurazione Cloudflare li fa Marco, oppure vengono fatti solo dopo
il suo via libera esplicito.

1. Copiare la cartella in `/opt/glasses-remote`.
2. `cp .env.example .env && chmod 600 .env`, poi compilare `PUBLIC_HOST`,
   `PHONE_TOKEN=$(openssl rand -hex 32)` e `REMOTE_ENABLED=1`.
3. `mkdir -p data && sudo chown 10011:10011 data && sudo chmod 700 data` (il container
   gira come utente 10011, con filesystem in sola lettura tranne `data/`).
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

Il servizio vede subito le modifiche della CLI (rilegge `devices.json` quando cambia).
Le chiavi non vengono mai stampate. Il log di accesso riporta l'IP reale
(`CF-Connecting-IP`), il percorso e il codice di risposta, mai firme o chiavi.

## Protocollo

### Comando firmato (`POST /api/v1/cmd`)

Intestazioni `X-JR-Device` (22 caratteri base64url), `X-JR-Ts` (millisecondi epoch),
`X-JR-Nonce` (16 byte, base64url), `X-JR-Sig` (base64url senza padding), corpo
`{"cmd":"ask"}`. Controlli in quest'ordine: limite per IP, dispositivo, orario, firma
(a tempo costante), nonce, telecomando acceso, limite per dispositivo. Ogni errore di
autenticazione risponde 401 `{"err":"auth"}` senza dettagli; la pagina ricava lo
scarto d'orologio dall'intestazione `Date` e riprova una volta.

```json
{"ok":true,"result":"started","state":{"phone":"online","mic":"armed","glasses":"connected","audio":"glasses","mode":"turn"}}
{"ok":false,"reason":"phone_offline","state":{"phone":"offline"}}
```

`reason`: `phone_offline`, `phone_timeout` (nessun ack in 4 s), `mic_not_armed`,
`glasses_disconnected`, `busy`, `disabled`, `rate`, `expired` (il telefono ha
scartato un comando scaduto), `phone_error` (motivo sconosciuto dal telefono).
`status` non arriva al telefono: il servizio risponde con l'ultimo stato ricevuto.

### Abbinamento

- `POST /api/pair/start` con corpo `{}`: `{"pair_id","poll_secret","code","ttl_s":120}`,
  oppure 403 `closed`, 409 `busy` (c'è già una richiesta in sospeso), 429 `rate`.
- `POST /api/pair/poll` con `{"pair_id","poll_secret"}`: `pending`, `denied`,
  `expired`, oppure una sola volta `{"status":"approved","device_id","key"}`.

### Canale del telefono (`/phone`)

| Direzione | Messaggio |
|:-|:-|
| telefono -> servizio | `{"t":"hello","v":1,"app":"0.6.0-glasses"}` |
| telefono -> servizio | `{"t":"state","mic":"armed\|not_armed","glasses":"connected\|disconnected\|unknown","audio":"glasses\|phone","mode":"idle\|turn\|live","remote_on":true}` |
| servizio -> telefono | `{"t":"cmd","id":"<nonce>","cmd":"ask\|live\|stop","exp":<ms epoch, ora+10 s>}` |
| telefono -> servizio | `{"t":"ack","id","ok":true,"result":"started\|stopped"}` o `{"t":"ack","id","ok":false,"reason":"..."}` |
| telefono -> servizio | `{"t":"pair_window","open":true}` (5 minuti; `false` la chiude) |
| servizio -> telefono | `{"t":"pair_request","pair_id","code","ua","ip","exp"}` |
| telefono -> servizio | `{"t":"pair_approve","pair_id","name"}`, `{"t":"pair_deny","pair_id"}` |
| telefono -> servizio | `{"t":"devices_get"}`, `{"t":"revoke","device_id"}` |
| servizio -> telefono | `{"t":"devices","list":[{"device_id","name","created","last_used"}]}` (anche dopo `pair_approve` e `revoke`) |
| servizio -> telefono | `{"t":"alert","kind":"bad_sig\|pair_attempt\|ip_blocked","n":3}` |

Una sola connessione valida: una nuova chiude la vecchia (codice 4000). Il servizio
risponde ai ping del client e considera il telefono assente dopo 200 s senza frame.
Senza telefono collegato `pair/start` risponde 403 anche a finestra aperta; una
richiesta ancora in sospeso viene rimandata al `hello` successivo (buco di rete
durante l'abbinamento).
