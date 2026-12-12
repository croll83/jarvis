package com.jarvis.voice.glasses

import com.jarvis.voice.glasses.ConnectRetry.Attempt
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Attesa del link e tentativi di createSession (fase 0, T1), con orologio finto. */
class ConnectRetryTest {

    private var now = 1_000L
    private val sleeps = mutableListOf<Long>()
    private val clock = { now }
    private val sleep: suspend (Long) -> Unit = { sleeps += it; now += it }

    private fun glasses(link: GlassesLinkState, hinge: Boolean? = null) = GlassesInfo(
        id = "g", name = "Meta RB Display", model = "META_RAYBAN_DISPLAY", firmware = "", batteryPct = 0,
        charging = false, link = link, hingeOpen = hinge, worn = null, compatibility = "COMPATIBLE",
        displayCapable = true, thermal = "UNKNOWN",
    )

    @Test fun eligible_onlyConnectedAndNotFolded() {
        assertFalse(ConnectRetry.eligible(glasses(GlassesLinkState.DISCONNECTED)))
        // Subito dopo la registrazione: CONNECTING, cerniera ignota
        assertFalse(ConnectRetry.eligible(glasses(GlassesLinkState.CONNECTING)))
        assertTrue(ConnectRetry.eligible(glasses(GlassesLinkState.CONNECTED)))
        assertTrue(ConnectRetry.eligible(glasses(GlassesLinkState.CONNECTED, hinge = true)))
        assertFalse(ConnectRetry.eligible(glasses(GlassesLinkState.CONNECTED, hinge = false)))
        assertFalse(ConnectRetry.anyEligible(emptyList()))
        assertTrue(
            ConnectRetry.anyEligible(listOf(glasses(GlassesLinkState.CONNECTING), glasses(GlassesLinkState.CONNECTED)))
        )
        assertTrue(glasses(GlassesLinkState.CONNECTED).connected)
        assertFalse(glasses(GlassesLinkState.CONNECTING).connected)
    }

    @Test fun backoff_growsThenCaps() {
        assertEquals(250L, ConnectRetry.backoff(0))
        assertEquals(500L, ConnectRetry.backoff(1))
        assertEquals(1_000L, ConnectRetry.backoff(2))
        assertEquals(1_500L, ConnectRetry.backoff(3))
        assertEquals(1_500L, ConnectRetry.backoff(10))
        assertEquals(250L, ConnectRetry.backoff(-1))
    }

    @Test fun okAtFirstAttempt_noWait() = runBlocking {
        var calls = 0
        val r = ConnectRetry.retry(6_000, clock, sleep) { calls++; Attempt.Ok("sessione") }
        assertEquals(Attempt.Ok("sessione"), r)
        assertEquals(1, calls)
        assertTrue(sleeps.isEmpty())
    }

    @Test fun noEligibleDevice_thenConnected_retriesWithShortBackoff() = runBlocking {
        // Come in T1: due NO_ELIGIBLE_DEVICE mentre il link passa da CONNECTING a CONNECTED
        val waits = mutableListOf<Pair<Int, Long>>()
        val r = ConnectRetry.retry(6_000, clock, sleep, onWait = { n, ms -> waits += n to ms }) { n ->
            if (n < 2) Attempt.Retry("NO_ELIGIBLE_DEVICE") else Attempt.Ok(n)
        }
        assertEquals(Attempt.Ok(2), r)
        assertEquals(listOf(250L, 500L), sleeps)
        assertEquals(listOf(0 to 250L, 1 to 500L), waits)
    }

    @Test fun alwaysNoEligible_givesUpInsideTheWindow() = runBlocking {
        val start = now
        var calls = 0
        val r = ConnectRetry.retry(6_000, clock, sleep) { calls++; Attempt.Retry("NO_ELIGIBLE_DEVICE") }
        assertEquals(Attempt.Retry("NO_ELIGIBLE_DEVICE"), r)
        // 250 + 500 + 1000 + 1500 + 1500 = 4750; un altro 1500 uscirebbe dai 6 s
        assertEquals(listOf(250L, 500L, 1_000L, 1_500L, 1_500L), sleeps)
        assertEquals(6, calls)
        assertTrue(now - start <= 6_000)
    }

    @Test fun definitiveError_noRetry() = runBlocking {
        var calls = 0
        val r = ConnectRetry.retry(6_000, clock, sleep) { calls++; Attempt.Fail("CAPABILITY_DENIED") }
        assertEquals(Attempt.Fail("CAPABILITY_DENIED"), r)
        assertEquals(1, calls)
        assertTrue(sleeps.isEmpty())
    }

    @Test fun onlyNoEligibleDevice_isRetryable() {
        assertTrue(GlassesErrors.isRetryableOpen("NO_ELIGIBLE_DEVICE"))
        assertFalse(GlassesErrors.isRetryableOpen("CAPABILITY_DENIED"))
        assertFalse(GlassesErrors.isRetryableOpen("NOT_REGISTERED"))
    }
}
