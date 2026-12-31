package com.jarvis.voice.mobile.glasses.nav

import com.jarvis.voice.glasses.ConfirmFocus
import com.jarvis.voice.glasses.GlassesInput
import com.jarvis.voice.glasses.LensCard
import com.jarvis.voice.glasses.ListFocus
import com.jarvis.voice.glasses.NavPickCards
import com.jarvis.voice.shared.hub.HubClient
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Navigazione avviata a voce (DESIGN-nav-voce.md 3.4): un solo motore per le due entrate, gli
 * strumenti `nav_*` della live e il contenuto `kind:"nav"` di Hermes. Una scelta sola per processo
 * ([pick]): ricerca (fix del telefono, Places), lista sulla lente, conferma, avvio del
 * [NavEngine]; e le op senza scelta (`stop`, `status`).
 *
 * [run] è bloccante (fix, Places, attesa della lente, attesa della guida): mai dal thread
 * principale. I gesti ([onFocus], [onSelect], [onItem], [onConfirmButton], [onCancel]) arrivano dal
 * loop dei comandi degli occhiali e non bloccano. Le dipendenze Android stanno dietro [Env], così
 * il flusso si prova in JVM.
 *
 * Un avvio solo per posto (prova su strada del 16/12: con un fix da 100 m il calcolo è durato 17 s,
 * Gemini ha avuto `no_pick` dopo il pinch, ha rifatto la ricerca e ha sostituito la navigazione con
 * la stessa destinazione): finché l'ultimo avvio è in calcolo, una ricerca o un avvio per lo stesso
 * posto rispondono [NavStatus.COMPUTING] senza toccare il motore ([lastStart], [sameStart]).
 *
 * Log `JarvisNavVoice` (3.4.11), anche nel log esportabile: mai query, nomi, indirizzi, place id,
 * coordinate.
 *
 * Il file è `NavVoice.kt` come nel progetto, la classe si chiama [NavVoiceFlow] perché `NavVoice`
 * nel package c'è già (voce della guida, NavEngineCore.kt).
 */
