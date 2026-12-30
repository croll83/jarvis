"""Fase 3 (design 19, 19.12): pre-roll, archivio clip, cancello a voce e live dalla wake word o
dal tap. Finto Atom/NabuVoice, finto orchestrator (relay), finto hub ipc."""
import asyncio
import base64
import json
import os

import numpy as np
import opuslib
import pytest

import preroll
import server
from conftest import FakeDeviceWS, FakeHub, FakeOrchRelay, wait_for

REQ = "r-device-1"


def tone(freq, seconds, amp=8000, rate=16000):
    t = np.arange(int(seconds * rate)) / rate
    return (amp * np.sin(2 * np.pi * freq * t)).astype(np.int16)


def opus_frames(pcm16k):
    enc = opuslib.Encoder(16000, 1, opuslib.APPLICATION_VOIP)
    return [enc.encode(pcm16k[i:i + 320].tobytes(), 320) for i in range(0, len(pcm16k) - 319, 320)]


def decoded(frames):
    dec = opuslib.Decoder(16000, 1)
    return b"".join(dec.decode(f, 320) for f in frames)


def hub_live_start(req_id, call_id="c0ffee02", **over):
    msg = {"type": "live_session_start", "backend": "hub", "call_id": call_id, "req_id": req_id,
           "origin": "wake", "identified": True, "profile": "hermes-marco", "name": "Marco",
           "voice": "Charon", "location_id": "napoli", "room": "studio",
           "offer_extra": {"identified": True, "origin": "wake"}}
    msg.update(over)
    return msg


def types(msgs):
    return [m.get("type") for m in msgs]


@pytest.fixture
def flags(monkeypatch):
    monkeypatch.setattr(server, "LIVE_ON_WAKE", True)
    monkeypatch.setattr(server, "WAKE_VOICE_GATE", "auto")
    monkeypatch.setattr(server, "WAKE_PREROLL_SHADOW", True)
    server._multiroom._last_wake_time = 0.0
    server._multiroom._last_wake_device = ""


@pytest.fixture
async def atom(fake_relay, flags):
    """Atom 5.3 con cap live_wake, abilitato dal welcome; IDLE, relay chiuso."""
    c = server.DeviceConnection("AA:BB:CC", FakeDeviceWS())
    c.firmware_version = "5.3.0-ws"
    c.device_type = "AtomS3R"
    c.caps = {"aec_ref", "live_wake"}
    c.live_on_wake = True
    c._fire = False

    def process_audio(pcm):
        c.wakeword.processed += 1
        fire, c._fire = c._fire, False
        return fire
    c.wakeword.process_audio = process_audio
    c.wakeword.last_score = 0.912
    yield c
    await server._teardown_hub(c)
    await server._end_hub_session(c, send_ended=True, reopen_relay=False)
    c.close()  # ferma il watchdog di WAKING


@pytest.fixture
async def live_hub(monkeypatch):
    hub = await FakeHub().start()
    monkeypatch.setattr(server, "HUB_HOST", "127.0.0.1")
    monkeypatch.setattr(server, "HUB_PORT", hub.port)
    monkeypatch.setattr(server, "AEC_BACKEND", "off")
    yield hub
    await hub.stop()


async def feed(conn, frames):
    for f in frames:
        await server._handle_binary(conn, f)


async def detect(conn, pre_frames=None):
    """Audio in IDLE e poi il frame che fa scattare la wake word."""
    if pre_frames is None:
        # stanza quieta e poi la "wake word"
        room = (np.random.default_rng(3).standard_normal(16000) * 30).astype(np.int16)
        pre_frames = opus_frames(np.concatenate((room, tone(300, 0.5))))
    pre = pre_frames
    await feed(conn, pre[:-1])
    conn._fire = True
    await server._handle_binary(conn, pre[-1])
    return pre


def relay(conn):
    return FakeOrchRelay.instances[-1]


def sent(conn, mtype):
    return [m for m in relay(conn).sent if m.get("type") == mtype]


async def to_orch_wait(conn, live_hub=None, ack="ok"):
    """Wake -> wake_detected{live} -> ack -> live_start all'orchestrator. Ritorna il req_id."""
    await detect(conn)
    wd = conn.ws.json[-1]
    assert wd["type"] == "wake_detected" and wd["live"] is True and wd["req_id"]
    assert conn.state == server.DeviceState.LIVE_PENDING
    await server._handle_text(conn, json.dumps({"type": "live_wake_ack", "req_id": wd["req_id"],
                                                "status": ack}))
    return wd["req_id"]


# --- pre-roll, ring, archivio ------------------------------------------------

def test_ring_keeps_the_last_seconds_in_order():
    ring = preroll.PcmRing(0.1)  # 1600 campioni
    for k in range(10):
        ring.append(np.full(320, k, np.int16), now=1.0 + k * 0.02)
    snap = np.frombuffer(ring.snapshot(), np.int16)
    assert len(snap) == 1600
    assert list(snap[::320]) == [5, 6, 7, 8, 9]
    # buco di oltre 0,5 s (il device e' stato fuori da IDLE): il vecchio si butta
    ring.append(np.full(320, 42, np.int16), now=5.0)
    assert list(np.frombuffer(ring.snapshot(), np.int16)) == [42] * 320


async def test_ring_fed_during_multiroom_cooldown(atom):
    server._multiroom.on_wake("OTHER")
    frames = opus_frames(tone(300, 0.2))
    await feed(atom, frames)
    assert atom.wakeword.processed == 0  # wake word ferma per il cooldown
    assert len(atom.preroll_ring) == len(frames) * 320


def test_clip_archive_names_and_bounds(tmp_path):
    arch = preroll.ClipArchive(str(tmp_path), max_files=3, max_bytes=0)
    pcm = tone(300, 0.1).tobytes()
    paths = [arch.save("AA:BB:CC", 0.8 + k / 100, pcm, when=1_700_000_000 + k) for k in range(5)]
    left = sorted(os.listdir(tmp_path))
    assert left == sorted(os.path.basename(p) for p in paths[-3:])
    assert left[0] == "20231114T221322000Z_AA-BB-CC_s0.820.wav"
    arch2 = preroll.ClipArchive(str(tmp_path), max_files=0, max_bytes=2 * os.path.getsize(paths[-1]))
    arch2.prune()
    assert len(os.listdir(tmp_path)) == 2


async def test_every_detection_is_archived(atom, monkeypatch, tmp_path):
    monkeypatch.setattr(server, "WAKE_CLIP_ARCHIVE", True)
    monkeypatch.setattr(server, "WAKE_CLIP_DIR", str(tmp_path))
    atom.caps = {"aec_ref"}  # classico
    await detect(atom)
    assert await wait_for(lambda: os.listdir(tmp_path))
    name = os.listdir(tmp_path)[0]
    assert "_AA-BB-CC_s0.912.wav" in name


# --- classico invariato e shadow --------------------------------------------

async def test_classic_wake_with_shadow_preroll(atom):
    atom.caps = {"aec_ref"}  # firmware senza live_wake
    pre = await detect(atom)
    assert atom.ws.json == [{"type": "wake_detected"}]
    assert atom.state == server.DeviceState.WAKING
    assert atom.wakeword.muted_for == 60.0
    [msg] = relay(atom).sent
    assert msg["type"] == "wake_preroll" and msg["gate"] is False and msg["score"] == 0.912
    assert msg["codec"] == "pcm_s16le" and msg["rate"] == 16000
    # il pre-roll finisce sul frame del rilevamento
    assert base64.b64decode(msg["b64"]) == decoded(pre)
    # poi l'audio_start del device va dopo il pre-roll, come oggi
    await server._handle_text(atom, json.dumps({"type": "audio_start"}))
    assert types(relay(atom).sent) == ["wake_preroll", "audio_start"]


