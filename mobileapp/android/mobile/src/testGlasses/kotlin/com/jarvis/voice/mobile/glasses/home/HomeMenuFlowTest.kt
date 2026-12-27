package com.jarvis.voice.mobile.glasses.home

import com.jarvis.voice.glasses.ConfirmFocus
import com.jarvis.voice.glasses.GlassesInput.Direction
import com.jarvis.voice.glasses.HomeCards
import com.jarvis.voice.glasses.LensCard
import com.jarvis.voice.mobile.glasses.home.HomeSource.Esito
import com.jarvis.voice.mobile.glasses.home.HomeSource.Vista
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Menu Casa (DESIGN-casa-occhiali.md, 6.2, 6.4, 7, 10 e 12) con tempo, rete e lente finti. */
class HomeMenuFlowTest {

    private val b = BancoCasa()
    private val f = b.flow

    private fun su() = f.onNav(Direction.UP)
    private fun giu(n: Int = 1) = repeat(n) { f.onNav(Direction.DOWN) }
    private fun sinistra() = f.onNav(Direction.LEFT)
    private fun destra() = f.onNav(Direction.RIGHT)
    private fun fermo() = b.avanti(500)
    private fun card(): LensCard = b.lente ?: error("lente vuota")
    private fun voce(): String = card().run { items.getOrNull(focus) ?: closeLabel }

    private fun apri() { f.open("test"); fermo() }

    /** Radice, Stanze, Ala Nord, Sala Rossa: il fuoco è su Lume, accesa. */
    private fun apriSala() {
        apri()
        giu(); fermo(); b.pinch(); fermo()
        b.pinch(); fermo()
        b.pinch(); fermo()
        assertEquals("casa:s.rossa", card().tag)
    }

    // ── apertura e pagine ──

    @Test fun `apertura, radice e suggerimento`() {
        b.suggerimenti = 1
        apri()
        assertEquals("Casa A", card().title)
        assertEquals("${HomeCards.HINT} · 1/6", card().meta)
        assertEquals(listOf("Accese · 2", "Stanze", "Scenari", "Varchi"), card().items)
        assertEquals("Chiudi", card().closeLabel)
        // Senza casa: la sceglie il server
        assertEquals(null to null, b.letture.first())
        f.close("test"); b.avanti(400_000)
        apri()
        assertFalse(card().meta.contains(HomeCards.HINT))
    }

    @Test fun `il carico compare solo se la prima risposta tarda`() {
        apri()
        assertTrue(b.pubblicate.none { it?.tag == "casa:carico" })
        val lento = BancoCasa(reteMs = 900)
        lento.flow.open("test")
        lento.avanti(250); assertNull(lento.slot)
        lento.avanti(100); assertEquals("casa:carico", lento.slot?.tag)
        assertEquals(HomeCards.LOADING, lento.slot?.meta)
        lento.avanti(700); assertEquals("casa:radice", lento.slot?.tag)
        // Lente spenta: subito, è lei che la accende
        val spenta = BancoCasa(reteMs = 900)
        spenta.flow.open("test", lensOn = false)
        assertEquals("casa:carico", spenta.slot?.tag)
    }

    @Test fun `fuoco circolare con il tasto in fondo e finestra che scorre`() {
        apri()
        su(); fermo()
        assertEquals("Chiudi", voce())
        assertEquals(listOf("Scenari", "Varchi", "Letture", "Casa B"), card().items)
        su(); fermo()
        assertEquals("Casa B", voce())
        giu(2); fermo()
        assertEquals("Accese · 2", voce())
    }

    @Test fun `pinch e destra aprono, sinistra doppio tocco e tasto tornano dov'era il fuoco`() {
        apri()
        giu(); fermo(); b.pinch(); fermo()
        assertEquals("Stanze", card().title)
        destra(); fermo()
        assertEquals("Ala Nord", card().title)
        sinistra(); fermo()
        assertEquals("Stanze", card().title)
        f.onDoubleTap(); fermo()
        assertEquals("Casa A", card().title)
        assertEquals("Stanze", voce())
        b.pinch(); fermo(); su(); fermo()
        assertEquals("Indietro", voce())
        assertTrue(card().backLabel)
        b.pinch(); fermo()
        assertEquals("Casa A", card().title)
        assertTrue(f.active())
    }

    // ── chiusura dalla radice ──

    private fun chiediChiusura() {
        apri(); sinistra(); fermo()
        assertEquals("casa:conf:chiudi", card().tag)
    }

    @Test fun `sinistra alla radice chiede, il pinch chiude`() {
        chiediChiusura()
        assertEquals(HomeCards.CLOSE_QUESTION, card().title)
        assertEquals("Chiudi", card().actionLabel)
        assertEquals(HomeCards.HINT_CLOSE, card().meta)
        assertEquals(ConfirmFocus.CONFIRM, card().focus)
        assertTrue(f.confirming())
        b.pinch()                    // 350 ms dalla comparsa: troppo presto
        assertTrue(f.active())
        fermo(); b.pinch(); fermo()
        assertFalse(f.active())
        assertNull(b.slot)
        assertEquals(1, b.echi)
        assertTrue("nessuna chiamata al server", b.conferme.isEmpty() && b.azioni.isEmpty())
    }

