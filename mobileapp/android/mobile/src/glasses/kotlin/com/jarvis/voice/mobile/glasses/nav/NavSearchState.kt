package com.jarvis.voice.mobile.glasses.nav

/** Cosa dice la schermata Cerca sotto la casella: un caso per riga della tabella 5.4. */
sealed interface NavSearchStatus {
    /** Niente di scritto: preferiti e recenti. */
    data object Empty : NavSearchStatus
    /** Testo scritto: un carattere solo, oppure la ricerca parte fra poco ([NavSearchPolicy.PAUSE_MS]). */
    data object Waiting : NavSearchStatus
    /** Da sola non parte (testo corto, si sta cancellando, pausa interrotta): riga "Cerca ..." da toccare. */
    data object Manual : NavSearchStatus
    data object Loading : NavSearchStatus
    data object Results : NavSearchStatus
    data object NoResults : NavSearchStatus
    data object Offline : NavSearchStatus {
        override val blocked get() = true
    }
    /** Quota del giorno finita: torna a [resetAtMs] (epoch). */
    data class DayLimit(val resetAtMs: Long) : NavSearchStatus {
        override val blocked get() = true
    }
    data object MinuteLimit : NavSearchStatus {
        override val blocked get() = true
    }
    /** Ricerche automatiche di oggi finite: col tasto Cerca funziona. */
    data object AutoCapped : NavSearchStatus
    /** Chiave assente o rifiutata. */
    data object Unavailable : NavSearchStatus {
        override val blocked get() = true
    }
    /** Coordinate scritte nella casella: si va lì senza cercare. */
    data class Point(val point: GeoPoint) : NavSearchStatus

    /** Google adesso non risponde: sotto il messaggio si mostrano tutti i preferiti e i recenti. */
    val blocked: Boolean get() = false
}

/**
 * Si può cercare da soli? [blockedUntilMs] = quota del giorno finita secondo Google, torna allora
 * (epoch); null = non è quella.
 */
data class NavSearchGate(val autoAllowed: Boolean, val blockedUntilMs: Long? = null) {
    /** Cosa dire quando la ricerca automatica non può partire. */
    val closed: NavSearchStatus get() = blockedUntilMs?.let { NavSearchStatus.DayLimit(it) } ?: NavSearchStatus.AutoCapped
}

/**
 * Stato della ricerca e sue transizioni, senza Android né rete (test JVM): [NavSearchModel]
 * esegue le [Action]. Ogni ricerca ha un numero ([seq]): una risposta vecchia non copre mai il
 * testo nuovo. toString senza il testo cercato.
 */
