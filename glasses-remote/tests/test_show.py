"""Mostra sugli occhiali: /svc/show, /phone/show/<id>, /phone/show/ack (DESIGN-fase3-4.md 5, 7.3, 7.4)."""

import asyncio
import base64
import json
from pathlib import Path

import pytest

from conftest import FID, TOKEN, FakeClock, fcm_error, phone_post, register_phone
from glasses_remote import fcm, show
from glasses_remote.app import Config
from glasses_remote.show import ContentError, ShowHub, build_svc_app, validate_content

SHOW_TOKEN = "s" * 64
SVC_AUTH = {"Authorization": f"Bearer {SHOW_TOKEN}"}
HERE = Path(__file__).resolve().parent
def _jpeg(w=32, h=16, pad=0):
    """JPEG minimo: SOI, APP0, SOF0 con le dimensioni, EOI."""
    return (b"\xff\xd8\xff\xe0\x00\x10JFIF\x00\x01\x01\x00\x00\x01\x00\x01\x00\x00"
            + b"\xff\xc0\x00\x11\x08" + h.to_bytes(2, "big") + w.to_bytes(2, "big") + b"\x03" + b"\x00" * 9
            + b"\x00" * pad + b"\xff\xd9")


def _png(w=32, h=16, pad=0):
    """PNG minimo fino all'IHDR con le dimensioni."""
    return (b"\x89PNG\r\n\x1a\n\x00\x00\x00\x0dIHDR" + w.to_bytes(4, "big") + h.to_bytes(4, "big")
            + b"\x08\x02\x00\x00\x00\x00\x00\x00\x00" + b"\x00" * pad)


JPEG = _jpeg()
PNG = _png()


def b64(raw):
    return base64.b64encode(raw).decode()


def card(**kw):
    c = {"v": 1, "kind": "card", "title": "Lista della spesa", "body": "Latte, pane, uova"}
    c.update(kw)
    return c


@pytest.fixture
async def svc(aiohttp_client, remote):
    remote.show.ack_timeout = 0.5
    return await aiohttp_client(build_svc_app(remote.show, SHOW_TOKEN))


async def post_show(svc, content, token=SHOW_TOKEN, source="test", **extra):
    body = {"content": content, "source": source, **extra}
    return await svc.post("/svc/show", json=body,
                          headers={"Authorization": f"Bearer {token}"})


class ShowPhone:
    """Telefono finto: al messaggio `show` scarica il contenuto e manda l'ack."""

    def __init__(self, phone_client, fake_fcm, ack=None, delay=0.0, fetch=True):
        self.client = phone_client
        self.ack = ack if ack is not None else {"ok": True, "result": "shown", "lat_ms": 840}
        self.delay = delay
        self.fetch = fetch
        self.received = []
        self.fetched = []
        self.ack_replies = []
        self.done = asyncio.Event()
        fake_fcm.on_message = self.on_message

    async def on_message(self, msg):
        data = msg["data"]
        self.received.append(msg)
        if data["t"] != "show":
            return
        if self.fetch:
            r = await self.client.get(f"/phone/show/{data['id']}",
                                      headers={"Authorization": f"Bearer {TOKEN}"})
            self.fetched.append((r.status, await r.json()))
        if self.delay:
            await asyncio.sleep(self.delay)
        if self.ack is not False:
            r = await phone_post(self.client, "/phone/show/ack",
                                 {"id": data["id"], "prio": "high", **self.ack})
            self.ack_replies.append((r.status, await r.json()))
        self.done.set()


# ---- validazione ---------------------------------------------------------------------
def test_validate_defaults_and_normalization():
    out = validate_content(card())
    assert out == {"v": 1, "kind": "card", "title": "Lista della spesa",
                   "body": "Latte, pane, uova", "icon": "info", "ttl_s": 20}
    out = validate_content({"v": 1, "kind": "text", "body": "Ciao"})
    assert out["title"] == "Jarvis"
    out = validate_content({"v": 1, "kind": "list", "title": "Spesa", "items": ["Latte"],
                            "icon": "spesa", "ttl_s": 120})
    assert out["items"] == ["Latte"] and out["icon"] == "spesa" and out["ttl_s"] == 120
    out = validate_content(card(image={"mime": "image/png", "b64": b64(PNG)}, body="a\nb"))
    assert out["image"]["mime"] == "image/png" and out["body"] == "a\nb"


