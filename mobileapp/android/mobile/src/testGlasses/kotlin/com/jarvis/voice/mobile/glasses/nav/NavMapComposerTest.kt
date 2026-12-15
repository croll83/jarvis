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
        val c = composer.compose(p, scene.state, scene.fix, scene.mode, NavSampleScenes.NOW_MS, attribution, scene.style)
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

    // ── vista 3D e strade più bianche (sezione 9) ──

    @Test
    fun vista3d_prospettivaPrimaDeiTile_bandeEPosizioneDritte() {
        val (p, c) = render(scene("17"))
        assertEquals(0, c.tilesMissing)
        val concat = p.ops.indexOfFirst { it is RecordingNavPainter.Concat }
        val firstImage = p.ops.indexOfFirst { it is RecordingNavPainter.Image }
        assertTrue(concat in 0 until firstImage)
        // Tutti i tile in prospettiva, col guadagno delle strade (i lontani più scuri); percorso in prospettiva
        val images = p.ops.filterIsInstance<RecordingNavPainter.Image>()
        assertTrue(images.all { it.perspective })
        val near = images.filter { Math.round(it.size) < 1024 }
        val far = images.filter { Math.round(it.size) >= 1024 }
        assertTrue(near.isNotEmpty() && near.all { it.gain == NavMapStyle.DEFAULT_GAIN })
        assertTrue(far.isNotEmpty() && far.all { it.gain < NavMapStyle.DEFAULT_GAIN && it.gain >= 1f })
        assertTrue(images.size in 3..24)
        assertTrue(p.lines(NavMapComposer.ROUTE).all { it.perspective })
        // Bande, testi e freccia della posizione dopo il restore: dritti
        val marker = p.ops.filterIsInstance<RecordingNavPainter.Polygon>().last { it.xs.size == 4 && it.xs[0] == NavMapComposer.ANCHOR_X }
        val proj = GroundProjection.forMap(NavMapComposer.BAND_H, NavMapComposer.mapBottom(NavFrameMode.FULL_BUTTON), NavMapComposer.W.toFloat())
        assertEquals(proj.anchorY, marker.ys.maxOrNull()!! - 13f * NavMapComposer.FLAT_ARROW, 1f)
        // Orizzonte nero sfumato verso il basso (a tratti, opacità che scende) PRIMA del percorso,
        // poi solo la punta del percorso sfumata sull'orizzonte
        val fade = fadeGradients(p)
        assertEquals(NavMapComposer.FADE_STEPS, fade.size)
        assertEquals(NavMapComposer.BLACK, fade.first().topColor)
        assertEquals(NavMapComposer.TRANSPARENT, fade.last().bottomColor)
        for (i in fade.indices) {
            assertTrue(fade[i].top < fade[i].bottom)
            assertTrue(alpha(fade[i].topColor) >= alpha(fade[i].bottomColor))
            if (i > 0) assertEquals(fade[i - 1].bottom, fade[i].top, 0.01f)
        }
        assertTrue(c.textKey.contains("150 m"))
    }

    @Test
    fun vista3d_tileTagliatiDavantiAllaCamera() {
        // Review della 0.7.1, punto 14: i tile vicini che passano dietro la camera arrivano alla
        // prospettiva già tagliati sul suolo (niente vertici a w <= 0 per Skia)
        val (p, _) = render(scene("17"))
        val clipped = p.ops.filterIsInstance<RecordingNavPainter.ClippedImage>()
        assertTrue(clipped.isNotEmpty())
        assertTrue(clipped.all { it.xs.size in 3..5 })
        // In 2D niente taglio
        val (p2, _) = render(scene("23"))
        assertTrue(p2.ops.none { it is RecordingNavPainter.ClippedImage })
    }

    @Test
    fun semipiano_tagliaIlQuadrato() {
        val cut = HalfPlane(1f, 0f, 5f)               // x <= 5
        val xs = FloatArray(8)
        val ys = FloatArray(8)
        assertTrue(cut.containsSquare(0f, 0f, 4f, 4f))
        assertFalse(cut.containsSquare(0f, 0f, 10f, 10f))
        val n = cut.clipSquare(0f, 0f, 10f, 10f, xs, ys)
        assertEquals(4, n)
        for (i in 0 until n) assertTrue(xs[i] <= 5f + 1e-4f)
        assertEquals(5f, xs.take(n).maxOrNull()!!, 1e-4f)
        // Tutto fuori: niente
        assertEquals(0, cut.clipSquare(6f, 0f, 10f, 10f, xs, ys))
        // Taglio in diagonale: un angolo via, cinque vertici
        val diag = HalfPlane(1f, 1f, 15f)             // x + y <= 15
        assertEquals(5, diag.clipSquare(0f, 0f, 10f, 10f, xs, ys))
        for (i in 0 until 5) assertTrue(xs[i] + ys[i] <= 15f + 1e-4f)
    }

    @Test
    fun vista3d_lontanoUnLivelloInMeno() {
        val (p, c) = render(scene("17"))
        val z = c.tileZ!!
        // I tile del livello sotto sono disegnati il doppio (stesso composer, tile di 512 px)
        val sizes = p.ops.filterIsInstance<RecordingNavPainter.Image>().map { Math.round(it.size) }.toSet()
        assertTrue(sizes.any { it >= 1024 })
        assertTrue(sizes.any { it in 512..520 })
        assertTrue(z > 0)
    }

    @Test
    fun vista2d_conGuadagno_senzaProspettiva() {
        val (p, _) = render(scene("23"))
        assertTrue(p.ops.none { it is RecordingNavPainter.Concat })
        val images = p.ops.filterIsInstance<RecordingNavPainter.Image>()
        assertTrue(images.isNotEmpty() && images.all { !it.perspective && it.gain == NavMapStyle.DEFAULT_GAIN })
    }

    @Test
    fun percorsoPiuLargoDelBordo_eDelleStrade() {
        assertTrue(NavMapComposer.ROUTE_EDGE_W > NavMapComposer.ROUTE_W)
        assertTrue(NavMapComposer.ROUTE_W >= 14f)
    }

    @Test
    fun sottoVentiMetri_ora() {
        val (p, c) = render(scene("22"))
        assertTrue(p.texts().any { it.text == NavMapComposer.NOW_TEXT })
        assertTrue(c.textKey.contains("|Ora|"))
    }

    @Test
    fun guadagno_ordineDiLuminosita() {
        // Colori di Map Tiles (NavMapTilesClient.STYLES) per il guadagno predefinito
        fun lum(rgb: Int, gain: Float) = minOf(255f, (rgb and 0xff) * gain)
        val local = lum(0x40, NavMapStyle.DEFAULT_GAIN)
        val arterial = lum(0x5a, NavMapStyle.DEFAULT_GAIN)
        val highway = lum(0x73, NavMapStyle.DEFAULT_GAIN)
        assertTrue(local < arterial && arterial < highway)
        assertTrue(highway < 255f)
        assertTrue(local >= 120f)
    }

    /** Sfumatura nera sopra le strade: i gradienti disegnati prima del percorso. */
    private fun fadeGradients(p: RecordingNavPainter): List<RecordingNavPainter.Gradient> {
        val firstRoute = p.ops.indexOfFirst { it is RecordingNavPainter.Line }
        return p.ops.take(if (firstRoute < 0) p.ops.size else firstRoute).filterIsInstance<RecordingNavPainter.Gradient>()
    }

    private fun alpha(color: Int): Int = (color ushr 24) and 0xff

    // --- Vista 3D alleggerita (sezione 9.8) ---

    @Test
    fun vista3dLeggera_treLivelliPerDistanza_lontanoSfocatoEPiuScuro() {
        val (p, c) = render(scene("26"))
        val z = c.tileZ!!
        // Tile interi e tagliati (quelli che attraversano il taglio dietro la camera): misura,
        // risoluzione, guadagno
        data class T(val size: Int, val detail: Int, val gain: Float)
        val tiles = p.ops.filterIsInstance<RecordingNavPainter.Image>().map { T(Math.round(it.size), it.detail, it.gain) } +
            p.ops.filterIsInstance<RecordingNavPainter.ClippedImage>().map { T(Math.round(it.size), it.detail, it.gain) }
        // Livello della vista (512 px) a piena risoluzione e col guadagno delle strade
        val near = tiles.filter { it.size in 512..520 }
        assertTrue(near.isNotEmpty() && near.all { it.detail == 1 && it.gain == NavMapStyle.DEFAULT_GAIN })
        // Uno e due livelli in meno (1024 e 2048 px), a metà risoluzione, più scuri via via
        val mid = tiles.filter { it.size in 1024..1030 }
        val far = tiles.filter { it.size >= 2048 }
        assertTrue(mid.isNotEmpty() && mid.all { it.detail == NavMapComposer.MID_DETAIL && it.gain < NavMapStyle.DEFAULT_GAIN })
        assertTrue(far.isNotEmpty() && far.all { it.detail == NavMapComposer.FAR_DETAIL && it.gain < mid.first().gain && it.gain >= NavMapComposer.MIN_FAR_GAIN })
        assertTrue(z >= 2)
        // Ogni fascia ritagliata sulle sue righe dello schermo, dal lontano al vicino, che si
        // toccano (1 px di sovrapposizione: niente fessure)
        val proj = GroundProjection.forMap(NavMapComposer.BAND_H, NavMapComposer.mapBottom(NavFrameMode.FULL_BUTTON), NavMapComposer.W.toFloat())
        val rows = p.ops.filterIsInstance<RecordingNavPainter.ClipRect>().filter { !it.perspective && it.left == 0f }
        val midY = proj.screenY(-GroundProjection.NEAR_D0 * proj.d0)
        val farY = proj.screenY(-GroundProjection.FAR_D0 * proj.d0)
        assertTrue(rows.any { Math.abs(it.bottom - farY) < 0.01f })
        assertTrue(rows.any { Math.abs(it.top - (farY - 1f)) < 0.01f && Math.abs(it.bottom - midY) < 0.01f })
        assertTrue(rows.any { Math.abs(it.top - (midY - 1f)) < 0.01f })
        // Il vicino resta: la fascia piena arriva almeno a 0,2 d0 davanti alla posizione
        assertTrue(GroundProjection.NEAR_D0 >= 0.2f)
    }

    @Test
    fun vista3dLeggera_laManovraNonFinisceNelNero() {
        // Review della 9.8: la piena porta la manovra a circa 0,8-1 d0 davanti (rotonda di
        // Cadorna nelle scene 18, 19 e 22); lì la sfumatura deve lasciare almeno il 40% della
        // luminosità, e a 0,6 d0 deve essere finita
        val (p, _) = render(scene("18"))
        val proj = GroundProjection.forMap(NavMapComposer.BAND_H, NavMapComposer.mapBottom(NavFrameMode.FULL_BUTTON), NavMapComposer.W.toFloat())
        val fade = fadeGradients(p)
        fun opacity(y: Float): Float {
            if (y < fade.first().top) return 1f
            val g = fade.firstOrNull { y >= it.top && y <= it.bottom } ?: return 0f
            val t = (y - g.top) / (g.bottom - g.top)
            return (alpha(g.topColor) * (1 - t) + alpha(g.bottomColor) * t) / 255f
        }
        assertTrue(opacity(proj.screenY(-1.0f * proj.d0)) <= 0.6f)
        assertEquals(0f, opacity(proj.screenY(-0.6f * proj.d0)), 0.001f)
        // Il nero pieno comincia oltre 1,2 d0
        assertTrue(fade.first().top < proj.screenY(-1.2f * proj.d0))
    }

    @Test
    fun vista3dLeggera_percorsoEFrecciaSopraLaSfumatura() {
        // Percorso e freccia di manovra dopo la sfumatura delle strade: restano pieni
        val (p, _) = render(scene("17"))
        val firstLine = p.ops.indexOfFirst { it is RecordingNavPainter.Line }
        val firstRoute = p.ops.indexOfFirst { it is RecordingNavPainter.Line && it.color == NavMapComposer.ROUTE }
        val arrow = p.ops.indexOfFirst { it is RecordingNavPainter.Line && it.color == NavMapComposer.WHITE }
        val lastFade = p.ops.subList(0, firstLine).indexOfLast { it is RecordingNavPainter.Gradient }
        assertEquals(NavMapComposer.FADE_STEPS, fadeGradients(p).size)
        assertTrue(lastFade in 0 until firstLine)
        assertTrue(firstRoute > firstLine)
        assertTrue(arrow > firstRoute)
        // Dopo il percorso un'unica sfumatura corta sulla sua punta, all'orizzonte
        val after = p.ops.drop(firstRoute).filterIsInstance<RecordingNavPainter.Gradient>()
        assertEquals(1, after.size)
        assertTrue(after.single().bottom - after.single().top <= NavMapComposer.ROUTE_HORIZON_FADE_PX + 1f)
        // Nero pieno sopra la sfumatura, e i tile non vanno oltre (né si scaricano)
        val fade = fadeGradients(p)
        assertTrue(p.ops.filterIsInstance<RecordingNavPainter.Rect>().any { it.bottom == fade.first().top && it.color == NavMapComposer.BLACK })
    }

    @Test
    fun vista2d_unaFasciaSola_senzaSfumatura() {
        val (p, _) = render(scene("23"))
        val images = p.ops.filterIsInstance<RecordingNavPainter.Image>()
        assertTrue(images.isNotEmpty() && images.all { it.detail == 1 && Math.round(it.size) in 512..520 })
        assertTrue(p.ops.none { it is RecordingNavPainter.Gradient })
    }

    // --- Mappa piccola nei tratti dritti (15/12) ---

    @Test
    fun banda_primi300px_bandaInAltoMappaERigaInBasso() {
        val s = scene("25")
        assertEquals(NavFrameMode.BAND_BUTTON, s.mode)
        val (p, c) = render(s)
        assertNotNull(c.view)
        assertEquals(0, c.tilesMissing)
        val bottom = NavMapComposer.mapBottom(NavFrameMode.BAND_BUTTON)
        assertEquals(264f, bottom, 0.01f)
        assertEquals(bottom, NavMapComposer.mapBottom(NavFrameMode.BAND), 0.01f)
        // 3D con la proiezione della striscia
        assertTrue(p.ops.any { it is RecordingNavPainter.Concat })
        assertTrue(p.lines(NavMapComposer.ROUTE).isNotEmpty())
        val proj = GroundProjection.forBand(NavMapComposer.BAND_H, bottom, NavMapComposer.W.toFloat())
        val marker = p.ops.filterIsInstance<RecordingNavPainter.Polygon>().last { it.xs.size == 4 && it.xs[0] == NavMapComposer.ANCHOR_X }
        assertEquals(proj.anchorY, marker.ys.maxOrNull()!! - 13f * NavMapComposer.FLAT_ARROW, 1f)
        // Freccia della posizione tutta nella striscia, sopra la riga in basso
        assertTrue(marker.ys.all { it > NavMapComposer.BAND_H && it < bottom })
        // Orizzonte sopra la striscia: il suolo arriva in cima (niente cielo nero), sfumatura dalla
        // cima che lascia piena la parte intorno alla posizione
        assertTrue(proj.horizonY < NavMapComposer.BAND_H)
        val fade = fadeGradients(p)
        assertEquals(NavMapComposer.BAND_H, fade.first().top, 0.01f)
        assertTrue(fade.last().bottom < proj.anchorY - 10f)
        // Testi: banda in alto, riga in basso con logo, attribuzione leggibile e arrivo
        val texts = p.texts()
        for (t in texts) assertTrue(t.text, t.y <= 300f)
        assertTrue(texts.any { it.text == "1,2 km" })
        assertTrue(texts.any { it.text == "Corso Magenta" })
        val logo = texts.single { it.text == "Google Maps" }
        val attr = texts.single { it.text == "Dati mappa ©2026 Google" }
        val arrival = texts.single { it.text == "17:49 · 2,4 km" }
        assertEquals(NavMapComposer.ATTRIBUTION_PX, attr.size, 0.01f)
        assertEquals(NavMapComposer.LIGHT, attr.color)
        for (t in listOf(logo, attr, arrival)) assertTrue(t.text, t.y > bottom && t.y < 300f)
        assertTrue(attr.x > logo.x)
        // Riga in basso opaca
        assertTrue(p.ops.filterIsInstance<RecordingNavPainter.Rect>().any { it.top == bottom && it.bottom == 300f && it.color == NavMapComposer.BLACK })
        assertTrue(c.textKey.startsWith("BAND"))
    }

    @Test
    fun banda_stessaBandaInAltoDellaPiena() {
        // Il cambio di misura non sposta freccia, distanza e via: cambia solo la mappa sotto
        val band = scene("27")
        val full = scene("17")
        assertEquals(NavFrameMode.BAND_BUTTON, band.mode)
        fun header(p: RecordingNavPainter) = p.texts().filter { it.y <= NavMapComposer.BAND_H }
        val (pb, _) = render(band)
        val (pf, _) = render(full)
        assertEquals(header(pf), header(pb))
        assertTrue(header(pb).any { it.text == "poi" })
    }

    @Test
    fun banda_senzaCorsie() {
        // Le corsie coprirebbero metà della striscia: tornano con la mappa piena vicino alla svolta
        val (p, c) = render(scene("30"))
        assertFalse(c.textKey, c.textKey.contains("|l"))
        assertTrue(p.ops.filterIsInstance<RecordingNavPainter.Rect>().none { it.top == NavMapComposer.BAND_H && it.bottom == NavMapComposer.LANES_BOTTOM })
        val (_, cf) = render(scene("30").copy(mode = NavFrameMode.FULL_BUTTON))
        assertTrue(cf.textKey.contains("|l"))
    }

    @Test
    fun banda_2d_posizioneNellaStriscia() {
        val (p, c) = render(scene("32"))
        assertNotNull(c.view)
        assertTrue(p.ops.none { it is RecordingNavPainter.Concat })
        val marker = p.ops.filterIsInstance<RecordingNavPainter.Polygon>().last { it.xs.size == 4 && it.xs[0] == NavMapComposer.ANCHOR_X }
        assertTrue(marker.ys.all { it > NavMapComposer.BAND_H && it < NavMapComposer.mapBottom(NavFrameMode.BAND_BUTTON) })
    }

    @Test
    fun banda_gpsDeboleEAttribuzioneLunga_dueRighe() {
        // Review di e1b17576, punto 6: l'attribuzione non si taglia più che nella piena né sparisce
        val long = "Dati mappa ©2026 Google, Immagini ©2026 Airbus, Maxar Technologies"
        val (p, c) = render(scene("31"), attribution = long)
        assertTrue(c.textKey.contains("|s:GPS debole"))
        val attr = p.texts().single { it.color == NavMapComposer.LIGHT && it.size == NavMapComposer.ATTRIBUTION_PX && it.y > 240f }
        // Su una riga sua, a sinistra, larga quanto nella piena (576 px)
        assertEquals(12f, attr.x, 0.01f)
        assertTrue(attr.text.isNotEmpty())
        assertTrue(attr.text.length * 0.55f * attr.size <= 576f)
        assertTrue(long.startsWith(attr.text.removeSuffix("…")))
        val logo = p.texts().single { it.text == "Google Maps" }
        val arrival = p.texts().single { it.text == "17:49 · 2,4 km" }
        assertTrue(attr.y > logo.y && attr.y > arrival.y && attr.y < 300f)
        // La striscia cede 18 px alla seconda riga
        val bottom = 300f - NavMapComposer.BOTTOM_LINE2_H
        assertTrue(p.ops.filterIsInstance<RecordingNavPainter.Rect>().any { it.top == bottom && it.bottom == 300f && it.color == NavMapComposer.BLACK })
        assertTrue(logo.y > bottom)
    }

    @Test
    fun banda_attribuzioneMedia_arrivoSoloOra() {
        // Non ci sta con "17:49 · 2,4 km" ma sì con l'ora sola: una riga, attribuzione intera
        val medium = "Dati mappa ©2026 Google, Inegi"
        val (p, _) = render(scene("25"), attribution = medium)
        val attr = p.texts().single { it.color == NavMapComposer.LIGHT && it.size == NavMapComposer.ATTRIBUTION_PX && it.y > 264f }
        assertEquals(medium, attr.text)
        assertTrue(p.texts().any { it.text == "17:49" })
        assertFalse(p.texts().any { it.text == "17:49 · 2,4 km" })
        val logo = p.texts().single { it.text == "Google Maps" }
        assertEquals(logo.y, attr.y, 0.01f)
    }

    @Test
    fun banda_nienteSottoI300px() {
        // Stessa bitmap della piena (600x520 col tasto), il disegno nei primi 300 px e nero sotto
        for (name in listOf("25", "27", "28", "29", "30", "31", "32")) {
            val s = scene(name)
            assertTrue(s.mode.small)
            assertEquals(520, s.mode.height)
            assertEquals(300, s.mode.contentHeight)
            val (p, _) = render(s)
            assertTrue(name, p.texts().all { it.y <= 300f })
            assertTrue(name, p.ops.filterIsInstance<RecordingNavPainter.Rect>().all { it.bottom <= 300f })
        }
    }

    @Test
    fun banda_fotogrammiDiTesto_comeLaStriscia() {
        val s = NavSampleScenes.Scene("x", NavState.Arrived("Castello Sforzesco", NavSampleScenes.NOW_MS), null, NavFrameMode.BAND)
        val (p, _) = render(s)
        assertTrue(p.texts().all { it.y <= NavMapComposer.BAND_H })
        assertTrue(p.texts().any { it.text == "Sei arrivato" })
    }

    @Test
    fun modiDellaLente_stessaMisuraFraPiccolaEPiena() {
        assertEquals(NavFrameMode.BAND_BUTTON, NavFrameMode.lens(small = true, button = true))
        assertEquals(NavFrameMode.BAND, NavFrameMode.lens(small = true, button = false))
        assertEquals(NavFrameMode.FULL_BUTTON, NavFrameMode.lens(small = false, button = true))
        assertEquals(NavFrameMode.FULL, NavFrameMode.lens(small = false, button = false))
        assertEquals(NavFrameMode.FULL_BUTTON.height, NavFrameMode.BAND_BUTTON.height)
        assertEquals(NavFrameMode.FULL.height, NavFrameMode.BAND.height)
        assertFalse(NavFrameMode.FULL.small || NavFrameMode.FULL_BUTTON.small || NavFrameMode.STRIP.small)
    }
}
