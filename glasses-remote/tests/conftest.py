import asyncio
import base64
import json
import secrets
import time
from pathlib import Path

import pytest
from aiohttp import web
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding, rsa

from glasses_remote import auth, fcm
from glasses_remote.app import Config, Remote, build_phone_app, build_public_app

HOST = "rb-test.example.net"
TOKEN = "t" * 64
ROOT = Path(__file__).resolve().parent.parent


class FakeClock:
    def __init__(self, t: float = 1000.0) -> None:
        self.t = t

    def __call__(self) -> float:
        return self.t

    def advance(self, s: float) -> None:
        self.t += s


@pytest.fixture
def clock():
    return FakeClock()


PROJECT = "jarvis-remote-test"
FID = "cZ1yGkX4Tg2Wb3hD5nQ7pL"
_RSA = rsa.generate_private_key(public_exponent=65537, key_size=2048)


def _b64u_dec(s):
    return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))


class FakeFcm:
    """Server finto per lo scambio del token OAuth e per messages:send (HTTP v1)."""

    def __init__(self):
        self.url = ""
        self.messages = []  # messaggi ricevuti (il contenuto di "message")
        self.token_requests = 0
        self.access_token = "ya29.fake-" + secrets.token_hex(8)
        # (status, body) per ogni invio, in ordine; vuota: 200
        self.replies = []
        self.on_message = None  # async fn(message), chiamata in un task dopo la risposta
        self.delay = 0.0
        self.jwt_claims = None
        self._tasks = set()

    def sa_json(self):
        pem = _RSA.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                 serialization.NoEncryption()).decode()
        return {"type": "service_account", "project_id": PROJECT, "private_key_id": "kid1",
                "private_key": pem,
                "client_email": f"glasses-remote-fcm@{PROJECT}.iam.gserviceaccount.com",
                "token_uri": f"{self.url}/token"}

    async def token(self, request):
        self.token_requests += 1
        form = await request.post()
        assert form["grant_type"] == "urn:ietf:params:oauth:grant-type:jwt-bearer"
        h, c, sig = form["assertion"].split(".")
        _RSA.public_key().verify(_b64u_dec(sig), f"{h}.{c}".encode(), padding.PKCS1v15(),
                                 hashes.SHA256())
        header = json.loads(_b64u_dec(h))
        claims = json.loads(_b64u_dec(c))
        assert header == {"alg": "RS256", "typ": "JWT", "kid": "kid1"}
        assert claims["aud"] == f"{self.url}/token"
        assert claims["scope"] == fcm.SCOPE
        assert claims["exp"] - claims["iat"] == 3600
        self.jwt_claims = claims
        return web.json_response({"access_token": self.access_token, "expires_in": 3599,
                                  "token_type": "Bearer"})

    async def send(self, request):
        assert request.match_info["pid"] == PROJECT
        if request.headers.get("Authorization") != f"Bearer {self.access_token}":
            return web.json_response({"error": {"code": 401, "status": "UNAUTHENTICATED"}},
                                     status=401)
        body = await request.json()
        msg = body["message"]
        self.messages.append(msg)
        if self.delay:
            await asyncio.sleep(self.delay)
        status, reply = self.replies.pop(0) if self.replies else (200, None)
        if status == 200 and self.on_message is not None:
            task = asyncio.get_running_loop().create_task(self.on_message(msg))
            self._tasks.add(task)
            task.add_done_callback(self._tasks.discard)
        return web.json_response(reply or {"name": f"projects/{PROJECT}/messages/1"},
                                 status=status)

    def app(self):
        app = web.Application()
        app.router.add_post("/token", self.token)
        app.router.add_post("/v1/projects/{pid}/messages:send", self.send)
        return app


def fcm_error(http, status, code=None, message="", fields=()):
    details = []
    if code:
        details.append({"@type": fcm.FCM_ERROR_TYPE, "errorCode": code})
    if fields:
        details.append({"@type": fcm.BAD_REQUEST_TYPE,
                        "fieldViolations": [{"field": f, "description": "x"} for f in fields]})
    return (http, {"error": {"code": http, "message": message, "status": status,
                             "details": details}})