    @Test fun `swipe ripetuti a sinistra non chiudono mai`() {
        chiediChiusura()
        repeat(6) { sinistra(); fermo() }
        assertEquals(ConfirmFocus.CANCEL, card().focus)
        assertTrue(f.active())
        destra(); fermo()
        assertEquals(ConfirmFocus.CONFIRM, card().focus)
        sinistra(); fermo(); b.pinch(); fermo()
        assertEquals("casa:radice", card().tag)
        assertTrue(b.conferme.isEmpty())
    }

    @Test fun `domanda di chiusura - doppio tocco e tempo scaduto riportano alla radice dov'era`() {
        apri(); giu(2); fermo()
        f.onDoubleTap(); fermo()
        assertEquals("casa:conf:chiudi", card().tag)
        f.onDoubleTap(); fermo()
        assertEquals("casa:radice", card().tag)
        assertEquals("Scenari", voce())
        assertFalse(card().meta.contains(HomeMenuFlow.ANNULLATO))
        sinistra(); b.avanti(HomeMenuFlow.CHIUSURA_MS - 100)
        assertTrue(f.confirming())
        b.avanti(400)
        assertFalse(f.confirming())
        assertEquals("Scenari", voce())
        assertTrue(b.conferme.isEmpty())
    }

    @Test fun `secondo pinch su Annulla col fuoco su Chiudi non chiude`() {
        apri(); su(); fermo()
        assertEquals("Chiudi", voce())
        sinistra(); b.avanti(1_000); sinistra(); fermo()
        b.pinch(); b.avanti(300); b.pinch(); b.avanti(300)
        assertTrue(f.active())
        assertEquals("casa:radice", card().tag)
        b.avanti(600); b.pinch()
        assertFalse(f.active())
    }

    @Test fun `conferma della casa arrivata sopra la domanda di chiusura - vale no, chi esce non apre un varco`() {
        b.esitoAzione = { _, _ -> Esito.Conferma("k1", "Avviare Scenario 1?", 30) }
        b.reteMs = 1_000
        f.open("test"); b.avanti(1_500)
        giu(2); fermo(); b.pinch(); fermo()
        b.pinch(); b.avanti(200)
        sinistra(); sinistra(); fermo()
        assertEquals("casa:conf:chiudi", card().tag)
        b.avanti(2_000)
        assertEquals("casa:conf:chiudi", card().tag)
        assertEquals(listOf("k1" to false), b.conferme)
        b.pinch(); fermo()
        assertFalse(f.active())
        assertEquals(listOf("k1" to false), b.conferme)
    }

    @Test fun `posizione cambiata sotto la domanda di chiusura - radice della casa nuova, niente resta aperto`() {
        apri(); f.onWearerClose(); fermo()
        b.viste["casa_a"] = CaseFinte.vista(rev = "r7", qui = "casa_b")
        b.viste["casa_b"] = CaseFinte.vista("casa_b", rev = "r8", qui = "casa_b")
        b.reteMs = 1_000
        f.open("test"); b.avanti(300); sinistra(); b.avanti(300)
        assertTrue(f.confirming())
        b.avanti(2_000)
        assertFalse(f.confirming())
        assertEquals("casa:radice", card().tag)
        assertEquals("Casa B", card().title)
        b.avanti(HomeMenuFlow.CHIUSURA_MS)
        assertEquals("casa:radice", card().tag)
    }

    @Test fun `domanda di chiusura con i tasti nativi`() {
        b.comandi = false
        chiediChiusura()
        assertEquals(HomeCards.HINT_CLOSE_NO_CONTROLS, card().meta)
        fermo(); f.onConfirmButton(card(), true)
        assertFalse(f.active())
    }

    @Test fun `alla radice chiudono subito Chiudi e medio`() {
        apri(); su(); fermo(); b.pinch(); assertFalse(f.active())
        b.avanti(400_000)
        apri(); assertTrue(f.onWearerClose()); assertFalse(f.active())
        assertFalse(f.onWearerClose())
        // Ogni chiusura segna l'eco: un secondo pinch non deve spegnere il microfono della live
        assertEquals(2, b.echi)
        b.avanti(400_000)
        chiediChiusura(); f.onWearerClose(); fermo()
        assertFalse(f.active())
        assertTrue(b.conferme.isEmpty())
    }

    @Test fun `destra non agisce mai su una riga che comanda`() {
        apriSala()
        destra(); fermo()
        assertEquals("casa:s.rossa", card().tag)
        assertTrue(b.azioni.isEmpty())
    }

    @Test fun `la lettura non fa niente`() {
        apri(); giu(4); fermo(); b.pinch(); fermo()
        assertEquals("Serbatoio · 683 L", voce())
        b.pinch(); fermo(); destra(); fermo()
        assertEquals("casa:letture", card().tag)
        assertTrue(b.azioni.isEmpty())
    }

    @Test fun `gesti a menu chiuso non sono suoi`() {
        assertFalse(giuUno()); assertFalse(b.pinch()); assertFalse(f.onDoubleTap())
    }
    private fun giuUno() = f.onNav(Direction.DOWN)

    // ── comandi ──

