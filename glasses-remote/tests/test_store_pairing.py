import json
import os
import stat

from glasses_remote import cli
from glasses_remote.pairing import Pairing
from glasses_remote.store import Store


def test_store_atomic_and_private(tmp_path):
    s = Store(str(tmp_path / "data"))
    s.add_device("A" * 22, "k" * 43, "Ray-Ban")
    mode = stat.S_IMODE(os.stat(s.path).st_mode)
    assert mode == 0o600
    assert stat.S_IMODE(os.stat(s.data_dir).st_mode) == 0o700
    assert not [f for f in os.listdir(s.data_dir) if ".tmp." in f]
    data = json.loads(open(s.path).read())
    assert data["devices"]["A" * 22]["key"] == "k" * 43


def test_store_sees_external_changes(tmp_path):
    d = str(tmp_path / "data")
    service = Store(d)
    service.add_device("A" * 22, "k" * 43, "Ray-Ban")
    assert service.get_device("A" * 22)
    # la CLI revoca con un'altra istanza: il servizio lo vede subito
    assert cli.main(["--data", d, "revoke", "A" * 22]) == 0
    assert service.get_device("A" * 22) is None
    assert cli.main(["--data", d, "revoke", "A" * 22]) == 1
    assert cli.main(["--data", d, "disable"]) == 0
    assert service.enabled is False
    assert cli.main(["--data", d, "enable"]) == 0
    assert service.enabled is True


def test_revoke_wipes_key_and_list_hides_keys(tmp_path, capsys):
    s = Store(str(tmp_path / "data"))
    s.add_device("A" * 22, "k" * 43, "Ray-Ban")
    s.add_device("B" * 22, "j" * 43, "Altro")
    assert all("key" not in d for d in s.list_devices())
    assert s.revoke("A" * 22)
    assert json.loads(open(s.path).read())["devices"]["A" * 22]["key"] == ""
    assert [d["device_id"] for d in s.list_devices()] == ["B" * 22]
    cli.main(["--data", s.data_dir, "list"])
    out = capsys.readouterr().out
    assert "k" * 43 not in out and "j" * 43 not in out
    assert "revocato" in out


def test_touch_rate_limited(tmp_path):
    s = Store(str(tmp_path / "data"))
    s.add_device("A" * 22, "k" * 43, "Ray-Ban")
    s.touch("A" * 22)
    first = s.get_device("A" * 22)["last_used"]
    assert first
    s.touch("A" * 22)
    assert s.get_device("A" * 22)["last_used"] == first


def _pairing(tmp_path, clock):
    return Pairing(Store(str(tmp_path / "data")), clock=clock, wall_ms=lambda: 1_000_000)


def test_pairing_closed_by_default(tmp_path, clock):
    p = _pairing(tmp_path, clock)
    assert p.start("ua", "1.2.3.4") == "closed"
    p.open_window()
    clock.advance(301)
    assert p.start("ua", "1.2.3.4") == "closed"


def test_pairing_flow_key_delivered_once(tmp_path, clock):
    p = _pairing(tmp_path, clock)
    p.open_window()
    r = p.start("ua", "1.2.3.4")
    assert len(r.code) == 6 and r.code.isdigit()
    assert len(r.poll_secret) == 22
    assert r.to_phone()["exp"] == 1_000_000 + 120_000
    assert p.start("ua", "5.6.7.8") == "busy"
    assert p.poll(r.pair_id, r.poll_secret) == {"status": "pending"}
    assert p.poll(r.pair_id, "x" * 22) is None
    assert p.poll("nope", r.poll_secret) is None
    assert p.approve(r.pair_id, "Ray-Ban\x00 Display")
    assert not p.window_open()  # chiusa dopo il primo abbinamento
    got = p.poll(r.pair_id, r.poll_secret)
    assert got["status"] == "approved"
    assert len(got["device_id"]) == 22 and len(got["key"]) == 43
    dev = p.store.get_device(got["device_id"])
    assert dev["key"] == got["key"] and dev["name"] == "Ray-Ban Display"
    assert p.poll(r.pair_id, r.poll_secret) == {"status": "expired"}
    assert not p.approve(r.pair_id, "x")


def test_pairing_deny_and_expire(tmp_path, clock):
    p = _pairing(tmp_path, clock)
    p.open_window()
    r = p.start("ua", "1.2.3.4")
    assert p.deny(r.pair_id)
    assert p.poll(r.pair_id, r.poll_secret) == {"status": "denied"}
    assert p.window_open()  # dopo un rifiuto Marco può riprovare
    r2 = p.start("ua", "1.2.3.4")
    clock.advance(121)
    assert p.poll(r2.pair_id, r2.poll_secret) == {"status": "expired"}
    assert not p.approve(r2.pair_id, "x")
    assert p.store.list_devices() == []
    clock.advance(1000)
    p.prune()
    assert p.poll(r2.pair_id, r2.poll_secret) is None


def test_phone_store(tmp_path, capsys):
    import stat as st
    from glasses_remote.store import PhoneStore
    d = str(tmp_path / "data")
    p = PhoneStore(d)
    assert p.fid is None and p.remote_on is True
    assert p.register("F" * 22, "0.6.1-glasses", None) is True
    assert p.register("F" * 22, "0.6.1-glasses", False) is False
    assert st.S_IMODE(os.stat(p.path).st_mode) == 0o600
    other = PhoneStore(d)
    assert other.fid == "F" * 22 and other.remote_on is False
    # cancellazione solo se il FID è ancora quello
    assert p.forget("G" * 22) is False and p.fid == "F" * 22
    assert cli.main(["--data", d, "list"]) == 0
    assert "telefono: registrato" in capsys.readouterr().out
    assert p.forget("F" * 22) is True and other.fid is None
    assert cli.main(["--data", d, "list"]) == 0
    assert "nessuna registrazione FCM" in capsys.readouterr().out
