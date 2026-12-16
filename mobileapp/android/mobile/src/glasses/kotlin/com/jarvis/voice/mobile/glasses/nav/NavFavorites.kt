package com.jarvis.voice.mobile.glasses.nav

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Tipo di preferito: decide l'icona e il ripiego di "portami a casa" e "al lavoro". */
enum class NavFavoriteType(val wire: String, val label: String) {
    HOME("home", "Casa"),
    WORK("work", "Lavoro"),
    FAMILY("family", "Famiglia"),
    SCHOOL("school", "Scuola"),
    SPORT("sport", "Sport"),
    SHOP("shop", "Negozio"),
    OTHER("other", "Altro"),
    ;

    companion object {
        fun fromWire(value: String?): NavFavoriteType? = entries.firstOrNull { it.wire == value }

        /** Tipo ricavato dalla prima parola del nome: "Casa Albani" = Casa, "Ufficio" = Lavoro. */
        fun guess(name: String): NavFavoriteType = when (NavDestinations.normalize(name).substringBefore(' ')) {
            "casa" -> HOME
            "lavoro", "ufficio" -> WORK
            else -> OTHER
        }
    }
}

/**
 * Un preferito: nome (quello che si dice a Jarvis), sinonimi, coordinate e, dalla 0.9.0, [id],
 * [type], [address] e [placeId] (DESIGN-ux-app.md 6.3). toString senza dati personali.
 */
data class NavFavorite(
    val name: String,
    val point: GeoPoint,
    val aliases: List<String> = emptyList(),
    val id: String = "",
    val type: NavFavoriteType = NavFavoriteType.OTHER,
    val address: String = "",
    val placeId: String? = null,
) {
    override fun toString(): String = "NavFavorite(type=${type.wire}, aliases=${aliases.size}, place=${placeId != null})"

    /** Con l'id del posto Google sceglie l'ingresso, altrimenti le coordinate come nella 0.8.0. */
    fun destination(): NavDestination =
        if (placeId.isNullOrBlank()) NavDestination.Coordinates(point, name) else NavDestination.Place(placeId, name)
}

/**
 * Preferiti in JSON: lo stesso elenco della 0.8.0 (`name`, `lat`, `lng`, `aliases`) con campi in più
 * facoltativi (`id`, `type`, `address`, `place_id`), che la 0.8.0 ignora.
 */
object NavFavoritesJson {

    /** [dropped] = voci saltate perché senza nome o senza coordinate valide. */
    class Parsed(val items: List<NavFavorite>, val dropped: Int)

    /** null = testo illeggibile (non è un elenco, oppure nessuna voce valida fra quelle che ci sono). */
    fun parse(json: String): Parsed? {
        if (json.isBlank()) return Parsed(emptyList(), 0)
        val arr = runCatching { JSONArray(json) }.getOrNull() ?: return null
        val items = (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let(::item) }
        if (items.isEmpty() && arr.length() > 0) return null
        return Parsed(items, arr.length() - items.size)
    }

    private fun item(o: JSONObject): NavFavorite? {
        val name = text(o, "name").takeIf { it.isNotBlank() } ?: return null
        val lat = o.optDouble("lat", Double.NaN)
        val lng = o.optDouble("lng", Double.NaN)
        if (!lat.isFinite() || !lng.isFinite()) return null
        val aliases = o.optJSONArray("aliases")?.let { a -> (0 until a.length()).map { a.optString(it) } }
            ?.filter { it.isNotBlank() }.orEmpty()
        return NavFavorite(
            name, GeoPoint(lat, lng), aliases,
            id = text(o, "id"),
            type = NavFavoriteType.fromWire(text(o, "type")) ?: NavFavoriteType.guess(name),
            address = text(o, "address"),
            placeId = text(o, "place_id").takeIf { it.isNotBlank() },
        )
    }

    private fun text(o: JSONObject, key: String): String = if (o.isNull(key)) "" else o.optString(key)

    fun write(list: List<NavFavorite>): String = JSONArray().apply {
        list.forEach { f ->
            put(JSONObject().put("name", f.name).put("lat", f.point.lat).put("lng", f.point.lng)
                .put("aliases", JSONArray(f.aliases)).put("type", f.type.wire).apply {
                    if (f.id.isNotEmpty()) put("id", f.id)
                    if (f.address.isNotEmpty()) put("address", f.address)
                    f.placeId?.let { put("place_id", it) }
                })
        }
    }.toString()
}

