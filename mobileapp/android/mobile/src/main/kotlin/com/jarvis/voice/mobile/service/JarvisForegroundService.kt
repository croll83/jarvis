package com.jarvis.voice.mobile.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.LifecycleService
import com.jarvis.voice.mobile.core.JarvisRuntime
import com.jarvis.voice.mobile.glasses.GlassesBridgeProvider
import com.jarvis.voice.mobile.live.LocalLiveAudio
import com.jarvis.voice.shared.audio.MicRecorder
import com.jarvis.voice.shared.protocol.EndReason

/**
 * Tiene "calda" la connessione WS nella finestra TTL e possiede il mic locale.
 * Parte on-demand (primo tap) e si autospegne quando il controller torna IDLE a TTL scaduto.
 *
 * NB: FGS di tipo "microphone" richiede RECORD_AUDIO concesso a runtime (Android 14+), e da
 * Android 14 si ottiene solo con l'app visibile: i tipi da provare li dà il bridge degli occhiali
 * ([com.jarvis.voice.mobile.glasses.GlassesBridge.fgsTypeAttempts]). Nella build "glasses" un
 * riavvio da background (START_STICKY, boot) parte senza microfono ("disarmato") e si riarma
 * alla prima apertura dell'app ([rearm]).
 */
class JarvisForegroundService : LifecycleService() {

    private val mic = MicRecorder()
    private var liveAudio: LocalLiveAudio? = null
    /** Il service ha il tipo microphone (vedi [startAsForeground]). */
    private var micArmed = false
    /** startForeground riuscito in onCreate (false = service in chiusura). */
    private var started = false