@pytest.mark.parametrize("content", [
    None, [], "x",
    card(extra=1),                                  # chiave sconosciuta
    card(v=2), card(v=True), card(v="1"),
    card(kind="video"),
    {"v": 1, "kind": "card", "body": "x"},          # titolo obbligatorio per card
    {"v": 1, "kind": "list", "items": ["a"]},       # e per list
    card(title=""), card(title="   "), card(title="x" * 61), card(title=5),
    card(body=""), card(body="x" * 1201),
    {"v": 1, "kind": "card", "title": "t"},         # body obbligatorio per card
    {"v": 1, "kind": "text"},                       # e per text
    card(title="a\tb"), card(body="a\rb"), card(body="a\x00b"), card(body="a\x85b"),
    card(items=["a"]),                              # items solo per list
    {"v": 1, "kind": "list", "title": "t", "items": []},
    {"v": 1, "kind": "list", "title": "t", "items": ["a"] * 11},
    {"v": 1, "kind": "list", "title": "t", "items": ["x" * 81]},
    {"v": 1, "kind": "list", "title": "t", "items": [""]},
    {"v": 1, "kind": "list", "title": "t", "items": "abc"},
    {"v": 1, "kind": "list", "title": "t", "items": ["a"], "body": "b"},
    card(icon="razzo"), card(icon=None),
    card(ttl_s=4), card(ttl_s=121), card(ttl_s=20.5), card(ttl_s=True), card(ttl_s="20"),
    card(image={"mime": "image/gif", "b64": b64(b"GIF89a")}),
    card(image={"mime": "image/jpeg", "b64": b64(PNG)}),          # magic byte sbagliati
    card(image={"mime": "image/png", "b64": b64(JPEG)}),
    card(image={"mime": "image/jpeg", "b64": "!!non base64!!"}),
    card(image={"mime": "image/jpeg", "b64": b64(JPEG), "w": 3}),
    card(image={"mime": "image/png", "b64": b64(_png(10000, 10000))}),   # bomba di decompressione
    card(image={"mime": "image/jpeg", "b64": b64(_jpeg(10, 4097))}),
    card(image={"mime": "image/jpeg", "b64": b64(b"\xff\xd8\xff\xe0" + b"\x00" * 100)}),  # senza SOF
    card(image={"mime": "image/jpeg", "b64": ""}),
    card(image={"mime": "image/jpeg", "b64": b64(b"\xff\xd8\xff" + b"\x00" * 256_000)}),
    {"v": 1, "kind": "text", "body": "x", "image": {"mime": "image/png", "b64": b64(PNG)}},
])
def test_validate_rejects(content):
    with pytest.raises(ContentError):
        validate_content(content)


def test_validate_limits_accepted():
    validate_content(card(title="x" * 60, body="y" * 1200, ttl_s=5))
    validate_content({"v": 1, "kind": "list", "title": "t", "items": ["z" * 80] * 10})
    big = _jpeg(pad=256_000 - len(_jpeg()))
    validate_content(card(image={"mime": "image/jpeg", "b64": b64(big)}))


def test_describe_never_has_body():
    c = validate_content(card(title="T" * 50, body="segreto 1234"))
    d = show.describe(c)
    assert "segreto" not in d and "1234" not in d
    assert "T" * 29 + "…" in d and "body=12" in d


def test_push_vector_show():
    vec = json.loads((HERE / "push_vector.json").read_text())
    case = next(c for c in vec["cases"] if c["data"]["t"] == "show")
    k = fcm.push_key(vec["phone_token"])
    d = case["data"]
    assert case["a"] == "" and set(d) == {"t", "v", "id", "exp", "sig"}
    assert fcm.push_canonical("show", "", d["id"], d["exp"]).decode() == case["canonical"]
    assert d["sig"] == "AhTrTKkiUjPLKW5isX3WG6DQ7V49XI6QIJb5FJf_XFI"
    assert fcm.push_sig(k, "show", "", d["id"], d["exp"]) == d["sig"]


