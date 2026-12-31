package com.jarvis.voice.mobile.glasses.nav

import android.content.Context
import com.jarvis.voice.glasses.LensNavMode
import com.jarvis.voice.mobile.glasses.DevOptions

/**
 * Preferenze della navigazione. File proprio (`jarvis_nav`), escluso da backup e trasferimento come
 * `jarvis_glasses` (i preferiti hanno le coordinate di casa): vedi `glasses_backup_rules.xml` e
 * `glasses_data_extraction_rules.xml`. Mai nel repo, mai nei log.
 *
 * FISSATE: [lensMode] (la legge la lente) e [bluetoothAudio] (la legge il motore). Dalla 0.7.1 anche
 * vista 3D, guadagno delle strade, collegamento veloce e fotogramma ridotto (sezione 9), dal 15/12
 * la mappa piccola nei tratti dritti. Il resto
 * (preferiti, voce durante le chiamate, ...) lo aggiunge il proprietario di questo file.
 */
class NavPrefs(context: Context) {

    private val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** Righe per preferiti, recenti e contatori ([NavFavoritesStore], [NavRecents], [NavQuota]). */
    val storage: NavStorage = PrefsNavStorage(prefs)

    /** "Mappa sempre" o "solo vicino alle manovre" (DESIGN 1.10); si parte da sempre, M2 decide. */
    var lensMode: LensNavMode
        get() = prefs.getString(KEY_LENS_MODE, null)
            ?.let { v -> LensNavMode.entries.firstOrNull { it.name == v } }
            ?: LensNavMode.ALWAYS
        set(v) = prefs.edit().putString(KEY_LENS_MODE, v.name).apply()

    /**
     * "Lente spenta fra le svolte" in Sviluppo (prova su strada del 16/12): con "solo vicino alle
     * manovre" la sessione resta aperta con una card nera a qualunque distanza, e dopo "Sei arrivato"
     * ancora per [NavDarkPolicy.Config.tailMs], così gli occhiali non tornano alla home di Meta con le notifiche.
     * Accesa di default. Spenta = come fino alla 0.8.0: nei tratti lunghi e alla fine la sessione si
     * chiude (tasto foto di Meta e notifiche disponibili fra le manovre).
     */
    var darkBetweenManeuvers: Boolean
        get() = DevOptions.or(true) { prefs.getBoolean(KEY_DARK_BETWEEN, true) }
        set(v) = prefs.edit().putBoolean(KEY_DARK_BETWEEN, v).apply()

    /**
     * `AudioGuidance.BLUETOOTH_AUDIO` del Navigation SDK: acceso di default (DESIGN 1.6, verifica
     * del 14/12: l'SDK non apre l'HFP); M7 confronta acceso e spento.
     */
    var bluetoothAudio: Boolean
        get() = DevOptions.or(true) { prefs.getBoolean(KEY_BT_AUDIO, true) }
        set(v) = prefs.edit().putBoolean(KEY_BT_AUDIO, v).apply()

    /**
     * Microfono verso l'hub muto durante le istruzioni del navigatore, nella live (DESIGN 1.6).
     * Spento di default: in N0 si misura prima senza (prova I5) e si accende solo se Gemini
     * risponde al navigatore. L'abbassamento di Gemini invece è sempre acceso.
     */
    var muteMicDuringGuidance: Boolean
        get() = DevOptions.or(false) { prefs.getBoolean(KEY_MUTE_MIC, false) }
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

    /**
     * Vista 3D della mappa sulla lente (inclinata, direzione in alto, come la guida di Google Maps):
     * predefinita dalla 0.7.1 (P1 del 15/12, richiesta di Marco). Spenta = la 2D di prima.
     */
    var view3d: Boolean
        get() = prefs.getBoolean(KEY_VIEW_3D, true)
        set(v) = prefs.edit().putBoolean(KEY_VIEW_3D, v).apply()

    /**
     * Guadagno di luminosità delle strade ([NavMapStyle.roadGain]): 2,2 di partenza (strade al 55,
     * 78 e 99%), regolabile da 1,0 a 2,6 nelle impostazioni della navigazione.
     */
    var roadGain: Float
        get() = prefs.getFloat(KEY_ROAD_GAIN, NavMapStyle.DEFAULT_GAIN).coerceIn(NavMapStyle.MIN_GAIN, NavMapStyle.MAX_GAIN)
        set(v) = prefs.edit().putFloat(KEY_ROAD_GAIN, v.coerceIn(NavMapStyle.MIN_GAIN, NavMapStyle.MAX_GAIN)).apply()

