package com.jarvis.voice.mobile.glasses.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Mappa piccola nei tratti dritti, piena vicino alla svolta (decisione di Marco del 15/12). */
class NavBandPolicyTest {

    private val t0 = 1_000_000L

    /** Un giro al secondo da [from] per [seconds] secondi con la finestra [window]; ultima risposta. */
    private fun NavBandPolicy.run(from: Long, seconds: Int, window: Boolean, guiding: Boolean = true, enabled: Boolean = true): Boolean {
        var r = false
        for (i in 0 until seconds) r = update(from + i * 1_000L, enabled, guiding, window)
        return r
    }

    @Test fun spenta_sempreMappaPiena() {
        val p = NavBandPolicy()
        assertFalse(p.run(t0, 30, window = false, enabled = false))
        assertEquals(0, p.changes)
    }

    @Test fun rettilineo_dallaPrimaRisposta_piccola() {
        // Lente riaperta a metà di un rettilineo: piccola subito, senza attesa
        val p = NavBandPolicy()
        assertTrue(p.update(t0, enabled = true, guiding = true, window = false))
    }

    @Test fun avvio_pienaNeiPrimiSecondi_poiPiccola() {
        val p = NavBandPolicy()
        // Calcolo del percorso: piena
        assertFalse(p.run(t0, 3, window = true, guiding = false))
        // Primi 10 s della guida: finestra aperta (START)
        assertFalse(p.run(t0 + 3_000, 10, window = true))
        // Finestra chiusa: ancora piena per 4 s, poi piccola
        assertFalse(p.update(t0 + 13_000, true, true, false))
        assertFalse(p.update(t0 + 16_000, true, true, false))
        assertTrue(p.update(t0 + 17_000, true, true, false))
        assertEquals(1, p.changes)
    }

    @Test fun finestraAperta_pienaSubito() {
        val p = NavBandPolicy()
        assertTrue(p.run(t0, 20, window = false))
        // La svolta non aspetta: piena al primo giro con la finestra aperta
        assertFalse(p.update(t0 + 20_000, true, true, true))
        assertEquals(1, p.changes)
    }

    @Test fun dopoLaManovra_piccolaConIsteresi() {
        val p = NavBandPolicy()
        p.run(t0, 10, window = false)
        assertFalse(p.run(t0 + 10_000, 25, window = true))        // 25 s di manovra
        // Dopo la svolta la manovra successiva è lontana: 4 s di finestra chiusa, poi piccola
        assertFalse(p.update(t0 + 35_000, true, true, false))
        assertFalse(p.update(t0 + 38_000, true, true, false))
        assertTrue(p.update(t0 + 39_000, true, true, false))
        assertEquals(2, p.changes)
    }

    @Test fun finestraBreve_pienaAlmenoOttoSecondi() {
        // Finestra aperta un secondo solo (distanza a cavallo della soglia): piena per almeno 8 s
        val p = NavBandPolicy()
        p.run(t0, 10, window = false)
        assertFalse(p.update(t0 + 10_000, true, true, true))
        assertFalse(p.update(t0 + 14_000, true, true, false))
        assertFalse(p.update(t0 + 17_000, true, true, false))
        assertTrue(p.update(t0 + 18_000, true, true, false))
    }

    @Test fun finestraCheSaltella_nienteSfarfallio() {
        // Finestra che si apre e si chiude a ogni secondo per un minuto: un solo cambio (a piena)
        val p = NavBandPolicy()
        p.run(t0, 10, window = false)
        for (i in 0 until 60) p.update(t0 + 10_000 + i * 1_000L, true, true, i % 2 == 0)
        assertFalse(p.current)
        assertEquals(1, p.changes)
    }

    @Test fun rilascioDellaFinestraPerUnContenuto_conManovraVicina_restaPiena() {
        // ManeuverWindow si rilascia 10 s dopo 60 s aperta, se un contenuto è in coda; la manovra è
        // ancora vicina (soon): la mappa resta piena e non si stringe a meno di 300 m dalla svolta
        val p = NavBandPolicy()
        p.run(t0, 5, window = false)
        p.run(t0 + 5_000, 60, window = true)
        for (i in 0 until 10) assertFalse(p.update(t0 + 65_000 + i * 1_000L, true, true, window = false, soon = true))
        assertFalse(p.update(t0 + 75_000, true, true, true))
        assertEquals(1, p.changes)
    }

    @Test fun soloFinestraChiusa_eManovraLontana_tornaPiccola() {
        // Senza manovra in arrivo la finestra chiusa (anche per un rilascio) torna piccola dopo 4 s
        val p = NavBandPolicy()
        p.run(t0, 5, window = false)
        p.run(t0 + 5_000, 60, window = true)
        assertTrue(p.run(t0 + 65_000, 10, window = false))
        assertEquals(2, p.changes)
    }

    @Test fun manovraInArrivo_pienaPrimaDellaFinestra() {
        // Review di e1b17576, punto 1: la piena parte con la manovra in arrivo (40 s, 450 m), prima
        // che la finestra si apra (25 s, 300 m), così la lente riaperta lì non mostra la piccola
        val p = NavBandPolicy()
        p.run(t0, 30, window = false)
        assertTrue(p.current)
        assertFalse(p.update(t0 + 30_000, true, true, window = false, soon = true))
        for (i in 1..15) assertFalse(p.update(t0 + 30_000 + i * 1_000L, true, true, window = false, soon = true))
        assertFalse(p.update(t0 + 46_000, true, true, window = true, soon = true))
        assertEquals(1, p.changes)
        // Dopo la manovra: tutti e due chiusi, piccola dopo 4 s
        for (i in 0 until 4) assertFalse(p.update(t0 + 60_000 + i * 1_000L, true, true, window = false, soon = false))
        assertTrue(p.update(t0 + 64_000, true, true, window = false, soon = false))
    }

    @Test fun arrivoEErrore_semprePiena() {
        val p = NavBandPolicy()
        assertTrue(p.run(t0, 10, window = false))
        // Arrivo: "Sei arrivato" sulla card piena, subito
        assertFalse(p.update(t0 + 10_000, true, guiding = false, window = false))
    }

    @Test fun accesaAMetaNavigazione_conIsteresi() {
        // Accesa nella schermata a metà di un rettilineo: piccola subito (finestra chiusa da tempo)
        val p = NavBandPolicy()
        assertFalse(p.run(t0, 10, window = false, enabled = false))
        assertTrue(p.update(t0 + 10_000, true, true, false))
        // Accesa appena dopo una manovra: aspetta l'isteresi
        val q = NavBandPolicy()
        q.run(t0, 20, window = true, enabled = false)
        assertFalse(q.update(t0 + 20_000, true, true, false))
        assertFalse(q.update(t0 + 23_000, true, true, false))
        assertTrue(q.update(t0 + 24_000, true, true, false))
    }

    @Test fun viaggioSimulato_cambiContati() {
        // Tre manovre distanziate da rettilinei di un minuto: due cambi per manovra, più l'avvio
        val p = NavBandPolicy()
        var t = t0
        p.run(t, 10, window = true); t += 10_000
        repeat(3) {
            p.run(t, 60, window = false); t += 60_000
            p.run(t, 20, window = true); t += 20_000
        }
        assertEquals(6, p.changes)
    }

    @Test fun reset_ricominciaDaCapo() {
        val p = NavBandPolicy()
        p.run(t0, 20, window = false)
        p.reset()
        assertFalse(p.current)
        assertEquals(0, p.changes)
        assertTrue(p.update(t0 + 30_000, true, true, false))
    }
}
