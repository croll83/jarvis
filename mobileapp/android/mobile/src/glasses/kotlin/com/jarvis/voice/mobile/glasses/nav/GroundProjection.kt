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
 * posizione all'80%, compressione 0,55; tile fino a [MAX_AHEAD_D0] volte d0 avanti, quelli oltre
 * [NEAR_D0] volte d0 a un livello in meno; nero pieno fino alla riga dei tile più lontani, poi
 * sfumatura fino al [FADE_END] dell'area (il bordo dei tile non si vede).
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
        /** Tile fino a tante volte d0 in avanti; oltre, la sfumatura copre comunque. */
        const val MAX_AHEAD_D0 = 3f
        /** Oltre tante volte d0 i tile sono di un livello in meno (un quarto dei tile). */
        const val NEAR_D0 = 1.5f
        /** Fine della sfumatura nera dall'orizzonte, in frazione dell'area della mappa. */
        const val FADE_END = 0.45f
        private const val EPS = 1e-6

        /**
         * Mappa piccola dei tratti dritti (NavFrameMode.BAND, striscia di circa 114 px): stessa
         * compressione, posizione un po' più in alto (la freccia resta tutta sopra la riga in
         * basso), orizzonte sopra la striscia (nascosto dalla banda in alto: niente cielo nero
         * sprecato, il suolo arriva fino in cima, circa 2,5 d0 avanti) e sfumatura più corta.
         */
        const val BAND_HORIZON = -0.30f
        const val BAND_ANCHOR = 0.76f
        const val BAND_FADE_END = 0.24f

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
