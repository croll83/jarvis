package com.jarvis.voice.mobile.glasses.nav

import android.app.Application
import android.content.Context
import com.jarvis.voice.mobile.glasses.NavNotification

/**
 * Istanze uniche della navigazione, per processo. INTERFACCIA FISSATA: chi usa la navigazione
 * (GlassesLink, schermate della navigazione, telecomando) passa sempre di qui e vede solo le interfacce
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

    @Volatile private var previewRenderer: NavFrameSource? = null

    /**
     * Disegno per l'anteprima della lente (Sviluppo) col servizio spento: un'istanza sua,
     * così zoom, direzione e previsione del pilota della lente non si mescolano con quelli
     * dell'anteprima (0.7.3). Stessi tile.
     */
    fun previewRenderer(context: Context): NavFrameSource =
        previewRenderer ?: synchronized(this) {
            previewRenderer ?: NavMapRenderer(app(context), tiles(context)).also { previewRenderer = it }
        }

    /**
     * Anteprima chiusa: il disegno suo va al GC con le sue bitmap (fino a circa 13 MB, review della
     * 0.7.3, punto 9). Niente `release()`: svuoterebbe anche la cache dei tile della lente.
     */
    fun dropPreviewRenderer() {
        synchronized(this) { previewRenderer = null }
    }

    @Volatile private var favorites: NavFavoritesStore? = null
    @Volatile private var recents: NavRecents? = null
    @Volatile private var quota: NavQuota? = null

    /** Preferiti: un solo elenco per schermate, home e navigazione a voce. */
    fun favorites(context: Context): NavFavoritesStore =
        favorites ?: synchronized(this) { favorites ?: NavFavoritesStore(NavPrefs(app(context)).storage).also { favorites = it } }

    fun recents(context: Context): NavRecents =
        recents ?: synchronized(this) { recents ?: NavRecents(NavPrefs(app(context)).storage).also { recents = it } }

    /** Richieste a Google fatte oggi, dal telefono e a voce. */
    fun quota(context: Context): NavQuota =
        quota ?: synchronized(this) { quota ?: NavQuota(NavPrefs(app(context)).storage).also { quota = it } }

    @Volatile private var trips: NavTripClient? = null

    /** Distanza e tempo su strada, con la sua cache. */
    fun trips(context: Context): NavTripClient =
        trips ?: synchronized(this) { trips ?: NavTripClient(app(context)).also { trips = it } }

    // ── partenze dal telefono ─────────────────────────────────────────────

    /**
     * Ogni partenza chiesta toccando il telefono (Avvia, Riprendi, notifica "tocca per partire").
     * Prima toglie le partenze rimaste in sospeso: senza, un pinch sulla conferma a voce ancora sulla
     * lente, o la notifica di prima, cambierebbero destinazione senza chiedere. Thread principale.
     */
    fun startFromPhone(context: Context, destination: NavDestination, mode: NavTravelMode) {
        NavVoiceFlow.peek()?.onPhoneStart()
        dropPendingNotices(context)
        engine(context).start(destination, mode)
    }

    /** Come [startFromPhone], col simulatore (Sviluppo). */
    fun simulateFromPhone(context: Context, simulation: NavSimulation) {
        NavVoiceFlow.peek()?.onPhoneStart()
        NavStartActivity.forget()
        NavNotification.cancelNeedsPhone(context)
        engine(context).startSimulated(simulation)
    }

    /** Parte una navigazione nuova: le notifiche per farne partire un'altra non valgono più. */
    fun dropPendingNotices(context: Context) {
        NavStartActivity.forget()
        NavNotification.cancelNeedsPhone(context)
        NavNotification.cancelInterrupted(context)
    }

    private fun app(context: Context): Application = context.applicationContext as Application
}
