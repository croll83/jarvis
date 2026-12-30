"""
WebSocket Audio Handler -- Persistent bidirectional WebSocket for voice devices (AtomS3R, NabuVoice, etc.).

Protocol (unified: control + audio on a single persistent connection):
  1. Device connects: ws://.../ws/audio?device_id=...&token=...
  2. Server accepts, sends {"type":"welcome", "server_time": ...}
  3. Device sends {"type":"hello", "fw":"...", "device_id":"..."}
  4. Connection stays open (idle: only JSON keepalive / state updates)

  Audio session (within the persistent connection):
  5. Device sends {"type":"audio_start"} when wake word detected or trigger_listen received
  6. Server creates WsAudioSession, sends {"type":"ready","session_id":"..."}
  7. Device sends binary audio frames (Opus: 20ms ~30-80 bytes; PCM: 640 bytes)
  8. Silero VAD detects speech end → server sends {"type":"speech_end"}
  9. Callback on_speech_complete(device_id, pcm_bytes_16k)
  10. Audio session destroyed, but WebSocket stays open → back to step 4

  Server → Device commands:
  - {"type":"trigger_listen","silent":true}  -- trigger mic activation
  - {"type":"ping"}                          -- keepalive

  Device → Server state:
  - {"type":"state","state":"idle|listening|busy|dnd|error"}

  Device → Server audio control:
  - {"type":"audio_start","codec":"opus|pcm"}  -- begin an utterance
  - {"type":"audio_flush"}                      -- end-of-turn: deliver buffered speech NOW
                                                   (push-to-talk clients; skips the VAD silence wait)
  - {"type":"audio_end"}                        -- abort utterance, discard captured audio

  Backward compatibility:
  - If device sends binary Opus frames without "audio_start" first,
    auto-create audio session (legacy ephemeral protocol).

Notes:
  - Silero VAD loaded via onnxruntime (no torch dependency).
  - Each audio session gets its own RNN state for isolation.
  - Opus decoded to 16 kHz directly (firmware encodes at 16 kHz).
"""

import asyncio
import json
import logging
import os
import time
import uuid
from typing import Callable, Awaitable, Optional, Dict

import numpy as np
import onnxruntime as ort

import config

logger = logging.getLogger("JARVIS_WS_AUDIO")


# ---------------------------------------------------------------------------
# Opus decoder via opuslib (ctypes wrapper for libopus)
# ---------------------------------------------------------------------------
try:
    import opuslib
    _OPUS_AVAILABLE = True
except ImportError:
    logger.warning("opuslib not installed -- WS audio will not work")
    _OPUS_AVAILABLE = False


# ---------------------------------------------------------------------------
# Silero VAD via ONNX Runtime (no torch dependency)
# ---------------------------------------------------------------------------
_vad_onnx_path: Optional[str] = None


class SileroVADOnnx:
    """
    Wrapper leggero per Silero VAD ONNX.
    Mantiene lo stato RNN (h, c) e il context buffer internamente.
    Ogni sessione deve avere la propria istanza.

    IMPORTANTE: il modello Silero VAD richiede un context di 64 campioni
    prepeso all'input (per 16kHz). L'input effettivo è (1, 576) non (1, 512).
    Vedi silero_vad/utils_vad.py OnnxWrapper.__call__ per riferimento.
    """

    CONTEXT_SIZE = 64  # 64 samples context per 16kHz

    def __init__(self, model_path: str):
        opts = ort.SessionOptions()
        opts.inter_op_num_threads = 1
        opts.intra_op_num_threads = 1
        self._sess = ort.InferenceSession(
            model_path,
            providers=["CPUExecutionProvider"],
            sess_options=opts,
        )
        self._state = np.zeros((2, 1, 128), dtype=np.float32)
        self._context = np.zeros((1, self.CONTEXT_SIZE), dtype=np.float32)
        self._sr = np.array(16000, dtype=np.int64)

    def __call__(self, audio_chunk: np.ndarray) -> float:
        """
        Esegui VAD su un chunk audio float32 (512 samples @ 16kHz).
        Ritorna probabilita di speech [0.0, 1.0].
        """
        inp = audio_chunk.reshape(1, -1).astype(np.float32)

        # Prepend context (last 64 samples from previous chunk)
        inp_with_ctx = np.concatenate([self._context, inp], axis=1)

        out, new_state = self._sess.run(
            ["output", "stateN"],
            {
                "input": inp_with_ctx,
                "state": self._state,
                "sr": self._sr,
            },
        )
        self._state = new_state
        # Save last CONTEXT_SIZE samples as context for next call
        self._context = inp[:, -self.CONTEXT_SIZE:]
        return float(out[0, 0])

    def reset(self):
        """Reset stato RNN e context (per nuova sessione/utterance)."""
        self._state = np.zeros((2, 1, 128), dtype=np.float32)
        self._context = np.zeros((1, self.CONTEXT_SIZE), dtype=np.float32)


def init_vad():
    """
    Pre-carica path modello Silero VAD ONNX e verifica che funzioni.
    Chiamato dal lifespan di main.py.
    """
    global _vad_onnx_path

    # Cerca il modello ONNX nel package silero_vad installato
    import site
    candidates = []
    for sp in site.getsitepackages():
        p = os.path.join(sp, "silero_vad", "data", "silero_vad.onnx")
        if os.path.isfile(p):
            candidates.append(p)

    # Fallback: cerca in paths comuni
    if not candidates:
        common = "/usr/local/lib/python3.11/site-packages/silero_vad/data/silero_vad.onnx"
        if os.path.isfile(common):
            candidates.append(common)

    if not candidates:
        raise FileNotFoundError("Silero VAD ONNX model not found. Is silero-vad installed?")

    _vad_onnx_path = candidates[0]

    # Verifica che il modello si carichi correttamente
    test_vad = SileroVADOnnx(_vad_onnx_path)
    test_chunk = np.zeros(512, dtype=np.float32)
    prob = test_vad(test_chunk)
    logger.info(f"Silero VAD model pre-loaded (ONNX): {_vad_onnx_path} (test prob={prob:.4f})")


def _new_vad_instance() -> SileroVADOnnx:
    """Crea una nuova istanza VAD con stato RNN fresco."""
    if _vad_onnx_path is None:
        raise RuntimeError("VAD not initialized. Call init_vad() first.")
    return SileroVADOnnx(_vad_onnx_path)


# ---------------------------------------------------------------------------
# Persistent connections registry
# ---------------------------------------------------------------------------
_persistent_connections: Dict[str, "PersistentDeviceConnection"] = {}
# Task di chiusura differita delle sessioni hub su disconnessione (riferimento forte)
_disconnect_tasks: set = set()
_connections_lock = asyncio.Lock()


# ---------------------------------------------------------------------------
# WsAudioSession -- handles one speech utterance within a persistent connection
# ---------------------------------------------------------------------------
# ---------------------------------------------------------------------------
# Open voice turns
# ---------------------------------------------------------------------------
# Dopo "speech_end" il device resta in BUSY finche' non riceve "tts_done" (torna
# IDLE) o "trigger_listen" (riapre il microfono). Quando il parlato viene
# consegnato all'orchestrator, chiudere il turno diventa compito suo: se un ramo
# esce senza farlo il device resta appeso, e il watch si disconnette ~37 s dopo.
# Qui si tiene nota dei turni aperti, cosi' chi finisce di elaborare puo'
# verificare di non averne lasciato uno.
_TURN_CLOSING_COMMANDS = frozenset({"tts_done", "trigger_listen"})
_open_turns: Dict[str, float] = {}


def _turn_key(device_id: str) -> str:
    return (device_id or "").upper().strip()