    @Test fun `accende e spegne con l'operazione della card vista`() {
        apriSala()
        assertEquals("Lume · accesa", voce())
        b.pinch()
        assertEquals("Lume · …", b.slot?.items?.first())
        b.avanti(120)
        assertEquals(listOf("casa_a", "l1", "off"), b.azioni.single())
        b.avanti(200)
        // La casa risponde ancora con lo stato vecchio: la riga non torna indietro
        assertEquals("Lume · spenta", b.slot?.items?.first())
        b.aggiorna(CaseFinte.vista(rev = "r2", lume = false))
        b.avanti(3_000)
        assertEquals("Lume · spenta", voce())
        b.pinch(); fermo()
        assertEquals(listOf("casa_a", "l1", "on"), b.azioni.last())
    }

    @Test fun `se la casa non cambia, dopo 3 secondi torna lo stato vero`() {
        apriSala()
        b.pinch(); b.avanti(1_500)
        assertEquals("Lume · spenta", voce())
        b.avanti(4_000)
        assertEquals("Lume · accesa", voce())
    }

    @Test fun `dopo un comando si rilegge subito e dopo un secondo`() {
        apriSala()
        val prima = b.letture.size
        b.pinch(); b.avanti(210)
        assertEquals(prima + 1, b.letture.size)
        b.avanti(1_050)
        assertEquals(prima + 2, b.letture.size)
    }

    @Test fun `incerto non si ritenta e lo dice`() {
        b.esitoAzione = { _, _ -> Esito.Incerto }
        apriSala()
        b.pinch(); fermo()
        assertEquals("Lume · accesa", voce())
        assertTrue(card().meta.startsWith(HomeMenuFlow.NON_SO))
        b.avanti(10_000)
        assertEquals(1, b.azioni.size)
        assertTrue(card().meta.startsWith("21,4°"))
    }

    @Test fun `errore del server e comando mai partito`() {
        b.esitoAzione = { _, _ -> Esito.Errore("non_disponibile", "Non risponde") }
        apriSala()
        b.pinch(); fermo()
        assertTrue(card().meta.startsWith("Non risponde"))
        assertEquals("Lume · accesa", voce())
        b.esitoAzione = { _, _ -> Esito.SenzaRete }
        b.avanti(1_000); b.pinch(); fermo()
        assertTrue(card().meta.startsWith("Senza rete"))
        b.avanti(20_000)
        assertEquals(2, b.azioni.size)
    }

    @Test fun `secondo pinch entro 700 ms o a comando in corso, ignorato`() {
        apriSala()
        b.pinch(); b.avanti(50); b.pinch(); b.avanti(600)
        b.pinch(); b.avanti(200)
        assertEquals(1, b.azioni.size)
        b.avanti(200); b.pinch(); fermo()
        assertEquals(2, b.azioni.size)
        b.reteMs = 2_000
        b.avanti(5_000)
        b.pinch(); b.avanti(1_000); b.pinch(); b.avanti(1_500)
        assertEquals(3, b.azioni.size)
    }

    @Test fun `le altre righe restano libere durante un comando`() {
        b.reteMs = 1_000
        f.open("test"); b.avanti(1_500)
        giu(); fermo(); b.pinch(); fermo(); b.pinch(); fermo(); b.pinch(); fermo()
        b.pinch(); giu(); b.avanti(300); b.pinch()
        b.avanti(3_000)
        assertEquals(listOf("l1", "l2"), b.azioni.map { it[1] })
    }

    @Test fun `non disponibile non si comanda`() {
        apriSala()
        giu(3); fermo()
        assertEquals("Neon · n.d.", voce())
        assertEquals(HomeCards.ICON_WARNING, card().itemIcons[card().focus])
        b.pinch(); fermo()
        assertTrue(b.azioni.isEmpty())
    }

    // ── protezione dalla scelta sbagliata ──

    @Test fun `lente indietro - il pinch sulla riga che agisce si ignora`() {
        apriSala()
        giu()                       // in memoria Faretti, sulla lente ancora Lume
        b.avanti(50); b.pinch(); fermo()
        assertTrue(b.azioni.isEmpty())
        assertTrue(b.log.any { "la lente era indietro" in it })
        b.pinch(); fermo()
        assertEquals("l2", b.azioni.single()[1])
    }

    @Test fun `cambia solo il META - il pinch vale`() {
        apriSala()
        val vista = card()
        val v = CaseFinte.vista(rev = "r2")
        b.aggiorna(v.copy(pagine = v.pagine + ("s.rossa" to v.pagine.getValue("s.rossa").copy(testata = "25,0°"))))
        b.lensMs = 5_000            // la card nuova non arriva
        b.avanti(2_500)
        assertTrue(b.slot!!.meta.startsWith("25,0°"))
        assertEquals(vista, b.lente)
        b.pinch(); fermo()
        assertEquals("l1", b.azioni.single()[1])
    }

    @Test fun `lo stato cambia mentre la lente mostra quello di prima - ignorato`() {
        apriSala()
        b.aggiorna(CaseFinte.vista(rev = "r2", lume = false))
        b.lensMs = 5_000
        b.avanti(2_500)
        b.pinch(); fermo()
        assertTrue(b.azioni.isEmpty())
    }

    @Test fun `aprire una pagina vale anche con la lente indietro, ed è quella vista`() {
        apri(); giu(); fermo()
        assertEquals("Stanze", voce())
        giu(); b.avanti(20); b.pinch(); fermo()
        assertEquals("Stanze", card().title)
    }