async def test_classic_wake_without_shadow_is_todays(atom, monkeypatch):
    monkeypatch.setattr(server, "WAKE_PREROLL_SHADOW", False)
    atom.live_on_wake = False
    await detect(atom)
    assert atom.ws.json == [{"type": "wake_detected"}]
    assert relay(atom).sent == []


@pytest.mark.parametrize("why", ["switch", "device", "cap", "hub"])
async def test_live_needs_switch_flag_cap_and_hub(atom, live_hub, monkeypatch, why):
    if why == "switch":
        monkeypatch.setattr(server, "LIVE_ON_WAKE", False)
    elif why == "device":
        atom.live_on_wake = False
    elif why == "cap":
        atom.caps = {"aec_ref"}  # 5.2.1: scambierebbe wake_detected{live} per una wake normale
    else:
        monkeypatch.setattr(server, "HUB_PORT", 0)
    await detect(atom)
    assert atom.ws.json == [{"type": "wake_detected"}]
    assert atom.state == server.DeviceState.WAKING


async def test_welcome_flags_cached_and_forwarded(atom):
    await server._open_relay(atom)
    atom.live_on_wake = False
    await relay(atom).orch({"type": "welcome", "server_time": 1, "live_on_wake": True,
                            "wake_voice_gate": True})
    assert atom.live_on_wake is True and atom.wake_voice_gate is True
    assert atom.ws.json[-1]["type"] == "welcome"


# --- cancello a voce ---------------------------------------------------------

@pytest.fixture
def gate_only(atom, monkeypatch):
    monkeypatch.setattr(server, "WAKE_VOICE_GATE", "1")
    atom.live_on_wake = False
    return atom


async def test_gate_drop_is_silent(gate_only):
    atom = gate_only
    await detect(atom)
    assert atom.ws.json == []
    assert await wait_for(lambda: FakeOrchRelay.instances and sent(atom, "wake_preroll"))
    [pre] = sent(atom, "wake_preroll")
    assert pre["gate"] is True
    await relay(atom).orch({"type": "wake_gate", "req_id": pre["req_id"], "action": "drop",
                            "reason": "no_match", "best": 0.41})
    assert await wait_for(lambda: atom.wake_pending is None)
    assert atom.ws.json == []  # niente wake_detected: il device non se ne accorge
    assert atom.state == server.DeviceState.IDLE
    assert not server._multiroom.is_cooled_down("OTHER")


async def test_gate_pass_goes_classic(gate_only):
    atom = gate_only
    await detect(atom)
    assert await wait_for(lambda: FakeOrchRelay.instances and sent(atom, "wake_preroll"))
    req = sent(atom, "wake_preroll")[0]["req_id"]
    await relay(atom).orch({"type": "wake_gate", "req_id": req, "action": "keep"})
    assert await wait_for(lambda: atom.ws.json == [{"type": "wake_detected"}])
    assert atom.state == server.DeviceState.WAKING
    # un verdetto tardivo non arriva al device
    await relay(atom).orch({"type": "wake_gate", "req_id": req, "action": "drop"})
    assert atom.ws.json == [{"type": "wake_detected"}]


async def test_gate_without_verdict_fails_open(gate_only, monkeypatch):
    monkeypatch.setattr(server, "WAKE_VOICE_GATE_TIMEOUT_S", 0.05)
    await detect(gate_only)
    assert await wait_for(lambda: gate_only.ws.json == [{"type": "wake_detected"}])


async def test_gate_auto_follows_the_welcome(atom, monkeypatch):
    atom.live_on_wake = False
    atom.wake_voice_gate = True  # dal welcome
    monkeypatch.setattr(server, "WAKE_VOICE_GATE_TIMEOUT_S", 5)
    await detect(atom)
    assert atom.ws.json == [] and atom.state == server.DeviceState.LIVE_PENDING
    monkeypatch.setattr(server, "WAKE_VOICE_GATE", "0")
    assert server._voice_gate_on(atom) is False


async def test_tap_during_gate_wait_is_todays_tap(gate_only, monkeypatch):
    monkeypatch.setattr(server, "WAKE_VOICE_GATE_TIMEOUT_S", 5)
    atom = gate_only
    await detect(atom)
    assert await wait_for(lambda: FakeOrchRelay.instances and sent(atom, "wake_preroll"))
    await server._handle_text(atom, json.dumps({"type": "audio_start"}))
    assert atom.state == server.DeviceState.STREAMING and atom.wake_pending is None
    assert types(relay(atom).sent) == ["wake_preroll", "audio_start"]
    await asyncio.sleep(0.05)
    assert atom.ws.json == []


# --- Atom: wake -> live ------------------------------------------------------

async def test_wake_ack_ok_accept_and_command_buffer(atom, live_hub):
    req = await to_orch_wait(atom)
    [ls] = sent(atom, "live_start")
    assert ls["req_id"] == req and ls["trigger"] == "wake" and ls["score"] == 0.912
    assert ls["preroll"]["codec"] == "pcm_s16le" and ls["preroll"]["rate"] == 16000
    assert len(base64.b64decode(ls["preroll"]["b64"])) > 0
    # il comando detto subito dopo la wake word: decodificato e messo da parte
    n = atom.wakeword.processed
    cmd = opus_frames(tone(500, 0.8, amp=6000))
    await feed(atom, cmd)
    assert atom.wakeword.processed == n  # in LIVE_PENDING niente wake word
    buf = bytes(atom.wake_pending.buffer)
    assert len(buf) == len(cmd) * 640
    await relay(atom).orch(hub_live_start(req))
    await asyncio.wait({atom.hub_start_task})
    assert atom.hub_session is not None and atom.wake_pending is None
    offer = live_hub.offer
    assert offer["identified"] is True and offer["origin"] == "wake"
    assert offer["command"] is True
    assert offer["offer_extra"] == {"identified": True, "origin": "wake", "command": True}
    assert offer["call_id"] == "c0ffee02" and offer["profile"] == "hermes-marco"
    # live_session_active all'accept, poi il duplex di oggi (level mode)
    assert sent(atom, "live_session_active") == [
        {"type": "live_session_active", "call_id": "c0ffee02", "req_id": req}]
    assert atom.ws.json[-1] == {"type": "live_session_start", "duplex": True, "aec_ref": "level"}
    assert sent(atom, "live_session_end") == []
    # il buffer arriva al hub per primo, identico
    assert await wait_for(lambda: len(live_hub.audio) >= len(buf))
    assert bytes(live_hub.audio[:len(buf)]) == buf
    assert atom.wakeword.muted_for == 3600


async def test_preroll_excludes_what_comes_after_detection(atom, live_hub):
    await detect(atom)
    snap = bytes(atom.wake_pending.preroll)
    await feed(atom, opus_frames(tone(2000, 0.3)))  # chirp e resto: nel buffer, non nel pre-roll
    await server._handle_text(atom, json.dumps({"type": "live_wake_ack",
                                                "req_id": atom.wake_pending.req_id, "status": "ok"}))
    assert base64.b64decode(sent(atom, "live_start")[0]["preroll"]["b64"]) == snap


