import asyncio
import json
import time

import pytest

from conftest import (FID, HOST, PHONE_AUTH, TOKEN, PhoneSim, add_device, fcm_error,
                      phone_post, public_headers, register_phone, send_cmd, signed_headers)
from glasses_remote import fcm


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
async def test_status_without_phone(pub, remote, fake_fcm):
    did, key = add_device(remote)
    r = await send_cmd(pub, did, key, "status")
    assert r.status == 200
    assert await r.json() == {"ok": True, "result": "status",
                              "state": {"phone": "none", "remote_on": True}}
    assert remote.store.get_device(did)["last_used"]
    assert fake_fcm.messages == []


async def test_ask_without_phone_does_not_call_google(pub, remote, fake_fcm):
    did, key = add_device(remote)
    r = await send_cmd(pub, did, key, "ask")
    body = await r.json()
    assert body["ok"] is False and body["reason"] == "no_phone"
    assert fake_fcm.messages == []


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


async def test_per_device_rate(pub, remote, phone_client, fake_fcm):
    did, key = add_device(remote)
    await register_phone(phone_client)
    PhoneSim(phone_client, fake_fcm)
    r1 = await (await send_cmd(pub, did, key, "ask")).json()
    assert r1["ok"] is True
    r2 = await (await send_cmd(pub, did, key, "live")).json()
    assert r2["ok"] is False and r2["reason"] == "rate"
    # lo status ha un limite suo
    assert (await (await send_cmd(pub, did, key, "status")).json())["ok"] is True
    assert (await (await send_cmd(pub, did, key, "status")).json())["reason"] == "rate"
    assert len(fake_fcm.messages) == 1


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


# ---- canale del telefono (HTTP, Bearer) ----------------------------------------------
PHONE_PATHS = [("post", "/phone/fcm-token"), ("post", "/phone/ack"), ("post", "/phone/state"),
               ("post", "/phone/config"), ("post", "/phone/pair/window"),
               ("get", "/phone/pair/pending"), ("post", "/phone/pair/approve"),
               ("post", "/phone/pair/deny"), ("get", "/phone/devices"),
               ("post", "/phone/devices/revoke"), ("post", "/phone/test"),
               ("post", "/phone/diary")]


async def test_phone_requires_token(phone_client):
    for method, path in PHONE_PATHS:
        r = await getattr(phone_client, method)(path)
        assert r.status == 401, path
        assert await r.json() == {"err": "auth"}
        r = await getattr(phone_client, method)(
            path, headers={"Authorization": "Bearer " + "x" * 64})
        assert r.status == 401, path
    assert (await phone_client.get("/phone", headers=PHONE_AUTH)).status == 404
    assert (await phone_client.get("/other", headers=PHONE_AUTH)).status == 404
    # niente più WebSocket
    assert (await phone_client.get("/phone/ws", headers=PHONE_AUTH)).status == 404


async def test_phone_body_limits(phone_client):
    r = await phone_client.post("/phone/fcm-token", data=b"x" * 3000, headers=PHONE_AUTH)
    assert r.status == 413
    r = await phone_client.post("/phone/fcm-token", data=b"not json", headers=PHONE_AUTH)
    assert r.status == 400
    for fid in ("", "a" * 10, "bad fid with spaces", 42, "x" * 1500):
        r = await phone_post(phone_client, "/phone/fcm-token", {"fid": fid})
        assert r.status in (400, 413), fid


async def test_fcm_token_registration(pub, remote, phone_client):
    import os
    import stat
    did, key = add_device(remote)
    await register_phone(phone_client)
    assert remote.phone_store.fid == FID and remote.phone_store.app == "0.6.1-glasses"
    assert stat.S_IMODE(os.stat(remote.phone_store.path).st_mode) == 0o600
    st = (await (await send_cmd(pub, did, key, "status")).json())["state"]
    assert st == {"phone": "registered", "remote_on": True, "seen_s": 0, "mode": "idle"}
    # FID nuovo (reinstallazione): l'ultimo vince
    await register_phone(phone_client, fid="N" * 22)
    assert remote.phone_store.fid == "N" * 22


