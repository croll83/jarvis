"""Servizio glasses-remote: due porte (tre con SHOW_TOKEN) in un processo aiohttp.

- PUBLIC_PORT (5011), dietro il tunnel Cloudflare: statici, /api/pair/start,
  /api/pair/poll, /api/v1/cmd.
- PHONE_PORT (5012), solo tailnet via `tailscale serve --tcp`: /phone/* in HTTP con
  `Authorization: Bearer <PHONE_TOKEN>` (registrazione FCM, ack, stato, abbinamento,
  contenuti della lente, diario dell'app).
- SVC_PORT (5013), solo 127.0.0.1 e solo se c'è SHOW_TOKEN: `POST /svc/show` per
  l'orchestrator ("mostra sugli occhiali", show.py).

Il servizio sveglia il telefono con Firebase Cloud Messaging (fcm.py), niente WebSocket.

Configurazione da variabili d'ambiente (vedi .env.example).
"""

from __future__ import annotations

import asyncio
import json
import logging
import os
import re
import signal
import sys
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

from aiohttp import ClientError, ClientSession, ClientTimeout, web

from . import auth
from .auth import Alerts, IpGuard, MinInterval, NonceCache, OnceCache
from .fcm import FcmSender
from .pairing import Pairing
from .diary import DIARY_MAX_BODY
from .phone import PhoneHub
from .show import ShowHub, build_svc_app
from .store import PhoneStore, Store

log = logging.getLogger("glasses_remote")

MAX_BODY = 512
PHONE_MAX_BODY = DIARY_MAX_BODY  # il limite per gli altri /phone/* (2048) lo tiene phone.py
COMMANDS = ("ask", "live", "stop", "status")

# Web App a un'icona per azione (GESTI-ATTIVAZIONE.md 1.3): una cartella per comando, con
# il suo manifest e la sua icona; la pagina manda il comando appena si apre. Script e stile
# restano quelli della radice (stessa origine, quindi anche la stessa chiave in localStorage).
ACTION_APPS: dict[str, str] = {"chiedi": "ask", "live": "live", "stop": "stop"}

STATIC_FILES: dict[str, tuple[str, str]] = {
    "/": ("index.html", "text/html; charset=utf-8"),
    "/app.js": ("app.js", "text/javascript; charset=utf-8"),
    "/style.css": ("style.css", "text/css; charset=utf-8"),
    "/icon.svg": ("icon.svg", "image/svg+xml"),
    "/.well-known/meta-wearables-manifest.json": (
        ".well-known/meta-wearables-manifest.json", "application/json; charset=utf-8"),
}
for _folder in ACTION_APPS:
    STATIC_FILES[f"/{_folder}/"] = (f"{_folder}/index.html", "text/html; charset=utf-8")
    STATIC_FILES[f"/{_folder}/icon.svg"] = (f"{_folder}/icon.svg", "image/svg+xml")
    STATIC_FILES[f"/{_folder}/.well-known/meta-wearables-manifest.json"] = (
        f"{_folder}/.well-known/meta-wearables-manifest.json",
        "application/json; charset=utf-8")

SECURITY_HEADERS = {
    "Content-Security-Policy": (
        "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self'; "
        "connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'"
    ),
    "Referrer-Policy": "no-referrer",
    "X-Content-Type-Options": "nosniff",
    "X-Frame-Options": "DENY",
    "Permissions-Policy": "camera=(), microphone=(), geolocation=()",
    "Strict-Transport-Security": "max-age=31536000",
}

ACCESS_LOG_PUBLIC = '%{CF-Connecting-IP}i "%r" %s %b %Tf'
ACCESS_LOG_PHONE = '%a "%r" %s %Tf'
ACCESS_LOG_SVC = '%a "%r" %s %b %Tf'


def _wall_ms() -> int:
    return int(time.time() * 1000)


def _env_bool(v: str | None, default: bool) -> bool:
    if v is None or v.strip() == "":
        return default
    return v.strip().lower() in ("1", "true", "yes", "on")


