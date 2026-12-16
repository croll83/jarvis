package com.jarvis.voice.mobile.glasses.nav

import android.app.Activity
import kotlinx.coroutines.flow.StateFlow

/** Percorso in calcolo ([NavEngine.computing]). toString senza nomi né coordinate. */
data class NavComputing(val destination: NavDestination, val mode: NavTravelMode)

/**
 * Motore di navigazione (DESIGN-navigazione.md, 1.2). INTERFACCIA FISSATA. Navigation SDK senza
 * mappa a schermo, nel processo dell'app accanto al controller degli occhiali, NON dentro la
 * sessione DAT: chiamate, "Hey Meta", occhiali piegati tolgono la lente ma non fermano mai
 * percorso, ricalcolo e voce. Non dipende dagli occhiali e gli occhiali non dipendono da lui:
 * GlassesLink legge [state] e [location] come legge `controller.state`.
 *
 * Implementazione: [GoogleNavEngine], istanza unica da [Nav.engine]. Tutti i metodi si chiamano dal
 * thread principale; i risultati arrivano solo da [state] (niente callback per [start]).
 *
 * Coordinate mai nei log: [location] ha un toString che le nasconde, ma vale anche per chi la
 * legge.
 */
interface NavEngine {

    /**
     * Navigazione vera col percorso ancora in calcolo, da dovunque sia partita (telefono, voce,
     * ripresa): chi vuole partire per lo stesso posto non la rifà ([NavStart.alreadyComputing]).
     * null = nessuna, o già in guida, o simulata.
     */
    fun computing(): NavComputing? = null

    /** Stato della navigazione, sempre valorizzato ([NavState.Idle] a riposo). */
    val state: StateFlow<NavState>

    /**
     * Posizione agganciata alla strada durante la guida (`RoadSnappedLocationProvider`), circa 1 Hz;
     * null fuori dalla guida o prima del primo fix. Stessa fonte per il `geo` della live durante la
     * navigazione (mai coordinate a Gemini).
     */
    val location: StateFlow<NavFix?>

    /** La build ha una `maps_api_key` ([NavKeys.hasMapsApiKey]); senza, [start] dà [NavError.MISSING_KEY]. */
    fun hasApiKey(): Boolean

    /** Termini Google per l'utente finale già accettati (`NavigationApi.areTermsAccepted`). */
    fun termsAccepted(): Boolean

    /**
     * Mostra i termini Google (`showTermsAndConditionsDialog`). Serve una Activity: si fa dal
     * telefono (Avvia o impostazioni della navigazione), mai da telefono bloccato. [onResult] sul thread principale.
     */
    fun showTerms(activity: Activity, onResult: (accepted: Boolean) -> Unit)

    /**
     * Avvia la guida verso [destination] in [travelMode]. Se c'è già una navigazione la sostituisce.
     * Stato: [NavState.Routing], poi [NavState.Guiding] oppure [NavState.Error].
     */
    fun start(destination: NavDestination, travelMode: NavTravelMode)

    /** Come [start] ma col simulatore dell'SDK lungo il percorso (prove a tavolino, P1). */
    fun startSimulated(simulation: NavSimulation)

    /**
     * Ferma tutto: `stopGuidance`, `clearDestinations`, simulatore, servizio degli aggiornamenti,
     * listener. Torna [NavState.Idle]. Idempotente.
     */
    fun stop()

    /**
     * Navigazione reale interrotta dalla morte del processo e ancora da offrire (al più
     * [NavResume.MAX_AGE_MS] dall'avvio), per la notifica "Navigazione interrotta, tocca per
     * riprendere" (DESIGN 1.8). null se non ce n'è o se una navigazione è già in corso.
     */
    fun interrupted(): NavResumeRecord?

    /** Dimentica la navigazione interrotta (ripresa fatta o rifiutata). */
    fun dismissInterrupted()

    /**
     * Arrivo in corso: tieni [NavState.Arrived] almeno fino a [untilMs] (`elapsedRealtime`), al più
     * [NavGuidance.ARRIVED_MAX_HOLD_MS] dall'arrivo ([NavGuidance.arrivalEndAt]). La lente lo chiede
     * mentre riapre e dalla prima comparsa di "Sei arrivato". Da qualsiasi thread.
     */
    fun extendArrival(untilMs: Long) {}

    /**
     * Numero della navigazione in corso o dell'ultima: cresce a ogni [start] e [startSimulated],
     * anche quando si passa da una guida (o da un arrivo o da un errore) al calcolo senza Idle
     * (0.7.3). Chi legge [state] riconosce così la navigazione nuova.
     */
    val navId: StateFlow<Long>

    /** Contatori per il log della navigazione (ascoltatori, servizio, timer): vedi [NavEngineCore.debugCounters]. */
    fun debugCounters(): String = ""
}
