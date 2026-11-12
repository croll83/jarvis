"""Conferma vocale L3 sui device voce, equivalente a quella del canale voice_live (12/11/2026).

Prima un'azione L3 (cancello, serrature, lame, antifurto) detta a un Atom, al watch o al
telefono partiva subito: la conferma esisteva solo per Voice Live. Ora Jarvis chiede
"confermi di ...?", riapre il microfono ed esegue solo con un si' dallo stesso device,
entro L3_CONFIRM_TTL_S, per la stessa azione sulle stesse entita'.

  docker run --rm --network none -e REDIS_URL=redis://127.0.0.1:1/0 -e JARVIS_MEMORY_TOKEN=test \
    -e JARVIS_MEMORY_URL=http://127.0.0.1:1 -v $PWD/jarvis-orchestrator/tests:/app/tests:ro \
    jarvis-orchestrator:stt-test python -m unittest -v tests.test_l3_voice_confirm
"""
import asyncio
import unittest

from tests.test_voice_command import Fakes, HOME_L1, HOME_L3  # noqa: E402  (imposta l'ambiente)

import database  # noqa: E402
import main  # noqa: E402

if not database.get_user_by_name("Ada"):
    database.create_user("Ada")
MARCO = database.get_user_by_name("Marco")
ADA = database.get_user_by_name("Ada")
DEV = "ATOMTEST01"


class Voice(Fakes):
    """Fakes del voice_command piu' l'uscita audio: registra cosa Jarvis dice e se riascolta."""

    def _set(self, obj, name, value):
        self._saved.setdefault((obj, name), getattr(obj, name))  # ripristina l'originale
        setattr(obj, name, value)

    def __enter__(self):
        super().__enter__()
        self.said = []
        # bersaglio letto a ogni turno: i test cambiano entity_ids fra un turno e l'altro
        self._set(main, "_resolve_home_control_target", lambda *a, **k: {
            "mode": "single" if len(self.entity_ids) == 1 else "bulk",
            "entity_ids": list(self.entity_ids), "description": "porta ingresso"})

        async def deliver(text, context, sound_type=None):
            self.said.append((text, bool(context.get("_expect_reply"))))

        self._set(main, "deliver_final_response", deliver)

        async def ha_direct(location, domain, service, data):  # percorso "livello preferito"
            if domain not in ("notify", "tts"):  # suoni e annunci non sono azioni
                self.ha_calls.append((domain, service, data.get("entity_id")))
            return True, None

        self._set(main.multi_ha, "call_service", ha_direct)
        main._l3_confirm_pending.clear()
        return self


def turn(text, user=MARCO, source="AtomS3R", device=DEV, identified=True):
    ctx = {"source": source, "room": "Unknown", "mic_id": device, "device_id": device,
           "location": "albani20", "device_config": None, "chat_id": "voice",
           "speaker_id": user.id if user else None, "speaker_name": user.name if user else "Sconosciuto",
           "speaker_identified": identified and user is not None, "is_admin": False}
    asyncio.run(main.process_jarvis_logic(text, ctx))


UNLOCK = [("lock", "unlock", "lock.porta_ingresso")]


