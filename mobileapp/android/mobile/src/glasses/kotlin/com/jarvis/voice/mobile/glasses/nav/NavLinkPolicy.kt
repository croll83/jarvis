package com.jarvis.voice.mobile.glasses.nav

/**
 * Quando chiedere il collegamento veloce (MEDIUM, GlassesLinkBoost) durante la navigazione (0.7.4,
 * DESIGN-navigazione.md sezione 11). Nel P2 del 15/12 il collegamento restava chiesto anche con la
 * lente spenta o nera per minuti ("collegamento veloce chiesto" con `lente=0/0ko`), e gli occhiali
 * perdevano circa il 30% di batteria all'ora. Adesso solo:
 *  - con la mappa (piena, piccola o banda della live) davvero sulla lente ([Input.mapOnLens]);
 *  - durante l'apertura della lente per la mappa ([Input.opening]);
 *  - poco prima che la mappa torni ([Input.mapDueInS] entro [Config.prefetchS]: sessione e
 *    collegamento costano circa 1,5 s, così la mappa parte già veloce);
 *  - per [Config.releaseAfterMs] dopo che la mappa è sparita dalla lente (una lente nera di un
 *    attimo non fa scendere e risalire il collegamento).
 * Mai con la lente nera o spenta oltre quella coda, mai se non è permesso ([Input.allowed]:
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
    )

    /** Perché il collegamento serve adesso; [NONE] = non serve. */
    enum class Why(val log: String) {
        MAP_ON_LENS("mappa sulla lente"),
        OPENING("apertura della lente per la mappa"),
        PREFETCH("mappa in arrivo"),
        TAIL("coda dopo la mappa"),
        NONE("non serve"),
    }

    data class Input(
        val nowMs: Long,
        val allowed: Boolean,
        val mapOnLens: Boolean,
        val opening: Boolean,
        /** Secondi al ritorno della mappa sulla lente, null = non si sa o non torna da sola. */
        val mapDueInS: Int? = null,
    )

    private var lastMapAt: Long? = null

    fun decide(i: Input): Why {
        if (!i.allowed) {
            lastMapAt = null
            return Why.NONE
        }
        if (i.mapOnLens) {
            lastMapAt = i.nowMs
            return Why.MAP_ON_LENS
        }
        if (i.opening) {
            lastMapAt = i.nowMs
            return Why.OPENING
        }
        if (i.mapDueInS != null && i.mapDueInS <= config.prefetchS) return Why.PREFETCH
        val last = lastMapAt
        if (last != null && i.nowMs - last < config.releaseAfterMs) return Why.TAIL
        lastMapAt = null
        return Why.NONE
    }

    fun reset() {
        lastMapAt = null
    }
}
