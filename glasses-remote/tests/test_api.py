import asyncio
import json

import pytest

from conftest import (HOST, TOKEN, add_device, connect_phone, public_headers, send_cmd,
                      signed_headers)


async def recv_t(ws, t, timeout=2.0):
    """Prossimo messaggio di tipo `t` dal servizio (gli altri si scartano)."""
    while True:
        msg = await asyncio.wait_for(ws.receive_json(), timeout)
        if msg.get("t") == t:
            return msg


async def phone_acker(ws, ack):
    """Risponde al primo comando con `ack` (dict senza id)."""
    cmd = await recv_t(ws, "cmd")
    await ws.send_json({"t": "ack", "id": cmd["id"], **ack})
    return cmd


# ---- statici e intestazioni -------------------------------------------------------
async def test_static_and_security_headers(pub):
    r = await pub.get("/", headers={"Host": HOST})
    assert r.status == 200
    assert r.headers["Content-Type"].startswith("text/html")
    assert "default-src 'self'" in r.headers["Content-Security-Policy"]
    assert "frame-ancestors 'none'" in r.headers["Content-Security-Policy"]
    assert r.headers["Referrer-Policy"] == "no-referrer"
    assert r.headers["X-Content-Type-Options"] == "nosniff"
    assert r.headers["Cache-Control"] == "max-age=300"
    assert "Date" in r.headers
    html = await r.text()
    assert 'name="mrbd-web-app-capable" content="yes"' in html
    assert "user-scalable" not in html


async def test_manifest(pub):
    r = await pub.get("/.well-known/meta-wearables-manifest.json", headers={"Host": HOST})
    assert r.status == 200
    assert r.headers["Content-Type"] == "application/json; charset=utf-8"
    m = json.loads(await r.read())
    assert m == {"version": 1, "name": "Jarvis", "appearance": {
        "theme_color": "#3867D6", "icon": {"src": "../icon.svg", "type": "monochrome"}}}
    r = await pub.get("/icon.svg", headers={"Host": HOST})
    assert r.status == 200 and r.headers["Content-Type"] == "image/svg+xml"


async def test_web_app_is_small(remote):
    total = sum(len(body) for body, _ in remote.static.values())
    assert total < 12 * 1024


@pytest.mark.parametrize("host", ["evil.example", "127.0.0.1", "rb-test.example.net.evil.com"])
async def test_wrong_host_404(pub, host):
    assert (await pub.get("/", headers={"Host": host})).status == 404
    r = await pub.post("/api/v1/cmd", data=b"{}", headers={**public_headers(), "Host": host})
    assert r.status == 404


async def test_closed_path_list(pub):
    for path in ("/index.html", "/web/app.js", "/.env", "/data/devices.json", "/api/", "/../x"):
        r = await pub.get(path, headers={"Host": HOST})
        assert r.status == 404, path
        assert r.headers["Cache-Control"] == "no-store"


async def test_api_requires_post_json_and_origin(pub):
    h = public_headers()
    assert (await pub.post("/api/v1/cmd", data=b"{}", headers={**h, "Content-Type": "text/plain"})
            ).status == 415
    assert (await pub.post("/api/v1/cmd", data=b"{}", headers={**h, "Origin": "https://evil.example"})
            ).status == 403
    r = await pub.post("/api/v1/cmd", data=b"{}", headers={**h, "Origin": f"https://{HOST}"})
    assert r.status == 401
    assert r.headers["Cache-Control"] == "no-store"
    assert (await pub.post("/api/v1/cmd", data=b"x" * 600, headers=h)).status == 413


# ---- comandi firmati ----------------------------------------------------------------
async def test_status_ok_phone_offline(pub, remote):
    did, key = add_device(remote)
    r = await send_cmd(pub, did, key, "status")
    assert r.status == 200
    assert await r.json() == {"ok": True, "result": "status", "state": {"phone": "offline"}}
    assert remote.store.get_device(did)["last_used"]


async def test_ask_phone_offline(pub, remote):
    did, key = add_device(remote)
    r = await send_cmd(pub, did, key, "ask")
    assert await r.json() == {"ok": False, "reason": "phone_offline", "state": {"phone": "offline"}}


async def test_bad_signature_and_unknown_device(pub, remote):
    did, key = add_device(remote)
    r = await send_cmd(pub, did, bytes(32), "status")
    assert r.status == 401 and await r.json() == {"err": "auth"}
    r = await send_cmd(pub, "Z" * 22, key, "status")
    assert r.status == 401
    r = await pub.post("/api/v1/cmd", data=b'{"cmd":"status"}', headers=public_headers())
    assert r.status == 401


