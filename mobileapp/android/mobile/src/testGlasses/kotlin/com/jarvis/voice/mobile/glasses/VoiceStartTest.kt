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
        launchSeen: Boolean = true,
        intentUnlocked: Boolean = false,
        channelListening: Boolean = true,
        navMapHidden: Boolean = false,
    ) = Facts(
        elapsedMs, micPermission, busy, live, ready, intentSeen, wakeTried, canDrawOverlays,
        launchSeen, intentUnlocked, channelListening, navMapHidden,
    )

    // ── VoiceStartPolicy.decide ─────────────────────────────────────────────

    // ── navigazione con la mappa nascosta (DESIGN-navigazione.md, sezione 9) ──

    @Test fun navMapHidden_showsMap_evenWithoutMicOrService() {
        assertEquals(Step.ShowMap, VoiceStartPolicy.decide(facts(navMapHidden = true), Mode.LIVE))
        assertEquals(Step.ShowMap, VoiceStartPolicy.decide(facts(navMapHidden = true, micPermission = false), Mode.LIVE))
        assertEquals(Step.ShowMap, VoiceStartPolicy.decide(facts(navMapHidden = true, ready = true), Mode.TURN))
    }

    @Test fun navMapVisible_startsTheLive() {
        assertEquals(Step.StartNow, VoiceStartPolicy.decide(facts(navMapHidden = false, ready = true), Mode.LIVE))
    }

    @Test fun navMapHidden_withLive_alreadyActive() {
        // GlassesLink.navMapHidden è falso con un turno o una live, ma la regola regge anche da sola
        val step = VoiceStartPolicy.decide(facts(navMapHidden = true, busy = true, live = true, ready = true), Mode.LIVE)
        assertEquals(Step.Done(VoiceOutcome.AlreadyActive(live = true)), step)
    }

    @Test fun navMapHidden_intentAlone_showsTheMapAfterTheWait() {
        // Col solo intent la mappa aspetta il LaunchApp per INTENT_ONLY_WAIT_MS, poi torna comunque
        // (0.7.3), anche a telefono bloccato e col canale in ascolto
        assertEquals(Step.Wait, VoiceStartPolicy.decide(facts(navMapHidden = true, launchSeen = false, intentSeen = true), Mode.LIVE))
        assertEquals(
            Step.Wait,
            VoiceStartPolicy.decide(facts(navMapHidden = true, launchSeen = false, intentSeen = true, elapsedMs = VoiceStartPolicy.INTENT_ONLY_WAIT_MS - 1), Mode.LIVE),
        )
        for (unlocked in listOf(true, false)) for (listening in listOf(true, false)) {
            assertEquals(
                "sbloccato=$unlocked in ascolto=$listening",
                Step.ShowMap,
                VoiceStartPolicy.decide(
                    facts(navMapHidden = true, launchSeen = false, intentSeen = true, intentUnlocked = unlocked,
                        channelListening = listening, elapsedMs = VoiceStartPolicy.INTENT_ONLY_WAIT_MS),
                    Mode.LIVE,
                ),
            )
        }
    }

    @Test fun noSignalAtAll_stillEndsAsNoLaunch() {
        // Rete di sicurezza: un tentativo senza intent né LaunchApp non si avvia mai
        val f = facts(navMapHidden = true, launchSeen = false, intentSeen = false, elapsedMs = VoiceStartPolicy.LAUNCH_WAIT_MS)
        assertEquals(Step.Done(VoiceOutcome.Failed(VoiceOutcome.Why.NO_LAUNCH, Mode.LIVE)), VoiceStartPolicy.decide(f, Mode.LIVE))
        assertEquals(
            Step.Done(VoiceOutcome.Failed(VoiceOutcome.Why.NO_LAUNCH, Mode.TURN)),
            VoiceStartPolicy.decide(f.copy(navMapHidden = false, ready = true), Mode.TURN),
        )
    }

    @Test fun navMapShown_reply() {
        assertEquals(VoiceReply(true, "Mappa sulla lente"), VoiceStartPolicy.reply(VoiceOutcome.NavMapShown))
    }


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
        assertTrue(VoiceStartPolicy.INTENT_GRACE_MS < VoiceStartPolicy.DEADLINE_MS)
        assertTrue(VoiceStartPolicy.INTENT_ONLY_WAIT_MS < VoiceStartPolicy.DEADLINE_MS)
        assertTrue(VoiceStartPolicy.DEADLINE_MS < VoiceStartPolicy.LAUNCH_WAIT_MS)
        assertTrue(VoiceStartPolicy.LAUNCH_WAIT_MS < VoiceStartPolicy.HARD_TIMEOUT_MS)
        // Meta AI riceve la risposta presto (BirdSpotter risponde all'arrivo): al più 3 s
        assertTrue(VoiceStartPolicy.ANSWER_DEADLINE_MS <= 3_000)
        assertTrue(VoiceStartPolicy.ANSWER_FIRST_MS < VoiceStartPolicy.ANSWER_DEADLINE_MS)
        // La tolleranza sulla sessione chiusa copre la risposta
        assertTrue(VoiceStartPolicy.VOICE_GRACE_MS > VoiceStartPolicy.ANSWER_DEADLINE_MS)
    }

    // ── solo l'intent (0.7.3: dopo 2 s senza LaunchApp fa l'azione comunque) ─

    @Test fun intentAlone_withChannelListening_startsAfterTheWait() {
        // Prova del 15/12, 03:24:06: canale in ascolto, nessun LaunchApp, prima Failed(NO_LAUNCH) a 10 s
        val f = facts(intentSeen = true, launchSeen = false, ready = true, intentUnlocked = true, channelListening = true, elapsedMs = 1_999)
        assertEquals(Step.Wait, VoiceStartPolicy.decide(f, Mode.LIVE))
        assertEquals(Step.StartNow, VoiceStartPolicy.decide(f.copy(elapsedMs = VoiceStartPolicy.INTENT_ONLY_WAIT_MS), Mode.LIVE))
        assertEquals(Step.StartNow, VoiceStartPolicy.decide(f.copy(elapsedMs = VoiceStartPolicy.LAUNCH_WAIT_MS), Mode.TURN))
    }

    @Test fun intentAlone_phoneLocked_startsAfterTheWait() {
        val f = facts(intentSeen = true, launchSeen = false, ready = true, intentUnlocked = false, channelListening = false, elapsedMs = 1_000)
        assertEquals(Step.Wait, VoiceStartPolicy.decide(f, Mode.LIVE))
        assertEquals(Step.StartNow, VoiceStartPolicy.decide(f.copy(elapsedMs = VoiceStartPolicy.INTENT_ONLY_WAIT_MS), Mode.LIVE))
    }

    @Test fun intentAlone_waitsTheMic_thenAsksTapAtTheDeadline() {
        // Solo l'intent, telefono bloccato: il microfono lo prende l'activity sopra la schermata di blocco
        val f = facts(intentSeen = true, launchSeen = false, ready = false, elapsedMs = VoiceStartPolicy.INTENT_ONLY_WAIT_MS)
        assertEquals(Step.Wait, VoiceStartPolicy.decide(f, Mode.LIVE))
        assertEquals(Step.AskTap, VoiceStartPolicy.decide(f.copy(elapsedMs = VoiceStartPolicy.DEADLINE_MS), Mode.LIVE))
    }

    @Test fun intentAlone_withoutMicPermission_fails() {
        val f = facts(intentSeen = true, launchSeen = false, micPermission = false, elapsedMs = VoiceStartPolicy.INTENT_ONLY_WAIT_MS)
        assertEquals(Step.Done(VoiceOutcome.Failed(VoiceOutcome.Why.NO_MIC_PERMISSION, Mode.LIVE)), VoiceStartPolicy.decide(f, Mode.LIVE))
    }

    @Test fun intentOnlyWait_isTwoSeconds_andWellAboveTheUsualLaunchAppDelay() {
        // Nel diario del 14-15/12 il LaunchApp arriva 30-80 ms dopo l'intent
        assertEquals(2_000L, VoiceStartPolicy.INTENT_ONLY_WAIT_MS)
        assertTrue(VoiceStartPolicy.INTENT_ONLY_WAIT_MS < VoiceStartPolicy.ANSWER_DEADLINE_MS)
        // Il doppione dura meno del tentativo e meno della finestra di aggancio
        assertTrue(VoiceStartPolicy.INTENT_DEDUP_MS > VoiceStartPolicy.INTENT_ONLY_WAIT_MS)
        assertTrue(VoiceStartPolicy.INTENT_DEDUP_MS < VoiceStartPolicy.JOIN_WINDOW_MS)
    }

    @Test fun intentAlone_unlocked_channelDown_startsAfterTheWait() {
        // Avvio a freddo a telefono sbloccato con il canale ancora da aprire
        val f = facts(intentSeen = true, launchSeen = false, ready = true, intentUnlocked = true, channelListening = false, elapsedMs = 1_000)
        assertEquals(Step.Wait, VoiceStartPolicy.decide(f, Mode.LIVE))
        assertEquals(Step.StartNow, VoiceStartPolicy.decide(f.copy(elapsedMs = VoiceStartPolicy.INTENT_ONLY_WAIT_MS), Mode.LIVE))
    }

    @Test fun intentAlone_whileBusy_isOnlyAcknowledged() {
        val f = facts(intentSeen = true, launchSeen = false, busy = true, live = true)
        assertEquals(Step.Done(VoiceOutcome.AlreadyActive(live = true)), VoiceStartPolicy.decide(f, Mode.LIVE))
    }

    @Test fun launchAppArrives_afterTheIntent_starts() {
        val f = facts(intentSeen = true, launchSeen = true, ready = true, channelListening = true, elapsedMs = 700)
        assertEquals(Step.StartNow, VoiceStartPolicy.decide(f, Mode.TURN))
    }

    // ── VoiceStartPolicy.reply ──────────────────────────────────────────────

    @Test fun replies() {
        assertEquals(VoiceReply(true, "Jarvis Live si avvia"), VoiceStartPolicy.reply(VoiceOutcome.Started(Mode.LIVE)))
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
        val pending = VoiceStartPolicy.pendingReply()
        assertTrue(pending.success)
        assertTrue(pending.text.length in 10..60)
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

    @Test fun intent_doesNotJoinAFinishedAttempt() {
        // Un LaunchApp arrivato senza intent e già concluso: il nuovo intent apre un tentativo
        // suo, che mostra l'activity sopra la schermata di blocco e prende il microfono
        val a = attempts()
        val first = a.onInvocation().attempt
        a.finish(first, VoiceOutcome.Started(Mode.LIVE))
        now += 3_000
        val i = a.onIntent()
        assertTrue(i.isNew)
        assertNotSame(first, i.attempt)
    }

    @Test fun launchApp_doesNotJoinAnAttemptThatWaitedForIt() {
        val a = attempts()
        val first = a.onIntent().attempt
        a.finish(first, VoiceOutcome.Failed(VoiceOutcome.Why.NO_LAUNCH, Mode.LIVE))
        now += VoiceStartPolicy.LAUNCH_WAIT_MS + 500
        val l = a.onInvocation()
        assertTrue(l.isNew)
        assertNotSame(first, l.attempt)
    }

    // ── doppioni e LaunchApp in ritardo (0.7.3) ─────────────────────────────

    @Test fun duplicateIntent_isTheSameAttempt() {
        // Diario del 15/12: due intent a 81 ms (03:24:06) e a 1,5 s (03:19:03-05) aprivano due tentativi
        val a = attempts()
        val first = a.onIntent()
        assertTrue(first.isNew)
        now += 81
        val dup = a.onIntent()
        assertTrue(dup.duplicate)
        assertFalse(dup.isNew)
        assertSame(first.attempt, dup.attempt)
        now += 1_400
        assertTrue(a.onIntent().duplicate)
    }

    @Test fun duplicateIntent_afterTheIntentOnlyStart_doesNotStartAgain() {
        val a = attempts()
        val att = a.onIntent().attempt
        now += VoiceStartPolicy.INTENT_ONLY_WAIT_MS
        a.finish(att, VoiceOutcome.Started(Mode.LIVE))
        now += 500
        val dup = a.onIntent()
        assertTrue(dup.duplicate)
        assertFalse(dup.isNew)
        assertSame(att, dup.attempt)
    }

    @Test fun duplicateWindow_isCountedFromTheIntent() {
        val a = attempts()
        val first = a.onIntent().attempt
        now += VoiceStartPolicy.INTENT_DEDUP_MS
        val next = a.onIntent()
        assertFalse(next.duplicate)
        assertTrue(next.isNew)
        assertNotSame(first, next.attempt)
    }

    @Test fun launchAppFirst_thenTwoIntents_secondIsADuplicate() {
        val a = attempts()
        val l = a.onInvocation()
        now += 40
        val i = a.onIntent()
        assertFalse(i.isNew)
        assertFalse(i.duplicate)
        now += 80
        val dup = a.onIntent()
        assertTrue(dup.duplicate)
        assertSame(l.attempt, dup.attempt)
    }

    @Test fun launchAppFirst_alreadyDone_thenItsIntent_isADuplicate() {
        // LaunchApp prima dell'intent e tentativo già concluso (mappa tornata subito): l'intent di
        // 50 ms dopo è dello stesso "Hey Meta". Un tentativo nuovo, col solo intent, a 2 s
        // avvierebbe la live sopra la mappa appena mostrata
        val a = attempts()
        val l = a.onInvocation().attempt
        assertTrue(a.finish(l, VoiceOutcome.NavMapShown))
        now += 50
        val i = a.onIntent()
        assertTrue(i.duplicate)
        assertFalse(i.isNew)
        assertSame(l, i.attempt)
        // Oltre la finestra dei doppioni è un tentativo nuovo (intent_doesNotJoinAFinishedAttempt)
        now += VoiceStartPolicy.INTENT_DEDUP_MS
        assertTrue(a.onIntent().isNew)
    }

    @Test fun launchAppFirst_stillRunning_thenItsIntent_joins() {
        val a = attempts()
        val l = a.onInvocation().attempt
        now += 50
        val i = a.onIntent()
        assertFalse(i.duplicate)
        assertFalse(i.isNew)
        assertSame(l, i.attempt)
        assertTrue(l.intentSeen)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun lateLaunchApp_afterIntentOnlyStart_getsThatOutcome_once() {
        // Solo l'intent per 2 s, avvio; il LaunchApp arriva dopo (canale ricreato): si aggancia,
        // risponde "Jarvis Live si avvia" e non apre un secondo tentativo
        val a = attempts()
        val att = a.onIntent().attempt
        now += VoiceStartPolicy.INTENT_ONLY_WAIT_MS
        assertEquals(VoiceAttempts.PATH_INTENT_ONLY, VoiceAttempts.pathOf(att))
        assertTrue(a.finish(att, VoiceOutcome.Started(Mode.LIVE)))
        now += 3_000
        val late = a.onInvocation()
        assertFalse(late.isNew)
        assertSame(att, late.attempt)
        assertTrue(late.attempt.result.isCompleted)
        assertEquals(VoiceReply(true, "Jarvis Live si avvia"), VoiceStartPolicy.reply(late.attempt.result.getCompleted()))
        // Un secondo LaunchApp dello stesso tentativo non si aggancia: è un "Hey Meta" nuovo
        now += 500
        assertTrue(a.onInvocation().isNew)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun lateLaunchApp_afterIntentOnlyMap_answersMapOnLens() {
        val a = attempts()
        val att = a.onIntent().attempt
        now += VoiceStartPolicy.INTENT_ONLY_WAIT_MS
        a.finish(att, VoiceOutcome.NavMapShown)
        now += 1_000
        val late = a.onInvocation()
        assertSame(att, late.attempt)
        assertEquals(VoiceReply(true, VoiceStartPolicy.NAV_MAP_REPLY), VoiceStartPolicy.reply(late.attempt.result.getCompleted()))
    }

    @Test fun path_isLaunchApp_whenItArrivedInTime() {
        val a = attempts()
        val att = a.onIntent().attempt
        now += 60
        a.onInvocation()
        assertEquals(VoiceAttempts.PATH_LAUNCH_APP, VoiceAttempts.pathOf(att))
    }

    @Test fun intentUnlocked_isRecorded() {
        val a = attempts()
        val locked = a.onIntent(unlocked = false).attempt
        assertFalse(locked.intentUnlocked)
        now += VoiceStartPolicy.JOIN_WINDOW_MS
        assertTrue(a.onIntent(unlocked = true).attempt.intentUnlocked)
    }
}
