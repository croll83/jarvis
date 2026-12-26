package com.jarvis.voice.glasses

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tabella dell'arbitro della lente (DESIGN-navigazione.md 1.5). Le card di navigazione hanno
 * navFrame null (Bitmap non si costruisce nei test JVM): conta il kind e il navSeq.
 */
class LayeredLensArbiterTest {

    private val t0 = 5_000_000L
    private val full = LensCard("", kind = LensCard.Kind.NAV, navSeq = 7, closeLabel = LensStatus.NAV_HIDE, tag = "nav")
    private val strip = LensCard("", kind = LensCard.Kind.NAV_STRIP, navSeq = 8, tag = "nav")
    private val alert = LensCard("Microfono bloccato da Android", "Sblocca", icon = LensIcon.ERROR)
    private val confirm = LensStatus.confirm("c1", "Apro il cancello?")
    private val content = LensCard("Meteo", "Sole", kind = LensCard.Kind.CARD, tag = "req1")
    private val live = LensCard("Jarvis live", "Domani piove a Milano", "Rispondo", LensIcon.LIVE, actionLabel = LensStatus.ACTION_MUTE, tag = "turn:3")

    /** Navigazione lontana dalla manovra (2 km, 3 minuti) e partita da un pezzo. */
    private fun far(mode: LensNavMode = LensNavMode.ALWAYS, hidden: Boolean = false) = NavLensInput(
        full = full, strip = strip, distanceToStepM = 2_000, timeToStepS = 180, speedMps = 8f, walking = false,
        startedAtMs = t0 - 120_000, reroutedAtMs = null, rerouting = false, arrived = false, mode = mode,
        hiddenUntilWindow = hidden, navLine = "Tra 2 km a destra",
    )

    /** Navigazione a 150 m dalla svolta: finestra di manovra aperta. */
    private fun near(mode: LensNavMode = LensNavMode.ALWAYS, hidden: Boolean = false) =
        far(mode, hidden).copy(distanceToStepM = 150, timeToStepS = 18, navLine = "Tra 150 m a destra")

    private fun input(
        now: Long = t0,
        nav: NavLensInput? = null,
        alert: LensCard? = null,
        confirm: LensCard? = null,
        content: LensCard? = null,
        choose: Boolean = false,
        live: LensCard? = null,
        liveActive: Boolean = live != null,
    ) = LensArbiterInput(now, nav, alert, confirm, 0, content, choose, live, liveActive)

    // ── senza navigazione: l'ordine di oggi ──

    @Test fun noNav_todaysOrder() {
        val a = LayeredLensArbiter()
        assertEquals(alert, a.decide(input(alert = alert, confirm = confirm, content = content, live = live)).card)
        assertEquals(confirm, a.decide(input(confirm = confirm, content = content, live = live)).card)
        assertEquals(content, a.decide(input(content = content, live = live)).card)
        assertEquals(live, a.decide(input(live = live)).card)
        val none = a.decide(input())
        assertNull(none.card)
        assertEquals(LensLayer.NONE, none.layer)
        assertFalse(none.maneuverWindow)
    }

    @Test fun noNav_contentNeverExpiresInArbiter() {
        val a = LayeredLensArbiter()
        for (i in 0..60) assertEquals(content, a.decide(input(now = t0 + i * 1_000L, content = content)).card)
    }

    @Test fun noNav_finalAnswerIsStatusLayer() {
        val answer = LensCard("Jarvis", "Fatto", icon = LensIcon.CHECK)
        assertEquals(LensLayer.STATUS, LayeredLensArbiter().decide(input(live = answer, liveActive = false)).layer)
    }

    // ── livello 6: navigazione da sola ──

    @Test fun nav_always_fullMapOutsideWindow() {
        val d = LayeredLensArbiter().decide(input(nav = far()))
        assertEquals(full, d.card)
        assertEquals(LensLayer.NAV, d.layer)
        assertFalse(d.maneuverWindow)
    }