@dataclass
class Config:
    public_host: str
    phone_token: str
    remote_enabled: bool = True
    data_dir: str = "data"
    web_dir: str = str(Path(__file__).resolve().parent.parent / "web")
    bind: str = "127.0.0.1"
    public_port: int = 5011
    phone_port: int = 5012
    ip_rate_per_min: int = 20
    public_origin: str = ""  # vuoto: https://<public_host>
    fcm_credentials: str = ""  # JSON del service account; vuoto: push_failed
    fcm_project_id: str = ""  # vuoto: project_id del JSON
    fcm_target_field: str = "fid"  # fid | token (campo del messaggio HTTP v1)
    fcm_package: str = "com.jarvis.voice"
    fcm_endpoint: str = "https://fcm.googleapis.com"
    show_token: str = ""  # vuoto: /svc spento e porta SVC_PORT non aperta
    svc_port: int = 5013
    companion_host: str = ""

    def __post_init__(self) -> None:
        if not self.public_origin:
            self.public_origin = f"https://{self.public_host}"

    @classmethod
    def from_env(cls, env: dict[str, str] | None = None) -> "Config":
        e = dict(os.environ if env is None else env)
        host = (e.get("PUBLIC_HOST") or "").strip().lower()
        token = (e.get("PHONE_TOKEN") or "").strip()
        if not host:
            raise SystemExit("PUBLIC_HOST mancante")
        if len(token) < 32:
            raise SystemExit("PHONE_TOKEN mancante o troppo corto (servono almeno 32 caratteri)")
        cfg = cls(public_host=host, phone_token=token,
                  remote_enabled=_env_bool(e.get("REMOTE_ENABLED"), True))
        if e.get("DATA_DIR"):
            cfg.data_dir = e["DATA_DIR"]
        if e.get("WEB_DIR"):
            cfg.web_dir = e["WEB_DIR"]
        if e.get("BIND_ADDR"):
            cfg.bind = e["BIND_ADDR"]
        cfg.public_port = int(e.get("PUBLIC_PORT") or cfg.public_port)
        cfg.phone_port = int(e.get("PHONE_PORT") or cfg.phone_port)
        cfg.ip_rate_per_min = int(e.get("IP_RATE_PER_MIN") or cfg.ip_rate_per_min)
        cfg.show_token = (e.get("SHOW_TOKEN") or "").strip()
        if cfg.show_token and len(cfg.show_token) < 32:
            raise SystemExit("SHOW_TOKEN troppo corto (servono almeno 32 caratteri)")
        if cfg.show_token and cfg.show_token == token:
            raise SystemExit("SHOW_TOKEN deve essere diverso da PHONE_TOKEN")
        cfg.svc_port = int(e.get("SVC_PORT") or cfg.svc_port)
        # solo per le prove in locale (http://localhost:5011); in produzione resta vuoto
        if e.get("PUBLIC_ORIGIN"):
            cfg.public_origin = e["PUBLIC_ORIGIN"].rstrip("/")
        cfg.fcm_credentials = (e.get("FCM_CREDENTIALS") or "").strip()
        cfg.fcm_project_id = (e.get("FCM_PROJECT_ID") or "").strip()
        target = (e.get("FCM_TARGET_FIELD") or "").strip().lower()
        if target:
            if target not in ("fid", "token"):
                raise SystemExit("FCM_TARGET_FIELD deve essere fid o token")
            cfg.fcm_target_field = target
        cfg.companion_host = (e.get("COMPANION_HOST") or "").strip().lower()
        if cfg.companion_host and not re.fullmatch(r"[a-z0-9-]+(?:\.[a-z0-9-]+)+", cfg.companion_host):
            raise SystemExit("COMPANION_HOST deve contenere solo il nome host")
        return cfg


