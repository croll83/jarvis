package com.jarvis.voice.mobile.glasses.nav

import android.graphics.Bitmap

/*
 * Fotogrammi della navigazione per la lente (DESIGN-navigazione.md, 1.3 e 1.4). INTERFACCIA FISSATA:
 * il disegno (NavMapRenderer) li produce, la lente (GlassesLink e NavLensFrames) li manda come
 * LensCard.Kind.NAV o NAV_STRIP.
 */

/**
 * Composizione: [FULL] = mappa a tutto schermo 600x600; [FULL_BUTTON] = la stessa alta 520 per
 * lasciare sotto il tasto "Nascondi" (DESIGN 1.4: "600x520 con un pulsante sotto"), così la
 * colonna immagine più tasto sta nei 600 px della lente senza scorrere; [BAND] e [BAND_BUTTON] =
 * mappa piccola dei tratti dritti (decisione di Marco del 15/12, come la mappa nativa di Meta: la
 * stessa banda in alto, una striscia bassa di mappa e una riga con logo, attribuzione e arrivo,
 * nei primi [contentHeight] = 300 px); [STRIP] = banda in alto 600x150 (sopra la live).
 *
 * La mappa piccola ha la stessa bitmap della piena che sostituisce (600x600 o 600x520), nera sotto
 * i 300 px (review di `e1b17576`, punto 3): il nero è trasparente sul display additivo, quindi sulla
 * lente si vede piccola, ma la colonna immagine più tasto resta identica e il tasto "Nascondi" non
 * salta a ogni cambio di misura; e non conta come il firmware mette una colonna più bassa di 600 px
 * (in alto o al centro, non documentato). Costa 2-3 KiB di JPEG (anteprime: 36,0 contro 38,0 KiB).
 */
enum class NavFrameMode(val width: Int, val height: Int, val contentHeight: Int = height) {
    FULL(600, 600),
    FULL_BUTTON(600, 520),
    BAND(600, 600, 300),
    BAND_BUTTON(600, 520, 300),
    STRIP(600, 150),
    ;

    /** Mappa piccola dei tratti dritti ([BAND] o [BAND_BUTTON]). */
    val small: Boolean get() = this == BAND || this == BAND_BUTTON

    companion object {
        /** Mappa piena o piccola, con o senza il tasto sotto. */
        fun lens(small: Boolean, button: Boolean): NavFrameMode = when {
            small && button -> BAND_BUTTON
            small -> BAND
            button -> FULL_BUTTON
            else -> FULL
        }
    }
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
    /** Scala della bitmap rispetto a [NavFrameMode] (1 = piena, sotto 1 = fotogramma ridotto). */
    val scale: Float = 1f,
    /** Metri di avanzamento stimato disegnati ([NavPredict]), 0 = posizione del fix. */
    val advancedM: Int = 0,
)

/**
 * Come disegnare un fotogramma (DESIGN-navigazione.md, sezione 9).
 *  - [leadMs]: ritardo da compensare, si disegna per `nowMs + leadMs` ([NavPredict]);
 *  - [style]: vista 3D e guadagno dei tile ([NavMapStyle]);
 *  - [scale]: bitmap più piccola (es. 0,8 = 480x416 per FULL_BUTTON e BAND_BUTTON) col
 *    collegamento lento.
 */
data class NavRenderOptions(
    val leadMs: Long = 0L,
    val style: NavMapStyle = NavMapStyle(),
    val scale: Float = 1f,
)

/**
 * Un fotogramma: [bitmap] OPACA (`setHasAlpha(false)`, nero pieno dove non c'è niente: sul display
 * additivo il nero è trasparente, e l'SDK DAT la manda in JPEG 85 invece che in PNG), misura
 * [NavFrameMode.width] x [NavFrameMode.height] per [NavFrameInfo.scale].
 */
class NavFrame(val bitmap: Bitmap, val info: NavFrameInfo)

/**
 * Disegna la navigazione. Implementazione: [NavMapRenderer], istanza unica da [Nav.renderer].
 *
 * Contratto dei buffer: il renderer tiene [BUFFERS] bitmap per modo. Non ridisegna mai la bitmap
 * dell'ultimo fotogramma adottato ([adopt]: la card di navigazione corrente) né quella
 * dell'ultimo mandato ([markSent]: la card sulla lente, che il pilota può rimandare); i fotogrammi
 * non adottati si riusano subito. Il DAT legge la bitmap in modo asincrono durante `sendContent`
 * (la comprime su un suo dispatcher): il pilota manda solo card adottate, una per volta.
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
     * fotogramma di testo ("Calcolo il percorso", "Sei arrivato", messaggio d'errore). [options]:
     * anticipo, vista e scala.
     */
    fun render(state: NavState, fix: NavFix?, mode: NavFrameMode, nowMs: Long, options: NavRenderOptions = NavRenderOptions()): NavFrame?

    /**
     * Il fotogramma [info] è stato mandato alla lente: da qui ripartono [NavFrameInfo.shiftSincePx]
     * e [NavFrameInfo.rotationSinceDeg] per quel modo.
     */
    fun markSent(info: NavFrameInfo)

    /**
     * Il fotogramma [info] è diventato la card di navigazione corrente: la sua bitmap non si
     * ridisegna finché non ne viene adottato un altro dello stesso modo.
     */
    fun adopt(info: NavFrameInfo)

    /**
     * Come [render] ma restituisce una COPIA della bitmap, fatta sotto lo stesso lock del disegno
     * (anteprima della schermata di debug a servizio spento). Mai dal thread principale.
     */
    fun snapshot(state: NavState, fix: NavFix?, mode: NavFrameMode, nowMs: Long, options: NavRenderOptions = NavRenderOptions()): NavFrame?

    /** Libera le bitmap (fine navigazione). Il [render] successivo le ricrea. */
    fun release()

    /** Contatori per il log della navigazione (bitmap tenute, fotogrammi), 0.7.3. */
    fun debugCounters(): String = ""

    companion object {
        /** Bitmap per modo: adottata, mandata, più una libera per disegnare. */
        const val BUFFERS = 3
    }
}
