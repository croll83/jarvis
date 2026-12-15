package com.jarvis.voice.mobile.glasses.nav

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import java.util.WeakHashMap

/** [NavPainter] su un Canvas Android. Oggetti Paint e Path riusati: niente allocazioni per fotogramma. */
class AndroidNavPainter : NavPainter<Bitmap> {

    private var canvas: Canvas? = null
    override var width: Int = 0
        private set
    override var height: Int = 0
        private set

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val regular = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    private val bold = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    private val path = Path()
    private val dst = RectF()

    private val matrix = Matrix()
    private val shaderMatrix = Matrix()
    private val shaderPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val gradientPaint = Paint().apply { style = Paint.Style.FILL }
    private var gain = 1f
    private var detail = 1
    /**
     * Copie ridotte dei tile per [imageDetail], legate alla bitmap del tile (via col tile, che
     * nessuno ricicla: la cache dei tile la lascia al GC).
     */
    private val reduced = WeakHashMap<Bitmap, Bitmap>()

    /**
     * Disegna su [target] da qui in avanti, in coordinate logiche [w] x [h]: con [scale] sotto 1 la
     * bitmap è più piccola (fotogramma ridotto, collegamento lento) e il disegno è lo stesso.
     */
    fun attach(target: Canvas, w: Int, h: Int, scale: Float = 1f) {
        canvas = target
        width = w
        height = h
        // Il Canvas si riusa a ogni fotogramma: niente ritagli rimasti da un disegno interrotto,
        // matrice da capo
        target.restoreToCount(1)
        target.setMatrix(null)
        if (scale != 1f) target.scale(scale, scale)
        imageGain(1f)
        imageDetail(1)
    }

    private val c: Canvas get() = checkNotNull(canvas) { "AndroidNavPainter senza Canvas" }

    override fun clear(color: Int) = c.drawColor(color)
    override fun save() { c.save() }
    override fun restoreAll() { canvas?.restoreToCount(1) }
    override fun restore() = c.restore()
    override fun translate(dx: Float, dy: Float) = c.translate(dx, dy)
    override fun rotate(degrees: Float) = c.rotate(degrees)
    override fun scale(s: Float) = c.scale(s, s)
    override fun clipRect(left: Float, top: Float, right: Float, bottom: Float) {
        c.clipRect(left, top, right, bottom)
    }

    override fun image(image: Bitmap, left: Float, top: Float, size: Float) {
        dst.set(left, top, left + size, top + size)
        c.drawBitmap(detailed(image), null, dst, bitmapPaint)
    }

    override fun imageClipped(image: Bitmap, left: Float, top: Float, size: Float, xs: FloatArray, ys: FloatArray, count: Int) {
        if (count < 3) return
        val src = detailed(image)
        // La bitmap come shader sul poligono: la geometria che arriva a Skia è solo il poligono
        val shader = BitmapShader(src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        shaderMatrix.setScale(size / src.width, size / src.height)
        shaderMatrix.postTranslate(left, top)
        shader.setLocalMatrix(shaderMatrix)
        shaderPaint.shader = shader
        shaderPaint.colorFilter = bitmapPaint.colorFilter
        path.rewind()
        path.moveTo(xs[0], ys[0])
        for (i in 1 until count) path.lineTo(xs[i], ys[i])
        path.close()
        c.drawPath(path, shaderPaint)
        shaderPaint.shader = null
    }

    override fun polyline(xs: FloatArray, ys: FloatArray, count: Int, width: Float, color: Int) {
        if (count < 2) return
        path.rewind()
        path.moveTo(xs[0], ys[0])
        for (i in 1 until count) path.lineTo(xs[i], ys[i])
        stroke.color = color
        stroke.strokeWidth = width
        c.drawPath(path, stroke)
    }

    override fun polygon(xs: FloatArray, ys: FloatArray, count: Int, color: Int) {
        if (count < 3) return
        path.rewind()
        path.moveTo(xs[0], ys[0])
        for (i in 1 until count) path.lineTo(xs[i], ys[i])
        path.close()
        fill.color = color
        c.drawPath(path, fill)
    }

    override fun circle(cx: Float, cy: Float, r: Float, strokeWidth: Float, color: Int) {
        if (strokeWidth > 0f) {
            stroke.color = color
            stroke.strokeWidth = strokeWidth
            c.drawCircle(cx, cy, r, stroke)
        } else {
            fill.color = color
            c.drawCircle(cx, cy, r, fill)
        }
    }

    override fun rect(left: Float, top: Float, right: Float, bottom: Float, color: Int) {
        fill.color = color
        c.drawRect(left, top, right, bottom, fill)
    }

    override fun text(text: String, x: Float, y: Float, size: Float, color: Int, bold: Boolean, align: NavTextAlign) {
        setupText(size, bold)
        textPaint.color = color
        textPaint.textAlign = when (align) {
            NavTextAlign.LEFT -> Paint.Align.LEFT
            NavTextAlign.CENTER -> Paint.Align.CENTER
            NavTextAlign.RIGHT -> Paint.Align.RIGHT
        }
        c.drawText(text, x, y, textPaint)
    }

    override fun textWidth(text: String, size: Float, bold: Boolean): Float {
        setupText(size, bold)
        return textPaint.measureText(text)
    }

    override fun concat(m: FloatArray) {
        matrix.setValues(m)
        c.concat(matrix)
    }

    override fun verticalGradient(left: Float, top: Float, right: Float, bottom: Float, topColor: Int, bottomColor: Int) {
        gradientPaint.shader = LinearGradient(0f, top, 0f, bottom, topColor, bottomColor, Shader.TileMode.CLAMP)
        c.drawRect(left, top, right, bottom, gradientPaint)
    }

    override fun imageGain(gain: Float) {
        if (gain == this.gain) return
        this.gain = gain
        bitmapPaint.colorFilter = if (gain == 1f) null else ColorMatrixColorFilter(ColorMatrix().apply { setScale(gain, gain, gain, 1f) })
    }

    override fun imageDetail(divisor: Int) {
        detail = divisor.coerceAtLeast(1)
    }

    /** [image] alla risoluzione di [detail]: copia ridotta col filtro, una per tile. */
    private fun detailed(image: Bitmap): Bitmap {
        if (detail == 1) return image
        val w = (image.width / detail).coerceAtLeast(1)
        val h = (image.height / detail).coerceAtLeast(1)
        val r = reduced[image]
        if (r != null && r.width == w && r.height == h) return r
        return Bitmap.createScaledBitmap(image, w, h, true).also { reduced[image] = it }
    }

    private fun setupText(size: Float, isBold: Boolean) {
        textPaint.textSize = size
        textPaint.typeface = if (isBold) bold else regular
    }
}