class NavVoiceFlow(
    private val env: Env,
    private val newId: () -> String = ::randomPickId,
) {

    /** Lente della scelta vista da GlassesLink. */
    enum class Lens { SHOWN, DEFERRED, PENDING, NONE }

    interface Env {
        /** `SystemClock.elapsedRealtime()`. */
        fun now(): Long
        /** Ora del muro (epoch ms), per l'ora d'arrivo. */
        fun wallNow(): Long
        fun sleep(ms: Long)
        /** Esegue [block] tra [delayMs] su un thread qualsiasi (scadenze, controllo dell'avvio). */
        fun schedule(delayMs: Long, block: () -> Unit)
        /** Preferenza "Navigazione a voce". */
        fun enabled(): Boolean
        /** null = pronta, altrimenti [NavStatus.NO_KEY] o [NavStatus.TERMS]. */
        fun readiness(): String?
        /** Posizione per la ricerca, attesa al più [waitMs]; null = nessun fix (3.4.9). */
        fun fix(waitMs: Long): NavHere?
        /** Preferiti che sono il posto detto, vuoto = nessuno: si guarda prima di Google. */
        fun matchFavorites(query: String): List<NavFavorite>
        /** Places Text Search (3.4.10), al più [timeoutMs]. */
        fun search(query: String, near: GeoPoint, nearby: Boolean, openNow: Boolean, timeoutMs: Long): NavSearchResult
        fun engineState(): NavState
        fun navId(): Long
        /** Percorso in calcolo, anche se partito dal telefono ([NavEngine.computing]). */
        fun computing(): NavComputing?
        /**
         * Stato e numero della navigazione letti insieme. Il motore cambia il numero prima dello
         * stato (`NavEngineCore.begin`): da un altro thread si può leggere il numero nuovo con lo
         * stato vecchio. L'ambiente Android li legge sul thread principale, dove `begin` gira tutto
         * di fila (review del 15/12, punto 5).
         */
        fun engineSnapshot(): Pair<NavState, Long> = engineState() to navId()
        /** [NavEngine.start] sul thread principale. */
        fun startEngine(destination: NavDestination, mode: NavTravelMode)
        fun stopEngine()
        /** Mezzo cambiato a mano: in [NavPrefs.travelMode]. */
        fun saveMode(mode: NavTravelMode)
        /** Comandi degli occhiali attivi (testi delle card). */
        fun controls(): Boolean
        /** Card della scelta nello slot della lente (null = via). */
        fun showPick(card: LensCard?)
        /** Dov'è la card [tag] adesso. */
        fun lensState(tag: String): Lens
        /** Occhiali indossati: true, false, null = sconosciuto. */
        fun worn(): Boolean?
        /** Avviso breve sulla lente ("Si parte"). */
        fun notice(title: String, ms: Long)
        /** Notifica "Navigazione verso <nome>: tocca per partire" (3.4.8). */
        fun needsPhone(destination: NavDestination, mode: NavTravelMode)
        /** Evento per l'hub (solo scelte nate nella live). */
        fun onEvent(event: NavEvent)
        fun fgsLocation(): Boolean
        fun foreground(): Boolean
        fun log(line: String)
    }

    /**
     * Come mostrare la scelta. [live] = strumento della live (eventi all'hub); [gate] = null se la
     * lente si può usare, altrimenti il motivo (catena "mostra sugli occhiali": `not_worn`, ...;
     * live: occhiali non usabili); [closeIfLate] = la lista non comparsa entro [lensWaitMs] si
     * chiude (catena "mostra sugli occhiali", 3.3.2).
     */
    data class Show(
        val live: Boolean,
        val lensWaitMs: Long,
        val gate: () -> String? = { null },
        val closeIfLate: Boolean = false,
        val listTtlMs: Long = PICK_LIST_TTL_MS,
    )

    private class Cand(var item: NavResultItem, val dest: NavDestination, var why: NavModeRule.Why, val point: GeoPoint?)

    private enum class Stage { LIST, CONFIRM }

    private class Pick(
        val id: String,
        val query: String,
        val cands: List<Cand>,
        val live: Boolean,
        val listTtlMs: Long,
    ) {
        var stage = Stage.LIST
        var focus = 0
        var chosen = 0
        var mode = NavTravelMode.DRIVING
        var why = NavModeRule.Why.UNKNOWN
        var until = 0L
        var replacing = false
        var currentLabel = ""
        var currentMode: NavTravelMode? = null
        /** Lente non usabile alla ricerca: niente card, la scelta si fa a voce. */
        var headless = false
        val tag: String get() = if (stage == Stage.LIST) NavPickCards.listTag(id) else NavPickCards.goTag(id)
    }

    /** Avvio in corso e suo controllo finché il motore calcola ([scheduleWatch]). */
    private class StartWatch(
        val pick: String, val n: Int, val dest: NavDestination, val mode: NavTravelMode,
        val live: Boolean, val beforeId: Long, val at: Long,
        /** Voce scelta, con il mezzo dell'avvio; punto della destinazione se si conosce (mai nei log). */
        val item: NavResultItem, val why: NavModeRule.Why, val point: GeoPoint?,
        /** La ricerca aveva un risultato solo, e con queste parole. */
        val clear: Boolean, val query: String,
        /** Scelte aperte fino all'avvio: una scelta nuova dopo toglie senso a "vai" senza scelta. */
        val picksOpened: Long,
    ) {
        @Volatile var done = false
        /** Il chiamante a voce aspetta la risposta: niente eventi all'hub finché non torna. */
        @Volatile var voiceWaiting = false
        @Volatile var slowLogged = false
    }

    private val lock = Any()
    @Volatile private var pick: Pick? = null
    /** Navigazione partita da una scelta della live (pick, numero del motore): per `nav_event arrived`. */
    @Volatile private var liveNav: Pair<StartWatch, Long>? = null
    private var searchSeq = 0L
    /** Ultimo avvio da una scelta, per non farlo due volte (vedi la testata). Sotto [lock]. */
    private var lastStart: StartWatch? = null
    private var picksOpened = 0L

    /** A che punto è un avvio, dallo stato del motore. */
    private enum class StartPhase { COMPUTING, GUIDING, FAILED, GONE }

    // ── stato per GlassesLink ────────────────────────────────────────────────

    /** Tag della card della scelta sulla lente, null = nessuna (o scelta senza lente). */
    fun visibleTag(): String? = pick?.takeIf { !it.headless && env.now() < it.until }?.tag

    /** La scelta aperta è una conferma (o "Cambio destinazione?") sulla lente. */
    fun confirmOpen(): Boolean = pick?.let { !it.headless && it.stage == Stage.CONFIRM && env.now() < it.until } == true

    /** Una scelta aperta (anche senza lente): il foreground service non va fermato. */
    fun active(): Boolean = pick?.let { env.now() < it.until } == true

    /** Il TTL non scorre mentre la scelta aspetta dietro una manovra (3.4.5). */
    fun holdTtl(dtMs: Long) {
        synchronized(lock) { pick?.let { it.until += dtMs } }
    }

    // ── ingressi a voce ──────────────────────────────────────────────────────

    /** Richiesta di una delle due entrate, al più [budgetMs]. Bloccante, mai dal thread principale. */
    fun run(req: NavRequest, budgetMs: Long, show: Show): NavOutcome {
        val t0 = env.now()
        if (!env.enabled()) return NavOutcome.fail(req.op, NavStatus.DISABLED)
        val out = when (req.op) {
            NavOp.SEARCH -> search(req, show, t0 + budgetMs)
            NavOp.CHOOSE -> choose(req, show, t0 + budgetMs)
            NavOp.START -> start(req, show, t0 + budgetMs)
            NavOp.STOP -> stop()
            NavOp.STATUS -> status()
        }
        if (!out.ok) env.log("${req.op.wire}: esito ${out.status} ms=${env.now() - t0}")
        return out
    }

    /** Strumento `nav_*` della live: argomenti, esecuzione, esito con il blocco (3.2.4). */
    fun runTool(name: String, args: org.json.JSONObject, show: Show): HubClient.ToolOutcome {
        val op = NavOp.ofTool(name) ?: NavOp.SEARCH
        if (!env.enabled()) return NavOutcome.fail(op, NavStatus.DISABLED).toToolOutcome()
        val req = when (val p = NavRequest.fromTool(name, args)) {
            is NavRequest.Parsed.Ok -> p.request
            is NavRequest.Parsed.Bad -> {
                env.log("$name: argomenti non validi")
                return NavOutcome.fail(op, NavStatus.BAD_ARGS).toToolOutcome()
            }
        }
        return run(req, NAV_TOOL_BUDGET_MS, show).toToolOutcome()
    }

    private fun search(req: NavRequest, show: Show, deadline: Long): NavOutcome {
        val t0 = env.now()
        env.readiness()?.let { return NavOutcome.fail(NavOp.SEARCH, it) }
        val seq = synchronized(lock) {
            // Una ricerca nuova chiude la scelta di prima: la vecchia pick dà no_pick
            pick?.let { closeLocked(it, "sostituita", null, sendEvent = false) }
            ++searchSeq
        }
        // Stessa richiesta dell'avvio ancora in calcolo: niente Google, niente scelta nuova
        runningStart()?.let { (w, phase) ->
            if (w.clear && NavDestinations.normalize(w.query) == NavDestinations.normalize(req.query) && (req.mode == null || req.mode == w.mode)) {
                return alreadyStarted(NavOp.SEARCH, w, phase)
            }
        }
        val here = env.fix(FIX_WAIT_MS)
        if (here == null) {
            env.log("ricerca: op=search esito=no_location ms=${env.now() - t0}")
            return NavOutcome.fail(NavOp.SEARCH, NavStatus.NO_LOCATION)
        }
        // Prima i preferiti: se il posto è uno dei suoi, nessuna richiesta a Google
        val favs = env.matchFavorites(req.query)
        val cands: List<Cand> = if (favs.isNotEmpty()) {
            favs.take(NavDestinations.MAX_SHOWN).mapIndexed { i, f ->
                cand(i + 1, f.name, "", NavModeRule.distanceM(here.point, f.point), null, f.destination(), req.mode, f.point, favorite = true)
            }
        } else {
            val timeout = minOf(SEARCH_TIMEOUT_MS, (deadline - env.now() - LENS_RESERVE_MS).coerceAtLeast(1_000L))
            when (val r = env.search(req.query, here.point, req.nearby, req.openNow, timeout)) {
                is NavSearchResult.Failed -> {
                    env.log("ricerca: op=search esito=search_failed http=${r.httpCode} ms=${env.now() - t0}")
                    return NavOutcome.fail(NavOp.SEARCH, NavStatus.SEARCH_FAILED, r.message)
                }
                is NavSearchResult.Found -> select(r.places).mapIndexed { i, p ->
                    cand(i + 1, p.name, p.address, p.point?.let { NavModeRule.distanceM(here.point, it) }, p.placeId, p.destination(), req.mode, p.point)
                }
            }
        }
        if (cands.isEmpty()) {
            env.log("ricerca: op=search risultati=0 ms=${env.now() - t0}")
            return NavOutcome.fail(NavOp.SEARCH, NavStatus.NO_RESULTS)
        }
        // Più preferiti per lo stesso nome ("casa" con due case): si sceglie dalla lista
        val clear = cands.size == 1 ||
            favs.isEmpty() && NavDestinations.normalize(cands[0].item.name) == NavDestinations.normalize(req.query)
        // Il posto trovato è quello dell'avvio appena fatto: niente "Cambio destinazione?" per lo stesso posto
        if (clear) runningStart()?.let { (w, phase) ->
            if (sameStart(w, cands[0], req.mode)) return alreadyStarted(NavOp.SEARCH, w, phase)
        }
        val gateReason = show.gate()
        val p = Pick(newId(), req.query, cands, show.live, show.listTtlMs)
        val st = env.engineState()
        synchronized(lock) {
            if (seq != searchSeq) return NavOutcome.fail(NavOp.SEARCH, NavStatus.SEARCH_FAILED, "Ricerca sostituita da una più recente")
            if (navigating(st)) {
                p.replacing = true
                p.currentLabel = labelOf(st)
                p.currentMode = modeOf(st)
            }
            p.headless = gateReason != null
            if (clear) enterConfirm(p, 0, null) else {
                p.stage = Stage.LIST
                p.mode = cands[0].item.mode
                p.why = cands[0].why
                p.until = env.now() + p.listTtlMs
            }
            pick = p
            picksOpened++
            publishLocked(p)
        }
        scheduleExpiry(p)
        val lens = awaitLens(p, show, deadline)
        val out = outcome(NavOp.SEARCH, p, lens, gateReason, show, all = true)
        env.log("ricerca: op=search risultati=${cands.size} fase=${out.stage} lente=${out.lens} " +
            "mezzo=${NavModeRule.wire(p.mode)}(${p.why.wire}) fix_acc=${here.accuracyM?.toInt() ?: "-"} " +
            "fix_age=${here.ageS}s nearby=${req.nearby} open_now=${req.openNow} preferiti=${minOf(favs.size, cands.size)} ms=${env.now() - t0}")
        return out
    }

    private fun choose(req: NavRequest, show: Show, deadline: Long): NavOutcome {
        val p: Pick
        repeatedStart(req)?.let { return it }
        synchronized(lock) {
            p = openLocked(req.pick) ?: return NavOutcome.fail(NavOp.CHOOSE, NavStatus.NO_PICK)
            val n = req.n
            if (n != null) {
                if (n - 1 !in p.cands.indices) return NavOutcome.fail(NavOp.CHOOSE, NavStatus.BAD_INDEX)
                enterConfirm(p, n - 1, req.mode)
                env.log("scelta: n=$n via=voice")
            } else {
                val mode = req.mode ?: return NavOutcome.fail(NavOp.CHOOSE, NavStatus.BAD_ARGS)
                if (p.stage == Stage.CONFIRM) {
                    changeMode(p, mode, "voce")
                    p.until = env.now() + confirmTtl(p)
                } else {
                    // Lista aperta e solo il mezzo: vale per tutte le voci
                    p.cands.forEach { c -> c.item = c.item.copy(mode = mode, etaMin = NavModeRule.etaMin(c.item.distanceM, mode)); c.why = NavModeRule.Why.CHANGED }
                    p.mode = mode
                    p.why = NavModeRule.Why.CHANGED
                    p.until = env.now() + p.listTtlMs
                    env.log("mezzo: lista -> ${NavModeRule.wire(mode)} (voce)")
                }
            }
            publishLocked(p)
        }
        scheduleExpiry(p)
        val lens = awaitLens(p, show, deadline)
        return outcome(NavOp.CHOOSE, p, lens, if (p.headless) show.gate() ?: REASON_LENS_FAILED else null, show, all = p.stage == Stage.LIST)
    }

    private fun start(req: NavRequest, show: Show, deadline: Long): NavOutcome {
        val p: Pick
        val c: Cand
        val mode: NavTravelMode
        val w: StartWatch?
        val again: Boolean
        repeatedStart(req)?.let { return it }
        // Letti fuori dal lock: passano dal thread principale
        val st = env.engineState()
        val beforeId = env.navId()
        val running = runningStart()
        synchronized(lock) {
            p = openLocked(req.pick) ?: return NavOutcome.fail(NavOp.START, NavStatus.NO_PICK)
            val n = req.n
            if (n != null) {
                if (n - 1 !in p.cands.indices) return NavOutcome.fail(NavOp.START, NavStatus.BAD_INDEX)
                enterConfirm(p, n - 1, req.mode)
            } else {
                // Lista senza numero: non si sa quale
                if (p.stage != Stage.CONFIRM) return NavOutcome.fail(NavOp.START, NavStatus.BAD_INDEX)
                req.mode?.let { if (it != p.mode) changeMode(p, it, "voce") }
            }
            c = p.cands[p.chosen]
            mode = p.mode
            // Prima "stesso posto già in calcolo", poi "Cambio destinazione?"
            again = running != null && sameStart(running.first, c, askedMode(p, mode))
            val ask = !again && askReplaceLocked(p, st)
            if (!ask) closeLocked(p, null, null, sendEvent = false)
            // Solo l'avvio nuovo: quello già in corso ha il suo controllo, che deve ancora dire
            // all'hub com'è finito (started, start_failed)
            w = if (ask || again) null else watchLocked(p, c, mode, beforeId).also { it.voiceWaiting = true }
        }
        if (running != null && again) return alreadyStarted(NavOp.START, running.first, running.second)
        if (w == null) {
            scheduleExpiry(p)
            val lens = awaitLens(p, show, deadline)
            return outcome(NavOp.START, p, lens, if (p.headless) show.gate() ?: REASON_LENS_FAILED else null, show, all = false)
        }
        launch(p, c, w, "voice")
        val until = minOf(w.at + START_WAIT_MS, deadline)
        var result: String? = null
        while (true) {
            result = evaluate(w, reportToHub = false)
            if (result != null || env.now() >= until) break
            env.sleep(POLL_MS)
        }
        w.voiceWaiting = false
        val chosenItem = w.item
        return when (result) {
            NavStatus.NEEDS_PHONE, NavStatus.START_FAILED -> NavOutcome(NavOp.START, result, NavStage.NONE, NavLensField.NONE,
                pick = p.id, results = listOf(chosenItem), chosen = c.item.n, mode = mode,
                message = (env.engineState() as? NavState.Error)?.message.orEmpty())
            else -> {
                if (result == null) scheduleWatch(w)
                NavOutcome(NavOp.START, NavStatus.OK, if (result == null) NavStage.ROUTING else NavStage.STARTED, NavLensField.NONE,
                    pick = p.id, modeWhy = p.why, results = listOf(chosenItem), chosen = c.item.n, mode = mode)
            }
        }
    }

    /**
     * 3.4.7: una scelta aperta (lista, conferma o "Cambio destinazione?") si chiude e basta, anche con
     * la guida in corso: la guida continua e, se Marco voleva fermarla, Gemini richiama `nav_stop`
     * (review del 15/12, punto 1: "no, lascia stare" su una lista aperta durante la guida non deve
     * fermare la navigazione). Senza scelta ferma il motore.
     */
    private fun stop(): NavOutcome {
        val st = env.engineState()
        synchronized(lock) {
            val p = openLocked(null)
            if (p != null) {
                closeLocked(p, "fase=${phase(p)} via=voce", null, sendEvent = false)
                val going = navigating(st)
                return NavOutcome(NavOp.STOP, NavStatus.OK, NavStage.NONE, NavLensField.NONE,
                    currentDestination = if (going) labelOf(st) else null, currentMode = if (going) modeOf(st) else null)
            }
        }
        if (st is NavState.Idle) return NavOutcome.fail(NavOp.STOP, NavStatus.NOT_NAVIGATING)
        synchronized(lock) { lastStart = null }
        env.stopEngine()
        env.log("navigazione fermata a voce")
        return NavOutcome(NavOp.STOP, NavStatus.OK, NavStage.STOPPED, NavLensField.NONE)
    }

    private fun status(): NavOutcome =
        NavOutcome(NavOp.STATUS, NavStatus.OK, NavStage.NONE, NavLensField.NONE, state = stateInfo(env.engineState()))

    private fun stateInfo(st: NavState): NavStateInfo = when (st) {
        NavState.Idle -> NavStateInfo(NavStateInfo.IDLE)
        is NavState.Routing -> NavStateInfo(NavStateInfo.ROUTING, st.destinationLabel, st.travelMode)
        is NavState.Guiding -> NavStateInfo(
            NavStateInfo.GUIDING, st.destinationLabel, st.travelMode, st.remainingDistanceM, st.remainingTimeS,
            st.etaEpochMs?.let { clock(it) } ?: st.remainingTimeS?.let { clock(env.wallNow() + it * 1_000L) }.orEmpty(),
        )
        is NavState.Arrived -> NavStateInfo(NavStateInfo.ARRIVED, st.destinationLabel)
        is NavState.Error -> NavStateInfo(NavStateInfo.ERROR, message = st.message)
    }

    // ── gesti dalla lente ────────────────────────────────────────────────────

    /** Swipe: fuoco della lista, oppure mezzo della conferma (3.4.4). true = gestito. */
    fun onFocus(direction: GlassesInput.Direction): Boolean {
        val ev: NavEvent?
        synchronized(lock) {
            val p = visibleLocked() ?: return false
            ev = if (p.stage == Stage.LIST) {
                p.focus = ListFocus.onNav(p.focus, direction, p.cands.size)
                p.until = env.now() + p.listTtlMs
                null
            } else {
                val m = NavModeRule.next(p.mode, direction)
                changeMode(p, m, "swipe")
                p.until = env.now() + confirmTtl(p)
                NavEvent(HubClient.NAV_EVENT_MODE, p.id, p.cands[p.chosen].item.n, m, null).takeIf { p.live }
            }
            publishLocked(p)
        }
        ev?.let(env::onEvent)
        return true
    }

    /**
     * Pinch o tocco singolo sulla scelta (GlassesLink ha già controllato armamento ed eco): sulla
     * lista sceglie la voce col fuoco, sulla conferma avvia. [via] = `neural_band`, `touchpad`,
     * `lens_click`. true = gestito.
     */
    fun onSelect(via: String): Boolean {
        val p = synchronized(lock) { visibleLocked() } ?: return false
        return if (p.stage == Stage.LIST) chooseFromLens(p, p.focus, via) else startFromLens(p, via)
    }

    /** Voce toccata sulla lista (onClick senza Inputs). */
    fun onItem(tag: String, index: Int, via: String): Boolean {
        val p = synchronized(lock) { visibleLocked()?.takeIf { it.tag == tag && it.stage == Stage.LIST } } ?: return false
        return chooseFromLens(p, index, via)
    }

    /** Avvia o Annulla toccati sulla conferma. */
    fun onConfirmButton(tag: String, yes: Boolean, via: String): Boolean {
        val p = synchronized(lock) { visibleLocked()?.takeIf { it.tag == tag && it.stage == Stage.CONFIRM } } ?: return false
        return if (yes) startFromLens(p, via) else onCancel(via, "annulla")
    }

    /**
     * Annulla la scelta sulla lente: medio, Back, doppio tocco, Chiudi, Annulla. Con "Cambio
     * destinazione?" la navigazione in corso continua. true = c'era una scelta.
     */
    fun onCancel(via: String, what: String): Boolean {
        val ev: NavEvent?
        synchronized(lock) {
            val p = visibleLocked() ?: return false
            ev = NavEvent(HubClient.NAV_EVENT_CANCELLED, p.id, via = via).takeIf { p.live }
            closeLocked(p, "fase=${phase(p)} via=$what", null, sendEvent = false)
        }
        ev?.let(env::onEvent)
        return true
    }

    /**
     * Marco sta facendo partire una navigazione dal telefono: la scelta aperta (anche senza lente) si
     * chiude, altrimenti un pinch arrivato dopo la sostituirebbe senza chiedere. Thread qualsiasi.
     */
    fun onPhoneStart() {
        val ev: NavEvent?
        synchronized(lock) {
            val p = openLocked(null) ?: return
            ev = NavEvent(HubClient.NAV_EVENT_CANCELLED, p.id, via = HubClient.VIA_REMOTE).takeIf { p.live }
            closeLocked(p, "fase=${phase(p)} via=avvio dal telefono", null, sendEvent = false)
        }
        ev?.let(env::onEvent)
    }

    /**
     * Conferma nata senza navigazione ([Pick.replacing] si decide alla ricerca) e intanto ne è partita
     * una ([st], letto fuori dal [lock]): diventa "Cambio destinazione?" e chi ha detto sì lo ripete. false = si può partire.
     */
    private fun askReplaceLocked(p: Pick, st: NavState): Boolean {
        if (p.replacing || !navigating(st)) return false
        p.replacing = true
        p.currentLabel = labelOf(st)
        p.currentMode = modeOf(st)
        p.until = env.now() + confirmTtl(p)
        env.log("avvio: intanto è partita un'altra navigazione, chiedo se cambiare destinazione")
        publishLocked(p)
        return true
    }

    private fun chooseFromLens(p: Pick, index: Int, via: String): Boolean {
        val ev: NavEvent
        synchronized(lock) {
            if (pick !== p || index !in p.cands.indices) return false
            enterConfirm(p, index, null)
            env.log("scelta: n=${index + 1} via=$via")
            ev = NavEvent(HubClient.NAV_EVENT_CHOSEN, p.id, index + 1, p.mode, via)
            publishLocked(p)
        }
        scheduleExpiry(p)
        if (p.live) env.onEvent(ev)
        return true
    }

    private fun startFromLens(p: Pick, via: String): Boolean {
        val c: Cand
        val w: StartWatch?
        val ask: Boolean
        // Letti fuori dal lock: passano dal thread principale
        val st = env.engineState()
        val beforeId = env.navId()
        val running = runningStart()
        synchronized(lock) {
            if (pick !== p || p.stage != Stage.CONFIRM) return false
            c = p.cands[p.chosen]
            // Prima "stesso posto già in calcolo", poi "Cambio destinazione?"
            val again = running != null && sameStart(running.first, c, askedMode(p, p.mode))
            ask = !again && askReplaceLocked(p, st)
            if (!ask) closeLocked(p, null, null, sendEvent = false)
            // Insieme alla chiusura della scelta: un nav_start che arriva adesso trova l'avvio, non `no_pick`
            w = if (ask || again) null else watchLocked(p, c, p.mode, beforeId)
        }
        if (ask) {
            // Il tempo della domanda è più corto di quello della conferma: la scadenza di prima arriverebbe tardi
            scheduleExpiry(p)
            return true
        }
        if (w == null) {
            val computing = running?.second == StartPhase.COMPUTING
            env.log("avvio: stesso posto dell'avvio già ${if (computing) "in calcolo" else "in guida"}, via=$via: non lo rifaccio")
            env.notice(if (computing) NOTICE_COMPUTING else NOTICE_STARTED, NOTICE_MS)
            return true
        }
        launch(p, c, w, via)
        scheduleWatch(w)
        return true
    }

    // ── un avvio solo per posto (prova su strada del 16/12) ──────────────────

    /** Per [sameStart] il mezzo conta solo se l'ha scelto Marco: quello della regola dei 500 m non è un cambio. */
    private fun askedMode(p: Pick, mode: NavTravelMode): NavTravelMode? =
        mode.takeIf { p.why == NavModeRule.Why.SPOKEN || p.why == NavModeRule.Why.CHANGED }

    /** Avvio nuovo di [c] con [mode], che diventa [lastStart]. */
    private fun watchLocked(p: Pick, c: Cand, mode: NavTravelMode, beforeId: Long): StartWatch =
        StartWatch(
            p.id, c.item.n, c.dest, mode, p.live, beforeId, env.now(),
            item = c.item.copy(mode = mode, etaMin = NavModeRule.etaMin(c.item.distanceM, mode)), why = p.why,
            point = c.point, clear = p.cands.size == 1, query = p.query, picksOpened = picksOpened,
        ).also { lastStart = it }

    /**
     * Avvio che conta ancora per "lo stesso posto": l'ultimo da una scelta, in calcolo (quanto dura
     * dura) o in guida da meno di [RECENT_START_MS]; altrimenti quello in calcolo dal telefono. Mai sotto [lock]: legge il motore.
     */
    private fun runningStart(): Pair<StartWatch, StartPhase>? = voiceStart() ?: phoneStart()

    /** Percorso in calcolo partito dal telefono (Avvia, Riprendi, notifica), con i soli dati del motore. */
    private fun phoneStart(): Pair<StartWatch, StartPhase>? {
        if (env.engineState() !is NavState.Routing) return null
        val c = env.computing() ?: return null
        val item = NavResultItem(1, NavResultItem.clean(c.destination.label, NavResultItem.MAX_NAME), "", null, c.mode, null, null)
        return StartWatch(
            FROM_PHONE, item.n, c.destination, c.mode, live = false, beforeId = 0L, at = env.now(),
            item = item, why = NavModeRule.Why.UNKNOWN, point = c.destination.pointOrNull(),
            clear = false, query = "", picksOpened = -1L,
        ) to StartPhase.COMPUTING
    }

    private fun voiceStart(): Pair<StartWatch, StartPhase>? {
        val w = synchronized(lock) { lastStart } ?: return null
        val phase = phaseOf(w)
        return when {
            phase == StartPhase.COMPUTING -> w to phase
            phase == StartPhase.GUIDING && env.now() - w.at < RECENT_START_MS -> w to phase
            else -> null
        }
    }

    private fun phaseOf(w: StartWatch): StartPhase {
        val (st, id) = env.engineSnapshot()
        return when {
            // Il motore non l'ha ancora preso (parte sul thread principale)
            id <= w.beforeId -> if (env.now() - w.at < ENGINE_TAKE_MS) StartPhase.COMPUTING else StartPhase.GONE
            // Navigazione avviata dopo, dal telefono
            id > w.beforeId + 1 -> StartPhase.GONE
            st is NavState.Routing -> StartPhase.COMPUTING
            st is NavState.Guiding -> StartPhase.GUIDING
            st is NavState.Error -> StartPhase.FAILED
            else -> StartPhase.GONE
        }
    }

    /** Stesso posto ([sameDestination]) e stesso mezzo ([mode] null = non detto) dell'avvio [w]. */
    private fun sameStart(w: StartWatch, c: Cand, mode: NavTravelMode?): Boolean =
        (mode == null || mode == w.mode) && sameDestination(w.dest, w.point, c.dest, c.point)

    /**
     * `nav_start` o `nav_choose` senza una scelta aperta subito dopo un avvio riuscito (di solito il
     * pinch sulla lente): lo stato di quell'avvio, mai `no_pick`. null = non è questo caso (scelta
     * aperta, altra voce, altro mezzo, altra ricerca nel frattempo, avvio vecchio o fermato).
     */
    private fun repeatedStart(req: NavRequest): NavOutcome? {
        val w = synchronized(lock) {
            if (openLocked(null) != null) return null
            lastStart?.takeIf {
                it.picksOpened == picksOpened && (req.pick == null || req.pick == it.pick) &&
                    (req.n == null || req.n == it.n) && (req.mode == null || req.mode == it.mode)
            }
        } ?: return null
        val phase = phaseOf(w)
        return when {
            phase == StartPhase.COMPUTING -> alreadyStarted(req.op, w, phase)
            env.now() - w.at >= RECENT_START_MS || phase == StartPhase.GONE -> null
            phase == StartPhase.GUIDING -> alreadyStarted(req.op, w, phase)
            else -> {
                // Non partita: il motivo una volta, poi serve una scelta nuova
                synchronized(lock) { if (lastStart === w) lastStart = null }
                val err = env.engineState() as? NavState.Error
                NavOutcome(req.op, if (err?.error == NavError.NO_LOCATION) NavStatus.NEEDS_PHONE else NavStatus.START_FAILED,
                    pick = w.pick, results = listOf(w.item), chosen = w.n, mode = w.mode, message = err?.message.orEmpty())
            }
        }
    }

    /** Esito per una richiesta che rifarebbe l'avvio [w]: in calcolo, o già in guida. Il motore non si tocca. */
    private fun alreadyStarted(op: NavOp, w: StartWatch, phase: StartPhase): NavOutcome {
        val computing = phase == StartPhase.COMPUTING
        val fromPhone = w.pick == FROM_PHONE
        env.log("${op.wire}: stesso posto dell'avvio ${if (fromPhone) "dal telefono" else "di ${(env.now() - w.at) / 1000} s fa"}, " +
            (if (computing) "percorso ancora in calcolo" else "guida già partita") + ": non lo rifaccio")
        return NavOutcome(
            op, if (computing) NavStatus.COMPUTING else NavStatus.OK, if (computing) NavStage.ROUTING else NavStage.STARTED,
            NavLensField.NONE, pick = w.pick.takeUnless { fromPhone }, modeWhy = w.why, results = listOf(w.item), chosen = w.n, mode = w.mode,
            state = if (computing) NavStateInfo(NavStateInfo.ROUTING, w.item.name, w.mode) else null,
        )
    }

    // ── avvio e controllo (3.4.6, 3.4.8) ─────────────────────────────────────

    private fun launch(p: Pick, c: Cand, w: StartWatch, via: String) {
        val mode = w.mode
        if (p.why == NavModeRule.Why.SPOKEN || p.why == NavModeRule.Why.CHANGED) env.saveMode(mode)
        env.log("avvio: n=${c.item.n} mezzo=${NavModeRule.wire(mode)} replacing=${p.replacing} via=$via " +
            "fgs_location=${env.fgsLocation()} foreground=${env.foreground()}")
        env.startEngine(c.dest, mode)
        env.notice(NOTICE_STARTED, NOTICE_MS)
    }

    /**
     * Stato dell'avvio [w]: [NavStatus.OK] = guida partita, [NavStatus.NEEDS_PHONE] o
     * [NavStatus.START_FAILED] = no, null = ancora da decidere. La prima decisione fa avvisi,
     * notifica ed evento (all'hub solo se [reportToHub] e la scelta è della live).
     */
    private fun evaluate(w: StartWatch, reportToHub: Boolean): String? {
        if (w.done) return null
        val (st, id) = env.engineSnapshot()
        if (id <= w.beforeId) return null
        // Sostituita da una navigazione più nuova: quello stato non è il suo
        if (id > w.beforeId + 1) return null
        val result = when (st) {
            is NavState.Guiding, is NavState.Arrived -> NavStatus.OK
            // Solo la posizione assente è il caso M8 (telefono bloccato). Il permesso mancante non si
            // risolve sbloccando il telefono: errore del navigatore con il suo messaggio (review del
            // 15/12, punto 3)
            is NavState.Error -> if (st.error == NavError.NO_LOCATION) NavStatus.NEEDS_PHONE else NavStatus.START_FAILED
            else -> return null
        }
        synchronized(w) {
            if (w.done) return null
            w.done = true
        }
        when (result) {
            NavStatus.NEEDS_PHONE -> {
                env.log("avvio: needs_phone dopo ${env.now() - w.at} ms fgs_location=${env.fgsLocation()} foreground=${env.foreground()}")
                env.notice(NOTICE_NEEDS_PHONE, NOTICE_NEEDS_PHONE_MS)
                env.needsPhone(w.dest, w.mode)
            }
            NavStatus.START_FAILED -> {
                env.log("avvio: start_failed dopo ${env.now() - w.at} ms")
                env.notice(NOTICE_FAILED, NOTICE_MS)
            }
            else -> {
                env.log("avvio: guida partita dopo ${env.now() - w.at} ms")
                if (w.live) liveNav = w to env.navId()
            }
        }
        if (reportToHub && w.live) {
            env.onEvent(
                if (result == NavStatus.OK) NavEvent(HubClient.NAV_EVENT_STARTED, w.pick, w.n, w.mode)
                else NavEvent(HubClient.NAV_EVENT_START_FAILED, w.pick, w.n, w.mode, status = result)
            )
        }
        return result
    }

    /**
     * Controllo in background finché il motore calcola (al più [START_WATCH_MAX_MS], il suo tempo
     * massimo è 90 s). Prima finiva dopo [NEEDS_PHONE_WINDOW_MS]: con un calcolo di 17 s (strada del
     * 16/12) l'hub non sapeva più com'era finito, e adesso che a Gemini si dice di aspettare un avvio
     * fallito dopo 20 s resterebbe senza nessuno che lo dica.
     */
    private fun scheduleWatch(w: StartWatch) {
        env.schedule(POLL_WATCH_MS) {
            if (w.done) return@schedule
            evaluate(w, reportToHub = !w.voiceWaiting)
            if (w.done || phaseOf(w) == StartPhase.GONE) return@schedule
            val ms = env.now() - w.at
            if (ms >= NEEDS_PHONE_WINDOW_MS && !w.slowLogged) {
                w.slowLogged = true
                env.log("avvio: ancora in calcolo dopo ${NEEDS_PHONE_WINDOW_MS / 1000} s")
            }
            if (ms < START_WATCH_MAX_MS) scheduleWatch(w)
        }
    }

    /**
     * Stato del motore (dal collector di GlassesLink): all'arrivo di una navigazione partita da una
     * scelta della live, `nav_event arrived`.
     */
    fun onEngineState(st: NavState, navId: Long) {
        val ln = liveNav ?: return
        if (navId != ln.second) {
            if (navId > ln.second) liveNav = null
            return
        }
        when (st) {
            is NavState.Arrived -> {
                liveNav = null
                env.log("arrivo della navigazione avviata a voce")
                env.onEvent(NavEvent(HubClient.NAV_EVENT_ARRIVED, ln.first.pick, ln.first.n, ln.first.mode))
            }
            NavState.Idle, is NavState.Error -> liveNav = null
            else -> {}
        }
    }

    // ── scelta: stati, card, scadenze ────────────────────────────────────────

    private fun cand(n: Int, name: String, address: String, distanceM: Int?, placeId: String?, dest: NavDestination, spoken: NavTravelMode?, point: GeoPoint?,
        favorite: Boolean = false): Cand {
        val ch = NavModeRule.choose(spoken, distanceM)
        val item = NavResultItem(n, NavResultItem.clean(name, NavResultItem.MAX_NAME), NavResultItem.clean(address, NavResultItem.MAX_ADDRESS),
            distanceM, ch.mode, NavModeRule.etaMin(distanceM, ch.mode), placeId, favorite)
        return Cand(item, dest, ch.why, point)
    }

    /** Al più [NavDestinations.MAX_SHOWN], scartando prima i risultati senza posizione (3.4.10). */
    private fun select(places: List<NavPlace>): List<NavPlace> {
        val list = places.toMutableList()
        while (list.size > NavDestinations.MAX_SHOWN) {
            val i = list.indexOfLast { it.point == null }
            if (i < 0) break
            list.removeAt(i)
        }
        return list.take(NavDestinations.MAX_SHOWN)
    }

    /** Conferma su [index]; [mode] dato = cambiato a mano, altrimenti quello della voce. */
    private fun enterConfirm(p: Pick, index: Int, mode: NavTravelMode?) {
        p.stage = Stage.CONFIRM
        p.chosen = index
        p.focus = index
        val c = p.cands[index]
        if (mode != null && mode != c.item.mode) {
            p.mode = mode
            p.why = NavModeRule.Why.CHANGED
        } else {
            p.mode = c.item.mode
            p.why = c.why
        }
        p.until = env.now() + confirmTtl(p)
    }

    private fun changeMode(p: Pick, mode: NavTravelMode, how: String) {
        if (mode == p.mode) return
        env.log("mezzo: ${NavModeRule.wire(p.mode)} -> ${NavModeRule.wire(mode)} ($how)")
        p.mode = mode
        p.why = NavModeRule.Why.CHANGED
    }

    private fun confirmTtl(p: Pick): Long = if (p.replacing) PICK_REPLACE_TTL_MS else PICK_CONFIRM_TTL_MS

    private fun openLocked(id: String?): Pick? {
        val p = pick ?: return null
        if (env.now() >= p.until) {
            expireLocked(p)
            return null
        }
        if (id != null && id != p.id) return null
        return p
    }

    private fun visibleLocked(): Pick? = openLocked(null)?.takeIf { !it.headless }

    private fun publishLocked(p: Pick) {
        if (pick !== p) return
        env.showPick(if (p.headless) null else card(p))
    }

    private fun card(p: Pick): LensCard {
        val controls = env.controls()
        if (p.stage == Stage.LIST) {
            val items = p.cands.map { c ->
                NavPickCards.Item(c.item.n, c.item.name, c.item.address, c.item.distanceM?.let(NavModeRule::formatDistance).orEmpty())
            }
            return NavPickCards.list(p.id, p.query, items, p.focus, controls)
        }
        val c = p.cands[p.chosen].item
        val dist = c.distanceM?.let(NavModeRule::formatDistance).orEmpty()
        val eta = NavModeRule.etaMin(c.distanceM, p.mode)
        val label = NavModeRule.label(p.mode)
        return if (p.replacing) NavPickCards.replace(p.id, c.name, label, eta, dist, p.currentLabel, controls)
        else NavPickCards.confirm(p.id, c.name, c.address, label, eta, dist, controls)
    }

    /** Toglie la scelta [p] (se è ancora quella aperta); [why] nel log ("annullata: ..."). */
    private fun closeLocked(p: Pick, why: String?, event: NavEvent?, sendEvent: Boolean) {
        if (pick !== p) return
        pick = null
        env.showPick(null)
        why?.let { env.log("annullata: $it") }
        if (sendEvent && event != null && p.live) env.onEvent(event)
    }

    private fun expireLocked(p: Pick) {
        if (pick !== p) return
        pick = null
        env.showPick(null)
        env.log("scaduta: fase=${phase(p)}")
        if (p.live) env.onEvent(NavEvent(HubClient.NAV_EVENT_EXPIRED, p.id))
    }

    /** Scadenza della scelta: rimessa se il TTL è stato rinnovato (swipe, attesa dietro la manovra). */
    private fun scheduleExpiry(p: Pick) {
        val wait = (p.until - env.now()).coerceAtLeast(1L)
        env.schedule(wait) { checkExpiry(p) }
    }

    /** Scadenze dovute adesso (anche dai test, senza aspettare il timer). */
    fun expireDue() {
        val p = pick ?: return
        checkExpiry(p)
    }

    private fun checkExpiry(p: Pick) {
        var again = false
        synchronized(lock) {
            if (pick !== p) return
            if (env.now() >= p.until) expireLocked(p) else again = true
        }
        if (again) scheduleExpiry(p)
    }

    private fun phase(p: Pick): String = when {
        p.stage == Stage.LIST -> "list"
        p.replacing -> "replace"
        else -> "confirm"
    }

    // ── lente ────────────────────────────────────────────────────────────────

    /** Attesa della card sulla lente: SHOWN, DEFERRED (dietro la manovra), PENDING allo scadere. */
    private fun awaitLens(p: Pick, show: Show, deadline: Long): Lens {
        if (p.headless) return Lens.NONE
        val until = minOf(env.now() + show.lensWaitMs, deadline)
        while (true) {
            val tag = synchronized(lock) { if (pick === p) p.tag else null } ?: return Lens.NONE
            val l = env.lensState(tag)
            if (l == Lens.SHOWN || l == Lens.DEFERRED) return l
            if (env.now() >= until) return if (l == Lens.NONE) Lens.NONE else Lens.PENDING
            env.sleep(POLL_MS)
        }
    }

    private fun outcome(op: NavOp, p: Pick, lens: Lens, gateReason: String?, show: Show, all: Boolean): NavOutcome {
        var lensReason = gateReason
        var closed = false
        // Catena "mostra sugli occhiali": niente lista tardiva (doppione con la chat), salvo "dietro la manovra"
        if (gateReason == null && show.closeIfLate && (lens == Lens.PENDING || lens == Lens.NONE)) {
            synchronized(lock) { closeLocked(p, "fase=${phase(p)} via=lente non comparsa in tempo", null, sendEvent = false) }
            lensReason = REASON_LENS_FAILED
            closed = true
        }
        val hidden = p.headless || closed
        val stage = when {
            hidden && !show.live -> NavStage.NONE
            p.stage == Stage.LIST -> NavStage.LIST
            p.replacing -> NavStage.REPLACE
            else -> NavStage.CONFIRM
        }
        val lensField = when {
            hidden -> NavLensField.NONE
            lens == Lens.SHOWN -> NavLensField.SHOWN
            lens == Lens.NONE -> NavLensField.NONE
            else -> NavLensField.PENDING
        }
        val confirm = p.stage == Stage.CONFIRM
        val chosenItem = p.cands[p.chosen].item.let { it.copy(mode = p.mode, etaMin = NavModeRule.etaMin(it.distanceM, p.mode)) }
        return NavOutcome(
            op = op,
            status = NavStatus.OK,
            stage = stage,
            lens = lensField,
            worn = env.worn(),
            wornKnown = true,
            pick = if (closed) null else p.id,
            modeWhy = p.why,
            results = if (all && !confirm) p.cands.map { it.item } else if (all) p.cands.map { if (it === p.cands[p.chosen]) chosenItem else it.item } else listOf(chosenItem),
            chosen = if (confirm) chosenItem.n else null,
            mode = if (confirm) p.mode else null,
            currentDestination = if (p.replacing && stage != NavStage.NONE) p.currentLabel else null,
            currentMode = if (p.replacing && stage != NavStage.NONE) p.currentMode else null,
            lensReason = lensReason,
            deferred = lens == Lens.DEFERRED && !hidden,
        )
    }

    private fun navigating(st: NavState): Boolean = st is NavState.Guiding || st is NavState.Routing

    private fun labelOf(st: NavState): String = when (st) {
        is NavState.Guiding -> st.destinationLabel
        is NavState.Routing -> st.destinationLabel
        else -> ""
    }

    private fun modeOf(st: NavState): NavTravelMode? = when (st) {
        is NavState.Guiding -> st.travelMode
        is NavState.Routing -> st.travelMode
        else -> null
    }

    private fun clock(epochMs: Long): String = SimpleDateFormat("HH:mm", Locale.ITALY).format(Date(epochMs))

    companion object {
        const val TAG = "JarvisNavVoice"

        /** Tempo dell'app per un `nav_*` (3.2.4): l'hub aspetta 9 s. */
        const val NAV_TOOL_BUDGET_MS = 8_000L
        const val FIX_WAIT_MS = 2_000L
        const val SEARCH_TIMEOUT_MS = 5_000L
        /** Lente: al più tanto, poi `lens:"pending"` (la card arriva da sola). */
        const val LENS_WAIT_MS = 2_500L
        /** Tempo tenuto per la lente quando la ricerca è lenta. */
        private const val LENS_RESERVE_MS = 500L
        const val START_WAIT_MS = 6_000L
        const val NEEDS_PHONE_WINDOW_MS = 8_000L
        const val PICK_LIST_TTL_MS = 45_000L
        const val PICK_CONFIRM_TTL_MS = 30_000L
        const val PICK_REPLACE_TTL_MS = 20_000L
        const val POLL_MS = 100L
        private const val POLL_WATCH_MS = 500L

        /** Controllo di un avvio: poco oltre il tempo massimo del motore ([NavGuidance.ROUTING_TIMEOUT_MS]). */
        private const val START_WATCH_MAX_MS = NavGuidance.ROUTING_TIMEOUT_MS + 5_000L
        /** Un avvio conta ancora come "appena fatto" per tanto (poi "vai" senza scelta è di nuovo `no_pick`). */
        const val RECENT_START_MS = 60_000L
        /** Tempo del motore per prendere un avvio appena chiesto (thread principale). */
        private const val ENGINE_TAKE_MS = 5_000L
        /** [StartWatch.pick] di un avvio dal telefono: non nasce da una scelta. */
        private const val FROM_PHONE = ""

        const val NOTICE_STARTED = "Si parte"
        const val NOTICE_COMPUTING = "Percorso già in calcolo"
        const val NOTICE_NEEDS_PHONE = "Non parte: sblocca il telefono e tocca la notifica"
        const val NOTICE_FAILED = "Navigazione non partita"
        const val NOTICE_MS = 3_000L
        const val NOTICE_NEEDS_PHONE_MS = 10_000L

        /** Motivo dell'ack quando la lista non compare in tempo (3.3.2). */
        const val REASON_LENS_FAILED = "lens_failed"

        private val rnd = SecureRandom()
        private const val ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789"

        /** Id della scelta: 6 caratteri `[a-z0-9]`. */
        fun randomPickId(): String = buildString { repeat(6) { append(ALPHABET[rnd.nextInt(ALPHABET.length)]) } }

        @Volatile private var instance: NavVoiceFlow? = null

        /** Istanza unica del processo (una scelta sola), con l'ambiente Android. */
        fun get(context: android.content.Context): NavVoiceFlow =
            instance ?: synchronized(this) { instance ?: NavVoiceFlow(NavVoiceAndroidEnv(context.applicationContext)).also { instance = it } }

        /** Istanza già creata, senza crearla (GlassesLink a riposo). */
        fun peek(): NavVoiceFlow? = instance
    }
}