    @Test fun nav_maneuversOnly_nothingOutsideWindow_fullInside() {
        val a = LayeredLensArbiter()
        val out = a.decide(input(nav = far(LensNavMode.MANEUVERS_ONLY)))
        assertNull(out.card)
        assertEquals(LensLayer.NONE, out.layer)
        val inside = a.decide(input(now = t0 + 1_000, nav = near(LensNavMode.MANEUVERS_ONLY)))
        assertEquals(full, inside.card)
        assertEquals(LensLayer.MANEUVER, inside.layer)
        assertTrue(inside.maneuverWindow)
    }

    @Test fun nav_firstTenSecondsOpenWindowEvenInManeuversOnly() {
        val nav = far(LensNavMode.MANEUVERS_ONLY).copy(startedAtMs = t0 - 3_000)
        assertEquals(full, LayeredLensArbiter().decide(input(nav = nav)).card)
    }

    @Test fun nav_noFrameYet_windowDoesNotCover() {
        val d = LayeredLensArbiter().decide(input(nav = near().copy(full = null, strip = null), live = live))
        assertEquals(live, d.card)
        assertTrue(d.maneuverWindow)
    }

    // ── livello 5: live o turno ──

    @Test fun live_outsideWindow_stripWithLiveText() {
        val d = LayeredLensArbiter().decide(input(nav = far(), live = live))
        val c = d.card!!
        assertEquals(LensLayer.LIVE, d.layer)
        assertEquals(LensCard.Kind.NAV_STRIP, c.kind)
        assertEquals(strip.navSeq, c.navSeq)
        assertEquals(live.body, c.body)
        assertEquals(live.actionLabel, c.actionLabel)
        assertEquals(live.meta, c.meta)
    }

    @Test fun live_stripBodyClippedToTwoLines() {
        val long = live.copy(body = "parola ".repeat(40).trim())
        val c = LayeredLensArbiter().decide(input(nav = far(), live = long)).card!!
        assertTrue(c.body.length <= LensStatus.NAV_STRIP_BODY_CHARS)
        assertTrue(c.body.endsWith("..."))
    }

    @Test fun live_sameStripAndText_isSameCard() {
        val a = LayeredLensArbiter()
        assertEquals(a.decide(input(nav = far(), live = live)).card, a.decide(input(now = t0 + 1_000, nav = far(), live = live)).card)
    }

    @Test fun live_insideWindow_fullMap() {
        val d = LayeredLensArbiter().decide(input(nav = near(), live = live))
        assertEquals(full, d.card)
        assertEquals(LensLayer.MANEUVER, d.layer)
    }

    @Test fun live_silence_backToFullMap() {
        val d = LayeredLensArbiter().decide(input(nav = far(), live = null, liveActive = true))
        assertEquals(full, d.card)
        assertEquals(LensLayer.NAV, d.layer)
    }

    @Test fun live_withoutStripFrame_plainLiveCard() {
        assertEquals(live, LayeredLensArbiter().decide(input(nav = far().copy(strip = null), live = live)).card)
    }

    // ── livello 2: conferma ──

    @Test fun confirm_outsideWindow_withNavLineInMeta() {
        val d = LayeredLensArbiter().decide(input(nav = far(), confirm = confirm, live = live))
        val c = d.card!!
        assertEquals(LensLayer.CONFIRM, d.layer)
        assertEquals(LensCard.Kind.CONFIRM, c.kind)
        assertEquals(confirm.tag, c.tag)
        assertTrue(c.meta.startsWith("Tra 2 km a destra"))
        assertTrue(c.meta.endsWith(confirm.meta))
    }