async def test_ask_started_end_to_end(pub, remote, phone_client, fake_fcm):
    did, key = add_device(remote)
    await register_phone(phone_client)
    sim = PhoneSim(phone_client, fake_fcm)
    t0 = int(time.time() * 1000)
    r = await (await send_cmd(pub, did, key, "ask")).json()
    assert r["ok"] is True and r["result"] == "started"
    assert r["state"]["phone"] == "registered"
    await asyncio.sleep(0.05)
    assert sim.keep == [True]
    [msg] = fake_fcm.messages
    assert msg["fid"] == FID and "token" not in msg
    assert msg["android"] == {"priority": "high", "ttl": "10s",
                              "restricted_package_name": "com.jarvis.voice",
                              "direct_boot_ok": False}
    d = msg["data"]
    assert set(d) == {"t", "v", "cmd", "id", "exp", "sig"}
    assert d["t"] == "cmd" and d["v"] == "1" and d["cmd"] == "ask" and len(d["id"]) == 22
    assert all(isinstance(v, str) for v in d.values())
    assert 0 < int(d["exp"]) - t0 <= 4_100
    k = fcm.push_key(TOKEN)
    assert d["sig"] == fcm.push_sig(k, "cmd", "ask", d["id"], d["exp"])
    # JWT del service account
    assert fake_fcm.jwt_claims["iss"].startswith("glasses-remote-fcm@")


async def test_oauth_token_cached(pub, remote, phone_client, fake_fcm):
    did, key = add_device(remote)
    remote.dev_cmd.interval = 0
    await register_phone(phone_client)
    PhoneSim(phone_client, fake_fcm)
    for cmd in ("ask", "live", "stop"):
        assert (await (await send_cmd(pub, did, key, cmd)).json())["ok"] is True
    assert fake_fcm.token_requests == 1 and len(fake_fcm.messages) == 3


async def test_phone_reasons_passed_and_sanitized(pub, remote, phone_client, fake_fcm):
    did, key = add_device(remote)
    remote.dev_cmd.interval = 0
    await register_phone(phone_client)
    sim = PhoneSim(phone_client, fake_fcm)
    for reason, expected in (("busy", "busy"), ("tap_needed", "tap_needed"),
                             ("mic_denied", "mic_denied"), ("expired", "expired"),
                             ("notifications_off", "notifications_off"),
                             ("<script>", "phone_error"), ("mic_not_armed", "phone_error")):
        sim.ack = {"ok": False, "reason": reason}
        r = await (await send_cmd(pub, did, key, "live")).json()
        assert r["ok"] is False and r["reason"] == expected, reason
    await asyncio.sleep(0.05)
    assert sim.keep == [False] * 7


async def test_phone_timeout_and_late_ack(pub, remote, phone_client, fake_fcm):
    """Ack oltre l'attesa: la lente dice "non risponde" e il telefono riceve keep:false."""
    did, key = add_device(remote)
    await register_phone(phone_client)
    sim = PhoneSim(phone_client, fake_fcm, delay=0.8)
    r = await (await send_cmd(pub, did, key, "ask")).json()
    assert r["ok"] is False and r["reason"] == "phone_timeout"
    await asyncio.sleep(0.6)
    assert sim.keep == [False]
    assert remote.phone._acks == {}


async def test_ack_unknown_or_malformed(phone_client):
    r = await phone_post(phone_client, "/phone/ack", {"id": "Z" * 22, "ok": True})
    assert await r.json() == {"keep": False}
    r = await phone_post(phone_client, "/phone/ack", {"id": "../x", "ok": True})
    assert r.status == 400
    r = await phone_post(phone_client, "/phone/ack", {"ok": True})
    assert r.status == 400


def test_cmd_ttl_shorter_than_ack_wait():
    from glasses_remote import phone
    assert phone.CMD_TTL_MS < phone.ACK_TIMEOUT_S * 1000
    assert phone.ACK_TIMEOUT_S * 1000 < phone.PUSH_TTL_S * 1000


# ---- errori FCM -------------------------------------------------------------------------
async def ask_once(pub, remote, phone_client, fake_fcm, replies):
    did, key = add_device(remote)
    await register_phone(phone_client)
    PhoneSim(phone_client, fake_fcm)
    fake_fcm.replies = list(replies)
    return await (await send_cmd(pub, did, key, "ask")).json()


async def test_unregistered_clears_registration(pub, remote, phone_client, fake_fcm):
    r = await ask_once(pub, remote, phone_client, fake_fcm,
                       [fcm_error(404, "NOT_FOUND", "UNREGISTERED", "Requested entity was not found.")])
    assert r["reason"] == "no_phone" and r["state"]["phone"] == "none"
    assert remote.phone_store.fid is None


