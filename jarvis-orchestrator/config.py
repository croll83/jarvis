"""
JARVIS Configuration File

NOTA: Questo file contiene solo parametri che richiedono un riavvio per essere applicati.
I parametri modificabili a runtime sono nel database (global_preferences).

Parametri in global_preferences (modificabili da dashboard):
- dnd_mode: Modalità non disturbare
- silent_hour_start/end: Orari silenzio notturno
- confidence_threshold_high/low: Soglie AI
- ha_quick_feedback: Feedback audio rapido
- sound_positive/neutral/negative: Suoni Alexa
- security_suppression_time: Tempo soppressione allarmi
- approval_timeout: Timeout approvazioni

Parametri per-location (in tabella locations):
- keywords: Parole chiave per identificare la location
- hass_url, hass_token: Connessione Home Assistant
- has_security: Se la location ha sistema di sicurezza

Parametri entity_maps (per-location):
- Camere (internal/perimetral) basate sulla zona nell'entity map
"""

import os
from pathlib import Path

# ===========================================================================
# DIRECTORY PATHS
# ===========================================================================
BASE_DIR = Path(__file__).resolve().parent
SYSTEM_RULES_PATH = BASE_DIR / "config/router_system_prompt.txt"

# ===========================================================================
# NETWORK & API ENDPOINTS (richiedono riavvio)
# ===========================================================================
OLLAMA_URL = os.getenv("OLLAMA_URL", "http://localhost:11434")
# Chi trascrive: "tinyasr" (CPU, dentro questo processo, vedi tiny_stt.py) oppure
# un servizio HTTP a STT_URL: "parakeet" (GX10, spento dal 30/12/2026 ma ancora
# installato) o "whisper" (legacy). Per tornare a Parakeet basta riaccendere
# parakeet-stt.service sul GX10 e mettere STT_ENGINE=parakeet nel .env.
STT_ENGINE = os.getenv("STT_ENGINE") or "tinyasr"
TINYASR_DIR = os.getenv("TINYASR_DIR", "/opt/tinyasr")
STT_URL = (os.getenv("STT_URL") or os.getenv("WHISPER_URL")
           or ("http://127.0.0.1:5000" if STT_ENGINE == "tinyasr" else "http://100.98.187.12:9000"))
# Risponde 503 quando il motore non c'e': /health qui sarebbe quello dell'orchestrator
STT_HEALTH_URL = f"{STT_URL}/v1/models" if STT_ENGINE == "tinyasr" else f"{STT_URL}/health"

# Endpoint derivati
OLLAMA_CHAT_URL = f"{OLLAMA_URL}/api/chat"
OLLAMA_GENERATE_URL = f"{OLLAMA_URL}/api/generate"
# Solo con STT_ENGINE=parakeet: ?diarize=true aggiunge i segmenti per parlante,
# che finiscono nel banco di prova (voice_corpus) e basta.
STT_DIARIZE = os.getenv("STT_DIARIZE", "true").lower() in ("1", "true", "yes")
STT_TRANSCRIBE_URL = f"{STT_URL}/v1/audio/transcriptions" + ("?diarize=true" if STT_DIARIZE else "")
# Pulizia del rumore (DeepFilterNet3) per /voice_stream, il microfono della
# dashboard. Stava nello stesso servizio di Parakeet: vuoto = audio com'e',
# come fanno da sempre gli Atom e i campioni con cui si registrano le voci.
AUDIOFRONT_ENHANCE_URL = os.getenv(
    "AUDIOFRONT_ENHANCE_URL", "" if STT_ENGINE == "tinyasr" else f"{STT_URL}/v1/audio/enhance")
AUDIOFRONT_TIMEOUT_S = float(os.getenv("AUDIOFRONT_TIMEOUT_S", "15"))

# Guasti di trasporto della STT. Dopo un crash audiofront torna su in ~10 s, e
# il collegamento Napoli→Milano passa da Starlink: un "Server disconnected" puo'
# essere un crash come un blip di rete. UN solo nuovo tentativo, a breve: se
# il servizio e' davvero giu' meglio dirlo subito all'utente che farlo aspettare
# dieci secondi davanti al watch. Il timeout di CONNESSIONE corto serve quando
# il GX10 e' spento: su Tailscale non arriva un RST, e senza questo si
# aspetterebbe l'intero TIMEOUT_STT (30 s) prima di sapere che non c'e'.
STT_RETRY_ENABLED = os.getenv("STT_RETRY_ENABLED", "true").lower() in ("1", "true", "yes")
STT_RETRY_BACKOFF_S = float(os.getenv("STT_RETRY_BACKOFF_S", "1.0"))
STT_CONNECT_TIMEOUT_S = float(os.getenv("STT_CONNECT_TIMEOUT_S", "3"))
# Stesso discorso per la TTS verso il device, che sta sulla stessa macchina:
# con il GX10 spento l'avviso "non riesco a sentirti" resterebbe appeso ai 120 s
# del timeout totale prima di passare ai ripieghi.
TTS_CONNECT_TIMEOUT_S = float(os.getenv("TTS_CONNECT_TIMEOUT_S", "5"))

# Registrazione dei turni vocali (WAV + JSON), per un banco di prova su audio veri:
# comandi con altre persone che parlano, bambini, rumore. Spenta per default —
# sono registrazioni della casa. Vivono sul volume dati (ignorato da git) con un
# tetto di spazio: oltre, si cancellano i turni piu' vecchi. Vedi voice_corpus.py.
VOICE_CORPUS_ENABLED = os.getenv("VOICE_CORPUS_ENABLED", "false").lower() in ("1", "true", "yes")
VOICE_CORPUS_DIR = os.getenv("VOICE_CORPUS_DIR", "/app/data/voice_corpus")
VOICE_CORPUS_MAX_MB = int(os.getenv("VOICE_CORPUS_MAX_MB", "5000"))

# Home Assistant - Configurazione base di fallback
# NOTA: URL e Token per le location sono nel database (tabella locations)
HASS_URL_DEFAULT = os.getenv("HASS_URL", "http://homeassistant:8123")
DEFAULT_HASS_PORT = 8123

# Tailscale (location remote via VPN)
TAILSCALE_PATTERNS = ["100.", ".ts.net"]
TAILSCALE_TIMEOUT_REMOTE = float(os.getenv("TAILSCALE_TIMEOUT_REMOTE", "15.0"))
TAILSCALE_TIMEOUT_LOCAL = float(os.getenv("TAILSCALE_TIMEOUT_LOCAL", "10.0"))

# Voice device sources (canale voce) — tutti i tipi di device vocali supportati
VOICE_SOURCES = {"AtomS3R", "NabuVoice", "VirtualMic", "AndroidPhone", "AndroidWear", "iPad"}

# Device API Token (autenticazione voice device firmware)
# Se vuoto, l'autenticazione device è disabilitata
DEVICE_API_TOKEN = os.getenv("DEVICE_API_TOKEN", "")

# Wakeword Server URLs (one per location/casa, JSON map)
# Format: {"location_id": "http://192.168.1.X:8200", ...}
# Used to push wake_word_sensitivity and trigger_listen to LXC wakeword-servers
WAKEWORD_SERVER_URLS_RAW = os.getenv("WAKEWORD_SERVER_URLS", "")
WAKEWORD_SERVER_URLS: dict = {}
if WAKEWORD_SERVER_URLS_RAW:
    try:
        import json
        WAKEWORD_SERVER_URLS = json.loads(WAKEWORD_SERVER_URLS_RAW)
    except Exception:
        pass