def open_turn(device_id: str) -> None:
    _open_turns[_turn_key(device_id)] = time.time()


def dimentica_turno(device_id: str) -> None:
    """Il turno non aspetta piu' niente da qui (passato all'hub, annullato, chiuso dall'app)."""
    _open_turns.pop(_turn_key(device_id), None)


def is_turn_open(device_id: str) -> bool:
    return _turn_key(device_id) in _open_turns


async def close_turn_if_open(device_id: str, reason: str) -> bool:
    """Chiude con tts_done un turno rimasto aperto. True se ha dovuto farlo.

    E' la rete di sicurezza, non il modo normale di chiudere: ogni volta che
    scatta il log dice quale ramo ha lasciato il device in attesa.
    """
    key = _turn_key(device_id)
    aperto_da = _open_turns.get(key)
    if aperto_da is None:
        return False
    logger.warning(f"Device {device_id}: turno vocale lasciato aperto ({reason}) dopo "
                   f"{time.time() - aperto_da:.1f}s → tts_done di sicurezza")
    sent = await notify_tts_done(device_id)
    if not sent:
        _open_turns.pop(key, None)  # device non piu' connesso: niente da chiudere
    return True


class WsAudioSession:
    """
    Gestisce una singola sessione audio (un utterance) all'interno di una
    connessione WS persistente.

    - Riceve frame audio binari via WebSocket (Opus o PCM raw)
    - Decodifica Opus -> PCM 16 kHz mono (opuslib) oppure converte PCM int16 -> float32
    - Silero VAD su chunk da 512 samples @ 16 kHz
    - Detecta speech start (min_speech_ms) -> speech end (min_silence_ms)
    - Chiama callback con PCM 16 kHz concatenato
    """

    # Opus frame size: 320 samples = 20ms @ 16 kHz
    OPUS_FRAME_SAMPLES = 320
    # VAD chunk size: 512 samples @ 16 kHz = 32ms
    VAD_CHUNK_SIZE = 512

    def __init__(
        self,
        device_id: str,
        on_speech_complete: Callable[[str, bytes], Awaitable[None]],
        session_id: Optional[str] = None,
        codec: str = "opus",
    ):
        self.device_id = device_id
        self.session_id = session_id or uuid.uuid4().hex[:12]
        self.on_speech_complete = on_speech_complete
        self.codec = codec  # "opus" (AtomS3R) or "pcm" (NabuVoice)

        # Config
        self._timeout = getattr(config, 'WS_AUDIO_SESSION_TIMEOUT', 60)
        self._vad_threshold = config.VAD_THRESHOLD
        self._min_silence_ms = config.VAD_MIN_SILENCE_MS
        self._min_speech_ms = config.VAD_MIN_SPEECH_MS

        # Opus decoder: 16 kHz mono (only needed for Opus codec)
        if codec == "opus" and _OPUS_AVAILABLE:
            self._opus_decoder = opuslib.Decoder(16000, 1)
        else:
            self._opus_decoder = None

        # VAD state (per-session ONNX instance per RNN state isolation)
        self._vad = _new_vad_instance()

        # Audio buffer (16 kHz PCM float32)
        self._audio_buffer: list[np.ndarray] = []
        self._vad_chunk_buffer = np.array([], dtype=np.float32)

        # Speech state
        self._speech_started = False
        self._speech_frames = 0   # frames con speech consecutivo
        self._silence_frames = 0  # frames con silenzio consecutivo dopo speech
        self._speech_start_time: Optional[float] = None

        # Timing
        self._created_at = time.time()
        self._last_audio_at: Optional[float] = None
        self._closed = False

        # Stats
        self._frames_received = 0

        # Giro a turni (giro.Limiti): entro quanto deve cominciare la voce, tetto della frase
        self.limiti = None
        self.fine: Optional[str] = None          # "frase" | "silenzio" | "tetto"
        self.voce_dopo_ms: Optional[int] = None  # inizio della voce, dall'inizio dell'ascolto
        self._coda = None                        # ultimi ms del pre-roll, prima del primo frame
        self._ascolto_ms = 0.0

    def imponi(self, limiti, coda: Optional[bytes] = None) -> None:
        self.limiti = limiti
        if limiti.parlato_min_ms:
            self._min_speech_ms = limiti.parlato_min_ms
        if coda:
            self._coda = np.frombuffer(coda, dtype=np.int16).astype(np.float32) / 32768.0

    def _oltre_i_limiti(self) -> bool:
        lim = self.limiti
        if lim is None:
            return False
        if not self._speech_started:
            # Una voce appena cominciata ha il tempo di diventare parlato (o un rumore)
            attesa = lim.attesa_voce_ms + (self._min_speech_ms * 2 if self._speech_frames else 0)
            if self._ascolto_ms >= attesa:
                self.fine = "silenzio"
                return True
        elif lim.frase_max_ms and self._ascolto_ms >= lim.frase_max_ms:
            self.fine = "tetto"
            return True
        return False

    def rete_ferma(self, margine_ms: float, fermo_ms: float, lenta_ms: float) -> Optional[str]:
        """I limiti contano l'audio ricevuto: qui l'orologio vero, per quando l'audio non arriva.
        Finche' l'audio scorre decidono loro: il microfono degli occhiali parte anche 1,5 s dopo
        live_listen, e chi parla in tempo non va tagliato. Comunque non oltre `lenta_ms` in piu'."""
        lim = self.limiti
        if lim is None or self._closed or self.fine is not None:
            return None
        ora = time.time()
        aperto = (ora - self._created_at) * 1000
        fermo = (ora - (self._last_audio_at or self._created_at)) * 1000
        if not self._speech_started:
            if aperto >= lim.attesa_voce_ms + (margine_ms if fermo >= margine_ms else lenta_ms):
                return "silenzio"
        elif fermo >= fermo_ms:
            return "audio fermo"
        elif lim.frase_max_ms and aperto >= lim.frase_max_ms + lenta_ms:
            return "tetto"
        return None

    def decode_opus_frame(self, opus_data: bytes) -> Optional[np.ndarray]:
        """
        Decode one Opus frame to PCM float32 at 16 kHz.
        Returns None if decoder not available or decode error.
        """
        if not self._opus_decoder:
            return None
        try:
            pcm_bytes = self._opus_decoder.decode(opus_data, self.OPUS_FRAME_SAMPLES)
            pcm_int16 = np.frombuffer(pcm_bytes, dtype=np.int16)
            pcm_float = pcm_int16.astype(np.float32) / 32768.0

            if self._frames_received % 50 == 1:
                rms = float(np.sqrt(np.mean(pcm_float ** 2)))
                logger.info(f"[{self.session_id}] Decoded Opus frame #{self._frames_received}: "
                            f"{len(pcm_bytes)} bytes -> {len(pcm_int16)} samples, "
                            f"RMS={rms:.4f}, max={float(np.max(np.abs(pcm_float))):.4f}")

            return pcm_float
        except Exception as e:
            if self._frames_received <= 3:
                logger.warning(f"[{self.session_id}] Opus decode error on frame "
                               f"#{self._frames_received}: {e}")
            return None

    def decode_pcm_frame(self, raw_data: bytes) -> Optional[np.ndarray]:
        """
        Convert raw 16-bit PCM bytes to float32.
        NabuVoice sends 640-byte frames (320 samples × 2 bytes) at 16 kHz mono.
        """
        pcm_int16 = np.frombuffer(raw_data, dtype=np.int16)
        pcm_float = pcm_int16.astype(np.float32) / 32768.0

        if self._frames_received % 50 == 1:
            rms = float(np.sqrt(np.mean(pcm_float ** 2)))
            logger.info(f"[{self.session_id}] PCM frame #{self._frames_received}: "
                        f"{len(raw_data)} bytes -> {len(pcm_int16)} samples, "
                        f"RMS={rms:.4f}, max={float(np.max(np.abs(pcm_float))):.4f}")

        return pcm_float

    def process_audio(self, pcm_float: np.ndarray) -> bool:
        """
        Feed PCM float32 to VAD. Returns True when speech is complete.
        """
        chunk_duration_ms = (self.VAD_CHUNK_SIZE / 16000) * 1000  # 32ms

        self._vad_chunk_buffer = np.concatenate([self._vad_chunk_buffer, pcm_float])

        while len(self._vad_chunk_buffer) >= self.VAD_CHUNK_SIZE:
            chunk = self._vad_chunk_buffer[:self.VAD_CHUNK_SIZE]
            self._vad_chunk_buffer = self._vad_chunk_buffer[self.VAD_CHUNK_SIZE:]

            speech_prob = self._vad(chunk)
            is_speech = speech_prob > self._vad_threshold
            self._ascolto_ms += chunk_duration_ms

            if self._frames_received % 50 == 1:
                logger.info(f"[{self.session_id}] VAD prob={speech_prob:.3f} "
                            f"thresh={self._vad_threshold} is_speech={is_speech} "
                            f"started={self._speech_started} "
                            f"speech_f={self._speech_frames} sil_f={self._silence_frames}")

            if is_speech:
                self._silence_frames = 0
                self._speech_frames += 1
                self._audio_buffer.append(chunk)

                if not self._speech_started:
                    total_speech_ms = self._speech_frames * chunk_duration_ms
                    if total_speech_ms >= self._min_speech_ms:
                        self._speech_started = True
                        self._speech_start_time = time.time()
                        if self.voce_dopo_ms is None:
                            self.voce_dopo_ms = max(0, int(self._ascolto_ms - total_speech_ms))
                        logger.info(f"Speech started in session {self.session_id}")
            else:
                self._speech_frames = 0

                if self._speech_started:
                    self._audio_buffer.append(chunk)
                    self._silence_frames += 1

                    total_silence_ms = self._silence_frames * chunk_duration_ms
                    if total_silence_ms >= self._min_silence_ms:
                        logger.info(f"Speech ended in session {self.session_id} "
                                    f"(silence {total_silence_ms:.0f}ms)")
                        self.fine = "frase"
                        return True
                else:
                    lead_in_chunks = int(300 / chunk_duration_ms)
                    self._audio_buffer.append(chunk)
                    if len(self._audio_buffer) > lead_in_chunks:
                        self._audio_buffer = self._audio_buffer[-lead_in_chunks:]

            if self._oltre_i_limiti():
                return True

        return False

    async def deliver_speech(self):
        """Concatena buffer, converte a PCM 16-bit bytes, chiama callback."""
        if not self._audio_buffer:
            return

        if self._coda is not None and (self.voce_dopo_ms or 0) < 150:
            # Parlava gia' alla wake: la prima sillaba e' nella coda del pre-roll
            self._audio_buffer.insert(0, self._coda)
        self._coda = None
        full_pcm = np.concatenate(self._audio_buffer)
        duration_s = len(full_pcm) / 16000

        logger.info(f"Delivering speech from session {self.session_id}: "
                    f"{duration_s:.1f}s, {len(full_pcm)} samples, "
                    f"codec={self.codec}, frames_received={self._frames_received}")

        pcm_int16 = (full_pcm * 32767).clip(-32768, 32767).astype(np.int16)
        pcm_bytes = pcm_int16.tobytes()

        # Reset audio state for potential next utterance on same connection
        self._audio_buffer = []
        self._speech_started = False
        self._speech_frames = 0
        self._silence_frames = 0

        # Da qui il device aspetta una risposta: il turno e' dell'orchestrator
        open_turn(self.device_id)
        try:
            await self.on_speech_complete(self.device_id, pcm_bytes)
        except Exception as e:
            logger.error(f"Error in speech callback for session {self.session_id}: {e}",
                         exc_info=True)
            await close_turn_if_open(self.device_id, f"eccezione nella callback: {e}")


