import aiohttp
import asyncio
import json
import logging
import re
import sys
import time
from dataclasses import dataclass, replace
from typing import Dict, List, Tuple, Optional, Any

import config
import tiny_stt
import voice_corpus
from database import log_event, get_default_location_id

logger = logging.getLogger("JARVIS_INTEGRATIONS")


# ===========================================================================
# HOME ASSISTANT - Multi-Location Support
# ===========================================================================
# La gestione delle connessioni HA è ora in multi_ha.py
# Qui manteniamo solo i wrapper per compatibilità

from multi_ha import multi_ha


async def call_hass_service(location_id: str, domain: str, service: str, service_data: dict) -> Tuple[bool, str]:
    """
    Wrapper principale per chiamate HA con supporto multi-location.

    Args:
        location_id: ID della location (es: "wagmi", "albani")
        domain: Dominio HA (es: "light", "switch")
        service: Servizio da chiamare (es: "turn_on", "turn_off")
        service_data: Dati del servizio (es: {"entity_id": "light.salotto"})
    """
    return await multi_ha.call_service(location_id, domain, service, service_data)


async def call_hass_service_bulk(
    location_id: str, domain: str, service: str,
    entity_ids: List[str], service_data: dict = None
) -> Tuple[bool, str]:
    """
    Wrapper per chiamate bulk HA — esegue un servizio su multiple entity in una singola chiamata.

    Args:
        location_id: ID della location
        domain: Dominio HA (es: "light")
        service: Servizio (es: "turn_off")
        entity_ids: Lista di entity_id su cui eseguire
        service_data: Parametri aggiuntivi opzionali
    """
    return await multi_ha.call_service_bulk(location_id, domain, service, entity_ids, service_data)


async def get_hass_states_bulk(
    location_id: str, entity_ids: List[str] = None
) -> Dict[str, dict]:
    """
    Wrapper per fetch bulk degli stati HA — un'unica chiamata GET /api/states.

    Args:
        location_id: ID della location
        entity_ids: Lista opzionale di entity_id da filtrare
    """
    return await multi_ha.get_states_bulk(location_id, entity_ids)


async def call_hass_service_by_name(
    location_id: str,
    domain: str,
    service: str,
    friendly_name: str,
    room: str = None,
    extra_data: dict = None
) -> Tuple[bool, str]:
    """
    Chiama un servizio HA risolvendo automaticamente friendly_name → entity_id.

    Questo è il metodo preferito per l'orchestratore: riceve il friendly name
    da Qwen e lo traduce nell'entity_id reale prima di chiamare HA.

    Args:
        location_id: ID della location
        domain: Dominio HA (light, switch, media_player, etc.)
        service: Servizio (turn_on, turn_off, etc.)
        friendly_name: Nome friendly del dispositivo (es: "Luce Soggiorno", "Echo Camera")
        room: Stanza opzionale per disambiguare
        extra_data: Dati aggiuntivi per il servizio (brightness, color, etc.)

    Returns:
        Tuple[success, message]

    Example:
        # Qwen output: {"device": "Echo Camera", "room": "Camera", "action": "speak"}
        await call_hass_service_by_name(
            "wagmi", "notify", "alexa_media",
            friendly_name="Echo Camera",
            room="Camera",
            extra_data={"message": "Ciao Marco"}
        )
        # Internamente risolve a: media_player.alexa_media_radiosveglia
    """
    from database import resolve_entity_id

    # Risolvi entity_id dal friendly name
    entity_id = resolve_entity_id(
        location_id=location_id,
        friendly_name=friendly_name,
        entity_type=domain,
        room=room
    )

    if not entity_id:
        # Fallback: prova a costruire entity_id dal nome
        # es: "Luce Soggiorno" → light.luce_soggiorno
        entity_id = f"{domain}.{friendly_name.lower().replace(' ', '_')}"
        logger.warning(f"Entity '{friendly_name}' not found in DB, using fallback: {entity_id}")

    # Costruisci service_data
    service_data = {"entity_id": entity_id}
    if extra_data:
        service_data.update(extra_data)

    logger.debug(f"Resolved '{friendly_name}' → {entity_id}")
    return await call_hass_service(location_id, domain, service, service_data)


def resolve_device_to_entity_id(
    location_id: str,
    device_name: str,
    entity_type: str = None,
    room: str = None
) -> Optional[str]:
    """
    Risolve un nome device (friendly) in entity_id.
    Funzione sincrona per uso in contesti non-async.

    Args:
        location_id: ID location
        device_name: Nome friendly (es: "TV Soggiorno", "Echo Camera")
        entity_type: Tipo entità opzionale (media_player, light, etc.)
        room: Stanza opzionale

    Returns:
        entity_id o None
    """
    from database import resolve_entity_id
    return resolve_entity_id(location_id, device_name, entity_type, room)


# ===========================================================================
# TEXT-TO-SPEECH (via Home Assistant / Alexa)
# ===========================================================================

# Speakers muted by speaker_stop (triple-tap). Maps entity_id → original_volume.
# speak() checks this and unmutes before sending TTS.
_stop_muted_speakers: Dict[str, float] = {}


