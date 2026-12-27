package com.jarvis.voice.mobile.glasses.home

import com.jarvis.voice.glasses.ConfirmFocus
import com.jarvis.voice.glasses.GlassesInput.Direction
import com.jarvis.voice.glasses.HomeCards
import com.jarvis.voice.glasses.HomeFocus
import com.jarvis.voice.glasses.HomeIcons
import com.jarvis.voice.glasses.LensCard
import com.jarvis.voice.mobile.glasses.home.HomeSource.Esito
import com.jarvis.voice.mobile.glasses.home.HomeSource.Vista
import com.jarvis.voice.mobile.glasses.home.HomeVista.Tipo

/**
 * Menu Casa sulla lente (DESIGN-casa-occhiali.md, 6.2, 6.4, 7 e 10). Macchina a stati pura: gesti e
 * risposte della casa entrano, card escono da [Env.publish]. Gli stati li scrive il server, le
 * conferme le chiede il server: qui solo navigazione, fuoco e protezione dalla scelta sbagliata.
 *
 * Il rischio più serio è agire sulla riga sbagliata (fuoco già sulla riga dopo, lente ancora su
 * quella prima): per questo un tocco si valuta con [mira] sulla card che era davvero sulla lente
 * quando è arrivato, e non quando si riconosce.
 */
class HomeMenuFlow(private val env: Env) {

    interface Env {
        fun now(): Long
        fun newId(): String
        /** Rete, mai sul thread dei gesti. */
        fun io(block: () -> Unit)
        fun schedule(delayMs: Long, block: () -> Unit)
        /** Il server oppure la Casa di prova; si rilegge a ogni apertura. */
        fun source(): HomeSource
        /** Casa di prova: ogni titolo lo dice. */
        fun prova(): Boolean
        /** Slot della lente, null = via. */
        fun publish(card: LensCard?)
        /** Chiusura o risposta a una conferma: un secondo pinch subito dopo è l'eco di questo gesto. */
        fun echo()
        fun controls(): Boolean
        /** Vero alle prime aperture (le conta chi risponde): suggerimento sui gesti alla radice. */
        fun hint(): Boolean
        /** Mai titoli né case, solo tipi, id e tempi. */
        fun log(line: String)
    }

    private enum class Stato { CHIUSO, CARICO, PAGINA, CONFERMA, ERRORE }

    /** Un posto nella pila: [voce] = id della voce col fuoco ([FONDO] = tasto in fondo, null = la prima). */
    private class Posto(val pagina: String) {
        var voce: String? = null
        var indice = 0
        var prima = 0
        /** Solo "Accese": righe congelate all'ingresso, così il fuoco non salta quando se ne spegne una. */
        var congelate: List<String>? = null
    }

    /** Voce disegnata: [id] stabile, [op] = cosa fa il pinch adesso (vuota = niente). */
    private class Voce(val id: String, val op: String, val etichetta: String, val icona: String, val spenta: Boolean = false) {
        val chiave: String get() = "$id|$op"
        val agisce: Boolean get() = op.isNotEmpty() && op != APRI_PAGINA && op != CAMBIA_CASA
    }

    /** Domanda aperta: del server, oppure "Chiudere Casa?" ([chiude]), che il server non conosce. */
    private class Conferma(val id: String, val testo: String, val riga: String, val op: String, val limite: Long) {
        val chiude: Boolean get() = id == CHIUSURA
        var fuoco = ConfirmFocus.INITIAL
        var vistaA = 0L
        var scade = 0L
    }

    /** Stato chiesto da un comando accettato: vale più di una lettura ancora vecchia fino a [fino]. */
    private class Atteso(val accesa: Boolean, val fino: Long)

    /**
     * Un tocco fissato all'arrivo (6.4): cosa c'era sulla lente e, se non vale, perché ([no]). Il
     * tocco del touchpad si riconosce dopo 530 ms: se intanto arriva uno swipe vale la riga di prima.
     */
    class Mira internal constructor(
        internal val stato: Any, internal val pagina: String, internal val chiave: String,
        internal val fondo: Boolean, internal val at: Long, internal val no: String?,
    )

    private val lock = Any()
    private var stato = Stato.CHIUSO
    /** Cresce a ogni apertura, chiusura e cambio di casa: le risposte di prima non contano più. */
    private var giro = 0
    private var fonte: HomeSource? = null

    private var casa: String? = null
    /** Casa dove si trova Marco: quella che il server sceglie da solo. */
    private var casaQui: String? = null
    /** [casaQui] alla prima risposta dell'ultima apertura: se riaprendo è un'altra, la memoria non vale. */
    private var quiAperta: String? = null
    /** Si aspetta la prima risposta dopo un'apertura. */
    private var appenaAperto = false
    private var ripreso = false
    private var pila = mutableListOf(Posto(RADICE))
    private val viste = HashMap<String, Pair<HomeVista, Long>>()
    private var vista: HomeVista? = null
    /** Almeno una lettura riuscita da quando il menu è su questa casa: prima le righe non agiscono. */
    private var fresca = false
    /** La vista mostrata è quella di prima dell'ingresso: con la nuova l'elenco delle accese si rifà. */
    private var vecchia = false
    private var fallite = 0
    /** Perché adesso non si comanda niente ("Senza rete", l'errore del server); null = tutto bene. */
    private var guasto: String? = null
    private var suggerisci = false

