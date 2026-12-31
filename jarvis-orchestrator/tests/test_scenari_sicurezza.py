"""Scenari e approvazioni con gli accessi fisici a L3 (decisione di Marco del 14/12/2026).

"Rientro a casa" di Wagmi preme l'apriporta del Carrabile. Il percorso veloce degli scenari
lo eseguiva prima di qualsiasi controllo di sicurezza, su ogni canale (voce, voice_live,
bot Telegram): ora chiede la conferma come un comando diretto. Le approvazioni di tools_api
salvano entity_id fuori da `data` e senza casa: l'esecutore le completa.

  docker run --rm --network none -e REDIS_URL=redis://127.0.0.1:1/0 -e JARVIS_MEMORY_TOKEN=test \
    -e JARVIS_MEMORY_URL=http://127.0.0.1:1 -v $PWD/jarvis-orchestrator/tests:/app/tests:ro \
    jarvis-orchestrator:stt-test python -m unittest -v tests.test_scenari_sicurezza
"""
import asyncio
import os
import unittest
from types import SimpleNamespace

os.environ.setdefault("REDIS_URL", "redis://127.0.0.1:1/0")
os.environ.setdefault("MEM0_BASE_URL", "http://127.0.0.1:1")

import database  # noqa: E402
database.init_db()
import main  # noqa: E402

if not database.get_user_by_name("Marco"):
    database.create_user("Marco")
MARCO = database.get_user_by_name("Marco")
RIENTRO = ("wagmi", "script", "turn_on", "script.rientro_a_casa")