async def test_silent_buffer_is_no_command(atom, live_hub):
    req = await to_orch_wait(atom)
    await feed(atom, opus_frames(np.zeros(9600, np.int16)))
    await relay(atom).orch(hub_live_start(req))
    await asyncio.wait({atom.hub_start_task})
    assert live_hub.offer["command"] is False


def test_vad_skips_the_chirp():
    floor = (np.random.default_rng(1).standard_normal(16000) * 20).astype(np.int16)
    chirp = tone(2000, 0.25, amp=12000)
    silence = (np.random.default_rng(2).standard_normal(8000) * 20).astype(np.int16)
    buf = np.concatenate((chirp, silence)).tobytes()
    assert preroll.speech_ms(buf, floor.tobytes()) >= 240
    assert preroll.speech_ms(buf, floor.tobytes(), skip=(0, len(chirp) * 2)) == 0
    speech = np.concatenate((chirp, tone(300, 0.4, amp=3000))).tobytes()
    assert preroll.speech_ms(speech, floor.tobytes(), skip=(0, len(chirp) * 2)) >= 380


@pytest.mark.parametrize("status", ["dnd", "busy"])
async def test_ack_dnd_or_busy_aborts(atom, live_hub, status):
    req = await to_orch_wait(atom, ack=status)
    assert atom.ws.json[-1] == {"type": "live_abort", "req_id": req}
    assert atom.state == server.DeviceState.IDLE and atom.wake_pending is None
    assert sent(atom, "live_start") == []


async def test_no_ack_falls_back_to_classic(atom, live_hub, monkeypatch):
    monkeypatch.setattr(server, "LIVE_ACK_TIMEOUT_S", 0.05)
    await detect(atom)
    assert await wait_for(lambda: atom.ws.json[-1] == {"type": "wake_detected"})
    assert atom.state == server.DeviceState.WAKING and atom.wakeword.muted_for == 60.0
    assert sent(atom, "live_cancel") == []


async def test_declined_goes_classic_duplicate_goes_to_rest(atom, live_hub):
    req = await to_orch_wait(atom)
    await relay(atom).orch({"type": "live_declined", "req_id": req, "reason": "hub_down"})
    assert atom.ws.json[-1] == {"type": "wake_detected"}
    assert atom.state == server.DeviceState.WAKING
    # seconda wake, stavolta doppione: a riposo senza classico
    atom.state = server.DeviceState.IDLE
    req2 = await to_orch_wait(atom)
    assert req2 != req
    await relay(atom).orch({"type": "live_declined", "req_id": req2, "reason": "duplicate"})
    assert atom.ws.json[-1] == {"type": "live_abort", "req_id": req2}
    assert atom.state == server.DeviceState.IDLE
    # cancello a voce dentro live_start: anche questo a riposo, in silenzio
    req3 = await to_orch_wait(atom)
    await relay(atom).orch({"type": "live_declined", "req_id": req3, "reason": "voice_gate"})
    assert atom.ws.json[-1] == {"type": "live_abort", "req_id": req3}
    assert all(m.get("type") != "live_declined" for m in atom.ws.json)


async def test_orchestrator_timeout_cancels_then_classic(atom, live_hub, monkeypatch):
    monkeypatch.setattr(server, "LIVE_START_TIMEOUT_S", 0.05)
    req = await to_orch_wait(atom)
    assert await wait_for(lambda: atom.ws.json[-1] == {"type": "wake_detected"})
    assert sent(atom, "live_cancel") == [{"type": "live_cancel", "req_id": req}]
    # risposta tardiva con il req_id vecchio: ignorata, il hub non si apre
    await relay(atom).orch(hub_live_start(req))
    await asyncio.sleep(0.05)
    assert live_hub.connections == 0 and atom.hub_session is None


async def test_orchestrator_unreachable_is_classic_at_once(atom, live_hub, monkeypatch):
    async def broken(self):
        raise OSError("tailnet down")
    monkeypatch.setattr(FakeOrchRelay, "connect", broken)
    await detect(atom)
    assert types(atom.ws.json) == ["wake_detected", "wake_detected"]
    assert atom.ws.json[0]["live"] is True and atom.ws.json[1] == {"type": "wake_detected"}
    assert atom.wake_pending is None


async def test_start_with_another_req_id_is_ignored(atom, live_hub):
    req = await to_orch_wait(atom)
    await relay(atom).orch(hub_live_start("someone-else"))
    assert live_hub.connections == 0 and atom.wake_pending is not None
    assert atom.wake_pending.req_id == req


async def test_wake_during_live_pending_is_ignored(atom, live_hub):
    await detect(atom)
    n = atom.wakeword.processed
    atom._fire = True
    await feed(atom, opus_frames(tone(300, 0.1)))
    assert atom.wakeword.processed == n
    assert types(atom.ws.json) == ["wake_detected"]


async def test_tap_in_pending_cancels_before_audio_start(atom, live_hub):
    req = await to_orch_wait(atom)
    await server._handle_text(atom, json.dumps({"type": "audio_start"}))
    assert types(relay(atom).sent) == ["live_start", "live_cancel", "audio_start"]
    assert relay(atom).sent[1] == {"type": "live_cancel", "req_id": req}
    assert atom.state == server.DeviceState.STREAMING and atom.wake_pending is None


@pytest.mark.parametrize("msg_type", ["speaker_stop", "audio_end"])
async def test_double_tap_or_long_press_in_pending(atom, live_hub, msg_type):
    await to_orch_wait(atom)
    rel = relay(atom)
    await server._handle_text(atom, json.dumps({"type": msg_type}))
    assert types(rel.sent) == ["live_start", "live_cancel", msg_type]
    assert atom.state == server.DeviceState.IDLE and atom.relay is None


async def test_tap_during_hub_handshake_is_live_cancel(atom, monkeypatch):
    hub = await FakeHub(mode="silent").start()
    try:
        monkeypatch.setattr(server, "HUB_HOST", "127.0.0.1")
        monkeypatch.setattr(server, "HUB_PORT", hub.port)
        req = await to_orch_wait(atom)
        await relay(atom).orch(hub_live_start(req))
        assert await wait_for(lambda: hub.offer is not None)
        await server._handle_text(atom, json.dumps({"type": "audio_start"}))
        assert await wait_for(hub.eof.is_set)
        assert types(relay(atom).sent) == ["live_start", "live_cancel", "audio_start"]
        assert atom.hub_start_task is None and atom.hub_session is None
    finally:
        await hub.stop()


async def test_hub_rejected_reports_detail_then_classic(atom, monkeypatch):
    hub = await FakeHub(mode="reject").start()
    try:
        monkeypatch.setattr(server, "HUB_HOST", "127.0.0.1")
        monkeypatch.setattr(server, "HUB_PORT", hub.port)
        req = await to_orch_wait(atom)
        await relay(atom).orch(hub_live_start(req))
        await asyncio.wait({atom.hub_start_task})
        assert sent(atom, "live_session_end") == [
            {"type": "live_session_end", "call_id": "c0ffee02", "reason": "hub_rejected",
             "detail": "too many calls"}]
        assert atom.ws.json[-1] == {"type": "wake_detected"}
        assert atom.state == server.DeviceState.WAKING and atom.wakeword.muted_for == 60.0
        assert sent(atom, "live_session_active") == []
    finally:
        await hub.stop()


