package com.jarvis.voice.glasses

/**
 * Parti della fotocamera degli occhiali senza Android né DAT, testabili in JVM: lettura dei
 * fotogrammi YUV dello stream, dimensioni della foto per l'hub, quale immagine dare a uno
 * `snapshot`.
 */
object CameraFrames {

    /**
     * Perché la fotocamera degli occhiali non va nell'offer (`video:false`), null = va. In ordine:
     * preferenza dell'app, registrazione di Jarvis in Meta AI, permesso fotocamera in Meta AI
     * (concesso dalla configurazione guidata o dalle impostazioni degli occhiali).
     */
    fun unavailableReason(enabled: Boolean, registration: Registration, permission: CameraPermission): String? = when {
        !enabled -> "fotocamera spenta nelle impostazioni dell'app"
        registration != Registration.REGISTERED -> "Jarvis non registrata in Meta AI ($registration)"
        permission == CameraPermission.DENIED -> "permesso fotocamera negato in Meta AI"
        permission != CameraPermission.GRANTED -> "permesso fotocamera in Meta AI non letto o non ancora chiesto"
        else -> null
    }

    /** Lato lungo della foto nitida (capturePhoto) mandata all'hub: circa 1024 px (DAT-FASE0.md (a)10). */
    const val PHOTO_MAX_SIDE = 1024

    /**
     * (stride, sliceHeight) di un fotogramma YUV 4:2:0 lungo [size] byte (stride * slice * 3 / 2,
     * uguale per I420 e NV12): prima quello senza margini, poi il più piccolo allineato a 16, 32,
     * 64 o 128. null = nessuno torna. Fase 0 (T4/T5): LOW, MEDIUM e HIGH arrivano sempre senza
     * margini (360x640, 504x896, 720x1280 con buffer = w * h * 1,5), ma l'SDK non dà lo stride.
     */
    fun guessLayout(w: Int, h: Int, size: Int): Pair<Int, Int>? {
        if (w <= 0 || h <= 0) return null
        fun up(v: Int, a: Int) = (v + a - 1) / a * a
        val strides = (listOf(w) + listOf(16, 32, 64, 128).map { up(w, it) }).distinct()
        val slices = (listOf(h) + listOf(16, 32, 64, 128).map { up(h, it) }).distinct()
        val found = mutableListOf<Pair<Int, Int>>()
        for (st in strides) for (sl in slices) if (st.toLong() * sl * 3 / 2 == size.toLong()) found.add(st to sl)
        return found.minByOrNull { it.first.toLong() * it.second }
    }

    /**
     * Fotogramma I420 (piani Y, U, V; crominanza con passo stride/2) in NV21 compatto (Y, poi V e U
     * alternati), il formato che YuvImage comprime in JPEG. Fase 0 (T4): lo stream del DAT è I420;
     * letto come NV12 dà colori sbagliati. null = buffer troppo corto.
     */
    fun i420ToNv21(src: ByteArray, w: Int, h: Int, stride: Int = w, slice: Int = h): ByteArray? {
        if (w <= 0 || h <= 0 || stride < w || slice < h) return null
        val ySize = w * h
        val cw = w / 2
        val ch = h / 2
        val cStride = stride / 2
        val uOff = stride * slice
        val vOff = uOff + cStride * (slice / 2)
        val need = vOff + cStride * (ch - 1) + cw
        if (src.size < need || src.size < stride * (h - 1) + w) return null
        val out = ByteArray(ySize + 2 * cw * ch)
        if (stride == w) {
            System.arraycopy(src, 0, out, 0, ySize)
        } else {
            for (r in 0 until h) System.arraycopy(src, r * stride, out, r * w, w)
        }
        var o = ySize
        for (r in 0 until ch) {
            val ur = uOff + r * cStride
            val vr = vOff + r * cStride
            for (c in 0 until cw) {
                out[o++] = src[vr + c]
                out[o++] = src[ur + c]
            }
        }
        return out
    }

