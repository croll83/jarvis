package com.jarvis.voice.mobile.config

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import java.util.Locale

/**
 * Configurazione persistente del client (URL orchestrator, token, device_id, TTL).
 * Salvata in SharedPreferences — l'URL/token del tailnet non vanno hardcodati nel repo.
 */
class JarvisConfig(private val context: Context) : ControllerConfig {

    private val prefs = context.getSharedPreferences("jarvis", Context.MODE_PRIVATE)

    /** Base WS senza path, es. ws://100.x.y.z:5000 (l'app appende /ws/audio). */
    override var url: String
        get() = prefs.getString(KEY_URL, "") ?: ""
        set(v) = prefs.edit().putString(KEY_URL, v.trim().removeSuffix("/")).apply()

    override var token: String
        get() = prefs.getString(KEY_TOKEN, "") ?: ""
        set(v) = prefs.edit().putString(KEY_TOKEN, v.trim()).apply()

    /** TTL finestra calda in ms (default 10 min). */
    override var ttlMillis: Long
        get() = prefs.getLong(KEY_TTL, 600_000L)
        set(v) = prefs.edit().putLong(KEY_TTL, v).apply()

    // ── device_id: MODE_AUTO (MAC del dispositivo) | MODE_CUSTOM (inserito a mano) ─────

    /** Modalità di scelta del device_id: [MODE_AUTO] o [MODE_CUSTOM]. */
    var deviceIdMode: String
        get() = prefs.getString(KEY_ID_MODE, MODE_AUTO) ?: MODE_AUTO
        set(v) = prefs.edit().putString(KEY_ID_MODE, v).apply()

    /** device_id inserito manualmente (usato solo se [deviceIdMode] == [MODE_CUSTOM]). */
    var customDeviceId: String
        get() = prefs.getString(KEY_CUSTOM_ID, "") ?: ""
        set(v) = prefs.edit().putString(KEY_CUSTOM_ID, normalizeId(v)).apply()

    /**
     * device_id "MAC del dispositivo" (automatico). Android ≥ 6 non espone il MAC
     * hardware reale, quindi lo deriviamo da ANDROID_ID (stabile per dispositivo +
     * chiave di firma, sopravvive al clear dei dati) formattato come 12 hex uppercase.
     */
    @get:SuppressLint("HardwareIds")
    val autoDeviceId: String
        get() {
            val androidId = runCatching {
                Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
            }.getOrNull()
            val hex = androidId
                ?.filter { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }
                ?.takeIf { it.length >= 12 }
                ?.take(12)
                ?.uppercase(Locale.ROOT)
            if (hex != null) return hex
            // Fallback: UUID persistito (se ANDROID_ID assente)
            val existing = prefs.getString(KEY_GEN_ID, null)
            if (existing != null) return existing
            val gen = java.util.UUID.randomUUID().toString()
                .replace("-", "").take(12).uppercase(Locale.ROOT)
            prefs.edit().putString(KEY_GEN_ID, gen).apply()
            return gen
        }

    /** device_id effettivamente usato per la connessione. */
    override val deviceId: String
        get() = if (deviceIdMode == MODE_CUSTOM && customDeviceId.isNotBlank()) customDeviceId
        else autoDeviceId

    /**
     * device_id del Wear (relay). È un device separato lato orchestrator (va configurato
     * in dashboard con use_internal_speaker=true). Default = device_id telefono + "W".
     */
    var wearDeviceId: String
        get() = prefs.getString(KEY_WEAR_ID, "")?.takeIf { it.isNotBlank() } ?: defaultWearId()
        set(v) = prefs.edit().putString(KEY_WEAR_ID, normalizeId(v)).apply()

    /** device_id Wear di default: MAC 12-hex valido derivato dal telefono (ultimo digit +1).
     *  (l'orchestrator valida il formato MAC, quindi niente suffissi tipo "W".) */
    private fun defaultWearId(): String = siblingId(deviceId, 1)

    /**
     * device_id degli occhiali Meta (build "glasses"): un device separato lato orchestrator,
     * come il watch, da configurare in dashboard con forced_user_id. Default = device_id
     * telefono con l'ultimo digit +2 (il watch usa +1: i tre id restano distinti).
     */
    var glassesDeviceId: String
        get() = prefs.getString(KEY_GLASSES_ID, "")?.takeIf { it.isNotBlank() } ?: siblingId(deviceId, 2)
        set(v) = prefs.edit().putString(KEY_GLASSES_ID, normalizeId(v)).apply()

    /**
     * Sessione live sul watch: parlato su USAGE_MEDIA (banda piena) invece dello stream
     * comms (catena voce del watch, suono "telefonico"). Il mic resta VOICE_COMMUNICATION
     * + AEC. Da spegnere se con media l'eco fa interrompere Jarvis da solo.
     */
    var watchLiveMediaUsage: Boolean
        get() = prefs.getBoolean(KEY_WATCH_LIVE_MEDIA, true)
        set(v) = prefs.edit().putBoolean(KEY_WATCH_LIVE_MEDIA, v).apply()

    /** Sessione live sul watch: parlato a 24 kHz pieni invece di 16 kHz (più banda Bluetooth). */
    var watchLive24k: Boolean
        get() = prefs.getBoolean(KEY_WATCH_LIVE_24K, false)
        set(v) = prefs.edit().putBoolean(KEY_WATCH_LIVE_24K, v).apply()

    override val isConfigured: Boolean get() = url.isNotBlank()

    /** Interruttore dell'app per il live dal tap (Fase 3); il flag per device lo decide l'orchestrator. */
    var liveOnTap: Boolean
        get() = prefs.getBoolean(KEY_LIVE_ON_TAP, true)
        set(v) = prefs.edit().putBoolean(KEY_LIVE_ON_TAP, v).apply()

    override val liveOnTapAllowed: Boolean get() = liveOnTap

    override fun cachedLiveOnWake(deviceId: String): Boolean =
        prefs.getBoolean(KEY_LIVE_ON_WAKE_PREFIX + deviceId, false)

    override fun cacheLiveOnWake(deviceId: String, enabled: Boolean) {
        prefs.edit().putBoolean(KEY_LIVE_ON_WAKE_PREFIX + deviceId, enabled).apply()
    }

    private fun normalizeId(v: String): String = v.trim().uppercase(Locale.ROOT)

    companion object {
        const val MODE_AUTO = "auto"
        const val MODE_CUSTOM = "custom"

        /** [base] con l'ultimo digit esadecimale + [offset] (mod 16); [base] se non finisce in hex. */
        fun siblingId(base: String, offset: Int): String {
            val last = base.lastOrNull()?.digitToIntOrNull(16) ?: return base
            val newLast = ((last + offset) % 16).toString(16).uppercase(Locale.ROOT)
            return base.dropLast(1) + newLast
        }

        private const val KEY_URL = "url"
        private const val KEY_TOKEN = "token"
        private const val KEY_TTL = "ttl_ms"
        private const val KEY_ID_MODE = "device_id_mode"
        private const val KEY_CUSTOM_ID = "custom_device_id"
        private const val KEY_WEAR_ID = "wear_device_id"
        private const val KEY_GLASSES_ID = "glasses_device_id"
        private const val KEY_GEN_ID = "gen_device_id"
        private const val KEY_WATCH_LIVE_MEDIA = "watch_live_media_usage"
        private const val KEY_WATCH_LIVE_24K = "watch_live_24k"
        private const val KEY_LIVE_ON_TAP = "live_on_tap"
        private const val KEY_LIVE_ON_WAKE_PREFIX = "live_on_wake_"
    }
}