    private var inLettura = false
    private var rileggi = false
    private var sveglia = 0

    /** Riga -> operazione in corso. */
    private val inCorso = HashMap<String, String>()
    private val attesi = HashMap<String, Atteso>()
    private val ultimoTocco = HashMap<String, Long>()
    private var conferma: Conferma? = null
    private var messaggio = ""
    private var messaggioFino = 0L

    private var fuocoErrore = 0
    private var testoErrore = ""
    /** Case conosciute quando la vista è un errore. */
    private var caseErrore = emptyList<HomeVista.Casa>()
    private var pubblicata: LensCard? = null
    /** Pagina davvero sulla lente e da quando: le righe che agiscono si armano dopo [ARMO_MS]. */
    private var paginaVista: String? = null
    private var paginaVistaA = 0L
    private var riarmoA = 0L

    private var scadenza = 0L
    private var chiusoA = 0L
    private var apertoA = 0L
    private var gestoA = 0L
    private var ignorati = 0
    private var lettureA = 0L

    fun active(): Boolean = synchronized(lock) { stato != Stato.CHIUSO }

    /** Una conferma del menu è aperta (finestra larga del doppio tocco). */
    fun confirming(): Boolean = synchronized(lock) { stato == Stato.CONFERMA }

    /** [lensOn] = c'è già una card sulla lente: il "Leggo la casa…" aspetta, per non farla lampeggiare. */
    fun open(via: String, lensOn: Boolean = true) = synchronized(lock) {
        tocca()
        if (stato != Stato.CHIUSO) {
            env.log("già aperto (via $via)")
            return@synchronized
        }
        val now = env.now()
        nuovoGiro()
        fonte = env.source()
        ignorati = 0
        apertoA = now
        gestoA = now
        ripreso = chiusoA > 0 && now - chiusoA < MEMORIA_MS && casa != null
        if (!ripreso) {
            casa = null
            pila = mutableListOf(Posto(RADICE))
        }
        appenaAperto = true
        suggerisci = env.hint()
        env.log("aperto via $via${if (ripreso) ", riprende da ${tipo(pila.last().pagina)}" else ""}")
        entra(if (lensOn) CARICO_MS else 0L)
        controlla(giro)
    }

    /**
     * Chiude il menu. La posizione resta in memoria per [MEMORIA_MS], una conferma aperta no. Dopo
     * una chiusura [voluta] (tasto Chiudi, "Chiudere Casa?") invece si riparte dalla casa predefinita.
     */
    fun close(perche: String, voluta: Boolean = false) = synchronized(lock) {
        if (stato == Stato.CHIUSO) return@synchronized
        conferma?.let { rispondi(it, false) }
        conferma = null
        stato = Stato.CHIUSO
        nuovoGiro()
        val now = env.now()
        // Una casa mai letta (spenta, senza rete) non si ricorda: riaprendo si sarebbe ancora lì
        chiusoA = if (voluta || vista == null) 0L else now
        pubblicata = null
        paginaVista = null
        pulisci()
        env.log("chiuso: $perche, aperto per ${(now - apertoA) / 1_000} s, pinch ignorati=$ignorati")
        // Prima l'eco: rinnova la card della live, che scaduta sotto il menu farebbe spegnere la lente
        env.echo()
        env.publish(null)
    }

    /** Dimentica tutto (cambio fra casa vera e Casa di prova). */
    fun forget() = synchronized(lock) {
        close("fonte cambiata")
        chiusoA = 0
        casa = null
        casaQui = null
        quiAperta = null
        vista = null
        viste.clear()
        caseErrore = emptyList()
        pila = mutableListOf(Posto(RADICE))
    }

    // ── gesti ──

    fun onNav(d: Direction): Boolean = synchronized(lock) {
        if (stato == Stato.CHIUSO) return@synchronized false
        gesto("swipe ${d.name.lowercase()}")
        when (stato) {
            Stato.PAGINA -> when (d) {
                Direction.UP, Direction.DOWN -> {
                    val voci = voci(pila.last())
                    fuoco(voci, HomeFocus.onNav(indice(voci), d, voci.size))
                    disegna()
                }
                Direction.LEFT -> indietro("sinistra")
                // Destra non agisce mai: è il gesto simmetrico all'indietro e si fa anche per sbaglio
                Direction.RIGHT -> voci(pila.last()).let { it.getOrNull(indice(it)) }?.takeIf { !it.agisce }?.let { apri(it.chiave) }
            }
            Stato.CONFERMA -> conferma?.let {
                it.fuoco = ConfirmFocus.onNav(it.fuoco, d)
                disegna()
            }
            Stato.ERRORE -> when (d) {
                Direction.UP, Direction.DOWN -> { fuocoErrore = HomeFocus.onNav(fuocoErrore, d, 1 + altreCase().size); disegna() }
                Direction.LEFT -> close("sinistra")
                Direction.RIGHT -> {}
            }
            else -> if (d == Direction.LEFT) close("sinistra")
        }
        true
    }

    /** Fissa il bersaglio di un tocco sulla card [sullaLente], quella davvero inviata, adesso. */
    fun mira(sullaLente: LensCard?): Mira = synchronized(lock) { miraDa(sullaLente) }

    fun onSelect(sullaLente: LensCard?, via: String): Boolean = onSelect(mira(sullaLente), via)

