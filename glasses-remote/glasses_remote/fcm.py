"""Invio dei messaggi Firebase Cloud Messaging (HTTP v1) al telefono.

TELECOMANDO.md, sezioni 11.3 e 11.4.

- Credenziali: il JSON di un service account con il solo ruolo "Firebase Cloud Messaging
  API Admin", montato in sola lettura (`FCM_CREDENTIALS`).
- Token OAuth2: JWT RS256 firmato con la chiave del service account e scambiato su
  `token_uri` (flusso jwt-bearer). Niente `google-auth`: aggiorna il token con `requests`,
  in modo bloccante, dentro il loop asyncio. Il token resta in memoria e si rinnova in
  background 5 minuti prima della scadenza, così il primo comando non paga lo scambio.
- Messaggi solo `data` (valori stringa), `android.priority` alta o normale, `ttl`.
- Firma dei messaggi verso il telefono (`sig`): né Google né chi ruba il JSON del service
  account può far partire un comando, perché la chiave deriva da `PHONE_TOKEN`.

Firma (vedi anche tests/push_vector.json, condiviso con i test Kotlin):

    K_push = HMAC-SHA256(PHONE_TOKEN, "jr-push-v1")
    sig    = base64url(HMAC-SHA256(K_push, "jrp1\\n" + t + "\\n" + a + "\\n" + id + "\\n" + exp))

`a` vale `cmd` per i comandi, `kind` per gli avvisi, "" per `pair` e `test`.
"""

from __future__ import annotations

import asyncio
import base64
import hashlib
import hmac
import json
import logging
import time
from dataclasses import dataclass
from typing import Any, Callable

import aiohttp

log = logging.getLogger("glasses_remote.fcm")

SCOPE = "https://www.googleapis.com/auth/firebase.messaging"
DEFAULT_ENDPOINT = "https://fcm.googleapis.com"
DEFAULT_TOKEN_URI = "https://oauth2.googleapis.com/token"
JWT_LIFETIME_S = 3600
REFRESH_BEFORE_S = 300.0
SEND_TIMEOUT_S = 3.0
RETRY_DELAY_S = 0.3
PUSH_KEY_LABEL = b"jr-push-v1"
PUSH_SIG_VERSION = "jrp1"
TARGET_FIELDS = ("fid", "token")
FCM_ERROR_TYPE = "type.googleapis.com/google.firebase.fcm.v1.FcmError"
BAD_REQUEST_TYPE = "type.googleapis.com/google.rpc.BadRequest"


