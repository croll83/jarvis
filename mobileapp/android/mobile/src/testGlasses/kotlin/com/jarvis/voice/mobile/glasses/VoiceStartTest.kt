package com.jarvis.voice.mobile.glasses

import com.jarvis.voice.mobile.glasses.GlassesLink.Mode
import com.jarvis.voice.mobile.glasses.VoiceStartPolicy.Facts
import com.jarvis.voice.mobile.glasses.VoiceStartPolicy.Step
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** "Hey Meta, apri Jarvis": scelte dell'avvio, risposta a Meta AI, aggancio intent/LaunchApp. */
class VoiceStartTest {

    private fun facts(
        elapsedMs: Long = 0,
        micPermission: Boolean = true,
        busy: Boolean = false,
        live: Boolean = false,
        ready: Boolean = false,
        intentSeen: Boolean = false,
        wakeTried: Boolean = false,
        canDrawOverlays: Boolean = true,
    ) = Facts(elapsedMs, micPermission, busy, live, ready, intentSeen, wakeTried, canDrawOverlays)

    // ── VoiceStartPolicy.decide ─────────────────────────────────────────────

    @Test fun ready_startsNow() {
        assertEquals(Step.StartNow, VoiceStartPolicy.decide(facts(ready = true), Mode.LIVE))
    }

    @Test fun busy_isAcknowledged_notToggled() {
        // Un secondo "Hey Meta" non deve valere come tap (che chiuderebbe la live)
        val step = VoiceStartPolicy.decide(facts(busy = true, live = true, ready = true), Mode.LIVE)
        assertEquals(Step.Done(VoiceOutcome.AlreadyActive(live = true)), step)
    }

    @Test fun noMicPermission_failsFirst() {
        val step = VoiceStartPolicy.decide(facts(micPermission = false, busy = true, ready = true), Mode.TURN)
        assertEquals(Step.Done(VoiceOutcome.Failed(VoiceOutcome.Why.NO_MIC_PERMISSION, Mode.TURN)), step)
    }

    @Test fun intentSeen_waitsForTheActivityToArmTheMic() {
        // Cold start o telefono bloccato: MainActivity (sopra la schermata di blocco) prende il microfono
        assertEquals(Step.Wait, VoiceStartPolicy.decide(facts(intentSeen = true, elapsedMs = 3_000), Mode.LIVE))
    }

    @Test fun launchAppAlone_waitsGraceThenWakes() {
        assertEquals(Step.Wait, VoiceStartPolicy.decide(facts(elapsedMs = 1_000), Mode.LIVE))
        assertEquals(Step.Wake, VoiceStartPolicy.decide(facts(elapsedMs = VoiceStartPolicy.INTENT_GRACE_MS), Mode.LIVE))
        // Una volta sola: poi si aspetta il service
        assertEquals(Step.Wait, VoiceStartPolicy.decide(facts(elapsedMs = 2_000, wakeTried = true), Mode.LIVE))
    }

    @Test fun launchAppAlone_withoutOverlay_asksTap() {
        val f = facts(elapsedMs = VoiceStartPolicy.INTENT_GRACE_MS, canDrawOverlays = false)
        assertEquals(Step.AskTap, VoiceStartPolicy.decide(f, Mode.LIVE))
    }

    @Test fun deadline_asksTap_evenWhileWaiting() {
        val f = facts(elapsedMs = VoiceStartPolicy.DEADLINE_MS, intentSeen = true, wakeTried = true)
        assertEquals(Step.AskTap, VoiceStartPolicy.decide(f, Mode.TURN))
    }

    @Test fun readyAtTheLastMoment_stillStarts() {
        val f = facts(elapsedMs = VoiceStartPolicy.DEADLINE_MS + 10, ready = true)
        assertEquals(Step.StartNow, VoiceStartPolicy.decide(f, Mode.LIVE))
    }

