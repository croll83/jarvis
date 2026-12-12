package com.jarvis.voice.mobile.glasses

import android.content.Context
import com.jarvis.voice.glasses.LensWake

/**
 * Preferenze degli occhiali (build "glasses"). Gli occhiali sono sempre attivi: qui solo lo stato
 * dell'onboarding, il gesto del tile e gli hook sperimentali che la fase 0 deve ancora tarare.
 */
class GlassesPrefs(context: Context) {

    private val prefs = context.getSharedPreferences("jarvis_glasses", Context.MODE_PRIVATE)

    /** Configurazione guidata completata almeno una volta (al primo avvio si apre da sola). */
    var onboardingDone: Boolean
        get() = prefs.getBoolean(KEY_ONBOARDING_DONE, false)
        set(v) = prefs.edit().putBoolean(KEY_ONBOARDING_DONE, v).apply()

    /** Passo della configurazione guidata in corso, per riaprirla dov'era dopo la morte del processo. */
    var onboardingStep: Int
        get() = prefs.getInt(KEY_ONBOARDING_STEP, 0)
        set(v) = prefs.edit().putInt(KEY_ONBOARDING_STEP, v).apply()

    /** L'utente ha confermato di vedere la card di prova sulla lente. */
    var lensConfirmed: Boolean
        get() = prefs.getBoolean(KEY_LENS_CONFIRMED, false)
        set(v) = prefs.edit().putBoolean(KEY_LENS_CONFIRMED, v).apply()

    /** Prerequisiti che si possono solo confermare a mano (Developer Center, Developer Mode...). */
    fun confirmed(check: String): Boolean = prefs.getBoolean(KEY_CHECK_PREFIX + check, false)

    fun setConfirmed(check: String, v: Boolean) = prefs.edit().putBoolean(KEY_CHECK_PREFIX + check, v).apply()

    /** Cosa avvia il tile e l'ingresso principale: sessione live (default) o turno classico. */
    var tileMode: GlassesLink.Mode
        get() = runCatching { GlassesLink.Mode.valueOf(prefs.getString(KEY_TILE_MODE, null) ?: "") }
            .getOrDefault(GlassesLink.Mode.LIVE)
        set(v) = prefs.edit().putString(KEY_TILE_MODE, v.name).apply()

    /**
     * Hook HFP: voce e microfono della live sugli occhiali (Bluetooth SCO).
     * TODO(fase 0 DAT, T3): spento di default finché la prova #210 non dice se la sessione della
     * lente sopravvive a setCommunicationDevice; vedi LiveAudioRouting.Route.BLUETOOTH_SCO.
     */
    var hfpRoute: Boolean
        get() = prefs.getBoolean(KEY_HFP_ROUTE, false)
        set(v) = prefs.edit().putBoolean(KEY_HFP_ROUTE, v).apply()

    /** Hook risveglio della lente (TODO fase 0, T2/T2b): default nessun keep-alive. */
    var lensWake: LensWake
        get() = LensWake.parse(prefs.getString(KEY_LENS_WAKE, null))
        set(v) = prefs.edit().putString(KEY_LENS_WAKE, v.encode()).apply()

    /** Rifai la configurazione: azzera onboarding e conferme (non la registrazione in Meta AI). */
    fun resetOnboarding() {
        val e = prefs.edit()
        prefs.all.keys.filter { it.startsWith(KEY_CHECK_PREFIX) }.forEach { e.remove(it) }
        e.putBoolean(KEY_ONBOARDING_DONE, false).putBoolean(KEY_LENS_CONFIRMED, false)
            .putInt(KEY_ONBOARDING_STEP, 0).apply()
    }

    private companion object {
        const val KEY_ONBOARDING_DONE = "onboarding_done"
        const val KEY_ONBOARDING_STEP = "onboarding_step"
        const val KEY_LENS_CONFIRMED = "lens_confirmed"
        const val KEY_CHECK_PREFIX = "check_"
        const val KEY_TILE_MODE = "tile_mode"
        const val KEY_HFP_ROUTE = "hfp_route"
        const val KEY_LENS_WAKE = "lens_wake"
    }
}