async def test_origin_accept_timeout_is_the_live_one(atom, monkeypatch):
    hub = await FakeHub(mode="silent").start()
    try:
        monkeypatch.setattr(server, "HUB_HOST", "127.0.0.1")
        monkeypatch.setattr(server, "HUB_PORT", hub.port)
        monkeypatch.setattr(server.HubRelay, "ACCEPT_TIMEOUT_S", 30)
        monkeypatch.setattr(server, "LIVE_ACCEPT_TIMEOUT_S", 0.2)
        req = await to_orch_wait(atom)
        await relay(atom).orch(hub_live_start(req))
        await asyncio.wait_for(asyncio.wait({atom.hub_start_task}), 3)
        assert sent(atom, "live_session_end")[0]["reason"] == "hub_unreachable"
        assert "detail" not in sent(atom, "live_session_end")[0]
        assert atom.ws.json[-1] == {"type": "wake_detected"}
    finally:
        await hub.stop()


async def test_orchestrator_end_during_pending_aborts(atom, live_hub):
    req = await to_orch_wait(atom)
    await relay(atom).orch({"type": "live_session_end"})
    assert atom.ws.json[-1] == {"type": "live_abort", "req_id": req}
    assert atom.state == server.DeviceState.IDLE


async def test_firmware_safety_timeout_in_pending(atom, live_hub):
    req = await to_orch_wait(atom)
    await server._handle_text(atom, json.dumps({"type": "live_session_end", "reason": "error"}))
    assert sent(atom, "live_cancel") == [{"type": "live_cancel", "req_id": req}]
    assert sent(atom, "live_session_end") == []
    assert atom.state == server.DeviceState.IDLE and atom.wake_pending is None


async def test_disconnect_in_pending_sends_live_cancel(atom, live_hub):
    req = await to_orch_wait(atom)
    await server._teardown_hub(atom)
    assert sent(atom, "live_cancel") == [{"type": "live_cancel", "req_id": req}]
    assert sent(atom, "live_session_end") == []


# --- richieste dal device: tap e NabuVoice ------------------------------------

async def test_atom_tap_live_request(atom, live_hub):
    await server._handle_text(atom, json.dumps({"type": "live_start", "req_id": REQ, "trigger": "tap"}))
    assert atom.state == server.DeviceState.LIVE_PENDING
    [ls] = sent(atom, "live_start")
    assert ls == {"type": "live_start", "req_id": REQ, "trigger": "tap", "caps": ["phrase", "relay"]}
    quiet = (np.random.default_rng(4).standard_normal(4800) * 30).astype(np.int16)
    cmd = opus_frames(np.concatenate((quiet, tone(500, 0.6, amp=6000))))
    await feed(atom, cmd)
    buf = bytes(atom.wake_pending.buffer)
    await relay(atom).orch(hub_live_start(REQ, origin="tap", offer_extra={"origin": "tap", "identified": True}))
    await asyncio.wait({atom.hub_start_task})
    assert live_hub.offer["origin"] == "tap" and live_hub.offer["command"] is True
    assert await wait_for(lambda: bytes(live_hub.audio[:len(buf)]) == buf)


async def test_device_tap_declined_returns_live_declined(atom, live_hub):
    await server._handle_text(atom, json.dumps({"type": "live_start", "req_id": REQ, "trigger": "tap"}))
    await relay(atom).orch({"type": "live_declined", "req_id": REQ, "reason": "busy"})
    assert atom.ws.json[-1] == {"type": "live_declined", "req_id": REQ, "reason": "busy"}
    assert atom.state == server.DeviceState.IDLE


async def test_device_live_start_disabled(atom, live_hub, monkeypatch):
    monkeypatch.setattr(server, "LIVE_ON_WAKE", False)
    await server._handle_text(atom, json.dumps({"type": "live_start", "req_id": REQ, "trigger": "tap"}))
    assert atom.ws.json == [{"type": "live_declined", "req_id": REQ, "reason": "disabled"}]
    assert atom.state == server.DeviceState.IDLE and FakeOrchRelay.instances == []


@pytest.fixture
async def nabu(atom, monkeypatch):
    atom.firmware_version = "voicepe-2.0"
    atom.device_type = "NabuVoice"
    atom.caps = {"duplex", "aec_onboard", "live_wake"}

    async def no_server_aec(*a, **k):
        raise AssertionError("aec_onboard: niente AEC lato server")
    monkeypatch.setattr(server, "_create_aec", no_server_aec)
    return atom


async def test_nabu_live_start_recomposed_and_pcm_buffer(nabu, live_hub):
    room = (np.random.default_rng(5).standard_normal(16000) * 10).astype(np.int16)
    pre = np.concatenate((room, tone(400, 0.5))).tobytes()
    await server._handle_text(nabu, json.dumps({"type": "live_start", "req_id": REQ,
                                                "preroll_b64": base64.b64encode(pre).decode()}))
    [ls] = sent(nabu, "live_start")
    assert ls["trigger"] == "wake" and ls["req_id"] == REQ
    assert base64.b64decode(ls["preroll"]["b64"]) == pre
    # dopo il JSON solo PCM, anche di lunghezza dispari: buffer del comando, bit per bit
    cmd = tone(600, 0.5, amp=5000).tobytes()
    chunks = [cmd[i:i + 641] for i in range(0, len(cmd), 641)]
    await feed(nabu, chunks)
    assert nabu.wakeword.processed == 0
    await relay(nabu).orch(hub_live_start(REQ))
    await asyncio.wait({nabu.hub_start_task})
    assert nabu.ws.json[-1] == {"type": "live_session_start", "duplex": True}
    assert await wait_for(lambda: len(live_hub.audio) >= len(cmd))
    assert bytes(live_hub.audio[:len(cmd)]) == cmd
    assert live_hub.offer["command"] is True


async def test_nabu_declined_goes_classic_and_drops_pcm_tail(nabu, live_hub):
    await server._handle_text(nabu, json.dumps({"type": "live_start", "req_id": REQ,
                                                "preroll_b64": base64.b64encode(b"\0\0" * 100).decode()}))
    await relay(nabu).orch({"type": "live_declined", "req_id": REQ, "reason": "hub_off"})
    assert nabu.ws.json[-1] == {"type": "live_declined", "req_id": REQ, "reason": "hub_off"}
    assert nabu.state == server.DeviceState.IDLE and nabu.pcm_tail_until > 0
    await server._handle_binary(nabu, b"\x01\x02" * 320)  # PCM ancora in volo
    assert nabu.wakeword.processed == 0


async def test_nabu_server_side_wake_stays_classic(nabu, live_hub):
    await detect(nabu)
    assert nabu.ws.json == [{"type": "wake_detected"}]


# --- annunci e offer_extra ----------------------------------------------------

async def test_announce_goes_to_the_hub_not_to_the_device(atom, live_hub):
    req = await to_orch_wait(atom)
    await relay(atom).orch(hub_live_start(req))
    await asyncio.wait({atom.hub_start_task})
    n = len(atom.ws.json)
    await relay(atom).orch({"type": "announce", "call_id": "c0ffee02", "text": "Il bucato e' finito",
                            "urgent": True})
    assert await wait_for(lambda: any(m.get("type") == "announce" for m in live_hub.json))
    assert [m for m in live_hub.json if m.get("type") == "announce"] == [
        {"type": "announce", "call_id": "c0ffee02", "text": "Il bucato e' finito", "urgent": True}]
    assert len(atom.ws.json) == n or all(m.get("type") == "vu" for m in atom.ws.json[n:])


async def test_announce_without_hub_session_is_dropped(atom):
    await server._open_relay(atom)
    await relay(atom).orch({"type": "announce", "call_id": "x", "text": "t", "urgent": False})
    assert atom.ws.json == []


