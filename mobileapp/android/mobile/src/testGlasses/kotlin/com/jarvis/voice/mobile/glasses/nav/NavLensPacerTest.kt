package com.jarvis.voice.mobile.glasses.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ritmo degli invii della mappa (sezione 9): numeri di P1 del 15/12. */
class NavLensPacerTest {

    private val t0 = 1_000_000L

    /** Pacer col ripiego sulla 2D acceso (spento per difetto dalla sezione 9.8). */
    private fun with2d() = NavLensPacer(NavLensPacer.Config(lightFallback = true))

    /** Invii in fila, ognuno partito dopo il precedente secondo il ritmo. */
    private fun NavLensPacer.sends(vararg ms: Long, ok: Boolean = true, start: Long = t0): Long {
        var t = start
        for (d in ms) {
            t = maxOf(t, nextSendAt())
            onSend(t, d, ok)
            t += d
        }
        return t
    }

    @Test fun noData_oneFps() {
        val p = NavLensPacer()
        assertEquals(1_000L, p.intervalMs())
        assertEquals(0L, p.nextSendAt())
        assertFalse(p.reduced)
    }

    @Test fun fastLink_twoFps() {
        val p = NavLensPacer()
        p.sends(300, 320, 280, 310, 290)
        assertEquals(500L, p.intervalMs())
    }

    @Test fun secondSessionOfP1_oneFps() {
        // 510-587 ms: la seconda sessione di P1
        val p = NavLensPacer()
        p.sends(510, 587, 567, 531, 629)
        assertEquals(1_000L, p.intervalMs())
        assertFalse(p.reduced)
    }

    @Test fun firstSessionOfP1_slowAndNeverBackToBack() {
        // 4059, 4709, 4311, 4010 ms: la prima sessione di P1
        val p = NavLensPacer()
        val end = p.sends(4_059, 4_709, 4_311, 4_010)
        assertTrue(p.reduced)
        val p50 = p.p50()!!
        assertEquals(4_059L, p50)
        // 0,5 fotogrammi al secondo al più, e comunque 1,25 volte la mediana dall'inizio
        assertEquals((p50 * 1.25).toLong(), p.intervalMs())
        // Mai uno subito dietro l'altro: pausa dopo la fine
        assertTrue(p.nextSendAt() >= end + 1_000)
    }

    @Test fun timeout_pausesThreeSeconds_andTwoInARowGoReduced() {
        val p = NavLensPacer()
        p.onSend(t0, 5_000, ok = false)
        assertEquals(t0 + 5_000 + 3_000, p.nextSendAt())
        assertFalse(p.reduced)
        p.onSend(t0 + 8_000, 5_000, ok = false)
        assertTrue(p.reduced)
        assertEquals(2, p.timeouts)
        // Un invio riuscito azzera i timeout di fila
        p.onSend(t0 + 16_000, 400, ok = true)
        assertEquals(0, p.timeouts)
    }

    @Test fun quickFailure_isNotATimeout() {
        val p = NavLensPacer()
        p.onSend(t0, 30, ok = false)
        assertEquals(0, p.timeouts)
        assertEquals(t0 + 1_000, p.nextSendAt())
    }

    @Test fun reduced_exitsWithHysteresis() {
        val p = NavLensPacer()
        p.sends(2_000, 2_000, 2_000)
        assertTrue(p.reduced)
        p.sends(1_300, 1_300, 1_300, 1_300, 1_300)
        assertTrue(p.reduced)            // sopra 1,2 s resta
        p.sends(600, 600, 600, 600, 600)
        assertFalse(p.reduced)
    }

    @Test fun latency_andLead() {
        val p = NavLensPacer()
        assertEquals(1_000L, p.latencyMs())
        p.onLinkChanged(true)
        assertEquals(600L, p.latencyMs())
        p.onLinkChanged(false)
        assertEquals(3_000L, p.latencyMs())    // al più 3 s
        p.sends(500, 520, 540)
        assertEquals(520L, p.latencyMs())
        assertEquals(520L + p.intervalMs() / 2, p.leadMs())
        // Timeout esclusi dal ritardo
        p.onSend(t0 + 100_000, 5_000, ok = false)
        assertEquals(520L, p.latencyMs())
    }

    @Test fun recreate_afterTwentySlowSeconds_withCooldownAndMax() {
        val p = NavLensPacer()
        val end = p.sends(4_000, 4_000, 4_000, 4_000, 4_000, 4_000, 4_000)
        assertTrue(end - t0 >= 20_000)
        assertTrue(p.shouldRecreate(end))
        p.onRecreated(end)
        assertEquals(1, p.recreations)
        assertFalse(p.shouldRecreate(end))
        // Ancora lenta subito dopo: niente prima del raffreddamento
        val end2 = p.sends(4_000, 4_000, 4_000, 4_000, 4_000, 4_000, start = end)
        assertFalse(p.shouldRecreate(end2))
        assertTrue(p.shouldRecreate(end + 120_000))
    }

