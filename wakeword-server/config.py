"""Configuration for jarvis-wakeword-server."""

import os
import json
import logging
from urllib.parse import urlparse, urlunparse

logger = logging.getLogger("wakeword-server")

# --- Server ---
LISTEN_PORT = int(os.getenv("LISTEN_PORT", "8200"))

# --- Auth ---
DEVICE_API_TOKEN = os.getenv("DEVICE_API_TOKEN", "")

# --- Orchestrator VPS relay ---
ORCHESTRATOR_WS_URL = os.getenv("ORCHESTRATOR_WS_URL", "")  # ws://jarvis-orchestrator:5000/ws/audio


def _derive_orchestrator_url() -> str:
    """Derive HTTP base URL from WebSocket URL if ORCHESTRATOR_URL not set."""
    ws_url = ORCHESTRATOR_WS_URL
    if not ws_url:
        return ""
    # ws:// -> http://, wss:// -> https://
    http_url = ws_url.replace("wss://", "https://").replace("ws://", "http://")
    # Strip path (e.g. /ws/audio) — keep only scheme + host:port
    parsed = urlparse(http_url)
    return urlunparse((parsed.scheme, parsed.netloc, "", "", "", ""))


# --- Orchestrator HTTP base URL (for proxied management calls) ---
# If not set, derived from ORCHESTRATOR_WS_URL by replacing ws:// with http://
# and stripping the path component.
ORCHESTRATOR_URL = os.getenv("ORCHESTRATOR_URL", "") or _derive_orchestrator_url()

# --- Wake word ---
WAKEWORD_MODEL = os.getenv("WAKEWORD_MODEL", "hey_jarvis")
WAKEWORD_THRESHOLD = float(os.getenv("WAKEWORD_THRESHOLD", "0.5"))

# AGC software pre-wakeword (il mic AtomS3R è molto basso):
# picco target, gain massimo e floor sotto il quale il chunk è solo rumore.
WAKEWORD_AGC_TARGET = float(os.getenv("WAKEWORD_AGC_TARGET", "24000"))
WAKEWORD_AGC_MAX = float(os.getenv("WAKEWORD_AGC_MAX", "20"))
WAKEWORD_AGC_FLOOR = int(os.getenv("WAKEWORD_AGC_FLOOR", "80"))

# --- Multi-room ---
MULTIROOM_COOLDOWN_S = int(os.getenv("MULTIROOM_COOLDOWN_S", "5"))

# --- Location ---
# This wakeword-server serves a single home/LAN. The firmware does NOT send
# location_id on management calls (e.g. /room_temperature), so the orchestrator
# would otherwise search all locations and return the wrong home's data.
# When set, it is injected into proxied management requests that need it.
LOCATION_ID = os.getenv("LOCATION_ID", "")