async def test_offer_extra_copied_on_todays_path(conn, hub_on):
    # live_session_start senza req_id ("avvia una sessione live"): offer_extra copiato, niente
    # command; live_session_active senza req_id (il peer inoltra gli annunci, 19.12 D6)
    from conftest import hub_start_msg, orch_hub_start
    await orch_hub_start(conn, hub_start_msg(offer_extra={"identified": False, "type": "nope"}))
    assert hub_on.offer["identified"] is False and hub_on.offer["type"] == "offer"
    assert hub_on.offer["offer_extra"] == {"identified": False, "type": "nope"}
    assert "command" not in hub_on.offer and "origin" not in hub_on.offer
    assert [m for m in conn.relay.sent if m.get("type") == "live_session_active"] == [
        {"type": "live_session_active", "call_id": "c0ffee01"}]


# --- revisione: relay condiviso, toggle live_on_wake, rifiuti della NabuVoice, offer ------

async def test_tap_while_the_gate_is_opening_the_relay(gate_only, monkeypatch):
    """Il tap annulla il task del cancello mentre apre il relay: l'apertura condivisa deve
    continuare per l'audio_start, non tirare un CancelledError nel loop WS del device."""
    monkeypatch.setattr(server, "WAKE_VOICE_GATE_TIMEOUT_S", 5)
    atom = gate_only

    async def slow(self):
        await asyncio.sleep(0.1)
        self.connected = True
    monkeypatch.setattr(FakeOrchRelay, "connect", slow)
    await detect(atom)
    await asyncio.sleep(0.01)
    assert atom.relay_opening is not None and not atom.relay_opening.done()
    await server._handle_text(atom, json.dumps({"type": "audio_start"}))
    assert atom.state == server.DeviceState.STREAMING and atom.wake_pending is None
    assert len(FakeOrchRelay.instances) == 1  # un solo relay
    assert types(relay(atom).sent) == ["audio_start"]
    assert atom.relay_opening is None


async def test_relay_opened_after_disconnect_is_closed(atom, monkeypatch):
    async def slow(self):
        await asyncio.sleep(0.05)
        self.connected = True
    monkeypatch.setattr(FakeOrchRelay, "connect", slow)
    task = asyncio.ensure_future(server._open_relay(atom))
    await asyncio.sleep(0.01)
    task.cancel()  # chi l'ha chiesta e' sparito...
    atom.close()   # ...e anche il device
    await asyncio.sleep(0.1)
    assert FakeOrchRelay.instances[-1].connected is False and atom.relay is None


async def test_live_on_wake_toggle_updates_the_cache(atom):
    await server._open_relay(atom)
    await relay(atom).orch({"type": "live_on_wake", "live_on_wake": False})
    assert atom.live_on_wake is False
    await detect(atom)
    assert atom.ws.json[-1] == {"type": "wake_detected"}  # classico, niente round trip


async def test_nabu_disabled_decline_drops_the_pcm_that_follows(nabu, monkeypatch):
    monkeypatch.setattr(server, "LIVE_ON_WAKE", False)
    await server._handle_text(nabu, json.dumps({"type": "live_start", "req_id": REQ,
                                                "preroll_b64": base64.b64encode(b"\0\0" * 10).decode()}))
    assert nabu.ws.json == [{"type": "live_declined", "req_id": REQ, "reason": "disabled"}]
    assert nabu.pcm_tail_until > 0
    await server._handle_binary(nabu, b"\x01\x02" * 320)
    assert nabu.wakeword.processed == 0


async def test_offer_extra_does_not_override_the_offer(conn, hub_on):
    from conftest import hub_start_msg, orch_hub_start
    await orch_hub_start(conn, hub_start_msg(offer_extra={"identified": True, "profile": "hermes-ada",
                                                          "name": "Ada"}))
    assert hub_on.offer["profile"] == "hermes-marco" and hub_on.offer["name"] == "Marco"
    assert hub_on.offer["offer_extra"]["profile"] == "hermes-ada"  # copiato com'e'
    assert hub_on.offer["identified"] is True


# --- device_type esplicito nel hello ------------------------------------------

async def test_hello_with_explicit_device_type(fake_relay):
    c = server.DeviceConnection("6634EF40FAEB", FakeDeviceWS())
    await server._handle_text(c, json.dumps({"type": "hello", "device_id": "6634EF40FAEB",
                                             "fw": "0.2.0-ipadframe", "device_type": "iPad",
                                             "caps": ["aec_ref", "live_wake"]}))
    assert c.device_type == "iPad"
    assert server._duplex_capable(c)
    await c.close_relay()


async def test_hello_unknown_device_type_falls_back_to_firmware(fake_relay):
    c = server.DeviceConnection("AABBCCDDEEFF", FakeDeviceWS())
    await server._handle_text(c, json.dumps({"type": "hello", "device_id": "AABBCCDDEEFF",
                                             "fw": "1.2.0-nabuvoice", "device_type": "Toaster"}))
    assert c.device_type == "NabuVoice"
    await c.close_relay()


# --- NabuVoice con la wake word lato server (cap "pcm_wake", nabuvoice SERVER_WAKE_SPEC.md) ----

NABU_PCM_CAPS = {"duplex", "pcm_uplink", "aec_onboard", "live_wake", "pcm_wake"}


def pcm_chunks(pcm16k, size=640):
    raw = np.asarray(pcm16k, np.int16).astype("<i2").tobytes()
    return [raw[i:i + size] for i in range(0, len(raw), size)]


def wake_pcm(seed=3):
    """Stanza quieta (1 s) e poi la "wake word" (0,5 s): 1,5 s, meno del ring da 2 s."""
    room = (np.random.default_rng(seed).standard_normal(16000) * 30).astype(np.int16)
    return np.concatenate((room, tone(300, 0.5)))


def _pcm_nabu(device_id, monkeypatch):
    c = server.DeviceConnection(device_id, FakeDeviceWS())
    c.firmware_version = "1.4.0-nabuvoice"
    c.device_type = "NabuVoice"
    c.caps = set(NABU_PCM_CAPS)
    c.live_on_wake = True
    c._fire = False

    def process_audio(pcm):
        assert pcm.dtype == np.int16
        c.wakeword.processed += 1
        fire, c._fire = c._fire, False
        return fire
    c.wakeword.process_audio = process_audio
    c.wakeword.last_score = 0.912

    def no_opus(data):
        raise AssertionError("pcm_wake: niente decode Opus")
    c.decode_opus = no_opus
    return c


@pytest.fixture
async def nabu_pcm(fake_relay, flags, monkeypatch):
    """NabuVoice 1.4.0 in modalita' wake del server: IDLE, relay chiuso, live abilitato."""
    monkeypatch.setattr(server, "PCM_WAKE", True)

    async def no_server_aec(*a, **k):
        raise AssertionError("aec_onboard: niente AEC lato server")
    monkeypatch.setattr(server, "_create_aec", no_server_aec)
    c = _pcm_nabu("AA:BB:CC", monkeypatch)
    yield c
    await server._teardown_hub(c)
    await server._end_hub_session(c, send_ended=True, reopen_relay=False)
    c.close()


async def detect_pcm(conn, chunks=None):
    """Come detect, ma con lo stream PCM da 640 byte della NabuVoice."""
    if chunks is None:
        chunks = pcm_chunks(wake_pcm())
    await feed(conn, chunks[:-1])
    conn._fire = True
    await server._handle_binary(conn, chunks[-1])
    return chunks


