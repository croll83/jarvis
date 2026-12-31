package com.jarvis.voice.glasses

import com.jarvis.voice.glasses.LiveGlassesHealth.Action
import com.jarvis.voice.glasses.LiveGlassesHealth.Event
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Supervisore della live (DESIGN-fase3-4.md, 6.2). */
class LiveGlassesHealthTest {

    private val h = LiveGlassesHealth()
    private var now = 0L

    private fun glasses(hinge: Boolean? = true, link: GlassesLinkState? = GlassesLinkState.CONNECTED, thermal: String = "NONE") =
        h.onEvent(Event.Glasses(link, hinge, thermal), now)

    private fun tick(hinge: Boolean? = null, link: GlassesLinkState? = null) = h.onEvent(Event.Tick(hinge, link), now)

    @Test fun foldFor20s_endsTheLive() {
        assertEquals(listOf(Action.FoldStarted(LiveGlassesHealth.FOLD_END_LIVE_MS)), glasses(hinge = false))
        // stesso stato di nuovo: niente timer nuovo
        assertEquals(emptyList<Action>(), glasses(hinge = false))
        now = LiveGlassesHealth.FOLD_END_LIVE_MS - 1
        assertEquals(emptyList<Action>(), tick())
        now = LiveGlassesHealth.FOLD_END_LIVE_MS
        assertEquals(listOf(Action.EndLive(LiveGlassesHealth.FOLD_END_WHY)), tick())
        now += 60_000
        assertEquals(emptyList<Action>(), tick())
    }

    @Test fun reopenedBeforeTheTimer_cancels() {
        glasses(hinge = false)
        now = 10_000
        assertEquals(listOf<Action>(Action.FoldCancelled), glasses(hinge = true))
        now = 60_000
        assertEquals(emptyList<Action>(), tick())
    }

    @Test fun hingeClosedStreamError_startsTheTimerToo() {
        assertEquals(listOf(Action.FoldStarted(LiveGlassesHealth.FOLD_END_LIVE_MS)), h.onEvent(Event.StreamError("HINGE_CLOSED"), now))
        now = LiveGlassesHealth.FOLD_END_LIVE_MS
        assertEquals(listOf(Action.EndLive(LiveGlassesHealth.FOLD_END_WHY)), tick())
    }

    @Test fun hingeClosedStreamError_cancelledByTicksWithTheHingeOpen() {
        // GlassesSdk.devices non riemette metadati uguali: la cerniera aperta arriva solo col Tick
        h.onEvent(Event.StreamError("HINGE_CLOSED"), now)
        now = LiveGlassesHealth.HINGE_STALE_MS - 1
        assertEquals(emptyList<Action>(), tick(hinge = true, link = GlassesLinkState.CONNECTED))
        now = LiveGlassesHealth.HINGE_STALE_MS
        // scollegati: potrebbero essere piegati davvero, il timer resta
        assertEquals(emptyList<Action>(), tick(hinge = true, link = GlassesLinkState.DISCONNECTED))
        assertEquals(listOf<Action>(Action.FoldCancelled), tick(hinge = true, link = GlassesLinkState.CONNECTED))
        now = LiveGlassesHealth.FOLD_END_LIVE_MS * 2
        assertEquals(emptyList<Action>(), tick(hinge = true, link = GlassesLinkState.CONNECTED))
    }

    @Test fun linkLostFor120s_warnsOnThePhone_andClearsWhenBack() {
        glasses(link = GlassesLinkState.DISCONNECTED)
        now = LiveGlassesHealth.LINK_WARNING_MS - 1
        assertEquals(emptyList<Action>(), tick())
        now = LiveGlassesHealth.LINK_WARNING_MS
        assertEquals(listOf(Action.PhoneWarning(LiveGlassesHealth.LINK_WARNING)), tick())
        assertEquals(emptyList<Action>(), tick())
        assertEquals(listOf(Action.PhoneWarning(null)), glasses(link = GlassesLinkState.CONNECTED))
    }

    @Test fun linkLostWhileFolded_isTheFoldTimer() {
        glasses(hinge = false, link = GlassesLinkState.DISCONNECTED)
        now = LiveGlassesHealth.LINK_WARNING_MS
        assertEquals(listOf(Action.EndLive(LiveGlassesHealth.FOLD_END_WHY)), tick())
    }

    @Test fun thermal_alertOncePerEpisode() {
        assertEquals(listOf(Action.LensAlert(LiveGlassesHealth.THERMAL_ALERT, LiveGlassesHealth.ALERT_MS)), glasses(thermal = "SEVERE"))
        assertEquals(emptyList<Action>(), glasses(thermal = "CRITICAL"))
        assertEquals(emptyList<Action>(), h.onEvent(Event.StreamError("THERMAL_HOT"), now))
        glasses(thermal = "MODERATE")
        assertEquals(listOf(Action.LensAlert(LiveGlassesHealth.THERMAL_ALERT, LiveGlassesHealth.ALERT_MS)),
            h.onEvent(Event.StreamError("THERMAL_HOT"), now))
    }

    @Test fun thermalCriticalSession_lensRetriedOnceAfter120sWhenCool() {
        h.onEvent(Event.SessionError("THERMAL_CRITICAL"), now)
        glasses(thermal = "SEVERE")
        now = LiveGlassesHealth.LENS_RETRY_MS
        assertEquals(emptyList<Action>(), tick())   // ancora caldo
        glasses(thermal = "MODERATE")
        assertEquals(listOf<Action>(Action.RetryLens), tick())
        now += LiveGlassesHealth.LENS_RETRY_MS
        assertEquals(emptyList<Action>(), tick())
    }

    @Test fun batteryCritical_nothingToDo() {
        assertEquals(emptyList<Action>(), h.onEvent(Event.SessionError("BATTERY_CRITICAL"), now))
    }

    @Test fun reset_clearsTimersAndWarning() {
        glasses(hinge = false)
        glasses(hinge = null, link = GlassesLinkState.DISCONNECTED)
        now = LiveGlassesHealth.FOLD_END_LIVE_MS - 1
        tick()
        h.onEvent(Event.Glasses(GlassesLinkState.DISCONNECTED, true, "NONE"), 0)
        now = LiveGlassesHealth.LINK_WARNING_MS * 2
        val actions = tick()
        assertTrue(actions.contains(Action.PhoneWarning(LiveGlassesHealth.LINK_WARNING)))
        assertEquals(listOf(Action.PhoneWarning(null)), h.reset())
        assertEquals(emptyList<Action>(), tick())
    }
}
