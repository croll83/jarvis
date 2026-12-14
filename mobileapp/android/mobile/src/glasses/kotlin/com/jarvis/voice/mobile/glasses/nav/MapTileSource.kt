package com.jarvis.voice.mobile.glasses.nav

import android.graphics.Bitmap

/*
 * Tile 2D di Google Map Tiles API (DESIGN-navigazione.md, 1.3). INTERFACCIA FISSATA: la usa solo il
 * disegno, ma la schermata di debug e la strumentazione leggono [MapTileSource.stats].
 */

/** Tile in coordinate Web Mercator (schema XYZ di `.../v1/2dtiles/{z}/{x}/{y}`). */
data class TileKey(val z: Int, val x: Int, val y: Int)

/** Stato della sorgente: [READY] = sessione valida; gli altri dicono perché non ci sono tile. */
enum class TileSourceStatus {
    /** Nessuna sessione ancora chiesta. */
    IDLE,
    READY,
    /** `maps_api_key` vuota. */
    MISSING_KEY,
    /** 403 dalla chiave (restrizioni Android, certificato diverso da quello registrato). */
    FORBIDDEN,
    /** `createSession` fallita per rete o 5xx: si riprova. */
    SESSION_FAILED,
    /** Quota giornaliera finita (429). */
    QUOTA,
}

/** Contatori per M4 e per la riga `JarvisNav` (compito 11). Dall'avvio della sorgente. */
data class TileStats(
    val requests: Long = 0,
    val cacheHits: Long = 0,
    val downloaded: Long = 0,
    val failed: Long = 0,
    val bytes: Long = 0,
    val sessions: Long = 0,
)

/**
 * Sorgente dei tile. Implementazione: [HttpMapTileSource], istanza unica da [Nav.tiles].
 *
 * Regole (DESIGN 1.3 e `PROGETTO-maps-display.md` sezione F): sessione `createSession` con stile
 * monocromatico, token salvato e rinnovato a scadenza o a un 4xx; cache SOLO in memoria (LRU),
 * niente prefetch oltre la vista, niente copie su disco; chiamate REST con
 * [NavKeys.androidHeaders] (senza, la chiave ristretta ad Android dà 403). Coordinate e URL con
 * la chiave mai nei log.
 */
interface MapTileSource {

    /** Lato in pixel dei tile restituiti (256, o 512 con `scale` e `highDpi`). */
    val tileSizePx: Int

    fun status(): TileSourceStatus

    /**
     * Tile dalla cache di memoria, senza mai bloccare; se manca, lo mette in coda di download e dà
     * null (il disegno lo lascia nero e lo trova al fotogramma dopo). Thread-safe.
     */
    fun cached(key: TileKey): Bitmap?

    /**
     * Tile dalla cache di memoria e basta: niente download, niente contatori. Per coprire un tile
     * mancante con il padre o i figli già scaricati. Thread-safe.
     */
    fun peek(key: TileKey): Bitmap?

    /** Scarica [key] (o lo prende dalla cache); null su errore. Per la schermata di debug e i test. */
    suspend fun fetch(key: TileKey): Bitmap?

    /**
     * Attribuzione ("Map data ©2026 Google") per l'area visibile, dall'ultima richiesta `viewport`;
     * vuota finché non c'è. La banda in basso la scrive dritta anche con la mappa ruotata.
     */
    fun attribution(): String

    /**
     * Chiede l'attribuzione per l'area [zoom] e riquadro ([north], [south], [east], [west]) in gradi.
     * Al più una richiesta in volo; il disegno la chiama quando l'area cambia di molto.
     */
    fun requestAttribution(zoom: Int, north: Double, south: Double, east: Double, west: Double)

    fun stats(): TileStats

    /** Svuota la cache e ferma i download (fine navigazione). La sessione resta salvata. */
    fun clear()
}
