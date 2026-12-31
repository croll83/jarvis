package com.jarvis.voice.shared.audio

import com.jarvis.voice.shared.audio.RouteGuard.Action
import com.jarvis.voice.shared.audio.RouteGuard.Health
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Casi della fase 0 (T3, T5, T6): rotta SCO persa, registrazione silenziata, occhiali spariti. */
class RouteGuardTest {

    private var now = 0L
    private fun sco() = RouteGuard(wantSco = true, clock = { now })

    private fun snap(
        mode: Int = RouteGuard.MODE_IN_COMMUNICATION,
        comm: Boolean = true,
        available: Boolean = true,
        capture: Boolean? = true,
        silenced: Boolean = false,
    ) = RouteGuard.Snapshot(mode, comm, available, capture, silenced)

    /** Oltre la tolleranza dell'ingresso. */
    private fun RouteGuard.settled(): RouteGuard = also { now += RouteGuard.ENTER_GRACE_MS }

    @Test fun healthyRoute_isOk_andForwards() {
        val g = sco().settled()
        val d = g.evaluate(snap())
        assertEquals(Health.OK, d.health)
        assertEquals(Action.NONE, d.action)
        assertTrue(d.forwardMic)
    }

    @Test fun modeBackToNormal_withMicAvailable_reapplies() {
        // T3 ping 4: mode 0 e dispositivo = auricolare, registrazione ancora su SCO
        val g = sco().settled()
        val d = g.evaluate(snap(mode = RouteGuard.MODE_NORMAL, comm = false))
        assertEquals(Health.REROUTING, d.health)
        assertEquals(Action.REAPPLY, d.action)
        assertTrue(d.forwardMic)
    }

    @Test fun duringEnterGrace_routeNotYetUp_isNotReapplied() {
        val g = sco()
        now += 700   // la rotta SCO arriva in circa 0,7 s
        val d = g.evaluate(snap(comm = false, capture = false))
        assertEquals(Action.NONE, d.action)
        assertFalse("mai il microfono del telefono con lo SCO voluto", d.forwardMic)
    }

    @Test fun reapply_isRateLimited_thenLost() {
        val g = sco().settled()
        val lost = snap(mode = RouteGuard.MODE_NORMAL, comm = false)
        assertEquals(Action.REAPPLY, g.evaluate(lost).action)
        now += 500
        val waiting = g.evaluate(lost)
        assertEquals(Action.NONE, waiting.action)
        assertEquals(Health.REROUTING, waiting.health)
        repeat(RouteGuard.MAX_REAPPLIES - 1) {
            now += RouteGuard.MIN_GAP_MS
            assertEquals(Action.REAPPLY, g.evaluate(lost).action)
        }
        now += RouteGuard.MIN_GAP_MS
        val gaveUp = g.evaluate(lost)
        assertEquals(Health.LOST, gaveUp.health)
        // Tentativi finiti: vivavoce e microfono del telefono, non silenzio all'hub
        assertEquals(Action.FALLBACK_SPEAKER, gaveUp.action)
        assertTrue(gaveUp.forwardMic)
        // Per il resto della live niente più tentativi, anche a finestra passata, e il microfono
        // del telefono (ora quello voluto) va all'hub
        now += RouteGuard.WINDOW_MS
        val onPhone = g.evaluate(snap(comm = false, capture = false))
        assertEquals(Health.LOST, onPhone.health)
        assertEquals(Action.NONE, onPhone.action)
        assertTrue(onPhone.forwardMic)
        assertTrue(g.onFrame(allZero = false))
    }

    @Test fun silencedRecording_isBlocked_andNeverReapplied() {
        // T3: Android silenzia l'app senza servizio col microfono, poi toglie il mode
        val g = sco().settled()
        val d = g.evaluate(snap(mode = RouteGuard.MODE_NORMAL, comm = false, silenced = true))
        assertEquals(Health.BLOCKED, d.health)
        assertEquals(Action.NONE, d.action)
    }

