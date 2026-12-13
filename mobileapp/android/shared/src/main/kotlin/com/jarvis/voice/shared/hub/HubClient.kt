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
 *                   o con `error:"no_video"` (peer senza fotocamera: oggi tutti tranne gli occhiali)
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
    }

    /** Foto per la risposta a `snapshot`: JPEG (ben sotto [HubIpc.MAX_FRAME] dopo il base64). */
    class Snapshot(val jpeg: ByteArray, val width: Int = 0, val height: Int = 0, val ageMs: Long = 0)

    enum class State { IDLE, CONNECTING, OFFERED, ACTIVE, CLOSED }

    @Volatile var state: State = State.IDLE
        private set

    private val closed = AtomicBoolean(false)
    private val sendQueue = LinkedBlockingQueue<ByteArray>(MAX_QUEUED)
    @Volatile private var socket: Socket? = null

    /**
     * Campo `video` dell'`accept` (hub con i fotogrammi dai device, f7ae9f2/c2dcd0c): true = l'hub
     * ha preso la fotocamera (Gemini ha `guarda`), false = l'ha rifiutata (video_enabled o net_video
     * spenti). null = accept senza `video`: offer senza video, oppure hub precedente (lo ignora).
     */
    @Volatile var acceptVideo: Boolean? = null
        private set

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
        while (!sendQueue.offer(frame)) {
            if (!dropOldestAudio()) return
        }
    }

    /** Toglie il frame audio più vecchio dalla coda. false = in coda c'è solo controllo. */
    private fun dropOldestAudio(): Boolean {
        val it = sendQueue.iterator()
        while (it.hasNext()) {
            val f = it.next()
            if (f.isNotEmpty() && f[0].toInt() == HubIpc.AUDIO) {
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
     */
    fun prime(pcm: ByteArray): Int {
        if (closed.get() || state != State.ACTIVE) return 0
        val len = pcm.size - pcm.size % 2
        var off = 0
        while (off < len) {
            val n = minOf(PRIME_CHUNK, len - off)
            val frame = HubIpc.encodeAudio(callId, pcm, off, n)
            if (closed.get() || !sendQueue.offer(frame, PRIME_WAIT_MS, TimeUnit.MILLISECONDS)) break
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
                    thread(name = "jarvis-hub-snapshot", isDaemon = true) { answerSnapshot(reqId, fresh) }
                }
            }
        }
        return true
    }

    /** `frame{call_id, req_id, jpeg_b64, w?, h?, age_ms?}` oppure `frame{call_id, req_id, error}`. */
    private fun answerSnapshot(reqId: String, fresh: Boolean) {
        val shot = runCatching { listener.onSnapshot(reqId, fresh) }.getOrNull()
        val o = JSONObject().put("type", "frame").put("call_id", callId).put("req_id", reqId)
        if (shot == null || shot.jpeg.isEmpty()) {
            o.put("error", FRAME_NO_VIDEO)
        } else if (shot.jpeg.size > MAX_SNAPSHOT_BYTES) {
            // Frame oltre il MAX_FRAME dell'hub = connessione chiusa, e la chiamata con lei
            o.put("error", FRAME_DECODE)
        } else {
            o.put("jpeg_b64", Base64.getEncoder().encodeToString(shot.jpeg))
            if (shot.width > 0) o.put("w", shot.width)
            if (shot.height > 0) o.put("h", shot.height)
            if (shot.ageMs > 0) o.put("age_ms", shot.ageMs)
        }
        // false = sessione già chiusa o coda bloccata: l'hub va in timeout da solo
        sendControl(o.toString())
    }

    private fun runWriter(out: OutputStream) {
        try {
            while (true) {
                val f = sendQueue.take()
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
        private const val PRIME_WAIT_MS = 500L
        private val POISON = ByteArray(0)

        /** Codici d'errore di `frame` che l'hub conosce (channels/orchestrator.py FRAME_ERROR_CODES). */
        const val FRAME_NO_VIDEO = "no_video"
        const val FRAME_DECODE = "decode"
        /** JPEG massimo: in base64 cresce di 4/3 e il frame JSON deve restare sotto 1 MiB. */
        const val MAX_SNAPSHOT_BYTES = 700_000
    }
}
