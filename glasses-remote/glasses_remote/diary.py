"""Diario remoto dell'app (DIAGNOSI-066.md, sezione 7): `POST /phone/diary`.

Il telefono manda a lotti eventi brevi (stati del canale delle invocazioni, `LaunchApp`
ricevuti, esiti di `sendSuccess`/`sendFailure`, transizioni di `RouteGuard`, rotta audio
all'avvio della live). Il servizio li scrive nel log, una riga `diario` per evento, e non
ne fa altro: nessuno stato, nessuna logica. Serve a incrociare l'ora di una prova con
quello che l'app ha visto, senza adb.

Corpo (al massimo DIARY_MAX_BODY byte, Bearer come gli altri `/phone/*`):

    {"v":1,"app":"0.6.7-glasses",
     "events":[{"t":<epoch ms>,"seq":<int>,"k":"<tipo>","d":{<campo>:<valore>,...}}]}

Regole, e tutto il resto si rifiuta con 400 (il telefono scarta il lotto, ripeterlo non
serve):
- solo le chiavi elencate, `v` = 1, `app` breve, da 1 a DIARY_MAX_EVENTS eventi;
- `t` in millisecondi epoch, `seq` intero non negativo, `k` e le chiavi di `d` secondo
  RE_KEY (`[a-z_]{1,24}`), `d` piatto con al massimo DIARY_MAX_FIELDS campi;
- valori solo stringa, numero o booleano; le stringhe si accorciano a STR_MAX caratteri,
  i decimali a 3 cifre;
- chiavi che indicano coordinate, segreti o trascrizioni (FORBIDDEN_PARTS) rifiutano il
  lotto; stringhe che sembrano coordinate o token si sostituiscono con "[redatto]".

Limite di frequenza: RATE_REQ richieste al minuto e RATE_EVENTS eventi in 10 minuti; oltre,
429 con `retry_s` e il telefono tiene il lotto per dopo.
"""

from __future__ import annotations

import json
import logging
import math
import re
import time
from typing import Any, Callable

from aiohttp import web

from .auth import SlidingWindow

log = logging.getLogger("glasses_remote.diario")

DIARY_MAX_BODY = 16 * 1024
DIARY_MAX_EVENTS = 50
DIARY_MAX_FIELDS = 16
STR_MAX = 120
APP_MAX = 40
RATE_REQ = 12           # richieste al minuto
RATE_EVENTS = 600       # eventi in 10 minuti (uno al secondo in media)
REJECT_LOG_S = 60.0     # al più una riga di avviso al minuto per i rifiuti ripetuti

TOP_KEYS = frozenset({"v", "app", "events"})
EVENT_KEYS = frozenset({"t", "seq", "k", "d"})
# Sempre con fullmatch: con ^...$ e match un "\n" finale passerebbe e spezzerebbe la riga di log
RE_KEY = re.compile(r"[a-z_]{1,24}")
RE_APP = re.compile(r"[A-Za-z0-9._+-]{1,40}")
T_MIN = 1_577_836_800_000    # 2020-01-01
T_MAX = 4_102_444_800_000    # 2100-01-01
INT_MAX = 2 ** 53

# Parti di chiave (separate da "_") che non devono mai arrivare: coordinate, segreti,
# trascrizioni. "lat" da solo è vietato come chiave intera, ma "lat_ms" (latenza) resta
# ammesso come negli altri endpoint.
FORBIDDEN_PARTS = frozenset({
    "latitude", "longitude", "lon", "lng", "coord", "coords", "gps", "geo", "position",
    "token", "secret", "password", "pwd", "auth", "bearer", "sig", "fid", "cookie",
    "transcript", "transcription", "utterance", "stt", "speech",
})
FORBIDDEN_KEYS = frozenset({"lat", "loc", "location"})

# coppia di decimali con almeno 3 cifre dopo la virgola: "45.4642,9.1900"
RE_COORDS = re.compile(r"-?\d{1,3}\.\d{3,}\s*[,;/ ]\s*-?\d{1,3}\.\d{3,}")
# sequenza lunga senza spazi con lettere e cifre: token, FID, chiavi
RE_TOKENISH = re.compile(r"[A-Za-z0-9_\-+/=:]{24,}")
REDACTED = "[redatto]"


class DiaryError(ValueError):
    """Lotto rifiutato: `code` va nella risposta e nel log, mai il contenuto."""

    def __init__(self, code: str) -> None:
        super().__init__(code)
        self.code = code


def _is_int(v: Any) -> bool:
    return isinstance(v, int) and not isinstance(v, bool)


def forbidden_key(key: str) -> bool:
    return key in FORBIDDEN_KEYS or any(p in FORBIDDEN_PARTS for p in key.split("_"))


def _tokenish(m: re.Match[str]) -> str:
    s = m.group(0)
    has_digit = any(c.isdigit() for c in s)
    has_alpha = any(c.isalpha() for c in s)
    return REDACTED if has_digit and has_alpha else s


def clean_str(s: str) -> str:
    """Senza caratteri di controllo, coordinate e token, al massimo STR_MAX caratteri."""
    s = "".join(ch if ch.isprintable() else " " for ch in s)
    s = RE_COORDS.sub(REDACTED, s)
    s = RE_TOKENISH.sub(_tokenish, s)
    return s[:STR_MAX]


