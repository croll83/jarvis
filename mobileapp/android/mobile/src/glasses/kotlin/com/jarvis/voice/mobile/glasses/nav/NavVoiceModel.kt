package com.jarvis.voice.mobile.glasses.nav

import com.jarvis.voice.glasses.LensContent
import com.jarvis.voice.shared.hub.HubClient
import org.json.JSONArray
import org.json.JSONObject

/*
 * Blocco `nav` comune della navigazione avviata a voce (DESIGN-nav-voce.md 3.1): stessa richiesta
 * e stesso esito per le due entrate, gli strumenti peer della live (`nav_*`) e il contenuto
 * `kind:"nav"` di "mostra sugli occhiali". INTERFACCIA FISSATA con l'hub e con i server.
 *
 * Mai coordinate: né del telefono né delle destinazioni, né nei JSON né nei toString. Nomi e
 * indirizzi delle destinazioni vanno all'hub e a Hermes, ma non nei log.
 */

/** Operazione del blocco `nav`. */
enum class NavOp(val wire: String, val tool: String) {
    SEARCH("search", HubClient.TOOL_NAV_SEARCH),
    CHOOSE("choose", HubClient.TOOL_NAV_CHOOSE),
    START("start", HubClient.TOOL_NAV_START),
    STOP("stop", HubClient.TOOL_NAV_STOP),
    STATUS("status", HubClient.TOOL_NAV_STATUS);

    companion object {
        fun ofWire(v: String?): NavOp? = entries.firstOrNull { it.wire == v }
        fun ofTool(name: String?): NavOp? = entries.firstOrNull { it.tool == name }
    }
}

/** `status` dell'esito (3.1.2): codici fissi, uguali in hub e server. */
object NavStatus {
    const val OK = "ok"
    const val NO_LOCATION = "no_location"
    const val NO_RESULTS = "no_results"
    const val SEARCH_FAILED = "search_failed"
    const val NO_KEY = "no_key"
    const val TERMS = "terms"
    const val NO_PICK = "no_pick"
    const val BAD_INDEX = "bad_index"
    const val NOT_NAVIGATING = "not_navigating"
    const val START_FAILED = "start_failed"
    const val NEEDS_PHONE = "needs_phone"
    const val DISABLED = "disabled"
    const val BAD_ARGS = "bad_args"
    /**
     * La navigazione verso quel posto sta già partendo, il percorso è in calcolo (prova su strada del
     * 16/12): non è un errore, chi ha chiesto aspetta e non rifà ricerca né avvio. Allo strumento
     * della live va senza `error`: un hub che non lo conosce mostra a Gemini il testo di [NavOutcome.output].
     */
    const val COMPUTING = "computing"
}

/** `stage` dell'esito (3.1.2). */
object NavStage {
    const val LIST = "list"
    const val CONFIRM = "confirm"
    const val REPLACE = "replace"
    const val STARTED = "started"
    const val ROUTING = "routing"
    const val STOPPED = "stopped"
    const val NONE = "none"
}

/** `lens` dell'esito (3.1.2). */
object NavLensField {
    const val SHOWN = "shown"
    const val PENDING = "pending"
    const val NONE = "none"
}

/** Posizione del telefono per la ricerca (solo nel processo e verso Google). toString senza coordinate. */
data class NavHere(val point: GeoPoint, val accuracyM: Float?, val ageS: Long) {
    override fun toString(): String = "NavHere(acc=${accuracyM?.toInt() ?: "-"}m, age=${ageS}s)"
}

/**
 * Richiesta del blocco `nav` (3.1.1), già validata. [query] solo con [NavOp.SEARCH]; [n] da 1.
 * toString senza la query (può essere un indirizzo).
 */