async def test_404_without_unregistered_keeps_registration(pub, remote, phone_client, fake_fcm):
    """Progetto o endpoint sbagliati: 404 senza errorCode, il FID resta."""
    r = await ask_once(pub, remote, phone_client, fake_fcm,
                       [fcm_error(404, "NOT_FOUND", None, "Requested entity was not found.")])
    assert r["reason"] == "push_failed" and remote.phone_store.fid == FID
    assert len(fake_fcm.messages) == 1


async def test_invalid_argument_on_target_clears(pub, remote, phone_client, fake_fcm):
    r = await ask_once(pub, remote, phone_client, fake_fcm, [fcm_error(
        400, "INVALID_ARGUMENT", "INVALID_ARGUMENT",
        "The registration token is not a valid FCM registration token", ["message.fid"])])
    assert r["reason"] == "no_phone" and remote.phone_store.fid is None


async def test_invalid_argument_on_payload_keeps_registration(pub, remote, phone_client, fake_fcm):
    r = await ask_once(pub, remote, phone_client, fake_fcm, [fcm_error(
        400, "INVALID_ARGUMENT", None,
        'Invalid JSON payload received. Unknown name "fid" at \'message\': Cannot find field.',
        ["message"])])
    assert r["reason"] == "push_failed" and remote.phone_store.fid == FID


@pytest.mark.parametrize("http,status,code", [(403, "PERMISSION_DENIED", "SENDER_ID_MISMATCH"),
                                              (403, "PERMISSION_DENIED", None),
                                              (429, "RESOURCE_EXHAUSTED", "QUOTA_EXCEEDED")])
async def test_fatal_errors_no_retry(pub, remote, phone_client, fake_fcm, http, status, code):
    r = await ask_once(pub, remote, phone_client, fake_fcm, [fcm_error(http, status, code)])
    assert r["reason"] == "push_failed"
    assert len(fake_fcm.messages) == 1 and remote.phone_store.fid == FID


async def test_unavailable_retried_once(pub, remote, phone_client, fake_fcm):
    r = await ask_once(pub, remote, phone_client, fake_fcm,
                       [fcm_error(503, "UNAVAILABLE", "UNAVAILABLE")])
    assert r["ok"] is True and len(fake_fcm.messages) == 2


async def test_unavailable_twice_fails(pub, remote, phone_client, fake_fcm):
    r = await ask_once(pub, remote, phone_client, fake_fcm,
                       [fcm_error(503, "UNAVAILABLE", "UNAVAILABLE"),
                        fcm_error(500, "INTERNAL", "INTERNAL")])
    assert r["reason"] == "push_failed" and len(fake_fcm.messages) == 2


async def test_send_timeout_is_push_failed(pub, remote, phone_client, fake_fcm):
    remote.fcm.send_timeout_s = 0.2
    fake_fcm.delay = 0.5
    r = await ask_once(pub, remote, phone_client, fake_fcm, [])
    # timeout, un nuovo tentativo, di nuovo timeout
    assert r["reason"] == "push_failed"


async def test_401_invalidates_oauth_token(pub, remote, phone_client, fake_fcm):
    r = await ask_once(pub, remote, phone_client, fake_fcm,
                       [fcm_error(401, "UNAUTHENTICATED")])
    assert r["reason"] == "push_failed" and fake_fcm.token_requests == 1
    remote.dev_cmd.interval = 0
    did, key = add_device(remote, "altro")
    assert (await (await send_cmd(pub, did, key, "ask")).json())["ok"] is True
    assert fake_fcm.token_requests == 2


async def test_without_credentials(tmp_path, aiohttp_client, fake_fcm):
    from conftest import ROOT
    from glasses_remote.app import Config, Remote, build_phone_app, build_public_app
    for creds in ("", str(tmp_path / "missing.json")):
        cfg = Config(public_host=HOST, phone_token=TOKEN, data_dir=str(tmp_path / "d"),
                     web_dir=str(ROOT / "web"), fcm_credentials=creds)
        r = Remote(cfg)
        assert not r.fcm.configured
        pub = await aiohttp_client(build_public_app(r))
        ph = await aiohttp_client(build_phone_app(r))
        await register_phone(ph)
        did, key = add_device(r)
        body = await (await send_cmd(pub, did, key, "ask")).json()
        assert body["reason"] == "push_failed"
        assert await (await phone_post(ph, "/phone/test")).json() == {"ok": False,
                                                                       "err": "push_failed"}
        assert r.phone_store.fid == FID


