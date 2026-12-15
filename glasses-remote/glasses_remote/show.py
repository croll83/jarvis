"""Mostra sugli occhiali fuori dalla live (DESIGN-fase3-4.md, sezioni 5 e 7.3-7.4).

Catena: l'orchestrator chiama `POST /svc/show` (porta SVC_PORT, solo 127.0.0.1, Bearer
`SHOW_TOKEN`); il servizio tiene il contenuto in memoria e manda al telefono un FCM ad alta
priorità `t:"show"` con solo id, orario e firma; il telefono scarica il contenuto con
`GET /phone/show/<id>` in tailnet, lo mostra sulla lente e risponde con
`POST /phone/show/ack`. Google non vede mai il contenuto.

Il contenuto (`LensContent` v1) si valida qui con le stesse regole dell'orchestrator e
dell'app. Nei log finiscono solo tipo, titolo accorciato e dimensioni, mai il corpo.

Navigazione (ai-glasses/DESIGN-nav-voce.md 3.3): `kind:"nav"` porta un blocco `nav` (cerca,
scegli, avvia, ferma, stato). Il telefono fa la ricerca e risponde nell'ack con l'esito `nav`
(risultati compresi, anche quando la lente non c'è); qui si ripulisce con `clean_nav` e torna
all'orchestrator. Nei log solo op, stato, fase e numero di risultati, mai query né nomi.
"""

from __future__ import annotations

import asyncio
import base64
import binascii
import json
import logging
import re
import secrets
import time
from dataclasses import dataclass, field
from typing import Any, Callable, Dict, Optional, Tuple

from aiohttp import web

from .auth import SlidingWindow, b64u, tokens_equal

log = logging.getLogger("glasses_remote.show")

# ---- LensContent v1 (7.3) -------------------------------------------------------
ICONS = ("info", "meteo", "casa", "calendario", "posto", "auto", "attenzione", "ok",
         "musica", "cibo", "spesa", "persona")
KINDS = ("card", "list", "text", "nav")
CONTENT_KEYS = frozenset({"v", "kind", "title", "body", "items", "icon", "image", "ttl_s", "nav"})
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
                 "not_worn", "folded", "lens_failed", "fgs_denied", "nav_failed")
# esiti di un ack riuscito: shown (sulla lente), deferred (dietro una manovra della
# navigazione in corso), done (op di navigazione senza lente: start, stop, status)
PHONE_RESULTS = ("shown", "deferred", "done")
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


def _bad(message: str) -> ContentError:
    return ContentError(message)


# ---- navigazione (ai-glasses/DESIGN-nav-voce.md 3.1 e 3.3) --------------------------------
# Stesso blocco nell'orchestrator (glasses_show.py) e in glasses-remote (show.py): la richiesta
# `content.nav` si valida come nell'app (LensContent.parse) e l'esito del telefono si ripulisce
# prima di passarlo a Hermes. Il blocco non porta mai coordinate; nei log vanno solo op, stato,
# fase, lente e numero di risultati, mai la query, i nomi o gli indirizzi.
NAV_OPS = ("search", "choose", "start", "stop", "status")
NAV_MODES = ("driving", "walking", "cycling")
NAV_KEYS = {
    "search": frozenset({"op", "query", "mode", "nearby", "open_now"}),
    "choose": frozenset({"op", "n", "mode", "pick"}),
    "start": frozenset({"op", "n", "mode", "pick"}),
    "stop": frozenset({"op"}),
    "status": frozenset({"op"}),
}
NAV_FORBIDDEN = ("title", "body", "items", "icon", "image")
NAV_QUERY_MAX = 120
NAV_N_MAX = 4
NAV_STATUSES = ("ok", "no_location", "no_results", "search_failed", "no_key", "terms", "no_pick",
                "bad_index", "not_navigating", "start_failed", "needs_phone", "disabled", "bad_args")
