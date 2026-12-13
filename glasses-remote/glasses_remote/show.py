"""Mostra sugli occhiali fuori dalla live (DESIGN-fase3-4.md, sezioni 5 e 7.3-7.4).

Catena: l'orchestrator chiama `POST /svc/show` (porta SVC_PORT, solo 127.0.0.1, Bearer
`SHOW_TOKEN`); il servizio tiene il contenuto in memoria e manda al telefono un FCM ad alta
priorità `t:"show"` con solo id, orario e firma; il telefono scarica il contenuto con
`GET /phone/show/<id>` in tailnet, lo mostra sulla lente e risponde con
`POST /phone/show/ack`. Google non vede mai il contenuto.

Il contenuto (`LensContent` v1) si valida qui con le stesse regole dell'orchestrator e
dell'app. Nei log finiscono solo tipo, titolo accorciato e dimensioni, mai il corpo.
"""

from __future__ import annotations

import asyncio
import base64
import binascii
import json
import logging
import secrets
import time
from dataclasses import dataclass, field
from typing import Any, Callable, Optional, Tuple

from aiohttp import web

from .auth import SlidingWindow, b64u, tokens_equal

log = logging.getLogger("glasses_remote.show")

# ---- LensContent v1 (7.3) -------------------------------------------------------
ICONS = ("info", "meteo", "casa", "calendario", "posto", "auto", "attenzione", "ok",
         "musica", "cibo", "spesa", "persona")
KINDS = ("card", "list", "text")
CONTENT_KEYS = frozenset({"v", "kind", "title", "body", "items", "icon", "image", "ttl_s"})
TITLE_MAX = 60
BODY_MAX = 1200
ITEMS_MAX = 10
ITEM_MAX = 80
IMAGE_MAX = 256_000
IMAGE_SIDE_MAX = 4096           # lato massimo in pixel (PNG compresse da 10000x10000)
TTL_MIN, TTL_MAX, TTL_DEFAULT = 5, 120, 20
TEXT_TITLE = "Jarvis"
MAGIC = {"image/jpeg": (b"\xff\xd8\xff",), "image/png": (b"\x89PNG\r\n\x1a\n",)}

# ---- tempi e limiti (7.4) ----------------------------------------------------------
SHOW_ACK_TIMEOUT_S = 12.0    # attesa dell'ack del telefono, invio FCM compreso (il telefono rinuncia a 10 s dalla ricezione)
SHOW_STORE_S = 60.0          # vita del contenuto sul server
SHOW_EXP_MS = 20_000         # `exp` del messaggio FCM
SHOW_PUSH_TTL_S = 20         # ttl del messaggio FCM
SHOW_RATE_PER_MIN = 10       # invii al minuto, in tutto
SVC_MAX_BODY = 512 * 1024    # corpo di /svc/show
SOURCE_MAX = 60
LOG_TITLE = 30

PHONE_REASONS = ("disabled", "expired", "fetch_failed", "bad_content", "glasses_disconnected",
                 "not_worn", "folded", "lens_failed", "fgs_denied")
PRIORITIES = ("high", "normal")


class ContentError(ValueError):
    """Contenuto non valido: il messaggio dice quale regola, mai il contenuto."""


def _text(v: Any, name: str, max_len: int) -> str:
    if not isinstance(v, str):
        raise ContentError(f"{name}: serve una stringa")
    if not v.strip():
        raise ContentError(f"{name}: vuoto")
    if len(v) > max_len:
        raise ContentError(f"{name}: più di {max_len} caratteri")
    for ch in v:
        if ch != "\n" and (ord(ch) < 32 or 127 <= ord(ch) < 160):
            raise ContentError(f"{name}: caratteri di controllo")
    return v