    /**
     * Collegamento veloce (MEDIUM, come la fotocamera) chiesto al DAT finché la mappa serve
     * (GlassesLinkBoost). API interna del DAT: spegnibile qui se dà problemi.
     */
    var linkBoost: Boolean
        get() = DevOptions.or(true) { prefs.getBoolean(KEY_LINK_BOOST, true) }
        set(v) = prefs.edit().putBoolean(KEY_LINK_BOOST, v).apply()

    /**
     * Fotogramma ridotto (0,8: 480x416 invece di 600x520) in modalità ridotta, col collegamento
     * lento. Se FILL non lo allarga sugli occhiali la mappa si vede più piccola: da guardare in P2.
     */
    var reducedFrame: Boolean
        get() = DevOptions.or(true) { prefs.getBoolean(KEY_REDUCED_FRAME, true) }
        set(v) = prefs.edit().putBoolean(KEY_REDUCED_FRAME, v).apply()

    /**
     * "Mappa piccola nei tratti dritti" (decisione di Marco del 15/12, come la mappa nativa di
     * Meta): piccola (nei primi 300 px) lontano dalle manovre, piena vicino alla svolta ([NavBandPolicy]). Accesa di
     * default; spenta = sempre la mappa piena.
     */
    var smallBand: Boolean
        get() = prefs.getBoolean(KEY_SMALL_BAND, true)
        set(v) = prefs.edit().putBoolean(KEY_SMALL_BAND, v).apply()

    /**
     * "Mezzo preferito" delle partenze dal telefono: null = automatico (a piedi sotto i 500 m,
     * altrimenti in auto). A voce resta la regola di [NavModeRule].
     */
    var preferredMode: NavTravelMode?
        get() = prefs.getString(KEY_PREFERRED_MODE, null)?.let { v -> NavTravelMode.entries.firstOrNull { it.name == v } }
        set(v) = prefs.edit().apply { if (v == null) remove(KEY_PREFERRED_MODE) else putString(KEY_PREFERRED_MODE, v.name) }.apply()

    /** Ultimo mezzo usato a voce o nelle simulazioni. */
    var travelMode: NavTravelMode
        get() = prefs.getString(KEY_TRAVEL_MODE, null)
            ?.let { v -> NavTravelMode.entries.firstOrNull { it.name == v } }
            ?: NavTravelMode.DRIVING
        set(v) = prefs.edit().putString(KEY_TRAVEL_MODE, v.name).apply()

    /** Partenza delle simulazioni: id di un preferito, null = la casa (Sviluppo). */
    var simOriginId: String?
        get() = prefs.getString(KEY_SIM_ORIGIN, null)
        set(v) = prefs.edit().putString(KEY_SIM_ORIGIN, v).apply()

    /** Velocità del simulatore (moltiplicatore), Sviluppo. */
    var simulationSpeed: Float
        get() = prefs.getFloat(KEY_SIM_SPEED, 1f)
        set(v) = prefs.edit().putFloat(KEY_SIM_SPEED, v).apply()

    /** "Simula" nella scheda del posto (Sviluppo): spento, perché la scheda è una schermata di tutti i giorni. */
    var simulateInPlace: Boolean
        get() = prefs.getBoolean(KEY_SIM_IN_PLACE, false)
        set(v) = prefs.edit().putBoolean(KEY_SIM_IN_PLACE, v).apply()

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
        private const val KEY_DARK_BETWEEN = "dark_between_maneuvers"
        private const val KEY_BT_AUDIO = "bluetooth_audio"
        private const val KEY_MUTE_MIC = "mute_mic_during_guidance"
        private const val KEY_VOICE_CALLS = "voice_during_calls"
        private const val KEY_PHONE_VOICE = "phone_voice_without_glasses"
        private const val KEY_TRAVEL_MODE = "travel_mode"
        private const val KEY_SIM_SPEED = "simulation_speed"
        private const val KEY_PREFERRED_MODE = "preferred_mode"
        private const val KEY_SIM_ORIGIN = "sim_origin_id"
        private const val KEY_SIM_IN_PLACE = "sim_in_place"
        private const val KEY_RESUME = "resume_session"
        private const val KEY_VIEW_3D = "view_3d"
        private const val KEY_ROAD_GAIN = "road_gain"
        private const val KEY_LINK_BOOST = "link_boost"
        private const val KEY_REDUCED_FRAME = "reduced_frame"
        private const val KEY_SMALL_BAND = "small_band"
    }
}