async def mute_speaker_for_stop(location_id: str, entity_id: str):
    """Mute a speaker via triple-tap stop. Records original volume for restore."""
    original_volume = 0.5
    try:
        states = await get_hass_states_bulk(location_id, [entity_id])
        if states and entity_id in states:
            original_volume = states[entity_id].get("attributes", {}).get("volume_level", 0.5)
    except Exception:
        pass
    _stop_muted_speakers[entity_id] = original_volume
    # Mute via volume_mute (hardware) + volume=0 (belt & suspenders)
    await call_hass_service(location_id, "media_player", "volume_mute",
        {"entity_id": entity_id, "is_volume_muted": True})
    await call_hass_service(location_id, "media_player", "volume_set",
        {"entity_id": entity_id, "volume_level": 0})
    logger.info(f"🛑 mute_speaker_for_stop: {entity_id} muted (was vol={original_volume})")


async def unmute_speaker_from_stop(location_id: str, entity_id: str):
    """Unmute a speaker that was muted by triple-tap stop."""
    original_volume = _stop_muted_speakers.pop(entity_id, None)
    if original_volume is not None:
        await call_hass_service(location_id, "media_player", "volume_mute",
            {"entity_id": entity_id, "is_volume_muted": False})
        await call_hass_service(location_id, "media_player", "volume_set",
            {"entity_id": entity_id, "volume_level": original_volume})
        logger.info(f"🔊 unmute_speaker_from_stop: {entity_id} restored to vol={original_volume}")


async def _redirect_to_live_session(text: str, media_player_id: Optional[str],
                                    location_id: Optional[str], urgent: bool) -> bool:
    """Speaker mutato da una sessione live sull'hub (live_room_mute): l'annuncio va al peer
    della sessione e lo legge Gemini (design-voice-live-hub.md 19.12 D6), invece di finire
    su un Echo muto. Solo con l'orchestrator caricato (main:app). True = consegnato li'."""
    _main = sys.modules.get("main")
    if _main is None or not text or not media_player_id:
        return False
    try:
        return bool(await _main.redirect_speak_to_live_session(text, media_player_id, location_id,
                                                               urgent=urgent))
    except Exception as e:
        logger.warning(f"speak: inoltro alla sessione live fallito ({e}), uso lo speaker")
        return False


async def speak(text: str, media_player_id: str, location_id: str = None,
                urgent: bool = False, announce: bool = False) -> Tuple[bool, str]:
    """
    Utilizza l'integrazione Alexa Media Player per il TTS.

    Args:
        text: Testo da pronunciare
        media_player_id: Entity ID del media player Alexa/Echo.
        location_id: ID della location HA (None = default da DB)
        urgent: annuncio urgente (allarme, timer): se lo speaker e' mutato da una sessione
                live sull'hub, Gemini interrompe quello che sta dicendo per darlo.
        announce: annuncio non urgente (tool tts di Hermes, benvenuto): con lo speaker mutato
                da una sessione hub lo legge Gemini. Senza announce ne' urgent (risposte dei
                turni classici, chunk in streaming) il testo va allo speaker come oggi: non deve
                entrare nella sessione di un'altra persona ne' far aspettare al post-TTS un
                audio che non parte (D6 vale per annunci e allarmi).
    """
    location_id = location_id or get_default_location_id()
    # Se non sembra un entity_id valido, prova a risolverlo
    if media_player_id and not media_player_id.startswith("media_player."):
        resolved_id = resolve_device_to_entity_id(
            location_id=location_id,
            device_name=media_player_id,
            entity_type="media_player"
        )
        if resolved_id:
            logger.debug(f"Resolved speaker '{media_player_id}' → {resolved_id}")
            media_player_id = resolved_id
        else:
            # Fallback: costruisci entity_id dal nome
            media_player_id = f"media_player.{media_player_id.lower().replace(' ', '_')}"
            logger.warning(f"Speaker not found in DB, using fallback: {media_player_id}")

    # Annuncio o allarme su uno speaker mutato da una sessione live sull'hub: lo legge Gemini
    if (urgent or announce) and await _redirect_to_live_session(text, media_player_id, location_id, urgent):
        return True, "live_session"

    # Auto-unmute if speaker was muted by triple-tap stop
    if media_player_id in _stop_muted_speakers:
        await unmute_speaker_from_stop(location_id, media_player_id)

    service_data = {
        "target": media_player_id,
        "data": {"type": "tts"},
        "message": text
    }
    return await call_hass_service(location_id, "notify", "alexa_media", service_data)


