package com.jarvis.voice.mobile.glasses.nav

import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/*
 * Composizione dei fotogrammi della lente (DESIGN-navigazione.md, 1.3 e 1.4), indipendente da
 * Android: disegna su un [NavPainter], legge i tile da una funzione. Gira sul Canvas in
 * NavMapRenderer e su Graphics2D nel generatore di anteprime dei test.
 *
 * FULL 600x600:
 *   0-150    banda in alto: freccia 120 px, distanza arrotondata, via, terza riga (stato o "poi")
 *   150-200  corsie, se l'SDK le dà (sopra la mappa)
 *   150-536  mappa ruotata nella direzione di marcia, posizione fissa al 70% dell'altezza (y 420)
 *   536-600  banda in basso: "Google Maps", arrivo e km, attribuzione, sempre dritti
 * FULL_BUTTON 600x520: come FULL con la mappa più bassa di 80 px, per il tasto "Nascondi" sotto
 *   l'immagine (la colonna resta nei 600 px della lente); posizione fissa 116 px sopra la banda.
 * BAND 600x600 e BAND_BUTTON 600x520: la mappa piccola dei tratti dritti (decisione di Marco del
 *   15/12, come la mappa nativa di Meta), tutta nei primi 300 px, nero sotto (stessa bitmap della
 *   piena: il tasto non si sposta). La stessa banda in alto 0-150 (non si sposta quando la mappa si
 *   allarga), mappa 150-264 (3D con la sua proiezione, [GroundProjection.forBand]), riga in basso
 *   264-300 con "Google Maps", attribuzione e arrivo. Se l'attribuzione non ci sta l'arrivo perde i
 *   km, poi la riga diventa due (mappa 150-246): l'attribuzione non si taglia mai più della piena.
 *   Niente corsie (coprirebbero metà della striscia: tornano con la mappa piena vicino alla
 *   manovra).
 * STRIP 600x150: solo la banda in alto (sopra la live).
 *
 * Il nero è trasparente sul display additivo: fondo nero pieno, bande nere opache sopra la mappa.
 *
 * Vista 3D ([NavMapStyle.view3d], predefinita sulla lente dalla 0.7.1): la mappa inclinata come la
 * vista di guida di Google Maps ([GroundProjection]), posizione all'80% dell'area della mappa,
 * orizzonte nero sfumato in alto. Bande, posizione e testi restano dritti. Strade più bianche con
 * [NavMapStyle.roadGain] (P1 del 15/12: "strade più bianche per il contrasto"). Alleggerita dalla
 * sezione 9.8 (pesa quanto la 2D): suolo in tre fasce di livello (vicino quello della vista, poi
 * uno e due in meno, a metà risoluzione e più scuri), sfumatura nera forte sulle strade lontane
 * ma SOTTO percorso e freccia di manovra, che restano pieni.
 */

/**
 * Stile della mappa: [view3d] = vista inclinata, [roadGain] = guadagno di luminosità dei tile (1 =
 * colori di Map Tiles, cioè strade al 25, 35 e 45%; 2,2 = 55, 78 e 99%).
 */
data class NavMapStyle(val view3d: Boolean = false, val roadGain: Float = 1f) {
    companion object {
        const val DEFAULT_GAIN = 2.2f
        const val MIN_GAIN = 1.0f
        const val MAX_GAIN = 2.6f
    }
}

/** Vista della mappa di un fotogramma: centro nel mondo normalizzato, rotazione, zoom di vista. */
data class NavMapView(val center: PxPoint, val rotationDeg: Double, val viewZoom: Double) {
    override fun toString(): String = "NavMapView(rotation=$rotationDeg, zoom=$viewZoom)"
}

/** Esito della composizione, per [NavFrameInfo] e per la richiesta dell'attribuzione. */
data class NavComposition(
    val textKey: String,
    val view: NavMapView?,
    val moving: Boolean,
    val tilesMissing: Int,
    val tileZ: Int?,
    val bounds: GeoBounds?,
)