# ---------------------------------------------------------------------------
# PersistentDeviceConnection
# ---------------------------------------------------------------------------
class PersistentDeviceConnection:
    """
    Represents a persistent WebSocket connection to one voice device (AtomS3R, NabuVoice, etc.).
    Manages the lifecycle of multiple audio sessions over a single connection.
    """

    def __init__(self, device_id: str, websocket, on_speech_complete):
        self.device_id = device_id
        self.websocket = websocket
        self.on_speech_complete = on_speech_complete
        self.connected_at = time.time()
        self.last_state: Optional[str] = None
        self.last_state_at: Optional[float] = None
        self.last_pong_at: Optional[float] = None
        self.firmware_version: Optional[str] = None
        self.device_type: str = "AtomS3R"  # Determined from hello message firmware version
        self.audio_session: Optional[WsAudioSession] = None
        self._last_session_ended_at: float = 0.0  # cooldown per stray frames post-session
        self._coda_giro_fino: float = 0.0  # frame ancora in arrivo dopo un ascolto del giro
        self._closed = False

    async def send_command(self, command: dict) -> bool:
        """Send a JSON command to the device. Returns False if send fails."""
        if self._closed:
            return False
        try:
            await self.websocket.send_json(command)
            if command.get("type") in _TURN_CLOSING_COMMANDS:
                _open_turns.pop(_turn_key(self.device_id), None)
            if command.get("type") == "trigger_listen":
                import giro
                giro.su_microfono_riaperto(self.device_id)
            return True
        except Exception as e:
            logger.warning(f"Control WS send failed for {self.device_id}: {e}")
            self._closed = True
            return False

    async def trigger_listen(self, silent: bool = True) -> bool:
        """
        Send trigger_listen command to device.
        silent=True: multi-turn follow-up (no wake sound, no speaker suppress)
        silent=False: remote enrollment (play wake sound)
        """
        return await self.send_command({
            "type": "trigger_listen",
            "silent": silent,
        })

    def start_audio_session(self, codec: str = "opus") -> WsAudioSession:
        """Create a new audio session within this persistent connection."""
        session = WsAudioSession(
            device_id=self.device_id,
            on_speech_complete=self.on_speech_complete,
            codec=codec,
        )
        self.audio_session = session
        return session

    def end_audio_session(self):
        """End the current audio session (connection stays open)."""
        if self.audio_session:
            if self.audio_session.limiti is not None:
                self._coda_giro_fino = time.time() + 10.0
            self.audio_session._closed = True
            self.audio_session = None
            self._last_session_ended_at = time.time()


