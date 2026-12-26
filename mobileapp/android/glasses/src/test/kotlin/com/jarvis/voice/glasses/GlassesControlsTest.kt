package com.jarvis.voice.glasses

import com.jarvis.voice.glasses.GlassesControls.Action
import com.jarvis.voice.glasses.GlassesControls.Tap
import com.jarvis.voice.glasses.GlassesInput.CapturePress
import com.jarvis.voice.glasses.GlassesInput.Direction
import com.jarvis.voice.shared.HeadState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Comandi degli occhiali (Inputs) dalle misure di T8: cosa fa Jarvis con ogni evento, tocchi, chiusura da chi li indossa. */
class GlassesControlsTest {

    private fun capture(p: CapturePress = CapturePress.SHORT_PRESS) = GlassesInput.Capture(p, "CAPTURE_BUTTON", 1)
    private fun nav(d: Direction) = GlassesInput.Nav(d, "CAPTOUCH", 1)

    @Test fun capture_looksInLiveWithCamera_startsLiveAtRest() {
        assertEquals(Action.LOOK, GlassesControls.decide(capture(), live = true, state = HeadState.LISTENING, camera = true))
        assertEquals(Action.LOOK, GlassesControls.decide(capture(CapturePress.HOLD), live = true, state = HeadState.SPEAKING, camera = true))
        assertEquals(Action.NO_CAMERA, GlassesControls.decide(capture(), live = true, state = HeadState.LISTENING, camera = false))
        assertEquals(Action.START_LIVE, GlassesControls.decide(capture(), live = false, state = HeadState.IDLE, camera = true))
        assertEquals(Action.START_LIVE, GlassesControls.decide(capture(), live = false, state = HeadState.ERROR))
        // Turno classico: niente hub, niente guarda
        assertEquals(Action.NONE, GlassesControls.decide(capture(), live = false, state = HeadState.THINKING, camera = true))
        assertEquals(Action.NONE, GlassesControls.decide(capture(CapturePress.DOUBLE_PRESS), live = true, state = HeadState.LISTENING, camera = true))
    }

    @Test fun noCameraNotice_saysWhenTheHubIsTheReason() {
        // fotocamera pronta sul telefono ma hub della live senza video: non "Scatto la foto"
        assertEquals(GlassesControls.HUB_NO_VIDEO_NOTICE, GlassesControls.noCameraNotice(cameraReady = true))
        assertEquals(GlassesControls.NO_CAMERA_NOTICE, GlassesControls.noCameraNotice(cameraReady = false))
    }

    @Test fun singleTap_isNeverDestructive() {
        assertEquals(Action.MUTE_TOGGLE, GlassesControls.decideTap(Tap.SINGLE, live = true, state = HeadState.LISTENING))
        assertEquals(Action.MUTE_TOGGLE, GlassesControls.decideTap(Tap.SINGLE, live = true, state = HeadState.SPEAKING))
        assertEquals(Action.TAP, GlassesControls.decideTap(Tap.SINGLE, live = false, state = HeadState.LISTENING))
        assertEquals(Action.TAP, GlassesControls.decideTap(Tap.SINGLE, live = false, state = HeadState.SPEAKING))
        assertEquals(Action.NONE, GlassesControls.decideTap(Tap.SINGLE, live = false, state = HeadState.CONNECTING))
        assertEquals(Action.DISMISS, GlassesControls.decideTap(Tap.SINGLE, live = false, state = HeadState.IDLE))
        // Un Select non classificato vale come singolo
        assertEquals(Action.MUTE_TOGGLE, GlassesControls.decide(GlassesInput.Select("NEURAL_BAND", 1), live = true, state = HeadState.LISTENING))
    }

    @Test fun doubleTap_closes() {
        assertEquals(Action.CLOSE, GlassesControls.decideTap(Tap.DOUBLE, live = true, state = HeadState.LISTENING))
        assertEquals(Action.CLOSE, GlassesControls.decideTap(Tap.DOUBLE, live = false, state = HeadState.THINKING))
        assertEquals(Action.CLOSE, GlassesControls.decideTap(Tap.DOUBLE, live = false, state = HeadState.CONNECTING))
        assertEquals(Action.DISMISS, GlassesControls.decideTap(Tap.DOUBLE, live = false, state = HeadState.IDLE))
    }

