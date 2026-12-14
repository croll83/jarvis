package com.jarvis.voice.mobile.glasses.nav

import android.app.Activity
import android.app.Application
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * [NavEngine] sul Navigation SDK 7.9.1 (DESIGN-navigazione.md, 1.2; compiti 3, 4, 9 di N0).
 *
 * SEGNAPOSTO della base: compila e dice "non ancora disponibile". Lo riempie l'agente del motore,
 * tenendo il costruttore `(Application)` che [Nav.engine] usa.
 */
class GoogleNavEngine(private val app: Application) : NavEngine {

    private val _state = MutableStateFlow<NavState>(NavState.Idle)
    override val state: StateFlow<NavState> = _state.asStateFlow()

    private val _location = MutableStateFlow<NavFix?>(null)
    override val location: StateFlow<NavFix?> = _location.asStateFlow()

    override fun hasApiKey(): Boolean = NavKeys.hasMapsApiKey(app)

    override fun termsAccepted(): Boolean = false

    override fun showTerms(activity: Activity, onResult: (accepted: Boolean) -> Unit) {
        onResult(false)
    }

    override fun start(destination: NavDestination, travelMode: NavTravelMode) {
        _state.value = unavailable()
    }

    override fun startSimulated(simulation: NavSimulation) {
        _state.value = unavailable()
    }

    override fun stop() {
        _state.value = NavState.Idle
        _location.value = null
    }

    private fun unavailable(): NavState.Error =
        if (!hasApiKey()) NavState.Error(NavError.MISSING_KEY, NavKeys.MISSING_KEY_MESSAGE)
        else NavState.Error(NavError.SDK, "Navigazione non ancora disponibile")
}