async def play_sound(sound_id: str, media_player_id: str, location_id: str = None) -> Tuple[bool, str]:
    """
    Riproduce un suono dalla Alexa Skills Kit Sound Library.

    Args:
        sound_id: ID del suono dalla libreria Alexa
        media_player_id: Entity ID del media player Alexa/Echo (o friendly name)
        location_id: ID della location HA (None = default da DB)
    """
    location_id = location_id or get_default_location_id()
    if not sound_id:
        return True, "No sound configured"

    # Se non sembra un entity_id valido, prova a risolverlo
    if media_player_id and not media_player_id.startswith("media_player."):
        resolved_id = resolve_device_to_entity_id(
            location_id=location_id,
            device_name=media_player_id,
            entity_type="media_player"
        )
        if resolved_id:
            media_player_id = resolved_id
        else:
            media_player_id = f"media_player.{media_player_id.lower().replace(' ', '_')}"

    # Costruisce URL soundbank - la maggior parte dei suoni UI sono in ui/gameshow/
    # ma supportiamo anche path completi se specificati
    if "/" in sound_id:
        # Path completo fornito (es: bells/bells_02)
        sound_path = sound_id
    else:
        # Solo ID fornito, assume ui/gameshow/
        sound_path = f"ui/gameshow/{sound_id}"

    ssml = f'<speak><audio src="soundbank://soundlibrary/{sound_path}"/></speak>'

    service_data = {
        "target": media_player_id,
        "data": {"type": "tts"},
        "message": ssml
    }
    return await call_hass_service(location_id, "notify", "alexa_media", service_data)


def get_sound_id(sound_type: str) -> str:
    """
    Recupera l'ID del suono dal database per il tipo specificato.

    Args:
        sound_type: "positive", "neutral", o "negative"

    Returns:
        ID del suono dalla Sound Library
    """
    from database import get_global_preference

    defaults = {
        "positive": config.SOUND_POSITIVE_DEFAULT,
        "neutral": config.SOUND_NEUTRAL_DEFAULT,
        "negative": config.SOUND_NEGATIVE_DEFAULT
    }

    return get_global_preference(f"sound_{sound_type}", defaults.get(sound_type, ""))


async def play_feedback_sound(sound_type: str, media_player_id: str, location_id: str = None) -> Tuple[bool, str]:
    """Riproduce un suono di feedback (positivo/neutrale/negativo)."""
    location_id = location_id or get_default_location_id()
    sound_id = get_sound_id(sound_type)
    return await play_sound(sound_id, media_player_id, location_id)


async def speak_with_sound(text: str, media_player_id: str, sound_type: str = None, location_id: str = None,
                           announce: bool = False, urgent: bool = False) -> Tuple[bool, str]:
    """Riproduce un suono introduttivo e poi parla. announce/urgent: come in speak()."""
    location_id = location_id or get_default_location_id()
    if sound_type and (announce or urgent):
        # Il ramo col suono non passa da speak(): stesso inoltro alla sessione hub
        target = media_player_id
        if target and not target.startswith("media_player."):
            target = resolve_device_to_entity_id(location_id=location_id, device_name=target,
                                                 entity_type="media_player") or target
        if await _redirect_to_live_session(text, target, location_id, urgent):
            return True, "live_session"
    if sound_type:
        sound_id = get_sound_id(sound_type)
        if sound_id:
            # Combina suono + testo in un unico messaggio SSML
            if "/" in sound_id:
                sound_path = sound_id
            else:
                sound_path = f"ui/gameshow/{sound_id}"

            ssml = f'<speak><audio src="soundbank://soundlibrary/{sound_path}"/>{text}</speak>'
            service_data = {
                "target": media_player_id,
                "data": {"type": "tts"},
                "message": ssml
            }
            return await call_hass_service(location_id, "notify", "alexa_media", service_data)

    # Nessun suono, solo TTS
    return await speak(text, media_player_id, location_id, urgent=urgent, announce=announce)


async def quick_feedback(success: bool, media_player_id: str, error_msg: str = None, location_id: str = None) -> Tuple[bool, str]:
    """
    Feedback audio rapido per comandi HA (stile Alexa).
    - Successo: suono positivo breve
    - Errore: suono negativo + messaggio vocale con l'errore
    """
    location_id = location_id or get_default_location_id()
    if success:
        return await play_feedback_sound("positive", media_player_id, location_id)
    else:
        # Per errori: suono negativo + messaggio descrittivo
        error_text = f"Non riesco: {error_msg}" if error_msg else "C'è stato un problema"
        return await speak_with_sound(error_text, media_player_id, "negative", location_id)


# ===========================================================================
# TELEGRAM (JARVIS Approval Bot)
# ===========================================================================
# The main Telegram webhook is handled by AI Agent.
# These functions use the JARVIS Approval Bot for:
# - L3 critical action confirmations
# - System notifications and alerts
# - Photo/image delivery

def _approval_bot_api_url() -> str:
    """Costruisce la base URL per il JARVIS Approval Bot."""
    return f"https://api.telegram.org/bot{config.JARVIS_APPROVAL_BOT_TOKEN}"


