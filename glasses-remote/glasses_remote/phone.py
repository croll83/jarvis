"""Canale del telefono: HTTP sulla porta privata (solo tailnet) e risveglio con FCM.

TELECOMANDO.md, sezione 11. Niente connessione persistente:

- il servizio raggiunge il telefono solo con un messaggio FCM ad alta priorità
  (`t` = `cmd`, `pair`, `test`) o normale (`alert`), firmato con una chiave derivata
  da `PHONE_TOKEN`;
- il telefono chiama il servizio in HTTP, dentro Tailscale, con
  `Authorization: Bearer <PHONE_TOKEN>`: registrazione del FID, ack, stato,
  abbinamento, dispositivi.

Un comando aspetta l'ack per al massimo `ack_timeout` secondi. La risposta all'ack dice al
telefono se il comando vale ancora (`keep`): un ack arrivato dopo che la lente ha già detto
"il telefono non risponde" riceve `keep:false` e il telefono chiude il comando appena
avviato. Prende il posto del `cancel` della WebSocket.
"""

from __future__ import annotations

import asyncio
import json
import logging
import re
import secrets
import time
from typing import Any, Callable

from aiohttp import web

from . import fcm
from .auth import Alerts, b64u, tokens_equal
from .diary import DIARY_MAX_BODY, Diary
from .fcm import FcmSender
from .pairing import Pairing
from .show import clean_show_ack, nav_log
from .store import PhoneStore, Store

log = logging.getLogger("glasses_remote.phone")

# Un comando vale CMD_TTL_MS sull'orologio del servizio (`exp`); l'ack si aspetta per
# ACK_TIMEOUT_S dall'arrivo del comando, invio FCM compreso. Tra consegna e ack ci sono
# WakeActivity, la creazione del foreground service e una richiesta HTTP in tailnet.
CMD_TTL_MS = 4_000
ACK_TIMEOUT_S = 6.0
# `casa` conferma solo quando il menu è davvero sulla lente (sessione con gli occhiali compresa,
# anche con l'app chiusa): il telefono rinuncia 6 s dopo `exp`, cioè a 10 s, e lo dice.
CASA_ACK_TIMEOUT_S = 12.0
PUSH_TTL_S = 10
TEST_TTL_S = 10
# lo stato mandato dal telefono vale solo mentre il suo FGS è acceso: oltre, `idle`
STATE_FRESH_S = 30.0
MAX_BODY = 2048
DIARY_PATH = "/phone/diary"  # unico endpoint con corpo fino a DIARY_MAX_BODY (diary.py)
TEST_IDS_MAX = 16

STATE_FIELDS: dict[str, tuple[str, ...]] = {
    "mic": ("armed", "not_armed"),
    "glasses": ("connected", "disconnected", "unknown"),
    "audio": ("glasses", "phone"),
    "mode": ("idle", "turn", "live"),
}
# motivi di rifiuto che il telefono può mandare nell'ack
PHONE_REASONS = ("glasses_disconnected", "busy", "disabled", "expired", "tap_needed",
                 "mic_denied", "notifications_off",
                 # menu Casa: spento nell'app, lente non aperta (occupata o in ritardo)
                 "home_off", "lens_failed",
                 # comando che l'app non conosce ancora (app più vecchia del servizio)
                 "unknown_cmd")
ACK_RESULTS = ("started", "stopped")
PRIORITIES = ("high", "normal")
# FID (22 caratteri) o token di registrazione FCM (più lungo, con ':'), mai altro
RE_FID = re.compile(r"^[A-Za-z0-9_:.\-]{16,1024}$")
RE_ID = re.compile(r"^[A-Za-z0-9_-]{1,64}$")


def _wall_ms() -> int:
    return int(time.time() * 1000)


def _clean_ack(m: dict[str, Any]) -> dict[str, Any]:
    if m.get("ok") is True:
        res = m.get("result")
        return {"ok": True, "result": res if res in ACK_RESULTS else "started"}
    reason = m.get("reason")
    return {"ok": False, "reason": reason if reason in PHONE_REASONS else "phone_error"}


