package com.jarvis.voice.mobile.glasses.nav

import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.Shape
import java.awt.geom.AffineTransform
import java.awt.geom.Ellipse2D
import java.awt.geom.Path2D
import java.awt.geom.Rectangle2D
import java.awt.image.BufferedImage

/**
 * [NavPainter] su Graphics2D per il generatore delle anteprime PNG. I caratteri non sono quelli di
 * Android, la disposizione sì.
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
    private val stack = ArrayDeque<Pair<AffineTransform, Shape?>>()

    override val width: Int get() = image.width
    override val height: Int get() = image.height

    override fun clear(color: Int) {
        val t = g.transform
        val c = g.clip
        g.transform = AffineTransform()
        g.clip = null
        g.color = Color(color, true)
        g.fillRect(0, 0, image.width, image.height)
        g.transform = t
        g.clip = c
    }

    override fun save() {
        stack.addLast(g.transform to g.clip)
    }

    override fun restore() {
        val (t, c) = stack.removeLast()
        g.transform = t
        g.clip = c
    }

    override fun translate(dx: Float, dy: Float) = g.translate(dx.toDouble(), dy.toDouble())
    override fun rotate(degrees: Float) = g.rotate(Math.toRadians(degrees.toDouble()))
    override fun scale(s: Float) = g.scale(s.toDouble(), s.toDouble())
    override fun clipRect(left: Float, top: Float, right: Float, bottom: Float) =
        g.clip(Rectangle2D.Float(left, top, right - left, bottom - top))

    override fun image(image: BufferedImage, left: Float, top: Float, size: Float) {
        // drawImage concatena questa trasformazione con quella corrente del Graphics2D
        val t = AffineTransform()
        t.translate(left.toDouble(), top.toDouble())
        t.scale(size.toDouble() / image.width, size.toDouble() / image.height)
        g.drawImage(image, t, null)
    }

    override fun polyline(xs: FloatArray, ys: FloatArray, count: Int, width: Float, color: Int) {
        if (count < 2) return
        val p = Path2D.Float()
        p.moveTo(xs[0], ys[0])
        for (i in 1 until count) p.lineTo(xs[i], ys[i])
        g.stroke = BasicStroke(width, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        g.color = Color(color, true)
        g.draw(p)
    }

    override fun polygon(xs: FloatArray, ys: FloatArray, count: Int, color: Int) {
        if (count < 3) return
        val p = Path2D.Float()
        p.moveTo(xs[0], ys[0])
        for (i in 1 until count) p.lineTo(xs[i], ys[i])
        p.closePath()
        g.color = Color(color, true)
        g.fill(p)
    }

    override fun circle(cx: Float, cy: Float, r: Float, strokeWidth: Float, color: Int) {
        val e = Ellipse2D.Float(cx - r, cy - r, 2 * r, 2 * r)
        g.color = Color(color, true)
        if (strokeWidth > 0f) {
            g.stroke = BasicStroke(strokeWidth)
            g.draw(e)
        } else {
            g.fill(e)
        }
    }

    override fun rect(left: Float, top: Float, right: Float, bottom: Float, color: Int) {
        g.color = Color(color, true)
        g.fill(Rectangle2D.Float(left, top, right - left, bottom - top))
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
        g.drawString(text, left, y)
    }

    override fun textWidth(text: String, size: Float, bold: Boolean): Float {
        val f = font(size, bold)
        return f.getStringBounds(text, g.fontRenderContext).width.toFloat()
    }

    fun dispose() = g.dispose()

    private fun font(size: Float, bold: Boolean): Font =
        Font(Font.SANS_SERIF, if (bold) Font.BOLD else Font.PLAIN, 1).deriveFont(size)
}
