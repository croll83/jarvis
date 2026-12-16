package com.jarvis.voice.mobile.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/** Da dove si parte e cosa succede con le rotte che questa build non ha. */
class AppRootTest {

    private val nav: (String) -> Boolean = { it.startsWith("nav/") }
    private val none: (String) -> Boolean = { false }

    @Test
    fun `senza configurazione si parte dalle impostazioni, con la home sotto`() {
        assertEquals(listOf(AppRoutes.HOME, AppRoutes.SETTINGS), startStack(configured = false).routes)
        assertEquals(listOf(AppRoutes.HOME), startStack(configured = true).routes)
    }

    @Test
    fun `le rotte del modulo valgono solo se la build le ha`() {
        val s = ScreenStack().open(AppRoutes.SETTINGS).open("nav/settings")
        assertEquals(s, s.knownOrHome(nav))
        assertEquals(ScreenStack(), s.knownOrHome(none))
    }

    @Test
    fun `una rotta sconosciuta sotto un'altra riporta alla home`() {
        val s = ScreenStack().open("boh").open(AppRoutes.SETTINGS)
        assertEquals(ScreenStack(), s.knownOrHome(nav))
    }

    @Test
    fun `le rotte del guscio valgono in tutte e due le build`() {
        val s = ScreenStack().open(AppRoutes.HISTORY).open(AppRoutes.SETTINGS)
        assertEquals(s, s.knownOrHome(none))
    }
}
