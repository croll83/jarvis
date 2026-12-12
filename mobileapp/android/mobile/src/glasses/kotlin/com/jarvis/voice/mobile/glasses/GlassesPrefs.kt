package com.jarvis.voice.mobile.glasses

import android.content.Context
import com.jarvis.voice.glasses.LensAutoOff

/**
 * Preferenze degli occhiali (build "glasses"). Gli occhiali sono sempre attivi: qui solo lo stato
 * dell'onboarding, il gesto del tile, i tempi di spegnimento della lente, i comandi degli occhiali e gli hook sperimentali
 * che la fase 0 deve ancora tarare.
 */
class GlassesPrefs(context: Context) {

    private val prefs = context.getSharedPreferences("jarvis_glasses", Context.MODE_PRIVATE)

    init {
        // Hook "lente sempre accesa" della 0.5.0, superato dalla fase 0 (la lente non si spegne da sola)
        if (prefs.contains(KEY_LENS_WAKE_OLD)) prefs.edit().remove(KEY_LENS_WAKE_OLD).apply()
    }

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

    /**
     * "Usa i comandi degli occhiali": capability Inputs (Beta) sulla sessione, tasto di cattura =
     * guarda, doppio tocco = azione della card, swipe = scorri o nascondi; tap singolo (pausa) =
     * microfono della live muto; tocco prolungato = live chiusa invece del riaggancio.
     * Spento = come la 0.5.0 (solo il tasto "Chiudi" della card).
     */
    var glassesControls: Boolean
        get() = prefs.getBoolean(KEY_GLASSES_CONTROLS, true)
        set(v) = prefs.edit().putBoolean(KEY_GLASSES_CONTROLS, v).apply()

    /** Secondi in cui la risposta finale resta sulla lente dopo il ritorno a riposo. */
    var lensAfterTurnS: Int
        get() = prefs.getInt(KEY_LENS_AFTER_TURN_S, (LensAutoOff.DEFAULT_AFTER_TURN_MS / 1_000).toInt())
        set(v) = prefs.edit().putInt(KEY_LENS_AFTER_TURN_S, v).apply()

    /** Secondi senza novità dopo cui la lente si spegne durante un turno o una live. */
    var lensQuietS: Int
        get() = prefs.getInt(KEY_LENS_QUIET_S, (LensAutoOff.DEFAULT_QUIET_MS / 1_000).toInt())
        set(v) = prefs.edit().putInt(KEY_LENS_QUIET_S, v).apply()

    /** Tempi dello spegnimento automatico della lente (valori non validi = default). */
    val lensAutoOff: LensAutoOff.Config get() = LensAutoOff.Config.ofSeconds(lensAfterTurnS, lensQuietS)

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
        const val KEY_LENS_WAKE_OLD = "lens_wake"
        const val KEY_LENS_AFTER_TURN_S = "lens_after_turn_s"
        const val KEY_LENS_QUIET_S = "lens_quiet_s"
        const val KEY_GLASSES_CONTROLS = "glasses_controls"
    }
}