# ---- stato, interruttori, stop ------------------------------------------------------
async def test_stop_bypasses_switch_and_rate(pub, remote, phone_client, fake_fcm):
    did, key = add_device(remote)
    await register_phone(phone_client)
    sim = PhoneSim(phone_client, fake_fcm)
    assert (await (await send_cmd(pub, did, key, "ask")).json())["ok"] is True
    # subito dopo ask (limite di 2 s per dispositivo)
    sim.ack = {"ok": True, "result": "stopped"}
    r = await (await send_cmd(pub, did, key, "stop")).json()
    assert r["ok"] is True and r["result"] == "stopped"
    assert fake_fcm.messages[-1]["data"]["cmd"] == "stop"
    # con il telecomando spento
    remote.store.set_enabled(False)
    r = await (await send_cmd(pub, did, key, "stop")).json()
    assert r["ok"] is True
    assert (await (await send_cmd(pub, did, key, "live")).json())["reason"] == "disabled"


async def test_stop_to_idle_phone_answered_locally(pub, remote, phone_client, fake_fcm):
    """Telefono a riposo: lo stop non costa un messaggio ad alta priorità senza notifica."""
    did, key = add_device(remote)
    await register_phone(phone_client)
    sim = PhoneSim(phone_client, fake_fcm)
    # modalità mai saputa (servizio appena riavviato): lo stop parte
    sim.ack = {"ok": True, "result": "stopped"}
    assert (await (await send_cmd(pub, did, key, "stop")).json())["result"] == "stopped"
    assert len(fake_fcm.messages) == 1
    # dopo l'ack stopped il telefono è a riposo: niente FCM, e niente limite
    for _ in range(3):
        r = await (await send_cmd(pub, did, key, "stop")).json()
        assert r["ok"] is True and r["result"] == "stopped"
    assert len(fake_fcm.messages) == 1
    # stato idle dal telefono, anche vecchio: niente FCM
    await phone_post(phone_client, "/phone/state", {"mode": "live"})
    await phone_post(phone_client, "/phone/state", {"mode": "idle"})
    base = remote.phone.clock()
    remote.phone.clock = lambda: base + 600
    assert (await (await send_cmd(pub, did, key, "stop")).json())["ok"] is True
    assert len(fake_fcm.messages) == 1


async def test_stop_after_started_ack_is_forwarded_and_rate_limited(pub, remote, phone_client,
                                                                    fake_fcm):
    did, key = add_device(remote)
    await register_phone(phone_client)
    await phone_post(phone_client, "/phone/state", {"mode": "idle"})
    sim = PhoneSim(phone_client, fake_fcm)
    r = await (await send_cmd(pub, did, key, "live")).json()
    # l'ack started basta alla pagina per mostrare Stop, prima dello stato del telefono
    assert r["ok"] is True and r["state"]["mode"] == "live"
    # live in corso da più di 30 s senza cambi: il telefono rimanda lo stato, quindi resta live
    sim.ack = {"ok": False, "reason": "busy"}
    r = await (await send_cmd(pub, did, key, "stop")).json()
    assert fake_fcm.messages[-1]["data"]["cmd"] == "stop"
    n = len(fake_fcm.messages)
    r = await (await send_cmd(pub, did, key, "stop")).json()
    assert r == {"ok": False, "reason": "rate", "state": r["state"]}
    assert len(fake_fcm.messages) == n


async def test_state_and_status_not_forwarded(pub, remote, phone_client, fake_fcm):
    did, key = add_device(remote)
    remote.dev_status.interval = 0
    await register_phone(phone_client)
    r = await phone_post(phone_client, "/phone/state",
                         {"mic": "armed", "glasses": "disconnected", "audio": "phone",
                          "mode": "live", "remote_on": True})
    assert r.status == 204
    st = (await (await send_cmd(pub, did, key, "status")).json())["state"]
    assert st["mode"] == "live" and st["glasses"] == "disconnected" and st["audio"] == "phone"
    assert fake_fcm.messages == []
    # stato vecchio (FGS spento da più di 30 s): idle
    base = remote.phone.clock()
    remote.phone.clock = lambda: base + 31
    st = (await (await send_cmd(pub, did, key, "status")).json())["state"]
    assert st["mode"] == "idle" and "glasses" not in st


