package com.jarvis.voice.mobile.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenStackTest {

    @Test
    fun apreETornaIndietroDiUna() {
        val s = ScreenStack().open(AppRoutes.SETTINGS).open("nav/settings")
        assertEquals("nav/settings", s.top)
        assertEquals(AppRoutes.SETTINGS, s.back().top)
        assertEquals(AppRoutes.HOME, s.back().back().top)
    }

    @Test
    fun sullaHomeIndietroNonFaNiente() {
        assertFalse(ScreenStack().canGoBack)
        assertEquals(ScreenStack(), ScreenStack().back())
    }

    @Test
    fun laStessaSchermataNonSiRipete() {
        val s = ScreenStack().open("nav/search").open("nav/place")
        assertEquals(s, s.open("nav/place"))
        assertEquals(ScreenStack().open("nav/search"), s.open("nav/search"))
        assertEquals(ScreenStack(), s.open(AppRoutes.HOME))
    }

    @Test
    fun statoSalvatoNonValido() {
        assertEquals(ScreenStack(), ScreenStack.restore(emptyList()))
        assertEquals(ScreenStack(), ScreenStack.restore(listOf("nav/place")))
        val ok = listOf(AppRoutes.HOME, AppRoutes.HISTORY)
        assertTrue(ScreenStack.restore(ok).canGoBack)
        assertEquals(ok, ScreenStack.restore(ok).routes)
    }
}
