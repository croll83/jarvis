package com.jarvis.voice.glasses

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fotocamera pronta nella live: le righe della tabella 2.1 di DESIGN-fase3-4.md. */
class CameraHoldTest {

    private var now = 1_000_000L
    private val h = CameraHold { now }
    private val live = CameraHold.Inputs(live = true, prefOn = true, thermal = "NONE")

    private fun video(on: Boolean, paused: Boolean, reason: String = "") = CameraHold.Video(on, paused, reason)

    @Test fun liveWithVideo_holds_onTrue() {
        val d = h.evaluate(live)
        assertTrue(d.hold)
        assertEquals("", d.release)
        assertEquals(video(true, false), d.video)
    }

    @Test fun liveEnd_releases_noVideo() {
        val d = h.evaluate(live.copy(live = false))
        assertFalse(d.hold)
        assertEquals(CameraHold.REASON_LIVE_END, d.release)
        assertNull(d.video)
    }

    @Test fun muted_releases_pausedTrue_andResumes() {
        val d = h.evaluate(live.copy(muted = true))
        assertFalse(d.hold)
        assertEquals("muted", d.release)
        assertEquals(video(true, true, "muted"), d.video)
        assertTrue(h.evaluate(live).hold)
    }

    @Test fun sessionPaused_releases_pausedTrue() {
        val d = h.evaluate(live.copy(sessionPaused = true))
        assertEquals("session_paused", d.release)
        assertEquals(video(true, true, "session_paused"), d.video)
    }

    @Test fun thermalSevere_cooldownOf60sAtModerateOrLess() {
        assertEquals(video(false, false, "thermal"), h.evaluate(live.copy(thermal = "SEVERE")).video)
        now += 10_000
        // ancora caldo
        assertFalse(h.evaluate(live.copy(thermal = "CRITICAL")).hold)
        // MODERATE: il raffreddamento parte adesso
        assertFalse(h.evaluate(live.copy(thermal = "MODERATE")).hold)
        now += 59_000
        assertFalse(h.evaluate(live.copy(thermal = "LIGHT")).hold)
        // di nuovo caldo: si riparte da zero
        assertFalse(h.evaluate(live.copy(thermal = "SEVERE")).hold)
        assertFalse(h.evaluate(live.copy(thermal = "NONE")).hold)
        now += CameraHold.COOL_MS
        assertTrue(h.evaluate(live.copy(thermal = "NONE")).hold)
    }

    @Test fun thermalHotStreamError_blocksLikeSevere() {
        h.onStreamError("THERMAL_HOT")
        assertEquals("thermal", h.evaluate(live).release)
        h.evaluate(live)   // NONE: il raffreddamento parte
        now += CameraHold.COOL_MS
        assertTrue(h.evaluate(live).hold)
    }

    @Test fun batteryLow_untilLiveEnd() {
        h.onStreamError("BATTERY_LOW")
        val d = h.evaluate(live)
        assertEquals(video(false, false, "battery"), d.video)
        now += 600_000
        assertFalse(h.evaluate(live).hold)
        h.evaluate(live.copy(live = false))
        assertTrue(h.evaluate(live).hold)
    }

    @Test fun hingeClosed_releases_andResumesWhenOpen() {
        assertEquals(video(false, false, "hinge"), h.evaluate(live.copy(hingeOpen = false)).video)
        assertTrue(h.evaluate(live.copy(hingeOpen = true)).hold)
        // HINGE_CLOSED dello stream: vale finché la cerniera risulta aperta da almeno 3 s
        h.onStreamError("HINGE_CLOSED")
        assertEquals("hinge", h.evaluate(live).release)
        now += CameraHold.HINGE_ERROR_HOLD_MS
        assertTrue(h.evaluate(live).hold)
    }

    @Test fun streamError_oneRetryAfter30s_thenBlocked() {
        h.onStreamError("PEAK_POWER_LIMIT")
        // hold rilasciato, ma per l'hub la fotocamera resta accesa: lo snapshot la apre a richiesta
        // (un on:false toglieva guarda a tutta la live, review 13/12)
        assertEquals(video(true, false), h.evaluate(live).video)
        assertEquals("error", h.evaluate(live).release)
        now += CameraHold.ERROR_RETRY_MS - 1
        assertFalse(h.evaluate(live).hold)
        now += 1
        assertTrue(h.evaluate(live).hold)
        // secondo errore: niente più tentativi fino a fine live
        h.onStreamError(CameraHold.OPEN_FAILED)
        now += 10 * CameraHold.ERROR_RETRY_MS
        assertEquals("error", h.evaluate(live).release)
        assertEquals(video(true, false), h.evaluate(live).video)
    }

    @Test fun prefOffDuringLive_userOff_prefOffFromStart_onDemand() {
        assertTrue(h.evaluate(live).hold)
        // spenta durante la live: hold rilasciato, foto a richiesta, per l'hub accesa
        val off = h.evaluate(live.copy(prefOn = false))
        assertEquals(CameraHold.REASON_USER_OFF, off.release)
        assertFalse(off.hold)
        assertEquals(video(true, false), off.video)
        // dall'inizio spenta: fotocamera a richiesta (0.6.3), all'hub resta accesa
        val fresh = CameraHold { now }
        val d = fresh.evaluate(live.copy(prefOn = false))
        assertFalse(d.hold)
        assertEquals(CameraHold.REASON_PREF_OFF, d.release)
        assertEquals(video(true, false), d.video)
        // gli errori dello stream a richiesta non la spengono per l'hub
        fresh.onStreamError("STREAM_ERROR")
        assertEquals(video(true, false), fresh.evaluate(live.copy(prefOn = false)).video)
    }

    @Test fun precedence_batteryOverThermalOverHingeOverMute() {
        h.onStreamError("BATTERY_LOW")
        assertEquals("battery", h.evaluate(live.copy(thermal = "SEVERE", hingeOpen = false, muted = true)).release)
        val h2 = CameraHold { now }
        assertEquals("thermal", h2.evaluate(live.copy(thermal = "SEVERE", hingeOpen = false, muted = true)).release)
        val h3 = CameraHold { now }
        assertEquals("hinge", h3.evaluate(live.copy(hingeOpen = false, muted = true)).release)
    }

    @Test fun thermalLevels_rank() {
        assertEquals(-1, ThermalLevels.rank("UNKNOWN"))
        assertEquals(-1, ThermalLevels.rank(""))
        assertEquals(0, ThermalLevels.rank("NONE"))
        assertEquals(ThermalLevels.MODERATE, ThermalLevels.rank("MODERATE"))
        assertEquals(ThermalLevels.SEVERE, ThermalLevels.rank("SEVERE"))
        assertTrue(ThermalLevels.rank("SHUTDOWN") > ThermalLevels.SEVERE)
    }
}
