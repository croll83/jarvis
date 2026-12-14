package com.jarvis.voice.mobile.glasses.nav

import android.content.Context
import com.jarvis.voice.glasses.LensNavMode

/**
 * Preferenze della navigazione. File proprio (`jarvis_nav`), escluso da backup e trasferimento come
 * `jarvis_glasses` (i preferiti hanno le coordinate di casa): vedi `glasses_backup_rules.xml` e
 * `glasses_data_extraction_rules.xml`. Mai nel repo, mai nei log.
 *
 * FISSATE: [lensMode] (la legge la lente) e [bluetoothAudio] (la legge il motore). Il resto
 * (preferiti, voce durante le chiamate, ...) lo aggiunge il proprietario di questo file.
 */
class NavPrefs(context: Context) {

    private val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** "Mappa sempre" o "solo vicino alle manovre" (DESIGN 1.10); si parte da sempre, M2 decide. */
    var lensMode: LensNavMode
        get() = prefs.getString(KEY_LENS_MODE, null)
            ?.let { v -> LensNavMode.entries.firstOrNull { it.name == v } }
            ?: LensNavMode.ALWAYS
        set(v) = prefs.edit().putString(KEY_LENS_MODE, v.name).apply()

    /**
     * `AudioGuidance.BLUETOOTH_AUDIO` del Navigation SDK: acceso di default (DESIGN 1.6, verifica
     * del 14/12: l'SDK non apre l'HFP); M7 confronta acceso e spento.
     */
    var bluetoothAudio: Boolean
        get() = prefs.getBoolean(KEY_BT_AUDIO, true)
        set(v) = prefs.edit().putBoolean(KEY_BT_AUDIO, v).apply()

    /**
     * Microfono verso l'hub muto durante le istruzioni del navigatore, nella live (DESIGN 1.6).
     * Spento di default: in N0 si misura prima senza (prova I5) e si accende solo se Gemini
     * risponde al navigatore. L'abbassamento di Gemini invece è sempre acceso.
     */
    var muteMicDuringGuidance: Boolean
        get() = prefs.getBoolean(KEY_MUTE_MIC, false)
        set(v) = prefs.edit().putBoolean(KEY_MUTE_MIC, v).apply()

    /** "Istruzioni durante le chiamate": spenta = solo vibrazione e lente (DESIGN 1.6). */
    var voiceDuringCalls: Boolean
        get() = prefs.getBoolean(KEY_VOICE_CALLS, false)
        set(v) = prefs.edit().putBoolean(KEY_VOICE_CALLS, v).apply()

    /**
     * "Voce sul telefono senza occhiali" (piegati o scollegati): null = automatica (accesa in
     * auto, spenta a piedi e in bici, col telefono in tasca), altrimenti la scelta di Marco.
     */
    var phoneVoiceWithoutGlasses: Boolean?
        get() = when (prefs.getString(KEY_PHONE_VOICE, null)) {
            "on" -> true
            "off" -> false
            else -> null
        }
        set(v) = prefs.edit().putString(KEY_PHONE_VOICE, v?.let { if (it) "on" else "off" }).apply()

    /** Ultimo modo scelto nella schermata Navigazione. */
    var travelMode: NavTravelMode
        get() = prefs.getString(KEY_TRAVEL_MODE, null)
            ?.let { v -> NavTravelMode.entries.firstOrNull { it.name == v } }
            ?: NavTravelMode.DRIVING
        set(v) = prefs.edit().putString(KEY_TRAVEL_MODE, v.name).apply()

    /** Velocità del simulatore (moltiplicatore), schermata di debug. */
    var simulationSpeed: Float
        get() = prefs.getFloat(KEY_SIM_SPEED, 1f)
        set(v) = prefs.edit().putFloat(KEY_SIM_SPEED, v).apply()

    /** Preferiti (nome, sinonimi, coordinate) in JSON: MAI nei log ([NavDestinations]). */
    var favoritesJson: String
        get() = prefs.getString(KEY_FAVORITES, "") ?: ""
        set(v) = prefs.edit().putString(KEY_FAVORITES, v).apply()

    /**
     * Navigazione reale in corso ([NavResume]): JSON con la destinazione, per offrire la ripresa
     * dopo la morte del processo. MAI nei log. null = nessuna.
     */
    var resumeJson: String?
        get() = prefs.getString(KEY_RESUME, null)
        // commit: il processo può morire subito dopo l'avvio, apply potrebbe non arrivare su disco
        set(v) {
            prefs.edit().apply { if (v == null) remove(KEY_RESUME) else putString(KEY_RESUME, v) }.commit()
        }

    companion object {
        /** Nome del file delle preferenze, escluso dal backup. */
        const val FILE = "jarvis_nav"
        private const val KEY_LENS_MODE = "lens_mode"
        private const val KEY_BT_AUDIO = "bluetooth_audio"
        private const val KEY_MUTE_MIC = "mute_mic_during_guidance"
        private const val KEY_VOICE_CALLS = "voice_during_calls"
        private const val KEY_PHONE_VOICE = "phone_voice_without_glasses"
        private const val KEY_TRAVEL_MODE = "travel_mode"
        private const val KEY_SIM_SPEED = "simulation_speed"
        private const val KEY_FAVORITES = "favorites"
        private const val KEY_RESUME = "resume_session"
    }
}