    @Test fun `touchpad - tocco e subito swipe vale per la riga di prima`() {
        apriSala()
        val m = f.mira(b.lente)     // arrivo del Select
        b.avanti(100); giu(); b.avanti(430)
        assertEquals("Faretti · spenta", voce())
        f.onSelect(m, "CAPTOUCH"); fermo()
        assertEquals(listOf("casa_a", "l1", "off"), b.azioni.single())
        // Se intanto si è tornati indietro il tocco non vale più
        b.avanti(2_000)
        val m2 = f.mira(b.lente)
        b.avanti(100); sinistra(); b.avanti(430)
        f.onSelect(m2, "CAPTOUCH"); fermo()
        assertEquals(1, b.azioni.size)
        assertEquals("Ala Nord", card().title)
    }

    @Test fun `le righe si armano 300 ms dopo la comparsa della pagina`() {
        apri(); giu(); fermo(); b.pinch(); fermo(); b.pinch(); fermo()
        b.pinch(); b.avanti(200)     // comparsa da 50 ms
        assertEquals("casa:s.rossa", card().tag)
        b.pinch(); b.avanti(200)
        assertTrue(b.azioni.isEmpty())
        b.avanti(100); b.pinch(); fermo()
        assertEquals(1, b.azioni.size)
    }

    @Test fun `card di altri sulla lente - il tocco non vale e al ritorno le righe si riarmano`() {
        apriSala()
        f.onShown(LensCard("Mappa", kind = LensCard.Kind.NAV), 100)
        f.onSelect(null, "NEURAL_BAND"); fermo()
        assertTrue(b.azioni.isEmpty())
        f.onShown(card(), 100)
        b.pinch(); fermo()
        assertTrue(b.azioni.isEmpty())
        b.pinch(); fermo()
        assertEquals(1, b.azioni.size)
    }

    // ── conferma ──

    private fun chiedi(ttl: Int = 30) {
        b.esitoAzione = { _, _ -> Esito.Conferma("k1", "Avviare Scenario 1?", ttl) }
        apri(); giu(2); fermo(); b.pinch(); fermo(); b.pinch(); fermo()
        assertEquals("casa:conf:k1", card().tag)
        assertEquals("Casa A", card().body)
    }

    @Test fun `conferma sì - inviato, e la lista si riarma dopo un secondo`() {
        chiedi()
        assertTrue(f.confirming())
        b.pinch(); fermo()           // 350 ms dalla comparsa: troppo presto
        assertTrue(b.conferme.isEmpty())
        b.pinch(); fermo()
        assertEquals(listOf("k1" to true), b.conferme)
        assertEquals("casa:scenari", card().tag)
        assertEquals(HomeMenuFlow.INVIATO, card().meta)
        assertEquals(1, b.echi)
        b.pinch(); fermo()
        assertEquals(1, b.azioni.size)
        b.avanti(600); b.pinch(); fermo()
        assertEquals(2, b.azioni.size)
    }

    @Test fun `conferma no - sinistra e pinch, su e giù, doppio tocco`() {
        chiedi(); fermo()
        sinistra(); fermo()
        assertEquals(ConfirmFocus.CANCEL, card().focus)
        b.pinch(); fermo()
        assertEquals(listOf("k1" to false), b.conferme)
        assertEquals(HomeMenuFlow.ANNULLATO, card().meta)
        b.avanti(2_000); b.pinch(); b.avanti(1_500)
        giu(); giu(); destra(); fermo()
        assertEquals(ConfirmFocus.CONFIRM, card().focus)
        f.onDoubleTap(); fermo()
        assertEquals(listOf("k1" to false, "k1" to false), b.conferme)
    }

    @Test fun `fuoco già su Annulla ma lente ancora su Conferma - non conferma`() {
        chiedi(); fermo()
        sinistra(); b.avanti(20); b.pinch(); fermo()
        assertTrue(b.conferme.isEmpty())
        assertTrue(f.confirming())
    }

    @Test fun `conferma scaduta e chiusura con la conferma aperta mandano no`() {
        chiedi()
        b.avanti(25_000)
        assertEquals(listOf("k1" to false), b.conferme)
        assertEquals("casa:scenari", card().tag)
        b.avanti(1_500); b.pinch(); fermo()
        assertTrue(f.confirming())
        f.onWearerClose(); fermo()
        assertEquals(2, b.conferme.size)
        assertFalse(b.conferme.last().second)
        // Riaprendo si torna alla pagina, mai alla conferma
        apri()
        assertEquals("casa:scenari", card().tag)
        assertFalse(f.confirming())
    }

    @Test fun `conferma arrivata a menu chiuso - no e niente card`() {
        b.esitoAzione = { _, _ -> Esito.Conferma("k9", "Avviare?", 30) }
        apri(); giu(2); fermo(); b.pinch(); fermo()
        b.pinch(); f.close("test"); fermo()
        assertEquals(listOf("k9" to false), b.conferme)
        assertNull(b.slot)
    }

    @Test fun `conferma rifiutata dal server`() {
        b.esitoConferma = { Esito.Errore("scaduta", "Conferma scaduta") }
        chiedi(); fermo(); b.pinch(); fermo()
        assertEquals("Conferma scaduta", card().meta)
    }

