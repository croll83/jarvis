package com.jarvis.voice.glasses

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.os.SystemClock
import android.util.Log
import com.jarvis.voice.shared.hub.HubClient
import com.meta.wearable.dat.camera.Camera
import com.meta.wearable.dat.camera.Stream
import com.meta.wearable.dat.camera.addCamera
import com.meta.wearable.dat.camera.types.PhotoData
import com.meta.wearable.dat.camera.types.StreamConfiguration
import com.meta.wearable.dat.camera.types.StreamState
import com.meta.wearable.dat.camera.types.VideoQuality
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * Fotocamera degli occhiali per lo `snapshot` dell'hub (strumento `guarda` di Gemini) e per il
 * tasto di cattura. Misure della fase 0 (T4, T5 in DAT-FASE0.md):
 *  - primo fotogramma dello stream 2,4-3,7 s dopo addCamera (non gli 8-14 s stimati prima);
 *    MEDIUM = 504x896, I420 senza margini, circa 73 KB in JPEG, ben sotto
 *    [HubClient.MAX_SNAPSHOT_BYTES]; con l'HFP aperto anche un HIGH scende a 504x896 dopo 5 s;
 *  - LED acceso e circa 1% di batteria al minuto finché lo stream è aperto: si apre a richiesta e
 *    si chiude [WARM_MS] dopo l'ultima foto (le domande che seguono sono quasi immediate);
 *  - `capturePhoto` (solo a stream aperto): HEIC 1440x1080 con orientamento EXIF 6, molto più
 *    nitida e con il campo più largo dello stream (che è un ritaglio 9:16), 2-3 s a stream caldo,
 *    4,5-7 s a freddo: troppo per i 5 s dell'hub, quindi solo per il tasto di cattura
 *    ([detailPhoto]), e la foto vale per la domanda che segue ([CameraFrames.DETAIL_TTL_MS]);
 *  - dopo lo stop dello stream il link fa DISCONNECTED/CONNECTED in 0,5 s: prima di riaprire si
 *    aspetta il link ([LINK_WAIT_MS]).
 * Usa la sessione di [session] ([GlassesSession.withStartedSession]); quando la sessione viene
 * smontata lo stream è perso e si riapre alla richiesta successiva. "Do not combine capture with
 * display capabilities" (doc Meta): stream e lente insieme sono provati (T5), capturePhoto con la
 * lente accesa no (lab (b)7): se fallisce si usa il fotogramma dello stream.
 */
class GlassesCamera(private val session: GlassesSession, private val scope: CoroutineScope) {

    private val tag = "GlassesCamera"
    private val mutex = Mutex()

    @Volatile private var camera: Camera? = null
    @Volatile private var stream: Stream? = null
    private var jobs: List<Job> = emptyList()
    private var coolJob: Job? = null
    @Volatile private var grab: CompletableDeferred<RawFrame>? = null
    @Volatile private var firstFrame: CompletableDeferred<Unit>? = null
    @Volatile private var lastUseAt = 0L

    @Volatile private var detail: HubClient.Snapshot? = null
    @Volatile private var detailAt = 0L

    // ── fotocamera pronta nella live (DESIGN-fase3-4.md, sezione 2) ──
    /** Motivo dell'hold in corso ("live"); null = nessun hold, fotocamera a richiesta come nella 0.6.3. */
    @Volatile private var holdReason: String? = null
    @Volatile private var holdCall = ""
    @Volatile private var holdStartAt = 0L
    @Volatile private var holdFirstLogged = false
    @Volatile private var holdFrames = 0L
    @Volatile private var holdFps = 0
    /** Stream aperto da [hold] (a 2 fps o al ripiego accettato), non a richiesta a 15 fps. */
    @Volatile private var streamForHold = false
    /** Foto nitida del tasto di cattura in corso: lo stream non va riaperto sotto di lei. */
    @Volatile private var detailBusy = false
    /** Ultimo fotogramma non compresso dello stream (solo con l'hold) e quando è arrivato. */
    @Volatile private var latest: RawFrame? = null
    @Volatile private var latestAt = 0L

