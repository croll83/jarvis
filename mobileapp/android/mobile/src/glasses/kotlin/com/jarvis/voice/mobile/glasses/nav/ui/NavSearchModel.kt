package com.jarvis.voice.mobile.glasses.nav.ui

import android.app.Activity
import android.app.Application
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.jarvis.voice.mobile.glasses.PhoneGeo
import com.jarvis.voice.mobile.glasses.nav.GeoPoint
import com.jarvis.voice.mobile.glasses.nav.Nav
import com.jarvis.voice.mobile.glasses.nav.NavDestinations
import com.jarvis.voice.mobile.glasses.nav.NavFavorite
import com.jarvis.voice.mobile.glasses.nav.NavFavoriteType
import com.jarvis.voice.mobile.glasses.nav.NavFavoritesStore
import com.jarvis.voice.mobile.glasses.nav.NavGuidance
import com.jarvis.voice.mobile.glasses.nav.NavModeRule
import com.jarvis.voice.mobile.glasses.nav.NavPlace
import com.jarvis.voice.mobile.glasses.nav.NavPrefs
import com.jarvis.voice.mobile.glasses.nav.NavRecent
import com.jarvis.voice.mobile.glasses.nav.NavRecents
import com.jarvis.voice.mobile.glasses.nav.NavSearchCache
import com.jarvis.voice.mobile.glasses.nav.NavSearchOptions
import com.jarvis.voice.mobile.glasses.nav.NavSearchPolicy
import com.jarvis.voice.mobile.glasses.nav.NavSearchResult
import com.jarvis.voice.mobile.glasses.nav.NavSearchState
import com.jarvis.voice.mobile.glasses.nav.NavSearchStatus
import com.jarvis.voice.mobile.glasses.nav.NavStart
import com.jarvis.voice.mobile.glasses.nav.NavTarget
import com.jarvis.voice.mobile.glasses.nav.NavTravelMode
import com.jarvis.voice.mobile.glasses.nav.NavTrip
import com.jarvis.voice.mobile.glasses.nav.NavTripClient
import com.jarvis.voice.mobile.glasses.nav.NavTrips
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Posizione del telefono per distanze, percorsi e ricerche vicine. */
internal enum class NavPosition { UNKNOWN, READY, NO_PERMISSION, OFF, NO_FIX }

/** Preferito in modifica nel foglio: [base] senza id = nuovo. toString senza dati personali. */
internal data class FavoriteDraft(
    val base: NavFavorite,
    val name: String,
    val type: NavFavoriteType,
    /** "Precisione 12 m", vuota se non serve. */
    val note: String = "",
    /** Il nome c'è già: si può sostituire [duplicate]. */
    val duplicate: NavFavorite? = null,
    val failed: Boolean = false,
    /** Aperto dalla ricerca dei preferiti: salvato, si torna alle impostazioni. */
    val closesSearch: Boolean = false,
    val typeChosen: Boolean = false,
) {
    val isNew: Boolean get() = base.id.isEmpty()

    /** Nome cambiato; finché Marco non sceglie l'icona di un preferito nuovo, la suggerisce il nome. */
    fun named(new: String) = copy(
        name = new, duplicate = null, failed = false,
        type = if (isNew && !typeChosen) NavFavoriteType.guess(new) else type,
    )

    override fun toString(): String = "FavoriteDraft(new=$isNew)"
}

/** Avvia in attesa dei controlli ([NavStart]). */
internal data class StartRequest(
    val target: NavTarget,
    val mode: NavTravelMode,
    val changeConfirmed: Boolean = false,
    val termsAsked: Boolean = false,
    /** Ogni tocco su Avvia è una richiesta nuova, anche con lo stesso posto. */
    val at: Long = SystemClock.elapsedRealtime(),
)

/**
 * Stato di ricerca, scheda del posto e avvio (DESIGN-ux-app.md 6.1): vive quanto l'Activity e
 * sopravvive alla piega del telefono. Testo e posti non finiscono mai nello stato salvato da
 * Android né nei log. Tutto sul thread principale; la rete e la posizione vanno su IO.
 *
 * La logica della ricerca è in [NavSearchState], qui si eseguono le sue azioni. Una ricerca partita
 * non si annulla: è già pagata, e la risposta resta in cache anche se il testo è cambiato.
 */