    @Test fun confirm_insideWindow_waitsAtMost15s() {
        val a = LayeredLensArbiter()
        val first = a.decide(input(nav = near(), confirm = confirm))
        assertEquals(full, first.card)
        assertTrue(first.confirmDeferred)
        val stillWaiting = a.decide(input(now = t0 + 14_000, nav = near(), confirm = confirm))
        assertEquals(full, stillWaiting.card)
        val shown = a.decide(input(now = t0 + 15_000, nav = near(), confirm = confirm))
        assertEquals(confirm, shown.card)
        assertEquals(LensLayer.CONFIRM, shown.layer)
        assertFalse(shown.confirmDeferred)
    }

    @Test fun confirm_maneuverPassed_showsAtOnce() {
        val a = LayeredLensArbiter()
        assertTrue(a.decide(input(nav = near(), confirm = confirm)).confirmDeferred)
        val after = a.decide(input(now = t0 + 5_000, nav = far(), confirm = confirm))
        assertEquals(LensLayer.CONFIRM, after.layer)
    }

    @Test fun confirm_newConfirmWaitsAgain() {
        val a = LayeredLensArbiter()
        a.decide(input(nav = near(), confirm = confirm))
        a.decide(input(now = t0 + 15_000, nav = near(), confirm = confirm))
        val other = LensStatus.confirm("c2", "Spengo le luci?")
        assertTrue(a.decide(input(now = t0 + 16_000, nav = near(), confirm = other)).confirmDeferred)
    }

    // ── livello 4: contenuto ──

    @Test fun content_outsideWindow_atMost10sThenMapAndRetired() {
        val a = LayeredLensArbiter()
        for (i in 0..9) {
            val d = a.decide(input(now = t0 + i * 1_000L, nav = far(), content = content))
            assertEquals("t=$i", content, d.card)
            assertEquals(LensLayer.CONTENT, d.layer)
        }
        val back = a.decide(input(now = t0 + 10_000, nav = far(), content = content))
        assertEquals(full, back.card)
        assertTrue(a.isContentRetired(content.tag))
        // Ancora passato dal chiamante (ttl non scaduto): resta fuori
        assertEquals(full, a.decide(input(now = t0 + 11_000, nav = far(), content = content)).card)
    }

    @Test fun content_insideWindow_deferredAndTimeNotCounted() {
        val a = LayeredLensArbiter()
        val d = a.decide(input(nav = near(), content = content, live = live))
        assertEquals(full, d.card)
        assertTrue(d.contentDeferred)
        // 30 s in coda dentro la FM non consumano i suoi 10 s
        a.decide(input(now = t0 + 30_000, nav = near(), content = content))
        for (i in 0..9) assertEquals(content, a.decide(input(now = t0 + 40_000 + i * 1_000L, nav = far(), content = content)).card)
        assertFalse(a.isContentRetired(content.tag))
    }

    @Test fun content_choiceListDoesNotExpire() {
        val a = LayeredLensArbiter()
        val list = LensCard("Scegli", kind = LensCard.Kind.LIST, items = listOf("a", "b"), selectable = true, tag = "req2")
        for (i in 0..30) assertEquals(list, a.decide(input(now = t0 + i * 1_000L, nav = far(), content = list, choose = true)).card)
    }

    @Test fun content_overLiveStrip() {
        assertEquals(content, LayeredLensArbiter().decide(input(nav = far(), content = content, live = live)).card)
    }

    // ── livello 1: avviso ──

    @Test fun alert_outsideWindowShown_insideWindowMapWins() {
        val a = LayeredLensArbiter()
        assertEquals(alert, a.decide(input(nav = far(), alert = alert, live = live)).card)
        val d = a.decide(input(now = t0 + 1_000, nav = near(), alert = alert, live = live))
        assertEquals(full, d.card)
        assertEquals(LensLayer.MANEUVER, d.layer)
        // L'avviso aspetta: il chiamante ne ferma la scadenza
        assertTrue(d.alertDeferred)
        assertFalse(a.decide(input(now = t0 + 2_000, nav = near(), live = live)).alertDeferred)
    }

