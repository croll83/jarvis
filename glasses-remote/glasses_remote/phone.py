"""Canale del telefono: WebSocket /phone sulla porta privata (solo tailnet).

Una sola connessione valida, una nuova sostituisce la vecchia. Messaggi JSON con
il campo `t` (TELECOMANDO.md, sezione 3.3).
"""

from __future__ import annotations

import asyncio
import json
import logging
import time
from typing import Any, Callable

from aiohttp import WSMsgType, web

from .auth import Alerts, tokens_equal
from .pairing import Pairing
from .store import Store

log = logging.getLogger("glasses_remote.phone")

# Un comando vale CMD_TTL_MS sull'orologio del servizio; l'ack si aspetta un po' di più, così
# un comando che il telefono esegue ancora in tempo non viene dato per fallito. Allo scadere
# dell'attesa il telefono riceve comunque un `cancel` (vedi PhoneHub.command).
CMD_TTL_MS = 4_000
ACK_TIMEOUT_S = 5.0
# Keepalive deciso dal servizio: ping ogni HEARTBEAT_S, telefono assente se il pong non arriva
# entro HEARTBEAT_S / 2. I pacchetti in arrivo svegliano il telefono e OkHttp risponde da solo;
# i timer del telefono invece si fermano mentre la CPU dorme (review, punto 1).
HEARTBEAT_S = 60.0
MAX_MSG = 16 * 1024

STATE_FIELDS: dict[str, tuple[str, ...]] = {
    "mic": ("armed", "not_armed"),
    "glasses": ("connected", "disconnected", "unknown"),
    "audio": ("glasses", "phone"),
    "mode": ("idle", "turn", "live"),
}
# motivi di rifiuto che il telefono può mandare nell'ack
PHONE_REASONS = ("mic_not_armed", "glasses_disconnected", "busy", "disabled", "expired")
ACK_RESULTS = ("started", "stopped")


def _wall_ms() -> int:
    return int(time.time() * 1000)


