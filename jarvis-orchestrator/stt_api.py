"""Trascrizione in formato OpenAI per chi sta fuori da questo processo.

La usano le note vocali di Hermes (tutti i profili) e del ponte Telegram di
Companion, che prima chiamavano Parakeet sul GX10. Senza autenticazione come
quello: si raggiunge solo dalla tailnet (dall'esterno nginx espone il solo
webhook di Telegram).
"""
import logging
import time

from fastapi import APIRouter, File, Form, HTTPException, UploadFile
from fastapi.responses import JSONResponse, PlainTextResponse

import tiny_stt

logger = logging.getLogger("jarvis.stt_api")
router = APIRouter(prefix="/v1", tags=["stt"])

MAX_BYTES = 50 * 1024 * 1024


@router.get("/models")
async def models():
    """Elenco modelli; 503 se TinyASR non e' caricato (lo usa la pagina admin)."""
    pronto, motivo = tiny_stt.stato()
    if not pronto:
        return JSONResponse(status_code=503, content={"error": motivo})
    return {"object": "list", "data": [{"id": "tinyasr", "object": "model", "owned_by": "local"}]}


@router.post("/audio/transcriptions")
async def transcriptions(
    file: UploadFile = File(...),
    model: str = Form("tinyasr"),        # accettato e ignorato: il modello e' uno
    language: str = Form(None),
    response_format: str = Form("json"),
):
    audio = await file.read(MAX_BYTES + 1)
    if len(audio) > MAX_BYTES:
        raise HTTPException(413, "file audio troppo grande")
    if not audio:
        raise HTTPException(400, "file audio vuoto")
    t0 = time.monotonic()
    try:
        r = await tiny_stt.trascrivi(audio, language, nota=True)
    except tiny_stt.AudioIlleggibile as e:
        raise HTTPException(400, f"audio illeggibile: {e}")
    except RuntimeError as e:
        logger.error(f"Trascrizione fallita: {e}")
        raise HTTPException(503, str(e))
    # Durata e tempo, mai il testo: sono messaggi privati.
    logger.info(f"Nota vocale di {r['duration']:.1f}s trascritta in {time.monotonic() - t0:.2f}s "
                f"({len(r['words'])} parole, {r['language']})")
    if response_format == "text":
        return PlainTextResponse(r["text"])
    if response_format == "verbose_json":
        return {
            "task": "transcribe", "language": r["language"], "duration": r["duration"], "text": r["text"],
            "words": [{"word": w["text"].strip(), "start": w["start"], "end": w["end"]} for w in r["words"]],
            "segments": [{"id": 0, "start": 0.0, "end": r["duration"], "text": r["text"]}],
        }
    return {"text": r["text"]}