    @Test fun window_atTrafficLightWithoutQueue_neverReleased_withQueueReleased() {
        val a = LayeredLensArbiter()
        // 3 minuti fermi a 150 m dalla svolta con "solo manovre": la mappa resta (niente chiusure ogni minuto)
        for (i in 0..180) {
            val d = a.decide(input(now = t0 + i * 1_000L, nav = near(LensNavMode.MANEUVERS_ONLY).copy(speedMps = 0f)))
            assertEquals("t=$i", full, d.card)
        }
        // Arriva un contenuto: la finestra (aperta da più di 60 s) si rilascia e il contenuto passa
        val d = a.decide(input(now = t0 + 181_000, nav = near(LensNavMode.MANEUVERS_ONLY).copy(speedMps = 0f), content = content))
        assertEquals(content, d.card)
    }

    // ── lente nascosta ──

    @Test fun hidden_noNavAnywhere_otherLayersAsUsual() {
        val a = LayeredLensArbiter()
        assertNull(a.decide(input(nav = far(hidden = true))).card)
        assertNull(a.decide(input(now = t0 + 1_000, nav = near(hidden = true))).card)
        assertEquals(live, a.decide(input(now = t0 + 2_000, nav = far(hidden = true), live = live)).card)
        assertEquals(live, a.decide(input(now = t0 + 3_000, nav = near(hidden = true), live = live)).card)
    }

    @Test fun hidden_windowStillReported() {
        assertTrue(LayeredLensArbiter().decide(input(nav = near(hidden = true))).maneuverWindow)
    }

    // ── arrivo e reset ──

    @Test fun arrival_fullMapOverEverything() {
        val nav = far(LensNavMode.MANEUVERS_ONLY).copy(arrived = true, distanceToStepM = null, timeToStepS = null)
        val d = LayeredLensArbiter().decide(input(nav = nav, content = content, live = live))
        assertEquals(full, d.card)
        assertTrue(d.contentDeferred)
    }

    @Test fun navEnded_backToTodaysOrderAndStateForgotten() {
        val a = LayeredLensArbiter()
        for (i in 0..10) a.decide(input(now = t0 + i * 1_000L, nav = far(), content = content))
        assertTrue(a.isContentRetired(content.tag))
        assertEquals(content, a.decide(input(now = t0 + 12_000, content = content)).card)
        assertFalse(a.isContentRetired(content.tag))
    }

    // ── dopo P1 del 15/12 (sezione 9) ──

    @Test fun peek_showsMapInManeuversOnlyOutsideWindow() {
        val a = LayeredLensArbiter()
        assertNull(a.decide(input(nav = far(LensNavMode.MANEUVERS_ONLY))).card)
        val d = a.decide(input(nav = far(LensNavMode.MANEUVERS_ONLY).copy(peek = true)))
        assertEquals(full, d.card)
        assertEquals(LensLayer.NAV, d.layer)
        // Finito il peek (il chiamante lo toglie): di nuovo niente
        assertNull(a.decide(input(nav = far(LensNavMode.MANEUVERS_ONLY))).card)
    }

    @Test fun peek_doesNotOverrideHidden() {
        val a = LayeredLensArbiter()
        assertNull(a.decide(input(nav = far(hidden = true).copy(peek = true))).card)
    }

    @Test fun urgent_winsEverywhere_evenInsideWindow() {
        val ask = LensStatus.navStop()
        val a = LayeredLensArbiter()
        val inWindow = a.decide(LensArbiterInput(t0, near(), alert = alert, confirm = confirm, content = content, urgent = ask))
        assertEquals(ask, inWindow.card)
        assertEquals(LensLayer.CONFIRM, inWindow.layer)
        assertTrue(inWindow.maneuverWindow)
        assertEquals(ask, a.decide(LensArbiterInput(t0, null, urgent = ask)).card)
    }