# ---------------------------------------------------------------------------
# WebSocket endpoint handler (persistent)
# ---------------------------------------------------------------------------
async def ws_audio_endpoint(
    websocket,
    device_id: str,
    token: str,
    on_speech_complete: Callable[[str, bytes], Awaitable[None]],
):
    """
    FastAPI WebSocket endpoint handler for persistent device connection.

    Supports both:
    - New persistent protocol (hello → idle → audio_start → opus → speech_end → idle → ...)
    - Legacy ephemeral protocol (connect → opus frames immediately → speech_end → disconnect)
    """
    from starlette.websockets import WebSocketState

    # 1. Validate token
    if config.DEVICE_API_TOKEN and token != config.DEVICE_API_TOKEN:
        logger.warning(f"WS audio: invalid token from device {device_id}")
        await websocket.close(code=4001, reason="Invalid token")
        return

    if not device_id:
        await websocket.close(code=4002, reason="Missing device_id")
        return

    # Note: opuslib is only needed for Opus codec devices (AtomS3R).
    # PCM codec devices (NabuVoice) work without it.
    if not _OPUS_AVAILABLE:
        logger.warning("WS audio: opuslib not installed — only PCM codec devices will work")

    # 2. Close previous connection for this device (if any)
    async with _connections_lock:
        old_conn = _persistent_connections.pop(device_id, None)
    if old_conn:
        old_conn._closed = True
        logger.info(f"Replacing previous persistent connection for device {device_id}")

    # 3. Accept WebSocket and create persistent connection
    await websocket.accept()

    conn = PersistentDeviceConnection(
        device_id=device_id,
        websocket=websocket,
        on_speech_complete=on_speech_complete,
    )

    # Register in persistent connections
    async with _connections_lock:
        _persistent_connections[device_id] = conn

    logger.info(f"Persistent WS connection established for device {device_id}")

    # 4. Send welcome. live_on_wake (Fase 3): il peer (wakeword-server, app) lo tiene in
    # cache e chiede il live alla wake/al tap solo se e' vero; l'orchestrator ricontrolla
    # comunque a ogni live_start.
    # wake_voice_gate: il wakeword-server (in modalita' auto) manda il pre-roll e aspetta il
    # verdetto wake_gate prima di ogni wake solo se e' vero.
    welcome = {"type": "welcome", "server_time": time.time(),
               "wake_voice_gate": bool(config.WAKE_VOICE_GATE)}
    try:
        from main import live_on_wake_enabled
        welcome["live_on_wake"] = bool(live_on_wake_enabled(device_id))
    except Exception as e:
        logger.debug(f"Device {device_id}: live_on_wake per il welcome non calcolabile: {e}")
        welcome["live_on_wake"] = False
    await conn.send_command(welcome)

    # 5. Main receive loop (persistent — stays open until device disconnects)
    is_persistent = False  # Will be set to True when we receive "hello" or "audio_start"
    legacy_session_started = False  # For backward compat with ephemeral protocol

    try:
        last_activity = time.time()

        while not conn._closed:
            # Keepalive timeout: 120s of no activity → send ping
            # Hard timeout: 300s of no activity → close
            now = time.time()
            idle_seconds = now - last_activity

            # Audio session timeout check
            if conn.audio_session and not conn.audio_session._closed:
                session_elapsed = now - conn.audio_session._created_at
                if session_elapsed > conn.audio_session._timeout:
                    logger.warning(f"Audio session {conn.audio_session.session_id} timed out "
                                   f"after {session_elapsed:.0f}s")
                    # Deliver partial speech if any
                    if await _ascolto_del_giro_scaduto(conn, "sessione scaduta"):
                        continue
                    had_speech = (conn.audio_session._speech_started
                                  and conn.audio_session._audio_buffer)
                    if had_speech:
                        try:
                            await websocket.send_json({"type": "speech_end"})
                        except Exception:
                            pass
                        await conn.audio_session.deliver_speech()
                    conn.end_audio_session()
                    if not had_speech:
                        await conn.send_command({"type": "tts_done"})
                        logger.info(f"Device {device_id}: session timeout without speech → tts_done")
                    if not is_persistent:
                        break  # Legacy mode: close after session ends

                # No-audio timeout within session (10s)
                if conn.audio_session and conn.audio_session._last_audio_at:
                    audio_silence = now - conn.audio_session._last_audio_at
                    if audio_silence > 10.0:
                        logger.warning(f"Audio session {conn.audio_session.session_id}: "
                                       f"no audio for {audio_silence:.0f}s")
                        if await _ascolto_del_giro_scaduto(conn, "audio interrotto"):
                            continue
                        had_speech = (conn.audio_session._speech_started
                                      and conn.audio_session._audio_buffer)
                        if had_speech:
                            try:
                                await websocket.send_json({"type": "speech_end"})
                            except Exception:
                                pass
                            await conn.audio_session.deliver_speech()
                        conn.end_audio_session()
                        if not had_speech:
                            await conn.send_command({"type": "tts_done"})
                            logger.info(f"Device {device_id}: no-audio timeout → tts_done")
                        if not is_persistent:
                            break

            # Keepalive for persistent connections
            if is_persistent and idle_seconds > 120:
                sent = await conn.send_command({"type": "ping"})
                if not sent:
                    break
                last_activity = time.time()

            # Receive message with timeout
            try:
                message = await asyncio.wait_for(
                    websocket.receive(), timeout=5.0
                )
            except asyncio.TimeoutError:
                continue

            last_activity = time.time()

            # Handle WebSocket disconnect
            if message.get("type") == "websocket.disconnect":
                logger.info(f"Device {device_id}: WebSocket disconnected")
                break

            # Handle binary message (audio frame: Opus or PCM)
            if "bytes" in message and message["bytes"]:
                audio_data = message["bytes"]

                # Auto-create session if binary arrives without audio_start (legacy compat)
                if not conn.audio_session:
                    if time.time() < conn._coda_giro_fino:
                        continue  # coda di un ascolto del giro a turni: non e' un turno nuovo
                    # Cooldown: ignore stray frames arriving shortly after a session ends
                    # (prevents spurious legacy sessions from leftover device frames)
                    if conn._last_session_ended_at and (time.time() - conn._last_session_ended_at) < 2.0:
                        logger.debug(f"Device {device_id}: ignoring stray binary frame "
                                     f"({time.time() - conn._last_session_ended_at:.1f}s after session end)")
                        continue
                    if not legacy_session_started:
                        logger.info(f"Device {device_id}: legacy mode — auto-creating audio session on first binary frame")
                        legacy_session_started = True
                    session = conn.start_audio_session()
                    await websocket.send_json({"type": "ready", "session_id": session.session_id})
                    logger.info(f"Audio session {session.session_id} auto-started for device {device_id}")

                session = conn.audio_session
                if session and not session._closed:
                    session._last_audio_at = time.time()
                    session._frames_received += 1

                    if session._frames_received <= 3 or session._frames_received % 500 == 0:
                        logger.info(f"[{session.session_id}] {session.codec.upper()} frame "
                                    f"#{session._frames_received}: "
                                    f"{len(audio_data)} bytes")

                    # Decode based on codec
                    if session.codec == "pcm":
                        pcm_float = session.decode_pcm_frame(audio_data)
                    else:
                        pcm_float = session.decode_opus_frame(audio_data)
                    if pcm_float is None:
                        continue

                    speech_complete = session.process_audio(pcm_float)

                    if speech_complete and session.fine != "frase":
                        # Giro a turni: nessuna voce in tempo, o una frase che non finisce
                        logger.info(f"[{session.session_id}] ascolto chiuso: {session.fine} dopo "
                                    f"{session._ascolto_ms:.0f}ms")
                        conn.end_audio_session()
                        await _ascolto_vuoto(conn, session.fine)
                        continue

                    if speech_complete:
                        try:
                            await websocket.send_json({"type": "speech_end"})
                        except Exception:
                            pass

                        await session.deliver_speech()
                        conn.end_audio_session()

                        if not is_persistent:
                            break  # Legacy mode: close after speech

            # Handle text message (JSON control)
            elif "text" in message and message["text"]:
                try:
                    ctrl = json.loads(message["text"])
                    msg_type = ctrl.get("type", "")

                    if msg_type == "hello":
                        # Device announces persistent mode
                        is_persistent = True
                        conn.firmware_version = ctrl.get("fw", "unknown")
                        # device_type esplicito dal client (client android lo manda nel
                        # hello); fallback: euristica sulla stringa firmware
                        _known_types = {"AtomS3R", "NabuVoice", "AndroidPhone", "AndroidWear", "iPad"}
                        _explicit_type = ctrl.get("device_type")
                        fw_lower = conn.firmware_version.lower()
                        if _explicit_type in _known_types:
                            conn.device_type = _explicit_type
                        elif "voicepe" in fw_lower or "nabuvoice" in fw_lower:
                            conn.device_type = "NabuVoice"
                        elif fw_lower.startswith("android"):
                            conn.device_type = "AndroidPhone"
                        else:
                            conn.device_type = "AtomS3R"
                        logger.info(f"Device {device_id}: persistent mode (fw={conn.firmware_version}, type={conn.device_type})")

                        # Auto-register device if not already in database + update heartbeat
                        # (device_type persistito: i device già registrati si riclassificano
                        # alla riconnessione)
                        try:
                            from database import get_voice_device, register_unknown_voice_device, update_voice_device_heartbeat
                            dev = get_voice_device(device_id)
                            if not dev:
                                # App: watch e occhiali col device_id loro dicono il telefono
                                # (parent_device_id) e cosa sono (device_kind): default dal telefono
                                _parent = ctrl.get("parent_device_id")
                                _kind = ctrl.get("device_kind")
                                dev = register_unknown_voice_device(
                                    device_id=device_id,
                                    firmware_version=conn.firmware_version,
                                    device_type=conn.device_type,
                                    parent_device_id=_parent if isinstance(_parent, str) else None,
                                    device_kind=_kind if isinstance(_kind, str) else None,
                                )
                                logger.info(f"Device {device_id}: auto-registered in database "
                                            f"(type={conn.device_type}, fw={conn.firmware_version}, "
                                            f"internal_speaker={dev.use_internal_speaker}, "
                                            f"forced_user={dev.forced_user_id}, parent={_parent!r})")
                            else:
                                # Update last_seen_at on WS connect (keeps device online)
                                update_voice_device_heartbeat(
                                    device_id=device_id,
                                    firmware_version=conn.firmware_version,
                                    device_type=conn.device_type,
                                )
                        except Exception as e:
                            logger.error(f"Device {device_id}: auto-registration failed: {e}")
                            dev = None

                        # Device reconnected — clean up stale live session if any
                        try:
                            from main import get_live_session, end_live_session
                            stale_session = get_live_session(device_id)
                            if stale_session:
                                logger.warning(f"Device {device_id}: stale live session detected on reconnect — ending it")
                                await end_live_session(device_id, reason="device_reconnect")
                        except Exception as e:
                            logger.debug(f"Device {device_id}: live session cleanup on hello: {e}")
                        # Clean up stale AI Agent follow-up
                        try:
                            from main import _ai_agent_followup, _ai_agent_followup_triggered
                            _ai_agent_followup.pop(device_id, None)
                            _ai_agent_followup_triggered.discard(device_id)
                        except Exception:
                            pass

                        # Push saved config to device (sensitivity, volume, speaker type, etc.)
                        try:
                            if dev is None:
                                from database import get_voice_device
                                dev = get_voice_device(device_id)
                            if dev:
                                config_msg = {"type": "config_update"}
                                if dev.wake_word_sensitivity is not None:
                                    config_msg["wake_word_sensitivity"] = dev.wake_word_sensitivity
                                if dev.speaker_volume is not None:
                                    config_msg["speaker_volume"] = dev.speaker_volume
                                # Tell device whether to use internal speaker for TTS
                                config_msg["speaker_type"] = "internal" if dev.use_internal_speaker else "alexa"
                                await conn.send_command(config_msg)
                                logger.info(f"Device {device_id}: pushed saved config "
                                            f"(sensitivity={dev.wake_word_sensitivity}, "
                                            f"volume={dev.speaker_volume}, "
                                            f"speaker_type={'internal' if dev.use_internal_speaker else 'alexa'})")
                        except Exception as e:
                            logger.debug(f"Device {device_id}: config push on hello failed: {e}")

                    elif msg_type == "audio_start":
                        # Device wants to start an audio session
                        is_persistent = True  # Confirm persistent mode
                        # Un turno durante una sessione hub vuol dire che il device ne e' uscito:
                        # chiusa in silenzio, il turno prosegue normale (D2, prima che arrivi il parlato).
                        # Origine wake/tap: niente live_session_end e smute in background.
                        from main import has_hub_live_session, end_hub_session_for_turn
                        if has_hub_live_session(device_id):
                            await end_hub_session_for_turn(device_id)
                        if conn.audio_session and not conn.audio_session._closed:
                            logger.warning(f"Device {device_id}: audio_start while session active — ending previous")
                            # Don't send tts_done here — device is already starting a new session
                            conn.end_audio_session()

                        # Update last_seen_at on every voice interaction
                        try:
                            from database import update_voice_device_heartbeat
                            update_voice_device_heartbeat(device_id=device_id)
                        except Exception:
                            pass

                        # Parse codec: "pcm" (NabuVoice) or "opus" (AtomS3R, default)
                        codec = ctrl.get("codec", "opus")
                        session = conn.start_audio_session(codec=codec)
                        import giro
                        _limiti = giro.su_audio_start(device_id)
                        if _limiti is not None:
                            session.imponi(_limiti)
                        await websocket.send_json({"type": "ready", "session_id": session.session_id})
                        logger.info(f"Audio session {session.session_id} started for device {device_id} (codec={codec})")

                    elif msg_type == "audio_end":
                        # Device voluntarily ends audio session (user pressed button)
                        # Kill immediately — do NOT process/deliver any speech
                        import giro
                        giro.annulla(device_id, "audio_end")
                        if conn.audio_session and not conn.audio_session._closed:
                            conn.end_audio_session()
                            await conn.send_command({"type": "tts_done"})
                            logger.info(f"Device {device_id}: audio session killed by device (audio_end)")

                    elif msg_type == "audio_flush":
                        # Explicit end-of-turn from push-to-talk clients (phone/watch:
                        # e.g. second tap on the mic). Unlike audio_end (which aborts and
                        # discards), audio_flush DELIVERS the speech captured so far
                        # immediately, without waiting for Silero VAD to detect trailing
                        # silence — giving a snappy "release = send now" UX.
                        sess = conn.audio_session
                        if sess and not sess._closed:
                            had_speech = sess._speech_started and bool(sess._audio_buffer)
                            if had_speech:
                                try:
                                    await websocket.send_json({"type": "speech_end"})
                                except Exception:
                                    pass
                                await sess.deliver_speech()
                                conn.end_audio_session()
                                logger.info(f"Device {device_id}: audio_flush → delivered buffered speech")
                            elif sess.limiti is not None:
                                # Giro a turni: secondo tap senza aver parlato
                                conn.end_audio_session()
                                await _ascolto_vuoto(conn, "silenzio")
                            else:
                                # Nothing captured (tap on silence) → don't hang the session.
                                conn.end_audio_session()
                                await conn.send_command({"type": "tts_done"})
                                logger.info(f"Device {device_id}: audio_flush without speech → tts_done")

                    elif msg_type == "speaker_stop":
                        # Double-tap emergency stop: stop the speaker associated with this device
                        logger.info(f"Device {device_id}: speaker_stop (double-tap)")
                        import giro
                        giro.annulla(device_id, "speaker_stop")

                        # If device is in a live session, end it
                        try:
                            from main import get_live_session, end_live_session
                            if get_live_session(device_id):
                                logger.info(f"Device {device_id}: speaker_stop during live session — ending session")
                                await end_live_session(device_id, reason="button_stop")
                                # end_live_session sends live_session_end and tts_done
                                # Skip normal speaker_stop flow
                                continue
                        except Exception as e:
                            logger.error(f"Live session check on speaker_stop failed: {e}")

                        try:
                            from database import get_voice_device
                            from integrations import mute_speaker_for_stop
                            dev = get_voice_device(device_id)
                            if dev and dev.output_speaker and dev.location_id:
                                loc = dev.location_id
                                spk = dev.output_speaker
                                # Alexa TTS (notify.alexa_media) is a cloud-driven behavior
                                # that cannot be interrupted via media_stop or play_media.
                                # Strategy: mute immediately, auto-unmute when speak() is called next.
                                await mute_speaker_for_stop(loc, spk)
                                # Clear speaking_state for this device's room
                                from main import speaking_state, speaking_state_lock
                                async with speaking_state_lock:
                                    room = dev.friendly_name
                                    if room and room in speaking_state:
                                        del speaking_state[room]
                                        logger.info(f"Cleared speaking_state for room: {room}")
                            else:
                                logger.warning(f"speaker_stop: device {device_id} has no output_speaker configured")
                            # Cancel any pending post-TTS task (multi-turn trigger, etc.)
                            from main import cancel_pending_tts_task
                            cancel_pending_tts_task(device_id)
                        except Exception as e:
                            logger.error(f"speaker_stop failed for device {device_id}: {e}")
                        # Tell device to go back to IDLE
                        await conn.send_command({"type": "tts_done"})

                    elif msg_type == "live_session_end":
                        # Sessione live sull'hub chiusa dal device o dal suo wakeword-server
                        # (tap, hangup dell'hub, hub che rifiuta o non risponde).
                        reason = str(ctrl.get("reason") or "unknown")
                        detail = str(ctrl.get("detail") or "")[:80] or None
                        logger.info(f"Device {device_id}: live_session_end ({reason}"
                                    f"{'/' + detail if detail else ''}, call_id={ctrl.get('call_id')})")
                        try:
                            from main import handle_device_live_session_end
                            await handle_device_live_session_end(device_id, ctrl.get("call_id"), reason,
                                                                 detail=detail)
                        except Exception as e:
                            logger.error(f"live_session_end failed for device {device_id}: {e}")

                    elif msg_type == "live_start":
                        # Fase 3: wake o tap che chiede subito la sessione hub. In un task: il voice
                        # ID sul pre-roll (fino a 600 ms) non deve fermare questo loop, che intanto
                        # deve poter ricevere il live_cancel.
                        is_persistent = True
                        from main import handle_live_start
                        _spawn_live_task(handle_live_start(device_id, ctrl), device_id, "live_start")

                    elif msg_type == "live_cancel":
                        try:
                            from main import handle_live_cancel
                            if await handle_live_cancel(device_id, ctrl.get("req_id")) \
                                    and conn.audio_session is not None and conn.audio_session.limiti is not None:
                                conn.end_audio_session()
                        except Exception as e:
                            logger.error(f"live_cancel failed for device {device_id}: {e}")

                    elif msg_type == "phrase_confirm_reply":
                        import giro
                        giro.risposta_dal_tocco(device_id, ctrl)

                    elif msg_type == "live_session_active":
                        try:
                            from main import handle_live_session_active
                            await handle_live_session_active(device_id, ctrl.get("call_id"))
                        except Exception as e:
                            logger.error(f"live_session_active failed for device {device_id}: {e}")

                    elif msg_type == "wake_preroll":
                        # Shadow / cancello vocale sul pre-roll di una wake classica (wakeword-server)
                        is_persistent = True
                        from main import handle_wake_preroll
                        _spawn_live_task(handle_wake_preroll(device_id, ctrl), device_id, "wake_preroll")

                    elif msg_type == "state":
                        state = ctrl.get("state", "unknown")
                        conn.last_state = state
                        conn.last_state_at = time.time()
                        logger.debug(f"Device {device_id} state: {state}")

                    elif msg_type == "volume_change":
                        direction = ctrl.get("direction", "up")
                        logger.info(f"Device {device_id}: volume_change {direction}")
                        try:
                            await _handle_volume_change(device_id, direction)
                        except Exception as e:
                            logger.error(f"volume_change failed for {device_id}: {e}")

                    elif msg_type == "pong":
                        conn.last_pong_at = time.time()

                    elif msg_type == "end":
                        # Legacy: client requested end
                        logger.info(f"Device {device_id}: end requested")
                        break

                except json.JSONDecodeError:
                    pass

    except Exception as e:
        if not conn._closed:
            logger.error(f"WS error for device {device_id}: {e}")

    finally:
        import giro
        if _persistent_connections.get(device_id) is conn:
            giro.annulla(device_id, "device disconnesso")
        # Deliver partial speech if audio session was active
        if (conn.audio_session and conn.audio_session._speech_started and conn.audio_session._audio_buffer
                and conn.audio_session.limiti is None):
            logger.info(f"Device {device_id}: delivering partial speech on disconnect")
            try:
                await websocket.send_json({"type": "speech_end"})
            except Exception:
                pass
            await conn.audio_session.deliver_speech()

        conn._closed = True
        conn.end_audio_session()
        _open_turns.pop(_turn_key(device_id), None)

        # Remove from persistent connections
        _was_current = False
        async with _connections_lock:
            if _persistent_connections.get(device_id) is conn:
                del _persistent_connections[device_id]
                _was_current = True

        # Sessione hub ancora aperta su un device sparito: se non torna entro la grazia
        # la si chiude (e la stanza si smuta), vedi main.handle_hub_device_disconnect.
        if _was_current:
            try:
                from main import get_live_session, handle_hub_device_disconnect
                _hub = get_live_session(device_id)
                if _hub is not None:
                    _t = asyncio.create_task(handle_hub_device_disconnect(device_id, _hub.hub_call_id))
                    _disconnect_tasks.add(_t)
                    _t.add_done_callback(_disconnect_tasks.discard)
            except Exception as e:
                logger.debug(f"Device {device_id}: hub session check on disconnect: {e}")

        # Clean up AI Agent follow-up tracker
        try:
            from main import _ai_agent_followup, _ai_agent_followup_triggered
            _ai_agent_followup.pop(device_id, None)
            _ai_agent_followup_triggered.discard(device_id)
        except Exception:
            pass

        # Close WebSocket
        try:
            if websocket.client_state == WebSocketState.CONNECTED:
                await websocket.close()
        except Exception:
            pass

        duration = time.time() - conn.connected_at
        logger.info(f"Device {device_id} disconnected "
                    f"(was connected {duration:.0f}s, persistent={is_persistent})")