/**
 * Ambiente Android di [NavVoiceFlow]: preferenze, chiave e termini, posizione ([PhoneGeo.forNav] o il
 * fix agganciato della guida), Places, motore sul thread principale, lente ([GlassesLink]),
 * notifica `needs_phone`, log esportabile ([NavLog]).
 */
internal class NavVoiceAndroidEnv(private val app: android.content.Context) : NavVoiceFlow.Env {
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val navPrefs by lazy { NavPrefs(app) }
    private val dest by lazy { NavDestinations(app) }

    /** Motore già creato (dal thread principale, all'attach degli occhiali), altrimenti creato lì. */
    private fun engine(): NavEngine? = runCatching {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return@runCatching Nav.engine(app)
        val latch = java.util.concurrent.CountDownLatch(1)
        var e: NavEngine? = null
        main.post { e = runCatching { Nav.engine(app) }.getOrNull(); latch.countDown() }
        latch.await(2, java.util.concurrent.TimeUnit.SECONDS)
        e
    }.getOrNull()

    override fun now(): Long = android.os.SystemClock.elapsedRealtime()
    override fun wallNow(): Long = System.currentTimeMillis()
    override fun sleep(ms: Long) = Thread.sleep(ms)
    override fun schedule(delayMs: Long, block: () -> Unit) {
        main.postDelayed({ runCatching(block).onFailure { NavLog.i(NavVoiceFlow.TAG, "lavoro in coda fallito: ${it.javaClass.simpleName}") } }, delayMs)
    }

