"""Permessi per voce nelle sessioni live (live_voices.py): decisione, comandi, endpoint per l'hub."""
import unittest

from tests.test_live_wake import ADA, DEV, MARCO, _Base, pcm_b64

import config
import live_voices
import main
import voice_recognition
from fastapi import HTTPException

NOMI = {1: "Marco", 3: "Giorgio"}


def voce(uid=None, prima=False, secondi=3.0, **punteggi):
    return {"uid": uid, "prima": prima, "secondi": secondi, "jarvis": uid == 0,
            "punteggi": {k[1:]: v for k, v in punteggi.items()}}


class Decisione(unittest.TestCase):
    def chi(self, s, aperta_da=None, proprietario=None):
        c = live_voices.decidi(s, aperta_da=aperta_da, proprietario=proprietario, nome_di=NOMI.get)
        return c.user_id, c.etichetta

    def test_voce_riconosciuta_vale_ovunque(self):
        self.assertEqual(self.chi(voce(3), aperta_da=1), (3, "Giorgio"))
        self.assertEqual(self.chi(voce(3), aperta_da=1, proprietario=1), (3, "Giorgio"), "anche sugli occhiali di Marco")
        self.assertEqual(self.chi(voce(1)), (1, "Marco"))

    def test_voce_ignota(self):
        self.assertEqual(self.chi(voce(), aperta_da=1), (None, ""), "in una stanza: famiglia")
        self.assertEqual(self.chi(voce(), aperta_da=1, proprietario=1), (1, ""), "sul suo telefono: Marco")
        self.assertEqual(self.chi(None, aperta_da=1), (None, ""), "servizio che non risponde")
        self.assertEqual(self.chi(voce(99)), (None, ""), "impronta di un utente cancellato")

    def test_prima_voce_eredita_finche_non_smentita(self):
        self.assertEqual(self.chi(voce(prima=True, secondi=0.4), aperta_da=1), (1, "Marco"))
        self.assertEqual(self.chi(voce(prima=True, secondi=3, u1=0.35), aperta_da=1), (1, "Marco"))
        self.assertEqual(self.chi(voce(prima=True, secondi=3, u1=0.05), aperta_da=1), (None, ""))
        self.assertEqual(self.chi(voce(3, prima=True), aperta_da=1), (3, "Giorgio"))
        self.assertEqual(self.chi(voce(prima=True)), (None, ""), "sessione aperta da nessuno di noto")


