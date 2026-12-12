"""Archivio dei dispositivi abbinati: data/devices.json.

- Scrittura atomica (file temporaneo, fsync, rename, fsync della cartella).
- Permessi 0600 sul file e 0700 sulla cartella.
- Lock con flock su data/.lock: la CLI e il servizio possono scrivere insieme.
- Il servizio rilegge il file se cambia (mtime), così revoca e disable dalla CLI
  valgono subito anche con il servizio acceso.

Formato:
    {"version": 1, "enabled": true,
     "devices": {"<device_id>": {"name": "...", "key": "<base64url 32 byte>",
                                  "created": <ms>, "last_used": <ms|null>,
                                  "revoked": <ms|null>}}}
"""

from __future__ import annotations

import contextlib
import copy
import fcntl
import json
import os
import time
from typing import Any, Callable, Iterator

FILE_NAME = "devices.json"
LOCK_NAME = ".lock"


def now_ms() -> int:
    return int(time.time() * 1000)


def _empty() -> dict[str, Any]:
    return {"version": 1, "enabled": True, "devices": {}}


class Store:
    def __init__(self, data_dir: str) -> None:
        self.data_dir = data_dir
        self.path = os.path.join(data_dir, FILE_NAME)
        self.lock_path = os.path.join(data_dir, LOCK_NAME)
        os.makedirs(data_dir, mode=0o700, exist_ok=True)
        with contextlib.suppress(OSError):
            os.chmod(data_dir, 0o700)
        self._data: dict[str, Any] = _empty()
        self._sig: tuple[int, int] | None = None
        self._load()

    # ---- lettura -------------------------------------------------------
    def _stat_sig(self) -> tuple[int, int] | None:
        try:
            st = os.stat(self.path)
        except FileNotFoundError:
            return None
        return (st.st_mtime_ns, st.st_size)

    def _load(self) -> None:
        sig = self._stat_sig()
        if sig is None:
            self._data = _empty()
        else:
            with open(self.path, encoding="utf-8") as f:
                data = json.load(f)
            if not isinstance(data, dict) or not isinstance(data.get("devices"), dict):
                raise ValueError(f"{self.path}: formato non valido")
            data.setdefault("version", 1)
            data.setdefault("enabled", True)
            self._data = data
        self._sig = sig

    def refresh(self) -> None:
        """Rilegge il file se è cambiato da fuori (CLI)."""
        if self._stat_sig() != self._sig:
            self._load()

    @property
    def enabled(self) -> bool:
        self.refresh()
        return bool(self._data.get("enabled", True))

    def get_device(self, device_id: str) -> dict[str, Any] | None:
        """Dispositivo attivo (non revocato), oppure None."""
        self.refresh()
        dev = self._data["devices"].get(device_id)
        if not dev or dev.get("revoked"):
            return None
        return dev

    def list_devices(self, include_revoked: bool = False) -> list[dict[str, Any]]:
        """Elenco senza le chiavi."""
        self.refresh()
        out = []
        for did, dev in self._data["devices"].items():
            if dev.get("revoked") and not include_revoked:
                continue
            item = {
                "device_id": did,
                "name": dev.get("name", ""),
                "created": dev.get("created"),
                "last_used": dev.get("last_used"),
            }
            if include_revoked:
                item["revoked"] = dev.get("revoked")
            out.append(item)
        out.sort(key=lambda d: d.get("created") or 0)
        return out

    # ---- scrittura -----------------------------------------------------
    @contextlib.contextmanager
    def _locked(self) -> Iterator[None]:
        fd = os.open(self.lock_path, os.O_RDWR | os.O_CREAT, 0o600)
        try:
            fcntl.flock(fd, fcntl.LOCK_EX)
            yield
        finally:
            fcntl.flock(fd, fcntl.LOCK_UN)
            os.close(fd)

    def _write(self, data: dict[str, Any]) -> None:
        tmp = f"{self.path}.tmp.{os.getpid()}"
        fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as f:
                json.dump(data, f, indent=1, sort_keys=True)
                f.write("\n")
                f.flush()
                os.fsync(f.fileno())
            os.chmod(tmp, 0o600)
            os.replace(tmp, self.path)
        except BaseException:
            with contextlib.suppress(OSError):
                os.unlink(tmp)
            raise
        dfd = os.open(self.data_dir, os.O_RDONLY)
        try:
            os.fsync(dfd)
        finally:
            os.close(dfd)

    def update(self, fn: Callable[[dict[str, Any]], Any]) -> Any:
        """Lettura, modifica e scrittura sotto lock. `fn` riceve una copia."""
        with self._locked():
            self._load()
            data = copy.deepcopy(self._data)
            result = fn(data)
            self._write(data)
            self._data = data
            self._sig = self._stat_sig()
            return result

    def add_device(self, device_id: str, key_b64: str, name: str) -> None:
        def fn(data: dict[str, Any]) -> None:
            if device_id in data["devices"]:
                raise ValueError("device_id già presente")
            data["devices"][device_id] = {
                "name": name,
                "key": key_b64,
                "created": now_ms(),
                "last_used": None,
                "revoked": None,
            }

        self.update(fn)

    def revoke(self, device_id: str) -> bool:
        def fn(data: dict[str, Any]) -> bool:
            dev = data["devices"].get(device_id)
            if not dev or dev.get("revoked"):
                return False
            dev["revoked"] = now_ms()
            dev["key"] = ""  # la chiave non serve più: via dal disco
            return True

        return bool(self.update(fn))

    def set_enabled(self, enabled: bool) -> None:
        def fn(data: dict[str, Any]) -> None:
            data["enabled"] = bool(enabled)

        self.update(fn)

    def touch(self, device_id: str, min_interval_ms: int = 60_000) -> None:
        """Aggiorna last_used, al massimo una scrittura al minuto per dispositivo."""
        dev = self.get_device(device_id)
        if dev is None:
            return
        t = now_ms()
        if dev.get("last_used") and t - int(dev["last_used"]) < min_interval_ms:
            return

        def fn(data: dict[str, Any]) -> None:
            d = data["devices"].get(device_id)
            if d and not d.get("revoked"):
                d["last_used"] = t

        self.update(fn)