    /** Errore dello stream (nome di StreamError del DAT): per CameraHold e il supervisore della live. */
    @Volatile var onStreamError: ((String) -> Unit)? = null

    /** Hold attivo (non vuol dire stream aperto: dopo uno smontaggio della sessione si riapre). */
    val holding: Boolean get() = holdReason != null

    /** Stream aperto adesso. */
    val streaming: Boolean get() = stream != null

    private val _warm = MutableStateFlow(false)
    /**
     * Stream aperto (LED acceso) o in apertura: la sessione DAT va tenuta aperta anche a lente
     * spenta. Vale già durante l'apertura: [GlassesSession.withStartedSession] può aprire la sessione
     * a lente spenta (LENS_OFF) e il pilota della lente, svegliato dal cambio di stato, la
     * chiuderebbe sotto addCamera.
     */
    val warm: StateFlow<Boolean> = _warm.asStateFlow()

    private val _permission = MutableStateFlow(CameraPermission.UNKNOWN)
    /** Ultimo permesso fotocamera letto in Meta AI ([refreshPermission]), per le impostazioni. */
    val permissionState: StateFlow<CameraPermission> = _permission.asStateFlow()
    private var permission: CameraPermission
        get() = _permission.value
        set(v) { _permission.value = v }
    /** Preferenza "Fotocamera degli occhiali" (impostazioni). */
    @Volatile var enabled: () -> Boolean = { true }

    private class RawFrame(val bytes: ByteArray, val width: Int, val height: Int)

    init {
        session.onSessionGone = ::onSessionGone
    }

    /**
     * Fotocamera usabile adesso: preferenza accesa, Jarvis registrata e permesso concesso in Meta
     * AI (ultimo valore letto da [refreshPermission]). Decide `video: true` nell'offer.
     */
    fun available(): Boolean = unavailableReason() == null

    /**
     * Perché la fotocamera non è usabile adesso (null = usabile): finisce nel log a ogni live, così
     * "Gemini non vede" si spiega senza indovinare.
     */
    fun unavailableReason(): String? =
        CameraFrames.unavailableReason(enabled(), GlassesSdk.registration.value, permission)

    /**
     * Come [available], ma con il permesso mai letto (UNKNOWN: DAT non ancora pronto all'avvio,
     * lettura dell'ingresso non ancora tornata) lo rilegge prima, al più per [timeoutMs]. Blocca:
     * va chiamata fuori dal thread principale e da quello della WebSocket dell'orchestrator (decide
     * `video` dell'offer sul thread dell'hub, dopo la connect; di solito la lettura dell'ingresso è
     * già tornata).
     */
    fun availableNow(timeoutMs: Long = PERMISSION_READ_MS): Boolean {
        if (permission == CameraPermission.UNKNOWN && enabled() && GlassesSdk.registration.value == Registration.REGISTERED) {
            runBlocking { withTimeoutOrNull(timeoutMs) { refreshPermission() } }
        }
        return available()
    }

    /** Rilegge il permesso fotocamera in Meta AI (a ogni ingresso: è veloce, nessuna UI). */
    suspend fun refreshPermission(): CameraPermission {
        val p = runCatching { GlassesSdk.cameraPermission() }.getOrDefault(CameraPermission.UNKNOWN)
        if (p != CameraPermission.UNKNOWN || permission == CameraPermission.UNKNOWN) permission = p
        return permission
    }

    /** Esito del contratto di Meta AI (onboarding, impostazioni): vale subito, UNKNOWN non cancella. */
    fun notePermission(p: CameraPermission) {
        if (p != CameraPermission.UNKNOWN) permission = p
    }

