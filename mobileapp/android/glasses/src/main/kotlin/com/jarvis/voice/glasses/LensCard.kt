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
            val text = line?.trim()?.takeIf { it.isNotEmpty() }?.let { clip(it) }
            val body = when {
                text == null -> "Parla quando vuoi"
                lineFromUser -> "Tu: $text"
                else -> text
            }
            return LensCard("Jarvis live", body, meta, LensIcon.LIVE)
        }
        return when (state) {
            HeadState.IDLE -> LensCard("Jarvis", "Pronto", "Avvia dal telefono, dalla notifica o dal tile", LensIcon.READY)
            HeadState.CONNECTING -> LensCard("Jarvis", "Mi collego...", icon = LensIcon.THINKING)
            HeadState.LISTENING -> LensCard("Jarvis", "Ti ascolto", "Parla pure", LensIcon.LISTENING)
            HeadState.THINKING -> LensCard("Jarvis", "Sto pensando", icon = LensIcon.THINKING)
            HeadState.SPEAKING -> LensCard("Jarvis", "Rispondo", icon = LensIcon.SPEAKING)
            HeadState.ERROR -> LensCard(
                "Jarvis",
                clip(error?.trim()?.takeIf { it.isNotEmpty() } ?: "Qualcosa non va"),
                icon = LensIcon.ERROR,
            )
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
            return LensCard("Jarvis", clip(a), icon = LensIcon.CHECK)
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

    /** Taglia a [MAX_BODY_CHARS] su un confine di parola, con i puntini. */
    fun clip(text: String): String {
        if (text.length <= MAX_BODY_CHARS) return text
        val cut = text.take(MAX_BODY_CHARS - 3)
        val space = cut.lastIndexOf(' ')
        return (if (space > MAX_BODY_CHARS / 2) cut.take(space) else cut).trimEnd() + "..."
    }
}