def _b64u(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


# ---- firma dei messaggi verso il telefono -------------------------------------
def push_key(phone_token: str) -> bytes:
    return hmac.new(phone_token.encode("utf-8"), PUSH_KEY_LABEL, hashlib.sha256).digest()


def push_canonical(t: str, a: str, mid: str, exp: str) -> bytes:
    return f"{PUSH_SIG_VERSION}\n{t}\n{a}\n{mid}\n{exp}".encode("utf-8")


def push_sig(key: bytes, t: str, a: str, mid: str, exp: str) -> str:
    return _b64u(hmac.new(key, push_canonical(t, a, mid, exp), hashlib.sha256).digest())


# ---- service account e JWT -----------------------------------------------------
@dataclass
class ServiceAccount:
    client_email: str
    private_key_pem: str
    private_key_id: str
    token_uri: str
    project_id: str

    @classmethod
    def load(cls, path: str) -> "ServiceAccount":
        with open(path, encoding="utf-8") as f:
            j = json.load(f)
        if not isinstance(j, dict) or j.get("type") != "service_account":
            raise ValueError("FCM_CREDENTIALS: non è il JSON di un service account")
        for k in ("client_email", "private_key"):
            if not isinstance(j.get(k), str) or not j[k]:
                raise ValueError(f"FCM_CREDENTIALS: manca {k}")
        return cls(client_email=j["client_email"], private_key_pem=j["private_key"],
                   private_key_id=str(j.get("private_key_id") or ""),
                   token_uri=str(j.get("token_uri") or DEFAULT_TOKEN_URI),
                   project_id=str(j.get("project_id") or ""))


def make_jwt(sa: ServiceAccount, now: int, private_key: Any = None) -> str:
    """Asserzione JWT RS256 per il flusso OAuth2 jwt-bearer di Google."""
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import padding

    if private_key is None:
        private_key = serialization.load_pem_private_key(
            sa.private_key_pem.encode("utf-8"), password=None)
    header: dict[str, str] = {"alg": "RS256", "typ": "JWT"}
    if sa.private_key_id:
        header["kid"] = sa.private_key_id
    claims = {"iss": sa.client_email, "sub": sa.client_email, "aud": sa.token_uri,
              "scope": SCOPE, "iat": now, "exp": now + JWT_LIFETIME_S}
    signing_input = (_b64u(json.dumps(header, separators=(",", ":")).encode()) + "."
                     + _b64u(json.dumps(claims, separators=(",", ":")).encode()))
    sig = private_key.sign(signing_input.encode("ascii"), padding.PKCS1v15(), hashes.SHA256())
    return signing_input + "." + _b64u(sig)


# ---- esito di un invio --------------------------------------------------------
@dataclass
class SendResult:
    # sent | unregistered (registrazione da cancellare) | failed | no_credentials
    status: str
    error: str = ""
    http: int = 0

    @property
    def ok(self) -> bool:
        return self.status == "sent"


def _error_info(body: Any) -> tuple[str, str, list[str], str]:
    """(status, errorCode FCM, campi di BadRequest, messaggio) da una risposta d'errore."""
    if not isinstance(body, dict) or not isinstance(body.get("error"), dict):
        return "", "", [], ""
    err = body["error"]
    status = str(err.get("status") or "")
    message = str(err.get("message") or "")
    code, fields = "", []
    for d in err.get("details") or []:
        if not isinstance(d, dict):
            continue
        if d.get("@type") == FCM_ERROR_TYPE and d.get("errorCode"):
            code = str(d["errorCode"])
        if d.get("@type") == BAD_REQUEST_TYPE:
            for v in d.get("fieldViolations") or []:
                if isinstance(v, dict) and v.get("field"):
                    fields.append(str(v["field"]))
    return status, code, fields, message


def _target_rejected(target: str, fields: list[str], message: str) -> bool:
    """INVALID_ARGUMENT dovuto alla registrazione (da cancellare) e non al payload.

    Un campo sconosciuto o un payload sbagliato non deve far cancellare il FID: in quel
    caso il servizio registra un ERROR e la registrazione resta.
    """
    if any(f in (f"message.{target}", "message.token", "message.fid") for f in fields):
        return True
    m = message.lower()
    if "unknown name" in m or "invalid json" in m:
        return False
    return ("registration token" in m or "installation id" in m
            or "not a valid fcm" in m)


# ---- client ---------------------------------------------------------------------
class FcmSender:
    def __init__(self, credentials_path: str | None, project_id: str | None = None,
                 package: str = "com.jarvis.voice", target_field: str = "fid",
                 endpoint: str = DEFAULT_ENDPOINT, send_timeout_s: float = SEND_TIMEOUT_S,
                 retry_delay_s: float = RETRY_DELAY_S,
                 clock: Callable[[], float] = time.monotonic,
                 wall: Callable[[], float] = time.time) -> None:
        if target_field not in TARGET_FIELDS:
            raise ValueError(f"FCM_TARGET_FIELD deve essere uno di {TARGET_FIELDS}")
        self.package = package
        self.target_field = target_field
        self.endpoint = endpoint.rstrip("/")
        self.send_timeout_s = send_timeout_s
        self.retry_delay_s = retry_delay_s
        self.clock = clock
        self.wall = wall
        self.sa: ServiceAccount | None = None
        self.project_id = (project_id or "").strip()
        self.load_error = ""
        self._key: Any = None
        if credentials_path:
            try:
                self.sa = ServiceAccount.load(credentials_path)
                from cryptography.hazmat.primitives import serialization
                self._key = serialization.load_pem_private_key(
                    self.sa.private_key_pem.encode("utf-8"), password=None)
                self.project_id = self.project_id or self.sa.project_id
                if not self.project_id:
                    raise ValueError("project_id assente: impostare FCM_PROJECT_ID")
            except (OSError, ValueError, TypeError) as e:
                # Il servizio parte lo stesso: i comandi rispondono push_failed
                self.load_error = f"{type(e).__name__}: {e}"
                self.sa = None
                self._key = None
                log.error("fcm: credenziali non utilizzabili (%s)", self.load_error)
        self._session: aiohttp.ClientSession | None = None
        self._access_token: str | None = None
        self._token_until: float = 0.0  # orologio monotono
        self._token_lock = asyncio.Lock()
        self._refresher: asyncio.Task[None] | None = None

    @property
    def configured(self) -> bool:
        return self.sa is not None

    # ---- ciclo di vita ----------------------------------------------------------
    def _sess(self) -> aiohttp.ClientSession:
        if self._session is None or self._session.closed:
            self._session = aiohttp.ClientSession()
        return self._session

    def _timeout(self) -> aiohttp.ClientTimeout:
        return aiohttp.ClientTimeout(total=self.send_timeout_s)

    async def start(self) -> None:
        """Avvia il rinnovo del token in background (no-op senza credenziali)."""
        if not self.configured or self._refresher is not None:
            return
        self._refresher = asyncio.get_running_loop().create_task(self._refresh_loop())

    async def close(self) -> None:
        if self._refresher is not None:
            self._refresher.cancel()
            try:
                await self._refresher
            except (asyncio.CancelledError, Exception):  # noqa: BLE001
                pass
            self._refresher = None
        if self._session is not None and not self._session.closed:
            await self._session.close()
        self._session = None

    async def _refresh_loop(self) -> None:
        while True:
            try:
                await self.access_token(force=True)
                wait = max(30.0, self._token_until - self.clock() - REFRESH_BEFORE_S)
            except asyncio.CancelledError:
                raise
            except Exception as e:  # noqa: BLE001 - si riprova tra poco
                log.error("fcm: token OAuth non ottenuto (%s), riprovo tra 30 s", e)
                wait = 30.0
            await asyncio.sleep(wait)

    # ---- token OAuth -------------------------------------------------------------
    def invalidate_token(self) -> None:
        self._access_token = None
        self._token_until = 0.0

    async def access_token(self, force: bool = False) -> str:
        if not self.configured:
            raise RuntimeError("credenziali FCM assenti")
        if not force and self._access_token and self.clock() < self._token_until - 60:
            return self._access_token
        async with self._token_lock:
            if not force and self._access_token and self.clock() < self._token_until - 60:
                return self._access_token
            assert self.sa is not None
            assertion = make_jwt(self.sa, int(self.wall()), self._key)
            async with self._sess().post(self.sa.token_uri, data={
                "grant_type": "urn:ietf:params:oauth:grant-type:jwt-bearer",
                "assertion": assertion,
            }, timeout=self._timeout()) as resp:
                try:
                    body = await resp.json(content_type=None)
                except ValueError:
                    body = None
                if resp.status != 200 or not isinstance(body, dict) \
                        or not isinstance(body.get("access_token"), str):
                    err = body.get("error") if isinstance(body, dict) else None
                    raise RuntimeError(f"scambio del token: HTTP {resp.status} {err or ''}".strip())
            expires_in = body.get("expires_in", JWT_LIFETIME_S)
            try:
                expires_in = float(expires_in)
            except (TypeError, ValueError):
                expires_in = float(JWT_LIFETIME_S)
            self._access_token = body["access_token"]
            self._token_until = self.clock() + expires_in
            log.info("fcm: token OAuth ottenuto (scade tra %d s)", int(expires_in))
            return self._access_token

    # ---- invio ---------------------------------------------------------------------
    def build(self, target: str, data: dict[str, str], priority: str = "high",
              ttl_s: int = 10, collapse_key: str | None = None) -> dict[str, Any]:
        android: dict[str, Any] = {"priority": priority, "ttl": f"{int(ttl_s)}s",
                                   "restricted_package_name": self.package,
                                   "direct_boot_ok": False}
        if collapse_key:
            android["collapse_key"] = collapse_key
        return {"message": {self.target_field: target,
                            "data": {k: str(v) for k, v in data.items()},
                            "android": android}}

    async def send(self, target: str, data: dict[str, str], priority: str = "high",
                   ttl_s: int = 10, collapse_key: str | None = None,
                   deadline: float | None = None) -> SendResult:
        """Manda un messaggio. `deadline` (orologio monotono): oltre, niente nuovi tentativi."""
        if not self.configured:
            return SendResult("no_credentials", self.load_error or "FCM_CREDENTIALS assente")
        payload = self.build(target, data, priority, ttl_s, collapse_key)
        url = f"{self.endpoint}/v1/projects/{self.project_id}/messages:send"
        res = await self._send_once(url, payload, target)
        if res.status == "retry":
            remaining = (deadline - self.clock()) if deadline is not None else 10.0
            if remaining > self.retry_delay_s + 0.5:
                await asyncio.sleep(self.retry_delay_s)
                res = await self._send_once(url, payload, target)
        if res.status == "retry":
            res = SendResult("failed", res.error, res.http)
        return res

    async def _send_once(self, url: str, payload: dict[str, Any], target: str) -> SendResult:
        try:
            token = await self.access_token()
        except Exception as e:  # noqa: BLE001
            log.error("fcm: token OAuth non disponibile (%s)", e)
            return SendResult("failed", f"oauth: {e}")
        try:
            async with self._sess().post(url, json=payload, headers={
                    "Authorization": f"Bearer {token}"}, timeout=self._timeout()) as resp:
                try:
                    body = await resp.json(content_type=None)
                except ValueError:
                    body = None
                http = resp.status
        except (aiohttp.ClientError, asyncio.TimeoutError) as e:
            log.warning("fcm: invio non riuscito (%s)", type(e).__name__)
            return SendResult("retry", type(e).__name__)
        if http == 200:
            return SendResult("sent", http=http)
        status, code, fields, message = _error_info(body)
        label = code or status or str(http)
        # Solo l'errorCode UNREGISTERED cancella la registrazione: un 404 senza errorCode
        # (project_id o endpoint sbagliati) non deve far dimenticare il FID del telefono
        if code == "UNREGISTERED":
            log.warning("fcm: registrazione del telefono non più valida (UNREGISTERED)")
            return SendResult("unregistered", label, http)
        if http == 404:
            log.error("fcm: 404 senza UNREGISTERED, progetto o endpoint sbagliati? %s",
                      message[:200])
            return SendResult("failed", label, http)
        if http == 400 or code == "INVALID_ARGUMENT":
            if _target_rejected(self.target_field, fields, message):
                log.warning("fcm: registrazione del telefono rifiutata (%s)", message[:200])
                return SendResult("unregistered", label, http)
            log.error("fcm: richiesta non valida (%s): %s", label, message[:300])
            return SendResult("failed", label, http)
        if http == 401:
            self.invalidate_token()
            log.error("fcm: 401, token OAuth rifiutato: %s", message[:200])
            return SendResult("failed", label, http)
        if http == 403 or code in ("SENDER_ID_MISMATCH", "PERMISSION_DENIED"):
            log.error("fcm: %s, progetto o ruolo del service account sbagliati: %s",
                      label, message[:200])
            return SendResult("failed", label, http)
        if http == 429 or code == "QUOTA_EXCEEDED":
            log.error("fcm: quota superata (%s)", label)
            return SendResult("failed", label, http)
        if http in (500, 503) or code in ("UNAVAILABLE", "INTERNAL"):
            log.warning("fcm: %s, un nuovo tentativo se c'è tempo", label)
            return SendResult("retry", label, http)
        log.error("fcm: risposta inattesa %d (%s)", http, label)
        return SendResult("failed", label, http)
