package com.jarvis.voice.mobile.glasses.remote

import android.util.Log
import com.jarvis.voice.glasses.LensContent
import com.jarvis.voice.mobile.glasses.nav.NavLensField
import com.jarvis.voice.mobile.glasses.nav.NavOp
import com.jarvis.voice.mobile.glasses.nav.NavOutcome
import com.jarvis.voice.mobile.glasses.nav.NavRequest
import com.jarvis.voice.mobile.glasses.nav.NavStage
import com.jarvis.voice.mobile.glasses.nav.NavStatus
import com.jarvis.voice.mobile.glasses.nav.NavVoiceFlow
import org.json.JSONObject

/**
 * "Mostra sugli occhiali" fuori dalla live, lato telefono (DESIGN-fase3-4.md, 5.3), dopo il
 * messaggio FCM `show` già filtrato da [RemotePushGate] e con il foreground service acceso:
 * contenuto scaricato da glasses-remote, validato, controlli sugli occhiali, card sulla lente,
 * ack con l'esito. Bloccante (HTTP e attesa della lente): mai dal thread principale.
 *
 * Le dipendenze Android stanno dietro [Env], così il flusso si prova sulla JVM.
 *
 * `kind:"nav"` (DESIGN-nav-voce.md 3.3.2): preferenza "Navigazione a voce" (spenta = `disabled`,
 * nessuna ricerca), scaricamento, validazione, ricerca di [NavVoiceFlow], poi i controlli sugli
 * occhiali e la lente; l'ack porta il blocco `nav` anche senza lente, così Hermes ha i risultati
 * per la chat. Op `start`, `stop`, `status`: niente controlli sugli occhiali, `result:"done"`.
 */