class NativeVoiceConfirmation(unittest.TestCase):
    def test_l3_asks_and_reopens_the_mic_instead_of_executing(self):
        with Voice(HOME_L3, entity_ids=["lock.porta_ingresso"]) as f:
            turn("apri la porta di ingresso")
        self.assertEqual(f.ha_calls, [])
        self.assertEqual(len(f.said), 1)
        self.assertIn("confermi di sbloccare", f.said[0][0].lower())
        self.assertTrue(f.said[0][0].endswith("?"))
        self.assertTrue(f.said[0][1], "il device deve riascoltare")
        self.assertIn(DEV, main._l3_confirm_pending)

    def test_yes_executes_exactly_that_action(self):
        with Voice(HOME_L3, entity_ids=["lock.porta_ingresso"]) as f:
            turn("apri la porta di ingresso")
            turn("Sì, procedi.")
        self.assertEqual(f.ha_calls, UNLOCK)
        self.assertNotIn(DEV, main._l3_confirm_pending)

    def test_no_cancels(self):
        with Voice(HOME_L3, entity_ids=["lock.porta_ingresso"]) as f:
            turn("apri la porta di ingresso")
            turn("no lascia stare")
        self.assertEqual(f.ha_calls, [])
        self.assertIn("annullato", f.said[-1][0].lower())

    def test_late_yes_does_nothing(self):
        with Voice(HOME_L3, entity_ids=["lock.porta_ingresso"]) as f:
            turn("apri la porta di ingresso")
            main._l3_confirm_pending[DEV]["ts"] -= main.L3_CONFIRM_TTL_S + 1
            turn("sì")
        self.assertEqual(f.ha_calls, [])
        self.assertIn("troppo tardi", f.said[-1][0])

    def test_yes_from_another_voice_is_refused(self):
        with Voice(HOME_L3, entity_ids=["lock.porta_ingresso"]) as f:
            turn("apri la porta di ingresso", user=MARCO)
            turn("sì", user=ADA)
        self.assertEqual(f.ha_calls, [])

    def test_yes_from_another_device_does_not_count(self):
        with Voice(HOME_L3, entity_ids=["lock.porta_ingresso"]) as f:
            turn("apri la porta di ingresso", device=DEV)
            turn("sì", device="ATOMALTRO")
        self.assertEqual(f.ha_calls, [])
        self.assertIn(DEV, main._l3_confirm_pending)

    def test_a_new_command_drops_the_pending_confirmation(self):
        with Voice(HOME_L3, entity_ids=["lock.porta_ingresso"]) as f:
            turn("apri la porta di ingresso")
            f.router_data, f.entity_ids = HOME_L1, ["light.balcone_esterno"]
            turn("accendi la luce del balcone")
            turn("sì")
        self.assertNotIn(UNLOCK[0], f.ha_calls)
        self.assertIn(("light", "turn_on", "light.balcone_esterno"), f.ha_calls)

    def test_reroute_to_another_l3_entity_asks_again(self):
        with Voice(HOME_L3, entity_ids=["lock.porta_ingresso"]) as f:
            turn("apri la porta di ingresso")
            f.entity_ids = ["lock.porta_box"]  # il secondo instradamento sceglie altro
            turn("sì")
        self.assertEqual(f.ha_calls, [])
        self.assertIn("confermi", f.said[-1][0].lower())

    def test_l1_runs_without_questions(self):
        with Voice(HOME_L1) as f:
            turn("accendi la luce del balcone")
        self.assertEqual(f.ha_calls, [("light", "turn_on", "light.balcone_esterno")])
        self.assertEqual(main._l3_confirm_pending, {})

    def test_every_voice_device_asks(self):
        for source in sorted(main.config.VOICE_SOURCES):
            with Voice(HOME_L3, entity_ids=["lock.porta_ingresso"]) as f:
                turn("apri la porta di ingresso", source=source)
            self.assertEqual(f.ha_calls, [], source)
            self.assertIn(DEV, main._l3_confirm_pending, source)

    def test_lame_and_tapparelle_ask_too(self):
        tilt = {"intent": "HOME_CONTROL", "confidence": 0.99,
                "payload": {"action": "open_cover", "domain": "cover", "device": "lame"}}
        with Voice(tilt, entity_ids=["cover.lame"]) as f:
            turn("apri le lame")
        self.assertEqual(f.ha_calls, [])
        self.assertIn("confermi", f.said[-1][0].lower())


    def test_anonymous_yes_runs_with_the_requester_identity(self):
        seen = []
        with Voice(HOME_L3, entity_ids=["lock.porta_ingresso"]) as f:
            f._set(main, "save_last_action", lambda *a, **k: seen.append(a[0] if a else k.get("speaker_id")))
            turn("apri la porta di ingresso", user=MARCO)
            turn("sì", user=None)  # il "si'" e' troppo corto per riconoscere la voce
        self.assertEqual(f.ha_calls, UNLOCK)
        self.assertEqual(seen, [MARCO.id], "l'azione e' di Marco, non di un anonimo")

    def test_voice_turn_without_a_device_is_refused(self):
        with Voice(HOME_L3, entity_ids=["lock.porta_ingresso"]) as f:
            turn("apri la porta di ingresso", device=None)
        self.assertEqual(f.ha_calls, [])
        self.assertIn("dispositivo vocale", f.said[-1][0])

    def test_tapparella_preferito_asks(self):
        fav = {"intent": "HOME_CONTROL", "confidence": 0.99,
               "payload": {"action": "set_cover_position", "domain": "cover", "device": "tapparella camera",
                           "parameters": {"position": "preferita"}}}
        with Voice(fav, entity_ids=["cover.tapparella_camera"]) as f:
            turn("metti la tapparella della camera al livello preferito")
            self.assertEqual(f.ha_calls, [])
            self.assertIn("confermi", f.said[-1][0].lower())
            turn("sì")
        self.assertEqual(f.ha_calls, [("button", "press", ["button.tapparella_camera_livello_predefinito"])])


class ConfirmationWords(unittest.TestCase):
    def test_short_yes(self):
        for t in ("Sì.", "si", "sì procedi", "Jarvis, confermo", "ok vai", "certo", "sì grazie"):
            self.assertEqual(main._risposta_conferma(t), "si", t)

    def test_short_no(self):
        for t in ("no", "No, lascia stare.", "annulla", "fermo"):
            self.assertEqual(main._risposta_conferma(t), "no", t)

    def test_commands_are_not_a_yes(self):
        for t in ("sì accendi la luce", "si spegni", "apri il cancello", "sì però no",
                  "ok allora metti la musica in salotto", ""):
            self.assertNotEqual(main._risposta_conferma(t), "si", t)


if __name__ == "__main__":
    unittest.main()