    @Test fun recreate_notWhenFast() {
        val p = NavLensPacer()
        val end = p.sends(600, 600, 600, 600, 600, 600, 600, 600, 600, 600, 600, 600, 600, 600, 600, 600, 600, 600, 600, 600, 600, 600, 600, 600, 600, 600)
        assertFalse(p.shouldRecreate(end + 60_000))
    }

    @Test fun linkChange_resetsSamplesOnly() {
        val p = with2d()
        p.sends(4_600, 4_600, 4_600)
        assertTrue(p.reduced)
        assertTrue(p.light)
        p.onLinkChanged(true)
        // Misure da capo, ma ridotta, leggeri e ultimo invio restano finché le misure nuove non dicono altro
        assertEquals(null, p.p50())
        assertTrue(p.reduced)
        assertTrue(p.light)
        assertTrue(p.nextSendAt() > 0L)
        assertEquals(2_000L, p.intervalMs())
        p.sends(400, 420, 410, start = p.nextSendAt())
        assertFalse(p.reduced)
        assertFalse(p.light)
    }

    @Test fun linkFlap_keepsPauseAfterTimeout() {
        // Review della 0.7.1, punto 12: un cambio di collegamento non cancella la pausa dopo un timeout
        val p = NavLensPacer()
        p.onSend(t0, 5_000, ok = false)
        val pause = t0 + 5_000 + 3_000
        assertEquals(pause, p.nextSendAt())
        p.onLinkChanged(true)
        p.onLinkChanged(false)
        assertTrue(p.nextSendAt() >= pause)
    }

    @Test fun reduced_slowsTheCadence() {
        // Review della 0.7.1, punto 11: [600, 700, 800, 5000, 5000] = ridotta, e allora uno ogni 2 s
        val p = NavLensPacer()
        p.onSend(t0, 600, ok = true)
        p.onSend(t0 + 2_000, 700, ok = true)
        p.onSend(t0 + 4_000, 800, ok = true)
        p.onSend(t0 + 6_000, 5_000, ok = false)
        p.onSend(t0 + 14_000, 5_000, ok = false)
        assertTrue(p.reduced)
        assertEquals(800L, p.p50())
        assertEquals(2_000L, p.intervalMs())
    }

    @Test fun twoFps_onlyWhenAllowed() {
        // Batteria degli occhiali: fuori dalla finestra di manovra uno al secondo anche col collegamento veloce
        val p = NavLensPacer()
        p.sends(300, 320, 280, 310, 290)
        p.fastAllowed = false
        assertEquals(1_000L, p.intervalMs())
        p.fastAllowed = true
        assertEquals(500L, p.intervalMs())
    }

    @Test fun light_notOnSlowLinkAlone_onlyAtTheTimeout() {
        // Sezione 9.8: la 3D alleggerita pesa quanto la 2D o meno, il collegamento lento da solo
        // non porta più alla 2D
        val p = with2d()
        p.onLinkChanged(false)
        assertFalse(p.light)
        // P1 prima sessione (4,0-4,9 s): ridotta, ma sempre 3D
        p.sends(4_059, 4_311, 4_709)
        assertTrue(p.reduced)
        assertFalse(p.light)
        // Invii al timeout: 2D come ultima risorsa
        p.sends(4_600, 4_800, 4_700, start = p.nextSendAt())
        assertTrue(p.light)
        // Isteresi fra 3 e 4,5 s; sotto 3 s di nuovo 3D
        p.sends(3_500, 3_500, 3_500, 3_500, 3_500, start = p.nextSendAt())
        assertTrue(p.light)
        p.sends(2_000, 2_000, 2_000, 2_000, 2_000, start = p.nextSendAt())
        assertFalse(p.light)
    }

    @Test fun light_twoTimeoutsInRow_evenWithoutMedian() {
        val p = with2d()
        p.onSend(t0, 5_000, ok = false)
        assertFalse(p.light)
        p.onSend(t0 + 10_000, 5_000, ok = false)
        assertTrue(p.light)
    }

    @Test fun stripText_usesItsOwnInterval() {
        // Banda della live con testo nuovo: il ritmo delle card (1 s), non quello della mappa lenta
        val p = NavLensPacer()
        p.sends(1_400, 1_400, 1_400)
        assertFalse(p.reduced)
        val last = p.nextSendAt()
        assertTrue(p.nextSendAt(1_000) < last)
    }

