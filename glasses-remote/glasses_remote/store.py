"""Archivi su disco: data/devices.json (dispositivi) e data/phone.json (telefono).

- Scrittura atomica (file temporaneo, fsync, rename, fsync della cartella).
- Permessi 0600 sul file e 0700 sulla cartella.
- Lock con flock su data/.lock: la CLI e il servizio possono scrivere insieme.
- Il servizio rilegge il file se cambia (mtime), così revoca e disable dalla CLI
  valgono subito anche con il servizio acceso.

Formato di devices.json:
    {"version": 1, "enabled": true,
     "devices": {"<device_id>": {"name": "...", "key": "<base64url 32 byte>",
                                  "created": <ms>, "last_used": <ms|null>,
                                  "revoked": <ms|null>}}}

Formato di phone.json (registrazione FCM del telefono, TELECOMANDO.md 11.4):
    {"version": 1, "fid": "<FID>|null", "app": "0.6.1-glasses", "remote_on": true,
     "registered": <ms>, "updated": <ms>}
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
PHONE_FILE_NAME = "phone.json"
LOCK_NAME = ".lock"


def now_ms() -> int:
    return int(time.time() * 1000)


def _empty() -> dict[str, Any]:
    return {"version": 1, "enabled": True, "devices": {}}


def _empty_phone() -> dict[str, Any]:
    return {"version": 1, "fid": None, "app": None, "remote_on": True,
            "registered": None, "updated": None}


class JsonFile:
    """Un file JSON in data/: scrittura atomica sotto lock, rilettura se cambia da fuori."""

    file_name = ""

    def __init__(self, data_dir: str) -> None:
        self.data_dir = data_dir
        self.path = os.path.join(data_dir, self.file_name)
        self.lock_path = os.path.join(data_dir, LOCK_NAME)
        os.makedirs(data_dir, mode=0o700, exist_ok=True)
        with contextlib.suppress(OSError):
            os.chmod(data_dir, 0o700)
        self._data: dict[str, Any] = self._empty()
        self._sig: tuple[int, int] | None = None
        self._load()

    def _empty(self) -> dict[str, Any]:
        raise NotImplementedError

    def _check(self, data: Any) -> dict[str, Any]:
        """Formato del file letto; ValueError se non valido."""
        raise NotImplementedError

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
            self._data = self._empty()
        else:
            with open(self.path, encoding="utf-8") as f:
                self._data = self._check(json.load(f))
        self._sig = sig

    def refresh(self) -> None:
        """Rilegge il file se è cambiato da fuori (CLI)."""
        if self._stat_sig() != self._sig:
            self._load()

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


class Store(JsonFile):
    file_name = FILE_NAME

    def _empty(self) -> dict[str, Any]:
        return _empty()

    def _check(self, data: Any) -> dict[str, Any]:
        if not isinstance(data, dict) or not isinstance(data.get("devices"), dict):
            raise ValueError(f"{self.path}: formato non valido")
        data.setdefault("version", 1)
        data.setdefault("enabled", True)
        return data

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


class PhoneStore(JsonFile):
    """Registrazione FCM del telefono e interruttore "Telecomando attivo" (un solo telefono)."""

    file_name = PHONE_FILE_NAME

    def _empty(self) -> dict[str, Any]:
        return _empty_phone()

    def _check(self, data: Any) -> dict[str, Any]:
        if not isinstance(data, dict):
            raise ValueError(f"{self.path}: formato non valido")
        out = _empty_phone()
        out.update({k: data.get(k, v) for k, v in out.items()})
        if out["fid"] is not None and not isinstance(out["fid"], str):
            raise ValueError(f"{self.path}: fid non valido")
        return out

    @property
    def fid(self) -> str | None:
        self.refresh()
        return self._data.get("fid") or None

    @property
    def remote_on(self) -> bool:
        self.refresh()
        return bool(self._data.get("remote_on", True))

    @property
    def app(self) -> str | None:
        self.refresh()
        return self._data.get("app")

    @property
    def updated(self) -> int | None:
        self.refresh()
        return self._data.get("updated")

    def register(self, fid: str, app: str | None, remote_on: bool | None) -> bool:
        """Salva il FID (sempre, anche se uguale: aggiorna l'orario). True se è cambiato."""
        def fn(data: dict[str, Any]) -> bool:
            t = now_ms()
            changed = data.get("fid") != fid
            if changed or not data.get("registered"):
                data["registered"] = t
            data["fid"] = fid
            data["app"] = app
            if remote_on is not None:
                data["remote_on"] = bool(remote_on)
            data["updated"] = t
            return changed

        return bool(self.update(fn))

    def set_remote_on(self, on: bool) -> None:
        def fn(data: dict[str, Any]) -> None:
            data["remote_on"] = bool(on)
            data["updated"] = now_ms()

        self.update(fn)

    def forget(self, fid: str | None = None) -> bool:
        """Cancella la registrazione (solo se è ancora `fid`, quando indicato)."""
        def fn(data: dict[str, Any]) -> bool:
            if data.get("fid") is None or (fid is not None and data.get("fid") != fid):
                return False
            data["fid"] = None
            data["updated"] = now_ms()
            return True

        return bool(self.update(fn))
