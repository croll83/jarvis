package com.jarvis.voice.mobile.glasses.nav

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface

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

    /** Disegna su [target] da qui in avanti. */
    fun attach(target: Canvas, w: Int, h: Int) {
        canvas = target
        width = w
        height = h
    }

    private val c: Canvas get() = checkNotNull(canvas) { "AndroidNavPainter senza Canvas" }

    override fun clear(color: Int) = c.drawColor(color)
    override fun save() { c.save() }
    override fun restore() = c.restore()
    override fun translate(dx: Float, dy: Float) = c.translate(dx, dy)
    override fun rotate(degrees: Float) = c.rotate(degrees)
    override fun scale(s: Float) = c.scale(s, s)
    override fun clipRect(left: Float, top: Float, right: Float, bottom: Float) {
        c.clipRect(left, top, right, bottom)
    }

    override fun image(image: Bitmap, left: Float, top: Float, size: Float) {
        dst.set(left, top, left + size, top + size)
        c.drawBitmap(image, null, dst, bitmapPaint)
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

    private fun setupText(size: Float, isBold: Boolean) {
        textPaint.textSize = size
        textPaint.typeface = if (isBold) bold else regular
    }
}
