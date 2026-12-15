package com.jarvis.voice.mobile.glasses.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Riga `JarvisNav` ([NavMetrics]): percentili, campi, mai coordinate. */
class NavMetricsTest {

    @Test
    fun percentili() {
        assertNull(NavMetrics.percentile(emptyList(), 50))
        val v = (1L..20L).map { it * 10 }
        assertEquals(100L, NavMetrics.percentile(v, 50))
        assertEquals(190L, NavMetrics.percentile(v, 95))
        assertEquals(10L, NavMetrics.percentile(listOf(10L), 95))
    }

    @Test
    fun finestraDiDieciSecondi() {
        val w = NavMetrics.Window()
        w.navInfo(1_000)
        w.navInfo(2_000)
        w.navInfo(5_500)
        w.send(120, ok = true)
        w.send(300, ok = true)
        w.send(0, ok = false)
        val f = NavMetrics.windowFields(w)
        assertTrue(f, f.contains("navinfo=3"))
        assertTrue(f, f.contains("buco_max=3.5s"))
        assertTrue(f, f.contains("lente=2/1ko"))
        assertTrue(f, f.contains("p95=300ms"))
        w.roll()
        assertEquals(0, w.navInfos)
        // Il buco a cavallo della finestra si conta nella successiva
        w.navInfo(9_500)
        assertEquals(4_000L, w.maxGapMs)
    }

    @Test
    fun campiDelloStatoSenzaCoordinate() {
        val route = NavRoute(7, listOf(GeoPoint(45.123456, 9.654321), GeoPoint(45.2, 9.7)))
        val g = NavState.Guiding(
            destinationLabel = "Duomo", travelMode = NavTravelMode.WALKING, simulated = true,
            step = NavStep(NavManeuver.TURN_RIGHT, stepNumber = 5), distanceToStepM = 80, timeToStepS = 60,
            remainingDistanceM = 1_200, remainingTimeS = 900, etaEpochMs = null, route = route,
            startedAtMs = 0, reroutedAtMs = 40_000, updatedAtMs = 99_000,
        )
        val fix = NavFix(GeoPoint(45.123456, 9.654321), bearingDeg = 90f, speedMps = 1.4f, accuracyM = 6f, atMs = 98_500)
        val f = NavMetrics.stateFields(g, fix, nowMs = 100_000)
        assertTrue(f, f.startsWith("stato=guida modo=walking sim=1 passo=5 manovra=TURN_RIGHT"))
        assertTrue(f, f.contains("alla_manovra=80m/60s"))
        assertTrue(f, f.contains("navinfo_eta=1.0s"))
        assertTrue(f, f.contains("percorso_v=7 punti=2"))
        assertTrue(f, f.contains("da_ricalcolo=60s"))
        assertTrue(f, f.contains("fix_eta=1.5s prec=6m vel=1.4m/s"))
        assertFalse(f, f.contains("45.12") || f.contains("9.65"))
        assertEquals("stato=idle fix=-", NavMetrics.stateFields(NavState.Idle, null, 0))
        assertTrue(NavMetrics.stateFields(NavState.Error(NavError.NETWORK, "x"), null, 0).contains("errore=network"))
    }

    @Test
    fun tipiDelServizio() {
        assertEquals("-", NavMetrics.fgsTypes(0))
        // microphone 128, connectedDevice 16, location 8
        assertEquals("mic+dev+loc", NavMetrics.fgsTypes(128 or 16 or 8))
        assertEquals("dev", NavMetrics.fgsTypes(16))
    }

    @Test
    fun window_failuresCountInPercentiles_andPredError() {
        val w = NavMetrics.Window()
        w.send(500, ok = true)
        w.send(5_000, ok = false)
        w.send(5_010, ok = false)
        w.predError(4)
        w.predError(12)
        val f = NavMetrics.windowFields(w)
        assertTrue(f, f.contains("lente=1/2ko"))
        // Un timeout vale i suoi 5 s anche nella mediana
        assertTrue(f, f.contains("p50=5000ms"))
        assertTrue(f, f.contains("pred_err=4/12m"))
        w.roll()
        assertTrue(NavMetrics.windowFields(w).contains("p50=-ms"))
        assertTrue(!NavMetrics.windowFields(w).contains("pred_err"))
    }
    @Test
    fun velocitaMediaDellaFinestra() {
        // 0.7.4: per la simulazione lenta del P2 del 15/12. media = rimanente consumato / tempo,
        // eta_media = rimanente / tempo rimanente dell'SDK
        fun g(rem: Int?, remS: Int?) = NavState.Guiding(
            destinationLabel = "x", travelMode = NavTravelMode.DRIVING, step = null, distanceToStepM = 100, timeToStepS = 10,
            remainingDistanceM = rem, remainingTimeS = remS, etaEpochMs = null, startedAtMs = 0, updatedAtMs = 0,
        )
        assertEquals(" media=-m/s eta_media=6.5m/s", NavMetrics.progressFields(null, g(6_500, 1_000), 10_000))
        assertEquals(" media=8.0m/s eta_media=6.4m/s", NavMetrics.progressFields(NavMetrics.Progress(6_500, 0), g(6_420, 1_000), 10_000))
        // Simulazione lenta: 15 m in 10 s con l'SDK che si aspetta 6,4 m/s
        assertEquals(" media=1.5m/s eta_media=6.4m/s", NavMetrics.progressFields(NavMetrics.Progress(6_435, 0), g(6_420, 1_000), 10_000))
        // Ricalcolo: il rimanente cresce, niente media
        assertEquals(" media=-m/s eta_media=7.0m/s", NavMetrics.progressFields(NavMetrics.Progress(6_000, 0), g(7_000, 1_000), 10_000))
        assertEquals(" media=-m/s eta_media=-m/s", NavMetrics.progressFields(null, g(7_000, null), 10_000))
        assertEquals("", NavMetrics.progressFields(null, g(null, null), 10_000))
        assertEquals("", NavMetrics.progressFields(null, NavState.Idle, 10_000))
    }

    @Test
    fun posizioniECpuDellaFinestra() {
        // Review della 0.7.4, punto 3: posizioni dell'SDK e CPU del processo per distinguere un
        // simulatore rallentato da un telefono sotto carico
        val w = NavMetrics.Window()
        repeat(10) { w.fixes++ }
        assertTrue(NavMetrics.windowFields(w).contains("fix_n=10"))
        w.roll()
        assertTrue(NavMetrics.windowFields(w).contains("fix_n=0"))
        assertEquals(" cpu=-", NavMetrics.cpuField(-1, 5_000))
        assertEquals(" cpu=-", NavMetrics.cpuField(6_000, 5_000))
        assertEquals(" cpu=420ms", NavMetrics.cpuField(5_000, 5_420))
    }
}
