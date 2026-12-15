package com.jarvis.voice.mobile.glasses.nav

import java.awt.AlphaComposite
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.GradientPaint
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.Shape
import java.awt.geom.AffineTransform
import java.awt.geom.Area
import java.awt.geom.Ellipse2D
import java.awt.geom.Path2D
import java.awt.geom.PathIterator
import java.awt.geom.Rectangle2D
import java.awt.image.BufferedImage
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min

/**
 * [NavPainter] su Graphics2D per il generatore delle anteprime PNG. I caratteri non sono quelli di
 * Android, la disposizione sì.
 *
 * Graphics2D non ha la prospettiva: la trasformazione corrente è una matrice 3x3 tenuta qui. Finché
 * è affine si disegna con Graphics2D; con la prospettiva (vista 3D, [concat]) le forme si
 * appiattiscono in poligoni nello spazio locale, si tagliano davanti alla camera, si proiettano e si
 * riempiono, e le immagini si disegnano a ritroso pixel per pixel (bilineare). Basta per le
 * anteprime; sul telefono lo fa il Canvas di Android.
 */
class AwtNavPainter(private val image: BufferedImage) : NavPainter<BufferedImage> {

    init {
        System.setProperty("java.awt.headless", "true")
    }

    private val g: Graphics2D = image.createGraphics().apply {
        setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
    }