# ---- configurazione e /svc -------------------------------------------------------------
def test_config_show_token():
    base = {"PUBLIC_HOST": "h.example", "PHONE_TOKEN": TOKEN}
    cfg = Config.from_env(base)
    assert cfg.show_token == "" and cfg.svc_port == 5013
    cfg = Config.from_env({**base, "SHOW_TOKEN": SHOW_TOKEN, "SVC_PORT": "5099"})
    assert cfg.show_token == SHOW_TOKEN and cfg.svc_port == 5099
    with pytest.raises(SystemExit):
        Config.from_env({**base, "SHOW_TOKEN": "corto"})
    with pytest.raises(SystemExit):
        Config.from_env({**base, "SHOW_TOKEN": TOKEN})


def test_svc_app_needs_token(remote):
    with pytest.raises(ValueError):
        build_svc_app(remote.show, "")


async def test_svc_auth(svc):
    r = await svc.post("/svc/show", json={"content": card()})
    assert r.status == 401 and await r.json() == {"err": "auth"}
    r = await post_show(svc, card(), token="x" * 64)
    assert r.status == 401
    r = await svc.post("/svc/show", json={"content": card()},
                       headers={"Authorization": f"Basic {SHOW_TOKEN}"})
    assert r.status == 401
    r = await svc.get("/svc/show", headers=SVC_AUTH)
    assert r.status == 405
    r = await svc.post("/svc/altro", headers=SVC_AUTH)
    assert r.status == 404


async def test_svc_bad_request(svc, fake_fcm):
    for body in (b"", b"non json", b"[]", json.dumps({"source": "x"}).encode(),
                 json.dumps({"content": card(), "altro": 1}).encode(),
                 json.dumps({"content": card(kind="video")}).encode()):
        r = await svc.post("/svc/show", data=body,
                           headers={**SVC_AUTH, "Content-Type": "application/json"})
        assert r.status == 400 and await r.json() == {"err": "bad_request"}, body
    assert fake_fcm.messages == []


async def test_svc_too_large(svc):
    big = b"x" * (show.SVC_MAX_BODY + 10)
    r = await svc.post("/svc/show", data=big,
                       headers={**SVC_AUTH, "Content-Type": "application/json"})
    assert r.status == 413


async def test_no_phone(svc, fake_fcm):
    r = await post_show(svc, card())
    assert r.status == 200 and await r.json() == {"delivered": False, "reason": "no_phone"}
    assert fake_fcm.messages == []


# ---- giro completo ----------------------------------------------------------------------
async def test_shown_roundtrip(svc, phone_client, fake_fcm, remote):
    await register_phone(phone_client)
    sim = ShowPhone(phone_client, fake_fcm)
    content = card(image={"mime": "image/jpeg", "b64": b64(JPEG)}, icon="spesa", ttl_s=30)
    r = await post_show(svc, content, source="hermes-marco:glasses-display")
    assert r.status == 200
    assert await r.json() == {"delivered": True, "result": "shown", "lat_ms": 840}
    msg = sim.received[0]
    data = msg["data"]
    # FCM: solo tipo, versione, id, scadenza e firma; niente contenuto
    assert set(data) == {"t", "v", "id", "exp", "sig"}
    assert data["t"] == "show" and data["v"] == "1"
    assert data["sig"] == fcm.push_sig(fcm.push_key(TOKEN), "show", "", data["id"], data["exp"])
    assert "Lista" not in json.dumps(msg) and "Latte" not in json.dumps(msg)
    assert msg["fid"] == FID
    assert msg["android"]["priority"] == "high" and msg["android"]["ttl"] == "20s"
    assert "collapse_key" not in msg["android"]
    exp_delta = int(data["exp"]) - remote.show.wall_ms()
    assert 18_000 < exp_delta <= 20_000
    # il telefono ha scaricato il contenuto normalizzato
    status, body = sim.fetched[0]
    assert status == 200 and body["id"] == data["id"]
    assert body["content"] == validate_content(content)
    assert sim.ack_replies == [(200, {"ok": True})]
    # dopo l'ack il contenuto non c'è più
    r = await phone_client.get(f"/phone/show/{data['id']}",
                               headers={"Authorization": f"Bearer {TOKEN}"})
    assert r.status == 404 and await r.json() == {"err": "gone"}
    assert len(remote.show) == 0


