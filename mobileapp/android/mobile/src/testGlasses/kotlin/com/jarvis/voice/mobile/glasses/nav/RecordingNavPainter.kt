package com.jarvis.voice.mobile.glasses.nav

/**
 * [NavPainter] che registra le operazioni invece di disegnare: smoke test del compositore nei test
 * JVM (Canvas e Graphics2D non sono disponibili qui). Tiene la traslazione corrente, così le
 * coordinate registrate di testi e poligoni senza rotazione sono quelle dello schermo. Larghezza
 * del testo stimata a 0,55 x altezza per carattere.
 */
class RecordingNavPainter(override val width: Int, override val height: Int) : NavPainter<Any> {

    sealed interface Op
    data class Clear(val color: Int) : Op
    /**
     * [gain] = guadagno di luminosità in vigore; [perspective] = disegnata dentro una [concat];
     * [detail] = divisore della risoluzione in vigore ([imageDetail]).
     */
    data class Image(
        val left: Float, val top: Float, val size: Float, val gain: Float = 1f, val perspective: Boolean = false,
        val detail: Int = 1,
    ) : Op
    /** Immagine tagliata dal poligono [xs], [ys] (unità correnti). */
    data class ClippedImage(
        val left: Float, val top: Float, val size: Float, val xs: List<Float>, val ys: List<Float>,
        val gain: Float = 1f, val detail: Int = 1,
    ) : Op
    /** Ritaglio rettangolare (coordinate correnti, prima di una [concat] quelle dello schermo). */
    data class ClipRect(val left: Float, val top: Float, val right: Float, val bottom: Float, val perspective: Boolean) : Op
    data class Concat(val m: List<Float>) : Op
    data class Gradient(val top: Float, val bottom: Float, val topColor: Int, val bottomColor: Int) : Op
    data class Line(val count: Int, val width: Float, val color: Int, val perspective: Boolean = false) : Op
    data class Polygon(val xs: List<Float>, val ys: List<Float>, val color: Int) : Op
    data class Circle(val r: Float, val color: Int) : Op
    data class Rect(val left: Float, val top: Float, val right: Float, val bottom: Float, val color: Int) : Op
    data class Text(val text: String, val x: Float, val y: Float, val size: Float, val color: Int) : Op

    val ops = ArrayList<Op>()
    private var tx = 0f
    private var ty = 0f
    private var depth = 0
    private val saved = ArrayDeque<Pair<Float, Float>>()
    private var gain = 1f
    private var detail = 1
    /** Profondità della [concat] in corso (le operazioni dentro sono in prospettiva). */
    private var perspectiveDepth = Int.MAX_VALUE
    private val inPerspective: Boolean get() = depth >= perspectiveDepth
    /** Le operazioni registrate dentro una rotazione non hanno coordinate di schermo. */
    var rotated = 0
        private set

    override fun clear(color: Int) {
        ops += Clear(color)
    }

    override fun save() {
        saved.addLast(tx to ty)
        depth++
    }

    override fun restore() {
        val (x, y) = saved.removeLast()
        tx = x
        ty = y
        depth--
        if (rotated > depth) rotated = depth
        if (perspectiveDepth > depth) perspectiveDepth = Int.MAX_VALUE
    }

    /** [save] aperti adesso: 0 a fine disegno. */
    val saveDepth: Int get() = depth

    override fun restoreAll() {
        while (depth > 0) restore()
    }

    override fun translate(dx: Float, dy: Float) {
        tx += dx
        ty += dy
    }

    override fun rotate(degrees: Float) {
        rotated = depth
    }

    override fun scale(s: Float) = Unit
    override fun clipRect(left: Float, top: Float, right: Float, bottom: Float) {
        ops += ClipRect(left + tx, top + ty, right + tx, bottom + ty, inPerspective)
    }

    override fun image(image: Any, left: Float, top: Float, size: Float) {
        ops += Image(left, top, size, gain, inPerspective, detail)
    }

    override fun imageClipped(image: Any, left: Float, top: Float, size: Float, xs: FloatArray, ys: FloatArray, count: Int) {
        ops += ClippedImage(left, top, size, xs.take(count), ys.take(count), gain, detail)
    }

    override fun polyline(xs: FloatArray, ys: FloatArray, count: Int, width: Float, color: Int) {
        ops += Line(count, width, color, inPerspective)
    }

    override fun concat(m: FloatArray) {
        ops += Concat(m.toList())
        if (perspectiveDepth > depth) perspectiveDepth = depth
    }

    override fun verticalGradient(left: Float, top: Float, right: Float, bottom: Float, topColor: Int, bottomColor: Int) {
        ops += Gradient(top + ty, bottom + ty, topColor, bottomColor)
    }

    override fun imageGain(gain: Float) {
        this.gain = gain
    }

    override fun imageDetail(divisor: Int) {
        detail = divisor
    }

    override fun polygon(xs: FloatArray, ys: FloatArray, count: Int, color: Int) {
        ops += Polygon(xs.take(count).map { it + tx }, ys.take(count).map { it + ty }, color)
    }

    override fun circle(cx: Float, cy: Float, r: Float, strokeWidth: Float, color: Int) {
        ops += Circle(r, color)
    }

    override fun rect(left: Float, top: Float, right: Float, bottom: Float, color: Int) {
        ops += Rect(left + tx, top + ty, right + tx, bottom + ty, color)
    }

    override fun text(text: String, x: Float, y: Float, size: Float, color: Int, bold: Boolean, align: NavTextAlign) {
        ops += Text(text, x + tx, y + ty, size, color)
    }

    override fun textWidth(text: String, size: Float, bold: Boolean): Float = text.length * size * 0.55f

    fun texts(): List<Text> = ops.filterIsInstance<Text>()
    fun lines(color: Int): List<Line> = ops.filterIsInstance<Line>().filter { it.color == color }
}