async def pcm_to_orch_wait(conn, ack="ok"):
    chunks = await detect_pcm(conn)
    wd = conn.ws.json[-1]
    assert wd["type"] == "wake_detected" and wd["live"] is True and wd["req_id"]
    assert conn.state == server.DeviceState.LIVE_PENDING
    await server._handle_text(conn, json.dumps({"type": "live_wake_ack", "req_id": wd["req_id"],
                                                "status": ack}))
    return wd["req_id"], b"".join(chunks)


async def assert_listening(conn, seconds=0.1):
    """I frame PCM successivi arrivano al ring e alla wake word (nessuna coda scartata)."""
    n, ring = conn.wakeword.processed, len(conn.preroll_ring)
    await feed(conn, pcm_chunks(tone(440, seconds, amp=3000)))
    assert conn.wakeword.processed > n
    assert len(conn.preroll_ring) > ring or len(conn.preroll_ring) == conn.preroll_ring.capacity


async def test_pcm_wake_hello_gets_wake_server(fake_relay, monkeypatch):
    monkeypatch.setattr(server, "PCM_WAKE", True)
    monkeypatch.setattr(server, "PCM_WAKE_THRESHOLD", 0.85)

    async def hello(device_id, fw, caps):
        c = server.DeviceConnection(device_id, FakeDeviceWS())
        monkeypatch.setitem(server._connections, device_id, c)
        await server._handle_text(c, json.dumps({"type": "hello", "fw": fw, "caps": caps}))
        await c.close_relay()
        return c

    nabu = await hello("NABU:14", "1.4.0-nabuvoice", sorted(NABU_PCM_CAPS))
    [welcome] = nabu.ws.json
    assert welcome["type"] == "welcome" and welcome["wake"] == "server"
    assert nabu.wakeword.threshold == 0.85
    assert relay(nabu).sent[0]["type"] == "hello"  # hello all'orchestrator come prima
    old = await hello("NABU:13", "1.3.0-nabuvoice", ["duplex", "pcm_uplink", "aec_onboard", "live_wake"])
    atom = await hello("ATOM:01", "5.3.0-ws", ["aec_ref", "live_wake"])
    assert "wake" not in old.ws.json[0] and "wake" not in atom.ws.json[0]
    assert old.wakeword.threshold == 0.5 and atom.wakeword.threshold == 0.5
    devices = {d["device_id"]: d for d in await server.list_devices()}
    assert devices["NABU:14"]["wake"] == "server" and devices["NABU:14"]["threshold"] == 0.85
    assert devices["NABU:13"]["wake"] == "local" and devices["ATOM:01"]["wake"] == "server"
    # kill switch: wake locale, soglia non toccata, nessun live dalle wake del server
    monkeypatch.setattr(server, "PCM_WAKE", False)
    off = await hello("NABU:15", "1.4.0-nabuvoice", sorted(NABU_PCM_CAPS))
    assert off.ws.json[0]["wake"] == "local" and off.wakeword.threshold == 0.5
    assert server._wake_mode(off) == "local" and not server._pcm_wake(off)


async def test_pcm_wake_idle_frames_skip_opus(nabu_pcm):
    raw = tone(440, 1.0, amp=5000).astype("<i2").tobytes()
    nabu_pcm.pcm_tail_until = 1e12  # anche con una coda armata (non deve succedere) si ascolta
    # frame spezzati a 641 byte: la coda dispari aspetta il frame dopo
    await feed(nabu_pcm, [raw[i:i + 641] for i in range(0, len(raw), 641)])
    assert nabu_pcm.wakeword.processed == len(range(0, len(raw), 641))
    assert nabu_pcm.pcm_rx_tail == b""
    assert nabu_pcm.preroll_ring.snapshot() == raw
    # un byte da solo non arriva a nessuno, poi si ricompone
    n = nabu_pcm.wakeword.processed
    await server._handle_binary(nabu_pcm, b"\x01")
    assert nabu_pcm.wakeword.processed == n and nabu_pcm.pcm_rx_tail == b"\x01"
    await server._handle_binary(nabu_pcm, b"\x02" * 639)
    assert nabu_pcm.wakeword.processed == n + 1 and nabu_pcm.pcm_rx_tail == b""
    assert nabu_pcm.preroll_ring.snapshot()[-640:] == b"\x01" + b"\x02" * 639


async def test_pcm_wake_live_flow_bit_exact(nabu_pcm, live_hub):
    chunks = await detect_pcm(nabu_pcm)
    pend = nabu_pcm.wake_pending
    assert pend.pcm is True and pend.trigger == "wake" and not pend.device_initiated
    # pre-roll = coda del ring, finisce sul frame del rilevamento
    assert pend.preroll == b"".join(chunks)
    assert nabu_pcm.wakeword.muted_for == 60.0
    # il comando detto subito dopo: nel buffer bit per bit, niente wake word
    n = nabu_pcm.wakeword.processed
    quiet = (np.random.default_rng(6).standard_normal(1600) * 30).astype(np.int16)
    cmd = np.concatenate((quiet, tone(500, 0.8, amp=6000))).astype("<i2").tobytes()
    early, late = cmd[:6400], cmd[6400:]
    await feed(nabu_pcm, [early[i:i + 641] for i in range(0, len(early), 641)])
    await server._handle_text(nabu_pcm, json.dumps({"type": "live_wake_ack", "req_id": pend.req_id,
                                                    "status": "ok"}))
    [ls] = sent(nabu_pcm, "live_start")
    assert ls["req_id"] == pend.req_id and ls["trigger"] == "wake" and ls["score"] == 0.912
    assert ls["preroll"]["codec"] == "pcm_s16le" and ls["preroll"]["rate"] == 16000
    assert base64.b64decode(ls["preroll"]["b64"]) == b"".join(chunks)
    await feed(nabu_pcm, [late[i:i + 640] for i in range(0, len(late), 640)])
    assert nabu_pcm.wakeword.processed == n
    assert bytes(pend.buffer) == cmd
    await relay(nabu_pcm).orch(hub_live_start(pend.req_id))
    await asyncio.wait({nabu_pcm.hub_start_task})
    assert nabu_pcm.hub_session is not None and nabu_pcm.wake_pending is None
    assert live_hub.offer["origin"] == "wake" and live_hub.offer["command"] is True
    assert sent(nabu_pcm, "live_session_active") == [
        {"type": "live_session_active", "call_id": "c0ffee02", "req_id": pend.req_id}]
    # niente aec_ref per aec_onboard: il duplex riprende lo stesso stream
    assert nabu_pcm.ws.json[-1] == {"type": "live_session_start", "duplex": True}
    live = tone(700, 0.2, amp=4000).astype("<i2").tobytes()
    await feed(nabu_pcm, [live[i:i + 641] for i in range(0, len(live), 641)])
    assert await wait_for(lambda: len(live_hub.audio) >= len(cmd) + len(live))
    assert bytes(live_hub.audio) == cmd + live  # prima il comando, poi il vivo, senza buchi
    assert nabu_pcm.wakeword.muted_for == 3600 and nabu_pcm.state == server.DeviceState.BUSY


@pytest.mark.parametrize("status", ["dnd", "busy"])
async def test_pcm_wake_ack_dnd_or_busy_rests_and_keeps_listening(nabu_pcm, live_hub, status):
    req, _ = await pcm_to_orch_wait(nabu_pcm, ack=status)
    assert nabu_pcm.ws.json[-1] == {"type": "live_abort", "req_id": req}
    assert nabu_pcm.state == server.DeviceState.IDLE and nabu_pcm.wake_pending is None
    assert nabu_pcm.pcm_tail_until == 0.0 and sent(nabu_pcm, "live_start") == []
    assert nabu_pcm.wakeword.muted_for == 2.0
    await assert_listening(nabu_pcm)


