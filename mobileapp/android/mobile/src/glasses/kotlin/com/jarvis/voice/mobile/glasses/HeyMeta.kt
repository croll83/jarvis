package com.jarvis.voice.mobile.glasses

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.jarvis.voice.glasses.GlassesSdk
import com.jarvis.voice.glasses.GlassesVoice
import com.jarvis.voice.glasses.VoiceLaunch
import com.jarvis.voice.mobile.glasses.VoiceStartPolicy.Step
import com.jarvis.voice.mobile.glasses.remote.WakeActivity
import com.jarvis.voice.mobile.service.JarvisForegroundService
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference

/**
 * "Hey Meta, apri Jarvis" (build "glasses"): avvia la live (o il turno, preferenza
 * [GlassesPrefs.voiceLaunchMode]) e risponde a Meta AI una volta sola. La logica delle scelte è
 * in [VoiceStartPolicy] e [VoiceAttempts]; qui l'esecuzione sul thread principale.
 *
 * Ingressi:
 *  - [onIntent], da MainActivity (onCreate e onNewIntent, via [DatGlassesBridge]) e per
 *    sicurezza da GlassesActivity: intent di Meta AI con l'extra `source=meta-smart-glasses`. Con
 *    il telefono bloccato o lo schermo spento l'activity si mostra sopra la schermata di blocco
 *    finché il tentativo non ha un esito (il suo onResume avvia o riarma il service col microfono);
 *  - [onInvocation], dal canale di [GlassesVoice]: aspetta l'esito del tentativo e lo manda a
 *    Meta AI con sendSuccess o sendFailure, entro [VoiceStartPolicy.ANSWER_TIMEOUT_MS].
 *
 * Con un turno o una live già in corso un "Hey Meta" non li tocca: risponde "già attivo".
 * Attenzione: lo stesso "Hey Meta" può far chiudere la sessione DAT agli occhiali (Meta AI prende
 * la lente), e GlassesLink chiude allora la live (onEndedByWearer); in quel caso
 * l'invocazione trova Jarvis a riposo e riparte una live nuova.
 */
object HeyMeta {
    private const val TAG = "HeyMeta"

