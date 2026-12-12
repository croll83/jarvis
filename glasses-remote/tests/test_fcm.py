import asyncio
import json
from pathlib import Path

import pytest

from conftest import FID, PROJECT
from glasses_remote import fcm
from glasses_remote.fcm import FcmSender, ServiceAccount

HERE = Path(__file__).resolve().parent
VECTOR = json.loads((HERE / "push_vector.json").read_text())


def test_push_vector():
    """Vettore condiviso con i test Kotlin (RemotePush): stessa chiave, stessa firma."""
    k = fcm.push_key(VECTOR["phone_token"])
    assert k.hex() == VECTOR["k_push_hex"]
    assert VECTOR["label"] == fcm.PUSH_KEY_LABEL.decode()
    for c in VECTOR["cases"]:
        d = c["data"]
        assert fcm.push_canonical(d["t"], c["a"], d["id"], d["exp"]).decode() == c["canonical"]
        assert fcm.push_sig(k, d["t"], c["a"], d["id"], d["exp"]) == d["sig"]


def test_push_sig_covers_everything():
    k = fcm.push_key("x" * 64)
    base = fcm.push_sig(k, "cmd", "ask", "A" * 22, "1000")
    assert base != fcm.push_sig(k, "cmd", "live", "A" * 22, "1000")
    assert base != fcm.push_sig(k, "cmd", "ask", "B" * 22, "1000")
    assert base != fcm.push_sig(k, "cmd", "ask", "A" * 22, "1001")
    assert base != fcm.push_sig(k, "test", "ask", "A" * 22, "1000")
    assert base != fcm.push_sig(fcm.push_key("y" * 64), "cmd", "ask", "A" * 22, "1000")


def test_service_account_validation(tmp_path):
    p = tmp_path / "sa.json"
    p.write_text(json.dumps({"type": "authorized_user"}))
    with pytest.raises(ValueError):
        ServiceAccount.load(str(p))
    s = FcmSender(str(p))
    assert not s.configured and "service account" in s.load_error
    p.write_text(json.dumps({"type": "service_account", "client_email": "a@b",
                             "private_key": "not a pem"}))
    assert not FcmSender(str(p)).configured


def test_project_id_override(sa_path):
    assert FcmSender(sa_path).project_id == PROJECT
    assert FcmSender(sa_path, project_id="altro").project_id == "altro"
    with pytest.raises(ValueError):
        FcmSender(sa_path, target_field="topic")


def test_build_message(sa_path):
    s = FcmSender(sa_path, target_field="token")
    m = s.build(FID, {"t": "alert", "n": 3}, priority="normal", ttl_s=86400,
                collapse_key="alert_bad_sig")["message"]
    assert m["token"] == FID and "fid" not in m
    assert m["data"] == {"t": "alert", "n": "3"}
    assert m["android"] == {"priority": "normal", "ttl": "86400s", "collapse_key": "alert_bad_sig",
                            "restricted_package_name": "com.jarvis.voice",
                            "direct_boot_ok": False}


@pytest.mark.parametrize("fields,message,expected", [
    (["message.fid"], "", True),
    (["message.token"], "", True),
    ([], "The registration token is not a valid FCM registration token", True),
    (["message"], 'Invalid JSON payload received. Unknown name "fid"', False),
    (["message.data"], "Invalid value", False),
    ([], "Invalid JSON payload received.", False),
])
def test_target_rejected(fields, message, expected):
    assert fcm._target_rejected("fid", fields, message) is expected


async def test_start_fetches_token_in_background(sa_path, fake_fcm):
    s = FcmSender(sa_path, endpoint=fake_fcm.url)
    await s.start()
    for _ in range(50):
        if fake_fcm.token_requests:
            break
        await asyncio.sleep(0.02)
    assert fake_fcm.token_requests == 1
    # cache: nessuno scambio in più
    assert await s.access_token() == fake_fcm.access_token
    assert fake_fcm.token_requests == 1
    await s.close()
    await s.close()  # idempotente


async def test_token_renewed_near_expiry(sa_path, fake_fcm):
    t = [1000.0]
    s = FcmSender(sa_path, endpoint=fake_fcm.url, clock=lambda: t[0])
    await s.access_token()
    t[0] += 3599 - 30  # meno di 60 s alla scadenza
    await s.access_token()
    assert fake_fcm.token_requests == 2
    await s.close()


async def test_send_ok_and_no_credentials(sa_path, fake_fcm):
    s = FcmSender(sa_path, endpoint=fake_fcm.url)
    res = await s.send(FID, {"t": "test"})
    assert res.ok and fake_fcm.messages[0]["fid"] == FID
    await s.close()
    res = await FcmSender(None).send(FID, {"t": "test"})
    assert res.status == "no_credentials" and not res.ok


async def test_no_retry_past_deadline(sa_path, fake_fcm):
    from conftest import fcm_error
    s = FcmSender(sa_path, endpoint=fake_fcm.url)
    fake_fcm.replies = [fcm_error(503, "UNAVAILABLE", "UNAVAILABLE")]
    res = await s.send(FID, {"t": "cmd"}, deadline=s.clock() + 0.5)
    assert res.status == "failed" and len(fake_fcm.messages) == 1
    await s.close()


async def test_token_exchange_failure(sa_path, fake_fcm, tmp_path):
    sa = json.loads(Path(sa_path).read_text())
    sa["token_uri"] = fake_fcm.url + "/nope"
    p = tmp_path / "sa2.json"
    p.write_text(json.dumps(sa))
    s = FcmSender(str(p), endpoint=fake_fcm.url)
    res = await s.send(FID, {"t": "test"})
    assert res.status == "failed" and res.error.startswith("oauth")
    assert fake_fcm.messages == []
    await s.close()