def _clean_value(v: Any) -> str | int | float | bool:
    if isinstance(v, bool):
        return v
    if _is_int(v):
        if abs(v) > INT_MAX:
            raise DiaryError("bad_value")
        return v
    if isinstance(v, float):
        if not math.isfinite(v):
            raise DiaryError("bad_value")
        return round(v, 3)
    if isinstance(v, str):
        return clean_str(v)
    raise DiaryError("bad_value")


def validate(m: Any) -> tuple[str, list[dict[str, Any]]]:
    """App e eventi puliti, oppure DiaryError."""
    if not isinstance(m, dict) or set(m) != TOP_KEYS:
        raise DiaryError("bad_shape")
    if not _is_int(m["v"]) or m["v"] != 1:
        raise DiaryError("bad_version")
    app = m["app"]
    if not isinstance(app, str) or not RE_APP.fullmatch(app):
        raise DiaryError("bad_app")
    events = m["events"]
    if not isinstance(events, list) or not events:
        raise DiaryError("bad_events")
    if len(events) > DIARY_MAX_EVENTS:
        raise DiaryError("too_many_events")
    out = []
    for e in events:
        if not isinstance(e, dict) or not {"t", "seq", "k"} <= set(e) <= EVENT_KEYS:
            raise DiaryError("bad_event")
        t, seq, k = e["t"], e["seq"], e["k"]
        if not _is_int(t) or not T_MIN <= t <= T_MAX:
            raise DiaryError("bad_time")
        if not _is_int(seq) or not 0 <= seq <= INT_MAX:
            raise DiaryError("bad_seq")
        if not isinstance(k, str) or not RE_KEY.fullmatch(k):
            raise DiaryError("bad_kind")
        d = e.get("d", {})
        if not isinstance(d, dict) or len(d) > DIARY_MAX_FIELDS:
            raise DiaryError("bad_fields")
        fields: dict[str, Any] = {}
        for key, v in d.items():
            if not isinstance(key, str) or not RE_KEY.fullmatch(key):
                raise DiaryError("bad_key")
            if forbidden_key(key):
                raise DiaryError("forbidden_key")
            fields[key] = _clean_value(v)
        out.append({"t": t, "seq": seq, "k": k, "d": fields})
    return app, out


def _fmt_value(v: str | int | float | bool) -> str:
    if isinstance(v, bool):
        return "true" if v else "false"
    if isinstance(v, str):
        # tra virgolette e con gli escape JSON: niente righe spezzate né campi finti
        return json.dumps(v, ensure_ascii=False)
    return repr(v)


def _fmt_time(t_ms: int) -> str:
    return time.strftime("%Y-%m-%dT%H:%M:%S", time.gmtime(t_ms // 1000)) + f".{t_ms % 1000:03d}Z"


def format_event(app: str, e: dict[str, Any], now_ms: int) -> str:
    """Una riga: `diario seq=.. k=.. t=..Z rit_s=.. app=.. campo=valore ...`."""
    parts = [f"diario seq={e['seq']} k={e['k']} t={_fmt_time(e['t'])}",
             f"rit_s={max(-9999, min(999_999, (now_ms - e['t']) // 1000))}", f"app={app}"]
    parts += [f"{key}={_fmt_value(v)}" for key, v in e["d"].items()]
    return " ".join(parts)


class Diary:
    def __init__(self, clock: Callable[[], float], wall_ms: Callable[[], int]) -> None:
        self.clock = clock
        self.wall_ms = wall_ms
        self.req = SlidingWindow(RATE_REQ, 60.0, lambda: self.clock())
        self.events = SlidingWindow(RATE_EVENTS, 600.0, lambda: self.clock())
        self._rejected = 0
        self._reject_logged: float | None = None

    def _note_reject(self, what: str) -> None:
        self._rejected += 1
        now = self.clock()
        if self._reject_logged is None or now - self._reject_logged >= REJECT_LOG_S:
            log.warning("diario: %s (%d rifiuti dall'ultimo avviso)", what, self._rejected)
            self._rejected = 0
            self._reject_logged = now

    def _retry_s(self, w: SlidingWindow) -> int:
        q = w._hits.get("phone")
        if not q:
            return 1
        return max(1, math.ceil(q[0] + w.window - self.clock()))

    def accept(self, body: bytes) -> tuple[int, dict[str, Any]]:
        """(stato HTTP, risposta) per un corpo già autenticato e nei limiti di dimensione."""
        try:
            m = json.loads(body) if body else None
        except ValueError:
            m = None
        try:
            app, events = validate(m)
        except DiaryError as e:
            self._note_reject(f"lotto rifiutato ({e.code})")
            return 400, {"err": "bad_request", "why": e.code}
        n = len(events)
        if self.events.count("phone") + n > RATE_EVENTS:
            self._note_reject("troppi eventi, lotto rimandato")
            return 429, {"err": "rate", "retry_s": self._retry_s(self.events)}
        if not self.req.hit("phone"):
            self._note_reject("troppe richieste, lotto rimandato")
            return 429, {"err": "rate", "retry_s": self._retry_s(self.req)}
        for _ in range(n):
            self.events.hit("phone")
        now = self.wall_ms()
        for e in events:
            log.info("%s", format_event(app, e, now))
        return 200, {"ok": True, "n": n, "last_seq": max(e["seq"] for e in events)}

    async def handle(self, request: web.Request) -> web.Response:
        try:
            body = await request.read()
        except web.HTTPRequestEntityTooLarge:
            return web.json_response({"err": "too_large"}, status=413)
        if len(body) > DIARY_MAX_BODY:
            return web.json_response({"err": "too_large"}, status=413)
        status, res = self.accept(body)
        return web.json_response(res, status=status)