# --- Voice Live Hub (sessione live full-duplex, Fase 2) ---
# Con HUB_PORT<=0 oppure HUB_HOST vuoto la funzione e' spenta: un live_session_start "hub"
# dell'orchestrator viene rifiutato con live_session_end reason "hub_unreachable" e tutto
# resta come oggi. L'indirizzo del hub per gli Atom viene solo da qui, mai dal messaggio.
HUB_HOST = os.getenv("HUB_HOST", "").strip()
HUB_PORT = int(os.getenv("HUB_PORT", "0") or "0")
# Cancellazione d'eco per l'Atom in sessione hub: "webrtc" (AEC3), "speex" oppure "off".
AEC_BACKEND = os.getenv("AEC_BACKEND", "webrtc").strip().lower()
# VAD di Gemini chiesto all'hub per le sessioni degli Atom: lo speaker e' a pochi mm dal mic e
# all'inizio di ogni frase un breve residuo d'eco passa l'AEC; con la sensibilita' di default
# Gemini lo prendeva per l'utente che interrompe. Vuoto = default dell'hub.
HUB_VAD_START_SENSITIVITY = os.getenv("HUB_VAD_START_SENSITIVITY", "START_SENSITIVITY_LOW").strip()
HUB_VAD_PREFIX_PADDING_MS = int(os.getenv("HUB_VAD_PREFIX_PADDING_MS", "300") or "0")
# Guadagno digitale del mic dell'Atom (ADC scale ES8311, 0-42 dB a passi di 6) durante la sessione
# live con riferimento dal device: a +30 dB (default del firmware) l'eco dello speaker satura
# l'ADC e la parte saturata non si cancella. Vuoto = guadagno del firmware.
HUB_ATOM_MIC_GAIN_DB = os.getenv("HUB_ATOM_MIC_GAIN_DB", "").strip()
# Cosa chiedere ai firmware con la cap "aec_ref": "level" (mic Opus + livello dello speaker,
# il server chiude il canale verso Gemini mentre l'Atom suona) oppure "pcm" (mic e loopback in
# PCM per l'AEC, ~512 kbit/s: sul WiFi dell'Atom faceva cadere la sessione). "level" ignora
# HUB_ATOM_MIC_GAIN_DB: l'eco non arriva comunque a Gemini.
HUB_AEC_REF_MODE = os.getenv("HUB_AEC_REF_MODE", "level").strip().lower()
# Guadagno fisso sul mic dei device con l'AEC a bordo (NabuVoice): in sessione live l'XMOS lavora
# senza AGC, che rialzava il residuo d'eco nei silenzi, e la voce a un metro arriva a ~-60 dBFS.
# Un guadagno fisso alza voce e residuo insieme, senza pompare nei silenzi. 0 = nessuno.
HUB_ONBOARD_GAIN_DB = float(os.getenv("HUB_ONBOARD_GAIN_DB", "24") or "0")
# ...ma solo quando Jarvis tace: il residuo d'eco che l'XMOS lascia (attacco di ogni frase) con
# +24 dB passava la soglia di voce di Gemini, che si sentiva e si interrompeva ("Eccomi" ->
# caller "Eccomi", 2026-11-10/11; senza guadagno il 29/10 andava). Mentre il downlink parla, e
# per HUB_ONBOARD_DUCK_HOLD_S dopo l'ultimo frame mandato (buffer del device + coda dell'eco,
# misurata fino a ~0,9 s), il guadagno scende a HUB_ONBOARD_DUCK_DB. Barge-in a voce solo
# parlando forte; il tasto interrompe sempre.
HUB_ONBOARD_DUCK_DB = float(os.getenv("HUB_ONBOARD_DUCK_DB", "0") or "0")
HUB_ONBOARD_DUCK_HOLD_S = float(os.getenv("HUB_ONBOARD_DUCK_HOLD_S", "1.2") or "0")
# Avvio di sessione: il soppressore d'eco del NabuVoice (XMOS jarvis-lc, AEC + Loss Control) ci
# mette 2-6 s di parlato di Jarvis ad agganciarsi (misurato 2026-11-11: eco a -47/-13 dBFS nei
# primi secondi, poi -70/-90) e Gemini sentiva il suo "Eccomi". Per i primi HUB_ONBOARD_WARMUP_S
# secondi di downlink della sessione il mic scende di HUB_ONBOARD_WARMUP_DB mentre Jarvis parla
# (+ HUB_ONBOARD_DUCK_HOLD_S); poi resta solo il chip. 0 = spento.
HUB_ONBOARD_WARMUP_S = float(os.getenv("HUB_ONBOARD_WARMUP_S", "6") or "0")
HUB_ONBOARD_WARMUP_DB = float(os.getenv("HUB_ONBOARD_WARMUP_DB", "-30") or "0")

def _env_bool(name: str, default: str) -> bool:
    return os.getenv(name, default).strip().lower() in ("1", "true", "yes", "on")


# --- Pre-roll della wake word (Fase 3, design 19 e 19.12) ---
# Ring PCM per device, riempito in IDLE subito dopo il decode Opus (anche durante il cooldown
# multiroom): al rilevamento se ne prende la coda, che finisce sul rilevamento e contiene la
# wake word. Serve all'archivio delle clip, al voice ID in shadow, al cancello a voce e al
# live_start.
WAKE_PREROLL_S = float(os.getenv("WAKE_PREROLL_S", "2.0") or "2.0")
# Shadow: a ogni rilevamento il pre-roll va all'orchestrator (wake_preroll) che ci calcola il
# voice ID e logga solo i punteggi. Non cambia niente per il device. Acceso di default.
WAKE_PREROLL_SHADOW = _env_bool("WAKE_PREROLL_SHADOW", "1")
# Archivio delle clip di ogni rilevamento (WAV 16 kHz, nome con istante UTC, device e
# punteggio), per riaddestrare il modello con i falsi positivi. Limitato per numero e byte:
# oltre si cancellano le piu' vecchie. Acceso di default.
WAKE_CLIP_ARCHIVE = _env_bool("WAKE_CLIP_ARCHIVE", "1")
WAKE_CLIP_DIR = os.getenv("WAKE_CLIP_DIR", "/app/data/wakeclips").strip()
WAKE_CLIP_MAX_FILES = int(os.getenv("WAKE_CLIP_MAX_FILES", "3000") or "0")
WAKE_CLIP_MAX_MB = float(os.getenv("WAKE_CLIP_MAX_MB", "200") or "0")
# Cancello a voce: prima del wake_detected si aspetta il verdetto dell'orchestrator (wake_gate)
# sul voice ID del pre-roll; "drop" = wake ignorata in silenzio. "auto" (default) segue il flag
# wake_voice_gate del welcome dell'orchestrator (spento di default la'), "1" sempre, "0" mai.
# Senza verdetto entro il timeout la wake passa (il cancello non deve rendere sordo il device).
WAKE_VOICE_GATE = os.getenv("WAKE_VOICE_GATE", "auto").strip().lower() or "auto"
WAKE_VOICE_GATE_TIMEOUT_S = float(os.getenv("WAKE_VOICE_GATE_TIMEOUT_S", "1.0") or "1.0")

