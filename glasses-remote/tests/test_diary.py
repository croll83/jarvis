"""POST /phone/diary: diario remoto dell'app, solo righe di log (DIAGNOSI-066.md, sezione 7)."""

import json
import logging

import pytest

from glasses_remote import diary
from glasses_remote.diary import DIARY_MAX_BODY, DIARY_MAX_EVENTS, RATE_EVENTS, RATE_REQ

from conftest import PHONE_AUTH, TOKEN, phone_post

T0 = 1_797_269_429_772  # 2026-12-14T17:30:29.772Z


def ev(seq=1, k="voice_channel", d=None, t=T0):
    e = {"t": t, "seq": seq, "k": k}
    if d is not None:
        e["d"] = d
    return e


def batch(*events, app="0.6.7-glasses"):
    return {"v": 1, "app": app, "events": list(events)}


def diary_lines(caplog):
    return [r.getMessage() for r in caplog.records
            if r.name == "glasses_remote.diario" and r.levelno == logging.INFO]


@pytest.fixture(autouse=True)
def _log_info(caplog):
    caplog.set_level(logging.INFO, logger="glasses_remote")


async def test_requires_token(phone_client):
    r = await phone_client.post("/phone/diary", json=batch(ev()))
    assert r.status == 401 and await r.json() == {"err": "auth"}
    r = await phone_post(phone_client, "/phone/diary", batch(ev()), token="x" * 64)
    assert r.status == 401


async def test_get_not_allowed(phone_client):
    r = await phone_client.get("/phone/diary", headers=PHONE_AUTH)
    assert r.status == 405


async def test_one_line_per_event(phone_client, remote, caplog):
    remote.phone.wall_ms = lambda: T0 + 5_400
    b = batch(ev(7, "voice_channel", {"state": "open", "err": "none", "n": 3, "ok": True,
                                      "lat_ms": 418, "ratio": 0.123456}),
              ev(8, "launch_app"),
              ev(9, "route_guard", {"to": "blocked", "why": "zeri", "model_playing": False}))
    r = await phone_post(phone_client, "/phone/diary", b)
    assert r.status == 200
    assert await r.json() == {"ok": True, "n": 3, "last_seq": 9}
    lines = diary_lines(caplog)
    assert lines == [
        'diario seq=7 k=voice_channel t=2026-12-14T17:30:29.772Z rit_s=5 app=0.6.7-glasses '
        'state="open" err="none" n=3 ok=true lat_ms=418 ratio=0.123',
        "diario seq=8 k=launch_app t=2026-12-14T17:30:29.772Z rit_s=5 app=0.6.7-glasses",
        'diario seq=9 k=route_guard t=2026-12-14T17:30:29.772Z rit_s=5 app=0.6.7-glasses '
        'to="blocked" why="zeri" model_playing=false',
    ]
    # il telefono non risulta "visto" dal diario in modo diverso dagli altri endpoint
    assert remote.phone.last_seen_ms is not None


async def test_strings_cleaned_and_truncated(phone_client, caplog):
    long = "a" * 300
    d = {"msg": "riga\nfinta k=launch_app", "long": long, "quote": 'Jarvis "Live" si avvia'}
    r = await phone_post(phone_client, "/phone/diary", batch(ev(d=d)))
    assert r.status == 200
    (line,) = diary_lines(caplog)
    assert "\n" not in line
    assert 'msg="riga finta k=launch_app"' in line
    assert f'long="{"a" * diary.STR_MAX}"' in line and "a" * (diary.STR_MAX + 1) not in line
    assert 'quote="Jarvis \\"Live\\" si avvia"' in line


async def test_coordinates_and_tokens_redacted(phone_client, caplog):
    d = {"where": "fix 45.464211, 9.190123 ok",
         "err": "Bearer " + TOKEN[:30] + "9Zq",
         "code": "cZ1yGkX4Tg2Wb3hD5nQ7pLxx",
         "action": "com.meta.wearable.AI_ACTIONS_LAUNCH_APP"}
    r = await phone_post(phone_client, "/phone/diary", batch(ev(d=d)))
    assert r.status == 200
    (line,) = diary_lines(caplog)
    assert "45.464211" not in line and "9.190123" not in line
    assert TOKEN[:30] not in line and "cZ1yGkX4Tg2Wb3hD5nQ7pL" not in line
    assert 'where="fix [redatto] ok"' in line
    assert 'code="[redatto]"' in line
    # identificatori senza cifre restano leggibili
    assert 'action="com.meta.wearable.AI_ACTIONS_LAUNCH_APP"' in line


