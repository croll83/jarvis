package com.jarvis.voice.mobile.glasses.remote

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.jarvis.voice.mobile.glasses.GlassesLink
import com.jarvis.voice.mobile.service.JarvisForegroundService
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Intent del telecomando verso il foreground service (da [WakeActivity] e dalla notifica di ripiego). */
object RemoteIntents {
    const val ACTION_REMOTE_CMD = "com.jarvis.voice.action.REMOTE_CMD"
    private const val EXTRA_ID = "remote_id"
    private const val EXTRA_CMD = "remote_cmd"
    private const val EXTRA_EXP = "remote_exp"
    private const val EXTRA_TAPPED = "remote_tapped"
    private const val EXTRA_PRIO = "remote_prio"
    private const val EXTRA_LAT = "remote_lat"
    private const val EXTRA_WATCH = "remote_from_watch"

    /** [fromWatch] = comando del pulsante "Jarvis occhiali" dell'orologio (esito all'orologio). */
    data class Parsed(val cmd: RemotePush.Cmd, val meta: PushMeta?, val tapped: Boolean, val fromWatch: Boolean = false)

    fun fill(i: Intent, cmd: RemotePush.Cmd, meta: PushMeta?, tapped: Boolean, fromWatch: Boolean = false): Intent = i
        .putExtra(EXTRA_WATCH, fromWatch)
        .putExtra(EXTRA_ID, cmd.id)
        .putExtra(EXTRA_CMD, cmd.cmd.wire)
        .putExtra(EXTRA_EXP, cmd.exp)
        .putExtra(EXTRA_TAPPED, tapped)
        .apply {
            meta?.let {
                putExtra(EXTRA_PRIO, it.prio)
                it.latMs?.let { l -> putExtra(EXTRA_LAT, l) }
            }
        }

    fun service(context: Context, cmd: RemotePush.Cmd, meta: PushMeta?, tapped: Boolean, fromWatch: Boolean = false): Intent =
        fill(Intent(context, JarvisForegroundService::class.java).setAction(ACTION_REMOTE_CMD), cmd, meta, tapped, fromWatch)

    /** Comando che non usa il microfono (`casa`): il service non lo prende, o lo lascia subito. */
    fun withoutMic(i: Intent): Boolean = i.action == ACTION_REMOTE_CMD && i.getStringExtra(EXTRA_CMD) == RemoteCmd.CASA.wire

    fun parse(i: Intent?): Parsed? {
        if (i == null) return null
        val id = i.getStringExtra(EXTRA_ID)?.takeIf { it.isNotEmpty() && it.length <= RemotePushGate.MAX_ID_LEN } ?: return null
        val cmd = RemoteCmd.of(i.getStringExtra(EXTRA_CMD)) ?: return null
        val exp = i.getLongExtra(EXTRA_EXP, 0L)
        val meta = i.getStringExtra(EXTRA_PRIO)?.let { PushMeta(it, if (i.hasExtra(EXTRA_LAT)) i.getLongExtra(EXTRA_LAT, 0L) else null) }
        return Parsed(RemotePush.Cmd(id, cmd, exp), meta, i.getBooleanExtra(EXTRA_TAPPED, false), i.getBooleanExtra(EXTRA_WATCH, false))
    }
}

/**
 * Finestra nera, senza contenuti, aperta da un comando del telecomando quando il foreground
 * service non c'è (TELECOMANDO.md, 11.5), o da un "Hey Meta, apri Jarvis" arrivato solo sul
 * canale con l'app in background ([voiceIntent]). Serve solo a rendere l'app visibile per un attimo:
 * da Android 14 il tipo `microphone` del foreground service si ottiene solo così (o dal tocco
 * di una notifica). L'avvio da background è permesso da "Mostra sopra altre app".
 *
 * Sopra la schermata di blocco e a schermo acceso ([setShowWhenLocked], [setTurnScreenOn]),
 * luminosità al minimo, fuori dai recenti e con un task suo (non porta in primo piano
 * MainActivity). In onResume avvia il service con il comando; si chiude appena il service ha il
 * microfono (deve fare startForeground mentre questa activity è visibile), al massimo dopo
 * [MAX_SHOW_MS].
 */
class WakeActivity : ComponentActivity() {

    private val handler = Handler(Looper.getMainLooper())
    private var started = false
    private var parsed: RemoteIntents.Parsed? = null
    /** Aperta per un "Hey Meta, apri Jarvis" (HeyMeta): solo il service col microfono, nessun comando. */
    private var voice = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.attributes = window.attributes.apply { screenBrightness = MIN_BRIGHTNESS }
        voice = intent.getBooleanExtra(EXTRA_VOICE, false)
        parsed = if (voice) null else RemoteIntents.parse(intent)
        if ((parsed == null && !voice) || savedInstanceState != null) {
            // Ricreata (rotazione, piega del Fold): il comando l'ha già avviato l'istanza di prima
            finishNow()
            return
        }
        GlassesLink.init(this)
        handler.postDelayed({ if (!isFinishing) finishNow() }, MAX_SHOW_MS)
    }

    override fun onResume() {
        super.onResume()
        val p = parsed
        if (p == null && !voice) return
        if (started) return
        started = true
        try {
            if (p != null) {
                ContextCompat.startForegroundService(this, RemoteIntents.service(this, p.cmd, p.meta, tapped = false, fromWatch = p.fromWatch))
                Log.i(TAG, "comando ${p.cmd.id} ${p.cmd.cmd.wire}: foreground service avviato dall'activity")
            } else {
                // Avvio a voce: un service vivo e disarmato si riarma in onStartCommand (app visibile)
                JarvisForegroundService.start(this)
                Log.i(TAG, "avvio a voce: foreground service avviato dall'activity")
            }
        } catch (e: RuntimeException) {
            // ForegroundServiceStartNotAllowedException o SecurityException: ci pensa il ripiego
            Log.w(TAG, "foreground service non avviato: ${e.message}")
            finishNow()
            return
        }
        // Solo dopo l'avvio: la chiusura non deve precedere il comando al service
        lifecycleScope.launch {
            // Per il menu Casa basta il service: il microfono non serve e non arriva
            val noMic = p?.cmd?.cmd == RemoteCmd.CASA
            combine(GlassesLink.attached, GlassesLink.micArmed) { a, m -> a && (m || noMic) }.first { it }
            Log.i(TAG, "foreground service pronto: chiudo")
            finishNow()
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun finishNow() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    companion object {
        private const val TAG = "WakeActivity"
        /** Oltre, si chiude comunque: il ripiego lo decide [RemoteWake] a 2,5 s. */
        const val MAX_SHOW_MS = 1_500L
        /** Luminosità della finestra (0 = retroilluminazione spenta, che non si vuole). */
        private const val MIN_BRIGHTNESS = 0.01f

        private const val EXTRA_VOICE = "voice_launch"

        /** Per [com.jarvis.voice.mobile.glasses.HeyMeta]: "Hey Meta" arrivato solo sul canale, app in background. */
        fun voiceIntent(context: Context): Intent =
            Intent(context, WakeActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
            ).putExtra(EXTRA_VOICE, true)

        fun intent(context: Context, cmd: RemotePush.Cmd, meta: PushMeta?, fromWatch: Boolean = false): Intent =
            RemoteIntents.fill(
                Intent(context, WakeActivity::class.java).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                ),
                cmd, meta, tapped = false, fromWatch = fromWatch,
            )
    }
}
