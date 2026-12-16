package com.jarvis.voice.glasses

import com.jarvis.voice.glasses.NavLensVisibility.Shown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Cosa c'è davvero sulla lente (0.7.4): "Hey Meta, avvia app Jarvis" avvia la live solo con la
 * mappa sulla lente; con la lente spenta o nera riporta la mappa (P2 del 15/12, 18:08 e 18:09).
 */
class NavLensVisibilityTest {

    private val lookback = 5_000L

    @Test fun nothingShown_noMap() {
        val v = NavLensVisibility()
        assertFalse(v.mapNow())
        assertFalse(v.mapRecently(1_000, lookback))
    }

    @Test fun mapOnLens_isVisible() {
        val v = NavLensVisibility()
        v.onShown(1_000, Shown.MAP)
        assertTrue(v.mapNow())
        assertTrue(v.mapRecently(60_000, lookback))
    }

    @Test fun darkLensBetweenManeuvers_isNotTheMap() {
        // MANEUVERS_ONLY: lente nera fra due manovre vicine. "Hey Meta" deve riportare la mappa
        val v = NavLensVisibility()
        v.onShown(1_000, Shown.MAP)
        v.onShown(2_000, Shown.DARK)
        assertFalse(v.mapNow())
        assertTrue(v.darkNow())
        assertFalse(v.mapRecently(2_500, lookback))
    }

    @Test fun lensClosedByUsBetweenManeuvers_isNotTheMap() {
        // MANEUVERS_ONLY con l'intervallo lungo: la sessione la chiudiamo noi (niente mappa voluta)
        val v = NavLensVisibility()
        v.onShown(1_000, Shown.MAP)
        v.onLensDown(2_000, mapStillWanted = false)
        assertFalse(v.mapNow())
        assertFalse(v.mapRecently(2_100, lookback))
        assertNull(v.lostAgoMs(2_100))
    }

    @Test fun mapTakenByMetaAi_countsForTheLookback() {
        // Meta AI prende la lente appena sente "Hey Meta"; il nostro primo segnale arriva 2-4 s dopo
        val v = NavLensVisibility()
        v.onShown(1_000, Shown.MAP)
        v.onLensDown(10_000, mapStillWanted = true)
        assertFalse(v.mapNow())
        assertTrue(v.mapRecently(13_000, lookback))
        assertEquals(3_000L, v.lostAgoMs(13_000))
        assertTrue(v.mapRecently(15_000, lookback))
        assertFalse(v.mapRecently(15_001, lookback))
    }

    @Test fun darkThenTaken_isNotTheMap() {
        // La lente era nera quando Meta AI l'ha presa: niente lookback
        val v = NavLensVisibility()
        v.onShown(1_000, Shown.MAP)
        v.onShown(2_000, Shown.DARK)
        v.onLensDown(3_000, mapStillWanted = true)
        assertFalse(v.mapRecently(3_500, lookback))
    }

    @Test fun otherCardOverTheMap_isNotTheMap_andMapBackClearsTheLoss() {
        val v = NavLensVisibility()
        v.onShown(1_000, Shown.MAP)
        v.onLensDown(2_000, mapStillWanted = true)
        v.onShown(2_500, Shown.OTHER)
        assertFalse(v.mapRecently(2_600, lookback))
        v.onShown(3_000, Shown.MAP)
        assertTrue(v.mapRecently(3_100, lookback))
    }

    @Test fun reset_forgetsEverything() {
        val v = NavLensVisibility()
        v.onShown(1_000, Shown.MAP)
        v.onLensDown(2_000, mapStillWanted = true)
        v.reset()
        assertFalse(v.mapNow())
        assertFalse(v.mapRecently(2_100, lookback))
    }

    @Test fun otherCard_isNotTheMap_butIsOther() {
        val v = NavLensVisibility()
        v.onShown(0, NavLensVisibility.Shown.OTHER)
        assertTrue(v.otherNow())
        assertFalse(v.mapNow())
        v.onShown(1_000, NavLensVisibility.Shown.MAP)
        assertFalse(v.otherNow())
        v.onLensDown(2_000, mapStillWanted = true)
        assertFalse(v.otherNow())
    }

    @Test fun lostWhileDark_rememberedUntilSomethingNew() {
        val v = NavLensVisibility()
        assertFalse(v.darkNowOrLost())
        v.onShown(1_000, Shown.DARK)
        assertTrue(v.darkNowOrLost())
        // La caduta si verifica 1,5 s dopo, e il pilota intanto gira ancora
        v.onLensDown(2_000, mapStillWanted = false)
        v.onLensDown(3_000, mapStillWanted = false)
        assertFalse(v.darkNow())
        assertTrue(v.darkNowOrLost())
        // Sessione nuova: una caduta prima del primo invio non è più quella del nero
        v.onOpened()
        assertFalse(v.darkNowOrLost())
        // Caduta con la mappa: no
        v.onShown(4_000, Shown.MAP)
        v.onLensDown(5_000, mapStillWanted = true)
        assertFalse(v.darkNowOrLost())
    }
}