async def test_disabled_switches(pub, remote, phone_client, fake_fcm):
    did, key = add_device(remote)
    remote.dev_cmd.interval = 0
    await register_phone(phone_client)
    PhoneSim(phone_client, fake_fcm)
    assert await (await phone_post(phone_client, "/phone/config", {"remote_on": False})).json() \
        == {"ok": True}
    r = await (await send_cmd(pub, did, key, "ask")).json()
    assert r["reason"] == "disabled" and r["state"]["remote_on"] is False
    assert fake_fcm.messages == []
    await phone_post(phone_client, "/phone/config", {"remote_on": True})
    assert (await (await send_cmd(pub, did, key, "ask")).json())["ok"] is True
    remote.store.set_enabled(False)
    assert (await (await send_cmd(pub, did, key, "ask")).json())["reason"] == "disabled"
    remote.store.set_enabled(True)
    remote.cfg.remote_enabled = False
    assert (await (await send_cmd(pub, did, key, "ask")).json())["reason"] == "disabled"
    assert (await phone_post(phone_client, "/phone/config", {"remote_on": "no"})).status == 400


async def test_registration_survives_restart(remote, phone_client):
    from glasses_remote.app import Remote
    await register_phone(phone_client, remote_on=False)
    r2 = Remote(remote.cfg)
    assert r2.phone_store.fid == FID and r2.phone.remote_on is False
    assert not r2.enabled()
    await r2.fcm.close()


async def test_alert_on_bad_signature(pub, remote, phone_client, fake_fcm):
    did, _ = add_device(remote)
    await register_phone(phone_client)
    sim = PhoneSim(phone_client, fake_fcm)
    await send_cmd(pub, did, bytes(32), "status")
    await sim.wait()
    [msg] = fake_fcm.messages
    assert msg["android"]["priority"] == "normal"
    assert msg["android"]["collapse_key"] == "alert_bad_sig"
    d = msg["data"]
    assert d["t"] == "alert" and d["kind"] == "bad_sig" and d["n"] == "1"
    assert d["sig"] == fcm.push_sig(fcm.push_key(TOKEN), "alert", "bad_sig", d["id"], d["exp"])
    # al massimo uno per tipo ogni 5 minuti
    await send_cmd(pub, did, bytes(32), "status")
    await asyncio.sleep(0.1)
    assert len(fake_fcm.messages) == 1


async def test_phone_test_button(remote, phone_client, fake_fcm):
    assert await (await phone_post(phone_client, "/phone/test")).json() == {"ok": False,
                                                                            "err": "no_phone"}
    await register_phone(phone_client)
    sim = PhoneSim(phone_client, fake_fcm)
    assert await (await phone_post(phone_client, "/phone/test")).json() == {"ok": True}
    await sim.wait()
    await asyncio.sleep(0.05)
    d = fake_fcm.messages[0]["data"]
    assert d["t"] == "test" and "cmd" not in d
    assert d["sig"] == fcm.push_sig(fcm.push_key(TOKEN), "test", "", d["id"], d["exp"])
    assert sim.keep == [False]  # la prova non accende nulla


# ---- abbinamento end to end ---------------------------------------------------------
async def test_pair_start_closed(pub):
    r = await pub.post("/api/pair/start", data=b"{}", headers=public_headers())
    assert r.status == 403 and await r.json() == {"err": "closed"}


