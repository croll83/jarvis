package com.jarvis.voice.mobile.glasses.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.floor
import kotlin.math.pow

class TileMathTest {

    // Piazza del Duomo, Milano (luogo pubblico, solo per i test)
    private val duomo = GeoPoint(45.4642, 9.1900)

    @Test
    fun webMercatorDaIlTileGiusto() {
        // Valori calcolati a parte con la formula di riferimento (Python, 14/12)
        val w = TileMath.world(duomo)
        assertEquals(17220.4942, w.x * 2.0.pow(15), 1e-3)
        assertEquals(11727.4719, w.y * 2.0.pow(15), 1e-3)
        assertEquals(34440, floor(w.x * 2.0.pow(16)).toInt())
        assertEquals(23454, floor(w.y * 2.0.pow(16)).toInt())
    }

    @Test
    fun inversaDiWebMercator() {
        val w = TileMath.world(duomo)
        assertEquals(duomo.lat, TileMath.latOf(w.y), 1e-9)
        assertEquals(duomo.lng, TileMath.lngOf(w.x), 1e-9)
        // Ai poli si taglia a 85,05
        assertEquals(0.0, TileMath.worldY(89.0), 1e-9)
    }

    @Test
    fun livelloDeiTileConTileDa512() {
        // Zoom di vista 17 con tile da 512: livello 16 a scala 1
        assertEquals(TileLevel(16, 1.0), TileMath.tileLevel(17.0, 512))
        assertEquals(TileLevel(17, 1.0), TileMath.tileLevel(17.0, 256))
        val l = TileMath.tileLevel(16.4, 512)
        assertEquals(15, l.z)
        assertEquals(2.0.pow(0.4), l.scale, 1e-9)
        // Oltre metà livello si passa al successivo e si rimpicciolisce
        val l2 = TileMath.tileLevel(16.6, 512)
        assertEquals(16, l2.z)
        assertEquals(2.0.pow(-0.4), l2.scale, 1e-9)
    }

    @Test
    fun schermoEMondoSonoInversi() {
        val c = TileMath.world(duomo)
        val anchor = PxPoint(300.0, 420.0)
        val k = 512.0 * 2.0.pow(16)
        for (rot in listOf(0.0, -37.0, 90.0, 181.0)) {
            val w = TileMath.screenToWorld(120.0, 200.0, c, anchor, rot, k)
            val s = TileMath.worldToScreen(w.x, w.y, c, anchor, rot, k)
            assertEquals(120.0, s.x, 1e-6)
            assertEquals(200.0, s.y, 1e-6)
        }
        // Direzione di marcia a est: la mappa ruota di -90 e un punto a est del centro va in alto
        val east = TileMath.worldToScreen(c.x + 10 / k, c.y, c, anchor, -90.0, k)
        assertEquals(300.0, east.x, 1e-6)
        assertEquals(410.0, east.y, 1e-6)
    }

    @Test
    fun copertura_senzaRotazione_eIlRiquadro() {
        val z = 16
        val k = 512.0 * 2.0.pow(z)
        // Centro esatto nell'angolo di un tile: la vista 600x386 sopra e intorno
        val c = PxPoint(34440.0 / 2.0.pow(z), 23454.0 / 2.0.pow(z))
        val tiles = TileMath.coveringTiles(z, c, PxPoint(300.0, 420.0), 0.0, k, 0.0, 150.0, 600.0, 536.0)
        // x: da -300 a +300 px = tile 34439 e 34440; y: da -270 a +116 = tile 23453 e 23454
        assertEquals(
            setOf(TileKey(z, 34439, 23453), TileKey(z, 34440, 23453), TileKey(z, 34439, 23454), TileKey(z, 34440, 23454)),
            tiles.toSet(),
        )
        // Il primo è uno di quelli intorno alla posizione
        assertTrue(tiles.first().y == 23453 || tiles.first().y == 23454)
    }

