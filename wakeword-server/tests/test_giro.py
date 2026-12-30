"""Comandi veloci: la frase dopo la wake passa dall'orchestrator prima del hub (live_listen,
speech_end, phrase_turn, replay). Stessi finti device, relay e hub di test_live_wake."""
import json

import server
from conftest import wait_for
from test_live_wake import (  # noqa: F401  (fixture)
    atom, feed, flags, hub_live_start, live_hub, opus_frames, relay, sent, to_orch_wait, tone, types)


def pcm_sent(conn):
    return b"".join(m for m in relay(conn).sent_bin)


async def listening(conn, **over):
    req = await to_orch_wait(conn)
    await feed(conn, opus_frames(tone(300, 0.2)))
    await relay(conn).orch({"type": "live_listen", "req_id": req, "max_ms": 8000, **over})
    return req


async def test_live_start_declares_the_phrase(atom, live_hub):
    await to_orch_wait(atom)
    assert sent(atom, "live_start")[0]["caps"] == ["phrase", "relay"]
    assert pcm_sent(atom) == b""  # niente audio finche' non lo chiede


async def test_listen_sends_the_buffer_then_live_in_order(atom, live_hub):
    await listening(atom)
    pend = atom.wake_pending
    assert pcm_sent(atom) == bytes(pend.buffer) and len(pend.buffer) >= 6000
    await feed(atom, opus_frames(tone(500, 0.2)))
    assert pcm_sent(atom) == bytes(pend.buffer)
    n = len(pcm_sent(atom))
    await relay(atom).orch({"type": "speech_end"})
    await feed(atom, opus_frames(tone(700, 0.1)))
    assert len(pcm_sent(atom)) == n and len(pend.buffer) > n  # continua solo nel buffer
    assert atom.state == server.DeviceState.LIVE_PENDING
    assert "speech_end" not in types(atom.ws.json)


async def test_phrase_turn_leaves_pending_and_lets_the_turn_play(atom, live_hub):
    req = await listening(atom)
    await relay(atom).orch({"type": "speech_end"})
    await relay(atom).orch(b"presto")  # in attesa niente suona
    await relay(atom).orch({"type": "phrase_turn", "req_id": req})
    assert atom.ws.json[-1] == {"type": "live_abort", "req_id": req}
    assert atom.wake_pending is None and atom.state == server.DeviceState.BUSY
    await relay(atom).orch({"type": "tts_start"})
    await relay(atom).orch(b"bip")
    assert atom.ws.binary[-1:] == [b"bip"] and b"presto" not in atom.ws.binary
    await relay(atom).orch({"type": "tts_done"})
    assert atom.state == server.DeviceState.IDLE
    assert sent(atom, "live_cancel") == [] and live_hub.connections == 0


async def test_phrase_turn_can_reopen_the_microphone(atom, live_hub):
    req = await listening(atom)
    await relay(atom).orch({"type": "speech_end"})
    await relay(atom).orch({"type": "phrase_turn", "req_id": req})
    await relay(atom).orch({"type": "trigger_listen", "silent": True})
    assert atom.state == server.DeviceState.WAKING
    await server._handle_text(atom, json.dumps({"type": "audio_start"}))
    assert atom.state == server.DeviceState.STREAMING


async def test_a_wrong_or_late_req_id_changes_nothing(atom, live_hub):
    req = await listening(atom)
    before = len(atom.ws.json)
    await relay(atom).orch({"type": "phrase_turn", "req_id": "altro"})
    await relay(atom).orch({"type": "live_listen", "req_id": "altro", "max_ms": 100})
    assert atom.wake_pending is not None and len(atom.ws.json) == before
    await relay(atom).orch({"type": "live_declined", "req_id": req, "reason": "voice_gate"})
    assert atom.ws.json[-1] == {"type": "live_abort", "req_id": req}
    n = len(atom.ws.json)
    await relay(atom).orch({"type": "phrase_turn", "req_id": req})
    await relay(atom).orch({"type": "live_listen", "req_id": req, "max_ms": 100})
    assert len(atom.ws.json) == n  # mai inoltrati al device


