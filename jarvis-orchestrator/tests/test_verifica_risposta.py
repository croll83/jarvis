""""Sei sicuro?": the answer just given is sent to the AI Agent to be verified.

The branch used a variable removed long ago (NameError), and the router never got there: the
phrase was taken for small talk. Here: which phrases count, which exchange is verified (the
one before the current message, of the same person) and the whole turn, voice and chat.

  docker run --rm --network none -v $PWD/jarvis-orchestrator/tests:/app/tests:ro \
    jarvis-orchestrator python -m unittest -v tests.test_verifica_risposta
"""
import asyncio
import unittest

from tests.test_voice_command import Fakes, database, main  # noqa: F401  (sets the environment)
import router_model as rm

MARCO, ADA = 9001, 9002


def say(role, text, speaker=None):
    return database.save_chat_message(role, text, "AtomS3R" if role == "user" else "JARVIS", speaker, None)


def clear():
    conn = database._get_conn()
    conn.execute("DELETE FROM chat_memory")
    conn.commit()
    conn.close()


class Phrases(unittest.TestCase):
    def test_about_the_answer_just_given(self):
        for t in ("sei sicuro?", "Sei sicura?", "ma sei sicuro?", "ne sei proprio sicuro?", "Jarvis, sei sicuro?",
                  "sei sicuro di quello che hai detto?", "sei sicuro della risposta?",
                  "verifica la risposta che mi hai dato", "controlla se la risposta di prima è giusta",
                  "ricontrolla quello che hai detto", "è corretto quello che mi hai detto?"):
            self.assertTrue(rm.e_verifica(t), t)

    def test_about_the_house_or_anything_else(self):
        for t in ("", "sei sicuro che la porta sia chiusa?", "verifica se il cancello è chiuso",
                  "controlla la temperatura in cucina", "controlla le telecamere", "attiva l'antifurto",
                  "sei sicuro? accendi la luce", "la risposta è no", "metti in sicurezza la casa",
                  "controlla la porta del box", "è giusto accendere il boiler?"):
            self.assertFalse(rm.e_verifica(t), t)


class LastExchange(unittest.TestCase):
    def setUp(self):
        clear()

    def test_the_current_message_is_not_the_question(self):
        say("user", "quanti abitanti ha Napoli?", MARCO)
        say("assistant", "Circa 900 mila.")
        now = say("user", "sei sicuro?", MARCO)
        self.assertEqual(database.get_last_exchange(MARCO, now),
                         {"question": "quanti abitanti ha Napoli?", "answer": "Circa 900 mila."})

    def test_a_question_saved_twice_counts_once(self):  # the AI Agent branch saves it again
        say("user", "chi ha vinto?", MARCO)
        say("user", "chi ha vinto?", MARCO)
        say("assistant", "Il Napoli.")
        self.assertEqual(database.get_last_exchange(MARCO, say("user", "sei sicuro?", MARCO))["answer"], "Il Napoli.")

    def test_only_the_exchange_of_who_is_speaking(self):
        say("user", "domanda di Ada", ADA)
        say("assistant", "risposta per Ada")
        self.assertIsNone(database.get_last_exchange(MARCO, say("user", "sei sicuro?", MARCO)))
        self.assertIsNone(database.get_last_exchange(None, say("user", "sei sicuro?", None)))

    def test_somebody_elses_answer_is_not_mine(self):
        say("user", "domanda di Marco", MARCO)
        say("user", "domanda di Ada", ADA)
        say("assistant", "risposta per Ada")
        self.assertIsNone(database.get_last_exchange(MARCO, say("user", "sei sicuro?", MARCO)))

    def test_an_old_exchange_is_forgotten(self):
        say("user", "domanda", MARCO)
        say("assistant", "risposta")
        now = say("user", "sei sicuro?", MARCO)
        self.assertIsNone(database.get_last_exchange(MARCO, now, max_seconds=-1))


class WholeTurn(unittest.TestCase):
    def turn(self, source):
        asked, delivered = [], []

        async def voice(text, context, hint=""):
            asked.append((text, hint))

        async def forward(text, context, **k):
            asked.append((text, "chat"))
            return "Confermo.", None

        async def deliver(text, context, sound_type=None):
            delivered.append(text)

        async def no_router(*a, **k):
            raise AssertionError("the router must not be asked")
        with Fakes({}) as f:
            f._set(main, "_handle_ai_agent_voice", voice)
            f._set(main, "forward_to_ai_agent", forward)
            f._set(main, "deliver_final_response", deliver)
            f._set(main, "get_routing", no_router)
            asyncio.run(main.process_jarvis_logic("sei sicuro?", {
                "source": source, "device_id": "X", "room": "Studio", "location": "albani20",
                "speaker_id": MARCO, "speaker_name": "Marco", "speaker_identified": True}))
        return asked, delivered

    def setUp(self):
        clear()

    def test_voice(self):
        say("user", "quanti abitanti ha Napoli?", MARCO)
        say("assistant", "Circa 900 mila.")
        asked, _ = self.turn("AtomS3R")
        self.assertEqual(len(asked), 1)
        self.assertEqual(asked[0][1], "verify")
        self.assertIn("quanti abitanti ha Napoli?", asked[0][0])
        self.assertIn("Circa 900 mila.", asked[0][0])

    def test_telegram(self):
        say("user", "quanti abitanti ha Napoli?", MARCO)
        say("assistant", "Circa 900 mila.")
        asked, delivered = self.turn("Telegram")
        self.assertIn("Circa 900 mila.", asked[0][0])
        self.assertEqual(delivered[-1], "Confermo.")

    def test_nothing_to_verify(self):
        asked, delivered = self.turn("AtomS3R")
        self.assertEqual(asked, [])
        self.assertEqual(delivered, ["Non ricordo cosa ti ho detto. Puoi ripetere la domanda?"])


if __name__ == "__main__":
    unittest.main()