async def _ascolto_vuoto(conn: "PersistentDeviceConnection", motivo: str) -> None:
    """Ascolto del giro a turni finito senza una frase; senza piu' un giro il device va a riposo."""
    import giro
    if not await giro.su_ascolto_vuoto(conn.device_id, motivo):
        await conn.send_command({"type": "tts_done"})


async def _ascolto_del_giro_scaduto(conn: "PersistentDeviceConnection", motivo: str) -> bool:
    """Scadenze di sessione durante un ascolto del giro: mai consegnare una frase a meta'."""
    if conn.audio_session is None or conn.audio_session.limiti is None:
        return False
    conn.end_audio_session()
    await _ascolto_vuoto(conn, motivo)
    return True


def sessione_audio(device_id: str) -> Optional[WsAudioSession]:
    conn = _persistent_connections.get(_turn_key(device_id))
    return conn.audio_session if conn else None


def chiudi_ascolto(device_id: str) -> None:
    """La risposta e' arrivata per un'altra via (tocco sugli occhiali): niente piu' microfono."""
    conn = _persistent_connections.get(_turn_key(device_id))
    if conn is not None and conn.audio_session is not None:
        conn.end_audio_session()


async def apri_ascolto(device_id: str, limiti, coda: Optional[bytes] = None) -> bool:
    """Ascolto della frase per un live_start in attesa: l'audio arriva dal peer in PCM s16le."""
    async with _connections_lock:
        conn = _persistent_connections.get(_turn_key(device_id))
    if conn is None or conn._closed:
        return False
    if conn.audio_session is not None:
        conn.end_audio_session()
    conn.start_audio_session(codec="pcm").imponi(limiti, coda)
    return True


