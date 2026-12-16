package com.jarvis.voice.mobile.glasses.nav

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import com.jarvis.voice.mobile.glasses.NavNotification
import com.jarvis.voice.mobile.ui.MainActivity

/**
 * Avvio della navigazione dal primo piano (DESIGN-nav-voce.md 3.4.8, rischio M8): l'avvio dagli
 * occhiali o da Hermes avviene con l'app in background e, a telefono bloccato, il motore può
 * fermarsi in `Error(NO_LOCATION)` (il permesso mancante è un errore del navigatore, non M8). Allora [NavVoiceFlow] ricorda la
 * destinazione ([remember], solo in memoria, 5 minuti) e la notifica "tocca per partire" apre
 * questa Activity trasparente, che avvia la stessa destinazione dal primo piano e si chiude.
 *
 * La apre anche la notifica "Navigazione interrotta" ([resumeIntent]): riprende l'ultima navigazione
 * reale, se vale ancora, e poi apre Jarvis, dove il riquadro della home ne mostra lo stato.
 */
class NavStartActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.getBooleanExtra(EXTRA_RESUME, false) == true) {
            resume()
            finish()
            return
        }
        val p = take()
        if (p == null) {
            NavLog.i(NavVoiceFlow.TAG, "avvio dalla notifica: destinazione scaduta, niente da avviare")
        } else {
            NavLog.i(NavVoiceFlow.TAG, "avvio dalla notifica dal primo piano: mezzo=${NavModeRule.wire(p.second)}")
            runCatching { Nav.startFromPhone(this, p.first, p.second) }
                .onFailure { NavLog.i(NavVoiceFlow.TAG, "avvio dalla notifica non riuscito: ${it.javaClass.simpleName}") }
        }
        finish()
    }

    private fun resume() {
        NavNotification.cancelInterrupted(this)
        Nav.engine(this).interrupted()?.let { r ->
            NavLog.i("JarvisNavEngine", "ripresa della navigazione interrotta (modo ${NavModeRule.wire(r.mode)})")
            runCatching { Nav.startFromPhone(this, r.destination, r.mode) }
                .onFailure { NavLog.i("JarvisNavEngine", "ripresa non riuscita: ${it.javaClass.simpleName}") }
        }
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    companion object {
        private const val EXTRA_RESUME = "com.jarvis.voice.glasses.NAV_RESUME"

        /** Destinazione della notifica `needs_phone`: in memoria al più tanto (3.6). */
        const val KEEP_MS = 5 * 60_000L

        private class Pending(val destination: NavDestination, val mode: NavTravelMode, val until: Long)

        @Volatile private var pending: Pending? = null

        fun remember(destination: NavDestination, mode: NavTravelMode) {
            pending = Pending(destination, mode, SystemClock.elapsedRealtime() + KEEP_MS)
        }

        /** La destinazione ancora valida, tolta dalla memoria; null = scaduta o assente. */
        fun take(): Pair<NavDestination, NavTravelMode>? {
            val p = pending ?: return null
            pending = null
            return if (SystemClock.elapsedRealtime() < p.until) p.destination to p.mode else null
        }

        /** Dimentica la destinazione: è partita un'altra navigazione. */
        fun forget() {
            pending = null
        }

        fun intent(context: Context): Intent =
            Intent(context, NavStartActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)

        /** Per la notifica "Navigazione interrotta": riprende e apre Jarvis. */
        fun resumeIntent(context: Context): Intent = intent(context).putExtra(EXTRA_RESUME, true)
    }
}
