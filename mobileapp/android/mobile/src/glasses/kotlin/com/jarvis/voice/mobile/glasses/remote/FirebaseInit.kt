package com.jarvis.voice.mobile.glasses.remote

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.util.Log
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.jarvis.voice.mobile.R

/**
 * Valori del progetto Firebase della build "glasses". Non c'è google-services.json (il repo è
 * pubblico): arrivano da `local.properties` (`fcm_project_id`, `fcm_application_id`,
 * `fcm_api_key`, `fcm_sender_id`; in CI dai secret `FCM_PROJECT_ID`, `FCM_APPLICATION_ID`,
 * `FCM_API_KEY`, `FCM_SENDER_ID`) e build.gradle.kts li mette in stringhe di risorsa.
 */
data class FcmConfig(val projectId: String, val applicationId: String, val apiKey: String, val senderId: String) {
    /** Chiavi di local.properties che mancano (vuoto = configurato). */
    fun missing(): List<String> = buildList {
        if (projectId.isBlank()) add("fcm_project_id")
        if (applicationId.isBlank()) add("fcm_application_id")
        if (apiKey.isBlank()) add("fcm_api_key")
        if (senderId.isBlank()) add("fcm_sender_id")
    }

    val complete: Boolean get() = missing().isEmpty()

    companion object {
        fun fromResources(context: Context) = FcmConfig(
            projectId = context.getString(R.string.jarvis_fcm_project_id).trim(),
            applicationId = context.getString(R.string.jarvis_fcm_application_id).trim(),
            apiKey = context.getString(R.string.jarvis_fcm_api_key).trim(),
            senderId = context.getString(R.string.jarvis_fcm_sender_id).trim(),
        )
    }
}

/**
 * Inizializzazione manuale di Firebase (TELECOMANDO.md, 11.5): l'app di default si crea con
 * [FirebaseApp.initializeApp] e le opzioni costruite a mano, all'avvio del processo
 * ([FcmInitProvider], prima di ogni servizio: un messaggio FCM avvia il processo da freddo).
 * Il FirebaseInitProvider di Firebase è tolto dal manifest del flavor.
 */
object FirebaseInit {
    private const val TAG = "FirebaseInit"

    enum class Status { NOT_CONFIGURED, READY, FAILED }

    @Volatile var status: Status = Status.NOT_CONFIGURED
        private set
    /** Per la sezione Telecomando: chiavi mancanti o errore. */
    @Volatile var detail: String = ""
        private set

    val ready: Boolean get() = status == Status.READY

    @Synchronized
    fun init(context: Context) {
        if (status == Status.READY) return
        val cfg = runCatching { FcmConfig.fromResources(context) }.getOrNull()
        if (cfg == null || !cfg.complete) {
            status = Status.NOT_CONFIGURED
            detail = "mancano " + (cfg?.missing() ?: listOf("fcm_*")).joinToString(", ") + " in local.properties"
            Log.i(TAG, "Firebase non configurato in questa build: $detail")
            return
        }
        try {
            if (FirebaseApp.getApps(context).none { it.name == FirebaseApp.DEFAULT_APP_NAME }) {
                val options = FirebaseOptions.Builder()
                    .setProjectId(cfg.projectId)
                    .setApplicationId(cfg.applicationId)
                    .setApiKey(cfg.apiKey)
                    .setGcmSenderId(cfg.senderId)
                    .build()
                FirebaseApp.initializeApp(context, options)
            }
            status = Status.READY
            detail = ""
            Log.i(TAG, "Firebase pronto (progetto ${cfg.projectId})")
        } catch (e: RuntimeException) {
            status = Status.FAILED
            detail = e.message ?: e.javaClass.simpleName
            Log.e(TAG, "Firebase non inizializzato: $detail")
        }
    }
}

/**
 * Avvio del processo, prima di Application e dei servizi: inizializza Firebase e il telecomando
 * (rinnovo del FID se serve). Non espone dati: tutte le query rispondono vuoto.
 */
class FcmInitProvider : ContentProvider() {
    override fun onCreate(): Boolean {
        val ctx = context ?: return false
        FirebaseInit.init(ctx)
        runCatching { RemoteControl.onProcessStart(ctx) }
            .onFailure { Log.w("FcmInitProvider", "telecomando non inizializzato: ${it.message}") }
        return false
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