# --- Dalla wake word direttamente a Gemini Live (design 19) ---
# Interruttore di emergenza (acceso: tutti i device sono abilitati); serve anche live_on_wake
# nel welcome dell'orchestrator e, per le wake rilevate qui, la cap "live_wake" del firmware.
# Spento = comportamento di oggi.
LIVE_ON_WAKE = _env_bool("LIVE_ON_WAKE", "1")
# Attesa dell'ack del firmware a wake_detected{live} prima di ripiegare sul classico
LIVE_ACK_TIMEOUT_S = float(os.getenv("LIVE_ACK_TIMEOUT_S", "1.0") or "1.0")
# Attesa della risposta dell'orchestrator a live_start (poi live_cancel e classico)
LIVE_START_TIMEOUT_S = float(os.getenv("LIVE_START_TIMEOUT_S", "2.5") or "2.5")
# Accept tardivo del hub per le sessioni con origine wake o tap (contesto + provider.open)
LIVE_ACCEPT_TIMEOUT_S = float(os.getenv("LIVE_ACCEPT_TIMEOUT_S", "7.0") or "7.0")
# Buffer del comando detto tutto d'un fiato (dalla fine della wake word, o dal tap, fino
# all'accept del hub) e VAD a energia che decide offer.command
LIVE_COMMAND_MAX_S = float(os.getenv("LIVE_COMMAND_MAX_S", "8") or "8")
LIVE_COMMAND_MIN_SPEECH_MS = int(os.getenv("LIVE_COMMAND_MIN_SPEECH_MS", "300") or "300")
LIVE_COMMAND_MARGIN_DB = float(os.getenv("LIVE_COMMAND_MARGIN_DB", "10") or "10")
LIVE_COMMAND_MIN_DBFS = float(os.getenv("LIVE_COMMAND_MIN_DBFS", "-65") or "-65")
# Il chirp dell'Atom suona subito dopo l'ack "ok": quei ms non contano come parlato nel VAD
# (l'audio resta nel buffer che va al hub)
LIVE_COMMAND_CHIRP_SKIP_MS = int(os.getenv("LIVE_COMMAND_CHIRP_SKIP_MS", "250") or "0")
# Comandi veloci (giro a turni dell'orchestrator): il live_start dichiara di saper mandare la frase, e
# l'orchestrator, se ha il giro acceso, la chiede con live_listen prima di decidere se aprire Gemini.
# Tempo massimo per la decisione dopo la fine dell'ascolto, e in tutto dalla wake: il firmware lascia
# il LIVE_PENDING da solo a 15 s. Dopo un riavvio la prima risposta di Qwen e' arrivata a 4,4 s
LIVE_FRONT_VERDICT_S = float(os.getenv("LIVE_FRONT_VERDICT_S", "8") or "8")
LIVE_PENDING_MAX_S = float(os.getenv("LIVE_PENDING_MAX_S", "14") or "14")

# --- Wake word lato server per la NabuVoice (cap "pcm_wake", nabuvoice SERVER_WAKE_SPEC.md) ---
# Acceso: ai device con la cap "pcm_wake" il welcome risponde wake:"server" e in IDLE i loro
# binari sono PCM s16le 16 kHz (niente Opus) per openWakeWord. Spento (kill switch): welcome
# wake:"local", il firmware riaccende la sua wake word locale e il server fa come prima.
PCM_WAKE = _env_bool("PCM_WAKE", "1")


def _env_threshold(name: str):
    raw = os.getenv(name, "").strip()
    if not raw:
        return None
    try:
        return max(0.1, min(1.0, float(raw)))
    except ValueError:
        logger.warning(f"{name}={raw!r} non numerico, ignorato")
        return None


# Soglia della wake word per i device "pcm_wake" (all'hello; vuoto = WAKEWORD_THRESHOLD). La
# soglia degli Atom e' tarata su audio Opus decodificato, quella del canale 0 dell'XMOS va
# tarata sulle clip archiviate. Il push dall'admin (/api/config) la sovrascrive fino alla
# riconnessione successiva.
PCM_WAKE_THRESHOLD = _env_threshold("PCM_WAKE_THRESHOLD")
# Watchdog di WAKING (tutti i device): se il device non manda audio_start entro questo tempo
# (DND, attivazione ignorata, messaggio perso) il server torna in IDLE invece di restare sordo.
# 0 = spento.
WAKING_TIMEOUT_S = float(os.getenv("WAKING_TIMEOUT_S", "6") or "0")

# --- Opus ---
OPUS_SAMPLE_RATE = 16000
OPUS_CHANNELS = 1
OPUS_FRAME_SAMPLES = 320  # 20ms @ 16 kHz