    @Test fun timeouts_areOrdered() {
        // Meta AI riceve sempre una risposta: l'esito arriva prima che scada l'attesa del LaunchApp
        assertTrue(VoiceStartPolicy.INTENT_GRACE_MS < VoiceStartPolicy.DEADLINE_MS)
        assertTrue(VoiceStartPolicy.DEADLINE_MS < VoiceStartPolicy.HARD_TIMEOUT_MS)
        assertTrue(VoiceStartPolicy.HARD_TIMEOUT_MS < VoiceStartPolicy.ANSWER_TIMEOUT_MS)
        assertTrue(VoiceStartPolicy.ANSWER_TIMEOUT_MS <= 10_000)
    }

    // ── VoiceStartPolicy.reply ──────────────────────────────────────────────

    @Test fun replies() {
        assertEquals(VoiceReply(true, "Jarvis Live in ascolto"), VoiceStartPolicy.reply(VoiceOutcome.Started(Mode.LIVE)))
        assertEquals(VoiceReply(true, "Jarvis ti ascolta"), VoiceStartPolicy.reply(VoiceOutcome.Started(Mode.TURN)))
        assertEquals(VoiceReply(true, "Jarvis Live è già attivo"), VoiceStartPolicy.reply(VoiceOutcome.AlreadyActive(true)))
        assertEquals(VoiceReply(true, "Jarvis è già attivo"), VoiceStartPolicy.reply(VoiceOutcome.AlreadyActive(false)))
        val tap = VoiceStartPolicy.reply(VoiceOutcome.Failed(VoiceOutcome.Why.TAP_NEEDED, Mode.LIVE))
        assertEquals(VoiceReply(false, "Premi Live nella notifica sul telefono"), tap)
        assertEquals(
            "Premi Parla nella notifica sul telefono",
            VoiceStartPolicy.reply(VoiceOutcome.Failed(VoiceOutcome.Why.TAP_NEEDED, Mode.TURN)).text,
        )
        for (why in VoiceOutcome.Why.values()) {
            val r = VoiceStartPolicy.reply(VoiceOutcome.Failed(why, Mode.LIVE))
            assertFalse(r.success)
            assertTrue("$why: testo troppo lungo per Meta AI", r.text.length in 10..60)
        }
    }

    // ── VoiceAttempts ───────────────────────────────────────────────────────

    private var now = 50_000L
    private fun attempts() = VoiceAttempts(windowMs = VoiceStartPolicy.JOIN_WINDOW_MS, clock = { now })

    @Test fun intentThenLaunchApp_areOneAttempt() {
        val a = attempts()
        val i = a.onIntent()
        assertTrue(i.isNew)
        now += 2_500
        val l = a.onInvocation()
        assertFalse(l.isNew)
        assertSame(i.attempt, l.attempt)
        assertTrue(l.attempt.intentSeen && l.attempt.invocationSeen)
    }

    @Test fun launchAppThenIntent_areOneAttempt_andTheIntentIsSeenLive() {
        val a = attempts()
        val l = a.onInvocation()
        assertTrue(l.isNew)
        assertFalse(l.attempt.intentSeen)
        now += 400
        val i = a.onIntent()
        assertFalse(i.isNew)
        // execute() rilegge intentSeen a ogni giro: niente WakeActivity in più
        assertTrue(l.attempt.intentSeen)
    }

    @Test fun secondHeyMeta_isANewAttempt() {
        val a = attempts()
        val first = a.onIntent().attempt
        a.onInvocation()
        now += 5_000
        val again = a.onIntent()
        assertTrue(again.isNew)
        assertNotSame(first, again.attempt)
    }

    @Test fun lateSignal_outsideWindow_isANewAttempt() {
        val a = attempts()
        a.onIntent()
        now += VoiceStartPolicy.JOIN_WINDOW_MS
        assertTrue(a.onInvocation().isNew)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun outcome_isDecidedOnce_andAwaitedByTheLateLaunchApp() {
        val a = attempts()
        val att = a.onIntent().attempt
        assertTrue(a.finish(att, VoiceOutcome.Started(Mode.LIVE)))
        assertFalse(a.finish(att, VoiceOutcome.Failed(VoiceOutcome.Why.TIMEOUT, Mode.LIVE)))
        now += 3_000
        val late = a.onInvocation()
        assertFalse(late.isNew)
        assertTrue(late.attempt.result.isCompleted)
        assertEquals(VoiceOutcome.Started(Mode.LIVE), late.attempt.result.getCompleted())
    }
}