    private lateinit var appCtx: Context
    private val main = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate +
            CoroutineExceptionHandler { _, e -> Log.w(TAG, "coroutine: ${e.message}") }
    )
    private val attempts = VoiceAttempts(VoiceStartPolicy.JOIN_WINDOW_MS, SystemClock::elapsedRealtime)

    /** Activity mostrata sopra la schermata di blocco per questo avvio (solo thread principale). */
    private var held: WeakReference<Activity>? = null

    /** Ultimo avvio a voce, per le impostazioni. */
    data class Last(val at: Long, val text: String)

    private val _last = MutableStateFlow<Last?>(null)
    val last: StateFlow<Last?> = _last.asStateFlow()

    /** Da GlassesLink.init: apre il canale delle invocazioni (una volta per processo). */
    fun init(context: Context) {
        if (!::appCtx.isInitialized) appCtx = context.applicationContext
        GlassesVoice.start(::onInvocation)
    }

    /**
     * Intent arrivato a un'activity. true = era un avvio a voce di Meta AI (gestito). Solo
     * thread principale.
     */
    fun onIntent(activity: Activity, intent: Intent?, claimService: Boolean = false): Boolean {
        if (!GlassesVoice.isVoiceLaunchIntent(intent)) return false
        init(activity)
        // Il canale potrebbe essere in attesa di riapertura: Meta AI aspetta la risposta lì
        GlassesVoice.kick()
        val j = attempts.onIntent()
        Log.i(
            TAG,
            "avvio a voce: intent di Meta AI su ${activity.javaClass.simpleName} " +
                "(tentativo ${j.attempt.id}, ${if (j.isNew) "nuovo" else "agganciato al LaunchApp"}, " +
                "canale ${GlassesVoice.state.value}, registrazione ${GlassesSdk.registration.value}, " +
                "occhiali ${GlassesSdk.firstGlasses()?.link ?: "non visti"})",
        )
        if (!j.attempt.result.isCompleted) {
            holdOverKeyguard(activity)
            if (claimService) claimServiceOnResume(activity, j.attempt)
        }
        if (j.isNew) run(j.attempt)
        return true
    }

    /**
     * Activity diversa da MainActivity (che lo fa già in DatGlassesBridge): al primo onResume,
     * visibile, avvia o riarma il foreground service col microfono.
     */
    private fun claimServiceOnResume(activity: Activity, a: VoiceAttempts.Attempt) {
        val owner = activity as? LifecycleOwner ?: return
        owner.lifecycle.addObserver(object : LifecycleEventObserver {
            override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
                if (event != Lifecycle.Event.ON_RESUME) return
                source.lifecycle.removeObserver(this)
                if (a.result.isCompleted || !GlassesChecks.granted(activity, Manifest.permission.RECORD_AUDIO)) return
                if (GlassesLink.attached.value) {
                    DatGlassesBridge.rearmIfNeeded(activity)
                } else {
                    runCatching { JarvisForegroundService.start(activity) }
                        .onFailure { Log.w(TAG, "foreground service non avviato: ${it.message}") }
                }
            }
        })
    }

    /** LaunchApp dal canale (thread del DAT). */
    private fun onInvocation(v: VoiceLaunch) {
        main.launch {
            val j = attempts.onInvocation()
            Log.i(
                TAG,
                "avvio a voce: LaunchApp #${v.seq} (tentativo ${j.attempt.id}, " +
                    if (j.isNew) "nuovo, nessun intent ancora)" else "agganciato all'intent)",
            )
            try {
                if (j.isNew) run(j.attempt)
                val outcome = withTimeoutOrNull(VoiceStartPolicy.ANSWER_TIMEOUT_MS) { j.attempt.result.await() }
                    ?: VoiceOutcome.Failed(VoiceOutcome.Why.TIMEOUT, GlassesLink.prefs.voiceLaunchMode)
                val r = VoiceStartPolicy.reply(outcome)
                if (r.success) v.success(r.text) else v.failure(r.text)
            } catch (e: Exception) {
                // Meta AI non deve restare in attesa nemmeno per un errore nostro
                Log.w(TAG, "LaunchApp #${v.seq}: errore ${e.message}")
                v.failure("Jarvis ha avuto un errore")
            }
        }
    }

    /** Esegue il tentativo e ne fissa l'esito (una volta sola). */
    private fun run(a: VoiceAttempts.Attempt) {
        main.launch {
            val mode = GlassesLink.prefs.voiceLaunchMode
            val outcome = try {
                withTimeoutOrNull(VoiceStartPolicy.HARD_TIMEOUT_MS) { execute(a, mode) }
                    ?: VoiceOutcome.Failed(VoiceOutcome.Why.TIMEOUT, mode)
            } catch (e: Exception) {
                Log.w(TAG, "avvio a voce, tentativo ${a.id}: errore ${e.message}")
                VoiceOutcome.Failed(VoiceOutcome.Why.START_FAILED, mode)
            }
            val ms = SystemClock.elapsedRealtime() - a.startedAt
            if (attempts.finish(a, outcome)) {
                Log.i(TAG, "avvio a voce, tentativo ${a.id}: $outcome dopo $ms ms")
                _last.value = Last(System.currentTimeMillis(), VoiceStartPolicy.reply(outcome).text)
            }
            releaseKeyguard()
        }
    }

    private suspend fun execute(a: VoiceAttempts.Attempt, mode: GlassesLink.Mode): VoiceOutcome {
        var wakeTried = false
        var lastStep: Step? = null
        while (true) {
            val c = GlassesLink.controller
            val f = VoiceStartPolicy.Facts(
                elapsedMs = SystemClock.elapsedRealtime() - a.startedAt,
                micPermission = GlassesChecks.granted(appCtx, Manifest.permission.RECORD_AUDIO),
                busy = GlassesLink.isBusy(),
                live = c.liveHub.value,
                ready = GlassesLink.attached.value && GlassesLink.micArmed.value,
                intentSeen = a.intentSeen,
                wakeTried = wakeTried,
                canDrawOverlays = Settings.canDrawOverlays(appCtx),
            )
            val step = VoiceStartPolicy.decide(f, mode)
            if (step != lastStep) {
                Log.i(TAG, "tentativo ${a.id}: $step ($f)")
                lastStep = step
            }
            when (step) {
                is Step.Done -> return step.outcome
                Step.StartNow -> return if (GlassesLink.start(mode)) {
                    VoiceOutcome.Started(mode)
                } else {
                    VoiceOutcome.Failed(VoiceOutcome.Why.START_FAILED, mode)
                }
                Step.Wait -> delay(VoiceStartPolicy.POLL_MS)
                Step.Wake -> {
                    wakeTried = true
                    try {
                        appCtx.startActivity(WakeActivity.voiceIntent(appCtx))
                        Log.i(TAG, "tentativo ${a.id}: WakeActivity aperta per il microfono")
                    } catch (e: RuntimeException) {
                        Log.w(TAG, "tentativo ${a.id}: WakeActivity non aperta: ${e.message}")
                    }
                    delay(VoiceStartPolicy.POLL_MS)
                }
                Step.AskTap -> {
                    val shown = GlassesActions.notifyTapToStart(appCtx, mode)
                    return VoiceOutcome.Failed(if (shown) VoiceOutcome.Why.TAP_NEEDED else VoiceOutcome.Why.NO_MIC, mode)
                }
            }
        }
    }

    /**
     * Telefono bloccato o schermo spento: l'activity aperta da Meta AI si mostra sopra la
     * schermata di blocco e accende lo schermo, così è visibile e il suo onResume prende il
     * microfono (BirdSpotter, onVoiceLaunch). Tolto appena il tentativo ha un esito: il service
     * tiene il microfono anche a schermo bloccato.
     */
    private fun holdOverKeyguard(activity: Activity) {
        val locked = activity.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
        val screenOff = activity.getSystemService(PowerManager::class.java)?.isInteractive == false
        if (!locked && !screenOff) return
        Log.i(TAG, "avvio a voce a telefono ${if (locked) "bloccato" else "con lo schermo spento"}: ${activity.javaClass.simpleName} sopra la schermata di blocco")
        activity.setShowWhenLocked(true)
        activity.setTurnScreenOn(true)
        held = WeakReference(activity)
    }

    private fun releaseKeyguard() {
        val a = held?.get() ?: return
        held = null
        a.setShowWhenLocked(false)
        a.setTurnScreenOn(false)
        Log.i(TAG, "${a.javaClass.simpleName} di nuovo sotto la schermata di blocco")
    }
}