    @Test fun `porta - apre se chiusa, chiude se aperta, niente se si muove`() {
        fun op(stato: String): String? {
            val x = BancoCasa()
            x.aggiorna(CaseFinte.vista(porta = stato))
            x.flow.open("test"); x.avanti(500)
            repeat(3) { x.flow.onNav(Direction.DOWN) }; x.avanti(500)
            x.pinch(); x.avanti(500); x.pinch(); x.avanti(500)
            return x.azioni.firstOrNull()?.get(2)
        }
        assertEquals("apri", op("chiusa"))
        assertEquals("chiudi", op("aperta"))
        assertNull(op("si apre"))
        assertNull(op("n.d."))
    }

    // ── Accese ──

    @Test fun `accese congelate all'ingresso, rifatte rientrando`() {
        apri(); b.pinch(); fermo()
        assertEquals("Accese", card().title)
        assertEquals(listOf("Lume · Sala Rossa", "Piantana · Sala Rossa"), card().items)
        b.pinch(); b.avanti(200)
        b.aggiorna(CaseFinte.vista(rev = "r2", lume = false))
        b.avanti(3_000)
        assertEquals(listOf("Lume · spenta", "Piantana · Sala Rossa"), card().items)
        assertEquals(0, card().focus)
        b.pinch(); fermo()
        assertEquals("on", b.azioni.last()[2])
        b.avanti(5_000)
        sinistra(); fermo(); b.pinch(); fermo()
        assertEquals(listOf("Piantana · Sala Rossa"), card().items)
    }

    @Test fun `accese - i gruppi non contano due volte`() {
        val v = CaseFinte.vista()
        b.aggiorna(v.copy(righe = v.righe + ("g1" to CaseFinte.tog("Tutte fuori", "", true).copy(stato = "4 accese"))))
        apri()
        assertEquals("Accese · 2", voce())
    }

    @Test fun `accese vuota`() {
        val v = CaseFinte.vista(lume = false)
        b.aggiorna(v.copy(righe = v.righe + ("l5" to CaseFinte.tog("Piantana", "Sala Rossa", false))))
        apri()
        assertEquals("Accese · nessuna", voce())
        b.pinch(); fermo()
        assertEquals("Tutto spento", card().meta)
        assertEquals("Indietro", voce())
    }

    // ── due case, memoria ──

    @Test fun `altra casa - titolo con il nome, e ritorno`() {
        apri(); giu(5); fermo()
        assertEquals("Casa B", voce())
        b.pinch(); fermo()
        assertEquals("Casa B", card().title)
        assertEquals("casa_b" to null, b.letture.last { it.first == "casa_b" && it.second == null })
        giu(); fermo(); b.pinch(); fermo()
        assertEquals("Casa B · Stanze", card().title)
        sinistra(); su(); su(); fermo()
        giu(); giu(); fermo()
        repeat(4) { giu() }; fermo()
        assertEquals("Casa A", voce())
        b.pinch(); fermo()
        assertEquals("Casa A", card().title)
    }

    @Test fun `memoria di cinque minuti`() {
        apriSala(); giu(); fermo(); f.close("test")
        b.avanti(HomeMenuFlow.MEMORIA_MS - 5_000)
        f.open("test")
        // Subito la vista di prima, ma non comandabile finché non arriva quella nuova
        b.avanti(20)
        assertEquals("casa:s.rossa", b.slot?.tag)
        fermo()
        assertEquals("Faretti · spenta", voce())
        assertEquals("casa_a" to null, b.letture.last())
        f.close("test")
        b.avanti(HomeMenuFlow.MEMORIA_MS + 1_000)
        apri()
        assertEquals("casa:radice", card().tag)
        assertEquals(null to null, b.letture.last())
    }

    @Test fun `chiusura voluta - si riparte dalla radice della casa predefinita`() {
        fun nellAltra() { apri(); su(); su(); fermo(); b.pinch(); fermo(); assertEquals("Casa B", card().title) }
        nellAltra()
        su(); fermo(); b.pinch(); fermo()                          // tasto Chiudi
        apri(); assertEquals("Casa A", card().title)
        assertEquals(null to null, b.letture.last { it.second == null })
        f.close("test"); b.avanti(400_000)
        nellAltra()
        sinistra(); b.avanti(1_000); b.pinch(); fermo()             // "Chiudere Casa?"
        assertFalse(f.active())
        apri(); assertEquals("Casa A", card().title)
        f.close("test"); b.avanti(400_000)
        nellAltra()
        f.onWearerClose(); fermo()                                  // medio: riprende
        apri(); assertEquals("Casa B", card().title)
    }

    @Test fun `posizione cambiata - la memoria non vale, si parte dalla casa nuova`() {
        apriSala(); f.onWearerClose(); fermo()
        b.viste["casa_a"] = CaseFinte.vista(rev = "r7", qui = "casa_b")
        b.viste["casa_b"] = CaseFinte.vista("casa_b", rev = "r8", qui = "casa_b")
        apri(); fermo()
        assertEquals("casa:radice", card().tag)
        assertEquals("Casa B", card().title)
        assertEquals("Casa A", card().run { su(); su(); fermo(); voce() })
        // Riaprendo senza altri spostamenti la memoria vale di nuovo
        b.pinch(); fermo()
        assertEquals("Casa A", card().title)
        f.onWearerClose(); fermo(); apri()
        assertEquals("Casa A", card().title)
    }

