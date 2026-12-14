package com.jarvis.voice.mobile.glasses.nav

import android.graphics.Bitmap

/*
 * Fotogrammi della navigazione per la lente (DESIGN-navigazione.md, 1.3 e 1.4). INTERFACCIA FISSATA:
 * il disegno (NavMapRenderer) li produce, la lente (GlassesLink e NavLensFrames) li manda come
 * LensCard.Kind.NAV o NAV_STRIP.
 */

/** Composizione: [FULL] = mappa a tutto schermo 600x600, [STRIP] = banda in alto 600x150. */
enum class NavFrameMode(val width: Int, val height: Int) {
    FULL(600, 600),
    STRIP(600, 150),
}

/**
 * Dati di un fotogramma senza la bitmap, per la cadenza di invio (logica pura, test JVM) e per i
 * log. Niente coordinate: [textKey] contiene solo testo già sulla lente (manovra, distanza
 * arrotondata, via, stato, minuto dell'ETA).
 */
data class NavFrameInfo(
    /** Numero del fotogramma, crescente per tutta la vita del renderer, condiviso fra i modi. */
    val seq: Long,
    val mode: NavFrameMode,
    /** Tempo di disegno sul Canvas (M6). */
    val drawMs: Long,
    /**
     * Tutto ciò che, se cambia, merita un invio subito: passo, distanza ARROTONDATA come scritta,
     * via, uscita, "Ricalcolo", "GPS debole", ETA al minuto.
     */
    val textKey: String,
    /** Spostamento della mappa in pixel dello schermo dall'ultimo fotogramma segnato con [NavFrameSource.markSent]. */
    val shiftSincePx: Float,
    /** Rotazione della mappa in gradi dall'ultimo fotogramma segnato con [NavFrameSource.markSent]. */
    val rotationSinceDeg: Float,
    /** In movimento (velocità sopra 1 m/s): con la mappa che scorre si manda almeno ogni 3 s. */
    val moving: Boolean,
    /** Tile che mancavano in cache al momento del disegno (disegnati come nero). */
    val tilesMissing: Int = 0,
)

/**
 * Un fotogramma: [bitmap] OPACA (`setHasAlpha(false)`, nero pieno dove non c'è niente: sul display
 * additivo il nero è trasparente, e l'SDK DAT la manda in JPEG 85 invece che in PNG), misura
 * [NavFrameMode.width] x [NavFrameMode.height].
 */
class NavFrame(val bitmap: Bitmap, val info: NavFrameInfo)

/**
 * Disegna la navigazione. Implementazione: [NavMapRenderer], istanza unica da [Nav.renderer].
 *
 * Contratto dei buffer: il renderer tiene [BUFFERS] bitmap per modo e le usa a rotazione; la
 * bitmap restituita resta intatta per le successive [BUFFERS] - 1 chiamate di [render] con lo
 * stesso modo. Il DAT legge la bitmap in modo asincrono durante `sendContent` (la comprime su un
 * suo dispatcher): chi manda non deve avere in volo più di [BUFFERS] - 1 fotogrammi dello stesso
 * modo (il pilota della lente ne ha al più uno).
 *
 * Thread: [render] e [markSent] da un solo thread alla volta, mai il principale (disegno fino a
 * decine di ms); i tile mancanti si scaricano in background ([MapTileSource]) e compaiono al
 * fotogramma dopo.
 */
interface NavFrameSource {

    /**
     * Disegna [state] con la posizione [fix] (null = ultima nota o nessuna) in [mode]. [nowMs] in
     * `SystemClock.elapsedRealtime()`, per l'età del fix e le animazioni. Null solo per
     * [NavState.Idle]; [NavState.Routing], [NavState.Arrived] e [NavState.Error] danno un
     * fotogramma di testo ("Calcolo il percorso", "Sei arrivato", messaggio d'errore).
     */
    fun render(state: NavState, fix: NavFix?, mode: NavFrameMode, nowMs: Long): NavFrame?

    /**
     * Il fotogramma [info] è stato mandato alla lente: da qui ripartono [NavFrameInfo.shiftSincePx]
     * e [NavFrameInfo.rotationSinceDeg] per quel modo.
     */
    fun markSent(info: NavFrameInfo)

    /** Libera le bitmap (fine navigazione). Il [render] successivo le ricrea. */
    fun release()

    companion object {
        /** Bitmap per modo a rotazione (doppio buffer più una di margine). */
        const val BUFFERS = 3
    }
}