class NavMapComposer<I>(
    private val tileSize: Int,
    private val tile: (TileKey) -> I?,
    private val zone: TimeZone = TimeZone.getDefault(),
    /**
     * Tile già in cache senza scaricare niente (né contare richieste): per coprire un tile che
     * manca con il padre o i figli, invece di lasciarlo nero (cambio di livello a cache fredda).
     */
    private val peek: (TileKey) -> I? = { null },
) {

    private val zoom = NavMapZoom()
    private var lastBearing: Double? = null

    // Percorso già proiettato nel mondo normalizzato, ricalcolato solo quando cambia
    /** Poligono di un tile tagliato sul suolo (vista 3D), riusato. */
    private val clipX = FloatArray(8)
    private val clipY = FloatArray(8)
    private var routeRef: NavRoute? = null
    private var remX = DoubleArray(0)
    private var remY = DoubleArray(0)
    private var travX = DoubleArray(0)
    private var travY = DoubleArray(0)

    // Buffer per le linee, riusati
    private var xs = FloatArray(512)
    private var ys = FloatArray(512)

    /** Dimentica zoom, direzione e percorso (fine navigazione). */
    fun reset() {
        zoom.reset()
        lastBearing = null
        routeRef = null
    }

    /**
     * Disegna [state] in [mode] su [p] (già della misura del modo). [attribution] = testo di
     * `viewport` per la banda in basso.
     */
    fun compose(
        p: NavPainter<I>,
        state: NavState,
        fix: NavFix?,
        mode: NavFrameMode,
        nowMs: Long,
        attribution: String,
        style: NavMapStyle = NavMapStyle(),
    ): NavComposition {
        p.clear(BLACK)
        val key = StringBuilder(mode.name)
        return try {
            composeState(p, state, fix, mode, nowMs, attribution, style, key)
        } catch (e: RuntimeException) {
            // Disegno interrotto a metà: niente ritagli né trasformazioni lasciati al Canvas riusato
            p.restoreAll()
            throw e
        }
    }

    private fun composeState(
        p: NavPainter<I>,
        state: NavState,
        fix: NavFix?,
        mode: NavFrameMode,
        nowMs: Long,
        attribution: String,
        style: NavMapStyle,
        key: StringBuilder,
    ): NavComposition {
        return when (state) {
            is NavState.Guiding -> guiding(p, state, fix, mode, nowMs, attribution, key, style)
            is NavState.Routing -> {
                textFrame(p, mode, "Calcolo il percorso", state.destinationLabel, null, key)
                NavComposition(key.toString(), null, false, 0, null, null)
            }
            is NavState.Arrived -> {
                textFrame(p, mode, "Sei arrivato", state.destinationLabel, ManeuverGlyphs.shape(NavManeuver.DESTINATION), key)
                NavComposition(key.toString(), null, false, 0, null, null)
            }
            is NavState.Error -> {
                textFrame(p, mode, state.message, "", null, key, titleSize = 36f, titleLines = 5)
                NavComposition(key.toString(), null, false, 0, null, null)
            }
            NavState.Idle -> {
                reset()
                NavComposition(key.toString(), null, false, 0, null, null)
            }
        }
    }

    // --- Guida ------------------------------------------------------------------------------

    private fun guiding(
        p: NavPainter<I>, g: NavState.Guiding, fix: NavFix?, mode: NavFrameMode, nowMs: Long,
        attribution: String, key: StringBuilder, style: NavMapStyle,
    ): NavComposition {
        val freshFix = fix?.takeIf { nowMs - it.atMs <= FIX_MAX_AGE_MS }
        val weak = freshFix == null || (freshFix.accuracyM ?: 0f) > WEAK_ACCURACY_M
        val speed = freshFix?.speedMps
        val moving = (speed ?: 0f) > MOVING_MPS
        var map: MapResult? = null
        if (mode != NavFrameMode.STRIP) {
            val small = mode.small
            val lanes = if (small) emptyList() else g.step?.lanes.orEmpty()
            val mapTop = if (lanes.isNotEmpty()) LANES_BOTTOM else BAND_H
            // Mappa piccola: la riga in basso decide prima quanto resta alla striscia
            val line = if (small) bottomLine(p, g, attribution) else null
            val bottom = if (line != null) mode.contentHeight - line.height else mapBottom(mode)
            map = drawMap(p, g, fix, speed, weak, nowMs, mapTop, bottom, style, small)
            if (map == null) key.append("|nomap")
            if (lanes.isNotEmpty()) drawLanes(p, lanes, key)
            if (line != null) drawBottomLine(p, line, key, bottom, mode.contentHeight.toFloat())
            else drawBottomBand(p, g, attribution, key, bottom, mode.height.toFloat())
        }
        drawTopBand(p, g, weak, key)
        return NavComposition(
            textKey = key.toString(),
            view = map?.view,
            // "In movimento" serve alla cadenza per rimandare la mappa che scorre: senza mappa
            // (striscia, nessuna posizione) rimandare la stessa banda ogni 3 s non mostra niente
            moving = moving && map != null,
            tilesMissing = map?.missing ?: 0,
            tileZ = map?.z,
            bounds = map?.bounds,
        )
    }

    private class MapResult(val view: NavMapView, val missing: Int, val z: Int, val bounds: GeoBounds)

    /**
     * Fascia di tile del livello [z] ritagliata sulle righe [top]..[bottom] dello schermo, col
     * guadagno [gain]; [children] = un tile mancante si copre anche coi figli in cache.
     */
    private class TileBand(
        val z: Int, val keys: List<TileKey>, val top: Float, val bottom: Float, val gain: Float,
        val children: Boolean = false, val detail: Int = 1,
    )

    private fun drawMap(
        p: NavPainter<I>, g: NavState.Guiding, fix: NavFix?, speed: Float?, weak: Boolean,
        nowMs: Long, top: Float, bottom: Float, style: NavMapStyle, small: Boolean = false,
    ): MapResult? {
        val route = g.route
        val remaining = route?.remaining.orEmpty()
        val here = fix?.point ?: remaining.firstOrNull() ?: return null
        val located = if (remaining.size >= 2) TileMath.locate(remaining, here) else null

        // Direzione: quella del fix agganciato; sotto 1 m/s si tiene l'ultima valida (a piedi
        // fermi la mappa non gira a caso); senza nessuna, quella del percorso
        val b = fix?.bearingDeg
        if (b != null && (speed == null || speed >= MOVING_MPS)) lastBearing = b.toDouble()
        if (lastBearing == null && located != null) {
            val (i, _) = located
            lastBearing = TileMath.bearingDeg(remaining[i], remaining[i + 1])
        }
        val bearing = lastBearing ?: 0.0

        val viewZoom = zoom.update(nowMs, speed, g.distanceToStepM, g.travelMode)
        val level = TileMath.tileLevel(viewZoom, tileSize)
        val worldPx = TileMath.worldSizePx(level.z, tileSize)
        val scale = level.scale.toFloat()
        val c = TileMath.world(here)
        // 3D: proiezione sull'area intera della mappa (le corsie la coprono in alto senza spostarla)
        // Mappa piccola: proiezione sua (la striscia è bassa) e in 2D posizione in basso nella striscia
        val proj = when {
            !style.view3d -> null
            small -> GroundProjection.forBand(BAND_H, bottom, W.toFloat())
            else -> GroundProjection.forMap(BAND_H, bottom, W.toFloat())
        }
        val anchorY = proj?.anchorY ?: if (small) BAND_H + BAND_ANCHOR_2D * (bottom - BAND_H) else bottom - (MAP_BOTTOM - ANCHOR_Y)
        val anchor = PxPoint(ANCHOR_X.toDouble(), anchorY.toDouble())
        val rot = -bearing
        val pxPerWorld = worldPx * level.scale

        // 3D: righe della sfumatura nera sopra le strade (nero pieno fino a fadeStart)
        val mapH = bottom - BAND_H
        val fadeStart = maxOf(top, BAND_H + (if (small) GroundProjection.BAND_FADE_START else GroundProjection.FADE_START) * mapH)
        val fadeEnd = BAND_H + (if (small) GroundProjection.BAND_FADE_END else GroundProjection.FADE_END) * mapH

        // Tile: il rettangolo dello schermo (2D) o il trapezio del suolo (3D: tre fasce, ognuna col
        // suo livello: vicino quello della vista, poi uno e due in meno)
        val bands = ArrayList<TileBand>(3)
        val bounds: GeoBounds
        // Suolo visibile: dalla riga in fondo (un po' dietro la posizione) fino al nero pieno della sfumatura
        var cutGy = Float.NaN
        var farGy = Float.NaN
        if (proj == null) {
            bands += TileBand(
                level.z,
                TileMath.coveringTiles(level.z, c, anchor, rot, pxPerWorld, 0.0, top.toDouble(), W.toDouble(), bottom.toDouble()),
                top, bottom, style.roadGain, children = true,
            )
            bounds = TileMath.screenBounds(c, anchor, rot, pxPerWorld, 0.0, top.toDouble(), W.toDouble(), bottom.toDouble())
        } else {
            val nearGy = proj.unproject(ANCHOR_X, bottom)?.y ?: 0.0
            val midGy = -(GroundProjection.NEAR_D0 * proj.d0).toDouble()
            val far2Gy = -(GroundProjection.FAR_D0 * proj.d0).toDouble()
            // I tile finiscono dove comincia il nero pieno della sfumatura (oltre non si vedono)
            val fadeGy = proj.unproject(ANCHOR_X, fadeStart + 1f)?.y ?: Double.NEGATIVE_INFINITY
            farGy = maxOf(-(GroundProjection.MAX_AHEAD_D0 * proj.d0), fadeGy.toFloat())
            cutGy = (nearGy + CUT_MARGIN_PX).toFloat()
            fun toWorld(q: List<PxPoint>) = q.map { TileMath.screenToWorld(it.x + anchor.x, it.y + anchor.y, c, anchor, rot, pxPerWorld) }
            val nearQ = toWorld(proj.groundBand(0f, W.toFloat(), nearGy, midGy))
            val midQ = toWorld(proj.groundBand(0f, W.toFloat(), midGy, far2Gy))
            val farQ = toWorld(proj.groundBand(0f, W.toFloat(), far2Gy, farGy.toDouble()))
            // Righe dello schermo dei confini (il suolo a gy fissa è una riga): ogni fascia
            // ritagliata sulle sue righe, 1 px sotto la fascia più lontana (niente fessure)
            val midY = proj.screenY(midGy.toFloat())
            val far2Y = proj.screenY(far2Gy.toFloat())
            val farY = proj.screenY(farGy)
            val zMid = maxOf(0, level.z - 1)
            val zFar = maxOf(0, level.z - 2)
            val gain = style.roadGain
            bands += TileBand(zFar, TileMath.coveringTilesQuad(zFar, farQ, c), maxOf(top, farY - 1f), far2Y, gain * FAR_GAIN, detail = FAR_DETAIL)
            bands += TileBand(zMid, TileMath.coveringTilesQuad(zMid, midQ, c), maxOf(top, far2Y - 1f), midY, gain * MID_GAIN, detail = MID_DETAIL)
            bands += TileBand(level.z, TileMath.coveringTilesQuad(level.z, nearQ, c), maxOf(top, midY - 1f), bottom, gain, children = true)
            bounds = TileMath.boundsOf(listOf(nearQ[0], nearQ[1], farQ[2], farQ[3]))
        }

        val cx = c.x * worldPx
        val cy = c.y * worldPx
        // Mezzo pixel di sovrapposizione: niente fessure fra i tile scalati
        val overlap = 0.75f / scale
        // 3D: niente geometria dietro la camera (taglio sul suolo, in unità locali), né per il
        // percorso né per i tile
        val cut = if (proj != null) HalfPlane.groundCut(rot, scale, cutGy) else null

        /** Ritaglio sulle righe [clipTop]..[clipBottom], poi la trasformazione della mappa. */
        fun begin(clipTop: Float, clipBottom: Float) {
            p.save()
            p.clipRect(0f, clipTop, W.toFloat(), clipBottom)
            if (proj != null) {
                p.concat(proj.matrix)
                // Solo il suolo davanti alla camera (niente dietro il fondo dello schermo né oltre i tile)
                p.clipRect(-CLIP_WIDE, farGy - CUT_MARGIN_PX, CLIP_WIDE, cutGy)
            } else {
                p.translate(ANCHOR_X, anchorY)
            }
            p.rotate(rot.toFloat())
            p.scale(scale)
        }

        // Dal lontano al vicino: più lontano meno dettaglio (un livello in meno = tile ingranditi,
        // cioè la mappa già rimpicciolita prima della prospettiva) e più scuro. Il JPEG paga il
        // dettaglio fine e il contrasto, che lontano non si leggono comunque.
        var missing = 0
        for (b in bands) {
            if (b.keys.isEmpty() || b.bottom <= b.top) continue
            begin(b.top, b.bottom)
            p.imageGain(if (proj == null) b.gain else maxOf(MIN_FAR_GAIN, b.gain))
            p.imageDetail(b.detail)
            missing += drawTiles(p, b.keys, level.z, worldPx, cx, cy, overlap, children = b.children, cut = cut)
            p.restore()
        }
        p.imageGain(1f)
        p.imageDetail(1)

        if (proj != null) {
            // Strade lontane sfumate nel nero SOTTO il percorso: nero pieno fino a FADE_START (i
            // tile finiscono lì), poi la luminosità risale come t^FADE_POWER (piccola:
            // t^BAND_FADE_POWER) fino a FADE_END
            // (lontano quasi spento, vicino quasi pieno). Il lontano rumoroso sparisce, il bordo
            // dei tile non si vede e il JPEG pesa meno; percorso e freccia di manovra, disegnati
            // dopo, restano pieni
            if (fadeStart > top) p.rect(0f, top, W.toFloat(), fadeStart, BLACK)
            fadeToBlack(p, fadeStart, fadeEnd, if (small) GroundProjection.BAND_FADE_POWER else GroundProjection.FADE_POWER)
        }

        if (route != null) {
            begin(top, bottom)
            projectRoute(route)
            // Raggio utile in unità locali: dall'ancora all'angolo più lontano della mappa (3D: fin dove arrivano i tile)
            val reach = if (proj != null) GroundProjection.MAX_AHEAD_D0 * proj.d0 * 1.1 else hypot(ANCHOR_X.toDouble(), (ANCHOR_Y - top).toDouble()) * 1.3
            val radius = (reach / level.scale).toFloat()
            drawLine(p, travX, travY, c, worldPx, radius, 1.5f / scale, TRAVELED_W / scale, TRAVELED, cut = cut)
            // Il rimanente si taglia alla posizione di questo fotogramma: il taglio del motore è di
            // qualche secondo fa e lascerebbe una coda ciano dietro la freccia
            val head = located?.let { (i, off) -> TileMath.pointAlong(remaining, i, off)?.first?.let { i + 1 to it } }
            val start = head?.first ?: 0
            val hx = head?.second?.let { TileMath.worldX(it.lng) } ?: Double.NaN
            val hy = head?.second?.let { TileMath.worldY(it.lat) } ?: Double.NaN
            drawLine(p, remX, remY, c, worldPx, radius, 1.5f / scale, ROUTE_EDGE_W / scale, BLACK, start, hx, hy, cut)
            drawLine(p, remX, remY, c, worldPx, radius, 1.5f / scale, ROUTE_W / scale, ROUTE, start, hx, hy, cut)
            if (located != null) drawManeuverOnRoute(p, g, remaining, located, c, worldPx, scale, speed, big = proj != null)
            p.restore()
            if (proj != null) {
                // Solo la punta del percorso sfuma all'orizzonte (niente taglio netto sul cielo né
                // pezzi oltre i tile, sul nero)
                val farY = maxOf(top, proj.screenY(farGy))
                if (farY > top) p.rect(0f, top, W.toFloat(), farY, BLACK)
                p.verticalGradient(0f, farY, W.toFloat(), farY + ROUTE_HORIZON_FADE_PX, BLACK, TRANSPARENT)
            }
        }
        drawPosition(p, fix != null && !weak, anchorY, flat = proj != null)
        return MapResult(NavMapView(c, rot, viewZoom), missing, level.z, bounds)
    }

    /**
     * Nero sopra le righe [top]..[bottom] con opacità 1 - t^[power] (t da 0 a 1 scendendo), in
     * [FADE_STEPS] tratti lineari: il NavPainter ha solo sfumature a due colori.
     */
    private fun fadeToBlack(p: NavPainter<I>, top: Float, bottom: Float, power: Float) {
        if (bottom <= top) return
        var y0 = top
        var a0 = 1f
        for (i in 1..FADE_STEPS) {
            val t = i.toFloat() / FADE_STEPS
            val y1 = top + (bottom - top) * t
            val a1 = 1f - Math.pow(t.toDouble(), power.toDouble()).toFloat()
            p.verticalGradient(0f, y0, W.toFloat(), y1, blackAlpha(a0), blackAlpha(a1))
            y0 = y1
            a0 = a1
        }
    }

    /**
     * Tile [keys] (livello [z] o uno sotto) in coordinate locali del livello [z]: centro del mondo a
     * ([cx], [cy]). Un tile mancante è coperto dal padre (e, con [children], dai figli) in cache.
     * Ritorna quanti mancavano.
     */
    private fun drawTiles(
        p: NavPainter<I>, keys: List<TileKey>, z: Int, worldPx: Double, cx: Double, cy: Double,
        overlap: Float, children: Boolean, cut: HalfPlane? = null,
    ): Int {
        var missing = 0
        for (k in keys) {
            val size = (tileSize.toLong() shl (z - k.z).coerceAtLeast(0)).toDouble()
            var dx = k.x.toDouble() * size - cx
            if (dx > worldPx / 2) dx -= worldPx else if (dx < -worldPx / 2) dx += worldPx
            val dy = k.y.toDouble() * size - cy
            val x0 = dx.toFloat() - overlap
            val y0 = dy.toFloat() - overlap
            val side = size.toFloat() + 2 * overlap
            // 3D: la parte del tile davanti al taglio; tutto dietro = niente (né scaricato)
            val clipped = cut != null && !cut.containsSquare(x0, y0, x0 + side, y0 + side)
            val n = if (clipped) cut.clipSquare(x0, y0, x0 + side, y0 + side, clipX, clipY) else 4
            if (n < 3) continue
            val img = tile(k)
            if (img == null) {
                // Conta come mancante (la cadenza rimanda il fotogramma quando arriva), ma intanto
                // il padre o i figli già in cache coprono il buco
                missing++
                drawStandIn(p, k, dx.toFloat(), dy.toFloat(), size.toFloat(), overlap, children, if (clipped) cut else null)
                continue
            }
            if (clipped) p.imageClipped(img, x0, y0, side, clipX, clipY, n)
            else p.image(img, x0, y0, side)
        }
        return missing
    }

    /**
     * Tile [k] mancante (lato [size] in unità locali) disegnato col padre (livello z-1, il quarto
     * giusto ingrandito) o, se manca anche quello e [children], con i figli (z+1) presenti. Solo
     * cache: [peek] non scarica niente. Con [cut] (vista 3D) solo la parte davanti al taglio.
     */
    private fun drawStandIn(
        p: NavPainter<I>, k: TileKey, dx: Float, dy: Float, size: Float, overlap: Float, children: Boolean,
        cut: HalfPlane? = null,
    ) {
        if (k.z > 0) {
            val parent = peek(TileKey(k.z - 1, k.x shr 1, k.y shr 1))
            if (parent != null) {
                val px = dx - (k.x and 1) * size
                val py = dy - (k.y and 1) * size
                if (cut != null) {
                    // Il riquadro del tile davanti al taglio (sempre un poligono: qui almeno in parte davanti)
                    val n = cut.clipSquare(dx - overlap, dy - overlap, dx + size + overlap, dy + size + overlap, clipX, clipY)
                    if (n >= 3) p.imageClipped(parent, px, py, 2 * size, clipX, clipY, n)
                    return
                }
                p.save()
                p.clipRect(dx - overlap, dy - overlap, dx + size + overlap, dy + size + overlap)
                p.image(parent, px, py, 2 * size)
                p.restore()
                return
            }
        }
        if (!children || k.z >= MAX_TILE_Z) return
        val half = size / 2f
        for (cy in 0..1) for (cx in 0..1) {
            val child = peek(TileKey(k.z + 1, 2 * k.x + cx, 2 * k.y + cy)) ?: continue
            val x0 = dx + cx * half - overlap
            val y0 = dy + cy * half - overlap
            val side = half + 2 * overlap
            if (cut != null && !cut.containsSquare(x0, y0, x0 + side, y0 + side)) {
                val n = cut.clipSquare(x0, y0, x0 + side, y0 + side, clipX, clipY)
                if (n >= 3) p.imageClipped(child, x0, y0, side, clipX, clipY, n)
                continue
            }
            p.image(child, x0, y0, side)
        }
    }

    private fun projectRoute(route: NavRoute) {
        if (route === routeRef) return
        routeRef = route
        remX = DoubleArray(route.remaining.size) { TileMath.worldX(route.remaining[it].lng) }
        remY = DoubleArray(route.remaining.size) { TileMath.worldY(route.remaining[it].lat) }
        travX = DoubleArray(route.traveled.size) { TileMath.worldX(route.traveled[it].lng) }
        travY = DoubleArray(route.traveled.size) { TileMath.worldY(route.traveled[it].lat) }
    }

    /**
     * Linea del mondo in coordinate locali (pixel del livello intorno al centro), solo i tratti
     * entro [radius], saltando i vertici più vicini di [minStep] al precedente. Con [headX] e
     * [headY] (mondo normalizzato) la linea parte da quel punto e poi dal vertice [start].
     */
    private fun drawLine(
        p: NavPainter<I>, lx: DoubleArray, ly: DoubleArray, c: PxPoint, worldPx: Double,
        radius: Float, minStep: Float, width: Float, color: Int,
        start: Int = 0, headX: Double = Double.NaN, headY: Double = Double.NaN,
        cut: HalfPlane? = null,
    ) {
        val hasHead = !headX.isNaN() && !headY.isNaN()
        val from = start.coerceIn(0, lx.size)
        val count = lx.size - from + (if (hasHead) 1 else 0)
        if (count < 2) return
        // In unità locali
        val px = FloatArray(count) { k -> ((if (hasHead) (if (k == 0) headX else lx[from + k - 1]) else lx[from + k]) - c.x).times(worldPx).toFloat() }
        val py = FloatArray(count) { k -> ((if (hasHead) (if (k == 0) headY else ly[from + k - 1]) else ly[from + k]) - c.y).times(worldPx).toFloat() }
        if (cut == null) {
            drawPiece(p, px, py, count, radius, minStep, width, color)
            return
        }
        // 3D: pezzi davanti alla camera, con il punto d'incrocio sul taglio
        val qx = FloatArray(count * 2)
        val qy = FloatArray(count * 2)
        var n = 0
        for (i in 0 until count) {
            val inNow = cut.inside(px[i], py[i])
            if (i > 0) {
                val inPrev = cut.inside(px[i - 1], py[i - 1])
                if (inPrev != inNow) {
                    val t = cut.crossing(px[i - 1], py[i - 1], px[i], py[i])
                    qx[n] = px[i - 1] + (px[i] - px[i - 1]) * t
                    qy[n] = py[i - 1] + (py[i] - py[i - 1]) * t
                    n++
                    if (!inNow) {
                        drawPiece(p, qx, qy, n, radius, minStep, width, color)
                        n = 0
                    }
                }
            }
            if (inNow) {
                qx[n] = px[i]
                qy[n] = py[i]
                n++
            }
        }
        if (n > 1) drawPiece(p, qx, qy, n, radius, minStep, width, color)
    }

    /** Linea in unità locali, solo i tratti entro [radius], saltando i vertici più vicini di [minStep]. */
    private fun drawPiece(
        p: NavPainter<I>, px: FloatArray, py: FloatArray, count: Int,
        radius: Float, minStep: Float, width: Float, color: Int,
    ) {
        if (count < 2) return
        ensure(count)
        var n = 0
        var prevIn = false
        for (i in 0 until count) {
            val x = px[i]
            val y = py[i]
            val inside = abs(x) <= radius && abs(y) <= radius
            val nextIn = i + 1 < count && abs(px[i + 1]) <= radius && abs(py[i + 1]) <= radius
            if (inside || prevIn || nextIn) {
                if (n > 0 && i < count - 1 && hypot(x - xs[n - 1], y - ys[n - 1]) < minStep) {
                    prevIn = inside
                    continue
                }
                xs[n] = x
                ys[n] = y
                n++
            } else if (n > 0) {
                p.polyline(xs, ys, n, width, color)
                n = 0
            }
            prevIn = inside
        }
        if (n > 1) p.polyline(xs, ys, n, width, color)
    }

    private fun ensure(size: Int) {
        if (xs.size < size) {
            xs = FloatArray(size)
            ys = FloatArray(size)
        }
    }

    /** Punta di freccia sul percorso nel punto della svolta, come Google (DESIGN 1.3). */
    private fun drawManeuverOnRoute(
        p: NavPainter<I>, g: NavState.Guiding, remaining: List<GeoPoint>, located: Pair<Int, Double>,
        c: PxPoint, worldPx: Double, scale: Float, speed: Float?, big: Boolean = false,
    ) {
        val d = g.distanceToStepM ?: return
        val step = g.step ?: return
        if (step.maneuver == NavManeuver.STRAIGHT || step.maneuver == NavManeuver.NAME_CHANGE) return
        // Rotonde: 28 m dopo il punto la freccia seguirebbe l'anello, non l'uscita; basta l'icona
        if (step.maneuver.name.startsWith("ROUNDABOUT")) return
        val fast = (speed ?: 0f) * 3.6f >= 50f
        if (d > (if (fast) MANEUVER_ARROW_FAST_M else MANEUVER_ARROW_M)) return
        val (i, off) = located
        val before = TileMath.pointAlong(remaining, i, off + max(0, d - 20))?.first ?: return
        val at = TileMath.pointAlong(remaining, i, off + d)?.first ?: return
        val after = TileMath.pointAlong(remaining, i, off + d + 28)?.first ?: return
        fun lx(q: GeoPoint) = ((TileMath.worldX(q.lng) - c.x) * worldPx).toFloat()
        fun ly(q: GeoPoint) = ((TileMath.worldY(q.lat) - c.y) * worldPx).toFloat()
        val ax = floatArrayOf(lx(before), lx(at), lx(after))
        val ay = floatArrayOf(ly(before), ly(at), ly(after))
        val dx = ax[2] - ax[1]
        val dy = ay[2] - ay[1]
        val len = hypot(dx, dy)
        if (len < 1e-3f) return
        val ux = dx / len
        val uy = dy / len
        // 3D: la freccia è sul suolo inclinato e la prospettiva la rimpicciolisce, più grande
        val k = if (big) ARROW_3D else 1f
        val head = 18f * k / scale
        val half = 13f * k / scale
        // La linea si ferma alla base della punta
        ax[2] -= ux * head * 0.8f
        ay[2] -= uy * head * 0.8f
        p.polyline(ax, ay, 3, 10f * k / scale, BLACK)
        p.polyline(ax, ay, 3, 6f * k / scale, WHITE)
        val tipX = ax[2] + ux * head
        val tipY = ay[2] + uy * head
        val bx = ax[2]
        val by = ay[2]
        p.polygon(
            floatArrayOf(tipX, bx - uy * half, bx + uy * half),
            floatArrayOf(tipY, by + ux * half, by - ux * half),
            3, WHITE,
        )
    }

    /**
     * Freccia della posizione, fissa e verso l'alto (la mappa gira sotto). [flat] = vista 3D: più
     * bassa, come appoggiata sulla strada.
     */
    private fun drawPosition(p: NavPainter<I>, good: Boolean, y: Float, flat: Boolean = false) {
        val x = ANCHOR_X
        val k = if (flat) FLAT_ARROW else 1f
        val outline = floatArrayOf(x, x - 20f, x, x + 20f) to floatArrayOf(y - 28f * k, y + 20f * k, y + 10f * k, y + 20f * k)
        val inner = floatArrayOf(x, x - 14f, x, x + 14f) to floatArrayOf(y - 20f * k, y + 13f * k, y + 5f * k, y + 13f * k)
        p.polygon(outline.first, outline.second, 4, BLACK)
        p.polygon(inner.first, inner.second, 4, if (good) WHITE else GREY)
    }

    // --- Bande ------------------------------------------------------------------------------

    private fun drawTopBand(p: NavPainter<I>, g: NavState.Guiding, weak: Boolean, key: StringBuilder) {
        p.rect(0f, 0f, W.toFloat(), BAND_H, BLACK)
        val step = g.step
        val textX = 150f
        val textW = W - textX - 12f
        if (step != null) {
            drawGlyph(p, ManeuverGlyphs.shape(step.maneuver, step.roundaboutExit, step.drivingSide), 14f, 15f, 120f)
            key.append("|m").append(step.maneuver.sdk).append('/').append(step.roundaboutExit ?: "")
            // Sotto pochi metri il numero è già sbagliato quando arriva sulla lente: "Ora"
            val dist = g.distanceToStepM?.let { if (it < NOW_M) NOW_TEXT else NavMapText.formatDistance(it) }.orEmpty()
            p.text(dist, textX, 64f, 54f, WHITE, true, NavTextAlign.LEFT)
            key.append('|').append(dist)
            val road = listOfNotNull(
                step.exitNumber.takeIf { it.isNotBlank() }?.let { "uscita $it" },
                step.simpleRoadName.ifBlank { step.roadName }.takeIf { it.isNotBlank() },
            ).joinToString(" · ")
            val roadText = NavMapText.ellipsize(road, textW) { p.textWidth(it, 32f, false) }
            p.text(roadText, textX, 104f, 32f, LIGHT, false, NavTextAlign.LEFT)
            key.append('|').append(roadText)
        } else {
            val title = if (g.rerouting) "Ricalcolo" else "Segui il percorso"
            p.text(title, 24f, 72f, 48f, WHITE, true, NavTextAlign.LEFT)
            key.append('|').append(title)
        }
        // Terza riga: lo stato vince sulla manovra successiva
        val status = when {
            g.rerouting && step != null -> "Ricalcolo"
            weak -> "GPS debole"
            else -> null
        }
        if (status != null) {
            p.text(status, textX, 140f, 24f, AMBER, true, NavTextAlign.LEFT)
            key.append("|s:").append(status)
            return
        }
        val next = g.next ?: return
        val gap = next.distanceFromPrevM ?: return
        if (gap > NEXT_WITHIN_M) return
        p.text("poi", textX, 140f, 24f, GREY, false, NavTextAlign.LEFT)
        val gx = textX + p.textWidth("poi", 24f, false) + 8f
        drawGlyph(p, ManeuverGlyphs.shape(next.maneuver, next.roundaboutExit, next.drivingSide), gx, 114f, 32f, dimColor = GREY)
        val nextRoad = next.simpleRoadName.ifBlank { next.roadName }
        val nextText = NavMapText.ellipsize(nextRoad, W - gx - 44f - 12f) { p.textWidth(it, 24f, false) }
        p.text(nextText, gx + 40f, 140f, 24f, GREY, false, NavTextAlign.LEFT)
        key.append("|n").append(next.maneuver.sdk).append('/').append(nextText)
    }

    private fun drawLanes(p: NavPainter<I>, lanes: List<NavLane>, key: StringBuilder) {
        p.rect(0f, BAND_H, W.toFloat(), LANES_BOTTOM, BLACK)
        val cell = min(LANE_CELL, (W - 24f) / lanes.size)
        var x = (W - cell * lanes.size) / 2f
        val y = BAND_H + 2f
        for ((i, lane) in lanes.withIndex()) {
            if (i > 0) p.rect(x - 1f, y + 6f, x + 1f, y + cell - 6f, DIM)
            // Prima le direzioni spente, poi quelle da prendere sopra
            for (d in lane.directions.sortedBy { it.recommended }) {
                drawGlyph(p, ManeuverGlyphs.laneShape(d.shape, d.recommended), x + 4f, y, cell - 8f)
            }
            key.append("|l").append(lane.directions.joinToString(",") { "${it.shape.sdk}${if (it.recommended) "*" else ""}" })
            x += cell
        }
    }

    private fun drawBottomBand(
        p: NavPainter<I>, g: NavState.Guiding, attribution: String, key: StringBuilder, top: Float, height: Float,
    ) {
        p.rect(0f, top, W.toFloat(), height, BLACK)
        p.text(LOGO, 12f, top + 28f, 22f, WHITE, true, NavTextAlign.LEFT)
        val arrival = NavMapText.arrivalLine(g.etaEpochMs, g.remainingTimeS, g.remainingDistanceM, zone)
        if (arrival.isNotEmpty()) p.text(arrival, W - 12f, top + 28f, 24f, WHITE, true, NavTextAlign.RIGHT)
        // Attribuzione leggibile (policy di Map Tiles): 20 px chiari, non grigio piccolo
        val attr = NavMapText.ellipsize(attribution.ifBlank { ATTRIBUTION_FALLBACK }, W - 24f) { p.textWidth(it, ATTRIBUTION_PX, false) }
        p.text(attr, 12f, top + 56f, ATTRIBUTION_PX, LIGHT, false, NavTextAlign.LEFT)
        key.append('|').append(arrival).append('|').append(attr)
    }

    /** Riga in basso della mappa piccola già disposta: arrivo, attribuzione, una o due righe. */
    private class BottomLine(val arrival: String, val attribution: String, val twoLines: Boolean) {
        val height: Float get() = if (twoLines) BOTTOM_LINE2_H else BOTTOM_LINE_H
    }

    /**
     * Riga in basso della mappa piccola ([NavFrameMode.small]): "Google Maps" a sinistra, arrivo a
     * destra (senza "arrivo", l'ora basta), in mezzo l'attribuzione chiara a 20 px (policy di Map
     * Tiles). Se l'attribuzione intera non ci sta l'arrivo resta solo con l'ora; se ancora non ci
     * sta, due righe (logo e arrivo sopra, attribuzione sotto larga quanto nella piena), mai
     * un'attribuzione tagliata più che nella piena né vuota (review di `e1b17576`, punto 6).
     */
    private fun bottomLine(p: NavPainter<I>, g: NavState.Guiding, attribution: String): BottomLine {
        val attr = attribution.ifBlank { ATTRIBUTION_FALLBACK }
        val attrW = p.textWidth(attr, ATTRIBUTION_PX, false)
        val logoW = p.textWidth(LOGO, LOGO_LINE_PX, true)
        val full = NavMapText.arrivalLine(g.etaEpochMs, g.remainingTimeS, g.remainingDistanceM, zone).removePrefix(ARRIVAL_PREFIX)
        fun fits(arrival: String): Boolean {
            val arrivalW = if (arrival.isNotEmpty()) p.textWidth(arrival, ARRIVAL_LINE_PX, true) + LINE_GAP else 0f
            return 12f + logoW + LINE_GAP + attrW + arrivalW <= W - 12f
        }
        if (fits(full)) return BottomLine(full, attr, false)
        val short = full.substringBefore(" · ")
        if (short != full && fits(short)) return BottomLine(short, attr, false)
        val cut = NavMapText.ellipsize(attr, W - 24f) { p.textWidth(it, ATTRIBUTION_PX, false) }
        return BottomLine(full, cut.ifEmpty { ATTRIBUTION_FALLBACK }, true)
    }

    private fun drawBottomLine(p: NavPainter<I>, line: BottomLine, key: StringBuilder, top: Float, height: Float) {
        p.rect(0f, top, W.toFloat(), height, BLACK)
        val y = top + BOTTOM_LINE_BASELINE
        p.text(LOGO, 12f, y, LOGO_LINE_PX, WHITE, true, NavTextAlign.LEFT)
        if (line.arrival.isNotEmpty()) p.text(line.arrival, W - 12f, y, ARRIVAL_LINE_PX, WHITE, true, NavTextAlign.RIGHT)
        if (line.twoLines) {
            p.text(line.attribution, 12f, top + BOTTOM_LINE2_BASELINE, ATTRIBUTION_PX, LIGHT, false, NavTextAlign.LEFT)
        } else {
            val attrX = 12f + p.textWidth(LOGO, LOGO_LINE_PX, true) + LINE_GAP
            p.text(line.attribution, attrX, y, ATTRIBUTION_PX, LIGHT, false, NavTextAlign.LEFT)
        }
        key.append('|').append(line.arrival).append('|').append(line.attribution)
    }

    // --- Fotogrammi di testo ------------------------------------------------------------------

    private fun textFrame(
        p: NavPainter<I>, mode: NavFrameMode, title: String, subtitle: String, glyph: GlyphShape?,
        key: StringBuilder, titleSize: Float = 44f, titleLines: Int = 3,
    ) {
        key.append("|t|").append(title).append('|').append(subtitle)
        // La mappa piccola come la striscia: tutto nei primi 150 px
        if (mode == NavFrameMode.STRIP || mode.small) {
            val x = if (glyph != null) 150f else 24f
            glyph?.let { drawGlyph(p, it, 14f, 15f, 120f) }
            val w = W - x - 12f
            val size = if (subtitle.isEmpty() && titleSize < 44f) 30f else 36f
            val lines = NavMapText.wrap(title, w, if (subtitle.isEmpty()) 3 else 1) { p.textWidth(it, size, true) }
            var y = when {
                subtitle.isNotEmpty() -> 66f
                lines.size == 1 -> 88f
                lines.size == 2 -> 66f
                else -> 46f
            }
            for (l in lines) {
                p.text(l, x, y, size, WHITE, true, NavTextAlign.LEFT)
                y += size + 8f
            }
            if (subtitle.isNotEmpty()) {
                val s = NavMapText.ellipsize(subtitle, w) { p.textWidth(it, 28f, false) }
                p.text(s, x, 112f, 28f, LIGHT, false, NavTextAlign.LEFT)
            }
            return
        }
        var y = 230f
        if (glyph != null) {
            drawGlyph(p, glyph, (W - 160f) / 2f, 90f, 160f)
            y = 320f
        }
        val lines = NavMapText.wrap(title, W - 60f, titleLines) { p.textWidth(it, titleSize, true) }
        if (glyph == null && subtitle.isEmpty()) y = (mode.height - lines.size * (titleSize + 10f)) / 2f + titleSize
        for (l in lines) {
            p.text(l, W / 2f, y, titleSize, WHITE, true, NavTextAlign.CENTER)
            y += titleSize + 10f
        }
        if (subtitle.isNotEmpty()) {
            y += 6f
            for (l in NavMapText.wrap(subtitle, W - 60f, 2) { p.textWidth(it, 32f, false) }) {
                p.text(l, W / 2f, y, 32f, LIGHT, false, NavTextAlign.CENTER)
                y += 40f
            }
        }
    }

    // --- Frecce -------------------------------------------------------------------------------

    private fun drawGlyph(
        p: NavPainter<I>, shape: GlyphShape, left: Float, top: Float, size: Float,
        color: Int = WHITE, dimColor: Int = DIM,
    ) = drawGlyphShape(p, shape, left, top, size, color, dimColor)

    companion object {
        const val W = 600
        const val H_FULL = 600
        const val BAND_H = 150f
        const val LANE_CELL = 52f
        const val LANES_BOTTOM = BAND_H + LANE_CELL + 4f
        /** Fine della mappa in FULL; in FULL_BUTTON la banda in basso sale con l'immagine. */
        const val MAP_BOTTOM = 536f
        /** Banda in basso: logo, arrivo, attribuzione. */
        const val BOTTOM_BAND_H = H_FULL - MAP_BOTTOM
        const val ATTRIBUTION_PX = 20f
        /** Livello massimo dei tile (figli per coprire un buco solo sotto questo). */
        const val MAX_TILE_Z = 21

        /** Riga in basso della mappa piccola ([NavFrameMode.small]): logo, attribuzione, arrivo. */
        const val BOTTOM_LINE_H = 36f
        const val BOTTOM_LINE_BASELINE = 26f
        /** La stessa su due righe (attribuzione sotto, se non ci sta accanto al logo). */
        const val BOTTOM_LINE2_H = 54f
        const val BOTTOM_LINE2_BASELINE = 48f
        const val LOGO_LINE_PX = 20f
        const val ARRIVAL_LINE_PX = 22f
        const val LINE_GAP = 14f
        const val ARRIVAL_PREFIX = "arrivo "
        /** Mappa piccola in 2D: posizione a questa frazione della striscia. */
        const val BAND_ANCHOR_2D = 0.74f

        /** Fine della mappa (inizio della banda in basso) per [mode]; la piccola con la riga su una riga. */
        fun mapBottom(mode: NavFrameMode): Float =
            if (mode.small) mode.contentHeight - BOTTOM_LINE_H else mode.height - BOTTOM_BAND_H
        const val ANCHOR_X = 300f
        /** Posizione fissa al 70% dell'altezza (DESIGN 1.3). */
        const val ANCHOR_Y = 420f

        /** Oltre questa età il fix è vecchio: "GPS debole" e niente velocità. */
        const val FIX_MAX_AGE_MS = 5_000L
        const val WEAK_ACCURACY_M = 30f
        const val MOVING_MPS = 1f
        /** "poi ..." sotto la banda se la manovra dopo è entro 200 m dalla prima (DESIGN 1.3). */
        const val NEXT_WITHIN_M = 200
        const val MANEUVER_ARROW_M = 150
        const val MANEUVER_ARROW_FAST_M = 500

        const val LOGO = "Google Maps"
        const val ATTRIBUTION_FALLBACK = "Dati mappa © Google"

        const val BLACK = 0xFF000000.toInt()
        const val WHITE = 0xFFFFFFFF.toInt()
        const val LIGHT = 0xFFDDDDDD.toInt()
        const val GREY = 0xFF9A9A9A.toInt()
        const val DIM = 0xFF505050.toInt()
        const val AMBER = 0xFFFFC940.toInt()
        /** Percorso: ciano, distinto dai grigi delle strade. */
        const val ROUTE = 0xFF00D8FF.toInt()
        const val TRAVELED = 0xFF2E4A52.toInt()
        /** Percorso più largo e bordo nero più spesso: resta il più evidente anche sulle strade quasi bianche. */
        const val ROUTE_W = 14f
        const val ROUTE_EDGE_W = 22f
        const val TRAVELED_W = 7f
        const val TRANSPARENT = 0x00000000
        /** Distanza sotto la quale la banda scrive "Ora". */
        const val NOW_M = 20
        const val NOW_TEXT = "Ora"
        /**
         * Vista 3D: guadagno dei tile della fascia di mezzo (un livello in meno) e di quella
         * lontana (due in meno) rispetto ai vicini; mai sotto [MIN_FAR_GAIN] (strade lontane un po'
         * più scure, mai spente: la sfumatura fa il resto).
         */
        const val MID_GAIN = 0.75f
        const val FAR_GAIN = 0.55f
        const val MIN_FAR_GAIN = 0.8f
        /** Vista 3D: risoluzione dei tile della fascia di mezzo e di quella lontana ([NavPainter.imageDetail]). */
        const val MID_DETAIL = 2
        const val FAR_DETAIL = 2
        /** Tratti lineari della sfumatura nera della vista 3D. */
        const val FADE_STEPS = 4

        /** Nero con opacità [a] (0-1). */
        fun blackAlpha(a: Float): Int = (Math.round(a.coerceIn(0f, 1f) * 255f) shl 24)
        /** Sfumatura della punta del percorso sull'orizzonte, in pixel. */
        const val ROUTE_HORIZON_FADE_PX = 14f
        /** Freccia di manovra sul percorso nella vista 3D: più grande (la prospettiva la rimpicciolisce). */
        const val ARROW_3D = 1.6f
        /** Freccia della posizione schiacciata nella vista 3D. */
        const val FLAT_ARROW = 0.7f
        /** 3D: margine del taglio dietro il fondo dello schermo, in pixel del suolo. */
        const val CUT_MARGIN_PX = 40f
        /** 3D: larghezza del ritaglio sul suolo (basta che copra il trapezio). */
        const val CLIP_WIDE = 100_000f
    }
}

