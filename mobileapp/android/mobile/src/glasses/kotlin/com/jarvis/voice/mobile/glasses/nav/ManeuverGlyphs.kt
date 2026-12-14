package com.jarvis.voice.mobile.glasses.nav

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/*
 * Frecce delle manovre disegnate da noi (DESIGN-navigazione.md, 1.3): le icone di sistema del DAT
 * hanno solo frecce generiche e le bitmap dell'SDK sono pensate per Android Auto. Geometria
 * vettoriale pura in un riquadro 100x100 (y verso il basso), che NavMapPainter trasforma in Path
 * sul Canvas (o in Graphics2D nel generatore di anteprime): così la copertura dei 66 valori di
 * NavManeuver si prova con test JVM.
 *
 * Famiglie ([GlyphFamily]) con specchiatura sinistra/destra: dritto, svolta (leggera, normale,
 * stretta), mantieni, inversione, immissione, biforcazione, rampa d'entrata, rampa d'uscita,
 * rotonda (verso, uscita all'angolo nominale, numero dell'uscita al centro), uscita dalla rotonda,
 * partenza, arrivo (a sinistra o a destra), traghetto, treno navetta. Il cambio di nome e lo
 * sconosciuto usano il dritto.
 *
 * Rotonde: il braccio d'uscita è all'angolo nominale della manovra (DESIGN 1.3 prevede anche i
 * bracci dalla geometria del percorso entro 40 m: non in N0). Il verso: antiorario (Italia) = dal
 * braccio in basso si gira a destra, l'uscita a sinistra fa 270 gradi d'anello.
 */

/** Famiglia di disegno. */
enum class GlyphFamily {
    STRAIGHT, TURN, KEEP, U_TURN, MERGE, FORK, ON_RAMP, OFF_RAMP,
    ROUNDABOUT, ROUNDABOUT_EXIT, DEPART, DESTINATION, FERRY_BOAT, FERRY_TRAIN,
}

/**
 * Come disegnare una manovra: [side] -1 sinistra, +1 destra, 0 nessuno; [angleDeg] angolo della
 * svolta o dell'uscita della rotonda da "dritto", positivo a destra (null = rotonda senza
 * direzione); [clockwise] verso di rotonde e inversioni; [keep] per le rampe "mantieni".
 */
data class GlyphSpec(
    val family: GlyphFamily,
    val side: Int = 0,
    val angleDeg: Double? = null,
    val clockwise: Boolean = false,
    val keep: Boolean = false,
)

/** Linea con estremi arrotondati; [dim] = parte di contesto (grigia), altrimenti in evidenza. */
data class GlyphStroke(val points: List<PxPoint>, val width: Float, val dim: Boolean = false)

/** Poligono pieno (punte di freccia, scafo del traghetto). */
data class GlyphPolygon(val points: List<PxPoint>, val dim: Boolean = false)

/** Cerchio: anello se [width] > 0, pieno se 0. */
data class GlyphCircle(val cx: Double, val cy: Double, val r: Double, val width: Float, val dim: Boolean = false)

/** Testo centrato su ([cx], [cy]) alto [size] (numero dell'uscita della rotonda). */
data class GlyphLabel(val text: String, val cx: Double, val cy: Double, val size: Float)