@pytest.mark.parametrize("key", ["lat", "lon", "lng", "latitude", "longitude", "gps_fix",
                                 "location", "coords", "phone_token", "token", "secret",
                                 "transcript", "user_utterance", "stt_text", "auth", "fid"])
async def test_forbidden_keys_reject_batch(phone_client, caplog, key):
    r = await phone_post(phone_client, "/phone/diary", batch(ev(d={key: 1})))
    assert r.status == 400
    assert await r.json() == {"err": "bad_request", "why": "forbidden_key"}
    assert diary_lines(caplog) == []


async def test_latency_key_allowed(phone_client):
    r = await phone_post(phone_client, "/phone/diary", batch(ev(d={"lat_ms": 5})))
    assert r.status == 200


@pytest.mark.parametrize("body,why", [
    ([], "bad_shape"),
    ({"v": 1, "app": "x", "events": [ev()], "extra": 1}, "bad_shape"),
    ({"v": 1, "events": [ev()]}, "bad_shape"),
    ({"v": 2, "app": "x", "events": [ev()]}, "bad_version"),
    ({"v": True, "app": "x", "events": [ev()]}, "bad_version"),
    ({"v": 1, "app": "", "events": [ev()]}, "bad_app"),
    ({"v": 1, "app": "a b", "events": [ev()]}, "bad_app"),
    ({"v": 1, "app": "x" * 41, "events": [ev()]}, "bad_app"),
    ({"v": 1, "app": "0.6.7\n", "events": [ev()]}, "bad_app"),
    ({"v": 1, "app": "x", "events": []}, "bad_events"),
    ({"v": 1, "app": "x", "events": {}}, "bad_events"),
    (batch("evento"), "bad_event"),
    (batch({"t": T0, "seq": 1}), "bad_event"),
    (batch(ev() | {"x": 1}), "bad_event"),
    (batch(ev(t="1797269429772")), "bad_time"),
    (batch(ev(t=1_797_269_429)), "bad_time"),
    (batch(ev(t=float(T0))), "bad_time"),
    (batch(ev(seq=-1)), "bad_seq"),
    (batch(ev(seq=True)), "bad_seq"),
    (batch(ev(seq=1.5)), "bad_seq"),
    (batch(ev(k="Voice")), "bad_kind"),
    (batch(ev(k="voice-channel")), "bad_kind"),
    (batch(ev(k="a" * 25)), "bad_kind"),
    (batch(ev(k="")), "bad_kind"),
    (batch(ev(k="k1")), "bad_kind"),
    (batch(ev(k="voice\n")), "bad_kind"),
    (batch(ev(d=[1])), "bad_fields"),
    (batch(ev(d={f"f_{chr(97 + i)}": i for i in range(diary.DIARY_MAX_FIELDS + 1)})),
     "bad_fields"),
    (batch(ev(d={"Bad": 1})), "bad_key"),
    (batch(ev(d={"a" * 25: 1})), "bad_key"),
    (batch(ev(d={"x1": 1})), "bad_key"),
    (batch(ev(d={"state\n": "x"})), "bad_key"),
    (batch(ev(d={"nested": {"a": 1}})), "bad_value"),
    (batch(ev(d={"lst": [1, 2]})), "bad_value"),
    (batch(ev(d={"none": None})), "bad_value"),
    (batch(ev(d={"big": 2 ** 60})), "bad_value"),
])
async def test_rejects_anything_else(phone_client, caplog, body, why):
    r = await phone_post(phone_client, "/phone/diary", body)
    assert r.status == 400
    assert await r.json() == {"err": "bad_request", "why": why}
    assert diary_lines(caplog) == []


async def test_rejects_bad_json_and_nan(phone_client):
    h = {**PHONE_AUTH, "Content-Type": "application/json"}
    r = await phone_client.post("/phone/diary", data=b"{not json", headers=h)
    assert r.status == 400 and (await r.json())["why"] == "bad_shape"
    body = json.dumps(batch(ev(d={"x": float("nan")})))
    r = await phone_client.post("/phone/diary", data=body.encode(), headers=h)
    assert r.status == 400 and (await r.json())["why"] == "bad_value"


async def test_one_bad_event_rejects_whole_batch(phone_client, caplog):
    r = await phone_post(phone_client, "/phone/diary", batch(ev(1), ev(2, k="BAD"), ev(3)))
    assert r.status == 400
    assert diary_lines(caplog) == []


