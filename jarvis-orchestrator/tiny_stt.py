"""TinyASR: la trascrizione che gira sulla CPU, dentro questo processo.

Motore Rust (libtinyasr.so) usato via ctypes, modello INT4 en/es/it/pt: circa
110 MB di RAM e 45 ms per un comando vocale. La libreria e i modelli li compila
e li scarica il Dockerfile in TINYASR_DIR, a un commit fissato.

Sostituisce Parakeet sul GX10 (STT_ENGINE=parakeet per tornare indietro, vedi
config.py). Serve sia i turni vocali (integrations.transcribe_audio) sia le note
vocali di Hermes e Companion (stt_api, formato OpenAI).
"""
import asyncio
import ctypes as C
import io
import json
import logging
import os
import subprocess
import tempfile
import threading
import wave
from concurrent.futures import ThreadPoolExecutor

import numpy as np

import config

logger = logging.getLogger("jarvis.tiny_stt")

SR = 16000
_BEAM = 4
# Stesso livello che i canali vocali danno gia' all'audio degli Atom: i microfoni
# lontani arrivano pianissimo. Ripeterlo su audio gia' alzato non cambia nulla.
_PICCO = 28000.0 / 32768.0
_GUADAGNO_MAX = 20.0


class AudioIlleggibile(ValueError):
    """Il file ricevuto non e' audio che sappiamo aprire: colpa della richiesta."""


_lib = None
_modelli = None
_lingue: tuple = ()
_errore = "non ancora caricato"
_carica_lock = threading.Lock()
# Due corsie: una nota di dieci minuti occupa un thread per piu' di 20 secondi e
# non deve mettere in coda chi sta parlando con casa.
_voce = ThreadPoolExecutor(max_workers=2, thread_name_prefix="stt-voce")
_note = ThreadPoolExecutor(max_workers=2, thread_name_prefix="stt-note")


def _apri_libreria(path: str):
    lib = C.CDLL(path)
    p, s, n = C.c_void_p, C.c_char_p, C.c_size_t
    for nome, ritorno, argomenti in (
        ("tinyasr_load_file", p, [s, s, s, n]),
        ("tinyasr_lang_count", C.c_uint32, [p]),
        ("tinyasr_lang", s, [p, C.c_uint32]),
        ("tinyasr_file_new", p, [p, s, C.c_uint32, s, n]),
        ("tinyasr_file_push", None, [p, C.POINTER(C.c_float), n]),
        ("tinyasr_file_finish", None, [p]),
        ("tinyasr_file_next", s, [p]),
        ("tinyasr_file_free", None, [p]),
    ):
        f = getattr(lib, nome)
        f.restype, f.argtypes = ritorno, argomenti
    return lib


def carica() -> None:
    """Carica libreria e modelli (una volta sola). RuntimeError col motivo se non va."""
    global _lib, _modelli, _lingue, _errore
    with _carica_lock:
        if _modelli:
            return
        d = config.TINYASR_DIR
        err = C.create_string_buffer(512)
        try:
            lib = _apri_libreria(os.path.join(d, "libtinyasr.so"))
            m = lib.tinyasr_load_file(os.path.join(d, "en-es-it-pt.tzf").encode(),
                                      os.path.join(d, "silero_vad.onnx").encode(), err, len(err))
        except (OSError, AttributeError) as e:
            _errore = str(e)
            raise RuntimeError(f"TinyASR: {e}") from e
        if not m:
            _errore = err.value.decode("utf-8", "replace") or "modello non caricato"
            raise RuntimeError(f"TinyASR: {_errore}")
        _lingue = tuple(lib.tinyasr_lang(m, i).decode() for i in range(lib.tinyasr_lang_count(m)))
        _lib, _modelli, _errore = lib, m, ""
        logger.info(f"TinyASR pronto (lingue: {', '.join(_lingue)})")


def stato() -> tuple[bool, str]:
    """(pronto, motivo se non lo e')."""
    return bool(_modelli), _errore


