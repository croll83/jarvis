package com.jarvis.voice.mobile.glasses.remote

import android.util.Log
import com.jarvis.voice.glasses.LensContent
import org.json.JSONObject

/**
 * "Mostra sugli occhiali" fuori dalla live, lato telefono (DESIGN-fase3-4.md, 5.3), dopo il
 * messaggio FCM `show` già filtrato da [RemotePushGate] e con il foreground service acceso:
 * contenuto scaricato da glasses-remote, validato, controlli sugli occhiali, card sulla lente,
 * ack con l'esito. Bloccante (HTTP e attesa della lente): mai dal thread principale.
 *
 * Le dipendenze Android stanno dietro [Env], così il flusso si prova sulla JVM.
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
        Log.i(TAG, "contenuto $id: " + if (ack.ok) "sulla lente in ${ack.latMs} ms" else ack.reason)
        env.ack(ack)
        return ack
    }

    private fun decide(id: String, receivedAt: Long): ShowAck {
        if (!env.enabled()) return ShowAck.fail(id, ShowAck.DISABLED)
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
        val g = env.glasses()
        when {
            g.known && !g.connected -> return ShowAck.fail(id, ShowAck.GLASSES_DISCONNECTED)
            g.hingeOpen == false -> return ShowAck.fail(id, ShowAck.FOLDED)
            // "indossati" sconosciuto: si prova lo stesso
            g.worn == false -> return ShowAck.fail(id, ShowAck.NOT_WORN)
        }
        if (!env.show(content, id, lensWaitMs(receivedAt))) return ShowAck.fail(id, ShowAck.LENS_FAILED)
        return ShowAck.shown(id, clock() - receivedAt)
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
