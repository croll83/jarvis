package com.jarvis.voice.mobile.glasses.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

/**
 * Smoke test del disegno senza Android né Robolectric: lo stesso [NavMapComposer] di
 * NavMapRenderer su un pittore che registra le operazioni. Le immagini vere si guardano col
 * generatore `tools/nav-samples`.
 */
class NavMapComposerTest {

    private val rome = TimeZone.getTimeZone("Europe/Rome")
    private val anyTile = Any()

    private fun render(
        scene: NavSampleScenes.Scene,
        tiles: (TileKey) -> Any? = { anyTile },
        composer: NavMapComposer<Any> = NavMapComposer(512, tiles, rome),
        attribution: String = "Dati mappa ©2026 Google",
    ): Pair<RecordingNavPainter, NavComposition> {
        val p = RecordingNavPainter(scene.mode.width, scene.mode.height)
        val c = composer.compose(p, scene.state, scene.fix, scene.mode, NavSampleScenes.NOW_MS, attribution)
        return p to c
    }

    private fun scene(name: String) = NavSampleScenes.all().first { it.name.startsWith(name) }

    @Test
    fun tutteLeSceneSiDisegnano() {
        for (s in NavSampleScenes.all()) {
            val (p, c) = render(s)
            assertTrue(s.name, p.ops.first() is RecordingNavPainter.Clear)
            assertEquals(s.name, NavMapComposer.BLACK, (p.ops.first() as RecordingNavPainter.Clear).color)
            assertTrue(s.name, p.texts().isNotEmpty())
            assertTrue(s.name, c.textKey.startsWith(s.mode.name))
            // Nessuna coordinata nella chiave (che finisce nei log della cadenza)
            assertFalse(s.name, c.textKey.contains("45.4"))
            // Nessun testo fuori dal fotogramma
            for (t in p.texts()) assertTrue("${s.name}: ${t.text}", t.y <= s.mode.height && t.y > 0)
        }
    }

    @Test
    fun guidaPiena_mappaPercorsoPosizioneEBande() {
        val (p, c) = render(scene("01"))
        assertEquals(0, c.tilesMissing)
        val images = p.ops.filterIsInstance<RecordingNavPainter.Image>()
        assertTrue(images.size in 2..16)
        assertNotNull(c.view)
        assertNotNull(c.bounds)
        // 29 km/h a 150 m dalla manovra in città: zoom di vista 17, tile da 512 al livello 16
        assertEquals(16, c.tileZ)
        assertTrue(c.moving)
        // Percorso: bordo nero e linea ciano, parte già fatta spenta
        assertTrue(p.lines(NavMapComposer.ROUTE).isNotEmpty())
        assertTrue(p.lines(NavMapComposer.TRAVELED).isNotEmpty())
        // Posizione: freccia bianca con la punta sopra il 70% dell'altezza
        val marker = p.ops.filterIsInstance<RecordingNavPainter.Polygon>()
            .last { it.color == NavMapComposer.WHITE && it.xs.size == 4 }
        assertEquals(300f, marker.xs[0], 0.01f)
        assertTrue(marker.ys[0] < NavMapComposer.ANCHOR_Y)
        // Bande nere opache sopra la mappa, disegnate dopo i tile
        val rects = p.ops.filterIsInstance<RecordingNavPainter.Rect>()
        assertTrue(rects.any { it.top == 0f && it.bottom == NavMapComposer.BAND_H && it.color == NavMapComposer.BLACK })
        assertTrue(rects.any { it.top == NavMapComposer.MAP_BOTTOM && it.color == NavMapComposer.BLACK })
        assertTrue(p.ops.indexOfLast { it is RecordingNavPainter.Image } < p.ops.indexOfFirst { it is RecordingNavPainter.Rect })
        // Testi
        val texts = p.texts().map { it.text }
        assertTrue(texts.contains("150 m"))
        assertTrue(texts.contains("Via Dante"))
        assertTrue(texts.contains("Google Maps"))
        assertTrue(texts.contains("Dati mappa ©2026 Google"))
        assertTrue(texts.contains("arrivo 17:49 · 2,4 km"))
        assertTrue(texts.contains("poi"))
        assertTrue(c.textKey, c.textKey.contains("|n6/"))
    }

    @Test
    fun tileMancantiContatiMaIlRestoSiDisegna() {
        val (p, c) = render(scene("01"), tiles = { null })
        assertTrue(c.tilesMissing in 2..16)
        assertTrue(p.ops.none { it is RecordingNavPainter.Image })
        assertTrue(p.lines(NavMapComposer.ROUTE).isNotEmpty())
    }