data class NavSearchState(
    val text: String = "",
    val status: NavSearchStatus = NavSearchStatus.Empty,
    /**
     * Risultati a schermo; con [NavSearchStatus.Waiting] e [NavSearchStatus.Loading] sono quelli di
     * prima, attenuati. Mai quelli di un altro testo senza una ricerca in arrivo.
     */
    val places: List<NavPlace> = emptyList(),
    /** [NavSearchPolicy.key] dell'ultima ricerca partita o presa dalla cache. */
    val lastSearched: String = "",
    val seq: Int = 0,
) {
    override fun toString(): String = "NavSearchState(status=${status.javaClass.simpleName}, places=${places.size}, seq=$seq)"

    sealed interface Action {
        /** Aspetta [NavSearchPolicy.PAUSE_MS], poi [onPause] con [seq]. */
        data class Wait(val seq: Int) : Action
        data class Search(val text: String, val auto: Boolean, val seq: Int) : Action {
            override fun toString(): String = "Search(auto=$auto, seq=$seq)"
        }
    }

    data class Step(val state: NavSearchState, val action: Action? = null)

    /** Marco ha scritto [new]. [cached] = risultati ancora buoni per un testo, null se non ci sono. */
    fun onText(new: String, gate: NavSearchGate, cached: (String) -> List<NavPlace>?): Step {
        if (new == text) return Step(this)
        val next = seq + 1
        if (new.isBlank()) return Step(NavSearchState(text = new, seq = next))
        NavDestinations.parseCoordinates(new)?.let { return Step(NavSearchState(new, NavSearchStatus.Point(it), seq = next)) }
        val k = NavSearchPolicy.key(new)
        // Già cercato da poco: si vede subito, anche cancellando
        if (k.length >= NavSearchPolicy.MIN_MANUAL_CHARS) cached(new)?.let { return Step(copy(text = new, seq = next).found(it, k)) }
        // Stesso testo per la ricerca (uno spazio, una maiuscola): quello che c'è resta com'è, anche
        // se sta ancora caricando
        if (k.isNotEmpty() && k == lastSearched) return Step(copy(text = new))
        val typed = copy(text = new, status = NavSearchStatus.Waiting, seq = next, lastSearched = "")
        return when (NavSearchPolicy.auto(text, new, lastSearched, gate.autoAllowed)) {
            NavSearchPolicy.Auto.NO ->
                Step(typed.copy(places = emptyList(), status = if (NavSearchPolicy.manual(new)) NavSearchStatus.Manual else NavSearchStatus.Waiting))
            NavSearchPolicy.Auto.AFTER_PAUSE -> Step(typed, Action.Wait(next))
            NavSearchPolicy.Auto.CAPPED -> Step(typed.copy(status = gate.closed, places = emptyList()))
        }
    }

    /** Passata la pausa dopo [waited]; se intanto il testo è cambiato non fa niente. */
    fun onPause(waited: Int, gate: NavSearchGate): Step = when {
        waited != seq || status != NavSearchStatus.Waiting -> Step(this)
        NavSearchPolicy.key(text).length < NavSearchPolicy.MIN_AUTO_CHARS -> Step(this)
        !gate.autoAllowed -> Step(copy(status = gate.closed, places = emptyList()))
        else -> search(auto = true)
    }

    /**
     * Marco ha già scelto o è uscito e la richiesta non è ancora partita: non parte più. Chi torna
     * trova la riga "Cerca ...". Da chiamare solo con [NavSearchStatus.Waiting] o una
     * [NavSearchStatus.Loading] non ancora mandata a Google.
     */
    fun cancelled(): NavSearchState =
        if (status != NavSearchStatus.Waiting && status != NavSearchStatus.Loading) this
        else copy(
            status = if (NavSearchPolicy.manual(text)) NavSearchStatus.Manual else NavSearchStatus.Waiting,
            places = emptyList(), lastSearched = "", seq = seq + 1,
        )

    /** Tasto Cerca della tastiera, o Riprova. */
    fun onSearchKey(cached: (String) -> List<NavPlace>?): Step {
        val k = NavSearchPolicy.key(text)
        return when {
            status is NavSearchStatus.Point || !NavSearchPolicy.manual(text) -> Step(this)
            // La stessa ricerca è già partita o ha già risposto
            k == lastSearched && (status == NavSearchStatus.Loading || status == NavSearchStatus.Results) -> Step(this)
            else -> cached(text)?.let { Step(copy(seq = seq + 1).found(it, k)) } ?: search(auto = false)
        }
    }

    private fun search(auto: Boolean): Step {
        val next = seq + 1
        return Step(
            copy(status = NavSearchStatus.Loading, seq = next, lastSearched = NavSearchPolicy.key(text)),
            Action.Search(text, auto, next),
        )
    }

    /** Risposta della ricerca [of]: una più vecchia non conta. [resetAtMs] = quando torna la quota. */
    fun onResult(of: Int, result: NavSearchResult, resetAtMs: Long): NavSearchState = when {
        of != seq -> this
        result is NavSearchResult.Found -> found(result.places, lastSearched)
        result is NavSearchResult.Failed -> copy(
            places = emptyList(),
            status = when {
                result.quota == NavQuotaKind.DAY -> NavSearchStatus.DayLimit(resetAtMs)
                result.quota == NavQuotaKind.MINUTE || result.httpCode == 429 -> NavSearchStatus.MinuteLimit
                // Chiave rifiutata (Google risponde anche 400) o assente nella build
                result.httpCode in REFUSED || result.message == NavKeys.MISSING_KEY_MESSAGE -> NavSearchStatus.Unavailable
                else -> NavSearchStatus.Offline
            },
        )
        else -> this
    }

    private fun found(list: List<NavPlace>, key: String): NavSearchState =
        copy(places = list, lastSearched = key, status = if (list.isEmpty()) NavSearchStatus.NoResults else NavSearchStatus.Results)

    private companion object {
        val REFUSED = setOf(400, 401, 403)
    }
}

/** Preferiti e recenti che corrispondono al testo, senza rete. Puro. */
object NavLocalSearch {
    const val MAX = 5

    data class Found(val favorites: List<NavFavorite>, val recents: List<NavRecent>) {
        override fun toString(): String = "Found(${favorites.size}, ${recents.size})"
    }

    /** Ogni parola scritta comincia una parola di nome, sinonimi o indirizzo; senza testo, tutti. */
    fun find(text: String, favorites: List<NavFavorite>, recents: List<NavRecent>): Found {
        val words = NavSearchPolicy.key(text).split(' ').filter { it.isNotEmpty() }
        fun hit(vararg texts: String): Boolean {
            val have = texts.flatMap { NavSearchPolicy.key(it).split(' ') }
            return words.all { w -> have.any { it.startsWith(w) } }
        }
        val favs = favorites.filter { hit(it.name, it.address, *it.aliases.toTypedArray()) }
        val recs = recents.filter { r -> hit(r.name, r.address) && favorites.none { same(it, r) } }
        return if (words.isEmpty()) Found(favs, recs) else Found(favs.take(MAX), recs.take(MAX))
    }

    /** Risultati di Google senza quelli già mostrati sopra, fra preferiti e recenti. */
    fun rest(places: List<NavPlace>, local: Found): List<NavPlace> {
        val shown = local.favorites.mapNotNullTo(HashSet()) { it.placeId } + local.recents.mapNotNull { it.placeId }
        return places.filter { it.placeId !in shown }.distinctBy { it.placeId }
    }

    private fun same(f: NavFavorite, r: NavRecent): Boolean =
        if (r.placeId != null) f.placeId == r.placeId else f.placeId == null && f.point == r.point
}
