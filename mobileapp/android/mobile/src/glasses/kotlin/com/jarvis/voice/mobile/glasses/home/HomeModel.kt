package com.jarvis.voice.mobile.glasses.home

import org.json.JSONArray
import org.json.JSONObject

/**
 * Vista di una casa (DESIGN-casa-occhiali.md, 5.3): tutto il menu con gli stati già scritti dal
 * server. Qui solo la lettura, tollerante: i tipi di riga sconosciuti e i riferimenti a pagine o
 * righe che non ci sono si scartano, così il server può averne di nuovi prima dell'app.
 * Mai su disco e mai nei log: contiene i nomi delle stanze.
 */
data class HomeVista(
    val rev: String,
    val casa: String,
    val nome: String,
    val online: Boolean,
    val case: List<Casa>,
    /** Voci della radice, in ordine. [ACCESE] non ha pagina: la calcola il menu. */
    val home: List<String>,
    val pagine: Map<String, Pagina>,
    val righe: Map<String, Riga>,
    /** Casa predefinita: quella dove si trova Marco adesso. Vuota = il server non la dice. */
    val qui: String = "",
) {
    data class Casa(val id: String, val nome: String)

    data class Pagina(
        val titolo: String,
        val pagine: List<String>,
        val righe: List<String>,
        val stato: String,
        val testata: String,
        /** Nome mdi di Home Assistant, senza "mdi:"; vuoto = ripiego. */
        val icona: String = "",
    )

    /** [TOG] accende e spegne, [RUN] avvia, [POR] porta motorizzata, [VAL] sola lettura. */
    enum class Tipo(val wire: String) { TOG("tog"), RUN("run"), POR("por"), VAL("val") }

    data class Riga(
        val titolo: String,
        val tipo: Tipo,
        val stanza: String,
        val stato: String,
        val accesa: Boolean,
        /** Comandabile adesso (l'entità risponde). */
        val ok: Boolean,
        /** Nome mdi di Home Assistant, senza "mdi:"; vuoto = ripiego per tipo. */
        val icona: String = "",
    )

    companion object {
        const val VERSIONE = 1
        const val ACCESE = "accese"

        /** null = non è una vista della versione che conosciamo. */
        fun parse(o: JSONObject): HomeVista? {
            if (o.optInt("v") != VERSIONE) return null
            val casa = o.optString("casa").ifEmpty { return null }
            val righe = LinkedHashMap<String, Riga>()
            o.optJSONObject("righe")?.let { rr ->
                for (id in rr.keys()) {
                    val r = rr.optJSONObject(id) ?: continue
                    val tipo = Tipo.values().firstOrNull { it.wire == r.optString("k") } ?: continue
                    righe[id] = Riga(
                        titolo = r.optString("t"), tipo = tipo, stanza = r.optString("z"), stato = r.optString("s"),
                        accesa = r.optBoolean("on"), ok = r.optBoolean("ok"), icona = r.optString("ic"),
                    )
                }
            }
            val grezze = o.optJSONObject("pagine") ?: JSONObject()
            val ids = grezze.keys().asSequence().filter { grezze.optJSONObject(it) != null }.toSet()
            val pagine = ids.associateWith { id ->
                val p = grezze.getJSONObject(id)
                Pagina(
                    titolo = p.optString("t"),
                    pagine = p.optJSONArray("p").testi().filter { it in ids },
                    righe = p.optJSONArray("r").testi().filter { it in righe },
                    stato = p.optString("s"),
                    testata = p.optString("m"), icona = p.optString("ic"),
                )
            }
            return HomeVista(
                rev = o.optString("rev"), casa = casa, nome = o.optString("nome").ifEmpty { "Casa" },
                online = o.optBoolean("online", true), case = case(o),
                home = o.optJSONArray("home").testi().filter { it == ACCESE || it in ids },
                pagine = pagine, righe = righe, qui = o.optString("qui"),
            )
        }

        /** Elenco delle case: nella vista e anche negli errori, così da una casa spenta si passa all'altra. */
        fun case(o: JSONObject): List<Casa> = o.optJSONArray("case")?.let { a ->
            (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { Casa(it.optString("id"), it.optString("nome")) }
        }.orEmpty().filter { it.id.isNotEmpty() }

        private fun JSONArray?.testi(): List<String> =
            if (this == null) emptyList() else (0 until length()).mapNotNull { opt(it) as? String }
    }
}

/** Da dove arriva la casa: il server ([HomeApi]) o la Casa di prova ([HomeProva]). Chiamate bloccanti. */
interface HomeSource {
    /** [casa] null = quella dove si trova Marco, la sceglie il server. [rev] uguale = [Vista.Uguale]. */
    fun vista(casa: String?, rev: String?): Vista
    fun azione(gesto: String, casa: String, riga: String, op: String): Esito
    fun conferma(id: String, si: Boolean): Esito

    sealed interface Vista {
        data class Ok(val vista: HomeVista) : Vista
        data object Uguale : Vista
        /**
         * Il server ha risposto no: [codice] della 5.7, [testo] già pronto per la lente. [case] e
         * [qui] come nella vista, se il server li dà.
         */
        data class Errore(
            val codice: String, val testo: String, val case: List<HomeVista.Casa> = emptyList(), val qui: String = "",
        ) : Vista
        /** Rete assente, scadenza, risposta illeggibile. */
        data object SenzaRete : Vista
    }

    sealed interface Esito {
        /** Comando accettato (non vuol dire riuscito). */
        data object Fatto : Esito
        /** Niente è partito: serve la conferma [id]. */
        data class Conferma(val id: String, val testo: String, val ttlS: Int) : Esito
        /** Può essere partito: mai ritentare. */
        data object Incerto : Esito
        data class Errore(val codice: String, val testo: String) : Esito
        /** Il comando non è mai uscito dal telefono. */
        data object SenzaRete : Esito
    }
}