# Voice Live Hub (Fase 2): la sessione live sui device con speaker incorporato gira
# full-duplex su Gemini Live via hub, fuori dal turno STT->Hermes->TTS. L'orchestrator
# apre la sessione e passa al device l'indirizzo dell'hub nel live_session_start.
# VOICE_LIVE_HUB_PORT=0 = feature spenta: nessuna sessione live, solo il turno classico.
VOICE_LIVE_HUB_HOST = os.getenv("VOICE_LIVE_HUB_HOST", "100.116.99.9")
VOICE_LIVE_HUB_PORT = int(os.getenv("VOICE_LIVE_HUB_PORT", "0") or 0)
# Idoneita' per tipo, a prescindere da use_internal_speaker: la sessione hub suona sempre
# sul device stesso (Atom+Echo Base, NabuVoice, telefono, orologio hanno tutti una cassa).
VOICE_LIVE_HUB_DEVICE_TYPES = {t.strip() for t in os.getenv(
    "VOICE_LIVE_HUB_DEVICE_TYPES", "AtomS3R,NabuVoice,AndroidPhone,AndroidWear,iPad").split(",") if t.strip()}
# Opt-out per device (device_id MAC, separati da virgola): niente sessione live, solo il turno classico.
VOICE_LIVE_HUB_EXCLUDE_DEVICES = {d.strip().upper() for d in os.getenv(
    "VOICE_LIVE_HUB_EXCLUDE_DEVICES", "").split(",") if d.strip()}
# Tetto di sicurezza lato orchestrator: i timeout veri (silenzio, durata) li applica l'hub.
VOICE_LIVE_HUB_MAX_S = float(os.getenv("VOICE_LIVE_HUB_MAX_S", "3600"))
# Device che si disconnette dall'orchestrator durante una sessione hub: se non torna entro
# questi secondi la sessione si chiude (e la stanza si smuta). Se torna, l'hello la chiude.
VOICE_LIVE_HUB_DISCONNECT_GRACE_S = float(os.getenv("VOICE_LIVE_HUB_DISCONNECT_GRACE_S", "15"))

# Fase 3, punto 1 (design-voice-live-hub.md sez. 19): dalla wake word, o dal tap, direttamente
# alla sessione hub, senza il turno "avvia una sessione live". Tutti i device idonei all'hub sono
# abilitati (Marco, 2026-11-09: niente abilitazione per device); questo e' solo l'interruttore di
# emergenza. La colonna voice_devices.live_on_wake resta nel DB ma non si consulta.
VOICE_LIVE_ON_WAKE = os.getenv("VOICE_LIVE_ON_WAKE", "true").lower() in ("1", "true", "yes")
# Sessioni di rete che l'hub accetta insieme (config.py:81 dell'hub): il limite lo applica
# l'orchestrator, che conosce le sue sessioni hub, con live_declined "busy".
VOICE_LIVE_HUB_MAX_SESSIONS = int(os.getenv("VOICE_LIVE_HUB_MAX_SESSIONS", "2"))
# Voice ID sul pre-roll (1,5-2 s che finiscono al rilevamento): tetto di tempo, poi
# "Famiglia"; soglia piu' alta e distacco minimo dal secondo candidato per le clip corte.
LIVE_WAKE_ID_CAP_MS = int(os.getenv("LIVE_WAKE_ID_CAP_MS", "600"))
LIVE_WAKE_ID_THRESHOLD = float(os.getenv("LIVE_WAKE_ID_THRESHOLD", "0.75"))
LIVE_WAKE_ID_MARGIN = float(os.getenv("LIVE_WAKE_ID_MARGIN", "0.05"))
# Due device della stessa casa che chiedono il live entro questi secondi: vince il primo,
# l'altro riceve "duplicate" e torna a riposo.
LIVE_WAKE_DEDUPE_S = float(os.getenv("LIVE_WAKE_DEDUPE_S", "1.5"))
# Circuit breaker su hub_unreachable e provider_unavailable: niente live per questi secondi,
# poi un tentativo di prova.
LIVE_HUB_BREAKER_S = float(os.getenv("LIVE_HUB_BREAKER_S", "60"))
# Dopo un ripiego da wake/tap fallita il device non riprova il live per questi secondi.
LIVE_FALLBACK_BLOCK_S = float(os.getenv("LIVE_FALLBACK_BLOCK_S", "60"))
# Sessione wake/tap mai accettata (niente live_session_active ne' live_session_end dal peer):
# oltre questi secondi si toglie in silenzio, altrimenti terrebbe occupato il device e un posto
# dell'hub fino al tetto di sicurezza. Piu' lungo del timeout di 15 s del firmware.
LIVE_ACTIVE_TIMEOUT_S = float(os.getenv("LIVE_ACTIVE_TIMEOUT_S", "30"))
# Sessione rapida (19.12 D3): con offer_extra.command=true l'hub puo' chiudere dopo 4 s di
# silenzio dalla risposta. Vale solo per le origini wake e tap.
VOICE_LIVE_QUICK_SESSION = os.getenv("VOICE_LIVE_QUICK_SESSION", "true").lower() in ("1", "true", "yes")

# Giro a turni davanti a Gemini (giro.py): la frase dopo la wake passa prima dalla domotica.
# "off", "all" o elenco di device_id; la preferenza globale `giro_a_turni` vince e vale subito.
GIRO_A_TURNI = os.getenv("GIRO_A_TURNI", "off")
# Device esclusi anche con "all", finche' la loro app non sa mandare la frase (caps "phrase")
GIRO_ESCLUSI = {d.strip().upper() for d in os.getenv("GIRO_ESCLUSI", "").split(",") if d.strip()}
# Entro quanto deve cominciare la voce dopo la wake, prima di aprire Gemini (Marco, 30/12/2026)
GIRO_ATTESA_VOCE_MS = int(os.getenv("GIRO_ATTESA_VOCE_MS", "1000"))
# Occhiali: "Ti ascolto" compare sulla lente circa 1 s dopo che il microfono e' aperto, e chi lo
# aspetta comincia dopo (prova di Marco, 30/12/2026: con 1 s la frase finiva a Gemini)
GIRO_ATTESA_VOCE_LENTE_MS = int(os.getenv("GIRO_ATTESA_VOCE_LENTE_MS", "2500"))
# I tempi dell'ascolto contano l'audio ricevuto: se la rete si ferma si fermano anche loro (occhiali,
# 30/12/2026: 9 s senza audio, live partita dopo 12). Con l'orologio vero: MARGINE_RETE = quanto in
# piu' si aspetta la prima voce se l'audio non arriva; AUDIO_FERMO = frase rimasta a meta';
# RETE_LENTA = quanto in piu' si concede a un audio che arriva piano. Poi Gemini, che riceve
# l'audio dal peer. Con la frase massima restano sotto i 13 s del verdetto (handle_live_start)
GIRO_MARGINE_RETE_MS = int(os.getenv("GIRO_MARGINE_RETE_MS", "500"))
GIRO_AUDIO_FERMO_MS = int(os.getenv("GIRO_AUDIO_FERMO_MS", "2000"))
GIRO_RETE_LENTA_MS = int(os.getenv("GIRO_RETE_LENTA_MS", "3000"))
# Dalla wake: oltre e' la TV o un discorso, va a Gemini con l'audio. Il firmware aspetta 15 s
# in tutto (ascolto, decisione e apertura dell'hub)
GIRO_FRASE_MAX_MS = int(os.getenv("GIRO_FRASE_MAX_MS", "7000"))
# Silenzio massimo dopo una nostra domanda ("confermi?", "puoi ripetere?")
GIRO_ATTESA_RISPOSTA_MS = int(os.getenv("GIRO_ATTESA_RISPOSTA_MS", "6000"))
# POST /api/live/{call_id}/identify: token DEDICATO dell'hub, mai AI_AGENT_TOKEN (lo ha anche
# Hermes). Vuoto = endpoint spento (503). Soglia e distacco non scendono mai, nemmeno col nome.
VOICE_LIVE_IDENTIFY_TOKEN = os.getenv("VOICE_LIVE_IDENTIFY_TOKEN", "")
LIVE_IDENTIFY_THRESHOLD = float(os.getenv("LIVE_IDENTIFY_THRESHOLD", "0.75"))
LIVE_IDENTIFY_MARGIN = float(os.getenv("LIVE_IDENTIFY_MARGIN", "0.05"))
LIVE_IDENTIFY_MAX_ATTEMPTS = int(os.getenv("LIVE_IDENTIFY_MAX_ATTEMPTS", "2"))
# Chi sta parlando durante la sessione (live_voices.py, servizio voci-live). Vuoto = spento: vale chi
# ha aperto la sessione, chiunque parli dopo.
VOCI_URL = os.getenv("VOCI_URL", "").strip().rstrip("/")
# Shadow del pre-roll (wake_preroll dal wakeword-server): solo i punteggi del voice ID nei
# log, nessun cambio di comportamento. L'audio non si salva, salvo VOICE_CORPUS_ENABLED.
WAKE_PREROLL_SHADOW = os.getenv("WAKE_PREROLL_SHADOW", "true").lower() in ("1", "true", "yes")
# Cancello vocale sulle wake (contro le false wake della TV): con WAKE_VOICE_GATE acceso una
# wake il cui pre-roll non somiglia ad alcun iscritto oltre la soglia si scarta in silenzio.
# Spento per default: la soglia si fissa dai dati dello shadow. Nel dubbio (timeout, nessun
# modello, audio illeggibile) la wake passa sempre.
WAKE_VOICE_GATE = os.getenv("WAKE_VOICE_GATE", "false").lower() in ("1", "true", "yes")
WAKE_VOICE_GATE_THRESHOLD = float(os.getenv("WAKE_VOICE_GATE_THRESHOLD", "0.65"))
WAKE_VOICE_GATE_CAP_MS = int(os.getenv("WAKE_VOICE_GATE_CAP_MS", "700"))