    /**
     * Foto per lo `snapshot` dell'hub. Gira sul thread del HubClient e blocca al più
     * [CameraFrames.effectiveBudget] di [budgetMs] (`budget_ms` dell'hub, tetto
     * [SNAPSHOT_BUDGET_MS]). Fonte nell'ordine della 2.1: foto nitida del tasto di cattura, ultimo
     * fotogramma della fotocamera pronta, stream. null = fotocamera non usabile (l'hub riceve
     * `no_video`); [HubClient.Snapshot.timedOut] = usabile ma nessun fotogramma entro il budget
     * (l'hub riceve `timeout` e riprova una volta).
     */
    fun snapshot(@Suppress("UNUSED_PARAMETER") fresh: Boolean, budgetMs: Long? = null): HubClient.Snapshot? {
        unavailableReason()?.let {
            Log.i(tag, "snapshot: fotocamera non disponibile ($it)")
            return null
        }
        val budget = CameraFrames.effectiveBudget(budgetMs)
        val t0 = SystemClock.elapsedRealtime()
        val detailAge = detail?.let { t0 - detailAt }
        val l = latest
        val latestAge = if (holding && l != null) t0 - latestAt else null
        var src = CameraFrames.source(detailAge, latestAge)
        var ageMs = 0L
        var jpegMs = 0L
        val shot: HubClient.Snapshot? = when (src) {
            CameraFrames.Source.DETAIL -> {
                val d = detail
                ageMs = detailAge ?: 0
                touch()
                d?.let { HubClient.Snapshot(it.jpeg, it.width, it.height, ageMs = ageMs, src = src.wire) }
            }
            CameraFrames.Source.LATEST -> {
                ageMs = latestAge ?: 0
                val j0 = SystemClock.elapsedRealtime()
                val j = l?.let { yuvToJpeg(it) }
                jpegMs = SystemClock.elapsedRealtime() - j0
                j?.let { HubClient.Snapshot(it.jpeg, it.width, it.height, ageMs = ageMs, src = src.wire) }
            }
            CameraFrames.Source.STREAM -> null
        } ?: run {
            // Stream: aperto qui se serve, entro il budget che resta
            src = CameraFrames.Source.STREAM
            val left = (budget - (SystemClock.elapsedRealtime() - t0)).coerceAtLeast(1)
            runBlocking { withTimeoutOrNull(left) { streamFrame() } }?.let {
                HubClient.Snapshot(it.jpeg, it.width, it.height, src = src.wire)
            }
        }
        val total = SystemClock.elapsedRealtime() - t0
        Log.i(CAM_TAG, "snapshot src=${src.wire} age_ms=$ageMs jpeg_ms=$jpegMs bytes=${shot?.jpeg?.size ?: 0} " +
            "total_ms=$total budget_ms=$budget")
        Log.i(tag, "snapshot: " + (shot?.let { "${src.wire} ${it.width}x${it.height}, ${it.jpeg.size} B" } ?: "nessuna immagine (timeout)") +
            " in $total ms")
        return shot ?: HubClient.Snapshot.timedOut()
    }