    @Test fun liveQuestion_isUrgentLikeTheStopQuestion_focusOnStart() {
        // 0.7.4: "Avvio Jarvis Live?" dal pinch sulla mappa passa sopra tutto come "Fermo la
        // navigazione?", fuoco iniziale su Avvia (un pinch avvia)
        val ask = LensStatus.navLive()
        assertEquals(ConfirmFocus.CONFIRM, ask.focus)
        assertEquals(LensStatus.NAV_LIVE_TAG, ask.tag)
        assertEquals(LensStatus.NAV_LIVE_ACTION, ask.actionLabel)
        assertEquals(LensCard.Kind.CONFIRM, ask.kind)
        assertEquals(ConfirmFocus.CANCEL, LensStatus.navStop().focus)
        val a = LayeredLensArbiter()
        val d = a.decide(LensArbiterInput(t0, near(), content = content, urgent = ask))
        assertEquals(ask, d.card)
        assertEquals(LensLayer.CONFIRM, d.layer)
        // Swipe: fuoco su Annulla
        assertEquals(ConfirmFocus.CANCEL, LensStatus.navLive(ConfirmFocus.onNav(ask.focus, GlassesInput.Direction.DOWN)).focus)
    }

    // ── sezione 10: finestra per manovra, lente fra due manovre vicine ──

    @Test fun maneuversOnly_shortGapKeepsTheLens_longGapClosesIt() {
        val a = LayeredLensArbiter()
        val base = far(LensNavMode.MANEUVERS_ONLY)
        // Manovra 3 vicina: finestra aperta
        assertEquals(LensLayer.MANEUVER, a.decide(input(nav = base.copy(distanceToStepM = 150, timeToStepS = 18, maneuverKey = "passo:3"))).layer)
        // Passata: la 4 a 39 s (dopo i 3 s): intervallo corto, la lente resta con la mappa (livello 6)
        a.decide(input(now = t0 + 1_000, nav = base.copy(distanceToStepM = 340, timeToStepS = 41, maneuverKey = "passo:4")))
        val gap = a.decide(input(now = t0 + 4_000, nav = base.copy(distanceToStepM = 320, timeToStepS = 39, maneuverKey = "passo:4")))
        assertFalse(gap.maneuverWindow)
        assertEquals(LensLayer.NAV, gap.layer)
        assertEquals(full, gap.card)
        // Manovra 4 poi la 5 lontana (70 s): lente spenta fra le due
        assertTrue(a.decide(input(now = t0 + 30_000, nav = base.copy(distanceToStepM = 120, timeToStepS = 14, maneuverKey = "passo:4"))).maneuverWindow)
        a.decide(input(now = t0 + 45_000, nav = base.copy(distanceToStepM = 600, timeToStepS = 72, maneuverKey = "passo:5")))
        val off = a.decide(input(now = t0 + 48_000, nav = base.copy(distanceToStepM = 580, timeToStepS = 69, maneuverKey = "passo:5")))
        assertEquals(LensLayer.NONE, off.layer)
        assertNull(off.card)
        // 24 s dalla manovra: lente riaperta in anticipo, prima della finestra
        val early = a.decide(input(now = t0 + 93_000, nav = base.copy(distanceToStepM = 200, timeToStepS = 24, maneuverKey = "passo:5")))
        assertFalse(early.maneuverWindow)
        assertEquals(LensLayer.NAV, early.layer)
    }