async def send_telegram(text: str, parse_mode: str = "Markdown") -> Optional[dict]:
    """
    Invia un messaggio su Telegram tramite il JARVIS Approval Bot.
    Restituisce il JSON della risposta (per catturare message_id).
    """
    if not config.JARVIS_APPROVAL_BOT_TOKEN or not config.JARVIS_APPROVAL_CHAT_ID:
        logger.error("JARVIS Approval Bot not configured (missing token or chat_id)")
        return None

    url = f"{_approval_bot_api_url()}/sendMessage"
    payload = {
        "chat_id": config.JARVIS_APPROVAL_CHAT_ID,
        "text": text,
        "parse_mode": parse_mode
    }

    try:
        async with aiohttp.ClientSession() as session:
            async with session.post(url, json=payload, timeout=config.TIMEOUTS["telegram"]) as resp:
                if resp.status == 200:
                    return await resp.json()
                body = await resp.text()
                logger.error(f"Send Telegram Error: {resp.status} — {body}")
                # Retry senza parse_mode se Markdown ha causato errore 400
                if resp.status == 400 and parse_mode:
                    logger.info("Retrying Telegram send without parse_mode")
                    payload.pop("parse_mode", None)
                    async with session.post(url, json=payload, timeout=config.TIMEOUTS["telegram"]) as resp2:
                        if resp2.status == 200:
                            return await resp2.json()
                        logger.error(f"Send Telegram retry failed: {resp2.status}")
                return None
    except Exception as e:
        logger.error(f"Send Telegram Exception: {e}")
        return None


async def edit_telegram(message_id: int, text: str, parse_mode: str = "Markdown") -> bool:
    """Modifica un messaggio esistente su Telegram tramite il JARVIS Approval Bot."""
    if not config.JARVIS_APPROVAL_BOT_TOKEN or not config.JARVIS_APPROVAL_CHAT_ID:
        logger.error("JARVIS Approval Bot not configured (missing token or chat_id)")
        return False

    url = f"{_approval_bot_api_url()}/editMessageText"
    payload = {
        "chat_id": config.JARVIS_APPROVAL_CHAT_ID,
        "message_id": message_id,
        "text": text,
        "parse_mode": parse_mode
    }

    try:
        async with aiohttp.ClientSession() as session:
            async with session.post(url, json=payload, timeout=config.TIMEOUTS["telegram"]) as resp:
                return resp.status == 200
    except Exception as e:
        logger.error(f"Edit Telegram Exception: {e}")
        return False


async def send_telegram_approval(text: str, action_id: str) -> bool:
    """
    Invia un messaggio con pulsanti Inline per approvazione L3 critical actions.
    Usa il JARVIS Approval Bot (separato dal Telegram webhook di AI Agent).
    """
    if not config.JARVIS_APPROVAL_BOT_TOKEN or not config.JARVIS_APPROVAL_CHAT_ID:
        logger.error("JARVIS Approval Bot not configured (missing token or chat_id)")
        return False

    url = f"{_approval_bot_api_url()}/sendMessage"
    payload = {
        "chat_id": config.JARVIS_APPROVAL_CHAT_ID,
        "text": f"\U0001f6e1\ufe0f *JARVIS SECURITY CHECK*\n\n{text}",
        "parse_mode": "Markdown",
        "reply_markup": {
            "inline_keyboard": [[
                {"text": "\u2705 Esegui", "callback_data": f"confirm_{action_id}"},
                {"text": "\u274c Blocca", "callback_data": f"reject_{action_id}"}
            ]]
        }
    }

    try:
        async with aiohttp.ClientSession() as session:
            async with session.post(url, json=payload, timeout=config.TIMEOUTS["telegram"]) as resp:
                return resp.status == 200
    except Exception as e:
        logger.error(f"Telegram Approval Exception: {e}")
        return False


async def send_exec_approval(approval_id: str, command: str, cwd: str = "", agent: str = "") -> bool:
    """
    Invia un messaggio con pulsanti Inline per approvazione exec AI Agent.
    3 bottoni: Allow Once, Allow Always, Deny.
    """
    if not config.JARVIS_APPROVAL_BOT_TOKEN or not config.JARVIS_APPROVAL_CHAT_ID:
        logger.error("JARVIS Approval Bot not configured (missing token or chat_id)")
        return False

    # Tronca comando se troppo lungo per callback_data (max 64 bytes)
    slug = approval_id[:8] if len(approval_id) > 8 else approval_id
    display_cmd = command if len(command) <= 200 else command[:200] + "..."

    text = (
        f"\U0001f510 *EXEC APPROVAL*\n\n"
        f"`{display_cmd}`\n"
    )
    if cwd:
        text += f"\n\U0001f4c2 `{cwd}`"
    if agent:
        text += f"\n\U0001f916 Agent: {agent}"

    url = f"{_approval_bot_api_url()}/sendMessage"
    payload = {
        "chat_id": config.JARVIS_APPROVAL_CHAT_ID,
        "text": text,
        "parse_mode": "Markdown",
        "reply_markup": {
            "inline_keyboard": [[
                {"text": "\u2705 Once", "callback_data": f"execonce_{slug}"},
                {"text": "\U0001f513 Always", "callback_data": f"execalways_{slug}"},
                {"text": "\u274c Deny", "callback_data": f"execdeny_{slug}"}
            ]]
        }
    }

    try:
        async with aiohttp.ClientSession() as session:
            async with session.post(url, json=payload, timeout=config.TIMEOUTS["telegram"]) as resp:
                if resp.status == 200:
                    logger.info(f"Exec approval sent for {slug}: {command[:50]}")
                    return True
                else:
                    error = await resp.text()
                    logger.error(f"Exec approval send error: {resp.status} - {error}")
                    return False
    except Exception as e:
        logger.error(f"Exec Approval Exception: {e}")
        return False


