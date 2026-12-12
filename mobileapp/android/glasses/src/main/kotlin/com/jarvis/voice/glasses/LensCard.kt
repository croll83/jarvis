package com.jarvis.voice.glasses

import com.jarvis.voice.shared.HeadState

/** Icona della card sulla lente (tradotta in IconName del DAT dal renderer). */
enum class LensIcon { NONE, READY, LISTENING, THINKING, SPEAKING, LIVE, ERROR, CHECK }

/**
 * Contenuto di una card a tutto schermo sulla lente (600x600). Ogni invio sostituisce tutto lo
 * schermo, quindi la card porta sempre il tasto [closeLabel]: dalla radice "Back" chiude la
 * sessione, il tasto è il modo pulito per uscire.
 */
data class LensCard(
    val title: String,
    val body: String = "",
    val meta: String = "",
    val icon: LensIcon = LensIcon.NONE,
    val closeLabel: String = "Chiudi",
    /**
     * Testo intero di [body] prima del taglio a [LensStatus.MAX_BODY_CHARS]; vuoto = [body] è tutto.
     * Con i comandi degli occhiali (Nav su e giù) si legge a pagine, vedi [LensStatus.page].
     */
    val full: String = "",
)

/** Stato di Jarvis (stesso controller del telefono) tradotto in una card per la lente. */
object LensStatus {

    /** Testo massimo sulla lente: una frase o poco più, il resto si legge sul telefono. */
    const val MAX_BODY_CHARS = 160

    /**
     * [live] = sessione live sul Voice Live Hub; [line] = ultima frase completata (transcript),
     * [lineFromUser] se l'ha detta l'utente. [error] = messaggio leggibile in stato ERROR.
     */
    fun card(
        state: HeadState,
        live: Boolean,
        line: String? = null,
        lineFromUser: Boolean = false,
        error: String? = null,
    ): LensCard {
        if (live) {
            val meta = when (state) {
                HeadState.LISTENING -> "Ti ascolto"
                HeadState.THINKING -> "Sto pensando"
                HeadState.SPEAKING -> "Rispondo"
                else -> "In linea"
            }
            val text = line?.trim()?.takeIf { it.isNotEmpty() }
            val body = when {
                text == null -> "Parla quando vuoi"
                lineFromUser -> "Tu: $text"
                else -> text
            }
            return LensCard("Jarvis live", clip(body), meta, LensIcon.LIVE, full = fullOf(body))
        }
        return when (state) {
            HeadState.IDLE -> LensCard("Jarvis", "Pronto", "Avvia dal telefono, dalla notifica o dal tile", LensIcon.READY)
            HeadState.CONNECTING -> LensCard("Jarvis", "Mi collego...", icon = LensIcon.THINKING)
            HeadState.LISTENING -> LensCard("Jarvis", "Ti ascolto", "Parla pure", LensIcon.LISTENING)
            HeadState.THINKING -> LensCard("Jarvis", "Sto pensando", icon = LensIcon.THINKING)
            HeadState.SPEAKING -> LensCard("Jarvis", "Rispondo", icon = LensIcon.SPEAKING)
            HeadState.ERROR -> {
                val e = error?.trim()?.takeIf { it.isNotEmpty() } ?: "Qualcosa non va"
                LensCard("Jarvis", clip(e), icon = LensIcon.ERROR, full = fullOf(e))
            }
        }
    }

    /**
     * Cosa mostrare sulla lente (vedi [LensAutoOff]): null = niente, la lente si spegne. A riposo
     * c'è solo la risposta finale [answer] (del turno, o l'ultima frase della live appena chiusa);
     * il vecchio "Pronto" non si mostra più, perché una lente accesa senza motivo consuma batteria.
     */
    fun content(
        state: HeadState,
        live: Boolean,
        line: String? = null,
        lineFromUser: Boolean = false,
        error: String? = null,
        answer: String? = null,
    ): LensCard? {
        if (!live && state == HeadState.IDLE) {
            val a = answer?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return LensCard("Jarvis", clip(a), icon = LensIcon.CHECK, full = fullOf(a))
        }
        return card(state, live, line, lineFromUser, error)
    }

    /** Card di prova dell'onboarding ("Prova la lente"). */
    fun welcome(): LensCard = LensCard(
        "Jarvis",
        "Benvenuto! Se leggi questo messaggio, la lente funziona.",
        "Conferma sul telefono",
        LensIcon.CHECK,
    )

    /** Testo intero solo se il taglio lo accorcia: le card corte restano identiche a prima. */
    private fun fullOf(text: String): String = if (text.length <= MAX_BODY_CHARS) "" else text

    /** Numero di pagine di [card] (1 se il testo sta tutto in [LensCard.body]). */
    fun pageCount(card: LensCard): Int = if (card.full.isEmpty()) 1 else pages(card.full).size

    /**
     * Pagina [index] (da 0, limitata all'intervallo valido) di una card lunga: il corpo diventa quel
     * pezzo e il meta dice "pagina n di m". Una card corta torna com'è.
     */
    fun page(card: LensCard, index: Int): LensCard {
        if (card.full.isEmpty()) return card
        val all = pages(card.full)
        if (all.size <= 1) return card
        val i = index.coerceIn(0, all.size - 1)
        val pos = "${i + 1}/${all.size}"
        return card.copy(body = all[i], meta = if (card.meta.isEmpty()) pos else "${card.meta} · $pos")
    }

    /** Pezzi di al più [MAX_BODY_CHARS] caratteri, tagliati su un confine di parola quando si può. */
    fun pages(text: String): List<String> {
        val out = mutableListOf<String>()
        var rest = text.trim()
        while (rest.length > MAX_BODY_CHARS) {
            val cut = rest.take(MAX_BODY_CHARS)
            val space = cut.lastIndexOf(' ')
            val n = if (space > MAX_BODY_CHARS / 2) space else MAX_BODY_CHARS
            out += rest.take(n).trimEnd()
            rest = rest.drop(n).trimStart()
        }
        if (rest.isNotEmpty() || out.isEmpty()) out += rest
        return out
    }

    /** Taglia a [MAX_BODY_CHARS] su un confine di parola, con i puntini. */
    fun clip(text: String): String {
        if (text.length <= MAX_BODY_CHARS) return text
        val cut = text.take(MAX_BODY_CHARS - 3)
        val space = cut.lastIndexOf(' ')
        return (if (space > MAX_BODY_CHARS / 2) cut.take(space) else cut).trimEnd() + "..."
    }
}