    override fun enabled(): Boolean = com.jarvis.voice.mobile.glasses.GlassesPrefs(app).navVoice

    override fun readiness(): String? = when {
        !NavKeys.hasMapsApiKey(app) -> NavStatus.NO_KEY
        engine()?.termsAccepted() != true -> NavStatus.TERMS
        else -> null
    }

    override fun fix(waitMs: Long): NavHere? {
        val e = engine()
        if (e != null && NavGuidance.isActive(e.state.value)) {
            e.location.value?.let { f ->
                return NavHere(f.point, f.accuracyM, ((now() - f.atMs) / 1_000L).coerceAtLeast(0L))
            }
        }
        val g = com.jarvis.voice.mobile.glasses.PhoneGeo.forNav(app, waitMs) ?: return null
        return NavHere(GeoPoint(g.lat, g.lon), g.accM?.toFloat(), g.ageS)
    }

    override fun matchFavorites(query: String): List<NavFavorite> = dest.matchFavorites(query)

    override fun search(query: String, near: GeoPoint, nearby: Boolean, openNow: Boolean, timeoutMs: Long): NavSearchResult =
        dest.searchBlocking(query, near, NavSearchOptions(nearby, openNow), timeoutMs)

    override fun engineState(): NavState = engine()?.state?.value ?: NavState.Idle
    override fun navId(): Long = engine()?.navId?.value ?: 0L

