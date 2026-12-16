package com.jarvis.voice.glasses

/**
 * Cosa c'è davvero sulla lente durante la navigazione (0.7.4, DESIGN-navigazione.md sezione 11):
 * l'ultima card mandata con la sessione pronta, non la decisione dell'arbitro. Serve a "Hey Meta,
 * avvia app Jarvis": la live parte solo se la mappa (piena, piccola, banda della live o "Sei
 * arrivato") era sulla lente; con la lente spenta, nera, nascosta o contesa torna la mappa. Nel
 * P2 del 15/12 alle 18:08 e 18:09 la live è partita con la lente nera o spenta perché si guardava
 * la decisione ("livello NAV"), non la lente. Serve anche al collegamento veloce ([mapNow]).
 *
 * Meta AI prende la lente appena sente "Hey Meta", 2-4 s prima che arrivi il nostro primo segnale
 * (intent o LaunchApp): una mappa tolta da fuori mentre la volevamo ancora conta come vista per
 * [lookbackMs] ([mapRecently]). Una mappa tolta da noi (lente nera, spenta fra le manovre, un'altra
 * card) non conta.
 *
 * Sincronizzata: il pilota della lente scrive, il thread principale (HeyMeta) legge.
 */
class NavLensVisibility {

    enum class Shown { NONE, MAP, DARK, OTHER }

    private var shown = Shown.NONE
    /** Mappa tolta da fuori (sessione caduta) mentre la volevamo: da qui conta ancora per il lookback. */
    private var mapLostAt: Long? = null
    /** La lente è andata giù mentre era nera, e da allora niente di nuovo. */
    private var darkLost = false

    /** Card mandata alla lente a [nowMs]: mappa (anche banda o arrivo), lente nera, altro. */
    @Synchronized
    fun onShown(nowMs: Long, what: Shown) {
        shown = what
        darkLost = false
        if (what != Shown.NONE) mapLostAt = null
    }

    /**
     * Lente non più su a [nowMs] (sessione non pronta, lente spenta). [mapStillWanted] = l'arbitro
     * voleva ancora la mappa, cioè l'ha tolta qualcun altro (Meta AI, gli occhiali).
     */
    @Synchronized
    fun onLensDown(nowMs: Long, mapStillWanted: Boolean) {
        if (shown == Shown.MAP && mapStillWanted) mapLostAt = nowMs
        else if (shown != Shown.NONE) mapLostAt = null
        if (shown != Shown.NONE) darkLost = shown == Shown.DARK
        shown = Shown.NONE
    }

    /** Sessione riaperta: una caduta da qui in poi non è più quella della lente nera. */
    @Synchronized
    fun onOpened() {
        darkLost = false
    }

    /**
     * La lente è nera, o lo era quando è andata giù: chi riceve la caduta (1,5 s dopo, verifica di
     * GlassesSession) la tratta come "già spenta" ([DefaultNavLensRecovery.onDarkLost]).
     */
    @Synchronized
    fun darkNowOrLost(): Boolean = shown == Shown.DARK || darkLost

    /** La mappa è sulla lente adesso. */
    @Synchronized
    fun mapNow(): Boolean = shown == Shown.MAP

    /** Lente nera adesso (sessione aperta, niente da vedere). */
    @Synchronized
    fun darkNow(): Boolean = shown == Shown.DARK

    /** Sulla lente un'altra card (domanda, conferma, avviso), sessione aperta. */
    @Synchronized
    fun otherNow(): Boolean = shown == Shown.OTHER

    /** La mappa è sulla lente, o l'ha tolta qualcun altro da al più [lookbackMs]. */
    @Synchronized
    fun mapRecently(nowMs: Long, lookbackMs: Long): Boolean =
        shown == Shown.MAP || mapLostAt?.let { nowMs - it in 0..lookbackMs } == true

    /** Da quanto la mappa è stata tolta da fuori, null = non lo è stata (per il log). */
    @Synchronized
    fun lostAgoMs(nowMs: Long): Long? = mapLostAt?.let { nowMs - it }

    @Synchronized
    fun reset() {
        shown = Shown.NONE
        mapLostAt = null
        darkLost = false
    }
}