    @Test fun lead_nearManeuver_isOnlyTheLatency() {
        val p = NavLensPacer()
        p.sends(500, 520, 540)
        assertEquals(p.latencyMs(), p.leadMs(nearManeuver = true))
        assertEquals(p.leadMs(), p.leadMs(nearManeuver = false))
    }

    // --- Mappa piccola nei tratti dritti (15/12): misure separate dalla piena ---

    @Test fun small_ownSamples_fasterCadenceOnSlowLink() {
        // Collegamento lento: piena 4 s (P1), piccola 2,4-2,5 s (ipotesi: meno KiB, stessa parte fissa)
        val p = NavLensPacer()
        p.compact = false
        var end = p.sends(4_059, 4_709, 4_311)
        p.compact = true
        end = p.sends(2_400, 2_500, 2_450, start = end)
        val small = p.intervalMs()
        p.compact = false
        val full = p.intervalMs()
        assertEquals((2_450 * 1.25).toLong(), small)
        // Le misure della piena sono più vecchie di quelle della piccola: vale la stima (2,45 s per 1,3)
        assertEquals((3_185 * 1.25).toLong(), full)
        assertTrue(small < full)
        assertTrue(end > t0)
    }

    @Test fun small_withoutSamples_usesFullMedian() {
        val p = NavLensPacer()
        p.sends(1_100, 1_100, 1_100)
        p.compact = true
        assertEquals(0, p.samplesOf(true))
        assertEquals(1_100L, p.p50())
        assertEquals(1_100L, p.latencyMs())
    }

    @Test fun full_withoutSamples_usesSmallMedianScaled() {
        // Dopo un lungo rettilineo misurato solo con la piccola: la piena stimata 1,3 volte più lenta
        val p = NavLensPacer()
        p.compact = true
        p.sends(700, 700, 700)
        p.compact = false
        assertEquals(910L, p.p50())
        assertEquals(910L, p.latencyMs())
        assertEquals(1_137L, p.intervalMs())
    }

    @Test fun light_perSize_followsTheFreshestMeasure() {
        // Piena al timeout: 2D; la piccola senza misure sue segue la stima della piena (prudente)
        val p = with2d()
        p.compact = false
        var end = p.sends(4_600, 4_600, 4_600)
        assertTrue(p.light)
        p.compact = true
        assertTrue(p.light)
        // Piccola misurata a 0,7 s: 3D; la piena, con misure più vecchie, segue la stima (0,91 s)
        end = p.sends(700, 700, 700, start = end)
        assertFalse(p.light)
        p.compact = false
        assertFalse(p.light)
        assertTrue(end > t0)
    }

    @Test fun full_withoutSamples_lightFromSmallEstimate() {
        // Piccola a 3,6 s: la piena stimata 4,68 s, al timeout, quindi leggera finché non si misura
        val p = with2d()
        p.compact = true
        p.sends(3_600, 3_600, 3_600)
        assertFalse(p.light)
        p.compact = false
        assertTrue(p.light)
    }

    @Test fun reduced_perSize_butTimeoutsAreShared() {
        val p = NavLensPacer()
        p.compact = false
        var end = p.sends(2_000, 2_000, 2_000)
        assertTrue(p.reduced)
        // La piccola senza misure sue: stima dalla piena così com'è (prudente), ridotta anche lei
        p.compact = true
        assertTrue(p.reduced)
        // Misurata veloce: piccola non ridotta; la piena, con misure più vecchie, segue la stima (0,6 s per 1,3)
        end = p.sends(600, 600, 600, start = end)
        assertFalse(p.reduced)
        assertFalse(p.reducedOf(false))
        assertEquals(780L, p.p50(false))
        // Due timeout di fila: il collegamento è in crisi, ridotte tutte e due
        p.onSend(end + 20_000, 5_000, ok = false, small = true)
        p.onSend(end + 28_000, 5_000, ok = false, small = true)
        assertTrue(p.reducedOf(true))
        assertTrue(p.reducedOf(false))
        // La pausa dopo un timeout vale per tutte e due
        assertEquals(end + 28_000 + 5_000 + 3_000, p.nextSendAt())
        p.compact = false
        assertEquals(end + 28_000 + 5_000 + 3_000, p.nextSendAt())
    }