/**
 * Preferiti, istanza unica del processo ([Nav.favorites]): la leggono insieme home, ricerca,
 * impostazioni e navigazione a voce. Logica pura su [NavStorage], test JVM.
 *
 * Alla creazione legge l'elenco e, se viene dalla 0.8.0, lo migra (6.3): prima la copia in
 * [KEY_BACKUP], poi gli id e i tipi; se la copia non si scrive non tocca niente. Un JSON illeggibile
 * si copia e non si riscrive finché Marco non aggiunge un preferito. L'ordine dell'elenco è quello a
 * schermo. I nomi sono unici (dopo [NavDestinations.normalize]).
 *
 * Nomi e coordinate MAI nei log.
 */
class NavFavoritesStore(
    private val storage: NavStorage,
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {
    /** [unreadable] = quelli salvati non si leggono (ce n'è una copia). */
    data class State(val items: List<NavFavorite>, val unreadable: Boolean = false) {
        override fun toString(): String = "State(items=${items.size}, unreadable=$unreadable)"
    }

    sealed interface SaveResult {
        data class Saved(val favorite: NavFavorite) : SaveResult
        /** C'è già [existing] con lo stesso nome: si rifà con `replace = true` o si cambia nome. */
        data class Duplicate(val existing: NavFavorite) : SaveResult
        /** Non scritto su disco, oppure il preferito da modificare non c'è più. */
        data object Failed : SaveResult
    }

    /** Preferito tolto e il posto che aveva, per [restore]. */
    data class Removed(val favorite: NavFavorite, val index: Int)

    private val lock = Any()
    private val _state = MutableStateFlow(load())
    val state: StateFlow<State> = _state.asStateFlow()
    val items: List<NavFavorite> get() = _state.value.items

    // ── lettura e migrazione ──────────────────────────────────────────────

    private fun load(): State {
        val json = storage.get(KEY).orEmpty()
        val parsed = NavFavoritesJson.parse(json)
        if (parsed == null) {
            backupUnreadable(json)
            return State(emptyList(), unreadable = true)
        }
        val items = parsed.items
        val ids = items.map { it.id }
        val upToDate = parsed.dropped == 0 && ids.none { it.isEmpty() } && ids.toSet().size == ids.size
        if (upToDate) return State(items)
        // Prima la copia: senza, l'elenco resta com'è e si riprova al prossimo avvio
        val safe = storage.get(KEY_BACKUP) != null || storage.put(KEY_BACKUP, json)
        val seen = HashSet<String>()
        val migrated = items.map { f -> if (f.id.isNotEmpty() && seen.add(f.id)) f else f.copy(id = newId().also(seen::add)) }
        if (safe) storage.put(KEY, NavFavoritesJson.write(migrated))
        // Gli id servono comunque a schermo, anche se non sono ancora su disco
        return State(migrated)
    }

    /**
     * Copia del JSON illeggibile: in [KEY_BACKUP], o in [KEY_BACKUP_UNREADABLE] se lì c'è già la copia
     * buona della migrazione, che non si sovrascrive mai.
     */
    private fun backupUnreadable(json: String): Boolean {
        val old = storage.get(KEY_BACKUP)
        return when {
            old == json || storage.get(KEY_BACKUP_UNREADABLE) == json -> true
            old == null -> storage.put(KEY_BACKUP, json)
            else -> storage.put(KEY_BACKUP_UNREADABLE, json)
        }
    }

    private fun commit(items: List<NavFavorite>): Boolean {
        // L'originale illeggibile si sovrascrive solo se la copia c'è davvero
        if (_state.value.unreadable && !backupUnreadable(storage.get(KEY).orEmpty())) return false
        if (!storage.put(KEY, NavFavoritesJson.write(items))) return false
        _state.value = State(items)
        return true
    }

    // ── modifiche ─────────────────────────────────────────────────────────

    /**
     * Aggiunge [fav] in fondo, con un id suo. Se il nome c'è già: [SaveResult.Duplicate], oppure con
     * [replace] prende il posto dell'altro.
     */
    fun add(fav: NavFavorite, replace: Boolean = false): SaveResult = synchronized(lock) {
        val clean = fav.copy(name = fav.name.trim(), id = newId())
        if (clean.name.isEmpty()) return SaveResult.Failed
        val list = items.toMutableList()
        val same = list.indexOfFirst { sameName(it.name, clean.name) }
        when {
            same < 0 -> list += clean
            !replace -> return SaveResult.Duplicate(list[same])
            else -> list[same] = clean
        }
        if (commit(list)) SaveResult.Saved(clean) else SaveResult.Failed
    }

    /** Cambia nome e tipo del preferito [id]; con [replace] quello che aveva già quel nome sparisce. */
    fun update(id: String, name: String, type: NavFavoriteType, replace: Boolean = false): SaveResult = synchronized(lock) {
        val old = items.firstOrNull { it.id == id } ?: return SaveResult.Failed
        val fav = old.copy(name = name.trim(), type = type)
        if (fav.name.isEmpty()) return SaveResult.Failed
        val same = items.firstOrNull { it.id != id && sameName(it.name, fav.name) }
        if (same != null && !replace) return SaveResult.Duplicate(same)
        val list = items.filterNot { it.id == same?.id }.map { if (it.id == id) fav else it }
        if (commit(list)) SaveResult.Saved(fav) else SaveResult.Failed
    }

    /** "Cambia posto": nome, icona e sinonimi restano, cambia dove porta. null se non c'è o non si scrive. */
    fun movePlace(id: String, point: GeoPoint, address: String, placeId: String?): NavFavorite? = synchronized(lock) {
        val old = items.firstOrNull { it.id == id } ?: return null
        val fav = old.copy(point = point, address = address, placeId = placeId?.takeIf { it.isNotBlank() })
        if (commit(items.map { if (it.id == id) fav else it })) fav else null
    }

    /** Toglie il preferito [id]; null se non c'è (o non si riesce a scrivere). */
    fun remove(id: String): Removed? = synchronized(lock) {
        val i = items.indexOfFirst { it.id == id }
        if (i < 0) return null
        val r = Removed(items[i], i)
        if (commit(items.filterIndexed { n, _ -> n != i })) r else null
    }

    /** Rimette un preferito tolto dov'era. false se intanto c'è di nuovo, o c'è un altro con quel nome. */
    fun restore(removed: Removed): Boolean = synchronized(lock) {
        val f = removed.favorite
        if (items.any { it.id == f.id || sameName(it.name, f.name) }) return false
        commit(items.toMutableList().apply { add(removed.index.coerceIn(0, size), f) })
    }

    /** Sposta [id] di [delta] posti (-1 = su). false se è già in cima o in fondo. */
    fun move(id: String, delta: Int): Boolean = synchronized(lock) {
        val from = items.indexOfFirst { it.id == id }
        val to = from + delta
        if (from < 0 || delta == 0 || to !in items.indices) return false
        commit(items.toMutableList().apply { add(to, removeAt(from)) })
    }

    fun byId(id: String?): NavFavorite? = id?.let { want -> items.firstOrNull { it.id == want } }

    /** Il preferito che è quel posto: stesso id di Google, oppure (senza id) le stesse coordinate. */
    fun findPlace(placeId: String?, point: GeoPoint?): NavFavorite? =
        if (!placeId.isNullOrBlank()) items.firstOrNull { it.placeId == placeId }
        else point?.let { p -> items.firstOrNull { it.placeId == null && NavModeRule.distanceM(it.point, p) <= SAME_POINT_M } }

    companion object {
        const val KEY = "favorites"
        /** Elenco di prima della migrazione: mai cancellato nella 0.9.0. */
        const val KEY_BACKUP = "favorites_v1_backup"
        /** Elenco illeggibile trovato quando [KEY_BACKUP] c'era già. */
        const val KEY_BACKUP_UNREADABLE = "favorites_unreadable_backup"
        /** Due punti senza id più vicini di così sono lo stesso posto. */
        const val SAME_POINT_M = 15

        fun sameName(a: String, b: String): Boolean = key(a) == key(b)

        /** Nomi senza lettere latine (altri alfabeti): si confrontano come sono scritti. */
        private fun key(name: String): String = NavDestinations.normalize(name).ifEmpty { name.trim().lowercase() }
    }
}