async def test_body_is_signed(pub, remote):
    did, key = add_device(remote)
    h = signed_headers(did, key, b'{"cmd":"status"}')
    r = await pub.post("/api/v1/cmd", data=b'{"cmd":"live"}', headers=h)
    assert r.status == 401


async def test_replay_rejected(pub, remote):
    did, key = add_device(remote)
    body = b'{"cmd":"status"}'
    h = signed_headers(did, key, body)
    assert (await pub.post("/api/v1/cmd", data=body, headers=h)).status == 200
    assert (await pub.post("/api/v1/cmd", data=body, headers=h)).status == 401


async def test_timestamp_window(pub, remote):
    import time
    did, key = add_device(remote)
    remote.started_ms = 0
    remote.dev_status.interval = 0
    now = int(time.time() * 1000)
    for ts in (now - 40_000, now + 40_000):
        r = await send_cmd(pub, did, key, "status", ts=ts)
        assert r.status == 401
        body = await r.json()
        assert body["err"] == "ts" and abs(body["now"] - now) < 5_000
    assert (await send_cmd(pub, did, key, "status", ts=now - 20_000)).status == 200


async def test_clock_skew_does_not_block_ip(pub, remote):
    """Firma valida con l'orologio sfasato: 401 "ts", ma l'IP non si blocca (review, punto 2)."""
    import time
    did, key = add_device(remote)
    remote.dev_status.interval = 0
    ip = "198.51.100.10"
    old = int(time.time() * 1000) - 45_000
    for _ in range(8):
        r = await send_cmd(pub, did, key, "status", ts=old, ip=ip)
        assert r.status == 401 and (await r.json())["err"] == "ts"
    assert (await send_cmd(pub, did, key, "status", ip=ip)).status == 200
    assert not remote.guard.is_blocked(ip)


async def test_wrong_key_with_bad_ts_still_counts(pub, remote):
    """Senza una firma valida l'orario non si guarda: errore normale, conta per il blocco."""
    import time
    did, _ = add_device(remote)
    old = int(time.time() * 1000) - 45_000
    r = await send_cmd(pub, did, bytes(32), "status", ts=old)
    assert r.status == 401 and await r.json() == {"err": "auth"}


async def test_ts_before_start_rejected(pub, remote):
    """Dopo un riavvio la cache dei nonce è vuota: le firme di prima non valgono più."""
    import time
    did, key = add_device(remote)
    remote.started_ms = int(time.time() * 1000)
    r = await send_cmd(pub, did, key, "status", ts=remote.started_ms - 5_000)
    assert r.status == 401 and (await r.json())["err"] == "ts"
    assert (await send_cmd(pub, did, key, "status")).status == 200


async def test_revoked_device(pub, remote):
    did, key = add_device(remote)
    assert (await send_cmd(pub, did, key, "status")).status == 200
    remote.store.revoke(did)
    assert (await send_cmd(pub, did, key, "status")).status == 401


@pytest.mark.parametrize("body", [b'{"cmd":"open_door"}', b'{"cmd":"ask","x":1}', b'[]',
                                  b"not json", b'{"cmd":"ASK"}'])
async def test_closed_command_list(pub, remote, body):
    did, key = add_device(remote)
    r = await pub.post("/api/v1/cmd", data=body, headers=signed_headers(did, key, body))
    assert r.status == 400


async def test_per_device_rate(pub, remote, phone_client):
    did, key = add_device(remote)
    ws = await connect_phone(phone_client)
    task = asyncio.create_task(phone_acker(ws, {"ok": True, "result": "started"}))
    r1 = await (await send_cmd(pub, did, key, "ask")).json()
    await task
    assert r1["ok"] is True
    r2 = await (await send_cmd(pub, did, key, "live")).json()
    assert r2["ok"] is False and r2["reason"] == "rate"
    # lo status ha un limite suo
    assert (await (await send_cmd(pub, did, key, "status")).json())["ok"] is True
    assert (await (await send_cmd(pub, did, key, "status")).json())["reason"] == "rate"
    await ws.close()


async def test_ip_rate_limit(pub, remote):
    did, key = add_device(remote)
    remote.dev_status.interval = 0
    codes = [(await send_cmd(pub, did, key, "status", ip="198.51.100.9")).status
             for _ in range(21)]
    assert codes[:20] == [200] * 20
    assert codes[20] == 429
    assert (await send_cmd(pub, did, key, "status", ip="198.51.100.10")).status == 200