NAV_STAGES = ("list", "confirm", "replace", "started", "routing", "stopped", "none")
NAV_LENS = ("shown", "pending", "none")
NAV_MODE_WHY = ("spoken", "near", "far", "unknown", "changed")
NAV_STATES = ("idle", "routing", "guiding", "arrived", "error")
NAV_NAME_MAX, NAV_ADDRESS_MAX, NAV_MESSAGE_MAX = 80, 120, 120
NAV_DISTANCE_MAX, NAV_ETA_MAX, NAV_REMAINING_S_MAX = 20_000_000, 10_000, 360_000
NAV_RESULTS_SCAN = 20      # voci lette al più da un ack (poi ne restano al più NAV_N_MAX)
RE_NAV_PICK = re.compile(r"[a-z0-9]{6}")
RE_NAV_PLACE_ID = re.compile(r"[A-Za-z0-9_-]{1,256}")
RE_NAV_ETA = re.compile(r"(?:[01][0-9]|2[0-3]):[0-5][0-9]")


def _is_int(v: Any) -> bool:
    return isinstance(v, int) and not isinstance(v, bool)


def _is_control(ch: str) -> bool:
    o = ord(ch)
    return o < 32 or 127 <= o < 160


def validate_nav(nav: Any) -> Dict[str, Any]:
    """Blocco `nav` di una richiesta (3.1.1) normalizzato, oppure errore 400."""
    if not isinstance(nav, dict):
        raise _bad("nav: serve un oggetto")
    op = nav.get("op")
    if op not in NAV_OPS:
        raise _bad("nav.op: search, choose, start, stop o status")
    if set(nav) - NAV_KEYS[op]:
        raise _bad(f"nav: chiavi non ammesse con op {op}")
    out: Dict[str, Any] = {"op": op}
    if op == "search":
        q = nav.get("query")
        if not isinstance(q, str) or not q.strip():
            raise _bad("nav.query: obbligatoria con search")
        if len(q) > NAV_QUERY_MAX:
            raise _bad(f"nav.query: più di {NAV_QUERY_MAX} caratteri")
        if any(_is_control(ch) for ch in q):
            raise _bad("nav.query: caratteri di controllo")
        out["query"] = q
        for key in ("nearby", "open_now"):
            if key in nav:
                if not isinstance(nav[key], bool):
                    raise _bad(f"nav.{key}: true o false")
                out[key] = nav[key]
    if "mode" in nav:
        if nav["mode"] not in NAV_MODES:
            raise _bad("nav.mode: driving, walking o cycling")
        out["mode"] = nav["mode"]
    if op in ("choose", "start"):
        if "n" in nav:
            if not _is_int(nav["n"]) or not 1 <= nav["n"] <= NAV_N_MAX:
                raise _bad(f"nav.n: intero da 1 a {NAV_N_MAX}")
            out["n"] = nav["n"]
        if "pick" in nav:
            if not isinstance(nav["pick"], str) or not RE_NAV_PICK.fullmatch(nav["pick"]):
                raise _bad("nav.pick: 6 caratteri a-z o 0-9")
            out["pick"] = nav["pick"]
        if op == "choose" and "n" not in out and "mode" not in out:
            raise _bad("nav: choose vuole n o mode")
    return out


def _nav_str(v: Any, max_len: int) -> Optional[str]:
    """Stringa senza caratteri di controllo né spazi doppi, tagliata; None se non è una stringa."""
    if not isinstance(v, str):
        return None
    s = " ".join("".join(" " if _is_control(ch) else ch for ch in v).split())
    return s[:max_len].rstrip()


def _nav_int(v: Any, lo: int, hi: int) -> Optional[int]:
    return v if _is_int(v) and lo <= v <= hi else None