@pytest.mark.parametrize("reason,expected", [
    ("not_worn", "not_worn"), ("folded", "folded"), ("disabled", "disabled"),
    ("glasses_disconnected", "glasses_disconnected"), ("fgs_denied", "fgs_denied"),
    ("lens_failed", "lens_failed"), ("fetch_failed", "fetch_failed"),
    ("bad_content", "bad_content"), ("expired", "expired"), ("boh", "phone_error"),
])
async def test_ack_with_reason(svc, phone_client, fake_fcm, reason, expected):
    await register_phone(phone_client)
    ShowPhone(phone_client, fake_fcm, ack={"ok": False, "reason": reason})
    r = await post_show(svc, card())
    assert await r.json() == {"delivered": False, "reason": expected}


async def test_phone_timeout_then_late_ack(svc, phone_client, fake_fcm, remote):
    await register_phone(phone_client)
    sim = ShowPhone(phone_client, fake_fcm, delay=0.8)
    r = await post_show(svc, card())
    assert await r.json() == {"delivered": False, "reason": "phone_timeout"}
    # il telefono ha scaricato in tempo; l'ack arriva dopo e riceve comunque ok
    await asyncio.wait_for(sim.done.wait(), 2)
    assert sim.fetched[0][0] == 200
    assert sim.ack_replies == [(200, {"ok": True})]
    assert len(remote.show) == 0


async def test_no_ack_content_still_downloadable_until_expiry(phone_client, fake_fcm, remote,
                                                              aiohttp_client):
    clock = FakeClock()
    hub = ShowHub(remote.phone, ack_timeout=0.3, clock=clock)
    remote.phone.shows = hub
    svc = await aiohttp_client(build_svc_app(hub, SHOW_TOKEN))
    await register_phone(phone_client)
    sim = ShowPhone(phone_client, fake_fcm, ack=False, fetch=False)
    r = await post_show(svc, card())
    assert await r.json() == {"delivered": False, "reason": "phone_timeout"}
    sid = sim.received[0]["data"]["id"]
    auth = {"Authorization": f"Bearer {TOKEN}"}
    clock.advance(59)
    r = await phone_client.get(f"/phone/show/{sid}", headers=auth)
    assert r.status == 200
    clock.advance(2)
    r = await phone_client.get(f"/phone/show/{sid}", headers=auth)
    assert r.status == 404 and await r.json() == {"err": "gone"}
    assert len(hub) == 0


async def test_push_failed(svc, phone_client, fake_fcm, remote):
    await register_phone(phone_client)
    fake_fcm.replies = [fcm_error(403, "PERMISSION_DENIED", "SENDER_ID_MISMATCH")]
    r = await post_show(svc, card())
    assert await r.json() == {"delivered": False, "reason": "push_failed"}
    assert len(remote.show) == 0


async def test_unregistered_becomes_no_phone(svc, phone_client, fake_fcm, remote):
    await register_phone(phone_client)
    fake_fcm.replies = [fcm_error(404, "NOT_FOUND", "UNREGISTERED")]
    r = await post_show(svc, card())
    assert await r.json() == {"delivered": False, "reason": "no_phone"}
    assert not remote.phone.registered


async def test_rate_limit(svc, phone_client, fake_fcm):
    await register_phone(phone_client)
    ShowPhone(phone_client, fake_fcm)
    for _ in range(show.SHOW_RATE_PER_MIN):
        r = await post_show(svc, card())
        assert (await r.json())["delivered"] is True
    r = await post_show(svc, card())
    assert r.status == 429 and await r.json() == {"err": "rate"}
    # il contenuto non valido non consuma il limite e non arriva a Google
    n = len(fake_fcm.messages)
    r = await post_show(svc, card(kind="video"))
    assert r.status == 400 and len(fake_fcm.messages) == n


# ---- canale del telefono ---------------------------------------------------------------
async def test_phone_show_routes_need_token(phone_client, remote):
    r = await phone_client.get("/phone/show/AAAAAAAAAAAAAAAAAAAAAA")
    assert r.status == 401
    r = await phone_client.post("/phone/show/ack", json={"id": "x", "ok": True})
    assert r.status == 401