    /** Tocco singolo riconosciuto. false = il menu è chiuso, il tocco non è suo. */
    fun onSelect(m: Mira, via: String): Boolean = synchronized(lock) {
        if (stato == Stato.CHIUSO) return@synchronized false
        gesto("tocco ($via)")
        val no = when {
            m.no != null -> m.no
            m.stato != stato || m.pagina != paginaOra() -> "nel frattempo la schermata è cambiata"
            else -> esegui(m)
        }
        if (no != null) {
            ignorati++
            env.log("tocco ignorato: $no (${tipo(paginaOra())})")
        }
        true
    }

    /** Doppio tocco sul touchpad: come lo swipe a sinistra, e nella conferma vale "no". */
    fun onDoubleTap(): Boolean = synchronized(lock) {
        if (stato == Stato.CHIUSO) return@synchronized false
        gesto("doppio tocco")
        val c = conferma
        if (stato == Stato.CONFERMA && c != null) risolvi(c, false, "doppio tocco") else indietro("doppio tocco")
        true
    }

    /**
     * onClick di una riga ([index]) o del tasto in fondo (`items.size`): arriva solo senza i comandi
     * degli occhiali. Il fuoco nativo può essere altrove, quindi prima lo si porta lì.
     */
    fun onItem(card: LensCard, index: Int) = synchronized(lock) {
        if (stato == Stato.CHIUSO) return@synchronized
        if (stato == Stato.PAGINA && HomeCards.tag(paginaOra()) == card.tag) {
            val voci = voci(pila.last())
            val id = card.itemKeys.getOrNull(index)?.substringBeforeLast('|')
            val i = if (index >= card.items.size) voci.size else voci.indexOfFirst { it.id == id }
            if (i >= 0) { fuoco(voci, i); disegna() }
        } else if (stato == Stato.ERRORE) fuocoErrore = index.coerceIn(0, 1 + altreCase().size)
        onSelect(miraDa(card.copy(focus = index)), "tasto")
    }

    /** onClick di Annulla o Conferma, solo senza i comandi degli occhiali. */
    fun onConfirmButton(card: LensCard, si: Boolean) = synchronized(lock) {
        val c = conferma ?: return@synchronized
        if (card.tag != HomeCards.confirmTag(c.id)) return@synchronized
        c.fuoco = if (si) ConfirmFocus.CONFIRM else ConfirmFocus.CANCEL
        onSelect(miraDa(card.copy(focus = c.fuoco)), "tasto")
    }

    /** [card] è appena arrivata sulla lente (di chiunque sia: se non è del menu, il menu è coperto). */
    fun onShown(card: LensCard, sendMs: Long) = synchronized(lock) {
        if (stato == Stato.CHIUSO) return@synchronized
        val now = env.now()
        if (!HomeCards.isHome(card)) {
            onHidden()
            return@synchronized
        }
        if (card.tag != paginaVista) {
            paginaVista = card.tag
            paginaVistaA = now
        }
        conferma?.takeIf { it.vistaA == 0L && HomeCards.confirmTag(it.id) == card.tag }?.vistaA = now
        env.log("card ${tipo(paginaDi(card))} fuoco=${card.focus + 1}/${card.items.size + 1} inviata in $sendMs ms, ${now - gestoA} ms dall'ultimo gesto")
    }

    /** Il menu non è più sulla lente: al ritorno le righe si riarmano e la conferma riconta gli 800 ms. */
    fun onHidden() = synchronized(lock) {
        paginaVista = null
        conferma?.vistaA = 0L
    }

    /** Sessione chiusa da chi indossa gli occhiali (medio): si chiude solo il menu. */
    fun onWearerClose(): Boolean = synchronized(lock) {
        if (stato == Stato.CHIUSO) return@synchronized false
        close("medio")
        true
    }

    /** Coperto dalla manovra per altri [ms]: il tempo di chi non può vedere non conta. */
    fun holdTtl(ms: Long) = synchronized(lock) {
        scadenza += ms
        // La conferma vale 30 s sul server: oltre non serve tenerla
        conferma?.let { it.scade = minOf(it.scade + ms, it.limite) }
        Unit
    }

    // ── tocco ──

    private fun miraDa(card: LensCard?): Mira {
        val now = env.now()
        fun m(chiave: String = "", fondo: Boolean = false, no: String? = null) = Mira(stato, paginaOra(), chiave, fondo, now, no)
        if (card == null || !HomeCards.isHome(card)) return m(no = "il menu non è sulla lente")
        val c = conferma
        if (stato == Stato.CONFERMA && c != null) {
            return when {
                card.tag != HomeCards.tag(paginaOra()) -> m(no = "la conferma non è ancora sulla lente")
                !ConfirmFocus.acceptsSingleTap(true, c.vistaA, now) -> m(no = "conferma appena comparsa")
                else -> m(chiave = if (ConfirmFocus.onSelect(card.focus)) SI else NO)
            }
        }
        if (card.tag != HomeCards.tag(paginaOra())) return m(no = "sulla lente c'è ancora la pagina di prima")
        if (card.focus >= card.items.size) {
            // Secondo pinch su Annulla di "Chiudere Casa?" col fuoco rimasto su Chiudi
            return m(fondo = true, no = if (stato == Stato.PAGINA && pila.size == 1 && now < riarmoA) "eco della conferma" else null)
        }
        val chiave = card.itemKeys.getOrNull(card.focus).orEmpty()
        if (stato != Stato.PAGINA) return m(chiave)
        val op = chiave.substringAfterLast('|')
        if (op == APRI_PAGINA || op == CAMBIA_CASA) return m(chiave)
        val voci = voci(pila.last())
        return m(
            chiave,
            no = when {
                op.isEmpty() -> "riga che non agisce"
                // Riga e operazione devono coincidere fra lente e memoria, il resto della card no
                voci.getOrNull(indice(voci))?.chiave != chiave -> "la lente era indietro"
                now - paginaVistaA < ARMO_MS -> "pagina appena comparsa"
                now < riarmoA -> "eco della conferma"
                else -> null
            },
        )
    }