    @Test
    fun tileMancanteCopertoDalPadreInCache() {
        // Nessun tile del livello giusto, ma il padre (livello di prima) c'è: niente buchi neri
        val parent = Any()
        val composer = NavMapComposer<Any>(512, { null }, rome, peek = { k -> if (k.z == 15) parent else null })
        val (p, c) = render(scene("01"), composer = composer)
        assertTrue(c.tilesMissing in 2..16)
        val images = p.ops.filterIsInstance<RecordingNavPainter.Image>()
        assertEquals(c.tilesMissing, images.size)
        // Il padre è disegnato al doppio del lato
        assertTrue(images.all { it.size == 1024f })
    }

    @Test
    fun tileMancanteCopertoDaiFigliSeIlPadreManca() {
        val child = Any()
        val composer = NavMapComposer<Any>(512, { null }, rome, peek = { k -> if (k.z == 17) child else null })
        val (p, c) = render(scene("01"), composer = composer)
        val images = p.ops.filterIsInstance<RecordingNavPainter.Image>()
        assertEquals(c.tilesMissing * 4, images.size)
        assertTrue(images.all { it.size < 300f })
    }

    @Test
    fun mappaConTasto_alta520ConLaBandaInBassoSopraIlTasto() {
        val s = scene("01").copy(mode = NavFrameMode.FULL_BUTTON)
        val (p, c) = render(s)
        assertNotNull(c.view)
        val bottom = NavMapComposer.mapBottom(NavFrameMode.FULL_BUTTON)
        assertEquals(456f, bottom, 0.01f)
        val rects = p.ops.filterIsInstance<RecordingNavPainter.Rect>()
        assertTrue(rects.any { it.top == bottom && it.bottom == 520f && it.color == NavMapComposer.BLACK })
        for (t in p.texts()) assertTrue(t.text, t.y <= 520f)
        // Attribuzione leggibile: 20 px chiari
        val attr = p.texts().first { it.text == "Dati mappa ©2026 Google" }
        assertEquals(NavMapComposer.ATTRIBUTION_PX, attr.size, 0.01f)
        assertEquals(NavMapComposer.LIGHT, attr.color)
        // Posizione 116 px sopra la banda in basso
        val marker = p.ops.filterIsInstance<RecordingNavPainter.Polygon>()
            .last { it.color == NavMapComposer.WHITE && it.xs.size == 4 }
        assertTrue(marker.ys[0] < bottom - 116f)
    }

    @Test
    fun attribuzioneDiRiservaFinchéNonArrivaQuellaVera() {
        val (p, _) = render(scene("01"), attribution = "")
        assertTrue(p.texts().any { it.text == NavMapComposer.ATTRIBUTION_FALLBACK })
    }

    @Test
    fun laChiaveCambiaSoloSeCambiaIlTesto() {
        val s = scene("01")
        val g = s.state as NavState.Guiding
        val composer = NavMapComposer<Any>(512, { anyTile }, rome)
        val k150 = render(s, composer = composer).second.textKey
        val k160 = render(s.copy(state = g.copy(distanceToStepM = 160)), composer = composer).second.textKey
        val k100 = render(s.copy(state = g.copy(distanceToStepM = 100)), composer = composer).second.textKey
        assertEquals(k150, k160)
        assertNotEquals(k150, k100)
        // L'ETA al minuto: 20 s in più non cambiano niente, 60 s sì
        val k20 = render(s.copy(state = g.copy(etaEpochMs = g.etaEpochMs!! + 20_000)), composer = composer).second.textKey
        assertEquals(k150, k20)
        val k60 = render(s.copy(state = g.copy(etaEpochMs = g.etaEpochMs + 60_000)), composer = composer).second.textKey
        assertNotEquals(k150, k60)
        val rer = render(s.copy(state = g.copy(rerouting = true)), composer = composer).second.textKey
        assertTrue(rer.contains("Ricalcolo"))
    }

    @Test
    fun striscia_soloBanda() {
        val (p, c) = render(scene("08"))
        assertNull(c.view)
        assertEquals(0, c.tilesMissing)
        assertTrue(p.ops.none { it is RecordingNavPainter.Image })
        assertTrue(p.lines(NavMapComposer.ROUTE).isEmpty())
        assertTrue(p.texts().any { it.text == "150 m" })
        assertFalse(c.textKey.contains("arrivo"))
        // Niente mappa che scorre: la cadenza non deve rimandarla ogni 3 s
        assertFalse(c.moving)
    }