    // Thread principale occupato: nessuna decisione in questo giro (navId 0), si riprova al prossimo
    override fun engineSnapshot(): Pair<NavState, Long> = onMain { engineState() to navId() } ?: (NavState.Idle to 0L)

    override fun computing(): NavComputing? = onMain { engine()?.computing() }

    /** [read] sul thread principale, al più un secondo; null = non riuscito. */
    private fun <T> onMain(read: () -> T): T? {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return read()
        val latch = java.util.concurrent.CountDownLatch(1)
        var value: T? = null
        main.post { value = runCatching(read).getOrNull(); latch.countDown() }
        latch.await(1, java.util.concurrent.TimeUnit.SECONDS)
        return value
    }

    override fun startEngine(destination: NavDestination, mode: NavTravelMode) {
        main.post {
            runCatching {
                Nav.dropPendingNotices(app)
                Nav.engine(app).start(destination, mode)
            }
                .onFailure { NavLog.i(NavVoiceFlow.TAG, "avvio non riuscito: ${it.javaClass.simpleName}") }
        }
    }

    override fun stopEngine() {
        main.post { runCatching { Nav.engine(app).stop() } }
    }

    override fun saveMode(mode: NavTravelMode) {
        navPrefs.travelMode = mode
    }

    override fun controls(): Boolean = com.jarvis.voice.mobile.glasses.GlassesLink.navPickControls()
    override fun showPick(card: com.jarvis.voice.glasses.LensCard?) = com.jarvis.voice.mobile.glasses.GlassesLink.setNavPick(card)
    override fun lensState(tag: String): NavVoiceFlow.Lens = com.jarvis.voice.mobile.glasses.GlassesLink.navPickLensState(tag)
    override fun worn(): Boolean? = runCatching { com.jarvis.voice.glasses.GlassesSdk.firstGlasses()?.worn }.getOrNull()
    override fun notice(title: String, ms: Long) = com.jarvis.voice.mobile.glasses.GlassesLink.navVoiceNotice(title, ms)

    override fun needsPhone(destination: NavDestination, mode: NavTravelMode) {
        NavStartActivity.remember(destination, mode)
        com.jarvis.voice.mobile.glasses.NavNotification.postNeedsPhone(app, destination.label)
    }

    override fun onEvent(event: NavEvent) = com.jarvis.voice.mobile.glasses.GlassesLink.sendNavEvent(event)

    override fun fgsLocation(): Boolean = com.jarvis.voice.mobile.glasses.PhoneGeo.fgsHasLocation

    override fun foreground(): Boolean = runCatching {
        val info = android.app.ActivityManager.RunningAppProcessInfo()
        android.app.ActivityManager.getMyMemoryState(info)
        info.importance <= android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }.getOrDefault(false)

    override fun log(line: String) = NavLog.i(NavVoiceFlow.TAG, line)
}
