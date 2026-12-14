package com.jarvis.voice.mobile.glasses.nav

import android.app.Application
import android.content.Context

/**
 * Istanze uniche della navigazione, per processo. INTERFACCIA FISSATA: chi usa la navigazione
 * (GlassesLink, schermata di debug, telecomando) passa sempre di qui e vede solo le interfacce
 * [NavEngine], [MapTileSource], [NavFrameSource]. I costruttori delle implementazioni sono fissati
 * anche loro: `GoogleNavEngine(Application)`, `HttpMapTileSource(Application)`,
 * `NavMapRenderer(Application, MapTileSource)`.
 */
object Nav {

    @Volatile private var engine: NavEngine? = null
    @Volatile private var tiles: MapTileSource? = null
    @Volatile private var renderer: NavFrameSource? = null

    fun engine(context: Context): NavEngine =
        engine ?: synchronized(this) { engine ?: GoogleNavEngine(app(context)).also { engine = it } }

    fun tiles(context: Context): MapTileSource =
        tiles ?: synchronized(this) { tiles ?: HttpMapTileSource(app(context)).also { tiles = it } }

    fun renderer(context: Context): NavFrameSource =
        renderer ?: synchronized(this) {
            renderer ?: NavMapRenderer(app(context), tiles(context)).also { renderer = it }
        }

    private fun app(context: Context): Application = context.applicationContext as Application
}
