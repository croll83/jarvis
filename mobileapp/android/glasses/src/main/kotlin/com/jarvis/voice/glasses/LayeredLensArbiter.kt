package com.jarvis.voice.glasses

/**
 * [LensArbiter] a livelli (DESIGN-navigazione.md, 1.5; compito 8 di N0).
 *
 * Senza navigazione l'ordine di oggi di `GlassesLink.currentCard()`: avviso, conferma, contenuto,
 * stato (live, turno o risposta finale). Con la navigazione la tabella della 1.5, con la finestra di
 * manovra (FM) di [ManeuverWindow]:
 *
 * | livello | fuori dalla FM | dentro la FM |
 * |:-|:-|:-|
 * | 1 avviso | card d'avviso | `NAV` pieno; l'avviso aspetta ([LensArbiterDecision.alertDeferred]) e compare dopo |
 * | 2 conferma | card di conferma con la riga di navigazione nel meta | `NAV` pieno, la conferma aspetta al più [CONFIRM_WAIT_MS] |
 * | 3 manovra | - | `NAV` pieno |
 * | 4 contenuto | il contenuto per al più [CONTENT_MAX_MS] (liste con scelta: finché si sceglie) | in coda |
 * | 5 live o turno | `NAV_STRIP` con il testo della live | `NAV` pieno |
 * | 6 navigazione | `NAV` pieno con "mappa sempre" o [NavLensInput.peek], niente con "solo manovre" ([NavLensInput.dark] fra manovre vicine, [ManeuverWindow.State.keepLens], o sempre con [NavLensInput.keepDark]; mappa con [ManeuverWindow.State.reopening]) | `NAV` pieno |
 *
 * Sopra tutti, livello 0: [LensArbiterInput.urgent] (domanda locale di chi indossa, "Fermo la
 * navigazione?"), anche dentro la FM.
 *
 * Lente nascosta ([NavLensInput.hiddenUntilWindow]): niente navigazione, né mappa né banda, finché
 * il chiamante non toglie il flag (alla prossima manovra, vedi [DefaultNavLensRecovery.onManeuver]); gli
 * altri livelli restano come senza navigazione. Finché non c'è il primo fotogramma
 * ([NavLensInput.full] null) la FM non copre niente.
 *
 * Con stato: da quanto è sulla lente il contenuto (fuori dalla FM), da quanto aspetta la conferma,
 * la durata della FM. Un'istanza per GlassesLink, un thread solo.
 */
class LayeredLensArbiter(private val window: ManeuverWindow = ManeuverWindow()) : LensArbiter {

    /** Contenuto (per [LensCard.tag]) sulla lente con la navigazione: tempo accumulato fuori dalla FM. */
    private var contentTag: String? = null
    private var contentShownMs = 0L
    private var contentLastAt: Long? = null
    /** Contenuti già mostrati per [CONTENT_MAX_MS] con la navigazione: il chiamante li toglie. */
    private val retired = ArrayDeque<String>()

    /** Conferma in attesa della fine della manovra e da quando. */
    private var confirmTag: String? = null
    private var confirmWaitSince: Long? = null

    /** Ultimo stato della finestra di manovra, per i log. */
    var lastWindow: ManeuverWindow.State = ManeuverWindow.State(false, ManeuverWindow.Reason.NONE)
        private set

    /** Anticipo della riapertura della lente prima della FM ([ManeuverWindow.reopenLeadS]). */
    val reopenLeadS: Int get() = window.reopenLeadS

