"""Aggiornamento firmware via WiFi: controlli sull'immagine, avviso al device, download."""
import struct

import httpx
import pytest

import firmware
import server
from conftest import FakeDeviceWS


def image(project="jarvis_atoms3r", version="5.4.1-ws", size=5000):
    head = bytes([0xE9]) + bytes(31)
    desc = struct.pack("<IIII32s32s", 0xABCD5432, 0, 0, 0, version.encode(), project.encode())
    return (head + desc).ljust(size, b"\x5a")


@pytest.fixture
async def client(monkeypatch):
    monkeypatch.setattr(server, "DEVICE_API_TOKEN", "tok")
    firmware._images.clear()
    transport = httpx.ASGITransport(app=server.app)
    async with httpx.AsyncClient(transport=transport, base_url="http://t",
                                 headers={"Authorization": "Bearer tok"}) as c:
        yield c


@pytest.fixture
async def atom(fake_relay):
    c = server.DeviceConnection("AABBCC", FakeDeviceWS())
    c.firmware_version = "5.4.0-ws"
    c.caps = {"ota"}
    server._connections["AABBCC"] = c
    yield c
    server._connections.pop("AABBCC", None)
    c.close()


async def test_update_then_download(client, atom):
    data = image()
    r = await client.post("/api/ota/aabbcc", content=data)
    assert r.status_code == 200
    assert r.json() == {"device_id": "AABBCC", "from": "5.4.0-ws", "to": "5.4.1-ws"}
    msg = [m for m in atom.ws.json if m["type"] == "ota_update"][-1]
    assert msg["size"] == len(data)
    got = await client.get(msg["path"], headers={"Authorization": ""})
    assert got.status_code == 200 and got.content == data
    assert int(got.headers["content-length"]) == len(data)

    await server._handle_text(atom, '{"type":"ota_status","status":"error","detail":"flash write"}')
    device = [d for d in (await client.get("/api/devices")).json() if d["device_id"] == "AABBCC"][0]
    assert device["ota"] == {"status": "error", "detail": "flash write"} and device["ota_capable"]


@pytest.mark.parametrize("data,why", [
    (b"hello", "not an ESP32"),
    (image(project="other"), "another project"),
    (bytes([0xE9]) + bytes(5000), "descriptor"),
    (image(size=firmware.MAX_SIZE + 1), "larger"),
])
async def test_wrong_image_refused(client, atom, data, why):
    r = await client.post("/api/ota/AABBCC", content=data)
    assert r.status_code == 400 and why in r.json()["detail"]
    assert atom.ota is None


async def test_refused_when_not_possible(client, atom):
    assert (await client.post("/api/ota/AABBCC", content=image(),
                              headers={"Authorization": "Bearer no"})).status_code == 401
    assert (await client.post("/api/ota/FFFFFF", content=image())).status_code == 404
    atom.state = server.DeviceState.STREAMING
    assert (await client.post("/api/ota/AABBCC", content=image())).status_code == 409
    atom.state = server.DeviceState.IDLE
    atom.caps = set()
    r = await client.post("/api/ota/AABBCC", content=image())
    assert r.status_code == 409 and "USB" in r.json()["detail"]


async def test_unknown_firmware(client):
    assert (await client.get("/firmware/00.bin")).status_code == 404
