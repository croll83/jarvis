package com.jarvis.voice.mobile.glasses.nav

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Log
import java.util.EnumMap

/**
 * [NavFrameSource] su Canvas (DESIGN-navigazione.md, 1.3 e 1.4; compito 6 di N0): tile ruotati
 * nella direzione di marcia, percorso, posizione, freccia della manovra (ManeuverGlyphs), banda alta
 * e bassa, attribuzione. La composizione vera sta in [NavMapComposer] (indipendente da Android,
 * provata nei test JVM); qui ci sono le bitmap, i tempi e l'attribuzione.
 *
 * Bitmap: ARGB_8888 opache (`setHasAlpha(false)`, fondo nero pieno), così il DAT le manda in JPEG
 * 85 e non in PNG; [NavFrameSource.BUFFERS] per modo, create una volta sola e ridisegnate, mai
 * quella del fotogramma adottato o dell'ultimo mandato (il DAT la comprime in modo asincrono e il
 * pilota può rimandarla).
 *
 * Thread: [render] e [markSent] da un solo thread alla volta (sincronizzati comunque, per la
 * schermata di debug che disegna l'anteprima). Mai coordinate nei log.
 */
class NavMapRenderer(
    private val app: Application,
    private val tiles: MapTileSource,
) : NavFrameSource {

    private val painter = AndroidNavPainter()
    private val composer = NavMapComposer<Bitmap>(tiles.tileSizePx, tiles::cached, peek = tiles::peek)
    private val tracker = NavViewTracker()
    private val attribution = NavAttributionPolicy()

    private val buffers = EnumMap<NavFrameMode, Array<Bitmap?>>(NavFrameMode::class.java)
    private val canvases = EnumMap<NavFrameMode, Array<Canvas?>>(NavFrameMode::class.java)
    private val nextIndex = EnumMap<NavFrameMode, Int>(NavFrameMode::class.java)
    /** Fotogramma disegnato in ogni buffer, per modo (0 = nessuno). */
    private val bufferSeq = EnumMap<NavFrameMode, LongArray>(NavFrameMode::class.java)
    /** Ultimo fotogramma adottato e ultimo mandato, per modo: i loro buffer non si toccano. */
    private val adoptedSeq = EnumMap<NavFrameMode, Long>(NavFrameMode::class.java)
    private val sentSeq = EnumMap<NavFrameMode, Long>(NavFrameMode::class.java)
    /** Scala delle bitmap di ogni modo (cambia col fotogramma ridotto). */
    private val bufferScale = EnumMap<NavFrameMode, Float>(NavFrameMode::class.java)
    private val predictionCheck = NavPredictionCheck()
    private var seq = 0L
    private var lastLogMs = 0L

    @Synchronized
    override fun render(state: NavState, fix: NavFix?, mode: NavFrameMode, nowMs: Long, options: NavRenderOptions): NavFrame? {
        if (state is NavState.Idle) {
            composer.reset()
            attribution.reset()
            predictionCheck.reset()
            return null
        }
        val scale = options.scale.coerceIn(MIN_SCALE, 1f)
        if (bufferScale[mode] != scale) {
            // Bitmap nuove della misura giusta; quelle vecchie restano alle card che le tengono (niente recycle)
            buffers.remove(mode)
            canvases.remove(mode)
            bufferSeq.remove(mode)
            nextIndex.remove(mode)
            bufferScale[mode] = scale
        }
        val i = freeIndex(mode)
        nextIndex[mode] = (i + 1) % NavFrameSource.BUFFERS
        val bitmap = bitmap(mode, i, scale)
        painter.attach(canvases.getValue(mode)[i]!!, mode.width, mode.height, scale)

        // Compensazione del ritardo: stato e posizione per l'istante in cui il fotogramma sarà sulla lente
        var drawState = state
        var drawFix = fix
        var advanced = 0
        if (state is NavState.Guiding) {
            state.remainingDistanceM?.let { actual -> predictionCheck.onActual(state.updatedAtMs, actual)?.let(NavMetrics::recordPredError) }
            if (options.leadMs > 0) {
                val target = nowMs + options.leadMs
                val r = NavPredict.predict(state, fix, target)
                drawState = r.state
                drawFix = r.fix
                advanced = r.advancedM.toInt()
                r.state.remainingDistanceM?.let { predictionCheck.onPredicted(target, it) }
            }
        }

        val t0 = System.nanoTime()
        val comp = composer.compose(painter, drawState, drawFix, mode, nowMs, tiles.attribution(), options.style)
        val drawMs = (System.nanoTime() - t0) / 1_000_000L

        seq++
        bufferSeq.getOrPut(mode) { LongArray(NavFrameSource.BUFFERS) }[i] = seq
        tracker.record(seq, mode, comp.view)
        val (shift, rotation) = tracker.since(mode, comp.view)
        val z = comp.tileZ
        val b = comp.bounds
        val view = comp.view
        if (z != null && b != null && view != null && attribution.shouldRequest(z, view.center, nowMs)) {
            tiles.requestAttribution(z, b.north, b.south, b.east, b.west)
        }
        if (nowMs - lastLogMs >= LOG_EVERY_MS) {
            lastLogMs = nowMs
            // Solo tempi e contatori: niente coordinate, niente testo della via
            NavLog.i(TAG, "fotogramma $seq ${mode.name}${if (scale < 1f) " x%.2f".format(scale) else ""}" +
                "${if (options.style.view3d) " 3D" else ""}: disegno $drawMs ms, tile mancanti ${comp.tilesMissing}, " +
                "zoom ${view?.viewZoom?.let { "%.2f".format(it) } ?: "-"}, anticipo ${options.leadMs} ms ($advanced m), ${tiles.stats()}")
        }
        val info = NavFrameInfo(
            seq = seq,
            mode = mode,
            drawMs = drawMs,
            textKey = comp.textKey,
            shiftSincePx = shift,
            rotationSinceDeg = rotation,
            moving = comp.moving,
            tilesMissing = comp.tilesMissing,
            scale = scale,
            advancedM = advanced,
        )
        return NavFrame(bitmap, info)
    }

    @Synchronized
    override fun markSent(info: NavFrameInfo) {
        sentSeq[info.mode] = info.seq
        tracker.markSent(info.seq, info.mode)
    }

    @Synchronized
    override fun adopt(info: NavFrameInfo) {
        adoptedSeq[info.mode] = info.seq
    }

    @Synchronized
    override fun snapshot(state: NavState, fix: NavFix?, mode: NavFrameMode, nowMs: Long, options: NavRenderOptions): NavFrame? {
        val f = render(state, fix, mode, nowMs, options) ?: return null
        return NavFrame(f.bitmap.copy(Bitmap.Config.ARGB_8888, false), f.info)
    }

    /**
     * Buffer da ridisegnare: il primo, a partire dal giro, che non tiene il fotogramma adottato
     * né l'ultimo mandato (con [NavFrameSource.BUFFERS] = 3 ce n'è sempre uno).
     */
    private fun freeIndex(mode: NavFrameMode): Int {
        val start = nextIndex[mode] ?: 0
        val seqs = bufferSeq[mode] ?: return start
        val keep1 = adoptedSeq[mode]
        val keep2 = sentSeq[mode]
        for (k in 0 until NavFrameSource.BUFFERS) {
            val i = (start + k) % NavFrameSource.BUFFERS
            val held = seqs[i]
            if (held == 0L || (held != keep1 && held != keep2)) return i
        }
        return start
    }

    /**
     * Fine navigazione: lascia le bitmap al GC (niente `recycle()`: una potrebbe essere ancora in
     * compressione nel DAT), dimentica zoom, direzione e viste, svuota la cache dei tile.
     */
    @Synchronized
    override fun release() {
        buffers.clear()
        canvases.clear()
        nextIndex.clear()
        bufferSeq.clear()
        adoptedSeq.clear()
        sentSeq.clear()
        bufferScale.clear()
        predictionCheck.reset()
        tracker.reset()
        composer.reset()
        attribution.reset()
        tiles.clear()
    }

    @Synchronized
    override fun debugCounters(): String =
        "bitmap=${buffers.values.sumOf { a -> a.count { it != null } }} modi=${buffers.size} fotogrammi=$seq"

    private fun bitmap(mode: NavFrameMode, i: Int, scale: Float): Bitmap {
        val arr = buffers.getOrPut(mode) { arrayOfNulls(NavFrameSource.BUFFERS) }
        val cv = canvases.getOrPut(mode) { arrayOfNulls(NavFrameSource.BUFFERS) }
        arr[i]?.let { return it }
        val b = Bitmap.createBitmap(
            Math.round(mode.width * scale).coerceAtLeast(1), Math.round(mode.height * scale).coerceAtLeast(1),
            Bitmap.Config.ARGB_8888,
        )
        // Opaca: il DAT sceglie JPEG 85 invece di PNG (DisplayImageResolverKt, verifica 14/12)
        b.setHasAlpha(false)
        arr[i] = b
        cv[i] = Canvas(b)
        return b
    }

    private companion object {
        const val TAG = "JarvisNavMap"
        const val LOG_EVERY_MS = 10_000L
        const val MIN_SCALE = 0.5f
    }
}