def image_size(raw: bytes, mime: str) -> "Optional[Tuple[int, int]]":
    """Larghezza e altezza dall'intestazione (IHDR del PNG, SOFn del JPEG), None se non si leggono.
    Serve contro le immagini piccole in byte ma enormi in pixel: il telefono le decodifica."""
    if mime == "image/png":
        if len(raw) < 24 or raw[12:16] != b"IHDR":
            return None
        return int.from_bytes(raw[16:20], "big"), int.from_bytes(raw[20:24], "big")
    i = 2
    while i + 4 <= len(raw):
        if raw[i] != 0xFF:
            return None
        marker = raw[i + 1]
        if marker == 0xFF:  # riempimento
            i += 1
            continue
        if marker in (0xD8, 0x01) or 0xD0 <= marker <= 0xD7:  # senza lunghezza
            i += 2
            continue
        seg = int.from_bytes(raw[i + 2:i + 4], "big")
        if 0xC0 <= marker <= 0xCF and marker not in (0xC4, 0xC8, 0xCC):
            if i + 9 > len(raw):
                return None
            return int.from_bytes(raw[i + 7:i + 9], "big"), int.from_bytes(raw[i + 5:i + 7], "big")
        if marker in (0xD9, 0xDA) or seg < 2:
            return None
        i += 2 + seg
    return None


def _image(v: Any) -> dict[str, str]:
    if not isinstance(v, dict) or set(v) != {"mime", "b64"}:
        raise ContentError("image: servono solo mime e b64")
    mime, b64 = v["mime"], v["b64"]
    if mime not in MAGIC:
        raise ContentError("image: mime non ammesso")
    if not isinstance(b64, str) or not b64:
        raise ContentError("image: b64 mancante")
    # base64 standard; la lunghezza si controlla prima di decodificare
    if len(b64) > (IMAGE_MAX + 2) // 3 * 4 + 4:
        raise ContentError("image: troppo grande")
    try:
        raw = base64.b64decode(b64, validate=True)
    except (binascii.Error, ValueError):
        raise ContentError("image: base64 non valido") from None
    if len(raw) > IMAGE_MAX:
        raise ContentError("image: troppo grande")
    if not raw.startswith(MAGIC[mime]):
        raise ContentError("image: il contenuto non corrisponde al mime")
    size = image_size(raw, mime)
    if size is None or not (1 <= size[0] <= IMAGE_SIDE_MAX and 1 <= size[1] <= IMAGE_SIDE_MAX):
        raise ContentError(f"image: dimensioni illeggibili o lato oltre {IMAGE_SIDE_MAX} px")
    return {"mime": mime, "b64": b64}


def validate_content(c: Any) -> dict[str, Any]:
    """`LensContent` v1 normalizzato (default compresi), oppure ContentError."""
    if not isinstance(c, dict):
        raise ContentError("content: serve un oggetto")
    extra = set(c) - CONTENT_KEYS
    if extra:
        raise ContentError("content: chiavi sconosciute")
    v = c.get("v")
    if v != 1 or isinstance(v, bool):
        raise ContentError("v: deve essere 1")
    kind = c.get("kind")
    if kind not in KINDS:
        raise ContentError("kind: card, list o text")
    out: dict[str, Any] = {"v": 1, "kind": kind}
    if kind == "text":
        out["title"] = _text(c["title"], "title", TITLE_MAX) if "title" in c else TEXT_TITLE
    else:
        if "title" not in c:
            raise ContentError("title: obbligatorio")
        out["title"] = _text(c["title"], "title", TITLE_MAX)
    if kind in ("card", "text"):
        if "body" not in c:
            raise ContentError("body: obbligatorio")
        out["body"] = _text(c["body"], "body", BODY_MAX)
        if "items" in c:
            raise ContentError("items: solo per list")
    else:
        if "body" in c:
            raise ContentError("body: non si usa con list")
        items = c.get("items")
        if not isinstance(items, list) or not 1 <= len(items) <= ITEMS_MAX:
            raise ContentError(f"items: da 1 a {ITEMS_MAX} voci")
        out["items"] = [_text(it, "items", ITEM_MAX) for it in items]
    icon = c.get("icon", "info")
    if icon not in ICONS:
        raise ContentError("icon: valore non ammesso")
    out["icon"] = icon
    if "image" in c:
        if kind != "card":
            raise ContentError("image: solo per card")
        out["image"] = _image(c["image"])
    ttl = c.get("ttl_s", TTL_DEFAULT)
    if not isinstance(ttl, int) or isinstance(ttl, bool) or not TTL_MIN <= ttl <= TTL_MAX:
        raise ContentError(f"ttl_s: intero da {TTL_MIN} a {TTL_MAX}")
    out["ttl_s"] = ttl
    return out


