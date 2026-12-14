package com.jarvis.voice.mobile.glasses.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Voce del navigatore: scelta per contesto e precedenza nella live ([NavVoicePolicy], [NavVoiceTracker]). */
class NavAudioPolicyTest {

    private fun ctx(
        mode: NavTravelMode = NavTravelMode.WALKING,
        call: Boolean = false,
        glasses: Boolean = true,
        bt: Boolean = true,
        calls: Boolean = false,
        phone: Boolean? = null,
    ) = NavVoiceContext(mode, call, glasses, bt, calls, phone)

    @Test
    fun occhialiCollegati() {
        val s = NavVoicePolicy.settingsFor(ctx())
        assertTrue(s.voice)
        assertTrue(s.vibration)
        assertTrue(s.bluetoothAudio)
        assertEquals(NavVoiceVolume.NORMAL, s.volume)
        assertFalse(NavVoicePolicy.settingsFor(ctx(bt = false)).bluetoothAudio)
    }

    @Test
    fun telefonataSoloVibrazioneSalvoPreferenza() {
        val s = NavVoicePolicy.settingsFor(ctx(call = true))
        assertFalse(s.voice)
        assertTrue(s.vibration)
        assertTrue(NavVoicePolicy.settingsFor(ctx(call = true, calls = true)).voice)
    }

    @Test
    fun senzaOcchialiAutomaticaPerModo() {
        assertTrue(NavVoicePolicy.settingsFor(ctx(mode = NavTravelMode.DRIVING, glasses = false)).voice)
        assertFalse(NavVoicePolicy.settingsFor(ctx(mode = NavTravelMode.WALKING, glasses = false)).voice)
        assertFalse(NavVoicePolicy.settingsFor(ctx(mode = NavTravelMode.CYCLING, glasses = false)).voice)
        assertTrue(NavVoicePolicy.settingsFor(ctx(mode = NavTravelMode.WALKING, glasses = false, phone = true)).voice)
        assertFalse(NavVoicePolicy.settingsFor(ctx(mode = NavTravelMode.DRIVING, glasses = false, phone = false)).voice)
    }

    @Test
    fun chiamataDalModeAudio() {
        assertFalse(NavVoicePolicy.isPhoneCall(0, ourLive = false))   // NORMAL
        assertTrue(NavVoicePolicy.isPhoneCall(1, ourLive = true))     // RINGTONE
        assertTrue(NavVoicePolicy.isPhoneCall(2, ourLive = true))     // IN_CALL
        // IN_COMMUNICATION: è la nostra live, oppure WhatsApp senza live nostra
        assertFalse(NavVoicePolicy.isPhoneCall(3, ourLive = true))
        assertTrue(NavVoicePolicy.isPhoneCall(3, ourLive = false))
        assertTrue(NavVoicePolicy.isPhoneCall(5, ourLive = true))     // CALL_REDIRECT
    }

    @Test
    fun istruzioneConCoda() {
        val t = NavVoiceTracker(tailMs = 300)
        assertFalse(t.priority(0))
        assertNull(t.releaseAtMs())
        assertEquals(NavVoiceTracker.Event.Started(1), t.onSpeaking(true, 1_000))
        assertNull(t.onSpeaking(true, 1_100))   // nessun cambio
        assertTrue(t.priority(1_500))
        assertNull(t.releaseAtMs())
        assertEquals(NavVoiceTracker.Event.Ended(1, 1_800), t.onSpeaking(false, 2_800))
        assertTrue(t.priority(3_000))
        assertFalse(t.priority(3_100))
        assertEquals(3_100L, t.releaseAtMs())
        assertEquals(1_800L, t.lastDurationMs)
        assertEquals(NavVoiceTracker.Event.Started(2), t.onSpeaking(true, 10_000))
        assertEquals(2, t.count)
        t.reset()
        assertEquals(0, t.count)
        assertFalse(t.priority(10_001))
    }
}