def _nav_result(r: Any) -> Optional[Dict[str, Any]]:
    if not isinstance(r, dict):
        return None
    n = _nav_int(r.get("n"), 1, NAV_N_MAX)
    name = _nav_str(r.get("name"), NAV_NAME_MAX)
    if n is None or not name:
        return None
    out: Dict[str, Any] = {"n": n, "name": name,
                           "address": _nav_str(r.get("address"), NAV_ADDRESS_MAX) or "",
                           "distance_m": _nav_int(r.get("distance_m"), 0, NAV_DISTANCE_MAX)}
    if r.get("mode") in NAV_MODES:
        out["mode"] = r["mode"]
    out["eta_min"] = _nav_int(r.get("eta_min"), 0, NAV_ETA_MAX)
    pid = r.get("place_id")
    if isinstance(pid, str) and RE_NAV_PLACE_ID.fullmatch(pid):
        out["place_id"] = pid
    return out


def _nav_state(st: Any) -> Optional[Dict[str, Any]]:
    if not isinstance(st, dict) or st.get("state") not in NAV_STATES:
        return None
    out: Dict[str, Any] = {"state": st["state"]}
    dest = _nav_str(st.get("destination"), NAV_NAME_MAX)
    if dest:
        out["destination"] = dest
    if st.get("mode") in NAV_MODES:
        out["mode"] = st["mode"]
    for key, hi in (("remaining_m", NAV_DISTANCE_MAX), ("remaining_s", NAV_REMAINING_S_MAX)):
        val = _nav_int(st.get(key), 0, hi)
        if val is not None:
            out[key] = val
    if isinstance(st.get("eta"), str) and RE_NAV_ETA.fullmatch(st["eta"]):
        out["eta"] = st["eta"]
    msg = _nav_str(st.get("message"), NAV_MESSAGE_MAX)
    if msg:
        out["message"] = msg
    return out


def clean_nav(v: Any) -> Optional[Dict[str, Any]]:
    """Esito `nav` del telefono (3.1.2) ripulito (3.3.3): chiavi note, tipi controllati, stringhe
    tagliate, al più 4 risultati validi. None se il blocco è illeggibile: l'ack vale lo stesso."""
    if not isinstance(v, dict) or v.get("op") not in NAV_OPS or v.get("status") not in NAV_STATUSES:
        return None
    out: Dict[str, Any] = {"op": v["op"], "status": v["status"]}
    for key, allowed in (("stage", NAV_STAGES), ("lens", NAV_LENS)):
        if v.get(key) in allowed:
            out[key] = v[key]
    if "worn" in v and (v["worn"] is None or isinstance(v["worn"], bool)):
        out["worn"] = v["worn"]
    if isinstance(v.get("pick"), str) and RE_NAV_PICK.fullmatch(v["pick"]):
        out["pick"] = v["pick"]
    if v.get("mode_why") in NAV_MODE_WHY:
        out["mode_why"] = v["mode_why"]
    if isinstance(v.get("results"), list):
        res = [x for x in map(_nav_result, v["results"][:NAV_RESULTS_SCAN]) if x is not None]
        out["results"] = res[:NAV_N_MAX]
    chosen = _nav_int(v.get("chosen"), 1, NAV_N_MAX)
    if chosen is not None:
        out["chosen"] = chosen
    if v.get("mode") in NAV_MODES:
        out["mode"] = v["mode"]
    cur = v.get("current")
    if isinstance(cur, dict):
        dest = _nav_str(cur.get("destination"), NAV_NAME_MAX)
        if dest:
            out["current"] = {"destination": dest}
            if cur.get("mode") in NAV_MODES:
                out["current"]["mode"] = cur["mode"]
    state = _nav_state(v.get("state"))
    if state is not None:
        out["state"] = state
    msg = _nav_str(v.get("message"), NAV_MESSAGE_MAX)
    if msg:
        out["message"] = msg
    return out


def nav_log(nav: Optional[Dict[str, Any]]) -> str:
    """Per i log: op, stato, fase, lente e numero di risultati di un esito già ripulito."""
    if not nav:
        return ""
    parts = [f"op={nav.get('op')}", f"status={nav.get('status')}"]
    for key in ("stage", "lens"):
        if key in nav:
            parts.append(f"{key}={nav[key]}")
    if "results" in nav:
        parts.append(f"results={len(nav['results'])}")
    return "nav " + " ".join(parts)


