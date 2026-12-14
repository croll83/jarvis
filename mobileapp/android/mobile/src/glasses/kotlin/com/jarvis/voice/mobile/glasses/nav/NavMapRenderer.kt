package com.jarvis.voice.mobile.glasses.nav

import android.app.Application

/**
 * [NavFrameSource] su Canvas (DESIGN-navigazione.md, 1.3; compito 6 di N0): tile ruotati nella
 * direzione di marcia, percorso, posizione, freccia della manovra (ManeuverGlyphs), banda alta e
 * bassa, attribuzione.
 *
 * SEGNAPOSTO della base: non disegna niente. Lo riempie l'agente del disegno, tenendo il
 * costruttore `(Application, MapTileSource)` che [Nav.renderer] usa.
 */
class NavMapRenderer(
    private val app: Application,
    private val tiles: MapTileSource,
) : NavFrameSource {

    override fun render(state: NavState, fix: NavFix?, mode: NavFrameMode, nowMs: Long): NavFrame? = null

    override fun markSent(info: NavFrameInfo) = Unit

    override fun release() = Unit
}