    /**
     * Fotocamera pronta per tutta la live (2.1): stream MEDIUM a [CameraFrames.HOLD_FPS] (2 fps,
     * poi 7 e 15 se il DAT li rifiuta), ultimo fotogramma tenuto per lo `snapshot`, niente
     * raffreddamento di [WARM_MS]. Idempotente: con l'hold già attivo e lo stream aperto non fa
     * niente; con lo stream perso (sessione smontata) lo riapre. Ritorna false se lo stream non si
     * apre (sessione non apribile, addCamera o start rifiutati a tutti i fotogrammi al secondo).
     */
    suspend fun hold(reason: String, callId: String): Boolean {
        if (!available()) return false
        val first = holdReason == null
        if (first) {
            holdReason = reason
            holdCall = callId
            holdStartAt = SystemClock.elapsedRealtime()
            holdFirstLogged = false
            holdFrames = 0
            coolJob?.cancel(); coolJob = null
        }
        val opened = mutex.withLock {
            val s = stream
            // Stream aperto a richiesta (15 fps, la foto nitida del tasto che avvia la live): a foto
            // finita si riapre a 2 fps, altrimenti batteria e calore restano quelli dei 15 fps
            if (s != null && !streamForHold && !detailBusy) {
                closeStream("fotocamera pronta: riapro a ${CameraFrames.HOLD_FPS.first()} fps")
                openStream(CameraFrames.HOLD_FPS, forHold = true)
            } else {
                s ?: openStream(CameraFrames.HOLD_FPS, forHold = true)
            }
        }
        if (holdReason == null) {
            // release arrivato durante l'apertura
            mutex.withLock { closeStream("hold annullato") }
            return false
        }
        if (opened == null) return false
        if (first) {
            val g = GlassesSdk.firstGlasses()
            Log.i(CAM_TAG, "hold_start call=$callId q=MEDIUM fps=$holdFps batt=${g?.batteryPct ?: -1} thermal=${g?.thermal ?: "?"}")
        }
        return true
    }

    /** Fine dell'hold (fine live, muto, caldo, cerniera, errore, impostazione spenta): stream chiuso. */
    fun release(reason: String) {
        if (holdReason == null) return
        holdReason = null
        latest = null
        val g = GlassesSdk.firstGlasses()
        val dur = (SystemClock.elapsedRealtime() - holdStartAt) / 1000
        Log.i(CAM_TAG, "hold_end reason=$reason dur_s=$dur frames=$holdFrames batt=${g?.batteryPct ?: -1} thermal=${g?.thermal ?: "?"}")
        scope.launch { mutex.withLock { if (holdReason == null) closeStream("hold finito: $reason") } }
    }

    /**
     * Tasto di cattura: foto nitida con `capturePhoto` (stream aperto al bisogno), decodificata,
     * scalata a [CameraFrames.PHOTO_MAX_SIDE] e tenuta per lo `snapshot` successivo. Se la foto
     * non riesce resta il fotogramma dello stream. true = c'è un'immagine pronta.
     */
    suspend fun detailPhoto(): Boolean {
        if (!available()) return false
        detailBusy = true
        try {
            return takeDetail()
        } finally {
            detailBusy = false
            // L'hold arrivato durante la foto ha tenuto lo stream a 15 fps: ora si riapre a 2
            if (holdReason != null && stream != null && !streamForHold) {
                holdReason?.let { r -> scope.launch { hold(r, holdCall) } }
            }
        }
    }

    private suspend fun takeDetail(): Boolean {
        val t0 = SystemClock.elapsedRealtime()
        val s = ensureStream() ?: return false
        val photo = withTimeoutOrNull(PHOTO_TIMEOUT_MS) {
            try {
                s.capturePhoto()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(tag, "capturePhoto: ${e.javaClass.simpleName} ${e.message}")
                null
            }
        }
        val shot = photo?.fold(
            onSuccess = { toJpeg(it) },
            onFailure = { e, _ ->
                Log.w(tag, "capturePhoto: ${e.description}")
                null
            },
        )
        touch()
        if (shot == null) {
            Log.w(tag, "foto nitida non riuscita in ${SystemClock.elapsedRealtime() - t0} ms: resta il fotogramma dello stream")
            val frame = withTimeoutOrNull(FRAME_TIMEOUT_MS) { streamFrame() } ?: return false
            keepDetail(frame)
            return true
        }
        Log.i(tag, "foto nitida ${shot.width}x${shot.height}, ${shot.jpeg.size} B in ${SystemClock.elapsedRealtime() - t0} ms")
        keepDetail(shot)
        return true
    }

    /** Chiude lo stream (fine della live, service staccato). Idempotente. */
    fun stop() {
        if (holdReason != null) release(CameraHold.REASON_LIVE_END)
        // Un hold nuovo (live partita subito dopo) tiene il suo stream
        scope.launch { mutex.withLock { if (holdReason == null) closeStream("stop") } }
        detail = null
    }

