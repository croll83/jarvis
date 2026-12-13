"""Mostra sugli occhiali: logica pura di POST /api/tools/show_on_device.

Catena (ai-glasses/DESIGN-fase3-4.md, sezioni 5 e 7.3-7.4):

  Hermes (skill glasses-display) -> POST /api/tools/show_on_device (Bearer AI_AGENT_TOKEN)
  orchestrator                   -> POST GLASSES_SHOW_URL (glasses-remote, 127.0.0.1:5013,
                                    Bearer GLASSES_SHOW_TOKEN)
  glasses-remote                 -> FCM "show" senza contenuto al telefono, che scarica il
                                    contenuto in tailnet, lo mostra sulla lente e risponde

Qui ci sono la validazione del contenuto (LensContent v1, le stesse regole di
glasses-remote e dell'app), la scelta del device dall'elenco consentito
(GLASSES_DEVICE_IDS), il limite di frequenza per device e la traduzione delle risposte
di glasses-remote. Niente I/O: l'endpoint sta in glasses_show_api.py.

Il codice sta in file nuovi di proposito: l'orchestrator di produzione ha un
tools_api.py diverso da questo repo, e così il deploy è una copia di due file più una
riga in main.py e tre variabili in config.py.
"""
from __future__ import annotations

import base64
import binascii
import time
from collections import deque
from typing import Any, Callable, Deque, Dict, List, Optional, Tuple

ICONS = ("info", "meteo", "casa", "calendario", "posto", "auto", "attenzione", "ok",
         "musica", "cibo", "spesa", "persona")
KINDS = ("card", "list", "text")
CONTENT_KEYS = frozenset({"v", "kind", "title", "body", "items", "icon", "image", "ttl_s"})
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
                 "not_worn", "folded", "lens_failed", "fgs_denied", "phone_error")
SERVER_REASONS = ("no_phone", "push_failed", "phone_timeout", "rate", "bad_request")
REASONS = PHONE_REASONS + SERVER_REASONS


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
        raise ShowError(400, "kind: card, list o text")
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
    ttl = c.get("ttl_s", TTL_DEFAULT)
    if not isinstance(ttl, int) or isinstance(ttl, bool) or not TTL_MIN <= ttl <= TTL_MAX:
        raise ShowError(400, f"ttl_s: intero da {TTL_MIN} a {TTL_MAX}")
    out["ttl_s"] = ttl
    return out


def describe(c: Dict[str, Any]) -> str:
    """Per i log: tipo, titolo accorciato e dimensioni, mai il corpo."""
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

    Sempre 200 verso Hermes con delivered true/false: il ripiego lo decide lui.
    """
    if status == 200 and isinstance(body, dict):
        if body.get("delivered") is True:
            out: Dict[str, Any] = {"delivered": True, "result": "shown", "device_id": device_id}
            lat = body.get("lat_ms")
            if isinstance(lat, int) and not isinstance(lat, bool):
                out["lat_ms"] = lat
            return out
        reason = body.get("reason")
        return {"delivered": False, "device_id": device_id,
                "reason": reason if reason in REASONS else "push_failed"}
    if status == 429:
        reason = "rate"
    elif status == 400:
        reason = "bad_request"
    else:
        reason = "push_failed"  # 401 (token), 413, 5xx, rete, risposta illeggibile
    return {"delivered": False, "reason": reason, "device_id": device_id}
