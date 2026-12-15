package com.jarvis.voice.mobile.glasses.nav

/**
 * Vista "3D" della mappa (DESIGN-navigazione.md, sezione 9): il piano della strada visto inclinato,
 * con la direzione di marcia in alto, come la vista di guida di Google Maps. Matematica pura, test
 * JVM.
 *
 * Coordinate del suolo (gx, gy): pixel della vista piatta intorno alla posizione, gx a destra, gy
 * negativa in avanti (come lo schermo, y verso il basso), già ruotati e scalati come la mappa 2D.
 * L'omografia porta il suolo sullo schermo:
 *
 *     w  = 1 - gy / d0
 *     x' = cx + gx / w
 *     y' = hy + (anchorY - hy) / w
 *
 * Alla posizione (gy = 0) la scala orizzontale è 1, quella verticale `(anchorY - hy) / d0`
 * ([COMPRESSION], circa il seno dell'inclinazione: 0,55 = circa 55 gradi dalla verticale); in avanti
 * tutto rimpicciolisce verso l'orizzonte [horizonY], mai raggiunto. Matrice 3x3 per righe, come
 * `android.graphics.Matrix.setValues`: `[1, -cx/d0, cx, 0, -hy/d0, anchorY, 0, -1/d0, 1]`.
 *
 * Parametri di partenza [NON VERIFICATO], da tarare in P2: orizzonte al 3% dell'area della mappa,
 * posizione all'80%, compressione 0,55. Vista alleggerita (sezione 9.8): tile del livello della
 * vista fino a [NEAR_D0] volte d0 avanti, poi uno in meno fino a [FAR_D0] e due in meno oltre,
 * a metà risoluzione e più scuri; nero pieno fino a [FADE_START] dell'area, poi sfumatura fino a
 * [FADE_END] (il bordo dei tile non si vede e il lontano non pesa nel JPEG); i tile si
 * fermano dove comincia il nero pieno (al più [MAX_AHEAD_D0] volte d0).
 */