    @Test fun maneuversOnly_shortGapShowsTheDarkCard_mapOnlyFromTheReopenLead() {
        val a = LayeredLensArbiter()
        val dark = LensCard("", kind = LensCard.Kind.NAV, navSeq = -1, tag = "nav:nera")
        val base = far(LensNavMode.MANEUVERS_ONLY).copy(dark = dark)
        assertEquals(LensLayer.MANEUVER, a.decide(input(nav = base.copy(distanceToStepM = 150, timeToStepS = 18, maneuverKey = "passo:3"))).layer)
        // Passata la 3, la 4 a 39 s: intervallo corto, sessione tenuta con la card nera (non la mappa)
        a.decide(input(now = t0 + 1_000, nav = base.copy(distanceToStepM = 340, timeToStepS = 41, maneuverKey = "passo:4")))
        val gap = a.decide(input(now = t0 + 4_000, nav = base.copy(distanceToStepM = 320, timeToStepS = 39, maneuverKey = "passo:4")))
        assertFalse(gap.maneuverWindow)
        assertEquals(LensLayer.NAV, gap.layer)
        assertEquals(dark, gap.card)
        // Ancora nera a 26 s, mappa a 25 s (riapertura in anticipo: la finestra si apre a 20 s)
        assertEquals(dark, a.decide(input(now = t0 + 17_000, nav = base.copy(distanceToStepM = 217, timeToStepS = 26, maneuverKey = "passo:4"))).card)
        val lead = a.decide(input(now = t0 + 18_000, nav = base.copy(distanceToStepM = 208, timeToStepS = 25, maneuverKey = "passo:4")))
        assertFalse(lead.maneuverWindow)
        assertEquals(full, lead.card)
        // "Mappa sempre" nello stesso punto: la mappa, mai la card nera
        val b = LayeredLensArbiter()
        val always = base.copy(mode = LensNavMode.ALWAYS)
        b.decide(input(nav = always.copy(distanceToStepM = 150, timeToStepS = 18, maneuverKey = "passo:3")))
        b.decide(input(now = t0 + 1_000, nav = always.copy(distanceToStepM = 340, timeToStepS = 41, maneuverKey = "passo:4")))
        assertEquals(full, b.decide(input(now = t0 + 4_000, nav = always.copy(distanceToStepM = 320, timeToStepS = 39, maneuverKey = "passo:4"))).card)
        // Peek ("Hey Meta"): la mappa anche fra le manovre
        assertEquals(full, a.decide(input(now = t0 + 19_000, nav = base.copy(distanceToStepM = 320, timeToStepS = 39, maneuverKey = "passo:4", peek = true))).card)
    }

    @Test fun windowStaysOpenForTheSameManeuver() {
        val a = LayeredLensArbiter()
        val nav = near().copy(maneuverKey = "passo:2")
        assertTrue(a.decide(input(nav = nav)).maneuverWindow)
        // Fermi in coda: il tempo stimato cresce, la finestra resta per la stessa manovra
        for (i in 1..30) assertTrue(a.decide(input(now = t0 + i * 1_000L, nav = nav.copy(timeToStepS = 60))).maneuverWindow)
    }

    // ── lente nera a qualunque distanza (prova su strada del 16/12) ──

    private val darkCard = LensCard("", kind = LensCard.Kind.NAV, navSeq = -1, tag = "nav:nera")
    private fun kept(hidden: Boolean = false) = far(LensNavMode.MANEUVERS_ONLY, hidden).copy(dark = darkCard, keepDark = true)

    @Test fun keepDark_longStretch_darkInsteadOfClosing_mapBackAtTheLead() {
        val a = LayeredLensArbiter()
        // 3 minuti dalla svolta, anche senza un fotogramma (nel nero la mappa non si disegna)
        assertEquals(darkCard, a.decide(input(nav = kept())).card)
        val noFrame = a.decide(input(now = t0 + 1_000, nav = kept().copy(full = null, strip = null)))
        assertEquals(darkCard, noFrame.card)
        assertEquals(LensLayer.NAV, noFrame.layer)
        // Mappa a 25 s (5 s prima della finestra), finestra a 20 s
        assertEquals(darkCard, a.decide(input(now = t0 + 2_000, nav = kept().copy(distanceToStepM = 217, timeToStepS = 26))).card)
        assertEquals(full, a.decide(input(now = t0 + 3_000, nav = kept().copy(distanceToStepM = 208, timeToStepS = 25))).card)
        assertEquals(LensLayer.MANEUVER, a.decide(input(now = t0 + 8_000, nav = kept().copy(distanceToStepM = 150, timeToStepS = 18))).layer)
        // Finestra aperta ma fotogramma non ancora pronto: nera, mai sessione chiusa
        assertEquals(darkCard, a.decide(input(now = t0 + 9_000, nav = kept().copy(distanceToStepM = 150, timeToStepS = 18, full = null, strip = null))).card)
    }