    /** Dimensioni scalate perché il lato lungo sia al più [maxSide] (mai ingrandite), proporzioni uguali. */
    fun scaledSize(w: Int, h: Int, maxSide: Int = PHOTO_MAX_SIDE): Pair<Int, Int> {
        if (w <= 0 || h <= 0) return w to h
        val long = maxOf(w, h)
        if (long <= maxSide) return w to h
        val f = maxSide.toDouble() / long
        return maxOf(1, Math.round(w * f).toInt()) to maxOf(1, Math.round(h * f).toInt())
    }

    /**
     * `inSampleSize` di BitmapFactory (potenza di 2) perché la decodifica abbia il lato lungo non
     * sotto [targetSide] ma senza sprechi; null = dimensioni illeggibili o lato oltre [maxSource]
     * (immagine da rifiutare prima di decodificarla).
     */
    fun sampleSize(w: Int, h: Int, targetSide: Int, maxSource: Int): Int? {
        if (w <= 0 || h <= 0 || w > maxSource || h > maxSource) return null
        var sample = 1
        while (maxOf(w, h) / (sample * 2) >= targetSide) sample *= 2
        return sample
    }

    /** Da dove prendere l'immagine di uno `snapshot` dell'hub. */
    enum class Source {
        /** La foto nitida scattata col tasto di cattura poco fa. */
        DETAIL,
        /** L'ultimo fotogramma della fotocamera pronta nella live (più giovane di [LATEST_MAX_AGE_MS]). */
        LATEST,
        /** Un fotogramma dello stream MEDIUM (aperto al bisogno, poi tenuto caldo). */
        STREAM;

        /** Valore di `src` nel `frame` per l'hub. */
        val wire: String get() = name.lowercase()
    }

    /** Ultimo fotogramma della fotocamera pronta: vale per lo `snapshot` se più giovane di tanto. */
    const val LATEST_MAX_AGE_MS = 1_500L

    /** Tetto dello `snapshot` dell'app (l'hub aspetta 10 s, poi tiene un fotogramma tardivo 10 s). */
    const val SNAPSHOT_BUDGET_MS = 9_000L

    /** Tempo dello `snapshot`: `budget_ms` dell'hub, ma mai oltre [SNAPSHOT_BUDGET_MS]; null o <= 0 = il tetto. */
    fun effectiveBudget(budgetMs: Long?): Long =
        if (budgetMs == null || budgetMs <= 0) SNAPSHOT_BUDGET_MS else minOf(SNAPSHOT_BUDGET_MS, budgetMs)

    /**
     * Ordine della 2.1 (DESIGN-fase3-4.md): foto nitida del tasto di cattura se più giovane di
     * [DETAIL_TTL_MS], poi l'ultimo fotogramma della fotocamera pronta se più giovane di
     * [LATEST_MAX_AGE_MS] ([latestAgeMs] null = fotocamera non pronta o nessun fotogramma), poi lo
     * stream.
     */
    fun source(detailAgeMs: Long?, latestAgeMs: Long?): Source = when {
        detailAgeMs != null && detailAgeMs in 0 until DETAIL_TTL_MS -> Source.DETAIL
        latestAgeMs != null && latestAgeMs in 0..LATEST_MAX_AGE_MS -> Source.LATEST
        else -> Source.STREAM
    }

    /** Fotogrammi al secondo da provare per la fotocamera pronta: 2, poi 7, poi 15 se il DAT li rifiuta. */
    val HOLD_FPS = listOf(2, 7, 15)

    /** Foto nitida ancora valida per la domanda che segue il tasto di cattura. */
    const val DETAIL_TTL_MS = 30_000L

    /**
     * [detailAgeMs] = età della foto nitida (null = nessuna). La foto del tasto di cattura vale per
     * [DETAIL_TTL_MS]: chi l'ha scattata sta per chiedere di quella; dopo, il fotogramma dello
     * stream, più veloce (e un `capturePhoto` a freddo costa 4,5-7 s, oltre i 5 s dell'hub).
     */
    fun source(detailAgeMs: Long?): Source =
        if (detailAgeMs != null && detailAgeMs in 0 until DETAIL_TTL_MS) Source.DETAIL else Source.STREAM
}