# ===========================================================================
# AUDIO PREPROCESSING (RNNoise)
# ===========================================================================

async def denoise_audio(audio_bytes: bytes) -> bytes:
    """
    Applica noise reduction all'audio chiamando il servizio audiofront (GB10),
    endpoint /v1/audio/enhance (DeepFilterNet3).

    Contratto INVARIATO rispetto alla vecchia implementazione RNNoise-locale:
    input PCM int16 16kHz mono raw bytes, output PCM int16 16kHz mono raw bytes.
    Fallback graceful all'audio originale se la chiamata fallisce per qualsiasi
    motivo (rete, servizio giù, formato inatteso) — stesso pattern difensivo
    di prima, cosi' un guasto del servizio audio non rompe mai la pipeline vocale.

    Sostituisce la precedente implementazione locale basata su pyrnnoise
    (RNNoise, 2017, ~85k parametri) con DeepFilterNet3 (rete neurale, qualita'
    nettamente superiore), servito centralmente sul GB10 e riusato anche da
    Hermes Agent — vedi /opt/jarvis/jarvis/jarvis-orchestrator/config.py:AUDIOFRONT_ENHANCE_URL.
    """
    if not config.AUDIOFRONT_ENHANCE_URL:
        return audio_bytes
    try:
        import io
        import wave
        import numpy as np
        import aiohttp
        from scipy.signal import resample_poly

        from config import AUDIOFRONT_ENHANCE_URL, AUDIOFRONT_TIMEOUT_S

        # Impacchetta i raw PCM 16kHz mono in un WAV in memoria (il servizio
        # audiofront accetta upload multipart, non raw PCM).
        wav_buf = io.BytesIO()
        with wave.open(wav_buf, "wb") as wf:
            wf.setnchannels(1)
            wf.setsampwidth(2)  # int16
            wf.setframerate(16000)
            wf.writeframes(audio_bytes)
        wav_buf.seek(0)

        timeout = aiohttp.ClientTimeout(total=AUDIOFRONT_TIMEOUT_S)
        async with aiohttp.ClientSession(timeout=timeout) as session:
            form = aiohttp.FormData()
            form.add_field("file", wav_buf, filename="audio.wav", content_type="audio/wav")
            async with session.post(AUDIOFRONT_ENHANCE_URL, data=form) as resp:
                if resp.status != 200:
                    body = await resp.text()
                    logger.warning(f"audiofront enhance HTTP {resp.status}: {body[:200]}, returning original audio")
                    return audio_bytes
                enhanced_wav_bytes = await resp.read()

        # Il servizio ritorna WAV 48kHz mono (frequenza nativa DeepFilterNet3) —
        # estrai i PCM e riporta a 16kHz per il resto della pipeline.
        with wave.open(io.BytesIO(enhanced_wav_bytes), "rb") as wf:
            enhanced_sr = wf.getframerate()
            n_frames = wf.getnframes()
            raw = wf.readframes(n_frames)

        enhanced_int16 = np.frombuffer(raw, dtype=np.int16).astype(np.float64) / 32768.0

        if enhanced_sr != 16000:
            # resample_poly vuole rapporti interi; per 48000->16000 e' up=1,down=3.
            from math import gcd
            g = gcd(enhanced_sr, 16000)
            up, down = 16000 // g, enhanced_sr // g
            enhanced_16k = resample_poly(enhanced_int16, up=up, down=down)
        else:
            enhanced_16k = enhanced_int16

        # Allinea la lunghezza all'originale (stesso pattern difensivo della
        # vecchia implementazione RNNoise).
        orig_len = len(audio_bytes) // 2
        if len(enhanced_16k) > orig_len:
            enhanced_16k = enhanced_16k[:orig_len]
        elif len(enhanced_16k) < orig_len:
            enhanced_16k = np.pad(enhanced_16k, (0, orig_len - len(enhanced_16k)))

        result = (enhanced_16k * 32767.0).clip(-32768, 32767).astype(np.int16)
        logger.info(f"DeepFilterNet3 (audiofront) denoised {len(audio_bytes)} bytes of audio")
        return result.tobytes()

    except Exception as e:
        logger.error(f"Denoise error (audiofront): {e}, returning original audio")
        return audio_bytes


# ===========================================================================
# SPEECH-TO-TEXT (faster-whisper locale o Groq API)
# ===========================================================================

