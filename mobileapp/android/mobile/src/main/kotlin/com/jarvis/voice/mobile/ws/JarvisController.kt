package com.jarvis.voice.mobile.ws

import android.util.Log
import com.jarvis.voice.mobile.audio.OpusDecoderWrapper
import com.jarvis.voice.mobile.config.ControllerConfig
import com.jarvis.voice.mobile.config.httpBaseUrl
import com.jarvis.voice.mobile.live.LiveAudioPort
import com.jarvis.voice.shared.HeadState
import com.jarvis.voice.shared.audio.DoneChime
import com.jarvis.voice.shared.audio.LiveAudio
import com.jarvis.voice.shared.audio.TtsPlayer
import com.jarvis.voice.shared.hub.CommandBuffer
import com.jarvis.voice.shared.hub.HubClient
import com.jarvis.voice.shared.hub.HubLiveStart
import com.jarvis.voice.shared.hub.LiveGeo
import com.jarvis.voice.shared.protocol.AudioFormat
import com.jarvis.voice.shared.protocol.Codec
import com.jarvis.voice.shared.protocol.EndReason
import com.jarvis.voice.shared.protocol.LiveWake
import com.jarvis.voice.shared.protocol.MsgType
import com.jarvis.voice.shared.protocol.QuickCommand
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Cervello del client mobile: implementa la state machine di /ws/audio
 * (equivalente Kotlin di tools/jarvis_ptt_spike/jarvis_ptt_client.py).
 *
 * Connessione ON-DEMAND con finestra calda TTL:
 *   tap → (se serve) apri WS + hello → audio_start(pcm) → stream mic →
 *   speech_end (VAD) | flush (2° tap) → tts (Opus) → tts_done → idle.
 * Dopo `ttlMillis` di inattività (fuori da live session) la WS viene chiusa.
 *
 * Sorgente mic e sink TTS sono commutabili: in modalità standalone il telefono usa
 * il proprio mic/speaker; in modalità relay lo watch fornisce il mic e riceve la TTS.
 *
 * Sessione live su Voice Live Hub (`live_session_start` con backend "hub"): l'audio esce
 * dal turn-loop dell'orchestrator e va full-duplex su un [HubClient] TCP diretto all'hub,
 * con [liveAudio] come lato audio del target (telefono o watch). La WS resta solo per il
 * controllo (fine sessione in entrambi i versi). Senza backend "hub" tutto come prima.
 *
 * Fase 3 (design-voice-live-hub.md sez. 19, decisioni 19.12): sul device abilitato (flag
 * `live_on_wake` del welcome, in cache) il tap in IDLE apre subito la sessione hub:
 *   tap → mic live acceso ([LiveAudioPort.capture]) nel buffer del comando → live_start{req_id,
 *   trigger:"tap"} → live_session_start{req_id} entro 2,5 s → offer con offer_extra (command dal
 *   VAD sul buffer) → accept tardivo entro 7 s → buffer all'hub per primo, poi mic dal vivo, e
 *   live_session_active all'orchestrator.
 * live_declined (salvo duplicate/voice_gate), timeout (con live_cancel) o hub che fallisce prima
 * dell'accept → subito lo [startTurn] di oggi: l'orchestrator con origine tap non ripiega.
 * Flag spento (o interruttore dell'app spento): il tap fa lo startTurn di oggi, identico.
 *
 * Comandi veloci prima della live ([quickCommands], DESIGN-comandi-veloci.md): il live_start dichiara
 * `caps:["phrase"]` e l'orchestrator può ascoltare la frase prima di decidere:
 *   live_listen → buffer dal tap e poi mic dal vivo sulla WS → speech_end → una di
 *   phrase_done (comando eseguito) | phrase_turn (turno classico, esito dopo) | live_session_start.
 */
class JarvisController(
    private val config: ControllerConfig,
    private val deviceIdOverride: String? = null,   // usato dal relay watch (device_id distinto)
    /** (spec, offer, listener): `offer` gira sul thread dell'hub subito prima dell'offer. */
    private val hubClientFactory: (HubLiveStart.Start, () -> String, HubClient.Listener) -> HubClient =
        { spec, offer, l -> defaultHubClient(spec, offer, l) },
    private val fallbackWaitMs: Long = FALLBACK_WAIT_MS,
    private val liveAnswerTimeoutMs: Long = LiveWake.ANSWER_TIMEOUT_MS,
    private val commandWindowMs: Long = COMMAND_WINDOW_MS,
    /** Frasi del modello sulla lente: al più una ogni tanto (C1, solo con `captions_phrase` preso). */
    private val phraseMinMs: Long = PHRASE_MIN_MS,
    private val totalListenMs: Long = QuickCommand.TOTAL_LISTEN_MS,
    private val holdMs: Long = QuickCommand.HOLD_MS,
) {
    private val tag = "JarvisController"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val connectMutex = Mutex()

    private val http = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)       // WS ping a livello protocollo
        .readTimeout(0, TimeUnit.MILLISECONDS)    // no read timeout (connessione lunga)
        .build()

    private val _state = MutableStateFlow(HeadState.IDLE)
    val state: StateFlow<HeadState> = _state.asStateFlow()

    private val _amplitude = MutableStateFlow(0f)
    /** Livello mic normalizzato 0..1 (alimenta la waveform in UI). Valido in LISTENING. */
    val amplitude: StateFlow<Float> = _amplitude.asStateFlow()

    private val _history = MutableStateFlow<List<DialogTurn>>(emptyList())
    /** Ultime coppie (utente → JARVIS) per lo storico dual-pane. */
    val history: StateFlow<List<DialogTurn>> = _history.asStateFlow()

    private val _statusMessage = MutableStateFlow<String?>(null)
    /** Messaggio d'errore leggibile (rete/config/token/timeout). Valorizzato in stato ERROR,
     *  azzerato appena si esce da ERROR. La UI lo mostra al posto della label generica. */
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    // ── Audio routing (commutabile: locale vs watch) ────────────────────────
    private val localPlayer = TtsPlayer()
    private val opus = OpusDecoderWrapper()

    /** Se true, il mic locale del telefono non viene usato: i frame arrivano via feedMicFrame(). */
    @Volatile var relayMode: Boolean = false

    /** Se non null, la TTS decodificata va qui (es. writer verso lo watch) invece che allo speaker. */
    @Volatile var remoteTtsWriter: ((ShortArray) -> Unit)? = null

    /** Callback per far partire/fermare il mic locale (impostato dal service telefono). */
    @Volatile var onLocalMicStart: (() -> Unit)? = null
    @Volatile var onLocalMicStop: (() -> Unit)? = null

    /** Lato audio delle sessioni live hub (telefono: service; watch: WatchRelay). */
    @Volatile var liveAudio: LiveAudioPort? = null

    private val _liveHub = MutableStateFlow(false)
    /** true durante una sessione live full-duplex sul Voice Live Hub (UI a due corsie). */
    val liveHub: StateFlow<Boolean> = _liveHub.asStateFlow()

    private val _jarvisLevel = MutableStateFlow(0f)
    /** Livello 0..1 del parlato del modello in sessione hub (corsia JARVIS); amplitude = corsia utente. */
    val jarvisLevel: StateFlow<Float> = _jarvisLevel.asStateFlow()

    private val _liveLine = MutableStateFlow<LiveLine?>(null)
    /** Ultima frase completata della sessione hub (`transcript` dell'hub), azzerata a ogni sessione nuova. */
    val liveLine: StateFlow<LiveLine?> = _liveLine.asStateFlow()

    // ── Occhiali Meta (build "glasses"): tutto null/vuoto = comportamento di sempre ──
    /** VAD dell'offer per questo device, al posto del default (e di quello del watch). */
    @Volatile var liveVadOverride: Map<String, Any>? = null
    /** Campo `device` dell'offer ("glasses"); vuoto = non mandato. */
    @Volatile var liveDevice: String = ""
    /**
     * Foto per lo `snapshot` dell'hub (gira su un thread del HubClient, può bloccare).
     * null = nessuna fotocamera: l'hub riceve `error:"no_video"`.
     */
    @Volatile var snapshotProvider: ((fresh: Boolean, budgetMs: Long?) -> HubClient.Snapshot?)? = null
    /**
     * L'offer dichiara `video: true` (fotocamera pronta a rispondere agli `snapshot`): letto a ogni
     * sessione hub nuova. null = mai (telefono, watch).
     */
    @Volatile var liveVideo: (() -> Boolean)? = null
    /**
     * Posizione del telefono per l'offer (`geo`), letta sul thread dell'hub subito prima
     * dell'offer (può bloccare, al più circa 1,5 s). null o risposta null = niente `geo`, come
     * prima (telefono, watch, occhiali senza permesso o con l'opzione spenta).
     */
    @Volatile var liveGeo: (() -> LiveGeo?)? = null
    /**
     * Microfono della live muto (occhiali in pausa col tap singolo): all'hub va silenzio della
     * stessa durata invece del mic, così la VAD chiude la frase e la sessione resta viva.
     * Si azzera a ogni sessione hub nuova.
     */
    @Volatile var liveMicMuted: Boolean = false
    /**
     * Fasi 3 e 4: strumenti della lente (`peer_tools`) e capacità (`caps`) dichiarati nell'offer.
     * Vuoti = non mandati (telefono, watch): l'hub non li usa.
     */
    @Volatile var livePeerTools: List<String> = emptyList()
    @Volatile var liveCaps: List<String> = emptyList()
    /**
     * Strumenti della lente da offrire in questa live: false = `peer_tools` non mandati (preferenza
     * "Contenuti di Jarvis sulla lente" spenta), così Gemini non li vede invece di sentirsi
     * rispondere `disabled` a ogni chiamata.
     */
    @Volatile var livePeerToolsEnabled: () -> Boolean = { true }
    /**
     * Navigazione a voce (DESIGN-nav-voce.md 3.2.1): i cinque `nav_*` ([HubClient.NAV_PEER_TOOLS])
     * e la capacità [HubClient.CAP_NAV] si dichiarano insieme, solo se [liveNavToolsEnabled] (lo
     * decide `navVoiceAvailable()` degli occhiali: preferenza, chiave, termini, permesso di
     * posizione). Vuoti = mai (telefono, watch).
     */
    @Volatile var liveNavTools: List<String> = emptyList()
    @Volatile var liveNavToolsEnabled: () -> Boolean = { false }
    /** Strumento della lente chiamato dall'hub (thread suo, può bloccare); null = `disabled`. */
    @Volatile var toolHandler: ((reqId: String, name: String, args: JSONObject) -> HubClient.ToolOutcome)? = null
    /** Conferme a tocco dell'hub (thread di lettura dell'hub: solo cose brevi); null = ignorate. */
    @Volatile var confirmHandler: ConfirmHandler? = null

    /**
     * Comandi veloci prima della live, letto a ogni richiesta: false = `live_start` senza `caps` e
     * messaggi nuovi ignorati, tutto come prima (telefono, watch).
     */
    @Volatile var quickCommands: () -> Boolean = { false }

    interface ConfirmHandler {
        fun onRequest(id: String, text: String, ttlS: Int)
        fun onDone(id: String, outcome: String)
    }

    private val _liveAccepted = MutableStateFlow(false)
    /** Sessione hub accettata (modalità live avviata): da qui la fotocamera può restare pronta. */
    val liveAccepted: StateFlow<Boolean> = _liveAccepted.asStateFlow()

    /** call_id della sessione hub in corso, null senza sessione. */
    val liveCallId: String? get() = hub?.callId

    /** L'hub della sessione in corso ha preso la capacità [cap] (accept con `caps`). */
    fun liveHasCap(cap: String): Boolean = hub?.hasCap(cap) == true

    // ── C1: frasi del modello sulla lente, al più una ogni phraseMinMs ──
    private val phraseLock = Any()
    private val phrases = ArrayDeque<LiveLine>()
    private var phraseShownAt = 0L
    private var phraseJob: Job? = null
    /** Turno della live: cresce a ogni riga del chiamante e a ogni barge-in (vedi [LiveLine.turn]). */
    private var liveTurn = 0
    @Volatile private var phraseMode = false

    private val hubLock = Any()
    @Volatile private var hub: HubClient? = null
    @Volatile private var hubAudioOn = false
    /** Spec della sessione hub in corso (origine, req_id) e accept già ricevuto. Sotto hubLock. */
    @Volatile private var hubSpec: HubLiveStart.Start? = null
    @Volatile private var hubAccepted = false
    /** L'offer della sessione hub in corso ha dichiarato `video` (vedi [liveVideo]). */
    @Volatile private var hubVideo = false
    /** `geo` dell'offer della sessione hub in corso (vedi [liveGeo]), null = non mandato. */
    @Volatile private var hubGeo: LiveGeo? = null

    /** Posizione mandata nell'offer della sessione hub in corso; null senza sessione o senza `geo`. */
    val liveOfferGeo: LiveGeo? get() = if (hub != null) hubGeo else null

    /**
     * Sessione hub in corso con la fotocamera: offer con `video` e accept che non l'ha rifiutata
     * (prima dell'accept vale l'offer). false = `guarda` non c'è (hub senza f7ae9f2, video spento
     * sull'hub, permesso o preferenza spenti, nessuna live).
     */
    val liveVideoActive: Boolean get() = hub != null && hubVideo

    // ── Fase 3: tap che chiede la sessione hub ───────────────────────────────
    private enum class Phase { ORCH, LISTEN, HUB }

    /**
     * Tap in attesa: [Phase.ORCH] = live_start mandato, attesa della risposta (2,5 s);
     * [Phase.LISTEN] = l'orchestrator ascolta la frase (solo [quick], dal primo live_listen);
     * [Phase.HUB] = handshake con l'hub, fino all'accept. Il buffer del comando cresce dal tap
     * all'accept. Transizioni sotto hubLock.
     */
    /** [via]: da dove è partita (`via` di live_start e di offer_extra, [LiveWake.VIA_TAP] e gli altri). */
    private class LivePending(
        val reqId: String, val t0: Long, val via: String,
        /** Comandi veloci accesi per questa richiesta. */
        val quick: Boolean,
        /** Ultimo turno dello storico prima della frase: quelli dopo sono suoi. */
        var lastTurn: DialogTurn?,
    ) {
        @Volatile var phase = Phase.ORCH
        val buffer = CommandBuffer(if (quick) CommandBuffer.PHRASE_MAX_BYTES else CommandBuffer.DEFAULT_MAX_BYTES)
        @Volatile var captured = false
        @Volatile var timer: Job? = null

        // ── comandi veloci, tutto sotto hubLock ──
        /** I frame del mic vanno sulla WS: da live_listen a speech_end. */
        var listening = false
        /** Inizio della frase in corso e byte già mandati all'orchestrator, posizioni nel [buffer]. */
        var segment = 0
        var sent = 0
        /** Primo byte del [buffer] che va all'hub (`replay`). */
        var replayFrom = 0
        var replayNone = false
        /** Primo live_listen di questo ascolto, per il tetto dei rinnovi. */
        var listenSince = 0L
        /** C'è stato phrase_turn: il turno è già andato, niente classico nuovo se la live non parte. */
        @Volatile var turned = false
        /** Jarvis ha già parlato (TTS) dopo l'ultima frase. */
        @Volatile var spoke = false
        /** Cresce a ogni [disarm]: una scadenza già scattata riconosce di essere vecchia. */
        var timerSeq = 0

        fun disarm() { timer?.cancel(); timer = null; timerSeq++ }
    }

    @Volatile private var pending: LivePending? = null

    /**
     * Comando veloce passato al turno classico (phrase_turn), in attesa di phrase_done, della live o
     * di una riprova. Mai insieme a [pending]: così gli eventi del turno valgono. Sotto hubLock.
     */
    @Volatile private var phraseHold: LivePending? = null

    /** Flag live_on_wake in memoria (device_id → valore); senza, quello persistito in config. */
    @Volatile private var liveFlag: Pair<String, Boolean>? = null
    /** device_id con cui è stata aperta la WS corrente (il welcome parla di questo). */
    @Volatile private var wsDeviceId: String = ""

    /** Fase 3: cue al tap che chiede la sessione live (telefono: vibrazione). */
    @Volatile var onLiveRequest: (() -> Unit)? = null
    /** live_session_end non consegnato (WS giù): parte al welcome della prossima connessione. */
    @Volatile private var pendingLiveEnd: String? = null

    private var ws: WebSocket? = null
    @Volatile private var streaming = false
    @Volatile private var awaitingReady = false
    @Volatile private var liveSession = false
    private val lastActivity = AtomicLong(System.currentTimeMillis())
    private val stateSince = AtomicLong(System.currentTimeMillis())
    private val stateSeq = AtomicLong()   // conta le transizioni (attese a tempo che non devono scavalcarle)

    init {
        scope.launch { ttlLoop() }
        scope.launch { watchdog() }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Gesto unico: TAP sulla testa
    // ─────────────────────────────────────────────────────────────────────────
    fun onTap() {
        touch()
        scope.launch { tap(TapIntent.AUTO) }
    }

    /**
     * Come [onTap], ma a riposo parte SEMPRE il turno classico (pipeline dell'orchestrator), anche
     * con il flag live_on_wake del device acceso: ingresso esplicito "Chiedi" (occhiali: telecomando
     * `ask`, "Parla" nella notifica, tile in modalità Parla). Con un turno o una live in corso vale
     * come un tap (la chiude o la fa avanzare).
     */
    fun ask() {
        touch()
        scope.launch { tap(TapIntent.CLASSIC) }
    }

    /**
     * Come [onTap], ma a riposo chiede SEMPRE la sessione live (live_start), anche senza il flag
     * live_on_wake in cache: ingresso esplicito "Live" (occhiali). Decide l'orchestrator:
     * live_declined porta subito al turno classico, dove "avvia una sessione live" funziona come
     * oggi. Senza lato audio live o con l'interruttore dell'app spento è un tap normale. [via] =
     * da dove è partita ([LiveWake.VIA_HEY_META], [LiveWake.VIA_WEBAPP], [LiveWake.VIA_TAP]): va
     * nel live_start e in offer_extra, solo per i log di orchestrator e hub.
     */
    fun requestLive(via: String = LiveWake.VIA_TAP) {
        touch()
        scope.launch { tap(TapIntent.LIVE, via) }
    }

    /**
     * Tap che vale solo su un turno o una live in corso (tocco sul touchpad degli occhiali): a
     * riposo non avvia nulla. Il tocco è deciso su uno stato occupato, ma arriva qui più tardi
     * (coroutine): se nel frattempo il turno è finito, con [onTap] e il flag acceso aprirebbe una
     * live non chiesta.
     */
    fun tapIfActive() {
        touch()
        scope.launch { tap(TapIntent.ACTIVE_ONLY) }
    }

    /**
     * Cosa chiede un ingresso a riposo: [AUTO] segue il flag live_on_wake (tap di telefono e watch),
     * [ACTIVE_ONLY] niente.
     */
    private enum class TapIntent { AUTO, CLASSIC, LIVE, ACTIVE_ONLY }

    private suspend fun tap(intent: TapIntent, via: String = LiveWake.VIA_TAP) {
        // Tap mentre la sessione live chiesta col tap si sta aprendo: l'utente rinuncia.
        pending?.let { abortPending(it, "tap"); return }
        // In sessione hub il tap (telefono o watch) chiude la sessione.
        if (hub != null) { endHubSession(null, EndReason.BUTTON); return }
        when (_state.value) {
            // tap su errore = ritenta
            HeadState.IDLE, HeadState.ERROR -> {
                dropHold("tap a riposo")
                when {
                    intent == TapIntent.ACTIVE_ONLY -> Log.i(tag, "tap a riposo (turno già finito): niente")
                    wantsLiveOnTap(intent) -> startLiveRequest(via)
                    else -> startTurn()
                }
            }
            HeadState.LISTENING -> flush()          // secondo tap
            HeadState.THINKING, HeadState.SPEAKING -> bargeStop()
            HeadState.CONNECTING -> { /* ignora, in transito */ }
        }
    }

    fun stopEverything() {
        scope.launch {
            val p = pending
            when {
                p != null -> abortPending(p, "stop")
                hub != null -> endHubSession(null, EndReason.BUTTON)
                else -> bargeStop()
            }
        }
    }

    /** Azione "Termina" della UI in sessione live hub. */
    fun endLiveSession() {
        scope.launch {
            val p = pending
            if (p != null) abortPending(p, "ui")
            else if (!dropHold("ui")) endHubSession(null, EndReason.BUTTON)
        }
    }

    /**
     * Chiude SUBITO l'eventuale sessione hub perché il lato audio non la regge più (service
     * distrutto, tunnel watch chiuso, watch senza mic) e avvisa l'orchestrator con [reason].
     * Senza sessione hub non fa nulla.
     */
    fun abortLiveSession(reason: String) {
        val p = pending
        if (p != null) abortPending(p, "audio: $reason")   // live mai partita: live_cancel e a riposo
        else if (hub != null) endHubSession(null, reason)
        else dropHold("audio: $reason")
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Frame mic in ingresso (dal mic locale o dallo watch)
    // ─────────────────────────────────────────────────────────────────────────
    fun feedMicFrame(frame: ByteArray) {
        val h = hub
        if (h != null) {
            // Sessione hub: mic continuo verso l'hub, anche mentre il modello parla.
            if (hubAudioOn) {
                if (liveMicMuted) {
                    h.sendAudio(ByteArray(frame.size))
                    _amplitude.value = 0f
                    return
                }
                h.sendAudio(frame)
                // Mic live senza gain x8: stessa curva, riportata in scala per la corsia utente.
                _amplitude.value = frameLevel(frame, LiveAudio.LIVE_LEVEL_BOOST)
                return
            }
            // Handshake di una sessione chiesta col tap: il mic va nel buffer del comando. Sotto
            // hubLock come l'accept, che manda il buffer e poi accende hubAudioOn: nessun frame
            // dal vivo scavalca il buffer, nessun frame finisce nel buffer dopo che è partito.
            // (Senza tap in attesa, cioè "avvia una sessione live", il frame si scarta come oggi.)
            var used = false
            synchronized(hubLock) {
                if (hub === h) {
                    val p = pending
                    if (hubAudioOn) { h.sendAudio(if (liveMicMuted) ByteArray(frame.size) else frame); used = true }
                    else if (p != null && p.phase == Phase.HUB) { p.buffer.add(frame); used = true }
                }
            }
            if (used) _amplitude.value = if (liveMicMuted) 0f else frameLevel(frame, LiveAudio.LIVE_LEVEL_BOOST)
            return
        }
        val p = pending
        if (p != null && p.quick) {
            // Sotto hubLock come live_listen, che manda prima il buffer: ordine e nessun frame perso
            synchronized(hubLock) {
                if (pending !== p) return
                p.buffer.add(frame)
                if (p.listening) {
                    ws?.send(frame.toByteString())   // anche a buffer pieno
                    p.sent = p.buffer.length
                }
            }
            if (_state.value == HeadState.LISTENING) _amplitude.value = frameLevel(frame, LiveAudio.LIVE_LEVEL_BOOST)
            return
        }
        if (p != null) {
            // Attesa della risposta dell'orchestrator: il comando detto dopo il tap
            p.buffer.add(frame)
            _amplitude.value = frameLevel(frame, LiveAudio.LIVE_LEVEL_BOOST)
            return
        }
        if (streaming) {
            ws?.send(frame.toByteString())
            phraseHold?.buffer?.add(frame)   // riprova dopo trigger_listen: serve al replay della live
            _amplitude.value = frameLevel(frame)
        }
    }

    /** RMS del frame PCM int16 LE → 0..1 (con curva per renderlo vivo visivamente). */
    private fun frameLevel(frame: ByteArray, boost: Float = 1f): Float {
        val n = frame.size / 2
        if (n == 0) return 0f
        var sum = 0.0
        var i = 0
        while (i + 1 < frame.size) {
            val v = ((frame[i].toInt() and 0xFF) or (frame[i + 1].toInt() shl 8)).toShort().toInt()
            sum += v.toDouble() * v
            i += 2
        }
        val rms = Math.sqrt(sum / n) / 32768.0
        return (rms * 9.0 * boost).coerceIn(0.0, 1.0).toFloat()  // sensibilità waveform
    }

    // ─────────────────────────────────────────────────────────────────────────
    // State machine
    // ─────────────────────────────────────────────────────────────────────────
    private suspend fun startTurn() {
        ensureConnected()
        if (ws == null) return   // connessione fallita: ensureConnected ha già segnalato
        awaitingReady = true
        setState(HeadState.LISTENING)
        sendJson(JSONObject().put("type", MsgType.AUDIO_START).put("codec", Codec.PCM))
        // streaming parte davvero su 'ready' (vedi handleText)
    }

    private fun flush() {
        setState(HeadState.THINKING)
        streaming = false
        sendJson(JSONObject().put("type", MsgType.AUDIO_FLUSH))
    }

    private fun bargeStop() {
        streaming = false
        awaitingReady = false
        onLocalMicStop?.invoke()
        sendJson(JSONObject().put("type", MsgType.SPEAKER_STOP))
        dropHold("turno fermato")
        localPlayer.stop()
        setState(HeadState.IDLE)
    }

    /** Turno classico fuori dal giro: mic e TTS spenti, stato invariato. */
    private fun stopClassicAudio() {
        streaming = false
        awaitingReady = false
        onLocalMicStop?.invoke()
        localPlayer.stop()
    }

    private suspend fun ensureConnected() {
        connectMutex.withLock {
            if (ws != null) return
            if (!config.isConfigured) {
                Log.w(tag, "Orchestrator non configurato (URL mancante)")
                flashError("Scrivi l'indirizzo di Jarvis nelle impostazioni")
                return
            }
            setState(HeadState.CONNECTING)
            val base = httpBaseUrl(config.url)
            wsDeviceId = currentDeviceId()
            var url = "$base/ws/audio?device_id=$wsDeviceId"
            if (config.token.isNotBlank()) url += "&token=${config.token}"

            val req = Request.Builder().url(url).build()
            ws = http.newWebSocket(req, Listener())
            sendJson(helloJson())
        }
    }

    private fun closeConnection(reason: String) {
        streaming = false
        awaitingReady = false
        onLocalMicStop?.invoke()
        localPlayer.stop()
        ws?.close(1000, reason)
        ws = null
        setState(HeadState.IDLE)
        Log.i(tag, "WS chiusa: $reason")
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Eventi dall'orchestrator
    // ─────────────────────────────────────────────────────────────────────────
    private fun handleText(text: String) {
        touch()
        val msg = runCatching { JSONObject(text) }.getOrNull() ?: return
        val type = msg.optString("type")
        if (type == MsgType.SPEECH_END && onPhraseSpeechEnd()) return
        // Sessione hub: il turn-loop dell'orchestrator è fuori dal giro, i suoi eventi di
        // turno non devono toccare stato/mic (altrimenti tts_done → IDLE e lo watch si chiude).
        // Stessa cosa con un tap in attesa della sessione live: nessun turno è stato chiesto.
        if ((hub != null || pending != null) && type in TURN_EVENTS) {
            Log.w(tag, "'$type' ignorato in sessione hub")
            return
        }
        when (type) {
            MsgType.WELCOME -> { updateLiveFlag(msg); flushPendingLiveEnd() }
            MsgType.LIVE_ON_WAKE -> updateLiveFlag(msg)
            MsgType.LIVE_DECLINED -> onLiveDeclined(msg.optString("req_id"), msg.optString("reason"))
            MsgType.LIVE_LISTEN -> onLiveListen(msg)
            MsgType.PHRASE_TURN -> onPhraseTurn(msg.optString("req_id"))
            MsgType.PHRASE_DONE -> onPhraseDone(msg)
            MsgType.ANNOUNCE -> relayAnnounce(msg)
            MsgType.CONFIG_UPDATE -> {
                val spk = msg.optString("speaker_type", "internal")
                if (spk != "internal") Log.w(tag, "speaker_type=$spk — imposta use_internal_speaker=true!")
            }
            MsgType.READY -> {
                // Accetta solo il ready del turno che ABBIAMO chiesto: il server (compat
                // legacy AtomS3R) auto-crea una sessione se gli arriva un frame vagante e
                // risponde ready — senza guard il mic si riarmerebbe da solo in loop.
                if (!awaitingReady) {
                    Log.w(tag, "ready non richiesto (nessun turno pendente) — ignorato")
                    return
                }
                awaitingReady = false
                streaming = true
                setState(HeadState.LISTENING)
                if (!relayMode) onLocalMicStart?.invoke()
            }
            MsgType.SPEECH_END -> {
                streaming = false
                if (!relayMode) onLocalMicStop?.invoke()
                setState(HeadState.THINKING)
            }
            MsgType.TTS_START -> {
                phraseHold?.spoke = true
                if (remoteTtsWriter == null) localPlayer.start()
                setState(HeadState.SPEAKING)
            }
            MsgType.TTS_DONE -> {
                // Il path "session timeout without speech" del server manda SOLO tts_done
                // (niente speech_end): senza questo reset streaming resterebbe armato e i
                // frame residui del watch verrebbero inoltrati, innescando l'auto-create
                // legacy lato server (loop zombie da 62s).
                streaming = false
                if (!relayMode) onLocalMicStop?.invoke()
                setState(HeadState.IDLE)
            }
            MsgType.TRIGGER_LISTEN -> {
                // Comando veloce da ripetere: la risposta è una frase nuova nel suo buffer
                val h = phraseHold
                synchronized(hubLock) { h?.let(::newSegment) }
                scope.launch {
                    // Multiturn: l'orchestrator manda trigger_listen ma il device sta ancora
                    // riproducendo la coda del TTS della domanda → attendo che finisca di suonare,
                    // altrimenti il mic la ricattura come risposta ("...intendi?").
                    delay(TRIGGER_LISTEN_DELAY_MS)
                    if (h == null || phraseHold === h) startTurn()   // chiuso intanto (tap, live): niente turno
                }
            }
            MsgType.LIVE_SESSION_START -> if (!onLiveSessionStartForRequest(msg)) when (val start = HubLiveStart.parse(msg)) {
                HubLiveStart.Legacy -> {
                    if (hub != null) endHubSession(null, null)
                    liveSession = true; setState(HeadState.LISTENING)
                }
                is HubLiveStart.Invalid -> {
                    Log.w(tag, "live_session_start hub non valido: ${start.reason}")
                    if (hub != null) endHubSession(null, null)
                    sendLiveEnd(start.callId, start.reason)
                    liveSession = false
                    afterHubEnd(start.callId, start.reason)
                }
                is HubLiveStart.Start -> startHubSession(start)
            }
            MsgType.LIVE_SESSION_END -> {
                // Fine decisa dall'orchestrator: per la sessione hub manda "ended" all'hub e
                // smonta, senza rispondere con un altro live_session_end.
                val p = pending
                if (p != null && hub == null) {
                    // Tap in attesa della risposta: l'orchestrator ha chiuso tutto, a riposo
                    if (takePending(p)) releaseCapture(p)
                    liveSession = false; setState(HeadState.IDLE)
                } else if (hub != null) endHubSession(null, null)
                else { liveSession = false; setState(HeadState.IDLE) }
            }
            MsgType.PING -> sendJson(JSONObject().put("type", MsgType.PONG))
            MsgType.ERROR -> {
                val m = (msg.opt("msg") ?: msg.opt("message"))?.toString()
                Log.w(tag, "server error: $m")
                // Non interrompere la riproduzione in corso; altrove segnala l'errore all'utente.
                if (_state.value != HeadState.SPEAKING && hub == null && pending == null) {
                    flashError(m?.takeIf { it.isNotBlank() } ?: "Errore di Jarvis")
                }
            }
            MsgType.TRANSCRIPT -> onTranscript(msg.optString("text"))
            MsgType.RESPONSE -> onResponse(msg.optString("text"))
        }
    }

    // ── Storico conversazione ────────────────────────────────────────────────
    private fun onTranscript(text: String) {
        if (text.isBlank()) return
        val list = _history.value.toMutableList()
        list.add(DialogTurn(user = text))
        while (list.size > MAX_HISTORY) list.removeAt(0)
        _history.value = list
    }

    private fun onResponse(text: String) {
        if (text.isBlank()) return
        val list = _history.value.toMutableList()
        val idx = list.indexOfLast { it.jarvis == null }  // aggancia all'ultimo turno aperto
        if (idx >= 0) {
            list[idx] = list[idx].copy(jarvis = text)
        } else {
            list.add(DialogTurn(jarvis = text))
            while (list.size > MAX_HISTORY) list.removeAt(0)
        }
        _history.value = list
    }

    private fun handleBinary(bytes: ByteString) {
        touch()
        if (hub != null) return   // in sessione hub il parlato arriva dall'hub, non dalla WS
        val pcm = opus.decode(bytes.toByteArray())
        if (pcm.isEmpty()) return
        val remote = remoteTtsWriter
        if (remote != null) remote(pcm) else localPlayer.write(pcm)
    }

    private inner class Listener : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) = handleText(text)
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = handleBinary(bytes)
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val code = response?.code
            Log.w(tag, "WS failure: ${t.message} (http $code)")
            if (ws !== webSocket) return
            ws = null
            streaming = false
            awaitingReady = false
            onLocalMicStop?.invoke()
            // Tap in attesa della sessione live senza orchestrator: niente live e niente classico
            // (fallirebbe anche lui); il live_cancel parte alla prossima connessione.
            pending?.let { abortPending(it, "ws persa", toIdle = false) }
            dropHold("ws persa")
            // Sessione hub senza WS: l'orchestrator non potrebbe più chiuderla né sapere che
            // finisce. Si chiude qui; il live_session_end parte alla prossima connessione.
            if (hub != null) endHubSession(null, EndReason.ERROR)
            val msg = when {
                code == 401 || code == 403 -> "Accesso negato: token non valido o mancante"
                code != null && code >= 500 -> "Errore di Jarvis ($code)"
                else -> "Jarvis non è raggiungibile. Controlla rete e VPN."
            }
            flashError(msg)
        }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (ws === webSocket) {
                ws = null; streaming = false; awaitingReady = false
                pending?.let { abortPending(it, "ws chiusa") }   // come onFailure
                if (dropHold("ws chiusa")) { stopClassicAudio(); setState(HeadState.IDLE) }
                if (hub != null) endHubSession(null, EndReason.ERROR)   // come onFailure
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Sessione live su Voice Live Hub (full-duplex, orchestrator fuori dal loop audio)
    // ─────────────────────────────────────────────────────────────────────────
    /** [p] != null: risposta al live_start di un tap (origine tap, buffer del comando in corso). */
    private fun startHubSession(spec: HubLiveStart.Start, p: LivePending? = null) {
        if (hub != null) endHubSession(null, null)   // sessione precedente orfana
        // Chiudi il turno half-duplex in corso: da qui il mic lo gestisce la modalità live.
        stopClassicAudio()
        if (liveAudio == null) {
            Log.w(tag, "sessione hub senza lato audio (service/relay non pronti)")
            sendLiveEnd(spec.callId, EndReason.ERROR)
            if (p != null && takePending(p)) { releaseCapture(p); fallbackToClassic("lato audio assente", p); return }
            setState(HeadState.IDLE)
            return
        }
        val events = HubEvents()
        // Watch: VAD meno sensibile all'eco del suo speaker (il telefono resta al default dell'hub).
        var offerSpec = if (relayMode) spec.copy(vad = HubLiveStart.SPEAKER_NEAR_MIC_VAD) else spec
        liveVadOverride?.let { offerSpec = offerSpec.copy(vad = it) }
        if (liveDevice.isNotEmpty()) offerSpec = offerSpec.copy(device = liveDevice)
        val (peerTools, caps) = liveOfferTools()
        if (peerTools.isNotEmpty() || caps.isNotEmpty()) offerSpec = offerSpec.copy(peerTools = peerTools, caps = caps)
        // `video` deciso sul thread dell'hub subito prima dell'offer, non qui (thread di lettura
        // della WebSocket dell'orchestrator): [liveVideo] può bloccare per rileggere il permesso.
        val baseSpec = offerSpec
        val videoFor: () -> HubLiveStart.Start = {
            val v = liveVideo?.invoke() == true
            // Posizione del telefono: stesso thread e stesso momento della fotocamera
            val g = runCatching { liveGeo?.invoke() }.getOrNull()
            var s = if (v) baseSpec.copy(video = true) else baseSpec
            if (g != null) s = s.copy(geo = g)
            synchronized(hubLock) { if (hub === events.client) { hubVideo = v; hubGeo = g } }
            s
        }
        // Tap: offer_extra.command dal VAD sul buffer, deciso dopo la connect (il buffer cresce
        // ancora) e al più tardi a [commandWindowMs] dal tap; appena c'è parlato si parte.
        val offer: () -> String = if (p != null) {
            { videoFor().offerJson(command = decideCommand(p), via = p.via) }
        } else {
            { videoFor().offerJson() }
        }
        val client = hubClientFactory(offerSpec, offer, events)
        events.client = client
        synchronized(hubLock) {
            if (p != null) {
                if (pending !== p) return   // annullato nel frattempo (tap, timeout)
                p.phase = Phase.HUB
                p.listening = false
                p.disarm()
            }
            hub = client; hubAudioOn = false
            hubSpec = spec; hubAccepted = false
            hubVideo = false   // lo decide l'offer ([videoFor]), sul thread dell'hub
            hubGeo = null      // idem
            liveAudio?.prepare()   // watch: modalità live (mic AEC) già prima dell'accept
        }
        liveSession = true
        liveMicMuted = false
        resetPhrases()
        _liveLine.value = null
        _liveAccepted.value = false
        _liveHub.value = true
        setState(HeadState.LISTENING)
        Log.i(tag, "sessione hub ${spec.callId} → ${spec.host}:${spec.port}" +
            (if (spec.origin.isNotEmpty()) " (origine ${spec.origin}${if (p != null) ", req ${p.reqId}" else ""})" else ""))
        client.start()
    }

    private fun decideCommand(p: LivePending): Boolean {
        val command = when {
            p.replayNone -> false   // l'audio detto non va all'hub: per Gemini non c'è nessun comando
            p.replayFrom > 0 -> CommandBuffer.speechMs(p.buffer.from(p.replayFrom)) >= CommandBuffer.DEFAULT_MIN_SPEECH_MS
            else -> p.buffer.awaitCommand(p.t0 + commandWindowMs)
        }
        Log.i(tag, "buffer del comando ${p.buffer.length / CommandBuffer.BYTES_PER_MS} ms, " +
            "parlato ${p.buffer.speechMs()} ms → command=$command (req ${p.reqId})")
        return command
    }

    /**
     * Smonta la sessione hub. [expected] != null: solo se è ancora quella (callback tardivi).
     * [reason] != null: avvisa l'orchestrator con live_session_end(reason).
     */
    private fun endHubSession(expected: HubClient?, reason: String?) {
        val c: HubClient
        val spec: HubLiveStart.Start?
        val accepted: Boolean
        var request: LivePending? = null
        synchronized(hubLock) {
            c = hub ?: return
            if (expected != null && c !== expected) return
            hub = null
            hubAudioOn = false
            spec = hubSpec; hubSpec = null
            accepted = hubAccepted; hubAccepted = false
            pending?.let { p -> if (p.phase == Phase.HUB) { pending = null; p.disarm(); request = p } }
            c.end()   // "ended" all'hub, no-op se ha già chiuso lui
            // Sotto hubLock come lo start() dell'accept: uno stop tardivo non può spegnere
            // il lato audio di una sessione nuova. Idempotente (anche dopo il solo prepare()).
            liveAudio?.stop()
        }
        Log.i(tag, "sessione hub ${c.callId} chiusa (${reason ?: "orchestrator"})")
        if (hub == null) {
            _liveAccepted.value = false
            resetPhrases()
        }
        val fromRequest = spec?.fromRequest == true
        if (fromRequest && !accepted && reason != null) {
            // Tap la cui sessione non è mai partita (19.2/19.3): l'orchestrator la toglie in
            // silenzio, senza ripiego. Rinuncia dell'utente → live_cancel; guasto dell'hub →
            // live_session_end{reason,detail} e SUBITO il turno classico di oggi.
            if (hub == null) {
                _liveHub.value = false
                _jarvisLevel.value = 0f
                liveSession = false
            }
            if (reason == EndReason.BUTTON) {
                sendLiveCancel(spec!!.reqId)
                if (hub == null) setState(HeadState.IDLE)
                return
            }
            sendLiveEnd(c.callId, reason, c.rejectDetail)
            if (hub == null) {
                if (EndReason.awaitsFallback(c.callId, reason)) fallbackToClassic("hub: $reason", request)
                else setState(HeadState.IDLE)
            }
            return
        }
        // Stato locale PRIMA di avvisare l'orchestrator: il suo live_session_start di ripiego
        // non deve trovare ancora liveSession=true ed essere poi sovrascritto
        if (hub == null) {   // altrimenti nel frattempo è partita una sessione nuova: stato suo
            _liveHub.value = false
            _jarvisLevel.value = 0f
            liveSession = false
            when {
                reason == null -> setState(HeadState.IDLE)
                // Sessione dal tap già avviata: l'orchestrator non converte, niente da aspettare
                fromRequest -> setState(HeadState.IDLE)
                else -> afterHubEnd(c.callId, reason)
            }
        }
        if (reason != null) sendLiveEnd(c.callId, reason)
    }

    /**
     * Stato dopo un live_session_end mandato da noi. Se l'orchestrator ripiega sulla sessione
     * live di oggi (hub che rifiuta / non risponde, error) il device NON entra da
     * solo nella vecchia modalità: resta in attesa (THINKING, lo watch non si chiude) del
     * live_session_start semplice. Se non arriva nulla entro [fallbackWaitMs] torna IDLE.
     */
    private fun afterHubEnd(callId: String, reason: String) {
        if (!EndReason.awaitsFallback(callId, reason)) { setState(HeadState.IDLE); return }
        setState(HeadState.THINKING)
        val seq = stateSeq.get()
        scope.launch {
            delay(fallbackWaitMs)
            if (stateSeq.get() == seq && hub == null && !liveSession) {
                Log.w(tag, "nessun ripiego dall'orchestrator dopo $reason")
                setState(HeadState.IDLE)
            }
        }
    }

    private fun sendLiveEnd(callId: String, reason: String, detail: String = "") {
        val o = JSONObject().put("type", MsgType.LIVE_SESSION_END).put("call_id", callId).put("reason", reason)
        if (detail.isNotEmpty()) o.put("detail", detail)
        sendOrKeep(o.toString(), "live_session_end ($reason)")
    }

    /** live_cancel{req_id}: l'orchestrator scarta la richiesta o toglie in silenzio la sessione nata da lì. */
    private fun sendLiveCancel(reqId: String) {
        if (reqId.isEmpty()) return
        sendOrKeep(JSONObject().put("type", MsgType.LIVE_CANCEL).put("req_id", reqId).toString(), "live_cancel")
    }

    private fun sendOrKeep(text: String, what: String) {
        if (ws?.send(text) != true) {
            // WS giù: l'orchestrator deve saperlo comunque (altrimenti tiene una sessione hub
            // fantasma). Resta solo l'ultimo; parte al welcome della prossima connessione.
            pendingLiveEnd = text
            Log.w(tag, "$what in attesa della WS")
        }
    }

    private fun flushPendingLiveEnd() {
        val text = pendingLiveEnd ?: return
        if (ws?.send(text) == true) {
            pendingLiveEnd = null
            Log.i(tag, "live_session_end in attesa consegnato")
        }
    }

    /** Eventi del HubClient (thread di lettura del socket). */
    /**
     * Esito della fotocamera all'accept: offer con `video` e accept che non la prende = niente
     * `guarda` in questa live, e il perché finisce nel log (hub vecchio o video spento sull'hub).
     */
    private fun logAcceptVideo(client: HubClient) {
        if (livePeerTools.isNotEmpty() || liveCaps.isNotEmpty() || liveNavTools.isNotEmpty()) {
            Log.i(tag, "accept hub ${client.callId}: video=${client.acceptVideo} peer_tools=${client.acceptPeerTools ?: "-"} " +
                "caps=${client.acceptCaps ?: "-"}")
        }
        if (!hubVideo) return
        when (client.acceptVideo) {
            true -> Log.i(tag, "accept hub ${client.callId}: fotocamera presa dall'hub (guarda attivo)")
            false -> {
                Log.w(tag, "accept hub ${client.callId}: video:false, l'hub non usa la fotocamera (video_enabled o net_video spenti)")
                hubVideo = false
            }
            null -> {
                Log.w(tag, "accept hub ${client.callId} senza campo video: hub senza i fotogrammi dai device " +
                    "(precedente a f7ae9f2), nessun guarda")
                hubVideo = false
            }
        }
    }

    /**
     * hello della connessione. device_type esplicito (fallback dell'orchestrator: euristica sul fw).
     * Controller con device_id suo (watch, occhiali): `parent_device_id` = device_id del telefono e,
     * per gli occhiali, `device_kind` ([liveDevice]): un orchestrator che li conosce registra il
     * device nuovo con i default del telefono (utente forzato, location, speaker interno); uno che
     * non li conosce li ignora.
     */
    internal fun helloJson(): JSONObject {
        val o = JSONObject()
            .put("type", MsgType.HELLO)
            .put("fw", FW)
            .put("device_type", if (relayMode) "AndroidWear" else "AndroidPhone")
        val own = deviceIdOverride
        if (own != null && !own.equals(config.deviceId, ignoreCase = true) && config.deviceId.isNotBlank()) {
            o.put("parent_device_id", config.deviceId)
        }
        if (liveDevice.isNotEmpty()) o.put("device_kind", liveDevice)
        return o
    }

    private inner class HubEvents : HubClient.Listener {
        lateinit var client: HubClient

        override fun onAccepted() {
            val port = liveAudio
            var spec: HubLiveStart.Start? = null
            var primedMs = -1
            val ok = synchronized(hubLock) {
                if (hub !== client) return
                val started = port?.start { lvl -> _jarvisLevel.value = lvl } == true
                if (started) {
                    spec = hubSpec
                    hubAccepted = true
                    // Tap: il buffer del comando va all'hub per primo, poi il mic dal vivo
                    // (hubAudioOn acceso dopo, sotto lo stesso lock di feedMicFrame).
                    val p = pending
                    if (p != null && p.phase == Phase.HUB) {
                        pending = null
                        p.disarm()
                        primedMs = client.prime(p.buffer.from(p.replayFrom), keep = p.quick) / CommandBuffer.BYTES_PER_MS
                    }
                }
                hubAudioOn = started
                started
            }
            if (!ok) {
                Log.w(tag, "modalità live non avviata (permesso mic / watch assente)")
                endHubSession(client, EndReason.ERROR)
                return
            }
            if (primedMs >= 0) Log.i(tag, "accept hub ${client.callId}: buffer del comando $primedMs ms all'hub")
            logAcceptVideo(client)
            phraseMode = client.hasCap(HubClient.CAP_CAPTIONS_PHRASE)
            _liveAccepted.value = true
            // Da qui l'orchestrator muta la stanza (origine tap) e inoltra gli annunci (19.12 D6)
            val active = JSONObject().put("type", MsgType.LIVE_SESSION_ACTIVE).put("call_id", client.callId)
            spec?.reqId?.takeIf { it.isNotEmpty() }?.let { active.put("req_id", it) }
            sendJson(active)
        }

        override fun onAudio(pcm: ShortArray) {
            if (hub === client && hubAudioOn) liveAudio?.play(pcm)
        }

        override fun onClear() {
            if (hub === client && hubAudioOn) liveAudio?.clear()
            // Barge-in: le frasi del modello ancora in coda non valgono più
            if (hub === client) synchronized(phraseLock) {
                phrases.clear()
                phraseJob?.cancel(); phraseJob = null
                liveTurn++
            }
        }

        override fun onEnded(reason: String) = endHubSession(client, reason)

        override fun onTranscript(role: String, text: String) {
            if (hub === client) onLiveTranscript(role, text)
        }

        override fun onSnapshot(reqId: String, fresh: Boolean, budgetMs: Long?): HubClient.Snapshot? {
            if (hub !== client) return null
            return snapshotProvider?.invoke(fresh, budgetMs)
        }

        override fun onToolCall(reqId: String, name: String, args: JSONObject): HubClient.ToolOutcome {
            if (hub !== client) return HubClient.ToolOutcome.error(HubClient.ToolOutcome.NO_LENS)
            val h = toolHandler ?: return HubClient.ToolOutcome.error(HubClient.ToolOutcome.DISABLED)
            val out = h(reqId, name, args)
            Log.i(tag, "strumento ${if (name.startsWith("nav_")) "della navigazione" else "della lente"} $name ($reqId): $out")
            return out
        }

        override fun onConfirmRequest(id: String, text: String, ttlS: Int) {
            if (hub === client) confirmHandler?.onRequest(id, text, ttlS)
        }

        override fun onConfirmDone(id: String, outcome: String) {
            if (hub === client) confirmHandler?.onDone(id, outcome)
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Utility
    // ─────────────────────────────────────────────────────────────────────────
    private fun sendJson(obj: JSONObject) { ws?.send(obj.toString()) }

    // ─────────────────────────────────────────────────────────────────────────
    // Fase 3: tap → sessione hub (live_start / live_declined / live_cancel)
    // ─────────────────────────────────────────────────────────────────────────
    private fun currentDeviceId(): String = deviceIdOverride ?: config.deviceId

    /**
     * Il tap chiede la sessione live: interruttore dell'app, flag del device in cache, lato audio
     * pronto. [TapIntent.LIVE] = ingresso esplicito "Live" ([requestLive]): il flag in cache non
     * conta. [TapIntent.CLASSIC] = ingresso esplicito "Chiedi" ([ask]): mai la live.
     */
    private fun wantsLiveOnTap(intent: TapIntent): Boolean {
        if (intent == TapIntent.CLASSIC) return false
        if (!config.liveOnTapAllowed || liveAudio == null) return false
        if (intent == TapIntent.LIVE) return true
        val id = currentDeviceId()
        val f = liveFlag
        return if (f != null && f.first == id) f.second else config.cachedLiveOnWake(id)
    }

    /** live_on_wake dal welcome o dal push dell'admin: in cache per il prossimo tap. */
    private fun updateLiveFlag(msg: JSONObject) {
        if (!msg.has("live_on_wake")) return
        val enabled = msg.optBoolean("live_on_wake", false)
        val id = wsDeviceId.ifEmpty { currentDeviceId() }
        if (liveFlag?.first != id || liveFlag?.second != enabled) Log.i(tag, "live_on_wake=$enabled per $id")
        liveFlag = id to enabled
        config.cacheLiveOnWake(id, enabled)
    }

    private suspend fun startLiveRequest(via: String) {
        ensureConnected()
        if (ws == null) return   // connessione fallita: ensureConnected ha già segnalato
        val p = LivePending(newReqId(), System.currentTimeMillis(), via, quickCommands(), _history.value.lastOrNull())
        synchronized(hubLock) { pending = p }
        onLiveRequest?.invoke()
        // Mic della modalità live subito (watch: PATH_LIVE start, mai il mic di oggi): il comando
        // detto dopo il tap finisce nel buffer
        if (!captureFor(p)) return
        // Watch: CONNECTING, non LISTENING, così non apre il mic di oggi prima di PATH_LIVE
        setState(if (relayMode) HeadState.CONNECTING else HeadState.LISTENING)
        val sent = ws?.send(
            JSONObject().put("type", MsgType.LIVE_START).put("req_id", p.reqId).put("trigger", LiveWake.TRIGGER_TAP)
                .put("via", p.via)
                .apply { if (p.quick) put(QuickCommand.CAPS, JSONArray().put(QuickCommand.CAP_PHRASE)) }
                .toString()
        ) == true
        if (!sent) {
            if (takePending(p)) { releaseCapture(p); fallbackToClassic("live_start non inviato") }
            return
        }
        Log.i(tag, "live_start req ${p.reqId} (tap, via ${p.via})")
        p.timer = scope.launch {
            delay(liveAnswerTimeoutMs)
            // Fase ricontrollata sotto hubLock (takePending): un live_session_start arrivato tra il
            // controllo e la presa avrebbe già acceso l'handshake, e qui partirebbe anche il classico.
            if (takePending(p, Phase.ORCH)) {
                Log.w(tag, "nessuna risposta al live_start ${p.reqId} in ${liveAnswerTimeoutMs} ms: classico")
                releaseCapture(p)
                sendLiveCancel(p.reqId)
                fallbackToClassic("timeout")
            }
        }
    }

    /**
     * live_session_start con req_id: risposta a un live_start. true = gestito qui (anche se
     * ignorato perché vecchio). Senza req_id: false, e se c'era un tap in attesa decade (la
     * sessione l'ha decisa l'orchestrator per altro) prima del percorso di oggi.
     */
    private fun onLiveSessionStartForRequest(msg: JSONObject): Boolean {
        val reqId = msg.optString("req_id")
        val held = phraseHold
        if (reqId.isEmpty()) {
            pending?.let { abortPending(it, "live_session_start senza req_id", toIdle = false) }
            dropHold("live_session_start senza req_id")
            return false
        }
        // Dopo phrase_turn: la richiesta torna in attesa
        val resumed = held != null && held.reqId == reqId && resumeHold(held)
        val p = pending
        if (p == null || p.reqId != reqId || p.phase == Phase.HUB) {
            Log.i(tag, "live_session_start per req $reqId ignorato (in attesa: ${p?.reqId ?: "-"})")
            return true
        }
        val phase = p.phase
        if (resumed) stopClassicAudio()
        when (val start = HubLiveStart.parse(msg)) {
            is HubLiveStart.Start -> {
                if (p.quick) setReplay(p, msg.optString(QuickCommand.REPLAY))
                // Mic della live di nuovo acceso, in parallelo all'handshake
                if (resumed) scope.launch { captureFor(p) }
                startHubSession(start, p)
            }
            is HubLiveStart.Invalid -> {
                Log.w(tag, "live_session_start (req $reqId) non valido: ${start.reason}")
                if (!takePending(p, phase)) return true
                releaseCapture(p)
                if (start.callId.isNotEmpty()) sendLiveEnd(start.callId, start.reason) else sendLiveCancel(reqId)
                fallbackToClassic("live_session_start non valido", p)
            }
            HubLiveStart.Legacy -> {
                // Risposta a un live_start senza backend hub: non prevista, come il wakeword-server
                if (!takePending(p, phase)) return true
                releaseCapture(p)
                sendLiveCancel(reqId)
                fallbackToClassic("live_session_start senza hub", p)
            }
        }
        return true
    }

    private fun onLiveDeclined(reqId: String, reason: String) {
        val h = phraseHold
        if (h != null && h.reqId == reqId) {
            // Il turno classico c'è già stato: a riposo, ma una risposta che suona finisce
            if (!takeHold(h)) return
            Log.i(tag, "live_declined ($reason) dopo phrase_turn: niente live")
            if (_state.value != HeadState.SPEAKING && _state.value != HeadState.IDLE) {
                stopClassicAudio()
                setState(HeadState.IDLE)
            }
            return
        }
        val p = pending
        if (p == null || p.reqId != reqId || p.phase == Phase.HUB) {
            Log.i(tag, "live_declined per req $reqId ignorato")
            return
        }
        if (!takePending(p, p.phase)) return
        releaseCapture(p)
        if (reason in LiveWake.SILENT_DECLINES || p.turned) {
            Log.i(tag, "live_declined ($reason): a riposo senza turno classico")
            setState(HeadState.IDLE)
        } else {
            fallbackToClassic("live_declined ${reason.ifEmpty { "?" }}")
        }
    }

    /**
     * L'utente rinuncia (tap, stop, Termina) o la WS cade prima che la sessione parta:
     * live_cancel all'orchestrator (o alla prossima connessione), handshake con l'hub chiuso
     * SENZA live_session_end (lo copre il live_cancel), mic spento, a riposo.
     */
    private fun abortPending(p: LivePending, why: String, toIdle: Boolean = true) {
        val wasHub: Boolean
        synchronized(hubLock) {
            if (pending !== p) return
            pending = null
            p.disarm()
            wasHub = p.phase == Phase.HUB
            if (wasHub) {
                hub?.end()
                hub = null; hubAudioOn = false; hubSpec = null; hubAccepted = false
                liveAudio?.stop()
            } else if (p.captured && hub == null) {
                liveAudio?.stop()
            }
        }
        Log.i(tag, "richiesta live ${p.reqId} annullata ($why)")
        if (wasHub) { _liveHub.value = false; _liveAccepted.value = false; _jarvisLevel.value = 0f; liveSession = false }
        sendLiveCancel(p.reqId)
        if (toIdle) setState(HeadState.IDLE)
    }

    /** Toglie [p] se è ancora il tap in attesa (e, con [phase], ancora in quella fase). false = già chiuso da altri. */
    private fun takePending(p: LivePending, phase: Phase? = null): Boolean = synchronized(hubLock) {
        if (pending !== p) return false
        if (phase != null && p.phase != phase) return false
        pending = null
        p.disarm()
        true
    }

    /** Accende il mic della live per [p]. false = richiesta chiusa mentre partiva (mic già rispento). */
    private fun captureFor(p: LivePending): Boolean {
        p.captured = liveAudio?.capture() == true
        if (!p.captured) Log.w(tag, "richiesta live ${p.reqId} senza buffer del comando (mic non disponibile)")
        if (pending !== p) { releaseCapture(p); return false }
        return true
    }

    /** Spegne il mic acceso al tap, se nessuna sessione hub (o richiesta nuova) lo ha preso in carico. */
    private fun releaseCapture(p: LivePending) {
        if (!p.captured) return
        synchronized(hubLock) { if (hub == null && pending == null) liveAudio?.stop() }
    }

    /** Ripiego: il turno classico di oggi, subito (con origine tap l'orchestrator non ripiega). */
    private fun fallbackToClassic(why: String, p: LivePending? = null) {
        liveSession = false
        if (p?.turned == true) {
            Log.w(tag, "live non disponibile ($why) dopo phrase_turn: niente turno classico nuovo")
            flashError("La live non è partita. Riprova.")
            return
        }
        Log.i(tag, "live dal tap non disponibile ($why): turno classico")
        scope.launch { startTurn() }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Comandi veloci prima della live (DESIGN-comandi-veloci.md)
    // ─────────────────────────────────────────────────────────────────────────

    /** "Ti ascolto": primo ascolto, rinnovo del timer o (retry) una frase nuova. */
    private fun onLiveListen(msg: JSONObject) {
        val reqId = msg.optString("req_id")
        val retry = msg.optBoolean(QuickCommand.RETRY)
        val maxMs = msg.optLong(QuickCommand.MAX_MS, QuickCommand.MAX_LISTEN_MS)
            .coerceIn(QuickCommand.MIN_LISTEN_MS, QuickCommand.MAX_LISTEN_MS)
        val p = pending
        val h = phraseHold
        when {
            p != null && p.quick && p.reqId == reqId -> listen(p, maxMs, retry)
            h != null && h.reqId == reqId && retry -> {
                val tail = if (h.spoke) TRIGGER_LISTEN_DELAY_MS else 0L
                if (!resumeHold(h)) return
                synchronized(hubLock) { newSegment(h) }
                scope.launch {
                    delay(tail)   // la coda del TTS non deve finire nella frase nuova
                    if (pending !== h) return@launch
                    stopClassicAudio()
                    if (captureFor(h)) listen(h, maxMs)
                }
            }
            else -> Log.i(tag, "live_listen per req $reqId ignorato (in attesa: ${p?.reqId ?: h?.reqId ?: "-"})")
        }
    }

    /** Manda all'orchestrator quello che non ha ancora sentito; da qui [feedMicFrame] continua dal vivo. */
    private fun listen(p: LivePending, maxMs: Long, retry: Boolean = false): Unit = synchronized(hubLock) {
        if (pending !== p || p.phase == Phase.HUB) return
        val now = System.currentTimeMillis()
        if (retry && p.phase == Phase.LISTEN) newSegment(p)
        p.phase = Phase.LISTEN
        if (p.listenSince == 0L) p.listenSince = now
        val audio = p.buffer.from(p.sent)
        for (off in audio.indices step AudioFormat.FRAME_BYTES) {
            ws?.send(audio.toByteString(off, minOf(AudioFormat.FRAME_BYTES, audio.size - off)))
        }
        p.sent += audio.size
        p.listening = true
        armTimer(p, minOf(maxMs, p.listenSince + totalListenMs - now)) {
            Log.w(tag, "nessuna decisione sulla frase della richiesta ${p.reqId}: annullata")
            releaseCapture(p)
            sendLiveCancel(p.reqId)
            // Non il turno classico: ha già parlato, un microfono riaperto in silenzio confonde
            flashError("Jarvis non ha risposto. Riprova.")
        }
        setState(HeadState.LISTENING)
        Log.i(tag, "live_listen req ${p.reqId}: ${audio.size / CommandBuffer.BYTES_PER_MS} ms dal buffer, poi dal vivo")
    }

    /** Fine della frase in ascolto: da qui i frame restano nel buffer. false = non è la nostra. */
    private fun onPhraseSpeechEnd(): Boolean = synchronized(hubLock) {
        val p = pending ?: return false
        if (!p.listening) return false
        p.listening = false
        setState(HeadState.THINKING)
        true
    }

    /** Da qui è un turno classico: il mic della live si spegne e la richiesta resta da parte. */
    private fun onPhraseTurn(reqId: String) {
        synchronized(hubLock) {
            val p = pending
            if (p == null || !p.quick || p.reqId != reqId || p.phase == Phase.HUB) {
                Log.i(tag, "phrase_turn per req $reqId ignorato (in attesa: ${p?.reqId ?: "-"})")
                return
            }
            pending = null
            phraseHold = p
            p.turned = true
            p.listening = false
            if (p.captured) liveAudio?.stop()
            p.captured = false
            armTimer(p, holdMs) {
                Log.w(tag, "nessun esito per la richiesta ${p.reqId} in $holdMs ms")
                sendLiveCancel(p.reqId)
            }
            setState(HeadState.THINKING)
        }
        Log.i(tag, "phrase_turn req $reqId: turno classico")
    }

    /** Comando finito: suono (solo se Jarvis non ha già parlato) ed esito sulla lente. Il testo mai nel log. */
    private fun onPhraseDone(msg: JSONObject) {
        val reqId = msg.optString("req_id")
        val p = (pending ?: phraseHold)?.takeIf { it.quick && it.reqId == reqId && it.phase != Phase.HUB }
        if (p == null || !(takePending(p) || takeHold(p))) {
            Log.i(tag, "phrase_done per req $reqId ignorato")
            return
        }
        releaseCapture(p)
        val ok = msg.optBoolean(QuickCommand.OK)
        val text = if (msg.isNull(QuickCommand.TEXT)) "" else msg.optString(QuickCommand.TEXT).trim()
        val speaking = _state.value == HeadState.SPEAKING
        Log.i(tag, "phrase_done req $reqId: ok=$ok${if (speaking) ", il TTS suona ancora" else ""}")
        if (ok || speaking) showOutcome(p, text, if (ok) "Fatto" else "Non riuscito")
        if (speaking) return   // a riposo ci porta il suo tts_done
        streaming = false
        awaitingReady = false
        onLocalMicStop?.invoke()
        if (!ok) { flashError(text.ifEmpty { "Non riuscito" }); return }
        if (!p.spoke) playDone()
        setState(HeadState.IDLE)
    }

    /** Esito nello storico, da dove la lente prende l'ultima risposta. Senza [text] non copre quella già data. */
    private fun showOutcome(p: LivePending, text: String, default: String) {
        val list = _history.value
        val last = list.lastOrNull()?.takeIf { it !== p.lastTurn }   // solo il turno di questa frase
        when {
            last != null && last.jarvis == null -> _history.value = list.dropLast(1) + last.copy(jarvis = text.ifEmpty { default })
            last != null && (text.isEmpty() || text == last.jarvis) -> Unit
            else -> _history.value = (list + DialogTurn(jarvis = text.ifEmpty { default })).takeLast(MAX_HISTORY)
        }
    }

    private fun playDone() {
        val remote = remoteTtsWriter
        if (remote != null) { remote(DoneChime.pcm); return }
        scope.launch {   // la scrittura blocca finché suona
            localPlayer.start()
            localPlayer.write(DoneChime.pcm)
        }
    }

    /**
     * Quale audio va all'hub, più quello detto durante l'handshake. Senza un valore valido: tutto,
     * oppure niente dopo phrase_turn (un comando già partito non va rieseguito da Gemini).
     */
    private fun setReplay(p: LivePending, replay: String) = synchronized(hubLock) {
        val r = when (replay) {
            QuickCommand.REPLAY_ALL, QuickCommand.REPLAY_LAST, QuickCommand.REPLAY_NONE -> replay
            else -> if (p.turned) QuickCommand.REPLAY_NONE else QuickCommand.REPLAY_ALL
        }
        p.replayNone = r == QuickCommand.REPLAY_NONE
        p.replayFrom = when (r) {
            QuickCommand.REPLAY_ALL -> 0
            QuickCommand.REPLAY_LAST -> p.segment
            else -> p.buffer.length
        }
    }

    /** Sotto hubLock: comincia una frase nuova; se serve l'audio più vecchio le fa posto. */
    private fun newSegment(p: LivePending) {
        p.buffer.keepLast(CommandBuffer.PHRASE_MAX_BYTES / 2)
        p.segment = p.buffer.length
        p.sent = p.segment
        p.spoke = false
        p.lastTurn = _history.value.lastOrNull()
    }

    /**
     * Sotto hubLock: scadenza della fase di [p], che chiude la richiesta e poi chiama [onExpired].
     * Ogni passaggio di fase o rinnovo la annulla ([LivePending.disarm]), anche se sta già scattando.
     */
    private fun armTimer(p: LivePending, ms: Long, onExpired: () -> Unit) {
        p.disarm()
        val seq = p.timerSeq
        p.timer = scope.launch {
            delay(ms)
            val ours = synchronized(hubLock) { p.timerSeq == seq && (takePending(p) || takeHold(p)) }
            if (ours) onExpired()
        }
    }

    /** Toglie [h] se è ancora il comando veloce da parte. */
    private fun takeHold(h: LivePending): Boolean = synchronized(hubLock) {
        if (phraseHold !== h) return false
        phraseHold = null
        h.disarm()
        true
    }

    /** Rinuncia al comando veloce da parte (tap, stop, richiesta nuova, WS caduta): live_cancel. false = non c'era. */
    private fun dropHold(why: String): Boolean {
        val h = phraseHold ?: return false
        if (!takeHold(h)) return false
        Log.i(tag, "comando veloce ${h.reqId} chiuso ($why)")
        sendLiveCancel(h.reqId)
        return true
    }

    /** Dopo phrase_turn arriva la live o una riprova: [h] torna in attesa. false = chiuso nel frattempo. */
    private fun resumeHold(h: LivePending): Boolean = synchronized(hubLock) {
        if (!takeHold(h)) return false
        pending = h
        h.phase = Phase.LISTEN
        h.listenSince = 0L
        setState(HeadState.THINKING)
        true
    }

    /** announce{call_id,text,urgent} dall'orchestrator (19.12 D6): all'hub, lo legge Gemini. */
    private fun relayAnnounce(msg: JSONObject) {
        val h = hub
        val cid = msg.optString("call_id")
        if (h == null || (cid.isNotEmpty() && cid != h.callId)) {
            Log.w(tag, "announce per la call ${cid.ifEmpty { "-" }} scartato (nessuna sessione hub)")
            return
        }
        msg.put("call_id", h.callId)
        if (h.sendControl(msg.toString())) Log.i(tag, "announce inoltrato all'hub (call ${h.callId})")
        else Log.w(tag, "announce non inoltrato: sessione hub non attiva")
    }

    /**
     * `video{call_id,on,paused}` all'hub: fotocamera del device accesa o in pausa (occhiali in
     * pausa da un tap), così `guarda` risponde "in pausa" invece di aspettare una foto. Solo se
     * l'offer ha dichiarato `video`; altrimenti (e senza sessione attiva) non fa niente.
     */
    fun sendLiveVideoState(on: Boolean, paused: Boolean, reason: String = "") {
        val h = hub ?: return
        if (!hubVideo) return
        if (h.sendControl(HubClient.videoJson(h.callId, on, paused, reason))) {
            Log.i(tag, "stato della fotocamera all'hub: on=$on paused=$paused" + if (reason.isNotEmpty()) " reason=$reason" else "")
        }
    }

    /**
     * Tasto di cattura (C4): la foto nitida è pronta, l'hub fa chiamare `guarda`. Solo se l'accept
     * ha preso `look`; false = non mandato (resta l'avviso sulla lente).
     */
    fun sendLook(): Boolean {
        val h = hub ?: return false
        if (!h.hasCap(HubClient.CAP_LOOK)) return false
        return h.sendControl(HubClient.lookJson(h.callId)).also { if (it) Log.i(tag, "look all'hub (call ${h.callId})") }
    }

    /**
     * Posizione del telefono durante la live (`{"type":"geo","call_id",lat,lon,acc_m,age_s}`): la
     * usa l'hub per i prossimi giri di Hermes. false = non mandata (nessuna sessione attiva). Nel
     * log solo has_geo, precisione ed età, mai le coordinate.
     */
    fun sendLiveGeo(geo: LiveGeo): Boolean {
        val h = hub ?: return false
        return h.sendControl(LiveGeo.messageJson(h.callId, geo))
            .also { if (it) Log.i(tag, "geo all'hub (call ${h.callId}): ${geo.logFields()}") }
    }

    /**
     * `peer_tools` e `caps` dell'offer: strumenti della lente con la loro preferenza, strumenti
     * della navigazione con la capacità `nav` solo insieme (3.2.1).
     */
    internal fun liveOfferTools(): Pair<List<String>, List<String>> {
        val lens = if (livePeerToolsEnabled()) livePeerTools else emptyList()
        val nav = if (liveNavTools.isNotEmpty() && runCatching { liveNavToolsEnabled() }.getOrDefault(false)) liveNavTools else emptyList()
        val caps = if (nav.isNotEmpty()) liveCaps + HubClient.CAP_NAV else liveCaps
        return (lens + nav) to caps
    }

    /**
     * Evento della scelta della navigazione a voce sulla lente (`nav_event`, DESIGN-nav-voce.md
     * 3.2.4): solo con la capacità `nav` presa dall'hub. false = non mandato. Mai nomi.
     */
    fun sendNavEvent(event: String, pick: String, n: Int?, mode: String?, via: String?, status: String?): Boolean {
        val h = hub ?: return false
        if (!h.hasCap(HubClient.CAP_NAV)) return false
        return h.sendControl(HubClient.navEventJson(h.callId, event, pick, n, mode, via, status))
            .also { if (it) Log.i(tag, "nav_event $event pick $pick all'hub") }
    }

    /** Voce scelta sulla lente da una lista con `scegli` (C2). false = non mandata. */
    fun sendLensSelect(reqId: String, index: Int, voce: String): Boolean {
        val h = hub ?: return false
        return h.sendControl(HubClient.lensSelectJson(h.callId, reqId, index, voce))
            .also { if (it) Log.i(tag, "lens_select $reqId voce $index all'hub") }
    }

    /** Conferma toccata sulla lente (C3): [answer] `yes` o `no`. false = non mandata. */
    fun sendConfirmReply(id: String, answer: String, source: String): Boolean {
        val h = hub ?: return false
        if (!h.hasCap(HubClient.CAP_CONFIRM_TAP)) return false
        return h.sendControl(HubClient.confirmReplyJson(h.callId, id, answer, source))
            .also { if (it) Log.i(tag, "confirm_reply $id $answer ($source) all'hub") }
    }

    // ── C1: frasi del modello per la lente ──────────────────────────────────

    /**
     * Riga del transcript dell'hub. Senza `captions_phrase` presa: subito in [liveLine], come
     * prima. Con la capacità le frasi del modello vanno in coda e [liveLine] passa alla successiva
     * al più ogni [phraseMinMs]; una riga del chiamante passa subito, senza togliere le frasi in coda.
     */
    private fun onLiveTranscript(role: String, text: String) {
        if (!phraseMode) {
            _liveLine.value = LiveLine(role, text)
            return
        }
        synchronized(phraseLock) {
            val now = System.currentTimeMillis()
            val line = LiveLine(role, text)
            if (line.fromUser) {
                // Passa davanti, ma le frasi del modello ancora in coda restano: la trascrizione del
                // chiamante arriva spesso in ritardo, a risposta già partita (review 13/12). La coda
                // la svuotano solo il barge-in (onClear) e la fine della live.
                liveTurn++
                _liveLine.value = line.copy(turn = liveTurn)
                phraseShownAt = now
                if (phrases.isNotEmpty()) {
                    phraseJob?.cancel(); phraseJob = null
                    pumpPhrasesLocked()
                }
                return
            }
            phrases.addLast(line.copy(turn = liveTurn))
            pumpPhrasesLocked()
        }
    }

    /** Sotto [phraseLock]. */
    private fun pumpPhrasesLocked() {
        if (phrases.isEmpty() || phraseJob?.isActive == true) return
        val wait = phraseShownAt + phraseMinMs - System.currentTimeMillis()
        if (wait <= 0) {
            _liveLine.value = phrases.removeFirst()
            phraseShownAt = System.currentTimeMillis()
            if (phrases.isEmpty()) return
        }
        phraseJob = scope.launch {
            delay(if (wait <= 0) phraseMinMs else wait)
            synchronized(phraseLock) {
                phraseJob = null
                pumpPhrasesLocked()
            }
        }
    }

    private fun resetPhrases() {
        synchronized(phraseLock) {
            phrases.clear()
            phraseJob?.cancel(); phraseJob = null
            phraseShownAt = 0L
            liveTurn = 0
            phraseMode = false
        }
    }

    private fun newReqId(): String = java.util.UUID.randomUUID().toString().replace("-", "").take(16)
    private fun setState(s: HeadState) {
        if (s != HeadState.ERROR) _statusMessage.value = null  // il messaggio vive solo in ERROR
        _state.value = s
        stateSeq.incrementAndGet()
        stateSince.set(System.currentTimeMillis())
        if (s != HeadState.LISTENING) _amplitude.value = 0f
    }

    /**
     * Watchdog anti-stuck: se uno stato d'attesa resta appeso troppo a lungo (es. nessun
     * tts_done arriva → THINKING infinito), resetta a IDLE (o ERROR per CONNECTING).
     * In live session i tempi sono più lunghi → nessun timeout.
     */
    private suspend fun watchdog() {
        while (true) {
            delay(2_000)
            if (liveSession) { stateSince.set(System.currentTimeMillis()); continue }
            val s = _state.value
            val limit = when (s) {
                HeadState.CONNECTING -> 12_000L
                // LISTENING sotto i 60s del session timeout server: così il watchdog vince
                // la corsa e ferma mic+streaming PRIMA che il server mandi il tts_done nudo.
                HeadState.LISTENING -> 55_000L
                HeadState.THINKING -> 45_000L
                HeadState.SPEAKING -> 90_000L
                else -> Long.MAX_VALUE   // IDLE / ERROR: nessun timeout
            }
            if (System.currentTimeMillis() - stateSince.get() > limit) {
                Log.w(tag, "watchdog: stato $s bloccato → reset")
                streaming = false
                awaitingReady = false
                onLocalMicStop?.invoke()
                localPlayer.stop()
                if (s == HeadState.CONNECTING) {
                    ws?.cancel(); ws = null
                    flashError("Jarvis non risponde")
                } else {
                    setState(HeadState.IDLE)
                }
            }
        }
    }
    private fun touch() { lastActivity.set(System.currentTimeMillis()) }

    /**
     * Mostra ERROR con un messaggio leggibile, poi torna IDLE se nessun'altra transizione
     * è avvenuta. [message] null = usa la label generica di ERROR in UI.
     */
    private fun flashError(message: String? = null) {
        _statusMessage.value = message
        setState(HeadState.ERROR)
        scope.launch {
            delay(ERROR_FLASH_MS)
            if (_state.value == HeadState.ERROR) setState(HeadState.IDLE)
        }
    }

    private suspend fun ttlLoop() {
        while (true) {
            delay(1_000)
            if (ws == null) continue
            if (liveSession || phraseHold != null || _state.value != HeadState.IDLE) { touch(); continue }
            if (System.currentTimeMillis() - lastActivity.get() > config.ttlMillis) {
                closeConnection("idle > ${config.ttlMillis}ms")
            }
        }
    }

    companion object {
        private const val FW = "android-mobile-0.1.0"
        private const val MAX_HISTORY = 50
        private const val TRIGGER_LISTEN_DELAY_MS = 800L  // attesa fine coda TTS prima del multiturn
        private const val ERROR_FLASH_MS = 3600L          // durata visualizzazione messaggio d'errore
        private const val FALLBACK_WAIT_MS = 5_000L       // attesa del ripiego dell'orchestrator dopo hub_rejected/unreachable
        /**
         * Tap con live: l'offer all'hub aspetta al più fino a qui (dal tap) che nel buffer compaia
         * un comando, perché `offer_extra.command` decide l'apertura ("Eccomi" o sessione rapida)
         * e dopo un tap il parlato inizia con 0,3-0,8 s di ritardo. Con il parlato già nel buffer
         * l'offer parte subito; senza comando l'"Eccomi" arriva al più ~1 s dopo.
         */
        const val COMMAND_WINDOW_MS = 1_200L

        /** C1: al più una frase del modello ogni tanto sulla lente (DESIGN-fase3-4.md, 7.2). */
        const val PHRASE_MIN_MS = 2_000L

        /** HubClient di produzione: accept tardivo (7 s) per le sessioni dal tap, 8 s come oggi per le altre. */
        fun defaultHubClient(
            spec: HubLiveStart.Start,
            offer: () -> String,
            listener: HubClient.Listener,
            connectTimeoutMs: Int = 5_000,
            acceptTimeoutMs: Int = if (spec.fromRequest) LiveWake.ACCEPT_TIMEOUT_MS else 8_000,
            endGraceMs: Long = 1_000,
        ): HubClient = HubClient(spec.host, spec.port, spec.callId, offer, listener,
            connectTimeoutMs = connectTimeoutMs, acceptTimeoutMs = acceptTimeoutMs, endGraceMs = endGraceMs)

        /** Eventi del turn-loop orchestrator ignorati durante una sessione hub. */
        private val TURN_EVENTS = setOf(
            MsgType.READY, MsgType.SPEECH_END, MsgType.TTS_START, MsgType.TTS_DONE, MsgType.TRIGGER_LISTEN,
        )
    }
}

/**
 * Frase completata in sessione hub (transcript dell'hub): [role] "caller" per l'utente e
 * "assistant" per il modello (voice_live_hub/session.py); "user" accettato per sicurezza.
 */
data class LiveLine(
    val role: String,
    val text: String,
    /**
     * Turno della live (C1): le frasi del modello dello stesso turno hanno lo stesso numero. [NO_TURN]
     * = hub senza `captions_phrase` (righe intere, come nella 0.6.3).
     */
    val turn: Int = NO_TURN,
) {
    companion object {
        const val NO_TURN = -1
    }

    val fromUser: Boolean get() = role == "caller" || role == "user"
}

/** Una coppia di turno conversazione per lo storico (ts = per ordinamento cronologico). */
data class DialogTurn(
    val user: String? = null,
    val jarvis: String? = null,
    val ts: Long = System.currentTimeMillis(),
)
