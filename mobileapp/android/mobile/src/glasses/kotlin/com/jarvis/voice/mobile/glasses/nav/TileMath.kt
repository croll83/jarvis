package com.jarvis.voice.mobile.glasses.nav

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.sqrt
import kotlin.math.tan

/*
 * Matematica pura del disegno della mappa (DESIGN-navigazione.md, 1.3): Web Mercator, tile che
 * coprono la vista ruotata, livello dei tile e scala, distanze e arrotondamenti della banda. Niente
 * Android: test JVM in TileMathTest.
 *
 * Convenzioni:
 * - "mondo" = coordinate Web Mercator normalizzate in [0, 1) (x verso est, y verso sud). Un punto
 *   del mondo a livello z con tile di T pixel sta a (x * 2^z * T, y * 2^z * T) pixel;
 * - "zoom di vista" = zoom alla Google Maps con tile da 256 px (17 = strada, 14 = tangenziale). Con
 *   tile da 512 px (`scaleFactor2x`) lo stesso zoom di vista usa il livello di tile di uno sotto;
 * - angoli in gradi, rotazione oraria positiva come sul Canvas (y verso il basso).
 */

/** Punto in pixel (dello schermo o del mondo a un livello). */
data class PxPoint(val x: Double, val y: Double)

/**
 * Livello dei tile da scaricare e scala a cui disegnarli per avere [viewZoom]. [scale] sta fra
 * circa 0,71 e 1,41: i passaggi di zoom sono graduali senza tile di un livello intermedio.
 */
data class TileLevel(val z: Int, val scale: Double)

object TileMath {

    /** Raggio terrestre di Web Mercator in metri. */
    const val EARTH_RADIUS_M = 6_378_137.0

    /** Latitudine massima di Web Mercator. */
    const val MAX_LAT = 85.05112878

    /** Livelli serviti da Map Tiles 2D (roadmap arriva a 22, ma oltre 20 non serve a noi). */
    const val MIN_Z = 0
    const val MAX_Z = 20

    fun worldX(lng: Double): Double = (lng + 180.0) / 360.0

    fun worldY(lat: Double): Double {
        val l = lat.coerceIn(-MAX_LAT, MAX_LAT) * PI / 180.0
        return (1.0 - ln(tan(l) + 1.0 / cos(l)) / PI) / 2.0
    }

    fun lngOf(worldX: Double): Double = worldX * 360.0 - 180.0

    fun latOf(worldY: Double): Double = atan(sinh(PI * (1.0 - 2.0 * worldY))) * 180.0 / PI

    /** Punto del mondo normalizzato. */
    fun world(p: GeoPoint): PxPoint = PxPoint(worldX(p.lng), worldY(p.lat))

    /** Lato del mondo in pixel al livello [z] con tile di [tileSize] pixel. */
    fun worldSizePx(z: Int, tileSize: Int): Double = tileSize.toDouble() * (1L shl z)

    /** Metri per pixel di vista a [viewZoom] (tile da 256) alla latitudine [lat]. */
    fun metersPerPixel(lat: Double, viewZoom: Double): Double =
        cos(lat * PI / 180.0) * 2.0 * PI * EARTH_RADIUS_M / (256.0 * Math.pow(2.0, viewZoom))

    /**
     * Livello dei tile per [viewZoom] con tile di [tileSize] px (256 o 512): il livello intero più
     * vicino, scalato di 2^(frazione).
     */
    fun tileLevel(viewZoom: Double, tileSize: Int): TileLevel {
        val offset = log2(tileSize / 256.0)
        val exact = viewZoom - offset
        val z = exact.roundToInt().coerceIn(MIN_Z, MAX_Z)
        return TileLevel(z, Math.pow(2.0, exact - z))
    }

    /**
     * Pixel dello schermo -> punto del mondo normalizzato. La vista ha il punto del mondo [center]
     * sul pixel [anchor] dello schermo, ruotata di [rotationDeg] (rotazione applicata alla mappa:
     * con direzione di marcia [b] la mappa ruota di -b) e con [pxPerWorld] pixel di schermo per
     * unità di mondo.
     */
    fun screenToWorld(
        sx: Double, sy: Double,
        center: PxPoint, anchor: PxPoint, rotationDeg: Double, pxPerWorld: Double,
    ): PxPoint {
        val dx = sx - anchor.x
        val dy = sy - anchor.y
        val r = -rotationDeg * PI / 180.0
        val c = cos(r)
        val s = sin(r)
        val wx = (dx * c - dy * s) / pxPerWorld
        val wy = (dx * s + dy * c) / pxPerWorld
        return PxPoint(center.x + wx, center.y + wy)
    }

    /** Punto del mondo normalizzato -> pixel dello schermo (inversa di [screenToWorld]). */
    fun worldToScreen(
        wx: Double, wy: Double,
        center: PxPoint, anchor: PxPoint, rotationDeg: Double, pxPerWorld: Double,
    ): PxPoint {
        val dx = (wx - center.x) * pxPerWorld
        val dy = (wy - center.y) * pxPerWorld
        val r = rotationDeg * PI / 180.0
        val c = cos(r)
        val s = sin(r)
        return PxPoint(anchor.x + dx * c - dy * s, anchor.y + dx * s + dy * c)
    }

