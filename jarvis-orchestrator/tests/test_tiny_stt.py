"""TinyASR dentro l'orchestrator: turni vocali, endpoint OpenAI, guasti.

Usa il motore vero, quindi gira nell'immagine dell'orchestrator, senza rete:
  docker run --rm --network none -v $PWD/jarvis-orchestrator/tests:/app/tests:ro \
    jarvis-orchestrator:tinyasr-test python -m unittest -v tests.test_tiny_stt
"""
import asyncio
import os
import subprocess
import tempfile
import time
import unittest
from unittest import mock

os.environ.update({"STT_ENGINE": "tinyasr", "STT_URL": "", "GROQ_API_KEY": "", "AI_BACKEND": "local",
                   "SKIP_PRE_ROUTE": "true"})

import httpx  # noqa: E402
from fastapi import FastAPI  # noqa: E402

import config  # noqa: E402
import integrations  # noqa: E402
import stt_api  # noqa: E402
import tiny_stt  # noqa: E402

SILENZIO = b"\x00\x00" * 16000


def ffmpeg(*args) -> bytes:
    """Un suono sintetico nel formato chiesto (nessuna voce vera nel repo pubblico)."""
    with tempfile.NamedTemporaryFile(suffix="." + args[-1]) as f:
        subprocess.run(["ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "sine=f=220:d=2", *args[:-1], f.name],
                       check=True)
        f.seek(0)
        return f.read()


class Motore(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        tiny_stt.carica()

    def test_pronto_con_le_quattro_lingue(self):
        self.assertEqual(tiny_stt.stato(), (True, ""))
        self.assertEqual(set(tiny_stt._lingue), {"en", "es", "it", "pt"})

    def test_lingua(self):
        for chiesta, attesa in (("it", "it"), ("it-IT", "it"), ("EN", "en"), ("en_US", "en"),
                                (None, "it"), ("", "it"), ("ru", "it"), ("auto", "it")):
            self.assertEqual(tiny_stt.lingua(chiesta), attesa, chiesta)

    def test_silenzio_e_vuoto_non_sono_un_guasto(self):
        for pcm in (SILENZIO, b""):
            r = asyncio.run(integrations.transcribe_audio(pcm))
            self.assertEqual(r.status, integrations.STT_NO_SPEECH)

    def test_formati_delle_note_vocali(self):
        for args in (("-c:a", "libopus", "ogg"), ("-c:a", "aac", "m4a"), ("mp3",), ("-ar", "44100", "-ac", "2", "wav")):
            pcm = tiny_stt.decodifica(ffmpeg(*args))
            self.assertAlmostEqual(len(pcm) / tiny_stt.SR, 2.0, delta=0.15, msg=args)

    def test_motore_rotto_da_non_disponibile(self):
        with mock.patch.object(tiny_stt, "_trascrivi", side_effect=RuntimeError("rotto")):
            r = asyncio.run(integrations.transcribe_audio(SILENZIO))
        self.assertEqual((r.status, r.detail), (integrations.STT_UNAVAILABLE, "rotto"))

    def test_una_nota_lunga_non_blocca_chi_parla(self):
        def lento(audio, lang):
            time.sleep(1.0 if audio == b"nota" else 0)
            return {"text": "ok", "words": [], "duration": 0, "language": "it"}

        async def prova():
            note = [asyncio.ensure_future(tiny_stt.trascrivi(b"nota", nota=True)) for _ in range(4)]
            await asyncio.sleep(0.05)
            t0 = time.monotonic()
            await tiny_stt.trascrivi(b"voce")
            dt = time.monotonic() - t0
            await asyncio.gather(*note)
            return dt
        with mock.patch.object(tiny_stt, "_trascrivi", side_effect=lento):
            self.assertLess(asyncio.run(prova()), 0.5)

    def test_niente_denoise_remoto(self):
        self.assertEqual(config.AUDIOFRONT_ENHANCE_URL, "")
        self.assertEqual(asyncio.run(integrations.denoise_audio(b"abcd")), b"abcd")


class Endpoint(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        tiny_stt.carica()
        cls.app = FastAPI()
        cls.app.include_router(stt_api.router)

    def chiama(self, metodo, path, **kw):
        async def _go():
            async with httpx.AsyncClient(transport=httpx.ASGITransport(app=self.app), base_url="http://t") as c:
                return await c.request(metodo, path, **kw)
        return asyncio.run(_go())

    def manda(self, audio, **form):
        return self.chiama("POST", "/v1/audio/transcriptions",
                           files={"file": ("voice.ogg", audio, "audio/ogg")}, data=form)

    def test_formati_di_risposta(self):
        ogg = ffmpeg("-c:a", "libopus", "ogg")
        parole = {"text": "ciao casa", "duration": 2.0, "language": "it",
                  "words": [{"text": "ciao", "start": 0.1, "end": 0.4}, {"text": "casa", "start": 0.5, "end": 0.9}]}
        with mock.patch.object(tiny_stt, "_trascrivi", return_value=parole):
            self.assertEqual(self.manda(ogg, model="parakeet").json(), {"text": "ciao casa"})
            self.assertEqual(self.manda(ogg, response_format="text").text, "ciao casa")
            v = self.manda(ogg, response_format="verbose_json").json()
        self.assertEqual((v["text"], v["duration"], v["words"][1]["word"]), ("ciao casa", 2.0, "casa"))

    def test_audio_vero_senza_parlato(self):
        r = self.manda(ffmpeg("-c:a", "libopus", "ogg"))
        self.assertEqual(r.status_code, 200)
        self.assertIsInstance(r.json()["text"], str)

    def test_richieste_sbagliate(self):
        self.assertEqual(self.manda(b"non sono audio").status_code, 400)
        with mock.patch.object(stt_api, "MAX_BYTES", 10):
            self.assertEqual(self.manda(b"x" * 11).status_code, 413)

    def test_motore_spento(self):
        self.assertEqual(self.chiama("GET", "/v1/models").status_code, 200)
        with mock.patch.object(tiny_stt, "stato", return_value=(False, "manca il modello")):
            self.assertEqual(self.chiama("GET", "/v1/models").status_code, 503)
        with mock.patch.object(tiny_stt, "_trascrivi", side_effect=RuntimeError("rotto")):
            self.assertEqual(self.manda(b"RIFF").status_code, 503)


if __name__ == "__main__":
    unittest.main()
