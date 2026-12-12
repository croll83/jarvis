import json
import secrets
import time
from pathlib import Path

import pytest

from glasses_remote import auth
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


@pytest.fixture
def remote(tmp_path):
    cfg = Config(public_host=HOST, phone_token=TOKEN, data_dir=str(tmp_path / "data"),
                 web_dir=str(ROOT / "web"))
    r = Remote(cfg)
    r.phone.ack_timeout = 0.3
    return r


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


async def connect_phone(phone_client, token=TOKEN):
    ws = await phone_client.ws_connect("/phone", headers={"Authorization": f"Bearer {token}"},
                                       autoping=False)
    await ws.send_json({"t": "hello", "v": 1, "app": "test"})
    return ws
