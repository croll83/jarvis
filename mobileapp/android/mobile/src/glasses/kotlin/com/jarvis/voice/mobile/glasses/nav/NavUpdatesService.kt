package com.jarvis.voice.mobile.glasses.nav

import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.util.Log
import com.google.android.libraries.mapsplatform.turnbyturn.TurnByTurnManager
import com.google.android.libraries.mapsplatform.turnbyturn.model.NavInfo
import com.google.android.libraries.mapsplatform.turnbyturn.model.StepInfo

/**
 * Servizio che riceve il flusso turn-by-turn del Navigation SDK (DESIGN-navigazione.md, 1.2,
 * compito 4): l'SDK lo lega con `registerServiceForNavUpdates` e gli manda un `NavInfo` circa una
 * volta al secondo via [Messenger] (`TurnByTurnManager.MSG_NAV_INFO`). Stesso processo dell'app.
 *
 * NON è un servizio in primo piano e non ha notifiche: lo tiene vivo il legame dell'SDK, e in
 * primo piano ci sono già il `NavigationService` dell'SDK (tipo location, con la sua notifica
 * durante la guida) e il nostro `JarvisForegroundService`. Così, a navigazione finita
 * (`unregisterServiceForNavUpdates`), non resta nessuna notifica orfana.
 *
 * Il `NavInfo` diventa un [NavInfoSnapshot] (niente tipi dell'SDK fuori dal motore) e va a
 * [sink], che il motore imposta e porta sul thread principale. Niente coordinate: il NavInfo non
 * ne ha.
 */
class NavUpdatesService : Service() {

    private var thread: HandlerThread? = null
    private var messenger: Messenger? = null
    private val tbt: TurnByTurnManager by lazy { TurnByTurnManager.createInstance() }

    override fun onCreate() {
        super.onCreate()
        val t = HandlerThread("JarvisNavUpdates", Process.THREAD_PRIORITY_DEFAULT).also { it.start() }
        thread = t
        messenger = Messenger(Incoming(t.looper))
        val n = instances.incrementAndGet()
        NavLog.i(TAG, "servizio degli aggiornamenti legato dal Navigation SDK" + if (n > 1) " ($n istanze vive)" else "")
    }

    override fun onBind(intent: Intent?): IBinder? = messenger?.binder

    override fun onDestroy() {
        thread?.quitSafely()
        thread = null
        messenger = null
        instances.decrementAndGet()
        NavLog.i(TAG, "servizio degli aggiornamenti slegato")
        super.onDestroy()
    }

    private inner class Incoming(looper: Looper) : Handler(looper) {
        override fun handleMessage(msg: Message) {
            if (msg.what != TurnByTurnManager.MSG_NAV_INFO) return
            val info = runCatching { tbt.readNavInfoFromBundle(msg.data) }
                .onFailure { Log.w(TAG, "NavInfo illeggibile: ${it.javaClass.simpleName}") }
                .getOrNull() ?: return
            val snap = runCatching { snapshot(info) }
                .onFailure { Log.w(TAG, "NavInfo non tradotto: ${it.javaClass.simpleName}") }
                .getOrNull() ?: return
            sink?.invoke(snap)
        }
    }

    companion object {
        private const val TAG = "JarvisNavUpdates"

        /**
         * Destinazione dei NavInfo (thread del servizio). La imposta [GoogleNavEngine] prima di
         * registrare il servizio e la toglie allo stop.
         */
        @Volatile
        var sink: ((NavInfoSnapshot) -> Unit)? = null

        private val instances = java.util.concurrent.atomic.AtomicInteger()

        /** Istanze del servizio vive adesso (0 o 1; di più = legami non sciolti), per il log. */
        val alive: Int get() = instances.get()

        /** Passi successivi chiesti all'SDK (`numNextStepsToPreview`): la banda usa il primo. */
        const val NEXT_STEPS = 2

        internal fun snapshot(info: NavInfo): NavInfoSnapshot = NavInfoSnapshot(
            navState = info.navState,
            current = info.currentStep?.let(::step),
            remaining = info.remainingSteps?.mapNotNull { s -> s?.let(::step) }.orEmpty(),
            distanceToStepM = info.distanceToCurrentStepMeters,
            timeToStepS = info.timeToCurrentStepSeconds,
            distanceToFinalM = info.distanceToFinalDestinationMeters,
            timeToFinalS = info.timeToFinalDestinationSeconds,
            routeChanged = info.routeChanged,
        )

        internal fun step(s: StepInfo): NavStep = NavStep(
            maneuver = NavManeuver.fromSdk(s.maneuver),
            roadName = s.fullRoadName.orEmpty(),
            simpleRoadName = s.simpleRoadName.orEmpty(),
            instruction = s.fullInstructionText.orEmpty(),
            roundaboutExit = s.roundaboutTurnNumber?.takeIf { it > 0 },
            exitNumber = s.exitNumber.orEmpty(),
            lanes = s.lanes.orEmpty().map { lane ->
                NavLane(lane.laneDirections().orEmpty().map { d ->
                    NavLaneDirection(NavLaneShape.fromSdk(d.laneShape()), d.isRecommended == true)
                })
            },
            distanceFromPrevM = s.distanceFromPrevStepMeters,
            drivingSide = NavDrivingSide.fromSdk(s.drivingSide),
            stepNumber = s.stepNumber,
        )
    }
}