    /**
     * Tile del livello [z] che toccano il rettangolo di schermo [left]..[right] x [top]..[bottom]
     * visto con la rotazione data. Prova esatta di intersezione (assi separatori) fra il
     * quadrilatero ruotato e ogni tile: con la mappa a 45 gradi evita i tile negli angoli del
     * riquadro che non si vedono (meno download e meno quota, DESIGN 4.4). Ordine: prima i tile
     * più vicini a [anchor], così si scaricano prima quelli sotto la posizione.
     */
    fun coveringTiles(
        z: Int,
        center: PxPoint, anchor: PxPoint, rotationDeg: Double, pxPerWorld: Double,
        left: Double, top: Double, right: Double, bottom: Double,
    ): List<TileKey> {
        val corners = listOf(
            screenToWorld(left, top, center, anchor, rotationDeg, pxPerWorld),
            screenToWorld(right, top, center, anchor, rotationDeg, pxPerWorld),
            screenToWorld(right, bottom, center, anchor, rotationDeg, pxPerWorld),
            screenToWorld(left, bottom, center, anchor, rotationDeg, pxPerWorld),
        )
        return coveringTilesQuad(z, corners, center)
    }

    /**
     * Tile del livello [z] che toccano il quadrilatero convesso [worldCorners] (mondo normalizzato,
     * in ordine lungo il bordo): la vista 3D copre un trapezio del suolo, non un rettangolo. Ordine:
     * prima i più vicini a [center].
     */
    fun coveringTilesQuad(z: Int, worldCorners: List<PxPoint>, center: PxPoint): List<TileKey> {
        val n = 1 shl z
        // Angoli in unità di tile
        val corners = worldCorners.map { PxPoint(it.x * n, it.y * n) }
        val minX = floor(corners.minOf { it.x }).toInt()
        val maxX = ceil(corners.maxOf { it.x }).toInt() - 1
        val minY = max(0, floor(corners.minOf { it.y }).toInt())
        val maxY = min(n - 1, ceil(corners.maxOf { it.y }).toInt() - 1)
        val a = PxPoint(center.x * n, center.y * n)
        val out = ArrayList<Pair<TileKey, Double>>()
        for (ty in minY..maxY) {
            for (tx in minX..maxX) {
                if (!quadTouchesSquare(corners, tx.toDouble(), ty.toDouble())) continue
                // x fa il giro del mondo (antimeridiano): il tile si chiede col suo x canonico
                val key = TileKey(z, Math.floorMod(tx, n), ty)
                val d = sq(tx + 0.5 - a.x) + sq(ty + 0.5 - a.y)
                out += key to d
            }
        }
        return out.sortedBy { it.second }.map { it.first }.distinct()
    }

    /** Il quadrilatero convesso [q] tocca il quadrato unitario con angolo in ([sx], [sy])? */
    internal fun quadTouchesSquare(q: List<PxPoint>, sx: Double, sy: Double): Boolean {
        val square = listOf(
            PxPoint(sx, sy), PxPoint(sx + 1, sy), PxPoint(sx + 1, sy + 1), PxPoint(sx, sy + 1),
        )
        // Assi: x, y del quadrato e le normali dei lati del quadrilatero
        val axes = ArrayList<PxPoint>(6)
        axes += PxPoint(1.0, 0.0)
        axes += PxPoint(0.0, 1.0)
        for (i in q.indices) {
            val p = q[i]
            val nxt = q[(i + 1) % q.size]
            axes += PxPoint(-(nxt.y - p.y), nxt.x - p.x)
        }
        val eps = 1e-9
        for (ax in axes) {
            if (abs(ax.x) < eps && abs(ax.y) < eps) continue
            val (minA, maxA) = project(q, ax)
            val (minB, maxB) = project(square, ax)
            if (maxA < minB - eps || maxB < minA - eps) return false
        }
        return true
    }

    private fun project(points: List<PxPoint>, axis: PxPoint): Pair<Double, Double> {
        var lo = Double.MAX_VALUE
        var hi = -Double.MAX_VALUE
        for (p in points) {
            val v = p.x * axis.x + p.y * axis.y
            if (v < lo) lo = v
            if (v > hi) hi = v
        }
        return lo to hi
    }

    /** Riquadro in gradi (nord, sud, est, ovest) di punti del mondo normalizzato, per `viewport`. */
    fun boundsOf(worldCorners: List<PxPoint>): GeoBounds = GeoBounds(
        north = latOf(worldCorners.minOf { it.y }.coerceIn(0.0, 1.0)),
        south = latOf(worldCorners.maxOf { it.y }.coerceIn(0.0, 1.0)),
        east = lngOf(worldCorners.maxOf { it.x }).coerceIn(-180.0, 180.0),
        west = lngOf(worldCorners.minOf { it.x }).coerceIn(-180.0, 180.0),
    )