/**
 * Spostamento e rotazione della mappa dall'ultimo fotogramma mandato, per modo (logica pura per
 * [NavFrameInfo.shiftSincePx] e [NavFrameInfo.rotationSinceDeg]).
 */
class NavViewTracker {

    private val recent = ArrayDeque<Triple<Long, NavFrameMode, NavMapView?>>()
    private val sent = HashMap<NavFrameMode, NavMapView?>()

    /** Annota la vista del fotogramma [seq]. */
    fun record(seq: Long, mode: NavFrameMode, view: NavMapView?) {
        recent.addLast(Triple(seq, mode, view))
        while (recent.size > KEEP) recent.removeFirst()
    }

    /** Il fotogramma [seq] è stato mandato. */
    fun markSent(seq: Long, mode: NavFrameMode) {
        val v = recent.firstOrNull { it.first == seq && it.second == mode } ?: return
        sent[mode] = v.third
    }

    /**
     * (spostamento in pixel dello schermo, rotazione in gradi) di [view] rispetto all'ultima vista
     * mandata in [mode]. Zero se non è mai stato mandato niente o se nessuna delle due ha la mappa;
     * molto grande se la mappa è comparsa o sparita.
     */
    fun since(mode: NavFrameMode, view: NavMapView?): Pair<Float, Float> {
        if (!sent.containsKey(mode)) return 0f to 0f
        val last = sent[mode]
        if (last == null && view == null) return 0f to 0f
        if (last == null || view == null) return APPEARED to 0f
        val pxPerWorld = 256.0 * Math.pow(2.0, view.viewZoom)
        val move = hypot(view.center.x - last.center.x, view.center.y - last.center.y) * pxPerWorld
        // Un cambio di zoom sposta i bordi della vista: lo si conta a metà schermo
        val zoomShift = abs(Math.pow(2.0, view.viewZoom - last.viewZoom) - 1.0) * NavMapComposer.W / 2.0
        val rot = TileMath.angleDiffDeg(view.rotationDeg, last.rotationDeg)
        return (move + zoomShift).toFloat() to rot.toFloat()
    }

