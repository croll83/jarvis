package com.jarvis.voice.glasses

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassesRequirementsTest {

    @Test fun major_parsesLeadingNumber() {
        assertEquals(300, GlassesRequirements.major("300.0.0.12.109"))
        assertEquals(130, GlassesRequirements.major("130.0.1.4"))
        assertEquals(130, GlassesRequirements.major("V130.0.1"))
        assertNull(GlassesRequirements.major(""))
        assertNull(GlassesRequirements.major(null))
        assertNull(GlassesRequirements.major("beta"))
    }

    @Test fun thresholds() {
        assertTrue(GlassesRequirements.metaAiOk("300.0.0.1"))
        assertTrue(GlassesRequirements.metaAiOk("301.1"))
        assertFalse(GlassesRequirements.metaAiOk("292.0.0.4"))
        assertFalse(GlassesRequirements.metaAiOk(null))
        assertTrue(GlassesRequirements.firmwareOk("130.0.1.9"))
        assertTrue(GlassesRequirements.firmwareOk("131.0"))
        assertFalse(GlassesRequirements.firmwareOk("129.2"))
    }

    @Test fun errors_inItalian_andTerminalOnesKnown() {
        assertTrue(GlassesErrors.session("DAT_APP_ON_THE_GLASSES_UPDATE_REQUIRED").contains("componente DAT"))
        assertTrue(GlassesErrors.session("QUALCOSA_DI_NUOVO").contains("QUALCOSA_DI_NUOVO"))
        assertTrue(GlassesErrors.isTerminal("THERMAL_CRITICAL"))
        assertTrue(GlassesErrors.isTerminal("NOT_REGISTERED"))
        assertFalse(GlassesErrors.isTerminal("DEVICE_DISCONNECTED"))
        assertFalse(GlassesErrors.isTerminal("SESSION_ENDED_BY_DEVICE"))
    }
}