@dataclass
class Remote:
    """Stato condiviso tra le due app."""

    cfg: Config
    store: Store = field(init=False)
    guard: IpGuard = field(init=False)
    nonces: NonceCache = field(init=False)
    once: OnceCache = field(init=False)
    dev_cmd: MinInterval = field(init=False)
    dev_status: MinInterval = field(init=False)
    dev_stop: MinInterval = field(init=False)
    alerts: Alerts = field(init=False)
    pairing: Pairing = field(init=False)
    phone_store: PhoneStore = field(init=False)
    fcm: FcmSender = field(init=False)
    phone: PhoneHub = field(init=False)
    show: ShowHub = field(init=False)
    static: dict[str, tuple[bytes, str]] = field(init=False)
    companion_script: bytes = field(init=False, default=b"")
    # ts più vecchi dell'avvio rifiutati: la cache dei nonce riparte vuota a ogni avvio
    started_ms: int = field(init=False)

    def __post_init__(self) -> None:
        self.started_ms = _wall_ms()
        self.store = Store(self.cfg.data_dir)
        self.guard = IpGuard(api_per_min=self.cfg.ip_rate_per_min)
        self.nonces = NonceCache()
        self.once = OnceCache()
        self.dev_cmd = MinInterval(2.0)
        self.dev_status = MinInterval(1.0)
        self.dev_stop = MinInterval(2.0)
        self.alerts = Alerts()
        self.pairing = Pairing(self.store)
        self.phone_store = PhoneStore(self.cfg.data_dir)
        self.fcm = FcmSender(self.cfg.fcm_credentials or None, self.cfg.fcm_project_id or None,
                             package=self.cfg.fcm_package,
                             target_field=self.cfg.fcm_target_field,
                             endpoint=self.cfg.fcm_endpoint)
        self.phone = PhoneHub(self.cfg.phone_token, self.store, self.phone_store, self.pairing,
                              self.alerts, self.fcm)
        self.show = ShowHub(self.phone)
        self.phone.shows = self.show
        self.static = {}
        base = Path(self.cfg.web_dir)
        for path, (name, ctype) in STATIC_FILES.items():
            body = (base / name).read_bytes()
            if path == "/" and self.cfg.companion_host:
                body = body.replace(b"<!-- companion -->", b'<button id="companion">Companion</button>')
                body = body.replace(b'/app.js?v=', b'/app.js?companion=1&v=')
            if path == "/app.js" and self.cfg.companion_host:
                # Variante della sola home, senza i commenti su riga propria.
                extra = Path(__file__).with_name("companion.js").read_bytes()
                self.companion_script = b"\n".join(
                    line for line in (body + b"\n;\n" + extra).splitlines()
                    if not line.lstrip().startswith(b"//"))
            self.static[path] = (body, ctype)

    def enabled(self) -> bool:
        return self.cfg.remote_enabled and self.store.enabled and self.phone.remote_on

    def prune(self) -> None:
        self.guard.prune()
        self.pairing.prune()
        self.dev_cmd.prune()
        self.dev_status.prune()
        self.dev_stop.prune()
        self.once.prune()
        self.show.prune()


REMOTE_KEY = web.AppKey("remote", Remote)


# ---- utilità -----------------------------------------------------------------
def client_ip(request: web.Request) -> str:
    # La porta pubblica ascolta solo su loopback e ci arriva solo cloudflared,
    # quindi CF-Connecting-IP è affidabile. In locale (test) si usa il peer.
    return auth.ip_key(request.headers.get("CF-Connecting-IP") or request.remote)


def jerr(status: int, err: str) -> web.Response:
    return web.json_response({"err": err}, status=status)


async def read_json(request: web.Request) -> tuple[bytes, Any]:
    """Corpo grezzo (per la firma) e JSON decodificato (None se non valido)."""
    try:
        body = await request.read()
    except web.HTTPRequestEntityTooLarge:
        raise web.HTTPRequestEntityTooLarge(max_size=MAX_BODY, actual_size=MAX_BODY + 1,
                                            text='{"err":"too_large"}',
                                            content_type="application/json") from None
    try:
        data = json.loads(body) if body else None
    except ValueError:
        data = None
    return body, data


_background: set[asyncio.Task[None]] = set()


def _flush_alerts_later(r: Remote) -> None:
    task = asyncio.get_running_loop().create_task(r.phone.flush_alerts())
    _background.add(task)  # riferimento forte finché il task non finisce
    task.add_done_callback(_background.discard)


async def _auth_failed(r: Remote, ip: str) -> web.Response:
    r.alerts.record("bad_sig")
    if r.guard.record_fail(ip):
        log.warning("IP bloccato dopo troppi errori di autenticazione: %s", ip)
        r.alerts.record("ip_blocked")
    _flush_alerts_later(r)
    return jerr(401, "auth")