class LensShowDispatcher(
    private val env: Env,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Occhiali come li vede il DAT: [known] = il DAT ne ha visti, [connected] = link CONNECTED o CONNECTING. */
    data class GlassesView(val known: Boolean, val connected: Boolean, val hingeOpen: Boolean?, val worn: Boolean?)

    interface Env {
        /** Preferenza "Contenuti di Jarvis sulla lente". */
        fun enabled(): Boolean
        /** Preferenza "Navigazione a voce". */
        fun navEnabled(): Boolean
        /** Richiesta `nav` a [NavVoiceFlow.run] (bloccante). */
        fun nav(req: NavRequest, show: NavVoiceFlow.Show): NavOutcome
        fun fetch(id: String): RemoteApi.ShowFetch
        fun glasses(): GlassesView
        /** Card sulla lente (sessione aperta se serve), attesa al più [waitMs]; true = mostrata. */
        fun show(content: LensContent, id: String, waitMs: Long): Boolean
        fun ack(ack: ShowAck)
    }

    /**
     * [receivedAt] = arrivo del messaggio FCM (millisecondi epoch), per `lat_ms` e per l'attesa
     * della lente; [meta] = priorità e ritardo di FCM, che vanno nell'ack (prove F8 e F9).
     */
    fun run(id: String, receivedAt: Long, meta: PushMeta? = null): ShowAck {
        val ack = decide(id, receivedAt).with(meta)
        Log.i(TAG, "contenuto $id: ${ack.logText()}")
        env.ack(ack)
        return ack
    }

    private fun decide(id: String, receivedAt: Long): ShowAck {
        // Il tipo si sa solo dopo lo scaricamento: senza nessuna delle due preferenze niente fetch
        if (!env.enabled() && !env.navEnabled()) return ShowAck.fail(id, ShowAck.DISABLED)
        val json: JSONObject = when (val f = env.fetch(id)) {
            is RemoteApi.ShowFetch.Ok -> f.content
            RemoteApi.ShowFetch.Gone -> return ShowAck.fail(id, ShowAck.EXPIRED)
            RemoteApi.ShowFetch.Unauthorized -> return ShowAck.fail(id, ShowAck.FETCH_FAILED)
            is RemoteApi.ShowFetch.Failed -> {
                Log.w(TAG, "contenuto $id non scaricato: ${f.why}")
                return ShowAck.fail(id, ShowAck.FETCH_FAILED)
            }
        }
        val content = when (val p = LensContent.parse(json)) {
            is LensContent.Parsed.Ok -> p.content
            is LensContent.Parsed.Bad -> {
                Log.w(TAG, "contenuto $id non valido: ${p.why}")
                return ShowAck.fail(id, ShowAck.BAD_CONTENT)
            }
        }
        if (content.kind == LensContent.Kind.NAV) return decideNav(id, content, receivedAt)
        if (!env.enabled()) return ShowAck.fail(id, ShowAck.DISABLED)
        glassesReason()?.let { return ShowAck.fail(id, it) }
        if (!env.show(content, id, lensWaitMs(receivedAt))) return ShowAck.fail(id, ShowAck.LENS_FAILED)
        return ShowAck.shown(id, clock() - receivedAt)
    }

    /** Occhiali scollegati, piegati o non indossati: il motivo; null = si prova. */
    private fun glassesReason(): String? {
        val g = env.glasses()
        return when {
            g.known && !g.connected -> ShowAck.GLASSES_DISCONNECTED
            g.hingeOpen == false -> ShowAck.FOLDED
            // "indossati" sconosciuto: si prova lo stesso
            g.worn == false -> ShowAck.NOT_WORN
            else -> null
        }
    }

    /** `kind:"nav"` (3.3.2): prima la ricerca, poi gli occhiali; l'ack porta sempre il blocco. */
    private fun decideNav(id: String, content: LensContent, receivedAt: Long): ShowAck {
        if (!env.navEnabled()) return ShowAck.fail(id, ShowAck.DISABLED)
        val req = when (val p = NavRequest.fromContent(content.nav ?: JSONObject())) {
            is NavRequest.Parsed.Ok -> p.request
            is NavRequest.Parsed.Bad -> {
                Log.w(TAG, "contenuto $id: blocco nav non valido: ${p.why}")
                return ShowAck.fail(id, ShowAck.BAD_CONTENT)
            }
        }
        val lens = req.op == NavOp.SEARCH || req.op == NavOp.CHOOSE
        val show = NavVoiceFlow.Show(
            live = false,
            lensWaitMs = lensWaitMs(receivedAt),
            // Dopo la ricerca: occhiali, poi "Contenuti di Jarvis sulla lente" spenta
            gate = { glassesReason() ?: if (!env.enabled()) ShowAck.DISABLED else null },
            closeIfLate = true,
            listTtlMs = content.ttlS * 1_000L,
        )
        val out = env.nav(req, show)
        // "Già in calcolo" (prova su strada del 16/12): glasses-remote e orchestrator scartano un blocco
        // con uno `status` che non conoscono; `ok` con fase `routing` vuol dire lo stesso per Hermes
        val computing = out.status == NavStatus.COMPUTING
        val block = (if (computing) out.copy(status = NavStatus.OK) else out).toJson()
        if (computing || (out.ok && out.stage == NavStage.STARTED)) {
            return ShowAck(id, true, latMs = clock() - receivedAt, result = ShowAck.RESULT_DONE, nav = block)
        }
        if (!out.ok) return ShowAck(id, false, reason = ShowAck.NAV_FAILED, nav = block)
        if (!lens) return ShowAck(id, true, latMs = clock() - receivedAt, result = ShowAck.RESULT_DONE, nav = block)
        out.lensReason?.let { return ShowAck(id, false, reason = it, nav = block) }
        return when {
            out.deferred -> ShowAck(id, true, latMs = clock() - receivedAt, result = ShowAck.RESULT_DEFERRED, nav = block)
            out.lens == NavLensField.SHOWN -> ShowAck(id, true, latMs = clock() - receivedAt, result = ShowAck.RESULT_SHOWN, nav = block)
            else -> ShowAck(id, false, reason = ShowAck.LENS_FAILED, nav = block)
        }
    }

    /**
     * Attesa della lente: fino a [SHOW_DEADLINE_MS] dalla ricezione FCM, almeno [MIN_WAIT_MS].
     * Da freddo (processo nato da FCM, init del DAT, link, sessione 0,8-3,5 s, scaricamento) 6 s
     * fissi dopo lo scaricamento non bastavano (review 13/12). Dopo la scadenza la card non compare
     * più: glasses-remote smette di aspettare a 12 s dall'invio e Hermes ripiega su Telegram, un
     * contenuto mostrato dopo sarebbe un doppione.
     */
    fun lensWaitMs(receivedAt: Long): Long = (receivedAt + SHOW_DEADLINE_MS - clock()).coerceAtLeast(MIN_WAIT_MS)

    companion object {
        private const val TAG = "LensShow"
        /** Card sulla lente entro tanto dalla ricezione FCM (glasses-remote aspetta l'ack 12 s dall'invio). */
        const val SHOW_DEADLINE_MS = 10_000L
        const val MIN_WAIT_MS = 2_000L
    }
}
