"""Mostra sugli occhiali: logica pura di POST /api/tools/show_on_device.

Catena (ai-glasses/DESIGN-fase3-4.md, sezioni 5 e 7.3-7.4):

  Hermes (skill glasses-display) -> POST /api/tools/show_on_device (Bearer AI_AGENT_TOKEN)
  orchestrator                   -> POST GLASSES_SHOW_URL (glasses-remote, 127.0.0.1:5013,
                                    Bearer GLASSES_SHOW_TOKEN)
  glasses-remote                 -> FCM "show" senza contenuto al telefono, che scarica il
                                    contenuto in tailnet, lo mostra sulla lente e risponde

Qui ci sono la validazione del contenuto (LensContent v1, le stesse regole di
glasses-remote e dell'app; dal 15/12 anche `kind:"nav"`, la navigazione avviata da Hermes,
ai-glasses/DESIGN-nav-voce.md 3.3, con la pulizia dell'esito `nav` del telefono), la scelta del device dall'elenco consentito
(GLASSES_DEVICE_IDS), il limite di frequenza per device e la traduzione delle risposte
di glasses-remote. Niente I/O: l'endpoint sta in glasses_show_api.py.

Il codice sta in file nuovi di proposito: l'orchestrator di produzione ha un
tools_api.py diverso da questo repo, e così il deploy è una copia di due file più una
riga in main.py e tre variabili in config.py.
"""
from __future__ import annotations

import base64
import binascii
import re
import time
from collections import deque
from typing import Any, Callable, Deque, Dict, List, Optional, Tuple

ICONS = ("info", "meteo", "casa", "calendario", "posto", "auto", "attenzione", "ok",
         "musica", "cibo", "spesa", "persona")
KINDS = ("card", "list", "text", "nav")
CONTENT_KEYS = frozenset({"v", "kind", "title", "body", "items", "icon", "image", "ttl_s", "nav"})
TITLE_MAX = 60
BODY_MAX = 1200
ITEMS_MAX = 10
ITEM_MAX = 80
IMAGE_MAX = 256_000
IMAGE_SIDE_MAX = 4096      # lato massimo in pixel (PNG compresse da 10000x10000)
TTL_MIN, TTL_MAX, TTL_DEFAULT = 5, 120, 20
TEXT_TITLE = "Jarvis"
MAGIC = {"image/jpeg": b"\xff\xd8\xff", "image/png": b"\x89PNG\r\n\x1a\n"}

RATE_PER_MIN = 6          # invii al minuto per device
SOURCE_MAX = 60
LOG_TITLE = 30

# Motivi che possono arrivare da glasses-remote (telefono e servizio). Gli altri, e ogni
# risposta non prevista, diventano push_failed: Hermes ripiega comunque su Telegram.
PHONE_REASONS = ("disabled", "expired", "fetch_failed", "bad_content", "glasses_disconnected",
                 "not_worn", "folded", "lens_failed", "fgs_denied", "phone_error", "nav_failed")
SERVER_REASONS = ("no_phone", "push_failed", "phone_timeout", "rate", "bad_request")
REASONS = PHONE_REASONS + SERVER_REASONS
# Esiti di un invio riuscito: shown (sulla lente), deferred (dietro una manovra della
# navigazione in corso), done (op di navigazione senza lente: start, stop, status).
RESULTS = ("shown", "deferred", "done")


class ShowError(Exception):
    """Errore con il codice HTTP dell'endpoint (400, 404, 429, 503)."""

    def __init__(self, status: int, message: str):
        super().__init__(message)
        self.status = status


# ---- contenuto ---------------------------------------------------------------------------
def _text(v: Any, name: str, max_len: int) -> str:
    if not isinstance(v, str):
        raise ShowError(400, f"{name}: serve una stringa")
    if not v.strip():
        raise ShowError(400, f"{name}: vuoto")
    if len(v) > max_len:
        raise ShowError(400, f"{name}: più di {max_len} caratteri")
    for ch in v:
        o = ord(ch)
        if ch != "\n" and (o < 32 or 127 <= o < 160):
            raise ShowError(400, f"{name}: caratteri di controllo (ammesso solo a capo)")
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