    @Test
    fun copertura_ruotata_nonPrendeGliAngoliInvisibili() {
        val z = 15
        val tileLevel = TileMath.tileLevel(15.6, 512)
        val k = 512.0 * 2.0.pow(tileLevel.z) * tileLevel.scale
        val c = TileMath.world(duomo)
        val anchor = PxPoint(300.0, 420.0)
        val exact = TileMath.coveringTiles(tileLevel.z, c, anchor, 45.0, k, 0.0, 150.0, 600.0, 536.0)
        // Riquadro dei quattro angoli ruotati: almeno tanti tile quanti quelli esatti
        val corners = listOf(0.0 to 150.0, 600.0 to 150.0, 600.0 to 536.0, 0.0 to 536.0)
            .map { (x, y) -> TileMath.screenToWorld(x, y, c, anchor, 45.0, k) }
        val n = 2.0.pow(tileLevel.z)
        val bboxCount = (floor(corners.maxOf { it.x } * n) - floor(corners.minOf { it.x } * n) + 1) *
            (floor(corners.maxOf { it.y } * n) - floor(corners.minOf { it.y } * n) + 1)
        assertTrue("esatti ${exact.size}, riquadro $bboxCount", exact.size <= bboxCount)
        assertTrue(exact.size in 2..16)
        assertTrue(exact.all { it.z == tileLevel.z })
        assertEquals(exact.size, exact.toSet().size)
        assertTrue(z > 0)
    }

    @Test
    fun copertura_ogniPixelDellaMappaHaIlSuoTile() {
        val anchor = PxPoint(300.0, 420.0)
        val c = TileMath.world(duomo)
        for (viewZoom in listOf(14.0, 15.6, 16.0, 16.4, 17.0)) {
            for (rot in listOf(0.0, -30.0, -45.0, -90.0, -135.0, -200.0, -305.0, 17.0)) {
                val level = TileMath.tileLevel(viewZoom, 512)
                val k = 512.0 * 2.0.pow(level.z) * level.scale
                val n = 2.0.pow(level.z)
                val tiles = TileMath.coveringTiles(level.z, c, anchor, rot, k, 0.0, 150.0, 600.0, 536.0).toSet()
                var y = 150.0
                while (y <= 536.0) {
                    var x = 0.0
                    while (x <= 600.0) {
                        val w = TileMath.screenToWorld(x, y, c, anchor, rot, k)
                        val key = TileKey(level.z, floor(w.x * n).toInt(), floor(w.y * n).toInt())
                        assertTrue("zoom $viewZoom rot $rot pixel ($x,$y) senza tile $key", key in tiles)
                        x += 25.0
                    }
                    y += 25.0
                }
            }
        }
    }

    @Test
    fun intersezioneQuadrilateroQuadrato() {
        val diamond = listOf(PxPoint(1.0, 0.0), PxPoint(2.0, 1.0), PxPoint(1.0, 2.0), PxPoint(0.0, 1.0))
        assertTrue(TileMath.quadTouchesSquare(diamond, 0.0, 0.0))
        // Il quadrato in (1.6, 1.6) sta fuori dal rombo anche se è nel suo riquadro
        assertFalse(TileMath.quadTouchesSquare(diamond, 1.6, 1.6))
        assertFalse(TileMath.quadTouchesSquare(diamond, 3.0, 0.0))
    }

    @Test
    fun riquadroGeografico() {
        val c = TileMath.world(duomo)
        val k = 512.0 * 2.0.pow(16)
        val b = TileMath.screenBounds(c, PxPoint(300.0, 420.0), 0.0, k, 0.0, 150.0, 600.0, 536.0)
        assertTrue(b.north > duomo.lat && b.south < duomo.lat)
        assertTrue(b.east > duomo.lng && b.west < duomo.lng)
        // Nessuna coordinata nel toString
        assertFalse(b.toString().contains("45."))
    }

