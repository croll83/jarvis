package com.jarvis.voice.mobile.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import com.jarvis.voice.mobile.config.JarvisConfig

/** I campi di Impostazioni che si salvano insieme, così come stanno sullo schermo. */
data class SettingsValues(
    val url: String = "",
    val token: String = "",
    val ttlMin: String = "10",
    val idMode: String = JarvisConfig.MODE_AUTO,
    val customId: String = "",
    val wearId: String = "",
    val watchMedia: Boolean = true,
    val watch24k: Boolean = false,
    val liveOnTap: Boolean = true,
) {
    /** Minuti di connessione, null se il campo è vuoto o zero. */
    val minutes: Long? get() = ttlMin.toLongOrNull()?.takeIf { it > 0 }

    /** Niente indirizzo né codice di accesso nei log. */
    override fun toString(): String = "SettingsValues(idMode=$idMode, ttlMin=$ttlMin)"
}

/** Dove stanno le impostazioni salvate; nei test un finto in memoria. */
interface SettingsStore {
    fun read(): SettingsValues
    fun write(v: SettingsValues)
}

class ConfigSettingsStore(private val config: JarvisConfig) : SettingsStore {
    override fun read() = SettingsValues(
        url = config.url,
        token = config.token,
        ttlMin = (config.ttlMillis / 60_000L).coerceAtLeast(1).toString(),
        idMode = config.deviceIdMode,
        customId = config.customDeviceId,
        wearId = config.wearDeviceId,
        watchMedia = config.watchLiveMediaUsage,
        watch24k = config.watchLive24k,
        liveOnTap = config.liveOnTap,
    )

    override fun write(v: SettingsValues) {
        config.url = v.url
        config.token = v.token
        config.deviceIdMode = v.idMode
        if (v.idMode == JarvisConfig.MODE_CUSTOM) config.customDeviceId = v.customId
        if (v.wearId.isNotBlank()) config.wearDeviceId = v.wearId
        config.watchLiveMediaUsage = v.watchMedia
        config.watchLive24k = v.watch24k
        config.liveOnTap = v.liveOnTap
        v.minutes?.let { config.ttlMillis = it * 60_000L }
    }
}

/**
 * Bozza delle impostazioni (DESIGN-ux-app.md 5.6). È un ViewModel: piegare il telefono o aprire la
 * navigazione non perde quello che si sta scrivendo, e il codice di accesso non finisce mai nello
 * stato che Android salva su disco.
 */
class SettingsDraft : ViewModel() {

    private var store: SettingsStore? = null
    private var saved by mutableStateOf(SettingsValues())

    var values by mutableStateOf(SettingsValues())
        private set

    /** C'è qualcosa da salvare: spazi ai bordi e maiuscole degli identificativi non contano. */
    val hasChanges: Boolean get() = clean(values) != clean(saved)

    val minutesWrong: Boolean get() = values.minutes == null

    /** La schermata si apre: rilegge i valori salvati, a meno di modifiche rimaste in sospeso. */
    fun open(from: SettingsStore) {
        store = from
        if (!hasChanges) reload()
    }

    fun edit(change: (SettingsValues) -> SettingsValues) {
        values = change(values)
    }

    /** Scrive tutto; false = i minuti non sono validi, non si salva niente. */
    fun save(): Boolean {
        val s = store ?: return false
        if (minutesWrong) return false
        s.write(clean(values))
        reload()
        return true
    }

    /** Torna ai valori salvati. */
    fun cancel() = reload()

    private fun reload() {
        val v = store?.read() ?: return
        saved = v
        values = v
    }

    /** Come li salverebbe [JarvisConfig]; l'identificativo dell'orologio vuoto vuol dire "lascia quello di prima". */
    private fun clean(v: SettingsValues) = v.copy(
        url = v.url.trim().removeSuffix("/"),
        token = v.token.trim(),
        ttlMin = v.minutes?.toString() ?: "",
        customId = if (v.idMode == JarvisConfig.MODE_CUSTOM) v.customId.trim().uppercase() else "",
        wearId = v.wearId.trim().uppercase().ifEmpty { saved.wearId },
    )
}