    /** Matrice corrente per righe (come `android.graphics.Matrix`) e ritaglio in pixel. */
    private var m = doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)
    private var clip: Shape? = null
    private val stack = ArrayDeque<Pair<DoubleArray, Shape?>>()
    private var gain = 1f
    private var detail = 1
    private val gained = HashMap<Triple<BufferedImage, Float, Int>, BufferedImage>()

    override val width: Int get() = image.width
    override val height: Int get() = image.height

    private val affine: Boolean get() = m[6] == 0.0 && m[7] == 0.0 && m[8] == 1.0

    override fun clear(color: Int) {
        device()
        g.clip = null
        g.color = Color(color, true)
        g.fillRect(0, 0, image.width, image.height)
    }

    override fun save() {
        stack.addLast(m.copyOf() to clip)
    }

    override fun restore() {
        val (mm, c) = stack.removeLast()
        m = mm
        clip = c
    }

    override fun translate(dx: Float, dy: Float) = mul(doubleArrayOf(1.0, 0.0, dx.toDouble(), 0.0, 1.0, dy.toDouble(), 0.0, 0.0, 1.0))

    override fun rotate(degrees: Float) {
        val r = Math.toRadians(degrees.toDouble())
        val c = Math.cos(r)
        val s = Math.sin(r)
        mul(doubleArrayOf(c, -s, 0.0, s, c, 0.0, 0.0, 0.0, 1.0))
    }

    override fun scale(s: Float) = mul(doubleArrayOf(s.toDouble(), 0.0, 0.0, 0.0, s.toDouble(), 0.0, 0.0, 0.0, 1.0))

    override fun concat(m: FloatArray) = mul(DoubleArray(9) { m[it].toDouble() })

    override fun clipRect(left: Float, top: Float, right: Float, bottom: Float) {
        val r = Path2D.Double()
        r.moveTo(left.toDouble(), top.toDouble())
        r.lineTo(right.toDouble(), top.toDouble())
        r.lineTo(right.toDouble(), bottom.toDouble())
        r.lineTo(left.toDouble(), bottom.toDouble())
        r.closePath()
        val dev = Area(toDevice(r))
        clip = clip?.let { Area(it).apply { intersect(dev) } } ?: dev
    }

    override fun imageGain(gain: Float) {
        this.gain = gain
    }

    override fun imageDetail(divisor: Int) {
        detail = divisor.coerceAtLeast(1)
    }

    override fun imageClipped(image: BufferedImage, left: Float, top: Float, size: Float, xs: FloatArray, ys: FloatArray, count: Int) {
        if (count < 3) return
        save()
        val poly = Path2D.Double()
        poly.moveTo(xs[0].toDouble(), ys[0].toDouble())
        for (i in 1 until count) poly.lineTo(xs[i].toDouble(), ys[i].toDouble())
        poly.closePath()
        val dev = Area(toDevice(poly))
        clip = clip?.let { Area(it).apply { intersect(dev) } } ?: dev
        image(image, left, top, size)
        restore()
    }

    override fun image(image: BufferedImage, left: Float, top: Float, size: Float) {
        val src = if (gain == 1f && detail == 1) image else gained.getOrPut(Triple(image, gain, detail)) { applyGain(downsample(image, detail), gain) }
        if (affine) {
            user()
            val t = AffineTransform()
            t.translate(left.toDouble(), top.toDouble())
            t.scale(size.toDouble() / src.width, size.toDouble() / src.height)
            g.drawImage(src, t, null)
            return
        }
        drawImagePerspective(src, left.toDouble(), top.toDouble(), size.toDouble())
    }

    override fun polyline(xs: FloatArray, ys: FloatArray, count: Int, width: Float, color: Int) {
        if (count < 2) return
        val p = Path2D.Float()
        p.moveTo(xs[0], ys[0])
        for (i in 1 until count) p.lineTo(xs[i], ys[i])
        fill(BasicStroke(width, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND).createStrokedShape(p), color)
    }

    override fun polygon(xs: FloatArray, ys: FloatArray, count: Int, color: Int) {
        if (count < 3) return
        val p = Path2D.Float()
        p.moveTo(xs[0], ys[0])
        for (i in 1 until count) p.lineTo(xs[i], ys[i])
        p.closePath()
        fill(p, color)
    }

    override fun circle(cx: Float, cy: Float, r: Float, strokeWidth: Float, color: Int) {
        val e = Ellipse2D.Float(cx - r, cy - r, 2 * r, 2 * r)
        fill(if (strokeWidth > 0f) BasicStroke(strokeWidth).createStrokedShape(e) else e, color)
    }

    override fun rect(left: Float, top: Float, right: Float, bottom: Float, color: Int) {
        fill(Rectangle2D.Float(left, top, right - left, bottom - top), color)
    }

    override fun verticalGradient(left: Float, top: Float, right: Float, bottom: Float, topColor: Int, bottomColor: Int) {
        user()
        val old = g.paint
        g.paint = GradientPaint(0f, top, Color(topColor, true), 0f, bottom, Color(bottomColor, true))
        g.fill(Rectangle2D.Float(left, top, right - left, bottom - top))
        g.paint = old
    }

    override fun text(text: String, x: Float, y: Float, size: Float, color: Int, bold: Boolean, align: NavTextAlign) {
        g.font = font(size, bold)
        g.color = Color(color, true)
        val w = textWidth(text, size, bold)
        val left = when (align) {
            NavTextAlign.LEFT -> x
            NavTextAlign.CENTER -> x - w / 2f
            NavTextAlign.RIGHT -> x - w
        }
        if (affine) {
            user()
            g.drawString(text, left, y)
        } else {
            // Testo mai deformato: dritto nel punto proiettato
            val p = project(left.toDouble(), y.toDouble()) ?: return
            device()
            g.clip = clip
            g.drawString(text, p.first.toFloat(), p.second.toFloat())
        }
    }

    override fun textWidth(text: String, size: Float, bold: Boolean): Float {
        val f = font(size, bold)
        return f.getStringBounds(text, g.fontRenderContext).width.toFloat()
    }

    fun dispose() = g.dispose()

    // --- interni -------------------------------------------------------------------------------

    private fun font(size: Float, bold: Boolean): Font =
        Font(Font.SANS_SERIF, if (bold) Font.BOLD else Font.PLAIN, 1).deriveFont(size)

    /** m = m * b. */
    private fun mul(b: DoubleArray) {
        val a = m
        val r = DoubleArray(9)
        for (i in 0..2) for (j in 0..2) {
            r[i * 3 + j] = a[i * 3] * b[j] + a[i * 3 + 1] * b[3 + j] + a[i * 3 + 2] * b[6 + j]
        }
        m = r
    }

    /** Graphics2D con la trasformazione affine corrente e il ritaglio. */
    private fun user() {
        device()
        g.clip = clip
        g.transform = AffineTransform(m[0], m[3], m[1], m[4], m[2], m[5])
    }

    private fun device() {
        g.transform = AffineTransform()
    }

    private fun w(x: Double, y: Double) = m[6] * x + m[7] * y + m[8]

    private fun project(x: Double, y: Double): Pair<Double, Double>? {
        val w = w(x, y)
        if (w <= EPS) return null
        return (m[0] * x + m[1] * y + m[2]) / w to (m[3] * x + m[4] * y + m[5]) / w
    }

    private fun fill(shape: Shape, color: Int) {
        if (affine) {
            user()
            g.color = Color(color, true)
            g.fill(shape)
            return
        }
        device()
        g.clip = clip
        g.color = Color(color, true)
        g.fill(toDevice(shape))
    }

    /** Forma locale -> pixel, con prospettiva: appiattita, tagliata davanti alla camera, proiettata. */
    private fun toDevice(shape: Shape): Shape {
        if (affine) return AffineTransform(m[0], m[3], m[1], m[4], m[2], m[5]).createTransformedShape(shape)
        val out = Path2D.Double()
        val it = shape.getPathIterator(null, FLATNESS)
        out.windingRule = if (it.windingRule == PathIterator.WIND_EVEN_ODD) Path2D.WIND_EVEN_ODD else Path2D.WIND_NON_ZERO
        val c = DoubleArray(6)
        val poly = ArrayList<DoubleArray>()
        fun flush() {
            if (poly.size >= 3) addClipped(out, poly)
            poly.clear()
        }
        while (!it.isDone) {
            when (it.currentSegment(c)) {
                PathIterator.SEG_MOVETO -> { flush(); poly += doubleArrayOf(c[0], c[1]) }
                PathIterator.SEG_LINETO -> poly += doubleArrayOf(c[0], c[1])
                PathIterator.SEG_CLOSE -> flush()
            }
            it.next()
        }
        flush()
        return out
    }

    /**
     * Poligono locale tagliato a w >= [NEAR_W] (Sutherland-Hodgman su un piano), proiettato in
     * [out]. Non a w >= [EPS]: i vertici vicini alla camera finivano a milioni di pixel e l'Area di
     * AWT sbagliava l'intersezione col ritaglio, lasciando un buco nero (riempito dai tile lontani)
     * nei tile che attraversano il taglio dietro la posizione: la giuntura della 31 vista nella
     * review di `e1b17576` (punto 8). Con w = 0,05 la riga è comunque 20 volte sotto la posizione,
     * fuori dal fotogramma. Solo anteprime: sul telefono il poligono va a Skia già tagliato.
     */
    private fun addClipped(out: Path2D.Double, poly: List<DoubleArray>) {
        val kept = ArrayList<DoubleArray>()
        for (i in poly.indices) {
            val a = poly[i]
            val b = poly[(i + 1) % poly.size]
            val wa = w(a[0], a[1]) - NEAR_W
            val wb = w(b[0], b[1]) - NEAR_W
            if (wa >= 0) kept += a
            if ((wa >= 0) != (wb >= 0)) {
                val t = wa / (wa - wb)
                kept += doubleArrayOf(a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t)
            }
        }
        if (kept.size < 3) return
        var first = true
        for (p in kept) {
            val (x, y) = project(p[0], p[1]) ?: continue
            if (first) out.moveTo(x, y) else out.lineTo(x, y)
            first = false
        }
        out.closePath()
    }

    /** Immagine in prospettiva: per ogni pixel dell'ingombro, il punto locale e il campione bilineare. */
    private fun drawImagePerspective(src: BufferedImage, left: Double, top: Double, size: Double) {
        val quad = toDevice(Rectangle2D.Double(left, top, size, size))
        var box = quad.bounds2D
        clip?.let { box = box.createIntersection(it.bounds2D) }
        box = box.createIntersection(Rectangle2D.Double(0.0, 0.0, image.width.toDouble(), image.height.toDouble()))
        if (box.isEmpty) return
        val x0 = floor(box.minX).toInt()
        val y0 = floor(box.minY).toInt()
        val x1 = ceil(box.maxX).toInt()
        val y1 = ceil(box.maxY).toInt()
        val w = x1 - x0
        val h = y1 - y0
        if (w <= 0 || h <= 0) return
        val inv = invert(m) ?: return
        val tmp = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        val sw = src.width
        val sh = src.height
        val k = sw / size
        for (py in 0 until h) for (px in 0 until w) {
            val dx = x0 + px + 0.5
            val dy = y0 + py + 0.5
            val u = inv[0] * dx + inv[1] * dy + inv[2]
            val v = inv[3] * dx + inv[4] * dy + inv[5]
            val q = inv[6] * dx + inv[7] * dy + inv[8]
            if (q == 0.0) continue
            val lx = u / q
            val ly = v / q
            if (w(lx, ly) <= EPS) continue
            val sx = (lx - left) * k - 0.5
            val sy = (ly - top) * k - 0.5
            if (sx < -0.5 || sy < -0.5 || sx > sw - 0.5 || sy > sh - 0.5) continue
            tmp.setRGB(px, py, bilinear(src, sx, sy))
        }
        device()
        g.clip = clip
        val old = g.composite
        g.composite = AlphaComposite.SrcOver
        g.drawImage(tmp, x0, y0, null)
        g.composite = old
    }

    private fun bilinear(src: BufferedImage, x: Double, y: Double): Int {
        val xi = floor(x).toInt().coerceIn(0, src.width - 1)
        val yi = floor(y).toInt().coerceIn(0, src.height - 1)
        val xj = min(xi + 1, src.width - 1)
        val yj = min(yi + 1, src.height - 1)
        val fx = (x - floor(x)).coerceIn(0.0, 1.0)
        val fy = (y - floor(y)).coerceIn(0.0, 1.0)
        val c00 = src.getRGB(xi, yi)
        val c10 = src.getRGB(xj, yi)
        val c01 = src.getRGB(xi, yj)
        val c11 = src.getRGB(xj, yj)
        fun ch(c: Int, s: Int) = (c shr s) and 0xff
        var out = 0xff shl 24
        for (s in intArrayOf(16, 8, 0)) {
            val top = ch(c00, s) * (1 - fx) + ch(c10, s) * fx
            val bot = ch(c01, s) * (1 - fx) + ch(c11, s) * fx
            out = out or ((top * (1 - fy) + bot * fy).toInt().coerceIn(0, 255) shl s)
        }
        return out
    }

    /** Media su blocchi [d] x [d] (come la bitmap ridotta del telefono); 1 = com'è. */
    private fun downsample(src: BufferedImage, d: Int): BufferedImage {
        if (d <= 1) return src
        val w = src.width / d
        val h = src.height / d
        val out = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until h) for (x in 0 until w) {
            var r = 0
            var gg = 0
            var b = 0
            for (j in 0 until d) for (i in 0 until d) {
                val c = src.getRGB(x * d + i, y * d + j)
                r += (c shr 16) and 0xff
                gg += (c shr 8) and 0xff
                b += c and 0xff
            }
            val n = d * d
            out.setRGB(x, y, ((r / n) shl 16) or ((gg / n) shl 8) or (b / n))
        }
        return out
    }

    private fun applyGain(src: BufferedImage, gain: Float): BufferedImage {
        if (gain == 1f) return src
        val out = BufferedImage(src.width, src.height, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until src.height) for (x in 0 until src.width) {
            val c = src.getRGB(x, y)
            val r = (((c shr 16) and 0xff) * gain).toInt().coerceAtMost(255)
            val gg = (((c shr 8) and 0xff) * gain).toInt().coerceAtMost(255)
            val b = ((c and 0xff) * gain).toInt().coerceAtMost(255)
            out.setRGB(x, y, (r shl 16) or (gg shl 8) or b)
        }
        return out
    }

    private fun invert(a: DoubleArray): DoubleArray? {
        val det = a[0] * (a[4] * a[8] - a[5] * a[7]) - a[1] * (a[3] * a[8] - a[5] * a[6]) + a[2] * (a[3] * a[7] - a[4] * a[6])
        if (Math.abs(det) < 1e-12) return null
        val d = 1.0 / det
        return doubleArrayOf(
            (a[4] * a[8] - a[5] * a[7]) * d, (a[2] * a[7] - a[1] * a[8]) * d, (a[1] * a[5] - a[2] * a[4]) * d,
            (a[5] * a[6] - a[3] * a[8]) * d, (a[0] * a[8] - a[2] * a[6]) * d, (a[2] * a[3] - a[0] * a[5]) * d,
            (a[3] * a[7] - a[4] * a[6]) * d, (a[1] * a[6] - a[0] * a[7]) * d, (a[0] * a[4] - a[1] * a[3]) * d,
        )
    }

    private companion object {
        const val EPS = 1e-3
        const val NEAR_W = 0.05
        const val FLATNESS = 0.2
    }
}
