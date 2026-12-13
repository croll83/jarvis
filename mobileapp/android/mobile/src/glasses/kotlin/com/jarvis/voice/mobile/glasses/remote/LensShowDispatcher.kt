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
        /** Card sulla lente (sessione aperta se serve); true = mostrata. */
        fun show(content: LensContent, id: String): Boolean
        fun ack(ack: ShowAck)
    }

    /** [receivedAt] = arrivo del messaggio FCM (millisecondi epoch), per `lat_ms`. */
    fun run(id: String, receivedAt: Long): ShowAck {
        val ack = decide(id, receivedAt)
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
        if (!env.show(content, id)) return ShowAck.fail(id, ShowAck.LENS_FAILED)
        return ShowAck.shown(id, clock() - receivedAt)
    }

    private companion object {
        const val TAG = "LensShow"
    }
}