    /** Fa quello che dice [m]; torna il motivo se non si può. */
    private fun esegui(m: Mira): String? {
        when (stato) {
            Stato.CONFERMA -> {
                val c = conferma ?: return "nessuna conferma"
                val si = m.chiave == SI
                // Il tasto visto e quello col fuoco devono coincidere: nel dubbio non si conferma
                if (si != ConfirmFocus.onSelect(c.fuoco)) return "la lente era indietro"
                risolvi(c, si, "tocco")
            }
            Stato.ERRORE -> when {
                m.fondo -> close("tasto", voluta = true)
                m.chiave.endsWith("|$CAMBIA_CASA") -> apri(m.chiave)
                else -> {
                    env.log("riprova")
                    entra(CARICO_MS)
                }
            }
            Stato.CARICO -> if (m.fondo) close("tasto", voluta = true)
            Stato.PAGINA -> {
                if (m.fondo) {
                    // "Chiudi" alla radice è già esplicito: niente domanda
                    if (pila.size <= 1) close("tasto", voluta = true) else indietro("tasto")
                    return null
                }
                val op = m.chiave.substringAfterLast('|')
                if (op == APRI_PAGINA || op == CAMBIA_CASA) { apri(m.chiave); return null }
                val riga = m.chiave.substringBeforeLast('|')
                val prima = ultimoTocco[riga]
                if (prima != null && m.at - prima < DOPPIO_MS) return "secondo tocco sulla stessa riga"
                if (riga in inCorso) return "comando in corso"
                if (!fresca || guasto != null || vista?.online != true) return "stato non aggiornato"
                ultimoTocco[riga] = m.at
                comanda(riga, op)
            }
            Stato.CHIUSO -> {}
        }
        return null
    }

    private fun apri(chiave: String) {
        val id = chiave.substringBeforeLast('|')
        when (chiave.substringAfterLast('|')) {
            APRI_PAGINA -> {
                if (id != HomeVista.ACCESE && vista?.pagine?.containsKey(id) != true) return
                pila.last().voce = id
                pila.add(Posto(id).also { if (id == HomeVista.ACCESE) congela(it) })
                env.log("apre ${tipo(id)}")
                disegna()
            }
            CAMBIA_CASA -> {
                if (id == casa) return
                env.log("cambia casa")
                vai(id)
            }
        }
    }

    /** Alla radice di un'altra casa. */
    private fun vai(id: String) {
        nuovoGiro()
        appenaAperto = false
        conferma = null
        casa = id
        pila = mutableListOf(Posto(RADICE))
        pulisci()
        entra(CARICO_MS)
        controlla(giro)
    }

    /** Sinistra e doppio tocco: una pagina indietro; alla radice si chiede prima di chiudere. */
    private fun indietro(gesto: String) {
        if (stato != Stato.PAGINA) { close(gesto); return }
        if (pila.size > 1) pila.removeAt(pila.size - 1) else {
            env.log("chiede se chiudere ($gesto)")
            val c = Conferma(CHIUSURA, HomeCards.CLOSE_QUESTION, "", "", Long.MAX_VALUE)
            c.scade = env.now() + CHIUSURA_MS
            conferma = c
            stato = Stato.CONFERMA
            scadeConferma(giro, c)
        }
        disegna()
    }

    // ── comandi ──

    private fun comanda(riga: String, op: String) {
        val casa = casa ?: return
        val f = fonte ?: return
        val g = giro
        val gesto = env.newId()
        inCorso[riga] = op
        env.log("comando $op riga=$riga")
        disegna()
        val t0 = env.now()
        env.io {
            val e = sicuro(Esito.Incerto) { f.azione(gesto, casa, riga, op) }
            synchronized(lock) { esito(g, f, riga, op, e, env.now() - t0) }
        }
    }