# Task delle richieste live (live_start, wake_preroll): riferimento forte finche' girano
_live_tasks: set = set()


def _spawn_live_task(coro, device_id: str, what: str) -> asyncio.Task:
    async def _run():
        try:
            await coro
        except Exception as e:
            logger.error(f"{what} failed for device {device_id}: {e}", exc_info=True)
    task = asyncio.create_task(_run())
    _live_tasks.add(task)
    task.add_done_callback(_live_tasks.discard)
    return task


# ---------------------------------------------------------------------------
# Public API
# ---------------------------------------------------------------------------
async def send_device_message(device_id: str, msg: dict) -> bool:
    """Manda un messaggio JSON al device (o al relay del suo wakeword-server).
    False se non e' connesso. Usato dai messaggi live della Fase 3 (live_declined,
    wake_gate, announce)."""
    device_id = (device_id or "").upper().strip()
    async with _connections_lock:
        conn = _persistent_connections.get(device_id)
    if not conn:
        logger.info(f"send_device_message({device_id}, {msg.get('type')}): device non connesso")
        return False
    return await conn.send_command(msg)


async def trigger_device_listen(device_id: str, silent: bool = True) -> bool:
    """
    Trigger a device to start listening via persistent WS.
    Falls back to wakeword-server REST API if device not directly connected.

    Args:
        device_id: MAC address of target device (uppercase)
        silent: True for multi-turn follow-up (no wake sound),
                False for enrollment/manual trigger (with wake sound)

    Returns:
        True if command was sent successfully, False if device not connected.
    """
    device_id = device_id.upper().strip()
    async with _connections_lock:
        conn = _persistent_connections.get(device_id)

    if conn:
        result = await conn.trigger_listen(silent=silent)
        logger.info(f"trigger_device_listen({device_id}, silent={silent}): {'OK' if result else 'FAILED'}")
        return result

    # Device not directly connected — try via wakeword-server REST
    result = await _trigger_via_wakeword_server(device_id, silent)
    if result:
        logger.info(f"trigger_device_listen({device_id}, silent={silent}): OK (via wakeword-server)")
        return True

    logger.warning(f"trigger_device_listen: device {device_id} not connected (direct or via wakeword-server)")
    return False