internal class NavSearchModel(app: Application) : AndroidViewModel(app) {

    private val prefs = NavPrefs(app)
    private val quota = Nav.quota(app)
    private val destinations = NavDestinations(app)
    private val cache = NavSearchCache(SystemClock::elapsedRealtime)
    val favorites: NavFavoritesStore = Nav.favorites(app)

    var search by mutableStateOf(NavSearchState())
        private set
    var position by mutableStateOf(NavPosition.UNKNOWN)
        private set
    var here by mutableStateOf<GeoPoint?>(null)
        private set

    /** Quando è stata letta [here]: troppo vecchia, non vale una richiesta di percorso. */
    private var hereAt = 0L
    private var pauseJob: Job? = null
    private var positionJob: Job? = null

    /** Numero dell'ultima ricerca mandata davvero a Google. */
    private var sentSeq = -1

    // ── ricerca ───────────────────────────────────────────────────────────

    /** Ricerca nuova, dalla home o da "Aggiungi". */
    fun resetSearch() {
        pauseJob?.cancel()
        // Il numero va avanti: la risposta di una ricerca di prima non compare in questa
        search = NavSearchState(seq = search.seq + 1)
        recents = recentsStore.items.value
        recentsNotice = null
        changing = null
        clearStart()
    }

    fun onText(text: String) {
        run(search.onText(text, quota.searchGate(), ::cached))
        recents = recentsStore.items.value
    }

    /**
     * Posto già scelto, o schermata lasciata: una ricerca non ancora mandata non parte più (costa una
     * delle 100 del giorno). Quella già partita continua: è pagata, e i risultati servono tornando.
     */
    fun dropPendingSearch() {
        val unsent = search.status == NavSearchStatus.Loading && sentSeq != search.seq
        if (search.status != NavSearchStatus.Waiting && !unsent) return
        pauseJob?.cancel()
        search = search.cancelled()
    }

    fun onSearchKey() = run(search.onSearchKey(::cached))

    private fun cached(text: String): List<NavPlace>? = cache.get(text, here)

    private fun run(step: NavSearchState.Step) {
        if (step.state.seq != search.seq) pauseJob?.cancel()
        search = step.state
        when (val a = step.action) {
            is NavSearchState.Action.Wait -> pauseJob = viewModelScope.launch {
                delay(NavSearchPolicy.PAUSE_MS)
                run(search.onPause(a.seq, quota.searchGate()))
            }
            is NavSearchState.Action.Search -> viewModelScope.launch {
                // La posizione appena chiesta arriva entro due secondi: i risultati sono quelli vicini
                positionJob?.join()
                // Nell'attesa il testo è cambiato o il posto è già stato scelto: niente da chiedere
                if (search.seq != a.seq) return@launch
                sentSeq = a.seq
                val near = here
                val r = destinations.search(a.text, near, NavSearchOptions(pageSize = NavSearchPolicy.PHONE_PAGE_SIZE), a.auto)
                if (r is NavSearchResult.Found) cache.put(a.text, near, r.places)
                search = search.onResult(a.seq, r, quota.resetAtMs())
            }
            null -> {}
        }
    }

    // ── recenti ───────────────────────────────────────────────────────────

    private val recentsStore: NavRecents = Nav.recents(app)

    /**
     * Recenti come li mostra la ricerca: cambiano scrivendo o ricominciando, non aprendo un posto. A
     * Fold aperto l'elenco sta accanto alla scheda e il posto toccato non deve saltare in cima.
     */
    var recents: List<NavRecent> by mutableStateOf(recentsStore.items.value)
        private set

    /** "Recenti cancellati", con Annulla: qui, così sopravvive alla piega del telefono. */
    var recentsNotice: TimedNotice? by mutableStateOf(null)

    fun clearRecents() {
        val old = recentsStore.items.value
        recentsStore.clear()
        recents = emptyList()
        recentsNotice = TimedNotice("Recenti cancellati", "Annulla") {
            recentsStore.restore(old)
            recents = recentsStore.items.value
        }
    }

    // ── posizione ─────────────────────────────────────────────────────────

    /** La scheda di un posto è a schermo: solo allora la posizione nuova chiede il percorso. */
    private var sheetOpen = false