    fun reset() {
        recent.clear()
        sent.clear()
    }

    companion object {
        private const val KEEP = 12
        const val APPEARED = 10_000f
    }
}

/**
 * Quando chiedere l'attribuzione `viewport` (logica pura): alla prima vista, al cambio di livello
 * dei tile, quando il centro si sposta di più di metà vista, e comunque ogni [refreshMs].
 */
class NavAttributionPolicy(private val refreshMs: Long = 120_000L) {

    private var lastZ: Int? = null
    private var lastCenter: PxPoint? = null
    private var lastMs = 0L

    fun shouldRequest(z: Int, center: PxPoint, nowMs: Long): Boolean {
        val lc = lastCenter
        val far = lc == null || hypot(center.x - lc.x, center.y - lc.y) * (1L shl z) > HALF_VIEW_TILES
        val due = lastZ != z || far || nowMs - lastMs >= refreshMs
        if (due) {
            lastZ = z
            lastCenter = center
            lastMs = nowMs
        }
        return due
    }

    fun reset() {
        lastZ = null
        lastCenter = null
        lastMs = 0L
    }

    companion object {
        /** Metà vista in tile (circa 300 px su tile da 512). */
        private const val HALF_VIEW_TILES = 0.6
    }
}

/**
 * Disegna [shape] (riquadro 100x100 di ManeuverGlyphs) nel quadrato di lato [size] con angolo
 * ([left], [top]): prima tutte le parti di contesto ([dimColor]), poi quelle in evidenza
 * ([color]), così l'anello grigio di una rotonda non copre l'arco da percorrere.
 */
