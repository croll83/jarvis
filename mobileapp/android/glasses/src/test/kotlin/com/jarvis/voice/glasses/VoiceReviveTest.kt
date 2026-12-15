package com.jarvis.voice.glasses

import com.jarvis.voice.glasses.VoiceChannelState.LISTENING
import com.jarvis.voice.glasses.VoiceChannelState.NO_DEVICE
import com.jarvis.voice.glasses.VoiceChannelState.OFF
import com.jarvis.voice.glasses.VoiceChannelState.REOPENING
import com.jarvis.voice.glasses.VoiceChannelState.STARTING
import com.jarvis.voice.glasses.VoiceChannelState.WAITING_REGISTRATION
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Canale "Hey Meta" fermo senza errori (prova del 15/12: NO_DEVICE dalle 03:18:01 alle 03:20:15
 * con gli occhiali di nuovo collegati): si ricrea presto e a distanze limitate.
 */
class VoiceReviveTest {

    private val grace = VoiceRevive.NO_DEVICE_GRACE_MS

    @Test fun onlyAStuckChannel_withGlassesConnected() {
        val r = VoiceRevive()
        assertNull(r.dueIn(connected = false, state = NO_DEVICE, inStateMs = 60_000, now = 0))
        for (s in listOf(LISTENING, REOPENING, OFF, WAITING_REGISTRATION)) {
            assertNull("$s", r.dueIn(connected = true, state = s, inStateMs = 60_000, now = 0))
        }
        assertTrue(VoiceRevive.stuck(NO_DEVICE))
        assertTrue(VoiceRevive.stuck(STARTING))
    }

    @Test fun noDevice_givesTheDatASecondAndAHalf_thenRecreatesAtOnce() {
        // Il DAT da solo torna in ascolto in 0,4-0,8 s: prima di 1,5 s non si tocca
        val r = VoiceRevive()
        assertEquals(grace, r.dueIn(true, NO_DEVICE, inStateMs = 0, now = 0))
        assertEquals(700L, r.dueIn(true, NO_DEVICE, inStateMs = 800, now = 0))
        assertEquals(0L, r.dueIn(true, NO_DEVICE, inStateMs = grace, now = 0))
        // Fermo da minuti (il caso del 15/12) e occhiali collegati da tanto: subito
        assertEquals(0L, r.dueIn(true, NO_DEVICE, inStateMs = 120_000, now = 0))
    }

    @Test fun repeatedRecreations_backOffUpToThirtySeconds() {
        val r = VoiceRevive()
        var now = 1_000_000L
        val gaps = mutableListOf<Long>()
        repeat(8) {
            val due = r.dueIn(true, NO_DEVICE, inStateMs = 60_000, now = now)!!
            gaps += due
            now += due
            r.onRecreate(now)
        }
        assertEquals(listOf(0L, 2_000L, 4_000L, 8_000L, 15_000L, 30_000L, 30_000L, 30_000L), gaps)
        assertEquals(8, r.recreations)
        // Niente attese di minuti: il tetto è 30 s
        assertTrue(VoiceRevive.BACKOFF_MS.all { it <= 30_000L })
    }

    @Test fun gap_countsFromTheLastRecreation() {
        val r = VoiceRevive()
        r.onRecreate(10_000)
        // Il flusso nuovo è tornato NO_DEVICE da poco: vale la più lunga fra attesa del DAT e distanza
        assertEquals(2_000L, r.dueIn(true, NO_DEVICE, inStateMs = 0, now = 10_000))
        assertEquals(500L, r.dueIn(true, NO_DEVICE, inStateMs = 1_000, now = 11_500))
        assertEquals(0L, r.dueIn(true, NO_DEVICE, inStateMs = 2_000, now = 12_000))
    }

    @Test fun startingStuck_isRecreatedAfterItsGrace() {
        // Di solito STARTING dura 1 ms: un flusso fermo lì 4 s è appeso
        val r = VoiceRevive()
        assertEquals(VoiceRevive.STARTING_GRACE_MS, r.dueIn(true, STARTING, inStateMs = 0, now = 0))
        assertEquals(1_000L, r.dueIn(true, STARTING, inStateMs = 3_000, now = 0))
        assertEquals(0L, r.dueIn(true, STARTING, inStateMs = VoiceRevive.STARTING_GRACE_MS, now = 0))
        r.onRecreate(0)
        // Flusso ricreato e di nuovo appeso: la sua età conta da capo
        assertEquals(VoiceRevive.STARTING_GRACE_MS, r.dueIn(true, STARTING, inStateMs = 0, now = 0))
    }