async def test_ip_blocked_after_bad_signatures(pub, remote):
    did, key = add_device(remote)
    ip = "192.0.2.66"
    for _ in range(5):
        assert (await send_cmd(pub, did, bytes(32), "status", ip=ip)).status == 401
    # bloccato anche con una firma valida; gli altri IP e il dispositivo no
    assert (await send_cmd(pub, did, key, "status", ip=ip)).status == 429
    assert (await send_cmd(pub, did, key, "status", ip="192.0.2.67")).status == 200


# ---- telefono -------------------------------------------------------------------------
async def test_phone_requires_token(phone_client):
    r = await phone_client.get("/phone")
    assert r.status == 401
    r = await phone_client.get("/phone", headers={"Authorization": "Bearer " + "x" * 64})
    assert r.status == 401
    assert (await phone_client.get("/other")).status == 404


async def test_ask_started_with_state(pub, remote, phone_client):
    did, key = add_device(remote)
    ws = await connect_phone(phone_client)
    await ws.send_json({"t": "state", "mic": "armed", "glasses": "connected", "audio": "glasses",
                        "mode": "idle", "remote_on": True})
    await asyncio.sleep(0.05)
    task = asyncio.create_task(phone_acker(ws, {"ok": True, "result": "started"}))
    r = await (await send_cmd(pub, did, key, "ask")).json()
    cmd = await task
    assert cmd["cmd"] == "ask" and len(cmd["id"]) == 22
    import time
    assert 0 < cmd["exp"] - time.time() * 1000 <= 4_100
    assert r == {"ok": True, "result": "started", "state": {
        "phone": "online", "mic": "armed", "glasses": "connected", "audio": "glasses",
        "mode": "idle"}}
    await ws.close()


async def test_phone_reasons_passed_and_sanitized(pub, remote, phone_client):
    did, key = add_device(remote)
    remote.dev_cmd.interval = 0
    ws = await connect_phone(phone_client)
    task = asyncio.create_task(phone_acker(ws, {"ok": False, "reason": "busy"}))
    assert (await (await send_cmd(pub, did, key, "live")).json())["reason"] == "busy"
    await task
    task = asyncio.create_task(phone_acker(ws, {"ok": False, "reason": "<script>"}))
    assert (await (await send_cmd(pub, did, key, "stop")).json())["reason"] == "phone_error"
    await task
    await ws.close()


async def test_phone_timeout(pub, remote, phone_client):
    did, key = add_device(remote)
    ws = await connect_phone(phone_client)
    r = await (await send_cmd(pub, did, key, "ask")).json()
    assert r["ok"] is False and r["reason"] == "phone_timeout"
    # il comando dato per fallito viene annullato sul telefono (review, punto 3)
    cmd = await recv_t(ws, "cmd")
    cancel = await recv_t(ws, "cancel")
    assert cancel == {"t": "cancel", "id": cmd["id"]}
    await ws.close()


def test_cmd_ttl_shorter_than_ack_wait():
    from glasses_remote import phone
    assert phone.CMD_TTL_MS < phone.ACK_TIMEOUT_S * 1000


async def test_stop_bypasses_switch_and_rate(pub, remote, phone_client):
    """Stop passa sempre, come sul telefono (review, punto 5)."""
    did, key = add_device(remote)
    ws = await connect_phone(phone_client)
    task = asyncio.create_task(phone_acker(ws, {"ok": True, "result": "started"}))
    assert (await (await send_cmd(pub, did, key, "ask")).json())["ok"] is True
    await task
    # subito dopo ask (limite di 2 s per dispositivo)
    task = asyncio.create_task(phone_acker(ws, {"ok": True, "result": "stopped"}))
    r = await (await send_cmd(pub, did, key, "stop")).json()
    assert (await task)["cmd"] == "stop"
    assert r["ok"] is True and r["result"] == "stopped"
    # con il telecomando spento
    remote.store.set_enabled(False)
    task = asyncio.create_task(phone_acker(ws, {"ok": True, "result": "stopped"}))
    r = await (await send_cmd(pub, did, key, "stop")).json()
    await task
    assert r["ok"] is True
    assert (await (await send_cmd(pub, did, key, "live")).json())["reason"] == "disabled"
    await ws.close()