async def test_pcm_wake_no_ack_goes_classic(nabu_pcm, live_hub, monkeypatch):
    monkeypatch.setattr(server, "LIVE_ACK_TIMEOUT_S", 0.05)
    await detect_pcm(nabu_pcm)
    assert await wait_for(lambda: nabu_pcm.ws.json[-1] == {"type": "wake_detected"})
    assert nabu_pcm.state == server.DeviceState.WAKING and nabu_pcm.wakeword.muted_for == 60.0
    assert nabu_pcm.waking_timer is not None
    # turno classico del device: audio_start{codec:pcm}, poi i frame PCM all'orchestrator tali e quali
    await server._handle_text(nabu_pcm, json.dumps({"type": "audio_start", "codec": "pcm"}))
    assert nabu_pcm.state == server.DeviceState.STREAMING
    turn = pcm_chunks(tone(500, 0.1))
    await feed(nabu_pcm, turn)
    assert relay(nabu_pcm).sent_bin == turn


async def test_pcm_wake_declined_classic_and_duplicate_rest(nabu_pcm, live_hub):
    req, _ = await pcm_to_orch_wait(nabu_pcm)
    await relay(nabu_pcm).orch({"type": "live_declined", "req_id": req, "reason": "hub_down"})
    assert nabu_pcm.ws.json[-1] == {"type": "wake_detected"}
    assert nabu_pcm.state == server.DeviceState.WAKING
    nabu_pcm.state = server.DeviceState.IDLE
    req2, _ = await pcm_to_orch_wait(nabu_pcm)
    await relay(nabu_pcm).orch({"type": "live_declined", "req_id": req2, "reason": "duplicate"})
    assert nabu_pcm.ws.json[-1] == {"type": "live_abort", "req_id": req2}
    assert nabu_pcm.state == server.DeviceState.IDLE and nabu_pcm.pcm_tail_until == 0.0
    await assert_listening(nabu_pcm)


@pytest.mark.parametrize("end", ["device", "hub"])
async def test_pcm_wake_hub_end_no_tail(nabu_pcm, live_hub, end):
    req, _ = await pcm_to_orch_wait(nabu_pcm)
    await relay(nabu_pcm).orch(hub_live_start(req))
    await asyncio.wait({nabu_pcm.hub_start_task})
    assert nabu_pcm.hub_session is not None
    if end == "device":
        await server._handle_text(nabu_pcm, json.dumps({"type": "live_session_end", "reason": "button"}))
    else:
        live_hub.send_json({"type": "hangup", "call_id": "c0ffee02"})
        assert await wait_for(lambda: nabu_pcm.hub_session is None)
        assert nabu_pcm.ws.json[-1] == {"type": "live_session_end"}
    assert nabu_pcm.state == server.DeviceState.IDLE and nabu_pcm.pcm_tail_until == 0.0
    assert nabu_pcm.wakeword.muted_for == 0
    # i frame dopo la fine (anche quelli ancora in volo) tornano subito alla wake word
    await assert_listening(nabu_pcm)


async def test_pcm_wake_tap_uses_pcm_and_declined_tap_has_no_tail(nabu_pcm, live_hub, monkeypatch):
    await server._handle_text(nabu_pcm, json.dumps({"type": "live_start", "req_id": REQ, "trigger": "tap"}))
    pend = nabu_pcm.wake_pending
    assert pend.pcm is True and pend.trigger == "tap"
    cmd = tone(600, 0.3, amp=5000).astype("<i2").tobytes()
    await feed(nabu_pcm, [cmd[i:i + 641] for i in range(0, len(cmd), 641)])
    assert bytes(pend.buffer) == cmd and nabu_pcm.wakeword.processed == 0
    await relay(nabu_pcm).orch({"type": "live_declined", "req_id": REQ, "reason": "hub_off"})
    assert nabu_pcm.ws.json[-1] == {"type": "live_declined", "req_id": REQ, "reason": "hub_off"}
    assert nabu_pcm.state == server.DeviceState.IDLE and nabu_pcm.pcm_tail_until == 0.0
    await assert_listening(nabu_pcm)
    # live spento: rifiuto subito, e il PCM che segue va alla wake word, non scartato
    monkeypatch.setattr(server, "LIVE_ON_WAKE", False)
    await server._handle_text(nabu_pcm, json.dumps({"type": "live_start", "req_id": "r2", "trigger": "tap"}))
    assert nabu_pcm.ws.json[-1] == {"type": "live_declined", "req_id": "r2", "reason": "disabled"}
    assert nabu_pcm.pcm_tail_until == 0.0
    await assert_listening(nabu_pcm)


async def test_multiroom_between_atom_and_pcm_nabu(atom, monkeypatch):
    monkeypatch.setattr(server, "PCM_WAKE", True)
    atom.caps = {"aec_ref"}  # classico
    nabu = _pcm_nabu("NA:BU:01", monkeypatch)
    try:
        await detect(atom)
        assert atom.state == server.DeviceState.WAKING
        chunks = pcm_chunks(wake_pcm())
        nabu._fire = True  # scatterebbe, ma il cooldown ferma la wake word
        await feed(nabu, chunks)
        assert nabu.wakeword.processed == 0 and nabu.ws.json == []
        assert nabu.preroll_ring.snapshot() == b"".join(chunks)  # il ring si riempie comunque
        # e viceversa: wake della Nabu, l'Atom non ascolta
        server._multiroom._last_wake_time = 0.0
        nabu._fire = False
        await detect_pcm(nabu)
        assert nabu.ws.json == [{"type": "wake_detected"}]  # hub spento: classico
        atom.state = server.DeviceState.IDLE
        n = atom.wakeword.processed
        await feed(atom, opus_frames(tone(300, 0.2)))
        assert atom.wakeword.processed == n
    finally:
        await nabu.close_relay()
        nabu.close()


async def test_pcm_wake_gate_drop_is_silent(nabu_pcm, live_hub, monkeypatch):
    monkeypatch.setattr(server, "WAKE_VOICE_GATE", "1")
    chunks = await detect_pcm(nabu_pcm)
    assert nabu_pcm.ws.json == []
    assert await wait_for(lambda: FakeOrchRelay.instances and sent(nabu_pcm, "wake_preroll"))
    [pre] = sent(nabu_pcm, "wake_preroll")
    assert pre["gate"] is True and base64.b64decode(pre["b64"]) == b"".join(chunks)
    await relay(nabu_pcm).orch({"type": "wake_gate", "req_id": pre["req_id"], "action": "drop"})
    assert await wait_for(lambda: nabu_pcm.wake_pending is None)
    assert nabu_pcm.ws.json == [] and nabu_pcm.state == server.DeviceState.IDLE
    assert not server._multiroom.is_cooled_down("OTHER")
    assert nabu_pcm.pcm_tail_until == 0.0
    await assert_listening(nabu_pcm)


