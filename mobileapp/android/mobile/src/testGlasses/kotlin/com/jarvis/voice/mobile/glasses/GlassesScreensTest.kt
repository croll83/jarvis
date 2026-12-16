package com.jarvis.voice.mobile.glasses

import com.jarvis.voice.glasses.GlassesLinkState
import com.jarvis.voice.glasses.Registration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regole pure delle schermate degli occhiali: quando si apre la configurazione guidata, righe di stato. */
class GlassesScreensTest {

    @Test
    fun `la configurazione guidata si apre se è stata chiesta, anche già finita`() {
        assertTrue(opensWizard(requested = true, onboardingDone = true))
        assertTrue(opensWizard(requested = true, onboardingDone = false))
    }

    @Test
    fun `chiedendo le impostazioni si aprono le impostazioni, anche a configurazione non finita`() {
        assertFalse(opensWizard(requested = false, onboardingDone = false))
        assertFalse(opensWizard(requested = false, onboardingDone = true))
    }

    @Test
    fun `al ritorno da Meta AI riprende solo la configurazione non finita`() {
        assertTrue(opensWizard(requested = null, onboardingDone = false))
        assertFalse(opensWizard(requested = null, onboardingDone = true))
    }

    @Test
    fun `stato della configurazione guidata`() {
        assertEquals("Completata", wizardStatus(done = true, step = 3, steps = 5))
        assertEquals("Da fare", wizardStatus(done = false, step = 0, steps = 5))
        assertEquals("Da finire, passo 3 di 5", wizardStatus(done = false, step = 2, steps = 5))
        assertEquals("Da finire, passo 5 di 5", wizardStatus(done = false, step = 9, steps = 5))
    }

    @Test
    fun `stato degli occhiali nella card`() {
        assertEquals("Collegati, batteria 82%", glassesStatusLine(Registration.REGISTERED, GlassesLinkState.CONNECTED, 82))
        // Batteria non ancora letta: niente numero inventato
        assertEquals("Collegati", glassesStatusLine(Registration.REGISTERED, GlassesLinkState.CONNECTED, -1))
        assertEquals("Non collegati", glassesStatusLine(Registration.REGISTERED, GlassesLinkState.DISCONNECTED, 82))
        assertEquals("Non collegati", glassesStatusLine(Registration.REGISTERED, null, null))
        assertEquals("Da configurare", glassesStatusLine(Registration.AVAILABLE, GlassesLinkState.CONNECTED, 82))
    }
}
