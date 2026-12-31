package com.jarvis.voice.mobile.glasses.home

import com.jarvis.voice.glasses.LensCard
import com.jarvis.voice.mobile.glasses.home.HomeSource.Esito
import com.jarvis.voice.mobile.glasses.home.HomeSource.Vista
import com.jarvis.voice.mobile.glasses.home.HomeVista.Pagina
import com.jarvis.voice.mobile.glasses.home.HomeVista.Riga
import com.jarvis.voice.mobile.glasses.home.HomeVista.Tipo

/** Due case inventate per i test del menu, con gli stessi campi della vista vera. */
internal object CaseFinte {
    val case = listOf(HomeVista.Casa("casa_a", "Casa A"), HomeVista.Casa("casa_b", "Casa B"))

    fun tog(titolo: String, stanza: String, on: Boolean, ok: Boolean = true) =
        Riga(titolo, Tipo.TOG, stanza, if (!ok) "n.d." else if (on) "accesa" else "spenta", on, ok)

    fun vista(
        casa: String = "casa_a", rev: String = "r1", online: Boolean = true,
        lume: Boolean = true, faretti: Boolean = false, porta: String = "chiusa", qui: String = "casa_a",
    ) = HomeVista(
        rev = rev, casa = casa, nome = if (casa == "casa_a") "Casa A" else "Casa B", online = online, case = case,
        home = listOf("accese", "stanze", "scenari", "varchi", "letture"),
        pagine = mapOf(
            "stanze" to Pagina("Stanze", listOf("z.nord", "z.sud"), emptyList(), "", ""),
            "z.nord" to Pagina("Ala Nord", listOf("s.rossa"), emptyList(), "1 accesa", ""),
            "z.sud" to Pagina("Ala Sud", emptyList(), emptyList(), "", ""),
            "s.rossa" to Pagina("Sala Rossa", emptyList(), listOf("l1", "l2", "l3", "l4", "l5"), "1 accesa", "21,4°"),
            "scenari" to Pagina("Scenari", emptyList(), listOf("s1"), "", ""),
            "varchi" to Pagina("Varchi", emptyList(), listOf("p1"), "", ""),
            "letture" to Pagina("Letture", emptyList(), listOf("v1"), "", ""),
        ),
        righe = mapOf(
            "l1" to tog("Lume", "Sala Rossa", lume),
            "l2" to tog("Faretti", "Sala Rossa", faretti),
            "l3" to tog("Applique", "Sala Rossa", false),
            "l4" to tog("Neon", "Sala Rossa", false, ok = false),
            "l5" to tog("Piantana", "Sala Rossa", true),
            "s1" to Riga("Scenario 1", Tipo.RUN, "", "", false, true),
            "p1" to Riga("Varco 1", Tipo.POR, "", porta, false, porta != "n.d."),
            "v1" to Riga("Serbatoio", Tipo.VAL, "", "683 L", false, true),
        ),
        qui = qui,
    )
}

/** Tempo finto, rete finta con ritardo e lente finta: una card arriva [lensMs] dopo l'invio. */
internal class BancoCasa(var lensMs: Long = 150, var reteMs: Long = 100) : HomeMenuFlow.Env, HomeSource {
    var t = 1_000_000L
    private var seq = 0
    private class Lavoro(val at: Long, val n: Int, val block: () -> Unit)
    private val coda = mutableListOf<Lavoro>()

    val pubblicate = mutableListOf<LensCard?>()
    /** Card nello slot e card davvero sulla lente. */
    val slot: LensCard? get() = pubblicate.lastOrNull()
    var lente: LensCard? = null
    var echi = 0
    /** Ordine di "eco" e "via" (slot svuotato), come li riceve GlassesLink. */
    val eventi = mutableListOf<String>()
    val log = mutableListOf<String>()
    var suggerimenti = 0
    var finta = false
    var comandi = true

    var risposta: (casa: String?, rev: String?) -> Vista = { casa, rev ->
        val v = viste.getValue(casa ?: "casa_a")
        if (rev == v.rev) Vista.Uguale else Vista.Ok(v)
    }
    val viste = mutableMapOf("casa_a" to CaseFinte.vista(), "casa_b" to CaseFinte.vista("casa_b"))
    var esitoAzione: (riga: String, op: String) -> Esito = { _, _ -> Esito.Fatto }
    var esitoConferma: (si: Boolean) -> Esito = { Esito.Fatto }
    val letture = mutableListOf<Pair<String?, String?>>()
    val azioni = mutableListOf<List<String>>()
    val conferme = mutableListOf<Pair<String, Boolean>>()

    val flow = HomeMenuFlow(this)

    fun aggiorna(v: HomeVista) { viste[v.casa] = v }

    fun avanti(ms: Long) {
        val fine = t + ms
        while (true) {
            val l = coda.filter { it.at <= fine }.minWithOrNull(compareBy({ it.at }, { it.n })) ?: break
            coda.remove(l)
            t = maxOf(t, l.at)
            l.block()
        }
        t = fine
    }

    /** Il tocco come lo fa GlassesLink: fissato adesso sulla card vista. */
    fun pinch() = flow.onSelect(lente, "NEURAL_BAND")

    override fun now() = t
    override fun newId() = "gesto${++seq}"
    override fun io(block: () -> Unit) = schedule(reteMs, block)
    override fun schedule(delayMs: Long, block: () -> Unit) { coda += Lavoro(t + delayMs, ++seq, block) }
    override fun source(): HomeSource = this
    override fun prova() = finta
    override fun publish(card: LensCard?) {
        pubblicate += card
        if (card == null) eventi += "via"
        schedule(lensMs) {
            // Il pilota manda sempre l'ultima card dello slot
            val c = slot
            if (c == lente) return@schedule
            lente = c
            if (c != null) flow.onShown(c, lensMs) else flow.onHidden()
        }
    }
    override fun echo() { echi++; eventi += "eco" }
    override fun controls() = comandi
    override fun hint() = suggerimenti-- > 0
    override fun log(line: String) { log += line }

    override fun vista(casa: String?, rev: String?): Vista { letture += casa to rev; return risposta(casa, rev) }
    override fun azione(gesto: String, casa: String, riga: String, op: String): Esito {
        azioni += listOf(casa, riga, op)
        return esitoAzione(riga, op)
    }
    override fun conferma(id: String, si: Boolean): Esito { conferme += id to si; return esitoConferma(si) }
}
