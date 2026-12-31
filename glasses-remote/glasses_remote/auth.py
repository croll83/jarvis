"""Firma dei comandi, nonce, limiti e blocchi.

Firma (vedi TELECOMANDO.md, sezione 3.2):

    sig = base64url(HMAC-SHA256(key, "jr1\\nPOST\\n/api/v1/cmd\\n" + ts + "\\n"
                                     + nonce + "\\n" + hex(SHA-256(corpo))))

base64url sempre senza padding. La chiave è di 32 byte.
"""

from __future__ import annotations

import asyncio
import base64
import hashlib
import hmac
import ipaddress
import re
import time
from collections import OrderedDict, deque
from typing import Callable

SIG_VERSION = "jr1"
CMD_PATH = "/api/v1/cmd"
TS_WINDOW_MS = 30_000
NONCE_TTL_S = 120.0
ONCE_TTL_S = 120.0

RE_ID22 = re.compile(r"^[A-Za-z0-9_-]{22}$")  # 16 byte in base64url
RE_SIG = re.compile(r"^[A-Za-z0-9_-]{43}$")  # 32 byte in base64url
RE_TS = re.compile(r"^[0-9]{1,15}$")

Clock = Callable[[], float]


# ---- base64url ---------------------------------------------------------
def b64u(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def b64u_dec(s: str) -> bytes:
    return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))


# ---- firma -------------------------------------------------------------
def canonical(method: str, path: str, ts: str, nonce: str, body: bytes) -> bytes:
    body_hash = hashlib.sha256(body).hexdigest()
    return f"{SIG_VERSION}\n{method}\n{path}\n{ts}\n{nonce}\n{body_hash}".encode("ascii")


def sign(key: bytes, ts: str, nonce: str, body: bytes,
         method: str = "POST", path: str = CMD_PATH) -> str:
    mac = hmac.new(key, canonical(method, path, ts, nonce, body), hashlib.sha256)
    return b64u(mac.digest())


def verify_sig(key: bytes, ts: str, nonce: str, body: bytes, sig: str) -> bool:
    expected = sign(key, ts, nonce, body)
    return hmac.compare_digest(expected.encode("ascii"), sig.encode("ascii"))


def headers_well_formed(device_id: str | None, ts: str | None,
                        nonce: str | None, sig: str | None) -> bool:
    return bool(
        device_id and RE_ID22.match(device_id)
        and ts and RE_TS.match(ts)
        and nonce and RE_ID22.match(nonce)
        and sig and RE_SIG.match(sig)
    )


def ts_ok(ts: str, now_ms: int, window_ms: int = TS_WINDOW_MS) -> bool:
    return abs(now_ms - int(ts)) <= window_ms


def tokens_equal(a: str, b: str) -> bool:
    """Confronto a tempo costante di due token di lunghezza qualsiasi."""
    return hmac.compare_digest(hashlib.sha256(a.encode()).digest(),
                               hashlib.sha256(b.encode()).digest())


# ---- IP ----------------------------------------------------------------
def ip_key(raw: str | None) -> str:
    """Chiave per i limiti: IPv4 intero, IPv6 come /64 (un /64 costa nulla)."""
    if not raw:
        return "unknown"
    try:
        ip = ipaddress.ip_address(raw.strip())
    except ValueError:
        return "invalid"
    if isinstance(ip, ipaddress.IPv6Address):
        if ip.ipv4_mapped:
            return str(ip.ipv4_mapped)
        return str(ipaddress.IPv6Network((ip, 64), strict=False))
    return str(ip)


# ---- nonce -------------------------------------------------------------
class NonceCache:
    """Nonce già visti, per dispositivo, per NONCE_TTL_S secondi.

    Con un limite sul totale: se si riempie si rifiuta (fail closed).
    """

    def __init__(self, ttl_s: float = NONCE_TTL_S, max_entries: int = 50_000,
                 clock: Clock = time.monotonic) -> None:
        self.ttl = ttl_s
        self.max = max_entries
        self.clock = clock
        self._seen: OrderedDict[tuple[str, str], float] = OrderedDict()

    def _prune(self, now: float) -> None:
        while self._seen:
            k, exp = next(iter(self._seen.items()))
            if exp > now:
                break
            self._seen.popitem(last=False)

    def check_and_add(self, device_id: str, nonce: str) -> bool:
        now = self.clock()
        self._prune(now)
        k = (device_id, nonce)
        if k in self._seen:
            return False
        if len(self._seen) >= self.max:
            return False
        self._seen[k] = now + self.ttl
        return True

    def __len__(self) -> int:
        return len(self._seen)