data class NavRequest(
    val op: NavOp,
    val query: String = "",
    val mode: NavTravelMode? = null,
    val nearby: Boolean = false,
    val openNow: Boolean = false,
    val n: Int? = null,
    val pick: String? = null,
) {
    override fun toString(): String =
        "NavRequest(op=${op.wire}, query=${query.length} caratteri, mode=${mode?.let(NavModeRule::wire) ?: "-"}, " +
            "nearby=$nearby, openNow=$openNow, n=${n ?: "-"}, pick=${pick ?: "-"})"

    sealed class Parsed {
        data class Ok(val request: NavRequest) : Parsed()
        data class Bad(val why: String) : Parsed()
    }

    companion object {
        /**
         * Argomenti di un `tool_call` della live (3.2.3, già tagliati dall'hub): l'op è nel nome
         * dello strumento, niente `op` né `pick` negli argomenti, altre chiavi = `bad_args`.
         */
        fun fromTool(name: String, args: JSONObject): Parsed {
            val op = NavOp.ofTool(name) ?: return Parsed.Bad("strumento $name")
            LensContent.validateNav(args, withOp = false, allowPick = false, op = op.wire)?.let { return Parsed.Bad(it) }
            return Parsed.Ok(read(op, args))
        }

        /** Blocco `content.nav` della catena "mostra sugli occhiali" (3.3.1), con `op`. */
        fun fromContent(nav: JSONObject): Parsed {
            LensContent.validateNav(nav, withOp = true, allowPick = true)?.let { return Parsed.Bad(it) }
            val op = NavOp.ofWire(nav.optString("op")) ?: return Parsed.Bad("op")
            return Parsed.Ok(read(op, nav))
        }

        private fun read(op: NavOp, o: JSONObject): NavRequest = NavRequest(
            op = op,
            query = (o.opt("query") as? String)?.trim().orEmpty(),
            mode = NavModeRule.fromWire(o.opt("mode") as? String),
            nearby = o.opt("nearby") == true,
            openNow = o.opt("open_now") == true,
            n = if (o.has("n")) LensContent.navIndex(o.opt("n")) else null,
            pick = o.opt("pick") as? String,
        )
    }
}

/** Una voce di `results` (3.1.2). toString senza nomi, indirizzi e place id. */
data class NavResultItem(
    val n: Int,
    val name: String,
    val address: String,
    val distanceM: Int?,
    val mode: NavTravelMode,
    val etaMin: Int?,
    /** null per un preferito (ha solo coordinate, che non escono dal telefono). */
    val placeId: String?,
    /** Uno dei posti salvati da Marco ("casa"): l'hub dice a Gemini di fidarsi, senza chiedere l'indirizzo. */
    val favorite: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("n", n)
        put("name", clean(name, MAX_NAME).ifEmpty { "?" })
        put("address", clean(address, MAX_ADDRESS))
        put("distance_m", distanceM ?: JSONObject.NULL)
        put("mode", NavModeRule.wire(mode))
        put("eta_min", etaMin ?: JSONObject.NULL)
        placeId?.takeIf { PLACE_ID.matches(it) }?.let { put("place_id", it) }
        // Solo se vero: chi non conosce il campo lo ignora
        if (favorite) put("favorite", true)
    }

    override fun toString(): String =
        "NavResultItem(n=$n, distance=${distanceM ?: "-"}m, mode=${NavModeRule.wire(mode)}, eta=${etaMin ?: "-"}min, place=${placeId != null})"

    companion object {
        const val MAX_NAME = 80
        const val MAX_ADDRESS = 120
        val PLACE_ID = Regex("^[A-Za-z0-9_-]{1,256}$")

        /** Senza caratteri di controllo (a capo compresi), spazi singoli, al più [max] caratteri. */
        fun clean(s: String, max: Int): String {
            val t = s.map { if (Character.isISOControl(it)) ' ' else it }.joinToString("").replace(Regex("\\s+"), " ").trim()
            return if (t.codePointCount(0, t.length) <= max) t else t.substring(0, t.offsetByCodePoints(0, max)).trimEnd()
        }
    }
}

/** `state` dell'op `status` (3.1.3): niente prossima manovra né nome della via. */
data class NavStateInfo(
    val state: String,
    val destination: String = "",
    val mode: NavTravelMode? = null,
    val remainingM: Int? = null,
    val remainingS: Int? = null,
    /** Ora d'arrivo locale "HH:mm", vuota se ignota. */
    val eta: String = "",
    val message: String = "",
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("state", state)
        if (destination.isNotEmpty()) put("destination", NavResultItem.clean(destination, NavResultItem.MAX_NAME))
        mode?.let { put("mode", NavModeRule.wire(it)) }
        remainingM?.let { put("remaining_m", it.coerceAtLeast(0)) }
        remainingS?.let { put("remaining_s", it.coerceAtLeast(0)) }
        if (eta.isNotEmpty()) put("eta", eta)
        if (message.isNotEmpty()) put("message", NavResultItem.clean(message, NavOutcome.MAX_MESSAGE))
    }

    override fun toString(): String = "NavStateInfo(state=$state, remaining=${remainingM ?: "-"}m/${remainingS ?: "-"}s)"

    companion object {
        const val IDLE = "idle"
        const val ROUTING = "routing"
        const val GUIDING = "guiding"
        const val ARRIVED = "arrived"
        const val ERROR = "error"
    }
}