async def test_phone_ack_unknown_or_malformed(phone_client):
    for body in ({"id": "AAAAAAAAAAAAAAAAAAAAAA", "ok": True},
                 {"id": "../x", "ok": True}, {"ok": False}, {"id": 3}):
        r = await phone_post(phone_client, "/phone/show/ack", body)
        assert r.status == 200 and await r.json() == {"ok": True}
    r = await phone_client.post("/phone/show/ack", data=b"[]",
                                headers={"Authorization": f"Bearer {TOKEN}"})
    assert r.status == 400


async def test_phone_get_unknown(phone_client):
    auth = {"Authorization": f"Bearer {TOKEN}"}
    for sid in ("AAAAAAAAAAAAAAAAAAAAAA", "ack", "x" * 65):
        r = await phone_client.get(f"/phone/show/{sid}", headers=auth)
        assert r.status == 404 and await r.json() == {"err": "gone"}


def test_clean_show_ack():
    assert show.clean_show_ack({"ok": True, "lat_ms": 12}) == (True, "shown", None, 12, None)
    assert show.clean_show_ack({"ok": True, "lat_ms": True}) == (True, "shown", None, None, None)
    assert show.clean_show_ack({"ok": True, "lat_ms": -1}) == (True, "shown", None, None, None)
    assert show.clean_show_ack({"ok": "true"}) == (False, None, "phone_error", None, None)
    assert show.clean_show_ack({"ok": False, "reason": "folded"}) == (False, None, "folded", None, None)
    # navigazione: result deferred e done, motivo nav_failed
    assert show.clean_show_ack({"ok": True, "result": "deferred"})[1] == "deferred"
    assert show.clean_show_ack({"ok": True, "result": "done"})[1] == "done"
    assert show.clean_show_ack({"ok": True, "result": "boh"})[1] == "shown"
    assert show.clean_show_ack({"ok": False, "reason": "nav_failed"})[2] == "nav_failed"


def test_image_size_reads_png_and_jpeg():
    from glasses_remote.show import image_size
    assert image_size(_png(320, 200), "image/png") == (320, 200)
    assert image_size(_jpeg(640, 480), "image/jpeg") == (640, 480)
    assert image_size(_jpeg(4096, 4096), "image/jpeg") == (4096, 4096)
    assert image_size(b"\xff\xd8\xff\xd9", "image/jpeg") is None


# ---- navigazione (ai-glasses/DESIGN-nav-voce.md 3.1 e 3.3) -----------------------------
# Esempi copiati identici da DESIGN-nav-voce.md (3.1.2, 3.3.1, 3.3.2): stessi casi
# dell'orchestrator (jarvis-orchestrator/tests/test_glasses_show.py) e dell'app.
NAV_RESULTS = [
    {"n": 1, "name": "Farmacia Centrale", "address": "Via Roma 3, Milano", "distance_m": 350,
     "mode": "walking", "eta_min": 6, "place_id": "ChIJx..."},
    {"n": 2, "name": "Farmacia Garibaldi", "address": "Corso Garibaldi 50, Milano", "distance_m": 820,
     "mode": "driving", "eta_min": 4, "place_id": "ChIJy..."},
]
NAV_CONTENT = {"v": 1, "kind": "nav", "nav": {"op": "search", "query": "farmacia", "nearby": True, "open_now": True}, "ttl_s": 45}
ACK_SHOWN = {"id": "<sid>", "ok": True, "result": "shown", "lat_ms": 2310, "prio": "high", "fcm_lat_ms": 180,
             "nav": {"op": "search", "status": "ok", "stage": "list", "lens": "shown", "worn": True, "pick": "k3f9a2", "mode_why": "near", "results": NAV_RESULTS}}
ACK_NOT_WORN = {"id": "<sid>", "ok": False, "reason": "not_worn", "nav": {"op": "search", "status": "ok", "stage": "none", "lens": "none", "worn": False, "pick": "k3f9a2", "results": NAV_RESULTS}}
ACK_NAV_FAILED = {"id": "<sid>", "ok": False, "reason": "nav_failed", "nav": {"op": "search", "status": "no_location", "stage": "none", "lens": "none"}}
STATE = {"state": "guiding", "destination": "Duomo di Milano", "mode": "walking",
         "remaining_m": 1120, "remaining_s": 840, "eta": "18:42"}