    @Test fun threeSecondsOfDigitalZeros_isBlocked_byZeros() {
        val g = sco().settled()
        assertEquals(150, RouteGuard.ZERO_RUN_FRAMES)   // 3 s di frame da 20 ms (0.6.6: 1 s)
        repeat(RouteGuard.ZERO_RUN_FRAMES - 1) { g.onFrame(allZero = true) }
        assertEquals(Health.OK, g.evaluate(snap()).health)
        g.onFrame(allZero = true)
        assertTrue(g.zerosBlocked)
        val d = g.evaluate(snap())
        assertEquals(Health.BLOCKED, d.health)
        assertEquals(RouteGuard.Cause.ZEROS, d.cause)
        assertFalse(d.modelPlaying)
        // Torna l'audio vero
        g.onFrame(allZero = false)
        assertEquals(Health.OK, g.evaluate(snap()).health)
    }

    // ── 0.6.7: zeri dell'AEC mentre parla il modello (DIAGNOSI-066.md, sezione 4) ──

    @Test fun zerosWhileModelSpeaks_areOk() {
        val g = sco().settled()
        // Gemini parla per 10 s: l'AEC consegna solo zeri, nessun allarme
        repeat(500) {
            g.notePlayback()
            assertTrue(g.playbackRecent())
            g.onFrame(allZero = true, playbackRecent = g.playbackRecent())
            now += 20
        }
        assertFalse(g.zerosBlocked)
        val d = g.evaluate(snap())
        assertEquals(Health.OK, d.health)
        assertTrue(d.modelPlaying)
        assertTrue(d.forwardMic)
    }

    @Test fun zerosPastThreshold_afterModelVoicePlusMargin_areBlocked() {
        val g = sco().settled()
        g.notePlayback()
        // Coda dell'AudioTrack e dell'AEC: entro il margine gli zeri non contano
        repeat((RouteGuard.PLAYBACK_MARGIN_MS / 20).toInt()) {
            g.onFrame(allZero = true, playbackRecent = g.playbackRecent())
            now += 20
        }
        assertFalse(g.playbackRecent())
        assertFalse(g.zerosBlocked)
        // Dopo il margine si contano da capo: un frame meno della soglia non basta
        repeat(RouteGuard.ZERO_RUN_FRAMES - 1) {
            g.onFrame(allZero = true, playbackRecent = g.playbackRecent())
            now += 20
        }
        assertEquals(Health.OK, g.evaluate(snap()).health)
        g.onFrame(allZero = true, playbackRecent = g.playbackRecent())
        val d = g.evaluate(snap())
        assertEquals(Health.BLOCKED, d.health)
        assertEquals(RouteGuard.Cause.ZEROS, d.cause)
        assertFalse(d.modelPlaying)
    }

    @Test fun modelVoice_resetsARunOfZeros() {
        val g = sco().settled()
        repeat(RouteGuard.ZERO_RUN_FRAMES - 1) { g.onFrame(allZero = true) }
        g.onFrame(allZero = true, playbackRecent = true)
        repeat(RouteGuard.ZERO_RUN_FRAMES - 1) { g.onFrame(allZero = true) }
        assertEquals(Health.OK, g.evaluate(snap()).health)
    }

    @Test fun clientSilenced_whileModelSpeaks_isBlockedAtOnce() {
        val g = sco().settled()
        g.notePlayback()
        g.onFrame(allZero = true, playbackRecent = g.playbackRecent())
        val d = g.evaluate(snap(silenced = true))
        assertEquals(Health.BLOCKED, d.health)
        assertEquals(RouteGuard.Cause.SILENCED, d.cause)
        assertTrue(d.modelPlaying)
    }

    @Test fun alertDelay_onlyForZeros() {
        assertEquals(0L, RouteGuard.alertDelayMs(RouteGuard.Cause.SILENCED))
        assertEquals(0L, RouteGuard.alertDelayMs(null))
        assertEquals(RouteGuard.BLOCKED_ALERT_DELAY_MS, RouteGuard.alertDelayMs(RouteGuard.Cause.ZEROS))
        assertTrue(RouteGuard.BLOCKED_ALERT_DELAY_MS in 2_000L..3_000L)
    }