    private fun keepDetail(s: HubClient.Snapshot) {
        detail = s
        detailAt = SystemClock.elapsedRealtime()
    }

    private fun touch() {
        lastUseAt = SystemClock.elapsedRealtime()
        // Con la fotocamera pronta lo stream resta aperto fino al release
        if (holdReason == null) scheduleCooling()
    }

    /** Stream chiuso [WARM_MS] dopo l'ultimo uso. */
    private fun scheduleCooling() {
        coolJob?.cancel()
        coolJob = scope.launch {
            while (true) {
                val left = lastUseAt + WARM_MS - SystemClock.elapsedRealtime()
                if (left <= 0) break
                delay(left)
            }
            mutex.withLock { if (holdReason == null) closeStream("${WARM_MS / 1000} s senza foto") }
        }
    }

    private suspend fun streamFrame(): HubClient.Snapshot? {
        if (ensureStream() == null) return null
        val f = grabFrame() ?: return null
        touch()
        return yuvToJpeg(f)
    }

    /** Stream aperto e con almeno un fotogramma arrivato; null = non apribile. */
    private suspend fun ensureStream(): Stream? {
        val opened = mutex.withLock { stream ?: openStream(listOf(FRAME_RATE), forHold = false) } ?: return null
        val first = firstFrame
        if (first != null && withTimeoutOrNull(FIRST_FRAME_TIMEOUT_MS) { first.await() } == null) {
            Log.w(tag, "nessun fotogramma entro $FIRST_FRAME_TIMEOUT_MS ms: chiudo lo stream")
            mutex.withLock { closeStream("primo fotogramma mancato") }
            return null
        }
        return opened
    }

    /** Sotto [mutex]. [rates] = fotogrammi al secondo da provare in ordine (vale il primo accettato). */
    private suspend fun openStream(rates: List<Int>, forHold: Boolean): Stream? {
        for (fps in rates) {
            openStreamAt(fps)?.let {
                streamForHold = forHold
                return it
            }
            if (rates.size > 1) Log.w(tag, "stream a $fps fps non aperto" + if (fps != rates.last()) ": riprovo" else "")
        }
        return null
    }