    private fun esito(g: Int, f: HomeSource, riga: String, op: String, e: Esito, ms: Long) {
        env.log("esito $op riga=$riga: ${nome(e)} in $ms ms")
        if (g != giro) {
            // Menu chiuso o casa cambiata: una conferma arrivata tardi non si mostra mai
            if (e is Esito.Conferma) env.io { f.conferma(e.id, false) }
            return
        }
        inCorso.remove(riga)
        when (e) {
            is Esito.Conferma -> if (conferma?.chiude == true) {
                // Arrivata sopra "Chiudere Casa?": chi sta uscendo e ripete il pinch aprirebbe un varco
                env.io { f.conferma(e.id, false) }
                avvisa(ANNULLATO)
            } else {
                conferma?.let { rispondi(it, false) }
                val now = env.now()
                val ttl = e.ttlS.coerceAtLeast(1) * 1_000L
                val c = Conferma(e.id, e.testo, riga, op, now + (ttl - 1_000L).coerceAtLeast(1_000L))
                c.scade = minOf(now + CONFERMA_MS, c.limite)
                conferma = c
                stato = Stato.CONFERMA
                scadeConferma(g, c)
            }
            Esito.Fatto ->
                if (op == ON || op == OFF) attesi[riga] = Atteso(op == ON, env.now() + ATTESO_MS)
                else avvisa(INVIATO)
            Esito.Incerto -> avvisa(NON_SO)
            Esito.SenzaRete -> avvisa(SENZA_RETE)
            is Esito.Errore -> {
                avvisa(e.testo)
                if (e.codice == "casa") casa = null
            }
        }
        disegna()
        leggi()
        dopo(RILEGGI_MS) { leggi() }
    }

    private fun scadeConferma(g: Int, c: Conferma) {
        env.schedule((c.scade - env.now()).coerceAtLeast(0L)) {
            synchronized(lock) {
                if (g != giro || conferma !== c) return@synchronized
                if (env.now() < c.scade) scadeConferma(g, c) else risolvi(c, false, "scaduta")
            }
        }
    }

    /** Risposta alla conferma: si torna alla lista, che si riarma dopo [ConfirmFocus.ECHO_MS]. */
    private fun risolvi(c: Conferma, si: Boolean, come: String) {
        env.log("conferma ${if (si) "sì" else "no"} ($come) ${if (c.chiude) "chiusura" else "riga=${c.riga}"}")
        conferma = null
        stato = Stato.PAGINA
        riarmoA = env.now() + ConfirmFocus.ECHO_MS
        if (c.chiude && si) { close("conferma", voluta = true); return }
        env.echo()
        if (c.chiude) {
            // Si resta alla radice, dov'era
        } else if (si) {
            val g = giro
            val f = fonte ?: return
            val t0 = env.now()
            inCorso[c.riga] = c.op
            env.io {
                val e = sicuro(Esito.Incerto) { f.conferma(c.id, true) }
                // Una conferma non ne chiede un'altra
                synchronized(lock) { esito(g, f, c.riga, c.op, if (e is Esito.Conferma) Esito.Incerto else e, env.now() - t0) }
            }
        } else {
            rispondi(c, false)
            avvisa(ANNULLATO)
        }
        disegna()
    }

    private fun rispondi(c: Conferma, si: Boolean) {
        if (c.chiude) return
        val f = fonte ?: return
        env.io { f.conferma(c.id, si) }
    }

    /** Un'eccezione imprevista della fonte vale [altrimenti]: senza risposta il menu aspetterebbe per sempre. */
    private fun <T> sicuro(altrimenti: T, block: () -> T): T = try {
        block()
    } catch (e: RuntimeException) {
        env.log("errore interno: ${e.javaClass.simpleName}")
        altrimenti
    }

    // ── lettura ──

    private fun nuovoGiro() {
        giro++
        inLettura = false
        rileggi = false
    }

    /** Entra in [casa] (o in quella di Marco): la vista di poco fa subito, quella nuova appena arriva. */
    private fun entra(attesaMs: Long) {
        val now = env.now()
        vista = casa?.let { viste[it] }?.takeIf { now - it.second < MEMORIA_MS }?.first
        fresca = false
        vecchia = true
        guasto = null
        fallite = 0
        paginaVista = null
        if (vista != null) {
            stato = Stato.PAGINA
            sistema()
            disegna()
        } else {
            stato = Stato.CARICO
            pubblicata = null
            if (attesaMs <= 0) disegna() else dopo(attesaMs) { if (stato == Stato.CARICO) disegna() }
        }
        leggi()
    }

    private fun leggi() {
        if (stato == Stato.CHIUSO) return
        if (inLettura) { rileggi = true; return }
        val f = fonte ?: return
        val g = giro
        val c = casa
        val rev = vista?.rev?.takeIf { fresca && it.isNotEmpty() }
        inLettura = true
        rileggi = false
        lettureA = env.now()
        env.io {
            val r = sicuro(Vista.SenzaRete) { f.vista(c, rev) }
            synchronized(lock) { if (g == giro) letta(c, r) }
        }
    }

    private fun letta(chiesta: String?, r: Vista) {
        inLettura = false
        val now = env.now()
        when (r) {
            is Vista.Ok -> {
                if (!fresca) env.log("vista in ${now - lettureA} ms, online=${r.vista.online}")
                if (spostato(r.vista.qui.ifEmpty { if (chiesta == null) r.vista.casa else "" })) return
                casa = r.vista.casa
                vista = r.vista
                viste[r.vista.casa] = r.vista to now
                buona()
                sistema(rifai = vecchia)
                vecchia = false
            }
            Vista.Uguale -> {
                vista?.let { viste[it.casa] = it to now }
                buona()
            }
            is Vista.Errore -> {
                env.log("vista: errore ${r.codice}")
                if (spostato(r.qui)) return
                if (r.codice == "casa") casa = null
                // Un server di prima non le dà: valgono quelle dell'ultima vista
                val altre = r.case.ifEmpty { viste.values.firstOrNull()?.first?.case.orEmpty() }
                // L'elenco può cambiare sotto il dito: il fuoco su Chiudi resta su Chiudi
                val suChiudi = fuocoErrore > altreCase().size
                caseErrore = altre
                fuocoErrore = if (suChiudi) altreCase().size + 1 else minOf(fuocoErrore, altreCase().size)
                guasta(r.testo)
            }
            Vista.SenzaRete -> {
                fallite++
                env.log("vista: senza rete ($fallite)")
                if (vista == null || fallite >= FALLITE_MAX) guasta(SENZA_RETE)
            }
        }
        disegna()
        if (rileggi) leggi() else prossima()
    }