    @Test fun nav_pagesInEveryDirection_neverDismisses() {
        assertEquals(Action.PAGE_PREV, GlassesControls.decide(nav(Direction.UP), true, HeadState.LISTENING))
        assertEquals(Action.PAGE_NEXT, GlassesControls.decide(nav(Direction.DOWN), false, HeadState.IDLE))
        // Touchpad: avanti = RIGHT, indietro = LEFT (T8)
        assertEquals(Action.PAGE_NEXT, GlassesControls.decide(nav(Direction.RIGHT), true, HeadState.SPEAKING))
        assertEquals(Action.PAGE_PREV, GlassesControls.decide(nav(Direction.LEFT), false, HeadState.IDLE))
        assertEquals(Action.DISMISS, GlassesControls.decide(GlassesInput.Back("CAPTOUCH", 1), true, HeadState.SPEAKING))
        assertEquals(Action.NONE, GlassesControls.decide(GlassesInput.ActionButton("ACTION_BUTTON", 1), true, HeadState.IDLE))
        assertEquals(Action.NONE, GlassesControls.decide(GlassesInput.Drag("MOVE", 0f, 0f, 1f, 1f, "NEURAL_BAND_DRAG", 1), false, HeadState.IDLE))
    }

    @Test fun endedByWearer_onlyConnectedOpenAndWorn() {
        val ended = "SESSION_ENDED_BY_DEVICE"
        assertTrue(GlassesControls.endedByWearer(null, GlassesLinkState.CONNECTED, true, worn = true))
        assertTrue(GlassesControls.endedByWearer(ended, GlassesLinkState.CONNECTED, true, worn = true))
        // Indossati sconosciuto: basta solo con SESSION_ENDED_BY_DEVICE
        assertTrue(GlassesControls.endedByWearer(ended, GlassesLinkState.CONNECTED, true, worn = null))
        assertFalse(GlassesControls.endedByWearer(null, GlassesLinkState.CONNECTED, true, worn = null))
        // Piega (T8): stesso errore, cerniera CLOSED e DOFFED entro 1,5 s: riaggancio
        assertFalse(GlassesControls.endedByWearer(ended, null, null, null))
        assertFalse(GlassesControls.endedByWearer(ended, GlassesLinkState.CONNECTED, false, worn = true))
        // Tolti: decisivo, qualunque cosa dica la cerniera
        assertFalse(GlassesControls.endedByWearer(ended, GlassesLinkState.CONNECTED, true, worn = false))
        assertFalse(GlassesControls.endedByWearer(ended, GlassesLinkState.CONNECTED, null, worn = false))
        // Piegati, scollegati o cerniera sconosciuta
        assertFalse(GlassesControls.endedByWearer(null, GlassesLinkState.CONNECTED, false, worn = true))
        assertFalse(GlassesControls.endedByWearer(null, GlassesLinkState.CONNECTED, null, worn = true))
        assertFalse(GlassesControls.endedByWearer(null, GlassesLinkState.DISCONNECTED, true, worn = true))
        assertFalse(GlassesControls.endedByWearer("DEVICE_DISCONNECTED", GlassesLinkState.CONNECTING, true, worn = true))
    }

    @Test fun pausedWithLensAndActiveInputs_meansBrokenInputs() {
        assertTrue(GlassesControls.pausedMeansBrokenInputs(lensShown = true, inputsActive = true, interactiveCard = true))
        // A lente spenta la pausa è quella vera (tap singolo senza contenuto interattivo)
        assertFalse(GlassesControls.pausedMeansBrokenInputs(lensShown = false, inputsActive = true, interactiveCard = true))
        // Senza Inputs il tap non dà Select: la pausa non dice niente
        assertFalse(GlassesControls.pausedMeansBrokenInputs(lensShown = true, inputsActive = false, interactiveCard = true))
        assertFalse(GlassesControls.pausedMeansBrokenInputs(lensShown = true, inputsActive = true, interactiveCard = false))
    }

