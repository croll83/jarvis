package com.jarvis.voice.glasses

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NavLensCardTest {

    @Test
    fun kindDiNavigazione() {
        assertTrue(LensCard("", kind = LensCard.Kind.NAV).isNav)
        assertTrue(LensCard("", kind = LensCard.Kind.NAV_STRIP).isNav)
        assertFalse(LensCard("").isNav)
    }

    @Test
    fun navSeqDistingueFotogrammiConLaStessaBitmap() {
        // Con bitmap riusate il riferimento è lo stesso: è navSeq a far ripartire l'invio
        val a = LensCard("", kind = LensCard.Kind.NAV, navSeq = 1)
        assertNotEquals(a, a.copy(navSeq = 2))
        assertEquals(a, a.copy())
    }

    @Test
    fun arbitroSegnapostoSenzaNavigazioneTieneLOrdineDiOggi() {
        val arbiter: LensArbiter = LayeredLensArbiter()
        val confirm = LensStatus.confirm("c1", "Apro il cancello?")
        val live = LensCard("Jarvis live", "ciao")
        val d = arbiter.decide(LensArbiterInput(nowMs = 0, nav = null, confirm = confirm, live = live))
        assertEquals(confirm, d.card)
        assertEquals(LensLayer.CONFIRM, d.layer)
    }
}