/** Disegno completo in coordinate 100x100. */
data class GlyphShape(
    val strokes: List<GlyphStroke> = emptyList(),
    val polygons: List<GlyphPolygon> = emptyList(),
    val circles: List<GlyphCircle> = emptyList(),
    val labels: List<GlyphLabel> = emptyList(),
) {
    val isEmpty: Boolean get() = strokes.isEmpty() && polygons.isEmpty() && circles.isEmpty()

    /** Riquadro (minX, minY, maxX, maxY) compresi spessori e raggi. */
    fun bounds(): DoubleArray {
        var x0 = Double.MAX_VALUE
        var y0 = Double.MAX_VALUE
        var x1 = -Double.MAX_VALUE
        var y1 = -Double.MAX_VALUE
        fun add(x: Double, y: Double, pad: Double) {
            x0 = min(x0, x - pad); y0 = min(y0, y - pad); x1 = max(x1, x + pad); y1 = max(y1, y + pad)
        }
        strokes.forEach { s -> s.points.forEach { add(it.x, it.y, s.width / 2.0) } }
        polygons.forEach { p -> p.points.forEach { add(it.x, it.y, 0.0) } }
        circles.forEach { c -> add(c.cx, c.cy, c.r + c.width / 2.0) }
        return doubleArrayOf(x0, y0, x1, y1)
    }

    /** Stesso disegno spostato e scalato intorno a (50, 50). */
    fun transformed(scale: Double, dx: Double, dy: Double): GlyphShape {
        fun t(p: PxPoint) = PxPoint(50 + (p.x - 50) * scale + dx, 50 + (p.y - 50) * scale + dy)
        return GlyphShape(
            strokes.map { s -> s.copy(points = s.points.map(::t), width = (s.width * scale).toFloat()) },
            polygons.map { p -> p.copy(points = p.points.map(::t)) },
            circles.map { c ->
                val p = t(PxPoint(c.cx, c.cy))
                c.copy(cx = p.x, cy = p.y, r = c.r * scale, width = (c.width * scale).toFloat())
            },
            labels.map { l ->
                val p = t(PxPoint(l.cx, l.cy))
                l.copy(cx = p.x, cy = p.y, size = (l.size * scale).toFloat())
            },
        )
    }

    /** Centrato nel riquadro con [margin] per lato; rimpicciolito solo se non ci sta. */
    fun fitted(margin: Double = 6.0): GlyphShape {
        if (isEmpty) return this
        val (x0, y0, x1, y1) = bounds().let { listOf(it[0], it[1], it[2], it[3]) }
        val avail = 100.0 - 2 * margin
        val scale = min(1.0, min(avail / (x1 - x0), avail / (y1 - y0)))
        val cx = (x0 + x1) / 2
        val cy = (y0 + y1) / 2
        return transformed(scale, (50 - cx) * scale, (50 - cy) * scale)
    }
}

object ManeuverGlyphs {

    /** Spessore della linea principale e delle linee di contesto, su 100. */
    const val MAIN_W = 12f
    const val DIM_W = 7f
    private const val HEAD_LEN = 24.0
    private const val HEAD_HALF = 19.0

    /** Famiglia, lato e angolo per ogni valore di [NavManeuver]. Il lato di guida serve ai casi "non specificati". */
    fun spec(m: NavManeuver, drivingSide: NavDrivingSide = NavDrivingSide.RIGHT): GlyphSpec {
        // Lato "naturale" delle rampe e delle immissioni non specificate: a destra in Italia
        val natural = if (drivingSide == NavDrivingSide.LEFT) -1 else 1
        val n = m.name
        val side = when {
            n.contains("LEFT") -> -1
            n.contains("RIGHT") -> 1
            else -> 0
        }
        val cw = m.isClockwise
        return when (m) {
            NavManeuver.UNKNOWN, NavManeuver.STRAIGHT, NavManeuver.NAME_CHANGE -> GlyphSpec(GlyphFamily.STRAIGHT)
            NavManeuver.DEPART -> GlyphSpec(GlyphFamily.DEPART)
            NavManeuver.DESTINATION, NavManeuver.DESTINATION_LEFT, NavManeuver.DESTINATION_RIGHT ->
                GlyphSpec(GlyphFamily.DESTINATION, side)
            NavManeuver.TURN_LEFT, NavManeuver.TURN_RIGHT,
            NavManeuver.TURN_SLIGHT_LEFT, NavManeuver.TURN_SLIGHT_RIGHT,
            NavManeuver.TURN_SHARP_LEFT, NavManeuver.TURN_SHARP_RIGHT ->
                GlyphSpec(GlyphFamily.TURN, side, side * turnAngle(n))
            NavManeuver.TURN_KEEP_LEFT, NavManeuver.TURN_KEEP_RIGHT -> GlyphSpec(GlyphFamily.KEEP, side)
            NavManeuver.TURN_U_TURN_CLOCKWISE, NavManeuver.TURN_U_TURN_COUNTERCLOCKWISE ->
                GlyphSpec(GlyphFamily.U_TURN, if (cw) 1 else -1, clockwise = cw)
            NavManeuver.MERGE_UNSPECIFIED -> GlyphSpec(GlyphFamily.MERGE, -natural)
            NavManeuver.MERGE_LEFT, NavManeuver.MERGE_RIGHT -> GlyphSpec(GlyphFamily.MERGE, side)
            NavManeuver.FORK_LEFT, NavManeuver.FORK_RIGHT -> GlyphSpec(GlyphFamily.FORK, side)
            NavManeuver.FERRY_BOAT -> GlyphSpec(GlyphFamily.FERRY_BOAT)
            NavManeuver.FERRY_TRAIN -> GlyphSpec(GlyphFamily.FERRY_TRAIN)
            NavManeuver.ROUNDABOUT_EXIT_CLOCKWISE, NavManeuver.ROUNDABOUT_EXIT_COUNTERCLOCKWISE ->
                GlyphSpec(GlyphFamily.ROUNDABOUT_EXIT, clockwise = cw)
            else -> when {
                m.isRoundabout -> GlyphSpec(GlyphFamily.ROUNDABOUT, side, roundaboutAngle(n, cw), clockwise = cw)
                n.startsWith("ON_RAMP") || n.startsWith("OFF_RAMP") -> {
                    val family = if (n.startsWith("ON_RAMP")) GlyphFamily.ON_RAMP else GlyphFamily.OFF_RAMP
                    val s = if (side == 0) natural else side
                    when {
                        n.contains("U_TURN") -> GlyphSpec(family, if (cw) 1 else -1, 180.0, clockwise = cw)
                        n.contains("KEEP") -> GlyphSpec(family, s, s * 30.0, keep = true)
                        else -> GlyphSpec(family, s, s * turnAngle(n).let { if (n.endsWith("UNSPECIFIED")) 45.0 else it })
                    }
                }
                else -> GlyphSpec(GlyphFamily.STRAIGHT)
            }
        }
    }

