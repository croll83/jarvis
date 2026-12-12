"""Abbinamento degli occhiali (TELECOMANDO.md, sezione 4).

1. Il telefono apre una finestra di 5 minuti (`pair_window`). A finestra chiusa
   `pair/start` risponde sempre 403.
2. La pagina chiama `pair/start`: riceve `pair_id`, `poll_secret` (128 bit) e un
   codice di 6 cifre valido 120 s. Al massimo una richiesta in sospeso.
3. Marco confronta il codice e approva dal telefono con l'impronta.
4. `device_id` e `key` vengono consegnati una sola volta al primo `pair/poll`.
   Dopo il primo abbinamento riuscito la finestra si chiude.
"""

from __future__ import annotations

import secrets
import time
from dataclasses import dataclass, field
from typing import Any, Callable

from .auth import b64u, tokens_equal
from .store import Store

WINDOW_S = 300.0
REQUEST_TTL_S = 120.0
RETAIN_S = 600.0  # dopo la scadenza la richiesta resta per rispondere "expired"


def _wall_ms() -> int:
    return int(time.time() * 1000)


@dataclass
class PairRequest:
    pair_id: str
    poll_secret: str
    code: str
    exp: float  # orologio monotono
    exp_ms: int  # orologio di sistema, per il telefono
    ua: str
    ip: str
    status: str = "pending"  # pending | approved | denied | delivered
    device_id: str | None = None
    key: str | None = field(default=None, repr=False)

    def to_phone(self) -> dict[str, Any]:
        return {"t": "pair_request", "pair_id": self.pair_id, "code": self.code,
                "ua": self.ua, "ip": self.ip, "exp": self.exp_ms}


class Pairing:
    def __init__(self, store: Store, window_s: float = WINDOW_S,
                 ttl_s: float = REQUEST_TTL_S,
                 clock: Callable[[], float] = time.monotonic,
                 wall_ms: Callable[[], int] = _wall_ms) -> None:
        self.store = store
        self.window_s = window_s
        self.ttl_s = ttl_s
        self.clock = clock
        self.wall_ms = wall_ms
        self._window_until: float = 0.0
        self._requests: dict[str, PairRequest] = {}

    # ---- finestra --------------------------------------------------------
    def open_window(self) -> None:
        self._window_until = self.clock() + self.window_s

    def close_window(self) -> None:
        self._window_until = 0.0

    def window_open(self) -> bool:
        return self.clock() < self._window_until

    # ---- richieste -------------------------------------------------------
    def _expired(self, r: PairRequest) -> bool:
        return self.clock() >= r.exp

    def pending(self) -> PairRequest | None:
        for r in self._requests.values():
            if r.status == "pending" and not self._expired(r):
                return r
        return None

    def start(self, ua: str, ip: str) -> PairRequest | str:
        """Nuova richiesta, oppure "closed" o "busy"."""
        self.prune()
        if not self.window_open():
            return "closed"
        if self.pending() is not None:
            return "busy"
        r = PairRequest(
            pair_id=b64u(secrets.token_bytes(16)),
            poll_secret=b64u(secrets.token_bytes(16)),
            code=f"{secrets.randbelow(1_000_000):06d}",
            exp=self.clock() + self.ttl_s,
            exp_ms=self.wall_ms() + int(self.ttl_s * 1000),
            ua=(ua or "")[:200],
            ip=(ip or "")[:64],
        )
        self._requests[r.pair_id] = r
        return r

    def poll(self, pair_id: str, poll_secret: str) -> dict[str, Any] | None:
        """Stato della richiesta; None se pair_id o poll_secret non tornano."""
        r = self._requests.get(pair_id) if isinstance(pair_id, str) else None
        if r is None or not isinstance(poll_secret, str):
            return None
        if not tokens_equal(poll_secret, r.poll_secret):
            return None
        if r.status == "approved":
            out = {"status": "approved", "device_id": r.device_id, "key": r.key}
            r.status = "delivered"
            r.key = None
            return out
        if r.status == "denied":
            return {"status": "denied"}
        if r.status == "delivered" or self._expired(r):
            return {"status": "expired"}
        return {"status": "pending"}

    def approve(self, pair_id: str, name: str) -> bool:
        r = self._requests.get(pair_id)
        if r is None or r.status != "pending" or self._expired(r):
            return False
        device_id = b64u(secrets.token_bytes(16))
        key = b64u(secrets.token_bytes(32))
        self.store.add_device(device_id, key, _clean_name(name))
        r.status = "approved"
        r.device_id = device_id
        r.key = key
        self.close_window()
        return True

    def deny(self, pair_id: str) -> bool:
        r = self._requests.get(pair_id)
        if r is None or r.status != "pending":
            return False
        r.status = "denied"
        return True

    def prune(self) -> None:
        now = self.clock()
        for pid in [pid for pid, r in self._requests.items() if now >= r.exp + RETAIN_S]:
            del self._requests[pid]
        # una chiave approvata ma mai ritirata non resta in memoria oltre la scadenza
        for r in self._requests.values():
            if r.status == "approved" and now >= r.exp + RETAIN_S / 2:
                r.status = "delivered"
                r.key = None


def _clean_name(name: Any) -> str:
    if not isinstance(name, str):
        return "Occhiali"
    s = "".join(ch for ch in name if ch.isprintable())[:64].strip()
    return s or "Occhiali"