class Scenari(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.calls, self.said, self.approvals = [], [], []
        self.saved = {n: getattr(main, n) for n in (
            "deliver_final_response", "watch_scenario_run", "save_chat_message",
            "send_telegram_approval", "save_action")}
        self._ha = (main.multi_ha.get_state, main.multi_ha.call_service)

        async def deliver(text, context, sound_type=None):
            self.said.append((text, bool(context.get("_expect_reply"))))
            cap = context.get("_capture")
            if cap is not None:
                cap["responses"].append({"text": text})

        async def watch(*_a, **_k):
            return None

        async def call(loc, domain, service, data):
            self.calls.append((loc, domain, service, data.get("entity_id")))
            return True, "ok"

        async def approval(text, action_id):
            self.approvals.append((text, action_id))
            return True

        async def state(loc, eid):
            return {"state": "off"} if loc == "wagmi" else None

        main.deliver_final_response = deliver
        main.watch_scenario_run = watch
        main.save_chat_message = lambda *a, **k: None
        main.send_telegram_approval = approval
        self.saved_actions = {}
        main.save_action = lambda aid, payload, *a, **k: self.saved_actions.__setitem__(aid, payload)
        main.multi_ha.call_service = call
        main.multi_ha.get_state = state
        main._l3_confirm_pending.clear()

    async def asyncTearDown(self):
        for n, f in self.saved.items():
            setattr(main, n, f)
        main.multi_ha.get_state, main.multi_ha.call_service = self._ha
        main._l3_confirm_pending.clear()

    async def _say(self, text, source="AndroidWear", device="T"):
        ctx = {"source": source, "room": "Unknown", "location": "wagmi", "device_id": device,
               "mic_id": device, "chat_id": "c", "speaker_id": MARCO.id, "speaker_name": "Marco",
               "is_admin": True, "speaker_identified": True}
        await main.process_jarvis_logic(text, ctx)
        await asyncio.sleep(0.05)  # lo script parte in un task

    async def test_rientro_by_voice_asks_and_runs_only_after_yes(self):
        await self._say("avvia rientro a casa")
        self.assertEqual(self.calls, [])
        self.assertIn("confermi di attivare lo scenario rientro a casa", self.said[-1][0].lower())
        self.assertTrue(self.said[-1][1], "il device deve riascoltare")
        await self._say("sì")
        self.assertEqual(self.calls, [RIENTRO])

    async def test_rientro_no_cancels(self):
        await self._say("avvia rientro")
        await self._say("no")
        self.assertEqual(self.calls, [])
        self.assertIn("annullato", self.said[-1][0].lower())

    async def test_esco_still_runs_without_questions(self):
        await self._say("avvia esco")
        self.assertEqual(self.calls, [("wagmi", "script", "turn_on", "script.esco")])
        self.assertEqual(main._l3_confirm_pending, {})

    async def test_rientro_from_telegram_goes_to_the_approval_bot(self):
        await self._say("avvia rientro a casa", source="Telegram")
        self.assertEqual(self.calls, [])
        self.assertEqual(len(self.approvals), 1)
        (payload,) = self.saved_actions.values()
        self.assertEqual((payload["domain"], payload["action"], payload["data"]["entity_id"],
                          payload["location"]), ("script", "turn_on", ["script.rientro_a_casa"], "wagmi"))
        self.assertIn("approvato", self.said[-1][0])

    async def test_rientro_from_voice_live_needs_confirmation(self):
        async def run(**kw):
            req = main.VoiceCommandRequest(text="avvia rientro a casa", speaker="Marco",
                                           location_id="wagmi", timeout_s=5, **kw)
            out = await main.tool_voice_command(req, None)
            await asyncio.sleep(0.05)
            return out
        out = await run()
        self.assertEqual(self.calls, [])
        need = out["needs_confirmation"]
        self.assertTrue(out["handled"])
        self.assertEqual((need["action"], need["entity_ids"]), ("turn_on", ["script.rientro_a_casa"]))
        # il si' per un altro script non vale
        await run(confirmed=True, confirm_target={"action": "turn_on", "entity_ids": ["script.esco"]})
        self.assertEqual(self.calls, [])
        await run(confirmed=True, confirm_target=need)
        self.assertEqual(self.calls, [RIENTRO])


class ApprovazioneDaToolsApi(unittest.TestCase):
    """Il payload di tools_api._send_approval_request: entity_id fuori da data, niente casa."""

    def setUp(self):
        self.saved = {n: getattr(main, n) for n in (
            "get_action", "delete_action", "get_user_by_telegram_id", "_tg_bot_api",
            "call_hass_service", "get_all_locations", "send_telegram")}
        self._gs = main.multi_ha.get_state
        self.calls, self.sent = [], []

        async def noop(*a, **k):
            return None

        async def ha(location, domain, service, data):
            self.calls.append((location, domain, service, data.get("entity_id")))
            return True, None

        async def tg(text, *a, **k):
            self.sent.append(text)

        main.delete_action = lambda aid: None
        main.get_user_by_telegram_id = lambda tid: SimpleNamespace(id=1)
        main._tg_bot_api = noop
        main.call_hass_service = ha
        main.send_telegram = tg
        main.get_all_locations = lambda enabled_only=True: [SimpleNamespace(id="albani20"),
                                                             SimpleNamespace(id="wagmi")]

    def tearDown(self):
        for n, f in self.saved.items():
            setattr(main, n, f)
        main.multi_ha.get_state = self._gs

    def _approve(self, payload, homes):
        main.get_action = lambda aid: dict(payload)

        async def state(loc, eid):
            return {"state": "closed"} if loc in homes else None
        main.multi_ha.get_state = state
        upd = {"callback_query": {"id": "1", "data": "confirm_abcd1234", "from": {"id": 42},
                                  "message": {"chat": {"id": 1}, "message_id": 2, "text": "x"}}}
        asyncio.run(main._handle_approval_update(upd))

    def test_entity_and_house_are_filled_in(self):
        box = "cover.smart_garage_door_1909128599406790801148e1e9517e70_garage"
        self._approve({"domain": "cover", "action": "open_cover", "entity_id": box, "data": {}},
                      homes={"albani20"})
        self.assertEqual(self.calls, [("albani20", "cover", "open_cover", box)])

    def test_entity_in_both_houses_is_not_guessed(self):
        self._approve({"domain": "script", "action": "turn_on",
                       "entity_id": "script.privacy_telecamere", "data": {}},
                      homes={"albani20", "wagmi"})
        self.assertEqual(self.calls, [])
        self.assertIn("non eseguita", self.sent[-1])

    def test_payload_with_house_is_unchanged(self):
        self._approve({"domain": "button", "action": "press", "location": "wagmi",
                       "data": {"entity_id": ["button.bticino_hometouch_unlock_door_2"]}},
                      homes={"albani20", "wagmi"})
        self.assertEqual(self.calls, [("wagmi", "button", "press",
                                       ["button.bticino_hometouch_unlock_door_2"])])


if __name__ == "__main__":
    unittest.main()