    @Test fun `posizione cambiata a menu aperto - si resta dove si è`() {
        apriSala()
        b.aggiorna(CaseFinte.vista(rev = "r7", qui = "casa_b"))
        b.avanti(2_500)
        assertEquals("casa:s.rossa", card().tag)
        assertEquals("Casa A · Sala Rossa", card().title)
        // e alla riapertura si va in quella nuova
        b.viste["casa_b"] = CaseFinte.vista("casa_b", rev = "r8", qui = "casa_b")
        f.onWearerClose(); fermo(); apri(); fermo()
        assertEquals("Casa B", card().title)
    }

    @Test fun `server che non dice la casa predefinita - come prima`() {
        b.viste["casa_a"] = CaseFinte.vista(qui = ""); b.viste["casa_b"] = CaseFinte.vista("casa_b", qui = "")
        apriSala(); f.onWearerClose(); fermo(); apri()
        assertEquals("casa:s.rossa", card().tag)
    }

    @Test fun `casa predefinita spenta - dall'errore si passa all'altra`() {
        b.risposta = { casa, _ ->
            if (casa == "casa_b") Vista.Ok(CaseFinte.vista("casa_b"))
            else Vista.Errore("ha_offline", "Casa non raggiungibile", CaseFinte.case, "casa_a")
        }
        apri()
        assertEquals("casa:errore", card().tag)
        assertEquals("Casa A", card().title)
        assertEquals(listOf("Riprova", "Casa B"), card().items)
        giu(); fermo(); b.pinch(); fermo()
        assertEquals("casa:radice", card().tag)
        assertEquals("Casa B", card().title)
        // Senza elenco nell'errore valgono le case dell'ultima vista
        b.risposta = { casa, _ -> if (casa == "casa_b") Vista.Ok(CaseFinte.vista("casa_b")) else Vista.Errore("ha_offline", "Casa non raggiungibile") }
        su(); su(); fermo(); b.pinch(); fermo()
        assertEquals(listOf("Riprova", "Casa B"), card().items)
        su(); fermo(); assertEquals("Chiudi", voce())
    }

    @Test fun `errore - l'elenco delle case cambia e il fuoco non passa da una casa a Chiudi`() {
        val con = Vista.Errore("ha_offline", "Casa non raggiungibile", CaseFinte.case, "casa_a")
        b.risposta = { _, _ -> con }
        apri(); giu(); fermo()
        assertEquals("Casa B", voce())
        b.risposta = { _, _ -> Vista.SenzaRete }
        b.avanti(5_000)
        assertEquals(HomeMenuFlow.SENZA_RETE, card().meta)
        assertEquals("Casa B", voce())
        // All'inverso: su Chiudi, arriva l'elenco
        val altro = BancoCasa()
        altro.risposta = { _, _ -> Vista.SenzaRete }
        altro.flow.open("test"); altro.avanti(5_000)
        altro.flow.onNav(Direction.UP); altro.avanti(500)
        altro.risposta = { _, _ -> con }
        altro.avanti(3_000)
        assertEquals(listOf("Riprova", "Casa B"), altro.lente!!.items)
        assertEquals("tasto in fondo", 2, altro.lente!!.focus)
    }

    // ── icone ──

    @Test fun `icone - dalla mdi, dal ripiego, e quelle di stato vincono`() {
        val v = CaseFinte.vista(faretti = true)
        b.aggiorna(v.copy(
            home = v.home + "preferiti",
            pagine = v.pagine + ("s.rossa" to v.pagine.getValue("s.rossa").copy(icona = "sofa")) +
                ("preferiti" to HomeVista.Pagina("Preferiti", emptyList(), listOf("s1", "s2", "p1"), "", "")) +
                ("varchi" to HomeVista.Pagina("Varchi", emptyList(), listOf("p1", "s2"), "", "", "car")),
            righe = v.righe + ("l1" to v.righe.getValue("l1").copy(icona = "pine-tree")) +
                ("l3" to v.righe.getValue("l3").copy(icona = "mai-vista")) +
                ("l4" to v.righe.getValue("l4").copy(icona = "bed")) +
                ("s1" to v.righe.getValue("s1").copy(icona = "weather-sunny")) +
                ("s2" to v.righe.getValue("s1").copy(titolo = "Cancello finto", icona = "car")) +
                ("p1" to v.righe.getValue("p1").copy(icona = "car", stato = "aperta")),
        ))
        apri()
        assertEquals(listOf("LIGHT_BULB", "NINE_SQUARES_GRID", "PALETTE", "PADLOCK_CLOSED"), card().itemIcons)
        giu(5); fermo(); b.pinch(); fermo()
        assertEquals("STAR", card().iconKey)
        // Un varco ha il lucchetto anche fra i preferiti
        assertEquals(listOf("CIRCLE_8_RAYS_LARGE", "PADLOCK_CLOSED", "PADLOCK_OPEN"), card().itemIcons)
        sinistra(); su(); su(); su(); su(); fermo()
        assertEquals("Stanze", voce())
        b.pinch(); fermo(); b.pinch(); fermo()
        assertEquals(listOf("COFFEE_CUP"), card().itemIcons)
        b.pinch(); fermo()
        assertEquals("COFFEE_CUP", card().iconKey)
        assertEquals(listOf("TREE", "LIGHT_BULB", "LIGHT_BULB", HomeCards.ICON_WARNING), card().itemIcons)
        assertEquals(listOf(false, false, true, false), card().itemOff)
        // Spenta: stessa icona, cambia solo il bordo; in corso l'orologio
        b.pinch()
        assertEquals(HomeCards.ICON_BUSY, b.slot!!.itemIcons.first())
        b.avanti(400)
        assertEquals("TREE", b.slot!!.itemIcons.first())
        assertTrue(b.slot!!.itemOff.first())
    }