@pytest.fixture
async def fake_fcm(aiohttp_server):
    f = FakeFcm()
    server = await aiohttp_server(f.app())
    f.url = str(server.make_url("")).rstrip("/")
    return f


@pytest.fixture
def sa_path(tmp_path, fake_fcm):
    p = tmp_path / "fcm-sa.json"
    p.write_text(json.dumps(fake_fcm.sa_json()))
    p.chmod(0o600)
    return str(p)


@pytest.fixture
async def remote(tmp_path, fake_fcm, sa_path):
    cfg = Config(public_host=HOST, phone_token=TOKEN, data_dir=str(tmp_path / "data"),
                 web_dir=str(ROOT / "web"), fcm_credentials=sa_path, fcm_endpoint=fake_fcm.url)
    r = Remote(cfg)
    r.phone.ack_timeout = 0.5
    yield r
    await r.fcm.close()


@pytest.fixture
async def pub(aiohttp_client, remote):
    return await aiohttp_client(build_public_app(remote))


@pytest.fixture
async def phone_client(aiohttp_client, remote):
    return await aiohttp_client(build_phone_app(remote))


def add_device(remote, name="Ray-Ban Display"):
    device_id = auth.b64u(secrets.token_bytes(16))
    key = secrets.token_bytes(32)
    remote.store.add_device(device_id, auth.b64u(key), name)
    return device_id, key


def signed_headers(device_id, key, body, ts=None, nonce=None, ip="203.0.113.7"):
    ts = str(int(time.time() * 1000)) if ts is None else str(ts)
    nonce = nonce or auth.b64u(secrets.token_bytes(16))
    return {
        "Host": HOST,
        "Content-Type": "application/json",
        "CF-Connecting-IP": ip,
        "X-JR-Device": device_id,
        "X-JR-Ts": ts,
        "X-JR-Nonce": nonce,
        "X-JR-Sig": auth.sign(key, ts, nonce, body),
    }


async def send_cmd(client, device_id, key, cmd, **kw):
    body = json.dumps({"cmd": cmd}, separators=(",", ":")).encode()
    h = signed_headers(device_id, key, body, **kw)
    return await client.post("/api/v1/cmd", data=body, headers=h)


def public_headers(ip="203.0.113.7"):
    return {"Host": HOST, "Content-Type": "application/json", "CF-Connecting-IP": ip}


PHONE_AUTH = {"Authorization": f"Bearer {TOKEN}"}


async def phone_post(phone_client, path, body=None, token=TOKEN):
    return await phone_client.post(path, json=body if body is not None else {},
                                   headers={"Authorization": f"Bearer {token}"})


async def register_phone(phone_client, fid=FID, remote_on=True):
    r = await phone_post(phone_client, "/phone/fcm-token",
                         {"fid": fid, "app": "0.6.1-glasses", "remote_on": remote_on})
    assert r.status == 200 and await r.json() == {"ok": True}


class PhoneSim:
    """Telefono finto: riceve i messaggi dal FCM finto e risponde con /phone/ack."""

    def __init__(self, phone_client, fake_fcm, ack=None, delay=0.0):
        self.client = phone_client
        self.ack = ack if ack is not None else {"ok": True, "result": "started"}
        self.delay = delay
        self.received = []
        self.keep = []  # risposte del servizio agli ack
        self.got = asyncio.Event()
        fake_fcm.on_message = self.on_message

    async def on_message(self, msg):
        data = msg["data"]
        self.received.append(data)
        if data["t"] in ("cmd", "test"):
            if self.delay:
                await asyncio.sleep(self.delay)
            ack = self.ack if data["t"] == "cmd" else {"ok": True, "result": "started"}
            r = await phone_post(self.client, "/phone/ack",
                                 {"id": data["id"], "prio": "high", "lat_ms": 120, **ack})
            self.keep.append((await r.json())["keep"])
        self.got.set()

    async def wait(self, timeout=2.0):
        await asyncio.wait_for(self.got.wait(), timeout)
        self.got.clear()