async def test_phone_message_error_keeps_channel(remote, phone_client, monkeypatch):
    """Un errore interno su un messaggio non chiude la WebSocket (review, punto 9)."""
    async def boom():
        raise OSError("disco pieno")
    monkeypatch.setattr(remote.phone, "send_devices", boom)
    ws = await connect_phone(phone_client)
    await ws.send_json({"t": "devices_get"})
    await asyncio.sleep(0.05)
    assert remote.phone.online
    await ws.send_json({"t": "state", "mic": "armed"})
    await asyncio.sleep(0.05)
    assert remote.phone.state["mic"] == "armed"
    await ws.close()


async def test_status_not_forwarded_to_phone(pub, remote, phone_client):
    did, key = add_device(remote)
    ws = await connect_phone(phone_client)
    await ws.send_json({"t": "state", "mic": "not_armed", "glasses": "unknown", "audio": "phone",
                        "mode": "live", "remote_on": True})
    await asyncio.sleep(0.05)
    r = await (await send_cmd(pub, did, key, "status")).json()
    assert r["state"]["mic"] == "not_armed" and r["state"]["mode"] == "live"
    with pytest.raises(asyncio.TimeoutError):
        await recv_t(ws, "cmd", timeout=0.2)
    await ws.close()


async def test_disabled_switches(pub, remote, phone_client):
    did, key = add_device(remote)
    remote.dev_cmd.interval = 0
    ws = await connect_phone(phone_client)
    await ws.send_json({"t": "state", "remote_on": False})
    await asyncio.sleep(0.05)
    assert (await (await send_cmd(pub, did, key, "ask")).json())["reason"] == "disabled"
    await ws.send_json({"t": "state", "remote_on": True})
    await asyncio.sleep(0.05)
    remote.store.set_enabled(False)
    assert (await (await send_cmd(pub, did, key, "ask")).json())["reason"] == "disabled"
    remote.store.set_enabled(True)
    remote.cfg.remote_enabled = False
    assert (await (await send_cmd(pub, did, key, "ask")).json())["reason"] == "disabled"
    await ws.close()


async def test_new_phone_connection_replaces_old(pub, remote, phone_client):
    did, key = add_device(remote)
    ws1 = await connect_phone(phone_client)
    ws2 = await connect_phone(phone_client)
    msg = await ws1.receive(timeout=2)
    assert ws1.closed or msg.type.name in ("CLOSE", "CLOSED")
    task = asyncio.create_task(phone_acker(ws2, {"ok": True, "result": "started"}))
    assert (await (await send_cmd(pub, did, key, "ask")).json())["ok"] is True
    await task
    await ws2.close()
    await asyncio.sleep(0.05)
    assert not remote.phone.online


async def test_phone_heartbeat(remote, phone_client):
    """Il servizio manda i ping: un telefono che risponde resta, uno muto cade (review, punto 1)."""
    remote.phone.heartbeat_s = 0.2
    # risponde ai ping (come OkHttp) senza mandare nulla di suo
    ws = await phone_client.ws_connect("/phone", headers={"Authorization": f"Bearer {TOKEN}"},
                                       autoping=True)
    reader = asyncio.create_task(ws.receive())
    await asyncio.sleep(0.8)
    assert remote.phone.online
    reader.cancel()
    await ws.close()
    await asyncio.sleep(0.05)
    # non risponde ai ping: fuori dopo heartbeat + heartbeat/2
    ws = await connect_phone(phone_client)  # autoping=False
    await asyncio.sleep(0.05)
    assert remote.phone.online
    await asyncio.sleep(0.6)
    assert not remote.phone.online
    await ws.close()


async def test_alert_on_bad_signature(pub, remote, phone_client):
    did, _ = add_device(remote)
    ws = await connect_phone(phone_client)
    await send_cmd(pub, did, bytes(32), "status")
    alert = await recv_t(ws, "alert")
    assert alert == {"t": "alert", "kind": "bad_sig", "n": 1}
    await ws.close()


# ---- abbinamento end to end ---------------------------------------------------------
async def test_pair_start_closed(pub):
    r = await pub.post("/api/pair/start", data=b"{}", headers=public_headers())
    assert r.status == 403 and await r.json() == {"err": "closed"}