    @Test fun `righe ferme finché non arriva la vista nuova`() {
        apriSala(); f.close("test"); b.avanti(1_000)
        b.reteMs = 3_000
        f.open("test"); b.avanti(600)
        b.pinch(); b.avanti(100)
        assertTrue(b.azioni.isEmpty())
        assertTrue(b.log.any { "stato non aggiornato" in it })
    }

    // ── letture, errori, tempo ──

    @Test fun `una lettura ogni due secondi con rev, nessuna a menu chiuso`() {
        apri()
        b.avanti(20_000)
        val n = b.letture.size
        assertTrue("letture=$n", n in 9..11)
        assertEquals("casa_a" to "r1", b.letture.last())
        val card = b.pubblicate.size
        b.avanti(4_000)
        assertEquals("nessuna card se non cambia niente", card, b.pubblicate.size)
        f.close("test"); fermo()
        val m = b.letture.size
        b.avanti(60_000)
        assertEquals(m, b.letture.size)
    }

    @Test fun `mai due letture insieme`() {
        var inCorso = 0; var massimo = 0
        val lento = BancoCasa(reteMs = 0)
        lento.risposta = { _, _ -> Vista.Ok(CaseFinte.vista()) }
        val env = object : HomeMenuFlow.Env by lento {
            override fun io(block: () -> Unit) {
                inCorso++; massimo = maxOf(massimo, inCorso)
                lento.schedule(3_000) { block(); inCorso-- }
            }
        }
        HomeMenuFlow(env).open("test")
        lento.avanti(30_000)
        assertEquals(1, massimo)
    }

    @Test fun `senza rete - due letture fallite, righe ferme, poi riparte da solo`() {
        apriSala()
        b.risposta = { _, _ -> Vista.SenzaRete }
        b.avanti(2_100)
        assertTrue(card().meta.startsWith("21,4°"))
        b.avanti(2_500)
        assertTrue(card().meta.startsWith("Senza rete"))
        b.pinch(); fermo()
        assertTrue(b.azioni.isEmpty())
        b.risposta = { _, _ -> Vista.Ok(CaseFinte.vista(rev = "r9")) }
        b.avanti(2_500)
        assertTrue(card().meta.startsWith("21,4°"))
        b.pinch(); fermo()
        // Il pinch di prima è perso, non in coda
        assertEquals(1, b.azioni.size)
    }

    @Test fun `errore senza vista - Riprova e Chiudi`() {
        b.risposta = { _, _ -> Vista.Errore("assente", "Casa non ancora attiva su Jarvis") }
        apri()
        assertEquals("casa:errore", card().tag)
        assertEquals("Casa non ancora attiva su Jarvis", card().meta)
        assertEquals("Riprova", voce())
        giu(); fermo(); assertEquals("Chiudi", voce())
        destra(); assertTrue(f.active())
        su(); fermo()
        b.risposta = { _, _ -> Vista.Ok(CaseFinte.vista()) }
        b.pinch(); fermo()
        assertEquals("casa:radice", card().tag)
        f.close("test"); b.avanti(400_000)
        b.risposta = { _, _ -> Vista.SenzaRete }
        apri(); giu(); fermo(); b.pinch()
        assertFalse(f.active())
    }

    @Test fun `casa offline - ultimi stati e nessun comando`() {
        val v = CaseFinte.vista(online = false)
        b.aggiorna(v.copy(righe = v.righe.mapValues { it.value.copy(ok = false) }))
        apri()
        assertEquals("Casa A · offline", card().title)
        giu(); fermo(); b.pinch(); fermo(); b.pinch(); fermo(); b.pinch(); fermo()
        assertEquals("Lume · accesa", voce())
        assertTrue(card().meta.startsWith("offline"))
        b.pinch(); fermo()
        assertTrue(b.azioni.isEmpty())
    }

    @Test fun `riga e pagina sparite - fuoco vicino e pagina sopra`() {
        apriSala(); giu(4); fermo()
        assertEquals("Piantana · accesa", voce())
        val v = CaseFinte.vista(rev = "r2")
        val corta = v.pagine.getValue("s.rossa").copy(righe = listOf("l1", "l2"))
        b.aggiorna(v.copy(pagine = v.pagine + ("s.rossa" to corta)))
        b.avanti(2_500)
        assertEquals("casa:s.rossa", card().tag)
        assertEquals(2, card().items.size)
        b.aggiorna(v.copy(rev = "r3", pagine = v.pagine - "s.rossa" + ("z.nord" to v.pagine.getValue("z.nord").copy(pagine = emptyList()))))
        b.avanti(2_500)
        assertEquals("casa:z.nord", card().tag)
    }