    @Test
    fun indicatori() {
        assertTrue(render(scene("05")).second.textKey.contains("Ricalcolo"))
        val weak = render(scene("06"))
        assertTrue(weak.second.textKey.contains("GPS debole"))
        // Fix vecchio: niente velocità, quindi non "in movimento"
        assertFalse(weak.second.moving)
        assertFalse(render(scene("01")).second.textKey.contains("GPS debole"))
        // Corsie nella chiave
        assertTrue(render(scene("02")).second.textKey.contains("|l1*,2"))
        // Freccia sul percorso entro 150 m dalla manovra (a 340 m no): linea bianca nella mappa
        assertTrue(render(scene("03")).first.lines(NavMapComposer.WHITE).any { it.count == 3 })
        assertTrue(render(scene("06")).first.lines(NavMapComposer.WHITE).none { it.count == 3 })
    }

    @Test
    fun zoomPerVelocita() {
        // 31 m/s = 112 km/h a 1,8 km dalla manovra: zoom 14, tile al livello 13
        assertEquals(13, render(scene("04")).second.tileZ)
        // A piedi: 17, tile al 16
        assertEquals(16, render(scene("07")).second.tileZ)
    }

    @Test
    fun fotogrammiDiTesto() {
        for (name in listOf("11", "12", "13", "14", "15", "16")) {
            val (p, c) = render(scene(name))
            assertNull(c.view)
            assertTrue(name, p.ops.none { it is RecordingNavPainter.Image })
        }
        assertTrue(render(scene("11")).second.textKey.contains("Calcolo il percorso"))
        assertTrue(render(scene("12")).second.textKey.contains("Sei arrivato"))
        assertTrue(render(scene("13")).second.textKey.contains("Chiave mancante"))
        assertEquals("", render(NavSampleScenes.Scene("idle", NavState.Idle, null, NavFrameMode.FULL)).second.textKey.substringAfter("FULL"))
    }

    @Test
    fun tracciatoreDiSpostamentoERotazione() {
        val t = NavViewTracker()
        val z = 16.0
        val px = 256.0 * Math.pow(2.0, z)
        val a = NavMapView(PxPoint(0.5, 0.5), -10.0, z)
        t.record(1, NavFrameMode.FULL, a)
        // Niente mandato ancora: zero
        assertEquals(0f to 0f, t.since(NavFrameMode.FULL, a))
        t.markSent(1, NavFrameMode.FULL)
        val b = NavMapView(PxPoint(0.5 + 20 / px, 0.5), -16.0, z)
        val (shift, rot) = t.since(NavFrameMode.FULL, b)
        assertEquals(20f, shift, 0.01f)
        assertEquals(6f, rot, 0.01f)
        // Cambio di zoom di mezzo livello: il bordo si sposta di circa 124 px
        val (zs, _) = t.since(NavFrameMode.FULL, a.copy(viewZoom = 16.5))
        assertEquals(124.3f, zs, 0.5f)
        // La striscia ha il suo ultimo mandato (mai)
        assertEquals(0f to 0f, t.since(NavFrameMode.STRIP, null))
        // Mappa sparita: valore grande
        assertEquals(NavViewTracker.APPEARED, t.since(NavFrameMode.FULL, null).first)
        // Un seq mai registrato non sposta il riferimento
        t.markSent(99, NavFrameMode.FULL)
        assertEquals(20f, t.since(NavFrameMode.FULL, b).first, 0.01f)
    }

    @Test
    fun attribuzioneSoloQuandoServe() {
        val p = NavAttributionPolicy(refreshMs = 120_000)
        val c = PxPoint(0.5, 0.5)
        assertTrue(p.shouldRequest(15, c, 0))
        assertFalse(p.shouldRequest(15, c, 1_000))
        // Poco spostamento: no; un tile intero: sì
        assertFalse(p.shouldRequest(15, PxPoint(0.5 + 0.2 / 32768, 0.5), 2_000))
        assertTrue(p.shouldRequest(15, PxPoint(0.5 + 1.0 / 32768, 0.5), 3_000))
        assertTrue(p.shouldRequest(16, PxPoint(0.5 + 1.0 / 32768, 0.5), 4_000))
        assertTrue(p.shouldRequest(16, PxPoint(0.5 + 1.0 / 32768, 0.5), 200_000))
    }
}
