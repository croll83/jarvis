package com.jarvis.voice.mobile.ui

import com.jarvis.voice.mobile.config.JarvisConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Bozza delle impostazioni: cosa conta come modifica, salva, annulla, minuti non validi. */
class SettingsDraftTest {

    private class FakeStore(var v: SettingsValues) : SettingsStore {
        var writes = 0
        override fun read() = v
        override fun write(v: SettingsValues) { this.v = v; writes++ }
    }

    private val start = SettingsValues(url = "ws://host:5000", token = "segreto", ttlMin = "10", wearId = "AABBCCDDEEF1")
    private val store = FakeStore(start)
    private val draft = SettingsDraft().apply { open(store) }

    @Test
    fun `appena aperta non c'è niente da salvare`() {
        assertEquals(start, draft.values)
        assertFalse(draft.hasChanges)
    }

    @Test
    fun `una modifica si vede, tornare al valore di prima la toglie`() {
        draft.edit { it.copy(liveOnTap = false) }
        assertTrue(draft.hasChanges)
        draft.edit { it.copy(liveOnTap = true) }
        assertFalse(draft.hasChanges)
    }

    @Test
    fun `spazi, barra finale e minuscole non sono modifiche`() {
        draft.edit { it.copy(url = " ws://host:5000/ ", token = "segreto ", wearId = "aabbccddeef1") }
        assertFalse(draft.hasChanges)
    }

    @Test
    fun `salva scrive i valori puliti e chiude le modifiche`() {
        draft.edit { it.copy(url = "ws://altro:5000/ ", ttlMin = "015") }
        assertTrue(draft.save())
        assertEquals("ws://altro:5000", store.v.url)
        assertEquals("15", store.v.ttlMin)
        assertEquals(start.token, store.v.token)
        assertFalse(draft.hasChanges)
    }

    @Test
    fun `annulla torna ai valori salvati`() {
        draft.edit { it.copy(token = "nuovo", watch24k = true) }
        draft.cancel()
        assertEquals(start, draft.values)
        assertFalse(draft.hasChanges)
        assertEquals(0, store.writes)
    }

    @Test
    fun `minuti vuoti o zero non si salvano`() {
        for (wrong in listOf("", "0", "000")) {
            draft.edit { it.copy(ttlMin = wrong) }
            assertNull(draft.values.minutes)
            assertTrue(draft.minutesWrong)
            assertTrue(draft.hasChanges)
            assertFalse(draft.save())
        }
        assertEquals(0, store.writes)
        draft.edit { it.copy(ttlMin = "5") }
        assertTrue(draft.save())
        assertEquals("5", store.v.ttlMin)
    }

    @Test
    fun `riaprendo la schermata le modifiche in sospeso restano, senza modifiche si rilegge`() {
        draft.edit { it.copy(token = "a metà") }
        draft.open(store)
        assertEquals("a metà", draft.values.token)

        draft.cancel()
        store.v = start.copy(url = "ws://cambiato:5000")
        draft.open(store)
        assertEquals("ws://cambiato:5000", draft.values.url)
        assertFalse(draft.hasChanges)
    }

    @Test
    fun `identificativo dell'orologio vuoto lascia quello di prima`() {
        draft.edit { it.copy(wearId = "  ") }
        assertFalse(draft.hasChanges)
        draft.edit { it.copy(watchMedia = false) }
        assertTrue(draft.save())
        assertEquals(start.wearId, store.v.wearId)
    }

    @Test
    fun `l'identificativo scelto conta solo quando è in uso`() {
        draft.edit { it.copy(customId = "abc") }
        assertFalse(draft.hasChanges)
        draft.edit { it.copy(idMode = JarvisConfig.MODE_CUSTOM) }
        assertTrue(draft.hasChanges)
        assertTrue(draft.save())
        assertEquals("ABC", store.v.customId)
    }

    @Test
    fun `il codice di accesso non finisce nei log`() {
        assertFalse(start.toString().contains("segreto"))
        assertFalse(start.toString().contains("host"))
    }
}