def _clean_stt_text(text: str) -> str:
    """
    Pulizia leggera dell'output Whisper: rimuove punteggiatura spuria
    che Whisper può inserire copiando lo stile del initial_prompt.
    Es. "accendi, luce, box" → "accendi luce box"
    NON tocca apostrofi (l'ingresso) né trattini composti (Strip Led).
    """
    if not text:
        return text
    # Rimuove virgole e punti e virgola isolati tra parole
    # (mantiene quelli in numeri tipo "3.14" o "1,5")
    cleaned = re.sub(r'(?<=[a-zA-ZàèéìòùÀÈÉÌÒÙ])\s*[,;]\s*(?=[a-zA-ZàèéìòùÀÈÉÌÒÙ])', ' ', text)
    # Rimuove trattini em/en usati come separatori di lista (— / –)
    cleaned = re.sub(r'\s*[—–]\s*', ' ', cleaned)
    # Rimuove prefissi tipo "1/" "2/" che Whisper può copiare dal prompt
    cleaned = re.sub(r'\b\d+[/\\]\s*', '', cleaned)
    # Collassa spazi multipli
    cleaned = re.sub(r'\s{2,}', ' ', cleaned).strip()
    if cleaned != text:
        logger.debug(f"STT cleanup: '{text}' → '{cleaned}'")
    return cleaned


# Esito di una trascrizione. Prima era una stringa, e vuota voleva dire tanto
# "l'utente non ha detto niente" quanto "il server STT e' caduto": il chiamante
# non poteva scegliere cosa dire, e sul canale voce il device restava appeso
# (26/09: "Transcribe exception: Server disconnected" → "no speech detected" →
# nessuna risposta, il watch si disconnette 37 s dopo).
STT_OK = "ok"
STT_NO_SPEECH = "no_speech"            # il servizio ha risposto: nessuna parola
STT_WRONG_LANGUAGE = "wrong_language"  # trascritto in un'altra scrittura (IT→RU)
STT_UNAVAILABLE = "unavailable"        # trasporto o servizio: non sappiamo cosa ha detto


@dataclass(frozen=True)
class SttResult:
    status: str
    text: str = ""
    detail: str = ""        # il motivo, per i log: "Server disconnected", "HTTP 503"…
    retryable: bool = False
    # Segmenti della diarizzazione cosi' come li manda audiofront. Oggi NESSUNA
    # logica li usa: finiscono solo nel banco di prova (voice_corpus), per
    # misurare quante volte nei comandi parla piu' di una persona.
    segments: Optional[list] = None

    @property
    def ok(self) -> bool:
        return self.status == STT_OK


# 5xx di passaggio: il servizio c'e' ma non ce la fa adesso. Un 4xx invece e'
# la richiesta a essere sbagliata, e ripeterla identica non serve.
_STT_RETRYABLE_HTTP = {502, 503, 504}


def _is_wrong_script(text: str) -> bool:
    """Con lingua forzata "it", un transcript in cirillico e' spazzatura certa
    (Parakeet scambia IT→RU sugli audio corti): meglio "ripeti" che eseguirlo."""
    if not text or not str(config.STT_PARAKEET_LANGUAGE or "").startswith("it"):
        return False
    cyr = sum(1 for ch in text if "Ѐ" <= ch <= "ӿ")
    return cyr > max(2, len(text) * 0.3)


async def transcribe_audio(audio_bytes: bytes) -> SttResult:
    """
    Trascrive l'audio e dice anche PERCHE' non c'e' testo, quando non c'e'.

    Backend: STT locale (TinyASR in questo processo, o un servizio HTTP: vedi
    STT_ENGINE), oppure Groq se AI_BACKEND="api". Con la STT via HTTP un guasto di
    trasporto viene ritentato una volta; se c'e' GROQ_API_KEY, Groq e' l'ultimo
    ripiego, su un dominio di guasto diverso.
    """
    if audio_bytes[:4] != b'RIFF':
        audio_bytes = _wrap_pcm_as_wav(audio_bytes)
    t0 = time.monotonic()

    if config.AI_BACKEND == "api" and config.GROQ_API_KEY:
        res = await _stt_groq(audio_bytes)
        if res.status == STT_UNAVAILABLE:
            logger.warning(f"STT Groq non disponibile ({res.detail}) → provo la STT locale")
            res = await _stt_local_with_retry(audio_bytes)
    else:
        res = await _stt_local_with_retry(audio_bytes)
        if res.status == STT_WRONG_LANGUAGE and config.GROQ_API_KEY:
            # Parakeet-TDT v3 non lascia forzare la lingua: ritrascrivi lo STESSO
            # audio con whisper (language=it vero) e salva il turno.
            logger.info("STT rescue: ritrascrivo via Groq whisper (language=it)")
            g = await _stt_groq(audio_bytes)
            if g.ok:
                res = g
        elif res.status == STT_UNAVAILABLE and config.GROQ_API_KEY:
            logger.warning(f"STT locale non disponibile ({res.detail}) → ripiego su Groq")
            g = await _stt_groq(audio_bytes)
            if g.status != STT_UNAVAILABLE:
                res = g

    if res.text:
        res = replace(res, text=_clean_stt_text(res.text))
        if not res.text:
            res = replace(res, status=STT_NO_SPEECH)
    voice_corpus.note_stt(res, (time.monotonic() - t0) * 1000)
    return res