# ---- limiti ------------------------------------------------------------
class SlidingWindow:
    """Al massimo `limit` eventi per chiave in `window_s` secondi."""

    def __init__(self, limit: int, window_s: float, clock: Clock = time.monotonic,
                 max_keys: int = 20_000) -> None:
        self.limit = limit
        self.window = window_s
        self.clock = clock
        self.max_keys = max_keys
        self._hits: OrderedDict[str, deque[float]] = OrderedDict()

    def _trim(self, q: deque[float], now: float) -> None:
        while q and q[0] <= now - self.window:
            q.popleft()

    def hit(self, key: str) -> bool:
        """Registra un evento; False se il limite è superato (l'evento non conta)."""
        now = self.clock()
        q = self._hits.get(key)
        if q is None:
            if len(self._hits) >= self.max_keys:
                self.prune()
                if len(self._hits) >= self.max_keys:
                    self._hits.popitem(last=False)
            q = deque()
            self._hits[key] = q
        else:
            self._hits.move_to_end(key)
        self._trim(q, now)
        if len(q) >= self.limit:
            return False
        q.append(now)
        return True

    def count(self, key: str) -> int:
        q = self._hits.get(key)
        if not q:
            return 0
        self._trim(q, self.clock())
        return len(q)

    def prune(self) -> None:
        now = self.clock()
        for k in list(self._hits):
            q = self._hits[k]
            self._trim(q, now)
            if not q:
                del self._hits[k]


class MinInterval:
    """Un evento per chiave ogni `interval_s` secondi."""

    def __init__(self, interval_s: float, clock: Clock = time.monotonic) -> None:
        self.interval = interval_s
        self.clock = clock
        self._last: dict[str, float] = {}

    def hit(self, key: str) -> bool:
        now = self.clock()
        last = self._last.get(key)
        if last is not None and now - last < self.interval:
            return False
        self._last[key] = now
        return True

    def prune(self) -> None:
        now = self.clock()
        for k in [k for k, t in self._last.items() if now - t >= self.interval]:
            del self._last[k]


class OnceCache:
    """Esito dei comandi per (dispositivo, `once`), per ONCE_TTL_S secondi.

    `once` è l'id di un'intenzione della pagina (un'apertura dell'icona, un tocco su un
    pulsante). La pagina lo riusa solo per ripetere la stessa richiesta dopo un errore di
    rete, sempre con nonce e firma nuovi: il doppione non arriva al telefono e riceve
    l'esito del primo, aspettandolo se è ancora in corso. Senza limite di memoria
    pericoloso: ogni voce richiede una firma valida; oltre `max_entries` si scarta la
    più vecchia (si perde solo l'idempotenza di quella).
    """

    def __init__(self, ttl_s: float = ONCE_TTL_S, max_entries: int = 1024,
                 clock: Clock = time.monotonic) -> None:
        self.ttl = ttl_s
        self.max = max_entries
        self.clock = clock
        self._items: OrderedDict[tuple[str, str], tuple[float, asyncio.Future[dict]]] = \
            OrderedDict()

    def prune(self) -> None:
        now = self.clock()
        while self._items:
            _, (exp, _fut) = next(iter(self._items.items()))
            if exp > now:
                break
            self._items.popitem(last=False)

    def get(self, device_id: str, once: str) -> asyncio.Future[dict] | None:
        self.prune()
        item = self._items.get((device_id, once))
        return item[1] if item else None

    def begin(self, device_id: str, once: str) -> asyncio.Future[dict]:
        self.prune()
        fut: asyncio.Future[dict] = asyncio.get_running_loop().create_future()
        self._items[(device_id, once)] = (self.clock() + self.ttl, fut)
        while len(self._items) > self.max:
            self._items.popitem(last=False)
        return fut

    def finish(self, device_id: str, once: str, fut: asyncio.Future[dict], result: dict,
               keep: bool = True) -> None:
        """Consegna l'esito a chi aspetta; `keep=False` toglie la voce (nessun effetto)."""
        if not fut.done():
            fut.set_result(result)
        if not keep:
            item = self._items.get((device_id, once))
            if item and item[1] is fut:
                del self._items[(device_id, once)]

    def __len__(self) -> int:
        return len(self._items)


