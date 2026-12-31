import json
import shutil
import subprocess
from pathlib import Path

import pytest

from glasses_remote import auth

HERE = Path(__file__).resolve().parent
VECTOR = json.loads((HERE / "hmac_vector.json").read_text())


def test_vector_python():
    key = auth.b64u_dec(VECTOR["key"])
    body = VECTOR["body"].encode()
    assert auth.canonical("POST", "/api/v1/cmd", VECTOR["ts"], VECTOR["nonce"], body).decode() \
        == VECTOR["canonical"]
    assert auth.sign(key, VECTOR["ts"], VECTOR["nonce"], body) == VECTOR["sig"]
    assert auth.verify_sig(key, VECTOR["ts"], VECTOR["nonce"], body, VECTOR["sig"])


@pytest.mark.skipif(shutil.which("node") is None, reason="node non installato")
def test_vector_js_matches_python():
    out = subprocess.run(
        ["node", str(HERE / "js_vector.mjs"), str(HERE.parent / "web" / "app.js"),
         str(HERE / "hmac_vector.json")],
        capture_output=True, text=True, timeout=30)
    assert out.returncode == 0, out.stderr
    assert out.stdout.strip() == "ok"


def test_signature_covers_everything():
    key = auth.b64u_dec(VECTOR["key"])
    ts, nonce, body, sig = VECTOR["ts"], VECTOR["nonce"], VECTOR["body"].encode(), VECTOR["sig"]
    assert not auth.verify_sig(key, ts, nonce, b'{"cmd":"live"}', sig)
    assert not auth.verify_sig(key, str(int(ts) + 1), nonce, body, sig)
    assert not auth.verify_sig(key, ts, "A" * 22, body, sig)
    assert not auth.verify_sig(bytes(32), ts, nonce, body, sig)


def test_headers_well_formed():
    ok = ("A" * 22, "1765540800000", "B" * 22, "C" * 43)
    assert auth.headers_well_formed(*ok)
    assert not auth.headers_well_formed(None, *ok[1:])
    assert not auth.headers_well_formed("A" * 21, *ok[1:])
    assert not auth.headers_well_formed(ok[0], "-5", ok[2], ok[3])
    assert not auth.headers_well_formed(ok[0], ok[1], "B+" * 11, ok[3])
    assert not auth.headers_well_formed(*ok[:3], "C" * 44)


def test_ts_window():
    assert auth.ts_ok("100000", 130000)
    assert auth.ts_ok("160000", 130000)
    assert not auth.ts_ok("99999", 130000)
    assert not auth.ts_ok("160001", 130000)


def test_nonce_cache(clock):
    c = auth.NonceCache(ttl_s=120, max_entries=3, clock=clock)
    assert c.check_and_add("d", "n1")
    assert not c.check_and_add("d", "n1")
    assert c.check_and_add("e", "n1")  # per dispositivo
    assert c.check_and_add("d", "n2")
    assert not c.check_and_add("d", "n3")  # pieno: si rifiuta
    clock.advance(121)
    assert c.check_and_add("d", "n1")
    assert len(c) == 1


def test_ip_key():
    assert auth.ip_key("203.0.113.7") == "203.0.113.7"
    assert auth.ip_key("2001:db8:1:2:3:4:5:6") == "2001:db8:1:2::/64"
    assert auth.ip_key("2001:db8:1:2:ffff::1") == "2001:db8:1:2::/64"
    assert auth.ip_key("::ffff:198.51.100.1") == "198.51.100.1"
    assert auth.ip_key("nonsense") == "invalid"
    assert auth.ip_key(None) == "unknown"


def test_sliding_window(clock):
    w = auth.SlidingWindow(3, 60, clock)
    assert all(w.hit("a") for _ in range(3))
    assert not w.hit("a")
    assert w.hit("b")
    clock.advance(60.1)
    assert w.hit("a")


def test_min_interval(clock):
    m = auth.MinInterval(2.0, clock)
    assert m.hit("d")
    clock.advance(1.9)
    assert not m.hit("d")
    clock.advance(0.2)
    assert m.hit("d")


def test_ip_block_escalates(clock):
    g = auth.IpGuard(clock=clock)
    for _ in range(4):
        assert not g.record_fail("1.2.3.4")
    assert not g.is_blocked("1.2.3.4")
    assert g.record_fail("1.2.3.4")  # quinto errore in 10 minuti
    assert g.is_blocked("1.2.3.4")
    assert not g.is_blocked("1.2.3.5")
    clock.advance(3600)
    assert not g.is_blocked("1.2.3.4")
    for _ in range(5):
        g.record_fail("1.2.3.4")
    clock.advance(3601)
    assert g.is_blocked("1.2.3.4")  # seconda volta: 2 ore
    clock.advance(3600)
    assert not g.is_blocked("1.2.3.4")


def test_fails_outside_window_do_not_block(clock):
    g = auth.IpGuard(clock=clock)
    for _ in range(10):
        assert not g.record_fail("1.2.3.4")
        clock.advance(151)  # al massimo 4 errori in 10 minuti
    assert not g.is_blocked("1.2.3.4")


def test_alerts_aggregate(clock):
    a = auth.Alerts(every_s=300, clock=clock)
    a.record("bad_sig")
    a.record("bad_sig")
    assert a.due() == [("bad_sig", 2)]
    a.mark_sent("bad_sig")
    a.record("bad_sig")
    assert a.due() == []
    clock.advance(301)
    assert a.due() == [("bad_sig", 1)]
    a.record("unknown_kind")
    assert ("unknown_kind", 1) not in a.due()


@pytest.mark.skipif(shutil.which("node") is None, reason="node non installato")
def test_web_app_401_flow():
    out = subprocess.run(
        ["node", str(HERE / "js_flow.mjs"), str(HERE.parent / "web" / "app.js")],
        capture_output=True, text=True, timeout=30)
    assert out.returncode == 0, out.stderr
    assert out.stdout.strip() == "ok"


@pytest.mark.skipif(shutil.which("node") is None, reason="node non installato")
def test_web_app_action_flow():
    """Web App a un'icona: un comando all'apertura, marcatore, once, Riprova."""
    out = subprocess.run(
        ["node", str(HERE / "js_auto.mjs"), str(HERE.parent / "web" / "app.js")],
        capture_output=True, text=True, timeout=30)
    assert out.returncode == 0, out.stderr
    assert out.stdout.strip() == "ok"
