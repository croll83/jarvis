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

    companion object {
        /** Nome del file delle preferenze, escluso dal backup. */
        const val FILE = "jarvis_nav"
        private const val KEY_LENS_MODE = "lens_mode"
        private const val KEY_BT_AUDIO = "bluetooth_audio"
    }
}