    /**
     * Prende nota della casa predefinita [qui]. true = il menu ha ripreso la posizione di prima ma
     * intanto Marco è altrove: si riparte dalla sua casa.
     */
    private fun spostato(qui: String): Boolean {
        if (qui.isEmpty()) return false
        casaQui = qui
        if (!appenaAperto) return false
        appenaAperto = false
        val prima = quiAperta
        quiAperta = qui
        if (!ripreso || prima == null || prima == qui) return false
        env.log("posizione cambiata: riparte dalla casa predefinita")
        vai(qui)
        return true
    }

    private fun buona() {
        fresca = true
        fallite = 0
        guasto = null
        if (stato == Stato.CARICO || stato == Stato.ERRORE) stato = Stato.PAGINA
    }

    private fun guasta(testo: String) {
        guasto = testo
        fresca = false
        if (vista == null && stato != Stato.CONFERMA) {
            testoErrore = testo
            if (stato != Stato.ERRORE) fuocoErrore = 0
            stato = Stato.ERRORE
        }
    }

    /** Una lettura ogni [POLL_MS], una sola catena: ogni nuova sveglia annulla la precedente. */
    private fun prossima() {
        val mia = ++sveglia
        dopo(POLL_MS) { if (mia == sveglia) leggi() }
    }

    private fun dopo(ms: Long, block: () -> Unit) {
        val g = giro
        env.schedule(ms) { synchronized(lock) { if (g == giro && stato != Stato.CHIUSO) block() } }
    }

    /** Chiusura dopo [FERMO_MS] senza gesti. */
    private fun controlla(g: Int) {
        env.schedule((scadenza - env.now()).coerceAtLeast(1L)) {
            synchronized(lock) {
                if (g != giro || stato == Stato.CHIUSO) return@synchronized
                if (env.now() < scadenza) controlla(g) else close("fermo da ${FERMO_MS / 1_000} s")
            }
        }
    }

    // ── pagine ──

    private fun paginaOra(): String = when (stato) {
        Stato.CARICO -> HomeCards.PAGE_LOADING
        Stato.ERRORE -> HomeCards.PAGE_ERROR
        Stato.CONFERMA -> CONFERMA_PAGINA + conferma?.id
        else -> pila.last().pagina
    }

    /** Le pagine della pila che non ci sono più si tolgono: si resta dov'era, o in quella sopra. */
    private fun sistema(rifai: Boolean = false) {
        val v = vista ?: return
        val quante = pila.drop(1).takeWhile { it.pagina in v.pagine || it.pagina == HomeVista.ACCESE && HomeVista.ACCESE in v.home }.size
        while (pila.size > quante + 1) pila.removeAt(pila.size - 1)
        // Riaperta con una vista vecchia: l'elenco delle accese si rifà con quella nuova
        pila.last().takeIf { it.pagina == HomeVista.ACCESE && (rifai || it.congelate == null) }?.let(::congela)
    }

    private fun congela(p: Posto) {
        val v = vista ?: return
        p.congelate = accese(v)
    }

    /** Righe accese. I gruppi dei preferiti no: le loro luci ci sono già, ognuna nella sua stanza. */
    private fun accese(v: HomeVista): List<String> = v.righe.filter { (id, r) ->
        r.tipo == Tipo.TOG && accesa(id, r) && (r.stanza.isNotEmpty() || !GRUPPO.matches(r.stato))
    }.keys.toList()

    private fun voci(p: Posto): List<Voce> {
        val v = vista ?: return emptyList()
        return when (p.pagina) {
            RADICE -> v.home.map { id ->
                if (id != HomeVista.ACCESE) voceDiPagina(id, v)
                else {
                    val n = accese(v).size
                    Voce(id, APRI_PAGINA, HomeCards.label("Accese", if (n == 0) "nessuna" else "$n"), HomeCards.ICON_LIGHT)
                }
            } + v.case.filter { it.id != v.casa }.map { Voce(it.id, CAMBIA_CASA, HomeCards.label(it.nome, ""), HomeCards.ICON_HOME) }
            HomeVista.ACCESE -> p.congelate.orEmpty().mapNotNull { id -> v.righe[id]?.let { voceDiRiga(id, it, p.pagina, v) } }
            else -> v.pagine[p.pagina]?.let { pg ->
                pg.pagine.map { voceDiPagina(it, v) } + pg.righe.map { voceDiRiga(it, v.righe.getValue(it), p.pagina, v) }
            }.orEmpty()
        }
    }

    private fun voceDiPagina(id: String, v: HomeVista): Voce {
        val p = v.pagine.getValue(id)
        return Voce(id, APRI_PAGINA, HomeCards.label(p.titolo, p.stato), icona(id, HomeCards.ICON_PAGE))
    }