async def test_max_events(phone_client, caplog):
    events = [ev(i, d={"s": "x" * 50}) for i in range(DIARY_MAX_EVENTS)]
    body = json.dumps(batch(*events)).encode()
    assert len(body) <= DIARY_MAX_BODY
    r = await phone_post(phone_client, "/phone/diary", batch(*events))
    assert r.status == 200 and (await r.json())["n"] == DIARY_MAX_EVENTS
    assert len(diary_lines(caplog)) == DIARY_MAX_EVENTS
    r = await phone_post(phone_client, "/phone/diary",
                         batch(*[ev(i) for i in range(DIARY_MAX_EVENTS + 1)]))
    assert r.status == 400 and (await r.json())["why"] == "too_many_events"


async def test_body_limits(phone_client, caplog):
    h = {**PHONE_AUTH, "Content-Type": "application/json"}
    # oltre i 2 KB degli altri endpoint ma entro i 16 KB: accettato
    events = [ev(i, d={"s": "y" * 100}) for i in range(30)]
    body = json.dumps(batch(*events)).encode()
    assert 2048 < len(body) <= DIARY_MAX_BODY
    r = await phone_client.post("/phone/diary", data=body, headers=h)
    assert r.status == 200
    big = json.dumps(batch(ev(d={"s": "z" * (DIARY_MAX_BODY + 10)}))).encode()
    r = await phone_client.post("/phone/diary", data=big, headers=h)
    assert r.status == 413 and await r.json() == {"err": "too_large"}

    # senza Content-Length (chunked): stesso limite
    async def gen(data):
        for i in range(0, len(data), 1000):
            yield data[i:i + 1000]

    r = await phone_client.post("/phone/diary", data=gen(big), headers=h)
    assert r.status == 413


async def test_other_endpoints_keep_small_limit(phone_client):
    h = {**PHONE_AUTH, "Content-Type": "application/json"}
    big = json.dumps({"mode": "idle", "pad": "x" * 3000}).encode()
    r = await phone_client.post("/phone/state", data=big, headers=h)
    assert r.status == 413

    async def gen(data):
        for i in range(0, len(data), 500):
            yield data[i:i + 500]

    r = await phone_client.post("/phone/state", data=gen(big), headers=h)
    assert r.status == 413
    # la richiesta piccola continua a funzionare
    r = await phone_post(phone_client, "/phone/state", {"mode": "idle"})
    assert r.status == 204


async def test_rate_limit_requests(phone_client, remote, caplog):
    t = [1000.0]
    remote.phone.clock = lambda: t[0]
    for i in range(RATE_REQ):
        r = await phone_post(phone_client, "/phone/diary", batch(ev(i)))
        assert r.status == 200, i
    r = await phone_post(phone_client, "/phone/diary", batch(ev(99)))
    assert r.status == 429
    res = await r.json()
    assert res["err"] == "rate" and 1 <= res["retry_s"] <= 60
    assert "seq=99" not in " ".join(diary_lines(caplog))
    t[0] += 61
    r = await phone_post(phone_client, "/phone/diary", batch(ev(99)))
    assert r.status == 200


async def test_rate_limit_events(phone_client, remote):
    t = [1000.0]
    remote.phone.clock = lambda: t[0]
    sent = 0
    seq = 0
    while sent + DIARY_MAX_EVENTS <= RATE_EVENTS:
        r = await phone_post(phone_client, "/phone/diary",
                             batch(*[ev(seq + i) for i in range(DIARY_MAX_EVENTS)]))
        assert r.status == 200
        sent += DIARY_MAX_EVENTS
        seq += DIARY_MAX_EVENTS
        t[0] += 6  # sotto il limite delle richieste al minuto
    assert sent == RATE_EVENTS
    r = await phone_post(phone_client, "/phone/diary", batch(ev(seq)))
    assert r.status == 429 and (await r.json())["err"] == "rate"
    t[0] += 601
    r = await phone_post(phone_client, "/phone/diary", batch(ev(seq)))
    assert r.status == 200


async def test_rejects_logged_at_most_once_per_minute(phone_client, caplog):
    for _ in range(5):
        await phone_post(phone_client, "/phone/diary", {"v": 9})
    warns = [r for r in caplog.records
             if r.name == "glasses_remote.diario" and r.levelno == logging.WARNING]
    assert len(warns) == 1
    assert "bad_shape" in warns[0].getMessage()