async def _stt_local_with_retry(wav: bytes) -> SttResult:
    res = await _stt_local(wav)
    if res.status == STT_UNAVAILABLE and res.retryable and config.STT_RETRY_ENABLED:
        logger.warning(f"STT ({config.STT_ENGINE}) non disponibile: {res.detail} — "
                       f"nuovo tentativo tra {config.STT_RETRY_BACKOFF_S:g}s")
        await asyncio.sleep(config.STT_RETRY_BACKOFF_S)
        res = await _stt_local(wav)
        if res.status == STT_UNAVAILABLE:
            logger.error(f"STT ({config.STT_ENGINE}) non disponibile anche al secondo "
                         f"tentativo: {res.detail}")
    elif res.status == STT_UNAVAILABLE:
        logger.error(f"STT ({config.STT_ENGINE}) non disponibile: {res.detail}")
    return res


async def _stt_tinyasr(wav: bytes) -> SttResult:
    """TinyASR, sulla CPU di questo container."""
    try:
        r = await asyncio.wait_for(tiny_stt.trascrivi(wav, config.STT_LANGUAGE),
                                   timeout=config.TIMEOUTS["stt"])
    except asyncio.TimeoutError:
        return SttResult(STT_UNAVAILABLE, detail=f"nessuna risposta in {config.TIMEOUTS['stt']}s")
    except (RuntimeError, ValueError) as e:
        return SttResult(STT_UNAVAILABLE, detail=str(e))
    return SttResult(STT_OK, text=r["text"]) if r["text"] else SttResult(STT_NO_SPEECH)


async def _stt_local(wav: bytes) -> SttResult:
    """Un tentativo sulla STT locale (TinyASR qui, o Parakeet/Whisper via HTTP)."""
    if config.STT_ENGINE == "tinyasr":
        return await _stt_tinyasr(wav)
    data = aiohttp.FormData()
    data.add_field('file', wav, filename='audio.wav', content_type='audio/wav')
    # Parakeet: auto-detection multilingue, non serve model/language/prompt
    # Whisper: necessita model, language e initial_prompt
    if config.STT_ENGINE != "parakeet":
        data.add_field('model', config.STT_MODEL)
        data.add_field('language', config.STT_LANGUAGE)
        if config.STT_PROMPT:
            data.add_field('initial_prompt', config.STT_PROMPT)
    elif config.STT_PARAKEET_LANGUAGE:
        # Blocca la lingua su Parakeet per evitare misdetection (es. IT→RU)
        data.add_field('language', config.STT_PARAKEET_LANGUAGE)

    timeout = aiohttp.ClientTimeout(total=config.TIMEOUTS["stt"],
                                    sock_connect=config.STT_CONNECT_TIMEOUT_S)
    try:
        async with aiohttp.ClientSession(timeout=timeout) as session:
            async with session.post(config.STT_TRANSCRIBE_URL, data=data) as resp:
                if resp.status != 200:
                    corpo = (await resp.text())[:120]
                    return SttResult(STT_UNAVAILABLE, detail=f"HTTP {resp.status} {corpo}".strip(),
                                     retryable=resp.status in _STT_RETRYABLE_HTTP)
                result = await resp.json()
    # L'ordine conta: in aiohttp 3.9 ServerTimeoutError (connessione) e' ANCHE
    # un asyncio.TimeoutError. Quello di connessione si ritenta; il timeout
    # totale no, ha gia' speso l'intero budget.
    except aiohttp.ServerTimeoutError as e:
        return SttResult(STT_UNAVAILABLE, detail=f"timeout di connessione: {e}", retryable=True)
    except asyncio.TimeoutError:
        return SttResult(STT_UNAVAILABLE, detail=f"nessuna risposta in {config.TIMEOUTS['stt']}s")
    except aiohttp.ClientConnectionError as e:
        # rifiutata, caduta a meta' ("Server disconnected"), reset
        return SttResult(STT_UNAVAILABLE, detail=f"{type(e).__name__}: {e}", retryable=True)
    except (aiohttp.ClientError, ValueError) as e:
        # risposta illeggibile: il servizio c'e' ma sta rispondendo male
        return SttResult(STT_UNAVAILABLE, detail=f"risposta non valida ({type(e).__name__}: {e})")

    text = (result.get("text") or "").strip()
    # Con ?diarize=true audiofront mette i segmenti per parlante in
    # "speaker_segments" (se ci sono anche i segmenti di Parakeet) o in "segments"
    segs = result.get("speaker_segments")
    if segs is None and result.get("text_attribution"):
        segs = result.get("segments")
    if not text:
        return SttResult(STT_NO_SPEECH, segments=segs)
    if _is_wrong_script(text):
        logger.warning(f"STT scartato (script cirillico con lingua=it): {text[:60]!r}")
        return SttResult(STT_WRONG_LANGUAGE, detail=text[:60], segments=segs)
    return SttResult(STT_OK, text=text, segments=segs)