# Stanza muta durante la sessione hub (live_room_mute.py): ogni media_player della stanza
# del device (entity_maps, come speaker_suppress) si muta all'apertura e torna allo stato
# esatto di prima alla chiusura. SCOPE=location muta tutti i media_player della location.
VOICE_LIVE_MUTE_ENABLED = os.getenv("VOICE_LIVE_MUTE_ENABLED", "true").lower() in ("1", "true", "yes")
VOICE_LIVE_MUTE_SCOPE = (os.getenv("VOICE_LIVE_MUTE_SCOPE", "room") or "room").strip().lower()
# Ripristino di sicurezza se la fine sessione non arriva mai (default: tetto hub + 2 min).
VOICE_LIVE_MUTE_MAX_S = float(os.getenv("VOICE_LIVE_MUTE_MAX_S", str(VOICE_LIVE_HUB_MAX_S + 120)))
# media_player da non toccare mai: entity_id esatti, oppure sottostringhe dell'entity_id
# (default: il media_player del Voice PE stesso, che e' la cassa della sessione).
VOICE_LIVE_MUTE_EXCLUDE_ENTITIES = {e.strip().lower() for e in os.getenv(
    "VOICE_LIVE_MUTE_EXCLUDE_ENTITIES", "").split(",") if e.strip()}
VOICE_LIVE_MUTE_EXCLUDE_PATTERNS = [p.strip().lower() for p in os.getenv(
    "VOICE_LIVE_MUTE_EXCLUDE_PATTERNS", "jarvis_voice,voice_pe,home_assistant_voice").split(",") if p.strip()]
# File di stato (sopravvive al riavvio: all'avvio si ripristina quello rimasto mutato).
# Vuoto = accanto al DB (/app/data/live_room_mute.json).
VOICE_LIVE_MUTE_STATE_FILE = os.getenv("VOICE_LIVE_MUTE_STATE_FILE", "")

# AI Agent (AI Brain - Cloud LLM)
AI_AGENT_URL = os.getenv("AI_AGENT_URL", "")
# Corsia VOCE: profilo hermes veloce (Sonnet) — la voce non può aspettare Opus.
# Vuoto = usa AI_AGENT_URL anche per la voce.
AI_AGENT_URL_VOICE = os.getenv("AI_AGENT_URL_VOICE", "")
# Re-warm periodico della sessione voce su hermes (copre restart di hermes e
# scadenza sessione, invisibili all'orchestrator). Secondi; default 5h.
VOICE_PREWARM_INTERVAL = int(os.getenv("VOICE_PREWARM_INTERVAL", "18000"))
# Watcher scenari: annuncio differito errori (voce) + sweep run schedulati → Telegram
SCENARIO_SWEEP_ENABLED = os.getenv("SCENARIO_SWEEP_ENABLED", "true").lower() in ("1", "true", "yes")
SCENARIO_SWEEP_SLUGS = [s.strip() for s in os.getenv(
    "SCENARIO_SWEEP_SLUGS", "buonanotte,buongiorno,esco,rientro_a_casa").split(",") if s.strip()]
# FASE 4 — digest comportamentale notturno (hermes → jarvis-memory, evento di famiglia)
HOME_DIGEST_ENABLED = os.getenv("HOME_DIGEST_ENABLED", "true").lower() in ("1", "true", "yes")
HOME_DIGEST_TIME = os.getenv("HOME_DIGEST_TIME", "05:45")  # HH:MM Europe/Rome
AI_AGENT_TOKEN = os.getenv("AI_AGENT_TOKEN", "")
# Mostra sugli occhiali (POST /api/tools/show_on_device, glasses_show_api.py): glasses-remote
# su 127.0.0.1:5013 con il suo SHOW_TOKEN. Elenco dei device ammessi separato da virgole;
# vuoto = funzione spenta (503). Il primo è quello di default.
GLASSES_SHOW_URL = os.getenv("GLASSES_SHOW_URL", "http://127.0.0.1:5013/svc/show")
GLASSES_SHOW_TOKEN = os.getenv("GLASSES_SHOW_TOKEN", "")
GLASSES_DEVICE_IDS = os.getenv("GLASSES_DEVICE_IDS", "")
# Routing verso Hermes (D1, vedi ai_agent_routing.py). "legacy": AI_AGENT_URL(_VOICE) + AI_AGENT_TOKEN,
# il profilo lo sceglie Hermes (wa-router :3020 / speaker-routing). "multiplex": lo sceglie
# l'Orchestrator per speaker e chiama AI_AGENT_MUX_URL/p/<profilo> con AI_AGENT_TOKEN_<PROFILO>.
# Rollback = AI_AGENT_ROUTING_MODE=legacy + `docker compose up -d orchestrator` (recreate, non restart).
from ai_agent_routing import missing_tokens as _missing_tokens, parse_speaker_profiles as _parse_speaker_profiles
AI_AGENT_ROUTING_MODE = os.getenv("AI_AGENT_ROUTING_MODE", "legacy").strip().lower()
AI_AGENT_MUX_URL = os.getenv("AI_AGENT_MUX_URL", "")
AI_AGENT_SPEAKER_PROFILES = _parse_speaker_profiles(
    os.getenv("AI_AGENT_SPEAKER_PROFILES", '{"Marco": "hermes-marco", "Ada": "hermes-ada"}'))
AI_AGENT_DEFAULT_PROFILE = os.getenv("AI_AGENT_DEFAULT_PROFILE", "hermes-shared")
AI_AGENT_MISSING_TOKENS = (_missing_tokens(AI_AGENT_SPEAKER_PROFILES, AI_AGENT_DEFAULT_PROFILE, os.environ)
                           if AI_AGENT_ROUTING_MODE == "multiplex" else [])
