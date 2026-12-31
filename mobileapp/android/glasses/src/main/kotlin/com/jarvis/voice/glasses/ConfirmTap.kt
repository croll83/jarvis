package com.jarvis.voice.glasses

/**
 * Conferma a tocco in corso (C3), dell'hub o dell'orchestrator (comandi veloci): richiesta e rinnovo,
 * comparsa sulla lente, fine, eco del gesto. Solo stato, testabile in JVM; [now] è l'orologio.
 */
class ConfirmTap(private val now: () -> Long) {

    /**
     * Id, testo, scadenza, fuoco (iniziale su Conferma: un pinch conferma), arrivo della richiesta,
     * comparsa sulla lente ([shownAt], 0 = mai: [ConfirmFocus.tooEarly] si conta da lì).
     */
    class Request(val id: String, val text: String, @Volatile var until: Long, val at: Long) {
        @Volatile var focus = ConfirmFocus.INITIAL
        @Volatile var shownAt = 0L
    }

    @Volatile var current: Request? = null
    /** Id della conferma che è DAVVERO sulla lente adesso, null = c'è altro o niente. */
    @Volatile var onLensId: String? = null
    /** Ultima risposta con un gesto, o conferma sparita: un tocco singolo subito dopo è un'eco. */
    @Volatile var answeredAt = 0L

    /** Conferma chiesta. Stesso id e testo = rinnovo: la card è già sulla lente, cambia solo la scadenza. */
    fun request(id: String, text: String, ttlMs: Long): Request {
        val t = now()
        current?.takeIf { it.id == id && it.text == text }?.let { it.until = t + ttlMs; return it }
        onLensId = null   // la comparsa si conta da questa card
        return Request(id, text, t + ttlMs, t).also { current = it }
    }

    /** La card di [r] è arrivata sulla lente. true = compare adesso, non è un cambio di fuoco. */
    fun shown(r: Request): Boolean {
        val first = onLensId != r.id
        if (first) r.shownAt = now()
        onLensId = r.id
        return first
    }

    /** Il gesto arrivato a [at] vale come risposta: conferma sulla lente già da un po' ([ConfirmFocus.ARM_MS]). */
    fun accepts(at: Long): Boolean =
        current?.let { ConfirmFocus.acceptsSingleTap(onLensId == it.id, it.shownAt, at) } == true

    /**
     * Conferma finita senza un gesto (voce, scadenza, richiesta chiusa). [turn] = fuori dalla live: un
     * pinch partito verso la card appena sparita fermerebbe il turno, quindi conta come eco.
     */
    fun remove(turn: Boolean) {
        current = null
        if (turn) answeredAt = now()
    }

    /** Un tocco singolo adesso è l'eco dell'ultima risposta. */
    fun isEcho(): Boolean = now() - answeredAt in 0 until ConfirmFocus.ECHO_MS
}