fun <I> drawGlyphShape(
    p: NavPainter<I>, shape: GlyphShape, left: Float, top: Float, size: Float,
    color: Int = NavMapComposer.WHITE, dimColor: Int = NavMapComposer.DIM,
) {
    p.save()
    p.translate(left, top)
    p.scale(size / 100f)
    for (dim in booleanArrayOf(true, false)) {
        val c = if (dim) dimColor else color
        for (s in shape.strokes) {
            if (s.dim != dim) continue
            val xs = FloatArray(s.points.size) { s.points[it].x.toFloat() }
            val ys = FloatArray(s.points.size) { s.points[it].y.toFloat() }
            p.polyline(xs, ys, xs.size, s.width, c)
        }
        for (k in shape.circles) {
            if (k.dim == dim) p.circle(k.cx.toFloat(), k.cy.toFloat(), k.r.toFloat(), k.width, c)
        }
        for (poly in shape.polygons) {
            if (poly.dim != dim) continue
            val xs = FloatArray(poly.points.size) { poly.points[it].x.toFloat() }
            val ys = FloatArray(poly.points.size) { poly.points[it].y.toFloat() }
            p.polygon(xs, ys, xs.size, c)
        }
    }
    for (l in shape.labels) {
        p.text(l.text, l.cx.toFloat(), (l.cy + l.size * 0.36).toFloat(), l.size, color, true, NavTextAlign.CENTER)
    }
    p.restore()
}