# ---- middleware e intestazioni ----------------------------------------------
@web.middleware
async def public_guard(request: web.Request, handler):
    r: Remote = request.app[REMOTE_KEY]
    host = (request.host or "").split(":", 1)[0].strip().lower()
    if host != r.cfg.public_host:
        raise web.HTTPNotFound()
    if request.match_info.http_exception is not None:
        raise request.match_info.http_exception  # lista chiusa: 404 o 405
    if request.path.startswith("/api/"):
        ip = client_ip(request)
        window = r.guard.poll if request.path == "/api/pair/poll" else r.guard.api
        if r.guard.is_blocked(ip) or not window.hit(ip):
            return jerr(429, "rate")
        origin = request.headers.get("Origin")
        if origin is not None and origin != r.cfg.public_origin:
            return jerr(403, "origin")
        if request.content_type != "application/json":
            return jerr(415, "content_type")
        if request.content_length is not None and request.content_length > MAX_BODY:
            return jerr(413, "too_large")
    return await handler(request)


async def _security_headers(request: web.Request, response: web.StreamResponse) -> None:
    for k, v in SECURITY_HEADERS.items():
        response.headers.setdefault(k, v)
    if request.path in STATIC_FILES and response.status == 200:
        response.headers["Cache-Control"] = "max-age=300"
    else:
        response.headers["Cache-Control"] = "no-store"


# ---- handler pubblici ---------------------------------------------------------
async def static_handler(request: web.Request) -> web.Response:
    r: Remote = request.app[REMOTE_KEY]
    body, ctype = r.static[request.path]
    if request.path == "/app.js" and request.query.get("companion") == "1" and r.companion_script:
        body = r.companion_script
    return web.Response(body=body, headers={"Content-Type": ctype})


async def pair_start(request: web.Request) -> web.Response:
    r: Remote = request.app[REMOTE_KEY]
    ip = client_ip(request)
    await read_json(request)
    # la finestra la apre solo il telefono, con il suo token: basta a dire che c'è
    if (not r.cfg.remote_enabled or not r.store.enabled
            or not r.pairing.window_open()):
        r.alerts.record("pair_attempt")
        _flush_alerts_later(r)
        return jerr(403, "closed")
    # i limiti di abbinamento contano solo a finestra aperta: chi prova a
    # finestra chiusa non consuma il limite globale di Marco
    if not r.guard.pair_ip.hit(ip) or not r.guard.pair_global.hit("all"):
        return jerr(429, "rate")
    res = r.pairing.start(request.headers.get("User-Agent", ""), ip)
    if res == "closed":
        return jerr(403, "closed")
    if res == "busy":
        return jerr(409, "busy")
    assert not isinstance(res, str)
    # notifica FCM in background: la pagina mostra subito il codice
    r.phone.pair_request_later(res.pair_id, res.exp_ms)
    log.info("abbinamento: richiesta da %s", ip)
    return web.json_response({"pair_id": res.pair_id, "poll_secret": res.poll_secret,
                              "code": res.code, "ttl_s": int(r.pairing.ttl_s)})


async def pair_poll(request: web.Request) -> web.Response:
    r: Remote = request.app[REMOTE_KEY]
    ip = client_ip(request)
    _, data = await read_json(request)
    if not isinstance(data, dict):
        return jerr(400, "bad_request")
    res = r.pairing.poll(data.get("pair_id"), data.get("poll_secret"))
    if res is None:
        return await _auth_failed(r, ip)
    if res["status"] == "approved":
        log.info("abbinamento: chiave consegnata a %s", ip)
    return web.json_response(res)


async def companion_command(host: str, cmd: dict) -> web.Response:
    """Solo i due comandi del telecomando, mai URL scelti dal client."""
    origin = f"https://{host}"
    headers = {"Origin": origin}
    if set(cmd) == {"pair"} and isinstance(cmd["pair"], str) and re.fullmatch(r"[0-9]{8}", cmd["pair"]):
        path, body = "/pair", cmd["pair"]
    elif set(cmd) == {"open"} and isinstance(cmd["open"], str) and re.fullmatch(r"[A-Za-z0-9_-]{43}", cmd["open"]):
        path, body = "/open", ""
        headers["Authorization"] = "Bearer " + cmd["open"]
    else:
        return jerr(400, "bad_request")
    try:
        async with ClientSession(timeout=ClientTimeout(total=7)) as session:
            async with session.post(origin + path, data=body, headers=headers, allow_redirects=False) as res:
                # Un 401 del telecomando non revoca la chiave Jarvis degli occhiali.
                if path == "/pair" and res.status == 200:
                    token = await res.text()
                    if not re.fullmatch(r"[A-Za-z0-9_-]{43}", token):
                        return jerr(502, "companion")
                    return web.json_response({"status": 200, "token": token})
                return web.json_response({"status": res.status})
    except (ClientError, asyncio.TimeoutError):
        return jerr(502, "companion")