AI_AGENT_TIMEOUT = int(os.getenv("AI_AGENT_TIMEOUT", "30"))  # legacy (non-streaming fallback)
AI_AGENT_TIMEOUT_TOTAL = int(os.getenv("AI_AGENT_TIMEOUT_TOTAL", "300"))  # Max totale streaming SSE (5 min)
AI_AGENT_TIMEOUT_READ = int(os.getenv("AI_AGENT_TIMEOUT_READ", "90"))     # Max silenzio tra chunk SSE

# AI Agent Gateway WebSocket (operator mode for exec approvals)
# Connect as operator to receive exec.approval.requested events and resolve them.
AI_AGENT_WS_URL = os.getenv("AI_AGENT_WS_URL", "")
AI_AGENT_EXEC_APPROVAL_TIMEOUT = int(os.getenv("AI_AGENT_EXEC_APPROVAL_TIMEOUT", "120"))

# JARVIS Approval Bot (L3 critical actions - separate from AI Agent Telegram)
JARVIS_APPROVAL_BOT_TOKEN = os.getenv("JARVIS_APPROVAL_BOT_TOKEN", "")
JARVIS_APPROVAL_CHAT_ID = os.getenv("JARVIS_APPROVAL_CHAT_ID", "")

# Webhook URL for Telegram bot (public HTTPS URL)
# If set, orchestrator registers webhook on startup instead of using getUpdates polling.
# Example: https://jarvis-pub.mintwork.it/telegram_webhook
TELEGRAM_WEBHOOK_URL = os.getenv("TELEGRAM_WEBHOOK_URL", "")

# Segreto del webhook: registrato con setWebhook(secret_token=...), Telegram lo rimanda
# in ogni chiamata nell'header X-Telegram-Bot-Api-Secret-Token e il resto si scarta.
# Il 23/11/2026 qualcuno da fuori ha mandato finti update al webhook pubblico (messaggi
# e callback inventati): l'orchestrator si fidava di from.id come se fosse Telegram.
# Derivato dal token del bot: nessun segreto in piu' da custodire, e senza il token del
# bot non si calcola. TELEGRAM_WEBHOOK_SECRET lo sostituisce se impostato.
def _segreto_webhook() -> str:
    import hashlib
    import hmac
    esplicito = os.getenv("TELEGRAM_WEBHOOK_SECRET", "")
    if esplicito or not JARVIS_APPROVAL_BOT_TOKEN:
        return esplicito
    return hmac.new(JARVIS_APPROVAL_BOT_TOKEN.encode(), b"jarvis-telegram-webhook",
                    hashlib.sha256).hexdigest()


TELEGRAM_WEBHOOK_SECRET = _segreto_webhook()

# ===========================================================================
# ROUTER ENGINE & MODEL
# ===========================================================================
# Production setup: llama-server (binary llama-cpp-tq) on atomman :30000,
# serving qwen2.5_7b-q6_K.gguf with alias "model" — see systemd unit
# `llama-router.service`. Default values reflect production.
# Override via env per ambiente locale dev (es. Ollama-only laptop).
ROUTER_ENGINE = os.getenv("ROUTER_ENGINE", "llamacpp")
ROUTER_URL = os.getenv("ROUTER_URL", "http://localhost:30000")  # llama-server OpenAI-compatible
ROUTER_MODEL = os.getenv("ROUTER_MODEL", "model")  # alias del llama-server (Qwen 2.5 7B Q6_K)

# Skip pre-route (3-way classifier) e vai diretto al routing completo.
# Elimina 1 chiamata LLM → meno latenza, routing unificato.
# Per rollback: SKIP_PRE_ROUTE=False e riavvia.
SKIP_PRE_ROUTE = os.getenv("SKIP_PRE_ROUTE", "True").lower() in ("true", "1", "yes")

# ===========================================================================
# JEV (TypeSafe System One) — router primario, Qwen resta come fallback
# ===========================================================================
# Jev non genera testo: una sola chiamata valuta in parallelo intent, azione,
# entita', necessita' di testo libero e injection, restituendo probabilita'
# calibrate. Misurato dall'Atomman: ~280ms contro p50 1044ms di Qwen locale.
# Ogni fallimento (HTTP, timeout, confidence bassa, slot di testo libero)
# ricade su Qwen: nessun percorso resta scoperto se Jev e' giu'.
# ── Catena dei decisori di routing ──────────────────────────────────────
# Tre decisori possibili, in ordine di precedenza: GLiNER (locale, ~70ms), Jev
# (cloud, ~470ms), Qwen (locale generativo, ~1200ms). Qwen e' SEMPRE l'ultimo
# anello e non si disattiva: e' il solo che sa generare testo libero, quindi
# chiude la catena per definizione.
#
# La regola e' una sola: **un motore entra in catena se e' CONFIGURATO.**
#   GLINER_URL valorizzato   → GLiNER  → Jev se c'e' → Qwen
#   solo JEV_API_KEY         → Jev     → Qwen
#   nessuno dei due          → Qwen
#
# `GLINER_ENABLED` e `JEV_ENABLED` restano come interruttori ESPLICITI per
# spegnere un motore senza cancellarne la configurazione. Se non li si
# dichiara, vale la presenza della configurazione; se li si dichiara, hanno
# l'ultima parola (ma non possono accendere un motore non configurato).
def _motore_attivo(nome: str, configurato: bool) -> bool:
    esplicito = os.getenv(f"{nome}_ENABLED")
    if esplicito is not None:
        return esplicito.strip().lower() in ("true", "1", "yes") and configurato
    return configurato


JEV_API_KEY = os.getenv("JEV_API_KEY", "").strip()
JEV_URL = os.getenv("JEV_URL", "https://api.typesafe.ai/v1/systemone").strip()
# Jev e' CONFIGURATO se ha una chiave: l'URL ha un default, la chiave no.
JEV_ENABLED = _motore_attivo("JEV", bool(JEV_API_KEY and JEV_URL))
JEV_MODEL = os.getenv("JEV_MODEL", "jev-latest")
JEV_TIMEOUT = float(os.getenv("JEV_TIMEOUT", "4"))  # oltre, meglio Qwen che aspettare

# Soglie. Sono confidence CALIBRATE (RLCD), non numeri auto-dichiarati da un
# LLM: 0.70 significa davvero ~70% di correttezza, quindi la soglia e' un
# controllo reale e non decorativo.
JEV_MIN_CONFIDENCE = float(os.getenv("JEV_MIN_CONFIDENCE", "0.70"))
JEV_MIN_ENTITY_CONFIDENCE = float(os.getenv("JEV_MIN_ENTITY_CONFIDENCE", "0.60"))
JEV_FREETEXT_THRESHOLD = float(os.getenv("JEV_FREETEXT_THRESHOLD", "0.50"))
JEV_INJECTION_THRESHOLD = float(os.getenv("JEV_INJECTION_THRESHOLD", "0.60"))