    override fun onCreate() {
        super.onCreate()
        JarvisRuntime.init(this)
        val c = JarvisRuntime.controller

        // Wiring mic locale ↔ controller (solo modalità standalone telefono)
        c.onLocalMicStart = {
            if (hasRecordPermission()) {
                mic.start { frame -> c.feedMicFrame(frame) }
            }
        }
        c.onLocalMicStop = { mic.stop() }

        // Sessione live hub sul telefono: mic comms + AEC + player 24 kHz, solo in sessione.
        liveAudio = LocalLiveAudio(this) { frame -> c.feedMicFrame(frame) }
        c.liveAudio = liveAudio

        // Fase 3: il tap che apre direttamente Gemini Live vibra (cue: "parla pure").
        c.onLiveRequest = { vibrateTap() }

        started = startAsForeground()
        if (!started) {
            // Solo build "glasses": nessun tipo accettato (riavvio da background senza
            // BLUETOOTH_CONNECT). Meglio fermo che un ciclo di crash; riparte all'apertura dell'app.
            // Notifica "tocca per riattivare" comunque, altrimenti il telecomando resta offline
            // senza dirlo. NB: dopo startForegroundService Android segnala lo stesso il mancato
            // startForeground; RemoteBootReceiver evita il caso controllando BLUETOOTH_CONNECT.
            GlassesBridgeProvider.bridge.onMicArmed(this, false)
            stopSelf()
            return
        }
        // Occhiali Meta (build "glasses"): il loro controller usa il mic di questo service
        GlassesBridgeProvider.bridge.onServiceCreate(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (!started) return START_NOT_STICKY
        // Avvio dall'app visibile con il service disarmato: si riprende il microfono. Mai dal
        // riavvio automatico (intent nullo) né dagli avvii da background dichiarati.
        if (intent != null && intent.action != ACTION_BACKGROUND_START && !micArmed) rearm()
        return START_STICKY
    }

    override fun onDestroy() {
        GlassesBridgeProvider.bridge.onServiceDestroy()
        mic.stop()
        // Senza service la sessione hub del telefono resterebbe sorda e muta fino al timeout
        // dell'hub: si chiude adesso e l'orchestrator lo sa (no-op fuori sessione).
        if (JarvisRuntime.controller.liveAudio === liveAudio) {
            JarvisRuntime.controller.abortLiveSession(EndReason.ERROR)
            JarvisRuntime.controller.liveAudio = null
        }
        liveAudio?.stop()
        JarvisRuntime.controller.onLocalMicStart = null
        JarvisRuntime.controller.onLocalMicStop = null
        JarvisRuntime.controller.onLiveRequest = null
        super.onDestroy()
    }

    /** Vibrazione corta al tap con live (il buffer del comando non la conta: primi 200 ms esclusi dal VAD). */
    private fun vibrateTap() {
        runCatching {
            val v: Vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            if (!v.hasVibrator()) return
            v.vibrate(VibrationEffect.createOneShot(TAP_VIBRATION_MS, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    private fun hasRecordPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun buildNotification(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "JARVIS", NotificationManager.IMPORTANCE_LOW)
            )
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("JARVIS attivo")
            .setContentText("Connessione vocale pronta")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .apply { GlassesBridgeProvider.bridge.notificationActions(this@JarvisForegroundService).forEach { addAction(it) } }
            .build()
    }

    /**
     * startForeground con il primo tipo accettato tra quelli del bridge. Build standard: un solo
     * tentativo (microphone) e l'eccezione resta, come prima. false = nessun tipo accettato
     * (solo con più tentativi, cioè nella build "glasses").
     */
    private fun startAsForeground(): Boolean {
        val n = buildNotification()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, n)
            micArmed = true
            GlassesBridgeProvider.bridge.onMicArmed(this, true)
            return true
        }
        val attempts = GlassesBridgeProvider.bridge.fgsTypeAttempts()
        var error: RuntimeException? = null
        for (type in attempts) {
            try {
                startForeground(NOTIF_ID, n, type)
                micArmed = type and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0
                GlassesBridgeProvider.bridge.onMicArmed(this, micArmed)
                if (!micArmed) Log.w(TAG, "foreground service senza microfono (tipo $type)")
                return true
            } catch (e: SecurityException) {
                error = e
                Log.w(TAG, "startForeground tipo $type rifiutato: ${e.message}")
            } catch (e: IllegalStateException) {
                // ForegroundServiceStartNotAllowedException (Android 12+)
                error = e
                Log.w(TAG, "startForeground tipo $type non permesso: ${e.message}")
            }
        }
        if (attempts.size <= 1) throw error ?: IllegalStateException("nessun tipo di foreground service")
        Log.e(TAG, "nessun tipo di foreground service accettato: service fermato")
        return false
    }

    /**
     * Riprende il tipo microphone (app visibile: Android lo concede). Solo i tentativi che lo
     * contengono; un rifiuto lascia il service com'è.
     */
    private fun rearm() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val n = buildNotification()
        for (type in GlassesBridgeProvider.bridge.fgsTypeAttempts()) {
            if (type and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE == 0) continue
            try {
                startForeground(NOTIF_ID, n, type)
                micArmed = true
                Log.i(TAG, "microfono riarmato (tipo $type)")
                GlassesBridgeProvider.bridge.onMicArmed(this, true)
                return
            } catch (e: SecurityException) {
                Log.w(TAG, "riarmo con tipo $type rifiutato: ${e.message}")
            } catch (e: IllegalStateException) {
                Log.w(TAG, "riarmo con tipo $type non permesso: ${e.message}")
            }
        }
    }

    companion object {
        private const val TAG = "JarvisFGS"
        private const val CHANNEL_ID = "jarvis_voice"
        /** Avvio da background (boot, aggiornamento): nessun tentativo di riarmo del microfono. */
        const val ACTION_BACKGROUND_START = "com.jarvis.voice.action.BACKGROUND_START"
        private const val ACTION_REARM = "com.jarvis.voice.action.REARM"
        private const val NOTIF_ID = 42
        private const val TAP_VIBRATION_MS = 40L

        fun start(context: Context) {
            val i = Intent(context, JarvisForegroundService::class.java)
            ContextCompat.startForegroundService(context, i)
        }

        /** Avvio da un receiver di boot o di aggiornamento: Android dà solo tipi senza microfono. */
        fun startInBackground(context: Context) {
            val i = Intent(context, JarvisForegroundService::class.java).setAction(ACTION_BACKGROUND_START)
            ContextCompat.startForegroundService(context, i)
        }

        /**
         * Con l'app visibile: riprende il microfono di un service disarmato (no-op se è armato).
         * startService e non startForegroundService: il service è già in primo piano, e se non
         * esiste ancora lo crea onCreate con startForeground.
         */
        fun rearm(context: Context) {
            runCatching {
                context.startService(Intent(context, JarvisForegroundService::class.java).setAction(ACTION_REARM))
            }.onFailure { Log.w(TAG, "riarmo non avviato: ${it.message}") }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, JarvisForegroundService::class.java))
        }
    }
}