    /** Sotto [mutex]. */
    private suspend fun openStreamAt(fps: Int): Stream? {
        // Dopo lo stop di uno stream il link cade per circa 0,5 s (fase 0, T4)
        if (!ConnectRetry.anyEligible(GlassesSdk.devices.value.values)) {
            withTimeoutOrNull(LINK_WAIT_MS) { GlassesSdk.devices.first { ConnectRetry.anyEligible(it.values) } }
        }
        val t0 = SystemClock.elapsedRealtime()
        // Prima di aprire la sessione: il pilota della lente non deve chiuderla sotto addCamera
        _warm.value = true
        val cam = session.withStartedSession { s ->
            s.addCamera(StreamConfiguration(videoQuality = VideoQuality.MEDIUM, frameRate = fps)).fold(
                onSuccess = { it },
                onFailure = { e, _ ->
                    Log.w(tag, "addCamera: ${e.name} ${e.description}")
                    null
                },
            )
        }
        if (cam == null) {
            _warm.value = false
            return null
        }
        val s = cam.stream
        val first = CompletableDeferred<Unit>()
        camera = cam
        stream = s
        firstFrame = first
        jobs = listOf(
            scope.launch {
                s.state.collect { st ->
                    Log.i(tag, "stream $st (+${SystemClock.elapsedRealtime() - t0} ms)")
                    if ((st == StreamState.STOPPED || st == StreamState.CLOSED) && stream === s && first.isCompleted) {
                        val closed = mutex.withLock { (stream === s).also { if (it) closeStream("stream $st") } }
                        // Fotocamera pronta: uno stream che si ferma da solo conta come errore (un
                        // solo nuovo tentativo dopo 30 s), non va riaperto ogni 5 s
                        if (closed && holdReason != null) runCatching { onStreamError?.invoke(STREAM_STOPPED) }
                    }
                }
            },
            scope.launch {
                s.errorStream.collect { e ->
                    Log.w(tag, "stream: errore ${e.name} ${e.description}")
                    mutex.withLock { if (stream === s) closeStream("errore ${e.name}") }
                    runCatching { onStreamError?.invoke(e.name) }
                }
            },
            scope.launch {
                s.videoStream.collect { f ->
                    if (!first.isCompleted) {
                        Log.i(tag, "primo fotogramma ${f.width}x${f.height} in ${SystemClock.elapsedRealtime() - t0} ms")
                        first.complete(Unit)
                    }
                    val now = SystemClock.elapsedRealtime()
                    if (holdReason != null && !f.isCompressed) holdFrames++
                    if (holdReason != null && !f.isCompressed && now - latestAt >= LATEST_COPY_MIN_MS) {
                        // Fotocamera pronta: copia dell'ultimo fotogramma al più ogni LATEST_COPY_MIN_MS
                        // (a 2 fps circa 1,4 MB/s; a 15 fps sarebbero 10 MB/s), JPEG solo a richiesta
                        val b = f.buffer.duplicate()
                        val bytes = ByteArray(b.remaining())
                        b.get(bytes)
                        latest = RawFrame(bytes, f.width, f.height)
                        latestAt = now
                        if (!holdFirstLogged) {
                            holdFirstLogged = true
                            Log.i(CAM_TAG, "first_frame ms=${latestAt - holdStartAt}")
                        }
                    }
                    grab?.let { g ->
                        if (!g.isCompleted && !f.isCompressed) {
                            val b = f.buffer.duplicate()
                            val bytes = ByteArray(b.remaining())
                            b.get(bytes)
                            g.complete(RawFrame(bytes, f.width, f.height))
                        }
                    }
                }
            },
        )
        val started = s.start().fold(
            onSuccess = { true },
            onFailure = { e, _ ->
                Log.w(tag, "stream.start: ${e.name} ${e.description}")
                false
            },
        )
        if (!started) {
            closeStream("start fallito")
            return null
        }
        touch()
        holdFps = fps
        Log.i(tag, "stream MEDIUM $fps fps aperto")
        return s
    }

    private suspend fun grabFrame(): RawFrame? {
        val d = CompletableDeferred<RawFrame>()
        grab = d
        return withTimeoutOrNull(FRAME_TIMEOUT_MS) { d.await() }.also { if (grab === d) grab = null }
    }

    /** Sotto [mutex] (o dentro lo smontaggio della sessione, che ha il suo). */
    private fun closeStream(why: String) {
        val cam = camera ?: return
        Log.i(tag, "stream chiuso: $why")
        latest = null
        camera = null
        stream = null
        firstFrame = null
        grab = null
        coolJob?.cancel(); coolJob = null
        jobs.forEach { it.cancel() }
        jobs = emptyList()
        // close() basta (lab di fase 0: tre addCamera di fila sulla stessa sessione dopo close())
        runCatching { cam.close() }.onFailure { Log.w(tag, "camera.close: ${it.message}") }
        _warm.value = false
    }

    /** Sessione smontata: lo stream è perso con lei (chiamato sotto il mutex della sessione). */
    private fun onSessionGone() {
        val cam = camera ?: return
        Log.i(tag, "sessione smontata: stream perso")
        latest = null
        camera = null
        stream = null
        firstFrame = null
        grab = null
        coolJob?.cancel(); coolJob = null
        jobs.forEach { it.cancel() }
        jobs = emptyList()
        runCatching { cam.close() }
        _warm.value = false
    }