# ── GLiNER: il decisore locale che sostituisce Jev ──────────────────────
# Gira come servizio a se' (gliner-router.service, porta 11436) perche' il
# container ha torch CPU: su CPU il bersaglio costa 1370ms contro 34ms in GPU.
# Misurato sul banco dei 426 casi: payload 69,1% contro il 70,2% di Jev
# (differenza dentro il rumore di fondo) e 77,2% contro 67,8% sui casi
# difficili, a 62ms di p50 contro 470ms e senza cloud.
# GLiNER e' CONFIGURATO se ha un URL: nessun default, perche' la presenza
# dell'URL e' cio' che lo attiva. Il servizio gira a parte (gliner-router,
# tipicamente http://localhost:11436) e senza un indirizzo non c'e' niente da
# chiamare — un default punterebbe a una porta che potrebbe non esserci.
GLINER_URL = os.getenv("GLINER_URL", "").strip()
GLINER_ENABLED = _motore_attivo("GLINER", bool(GLINER_URL))
GLINER_TIMEOUT = float(os.getenv("GLINER_TIMEOUT", "3"))
# Soglia bassa di proposito: si ricade su Qwen solo quando la confidenza e'
# scarsa E la regola sintattica si astiene. Con la sola confidenza non si
# separa niente (misurato: nessuna soglia da' guadagno netto su RETRY).
GLINER_MIN_CONFIDENCE = float(os.getenv("GLINER_MIN_CONFIDENCE", "0.45"))
# Se il bersaglio scelto da GLiNER non ha parole in comune con il testo, passa a
# Qwen invece di eseguire (incidente del 03/11/2026: "avvia lo scenario esco" →
# luce della Sala). Vedi router_model.bersaglio_nel_testo. Misurato sui 426 casi
# (07/11/2026): cambia 18 casi, di cui 16 erano esecuzioni SBAGLIATE evitate
# ("accendi luce sala de pandanzi" → script Buongiorno, "spegni luci salade
# bandans" → Luci Piscina) e 2 giuste perse; payload 76,1 → 75,8. Il banco segna
# −3,7 di intento perche' contava come giusti comandi domotici sul bersaglio sbagliato.
GLINER_DEFER_ABSENT_TARGET = os.getenv("GLINER_DEFER_ABSENT_TARGET", "true").lower() in ("1", "true", "yes")

# Sync automatica della mappa entity da HA, ogni ora prima del refresh semantico.
# Prima era solo manuale dal pannello: le entity nuove (TV, soundbar) non entravano
# mai nel vocabolario dei router. La sync si annulla se HA sembra in avvio
# (vedi ha_sync.resync_location) e conserva le visibilita' scelte a mano.
HA_AUTO_SYNC = os.getenv("HA_AUTO_SYNC", "true").lower() in ("1", "true", "yes")

# L'ordine effettivo, calcolato una volta e loggato all'avvio. Chi lo legge
# non deve ricostruire la precedenza da una sequenza di `if`.
ROUTING_CHAIN: list = (
    (["gliner"] if GLINER_ENABLED else [])
    + (["jev"] if JEV_ENABLED else [])
    + ["qwen"]
)

# ── Reasoning del router generativo ─────────────────────────────────────
# I modelli con reasoning (Qwen3.x, che e' cio' che gira ora) spendono TUTTI i
# token consentiti in catena di pensiero e restituiscono `content` VUOTO.
# Misurato sul 4B col prompt di `_phrase_ha_data`: senza questo flag 200 token,
# `finish_reason=length`, content=''; con il flag 12 token e la risposta giusta.
# llama.cpp con --jinja attiva il thinking per default, quindi va spento
# esplicitamente. Sui modelli senza reasoning (Qwen2.5) il template lo ignora.
# STA QUI, in un posto unico, perche' era stato messo solo nella chiamata di
# routing e le altre tre — _llm_chat, il preprocess TTS e il tool calling —
# restavano rotte: ogni risposta parlata con un prompt lungo usciva vuota.
ROUTER_CHAT_TEMPLATE_KWARGS = {"enable_thinking": False}

# ===========================================================================
# WEB TOOLS (Brave Search API per tool calling Qwen)
# ===========================================================================
BRAVE_API_KEY = os.getenv("BRAVE_API_KEY", "")
BRAVE_SEARCH_URL = "https://api.search.brave.com/res/v1/web/search"

# Context window unico per TUTTE le request Ollama. Valore identico ovunque
# per evitare model reload (~0.8-1.5s penalty per ogni cambio num_ctx).
# NOTA: OLLAMA_NUM_CTX env var NON funziona come default in Ollama — va mandato
# esplicitamente in ogni request.
OLLAMA_NUM_CTX = int(os.getenv("OLLAMA_NUM_CTX", "32768"))

# ===========================================================================
# MEMORY CONTEXT LIMITS
# ===========================================================================
# ROUTING (Qwen 3B) — ultimi N turni entro finestra temporale.
# Semplice e veloce: pura SQLite, zero embedding, zero HTTP.
# 5 turni in 15 min coprono coreference e continuità multi-turn
# (es. "accendi X" → "spegnila", follow-up AI Agent).
ROUTER_MEMORY_TURNS = 5              # Ultimi 5 turni (10 messaggi max)
ROUTER_MEMORY_WINDOW_SECONDS = 900   # Finestra 15 minuti

# REASONING (AI Agent) — usa il sistema completo (weighted + vector + stratified)
REASONING_MEMORY_HIGH_PRIORITY = 15   # Messaggi speaker corrente
REASONING_MEMORY_MEDIUM_PRIORITY = 5  # Messaggi altri familiari
REASONING_MEMORY_GLOBAL = 3           # Eventi sistema

# Sliding window temporale per reasoning (secondi)
MEMORY_WINDOW_SECONDS = 3600          # 1 ora di default

# ===========================================================================
# STRATIFIED MEMORY (hot/warm/cold/longterm)
# ===========================================================================
# User memory - finestre temporali per COMPACTOR (cleanup/purge jobs)
COMPACTOR_HOT_MINUTES = 30               # Messaggi raw recenti (HOT only)

# Budget token per context builder (routing vs reasoning).
# Solo HOT (chat_memory raw) + location memory: long-term in mem0-stack.
CONTEXT_BUDGETS = {
    "routing": {
        "user_memory_sql": int(os.getenv("CTX_ROUTING_USER_SQL", "300")),
        "location_memory": int(os.getenv("CTX_ROUTING_LOCATION", "300")),
        "total_target": int(os.getenv("CTX_ROUTING_TOTAL", "900")),
    },
    "reasoning": {
        "user_memory_sql": int(os.getenv("CTX_REASONING_USER_SQL", "800")),
        "location_memory": int(os.getenv("CTX_REASONING_LOCATION", "800")),
        "total_target": int(os.getenv("CTX_REASONING_TOTAL", "5000")),
    },
}


# ===========================================================================
# SECURITY: ACTION CATEGORIZATION (modificare con cautela)
# ===========================================================================
# Azioni che richiedono SEMPRE approvazione Telegram
ALWAYS_CONFIRM_ACTIONS = {
    "lock": ["lock", "unlock"],
    "cover": ["open_cover", "close_cover"],
    "alarm_control_panel": ["*"],
    "delete": ["*"],
    "remove": ["*"],
    "cancel": ["*"],
    "payment": ["*"],
    "transfer": ["*"],
    "purchase": ["*"],
    "email": ["send"],
    "calendar": ["delete", "cancel"],
}

# Azioni auto-approvate (basso rischio)
AUTO_APPROVE_ACTIONS = {
    "light": ["turn_on", "turn_off", "toggle"],
    "sensor": ["read"],
    "search": ["web", "email_read"],
    "switch": ["turn_on", "turn_off"],
}

# Domini HA critici (richiedono sempre approvazione se da canale non trusted)
CRITICAL_DOMAINS = ["cover", "lock", "alarm_control_panel"]

# ===========================================================================
# DEFAULTS per backward compatibility
# Questi sono usati come fallback se il DB non ha il valore
# ===========================================================================
SILENT_START = 23
SILENT_END = 7
CONFIDENCE_THRESHOLD_HIGH = 0.85
CONFIDENCE_THRESHOLD_LOW = 0.50
SECURITY_SUPPRESSION_TIME = 600
APPROVAL_TIMEOUT = 3600

# Session
SESSION_DURATION_SECONDS = int(os.getenv("SESSION_DURATION_DAYS", "30")) * 86400