    @Test fun `si chiude dopo 60 secondi fermo, non se coperto dalla manovra`() {
        apri()
        b.avanti(59_000); assertTrue(f.active())
        giu()
        b.avanti(59_000); assertTrue(f.active())
        f.holdTtl(20_000)
        b.avanti(10_000); assertTrue(f.active())
        b.avanti(12_000); assertFalse(f.active())
        assertNull(b.slot)
    }

    @Test fun `la conferma coperta dura di più, ma non oltre quella del server`() {
        chiedi(); f.holdTtl(20_000)
        b.avanti(26_000); assertTrue(f.confirming())
        b.avanti(4_000); assertFalse(f.confirming())
    }

    // ── senza i comandi degli occhiali, Casa di prova, log ──

    @Test fun `tasti nativi - prima il fuoco e poi l'azione`() {
        b.comandi = false
        apriSala()
        f.onItem(card(), 1); fermo()
        assertEquals("l2", b.azioni.single()[1])
        assertEquals("Faretti", voce().substringBefore(" ·"))
        f.onItem(card(), card().items.size); fermo()
        assertEquals("Ala Nord", card().title)
        f.close("test"); b.avanti(400_000)
        chiedi(); f.onConfirmButton(card(), true)
        assertTrue(b.conferme.isEmpty())
        fermo(); f.onConfirmButton(card(), true); fermo()
        assertEquals(listOf("k1" to true), b.conferme)
    }

    @Test fun `con la Casa di prova ogni titolo lo dice`() {
        b.finta = true
        chiediProva()
        assertTrue(b.pubblicate.filterNotNull().isNotEmpty())
        for (c in b.pubblicate.filterNotNull()) assertTrue(c.tag, "PROVA" in c.title || "PROVA" in c.body)
    }
    private fun chiediProva() {
        b.esitoAzione = { _, _ -> Esito.Conferma("k1", "Avviare Scenario 1?", 30) }
        apri(); giu(2); fermo(); b.pinch(); fermo(); b.pinch(); fermo()
        assertTrue(f.confirming())
    }

    @Test fun `cambio di fonte - dimentica posizione e viste`() {
        apriSala(); f.forget()
        assertFalse(f.active())
        apri()
        assertEquals("casa:radice", card().tag)
        assertEquals(null to null, b.letture.last())
    }

    @Test fun `nei log niente titoli, stanze né case`() {
        chiedi(); fermo(); b.pinch(); fermo(); sinistra(); fermo()
        su(); fermo(); sinistra(); b.avanti(1_000); b.pinch(); fermo()
        assertNotNull(b.log.firstOrNull { it.startsWith("card conferma") })
        val vietate = listOf("Casa A", "Casa B", "casa_a", "casa_b", "Sala", "rossa", "Ala", "nord", "Lume", "Scenario", "Stanze", "Serbatoio")
        for (l in b.log) for (v in vietate) assertFalse("$l contiene $v", v in l)
        assertTrue(b.log.last { !it.startsWith("card") }, b.log.last().startsWith("chiuso: conferma"))
    }

    // ── revisione ──

    @Test fun `alla chiusura l'eco precede lo slot vuoto`() {
        // Al contrario il pilota può vedere la card della live scaduta sotto il menu e chiudere la lente
        apri(); f.close("test")
        assertEquals(listOf("eco", "via"), b.eventi)
    }

    @Test fun `un'eccezione della fonte non lascia il menu in attesa`() {
        b.risposta = { _, _ -> error("rotta") }
        apri()
        assertEquals("casa:errore", card().tag)
        b.risposta = { _, _ -> Vista.Ok(CaseFinte.vista()) }
        b.avanti(2_500)
        assertEquals("casa:radice", card().tag)
        giu(); fermo(); b.pinch(); fermo(); b.pinch(); fermo(); b.pinch(); fermo()
        b.esitoAzione = { _, _ -> error("rotta") }
        b.pinch(); fermo()
        assertTrue(card().meta.startsWith(HomeMenuFlow.NON_SO))
        assertEquals("Lume · accesa", voce())
        assertEquals(1, b.azioni.size)
    }

    @Test fun `casa senza vista - riaprendo si torna a quella dove si trova Marco`() {
        apri()
        b.risposta = { casa, _ ->
            if (casa == "casa_b") Vista.Errore("ha_offline", "Casa non raggiungibile") else Vista.Ok(CaseFinte.vista())
        }
        su(); su(); fermo()
        assertEquals("Casa B", voce())
        b.pinch(); fermo()
        assertEquals("casa:errore", card().tag)
        sinistra(); fermo()
        assertFalse(f.active())
        apri()
        assertEquals("casa:radice", card().tag)
        assertEquals("Casa A", card().title)
    }

    @Test fun `accese resta congelata anche dopo un errore passeggero`() {
        apri(); b.pinch(); fermo()
        b.pinch(); b.avanti(200)
        b.aggiorna(CaseFinte.vista(rev = "r2", lume = false))
        b.avanti(5_000)
        assertEquals("Lume · spenta", voce())
        val buona = b.risposta
        b.risposta = { _, _ -> Vista.Errore("ha_offline", "Casa non raggiungibile") }
        b.avanti(2_500)
        b.risposta = buona
        b.avanti(2_500)
        assertEquals(listOf("Lume · spenta", "Piantana · Sala Rossa"), card().items)
        assertEquals("Lume · spenta", voce())
    }
}