class IpGuard:
    """Limiti per IP sull'API pubblica e blocco dopo troppi errori di firma.

    - `api`: 20 richieste al minuto per IP su /api/pair/start e /api/v1/cmd;
    - `poll`: 40 /api/pair/poll al minuto per IP (la pagina interroga ogni 2 s);
    - `pair_ip`: 8 pair/start all'ora per IP (ogni icona del Display può avere lo
      storage suo e quindi il suo abbinamento: 4 Web App, con margine per un errore
      ciascuna); `pair_global`: 10 all'ora in tutto;
    - 5 errori di autenticazione in 10 minuti: IP bloccato 1 ora, poi 2, 4, ...
      fino a 24 ore se l'IP ricade (blocco crescente, memoria di 24 ore).
    """

    def __init__(self, api_per_min: int = 20, poll_per_min: int = 40, pair_per_ip_h: int = 8,
                 pair_global_h: int = 10, fail_limit: int = 5,
                 fail_window_s: float = 600.0, block_s: float = 3600.0,
                 block_max_s: float = 86_400.0, clock: Clock = time.monotonic) -> None:
        self.clock = clock
        self.api = SlidingWindow(api_per_min, 60.0, clock)
        self.poll = SlidingWindow(poll_per_min, 60.0, clock)
        self.pair_ip = SlidingWindow(pair_per_ip_h, 3600.0, clock)
        self.pair_global = SlidingWindow(pair_global_h, 3600.0, clock)
        self.fails = SlidingWindow(fail_limit, fail_window_s, clock)
        self.block_s = block_s
        self.block_max_s = block_max_s
        self._blocked: dict[str, float] = {}  # ip -> fine del blocco
        self._strikes: dict[str, tuple[int, float]] = {}  # ip -> (n blocchi, ultimo)

    def is_blocked(self, ip: str) -> bool:
        until = self._blocked.get(ip)
        if until is None:
            return False
        if self.clock() >= until:
            del self._blocked[ip]
            return False
        return True

    def record_fail(self, ip: str) -> bool:
        """Registra un errore di autenticazione; True se l'IP viene bloccato ora."""
        self.fails.hit(ip)
        if self.fails.count(ip) < self.fails.limit:
            return False
        # raggiunto il limite: blocco
        now = self.clock()
        n, last = self._strikes.get(ip, (0, 0.0))
        if now - last > 86_400.0:
            n = 0
        n += 1
        self._strikes[ip] = (n, now)
        dur = min(self.block_s * (2 ** (n - 1)), self.block_max_s)
        self._blocked[ip] = now + dur
        self.fails._hits.pop(ip, None)
        return True

    def prune(self) -> None:
        now = self.clock()
        for ip in [ip for ip, t in self._blocked.items() if now >= t]:
            del self._blocked[ip]
        for ip in [ip for ip, (_, t) in self._strikes.items() if now - t > 86_400.0]:
            del self._strikes[ip]
        for w in (self.api, self.poll, self.pair_ip, self.pair_global, self.fails):
            w.prune()


class Alerts:
    """Contatori per gli avvisi al telefono: al massimo uno per tipo ogni 5 minuti."""

    KINDS = ("bad_sig", "pair_attempt", "ip_blocked")

    def __init__(self, every_s: float = 300.0, clock: Clock = time.monotonic) -> None:
        self.every = every_s
        self.clock = clock
        self.pending: dict[str, int] = {k: 0 for k in self.KINDS}
        self._last_sent: dict[str, float] = {}

    def record(self, kind: str, n: int = 1) -> None:
        if kind in self.pending:
            self.pending[kind] += n

    def due(self) -> list[tuple[str, int]]:
        """Avvisi da inviare adesso; azzera i contatori di quelli restituiti."""
        now = self.clock()
        out = []
        for kind, n in self.pending.items():
            if n <= 0:
                continue
            last = self._last_sent.get(kind)
            if last is not None and now - last < self.every:
                continue
            out.append((kind, n))
        return out

    def mark_sent(self, kind: str) -> None:
        self.pending[kind] = 0
        self._last_sent[kind] = self.clock()