    /** Legge la posizione: il punto della guida se è in corso, altrimenti quella del telefono. */
    fun refreshPosition(sheetOpen: Boolean = this.sheetOpen) {
        this.sheetOpen = sheetOpen
        val app = getApplication<Application>()
        val engine = Nav.engine(app)
        val guided = engine.location.value?.point?.takeIf { NavGuidance.isActive(engine.state.value) }
        when {
            guided != null -> onPosition(guided, NavPosition.READY)
            PhoneGeo.permission(app) == PhoneGeo.Permission.NONE -> onPosition(null, NavPosition.NO_PERMISSION)
            !PhoneGeo.locationEnabled(app) -> onPosition(null, NavPosition.OFF)
            positionJob?.isActive == true -> {}
            else -> positionJob = viewModelScope.launch {
                val g = withContext(Dispatchers.IO) { PhoneGeo.forNav(app) }
                when {
                    g != null -> onPosition(GeoPoint(g.lat, g.lon), NavPosition.READY)
                    // Senza un fix nuovo resta l'ultimo punto letto, buono per le distanze
                    here != null -> position = NavPosition.READY
                    else -> onPosition(null, NavPosition.NO_FIX)
                }
            }
        }
    }

    private fun onPosition(point: GeoPoint?, state: NavPosition) {
        here = point
        hereAt = SystemClock.elapsedRealtime()
        position = state
        trips = trips.valid(point, hereAt)
        if (sheetOpen && target != null) updateMode()
    }

    // ── posto aperto ──────────────────────────────────────────────────────

    var target by mutableStateOf<NavTarget?>(null)
        private set
    var mode by mutableStateOf(NavTravelMode.DRIVING)
        private set
    private var modeTouched = false
    /** Percorsi già chiesti per il posto aperto; gli altri mezzi mostrano la stima. */
    private var trips by mutableStateOf(NavTrips())
    var loadingTrips by mutableStateOf<Set<NavTravelMode>>(emptySet())
        private set

    /** [fromSearch] = finisce fra i recenti (non i preferiti, che sono già a portata di mano). */
    fun open(t: NavTarget, fromSearch: Boolean) {
        dropPendingSearch()
        if (fromSearch && t.favoriteId == null) recentsStore.add(t.name, t.address, t.placeId, t.point)
        if (t != target) {
            target = t
            trips = NavTrips()
            loadingTrips = emptySet()
            // L'avvio e il suo messaggio erano di un altro posto
            clearStart()
        }
        modeTouched = false
        updateMode()
    }

    /** Distanza in linea d'aria dal posto aperto, null senza posizione. */
    fun distanceTo(point: GeoPoint?): Int? {
        val h = here ?: return null
        return point?.let { NavModeRule.distanceM(h, it) }
    }

    /** Mezzo di partenza, se Marco non l'ha cambiato, e il suo percorso. */
    private fun updateMode() {
        if (!modeTouched) mode = NavStart.mode(prefs.preferredMode, distanceTo(target?.point))
        requestTrip(mode)
    }

    fun selectMode(m: NavTravelMode) {
        modeTouched = true
        mode = m
        requestTrip(m)
    }

    /** Il percorso calcolato da qui poco fa, o la stima; null senza posizione. */
    fun trip(m: NavTravelMode): NavTrip? =
        trips.get(m, here, SystemClock.elapsedRealtime()) ?: distanceTo(target?.point)?.let { NavTripClient.estimate(it, m) }

    private fun requestTrip(m: NavTravelMode) {
        val t = target ?: return
        val from = here ?: return
        val to = t.point ?: return
        if (m in loadingTrips || trips.get(m, here, SystemClock.elapsedRealtime()) != null) return
        // Posizione vecchia: prima si rilegge, poi onPosition chiede il percorso
        if (SystemClock.elapsedRealtime() - hereAt > FRESH_MS) return refreshPosition(sheetOpen = true)
        loadingTrips = loadingTrips + m
        viewModelScope.launch {
            val trip = Nav.trips(getApplication()).trip(from, to, t.placeId.orEmpty(), m)
            if (target == t) {
                trips = trips.with(m, trip, from, SystemClock.elapsedRealtime())
                loadingTrips = loadingTrips - m
            }
        }
    }

    // ── avvio ─────────────────────────────────────────────────────────────

    var start by mutableStateOf<StartRequest?>(null)
    /** Dialogo aperto per quello che manca. */
    var startNeed by mutableStateOf<NavStart.Need?>(null)
    var startMessage by mutableStateOf<String?>(null)

