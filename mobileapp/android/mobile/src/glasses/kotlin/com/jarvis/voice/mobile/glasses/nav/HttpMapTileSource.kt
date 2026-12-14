package com.jarvis.voice.mobile.glasses.nav

import android.app.Application
import android.graphics.Bitmap

/**
 * [MapTileSource] su Map Tiles API via OkHttp (DESIGN-navigazione.md, 1.3; compito 5 di N0).
 *
 * SEGNAPOSTO della base: nessun tile. Lo riempie l'agente del disegno, tenendo il costruttore
 * `(Application)` che [Nav.tiles] usa.
 */
class HttpMapTileSource(private val app: Application) : MapTileSource {

    override val tileSizePx: Int = 256

    override fun status(): TileSourceStatus =
        if (NavKeys.hasMapsApiKey(app)) TileSourceStatus.IDLE else TileSourceStatus.MISSING_KEY

    override fun cached(key: TileKey): Bitmap? = null

    override suspend fun fetch(key: TileKey): Bitmap? = null

    override fun attribution(): String = ""

    override fun requestAttribution(zoom: Int, north: Double, south: Double, east: Double, west: Double) = Unit

    override fun stats(): TileStats = TileStats()

    override fun clear() = Unit
}