class Sessione(_Base):
    async def asyncSetUp(self):
        await super().asyncSetUp()
        self.voci = {}
        salvati = [(config, "VOCI_URL", config.VOCI_URL), (live_voices, "scheda", live_voices.scheda),
                   (main, "process_jarvis_logic", main.process_jarvis_logic)]
        for o, n, v in salvati:
            self.addCleanup(setattr, o, n, v)
        config.VOCI_URL = "http://voci"

        async def scheda(call_id, n):
            return self.voci.get(n)
        live_voices.scheda = scheda
        self.contesti = []

        async def logica(testo, context):
            self.contesti.append(context)
            context["_capture"]["responses"].append({"text": "Fatto"})
        main.process_jarvis_logic = logica

    async def comando(self, session, n):
        await main.tool_voice_command(main.VoiceCommandRequest(
            text="apri il box", speaker="Marco", call_id=session.hub_call_id, voce=n), None)
        c = self.contesti[-1]
        return c["speaker_name"], c["speaker_identified"]

    async def test_ogni_comando_ha_i_permessi_della_sua_voce(self):
        session = await self.live_start()  # aperta da Marco
        self.voci = {0: voce(MARCO, prima=True), 1: voce(ADA), 2: voce()}
        self.assertEqual(await self.comando(session, 0), ("Marco", True))
        self.assertEqual(await self.comando(session, 1), ("Ada", True))
        self.assertEqual(await self.comando(session, 2), ("Sconosciuto", False))
        self.assertEqual(await self.comando(session, -1), ("Sconosciuto", False))
        self.assertEqual(await self.comando(session, None), ("Marco", True), "hub senza voci: come prima")
        config.VOCI_URL = ""
        self.assertEqual(await self.comando(session, 2), ("Marco", True), "servizio spento: come prima")

    async def test_dispositivo_personale(self):
        self.cfg[DEV]["forced_user_id"] = MARCO
        session = await self.live_start(trigger="tap")
        self.voci = {0: voce(), 1: voce(ADA)}
        self.assertEqual(await self.comando(session, 0), ("Marco", True))
        self.assertEqual(await self.comando(session, -1), ("Marco", True))
        self.assertEqual(await self.comando(session, 1), ("Ada", True))

    async def test_endpoint_per_l_hub(self):
        session = await self.live_start()
        self.voci = {0: voce(MARCO, prima=True), 1: voce(ADA), 2: voce(), 3: voce(0)}
        out = [await main.live_voice(session.hub_call_id, n, None) for n in (0, 1, 2, 3)]
        self.assertEqual([(o["name"], o["profile"], o["etichetta"], o["jarvis"]) for o in out], [
            ("Marco", "hermes-marco", "Marco", False), ("Ada", "hermes-ada", "Ada", False),
            ("Famiglia", "hermes-shared", "", False), ("Famiglia", "hermes-shared", "", True)])
        with self.assertRaises(HTTPException):
            await main.live_voice("nessuna", 0, None)

    async def test_identifica_usa_la_voce_gia_riconosciuta(self):
        self.scores = {MARCO: 0.5, ADA: 0.4}
        session = await self.live_start()
        self.assertFalse(session.identified)
        self.voci = {0: voce(MARCO, prima=True, u1=0.7, u2=0.0)}
        out = await main.live_identify(session.hub_call_id, main.LiveIdentifyRequest(
            audio_b64=pcm_b64(2.0), claimed_name="Ada", voce=0), None)
        self.assertFalse(out["identified"], "il nome detto non e' quello della voce")
        out = await main.live_identify(session.hub_call_id, main.LiveIdentifyRequest(
            audio_b64=pcm_b64(2.0), voce=0), None)
        self.assertEqual((out["identified"], out["name"]), (True, "Marco"))


class Enrollment(unittest.TestCase):
    def test_i_campioni_vanno_anche_alle_live_e_non_restano(self):
        import numpy as np
        rec, mandati = voice_recognition.voice_recognizer, []
        salvati = (voice_recognition._impronta_live, rec._audio_to_embedding, rec.encoder)
        voice_recognition._impronta_live = lambda uid, pcm: mandati.append((uid, pcm))
        rec._audio_to_embedding = lambda *a, **k: np.ones(4)
        rec.encoder = object()
        try:
            rec.start_enrollment(ADA)
            for _ in range(voice_recognition.MIN_ENROLLMENT_SAMPLES):
                rec.add_enrollment_sample(ADA, b"\x01\x00" * 8000)
            self.assertEqual(rec.complete_enrollment(ADA)["status"], "completed")
            self.assertEqual(mandati, [(ADA, b"\x01\x00" * 8000 * voice_recognition.MIN_ENROLLMENT_SAMPLES)])
            self.assertFalse((voice_recognition.VOICE_MODELS_DIR / f"enrollment_{ADA}").exists())
            rec.start_enrollment(ADA)
            rec.add_enrollment_sample(ADA, b"\x01\x00" * 8000)
            rec.cancel_enrollment(ADA)
            self.assertFalse((voice_recognition.VOICE_MODELS_DIR / f"enrollment_{ADA}").exists())
        finally:
            voice_recognition._impronta_live, rec._audio_to_embedding, rec.encoder = salvati
            rec.speaker_embeddings.pop(ADA, None)
            (voice_recognition.VOICE_MODELS_DIR / f"user_{ADA}.npy").unlink(missing_ok=True)


if __name__ == "__main__":
    unittest.main()
