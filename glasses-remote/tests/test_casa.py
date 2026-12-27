"""Comando `casa`: apre il menu Casa sulla lente, senza microfono e senza essere un turno."""

import asyncio
import json
import secrets

import pytest
from conftest import PhoneSim, add_device, phone_post, register_phone, send_cmd, signed_headers

from glasses_remote import auth, fcm
from glasses_remote.phone import ACK_TIMEOUT_S, CASA_ACK_TIMEOUT_S, CMD_TTL_MS

# RemoteDispatcher.HOME_AFTER_EXP_MS nell'app: il telefono rinuncia alla lente 6 s dopo `exp`
PHONE_GIVES_UP_S = CMD_TTL_MS / 1000 + 6


async def test_casa_end_to_end(pub, remote, phone_client, fake_fcm):
    did, key = add_device(remote)
    await register_phone(phone_client)
    sim = PhoneSim(phone_client, fake_fcm)
    r = await (await send_cmd(pub, did, key, "casa")).json()
    assert r["ok"] is True and r["result"] == "started"
    data = sim.received[0]
    assert data["t"] == "cmd" and data["cmd"] == "casa"
    # la firma copre la parola del comando
    assert data["sig"] == fcm.push_sig(remote.phone.push_key, "cmd", "casa", data["id"], data["exp"])
    assert fake_fcm.messages[0]["android"]["priority"].lower() == "high"
    await asyncio.sleep(0.05)
    assert sim.keep == [True]


@pytest.mark.parametrize("mode", ["idle", "live", "turn"])
async def test_casa_does_not_change_mode(pub, remote, phone_client, fake_fcm, mode):
    """Il menu non è un turno: niente "Turno in corso", e una live sotto resta live."""
    did, key = add_device(remote)
    await register_phone(phone_client)
    await phone_post(phone_client, "/phone/state", {"mode": mode})
    PhoneSim(phone_client, fake_fcm)
    r = await (await send_cmd(pub, did, key, "casa")).json()
    assert r["ok"] is True and r["state"]["mode"] == mode
    assert remote.phone.known_idle() is (mode == "idle")


@pytest.mark.parametrize("reason", ["home_off", "lens_failed", "glasses_disconnected",
                                    "tap_needed", "notifications_off", "expired", "disabled",
                                    "unknown_cmd"])
async def test_casa_reasons_reach_the_page(pub, remote, phone_client, fake_fcm, reason):
    did, key = add_device(remote)
    await register_phone(phone_client)
    PhoneSim(phone_client, fake_fcm, ack={"ok": False, "reason": reason})
    r = await (await send_cmd(pub, did, key, "casa")).json()
    assert r["ok"] is False and r["reason"] == reason


async def test_casa_waits_longer_than_the_others(pub, remote, phone_client, fake_fcm):
    """L'ack arriva a menu sulla lente: oltre l'attesa degli altri comandi vale ancora."""
    did, key = add_device(remote)
    remote.dev_cmd.interval = 0
    remote.phone.ack_timeout = 0.1
    remote.phone.casa_ack_timeout = 1.0
    await register_phone(phone_client)
    sim = PhoneSim(phone_client, fake_fcm, delay=0.3)
    assert (await (await send_cmd(pub, did, key, "casa")).json())["ok"] is True
    assert (await (await send_cmd(pub, did, key, "live")).json())["reason"] == "phone_timeout"
    await asyncio.sleep(0.3)
    assert sim.keep == [True, False]


async def test_casa_timeout(pub, remote, phone_client, fake_fcm):
    did, key = add_device(remote)
    remote.phone.casa_ack_timeout = 0.1
    await register_phone(phone_client)
    r = await (await send_cmd(pub, did, key, "casa")).json()
    assert r["ok"] is False and r["reason"] == "phone_timeout"


def test_casa_ack_wait_covers_the_phone():
    """Il telefono risponde sempre prima: dopo exp + 6 s ha già detto perché non si è aperta."""
    assert ACK_TIMEOUT_S < PHONE_GIVES_UP_S < CASA_ACK_TIMEOUT_S


async def test_casa_once_and_switches(pub, remote, phone_client, fake_fcm):
    did, key = add_device(remote)
    await register_phone(phone_client)
    PhoneSim(phone_client, fake_fcm)
    body = json.dumps({"cmd": "casa", "once": auth.b64u(secrets.token_bytes(16))},
                      separators=(",", ":")).encode()
    out = []
    for _ in range(2):
        r = await pub.post("/api/v1/cmd", data=body, headers=signed_headers(did, key, body))
        out.append(await r.json())
    assert out[0]["ok"] is True and "dup" not in out[0]
    assert out[1]["ok"] is True and out[1]["dup"] is True
    assert len(fake_fcm.messages) == 1
    # stesso limite di ask e live, stesso interruttore
    assert (await (await send_cmd(pub, did, key, "casa")).json())["reason"] == "rate"
    await phone_post(phone_client, "/phone/config", {"remote_on": False})
    assert (await (await send_cmd(pub, did, key, "casa")).json())["reason"] == "disabled"
    assert len(fake_fcm.messages) == 1