async def send_telegram_photo(
    photo_path: str,
    caption: str = "",
    chat_id: int = None,
    parse_mode: str = "Markdown"
) -> Optional[dict]:
    """
    Invia una foto a Telegram tramite il JARVIS Approval Bot.

    Args:
        photo_path: Path locale del file immagine
        caption: Didascalia opzionale
        chat_id: Chat ID destinatario (default: config.JARVIS_APPROVAL_CHAT_ID)
        parse_mode: Formato parsing ("Markdown" o "HTML")

    Returns:
        JSON della risposta Telegram o None in caso di errore
    """
    import os

    if not config.JARVIS_APPROVAL_BOT_TOKEN:
        logger.error("JARVIS Approval Bot token not configured")
        return None

    url = f"{_approval_bot_api_url()}/sendPhoto"
    target_chat_id = chat_id or config.JARVIS_APPROVAL_CHAT_ID

    if not target_chat_id:
        logger.error("No Telegram chat_id configured")
        return None

    if not os.path.exists(photo_path):
        logger.error(f"Photo file not found: {photo_path}")
        return None

    try:
        async with aiohttp.ClientSession() as session:
            data = aiohttp.FormData()
            data.add_field('chat_id', str(target_chat_id))

            # Leggi e invia il file
            with open(photo_path, 'rb') as photo_file:
                data.add_field('photo', photo_file, filename=os.path.basename(photo_path))

                if caption:
                    data.add_field('caption', caption)
                    data.add_field('parse_mode', parse_mode)

                async with session.post(url, data=data, timeout=config.TIMEOUTS["telegram_photo"]) as resp:
                    if resp.status == 200:
                        result = await resp.json()
                        logger.info(f"Photo sent to Telegram chat {target_chat_id}")
                        return result
                    else:
                        error = await resp.text()
                        logger.error(f"Send Telegram Photo Error: {resp.status} - {error}")
                        return None

    except Exception as e:
        logger.error(f"Send Telegram Photo Exception: {e}")
        return None


def _wrap_pcm_as_wav(pcm_bytes: bytes, sample_rate: int = 16000, channels: int = 1, bits: int = 16) -> bytes:
    """Aggiunge un WAV header a raw PCM int16 bytes."""
    import struct
    data_size = len(pcm_bytes)
    byte_rate = sample_rate * channels * (bits // 8)
    block_align = channels * (bits // 8)
    header = struct.pack(
        '<4sI4s4sIHHIIHH4sI',
        b'RIFF', 36 + data_size, b'WAVE',
        b'fmt ', 16, 1, channels, sample_rate, byte_rate, block_align, bits,
        b'data', data_size
    )
    return header + pcm_bytes


async def _stt_groq(wav: bytes) -> SttResult:
    """
    Un tentativo su Groq (whisper-large-v3-turbo, language=it).

    Non ricade da sola sulla STT locale: prima lo faceva, e la STT locale
    ricadeva su Groq in caso di cirillico — con entrambe in errore le due
    funzioni si chiamavano a vicenda senza fine. L'ordine dei ripieghi lo
    decide transcribe_audio().
    """
    if not config.GROQ_API_KEY:
        return SttResult(STT_UNAVAILABLE, detail="GROQ_API_KEY non configurata")

    data = aiohttp.FormData()
    data.add_field('file', wav, filename='audio.wav', content_type='audio/wav')
    data.add_field('model', config.GROQ_WHISPER_MODEL)
    data.add_field('language', 'it')
    data.add_field('response_format', 'json')
    if config.STT_PROMPT:
        data.add_field('prompt', config.STT_PROMPT)
    headers = {"Authorization": f"Bearer {config.GROQ_API_KEY}"}
    try:
        async with aiohttp.ClientSession() as session:
            async with session.post(f"{config.GROQ_API_URL}/audio/transcriptions", headers=headers,
                                    data=data, timeout=config.API_TIMEOUT_STT) as resp:
                if resp.status != 200:
                    corpo = (await resp.text())[:200]
                    logger.error(f"Groq STT error: {resp.status} - {corpo}")
                    return SttResult(STT_UNAVAILABLE, detail=f"Groq HTTP {resp.status}")
                result = await resp.json()
    except asyncio.TimeoutError:
        logger.error(f"Groq STT timeout after {config.API_TIMEOUT_STT}s")
        return SttResult(STT_UNAVAILABLE, detail=f"Groq: nessuna risposta in {config.API_TIMEOUT_STT}s")
    except (aiohttp.ClientError, ValueError) as e:
        logger.error(f"Groq transcribe exception: {e}")
        return SttResult(STT_UNAVAILABLE, detail=f"Groq: {type(e).__name__}: {e}")

    text = (result.get("text") or "").strip()
    logger.debug(f"Groq STT result: {text[:50]}...")
    if not text:
        return SttResult(STT_NO_SPEECH)
    if _is_wrong_script(text):
        return SttResult(STT_WRONG_LANGUAGE, detail=text[:60])
    return SttResult(STT_OK, text=text)
