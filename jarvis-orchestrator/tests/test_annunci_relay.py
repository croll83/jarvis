"""Announcements on the device's own speaker when its relay is closed.

After an orchestrator restart an Atom is idle on its wakeword-server and has no relay to the
orchestrator until the next wake word: speak_to_device must open it (POST /api/prepare_tts).
The house's wakeword-server and the TTS are small local HTTP servers, the device a fake WS.

  docker run --rm --network none -v $PWD/jarvis-orchestrator/tests:/app/tests:ro \
    jarvis-orchestrator python -m unittest -v tests.test_annunci_relay
"""
import unittest
from types import SimpleNamespace as NS

from aiohttp import web

from tests.test_live_hub_backend import DEV, FakeWebSocket, config, database, internal_tts, main, wsh


class DeviceWS(FakeWebSocket):
    def __init__(self):
        super().__init__()
        self.frames = 0

    async def send_bytes(self, _data):
        self.frames += 1


class Announcements(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.ws, self.prepared, self.prepare_status, self.tts_status = DeviceWS(), [], 200, 200

        async def prepare(request):
            self.prepared.append((request.match_info["dev"], request.headers.get("Authorization")))
            if self.prepare_status != 200:
                return web.json_response({"detail": "Device X not connected"}, status=self.prepare_status)
            self.connect()  # the real server opens the relay, which registers here
            return web.json_response({"status": "ok"})

        async def tts(_request):
            return web.Response(body=b"\x00\x01" * 12000, status=self.tts_status)  # 0.5 s at 24 kHz

        app = web.Application()
        app.router.add_post("/api/prepare_tts/{dev}", prepare)
        app.router.add_post("/tts", tts)
        self.runner = web.AppRunner(app)
        await self.runner.setup()
        site = web.TCPSite(self.runner, "127.0.0.1", 0)
        await site.start()
        self.url = f"http://127.0.0.1:{site._server.sockets[0].getsockname()[1]}"
        self.telegram = []

        async def telegram(text, *a, **k):
            self.telegram.append(text)

        new = [(config, "WAKEWORD_SERVER_URLS", {"casa": self.url}), (config, "DEVICE_API_TOKEN", "tok"),
               (database, "get_voice_device", lambda _d: NS(location_id="casa")),
               (internal_tts, "_build_tts_request", lambda *a, **k: (self.url + "/tts", {})),
               (main, "send_telegram", telegram)]
        self._saved = [(o, n, getattr(o, n)) for o, n, _ in new]
        for o, n, v in new:
            setattr(o, n, v)

    async def asyncTearDown(self):
        for o, n, v in self._saved:
            setattr(o, n, v)
        wsh._persistent_connections.pop(DEV, None)
        main._live_sessions.pop(DEV, None)
        await self.runner.cleanup()

    def connect(self):
        wsh._persistent_connections[DEV] = wsh.PersistentDeviceConnection(DEV, self.ws, main._process_ws_audio)

    async def announce(self, **config_extra):
        await main.deliver_final_response("Lo scenario è finito.", {
            "source": "AtomS3R", "device_id": DEV, "room": "Studio", "location": "casa",
            "device_config": {"use_internal_speaker": True, "device_type": "AtomS3R",
                              "fallback_telegram": False, **config_extra}})

    async def test_a_late_announcement_opens_the_relay_speaks_and_closes(self):
        await self.announce()
        self.assertEqual(self.prepared, [(DEV, "Bearer tok")])
        self.assertGreater(self.ws.frames, 10)
        self.assertEqual([t for t in self.ws.types() if t.startswith("tts")], ["tts_start", "tts_done"])

    async def test_a_connected_device_is_not_prepared_again(self):
        self.connect()
        await self.announce()
        self.assertEqual(self.prepared, [])
        self.assertGreater(self.ws.frames, 10)

    async def test_tts_down_after_opening_does_not_leave_the_device_deaf(self):
        self.tts_status = 500
        self.assertEqual(await internal_tts.speak_to_device("ciao", DEV), (False, 0.0))
        self.assertEqual(len(self.prepared), 1)
        self.assertEqual(self.ws.types()[-1], "tts_done")

    async def test_tts_down_inside_a_turn_leaves_the_turn_to_the_caller(self):
        self.connect()
        self.tts_status = 500
        self.assertEqual(await internal_tts.speak_to_device("ciao", DEV), (False, 0.0))
        self.assertNotIn("tts_done", self.ws.types())

    async def test_device_off_or_busy_fails_and_the_caller_falls_back(self):
        for self.prepare_status in (404, 409):
            self.assertEqual(await internal_tts.speak_to_device("ciao", DEV), (False, 0.0))
        self.assertEqual(self.ws.frames, 0)

    async def test_a_live_session_is_never_interrupted(self):
        main._live_sessions[DEV] = main.LiveSession(device_id=DEV, user_id=None, speaker_name="", location_id="casa",
                                                    room="Studio")
        self.assertEqual(await internal_tts.speak_to_device("ciao", DEV), (False, 0.0))
        self.assertEqual(self.prepared, [])


if __name__ == "__main__":
    unittest.main()