    @Test fun keepDark_otherLayersStillWin_andDarkComesBack() {
        val a = LayeredLensArbiter()
        val bare = kept().copy(full = null, strip = null)
        assertEquals(content, a.decide(input(nav = bare, content = content)).card)
        assertEquals(live, a.decide(input(now = t0 + 1_000, nav = bare, live = live)).card)
        assertEquals(LensCard.Kind.NAV_STRIP, a.decide(input(now = t0 + 2_000, nav = kept(), live = live)).card!!.kind)
        assertEquals(alert, a.decide(input(now = t0 + 3_000, nav = bare, alert = alert)).card)
        assertEquals(LensLayer.CONFIRM, a.decide(input(now = t0 + 4_000, nav = bare, confirm = confirm)).layer)
        // Live in silenzio, contenuto finito: di nuovo nera
        assertEquals(darkCard, a.decide(input(now = t0 + 5_000, nav = bare, liveActive = true)).card)
        // "Hey Meta": la mappa
        assertEquals(full, a.decide(input(now = t0 + 6_000, nav = kept().copy(peek = true))).card)
    }

    @Test fun keepDark_hiddenOrAlwaysOrPrefOff_asBefore() {
        // Nascosta (Chiudi, "Solo voce"): la sessione si chiude davvero
        assertNull(LayeredLensArbiter().decide(input(nav = kept(hidden = true))).card)
        // "Mappa sempre": la mappa, mai il nero
        assertEquals(full, LayeredLensArbiter().decide(input(nav = kept().copy(mode = LensNavMode.ALWAYS))).card)
        // Preferenza spenta: tratto lungo = niente sulla lente
        assertNull(LayeredLensArbiter().decide(input(nav = kept().copy(keepDark = false))).card)
    }

    // ── menu Casa: un contenuto con scelta, l'arbitro non lo conosce ──

    private val menu = HomeCards.list("s.rossa", "Sala Rossa", "", listOf(HomeCards.Row("r1:off", "Lume · accesa")), 0, 0, false)

    @Test fun menuCasa_copreLiveEMappa_laManovraLoCopre() {
        val a = LayeredLensArbiter()
        assertEquals(LensLayer.CONTENT, a.decide(input(content = menu, choose = true, live = live)).layer)
        val fuori = a.decide(input(nav = far(), content = menu, choose = true, live = live))
        assertEquals(menu, fuori.card)
        val dentro = a.decide(input(now = t0 + 1_000, nav = near(), content = menu, choose = true, live = live))
        assertEquals(full, dentro.card)
        assertTrue(dentro.contentDeferred)
        assertEquals(menu, a.decide(input(now = t0 + 2_000, nav = far(), content = menu, choose = true, live = live)).card)
    }

    @Test fun menuCasa_nonScadeConLaNavigazione() {
        val a = LayeredLensArbiter()
        for (i in 0..50) assertEquals(menu, a.decide(input(now = t0 + i * 1_000L, nav = far(), content = menu, choose = true)).card)
        assertFalse(a.isContentRetired(menu.tag))
    }

    @Test fun menuCasa_sottoConfermaDellaLiveEAvviso() {
        val a = LayeredLensArbiter()
        assertEquals(confirm, a.decide(input(confirm = confirm, content = menu, choose = true, live = live)).card)
        assertEquals(alert, a.decide(input(alert = alert, content = menu, choose = true, live = live)).card)
        assertEquals(LensLayer.CONFIRM, a.decide(input(nav = far(), confirm = confirm, content = menu, choose = true)).layer)
        assertEquals(LensLayer.ALERT, a.decide(input(nav = far(), alert = alert, content = menu, choose = true)).layer)
    }
}
