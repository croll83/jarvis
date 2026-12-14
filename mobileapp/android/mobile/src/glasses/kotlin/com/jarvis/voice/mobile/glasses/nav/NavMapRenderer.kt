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
 * 85 e non in PNG; [NavFrameSource.BUFFERS] per modo a rotazione, create una volta sola e
 * ridisegnate, mai quella appena restituita (il DAT la comprime in modo asincrono).
 *
 * Thread: [render] e [markSent] da un solo thread alla volta (sincronizzati comunque, per la
 * schermata di debug che disegna l'anteprima). Mai coordinate nei log.
 */
class NavMapRenderer(
    private val app: Application,
    private val tiles: MapTileSource,
) : NavFrameSource {

    private val painter = AndroidNavPainter()
    private val composer = NavMapComposer<Bitmap>(tiles.tileSizePx, tiles::cached)
    private val tracker = NavViewTracker()
    private val attribution = NavAttributionPolicy()

    private val buffers = EnumMap<NavFrameMode, Array<Bitmap?>>(NavFrameMode::class.java)
    private val canvases = EnumMap<NavFrameMode, Array<Canvas?>>(NavFrameMode::class.java)
    private val nextIndex = EnumMap<NavFrameMode, Int>(NavFrameMode::class.java)
    private var seq = 0L
    private var lastLogMs = 0L

    @Synchronized
    override fun render(state: NavState, fix: NavFix?, mode: NavFrameMode, nowMs: Long): NavFrame? {
        if (state is NavState.Idle) {
            composer.reset()
            attribution.reset()
            return null
        }
        val i = nextIndex[mode] ?: 0
        nextIndex[mode] = (i + 1) % NavFrameSource.BUFFERS
        val bitmap = bitmap(mode, i)
        painter.attach(canvases.getValue(mode)[i]!!, mode.width, mode.height)

        val t0 = System.nanoTime()
        val comp = composer.compose(painter, state, fix, mode, nowMs, tiles.attribution())
        val drawMs = (System.nanoTime() - t0) / 1_000_000L

        seq++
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
            Log.i(TAG, "fotogramma $seq ${mode.name}: disegno $drawMs ms, tile mancanti ${comp.tilesMissing}, " +
                "zoom ${view?.viewZoom?.let { "%.2f".format(it) } ?: "-"}, ${tiles.stats()}")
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
        )
        return NavFrame(bitmap, info)
    }

    @Synchronized
    override fun markSent(info: NavFrameInfo) = tracker.markSent(info.seq, info.mode)

    /**
     * Fine navigazione: lascia le bitmap al GC (niente `recycle()`: una potrebbe essere ancora in
     * compressione nel DAT), dimentica zoom, direzione e viste, svuota la cache dei tile.
     */
    @Synchronized
    override fun release() {
        buffers.clear()
        canvases.clear()
        nextIndex.clear()
        tracker.reset()
        composer.reset()
        attribution.reset()
        tiles.clear()
    }

    private fun bitmap(mode: NavFrameMode, i: Int): Bitmap {
        val arr = buffers.getOrPut(mode) { arrayOfNulls(NavFrameSource.BUFFERS) }
        val cv = canvases.getOrPut(mode) { arrayOfNulls(NavFrameSource.BUFFERS) }
        arr[i]?.let { return it }
        val b = Bitmap.createBitmap(mode.width, mode.height, Bitmap.Config.ARGB_8888)
        // Opaca: il DAT sceglie JPEG 85 invece di PNG (DisplayImageResolverKt, verifica 14/12)
        b.setHasAlpha(false)
        arr[i] = b
        cv[i] = Canvas(b)
        return b
    }

    private companion object {
        const val TAG = "JarvisNavMap"
        const val LOG_EVERY_MS = 10_000L
    }
}