    @Test fun selectClassifier_touchpadSingleWaits_doubleWithinWindow() {
        val c = SelectClassifier()
        val first = c.onSelect("CAPTOUCH", 10_000) as SelectClassifier.Result.Pending
        // secondo tocco a 276 ms sull'orologio degli occhiali (massimo misurato): doppio
        assertEquals(SelectClassifier.Result.Double, c.onSelect("CAPTOUCH", 10_276))
        // il singolo in attesa non parte più
        assertFalse(c.expire(first.token))
        // terzo tocco della raffica: scartato
        assertEquals(SelectClassifier.Result.Ignored, c.onSelect("CAPTOUCH", 10_500))
        // tocco singolo più tardi: in attesa, poi confermato dal tempo
        val single = c.onSelect("CAPTOUCH", 20_000) as SelectClassifier.Result.Pending
        assertTrue(c.expire(single.token))
        assertFalse(c.expire(single.token))
        assertTrue(c.pendingDelayMs > SelectClassifier.DOUBLE_WINDOW_MS)
    }

    @Test fun selectClassifier_slowSecondTapIsAnotherSingle_bandIsAlwaysSingle_noneLost() {
        val c = SelectClassifier()
        val a = c.onSelect("CAPTOUCH", 1_000) as SelectClassifier.Result.Pending
        val b = c.onSelect("CAPTOUCH", 1_000 + SelectClassifier.DOUBLE_WINDOW_MS + 1) as SelectClassifier.Result.Pending
        // due singoli lenti: partono entrambi, ognuno col suo timer
        assertTrue(c.expire(a.token))
        assertTrue(c.expire(b.token))
        // pinch della Neural Band: subito singolo, e il tocco del touchpad in attesa parte lo stesso
        val p = c.onSelect("CAPTOUCH", 5_000) as SelectClassifier.Result.Pending
        assertEquals(SelectClassifier.Result.Single, c.onSelect("NEURAL_BAND", 5_100))
        assertTrue(c.expire(p.token))
        // reset: i tocchi in attesa non partono più
        val q = c.onSelect("CAPTOUCH", 5_500) as SelectClassifier.Result.Pending
        c.reset()
        assertFalse(c.expire(q.token))
        assertTrue(c.onSelect("CAPTOUCH", 6_000) is SelectClassifier.Result.Pending)
    }

    @Test fun selectClassifier_wideWindowWithAConfirm_slowDoubleIsStillNo() {
        val c = SelectClassifier()
        c.wide = true
        val slow = SelectClassifier.DOUBLE_WINDOW_MS + 150  // 530 ms: fuori dalla finestra normale
        val a = c.onSelect("CAPTOUCH", 1_000) as SelectClassifier.Result.Pending
        assertEquals(SelectClassifier.Result.Double, c.onSelect("CAPTOUCH", 1_000 + slow))
        assertFalse(c.expire(a.token))
        assertEquals(SelectClassifier.CONFIRM_WINDOW_MS + SelectClassifier.TRANSPORT_MARGIN_MS, c.pendingDelayMs)
        // oltre la finestra larga: due singoli
        val b = c.onSelect("CAPTOUCH", 5_000) as SelectClassifier.Result.Pending
        assertTrue(c.onSelect("CAPTOUCH", 5_000 + SelectClassifier.CONFIRM_WINDOW_MS + 1) is SelectClassifier.Result.Pending)
        assertTrue(c.expire(b.token))
        // conferma chiusa: finestra normale
        c.wide = false
        val d = c.onSelect("CAPTOUCH", 9_000) as SelectClassifier.Result.Pending
        assertTrue(c.onSelect("CAPTOUCH", 9_000 + slow) is SelectClassifier.Result.Pending)
        assertTrue(c.expire(d.token))
    }

    @Test fun inputsErrors_inItalian() {
        assertTrue(GlassesErrors.inputs("PERMISSION_DENIED").contains("Developer Mode"))
        assertTrue(GlassesErrors.inputs("ACTIVATION_TIMEOUT").contains("10 secondi"))
        assertTrue(GlassesErrors.inputs("XYZ").contains("XYZ"))
        assertTrue(GlassesErrors.session("SESSION_ENDED_BY_DEVICE").contains("Neural Band"))
    }

    // ── navigazione (DESIGN-navigazione.md, sezione 9) ──

    @Test fun navTap_pinchOnMap_asksToStartLive_doubleDoesNothing() {
        // Dalla 0.7.4 (richiesta di Marco del 15/12): il pinch dell'indice sulla mappa chiede "Avvio
        // Jarvis Live?"; il doppio tocco non fa niente; niente "nascondi" (la mappa si chiude col medio)
        for (layer in listOf(LensLayer.NAV, LensLayer.MANEUVER)) {
            assertEquals(Action.ASK_START_LIVE, GlassesControls.decideNavTap(Tap.SINGLE, layer, busy = false, ready = true, live = false, state = HeadState.IDLE))
            assertEquals(Action.NONE, GlassesControls.decideNavTap(Tap.DOUBLE, layer, busy = false, ready = true, live = false, state = HeadState.IDLE))
        }
    }