async def test_to_gemini_with_the_request_the_phrase_is_not_replayed(atom, live_hub):
    req = await listening(atom)
    await feed(atom, opus_frames(tone(440, 1.0)))
    await relay(atom).orch({"type": "speech_end"})
    heard = atom.wake_pending.heard
    await feed(atom, opus_frames(tone(700, 0.2)))
    after = len(atom.wake_pending.buffer) - heard
    primed = []
    real = server.HubLiveSession.prime
    server.HubLiveSession.prime = lambda self, pcm, **k: primed.append(pcm) or real(self, pcm, **k)
    try:
        await relay(atom).orch(hub_live_start(req, replay="none", offer_extra={
            "origin": "wake", "request": {"testo": "che tempo fa", "esito": "non_domotica"}}))
        assert await wait_for(lambda: atom.hub_session is not None)
    finally:
        server.HubLiveSession.prime = real
    offer = live_hub.offer
    assert offer["offer_extra"]["request"]["testo"] == "che tempo fa" and offer["offer_extra"]["command"] is False
    assert len(primed[0]) == after


async def test_to_gemini_without_a_phrase_gets_all_the_audio(atom, live_hub):
    req = await listening(atom)
    primed = []
    real = server.HubLiveSession.prime
    server.HubLiveSession.prime = lambda self, pcm, **k: primed.append(pcm) or real(self, pcm, **k)
    n = len(atom.wake_pending.buffer)
    try:
        await relay(atom).orch(hub_live_start(req, replay="all"))
        assert await wait_for(lambda: atom.hub_session is not None)
    finally:
        server.HubLiveSession.prime = real
    assert len(primed[0]) >= n


async def test_no_verdict_cancels_and_goes_classic(atom, live_hub, monkeypatch):
    monkeypatch.setattr(server, "LIVE_FRONT_VERDICT_S", 0.0)
    monkeypatch.setattr(server, "LIVE_PENDING_MAX_S", 0.0)  # il minimo del timer e' 1 s
    req = await listening(atom)
    assert await wait_for(lambda: atom.ws.json[-1] == {"type": "wake_detected"}, timeout=3)
    assert sent(atom, "live_cancel") == [{"type": "live_cancel", "req_id": req}]


async def test_relay_lost_while_listening_rests_at_once(atom, live_hub):
    req = await listening(atom)
    await relay(atom).close()
    await feed(atom, opus_frames(tone(300, 0.1)))
    assert atom.ws.json[-1] == {"type": "live_abort", "req_id": req}
    assert atom.state == server.DeviceState.IDLE


async def test_tap_while_listening_cancels(atom, live_hub):
    req = await listening(atom)
    await server._handle_text(atom, json.dumps({"type": "audio_start"}))
    assert sent(atom, "live_cancel") == [{"type": "live_cancel", "req_id": req}]
    assert atom.state == server.DeviceState.STREAMING and atom.wake_pending is None


async def test_relay_lost_in_busy_rests(atom, live_hub):
    req = await listening(atom)
    await relay(atom).orch({"type": "phrase_turn", "req_id": req})
    await server._relay_lost(atom, object())  # un relay vecchio non conta
    assert atom.state == server.DeviceState.BUSY
    await server._relay_lost(atom, atom.relay)
    assert atom.state == server.DeviceState.IDLE and atom.ws.json[-1] == {"type": "tts_done"}


async def test_session_right_after_pending_waits_for_the_firmware_guard(atom, live_hub, monkeypatch):
    monkeypatch.setattr(server, "FW_DROP_GUARD_S", 0.4)
    req = await listening(atom)
    await relay(atom).orch({"type": "phrase_turn", "req_id": req})
    start = hub_live_start(None, origin="phrase")
    start.pop("req_id", None)
    await relay(atom).orch(start)
    import asyncio
    await asyncio.sleep(0.2)
    assert live_hub.connections == 0
    assert await wait_for(lambda: live_hub.connections == 1)