    /** I termini di Google stanno arrivando: con la rete lenta il dialogo può metterci parecchi secondi. */
    var openingTerms by mutableStateOf(false)
        private set
    private var termsJob: Job? = null

    /** Mostra i termini una volta sola, anche premendo di nuovo mentre il dialogo arriva. */
    fun showTerms(activity: Activity, onResult: (Boolean) -> Unit) {
        if (openingTerms) return
        openingTerms = true
        // L'Activity può essere ricreata prima della risposta: dopo un minuto si può richiedere
        termsJob = viewModelScope.launch {
            delay(TERMS_WAIT_MS)
            openingTerms = false
        }
        Nav.engine(activity).showTerms(activity) { accepted ->
            termsJob?.cancel()
            viewModelScope.launch {
                // L'SDK registra la risposta poco dopo averla data
                var tries = 0
                while (accepted && !Nav.engine(activity).termsAccepted() && tries++ < 10) delay(200)
                openingTerms = false
                onResult(accepted)
            }
        }
    }

    fun clearStart(message: String? = null) {
        start = null
        startNeed = null
        startMessage = message
    }

    // ── preferiti ─────────────────────────────────────────────────────────

    var draft by mutableStateOf<FavoriteDraft?>(null)

    /** Avviso con Annulla sotto l'elenco dei preferiti: sopravvive alla piega e al ritorno da Cerca. */
    var favoriteNotice: TimedNotice? by mutableStateOf(null)

    /** "Scrivi le coordinate": quello che si sta scrivendo, null = dialogo chiuso. Mai nello stato salvato. */
    var coordinates by mutableStateOf<String?>(null)

    /** "Cambia posto": il preferito per cui si sta cercando un posto nuovo. */
    var changing by mutableStateOf<NavFavorite?>(null)

    /** Porta [changing] a [t]; false se Google non dà la posizione di [t]. */
    fun changePlace(t: NavTarget): Boolean {
        val old = changing ?: return false
        val p = t.point ?: return false
        dropPendingSearch()
        val done = favorites.movePlace(old.id, p, t.address, t.placeId)
        favoriteNotice =
            if (done == null) TimedNotice("Non sono riuscito a cambiare il posto", null)
            else TimedNotice("\"${old.name}\": posto cambiato", "Annulla") { favorites.movePlace(old.id, old.point, old.address, old.placeId) }
        changing = null
        return true
    }

    fun edit(f: NavFavorite) {
        draft = FavoriteDraft(f, f.name, f.type)
    }

    /** Preferito nuovo da [t]; senza coordinate non si può salvare (Google non le ha date). */
    fun draftFrom(t: NavTarget, note: String = "", closesSearch: Boolean = false): Boolean {
        val f = favoriteOf(t) ?: return false
        dropPendingSearch()
        draft = FavoriteDraft(f, f.name, f.type, note, closesSearch = closesSearch)
        return true
    }

    fun favoriteOf(t: NavTarget): NavFavorite? {
        val p = t.point ?: return null
        // "Punto indicato" non è un nome da dire a Jarvis: lo scrive Marco
        val name = if (t.name == NavTarget.POINT_NAME) "" else t.name
        // Icona neutra: "Ufficio Postale" o "Casa della Pizza" non sono il lavoro né la casa di Marco
        return NavFavorite(name, p, address = t.address, placeId = t.placeId)
    }

    /** Salva la bozza; true = fatto (la bozza si chiude), false = resta aperta con il motivo. */
    fun saveDraft(replace: Boolean): Boolean {
        val d = draft ?: return false
        val r = if (d.isNew) favorites.add(d.base.copy(name = d.name, type = d.type), replace)
        else favorites.update(d.base.id, d.name, d.type, replace)
        when (r) {
            is NavFavoritesStore.SaveResult.Saved -> {
                draft = null
                return true
            }
            is NavFavoritesStore.SaveResult.Duplicate -> draft = d.copy(duplicate = r.existing, failed = false)
            NavFavoritesStore.SaveResult.Failed -> draft = d.copy(duplicate = null, failed = true)
        }
        return false
    }

    private companion object {
        const val FRESH_MS = 2 * 60_000L
        const val TERMS_WAIT_MS = 60_000L
    }
}