    @Test fun navTap_onDarkLens_doesNothing() {
        // Lente nera fra due manovre vicine: sulla lente non si vede la mappa, il pinch non chiede niente
        for (tap in Tap.entries) {
            assertEquals(Action.NONE, GlassesControls.decideNavTap(tap, LensLayer.NAV, busy = false, ready = true, live = false,
                state = HeadState.IDLE, mapVisible = false))
        }
    }

    @Test fun navTap_askLive_onlyOnVisibleMapWithoutLive() {
        for (tap in Tap.entries) for (layer in LensLayer.entries + listOf(null)) for (busy in listOf(true, false))
            for (ready in listOf(true, false)) for (live in listOf(true, false)) for (visible in listOf(true, false)) {
                val a = GlassesControls.decideNavTap(tap, layer, busy, ready, live, if (live) HeadState.LISTENING else HeadState.IDLE, visible)
                if (a == Action.ASK_START_LIVE) {
                    assertTrue("$tap $layer busy=$busy ready=$ready live=$live visible=$visible",
                        tap == Tap.SINGLE && (layer == LensLayer.NAV || layer == LensLayer.MANEUVER) && !busy && ready && visible)
                }
            }
    }

    @Test fun navTap_neverHides() {
        for (tap in Tap.entries) for (layer in LensLayer.entries + listOf(null)) for (busy in listOf(true, false))
            for (ready in listOf(true, false)) for (live in listOf(true, false)) {
                val a = GlassesControls.decideNavTap(tap, layer, busy, ready, live, if (live) HeadState.LISTENING else HeadState.IDLE)
                assertTrue("$tap $layer busy=$busy ready=$ready live=$live: $a", a != Action.HIDE_NAV)
            }
    }

    @Test fun navTap_notOnMap_orBusy_orNotReady_asToday() {
        // Live in corso con la mappa: il pinch resta il microfono muto
        assertEquals(Action.MUTE_TOGGLE, GlassesControls.decideNavTap(Tap.SINGLE, LensLayer.MANEUVER, busy = true, ready = true, live = true, state = HeadState.LISTENING))
        assertEquals(Action.CLOSE, GlassesControls.decideNavTap(Tap.DOUBLE, LensLayer.NAV, busy = true, ready = true, live = true, state = HeadState.LISTENING))
        // Conferma o live sulla lente, sessione non pronta: come senza navigazione
        assertEquals(Action.DISMISS, GlassesControls.decideNavTap(Tap.SINGLE, LensLayer.CONFIRM, busy = false, ready = true, live = false, state = HeadState.IDLE))
        assertEquals(Action.DISMISS, GlassesControls.decideNavTap(Tap.SINGLE, LensLayer.LIVE, busy = false, ready = true, live = false, state = HeadState.IDLE))
        assertEquals(Action.DISMISS, GlassesControls.decideNavTap(Tap.SINGLE, LensLayer.NAV, busy = false, ready = false, live = false, state = HeadState.IDLE))
        assertEquals(Action.DISMISS, GlassesControls.decideNavTap(Tap.SINGLE, null, busy = false, ready = true, live = false, state = HeadState.IDLE))
    }

    @Test fun navBack_onMapHides_otherwiseAsWithoutNav() {
        assertEquals(Action.HIDE_NAV, GlassesControls.decideNavBack(LensLayer.NAV, busy = false, live = false))
        assertEquals(Action.HIDE_NAV, GlassesControls.decideNavBack(LensLayer.MANEUVER, busy = false, live = false))
        assertEquals(null, GlassesControls.decideNavBack(LensLayer.NAV, busy = true, live = false))
        assertEquals(null, GlassesControls.decideNavBack(LensLayer.LIVE, busy = false, live = true))
        assertEquals(null, GlassesControls.decideNavBack(LensLayer.CONFIRM, busy = false, live = false))
        assertEquals(null, GlassesControls.decideNavBack(LensLayer.CONTENT, busy = false, live = false))
    }