def _image(v: Any) -> Dict[str, str]:
    if not isinstance(v, dict) or set(v) != {"mime", "b64"}:
        raise ShowError(400, "image: servono solo mime e b64")
    mime, b64 = v["mime"], v["b64"]
    if mime not in MAGIC:
        raise ShowError(400, "image: mime image/jpeg o image/png")
    if not isinstance(b64, str) or not b64:
        raise ShowError(400, "image: b64 mancante")
    if len(b64) > (IMAGE_MAX + 2) // 3 * 4 + 4:
        raise ShowError(400, f"image: più di {IMAGE_MAX} byte")
    try:
        raw = base64.b64decode(b64, validate=True)
    except (binascii.Error, ValueError):
        raise ShowError(400, "image: base64 non valido") from None
    if len(raw) > IMAGE_MAX:
        raise ShowError(400, f"image: più di {IMAGE_MAX} byte")
    if not raw.startswith(MAGIC[mime]):
        raise ShowError(400, "image: il file non è del tipo dichiarato")
    size = image_size(raw, mime)
    if size is None or not (1 <= size[0] <= IMAGE_SIDE_MAX and 1 <= size[1] <= IMAGE_SIDE_MAX):
        raise ShowError(400, f"image: dimensioni illeggibili o lato oltre {IMAGE_SIDE_MAX} px")
    return {"mime": mime, "b64": b64}


def _bad(message: str) -> ShowError:
    return ShowError(400, message)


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


def _ttl(c: Dict[str, Any], default: Optional[int]) -> Optional[int]:
    ttl = c.get("ttl_s", default)
    if ttl is None:
        return None
    if not isinstance(ttl, int) or isinstance(ttl, bool) or not TTL_MIN <= ttl <= TTL_MAX:
        raise ShowError(400, f"ttl_s: intero da {TTL_MIN} a {TTL_MAX}")
    return ttl


def validate_content(c: Any) -> Dict[str, Any]:
    """LensContent v1 normalizzato (default compresi), oppure ShowError(400)."""
    if not isinstance(c, dict):
        raise ShowError(400, "content: serve un oggetto")
    extra = sorted(set(c) - CONTENT_KEYS)
    if extra:
        raise ShowError(400, f"content: chiavi sconosciute {extra}")
    v = c.get("v")
    if v != 1 or isinstance(v, bool):
        raise ShowError(400, "v: deve essere 1")
    kind = c.get("kind")
    if kind not in KINDS:
        raise ShowError(400, "kind: card, list, text o nav")
    if kind == "nav":
        # navigazione (3.3.1): solo il blocco nav e, facoltativo, ttl_s (TTL della lista,
        # default 45 s applicato dall'app); niente titolo, testo, voci, icona o immagine
        for key in NAV_FORBIDDEN:
            if key in c:
                raise ShowError(400, f"{key}: non si usa con nav")
        if "nav" not in c:
            raise ShowError(400, "nav: obbligatorio con kind nav")
        out_nav: Dict[str, Any] = {"v": 1, "kind": "nav", "nav": validate_nav(c["nav"])}
        ttl = _ttl(c, None)
        if ttl is not None:
            out_nav["ttl_s"] = ttl
        return out_nav
    if "nav" in c:
        raise ShowError(400, "nav: solo con kind nav")
    out: Dict[str, Any] = {"v": 1, "kind": kind}
    if kind == "text":
        out["title"] = _text(c["title"], "title", TITLE_MAX) if "title" in c else TEXT_TITLE
    else:
        if "title" not in c:
            raise ShowError(400, "title: obbligatorio per card e list")
        out["title"] = _text(c["title"], "title", TITLE_MAX)
    if kind in ("card", "text"):
        if "body" not in c:
            raise ShowError(400, "body: obbligatorio per card e text")
        out["body"] = _text(c["body"], "body", BODY_MAX)
        if "items" in c:
            raise ShowError(400, "items: solo per list")
    else:
        if "body" in c:
            raise ShowError(400, "body: non si usa con list")
        items = c.get("items")
        if not isinstance(items, list) or not 1 <= len(items) <= ITEMS_MAX:
            raise ShowError(400, f"items: da 1 a {ITEMS_MAX} voci")
        out["items"] = [_text(it, "items", ITEM_MAX) for it in items]
    icon = c.get("icon", "info")
    if icon not in ICONS:
        raise ShowError(400, f"icon: una tra {', '.join(ICONS)}")
    out["icon"] = icon
    if "image" in c:
        if kind != "card":
            raise ShowError(400, "image: solo per card")
        out["image"] = _image(c["image"])
    out["ttl_s"] = _ttl(c, TTL_DEFAULT)
    return out


