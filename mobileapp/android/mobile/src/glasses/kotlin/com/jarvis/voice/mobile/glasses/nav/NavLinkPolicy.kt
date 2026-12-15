package com.jarvis.voice.mobile.glasses.nav

/**
 * Quando chiedere il collegamento veloce (MEDIUM, GlassesLinkBoost) durante la navigazione (0.7.4,
 * DESIGN-navigazione.md sezione 11). Nel P2 del 15/12 il collegamento restava chiesto anche con la
 * lente spenta o nera per minuti ("collegamento veloce chiesto" con `lente=0/0ko`), e gli occhiali
 * perdevano circa il 30% di batteria all'ora. Adesso solo:
 *  - con la mappa (piena, piccola o banda della live) davvero sulla lente ([Input.mapOnLens]), o
 *    con una card sopra la mappa che torna subito dopo ([Input.overlayOnMap]: domande, conferme,
 *    avvisi con "mappa sempre" o nella finestra di manovra);
 *  - durante l'apertura della lente per la mappa ([Input.opening]);
 *  - con una riapertura chiesta adesso ([Input.requested]: "Hey Meta" dal primo segnale, "Riprendi
 *    lente"), così la salita (circa 1,8 s e mezzo secondo di scollegamento) cade mentre Meta AI
 *    tiene ancora la lente e non dentro l'apertura (review della 0.7.4, punto 1);
 *  - poco prima che la mappa torni ([Input.mapDueInS] entro [Config.prefetchS]), e una volta
 *    partito l'anticipo finché la mappa non torna o la stima non si allontana oltre
 *    [Config.prefetchS] + [Config.prefetchExitS] (una stima che oscilla fra 4 e 5 s non lo fa
 *    scendere e risalire ogni secondo); un anticipo annullato resta almeno [Config.minPrefetchMs];
 *  - per [Config.releaseAfterMs] dopo che la mappa è sparita dalla lente, e oltre quella coda se
 *    il tratto su LOW durerebbe meno di [Config.minLowS] (lente nera fra due manovre vicine: due
 *    cambi di collegamento con la sessione aperta costano due scollegamenti per pochi secondi di
 *    risparmio).
 * Mai con la lente nera o spenta oltre questi casi, mai se non è permesso ([Input.allowed]:
 * preferenza spenta, "Solo voce", occhiali scollegati, piegati o tolti).
 *
 * Logica pura (test JVM), un thread solo (il pilota della lente).
 */
class NavLinkPolicy(private val config: Config = Config()) {

    data class Config(
        /** Anticipo sul ritorno della mappa. */
        val prefetchS: Int = 4,
        /** Coda dopo la sparizione della mappa dalla lente. */
        val releaseAfterMs: Long = 3_000L,
        /** Anticipo partito: finisce solo se la stima supera [prefetchS] di tanto (isteresi). */
        val prefetchExitS: Int = 3,
        /** Anticipo partito e poi annullato (stima saltata in avanti): tenuto almeno tanto. */
        val minPrefetchMs: Long = 6_000L,
        /** Dopo la coda si rilascia solo se il tratto su LOW (ritorno della mappa meno anticipo) dura almeno tanto. */
        val minLowS: Int = 8,
    )

    /** Perché il collegamento serve adesso; [NONE] = non serve. */
    enum class Why(val log: String) {
        MAP_ON_LENS("mappa sulla lente"),
        OVERLAY("card sopra la mappa"),
        OPENING("apertura della lente per la mappa"),
        REQUESTED("riapertura chiesta (Hey Meta, Riprendi lente)"),
        PREFETCH("mappa in arrivo"),
        TAIL("coda dopo la mappa"),
        SHORT_GAP("tratto nero breve fino alla mappa"),
        NONE("non serve"),
    }

    data class Input(
        val nowMs: Long,
        val allowed: Boolean,
        val mapOnLens: Boolean,
        val opening: Boolean,
        /** Secondi al ritorno della mappa sulla lente, null = non si sa o non torna da sola. */
        val mapDueInS: Int? = null,
        /** Riapertura della lente chiesta adesso (Hey Meta, Riprendi lente). */
        val requested: Boolean = false,
        /** Sulla lente una card sopra la mappa, e la mappa torna appena se ne va. */
        val overlayOnMap: Boolean = false,
    )

    private var lastMapAt: Long? = null
    private var prefetchSince: Long? = null
    private var last = Why.NONE

    fun decide(i: Input): Why {
        val why = decideInner(i)
        last = why
        return why
    }

    private fun decideInner(i: Input): Why {
        if (!i.allowed) {
            reset()
            return Why.NONE
        }
        val immediate = when {
            i.mapOnLens -> Why.MAP_ON_LENS
            i.overlayOnMap -> Why.OVERLAY
            i.opening -> Why.OPENING
            i.requested -> Why.REQUESTED
            else -> null
        }
        if (immediate != null) {
            lastMapAt = i.nowMs
            prefetchSince = null
            return immediate
        }
        val due = i.mapDueInS
        val prefetching = prefetchSince != null
        if (due != null && (due <= config.prefetchS || (prefetching && due <= config.prefetchS + config.prefetchExitS))) {
            if (prefetchSince == null) prefetchSince = i.nowMs
            return Why.PREFETCH
        }
        // Anticipo annullato (stima saltata in avanti, ricalcolo): tenuto ancora un poco, niente
        // richiesta e rilascio a distanza di un secondo
        prefetchSince?.let { since ->
            if (i.nowMs - since < config.minPrefetchMs) return Why.PREFETCH
        }
        prefetchSince = null
        val lastMap = lastMapAt
        if (lastMap != null && i.nowMs - lastMap < config.releaseAfterMs) return Why.TAIL
        // Coda finita: con la mappa di ritorno a breve il tratto su LOW non vale due cambi
        if (last != Why.NONE && due != null && due - config.prefetchS < config.minLowS) return Why.SHORT_GAP
        lastMapAt = null
        return Why.NONE
    }

    fun reset() {
        lastMapAt = null
        prefetchSince = null
        last = Why.NONE
    }
}
