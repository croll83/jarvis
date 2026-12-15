package com.jarvis.voice.mobile.glasses.nav

import okhttp3.OkHttpClient
import java.awt.BasicStroke
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.Properties
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import kotlin.system.exitProcess

/*
 * Generatore delle anteprime PNG della lente (DESIGN-navigazione.md, compito 6): le scene di
 * NavSampleScenes disegnate dallo stesso NavMapComposer della lente, più il foglio con le frecce
 * dei 66 valori di NavManeuver. Uso in README.md.
 *
 * Né chiave né impronta né URL vanno a video.
 */

private val ROME: TimeZone = TimeZone.getTimeZone("Europe/Rome")

fun main(args: Array<String>) {
    var out = File("build/nav-samples")
    var real = false
    var cert = ""
    var flat = false
    var i = 0
    while (i < args.size) {
        when (args[i]) {
            "--out" -> out = File(args[++i])
            "--real-tiles" -> real = true
            "--cert" -> cert = args[++i].replace(":", "").uppercase()
            // Tutte le scene in 2D: confronto dei pesi con la 3D (sezione 9.8)
            "--2d" -> flat = true
            else -> {
                System.err.println("argomento sconosciuto: ${args[i]}")
                exitProcess(2)
            }
        }
        i++
    }
    out.mkdirs()
    val realSource = if (real) RealTiles.open(cert) else null
    if (real && realSource == null) {
        System.err.println("tile veri non disponibili (manca maps_api_key in local.properties o --cert): uso quelli finti")
    }
    val tiles: (TileKey) -> BufferedImage? = realSource ?: FakeTiles()

    val weights = StringBuilder("fotogramma\tJPEG85 KiB\tBase64 KiB\tJPEG85 x0,8 KiB\ttile mancanti\tdisegno ms\n")
    for (s in NavSampleScenes.all()) {
        val scene = if (flat) s.copy(style = s.style.copy(view3d = false)) else s
        val composer = NavMapComposer(512, tiles, ROME)
        // Due passate: la prima scarica i tile (come il primo fotogramma sul telefono), la seconda si misura
        render(composer, scene)
        val t0 = System.nanoTime()
        val (img, comp) = render(composer, scene)
        val ms = (System.nanoTime() - t0) / 1_000_000
        val jpeg = jpeg85(img)
        val b64 = Base64.getEncoder().encode(jpeg).size
        // Fotogramma ridotto (modalità ridotta col collegamento lento): stesso disegno a 0,8
        val small = jpeg85(scaled(img, 0.8))
        weights.append("${scene.name}\t${"%.1f".format(jpeg.size / 1024.0)}\t${"%.1f".format(b64 / 1024.0)}\t" +
            "${"%.1f".format(small.size / 1024.0)}\t${comp.tilesMissing}\t$ms\n")
        ImageIO.write(img, "png", File(out, "${scene.name}.png"))
    }
    ImageIO.write(glyphSheet(), "png", File(out, "frecce-66-manovre.png"))
    File(out, "pesi.txt").writeText(weights.toString())
    realSource?.let { println("tile scaricati: ${it.downloaded}, sessioni: ${it.sessions}") }
    print(weights)
    println("anteprime in ${out.absolutePath}")
}

private fun render(
    composer: NavMapComposer<BufferedImage>,
    scene: NavSampleScenes.Scene,
): Pair<BufferedImage, NavComposition> {
    val img = BufferedImage(scene.mode.width, scene.mode.height, BufferedImage.TYPE_INT_RGB)
    val p = AwtNavPainter(img)
    val c = composer.compose(p, scene.state, scene.fix, scene.mode, NavSampleScenes.NOW_MS, "Dati mappa ©2026 Google", scene.style)
    p.dispose()
    return img to c
}

/** Le 66 frecce in una griglia di 8 colonne col nome, più una riga con le corsie. */
private fun glyphSheet(): BufferedImage {
    val cell = 150
    val cols = 8
    val all = NavManeuver.entries
    val rows = (all.size + cols - 1) / cols + 1
    val img = BufferedImage(cols * cell, rows * cell, BufferedImage.TYPE_INT_RGB)
    val p = AwtNavPainter(img)
    p.clear(NavMapComposer.BLACK)
    for ((i, m) in all.withIndex()) {
        p.save()
        p.translate(((i % cols) * cell).toFloat(), ((i / cols) * cell).toFloat())
        p.rect(0f, 0f, cell.toFloat(), 1f, 0xFF202020.toInt())
        drawGlyphShape(p, ManeuverGlyphs.shape(m, if (m.isRoundabout) 3 else null), 15f, 4f, 120f)
        p.text(m.name.lowercase(), cell / 2f, cell - 8f, 10f, NavMapComposer.GREY, false, NavTextAlign.CENTER)
        p.restore()
    }
    val y = ((rows - 1) * cell).toFloat()
    for ((i, shape) in NavLaneShape.entries.withIndex()) {
        val x = 10f + i * 110f
        drawGlyphShape(p, ManeuverGlyphs.laneShape(shape, true), x, y + 10f, 52f)
        drawGlyphShape(p, ManeuverGlyphs.laneShape(shape, false), x + 52f, y + 10f, 52f)
        p.text(shape.name.lowercase(), x + 52f, y + 90f, 11f, NavMapComposer.GREY, false, NavTextAlign.CENTER)
    }
    p.dispose()
    return img
}