    @Test
    fun distanzeEDirezioni() {
        val north = GeoPoint(duomo.lat + 0.001, duomo.lng)
        assertEquals(111.2, TileMath.distanceM(duomo, north), 0.5)
        assertEquals(0.0, TileMath.bearingDeg(duomo, north), 0.01)
        val east = GeoPoint(duomo.lat, duomo.lng + 0.001)
        assertEquals(90.0, TileMath.bearingDeg(duomo, east), 0.01)
        assertEquals(20.0, TileMath.angleDiffDeg(350.0, 10.0), 1e-9)
        assertEquals(180.0, TileMath.angleDiffDeg(0.0, 180.0), 1e-9)
        assertEquals(350.0, TileMath.normalizeDeg(-10.0), 1e-9)
    }

    @Test
    fun puntoLungoLaLineaEProiezione() {
        val a = duomo
        val b = GeoPoint(duomo.lat + 0.001, duomo.lng) // 111 m a nord
        val c = GeoPoint(duomo.lat + 0.001, duomo.lng + 0.001) // poi 78 m a est
        val line = listOf(a, b, c)
        val (p, dir) = TileMath.pointAlong(line, 0, 150.0)!!
        assertEquals(90.0, dir, 0.5)
        assertEquals(150.0 - 111.2, TileMath.distanceM(b, p), 0.6)
        assertNull(TileMath.pointAlong(line, 0, 1_000.0))
        // Proiezione: un punto a metà del primo tratto, spostato di lato, cade sul tratto 0 a ~55 m
        val mid = GeoPoint(duomo.lat + 0.0005, duomo.lng + 0.0001)
        val (seg, off) = TileMath.locate(line, mid)
        assertEquals(0, seg)
        assertEquals(55.6, off, 1.0)
        assertNotNull(TileMath.pointAlong(line, seg, off + 10))
    }

    @Test
    fun coveringTilesQuad_trapezio() {
        val n = 1 shl 10
        val c = PxPoint(0.5 + 0.25 / n, 0.5 + 0.1 / n)
        // Trapezio stretto vicino e largo lontano, verso nord (y che cala)
        val q = listOf(
            PxPoint(0.5 - 0.5 / n, 0.5 + 0.2 / n), PxPoint(0.5 + 0.5 / n, 0.5 + 0.2 / n),
            PxPoint(0.5 + 2.5 / n, 0.5 - 3.0 / n), PxPoint(0.5 - 2.5 / n, 0.5 - 3.0 / n),
        )
        val keys = TileMath.coveringTilesQuad(10, q, c)
        // Il primo è quello sotto il centro
        assertEquals(TileKey(10, n / 2, n / 2), keys.first())
        // Lontano più largo che vicino
        val nearRow = keys.filter { it.y == n / 2 }.map { it.x }
        val farRow = keys.filter { it.y == n / 2 - 3 }.map { it.x }
        assertTrue(farRow.size > nearRow.size)
        // Niente tile fuori dal trapezio
        assertTrue(keys.none { it.y > n / 2 })
        // Come coveringTiles per un rettangolo senza rotazione
        val rect = TileMath.coveringTiles(10, c, PxPoint(300.0, 300.0), 0.0, 512.0 * n, 0.0, 0.0, 600.0, 600.0)
        val corners = listOf(
            TileMath.screenToWorld(0.0, 0.0, c, PxPoint(300.0, 300.0), 0.0, 512.0 * n),
            TileMath.screenToWorld(600.0, 0.0, c, PxPoint(300.0, 300.0), 0.0, 512.0 * n),
            TileMath.screenToWorld(600.0, 600.0, c, PxPoint(300.0, 300.0), 0.0, 512.0 * n),
            TileMath.screenToWorld(0.0, 600.0, c, PxPoint(300.0, 300.0), 0.0, 512.0 * n),
        )
        assertEquals(rect, TileMath.coveringTilesQuad(10, corners, c))
    }

    @Test
    fun boundsOf_ordine() {
        val b = TileMath.boundsOf(listOf(PxPoint(0.4, 0.3), PxPoint(0.6, 0.35), PxPoint(0.5, 0.45)))
        assertTrue(b.north > b.south)
        assertTrue(b.east > b.west)
    }
}