async def test_pairing_end_to_end(pub, remote, phone_client, fake_fcm):
    await register_phone(phone_client)
    sim = PhoneSim(phone_client, fake_fcm)
    assert (await phone_post(phone_client, "/phone/pair/window", {"open": True})).status == 200
    assert (await phone_client.get("/phone/pair/pending", headers=PHONE_AUTH)).status == 204
    h = public_headers()
    r = await pub.post("/api/pair/start", data=b"{}", headers={**h, "User-Agent": "RBD"})
    assert r.status == 200
    start = await r.json()
    assert set(start) == {"pair_id", "poll_secret", "code", "ttl_s"} and start["ttl_s"] == 120
    # notifica FCM: solo l'id, niente codice, IP o browser
    await sim.wait()
    msg = fake_fcm.messages[0]
    assert msg["android"]["priority"] == "high"
    d = msg["data"]
    assert d["t"] == "pair" and d["id"] == d["pair_id"] == start["pair_id"]
    assert set(d) == {"t", "v", "id", "pair_id", "exp", "sig"}
    assert d["sig"] == fcm.push_sig(fcm.push_key(TOKEN), "pair", "", d["id"], d["exp"])
    # i dettagli il telefono li scarica in tailnet
    req = await (await phone_client.get("/phone/pair/pending", headers=PHONE_AUTH)).json()
    assert req["code"] == start["code"] and req["pair_id"] == start["pair_id"]
    assert req["ua"] == "RBD" and req["ip"] == "203.0.113.7" and "poll_secret" not in req
    # una sola richiesta in sospeso
    r = await pub.post("/api/pair/start", data=b"{}", headers=public_headers("203.0.113.8"))
    assert r.status == 409
    poll = json.dumps({"pair_id": start["pair_id"], "poll_secret": start["poll_secret"]}).encode()
    r = await pub.post("/api/pair/poll", data=poll, headers=h)
    assert await r.json() == {"status": "pending"}
    bad = json.dumps({"pair_id": start["pair_id"], "poll_secret": "x" * 22}).encode()
    assert (await pub.post("/api/pair/poll", data=bad, headers=h)).status == 401
    r = await phone_post(phone_client, "/phone/pair/approve",
                         {"pair_id": start["pair_id"], "name": "Ray-Ban Display"})
    res = await r.json()
    assert res["ok"] is True and [d["name"] for d in res["list"]] == ["Ray-Ban Display"]
    assert "key" not in res["list"][0]
    got = await (await pub.post("/api/pair/poll", data=poll, headers=h)).json()
    assert got["status"] == "approved"
    assert await (await pub.post("/api/pair/poll", data=poll, headers=h)).json() == {"status": "expired"}
    # la chiave consegnata funziona
    from glasses_remote import auth
    key = auth.b64u_dec(got["key"])
    assert (await send_cmd(pub, got["device_id"], key, "status")).status == 200
    # finestra chiusa dopo l'abbinamento
    assert (await pub.post("/api/pair/start", data=b"{}", headers=h)).status == 403
    # dispositivi e revoca dal telefono
    lst = await (await phone_client.get("/phone/devices", headers=PHONE_AUTH)).json()
    assert [d["device_id"] for d in lst["list"]] == [got["device_id"]]
    r = await phone_post(phone_client, "/phone/devices/revoke", {"device_id": got["device_id"]})
    assert (await r.json())["list"] == []
    assert (await send_cmd(pub, got["device_id"], key, "status")).status == 401


async def test_pairing_works_without_fcm_registration(pub, remote, phone_client, fake_fcm):
    """Senza FID la notifica non parte, ma la richiesta si vede da /phone/pair/pending."""
    await phone_post(phone_client, "/phone/pair/window", {"open": True})
    r = await pub.post("/api/pair/start", data=b"{}", headers=public_headers())
    assert r.status == 200
    await asyncio.sleep(0.05)
    assert fake_fcm.messages == []
    req = await (await phone_client.get("/phone/pair/pending", headers=PHONE_AUTH)).json()
    assert req["code"] == (await r.json())["code"]


async def test_pair_window_close(pub, phone_client):
    await phone_post(phone_client, "/phone/pair/window", {"open": True})
    await phone_post(phone_client, "/phone/pair/window", {"open": False})
    assert (await pub.post("/api/pair/start", data=b"{}", headers=public_headers())).status == 403


async def test_pair_start_limits(pub, remote, phone_client):
    await phone_post(phone_client, "/phone/pair/window", {"open": True})
    # 8 all'ora per IP: ogni Web App a un'icona può doversi abbinare per conto suo
    # (storage isolato), 4 icone con un errore ciascuna; 10 all'ora in tutto
    async def starts(ip, n):
        codes = []
        for _ in range(n):
            r = await pub.post("/api/pair/start", data=b"{}", headers=public_headers(ip))
            codes.append(r.status)
            if r.status == 200:
                d = await phone_post(phone_client, "/phone/pair/deny",
                                     {"pair_id": (await r.json())["pair_id"]})
                assert await d.json() == {"ok": True}
        return codes
    assert await starts("203.0.113.20", 9) == [200] * 8 + [429]
    assert await starts("203.0.113.21", 3) == [200, 200, 429]


async def test_pair_denied(pub, remote, phone_client):
    await phone_post(phone_client, "/phone/pair/window", {"open": True})
    start = await (await pub.post("/api/pair/start", data=b"{}", headers=public_headers())).json()
    await phone_post(phone_client, "/phone/pair/deny", {"pair_id": start["pair_id"]})
    poll = json.dumps({"pair_id": start["pair_id"], "poll_secret": start["poll_secret"]}).encode()
    assert await (await pub.post("/api/pair/poll", data=poll, headers=public_headers())).json() \
        == {"status": "denied"}
    assert remote.store.list_devices() == []
    r = await phone_post(phone_client, "/phone/pair/approve", {"pair_id": start["pair_id"]})
    assert (await r.json())["ok"] is False


def test_token_in_conftest_is_long_enough():
    assert len(TOKEN) >= 32