/**
 * Semipiano in coordinate locali della mappa (prima di rotazione e scala): i punti col suolo
 * `gy = scale * (x sin r + y cos r)` sotto [limit] (davanti alla camera della vista 3D). Serve a
 * tagliare percorso e tratto già fatto prima della prospettiva.
 */
class HalfPlane(private val a: Float, private val b: Float, private val limit: Float) {

    fun value(x: Float, y: Float): Float = a * x + b * y

    fun inside(x: Float, y: Float): Boolean = value(x, y) <= limit

    /** Il quadrato [x0]..[x1] x [y0]..[y1] è tutto dentro. */
    fun containsSquare(x0: Float, y0: Float, x1: Float, y1: Float): Boolean =
        inside(x0, y0) && inside(x1, y0) && inside(x1, y1) && inside(x0, y1)

    /**
     * Parte del quadrato [x0]..[x1] x [y0]..[y1] dentro il semipiano (Sutherland-Hodgman su un solo
     * bordo): vertici in [outX], [outY] (almeno 5 posti), quanti ne ritorna (0 = tutto fuori).
     */
    fun clipSquare(x0: Float, y0: Float, x1: Float, y1: Float, outX: FloatArray, outY: FloatArray): Int {
        val xs = floatArrayOf(x0, x1, x1, x0)
        val ys = floatArrayOf(y0, y0, y1, y1)
        var n = 0
        for (i in 0 until 4) {
            val ax = xs[i]
            val ay = ys[i]
            val bx = xs[(i + 1) % 4]
            val by = ys[(i + 1) % 4]
            val aIn = inside(ax, ay)
            val bIn = inside(bx, by)
            if (aIn) {
                outX[n] = ax; outY[n] = ay; n++
            }
            if (aIn != bIn) {
                val t = crossing(ax, ay, bx, by)
                outX[n] = ax + (bx - ax) * t; outY[n] = ay + (by - ay) * t; n++
            }
        }
        return n
    }

    /** Frazione del segmento da (x0, y0) a (x1, y1) dove incrocia il bordo. */
    fun crossing(x0: Float, y0: Float, x1: Float, y1: Float): Float {
        val v0 = value(x0, y0)
        val v1 = value(x1, y1)
        if (v1 == v0) return 0f
        return ((limit - v0) / (v1 - v0)).coerceIn(0f, 1f)
    }

    companion object {
        /** Taglio a [cutGy] sul suolo per la rotazione [rotDeg] (come `NavPainter.rotate`) e la scala [scale]. */
        fun groundCut(rotDeg: Double, scale: Float, cutGy: Float): HalfPlane {
            val r = Math.toRadians(rotDeg)
            return HalfPlane((scale * kotlin.math.sin(r)).toFloat(), (scale * kotlin.math.cos(r)).toFloat(), cutGy)
        }
    }
}
