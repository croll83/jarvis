package com.jarvis.voice.mobile.glasses.home

import com.jarvis.voice.mobile.glasses.home.HomeSource.Esito
import com.jarvis.voice.mobile.glasses.home.HomeSource.Vista
import com.jarvis.voice.mobile.glasses.home.HomeVista.Pagina
import com.jarvis.voice.mobile.glasses.home.HomeVista.Riga
import com.jarvis.voice.mobile.glasses.home.HomeVista.Tipo

/**
 * "Casa di prova" (area Sviluppo): due case inventate in memoria, nessuna rete, nessun comando
 * vero. Serve a provare sulla lente gesti, card e protezioni prima che ci sia il server. Risponde
 * come il server (5.3, 5.4 e 5.5 di DESIGN-casa-occhiali.md): attese realistiche, stato nuovo solo
 * [RITARDO_CASA_MS] dopo il comando, conferma obbligatoria per scenari e varchi.
 */
class HomeProva(
    private val now: () -> Long,
    private val sleep: (Long) -> Unit,
) : HomeSource {

    private class Luce(val titolo: String, val stanza: String, val icona: String = "", val risponde: Boolean = true, var accesa: Boolean = false)

    private class Stanza(val titolo: String, val zona: String, val testata: String, val luci: List<Luce>)

    private class CasaFinta(val id: String, val nome: String, val attesaMs: Long, val stanze: List<Stanza>, val scenari: List<String>) {
        val luci: Map<String, Luce> = stanze.flatMap { it.luci }.withIndex().associate { (i, l) -> "$id-l$i" to l }
        var portaAperta = false
        /** Fine del movimento della porta, 0 = ferma. */
        var portaFino = 0L
    }

    private class Sospesa(val id: String, val casa: String, val riga: String, val op: String, val scade: Long)

    private fun stanza(titolo: String, zona: String, testata: String, vararg luci: Pair<String, Boolean>) =
        Stanza(titolo, zona, testata, luci.map { (t, on) -> Luce(t, titolo, accesa = on) })

    private val case = listOf(
        CasaFinta(
            "casa_a", "Casa A", attesaMs = 150,
            stanze = listOf(
                stanza("Sala Rossa", "Ala Nord", "21,4° · 45%", "Lume" to true, "Faretti" to false, "Applique" to false, "Piantana" to true),
                stanza("Biblioteca", "Ala Nord", "20,8°", "Scaffali" to false, "Scrivania" to true),
                Stanza("Officina", "Ala Nord", "", listOf(Luce("Neon", "Officina"), Luce("Stufa di prova", "Officina", icona = "stufa"), Luce("Banco", "Officina", risponde = false))),
                stanza("Torre", "Ala Sud", "19,5°", "Lanterna" to false),
                stanza("Soffitta", "Ala Sud", "", "Lampadina" to false, "Abbaino" to false),
                stanza("Serra", "Fuori", "", "Vasi" to true, "Vialetto" to false, "Fontana" to false, "Pergolato di prova col nome lungo" to false, "Muretto" to false, "Lampioncini" to false),
            ),
            scenari = listOf("Scenario 1", "Scenario 2"),
        ),
        CasaFinta(
            "casa_b", "Casa B", attesaMs = 350,
            stanze = listOf(
                stanza("Sala Blu", "Piano 1", "22,1°", "Lampadario" to true, "Specchiera" to false),
                stanza("Palestra", "Piano 1", "", "Barra" to false),
                stanza("Cantina", "Piano 0", "", "Botti" to false, "Scala" to false),
                stanza("Portico", "Piano 0", "", "Colonne" to false),
            ),
            scenari = listOf("Scenario 3"),
        ),
    ).associateBy { it.id }

    /** Comandi accettati che la casa non ha ancora eseguito: istante e cosa fare. */
    private val inArrivo = mutableListOf<Pair<Long, () -> Unit>>()
    private var sospesa: Sospesa? = null
    private var prossima = 0

    override fun vista(casa: String?, rev: String?): Vista {
        val c = case[casa ?: "casa_a"] ?: return Vista.Errore("casa", "Menu cambiato")
        sleep(c.attesaMs)
        return synchronized(this) {
            aggiorna()
            val v = vistaDi(c)
            if (v.rev == rev) Vista.Uguale else Vista.Ok(v)
        }
    }

    override fun azione(gesto: String, casa: String, riga: String, op: String): Esito {
        val c = case[casa] ?: return Esito.Errore("casa", "Menu cambiato")
        sleep(c.attesaMs + 100)
        return synchronized(this) {
            aggiorna()
            val luce = c.luci[riga]
            when {
                luce != null && !luce.risponde -> Esito.Errore("non_disponibile", "Non risponde")
                luce != null -> { dopo(RITARDO_CASA_MS) { luce.accesa = op == "on" }; Esito.Fatto }
                riga == c.id + PORTA && (op == "apri") == c.portaAperta -> Esito.Errore("stato_cambiato", "Stato cambiato")
                riga == c.id + PORTA -> chiedi(c, riga, op, if (op == "apri") "Aprire Varco finto?" else "Chiudere Varco finto?")
                scenario(c, riga) != null -> chiedi(c, riga, op, "Avviare ${scenario(c, riga)}?")
                else -> Esito.Errore("riga", "Menu cambiato")
            }
        }
    }

    override fun conferma(id: String, si: Boolean): Esito {
        sleep(200)
        return synchronized(this) {
            aggiorna()
            val s = sospesa?.takeIf { it.id == id && now() < it.scade } ?: return@synchronized Esito.Errore("scaduta", "Conferma scaduta")
            sospesa = null
            if (si && s.riga == s.casa + PORTA) case.getValue(s.casa).let { c ->
                c.portaFino = now() + PORTA_MS
                dopo(PORTA_MS) { c.portaAperta = s.op == "apri"; c.portaFino = 0 }
            }
            Esito.Fatto
        }
    }

    private fun chiedi(c: CasaFinta, riga: String, op: String, testo: String): Esito {
        val s = Sospesa("prova${++prossima}", c.id, riga, op, now() + HomeApi.CONFERMA_TTL_S * 1_000L)
        sospesa = s
        return Esito.Conferma(s.id, testo, HomeApi.CONFERMA_TTL_S)
    }

    private fun scenario(c: CasaFinta, riga: String): String? =
        c.scenari.withIndex().firstOrNull { (i, _) -> "${c.id}-s$i" == riga }?.value

    private fun dopo(ms: Long, block: () -> Unit) { inArrivo += (now() + ms) to block }

    private fun aggiorna() {
        val pronti = inArrivo.filter { it.first <= now() }
        inArrivo.removeAll(pronti)
        pronti.sortedBy { it.first }.forEach { it.second() }
    }

    private fun vistaDi(c: CasaFinta): HomeVista {
        val righe = LinkedHashMap<String, Riga>()
        for ((id, l) in c.luci) righe[id] = Riga(
            l.titolo, Tipo.TOG, l.stanza, if (!l.risponde) "n.d." else if (l.accesa) "accesa" else "spenta",
            accesa = l.risponde && l.accesa, ok = l.risponde, icona = l.icona,
        )
        c.scenari.forEachIndexed { i, t -> righe["${c.id}-s$i"] = Riga(t, Tipo.RUN, "", "", accesa = false, ok = true) }
        val porta = when {
            c.portaFino > 0 -> if (c.portaAperta) "si chiude" else "si apre"
            c.portaAperta -> "aperta"
            else -> "chiusa"
        }
        righe[c.id + PORTA] = Riga("Varco finto", Tipo.POR, "", porta, accesa = false, ok = true)
        righe["${c.id}-v"] = Riga("Serbatoio", Tipo.VAL, "", "683 L", accesa = false, ok = true)

        fun accese(ids: List<String>) = ids.count { righe.getValue(it).accesa }.let { if (it == 0) "" else if (it == 1) "1 accesa" else "$it accese" }
        val pagine = LinkedHashMap<String, Pagina>()
        val zone = c.stanze.map { it.zona }.distinct()
        pagine["stanze"] = Pagina("Stanze", zone.map { "z.$it" }, emptyList(), "", "")
        for (z in zone) {
            val qui = c.stanze.filter { it.zona == z }
            pagine["z.$z"] = Pagina(z, qui.map { "s.${it.titolo}" }, emptyList(), accese(c.luci.filter { it.value.stanza in qui.map { s -> s.titolo } }.keys.toList()), "")
            for (s in qui) c.luci.filter { it.value.stanza == s.titolo }.keys.toList().let { pagine["s.${s.titolo}"] = Pagina(s.titolo, emptyList(), it, accese(it), s.testata) }
        }
        pagine["scenari"] = Pagina("Scenari", emptyList(), c.scenari.indices.map { "${c.id}-s$it" }, "", "")
        pagine["varchi"] = Pagina("Varchi", emptyList(), listOf(c.id + PORTA), "", "")
        pagine["letture"] = Pagina("Letture", emptyList(), listOf("${c.id}-v"), "", "")
        val v = HomeVista(
            rev = "", casa = c.id, nome = c.nome, online = true, case = case.values.map { HomeVista.Casa(it.id, it.nome) },
            home = listOf(HomeVista.ACCESE, "stanze", "scenari", "varchi", "letture"), pagine = pagine, righe = righe,
        )
        return v.copy(rev = Integer.toHexString(v.hashCode()))
    }

    companion object {
        private const val PORTA = "-porta"
        /** Fra il sì del comando e lo stato nuovo nella casa. */
        const val RITARDO_CASA_MS = 600L
        const val PORTA_MS = 6_000L
    }
}