    @Test fun linkChange_resetsTheBackoff() {
        val r = VoiceRevive()
        var now = 0L
        repeat(5) { r.onRecreate(now); now += 30_000 }
        assertEquals(30_000L, r.dueIn(true, NO_DEVICE, inStateMs = 60_000, now = now - 30_000))
        r.reset()
        assertEquals(0, r.recreations)
        assertEquals(0L, r.dueIn(true, NO_DEVICE, inStateMs = 60_000, now = now))
    }

    private val old = 600_000L

    @Test fun intent_recreatesAStuckChannelAtOnce() {
        // 03:19:03: intent col canale NO_DEVICE (flusso aperto da minuti), mai un LaunchApp
        assertTrue(VoiceRevive.recreatesOnIntent(NO_DEVICE, inStateMs = 0, streamAgeMs = old))
        assertTrue(VoiceRevive.recreatesOnIntent(NO_DEVICE, inStateMs = 62_000, streamAgeMs = old))
        // Un'apertura appena partita (anche dall'intent di un attimo prima) si lascia finire
        assertFalse(VoiceRevive.recreatesOnIntent(STARTING, inStateMs = 1_500, streamAgeMs = 1_500))
        assertTrue(VoiceRevive.recreatesOnIntent(STARTING, inStateMs = VoiceRevive.STARTING_GRACE_MS, streamAgeMs = old))
        // In ascolto niente; in attesa di riapertura basta il kick che taglia l'attesa
        assertFalse(VoiceRevive.recreatesOnIntent(LISTENING, inStateMs = 0, streamAgeMs = old))
        assertFalse(VoiceRevive.recreatesOnIntent(REOPENING, inStateMs = 10_000, streamAgeMs = old))
        assertFalse(VoiceRevive.recreatesOnIntent(WAITING_REGISTRATION, inStateMs = 10_000, streamAgeMs = old))
    }

    @Test fun twoIntents_81msOr1500msApart_recreateOnce() {
        // Il primo intent ricrea il flusso fermo da minuti. Il flusso nuovo passa da STARTING a
        // NO_DEVICE in 1 ms e resta lì 0,4-0,8 s prima dell'ascolto (diario del 14-15/12): il
        // secondo intent (81 ms come alle 03:24, 1,5 s come alle 03:19) non lo richiude
        assertTrue(VoiceRevive.recreatesOnIntent(NO_DEVICE, inStateMs = 62_000, streamAgeMs = old))
        assertFalse(VoiceRevive.recreatesOnIntent(NO_DEVICE, inStateMs = 80, streamAgeMs = 81))
        assertFalse(VoiceRevive.recreatesOnIntent(NO_DEVICE, inStateMs = 1_514, streamAgeMs = 1_515))
        assertFalse(VoiceRevive.recreatesOnIntent(STARTING, inStateMs = 1_515, streamAgeMs = 1_515))
        // Un flusso nuovo ancora fermo dopo FRESH_STREAM_MS è fermo davvero: l'intent lo ricrea
        assertTrue(VoiceRevive.recreatesOnIntent(NO_DEVICE, inStateMs = 2_999, streamAgeMs = VoiceRevive.FRESH_STREAM_MS))
    }

    @Test fun shortListening_doesNotResetTheBackoff() {
        // Canale che va in ascolto e cade dopo 1 s, a ogni giro: le distanze crescono comunque
        val r = VoiceRevive()
        var now = 1_000_000L
        val gaps = mutableListOf<Long>()
        repeat(6) {
            val due = r.dueIn(true, NO_DEVICE, inStateMs = 60_000, now = now)!!
            gaps += due
            now += due
            r.onRecreate(now)
            r.onListening(now + 500)
            r.onLeftListening(now + 1_500)
        }
        assertEquals(listOf(0L, 2_000L, 4_000L, 8_000L, 15_000L, 30_000L), gaps)
        assertEquals(6, r.recreations)
    }

    @Test fun stableListening_resetsTheBackoff() {
        val r = VoiceRevive()
        var now = 0L
        repeat(5) { r.onRecreate(now); now += 30_000 }
        r.onListening(now)
        now += VoiceRevive.STABLE_LISTENING_MS
        r.onLeftListening(now)
        assertEquals(0, r.recreations)
        assertEquals(0L, r.dueIn(true, NO_DEVICE, inStateMs = 60_000, now = now))
        // Uscire dall'ascolto senza esserci entrati non tocca niente
        r.onRecreate(now)
        r.onLeftListening(now + 60_000)
        assertEquals(1, r.recreations)
    }

    @Test fun reconnectionAfterMinutes_recreatesWellBeforeTheOldTwoMinutes() {
        // Occhiali ricollegati: l'attesa conta dal ricollegamento, poi al più 1,5 s
        val r = VoiceRevive()
        val due = r.dueIn(true, NO_DEVICE, inStateMs = 0, now = 0)!!
        assertTrue(due <= 1_500L)
    }
}