    private fun voceDiRiga(id: String, r: HomeVista.Riga, pagina: String, v: HomeVista): Voce {
        if (id in inCorso) return Voce(id, "", HomeCards.label(r.titolo, "…"), HomeCards.ICON_BUSY)
        val on = accesa(id, r)
        val testo = when {
            r.tipo != Tipo.TOG || !r.ok -> r.stato
            pagina == HomeVista.ACCESE && on -> r.stanza.ifEmpty { r.stato }
            on == r.accesa -> r.stato
            // Comando accettato, la casa non l'ha ancora detto: un gruppo parla al plurale
            GRUPPO.matches(r.stato) -> if (on) "accese" else "spente"
            else -> if (on) "accesa" else "spenta"
        }
        val op = when {
            !r.ok -> ""
            r.tipo == Tipo.TOG -> if (on) OFF else ON
            r.tipo == Tipo.RUN -> AVVIA
            r.tipo == Tipo.POR -> when (r.stato) { "chiusa" -> APRI; "aperta" -> CHIUDI; else -> "" }
            else -> ""
        }
        // L'icona dice cos'è e non cambia con lo stato, tranne attenzione e lucchetti
        val icona = when {
            !r.ok && v.online -> HomeCards.ICON_WARNING
            r.tipo == Tipo.POR -> if (r.stato == "chiusa") HomeCards.ICON_CLOSED else HomeCards.ICON_OPEN
            r.tipo == Tipo.RUN && v.pagine[VARCHI]?.righe.orEmpty().contains(id) -> HomeCards.ICON_CLOSED
            r.tipo == Tipo.TOG -> HomeIcons.of(r.icona, HomeCards.ICON_LIGHT)
            r.tipo == Tipo.RUN -> HomeIcons.of(r.icona, HomeCards.ICON_SCENE)
            else -> HomeIcons.of(r.icona, HomeCards.ICON_READING)
        }
        return Voce(id, op, HomeCards.label(r.titolo, testo), icona, spenta = r.tipo == Tipo.TOG && r.ok && !on)
    }

    /** Stato della riga: quello chiesto da poco vale più di una lettura ancora vecchia. */
    private fun accesa(id: String, r: HomeVista.Riga): Boolean {
        val a = attesi[id] ?: return r.accesa
        if (env.now() < a.fino && a.accesa != r.accesa) return a.accesa
        attesi.remove(id)
        return r.accesa
    }

    /** Il fuoco segue l'id della voce; se è sparita resta all'altezza di prima. */
    private fun indice(voci: List<Voce>): Int {
        val p = pila.last()
        if (p.voce == FONDO) return voci.size
        val i = voci.indexOfFirst { it.id == p.voce }
        return if (i >= 0) i else p.indice.coerceIn(0, voci.size)
    }

    private fun fuoco(voci: List<Voce>, i: Int) {
        val p = pila.last()
        p.indice = i
        p.voce = voci.getOrNull(i)?.id ?: FONDO
    }

    // ── card ──

    private fun disegna() {
        val card = card() ?: return
        // Si rimanda solo se cambia qualcosa che si vede (o cosa fa una riga)
        if (card == pubblicata) return
        pubblicata = card
        env.publish(card)
    }

    private fun card(): LensCard? = when (stato) {
        Stato.CHIUSO -> null
        Stato.CARICO -> HomeCards.loading(titolo(nomeCasa()))
        Stato.ERRORE -> HomeCards.error(
            titolo(nomeCasa()), testoErrore, altreCase().map { HomeCards.Row("${it.id}|$CAMBIA_CASA", HomeCards.label(it.nome, ""), HomeCards.ICON_HOME) }, fuocoErrore,
        )
        Stato.CONFERMA -> conferma?.let {
            if (it.chiude) HomeCards.confirmClose(it.id, titolo(it.testo), it.fuoco, env.controls())
            else HomeCards.confirm(it.id, titolo(it.testo), nomeCasa(), it.fuoco, env.controls())
        }
        Stato.PAGINA -> vista?.let { v ->
            val p = pila.last()
            val voci = voci(p)
            val i = indice(voci)
            fuoco(voci, i)
            p.prima = HomeFocus.first(p.prima, i, voci.size)
            HomeCards.list(
                p.pagina, titoloPagina(p, v), testata(p, v, voci), voci.map { HomeCards.Row(it.chiave, it.etichetta, it.icona, it.spenta) },
                i, p.prima, root = pila.size == 1, icon = icona(p.pagina, HomeCards.ICON_HOME),
            )
        }
    }

    /** Casa di cui parla la card; in errore, se la scelta era del server, è quella predefinita. */
    private fun casaOra(): String? = casa ?: casaQui.takeIf { stato == Stato.ERRORE }

    /** Nella card d'errore: le case che non sono quella che non risponde. */
    private fun altreCase(): List<HomeVista.Casa> = caseErrore.filter { it.id != casaOra() }

    private fun nomeCasa(): String = casaOra()?.let { id ->
        viste[id]?.first?.nome ?: (caseErrore + viste.values.flatMap { it.first.case }).firstOrNull { it.id == id }?.nome
    } ?: "Casa"

    private fun titolo(t: String): String = if (env.prova()) "PROVA · $t" else t