    @Test fun navSwipe_downAsksToStop_othersNothing_onlyOnMap() {
        assertEquals(Action.ASK_STOP_NAV, GlassesControls.decideNavSwipe(Direction.DOWN, LensLayer.NAV, busy = false, ready = true))
        assertEquals(Action.ASK_STOP_NAV, GlassesControls.decideNavSwipe(Direction.DOWN, LensLayer.MANEUVER, busy = false, ready = true))
        assertEquals(Action.NONE, GlassesControls.decideNavSwipe(Direction.UP, LensLayer.NAV, busy = false, ready = true))
        assertEquals(Action.NONE, GlassesControls.decideNavSwipe(Direction.RIGHT, LensLayer.NAV, busy = false, ready = true))
        assertEquals(null, GlassesControls.decideNavSwipe(Direction.DOWN, LensLayer.NAV, busy = true, ready = true))
        assertEquals(null, GlassesControls.decideNavSwipe(Direction.DOWN, LensLayer.CONTENT, busy = false, ready = true))
        assertEquals(null, GlassesControls.decideNavSwipe(Direction.DOWN, LensLayer.NAV, busy = false, ready = false))
    }

    @Test fun navBack_onTheDarkLens_givesTheGlassesBack_withoutHiding() {
        assertEquals(Action.RELEASE_DARK, GlassesControls.decideNavBack(LensLayer.NAV, busy = false, live = false, dark = true))
        // Live in silenzio dietro il nero: Back non deve restare senza effetto
        assertEquals(Action.RELEASE_DARK, GlassesControls.decideNavBack(LensLayer.NAV, busy = true, live = true, dark = true))
        // Una card sopra: decide la card
        assertEquals(null, GlassesControls.decideNavBack(LensLayer.CONTENT, busy = false, live = false, dark = true))
    }

    // ── menu Casa ──

    @Test fun destraInLiveApreCasaSoloAllUltimaPagina() {
        fun decide(enabled: Boolean, page: Int, pages: Int, since: Long = 60_000) = GlassesControls.decide(
            nav(Direction.RIGHT), true, HeadState.LISTENING, homeSwipe = GlassesControls.homeSwipe(enabled, page, pages, since),
        )
        assertEquals(Action.OPEN_HOME, decide(true, 0, 1))
        assertEquals(Action.PAGE_NEXT, decide(true, 1, 3))
        assertEquals(Action.OPEN_HOME, decide(true, 2, 3))
        // appena arrivati all'ultima pagina: uno swipe di troppo non apre la casa
        assertEquals(Action.PAGE_NEXT, decide(true, 2, 3, since = 400))
        assertEquals(Action.OPEN_HOME, decide(true, 2, 3, since = GlassesControls.HOME_AFTER_PAGE_MS))
        // interruttore spento: come prima
        assertEquals(Action.PAGE_NEXT, decide(false, 0, 1))
    }

    @Test fun gliAltriVersiEIlRiposoNonCambiano() {
        for (d in listOf(Direction.UP, Direction.DOWN, Direction.LEFT)) {
            assertEquals(
                GlassesControls.decide(nav(d), true, HeadState.LISTENING),
                GlassesControls.decide(nav(d), true, HeadState.LISTENING, homeSwipe = true),
            )
        }
        assertEquals(Action.PAGE_NEXT, GlassesControls.decide(nav(Direction.RIGHT), false, HeadState.IDLE, homeSwipe = true))
        assertEquals(Action.PAGE_NEXT, GlassesControls.decide(nav(Direction.RIGHT), false, HeadState.SPEAKING, homeSwipe = true))
    }

    @Test fun destraSullaMappaApreCasa() {
        for (l in listOf(LensLayer.NAV, LensLayer.MANEUVER)) {
            assertEquals(Action.OPEN_HOME, GlassesControls.decideNavSwipe(Direction.RIGHT, l, busy = false, ready = true, home = true))
            assertEquals(Action.NONE, GlassesControls.decideNavSwipe(Direction.LEFT, l, busy = false, ready = true, home = true))
            assertEquals(Action.ASK_STOP_NAV, GlassesControls.decideNavSwipe(Direction.DOWN, l, busy = false, ready = true, home = true))
            assertEquals(Action.NONE, GlassesControls.decideNavSwipe(Direction.RIGHT, l, busy = false, ready = true))
        }
        assertEquals(null, GlassesControls.decideNavSwipe(Direction.RIGHT, LensLayer.LIVE, busy = true, ready = true, home = true))
    }
}