async def _trigger_via_wakeword_server(device_id: str, silent: bool) -> bool:
    """Try to trigger_listen via wakeword-server REST API."""
    try:
        from config import WAKEWORD_SERVER_URLS, DEVICE_API_TOKEN
        from database import get_voice_device
        if not WAKEWORD_SERVER_URLS:
            return False

        device = get_voice_device(device_id)
        wakeword_url = None
        if device and device.location_id:
            wakeword_url = WAKEWORD_SERVER_URLS.get(device.location_id)
        if not wakeword_url and len(WAKEWORD_SERVER_URLS) == 1:
            wakeword_url = next(iter(WAKEWORD_SERVER_URLS.values()))
        if not wakeword_url:
            return False

        import httpx
        headers = {}
        if DEVICE_API_TOKEN:
            headers["Authorization"] = f"Bearer {DEVICE_API_TOKEN}"
        async with httpx.AsyncClient(timeout=5.0) as client:
            resp = await client.post(
                f"{wakeword_url}/api/trigger_listen/{device_id}",
                params={"silent": str(silent).lower()},
                headers=headers,
            )
            return resp.status_code == 200
    except Exception as e:
        logger.debug(f"trigger_via_wakeword_server failed for {device_id}: {e}")
        return False


LINK_OPENED = "relay aperto"  # aperto adesso: il device e' occupato finche' non arriva tts_done


async def ensure_device_link(device_id: str, timeout_s: float = 6.0) -> tuple:
    """Porta un device ad avere il websocket aperto con l'orchestrator, per parlargli
    fuori da un turno (avvisi di Hermes, speak_to_device). Ritorna (ok, motivo).

    Gli Atom tengono il websocket persistente col wakeword-server della loro casa;
    verso l'orchestrator esiste solo il relay che quel server apre a ogni risveglio.
    Qui gli si chiede di aprirlo (POST /api/prepare_tts) e si aspetta che il relay
    si registri. I device collegati direttamente (telefono, orologio) sono gia' pronti.
    """
    device_id = device_id.upper().strip()
    async with _connections_lock:
        conn = _persistent_connections.get(device_id)
    if conn and not conn._closed:
        return True, "connesso"
    try:
        from config import WAKEWORD_SERVER_URLS, DEVICE_API_TOKEN
        from database import get_voice_device
        device = get_voice_device(device_id)
        url = WAKEWORD_SERVER_URLS.get(device.location_id) if device and device.location_id else None
        if not url and len(WAKEWORD_SERVER_URLS) == 1:
            url = next(iter(WAKEWORD_SERVER_URLS.values()))
        if not url:
            return False, "device non connesso (nessun wakeword-server per la sua casa)"
        import httpx
        headers = {"Authorization": f"Bearer {DEVICE_API_TOKEN}"} if DEVICE_API_TOKEN else {}
        async with httpx.AsyncClient(timeout=5.0) as client:
            resp = await client.post(f"{url}/api/prepare_tts/{device_id}", headers=headers)
        if resp.status_code == 404 and "not connected" not in resp.text:
            return False, "wakeword-server senza prepare_tts (da aggiornare)"
        if resp.status_code == 404:
            return False, "device non connesso"
        if resp.status_code == 409:
            return False, "device occupato"
        if resp.status_code != 200:
            return False, f"wakeword-server HTTP {resp.status_code}"
    except Exception as e:
        return False, f"wakeword-server non raggiungibile ({type(e).__name__})"
    deadline = time.time() + timeout_s
    while time.time() < deadline:
        async with _connections_lock:
            conn = _persistent_connections.get(device_id)
        if conn and not conn._closed:
            await asyncio.sleep(0.2)   # lascia arrivare il welcome prima dei frame
            return True, LINK_OPENED
        await asyncio.sleep(0.1)
    return False, "relay dal wakeword-server non arrivato"


async def get_connected_devices() -> list:
    """Return list of currently connected device_ids."""
    async with _connections_lock:
        return list(_persistent_connections.keys())


async def get_device_state(device_id: str) -> Optional[str]:
    """Get last reported state of a device, or None if not connected."""
    async with _connections_lock:
        conn = _persistent_connections.get(device_id.upper().strip())
    return conn.last_state if conn else None


async def get_active_session_count() -> int:
    """Ritorna numero di sessioni audio attive (per health/metrics)."""
    async with _connections_lock:
        count = 0
        for conn in _persistent_connections.values():
            if conn.audio_session and not conn.audio_session._closed:
                count += 1
        return count


async def get_persistent_connection_count() -> int:
    """Ritorna numero di connessioni persistenti attive."""
    async with _connections_lock:
        return len(_persistent_connections)


async def notify_tts_start(device_id: str) -> bool:
    """
    Notify a device that TTS playback is about to start.
    Device uses this to prepare internal speaker and start queuing Opus frames.
    MUST be called before send_tts_frame() — otherwise device drops all frames.

    Returns True if command was sent, False if device not connected.
    """
    device_id = device_id.upper().strip()
    async with _connections_lock:
        conn = _persistent_connections.get(device_id)

    if not conn:
        return False

    result = await conn.send_command({"type": "tts_start"})
    if result:
        logger.info(f"notify_tts_start({device_id}): sent")
    return result