async def test_pcm_wake_clip_archived_and_shadow_preroll(nabu_pcm, monkeypatch, tmp_path):
    import wave
    monkeypatch.setattr(server, "WAKE_CLIP_ARCHIVE", True)
    monkeypatch.setattr(server, "WAKE_CLIP_DIR", str(tmp_path))
    chunks = await detect_pcm(nabu_pcm)  # hub spento: classico con il pre-roll in shadow
    assert nabu_pcm.ws.json == [{"type": "wake_detected"}]
    [msg] = sent(nabu_pcm, "wake_preroll")
    assert msg["gate"] is False and msg["codec"] == "pcm_s16le"
    assert base64.b64decode(msg["b64"]) == b"".join(chunks)  # voice ID sul PCM esatto
    assert await wait_for(lambda: [n for n in os.listdir(tmp_path) if n.endswith(".wav")])
    [name] = [n for n in os.listdir(tmp_path) if n.endswith(".wav")]
    assert "_AA-BB-CC_s0.912.wav" in name
    with wave.open(os.path.join(tmp_path, name)) as w:
        assert w.getframerate() == 16000 and w.getnchannels() == 1 and w.getsampwidth() == 2
        assert w.readframes(w.getnframes()) == b"".join(chunks)


async def test_pcm_wake_wake_during_pending_ignored(nabu_pcm, live_hub):
    await detect_pcm(nabu_pcm)
    n = nabu_pcm.wakeword.processed
    nabu_pcm._fire = True
    await feed(nabu_pcm, pcm_chunks(tone(300, 0.1)))
    assert nabu_pcm.wakeword.processed == n
    assert types(nabu_pcm.ws.json) == ["wake_detected"]


@pytest.mark.parametrize("state", ["WAKING", "BUSY"])
async def test_pcm_wake_binary_dropped_in_waking_and_busy(nabu_pcm, state):
    await feed(nabu_pcm, pcm_chunks(tone(300, 0.1)))
    nabu_pcm.state = getattr(server.DeviceState, state)
    n, ring = nabu_pcm.wakeword.processed, nabu_pcm.preroll_ring.snapshot()
    await feed(nabu_pcm, pcm_chunks(tone(500, 0.1)))
    assert nabu_pcm.wakeword.processed == n and nabu_pcm.preroll_ring.snapshot() == ring
    assert FakeOrchRelay.instances == []


async def test_pcm_wake_disconnect_in_pending_sends_live_cancel(nabu_pcm, live_hub):
    req, _ = await pcm_to_orch_wait(nabu_pcm)
    await server._teardown_hub(nabu_pcm)
    assert sent(nabu_pcm, "live_cancel") == [{"type": "live_cancel", "req_id": req}]
    assert sent(nabu_pcm, "live_session_end") == []


# --- watchdog di WAKING (tutti i device) ----------------------------------------

async def test_waking_watchdog_returns_to_idle(atom, monkeypatch):
    monkeypatch.setattr(server, "WAKING_TIMEOUT_S", 0.05)
    atom.caps = {"aec_ref"}  # classico (es. Atom in DND: niente audio_start)
    await detect(atom)
    assert atom.state == server.DeviceState.WAKING and atom.relay is not None
    assert await wait_for(lambda: atom.state == server.DeviceState.IDLE)
    assert atom.wakeword.muted_for == 0 and atom.relay is None
    # con l'audio_start in tempo il timer non fa niente
    server._multiroom._last_wake_time = 0.0
    await detect(atom)
    await server._handle_text(atom, json.dumps({"type": "audio_start"}))
    await asyncio.sleep(0.15)
    assert atom.state == server.DeviceState.STREAMING and atom.relay is not None


async def test_waking_watchdog_after_trigger_listen(atom, monkeypatch):
    monkeypatch.setattr(server, "WAKING_TIMEOUT_S", 0.05)
    # dall'orchestrator (follow-up multi-turno)
    await server._open_relay(atom)
    await relay(atom).orch({"type": "trigger_listen"})
    assert atom.state == server.DeviceState.WAKING
    assert await wait_for(lambda: atom.state == server.DeviceState.IDLE)
    assert atom.relay is None
    # dalla REST (enrollment)
    monkeypatch.setitem(server._connections, atom.device_id, atom)
    await server.trigger_listen(atom.device_id)
    assert atom.state == server.DeviceState.WAKING and atom.wakeword.muted_for == 60.0
    assert await wait_for(lambda: atom.state == server.DeviceState.IDLE)
    assert atom.wakeword.muted_for == 0


async def test_waking_watchdog_keeps_the_relay_in_a_live_session(atom, monkeypatch):
    """Sessione live di oggi (non hub): come tts_done, relay aperto e wake muta."""
    monkeypatch.setattr(server, "WAKING_TIMEOUT_S", 0.05)
    await server._open_relay(atom)
    await relay(atom).orch({"type": "live_session_start"})
    await relay(atom).orch({"type": "trigger_listen"})
    assert await wait_for(lambda: atom.state == server.DeviceState.IDLE)
    assert atom.relay is not None and atom.relay.is_connected
    assert atom.wakeword.muted_for == 3600


async def test_waking_watchdog_rearmed_by_a_new_waking(atom, monkeypatch):
    monkeypatch.setattr(server, "WAKING_TIMEOUT_S", 0.2)
    await server._open_relay(atom)
    await relay(atom).orch({"type": "trigger_listen"})
    first = atom.waking_timer
    await asyncio.sleep(0.12)
    await relay(atom).orch({"type": "trigger_listen"})  # nuova epoca: il timer vecchio non conta
    await asyncio.sleep(0)
    assert first.cancelled() and atom.waking_timer is not first
    await asyncio.sleep(0.12)
    assert atom.state == server.DeviceState.WAKING
    assert await wait_for(lambda: atom.state == server.DeviceState.IDLE)


async def test_waking_watchdog_off(atom, monkeypatch):
    monkeypatch.setattr(server, "WAKING_TIMEOUT_S", 0)
    atom.caps = {"aec_ref"}
    await detect(atom)
    assert atom.state == server.DeviceState.WAKING and atom.waking_timer is None


async def test_pcm_wake_relay_reopens_after_it_is_closed(nabu_pcm, monkeypatch):
    # 2026-11-12: firmware 1.4.0 keeps its WS open, so no new hello reopened the relay after a
    # session and the orchestrator showed the Nabu offline (no announcements either)
    monkeypatch.setattr(server, "RELAY_REOPEN_S", 0.01)
    nabu_pcm.hello_raw = '{"type":"hello","device_id":"AA:BB:CC"}'
    await server._open_relay(nabu_pcm)
    n = len(FakeOrchRelay.instances)
    await nabu_pcm.close_relay()
    for _ in range(100):
        if nabu_pcm.relay is not None and nabu_pcm.relay.is_connected:
            break
        await asyncio.sleep(0.01)
    assert nabu_pcm.relay is not None and nabu_pcm.relay.is_connected
    assert len(FakeOrchRelay.instances) == n + 1
    assert nabu_pcm.relay.sent[-1] == json.loads(nabu_pcm.hello_raw)


async def test_relay_not_reopened_for_atoms_or_closed_connections(conn, monkeypatch):
    monkeypatch.setattr(server, "RELAY_REOPEN_S", 0.01)
    conn.hello_raw = "{}"
    await conn.close_relay()
    await asyncio.sleep(0.05)
    assert conn.relay is None


async def test_saved_sensitivity_from_config_update_sets_the_server_threshold(conn):
    # 2026-11-21: the threshold saved in admin was applied only when saved, and lost on reconnect
    server._apply_saved_threshold(conn, {"type": "config_update", "wake_word_sensitivity": 0.9})
    assert conn.wakeword.threshold == 0.9
    server._apply_saved_threshold(conn, {"type": "config_update", "wake_word_sensitivity": "bad"})
    server._apply_saved_threshold(conn, {"type": "config_update", "wake_word_sensitivity": 5})
    server._apply_saved_threshold(conn, {"type": "config_update"})
    assert conn.wakeword.threshold == 0.9