def describe(c: dict[str, Any]) -> str:
    """Riga di log: tipo, titolo accorciato e dimensioni, mai il corpo."""
    title = c.get("title", "")
    short = title if len(title) <= LOG_TITLE else title[:LOG_TITLE - 1] + "…"
    parts = [c.get("kind", "?"), repr(short)]
    if "body" in c:
        parts.append(f"body={len(c['body'])}")
    if "items" in c:
        parts.append(f"items={len(c['items'])}")
    if "image" in c:
        parts.append(f"image={len(c['image']['b64']) * 3 // 4}B")
    parts.append(f"ttl={c.get('ttl_s')}")
    return " ".join(parts)


def clean_source(v: Any) -> str:
    if not isinstance(v, str):
        return "?"
    s = "".join(ch for ch in v if ch.isprintable())[:SOURCE_MAX]
    return s or "?"


# ---- archivio e invio ----------------------------------------------------------------
@dataclass
class _Item:
    content: dict[str, Any]
    created: float
    fut: asyncio.Future[dict[str, Any]] = field(repr=False)


def _wall_ms() -> int:
    return int(time.time() * 1000)


class ShowHub:
    """Contenuti in attesa del telefono: in memoria, al più `store_s`, tolti al primo ack."""

    def __init__(self, phone: Any, ack_timeout: float = SHOW_ACK_TIMEOUT_S,
                 store_s: float = SHOW_STORE_S, rate_per_min: int = SHOW_RATE_PER_MIN,
                 clock: Callable[[], float] = time.monotonic,
                 wall_ms: Callable[[], int] = _wall_ms) -> None:
        self.phone = phone
        self.ack_timeout = ack_timeout
        self.store_s = store_s
        self.clock = clock
        self.wall_ms = wall_ms
        self.rate = SlidingWindow(rate_per_min, 60.0, clock=clock)
        self._items: dict[str, _Item] = {}

    def __len__(self) -> int:
        return len(self._items)

    def prune(self) -> None:
        now = self.clock()
        for sid in [k for k, it in self._items.items() if now - it.created > self.store_s]:
            del self._items[sid]

    def get(self, sid: str) -> dict[str, Any] | None:
        self.prune()
        it = self._items.get(sid)
        return None if it is None else it.content

    def ack(self, sid: str, ok: bool, result: str | None, reason: str | None,
            lat_ms: int | None) -> bool:
        """Ack del telefono; True se qualcuno lo aspettava ancora."""
        it = self._items.pop(sid, None)
        if it is None or it.fut.done():
            return False
        if ok:
            it.fut.set_result({"delivered": True, "result": result or "shown", "lat_ms": lat_ms})
        else:
            it.fut.set_result({"delivered": False, "reason": reason or "phone_error"})
        return True

    def try_rate(self) -> bool:
        return self.rate.hit("all")

    async def send(self, content: dict[str, Any], source: str) -> dict[str, Any]:
        """Contenuto già validato. Esito: delivered true/false con il motivo."""
        desc = describe(content)
        if not self.phone.registered:
            log.info("show %s da %s: nessun telefono registrato", desc, source)
            return {"delivered": False, "reason": "no_phone"}
        self.prune()
        start = self.clock()
        sid = b64u(secrets.token_bytes(16))
        fut: asyncio.Future[dict[str, Any]] = asyncio.get_running_loop().create_future()
        # registrato prima dell'invio: il telefono può scaricare e rispondere prima che
        # Google confermi l'invio
        self._items[sid] = _Item(content, start, fut)
        exp = self.wall_ms() + SHOW_EXP_MS
        sent = await self.phone._push(self.phone._signed("show", "", sid, exp), "high",
                                      SHOW_PUSH_TTL_S, deadline=start + self.ack_timeout)
        if sent != "sent" and not fut.done():
            self._items.pop(sid, None)
            log.warning("show %s da %s: invio FCM non riuscito (%s)", desc, source, sent)
            return {"delivered": False, "reason": sent}
        remaining = max(0.0, start + self.ack_timeout - self.clock())
        if not fut.done():
            await asyncio.wait({fut}, timeout=remaining)
        if fut.done():
            res = fut.result()
            log.info("show %s da %s: %s %s, %d ms", desc, source,
                     "mostrato" if res["delivered"] else "non mostrato",
                     res.get("lat_ms") if res["delivered"] else res.get("reason"),
                     int((self.clock() - start) * 1000))
            return res
        # Il contenuto resta scaricabile fino alla scadenza: se il telefono arriva tardi
        # lo mostra lo stesso (mostrare tardi non fa danni) e riceve {"ok":true}.
        fut.cancel()
        log.warning("show %s da %s: nessun ack in %.0f s", desc, source, self.ack_timeout)
        return {"delivered": False, "reason": "phone_timeout"}