class PhoneHub:
    def __init__(self, token: str, store: Store, pairing: Pairing, alerts: Alerts,
                 ack_timeout: float = ACK_TIMEOUT_S, heartbeat_s: float = HEARTBEAT_S,
                 cmd_ttl_ms: int = CMD_TTL_MS,
                 wall_ms: Callable[[], int] = _wall_ms) -> None:
        if not token:
            raise ValueError("PHONE_TOKEN vuoto")
        self.token = token
        self.store = store
        self.pairing = pairing
        self.alerts = alerts
        self.ack_timeout = ack_timeout
        self.heartbeat_s = heartbeat_s
        self.cmd_ttl_ms = cmd_ttl_ms
        self.wall_ms = wall_ms
        self.ws: web.WebSocketResponse | None = None
        self.app_version: str | None = None
        self.state: dict[str, Any] = {}
        self._acks: dict[str, asyncio.Future[dict[str, Any]]] = {}

    # ---- stato -------------------------------------------------------------
    @property
    def online(self) -> bool:
        return self.ws is not None and not self.ws.closed

    @property
    def remote_on(self) -> bool:
        """Interruttore "Telecomando attivo" dell'app (vero finché non dice altro)."""
        return bool(self.state.get("remote_on", True))

    def public_state(self) -> dict[str, Any]:
        if not self.online:
            return {"phone": "offline"}
        out: dict[str, Any] = {"phone": "online"}
        for k in STATE_FIELDS:
            out[k] = self.state.get(k, "unknown")
        return out

    # ---- invio ---------------------------------------------------------------
    async def send(self, msg: dict[str, Any]) -> bool:
        ws = self.ws
        if ws is None or ws.closed:
            return False
        try:
            await ws.send_str(json.dumps(msg, separators=(",", ":")))
            return True
        except (ConnectionError, RuntimeError) as e:
            log.warning("invio al telefono fallito: %s", e)
            return False

    async def command(self, cmd: str, cid: str) -> dict[str, Any]:
        """Manda un comando e aspetta l'ack per al massimo `ack_timeout` secondi."""
        if not self.online:
            return {"ok": False, "reason": "phone_offline"}
        fut: asyncio.Future[dict[str, Any]] = asyncio.get_running_loop().create_future()
        self._acks[cid] = fut
        try:
            sent = await self.send({"t": "cmd", "id": cid, "cmd": cmd,
                                    "exp": self.wall_ms() + self.cmd_ttl_ms})
            if not sent:
                return {"ok": False, "reason": "phone_offline"}
            return await asyncio.wait_for(fut, self.ack_timeout)
        except asyncio.TimeoutError:
            # La lente dirà "il telefono non risponde": il comando non deve partire dopo.
            # Il telefono scarta un cmd non ancora eseguito e chiude quello appena avviato.
            await self.send({"t": "cancel", "id": cid})
            return {"ok": False, "reason": "phone_timeout"}
        finally:
            self._acks.pop(cid, None)

    async def flush_alerts(self) -> None:
        if not self.online:
            return
        for kind, n in self.alerts.due():
            if await self.send({"t": "alert", "kind": kind, "n": n}):
                self.alerts.mark_sent(kind)

    async def send_devices(self) -> None:
        await self.send({"t": "devices", "list": self.store.list_devices()})

    # ---- WebSocket ---------------------------------------------------------
    def _authorized(self, request: web.Request) -> bool:
        auth = request.headers.get("Authorization", "")
        if not auth.startswith("Bearer "):
            return False
        return tokens_equal(auth[7:].strip(), self.token)

    async def handler(self, request: web.Request) -> web.StreamResponse:
        if not self._authorized(request):
            log.warning("telefono: token non valido da %s", request.remote)
            raise web.HTTPUnauthorized(text="auth")
        ws = web.WebSocketResponse(autoping=True, heartbeat=self.heartbeat_s,
                                   max_msg_size=MAX_MSG)
        await ws.prepare(request)
        old = self.ws
        self.ws = ws
        self.state = {}
        self.app_version = None
        if old is not None and not old.closed:
            log.info("telefono: nuova connessione, chiudo la vecchia")
            await old.close(code=4000, message=b"replaced")
        log.info("telefono collegato")
        try:
            while True:
                # Nessun timeout qui: l'assenza la decide il heartbeat (pong mancato)
                msg = await ws.receive()
                if msg.type == WSMsgType.TEXT:
                    try:
                        await self._on_text(msg.data)
                    except Exception:  # noqa: BLE001 - un errore interno non chiude il canale
                        log.exception("telefono: errore nel messaggio")
                elif msg.type in (WSMsgType.CLOSE, WSMsgType.CLOSING,
                                  WSMsgType.CLOSED, WSMsgType.ERROR):
                    if msg.type == WSMsgType.ERROR:
                        log.info("telefono: collegamento perso (%s)", ws.exception())
                    break
                # BINARY: ignorato
        finally:
            if not ws.closed:
                await ws.close()
            if self.ws is ws:
                self.ws = None
                self.state = {}
                for fut in self._acks.values():
                    if not fut.done():
                        fut.set_result({"ok": False, "reason": "phone_offline"})
                log.info("telefono scollegato")
        return ws

    async def _on_text(self, data: str) -> None:
        try:
            m = json.loads(data)
        except ValueError:
            return
        if not isinstance(m, dict) or not isinstance(m.get("t"), str):
            return
        t = m["t"]
        if t == "hello":
            app = m.get("app")
            self.app_version = app[:40] if isinstance(app, str) else None
            log.info("telefono: hello v=%s app=%s", m.get("v"), self.app_version)
            # una richiesta in sospeso durante un buco di rete si rimanda
            pending = self.pairing.pending()
            if pending is not None:
                await self.send(pending.to_phone())
            await self.flush_alerts()
        elif t == "state":
            for k, allowed in STATE_FIELDS.items():
                v = m.get(k)
                if v in allowed:
                    self.state[k] = v
            if isinstance(m.get("remote_on"), bool):
                self.state["remote_on"] = m["remote_on"]
        elif t == "ack":
            cid = m.get("id")
            fut = self._acks.get(cid) if isinstance(cid, str) else None
            if fut is not None and not fut.done():
                fut.set_result(_clean_ack(m))
        elif t == "pair_window":
            if m.get("open") is True:
                self.pairing.open_window()
                log.info("abbinamento: finestra aperta")
            else:
                self.pairing.close_window()
                log.info("abbinamento: finestra chiusa")
        elif t == "pair_approve":
            pid = m.get("pair_id")
            if isinstance(pid, str) and self.pairing.approve(pid, m.get("name")):
                log.info("abbinamento: approvato")
            else:
                log.info("abbinamento: approvazione ignorata (richiesta assente o scaduta)")
            await self.send_devices()
        elif t == "pair_deny":
            pid = m.get("pair_id")
            if isinstance(pid, str) and self.pairing.deny(pid):
                log.info("abbinamento: negato")
        elif t == "devices_get":
            await self.send_devices()
        elif t == "revoke":
            did = m.get("device_id")
            if isinstance(did, str) and self.store.revoke(did):
                log.info("dispositivo revocato dal telefono: %s", did)
            await self.send_devices()
        else:
            log.debug("telefono: messaggio sconosciuto %r", t)


def _clean_ack(m: dict[str, Any]) -> dict[str, Any]:
    if m.get("ok") is True:
        res = m.get("result")
        return {"ok": True, "result": res if res in ACK_RESULTS else "started"}
    reason = m.get("reason")
    return {"ok": False, "reason": reason if reason in PHONE_REASONS else "phone_error"}
