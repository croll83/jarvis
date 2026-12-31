package com.jarvis.voice.glasses

import com.meta.wearable.dat.display.views.IconName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tabella mdi -> IconName del menu Casa. */
class HomeIconsTest {

    @Test fun ogniIconaEsisteNellSdk() {
        val fisse = with(HomeCards) {
            listOf(ICON_HOME, ICON_PAGE, ICON_ROOMS, ICON_FAVORITES, ICON_LIGHT, ICON_SCENE, ICON_CLOSED, ICON_OPEN, ICON_READING, ICON_WARNING, ICON_BUSY, ICON_RETRY)
        }
        for (n in HomeIcons.TABLE.keys + fisse) assertEquals(n, IconName.valueOf(n).name)
    }

    @Test fun nomiMdiBenFormatiEUnaVoltaSola() {
        val nomi = HomeIcons.TABLE.values.flatten()
        assertEquals(nomi.size, nomi.toSet().size)
        for (n in nomi) assertTrue(n, Regex("[a-z0-9-]{1,40}").matches(n))
    }

    @Test fun gruppi() {
        val attese = mapOf(
            "lightbulb-group-outline" to "LIGHT_BULB", "led-strip-variant" to "LIGHT_BULB", "ceiling-light" to "LIGHT_BULB",
            "pine-tree" to "TREE", "flower-outline" to "TREE", "radiator" to "CAMPFIRE", "bed-king-outline" to "BED_SIDE",
            "shower-head" to "DROPPER", "water-percent" to "DROPPER", "pool" to "DROPPER",
            "silverware-fork-knife" to "FORK_KNIFE", "silverware-clean" to "CHECKMARK_CIRCLE",
            "weather-sunny" to "CIRCLE_8_RAYS_LARGE", "weather-sunset-up" to "CIRCLE_8_RAYS_LARGE", "weather-night" to "CLOUD_CRESCENT_MOON",
            "home" to "HOUSE", "home-floor-1" to "HOUSE", "home-export-outline" to "ARROW_RIGHT", "home-import-outline" to "ARROW_U_LEFT",
            "garage-variant" to "CAR_FRONT_VIEW", "car" to "CAR_FRONT_VIEW", "stairs-up" to "THREE_HORIZONTAL_LINES_STACKED_DESCENDING",
            "hanger" to "SHOPPING_BAG", "washing-machine" to "TWO_ARROWS_CLOCKWISE", "desk" to "PENCIL_SQUARE", "mirror" to "FOUR_CORNER_FRAME",
            "thermometer" to "CLOUD_DOT_FOUR_RAYS", "shield-home-outline" to "PADLOCK_CLOSED", "lock-open-variant" to "PADLOCK_OPEN",
            "account" to "PERSON", "teddy-bear" to "SMILEY_CIRCLE", "music" to "MUSIC_NOTE", "television" to "TRIANGLE_RIGHT_CIRCLE", "cctv" to "VIDEO_CAMERA",
            // nomi usati da Home Assistant per le aree
            "bus-stop-covered" to "CIRCLE_8_RAYS_LARGE", "crop-square" to "FOUR_CORNER_FRAME", "vacuum" to "CONTAINER_WITH_LID", "road-variant" to "GLOBE_WESTERN_HEMISPHERE",
        )
        for ((mdi, icona) in attese) assertEquals(mdi, icona, HomeIcons.of(mdi, "?"))
    }

    @Test fun sconosciutaOVuotaPrendeIlRipiego() {
        for (n in listOf("", "-", "mai-vista", "Mdi:lamp")) assertEquals("LIGHT_BULB", HomeIcons.of(n, "LIGHT_BULB"))
    }
}