    /**
     * Disegno della manovra [m], centrato nel riquadro 100x100. [roundaboutExit] = numero
     * dell'uscita (`getRoundaboutTurnNumber()`), scritto al centro dell'anello.
     */
    fun shape(
        m: NavManeuver,
        roundaboutExit: Int? = null,
        drivingSide: NavDrivingSide = NavDrivingSide.RIGHT,
    ): GlyphShape = raw(spec(m, drivingSide), roundaboutExit).fitted()

    /** Disegno della specifica senza centratura (per i test e le corsie). */
    fun raw(spec: GlyphSpec, roundaboutExit: Int? = null): GlyphShape {
        val s = if (spec.side == 0) 1 else spec.side
        return when (spec.family) {
            GlyphFamily.STRAIGHT -> arrow(listOf(p(50, 94), p(50, 6)))
            GlyphFamily.TURN -> turn(spec.angleDeg ?: 0.0)
            GlyphFamily.KEEP -> keep(s)
            GlyphFamily.U_TURN -> uTurn(spec.clockwise)
            GlyphFamily.MERGE -> merge(s)
            GlyphFamily.FORK -> fork(s)
            GlyphFamily.ON_RAMP, GlyphFamily.OFF_RAMP -> ramp(spec)
            GlyphFamily.ROUNDABOUT -> roundabout(spec.angleDeg, spec.clockwise, roundaboutExit)
            GlyphFamily.ROUNDABOUT_EXIT -> roundaboutExit(spec.clockwise)
            GlyphFamily.DEPART -> depart()
            GlyphFamily.DESTINATION -> destination(spec.side)
            GlyphFamily.FERRY_BOAT -> ferryBoat()
            GlyphFamily.FERRY_TRAIN -> ferryTrain()
        }
    }

    /**
     * Una direzione di corsia nel riquadro 100x100 (le direzioni della stessa corsia si
     * sovrappongono): in evidenza se [highlighted].
     */
    fun laneShape(shape: NavLaneShape, highlighted: Boolean): GlyphShape {
        val g = when (shape) {
            NavLaneShape.UNKNOWN, NavLaneShape.STRAIGHT -> arrow(listOf(p(50, 94), p(50, 10)))
            NavLaneShape.SLIGHT_LEFT -> turn(-45.0)
            NavLaneShape.SLIGHT_RIGHT -> turn(45.0)
            NavLaneShape.NORMAL_LEFT -> turn(-90.0)
            NavLaneShape.NORMAL_RIGHT -> turn(90.0)
            NavLaneShape.SHARP_LEFT -> turn(-135.0)
            NavLaneShape.SHARP_RIGHT -> turn(135.0)
            NavLaneShape.U_TURN_LEFT -> uTurn(clockwise = false)
            NavLaneShape.U_TURN_RIGHT -> uTurn(clockwise = true)
        }
        return if (highlighted) g else dimAll(g)
    }

