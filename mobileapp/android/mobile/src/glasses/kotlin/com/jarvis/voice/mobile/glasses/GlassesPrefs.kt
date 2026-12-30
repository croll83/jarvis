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
        // URL della WebSocket del telecomando (0.6.0): ora il canale è HTTP, si riparte dal default
        if (prefs.contains(KEY_REMOTE_URL_WS_OLD)) prefs.edit().remove(KEY_REMOTE_URL_WS_OLD).apply()
        // Hook HFP della 0.5/0.6 (spento di default, da provare): la fase 0 lo ha validato e ora è
        // acceso di default con una chiave nuova, così un "spento" salvato durante le prove non resta
        if (prefs.contains(KEY_HFP_ROUTE_OLD)) prefs.edit().remove(KEY_HFP_ROUTE_OLD).apply()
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

    /** Cosa avvia il tile e l'ingresso principale: sessione live (default), turno classico o menu Casa. */
    var tileMode: GlassesLink.Mode
        get() = runCatching { GlassesLink.Mode.valueOf(prefs.getString(KEY_TILE_MODE, null) ?: "") }
            .getOrNull()?.takeIf { it != GlassesLink.Mode.HOME || home } ?: GlassesLink.Mode.LIVE
        set(v) = prefs.edit().putString(KEY_TILE_MODE, v.name).apply()

    /**
     * "Avvio con Hey Meta": cosa parte quando si dice "Hey Meta, apri Jarvis" (invocazione vocale
     * del DAT, vedi [HeyMeta]). Live (default, come il comando "Jarvis Live" del telecomando, con
     * la fotocamera pronta) o turno classico.
     */
    var voiceLaunchMode: GlassesLink.Mode
        get() = GlassesLink.VOICE_MODES.firstOrNull { it.name == prefs.getString(KEY_VOICE_LAUNCH_MODE, null) }
            ?: GlassesLink.Mode.LIVE
        set(v) = prefs.edit().putString(KEY_VOICE_LAUNCH_MODE, v.name).apply()

    /**
     * Voce e microfono della live sugli occhiali (Bluetooth SCO, LiveAudioRouting.Route.BLUETOOTH_SCO),
     * con ripiego sul vivavoce del telefono se lo SCO non c'è. Acceso di default dalla fase 0
     * (seconda sessione: #210 non si riproduce, playback negli occhiali, banda wideband); spento =
     * vivavoce del telefono forzato (Route.PHONE_SPEAKER).
     */
    var hfpRoute: Boolean
        get() = DevOptions.or(true) { prefs.getBoolean(KEY_HFP_ROUTE, true) }
        set(v) = prefs.edit().putBoolean(KEY_HFP_ROUTE, v).apply()

    /**
     * "Usa i comandi degli occhiali": capability Inputs (Beta) sulla sessione. Tocco singolo =
     * azione non distruttiva (turno: come il tap sul volto; live: microfono muto o acceso), doppio
     * tocco = chiude, pinch della band = tocco singolo, swipe = pagine della card, tasto di cattura =
     * guarda; sessione chiusa da chi indossa gli occhiali = live chiusa invece del riaggancio.
     * Spento = solo i tasti della card e i comandi del telefono.
     */
    var glassesControls: Boolean
        get() = prefs.getBoolean(KEY_GLASSES_CONTROLS, true)
        set(v) = prefs.edit().putBoolean(KEY_GLASSES_CONTROLS, v).apply()

    /**
     * "Fotocamera degli occhiali": con il permesso concesso in Meta AI l'offer della live dichiara
     * `video` e l'hub può guardare (strumento `guarda`); lo stream si apre solo a richiesta.
     */
    var cameraEnabled: Boolean
        get() = prefs.getBoolean(KEY_CAMERA, true)
        set(v) = prefs.edit().putBoolean(KEY_CAMERA, v).apply()

    /**
     * "Fotocamera pronta durante la live" (fase 3, A): con la live accettata dall'hub con la
     * fotocamera lo stream resta aperto a 2 fps (LED acceso, circa 1% di batteria al minuto) e
     * "cosa vedi?" risponde subito. Spenta = come la 0.6.3, stream aperto a richiesta e chiuso 45 s
     * dopo l'ultima foto.
     */
    var cameraReadyInLive: Boolean
        get() = prefs.getBoolean(KEY_CAMERA_READY, true)
        set(v) = prefs.edit().putBoolean(KEY_CAMERA_READY, v).apply()

    /**
     * "Contenuti di Jarvis sulla lente": schede e liste mostrate da Gemini nella live (strumenti
     * dell'hub) e da Hermes fuori dalla live. Spento = lo strumento risponde `disabled` e Hermes
     * riceve `disabled`.
     */
    var lensFromJarvis: Boolean
        get() = prefs.getBoolean(KEY_LENS_FROM_JARVIS, true)
        set(v) = prefs.edit().putBoolean(KEY_LENS_FROM_JARVIS, v).apply()

    /**
     * "Navigazione a voce" (DESIGN-nav-voce.md 3.2.1): nella live gli strumenti `nav_*` e la
     * capacità `nav`, da Hermes il contenuto `kind:"nav"`. Accesa di default; spenta = la live non
     * li dichiara e Hermes riceve `disabled`.
     */
    var navVoice: Boolean
        get() = prefs.getBoolean(KEY_NAV_VOICE, true)
        set(v) = prefs.edit().putBoolean(KEY_NAV_VOICE, v).apply()

    /**
     * "Posizione del telefono per Jarvis" (14/12): con il permesso di posizione concesso, la live
     * manda all'hub la posizione del telefono (`geo` nell'offer e poi durante la live, vedi
     * [PhoneGeo]). Accesa di default; senza permesso non manda niente.
     */
    var phoneLocation: Boolean
        get() = prefs.getBoolean(KEY_PHONE_LOCATION, true)
        set(v) = prefs.edit().putBoolean(KEY_PHONE_LOCATION, v).apply()

    /**
     * "Casa sugli occhiali" (DESIGN-casa-occhiali.md): menu della casa sulla lente. Spento = spariscono
     * gli ingressi e lo swipe a destra torna quello di prima.
     */
    var home: Boolean
        get() = prefs.getBoolean(KEY_HOME, true)
        set(v) = prefs.edit().putBoolean(KEY_HOME, v).apply()

    /** "Casa di prova" (area Sviluppo): il menu Casa con due case inventate, senza rete. */
    var homeProva: Boolean
        get() = DevOptions.or(false) { prefs.getBoolean(KEY_HOME_PROVA, false) }
        set(v) = prefs.edit().putBoolean(KEY_HOME_PROVA, v).apply()

    /**
     * "Comandi veloci prima della live" (area Sviluppo, DESIGN-comandi-veloci.md): la frase detta dopo
     * l'avvio passa prima dall'orchestrator. Spenta finché il server non c'è.
     */
    var quickCommands: Boolean
        get() = DevOptions.or(false) { prefs.getBoolean(KEY_QUICK_COMMANDS, false) }
        set(v) = prefs.edit().putBoolean(KEY_QUICK_COMMANDS, v).apply()

    /** Aperture del menu Casa in cui mostrare ancora il suggerimento sui gesti. */
    var homeHints: Int
        get() = prefs.getInt(KEY_HOME_HINTS, HOME_HINTS)
        set(v) = prefs.edit().putInt(KEY_HOME_HINTS, v).apply()

    /** Secondi in cui una scheda mostrata da Gemini nella live resta sulla lente senza novità. */
    var lensContentS: Int
        get() = prefs.getInt(KEY_LENS_CONTENT_S, DEFAULT_LENS_CONTENT_S).takeIf { it in LENS_CONTENT_RANGE_S } ?: DEFAULT_LENS_CONTENT_S
        set(v) = prefs.edit().putInt(KEY_LENS_CONTENT_S, v).apply()

    /** Secondi in cui la risposta finale resta sulla lente dopo il ritorno a riposo. */
    var lensAfterTurnS: Int
        get() = prefs.getInt(KEY_LENS_AFTER_TURN_S, (LensAutoOff.DEFAULT_AFTER_TURN_MS / 1_000).toInt())
        set(v) = prefs.edit().putInt(KEY_LENS_AFTER_TURN_S, v).apply()

    /** Secondi senza novità dopo cui la lente si spegne durante un turno o una live. */
    var lensQuietS: Int
        get() = prefs.getInt(KEY_LENS_QUIET_S, (LensAutoOff.DEFAULT_QUIET_MS / 1_000).toInt())
        set(v) = prefs.edit().putInt(KEY_LENS_QUIET_S, v).apply()

    /**
     * Telecomando degli occhiali (Web App sulla lente, servizio glasses-remote): acceso = FCM
     * registrato e i comandi arrivati dal servizio si eseguono. Spento = il servizio risponde
     * "disabled" senza svegliare il telefono (abbinamento e revoca funzionano lo stesso).
     */
    var remoteEnabled: Boolean
        get() = prefs.getBoolean(KEY_REMOTE_ENABLED, false)
        set(v) = prefs.edit().putBoolean(KEY_REMOTE_ENABLED, v).apply()

    /** Indirizzo HTTP del servizio glasses-remote, dentro Tailscale (senza barra finale). */
    var remoteUrl: String
        get() = prefs.getString(KEY_REMOTE_URL, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_REMOTE_URL
        set(v) = prefs.edit().putString(KEY_REMOTE_URL, v.trim().trimEnd('/')).apply()

    /** Token del telefono (PHONE_TOKEN nel .env del servizio). Vuoto = nessun contatto col servizio. */
    var remoteToken: String
        get() = prefs.getString(KEY_REMOTE_TOKEN, "") ?: ""
        set(v) = prefs.edit().putString(KEY_REMOTE_TOKEN, v.trim()).apply()

    /** Firebase Installation ID di questa installazione (da onRegistered), "" = non ancora. */
    var remoteFid: String
        get() = prefs.getString(KEY_REMOTE_FID, "") ?: ""
        set(v) = prefs.edit().putString(KEY_REMOTE_FID, v).apply()

    /** Ultimo invio riuscito del FID al servizio, millisecondi epoch (0 = da rifare). */
    var remoteFidSentAt: Long
        get() = prefs.getLong(KEY_REMOTE_FID_SENT_AT, 0L)
        set(v) = prefs.edit().putLong(KEY_REMOTE_FID_SENT_AT, v).apply()

    /**
     * Finestra calda del telecomando, in minuti: il foreground service avviato da un comando resta
     * acceso tanto dopo l'ultimo turno, così il comando dopo non riaccende lo schermo.
     */
    var remoteWarmMin: Int
        get() = prefs.getInt(KEY_REMOTE_WARM_MIN, DEFAULT_WARM_MIN).coerceIn(0, MAX_WARM_MIN)
        set(v) = prefs.edit().putInt(KEY_REMOTE_WARM_MIN, v.coerceIn(0, MAX_WARM_MIN)).apply()

    /** Tempi dello spegnimento automatico della lente (valori non validi = default). */
    val lensAutoOff: LensAutoOff.Config get() = LensAutoOff.Config.ofSeconds(lensAfterTurnS, lensQuietS)

    /** Rifai la configurazione: azzera onboarding e conferme (non la registrazione in Meta AI). */
    fun resetOnboarding() {
        val e = prefs.edit()
        prefs.all.keys.filter { it.startsWith(KEY_CHECK_PREFIX) }.forEach { e.remove(it) }
        e.putBoolean(KEY_ONBOARDING_DONE, false).putBoolean(KEY_LENS_CONFIRMED, false)
            .putInt(KEY_ONBOARDING_STEP, 0).apply()
    }

    companion object {
        /** glasses-remote su CT 100 (jarvis-wagmi), porta privata esposta solo con tailscale serve. */
        const val DEFAULT_REMOTE_URL = "http://100.88.84.81:5012"
        const val DEFAULT_WARM_MIN = 5
        const val MAX_WARM_MIN = 30
        val WARM_CHOICES_MIN = listOf(0, 1, 5, 10, 30)
        const val DEFAULT_LENS_CONTENT_S = 30
        val LENS_CONTENT_RANGE_S = 10..300
        val LENS_CONTENT_CHOICES_S = listOf(15, 30, 60, 120)

        private const val KEY_ONBOARDING_DONE = "onboarding_done"
        private const val KEY_ONBOARDING_STEP = "onboarding_step"
        private const val KEY_LENS_CONFIRMED = "lens_confirmed"
        private const val KEY_CHECK_PREFIX = "check_"
        private const val KEY_TILE_MODE = "tile_mode"
        private const val KEY_VOICE_LAUNCH_MODE = "voice_launch_mode"
        private const val KEY_HFP_ROUTE = "hfp_route_sco"
        /** Hook HFP spento di default della 0.5/0.6, tolto all'avvio. */
        private const val KEY_HFP_ROUTE_OLD = "hfp_route"
        private const val KEY_LENS_WAKE_OLD = "lens_wake"
        private const val KEY_LENS_AFTER_TURN_S = "lens_after_turn_s"
        private const val KEY_LENS_QUIET_S = "lens_quiet_s"
        private const val KEY_GLASSES_CONTROLS = "glasses_controls"
        private const val KEY_CAMERA = "camera_enabled"
        private const val KEY_CAMERA_READY = "camera_ready_in_live"
        private const val KEY_LENS_FROM_JARVIS = "lens_from_jarvis"
        private const val KEY_NAV_VOICE = "nav_voice"
        private const val KEY_HOME = "home_menu"
        private const val KEY_HOME_PROVA = "home_prova"
        private const val KEY_QUICK_COMMANDS = "quick_commands"
        private const val KEY_HOME_HINTS = "home_hints"
        private const val HOME_HINTS = 5
        private const val KEY_LENS_CONTENT_S = "lens_content_s"
        private const val KEY_PHONE_LOCATION = "phone_location"
        private const val KEY_REMOTE_ENABLED = "remote_enabled"
        /** URL della WebSocket della 0.6.0, tolto all'avvio. */
        private const val KEY_REMOTE_URL_WS_OLD = "remote_url"
        private const val KEY_REMOTE_URL = "remote_base_url"
        private const val KEY_REMOTE_TOKEN = "remote_token"
        private const val KEY_REMOTE_FID = "remote_fid"
        private const val KEY_REMOTE_FID_SENT_AT = "remote_fid_sent_at"
        private const val KEY_REMOTE_WARM_MIN = "remote_warm_min"
    }
}