async def test_pairing_end_to_end(pub, remote, phone_client):
    ws = await connect_phone(phone_client)
    await ws.send_json({"t": "pair_window", "open": True})
    await asyncio.sleep(0.05)
    h = public_headers()
    r = await pub.post("/api/pair/start", data=b"{}", headers={**h, "User-Agent": "RBD"})
    assert r.status == 200
    start = await r.json()
    assert set(start) == {"pair_id", "poll_secret", "code", "ttl_s"} and start["ttl_s"] == 120
    req = await recv_t(ws, "pair_request")
    assert req["code"] == start["code"] and req["pair_id"] == start["pair_id"]
    assert req["ua"] == "RBD" and req["ip"] == "203.0.113.7"
    assert "poll_secret" not in req
    # una sola richiesta in sospeso
    r = await pub.post("/api/pair/start", data=b"{}", headers=public_headers("203.0.113.8"))
    assert r.status == 409
    poll = json.dumps({"pair_id": start["pair_id"], "poll_secret": start["poll_secret"]}).encode()
    r = await pub.post("/api/pair/poll", data=poll, headers=h)
    assert await r.json() == {"status": "pending"}
    bad = json.dumps({"pair_id": start["pair_id"], "poll_secret": "x" * 22}).encode()
    assert (await pub.post("/api/pair/poll", data=bad, headers=h)).status == 401
    await ws.send_json({"t": "pair_approve", "pair_id": start["pair_id"], "name": "Ray-Ban Display"})
    devices = await recv_t(ws, "devices")
    assert [d["name"] for d in devices["list"]] == ["Ray-Ban Display"]
    assert "key" not in devices["list"][0]
    got = await (await pub.post("/api/pair/poll", data=poll, headers=h)).json()
    assert got["status"] == "approved"
    assert await (await pub.post("/api/pair/poll", data=poll, headers=h)).json() == {"status": "expired"}
    # la chiave consegnata funziona
    from glasses_remote import auth
    key = auth.b64u_dec(got["key"])
    assert (await send_cmd(pub, got["device_id"], key, "status")).status == 200
    # finestra chiusa dopo l'abbinamento
    assert (await pub.post("/api/pair/start", data=b"{}", headers=h)).status == 403
    # revoca dal telefono
    await ws.send_json({"t": "revoke", "device_id": got["device_id"]})
    assert (await recv_t(ws, "devices"))["list"] == []
    assert (await send_cmd(pub, got["device_id"], key, "status")).status == 401
    await ws.close()


async def test_pair_start_needs_phone_and_pending_resent(pub, remote, phone_client):
    ws = await connect_phone(phone_client)
    await ws.send_json({"t": "pair_window", "open": True})
    await asyncio.sleep(0.05)
    start = await (await pub.post("/api/pair/start", data=b"{}", headers=public_headers())).json()
    await recv_t(ws, "pair_request")
    await ws.close()
    await asyncio.sleep(0.05)
    # telefono assente: niente nuovi abbinamenti
    r = await pub.post("/api/pair/start", data=b"{}", headers=public_headers("203.0.113.9"))
    assert r.status == 403
    # il telefono torna: la richiesta in sospeso gli viene rimandata
    ws = await connect_phone(phone_client)
    req = await recv_t(ws, "pair_request")
    assert req["pair_id"] == start["pair_id"] and req["code"] == start["code"]
    await ws.close()


async def test_pair_start_limits(pub, remote, phone_client):
    ws = await connect_phone(phone_client)
    await ws.send_json({"t": "pair_window", "open": True})
    await asyncio.sleep(0.05)
    codes = []
    for _ in range(4):
        r = await pub.post("/api/pair/start", data=b"{}", headers=public_headers())
        codes.append(r.status)
        if r.status == 200:
            await ws.send_json({"t": "pair_deny", "pair_id": (await r.json())["pair_id"]})
            await asyncio.sleep(0.05)
    assert codes == [200, 200, 200, 429]
    await ws.close()


async def test_pair_denied(pub, remote, phone_client):
    ws = await connect_phone(phone_client)
    await ws.send_json({"t": "pair_window", "open": True})
    await asyncio.sleep(0.05)
    start = await (await pub.post("/api/pair/start", data=b"{}", headers=public_headers())).json()
    await ws.send_json({"t": "pair_deny", "pair_id": start["pair_id"]})
    await asyncio.sleep(0.05)
    poll = json.dumps({"pair_id": start["pair_id"], "poll_secret": start["poll_secret"]}).encode()
    assert await (await pub.post("/api/pair/poll", data=poll, headers=public_headers())).json() \
        == {"status": "denied"}
    assert remote.store.list_devices() == []
    await ws.close()


def test_token_in_conftest_is_long_enough():
    assert len(TOKEN) >= 32