    // --- Famiglie ---------------------------------------------------------------------------

    private fun turn(angleDeg: Double): GlyphShape {
        val a = angleDeg * PI / 180.0
        val sharp = abs(angleDeg) > 100
        val joint = p(50, if (sharp) 22 else 48)
        val len = if (sharp) 58.0 else 38.0
        val end = PxPoint(joint.x + len * sin(a), joint.y - len * cos(a))
        // Leggera curva nel gomito: un punto in più a metà fra dritto e svolta
        val bend = PxPoint(joint.x + 8 * sin(a / 2), joint.y - 8 * cos(a / 2))
        val head = if (sharp) 20.0 else HEAD_LEN
        val half = if (sharp) 16.0 else HEAD_HALF
        return arrow(listOf(p(50, 94), PxPoint(joint.x, joint.y + 6), bend, end), headLen = head, headHalf = half)
    }

    private fun keep(side: Int): GlyphShape =
        GlyphShape(strokes = listOf(GlyphStroke(listOf(p(50, 60), p(50, 14)), DIM_W, dim = true))) + keepMain(side)

    private fun keepMain(side: Int): GlyphShape =
        arrow(listOf(p(50, 94), p(50, 64), p(50 + side * 22, 40), p(50 + side * 22, 6)))

    private fun uTurn(clockwise: Boolean): GlyphShape {
        // Antioraria = inversione a sinistra: si sale a destra, si gira sopra, si scende a sinistra
        val side = if (clockwise) -1 else 1
        val up = 50 + side * 18.0
        val down = 50 - side * 18.0
        val pts = ArrayList<PxPoint>()
        pts += PxPoint(up, 94.0)
        pts += PxPoint(up, 42.0)
        val cx = 50.0
        val cy = 42.0
        val r = 18.0
        for (i in 1..12) {
            val t = PI * i / 12.0
            pts += PxPoint(cx + side * r * cos(t), cy - r * sin(t))
        }
        pts += PxPoint(down, 76.0)
        return arrow(pts)
    }

    private fun merge(side: Int): GlyphShape {
        // [side] = verso cui ci si sposta: la strada in cui ci si immette sta da quel lato
        val road = 50 + side * 14.0
        val from = 50 - side * 22.0
        val dim = GlyphStroke(listOf(PxPoint(road, 94.0), PxPoint(road, 46.0)), DIM_W, dim = true)
        val main = arrow(listOf(PxPoint(from, 94.0), PxPoint(from, 70.0), PxPoint(road, 42.0), PxPoint(road, 6.0)))
        return GlyphShape(strokes = listOf(dim)) + main
    }

    private fun fork(side: Int): GlyphShape {
        val split = p(50, 58)
        val other = GlyphStroke(listOf(split, p(50 - side * 26, 30), p(50 - side * 26, 14)), DIM_W, dim = true)
        val main = arrow(listOf(p(50, 94), split, p(50 + side * 26, 30), p(50 + side * 26, 6)))
        return GlyphShape(strokes = listOf(other)) + main
    }

    private fun ramp(spec: GlyphSpec): GlyphShape {
        val side = if (spec.side == 0) 1 else spec.side
        val main = when {
            spec.angleDeg == 180.0 -> uTurn(spec.clockwise)
            spec.keep -> keepMain(side)
            else -> turn(spec.angleDeg ?: (side * 45.0))
        }
        // Contesto: la carreggiata che si lascia (uscita) o quella da cui si sale (entrata)
        val context = if (spec.family == GlyphFamily.OFF_RAMP) {
            GlyphStroke(listOf(p(50, 94), p(50, 10)), DIM_W, dim = true)
        } else {
            GlyphStroke(listOf(p(50 - side * 22, 94), p(50 - side * 22, 10)), DIM_W, dim = true)
        }
        return GlyphShape(strokes = listOf(context)) + main
    }