class PhoneHub:
    def __init__(self, token: str, store: Store, phone_store: PhoneStore, pairing: Pairing,
                 alerts: Alerts, sender: FcmSender,
                 ack_timeout: float = ACK_TIMEOUT_S, cmd_ttl_ms: int = CMD_TTL_MS,
                 wall_ms: Callable[[], int] = _wall_ms,
                 clock: Callable[[], float] = time.monotonic) -> None:
        if not token:
            raise ValueError("PHONE_TOKEN vuoto")
        self.token = token
        self.push_key = fcm.push_key(token)
        self.store = store
        self.phone_store = phone_store
        self.pairing = pairing
        self.alerts = alerts
        self.fcm = sender
        self.ack_timeout = ack_timeout
        self.casa_ack_timeout = CASA_ACK_TIMEOUT_S
        self.cmd_ttl_ms = cmd_ttl_ms
        self.wall_ms = wall_ms
        self.clock = clock
        self.state: dict[str, Any] = {}
        self.state_at: float | None = None  # orologio monotono
        # ultima modalità nota, anche vecchia: uno stop verso un telefono a riposo non
        # parte (messaggio ad alta priorità senza nulla di visibile, TELECOMANDO.md 11.1 V7)
        self.last_mode: str | None = None
        self.last_seen_ms: int | None = None
        self._acks: dict[str, asyncio.Future[dict[str, Any]]] = {}
        self._tests: dict[str, int] = {}  # id della prova -> ms di invio
        self._bg: set[asyncio.Task[Any]] = set()
        # "mostra sugli occhiali" (show.py): lo imposta Remote, None nei test che non lo usano
        self.shows: Any = None
        # diario remoto dell'app: solo righe di log (diary.py)
        self.diary = Diary(lambda: self.clock(), lambda: self.wall_ms())

    # ---- stato -------------------------------------------------------------
    @property
    def registered(self) -> bool:
        return self.phone_store.fid is not None

    @property
    def remote_on(self) -> bool:
        """Interruttore "Telecomando attivo" dell'app, tenuto dal servizio."""
        return self.phone_store.remote_on

    def _fresh_state(self) -> dict[str, Any]:
        if self.state_at is None or self.clock() - self.state_at > STATE_FRESH_S:
            return {}
        return self.state

    def public_state(self) -> dict[str, Any]:
        """Stato per la pagina, senza svegliare il telefono."""
        if not self.registered:
            return {"phone": "none", "remote_on": self.remote_on}
        seen = self.last_seen_ms or self.phone_store.updated
        out: dict[str, Any] = {
            "phone": "registered", "remote_on": self.remote_on,
            "seen_s": None if not seen else max(0, (self.wall_ms() - int(seen)) // 1000),
        }
        st = self._fresh_state()
        out["mode"] = st.get("mode", "idle")
        for k in ("glasses", "audio"):
            if k in st:
                out[k] = st[k]
        return out

    def _seen(self) -> None:
        self.last_seen_ms = self.wall_ms()

    def known_idle(self) -> bool:
        """Il telefono ha detto per ultimo di essere a riposo (FGS chiuso o turno finito)."""
        return self.last_mode == "idle"

    def _note_mode(self, mode: str) -> None:
        """Modalità dedotta da un ack: lo stato del telefono arriva dopo (al più uno al secondo)."""
        st = dict(self._fresh_state())
        st["mode"] = mode
        self.state = st
        self.state_at = self.clock()
        self.last_mode = mode

    # ---- invio FCM -------------------------------------------------------------
    def _signed(self, t: str, a: str, mid: str, exp: int, **extra: str) -> dict[str, str]:
        data = {"t": t, "v": "1", "id": mid, "exp": str(exp), **extra}
        data["sig"] = fcm.push_sig(self.push_key, t, a, mid, str(exp))
        return data

    async def _push(self, data: dict[str, str], priority: str, ttl_s: int,
                    collapse_key: str | None = None,
                    deadline: float | None = None) -> str:
        """Invio al FID registrato: "sent", "no_phone" o "push_failed"."""
        fid = self.phone_store.fid
        if fid is None:
            return "no_phone"
        res = await self.fcm.send(fid, data, priority=priority, ttl_s=ttl_s,
                                  collapse_key=collapse_key, deadline=deadline)
        if res.ok:
            return "sent"
        if res.status == "unregistered":
            # solo se nel frattempo il telefono non ha mandato un FID nuovo
            if self.phone_store.forget(fid):
                log.warning("telefono: registrazione FCM cancellata (%s)", res.error)
            return "no_phone"
        if res.status == "no_credentials":
            log.error("fcm: credenziali assenti (%s)", res.error)
        return "push_failed"

    def _later(self, coro: Any) -> None:
        task = asyncio.get_running_loop().create_task(coro)
        self._bg.add(task)  # riferimento forte finché il task non finisce
        task.add_done_callback(self._bg.discard)

    async def command(self, cmd: str, cid: str) -> dict[str, Any]:
        """Manda un comando e aspetta l'ack per al massimo `ack_timeout` secondi in tutto
        (`casa_ack_timeout` per il menu Casa)."""
        if not self.registered:
            return {"ok": False, "reason": "no_phone"}
        if cmd == "stop" and self.known_idle():
            log.info("stop: il telefono risulta a riposo, nessun messaggio FCM")
            return {"ok": True, "result": "stopped"}
        start = self.clock()
        exp = self.wall_ms() + self.cmd_ttl_ms
        fut: asyncio.Future[dict[str, Any]] = asyncio.get_running_loop().create_future()
        # registrata prima dell'invio: l'ack può arrivare prima della risposta di Google
        self._acks[cid] = fut
        try:
            data = self._signed("cmd", cmd, cid, exp, cmd=cmd)
            sent = await self._push(data, "high", PUSH_TTL_S,
                                    deadline=start + self.cmd_ttl_ms / 1000)
            if sent != "sent" and not fut.done():
                return {"ok": False, "reason": sent}
            wait = self.casa_ack_timeout if cmd == "casa" else self.ack_timeout
            remaining = max(0.0, start + wait - self.clock())
            if not fut.done():
                await asyncio.wait({fut}, timeout=remaining)
            # Se l'ack è arrivato, l'ha già avuto con keep:true. Altrimenti si annulla il
            # futuro: un ack in ritardo trova un futuro chiuso e riceve keep:false.
            if fut.done() and not fut.cancelled():
                res = fut.result()
                # il menu Casa non è un turno: la modalità resta quella detta dal telefono
                if res.get("ok") and cmd != "casa":
                    self._note_mode("idle" if res.get("result") == "stopped"
                                    else "live" if cmd == "live" else "turn")
                return res
            fut.cancel()
            return {"ok": False, "reason": "phone_timeout"}
        finally:
            if self._acks.get(cid) is fut:
                del self._acks[cid]

    async def send_pair_request(self, pair_id: str, exp_ms: int) -> None:
        """Notifica di abbinamento: i dettagli il telefono li chiede a /phone/pair/pending."""
        res = await self._push(self._signed("pair", "", pair_id, exp_ms, pair_id=pair_id),
                               "high", int(self.pairing.ttl_s))
        if res != "sent":
            log.warning("abbinamento: notifica al telefono non inviata (%s)", res)

    def pair_request_later(self, pair_id: str, exp_ms: int) -> None:
        self._later(self.send_pair_request(pair_id, exp_ms))

    async def flush_alerts(self) -> None:
        if not self.registered or not self.fcm.configured:
            return
        for kind, n in self.alerts.due():
            mid = b64u(secrets.token_bytes(16))
            exp = self.wall_ms() + 24 * 3600 * 1000
            data = self._signed("alert", kind, mid, exp, kind=kind, n=str(n))
            # priorità normale: non produce un'azione immediata (TELECOMANDO.md 11.1, V7);
            # una collapse_key per tipo (FCM ne tiene al massimo 4 per dispositivo)
            if await self._push(data, "normal", 24 * 3600, collapse_key=f"alert_{kind}") == "sent":
                self.alerts.mark_sent(kind)

    async def send_test(self) -> dict[str, Any]:
        mid = b64u(secrets.token_bytes(16))
        now = self.wall_ms()
        res = await self._push(self._signed("test", "", mid, now + TEST_TTL_S * 1000),
                               "high", TEST_TTL_S)
        if res != "sent":
            return {"ok": False, "err": res}
        self._tests[mid] = now
        while len(self._tests) > TEST_IDS_MAX:
            self._tests.pop(next(iter(self._tests)))
        return {"ok": True}

    # ---- HTTP -------------------------------------------------------------------
    def _authorized(self, request: web.Request) -> bool:
        auth = request.headers.get("Authorization", "")
        if not auth.startswith("Bearer "):
            return False
        return tokens_equal(auth[7:].strip(), self.token)

    @web.middleware
    async def middleware(self, request: web.Request, handler):
        if request.match_info.http_exception is not None:
            raise request.match_info.http_exception
        if not self._authorized(request):
            log.warning("telefono: token non valido da %s", request.remote)
            return web.json_response({"err": "auth"}, status=401)
        limit = DIARY_MAX_BODY if request.path == DIARY_PATH else MAX_BODY
        if request.content_length is not None and request.content_length > limit:
            return web.json_response({"err": "too_large"}, status=413)
        self._seen()
        return await handler(request)

    @staticmethod
    async def _json(request: web.Request) -> dict[str, Any]:
        try:
            body = await request.read()
        except web.HTTPRequestEntityTooLarge:
            body = None
        # il server accetta fino a DIARY_MAX_BODY per il diario: qui vale ancora MAX_BODY,
        # anche per i corpi senza Content-Length
        if body is None or len(body) > MAX_BODY:
            raise web.HTTPRequestEntityTooLarge(max_size=MAX_BODY, actual_size=MAX_BODY + 1,
                                                text='{"err":"too_large"}',
                                                content_type="application/json")
        try:
            data = json.loads(body) if body else {}
        except ValueError:
            data = None
        if not isinstance(data, dict):
            raise web.HTTPBadRequest(text='{"err":"bad_request"}',
                                     content_type="application/json")
        return data

    async def h_fcm_token(self, request: web.Request) -> web.Response:
        m = await self._json(request)
        fid = m.get("fid")
        if not isinstance(fid, str) or not RE_FID.match(fid):
            return web.json_response({"err": "bad_request"}, status=400)
        app = m.get("app")
        app = "".join(ch for ch in app if ch.isprintable())[:40] if isinstance(app, str) else None
        remote_on = m.get("remote_on") if isinstance(m.get("remote_on"), bool) else None
        changed = self.phone_store.register(fid, app, remote_on)
        log.info("telefono: registrazione FCM %s, app=%s, telecomando %s",
                 "nuova" if changed else "confermata", app,
                 "attivo" if self.remote_on else "spento")
        return web.json_response({"ok": True})

    async def h_ack(self, request: web.Request) -> web.Response:
        m = await self._json(request)
        cid = m.get("id")
        if not isinstance(cid, str) or not RE_ID.match(cid):
            return web.json_response({"err": "bad_request"}, status=400)
        prio = m.get("prio") if m.get("prio") in PRIORITIES else "?"
        lat = m.get("lat_ms") if isinstance(m.get("lat_ms"), int) else None
        ack = _clean_ack(m)
        if cid in self._tests:
            sent = self._tests.pop(cid)
            log.info("telefono: prova riuscita, prio=%s lat_ms=%s, andata e ritorno %d ms",
                     prio, lat, self.wall_ms() - sent)
            return web.json_response({"keep": False})
        fut = self._acks.get(cid)
        keep = False
        if fut is not None and not fut.done():
            fut.set_result(ack)
            keep = bool(ack["ok"])
        log.info("telefono: ack %s %s prio=%s lat_ms=%s keep=%s",
                 "ok" if ack["ok"] else "ko", ack.get("result") or ack.get("reason"),
                 prio, lat, keep)
        if prio == "normal":
            log.warning("telefono: comando consegnato con priorità normale (declassato da FCM)")
        return web.json_response({"keep": keep})

    async def h_state(self, request: web.Request) -> web.Response:
        m = await self._json(request)
        st = dict(self._fresh_state())
        for k, allowed in STATE_FIELDS.items():
            v = m.get(k)
            if v in allowed:
                st[k] = v
        if "mode" in st:
            self.last_mode = st["mode"]
        self.state = st
        self.state_at = self.clock()
        if isinstance(m.get("remote_on"), bool) and m["remote_on"] != self.remote_on:
            self.phone_store.set_remote_on(m["remote_on"])
        return web.Response(status=204)

    async def h_config(self, request: web.Request) -> web.Response:
        m = await self._json(request)
        if not isinstance(m.get("remote_on"), bool):
            return web.json_response({"err": "bad_request"}, status=400)
        self.phone_store.set_remote_on(m["remote_on"])
        log.info("telefono: telecomando %s", "attivo" if m["remote_on"] else "spento")
        return web.json_response({"ok": True})

    async def h_pair_window(self, request: web.Request) -> web.Response:
        m = await self._json(request)
        if m.get("open") is True:
            self.pairing.open_window()
            log.info("abbinamento: finestra aperta")
        else:
            self.pairing.close_window()
            log.info("abbinamento: finestra chiusa")
        return web.json_response({"ok": True})

    async def h_pair_pending(self, request: web.Request) -> web.Response:
        p = self.pairing.pending()
        if p is None:
            return web.Response(status=204)
        return web.json_response({"pair_id": p.pair_id, "code": p.code, "ua": p.ua,
                                  "ip": p.ip, "exp": p.exp_ms})

    async def h_pair_approve(self, request: web.Request) -> web.Response:
        m = await self._json(request)
        pid = m.get("pair_id")
        ok = isinstance(pid, str) and self.pairing.approve(pid, m.get("name"))
        log.info("abbinamento: %s", "approvato" if ok
                 else "approvazione ignorata (richiesta assente o scaduta)")
        return web.json_response({"ok": ok, "list": self.store.list_devices()})

    async def h_pair_deny(self, request: web.Request) -> web.Response:
        m = await self._json(request)
        pid = m.get("pair_id")
        ok = isinstance(pid, str) and self.pairing.deny(pid)
        if ok:
            log.info("abbinamento: negato")
        return web.json_response({"ok": ok})

    async def h_devices(self, request: web.Request) -> web.Response:
        return web.json_response({"list": self.store.list_devices()})

    async def h_revoke(self, request: web.Request) -> web.Response:
        m = await self._json(request)
        did = m.get("device_id")
        if isinstance(did, str) and self.store.revoke(did):
            log.info("dispositivo revocato dal telefono: %s", did)
        return web.json_response({"list": self.store.list_devices()})

    async def h_test(self, request: web.Request) -> web.Response:
        await self._json(request)
        res = await self.send_test()
        log.info("telefono: prova del telecomando, invio %s", "riuscito" if res["ok"] else res["err"])
        return web.json_response(res)

    async def h_show_get(self, request: web.Request) -> web.Response:
        sid = request.match_info["sid"]
        content = (self.shows.get(sid) if self.shows is not None and RE_ID.match(sid)
                   else None)
        if content is None:
            log.info("telefono: contenuto della lente già scaduto o consegnato")
            return web.json_response({"err": "gone"}, status=404)
        return web.json_response({"id": sid, "content": content})

    async def h_show_ack(self, request: web.Request) -> web.Response:
        m = await self._json(request)
        sid = m.get("id")
        prio = m.get("prio") if m.get("prio") in PRIORITIES else "?"
        if not isinstance(sid, str) or not RE_ID.match(sid) or self.shows is None:
            log.info("telefono: ack della lente senza id valido")
            return web.json_response({"ok": True})
        ok, result, reason, lat, nav = clean_show_ack(m)
        fcm_lat = m.get("fcm_lat_ms")
        fcm_lat = fcm_lat if isinstance(fcm_lat, int) and not isinstance(fcm_lat, bool) and fcm_lat >= 0 else None
        waited = self.shows.ack(sid, ok, result, reason, lat, nav)
        # navigazione: solo op, stato, fase, lente e numero di risultati (mai query né nomi)
        nav_desc = nav_log(nav)
        log.info("telefono: ack della lente %s %s prio=%s fcm_lat_ms=%s lat_ms=%s%s%s",
                 "ok" if ok else "ko", result or reason, prio, fcm_lat, lat,
                 f" {nav_desc}" if nav_desc else "",
                 "" if waited else " (nessuno in attesa)")
        if prio == "normal":
            log.warning("telefono: contenuto della lente consegnato con priorità normale "
                        "(declassato da FCM)")
        return web.json_response({"ok": True})

    def add_routes(self, app: web.Application) -> None:
        r = app.router
        r.add_get("/phone/show/{sid}", self.h_show_get, allow_head=False)
        r.add_post("/phone/show/ack", self.h_show_ack)
        r.add_post("/phone/fcm-token", self.h_fcm_token)
        r.add_post("/phone/ack", self.h_ack)
        r.add_post("/phone/state", self.h_state)
        r.add_post("/phone/config", self.h_config)
        r.add_post("/phone/pair/window", self.h_pair_window)
        r.add_get("/phone/pair/pending", self.h_pair_pending, allow_head=False)
        r.add_post("/phone/pair/approve", self.h_pair_approve)
        r.add_post("/phone/pair/deny", self.h_pair_deny)
        r.add_get("/phone/devices", self.h_devices, allow_head=False)
        r.add_post("/phone/devices/revoke", self.h_revoke)
        r.add_post("/phone/test", self.h_test)
        r.add_post(DIARY_PATH, self.diary.handle)