/**
 * Esito del blocco `nav` (3.1.2), per `tool_result.result` e per l'ack di "mostra sugli occhiali".
 * [lensReason] e [deferred] non vanno nel JSON: servono alla catena "mostra sugli occhiali"
 * (motivo dell'ack quando la lente non si usa, `result:"deferred"`).
 */
data class NavOutcome(
    val op: NavOp,
    val status: String,
    val stage: String = NavStage.NONE,
    val lens: String = NavLensField.NONE,
    /** `worn`: assente se non letto; [WORN_UNKNOWN] = null nel JSON. */
    val worn: Boolean? = null,
    val wornKnown: Boolean = false,
    val pick: String? = null,
    val modeWhy: NavModeRule.Why? = null,
    val results: List<NavResultItem> = emptyList(),
    val chosen: Int? = null,
    val mode: NavTravelMode? = null,
    val currentDestination: String? = null,
    val currentMode: NavTravelMode? = null,
    val state: NavStateInfo? = null,
    val message: String = "",
    val lensReason: String? = null,
    val deferred: Boolean = false,
) {
    val ok: Boolean get() = status == NavStatus.OK

    fun toJson(): JSONObject = JSONObject().apply {
        put("op", op.wire)
        put("status", status)
        put("stage", stage)
        put("lens", lens)
        if (wornKnown) put("worn", worn ?: JSONObject.NULL)
        if (pick != null && op != NavOp.STOP && op != NavOp.STATUS) put("pick", pick)
        modeWhy?.let { put("mode_why", it.wire) }
        if (results.isNotEmpty() || (op == NavOp.SEARCH && status == NavStatus.OK)) {
            put("results", JSONArray().apply { results.take(MAX_RESULTS).forEach { put(it.toJson()) } })
        }
        chosen?.let { put("chosen", it) }
        mode?.let { put("mode", NavModeRule.wire(it)) }
        // La navigazione in corso: con "Cambio destinazione?", con la lista aperta durante la guida e
        // con lo stop che chiude solo la scelta (la guida continua)
        if (currentDestination != null) {
            put("current", JSONObject().put("destination", NavResultItem.clean(currentDestination, NavResultItem.MAX_NAME)).apply {
                currentMode?.let { put("mode", NavModeRule.wire(it)) }
            })
        }
        state?.let { put("state", it.toJson()) }
        if (message.isNotEmpty() && (status == NavStatus.SEARCH_FAILED || status == NavStatus.START_FAILED)) {
            put("message", NavResultItem.clean(message, MAX_MESSAGE))
        }
    }

    /** Testo breve e fisso di `tool_result.output` (3.2.4). */
    fun output(): String = when {
        status == NavStatus.COMPUTING -> OUT_COMPUTING
        op == NavOp.STOP -> "navigazione fermata"
        op == NavOp.STATUS -> "stato della navigazione"
        stage == NavStage.LIST -> "lista sulla lente"
        stage == NavStage.CONFIRM -> "conferma sulla lente"
        stage == NavStage.REPLACE -> "cambio di destinazione sulla lente"
        stage == NavStage.STARTED || stage == NavStage.ROUTING -> "navigazione avviata"
        stage == NavStage.STOPPED -> "navigazione fermata"
        else -> "risultati della ricerca"
    }

    /** Per lo strumento della live: `ok` con il blocco, oppure l'errore con il blocco (3.2.4). */
    fun toToolOutcome(): HubClient.ToolOutcome =
        if (ok || status == NavStatus.COMPUTING) HubClient.ToolOutcome.ok(output(), toJson()) else HubClient.ToolOutcome.error(status, toJson())

    /** Solo codici e numeri: mai nomi, indirizzi, place id, query. */
    override fun toString(): String =
        "NavOutcome(op=${op.wire}, status=$status, stage=$stage, lens=$lens, results=${results.size}, " +
            "mode=${mode?.let(NavModeRule::wire) ?: "-"}, why=${modeWhy?.wire ?: "-"}, reason=${lensReason ?: "-"})"

    companion object {
        const val MAX_RESULTS = 4
        const val MAX_MESSAGE = 120
        const val OUT_COMPUTING = "navigazione già avviata, percorso in calcolo: aspetta, non rifare ricerca né avvio"

        /** Esito senza scelta né lente: errori e op senza lente. */
        fun fail(op: NavOp, status: String, message: String = ""): NavOutcome = NavOutcome(op, status, message = message)
    }
}

/** Evento della scelta per l'hub (`nav_event`, 3.2.4). Mai nomi. */
data class NavEvent(
    val event: String,
    val pick: String,
    val n: Int? = null,
    val mode: NavTravelMode? = null,
    val via: String? = null,
    val status: String? = null,
)
