package com.jarvis.voice.mobile.glasses

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.jarvis.voice.glasses.GlassesSdk
import com.jarvis.voice.glasses.GlassesVoice
import com.jarvis.voice.glasses.VoiceChannelState
import com.jarvis.voice.glasses.VoiceLaunch
import com.jarvis.voice.mobile.glasses.VoiceStartPolicy.Step
import com.jarvis.voice.mobile.glasses.remote.RemoteDiary
import com.jarvis.voice.mobile.glasses.remote.WakeActivity
import com.jarvis.voice.mobile.service.JarvisForegroundService
import com.jarvis.voice.shared.protocol.LiveWake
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
 *    sicurezza da GlassesActivity: intent con l'extra `source=meta-smart-glasses`. Prepara
 *    soltanto: con il telefono bloccato o lo schermo spento l'activity si mostra sopra la
 *    schermata di blocco (coperta di nero se il telefono è bloccato: niente storico visibile)
 *    finché il tentativo non ha un esito, e il suo onResume avvia o riarma il service col
 *    microfono. Se il LaunchApp non arriva entro [VoiceStartPolicy.INTENT_ONLY_WAIT_MS] l'intent da
 *    solo fa l'azione (0.7.3, [VoiceStartPolicy.intentAloneMayStart]; nel diario `path:
 *    intent_only`). Un intent ripetuto entro [VoiceStartPolicy.INTENT_DEDUP_MS] è lo stesso "Hey
 *    Meta" e si ignora; uno riaperto dai recenti (FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) anche. Col
 *    canale fermo l'intent lo fa ricreare subito ([GlassesVoice.kick]);
 *  - [onInvocation], dal canale di [GlassesVoice]: autorizza l'avvio e risponde a Meta AI appena
 *    la decisione è presa, al più [VoiceStartPolicy.ANSWER_DEADLINE_MS] dopo il suo arrivo. Un
 *    LaunchApp arrivato dopo un avvio col solo intent risponde con quell'esito, una volta sola e
 *    senza un secondo avvio.
 *
 * Con un turno o una live già in corso un "Hey Meta" non li tocca: risponde "già attivo". Lo
 * stesso "Hey Meta" può far chiudere la sessione DAT agli occhiali (Meta AI prende la lente): per
 * [VoiceStartPolicy.VOICE_GRACE_MS] dopo un segnale, e [VoiceStartPolicy.VOICE_GRACE_AFTER_ANSWER_MS]
 * dopo la risposta, [inVoiceGrace] fa riagganciare la sessione invece di chiudere la live. Se la
 * sessione si chiude prima che arrivi qualunque segnale, la live si chiude e il LaunchApp ne avvia
 * una nuova.
 *
 * Se il processo muore durante un tentativo la risposta non parte: Meta AI mostra il suo ripiego.
 *
 * Tutto finisce anche nel diario remoto ([RemoteDiary]): intent, LaunchApp, risposte a Meta AI ed
 * esiti, e gli eventi del canale ([GlassesVoice.diary]). Una live avviata da qui porta
 * `via: hey_meta` ([LiveWake.VIA_HEY_META]).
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
    private var cover: WeakReference<View>? = null

    /** Fino a quando una sessione DAT chiusa dagli occhiali si riaggancia (elapsedRealtime). */
    @Volatile private var graceUntil = 0L

    /** Ultimo avvio a voce, per le impostazioni. */
    data class Last(val at: Long, val text: String)

    private val _last = MutableStateFlow<Last?>(null)
    val last: StateFlow<Last?> = _last.asStateFlow()

    /** Da GlassesLink.init: apre il canale delle invocazioni (una volta per processo). */
    fun init(context: Context) {
        if (!::appCtx.isInitialized) appCtx = context.applicationContext
        RemoteDiary.init(appCtx)
        if (GlassesVoice.diary == null) GlassesVoice.diary = { ev, f -> RemoteDiary.log(ev, *f.toList().toTypedArray()) }
        GlassesVoice.start(::onInvocation)
    }

    /**
     * App in primo piano (onResume di MainActivity): un canale in attesa di riapertura riapre
     * subito, così un "Hey Meta" detto subito dopo lo trova in ascolto.
     */
    fun onAppForeground() {
        if (!::appCtx.isInitialized) return
        GlassesVoice.kick(GlassesVoice.KICK_FOREGROUND)
    }

    /**
     * true = un "Hey Meta" è appena arrivato o ha appena avuto risposta: una sessione DAT chiusa
     * dagli occhiali adesso è Meta AI che prende la lente, non il gesto di uscita (GlassesLink).
     */
    fun inVoiceGrace(): Boolean = SystemClock.elapsedRealtime() < graceUntil

    private fun extendGrace(ms: Long) {
        val until = SystemClock.elapsedRealtime() + ms
        if (until > graceUntil) graceUntil = until
    }

    /**
     * Intent arrivato a un'activity. true = era un avvio a voce di Meta AI (gestito, o ignorato
     * perché riaperto dai recenti). Solo thread principale.
     */
    fun onIntent(activity: Activity, intent: Intent?, claimService: Boolean = false): Boolean {
        if (!GlassesVoice.isVoiceLaunchIntent(intent)) return false
        init(activity)
        if (intent != null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) {
            // Android 9-11: Indietro chiude MainActivity e i recenti la ricreano con l'intent di Meta AI
            Log.i(TAG, "avvio a voce: intent riaperto dai recenti su ${activity.javaClass.simpleName}, ignorato")
            RemoteDiary.log("meta_intent", "activity" to activity.javaClass.simpleName, "history" to true)
            return true
        }
        // Il canale potrebbe essere in attesa di riapertura o fermo: Meta AI aspetta la risposta lì
        val channel = GlassesVoice.state.value
        GlassesVoice.kick()
        extendGrace(VoiceStartPolicy.VOICE_GRACE_MS)
        val locked = activity.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
        val j = attempts.onIntent(unlocked = !locked)
        if (j.duplicate) {
            // Stesso "Hey Meta" (Meta AI manda a volte l'intent due volte): il tentativo è già avviato
            Log.i(TAG, "avvio a voce: intent ripetuto su ${activity.javaClass.simpleName}, stesso tentativo ${j.attempt.id}")
            RemoteDiary.log(
                "meta_intent",
                "activity" to activity.javaClass.simpleName, "history" to false, "attempt" to j.attempt.id,
                "duplicate" to true, "channel" to channel,
            )
            // Tentativo ancora aperto: anche questa activity (di solito la stessa, singleTask) resta
            // sopra la schermata di blocco e prende il microfono; nessun secondo avvio
            if (!j.attempt.result.isCompleted) {
                holdOverKeyguard(activity, locked)
                if (claimService) claimServiceOnResume(activity, j.attempt)
            }
            return true
        }
        Log.i(
            TAG,
            "avvio a voce: intent di Meta AI su ${activity.javaClass.simpleName} " +
                "(tentativo ${j.attempt.id}, ${if (j.isNew) "nuovo" else "agganciato al LaunchApp"}, " +
                "telefono ${if (locked) "bloccato" else "sbloccato"}, " +
                "canale ${GlassesVoice.state.value}, registrazione ${GlassesSdk.registration.value}, " +
                "occhiali ${GlassesSdk.firstGlasses()?.link ?: "non visti"})",
        )
        RemoteDiary.log(
            "meta_intent",
            "activity" to activity.javaClass.simpleName, "history" to false, "attempt" to j.attempt.id,
            "joined" to !j.isNew, "locked" to locked, "channel" to channel,
            "registration" to GlassesSdk.registration.value, "glasses" to (GlassesSdk.firstGlasses()?.link ?: "none"),
        )
        holdOverKeyguard(activity, locked)
        if (claimService) claimServiceOnResume(activity, j.attempt)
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
        extendGrace(VoiceStartPolicy.VOICE_GRACE_MS)
        main.launch {
            val j = attempts.onInvocation()
            // Arrivato dopo che il solo intent ha già deciso (avviato, mappa): risponde con quell'esito
            val late = !j.isNew && j.attempt.result.isCompleted
            Log.i(
                TAG,
                "avvio a voce: LaunchApp #${v.seq} (tentativo ${j.attempt.id}, " +
                    (if (j.isNew) "nuovo, nessun intent ancora)" else "agganciato all'intent)") +
                    (if (late) ", in ritardo: esito già deciso" else ""),
            )
            RemoteDiary.log("launch_app", "inv" to v.seq, "attempt" to j.attempt.id, "joined" to !j.isNew, "late" to late)
            try {
                if (j.isNew) run(j.attempt)
                // Risposta appena c'è la decisione, al più ANSWER_DEADLINE_MS dopo l'arrivo
                val left = (v.receivedAt + VoiceStartPolicy.ANSWER_DEADLINE_MS - SystemClock.elapsedRealtime()).coerceAtLeast(0)
                val outcome = withTimeoutOrNull(left) { j.attempt.result.await() }
                val r = outcome?.let(VoiceStartPolicy::reply) ?: VoiceStartPolicy.pendingReply().also {
                    Log.i(TAG, "LaunchApp #${v.seq}: nessun esito dopo ${VoiceStartPolicy.ANSWER_DEADLINE_MS} ms, rispondo che si sta avviando")
                }
                val accepted = if (r.success) v.success(r.text) else v.failure(r.text)
                noteAnswer(v, r.success, r.text, accepted, timedOut = outcome == null)
            } catch (e: Exception) {
                // Meta AI non deve restare in attesa nemmeno per un errore nostro
                Log.w(TAG, "LaunchApp #${v.seq}: errore ${e.message}")
                val text = "Jarvis ha avuto un errore"
                noteAnswer(v, false, text, v.failure(text), timedOut = false)
            } finally {
                extendGrace(VoiceStartPolicy.VOICE_GRACE_AFTER_ANSWER_MS)
                j.attempt.answered.complete(Unit)
            }
        }
    }

    /** Risposta mandata a Meta AI, nel diario: le nostre frasi fisse, mai testo di Meta AI. */
    private fun noteAnswer(v: VoiceLaunch, ok: Boolean, text: String?, accepted: Boolean, timedOut: Boolean) {
        RemoteDiary.log(
            "voice_answer",
            "inv" to v.seq, "ok" to ok, "reply" to text, "accepted" to accepted, "pending_reply" to timedOut,
            "ms" to (if (v.answeredAt > 0) v.answeredAt - v.receivedAt else null),
        )
    }

    /** Esegue il tentativo; l'esito si decide una volta sola (in [execute] per un avvio). */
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
            attempts.finish(a, outcome)
            val ms = SystemClock.elapsedRealtime() - a.startedAt
            Log.i(TAG, "avvio a voce, tentativo ${a.id}: $outcome dopo $ms ms (${a.path ?: "nessuna azione"})")
            RemoteDiary.log(
                "voice_outcome",
                "attempt" to a.id, "outcome" to outcome.toString(), "mode" to mode, "ms" to ms, "path" to a.path,
            )
            _last.value = Last(System.currentTimeMillis(), VoiceStartPolicy.reply(outcome).text)
            releaseKeyguard()
        }
    }

    private suspend fun execute(a: VoiceAttempts.Attempt, mode: GlassesLink.Mode): VoiceOutcome {
        var wakeTried = false
        var lastStep: Step? = null
        // Mappa nascosta o no si decide una volta, al primo segnale: subito dopo Meta AI prende la
        // lente e la sessione si chiude, e uno stato riletto ogni 100 ms direbbe "nascosta" anche
        // con la mappa che Marco stava guardando (review della 0.7.1, punto 1)
        val navHidden = GlassesLink.navMapHidden()
        if (navHidden) Log.i(TAG, "tentativo ${a.id}: navigazione con la mappa nascosta, \"Hey Meta\" la riporta")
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
                launchSeen = a.invocationSeen,
                intentUnlocked = a.intentUnlocked,
                channelListening = GlassesVoice.state.value == VoiceChannelState.LISTENING,
                navMapHidden = navHidden,
            )
            val step = VoiceStartPolicy.decide(f, mode)
            if (step != lastStep) {
                Log.i(TAG, "tentativo ${a.id}: $step ($f)")
                lastStep = step
            }
            when (step) {
                is Step.Done -> return step.outcome
                Step.StartNow -> {
                    // Prima la risposta a Meta AI, poi la sessione DAT (Meta AI tiene gli occhiali
                    // finché non risponde)
                    notePath(a, "start", f)
                    attempts.finish(a, VoiceOutcome.Started(mode))
                    if (a.invocationSeen) withTimeoutOrNull(VoiceStartPolicy.ANSWER_FIRST_MS) { a.answered.await() }
                    return if (GlassesLink.start(mode, askTapIfNoMic = true, via = LiveWake.VIA_HEY_META)) {
                        VoiceOutcome.Started(mode)
                    } else {
                        Log.w(TAG, "tentativo ${a.id}: GlassesLink.start rifiutato dopo la risposta a Meta AI")
                        VoiceOutcome.Failed(VoiceOutcome.Why.START_FAILED, mode)
                    }
                }
                Step.ShowMap -> {
                    // Prima la risposta a Meta AI ("Mappa sulla lente"), poi la mappa: Meta AI tiene
                    // gli occhiali finché non risponde
                    notePath(a, "map", f)
                    attempts.finish(a, VoiceOutcome.NavMapShown)
                    if (a.invocationSeen) withTimeoutOrNull(VoiceStartPolicy.ANSWER_FIRST_MS) { a.answered.await() }
                    GlassesLink.showNavMap("hey_meta")
                    return VoiceOutcome.NavMapShown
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
     * Chi ha autorizzato l'azione ([VoiceAttempts.pathOf]), sul tentativo per `voice_outcome`; col
     * solo intent anche una riga e un evento `voice_intent_only` (nessun LaunchApp entro
     * [VoiceStartPolicy.INTENT_ONLY_WAIT_MS]).
     */
    private fun notePath(a: VoiceAttempts.Attempt, action: String, f: VoiceStartPolicy.Facts) {
        val path = VoiceAttempts.pathOf(a)
        a.path = path
        if (path != VoiceAttempts.PATH_INTENT_ONLY) return
        Log.i(
            TAG,
            "tentativo ${a.id}: nessun LaunchApp dopo ${f.elapsedMs} ms, $action col solo intent " +
                "(telefono ${if (a.intentUnlocked) "sbloccato" else "bloccato"}, canale ${GlassesVoice.state.value})",
        )
        RemoteDiary.log(
            "voice_intent_only",
            "attempt" to a.id, "action" to action, "ms" to f.elapsedMs, "locked" to !a.intentUnlocked,
            "channel" to GlassesVoice.state.value,
        )
    }

    /**
     * Telefono bloccato o schermo spento: l'activity aperta da Meta AI si mostra sopra la
     * schermata di blocco e accende lo schermo, così è visibile e il suo onResume prende il
     * microfono (BirdSpotter, onVoiceLaunch). A telefono bloccato una copertura nera nasconde lo
     * storico e le impostazioni (l'intent si può falsificare). Tutto tolto appena il tentativo ha
     * un esito: il service tiene il microfono anche a schermo bloccato. Lo schermo resta acceso
     * sulla schermata di blocco fino al suo timeout.
     */
    private fun holdOverKeyguard(activity: Activity, locked: Boolean) {
        val screenOff = activity.getSystemService(PowerManager::class.java)?.isInteractive == false
        if (!locked && !screenOff) return
        Log.i(TAG, "avvio a voce a telefono ${if (locked) "bloccato" else "con lo schermo spento"}: ${activity.javaClass.simpleName} sopra la schermata di blocco")
        activity.setShowWhenLocked(true)
        activity.setTurnScreenOn(true)
        if (locked && cover?.get()?.parent == null) {
            runCatching { cover = WeakReference(addCover(activity)) }
                .onFailure { Log.w(TAG, "copertura non aggiunta: ${it.message}") }
        }
        held = WeakReference(activity)
    }

    /** Finestra nera sopra tutto il contenuto, che assorbe i tocchi. */
    private fun addCover(activity: Activity): View {
        val v = FrameLayout(activity).apply {
            setBackgroundColor(Color.BLACK)
            isClickable = true
            isFocusable = true
            addView(
                TextView(activity).apply {
                    text = "Jarvis si avvia..."
                    setTextColor(Color.GRAY)
                    textSize = 16f
                },
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER),
            )
        }
        (activity.window.decorView as ViewGroup).addView(
            v, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        return v
    }

    private fun releaseKeyguard() {
        cover?.get()?.let { v -> (v.parent as? ViewGroup)?.removeView(v) }
        cover = null
        val a = held?.get() ?: return
        held = null
        a.setShowWhenLocked(false)
        a.setTurnScreenOn(false)
        Log.i(TAG, "${a.javaClass.simpleName} di nuovo sotto la schermata di blocco")
    }
}