def lingua(richiesta: str | None) -> str:
    """TinyASR vuole UNA lingua: quella chiesta se il modello la conosce, se no
    quella di casa. "it-IT" vale "it"."""
    codice = (richiesta or "").strip().lower().replace("_", "-").split("-")[0]
    return codice if codice in _lingue else config.STT_LANGUAGE


def _wav_diretto(audio: bytes):
    """I WAV 16 kHz mono 16 bit dei canali vocali, senza passare da ffmpeg."""
    if audio[:4] != b"RIFF":
        return None
    try:
        with wave.open(io.BytesIO(audio)) as w:
            if (w.getframerate(), w.getnchannels(), w.getsampwidth()) != (SR, 1, 2):
                return None
            raw = w.readframes(w.getnframes())
    except (wave.Error, EOFError):
        return None
    return np.frombuffer(raw[:len(raw) // 2 * 2], np.int16).astype(np.float32) / 32768.0


def decodifica(audio: bytes) -> np.ndarray:
    """Qualunque formato (ogg, m4a, mp3, webm...) -> mono 16 kHz float."""
    pcm = _wav_diretto(audio)
    if pcm is not None:
        return pcm
    # Su file e non via pipe: gli m4a dei telefoni hanno l'indice in fondo.
    with tempfile.NamedTemporaryFile(prefix="stt-") as f:
        f.write(audio)
        f.flush()
        try:
            r = subprocess.run(
                ["ffmpeg", "-nostdin", "-v", "error", "-protocol_whitelist", "file",
                 "-i", f.name, "-vn", "-ar", str(SR), "-ac", "1", "-f", "s16le", "pipe:1"],
                capture_output=True, timeout=60)
        except subprocess.TimeoutExpired as e:
            raise AudioIlleggibile("conversione dell'audio troppo lenta") from e
    if r.returncode != 0:
        motivo = r.stderr.decode("utf-8", "replace").strip().splitlines()
        raise AudioIlleggibile(motivo[-1][:200] if motivo else "formato audio non riconosciuto")
    return np.frombuffer(r.stdout[:len(r.stdout) // 2 * 2], np.int16).astype(np.float32) / 32768.0


def _trascrivi(audio: bytes, lang: str | None) -> dict:
    carica()
    pcm = decodifica(audio)
    durata = round(len(pcm) / SR, 2)
    picco = float(np.abs(pcm).max()) if len(pcm) else 0.0
    if picco == 0.0:
        return {"text": "", "words": [], "duration": durata, "language": lingua(lang)}
    pcm = np.ascontiguousarray(np.clip(pcm * min(_PICCO / picco, _GUADAGNO_MAX), -1.0, 1.0), np.float32)
    codice = lingua(lang)
    err = C.create_string_buffer(512)
    f = _lib.tinyasr_file_new(_modelli, codice.encode(), _BEAM, err, len(err))
    if not f:
        raise RuntimeError("TinyASR: " + err.value.decode("utf-8", "replace"))
    parole = []
    try:
        _lib.tinyasr_file_push(f, pcm.ctypes.data_as(C.POINTER(C.c_float)), len(pcm))
        _lib.tinyasr_file_finish(f)
        while (pezzo := _lib.tinyasr_file_next(f)) is not None:
            parole += [w for w in json.loads(pezzo) if w["text"].strip()]
    finally:
        _lib.tinyasr_file_free(f)
    return {"text": " ".join(w["text"].strip() for w in parole), "words": parole,
            "duration": durata, "language": codice}


async def trascrivi(audio: bytes, lang: str | None = None, *, nota: bool = False) -> dict:
    """{"text", "words", "duration", "language"}. ctypes rilascia il GIL: il
    server continua a rispondere mentre il motore lavora."""
    return await asyncio.get_running_loop().run_in_executor(
        _note if nota else _voce, _trascrivi, audio, lang)