    private fun titoloPagina(p: Posto, v: HomeVista): String {
        if (p.pagina == RADICE) return titolo(if (v.online) v.nome else "${v.nome} · offline")
        val t = if (p.pagina == HomeVista.ACCESE) "Accese" else v.pagine[p.pagina]?.titolo.orEmpty()
        // La casa si ripete solo quando non è quella dove si trova Marco
        return titolo(if (casaQui != null && v.casa != casaQui) "${v.nome} · $t" else t)
    }

    private fun testata(p: Posto, v: HomeVista, voci: List<Voce>): String = when {
        messaggio.isNotEmpty() && env.now() < messaggioFino -> messaggio
        guasto != null -> guasto.orEmpty()
        !v.online && p.pagina != RADICE -> "offline"
        p.pagina == HomeVista.ACCESE && voci.isEmpty() -> "Tutto spento"
        p.pagina == RADICE && suggerisci && env.controls() -> HomeCards.HINT
        else -> v.pagine[p.pagina]?.testata.orEmpty()
    }

    /** Icona di una pagina, uguale nella riga che la apre e nel suo titolo, tranne il ripiego [altrimenti]. */
    private fun icona(pagina: String, altrimenti: String): String = when (pagina) {
        RADICE -> HomeCards.ICON_HOME
        HomeVista.ACCESE -> HomeCards.ICON_LIGHT
        VARCHI -> HomeCards.ICON_CLOSED
        else -> HomeIcons.of(
            vista?.pagine?.get(pagina)?.icona.orEmpty(),
            when (pagina) {
                "stanze" -> HomeCards.ICON_ROOMS
                "preferiti" -> HomeCards.ICON_FAVORITES
                "scenari" -> HomeCards.ICON_SCENE
                "letture" -> HomeCards.ICON_READING
                else -> altrimenti
            },
        )
    }

    private fun avvisa(testo: String) {
        messaggio = testo
        messaggioFino = env.now() + MESSAGGIO_MS
        dopo(MESSAGGIO_MS) { disegna() }
    }

    private fun pulisci() {
        inCorso.clear()
        attesi.clear()
        ultimoTocco.clear()
        messaggio = ""
    }

    private fun gesto(quale: String) {
        tocca()
        gestoA = env.now()
        env.log("gesto $quale in ${tipo(paginaOra())}")
    }

    private fun tocca() { scadenza = env.now() + FERMO_MS }

    private fun nome(e: Esito): String = when (e) {
        Esito.Fatto -> "fatto"
        is Esito.Conferma -> "chiede conferma"
        Esito.Incerto -> "incerto"
        is Esito.Errore -> "errore ${e.codice}"
        Esito.SenzaRete -> "senza rete"
    }

    private fun paginaDi(card: LensCard): String = card.tag.removePrefix(LensCard.HOME_TAG_PREFIX)

    /** Tipo di pagina per i log: gli id di zone e stanze contengono i nomi. */
    private fun tipo(pagina: String): String = when {
        pagina.startsWith(CONFERMA_PAGINA) -> "conferma"
        pagina.startsWith("z.") -> "zona"
        pagina.startsWith("s.") -> "stanza"
        pagina in PAGINE_NOTE -> pagina
        else -> "altra"
    }

    companion object {
        const val TAG = "JarvisCasa"

        private const val RADICE = "radice"
        private const val VARCHI = "varchi"
        private const val FONDO = "fondo"
        private const val CONFERMA_PAGINA = "conf:"
        private const val CHIUSURA = "chiudi"
        private const val APRI_PAGINA = "pagina"
        private const val CAMBIA_CASA = "cambia"
        private const val SI = "si"
        private const val NO = "no"
        private const val ON = "on"
        private const val OFF = "off"
        private const val AVVIA = "avvia"
        private const val APRI = "apri"
        private const val CHIUDI = "chiudi"
        /** Stati di una riga con più luci ("4 accese", "spente"): il server non lo dice in altro modo. */
        private val GRUPPO = Regex("""\d+ acces[ae]|spente""")
        private val PAGINE_NOTE = setOf(
            RADICE, VARCHI, HomeVista.ACCESE, "stanze", "scenari", "preferiti", "letture",
            HomeCards.PAGE_LOADING, HomeCards.PAGE_ERROR,
        )

        const val INVIATO = "Inviato"
        const val ANNULLATO = "Annullato"
        const val NON_SO = "Non so se è partito"
        const val SENZA_RETE = "Senza rete"

        /** Casa e posizione restano in memoria tanto dopo la chiusura; oltre, una vista è vecchia. */
        const val MEMORIA_MS = 300_000L
        const val CARICO_MS = 300L
        const val POLL_MS = 2_000L
        const val RILEGGI_MS = 1_000L
        const val FALLITE_MAX = 2
        /** Righe che agiscono: ferme per tanto dopo la comparsa della pagina sulla lente. */
        const val ARMO_MS = 300L
        /** Secondo tocco sulla stessa riga: è lo stesso gesto. */
        const val DOPPIO_MS = 700L
        /** Per tanto una lettura ancora vecchia non riporta indietro una riga appena comandata. */
        const val ATTESO_MS = 3_000L
        const val MESSAGGIO_MS = 4_000L
        const val FERMO_MS = 60_000L
        const val CONFERMA_MS = 25_000L
        /** "Chiudere Casa?" senza risposta: si torna alla radice. */
        const val CHIUSURA_MS = 10_000L
    }
}