async def cmd_handler(request: web.Request) -> web.Response:
    r: Remote = request.app[REMOTE_KEY]
    ip = client_ip(request)
    body, data = await read_json(request)
    h = request.headers
    device_id, ts = h.get("X-JR-Device"), h.get("X-JR-Ts")
    nonce, sig = h.get("X-JR-Nonce"), h.get("X-JR-Sig")
    # 2-5: dispositivo, orario, firma, nonce. Ogni errore: 401 senza dettagli.
    if not auth.headers_well_formed(device_id, ts, nonce, sig):
        return await _auth_failed(r, ip)
    assert device_id and ts and nonce and sig
    dev = r.store.get_device(device_id)
    if dev is None or not dev.get("key"):
        return await _auth_failed(r, ip)
    if not auth.verify_sig(auth.b64u_dec(dev["key"]), ts, nonce, body, sig):
        return await _auth_failed(r, ip)
    # Firma valida ma orario fuori finestra: orologio degli occhiali sfasato, oppure una
    # richiesta registrata. Non conta verso il blocco dell'IP (altrimenti Marco si blocca
    # da solo con l'orologio sballato); la risposta porta l'ora del servizio per correggere.
    # Prima dell'avvio del processo la cache dei nonce non esisteva: quei ts non valgono.
    now = _wall_ms()
    if not auth.ts_ok(ts, now) or int(ts) < r.started_ms:
        return web.json_response({"err": "ts", "now": now}, status=401)
    if not r.nonces.check_and_add(device_id, nonce):
        return await _auth_failed(r, ip)
    # firma valida: da qui in poi la richiesta è di un dispositivo abbinato
    r.store.touch(device_id)
    if (r.cfg.companion_host and isinstance(data, dict) and set(data) == {"cmd"}
            and isinstance(data["cmd"], dict)):
        if not r.cfg.remote_enabled or not r.store.enabled:
            return jerr(403, "disabled")
        return await companion_command(r.cfg.companion_host, data["cmd"])
    if (not isinstance(data, dict) or "cmd" not in data or not set(data) <= {"cmd", "once"}
            or data.get("cmd") not in COMMANDS):
        return jerr(400, "bad_request")
    cmd = data["cmd"]
    if "once" not in data:
        return web.json_response(await _run_cmd(r, cmd, device_id, nonce, ip))
    once = data["once"]
    if cmd == "status" or not isinstance(once, str) or not auth.RE_ID22.match(once):
        return jerr(400, "bad_request")
    # stessa intenzione già ricevuta (ripetizione dopo un errore di rete): niente secondo
    # comando al telefono, si risponde con l'esito del primo
    prev = r.once.get(device_id, once)
    if prev is not None:
        res = dict(await asyncio.shield(prev))
        log.info("comando %s da %s: doppione di un'intenzione già ricevuta", cmd, ip)
        res["dup"] = True
        res["state"] = r.phone.public_state()
        return web.json_response(res)
    fut = r.once.begin(device_id, once)
    res = {"ok": False, "reason": "phone_error"}
    try:
        res = await _run_cmd(r, cmd, device_id, nonce, ip)
    finally:
        # "rate" non ha fatto nulla: la stessa intenzione si può ripetere
        r.once.finish(device_id, once, fut, res, keep=res.get("reason") != "rate")
    return web.json_response(res)