private fun scaled(img: BufferedImage, k: Double): BufferedImage {
    val out = BufferedImage((img.width * k).toInt(), (img.height * k).toInt(), BufferedImage.TYPE_INT_RGB)
    val g = out.createGraphics()
    g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
    g.drawImage(img, 0, 0, out.width, out.height, null)
    g.dispose()
    return out
}

private fun jpeg85(img: BufferedImage): ByteArray {
    val out = ByteArrayOutputStream()
    val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
    val param = writer.defaultWriteParam.apply {
        compressionMode = ImageWriteParam.MODE_EXPLICIT
        compressionQuality = 0.85f
    }
    ImageIO.createImageOutputStream(out).use { ios ->
        writer.output = ios
        writer.write(null, IIOImage(img, null, null), param)
    }
    writer.dispose()
    return out.toByteArray()
}

/**
 * Tile finti ma coerenti fra loro: griglia di strade locali, principali ogni tanto, una diagonale
 * chiara come strada veloce. Colori dello stile vero.
 */
private class FakeTiles(private val size: Int = 512) : (TileKey) -> BufferedImage? {
    private val cache = HashMap<TileKey, BufferedImage>()
    override fun invoke(key: TileKey): BufferedImage = cache.getOrPut(key) { draw(key) }

    private fun draw(k: TileKey): BufferedImage {
        val img = BufferedImage(size, size, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.color = Color.BLACK
        g.fillRect(0, 0, size, size)
        val gx = k.x.toLong() * size
        val gy = k.y.toLong() * size
        fun lines(period: Int, width: Float, color: Int) {
            g.stroke = BasicStroke(width)
            g.color = Color(color)
            var x = ((period - gx % period) % period).toInt()
            while (x < size) { g.drawLine(x, 0, x, size); x += period }
            var y = ((period - gy % period) % period).toInt()
            while (y < size) { g.drawLine(0, y, size, y); y += period }
        }
        lines(150, 5f, 0x404040)
        lines(750, 9f, 0x5a5a5a)
        // Diagonale: x - y = n * 2400 nel mondo
        g.stroke = BasicStroke(12f)
        g.color = Color(0x737373)
        val off = gx - gy
        var c = Math.floorDiv(off - size, 2400L) * 2400L
        while (c <= off + size) {
            val d = (c - off).toInt()
            g.drawLine(d, 0, d + size, size)
            c += 2400
        }
        g.dispose()
        return img
    }
}

/** Tile veri di Map Tiles, scaricati una volta per giro e tenuti in memoria. */
private class RealTiles(private val client: MapTilesClient) : (TileKey) -> BufferedImage? {
    private val cache = HashMap<TileKey, BufferedImage?>()
    var downloaded = 0
        private set
    val sessions: Long get() = client.sessionsCreated

    override fun invoke(key: TileKey): BufferedImage? = cache.getOrPut(key) {
        val s = client.session() ?: return@getOrPut null
        val r = client.tile(key, s.token) as? TileFetch.Ok ?: return@getOrPut null
        downloaded++
        ImageIO.read(ByteArrayInputStream(r.bytes))
    }

    companion object {
        fun open(cert: String): RealTiles? {
            val path = System.getProperty("nav.localProperties") ?: "../../local.properties"
            val f = File(path).takeIf { it.exists() } ?: return null
            val key = Properties().apply { f.inputStream().use { load(it) } }.getProperty("maps_api_key").orEmpty().trim()
            if (key.isEmpty() || cert.isEmpty()) return null
            val store = object : TileSessionStore {
                var s: StoredTileSession? = null
                override fun load() = s
                override fun save(session: StoredTileSession?) {
                    s = session
                }
            }
            return RealTiles(
                MapTilesClient(
                    http = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).build(),
                    apiKey = { key },
                    headers = { mapOf("X-Android-Package" to "com.jarvis.voice", "X-Android-Cert" to cert) },
                    store = store,
                ),
            )
        }
    }
}