def clean_show_ack(m: dict[str, Any]) -> tuple[bool, str | None, str | None, int | None]:
    lat = m.get("lat_ms")
    lat = lat if isinstance(lat, int) and not isinstance(lat, bool) and lat >= 0 else None
    if m.get("ok") is True:
        return True, "shown", None, lat
    reason = m.get("reason")
    return False, None, reason if reason in PHONE_REASONS else "phone_error", None


# ---- app /svc (porta SVC_PORT, solo 127.0.0.1) -----------------------------------------
SHOW_KEY = web.AppKey("show_hub", ShowHub)
TOKEN_KEY = web.AppKey("show_token", str)


def _jerr(status: int, err: str) -> web.Response:
    return web.json_response({"err": err}, status=status)


@web.middleware
async def svc_guard(request: web.Request, handler):
    if request.match_info.http_exception is not None:
        raise request.match_info.http_exception
    auth = request.headers.get("Authorization", "")
    if not auth.startswith("Bearer ") or not tokens_equal(auth[7:].strip(),
                                                          request.app[TOKEN_KEY]):
        log.warning("svc: token non valido da %s", request.remote)
        return _jerr(401, "auth")
    if request.content_length is not None and request.content_length > SVC_MAX_BODY:
        return _jerr(413, "too_large")
    return await handler(request)


async def svc_show(request: web.Request) -> web.Response:
    hub = request.app[SHOW_KEY]
    try:
        body = await request.read()
    except web.HTTPRequestEntityTooLarge:
        return _jerr(413, "too_large")
    try:
        data = json.loads(body) if body else None
    except ValueError:
        data = None
    if not isinstance(data, dict) or "content" not in data or not set(data) <= {"content",
                                                                                 "source"}:
        return _jerr(400, "bad_request")
    try:
        content = validate_content(data["content"])
    except ContentError as e:
        log.info("svc: contenuto rifiutato (%s)", e)
        return _jerr(400, "bad_request")
    source = clean_source(data.get("source"))
    if not hub.try_rate():
        log.warning("svc: troppi invii, %s da %s rifiutato", content["kind"], source)
        return _jerr(429, "rate")
    return web.json_response(await hub.send(content, source))


def build_svc_app(hub: ShowHub, token: str) -> web.Application:
    if not token:
        raise ValueError("SHOW_TOKEN vuoto")
    app = web.Application(middlewares=[svc_guard], client_max_size=SVC_MAX_BODY)
    app[SHOW_KEY] = hub
    app[TOKEN_KEY] = token
    app.router.add_post("/svc/show", svc_show)
    return app
