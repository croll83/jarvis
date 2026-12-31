package com.jarvis.voice.shared.hub

import com.jarvis.voice.shared.audio.Pcm
import com.jarvis.voice.shared.protocol.EndReason
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Client TCP verso il Voice Live Hub per UNA sessione live (una connessione = una sessione).
 *
 *   start() → connect → offer → accept → audio full-duplex (mic 16 kHz su, modello 24 kHz giù)
 *   hub "clear"   → [Listener.onClear] (barge-in: svuota il playback SUBITO)
 *   hub "hangup"  → [Listener.onEnded] "hub_hangup" (end_call o timeout lato hub)
 *   hub "transcript" → [Listener.onTranscript] (una frase completata, utente o modello)
 *   hub "snapshot" → [Listener.onSnapshot] su un thread a parte, risposta `frame` con il JPEG
 *                   o con `error:"no_video"` (peer senza fotocamera: oggi tutti tranne gli occhiali);
 *                   `budget_ms` (hub delle fasi 3 e 4) = quanto può durare la risposta
 *   hub "tool_call" → [Listener.onToolCall] su un thread a parte, risposta `tool_result` (strumenti
 *                   della lente, solo se l'offer li ha dichiarati in `peer_tools`)
 *   hub "confirm_request" / "confirm_done" → conferma a tocco sulla lente (capacità `confirm_tap`)
 *   end()         → manda {"type":"ended"} e chiude (fine decisa dal device, nessun callback)
 *
 * Esiste solo tra inizio e fine della sessione live: nessun thread/socket fuori sessione.
 * I callback arrivano dal thread di lettura (onEnded anche da quello di scrittura).
 *
 * [offerProvider] gira sul thread di lettura DOPO la connect e prima dell'offer: per le
 * sessioni dal tap decide `offer_extra.command` sul buffer del comando il più tardi possibile
 * (può bloccare per poco, vedi CommandBuffer.awaitCommand).
 */
class HubClient(
    private val host: String,
    private val port: Int,
    val callId: String,
    private val offerProvider: () -> String,
    private val listener: Listener,
    private val connectTimeoutMs: Int = 5_000,
    private val acceptTimeoutMs: Int = 8_000,
    private val endGraceMs: Long = 1_000,
) {
    constructor(
        host: String,
        port: Int,
        callId: String,
        offerJson: String,
        listener: Listener,
        connectTimeoutMs: Int = 5_000,
        acceptTimeoutMs: Int = 8_000,
        endGraceMs: Long = 1_000,
    ) : this(host, port, callId, { offerJson }, listener, connectTimeoutMs, acceptTimeoutMs, endGraceMs)

    interface Listener {
        fun onAccepted()
        /** Parlato del modello, PCM 24 kHz mono. */
        fun onAudio(pcm: ShortArray)
        fun onClear()
        /** Fine NON chiesta da noi: reason = motivo del contratto (hub_hangup, hub_rejected, ...). */
        fun onEnded(reason: String)

        /**
         * Frase completata dell'hub, per la lente degli occhiali. `role` come lo manda l'hub
         * (voice_live_hub/session.py): "caller" per l'utente, "assistant" per il modello.
         */
        fun onTranscript(role: String, text: String) {}

        /**
         * L'hub chiede una foto (tool `guarda`). Gira su un thread suo e può bloccare (fotocamera
         * aperta a richiesta): la risposta parte quando ritorna. null = nessuna immagine, l'hub
         * riceve `error:"no_video"`. Default: nessuna fotocamera.
         */
        fun onSnapshot(reqId: String, fresh: Boolean): Snapshot? = null

        /**
         * Come sopra, con [budgetMs] = `budget_ms` dello `snapshot` (quanto aspetta l'hub meno un
         * secondo), null se l'hub non lo manda. Default: la versione senza budget.
         */
        fun onSnapshot(reqId: String, fresh: Boolean, budgetMs: Long?): Snapshot? = onSnapshot(reqId, fresh)

        /**
         * L'hub chiama uno strumento della lente (`glasses_show_card`, `glasses_show_list`,
         * `glasses_clear`, argomenti già tagliati dall'hub). Gira su un thread suo e può bloccare: la
         * risposta `tool_result` parte quando ritorna. Default: `disabled`.
         */
        fun onToolCall(reqId: String, name: String, args: JSONObject): ToolOutcome = ToolOutcome.error(ToolOutcome.DISABLED)

        /** Conferma da mostrare sulla lente (comando L3): [id] del Pending dell'hub, [ttlS] in secondi. */
        fun onConfirmRequest(id: String, text: String, ttlS: Int) {}

        /** Conferma chiusa dall'hub: `yes`, `no` o `cancelled`. */
        fun onConfirmDone(id: String, outcome: String) {}
    }

    /**
     * Foto per la risposta a `snapshot`: JPEG (ben sotto [HubIpc.MAX_FRAME] dopo il base64). [src]
     * = da dove viene (`latest`, `stream`, `detail`), vuoto = non mandato.
     */
    class Snapshot(val jpeg: ByteArray, val width: Int = 0, val height: Int = 0, val ageMs: Long = 0, val src: String = "",
                   /** Senza immagine: codice di `frame.error` (oggi solo [FRAME_TIMEOUT]); vuoto con l'immagine. */
                   val error: String = "") {
        companion object {
            /**
             * Fotocamera usabile ma nessun fotogramma entro il budget: l'hub riceve `timeout` e fa
             * il secondo tentativo (con `no_video` non lo farebbe: review 13/12).
             */
            fun timedOut(): Snapshot = Snapshot(ByteArray(0), error = FRAME_TIMEOUT)
        }
    }

    /**
     * Esito di un `tool_call`: [output] (testo fisso per Gemini) oppure [error] (`no_lens`,
     * `bad_args`, `disabled`; per i `nav_*` i codici di DESIGN-nav-voce.md 3.1.2). [result] = blocco
     * `nav` (3.1.2), sempre presente per gli strumenti della navigazione, anche con [error].
     */
    class ToolOutcome private constructor(val output: String?, val error: String?, val result: JSONObject? = null) {
        val ok: Boolean get() = error == null

        /** Senza [result]: nomi e indirizzi delle destinazioni non vanno nei log. */
        override fun toString(): String = (if (ok) "ok($output)" else "error($error)") +
            (result?.let { r -> " nav(status=${r.optString("status")}, stage=${r.optString("stage")}, lens=${r.optString("lens")}, " +
                "results=${r.optJSONArray("results")?.length() ?: 0})" } ?: "")

        companion object {
            const val NO_LENS = "no_lens"
            const val BAD_ARGS = "bad_args"
            const val DISABLED = "disabled"

            fun ok(output: String) = ToolOutcome(output, null)
            fun error(code: String) = ToolOutcome(null, code)
            fun ok(output: String, result: JSONObject?) = ToolOutcome(output, null, result)
            fun error(code: String, result: JSONObject?) = ToolOutcome(null, code, result)
        }
    }

    enum class State { IDLE, CONNECTING, OFFERED, ACTIVE, CLOSED }

    @Volatile var state: State = State.IDLE
        private set

    private val closed = AtomicBoolean(false)
    private val sendQueue = LinkedBlockingQueue<ByteArray>(MAX_QUEUED + MAX_KEPT)
    /** Frame di [prime] ancora in coda da non scartare mai (per identità): fuori dal tetto di [sendAudio]. */
    private val kept = ConcurrentHashMap.newKeySet<ByteArray>()
    @Volatile private var socket: Socket? = null

    /**
     * Campo `video` dell'`accept` (hub con i fotogrammi dai device, f7ae9f2/c2dcd0c): true = l'hub
     * ha preso la fotocamera (Gemini ha `guarda`), false = l'ha rifiutata (video_enabled o net_video
     * spenti). null = accept senza `video`: offer senza video, oppure hub precedente (lo ignora).
     */
    @Volatile var acceptVideo: Boolean? = null
        private set

    /**
     * `peer_tools` dell'accept: gli strumenti della lente che l'hub ha preso. null = campo assente
     * (offer senza `peer_tools`, oppure hub che non li conosce): nessuno strumento.
     */
    @Volatile var acceptPeerTools: List<String>? = null
        private set

    /** `caps` dell'accept: le capacità prese dall'hub. null = campo assente, nessuna. */
    @Volatile var acceptCaps: List<String>? = null
        private set

    /** L'hub ha preso la capacità [cap] (vedi [CAP_CAPTIONS_PHRASE], [CAP_CONFIRM_TAP], [CAP_LOOK]). */
    fun hasCap(cap: String): Boolean = acceptCaps?.contains(cap) == true

    /** Motivo del `rejected` dell'hub (provider_unavailable, too many calls, timeout...), vuoto se nessuno. */
    @Volatile var rejectDetail: String = ""
        private set

    fun start() {
        if (state != State.IDLE) return
        state = State.CONNECTING
        thread(name = "jarvis-hub-rx", isDaemon = true) { runReader() }
    }

    /** Frame mic (PCM 16 kHz s16le). Scartato finché l'offer non è partito o a sessione chiusa. */
    fun sendAudio(pcm: ByteArray) {
        val s = state
        if (closed.get() || (s != State.OFFERED && s != State.ACTIVE)) return
        val frame = HubIpc.encodeAudio(callId, pcm)
        // Rete lenta: meglio perdere audio vecchio che bloccare il thread del mic. Si scarta
        // solo audio: un frame di controllo in coda (frame con la foto, announce) deve arrivare.
        while (sendQueue.size - kept.size >= MAX_QUEUED || !sendQueue.offer(frame)) {
            if (!dropOldestAudio()) return
        }
    }

    /** Toglie il frame audio più vecchio dalla coda. false = in coda c'è solo controllo. */
    private fun dropOldestAudio(): Boolean {
        val it = sendQueue.iterator()
        while (it.hasNext()) {
            val f = it.next()
            if (f.isNotEmpty() && f[0].toInt() == HubIpc.AUDIO && f !in kept) {
                it.remove()
                return true
            }
        }
        return false
    }

    /**
     * Buffer del comando (19.12, D1): va all'hub dopo l'accept e prima del mic dal vivo, a pezzi
     * da 100 ms come `prime()` del wakeword-server. Non scarta l'inizio come [sendAudio] a coda
     * piena: aspetta il writer per poco, poi rinuncia al resto. Ritorna i byte accodati.
     * [keep] (comandi veloci, fino a 20 s): con la rete lenta il mic dal vivo non lo scarta.
     */
    fun prime(pcm: ByteArray, keep: Boolean = false): Int {
        if (closed.get() || state != State.ACTIVE) return 0
        val len = pcm.size - pcm.size % 2
        var off = 0
        while (off < len) {
            val n = minOf(PRIME_CHUNK, len - off)
            val frame = HubIpc.encodeAudio(callId, pcm, off, n)
            if (keep) kept.add(frame)
            if (closed.get() || !sendQueue.offer(frame, PRIME_WAIT_MS, TimeUnit.MILLISECONDS)) {
                kept.remove(frame)
                break
            }
            off += n
        }
        return off
    }

    /** Frame di controllo JSON verso l'hub a sessione attiva (es. `announce`). false = non inviato. */
    fun sendControl(json: String): Boolean {
        if (closed.get() || state != State.ACTIVE) return false
        return sendQueue.offer(HubIpc.encodeJson(json), PRIME_WAIT_MS, TimeUnit.MILLISECONDS)
    }

    /** Fine decisa dal device (tap, fine orchestrator, errore locale): ended + chiusura. */
    fun end() {
        if (!closed.compareAndSet(false, true)) return
        val wasConnected = socket != null
        state = State.CLOSED
        if (wasConnected) {
            sendQueue.clear()
            sendQueue.offer(HubIpc.encodeJson(JSONObject().put("type", "ended").put("call_id", callId).toString()))
            sendQueue.offer(POISON)
            // Rete verso l'hub morta: il writer può restare bloccato in write per minuti.
            // Dopo un attimo di grazia per far uscire "ended", il socket si chiude comunque.
            thread(name = "jarvis-hub-close", isDaemon = true) {
                runCatching { Thread.sleep(endGraceMs) }
                runCatching { socket?.close() }
            }
        }
        // Se la connect è ancora in corso ci pensa runReader a chiudere il socket.
    }

    private fun runReader() {
        val s = Socket()
        try {
            s.tcpNoDelay = true
            s.keepAlive = true   // dopo l'accept niente timeout di lettura: almeno il keepalive TCP
            s.connect(InetSocketAddress(host, port), connectTimeoutMs)
            s.soTimeout = acceptTimeoutMs   // l'hub deve rispondere all'offer in tempi brevi
        } catch (e: IOException) {
            runCatching { s.close() }
            finish(REASON_UNREACHABLE)
            return
        }
        socket = s
        // end() durante la connect: chiudi senza offer (ricontrollo DOPO aver pubblicato il socket).
        if (closed.get()) { runCatching { s.close() }; return }

        val output = runCatching { BufferedOutputStream(s.getOutputStream()) }.getOrNull()
        val input = runCatching { DataInputStream(BufferedInputStream(s.getInputStream())) }.getOrNull()
        if (output == null || input == null) { finish(REASON_UNREACHABLE); return }

        val offerJson = runCatching { offerProvider() }.getOrNull()
        if (offerJson == null) { finish(REASON_ERROR); return }
        if (closed.get()) { runCatching { s.close() }; return }   // end() durante la decisione
        sendQueue.offer(HubIpc.encodeJson(offerJson))   // primo frame: l'offer
        if (state == State.CONNECTING) state = State.OFFERED
        thread(name = "jarvis-hub-tx", isDaemon = true) { runWriter(output) }

        try {
            while (true) {
                val f = HubIpc.readFrame(input) ?: break
                when (f) {
                    is HubIpc.Frame.Json -> if (!handleJson(f.text, s)) return
                    is HubIpc.Frame.Audio ->
                        if (state == State.ACTIVE && f.callId == callId && f.pcm.size >= 2) {
                            listener.onAudio(Pcm.toShorts(f.pcm))
                        }
                }
            }
            // EOF senza hangup: prima dell'accept = l'hub ci ha rifiutati in silenzio
            finish(if (state == State.ACTIVE) REASON_ERROR else REASON_REJECTED)
        } catch (e: SocketTimeoutException) {
            finish(REASON_UNREACHABLE)
        } catch (e: Exception) {
            finish(if (state == State.ACTIVE) REASON_ERROR else REASON_UNREACHABLE)
        }
    }

    /** false = sessione chiusa, il reader si ferma. */
    private fun handleJson(text: String, s: Socket): Boolean {
        val msg = runCatching { JSONObject(text) }.getOrNull() ?: return true
        val cid = msg.optString("call_id", "")
        val ours = cid.isEmpty() || cid == callId
        when (msg.optString("type")) {
            "accept" -> if (cid == callId && state == State.OFFERED) {
                runCatching { s.soTimeout = 0 }
                acceptVideo = if (msg.has("video")) msg.optBoolean("video", false) else null
                acceptPeerTools = stringList(msg, "peer_tools")
                acceptCaps = stringList(msg, "caps")
                state = State.ACTIVE
                listener.onAccepted()
            }
            // Qualsiasi "rejected" è un abort, anche senza call_id.
            "rejected" -> {
                rejectDetail = msg.optString("reason", "").take(80)
                finish(REASON_REJECTED); return false
            }
            "clear" -> if (ours && state == State.ACTIVE) listener.onClear()
            "hangup" -> if (ours) { finish(REASON_HANGUP); return false }
            "transcript" -> if (ours && state == State.ACTIVE) {
                val t = msg.optString("text")
                if (t.isNotBlank()) listener.onTranscript(msg.optString("role"), t)
            }
            "snapshot" -> if (ours && state == State.ACTIVE) {
                val reqId = msg.optString("req_id")
                if (reqId.isNotEmpty()) {
                    val fresh = msg.optBoolean("fresh", true)
                    val budget = if (msg.has("budget_ms")) msg.optLong("budget_ms", 0L).takeIf { it > 0 } else null
                    thread(name = "jarvis-hub-snapshot", isDaemon = true) { answerSnapshot(reqId, fresh, budget) }
                }
            }
            "tool_call" -> if (ours && state == State.ACTIVE) {
                val reqId = msg.optString("req_id")
                val name = msg.optString("name")
                if (reqId.isNotEmpty() && name.isNotEmpty()) {
                    val args = msg.optJSONObject("args") ?: JSONObject()
                    thread(name = "jarvis-hub-tool", isDaemon = true) { answerTool(reqId, name, args) }
                }
            }
            "confirm_request" -> if (ours && state == State.ACTIVE) {
                val id = msg.optString("id")
                if (id.isNotEmpty()) {
                    runCatching {
                        listener.onConfirmRequest(id, msg.optString("text"), msg.optInt("ttl_s", CONFIRM_TTL_S).coerceIn(1, 600))
                    }
                }
            }
            "confirm_done" -> if (ours && state == State.ACTIVE) {
                val id = msg.optString("id")
                if (id.isNotEmpty()) runCatching { listener.onConfirmDone(id, msg.optString("outcome")) }
            }
        }
        return true
    }

    /** `tool_result{call_id, req_id, output}` oppure `tool_result{call_id, req_id, error}`. */
    private fun answerTool(reqId: String, name: String, args: JSONObject) {
        val outcome = runCatching { listener.onToolCall(reqId, name, args) }.getOrElse { ToolOutcome.error(ToolOutcome.NO_LENS) }
        sendControl(toolResultJson(callId, reqId, outcome))
    }

    /** `frame{call_id, req_id, jpeg_b64, w?, h?, age_ms?, src?}` oppure `frame{call_id, req_id, error}`. */
    private fun answerSnapshot(reqId: String, fresh: Boolean, budgetMs: Long?) {
        val shot = runCatching { listener.onSnapshot(reqId, fresh, budgetMs) }.getOrNull()
        val o = JSONObject().put("type", "frame").put("call_id", callId).put("req_id", reqId)
        if (shot == null || shot.jpeg.isEmpty()) {
            // null = nessuna fotocamera (no_video); vuoto con error = fotocamera lenta (timeout)
            o.put("error", if (shot?.error == FRAME_TIMEOUT) FRAME_TIMEOUT else FRAME_NO_VIDEO)
        } else if (shot.jpeg.size > MAX_SNAPSHOT_BYTES) {
            // Frame oltre il MAX_FRAME dell'hub = connessione chiusa, e la chiamata con lei
            o.put("error", FRAME_DECODE)
        } else {
            o.put("jpeg_b64", Base64.getEncoder().encodeToString(shot.jpeg))
            if (shot.width > 0) o.put("w", shot.width)
            if (shot.height > 0) o.put("h", shot.height)
            if (shot.ageMs > 0) o.put("age_ms", shot.ageMs)
            if (shot.src.isNotEmpty()) o.put("src", shot.src)
        }
        // false = sessione già chiusa o coda bloccata: l'hub va in timeout da solo
        sendControl(o.toString())
    }

    private fun runWriter(out: OutputStream) {
        try {
            while (true) {
                val f = sendQueue.take()
                kept.remove(f)
                if (f === POISON) break
                out.write(f)
                if (sendQueue.isEmpty()) out.flush()
            }
            out.flush()
        } catch (e: InterruptedException) {
            // chiusura
        } catch (e: IOException) {
            finish(if (state == State.ACTIVE) REASON_ERROR else REASON_UNREACHABLE)
        } finally {
            if (closed.get()) runCatching { socket?.close() }
        }
    }

    /** Fine non chiesta da noi: chiude tutto e notifica una sola volta. */
    private fun finish(reason: String) {
        if (!closed.compareAndSet(false, true)) return
        state = State.CLOSED
        sendQueue.clear()
        sendQueue.offer(POISON)
        runCatching { socket?.close() }
        listener.onEnded(reason)
    }

    companion object {
        const val REASON_HANGUP = EndReason.HUB_HANGUP
        const val REASON_REJECTED = EndReason.HUB_REJECTED
        const val REASON_UNREACHABLE = EndReason.HUB_UNREACHABLE
        const val REASON_ERROR = EndReason.ERROR

        private const val MAX_QUEUED = 100   // ~2 s di frame da 20 ms
        private const val PRIME_CHUNK = 3_200  // 100 ms a 16 kHz s16le
        private const val MAX_KEPT = CommandBuffer.PHRASE_MAX_BYTES / PRIME_CHUNK
        private const val PRIME_WAIT_MS = 500L
        private val POISON = ByteArray(0)

        /** Codici d'errore di `frame` che l'hub conosce (channels/orchestrator.py FRAME_ERROR_CODES). */
        const val FRAME_NO_VIDEO = "no_video"
        const val FRAME_TIMEOUT = "timeout"
        const val FRAME_DECODE = "decode"
        /** JPEG massimo: in base64 cresce di 4/3 e il frame JSON deve restare sotto 1 MiB. */
        const val MAX_SNAPSHOT_BYTES = 700_000

        // ── fasi 3 e 4 (DESIGN-fase3-4.md, sezione 7): capacità e strumenti della lente ──
        const val CAP_CAPTIONS_PHRASE = "captions_phrase"
        const val CAP_CONFIRM_TAP = "confirm_tap"
        const val CAP_LOOK = "look"
        const val TOOL_SHOW_CARD = "glasses_show_card"
        const val TOOL_SHOW_LIST = "glasses_show_list"
        const val TOOL_CLEAR = "glasses_clear"
        /** Strumenti della lente che l'app degli occhiali dichiara nell'offer (solo i nomi: gli schemi sono dell'hub). */
        val LENS_PEER_TOOLS = listOf(TOOL_SHOW_CARD, TOOL_SHOW_LIST, TOOL_CLEAR)
        /** Capacità che l'app degli occhiali dichiara nell'offer. */
        val LENS_CAPS = listOf(CAP_CAPTIONS_PHRASE, CAP_CONFIRM_TAP, CAP_LOOK)

        // ── navigazione a voce (DESIGN-nav-voce.md 3.2): strumenti e capacità, sempre insieme ──
        const val CAP_NAV = "nav"
        const val TOOL_NAV_SEARCH = "nav_search"
        const val TOOL_NAV_CHOOSE = "nav_choose"
        const val TOOL_NAV_START = "nav_start"
        const val TOOL_NAV_STOP = "nav_stop"
        const val TOOL_NAV_STATUS = "nav_status"
        /** I cinque strumenti della navigazione: nell'offer tutti o nessuno, con [CAP_NAV]. */
        val NAV_PEER_TOOLS = listOf(TOOL_NAV_SEARCH, TOOL_NAV_CHOOSE, TOOL_NAV_START, TOOL_NAV_STOP, TOOL_NAV_STATUS)

        /** `nav_event.event` (3.2.4). */
        const val NAV_EVENT_CHOSEN = "chosen"
        const val NAV_EVENT_MODE = "mode"
        const val NAV_EVENT_STARTED = "started"
        const val NAV_EVENT_CANCELLED = "cancelled"
        const val NAV_EVENT_EXPIRED = "expired"
        const val NAV_EVENT_START_FAILED = "start_failed"
        const val NAV_EVENT_ARRIVED = "arrived"
        /** `nav_event.via`. */
        const val VIA_NEURAL_BAND = "neural_band"
        const val VIA_TOUCHPAD = "touchpad"
        const val VIA_LENS_CLICK = "lens_click"
        const val VIA_VOICE = "voice"
        const val VIA_REMOTE = "remote"
        /** TTL della card di conferma se l'hub non lo manda. */
        const val CONFIRM_TTL_S = 60

        /** `source` di `confirm_reply`. */
        const val SOURCE_LENS_CLICK = "lens_click"
        const val SOURCE_NEURAL_BAND = "neural_band"
        const val SOURCE_TOUCHPAD = "touchpad"

        /** Motivi di `video{reason}`. */
        const val VIDEO_MUTED = "muted"
        const val VIDEO_SESSION_PAUSED = "session_paused"
        const val VIDEO_THERMAL = "thermal"
        const val VIDEO_BATTERY = "battery"
        const val VIDEO_HINGE = "hinge"
        const val VIDEO_ERROR = "error"
        const val VIDEO_USER_OFF = "user_off"

        // 12: i tre strumenti della lente più i cinque della navigazione sono già 8 (3.2.1)
        private const val MAX_LIST = 12
        private const val MAX_LIST_ITEM = 40

        /** Lista di stringhe (al più 12, ognuna al più 40 caratteri) da [key]; null = campo assente o non lista. */
        internal fun stringList(msg: JSONObject, key: String): List<String>? {
            val arr = msg.optJSONArray(key) ?: return null
            return (0 until minOf(arr.length(), MAX_LIST))
                .mapNotNull { i -> arr.opt(i) as? String }
                .filter { it.isNotEmpty() && it.length <= MAX_LIST_ITEM }
        }

        fun toolResultJson(callId: String, reqId: String, outcome: ToolOutcome): String {
            val o = JSONObject().put("type", "tool_result").put("call_id", callId).put("req_id", reqId)
            if (outcome.ok) o.put("output", outcome.output) else o.put("error", outcome.error)
            outcome.result?.let { o.put("result", it) }
            return o.toString()
        }

        /**
         * Evento della scelta sulla lente per l'hub (3.2.4): `{"type":"nav_event","call_id","event",
         * "pick","n"?,"mode"?,"via"?,"status"?}`. Campi vuoti o nulli non mandati. Mai nomi.
         */
        fun navEventJson(callId: String, event: String, pick: String, n: Int?, mode: String?, via: String?, status: String?): String {
            val o = JSONObject().put("type", "nav_event").put("call_id", callId).put("event", event)
            if (pick.isNotEmpty()) o.put("pick", pick)
            n?.let { o.put("n", it) }
            mode?.takeIf { it.isNotEmpty() }?.let { o.put("mode", it) }
            via?.takeIf { it.isNotEmpty() }?.let { o.put("via", it) }
            status?.takeIf { it.isNotEmpty() }?.let { o.put("status", it) }
            return o.toString()
        }

        /** Voce scelta sulla lente da una lista con `scegli` ([index] da 0). */
        fun lensSelectJson(callId: String, reqId: String, index: Int, voce: String): String =
            JSONObject().put("type", "lens_select").put("call_id", callId).put("req_id", reqId)
                .put("index", index).put("voce", voce).toString()

        /** Risposta toccata sulla lente a un `confirm_request`: [answer] `yes` o `no`. */
        fun confirmReplyJson(callId: String, id: String, answer: String, source: String): String =
            JSONObject().put("type", "confirm_reply").put("call_id", callId).put("id", id)
                .put("answer", answer).put("source", source).toString()

        /** Tasto di cattura: la foto nitida è pronta, l'hub fa chiamare `guarda` a Gemini. */
        fun lookJson(callId: String): String = JSONObject().put("type", "look").put("call_id", callId).toString()

        /** Stato della fotocamera del device; [reason] vuoto = non mandato. */
        fun videoJson(callId: String, on: Boolean, paused: Boolean, reason: String = ""): String {
            val o = JSONObject().put("type", "video").put("call_id", callId).put("on", on).put("paused", paused)
            if (reason.isNotEmpty()) o.put("reason", reason)
            return o.toString()
        }
    }
}