ACK_DONE = {"id": "<sid>", "ok": True, "result": "done", "nav": {"op": "status", "status": "ok", "stage": "none", "lens": "none", "state": STATE}}


def nav_content(**nav):
    return {"v": 1, "kind": "nav", "nav": nav}


# place_id degli esempi ("ChIJx...") non passa la regex: nel giro completo si usano id veri
PID1, PID2 = "ChIJx1Ab-_9", "ChIJy2Cd-_8"


def results_with_ids():
    return [dict(NAV_RESULTS[0], place_id=PID1), dict(NAV_RESULTS[1], place_id=PID2)]


@pytest.mark.parametrize("content,expected_nav", [
    (NAV_CONTENT, {"op": "search", "query": "farmacia", "nearby": True, "open_now": True}),
    (nav_content(op="search", query="Duomo", mode="cycling"), {"op": "search", "query": "Duomo", "mode": "cycling"}),
    (nav_content(op="search", query="x" * 120, nearby=False), {"op": "search", "query": "x" * 120, "nearby": False}),
    (nav_content(op="choose", n=2, mode="cycling", pick="k3f9a2"), {"op": "choose", "n": 2, "mode": "cycling", "pick": "k3f9a2"}),
    (nav_content(op="choose", mode="walking"), {"op": "choose", "mode": "walking"}),
    (nav_content(op="choose", n=4), {"op": "choose", "n": 4}),
    (nav_content(op="start", n=2, mode="walking", pick="k3f9a2"), {"op": "start", "n": 2, "mode": "walking", "pick": "k3f9a2"}),
    (nav_content(op="start"), {"op": "start"}),
    (nav_content(op="stop"), {"op": "stop"}),
    (nav_content(op="status"), {"op": "status"}),
])
def test_validate_nav_ok(content, expected_nav):
    out = validate_content(content)
    assert out["kind"] == "nav" and out["nav"] == expected_nav
    # ttl_s solo se dato (il default di 45 s lo applica l'app); niente icona né titolo
    assert out.get("ttl_s") == content.get("ttl_s")
    assert set(out) <= {"v", "kind", "nav", "ttl_s"}


@pytest.mark.parametrize("content", [
    {"v": 1, "kind": "nav"},                                          # nav obbligatorio
    {**NAV_CONTENT, "title": "Farmacia"}, {**NAV_CONTENT, "body": "x"},  # chiavi vietate
    {**NAV_CONTENT, "items": ["a"]}, {**NAV_CONTENT, "icon": "posto"},
    {**NAV_CONTENT, "image": {"mime": "image/png", "b64": b64(PNG)}},
    {**NAV_CONTENT, "ttl_s": 4}, {**NAV_CONTENT, "ttl_s": 121},
    card(nav={"op": "stop"}),                                         # nav solo con kind nav
    {"v": 1, "kind": "nav", "nav": "search"}, {"v": 1, "kind": "nav", "nav": None},
    nav_content(op="naviga", query="x"), nav_content(query="x"),
    nav_content(op="search"), nav_content(op="search", query=""),     # query vuota
    nav_content(op="search", query="   "), nav_content(op="search", query="x" * 121),
    nav_content(op="search", query="a\nb"), nav_content(op="search", query="a\x85b"),
    nav_content(op="search", query=5),
    nav_content(op="search", query="x", nearby="si"), nav_content(op="search", query="x", open_now=1),
    nav_content(op="search", query="x", mode="bike"), nav_content(op="search", query="x", mode="DRIVING"),
    nav_content(op="search", query="x", n=1), nav_content(op="search", query="x", pick="k3f9a2"),
    nav_content(op="search", query="x", lat=45.46),                   # chiave sconosciuta
    nav_content(op="choose", n=0), nav_content(op="choose", n=5),     # n fuori lista
    nav_content(op="choose", n="2"), nav_content(op="choose", n=True), nav_content(op="choose", n=2.0),
    nav_content(op="choose"), nav_content(op="choose", pick="k3f9a2"),  # choose senza n né mode
    nav_content(op="choose", n=1, pick="K3F9A2"), nav_content(op="choose", n=1, pick="k3f9a"),
    nav_content(op="start", query="x"), nav_content(op="start", nearby=True),
    nav_content(op="stop", n=1), nav_content(op="stop", query="x"),   # stop con altri campi
    nav_content(op="stop", mode="walking"), nav_content(op="status", pick="k3f9a2"),
])
def test_validate_nav_rejects(content):
    with pytest.raises(ContentError):
        validate_content(content)