# Default location (fallback per global_preference "default_location_id")
DEFAULT_LOCATION_ID = os.getenv("DEFAULT_LOCATION_ID", "wagmi")

# Default fallback speaker (usato se entity_map non ha media_player per la stanza)
DEFAULT_FALLBACK_SPEAKER = os.getenv("DEFAULT_FALLBACK_SPEAKER", "media_player.echo_salotto")

# Speaker per annunci security
SECURITY_ANNOUNCEMENT_SPEAKER = os.getenv("SECURITY_ANNOUNCEMENT_SPEAKER", "media_player.bose_salotto")

# Audio feedback defaults
HA_QUICK_FEEDBACK_DEFAULT = True
SOUND_POSITIVE_DEFAULT = "amzn_ui_sfx_gameshow_positive_response_01"
SOUND_NEUTRAL_DEFAULT = "amzn_ui_sfx_gameshow_neutral_response_03"
SOUND_NEGATIVE_DEFAULT = "amzn_ui_sfx_gameshow_negative_response_01"

# ===========================================================================
# AI BACKEND CONFIGURATION
# ===========================================================================
# Backend mode: "local" (Ollama/Whisper) or "api" (Groq/OpenRouter)
# Set via environment variable for easy switching between local and cloud deploy
AI_BACKEND = os.getenv("AI_BACKEND", "local")

# --- API Keys ---
GROQ_API_KEY = os.getenv("GROQ_API_KEY", "")
OPENROUTER_API_KEY = os.getenv("OPENROUTER_API_KEY", "")
GEMINI_API_KEY = os.getenv("GEMINI_API_KEY", "")

# --- API Endpoints ---
GROQ_API_URL = "https://api.groq.com/openai/v1"
OPENROUTER_API_URL = "https://openrouter.ai/api/v1"
OPENROUTER_REFERER = os.getenv("OPENROUTER_REFERER", "https://jarvis.yourdomain.com")
OPENROUTER_TITLE = os.getenv("OPENROUTER_TITLE", "JARVIS Home Assistant")
GEMINI_API_URL = "https://generativelanguage.googleapis.com/v1beta"

# --- API Model Names ---
GROQ_WHISPER_MODEL = "whisper-large-v3-turbo"
# Il router locale e' un Qwen 3.5 4B, che su OpenRouter non c'e': il 9B e' il piu'
# piccolo della stessa famiglia. Il vecchio qwen-2.5-7b-instruct da' 404 (29/12/2026).
OPENROUTER_ROUTER_MODEL = os.getenv("OPENROUTER_ROUTER_MODEL", "qwen/qwen3.5-9b")
# Equivalente OpenRouter di ROUTER_CHAT_TEMPLATE_KWARGS: senza, il modello spende i
# max_tokens in ragionamento e `content` torna vuoto. Va in TUTTE le chiamate a
# OPENROUTER_ROUTER_MODEL. Un modello con ragionamento obbligatorio lo rifiuta.
OPENROUTER_REASONING = {"effort": "none"}
GEMINI_REASONING_MODEL = "gemini-2.0-flash"

# --- API Timeouts (seconds) ---
API_TIMEOUT_STT = int(os.getenv("API_TIMEOUT_STT", "30"))
API_TIMEOUT_ROUTING = int(os.getenv("API_TIMEOUT_ROUTING", "30"))

# --- Feature Flags ---
# AI Agent è disponibile se configurato (URL + TOKEN)
AI_AGENT_ENABLED = bool(AI_AGENT_URL or (AI_AGENT_ROUTING_MODE == "multiplex" and AI_AGENT_MUX_URL))
# Gemini API diretto (per image generation, indipendente da AI Agent)
GEMINI_ENABLED = bool(GEMINI_API_KEY)

# ===========================================================================
# GEMINI IMAGE GENERATION
# ===========================================================================
# Uses the same GEMINI_API_KEY as above
# Model for image generation (Gemini 3 Pro with image output)
GEMINI_IMAGE_MODEL = os.getenv("GEMINI_IMAGE_MODEL", "gemini-2.0-flash-exp-image-generation")

# Directory where generated images are saved
# Must be accessible via HA's /local/ URL (mapped to /config/www/)
GENERATED_IMAGES_DIR = os.getenv("GENERATED_IMAGES_DIR", "/app/data/www/generated")

# Auto-cleanup images older than this (hours)
IMAGE_CLEANUP_HOURS = int(os.getenv("IMAGE_CLEANUP_HOURS", "24"))

# ===========================================================================
# MEDIA CAST (TV display via Samsung TV Smart)
# ===========================================================================
CAST_DIR = os.getenv("CAST_DIR", "/app/data/www/cast")
CAST_MAX_FILE_SIZE = int(os.getenv("CAST_MAX_FILE_SIZE", str(100 * 1024 * 1024)))  # 100 MB
CAST_DEFAULT_IMAGE_DURATION = int(os.getenv("CAST_DEFAULT_IMAGE_DURATION", "30"))   # seconds
CAST_FILE_TTL = int(os.getenv("CAST_FILE_TTL", "7200"))                            # 2 hours

# ===========================================================================
# HINT CONFIDENCE (pre-routing keyword matching)
# ===========================================================================
HINT_CONFIDENCE = {
    "IMAGE_GENERATION": 0.95,
}

# ===========================================================================
# LLM PARAMETERS (defaults, overrideable via global_preferences)
# ===========================================================================
# Questi valori sono i default usati se il DB non ha override.
# Modificabili a runtime dalla dashboard admin via global_preferences.
# Chiave DB: "llm_params" → JSON con stessa struttura
LLM_PARAMS = {
    "routing": {
        "temperature": 0.1,
        "max_tokens": 200,   # Routing JSON e ~80 tok; 500 permetteva loop allucinatori
        "timeout": 15,
    },
    "quick_response": {
        "temperature": 0.7,
        "max_tokens": 200,
        "timeout": 15,
    },
    "summary": {
        "temperature": 0.3,
        "max_tokens": 150,
        "timeout": 15,
    },
    "gemini": {
        "temperature": 0.7,
        "max_tokens": 2000,
    },
}

# ===========================================================================
# TIMEOUTS (seconds)
# ===========================================================================
TIMEOUTS = {
    "telegram": int(os.getenv("TIMEOUT_TELEGRAM", "5")),
    "stt": int(os.getenv("TIMEOUT_STT", os.getenv("TIMEOUT_WHISPER", "30"))),
    "ha_read": int(os.getenv("TIMEOUT_HA_READ", "5")),
    "health_check": int(os.getenv("TIMEOUT_HEALTH_CHECK", "5")),
    "embedding": int(os.getenv("TIMEOUT_EMBEDDING", "30")),
    "ai_agent": int(os.getenv("TIMEOUT_AI_AGENT", "30")),
    "sqlite": int(os.getenv("TIMEOUT_SQLITE", "30")),
    "location_memory": int(os.getenv("TIMEOUT_LOCATION_MEMORY", "5")),
    "telegram_photo": int(os.getenv("TIMEOUT_TELEGRAM_PHOTO", "30")),
}

# ===========================================================================
# INTERVALS (seconds)
# ===========================================================================
INTERVALS = {
    "cleanup": int(os.getenv("INTERVAL_CLEANUP", "1800")),
    "health_check": int(os.getenv("INTERVAL_HEALTH_CHECK", "30")),
    "proactive_check": int(os.getenv("INTERVAL_PROACTIVE", "300")),
    "proactive_cooldown": int(os.getenv("INTERVAL_PROACTIVE_COOLDOWN", "1800")),
    "telegram_stream_update": float(os.getenv("INTERVAL_TELEGRAM_STREAM", "2.0")),
    "tts_clear_delay": float(os.getenv("INTERVAL_TTS_CLEAR_DELAY", "5.0")),
}