async def _run_cmd(r: Remote, cmd: str, device_id: str, nonce: str, ip: str) -> dict[str, Any]:
    # Stop passa sempre (spegnere il microfono non è mai un rischio): niente interruttore e
    # niente limite condiviso con ask/live, così arriva anche subito dopo un ask. Ha un suo
    # limite solo quando costa un messaggio FCM ad alta priorità (telefono non a riposo).
    if cmd == "stop":
        if not r.phone.known_idle() and not r.dev_stop.hit(device_id):
            return {"ok": False, "reason": "rate", "state": r.phone.public_state()}
        log.info("comando stop da %s", ip)
        ack = await r.phone.command(cmd, nonce)
        ack["state"] = r.phone.public_state()
        return ack
    # 6: telecomando acceso
    if not r.enabled():
        return {"ok": False, "reason": "disabled", "state": r.phone.public_state()}
    # 7: limite per dispositivo
    limiter = r.dev_status if cmd == "status" else r.dev_cmd
    if not limiter.hit(device_id):
        return {"ok": False, "reason": "rate", "state": r.phone.public_state()}
    if cmd == "status":
        return {"ok": True, "result": "status", "state": r.phone.public_state()}
    log.info("comando %s da %s", cmd, ip)
    ack = await r.phone.command(cmd, nonce)
    ack["state"] = r.phone.public_state()
    return ack


# ---- costruzione delle app ----------------------------------------------------
async def _housekeeping(app: web.Application):
    r: Remote = app[REMOTE_KEY]

    async def loop() -> None:
        while True:
            await asyncio.sleep(30)
            try:
                r.prune()
                await r.phone.flush_alerts()
            except Exception:  # noqa: BLE001 - il giro dopo riprova
                log.exception("housekeeping")

    task = asyncio.get_running_loop().create_task(loop())
    await r.fcm.start()
    yield
    task.cancel()
    await r.fcm.close()


def build_public_app(r: Remote) -> web.Application:
    app = web.Application(middlewares=[public_guard], client_max_size=MAX_BODY)
    app[REMOTE_KEY] = r
    for path in STATIC_FILES:
        app.router.add_get(path, static_handler, allow_head=False)
    app.router.add_post("/api/pair/start", pair_start)
    app.router.add_post("/api/pair/poll", pair_poll)
    app.router.add_post("/api/v1/cmd", cmd_handler)
    app.on_response_prepare.append(_security_headers)
    app.cleanup_ctx.append(_housekeeping)
    return app


def build_phone_app(r: Remote) -> web.Application:
    app = web.Application(middlewares=[r.phone.middleware], client_max_size=PHONE_MAX_BODY)
    app[REMOTE_KEY] = r
    r.phone.add_routes(app)

    async def on_cleanup(_app: web.Application) -> None:
        await r.fcm.close()

    app.on_cleanup.append(on_cleanup)
    return app


async def serve(cfg: Config) -> None:
    r = Remote(cfg)
    runners = []
    apps = [(build_public_app(r), cfg.public_port, ACCESS_LOG_PUBLIC),
            (build_phone_app(r), cfg.phone_port, ACCESS_LOG_PHONE)]
    if cfg.show_token:
        apps.append((build_svc_app(r.show, cfg.show_token), cfg.svc_port, ACCESS_LOG_SVC))
    for app, port, fmt in apps:
        runner = web.AppRunner(app, access_log_format=fmt, shutdown_timeout=5)
        await runner.setup()
        await web.TCPSite(runner, cfg.bind, port).start()
        runners.append(runner)
    log.info("glasses-remote in ascolto su %s:%d (pubblica) e %s:%d (telefono), "
             "telecomando %s", cfg.bind, cfg.public_port, cfg.bind, cfg.phone_port,
             "attivo" if cfg.remote_enabled else "SPENTO (REMOTE_ENABLED=0)")
    if cfg.show_token:
        log.info("mostra sugli occhiali: /svc/show su %s:%d", cfg.bind, cfg.svc_port)
    else:
        log.info("mostra sugli occhiali spento (SHOW_TOKEN vuoto)")
    if r.fcm.configured:
        log.info("fcm: progetto %s, campo %s", r.fcm.project_id, cfg.fcm_target_field)
    else:
        log.error("fcm: credenziali assenti o non valide, i comandi rispondono push_failed")
    stop = asyncio.Event()
    loop = asyncio.get_running_loop()
    for sig in (signal.SIGTERM, signal.SIGINT):
        loop.add_signal_handler(sig, stop.set)
    await stop.wait()
    log.info("arresto")
    for runner in reversed(runners):
        await runner.cleanup()


def main() -> None:
    logging.basicConfig(level=os.environ.get("LOG_LEVEL", "INFO"),
                        format="%(asctime)s %(levelname)s %(name)s: %(message)s",
                        stream=sys.stdout)
    asyncio.run(serve(Config.from_env()))


if __name__ == "__main__":
    main()