    /** Fotogramma I420 dello stream in JPEG (YuvImage vuole NV21). */
    private fun yuvToJpeg(f: RawFrame): HubClient.Snapshot? {
        val layout = CameraFrames.guessLayout(f.width, f.height, f.bytes.size)
        val nv21 = CameraFrames.i420ToNv21(f.bytes, f.width, f.height, layout?.first ?: f.width, layout?.second ?: f.height)
        if (nv21 == null) {
            Log.w(tag, "fotogramma ${f.width}x${f.height} di ${f.bytes.size} B non leggibile come I420")
            return null
        }
        val out = ByteArrayOutputStream()
        val ok = YuvImage(nv21, ImageFormat.NV21, f.width, f.height, null)
            .compressToJpeg(Rect(0, 0, f.width, f.height), JPEG_QUALITY, out)
        if (!ok) return null
        return HubClient.Snapshot(out.toByteArray(), f.width, f.height)
    }

    /** Foto di capturePhoto in JPEG scalato (HEIC: ImageDecoder applica l'orientamento EXIF). */
    private fun toJpeg(p: PhotoData): HubClient.Snapshot? = try {
        val bmp = when (p) {
            is PhotoData.HEIC -> {
                val b = p.data.duplicate().apply { rewind() }
                val bytes = ByteArray(b.remaining()).also { b.get(it) }
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
                    val (w, h) = CameraFrames.scaledSize(info.size.width, info.size.height)
                    decoder.setTargetSize(w, h)
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
            }
            is PhotoData.Bitmap -> {
                val src = p.bitmap
                val (w, h) = CameraFrames.scaledSize(src.width, src.height)
                if (w == src.width && h == src.height) src else Bitmap.createScaledBitmap(src, w, h, true)
            }
            else -> null
        }
        bmp?.let {
            val out = ByteArrayOutputStream()
            it.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            HubClient.Snapshot(out.toByteArray(), it.width, it.height)
        }
    } catch (e: Exception) {
        Log.w(tag, "foto non decodificata: ${e.javaClass.simpleName} ${e.message}")
        null
    }

    companion object {
        /** Stream tenuto aperto dopo l'ultima foto, per le domande che seguono (30-60 s, DAT-FASE0.md (a)10). */
        const val WARM_MS = 45_000L
        /** Fotogrammi al secondo chiesti (T4: 16,2 medi su 15). */
        const val FRAME_RATE = 15
        /** Primo fotogramma: 2,4-3,7 s misurati, con margine. */
        const val FIRST_FRAME_TIMEOUT_MS = 8_000L
        /** Un fotogramma a stream aperto (buco massimo misurato 660 ms con l'HFP). */
        const val FRAME_TIMEOUT_MS = 2_000L
        /** capturePhoto: 2-3 s a stream caldo, 4,5-7 s a freddo (T4). */
        const val PHOTO_TIMEOUT_MS = 8_000L
        /** Tetto di uno snapshot per l'hub: vale `min(SNAPSHOT_BUDGET_MS, budget_ms)` (hub: 10 s, poi 5 s). */
        const val SNAPSHOT_BUDGET_MS = CameraFrames.SNAPSHOT_BUDGET_MS
        /** Tag dei log per le misure (`adb logcat -s JarvisCam`), righe chiave=valore (DESIGN-fase3-4.md 2.3). */
        const val CAM_TAG = "JarvisCam"
        /** Errore sintetico: stream fermato da solo durante l'hold (per CameraHold). */
        const val STREAM_STOPPED = "STREAM_STOPPED"
        /** Attesa del link dopo lo stop di uno stream (cade per circa 0,5 s). */
        const val LINK_WAIT_MS = 2_000L
        const val JPEG_QUALITY = 85
        /** Rilettura del permesso prima dell'offer, se non è mai stato letto. */
        const val PERMISSION_READ_MS = 500L
        /** Copia di `latest` al più ogni tanto (sotto [CameraFrames.LATEST_MAX_AGE_MS]). */
        const val LATEST_COPY_MIN_MS = 450L
    }
}