# Parametri STT. STT_LANGUAGE vale per TinyASR e Whisper; modello e prompt solo per Whisper
STT_MODEL = os.getenv("STT_MODEL", os.getenv("WHISPER_MODEL", "deepdml/faster-whisper-large-v3-turbo-ct2"))
STT_LANGUAGE = os.getenv("STT_LANGUAGE", os.getenv("WHISPER_LANGUAGE", "it"))

# Parakeet v3 è multilingue con auto-LID: su audio breve/rumoroso a volte sbaglia lingua
# (es. italiano → russo). Se impostata, forza la lingua anche su Parakeet.
# Vuota ("") = lascia l'auto-detection (comportamento precedente, revert rapido via env).
STT_PARAKEET_LANGUAGE = os.getenv("STT_PARAKEET_LANGUAGE", "it")

# Initial prompt — usato solo da Whisper (Parakeet non lo supporta).
# IMPORTANTE: scrivere in PROSA FLUIDA, senza elenchi numerati/puntati né separatori.
STT_PROMPT = os.getenv("STT_PROMPT", os.getenv("WHISPER_PROMPT", (
    "JARVIS è l'assistente AI di casa. Le persone che parlano sono Marco, Ada, "
    "Giorgio, Sofia, Loredana, Mario e Melina. "
    "I comandi domotici più frequenti sono accendi, spegni, apri, chiudi, alza, "
    "abbassa, muta, stop e silenzio. "
    "Le stanze della casa sono Ingresso, Soggiorno, Cucina, Lavanderia, "
    "Disimpegno, Camera, Cabina armadio, Cameretta, Bagno grande, Bagno piccolo, "
    "Balcone interno, Balcone esterno, Garage e Box. "
    "Nella villa ci sono anche Salotto, Veranda, Ripostiglio, Bagno Cucina, "
    "Depandance, Sala Depandance, Bagno Depandance, Disimpegno Depandance, "
    "Pergotenda, Ufficio, Giardino, Piscina, Bagno Piscina e Scale. "
    "Le zone sono Notte, Giorno, Esterno, Piano Giorno, Piano Notte e Piano Terra. "
    "I dispositivi includono TV, Cam, Lampada, Lampada Giorgio, Luce, Luci, "
    "Porta, Soundbar e Echo. "
    "Le luci si chiamano Centro Block, Strip Led, Divano, Faretto, Tavola, "
    "Braava, Roomba, Letto e Specchio. "
    "Si può anche chiedere di cercare su email, Drive, internet, Amazon, "
    "shopping, cron, trading e Twitter."
)))

# Prompt del router generato da router_model invece del file statico
# config/router_system_prompt.txt. Default OFF: si accende solo quando il banco
# di prova lo promuove. Rollback = rimettere False e riavviare.
ROUTER_PROMPT_GENERATO = os.getenv("ROUTER_PROMPT_GENERATO", "false").lower() == "true"

# STT normalization via LLM (Qwen) — disable per test con solo Whisper prompt
STT_NORMALIZE_ENABLED = os.getenv("STT_NORMALIZE_ENABLED", "false").lower() == "true"

# Storpiature STT ricorrenti → nome canonico di zona/stanza (lowercase).
# Due livelli di applicazione:
# - TUTTE: entity resolution HOME_CONTROL (contesto domotico garantito)
# - solo quelle NON in STT_ALIAS_UNSAFE: sostituzione deterministica globale
#   pre-router in normalize_stt_text (parole inesistenti in italiano, zero
#   rischio di corrompere frasi legittime)
# Estendibili via env STT_TARGET_ALIASES_EXTRA, JSON {"storpiatura": "canonico"}.
STT_TARGET_ALIASES = {
    # frasi multi-parola PRIMA delle singole (applicate in ordine di inserimento)
    "de pandance": "depandance",
    # sentite dagli occhiali il 30/12/2026
    "dei panns": "depandance",
    "dei pannanzi": "depandance",
    "de pannanzi": "depandance",
    "di pannanzi": "depandance",
    "dei pandanzi": "depandance",
    "dei pandance": "depandance",
    "di pandance": "depandance",
    "la pandance": "depandance",
    "de pandanzi": "depandance",
    "di pandanzi": "depandance",
    "de pandanze": "depandance",
    "di pandanze": "depandance",
    "della danza": "depandance",
    "di tentenza": "depandance",
    "di tendenza": "depandance",
    "di pancia": "depandance",
    "dependenza": "depandance",
    "dipendenza": "depandance",
    "dependance": "depandance",
    "dépendance": "depandance",
    "debondanza": "depandance",
    # aggiunte 2026-09-20 dopo averle viste sbagliare sul banco: sono tutte
    # non-parole in italiano, quindi sostituzione sicura
    "salade bandans": "sala depandance",
    "bandanza": "depandance",
    "bandanze": "depandance",
    "bandanzi": "depandance",
    "bandans": "depandance",
    "bandance": "depandance",
    "pandanza": "depandance",
    "pandanze": "depandance",
    "pandanzi": "depandance",
    "pandance": "depandance",
    "pannanzi": "depandance",
    "pannanza": "depandance",
    "vergotenda": "pergotenda",
    "bergotenda": "pergotenda",
    "per godenda": "pergotenda",
    "pergo tenda": "pergotenda",
}
try:
    import json as _json
    STT_TARGET_ALIASES.update(_json.loads(os.getenv("STT_TARGET_ALIASES_EXTRA", "{}")))
except Exception:
    pass

# Chiavi AMBIGUE: parole/frasi italiane legittime. MAI sostituite in modo
# deterministico globale ("mal di pancia", "dipendenza dal caffè", "locale di
# tendenza", "scuola della danza") — restano attive solo nella entity resolution
# HOME_CONTROL e come hint per il normalizzatore LLM.
STT_ALIAS_UNSAFE = {"di pancia", "dipendenza", "di tendenza", "della danza"}

# Keywords cache TTL
KEYWORDS_CACHE_TTL = int(os.getenv("KEYWORDS_CACHE_TTL", "300"))

# NOTE: I parametri VECTOR_*/CHROMA_*/CONTEXT_SEARCH_LIMITS sono stati
# rimossi insieme al vector store locale. La memoria semantica e' su
# mem0-stack (consumer plugin Hermes), che ha il suo proprio tuning.

# ===========================================================================
# LOCATION MEMORY LIMITS
# ===========================================================================
LOCATION_MEMORY_DEFAULTS = {
    "hot_minutes": int(os.getenv("LOC_MEM_HOT_MINUTES", "30")),
    "warm_hours": int(os.getenv("LOC_MEM_WARM_HOURS", "24")),
    "cold_days": int(os.getenv("LOC_MEM_COLD_DAYS", "7")),
    "max_tokens_per_location": int(os.getenv("LOC_MEM_MAX_TOKENS", "500")),
    "max_longterm_facts": int(os.getenv("LOC_MEM_MAX_FACTS", "5")),
    "max_hot_events": int(os.getenv("LOC_MEM_MAX_HOT_EVENTS", "10")),
}

# ===========================================================================
# VOICE RECOGNITION
# ===========================================================================
VOICE_MODELS_DIR = os.getenv("VOICE_MODELS_DIR", "/app/data/voice_models")
VOICE_SIMILARITY_THRESHOLD = float(os.getenv("VOICE_SIMILARITY_THRESHOLD", "0.70"))
VOICE_MIN_ENROLLMENT_SAMPLES = int(os.getenv("VOICE_MIN_ENROLLMENT_SAMPLES", "24"))