async def notify_tts_done(device_id: str) -> bool:
    """
    Notify a device that TTS playback is complete (response delivered).
    Device uses this to transition from BUSY → IDLE state.

    Returns True if command was sent, False if device not connected.
    """
    device_id = device_id.upper().strip()
    async with _connections_lock:
        conn = _persistent_connections.get(device_id)

    if not conn:
        return False

    result = await conn.send_command({"type": "tts_done"})
    if result:
        logger.info(f"notify_tts_done({device_id}): sent")
    return result


async def send_tts_frame(device_id: str, opus_data: bytes) -> bool:
    """
    Invia un singolo frame Opus TTS al device via WebSocket persistente.
    Il device decodifica e riproduce il frame sullo speaker interno.

    Returns True se inviato, False se device non connesso.
    """
    device_id = device_id.upper().strip()
    async with _connections_lock:
        conn = _persistent_connections.get(device_id)

    if not conn or conn._closed:
        return False

    try:
        await conn.websocket.send_bytes(opus_data)
        return True
    except Exception as e:
        logger.warning(f"send_tts_frame({device_id}): invio fallito: {e}")
        return False


async def push_config_to_device(device_id: str, config: dict) -> bool:
    """
    Push configuration update to a connected device via WebSocket.
    The device applies the config at runtime without reboot.

    Args:
        device_id: MAC address of target device
        config: dict with config keys to update, e.g.:
                {"wake_word_sensitivity": 0.82}

    Returns True if sent, False if device not connected.
    """
    device_id = device_id.upper().strip()
    async with _connections_lock:
        conn = _persistent_connections.get(device_id)

    if not conn:
        logger.warning(f"push_config_to_device: device {device_id} not connected")
        return False

    result = await conn.send_command({
        "type": "config_update",
        **config
    })
    if result:
        logger.info(f"push_config_to_device({device_id}): {config}")
    return result


async def send_dialog_text(device_id: str, kind: str, text: str) -> bool:
    """
    Invia al device il testo del dialogo per lo storico conversazione (UI mobile
    dual-pane). kind = "transcript" (cosa ha detto l'utente) | "response" (risposta JARVIS).
    Additivo: i device che non lo gestiscono (AtomS3R) ignorano il tipo sconosciuto.
    """
    if not text:
        return False
    device_id = device_id.upper().strip()
    async with _connections_lock:
        conn = _persistent_connections.get(device_id)
    if not conn:
        return False
    return await conn.send_command({"type": kind, "text": text})


# ---------------------------------------------------------------------------
# Volume change handler (NabuVoice rotary encoder)
# ---------------------------------------------------------------------------
# Debounced: accumulates rapid clicks and sends a single volume_set after
# 400ms of quiet.  This avoids the "read stale state" problem where HA hasn't
# applied the previous volume_set yet when the next request arrives.
# ---------------------------------------------------------------------------

_volume_pending: dict[str, int] = {}          # device_id → accumulated steps (+/-)
_volume_tasks: dict[str, asyncio.Task] = {}   # device_id → pending flush task
_volume_last_set: dict[str, tuple[float, float]] = {}  # device_id → (volume, timestamp)
_VOLUME_DEBOUNCE_S = 0.15                     # short debounce — just enough to batch rapid clicks
_VOLUME_MAX_STEPS = 5                         # flush immediately after N accumulated steps
_VOLUME_STEP = 0.02                           # volume delta per encoder click
_VOLUME_CACHE_TTL = 5.0                       # trust our own set value for 5s (HA state lag)


async def _handle_volume_change(device_id: str, direction: str):
    """Accumulate a volume click.  Actual HA call is debounced."""
    delta = +1 if direction == "up" else -1
    _volume_pending[device_id] = _volume_pending.get(device_id, 0) + delta

    # Flush immediately if we hit max steps (responsive feel)
    if abs(_volume_pending[device_id]) >= _VOLUME_MAX_STEPS:
        old = _volume_tasks.pop(device_id, None)
        if old and not old.done():
            old.cancel()
        await _flush_volume(device_id, immediate=True)
        return

    # Cancel previous timer for this device, start a new one
    old = _volume_tasks.pop(device_id, None)
    if old and not old.done():
        old.cancel()
    _volume_tasks[device_id] = asyncio.create_task(_flush_volume(device_id))


async def _flush_volume(device_id: str, immediate: bool = False):
    """Wait for debounce period, then apply accumulated volume delta via volume_set."""
    if not immediate:
        await asyncio.sleep(_VOLUME_DEBOUNCE_S)

    steps = _volume_pending.pop(device_id, 0)
    _volume_tasks.pop(device_id, None)
    if steps == 0:
        return

    from device_api import get_device_speaker_config
    from multi_ha import multi_ha
    import time as _time

    device_config = get_device_speaker_config(device_id)
    if not device_config:
        logger.warning(f"volume_change: device {device_id} not configured")
        return

    location_id = device_config.get("location_id")
    # Use volume_speaker if configured (e.g. Bose native entity), else fall back to output_speaker
    target_speaker = device_config.get("volume_speaker") or device_config.get("output_speaker")
    if not target_speaker or not location_id:
        logger.warning(f"volume_change: no speaker configured for {device_id}")
        return

    # Use cached volume if recent (avoids HA state lag), otherwise read from HA
    now = _time.time()
    cached = _volume_last_set.get(device_id)
    if cached and (now - cached[1]) < _VOLUME_CACHE_TTL:
        current_vol = cached[0]
    else:
        states = await multi_ha.get_states_bulk(location_id, [target_speaker])
        speaker_state = states.get(target_speaker, {})
        current_vol = speaker_state.get("attributes", {}).get("volume_level", 0.3)

    new_vol = current_vol + steps * _VOLUME_STEP
    new_vol = max(0.0, min(1.0, round(new_vol, 2)))

    if new_vol == current_vol:
        return

    await multi_ha.call_service(
        location_id, "media_player", "volume_set",
        {"entity_id": target_speaker, "volume_level": new_vol}
    )
    _volume_last_set[device_id] = (new_vol, now)
    logger.info(f"volume_change: {target_speaker} {current_vol:.2f} → {new_vol:.2f} ({steps:+d} steps)")


# ---------------------------------------------------------------------------
# Live session helpers
# ---------------------------------------------------------------------------

async def notify_live_session_start(device_id: str, payload: dict) -> bool:
    """Tell the device (or its relay) to open the live session on the Voice Live Hub.

    payload: main._hub_live_session_payload (backend, call_id, profile, hub address...).
    """
    device_id = device_id.upper().strip()
    async with _connections_lock:
        conn = _persistent_connections.get(device_id)
    if not conn:
        return False
    result = await conn.send_command(payload)
    if result:
        # Il device lascia il turno di attivazione ed entra in full-duplex con
        # l'hub: niente tts_done/trigger_listen da mandargli per chiuderlo.
        _open_turns.pop(_turn_key(device_id), None)
        logger.info(f"notify_live_session_start({device_id}): sent (call_id={payload.get('call_id')})")
    return result


async def notify_live_session_end(device_id: str) -> bool:
    """Notify device (and relay) that a live session has ended."""
    device_id = device_id.upper().strip()
    async with _connections_lock:
        conn = _persistent_connections.get(device_id)
    if not conn:
        return False
    result = await conn.send_command({"type": "live_session_end"})
    if result:
        logger.info(f"notify_live_session_end({device_id}): sent")
    return result