    /** Riquadro in gradi (nord, sud, est, ovest) del rettangolo di schermo, per `viewport`. */
    fun screenBounds(
        center: PxPoint, anchor: PxPoint, rotationDeg: Double, pxPerWorld: Double,
        left: Double, top: Double, right: Double, bottom: Double,
    ): GeoBounds {
        val corners = listOf(
            screenToWorld(left, top, center, anchor, rotationDeg, pxPerWorld),
            screenToWorld(right, top, center, anchor, rotationDeg, pxPerWorld),
            screenToWorld(right, bottom, center, anchor, rotationDeg, pxPerWorld),
            screenToWorld(left, bottom, center, anchor, rotationDeg, pxPerWorld),
        )
        return GeoBounds(
            north = latOf(corners.minOf { it.y }.coerceIn(0.0, 1.0)),
            south = latOf(corners.maxOf { it.y }.coerceIn(0.0, 1.0)),
            east = lngOf(corners.maxOf { it.x }).coerceIn(-180.0, 180.0),
            west = lngOf(corners.minOf { it.x }).coerceIn(-180.0, 180.0),
        )
    }

    /** Distanza in metri fra due punti (equirettangolare: errore trascurabile sotto i 10 km). */
    fun distanceM(a: GeoPoint, b: GeoPoint): Double {
        val lat = (a.lat + b.lat) / 2.0 * PI / 180.0
        val dx = (b.lng - a.lng) * PI / 180.0 * cos(lat)
        val dy = (b.lat - a.lat) * PI / 180.0
        return sqrt(dx * dx + dy * dy) * 6_371_000.0
    }

    /** Direzione da [a] a [b] in gradi da nord (0-360). */
    fun bearingDeg(a: GeoPoint, b: GeoPoint): Double {
        val lat = (a.lat + b.lat) / 2.0 * PI / 180.0
        val dx = (b.lng - a.lng) * cos(lat)
        val dy = b.lat - a.lat
        return normalizeDeg(Math.toDegrees(kotlin.math.atan2(dx, dy)))
    }

    /** Angolo in [0, 360). */
    fun normalizeDeg(deg: Double): Double {
        val r = deg % 360.0
        return if (r < 0) r + 360.0 else r
    }

    /** Differenza minima fra due angoli, in [0, 180]. */
    fun angleDiffDeg(a: Double, b: Double): Double {
        val d = abs(normalizeDeg(a) - normalizeDeg(b))
        return if (d > 180.0) 360.0 - d else d
    }

    /**
     * Punto a [meters] lungo [line] partendo dal vertice [fromIndex], con la direzione del tratto
     * in cui cade. Null se la linea finisce prima.
     */
    fun pointAlong(line: List<GeoPoint>, fromIndex: Int, meters: Double): Pair<GeoPoint, Double>? {
        if (line.size < 2 || fromIndex !in 0 until line.size - 1) return null
        var left = max(0.0, meters)
        for (i in fromIndex until line.size - 1) {
            val a = line[i]
            val b = line[i + 1]
            val d = distanceM(a, b)
            if (d <= 0.0) continue
            if (left <= d) {
                val t = left / d
                val p = GeoPoint(a.lat + (b.lat - a.lat) * t, a.lng + (b.lng - a.lng) * t)
                return p to bearingDeg(a, b)
            }
            left -= d
        }
        return null
    }

    /**
     * Dove cade [p] su [line], cercando fra i primi [maxPoints] vertici (il percorso rimanente parte
     * dalla posizione corrente o poco prima): indice del tratto e metri dal suo primo vertice alla
     * proiezione. Proiettare sul tratto, non prendere il vertice più vicino: su un rettilineo i
     * vertici possono distare centinaia di metri.
     */
    fun locate(line: List<GeoPoint>, p: GeoPoint, maxPoints: Int = 64): Pair<Int, Double> {
        if (line.size < 2) return 0 to 0.0
        val cosLat = cos(p.lat * PI / 180.0)
        var best = 0
        var bestT = 0.0
        var bestD = Double.MAX_VALUE
        for (i in 0 until min(line.size, maxPoints) - 1) {
            val a = line[i]
            val b = line[i + 1]
            // Piano locale in gradi con la longitudine corretta per la latitudine
            val ax = a.lng * cosLat
            val ay = a.lat
            val bx = b.lng * cosLat - ax
            val by = b.lat - ay
            val px = p.lng * cosLat - ax
            val py = p.lat - ay
            val len2 = bx * bx + by * by
            val t = if (len2 <= 0.0) 0.0 else ((px * bx + py * by) / len2).coerceIn(0.0, 1.0)
            val d = sq(px - bx * t) + sq(py - by * t)
            if (d < bestD) {
                bestD = d
                best = i
                bestT = t
            }
        }
        return best to distanceM(line[best], line[best + 1]) * bestT
    }

    private fun log2(v: Double): Double = ln(v) / ln(2.0)
    private fun sq(v: Double) = v * v
}

/** Riquadro geografico in gradi. toString senza coordinate. */
data class GeoBounds(val north: Double, val south: Double, val east: Double, val west: Double) {
    override fun toString(): String = "GeoBounds(***)"
}