# ===========================================================================
# DATABASE LIMITS
# ===========================================================================
OTP_EXPIRY_SECONDS = int(os.getenv("OTP_EXPIRY_SECONDS", "900"))
CHAT_MEMORY_MAX_AGE = int(os.getenv("CHAT_MEMORY_MAX_AGE", "86400"))
AUTO_LEARN_FREQUENCY_THRESHOLD = int(os.getenv("AUTO_LEARN_FREQUENCY", "5"))

# Service health
HEALTH_FAILURE_THRESHOLD = int(os.getenv("HEALTH_FAILURE_THRESHOLD", "3"))

# Main.py limits
MAX_WEIGHTED_CONTEXT_MESSAGES = int(os.getenv("MAX_WEIGHTED_CONTEXT_MESSAGES", "150"))
MAX_AUDIT_LOGS = int(os.getenv("MAX_AUDIT_LOGS", "100"))
MAX_AUDIT_LOGS_IN_REPORT = int(os.getenv("MAX_AUDIT_LOGS_IN_REPORT", "20"))
TTS_CHARS_PER_SECOND = float(os.getenv("TTS_CHARS_PER_SECOND", "10.0"))
TTS_SOUND_OFFSET = float(os.getenv("TTS_SOUND_OFFSET", "1.5"))
TTS_MIN_DURATION = float(os.getenv("TTS_MIN_DURATION", "3.0"))

# Multi-turn follow-up
FOLLOWUP_TRIGGER_BUFFER_S = float(os.getenv("FOLLOWUP_TRIGGER_BUFFER_S", "0.5"))

# Memory jobs
MEMORY_DAILY_TRIGGER_HOUR = int(os.getenv("MEMORY_DAILY_HOUR", "3"))

# Habit extraction (orchestrator -> mem0, vedi habit_extraction.py)
HABIT_LOOKBACK_DAYS = int(os.getenv("HABIT_LOOKBACK_DAYS", "30"))
HABIT_MIN_OCCURRENCES = int(os.getenv("HABIT_MIN_OCCURRENCES", "5"))
HABIT_MIN_SPAN_DAYS = int(os.getenv("HABIT_MIN_SPAN_DAYS", "14"))
HABIT_CONFIDENCE_FLOOR = float(os.getenv("HABIT_CONFIDENCE_FLOOR", "0.4"))
HABIT_DRIFT_THRESHOLD = float(os.getenv("HABIT_DRIFT_THRESHOLD", "0.05"))  # 0.05 di 24h ~= 72 min

# ===========================================================================
# PROACTIVE MONITORING THRESHOLDS (candidati per global_preferences)
# ===========================================================================
PROACTIVE_DOOR_OPEN_MINUTES = int(os.getenv("PROACTIVE_DOOR_OPEN_MINUTES", "30"))
PROACTIVE_NO_MOTION_HOURS = int(os.getenv("PROACTIVE_NO_MOTION_HOURS", "12"))
PROACTIVE_NIGHT_START = int(os.getenv("PROACTIVE_NIGHT_START", "2"))
PROACTIVE_NIGHT_END = int(os.getenv("PROACTIVE_NIGHT_END", "5"))
SECURITY_ANIMAL_LABELS = os.getenv("SECURITY_ANIMAL_LABELS", "cat,dog").split(",")

# ===========================================================================
# TTS ENGINE
# ===========================================================================
# Engine: "cosyvoice3" (CosyVoice3-0.5B su GX10, GPU) o "kokoro" (Kokoro-82M, cloud/CPU)
# Legacy: "qwen3tts" (alias per cosyvoice3), "xtts" (XTTSv2 Coqui, deprecato)
# Default: "cosyvoice3" per deploy locale (AI_BACKEND=local), "kokoro" per cloud (AI_BACKEND=api)
TTS_ENGINE = os.getenv("TTS_ENGINE", "cosyvoice3" if AI_BACKEND == "local" else "kokoro")

# --- CosyVoice3 (GX10, GPU ~3.6 GiB VRAM, zero-shot voice cloning) ---
COSYVOICE3_TTS_URL = os.getenv("COSYVOICE3_TTS_URL", os.getenv("QWEN3_TTS_URL", "http://100.98.187.12:9880"))
COSYVOICE3_TTS_VOICE = os.getenv("COSYVOICE3_TTS_VOICE", os.getenv("QWEN3_TTS_VOICE", "sofia"))
COSYVOICE3_TTS_LANGUAGE = os.getenv("COSYVOICE3_TTS_LANGUAGE", os.getenv("QWEN3_TTS_LANGUAGE", "it"))

# --- XTTSv2 (DEPRECATO — rimosso dallo stack Atomman, mantenuto per backward compat) ---
XTTS_URL = os.getenv("XTTS_URL", "http://localhost:8890")
XTTS_SPEAKER = os.getenv("XTTS_SPEAKER", "jarvis")   # nome file WAV in speakers/ (senza .wav)
XTTS_LANGUAGE = os.getenv("XTTS_LANGUAGE", "it")

# --- Kokoro (deploy cloud, CPU) ---
KOKORO_TTS_URL = os.getenv("KOKORO_TTS_URL", "http://localhost:8890")
KOKORO_TTS_VOICE = os.getenv("KOKORO_TTS_VOICE", "if_sara")

# --- Preprocessing (comune a entrambi gli engine) ---
TTS_PREPROCESS_ENABLED = os.getenv("TTS_PREPROCESS_ENABLED", "true").lower() == "true"
TTS_PREPROCESS_LLM = os.getenv("TTS_PREPROCESS_LLM", "false").lower() == "true"

# ===========================================================================
# WS AUDIO + VAD (server-side audio reception via WebSocket + Opus)
# ===========================================================================
WS_AUDIO_SESSION_TIMEOUT = int(os.getenv("WS_AUDIO_SESSION_TIMEOUT", "60"))
VAD_THRESHOLD = float(os.getenv("WEBRTC_VAD_THRESHOLD", os.getenv("VAD_THRESHOLD", "0.5")))
VAD_MIN_SILENCE_MS = int(os.getenv("WEBRTC_VAD_MIN_SILENCE_MS", os.getenv("VAD_MIN_SILENCE_MS", "700")))
VAD_MIN_SPEECH_MS = int(os.getenv("WEBRTC_VAD_MIN_SPEECH_MS", os.getenv("VAD_MIN_SPEECH_MS", "250")))

# ===========================================================================
# REDIS CONTEXT BUS + JARVIS-MEMORY (cross-system memory)
# ===========================================================================
REDIS_URL = os.environ["REDIS_URL"]  # e.g. redis://host:6379/0
# jarvis-memory (sostituisce mem0-stack dal 2026-09-29): memorie, abitudini, digest ed embedding
# per la discovery dei dispositivi. Il token del principal "orchestrator" può leggere/scrivere
# solo i profili marco, ada e shared.
JARVIS_MEMORY_URL = os.getenv("JARVIS_MEMORY_URL", "http://100.88.84.81:8210").rstrip("/")
JARVIS_MEMORY_TOKEN = os.environ["JARVIS_MEMORY_TOKEN"]


def jarvis_memory_headers() -> dict:
    return {"Authorization": f"Bearer {JARVIS_MEMORY_TOKEN}"}


# Fallback semantico sulle AZIONI (main.py): agisce solo se il match è netto, altrimenti chiede.
# Calibrate su e5 (punteggi compressi verso l'alto; con nomic erano 0.60 / 0.04).
SEMANTIC_ACT_MIN_SCORE = float(os.getenv("SEMANTIC_ACT_MIN_SCORE", "0.80"))
SEMANTIC_ACT_MIN_MARGIN = float(os.getenv("SEMANTIC_ACT_MIN_MARGIN", "0.01"))