    override fun decide(input: LensArbiterInput): LensArbiterDecision {
        val nav = input.nav
        if (nav == null) {
            resetNav()
            return today(input)
        }
        val now = input.nowMs
        input.urgent?.let { u ->
            val w = window.update(
                now, nav.distanceToStepM, nav.timeToStepS, nav.speedMps, nav.walking,
                nav.startedAtMs, nav.reroutedAtMs, nav.rerouting, nav.arrived, maneuverKey = nav.maneuverKey,
            )
            lastWindow = w
            contentLastAt = null
            return LensArbiterDecision(u, LensLayer.CONFIRM, maneuverWindow = w.open)
        }
        // Qualcosa in coda per la manovra: solo allora la FM può rilasciarsi dopo la durata massima
        val queued = input.alert != null || input.confirm != null ||
            input.content?.let { it.tag.isEmpty() || it.tag !in retired } == true
        val w = window.update(
            now, nav.distanceToStepM, nav.timeToStepS, nav.speedMps, nav.walking,
            nav.startedAtMs, nav.reroutedAtMs, nav.rerouting, nav.arrived, queued, nav.maneuverKey,
        )
        lastWindow = w
        val full = nav.full?.takeIf { !nav.hiddenUntilWindow }
        val strip = nav.strip?.takeIf { !nav.hiddenUntilWindow }
        // La FM copre solo se c'è una mappa da mostrare
        val fm = w.open && full != null

        val content = input.content?.takeIf { it.tag.isEmpty() || it.tag !in retired }
        if (content?.tag != contentTag) {
            contentTag = content?.tag
            contentShownMs = 0L
            contentLastAt = null
        }
        val confirm = input.confirm
        if (confirm?.tag != confirmTag) {
            confirmTag = confirm?.tag
            confirmWaitSince = null
        }

        fun decision(
            card: LensCard?, layer: LensLayer, contentDeferred: Boolean = false, confirmDeferred: Boolean = false,
            alertDeferred: Boolean = false,
        ): LensArbiterDecision {
            if (layer != LensLayer.CONTENT) contentLastAt = null
            return LensArbiterDecision(
                card, layer, maneuverWindow = w.open, contentDeferred = contentDeferred,
                confirmDeferred = confirmDeferred, alertDeferred = alertDeferred,
            )
        }

        // 1. avviso (dentro la FM aspetta: il chiamante ne ferma la scadenza, compare dopo)
        input.alert?.let { alert ->
            return if (fm) decision(full, LensLayer.MANEUVER, contentDeferred = content != null, confirmDeferred = confirm != null, alertDeferred = true)
            else decision(alert, LensLayer.ALERT)
        }
        // 2. conferma
        if (confirm != null) {
            if (!fm) return decision(LensStatus.withNavLine(confirm, nav.navLine), LensLayer.CONFIRM)
            val since = confirmWaitSince ?: now.also { confirmWaitSince = it }
            if (now - since < CONFIRM_WAIT_MS) {
                return decision(full, LensLayer.MANEUVER, contentDeferred = content != null, confirmDeferred = true)
            }
            // Aspettato abbastanza: la conferma passa anche dentro la manovra (il sì a voce vale sempre)
            return decision(confirm, LensLayer.CONFIRM)
        }
        // 3. manovra
        if (fm) return decision(full, LensLayer.MANEUVER, contentDeferred = content != null)
        // 4. contenuto, fuori dalla FM
        if (content != null) {
            if (!input.contentChoose) {
                contentLastAt?.let { contentShownMs += (now - it).coerceAtLeast(0) }
                if (contentShownMs >= CONTENT_MAX_MS && content.tag.isNotEmpty()) {
                    retire(content.tag)
                    contentTag = null
                    contentShownMs = 0L
                    contentLastAt = null
                    return decide(input)
                }
            }
            contentLastAt = now
            return decision(content, LensLayer.CONTENT)
        }
        // 5. live o turno
        input.live?.let { live ->
            return if (strip != null) decision(LensStatus.navStrip(strip, live), LensLayer.LIVE)
            else decision(live, LensLayer.LIVE)
        }
        // 6. navigazione. "Solo vicino alle manovre" fuori dalla FM: lente spenta; fra due manovre
        // troppo vicine per chiudere la sessione la card nera (sessione aperta, sulla lente non si
        // vede niente), la mappa solo poco prima della FM (riapertura in anticipo), vedi
        // ManeuverWindow.State.keepLens e reopening. Prima la mappa restava anche fra le manovre:
        // in città "solo vicino alle manovre" era identico a "mappa sempre" (review della 0.7.3)
        if (full != null && (nav.mode == LensNavMode.ALWAYS || nav.peek || w.reopening)) return decision(full, LensLayer.NAV)
        // keepDark: nera a qualunque distanza, così gli occhiali non mostrano la home di Meta (prova
        // su strada del 16/12). Non dipende dal fotogramma: nel tratto nero la mappa non si disegna
        if (nav.mode == LensNavMode.MANEUVERS_ONLY && nav.keepDark && nav.dark != null && !nav.hiddenUntilWindow) {
            return decision(nav.dark, LensLayer.NAV)
        }
        if (full != null && w.keepLens) return decision(nav.dark ?: full, LensLayer.NAV)
        return decision(null, LensLayer.NONE)
    }

    /**
     * Il contenuto [tag] è stato sulla lente [CONTENT_MAX_MS] con la navigazione attiva: è tornata
     * la mappa, e il chiamante lo toglie (tocchi e swipe non devono più andare a lui).
     */
    fun isContentRetired(tag: String): Boolean = tag.isNotEmpty() && tag in retired

    override fun reset() {
        resetNav()
    }

    private fun resetNav() {
        window.reset()
        lastWindow = ManeuverWindow.State(false, ManeuverWindow.Reason.NONE)
        contentTag = null
        contentShownMs = 0L
        contentLastAt = null
        retired.clear()
        confirmTag = null
        confirmWaitSince = null
    }

    private fun retire(tag: String) {
        retired.addLast(tag)
        while (retired.size > MAX_RETIRED) retired.removeFirst()
    }

    /** L'ordine di oggi (`GlassesLink.currentCard()` della 0.6.7), senza navigazione. */
    private fun today(input: LensArbiterInput): LensArbiterDecision {
        input.urgent?.let { return LensArbiterDecision(it, LensLayer.CONFIRM, maneuverWindow = false) }
        input.alert?.let { return LensArbiterDecision(it, LensLayer.ALERT, maneuverWindow = false) }
        input.confirm?.let { return LensArbiterDecision(it, LensLayer.CONFIRM, maneuverWindow = false) }
        input.content?.let { return LensArbiterDecision(it, LensLayer.CONTENT, maneuverWindow = false) }
        input.live?.let {
            return LensArbiterDecision(it, if (input.liveActive) LensLayer.LIVE else LensLayer.STATUS, maneuverWindow = false)
        }
        return LensArbiterDecision(null, LensLayer.NONE, maneuverWindow = false)
    }

    companion object {
        /** Con la navigazione un contenuto resta al più tanto (o il suo ttl, se più corto), poi torna la mappa. */
        const val CONTENT_MAX_MS = 10_000L
        /** Dentro la FM una conferma aspetta al più tanto (la conferma dura 60 s, il sì a voce vale sempre). */
        const val CONFIRM_WAIT_MS = 15_000L
        private const val MAX_RETIRED = 16
    }
}