def test_describe_nav_never_has_query():
    d = show.describe(validate_content(nav_content(op="search", query="via Segreta 12")))
    assert d == "nav op=search query=14"
    assert show.describe(validate_content(nav_content(op="stop"))) == "nav op=stop"


def test_clean_nav_examples_pass_unchanged():
    for ack in (ACK_NAV_FAILED, ACK_DONE):
        assert show.clean_nav(ack["nav"]) == ack["nav"]
    for ack in (ACK_SHOWN, ACK_NOT_WORN):
        nav = dict(ack["nav"], results=results_with_ids())
        assert show.clean_nav(nav) == nav
        # gli id d'esempio del documento ("ChIJx...") non passano la regex: tolti, voce tenuta
        doc = show.clean_nav(ack["nav"])
        assert [r.get("place_id") for r in doc["results"]] == [None, None]
        assert [r["name"] for r in doc["results"]] == ["Farmacia Centrale", "Farmacia Garibaldi"]
    full = {"op": "start", "status": "ok", "stage": "replace", "lens": "shown", "worn": None,
            "pick": "k3f9a2", "mode_why": "changed", "chosen": 2, "mode": "cycling",
            "results": [dict(NAV_RESULTS[1], place_id=PID2)],
            "current": {"destination": "Duomo di Milano", "mode": "walking"}}
    assert show.clean_nav(full) == full
    msg = {"op": "start", "status": "start_failed", "stage": "none", "lens": "none",
           "message": "Navigatore non pronto"}
    assert show.clean_nav(msg) == msg


def test_clean_nav_trims_and_drops():
    nav = {"op": "search", "status": "ok", "stage": "list", "lens": "shown", "worn": "yes",
           "pick": "XYZ", "mode_why": "boh", "extra": {"lat": 45.4}, "lat": 45.4, "lng": 9.1,
           "chosen": 9, "mode": "flying", "current": {"destination": ""}, "state": {"state": "boh"},
           "message": 7,
           "results": [
               {"n": 1, "name": "N" * 200, "address": "A" * 300, "distance_m": 350, "mode": "walking",
                "eta_min": 6, "place_id": "ChIJ x", "lat": 45.4, "lng": 9.1},
               {"n": 2, "name": "Riga\ncon\x00controllo", "address": None, "distance_m": -1,
                "eta_min": 99_999, "place_id": "a" * 257},
               {"n": 3, "name": "", "address": "x"},                      # nome vuoto: scartata
               {"n": 0, "name": "zero"}, {"n": "3", "name": "stringa"}, "voce", None,
               {"n": 3, "name": "Terza", "distance_m": 20_000_001, "eta_min": True},
               {"n": 4, "name": "Quarta"}, {"n": 4, "name": "Quinta valida, oltre il limite"},
           ]}
    out = show.clean_nav(nav)
    assert out["op"] == "search" and out["stage"] == "list" and out["lens"] == "shown"
    for key in ("worn", "pick", "mode_why", "extra", "lat", "lng", "chosen", "mode", "current",
                "state", "message"):
        assert key not in out, key
    res = out["results"]
    assert len(res) == 4 and [r["n"] for r in res] == [1, 2, 3, 4]
    assert res[0]["name"] == "N" * 80 and res[0]["address"] == "A" * 120
    assert "place_id" not in res[0] and "lat" not in res[0] and "lng" not in res[0]
    assert res[1]["name"] == "Riga con controllo" and res[1]["address"] == ""
    assert res[1]["distance_m"] is None and res[1]["eta_min"] is None and "place_id" not in res[1]
    assert "mode" not in res[1]
    assert res[2]["distance_m"] is None and res[2]["eta_min"] is None
    assert res[3] == {"n": 4, "name": "Quarta", "address": "", "distance_m": None, "eta_min": None}