    private fun roundabout(exitDeg: Double?, clockwise: Boolean, exitNumber: Int?): GlyphShape {
        val cx = 50.0
        val cy = 52.0
        val r = 21.0
        val ring = GlyphCircle(cx, cy, r, DIM_W, dim = true)
        val entry = GlyphStroke(listOf(PxPoint(cx, cy + r + 22), PxPoint(cx, cy + r)), MAIN_W)
        val dir = if (clockwise) 1.0 else -1.0
        val labels = exitNumber?.takeIf { it > 0 }?.let { listOf(GlyphLabel(it.toString(), cx, cy + 1, 24f)) }
            ?: emptyList()
        if (exitDeg == null) {
            // Rotonda senza direzione: anello quasi intero col verso
            val arc = arcPoints(cx, cy, r, 180.0, dir * 300.0)
            return GlyphShape(strokes = listOf(entry), circles = listOf(ring), labels = labels) + arrowHeadOnly(arc, MAIN_W)
        }
        val sweep = if (clockwise) TileMath.normalizeDeg(exitDeg - 180.0) else TileMath.normalizeDeg(180.0 - exitDeg)
        val arc = arcPoints(cx, cy, r, 180.0, dir * sweep)
        val e = exitDeg * PI / 180.0
        val out = PxPoint(cx + (r + 30) * sin(e), cy - (r + 30) * cos(e))
        val arm = arrow(listOf(arc.last(), out), headLen = 20.0, headHalf = 16.0)
        return GlyphShape(
            strokes = listOf(entry, GlyphStroke(arc, MAIN_W)),
            circles = listOf(ring),
            labels = labels,
        ) + arm
    }

    private fun roundaboutExit(clockwise: Boolean): GlyphShape {
        val cx = 50.0
        val cy = 56.0
        val r = 20.0
        val ring = GlyphCircle(cx, cy, r, DIM_W, dim = true)
        val dir = if (clockwise) 1.0 else -1.0
        val start = if (clockwise) -100.0 else 100.0
        val arc = arcPoints(cx, cy, r, start, dir * 80.0)
        val e = (if (clockwise) -20.0 else 20.0) * PI / 180.0
        val out = PxPoint(cx + (r + 34) * sin(e), cy - (r + 34) * cos(e))
        return GlyphShape(strokes = listOf(GlyphStroke(arc, MAIN_W)), circles = listOf(ring)) +
            arrow(listOf(arc.last(), out), headLen = 20.0, headHalf = 16.0)
    }

    private fun depart(): GlyphShape =
        GlyphShape(circles = listOf(GlyphCircle(50.0, 82.0, 10.0, 0f))) + arrow(listOf(p(50, 68), p(50, 8)))

    private fun destination(side: Int): GlyphShape {
        // Segnaposto: anello con la punta in basso; a sinistra o a destra della strada
        val x = 50.0 + side * 16.0
        val pin = GlyphShape(
            circles = listOf(GlyphCircle(x, 36.0, 17.0, 10f)),
            polygons = listOf(GlyphPolygon(listOf(PxPoint(x - 15, 46.0), PxPoint(x + 15, 46.0), PxPoint(x, 80.0)))),
        )
        if (side == 0) return pin
        val road = GlyphStroke(listOf(p(50 - side * 24, 94), p(50 - side * 24, 8)), DIM_W, dim = true)
        return GlyphShape(strokes = listOf(road)) + pin
    }

    private fun ferryBoat(): GlyphShape = GlyphShape(
        polygons = listOf(
            GlyphPolygon(listOf(p(14, 56), p(86, 56), p(72, 76), p(28, 76))),
            GlyphPolygon(listOf(p(34, 34), p(66, 34), p(66, 52), p(34, 52))),
        ),
        strokes = listOf(GlyphStroke(listOf(p(14, 88), p(26, 82), p(38, 88), p(50, 82), p(62, 88), p(74, 82), p(86, 88)), 5f)),
    )

    private fun ferryTrain(): GlyphShape = GlyphShape(
        strokes = listOf(
            GlyphStroke(listOf(p(28, 20), p(72, 20), p(72, 70), p(28, 70), p(28, 20)), 9f),
            GlyphStroke(listOf(p(28, 44), p(72, 44)), 6f),
            GlyphStroke(listOf(p(20, 90), p(80, 90)), 5f),
        ),
        circles = listOf(GlyphCircle(38.0, 80.0, 6.0, 0f), GlyphCircle(62.0, 80.0, 6.0, 0f)),
    )