def describe(c: Dict[str, Any]) -> str:
    """Per i log: tipo, titolo accorciato e dimensioni, mai il corpo (per nav l'op e la
    lunghezza della query, mai la query)."""
    if c.get("kind") == "nav":
        nav = c.get("nav") or {}
        parts = ["nav", f"op={nav.get('op', '?')}"]
        if "query" in nav:
            parts.append(f"query={len(nav['query'])}")
        return " ".join(parts)
    title = c.get("title", "")
    short = title if len(title) <= LOG_TITLE else title[:LOG_TITLE - 1] + "…"
    parts = [str(c.get("kind", "?")), f"«{short}»"]
    if "body" in c:
        parts.append(f"body={len(c['body'])}")
    if "items" in c:
        parts.append(f"items={len(c['items'])}")
    if "image" in c:
        parts.append(f"image={len(c['image']['b64']) * 3 // 4}B")
    return " ".join(parts)


def clean_source(v: Optional[str]) -> str:
    if not isinstance(v, str):
        return "hermes"
    s = "".join(ch for ch in v if ch.isprintable()).strip()[:SOURCE_MAX]
    return s or "hermes"


# Gli occhiali sono di Marco: un profilo Hermes diverso da hermes-marco (Ada, Giorgio, dark,
# shared) non ci mette niente. `source` lo dichiara il chiamante, quindi è solo una rete contro
# gli sbagli (la skill sta solo nel profilo di Marco), non un controllo di sicurezza.
OWNER_PROFILE = "hermes-marco"


def source_allowed(source: str) -> bool:
    prof = source.split(":", 1)[0].strip().lower()
    return not prof.startswith("hermes-") or prof == OWNER_PROFILE


# ---- device ------------------------------------------------------------------------------
def normalize_device_id(v: str) -> str:
    return v.strip().replace(":", "").upper()


def parse_device_ids(raw: Optional[str]) -> List[str]:
    out: List[str] = []
    for part in (raw or "").split(","):
        d = normalize_device_id(part)
        if d and d not in out:
            out.append(d)
    return out


def resolve_device(device_id: Optional[str], allowed: List[str]) -> str:
    """Device di destinazione: elenco vuoto 503, fuori elenco 404, senza id il primo."""
    if not allowed:
        raise ShowError(503, "mostra sugli occhiali non configurato (GLASSES_DEVICE_IDS vuoto)")
    if device_id is None or not str(device_id).strip():
        return allowed[0]
    d = normalize_device_id(str(device_id))
    if d not in allowed:
        raise ShowError(404, "device non abilitato a mostrare contenuti")
    return d


class RateLimiter:
    """Al più `limit` invii in `window_s` secondi per device (finestra scorrevole)."""

    def __init__(self, limit: int = RATE_PER_MIN, window_s: float = 60.0,
                 clock: Callable[[], float] = time.monotonic):
        self.limit = limit
        self.window_s = window_s
        self.clock = clock
        self._hits: Dict[str, Deque[float]] = {}

    def hit(self, key: str) -> bool:
        now = self.clock()
        q = self._hits.setdefault(key, deque())
        while q and now - q[0] >= self.window_s:
            q.popleft()
        if len(q) >= self.limit:
            return False
        q.append(now)
        return True


# ---- risposte ------------------------------------------------------------------------------
def translate(status: Optional[int], body: Any, device_id: str) -> Dict[str, Any]:
    """Risposta di glasses-remote (status None = errore di rete) -> risposta dell'endpoint.

    Sempre 200 verso Hermes con delivered true/false: il ripiego lo decide lui. `result` è
    shown, deferred o done; il blocco `nav` (navigazione, anche con delivered false) passa
    ripulito da clean_nav.
    """
    if status == 200 and isinstance(body, dict):
        nav = clean_nav(body.get("nav"))   # ripulito di nuovo: l'orchestrator non si fida a metà
        if body.get("delivered") is True:
            result = body.get("result")
            out: Dict[str, Any] = {"delivered": True,
                                   "result": result if result in RESULTS else "shown",
                                   "device_id": device_id}
            lat = body.get("lat_ms")
            if isinstance(lat, int) and not isinstance(lat, bool):
                out["lat_ms"] = lat
        else:
            reason = body.get("reason")
            out = {"delivered": False, "device_id": device_id,
                   "reason": reason if reason in REASONS else "push_failed"}
        if nav is not None:
            out["nav"] = nav
        return out
    if status == 429:
        reason = "rate"
    elif status == 400:
        reason = "bad_request"
    else:
        reason = "push_failed"  # 401 (token), 413, 5xx, rete, risposta illeggibile
    return {"delivered": False, "reason": reason, "device_id": device_id}