@pytest.mark.parametrize("nav", [
    None, "ok", [], 5, {}, {"op": "search"}, {"status": "ok"}, {"op": "naviga", "status": "ok"},
    {"op": "search", "status": "boh"}, {"op": "search", "status": None},
])
def test_clean_nav_unreadable_block_is_none(nav):
    assert show.clean_nav(nav) is None


def test_clean_nav_state():
    st = show.clean_nav({"op": "status", "status": "ok", "state": {
        **STATE, "eta": "25:99", "remaining_s": 360_001, "next_street": "via Torino", "lat": 45.4}})
    assert st["state"] == {"state": "guiding", "destination": "Duomo di Milano", "mode": "walking",
                           "remaining_m": 1120}
    err = show.clean_nav({"op": "status", "status": "ok", "state": {"state": "error", "message": "m" * 200}})
    assert err["state"] == {"state": "error", "message": "m" * 120}


def nav_ack(ack, results=None):
    """Ack del telefono finto: gli esempi del documento senza id né prio (li mette ShowPhone)."""
    body = {k: v for k, v in ack.items() if k not in ("id", "prio")}
    if results is not None:
        body["nav"] = dict(body["nav"], results=results)
    return body


async def test_nav_roundtrip_shown_with_results(svc, phone_client, fake_fcm):
    await register_phone(phone_client)
    sim = ShowPhone(phone_client, fake_fcm, ack=nav_ack(ACK_SHOWN, results_with_ids()))
    r = await post_show(svc, NAV_CONTENT, source="hermes-marco:glasses-display")
    assert r.status == 200
    assert await r.json() == {"delivered": True, "result": "shown", "lat_ms": 2310,
                              "nav": dict(ACK_SHOWN["nav"], results=results_with_ids())}
    # il telefono ha scaricato il blocco nav normalizzato
    assert sim.fetched[0][1]["content"] == validate_content(NAV_CONTENT)


@pytest.mark.parametrize("ack,expected", [
    (dict(ACK_NOT_WORN, nav=dict(ACK_NOT_WORN["nav"], results=results_with_ids())),
     {"delivered": False, "reason": "not_worn", "nav": dict(ACK_NOT_WORN["nav"], results=results_with_ids())}),
    (ACK_NAV_FAILED, {"delivered": False, "reason": "nav_failed", "nav": ACK_NAV_FAILED["nav"]}),
    (ACK_DONE, {"delivered": True, "result": "done", "lat_ms": None, "nav": ACK_DONE["nav"]}),
    ({"ok": True, "result": "deferred", "lat_ms": 900, "nav": dict(ACK_SHOWN["nav"], lens="pending", results=[])},
     {"delivered": True, "result": "deferred", "lat_ms": 900, "nav": dict(ACK_SHOWN["nav"], lens="pending", results=[])}),
    # blocco illeggibile: tolto, l'ack vale lo stesso
    ({"ok": True, "result": "shown", "lat_ms": 5, "nav": {"op": "search", "status": "boh", "query": "segreta"}},
     {"delivered": True, "result": "shown", "lat_ms": 5}),
    ({"ok": False, "reason": "not_worn", "nav": "rotto"}, {"delivered": False, "reason": "not_worn"}),
])
async def test_nav_ack_outcomes(svc, phone_client, fake_fcm, ack, expected):
    await register_phone(phone_client)
    ShowPhone(phone_client, fake_fcm, ack=nav_ack(ack))
    r = await post_show(svc, NAV_CONTENT)
    assert r.status == 200 and await r.json() == expected


async def test_nav_logs_never_have_query_or_names(svc, phone_client, fake_fcm, caplog):
    await register_phone(phone_client)
    ack = nav_ack(ACK_SHOWN, results_with_ids())
    ShowPhone(phone_client, fake_fcm, ack=ack)
    caplog.set_level("DEBUG")
    content = {"v": 1, "kind": "nav", "nav": {"op": "search", "query": "via Segreta 12"}}
    r = await post_show(svc, content, source="hermes-marco:glasses-display")
    assert (await r.json())["delivered"] is True
    text = caplog.text
    assert "nav op=search status=ok stage=list lens=shown results=2" in text
    for secret in ("Segreta", "Farmacia", "Via Roma", "Garibaldi", PID1, PID2):
        assert secret not in text, secret