def _ttl(c: dict[str, Any], default: Optional[int]) -> Optional[int]:
    ttl = c.get("ttl_s", default)
    if ttl is None:
        return None
    if not isinstance(ttl, int) or isinstance(ttl, bool) or not TTL_MIN <= ttl <= TTL_MAX:
        raise ContentError(f"ttl_s: intero da {TTL_MIN} a {TTL_MAX}")
    return ttl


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
        raise ContentError("kind: card, list, text o nav")
    if kind == "nav":
        # solo il blocco nav e, facoltativo, ttl_s (default 45 s applicato dall'app)
        for key in NAV_FORBIDDEN:
            if key in c:
                raise ContentError(f"{key}: non si usa con nav")
        if "nav" not in c:
            raise ContentError("nav: obbligatorio con kind nav")
        out_nav: dict[str, Any] = {"v": 1, "kind": "nav", "nav": validate_nav(c["nav"])}
        ttl = _ttl(c, None)
        if ttl is not None:
            out_nav["ttl_s"] = ttl
        return out_nav
    if "nav" in c:
        raise ContentError("nav: solo con kind nav")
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
    out["ttl_s"] = _ttl(c, TTL_DEFAULT)
    return out


def describe(c: dict[str, Any]) -> str:
    """Riga di log: tipo, titolo accorciato e dimensioni, mai il corpo (per nav l'op e la
    lunghezza della query, mai la query)."""
    if c.get("kind") == "nav":
        nav = c.get("nav") or {}
        parts = ["nav", f"op={nav.get('op', '?')}"]
        if "query" in nav:
            parts.append(f"query={len(nav['query'])}")
        if "ttl_s" in c:
            parts.append(f"ttl={c['ttl_s']}")
        return " ".join(parts)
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
            lat_ms: int | None, nav: dict[str, Any] | None = None) -> bool:
        """Ack del telefono (`nav` già ripulito); True se qualcuno lo aspettava ancora."""
        it = self._items.pop(sid, None)
        if it is None or it.fut.done():
            return False
        res: dict[str, Any]
        if ok:
            res = {"delivered": True, "result": result or "shown", "lat_ms": lat_ms}
        else:
            res = {"delivered": False, "reason": reason or "phone_error"}
        if nav is not None:
            res["nav"] = nav
        it.fut.set_result(res)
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
            nav_desc = nav_log(res.get("nav"))
            log.info("show %s da %s: %s %s, %d ms%s", desc, source,
                     res["result"] if res["delivered"] else "non mostrato",
                     res.get("lat_ms") if res["delivered"] else res.get("reason"),
                     int((self.clock() - start) * 1000), f", {nav_desc}" if nav_desc else "")
            return res
        # Il contenuto resta scaricabile fino alla scadenza: se il telefono arriva tardi
        # lo mostra lo stesso (mostrare tardi non fa danni) e riceve {"ok":true}.
        fut.cancel()
        log.warning("show %s da %s: nessun ack in %.0f s", desc, source, self.ack_timeout)
        return {"delivered": False, "reason": "phone_timeout"}


def clean_show_ack(m: dict[str, Any]) -> tuple[bool, str | None, str | None, int | None,
                                               dict[str, Any] | None]:
    """(ok, result, reason, lat_ms, nav) dall'ack del telefono. `result` è shown, deferred o
    done (altro: shown); `nav` è l'esito della navigazione ripulito, None se assente o
    illeggibile (l'ack vale lo stesso)."""
    lat = m.get("lat_ms")
    lat = lat if isinstance(lat, int) and not isinstance(lat, bool) and lat >= 0 else None
    nav = clean_nav(m.get("nav"))
    if m.get("ok") is True:
        result = m.get("result")
        return True, result if result in PHONE_RESULTS else "shown", None, lat, nav
    reason = m.get("reason")
    return False, None, reason if reason in PHONE_REASONS else "phone_error", None, nav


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
