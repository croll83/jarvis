package com.jarvis.voice.mobile.glasses.nav

/**
 * Chiave della manovra corrente per la ripresa della lente (DESIGN-navigazione.md, sezione 9). La
 * mappa nascosta dentro la finestra di manovra torna quando la chiave cambia: passo nuovo, ricalcolo
 * concluso (vale come manovra nuova), arrivo. Logica pura, test JVM. Niente coordinate.
 */
object NavManeuverKey {

    /** Chiave fissa dell'arrivo. */
    const val ARRIVED = "arrivato"

    fun of(state: NavState): String? = when (state) {
        NavState.Idle -> null
        is NavState.Routing -> "calcolo"
        is NavState.Error -> "errore"
        is NavState.Arrived -> ARRIVED
        is NavState.Guiding -> buildString {
            append("passo:").append(state.step?.stepNumber ?: -1)
            // Senza numero di passo (SDK fuori da ENROUTE) basta la manovra per distinguerlo
            if (state.step?.stepNumber == null) append('/').append(state.step?.maneuver?.name ?: "-")
            state.reroutedAtMs?.let { append("|ricalcolo:").append(it) }
            if (state.rerouting) append("|ricalcolo")
        }
    }
}