    // --- Pezzi ------------------------------------------------------------------------------

    /** Linea in evidenza che finisce con una punta di freccia in [points].last(). */
    private fun arrow(
        points: List<PxPoint>,
        width: Float = MAIN_W,
        headLen: Double = HEAD_LEN,
        headHalf: Double = HEAD_HALF,
    ): GlyphShape {
        val head = arrowHead(points, headLen, headHalf)
        val tip = points.last()
        val prev = points[points.size - 2]
        val d = unit(prev, tip)
        // La linea si ferma dentro la punta, così la punta resta affilata
        val stop = PxPoint(tip.x - d.x * (headLen - 4), tip.y - d.y * (headLen - 4))
        val body = points.dropLast(1) + stop
        return GlyphShape(strokes = listOf(GlyphStroke(body, width)), polygons = listOf(head))
    }

    /** Solo la punta, in coda a un arco già disegnato. */
    private fun arrowHeadOnly(points: List<PxPoint>, width: Float): GlyphShape {
        val tip = points.last()
        val d = unit(points[points.size - 2], tip)
        val ext = PxPoint(tip.x + d.x * 12.0, tip.y + d.y * 12.0)
        return GlyphShape(strokes = listOf(GlyphStroke(points, width)), polygons = listOf(arrowHead(listOf(tip, ext), 20.0, 16.0)))
    }

    private fun arrowHead(points: List<PxPoint>, len: Double = HEAD_LEN, half: Double = HEAD_HALF): GlyphPolygon {
        val tip = points.last()
        val d = unit(points[points.size - 2], tip)
        val base = PxPoint(tip.x - d.x * len, tip.y - d.y * len)
        val nx = -d.y
        val ny = d.x
        return GlyphPolygon(
            listOf(
                tip,
                PxPoint(base.x + nx * half, base.y + ny * half),
                PxPoint(base.x - nx * half, base.y - ny * half),
            ),
        )
    }

    /**
     * Punti dell'arco di centro ([cx], [cy]) da [startDeg] per [sweepDeg] (angoli da "su" in senso
     * orario sullo schermo: 90 = destra, 180 = basso).
     */
    internal fun arcPoints(cx: Double, cy: Double, r: Double, startDeg: Double, sweepDeg: Double): List<PxPoint> {
        val steps = max(2, (abs(sweepDeg) / 10.0).toInt())
        return (0..steps).map { i ->
            val a = (startDeg + sweepDeg * i / steps) * PI / 180.0
            PxPoint(cx + r * sin(a), cy - r * cos(a))
        }
    }

    private fun turnAngle(name: String): Double = when {
        name.contains("SLIGHT") -> 45.0
        name.contains("SHARP") -> 135.0
        else -> 90.0
    }

    /** Angolo nominale dell'uscita della rotonda, positivo a destra; null se non specificato. */
    private fun roundaboutAngle(name: String, clockwise: Boolean): Double? = when {
        name.contains("U_TURN") -> if (clockwise) 160.0 else -160.0
        name.contains("STRAIGHT") -> 0.0
        name.contains("SLIGHT_LEFT") -> -45.0
        name.contains("SLIGHT_RIGHT") -> 45.0
        name.contains("SHARP_LEFT") -> -135.0
        name.contains("SHARP_RIGHT") -> 135.0
        name.contains("LEFT") -> -90.0
        name.contains("RIGHT") -> 90.0
        else -> null
    }

    private fun dimAll(g: GlyphShape) = GlyphShape(
        g.strokes.map { it.copy(dim = true) },
        g.polygons.map { it.copy(dim = true) },
        g.circles.map { it.copy(dim = true) },
        g.labels,
    )

    private fun unit(a: PxPoint, b: PxPoint): PxPoint {
        val l = hypot(b.x - a.x, b.y - a.y).takeIf { it > 1e-9 } ?: 1.0
        return PxPoint((b.x - a.x) / l, (b.y - a.y) / l)
    }

    private fun p(x: Int, y: Int) = PxPoint(x.toDouble(), y.toDouble())
}

/** Unione di due disegni: [other] sopra. */
operator fun GlyphShape.plus(other: GlyphShape) = GlyphShape(
    strokes + other.strokes,
    polygons + other.polygons,
    circles + other.circles,
    labels + other.labels,
)