    @Test fun zerosTurningIntoAndroidSilencing_isReported() {
        // BLOCKED da zeri, poi Android dice silenziata: stesso stato, causa diversa = cambio
        val g = sco().settled()
        repeat(RouteGuard.ZERO_RUN_FRAMES) { g.onFrame(allZero = true) }
        val zeros = g.evaluate(snap())
        assertTrue(RouteGuard.isChange(Health.OK, null, zeros))
        assertFalse(RouteGuard.isChange(Health.BLOCKED, RouteGuard.Cause.ZEROS, g.evaluate(snap())))
        val silenced = g.evaluate(snap(silenced = true))
        assertEquals(RouteGuard.Cause.SILENCED, silenced.cause)
        assertTrue(RouteGuard.isChange(Health.BLOCKED, RouteGuard.Cause.ZEROS, silenced))
        assertTrue(RouteGuard.isChange(Health.BLOCKED, RouteGuard.Cause.SILENCED, zeros))
        // Gli altri stati non hanno causa: cambia solo lo stato
        val ok = RouteGuard.Decision(Health.OK, Action.NONE, forwardMic = true)
        assertFalse(RouteGuard.isChange(Health.OK, null, ok))
    }

    @Test fun captureOnPhoneMic_withScoWanted_sendsSilence_thenReapplies() {
        // T3: registrazione passata al microfono del telefono (tipo 15)
        val g = sco().settled()
        val first = g.evaluate(snap(capture = false))
        assertEquals(Health.REROUTING, first.health)
        assertEquals(Action.NONE, first.action)
        assertFalse(first.forwardMic)
        assertFalse(g.onFrame(allZero = false))
        now += RouteGuard.OFF_TARGET_GRACE_MS
        val later = g.evaluate(snap(capture = false))
        assertEquals(Action.REAPPLY, later.action)
        assertFalse(later.forwardMic)
        // Di nuovo su SCO: si inoltra
        now += 100
        assertTrue(g.evaluate(snap()).forwardMic)
        assertTrue(g.onFrame(allZero = false))
    }

    @Test fun anotherAppsCall_isOtherApp_withoutTouchingTheMode() {
        val g = sco().settled()
        for (mode in listOf(1, 2, 4, 5, 6)) {   // squillo, chiamata, screening, redirect
            val d = g.evaluate(snap(mode = mode, comm = false))
            assertEquals("mode $mode", Health.OTHER_APP, d.health)
            assertEquals("mode $mode", Action.NONE, d.action)
        }
    }

    @Test fun scoGone_fallsBackToSpeakerOnce_thenBackToSco() {
        val g = sco().settled()
        val gone = snap(comm = false, available = false, capture = false)
        val d = g.evaluate(gone)
        assertEquals(Health.NO_TARGET, d.health)
        assertEquals(Action.FALLBACK_SPEAKER, d.action)
        assertTrue("senza occhiali il telefono è il microfono giusto", d.forwardMic)
        now += 5_000
        assertEquals(Action.NONE, g.evaluate(gone).action)
        // Occhiali di nuovo collegati: si torna allo SCO
        now += 5_000
        val back = g.evaluate(snap(comm = false, available = true, capture = false))
        assertEquals(Action.REAPPLY, back.action)
        // E se spariscono di nuovo, il ripiego si rifà
        now += 5_000
        assertEquals(Action.FALLBACK_SPEAKER, g.evaluate(gone).action)
    }

    @Test fun startedOnFallback_doesNotFallBackAgain() {
        val g = sco().settled()
        g.startedOnFallback()
        val d = g.evaluate(snap(comm = false, available = false, capture = false))
        assertEquals(Health.NO_TARGET, d.health)
        assertEquals(Action.NONE, d.action)
    }

    @Test fun speakerRoute_ignoresCaptureDevice_andReappliesMode() {
        val g = RouteGuard(wantSco = false, clock = { now }).settled()
        val ok = g.evaluate(snap(capture = null))
        assertEquals(Health.OK, ok.health)
        val lost = g.evaluate(snap(mode = RouteGuard.MODE_NORMAL, comm = false, capture = null))
        assertEquals(Action.REAPPLY, lost.action)
        assertTrue(lost.forwardMic)
    }

    @Test fun allZero_detectsOnlyDigitalSilence() {
        assertTrue(RouteGuard.allZero(ByteArray(640)))
        assertFalse(RouteGuard.allZero(ByteArray(640).also { it[321] = 1 }))
    }
}