class GroundProjection(
    val cx: Float,
    val anchorY: Float,
    val horizonY: Float,
    val d0: Float,
) {
    init {
        require(d0 > 0f && anchorY > horizonY) { "proiezione non valida" }
    }

    /** Matrice 3x3 per righe (ordine di `Matrix.setValues`). */
    val matrix: FloatArray = floatArrayOf(
        1f, -cx / d0, cx,
        0f, -horizonY / d0, anchorY,
        0f, -1f / d0, 1f,
    )

    /** Scala (orizzontale) a [gy]: 1 alla posizione, sotto 1 in avanti. */
    fun scaleAt(gy: Float): Float = 1f / (1f - gy / d0)

    /** Suolo -> schermo; null dietro la camera (gy >= d0). */
    fun project(gx: Float, gy: Float): PxPoint? {
        val w = 1.0 - gy / d0
        if (w <= EPS) return null
        return PxPoint(cx + gx / w, horizonY + (anchorY - horizonY) / w)
    }

    /** Schermo -> suolo; null sopra l'orizzonte (sy <= hy). */
    fun unproject(sx: Float, sy: Float): PxPoint? {
        val dy = sy - horizonY
        if (dy <= EPS) return null
        val w = (anchorY - horizonY) / dy.toDouble()
        val gy = d0 * (1.0 - w)
        return PxPoint((sx - cx) * w, gy)
    }

    /** Riga dello schermo del suolo a [gy] avanti. */
    fun screenY(gy: Float): Float = (horizonY + (anchorY - horizonY) / (1.0 - gy / d0)).toFloat()

    /**
     * Quadrilatero del suolo (coordinate del suolo) visto fra la riga [bottomY] dello schermo e
     * [aheadPx] avanti, largo quanto lo schermo [left]..[right]. Ordine: vicino sinistra, vicino
     * destra, lontano destra, lontano sinistra. Per i tile da scaricare.
     */
    fun groundQuad(left: Float, right: Float, bottomY: Float, aheadPx: Float): List<PxPoint> =
        groundBand(left, right, unproject(cx, bottomY)?.y ?: 0.0, -aheadPx.toDouble())

    /** Fascia del suolo fra [nearGy] e [farGy] (gy negativa in avanti) larga quanto lo schermo. */
    fun groundBand(left: Float, right: Float, nearGy: Double, farGy: Double): List<PxPoint> {
        val wn = 1.0 - nearGy / d0
        val wf = 1.0 - farGy / d0
        return listOf(
            PxPoint((left - cx) * wn, nearGy),
            PxPoint((right - cx) * wn, nearGy),
            PxPoint((right - cx) * wf, farGy),
            PxPoint((left - cx) * wf, farGy),
        )
    }

    companion object {
        const val HORIZON = 0.03f
        const val ANCHOR = 0.80f
        const val COMPRESSION = 0.55f
        /** Tile al più fino a tante volte d0 in avanti (di solito finiscono prima, a [FADE_START]). */
        const val MAX_AHEAD_D0 = 3f
        /**
         * Oltre tante volte d0 i tile sono di un livello in meno (un quarto dei tile), oltre
         * [FAR_D0] di due: lontano la prospettiva rimpicciolisce la mappa e il dettaglio fine
         * diventa rumore che il JPEG paga caro (sezione 9.8).
         */
        const val NEAR_D0 = 0.2f
        const val FAR_D0 = 1.0f
        /**
         * Sfumatura nera sopra le strade (non sopra percorso e freccia), in frazione dell'area
         * della mappa dall'alto: nero pieno fino a [FADE_START] (circa 1,4 d0 davanti), poi
         * luminosità t^[FADE_POWER] fino a [FADE_END] (circa 0,65 d0). Più vicina che nella prima
         * 0.7.1 (nero fino a 3 d0, fine al 45%): il JPEG pesa quasi tutto nel suolo compresso
         * (sezione 9.8). Non più forte di così: la mappa piena porta la manovra a circa 0,8-1 d0
         * davanti, e la rotonda o l'incrocio lì devono restare visibili (review della 9.8: con
         * 32-72% e t^1,5 a 1 d0 restava il 12% della luminosità e la rotonda spariva).
         */
        const val FADE_START = 0.35f
        const val FADE_END = 0.50f
        const val FADE_POWER = 1.0f
        private const val EPS = 1e-6

        /**
         * Mappa piccola dei tratti dritti (NavFrameMode.BAND, striscia di circa 114 px): stessa
         * compressione, posizione un po' più in alto (la freccia resta tutta sopra la riga in
         * basso), orizzonte sopra la striscia (nascosto dalla banda in alto: niente cielo nero
         * sprecato, il suolo arriva fino in cima, circa 2,5 d0 avanti) e sfumatura dalla cima della
         * striscia fino a [BAND_FADE_END].
         */
        const val BAND_HORIZON = -0.30f
        const val BAND_ANCHOR = 0.76f
        const val BAND_FADE_START = 0f
        const val BAND_FADE_END = 0.62f
        /** Luminosità t^[BAND_FADE_POWER] nella piccola (tratti dritti, nessuna manovra vicina da mostrare). */
        const val BAND_FADE_POWER = 1.5f

        /** Proiezione per l'area della mappa [top]..[bottom], larga [width]. */
        fun forMap(top: Float, bottom: Float, width: Float): GroundProjection = forArea(top, bottom, width, HORIZON, ANCHOR)

        /** Proiezione per la striscia della mappa piccola [top]..[bottom] ([BAND_HORIZON], [BAND_ANCHOR]). */
        fun forBand(top: Float, bottom: Float, width: Float): GroundProjection =
            forArea(top, bottom, width, BAND_HORIZON, BAND_ANCHOR)

        private fun forArea(top: Float, bottom: Float, width: Float, horizon: Float, anchor: Float): GroundProjection {
            val h = bottom - top
            val hy = top + horizon * h
            val ay = top + anchor * h
            return GroundProjection(width / 2f, ay, hy, (ay - hy) / COMPRESSION)
        }
    }
}