    @Test fun staleFull_afterSlowStraight_isSlowAnd2d() {
        // Review di e1b17576, punto 2: piena misurata veloce all'avvio, poi minuti di piccola lenta.
        // Alla svolta la piena non deve partire con la mediana, il ritardo e la 3D di allora
        val p = with2d()
        p.compact = false
        var end = p.sends(600, 600, 600, 600, 600)
        assertFalse(p.light)
        assertFalse(p.reduced)
        p.compact = true
        end = p.sends(3_500, 3_600, 3_700, 3_600, 3_600, start = end)
        p.compact = false
        assertEquals(4_680L, p.p50())
        assertTrue(p.light)
        assertTrue(p.reduced)
        assertEquals(3_000L, p.latencyMs())
        assertEquals((4_680 * 1.25).toLong(), p.intervalMs())
        // Primo invio pieno veloce: una misura sola non basta, resta la stima
        p.onSend(end + 10_000, 700, ok = true, small = false)
        assertTrue(p.light)
        assertEquals(4_680L, p.p50())
        // Tre misure fresche: decide la piena (le vecchie da 0,6 s non contano più); 3 s è dentro
        // l'isteresi, resta 2D
        p.onSend(end + 12_000, 3_000, ok = true, small = false)
        p.onSend(end + 16_000, 3_000, ok = true, small = false)
        assertEquals(3_000L, p.p50())
        assertTrue(p.light)
    }

    @Test fun full_secondFrame_staysLightWhileEstimated() {
        // Piccola a 3,5-3,7 s: piena stimata 4,68 s, quindi 2D; il secondo fotogramma pieno non torna 3D
        val p = with2d()
        p.compact = true
        val end = p.sends(3_500, 3_600, 3_700)
        p.compact = false
        assertTrue(p.light)
        p.onSend(end + 2_000, 3_500, ok = true, small = false)
        assertTrue(p.light)
        p.onSend(end + 6_000, 3_500, ok = true, small = false)
        assertTrue(p.light)
        // Terza misura sua: 3,5 s, fra le due soglie, resta leggera (isteresi dalla stima)
        p.onSend(end + 10_000, 3_500, ok = true, small = false)
        assertTrue(p.light)
        assertTrue(p.reduced)
    }

    @Test fun full_reducedFromEstimate_beforeOwnSamples() {
        // Piccola a 1,4 s: piena stimata 1,82 s, sopra 1,5 s: ridotta subito, non dopo tre invii suoi
        val p = NavLensPacer()
        p.compact = true
        p.sends(1_400, 1_400, 1_400)
        assertFalse(p.reduced)
        p.compact = false
        assertTrue(p.reduced)
        assertEquals(2_275L, p.intervalMs())
    }

    @Test fun onSend_countsForTheSizeSent_notTheCurrentOne() {
        // Il pilota passa a piena mentre una piccola è in volo: la misura va alla piccola
        val p = NavLensPacer()
        p.compact = false
        p.onSend(t0, 500, ok = true, small = true)
        assertEquals(1, p.samplesOf(true))
        assertEquals(0, p.samplesOf(false))
    }

    @Test fun reset_forgetsBothSizes() {
        val p = NavLensPacer()
        p.compact = true
        p.sends(3_000, 3_000, 3_000)
        p.compact = false
        p.sends(3_000, 3_000, 3_000, start = p.nextSendAt())
        p.reset()
        assertFalse(p.compact)
        assertEquals(null, p.p50(true))
        assertEquals(null, p.p50(false))
        assertFalse(p.reducedOf(true))
        assertFalse(p.reducedOf(false))
    }

    @Test fun linkSlow_bothSizesStay3d_untilTimeouts() {
        val p = with2d()
        p.onLinkChanged(false)
        assertFalse(p.light)
        p.compact = true
        assertFalse(p.light)
        // Due timeout di fila: il collegamento è in crisi, leggere tutte e due
        p.onSend(t0, 5_000, ok = false)
        p.onSend(t0 + 10_000, 5_000, ok = false)
        assertTrue(p.light)
        p.compact = false
        assertTrue(p.light)
    }

    @Test fun light_offByDefault_neverEvenAtTheTimeout() {
        // Review della 9.8: la 3D alleggerita non pesa più della 2D (la piena 2D pesa di più),
        // quindi per difetto niente 2D, né col lento né al timeout né coi timeout di fila
        val p = NavLensPacer()
        p.onLinkChanged(false)
        assertFalse(p.light)
        p.sends(4_600, 4_800, 4_700)
        assertTrue(p.reduced)
        assertFalse(p.light)
        p.onSend(p.nextSendAt(), 5_000, ok = false)
        p.onSend(p.nextSendAt(), 5_000, ok = false)
        assertFalse(p.lightOf(false))
        assertFalse(p.lightOf(true))
        // Piena senza misure sue, stimata dalla piccola al timeout: sempre 3D
        val q = NavLensPacer()
        q.compact = true
        q.sends(3_600, 3_600, 3_600)
        q.compact = false
        assertFalse(q.light)
    }
}
