package com.jarvis.voice.mobile.glasses.remote

import org.json.JSONObject

/**
 * Esito di un contenuto per la lente (D), per POST /phone/show/ack (DESIGN-fase3-4.md, 7.4):
 * `{"id","ok":true,"result":"shown","lat_ms"}` oppure `{"id","ok":false,"reason"}`. Con la
 * navigazione a voce (DESIGN-nav-voce.md 3.3.2) anche `result` `deferred` e `done`, il blocco
 * [nav] (con i risultati anche quando la lente non c'è) e il motivo [NAV_FAILED].
 */
data class ShowAck(
    val id: String,
    val ok: Boolean,
    val reason: String? = null,
    /** Dalla ricezione del messaggio FCM alla card sulla lente. */
    val latMs: Long? = null,
    /** Priorità con cui FCM ha consegnato il messaggio (`high` o `normal`), per le prove F8 e F9. */
    val prio: String? = null,
    /** Dall'invio di FCM alla ricezione sul telefono (sentTime di FCM). */
    val fcmLatMs: Long? = null,
    /** [RESULT_SHOWN], [RESULT_DEFERRED] o [RESULT_DONE]; null = [RESULT_SHOWN]. */
    val result: String? = null,
    /** Blocco `nav` dell'esito (3.1.2), solo per `kind:"nav"`. Mai coordinate. */
    val nav: JSONObject? = null,
) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("ok", ok).apply {
        if (ok) {
            put("result", result ?: RESULT_SHOWN)
            latMs?.let { put("lat_ms", it.coerceAtLeast(0L)) }
        } else {
            put("reason", reason ?: BAD_CONTENT)
        }
        prio?.let { put("prio", it) }
        fcmLatMs?.let { put("fcm_lat_ms", it.coerceAtLeast(0L)) }
        nav?.let { put("nav", it) }
    }

    /** Lo stesso esito con come è arrivato il messaggio FCM (null = sconosciuto). */
    fun with(meta: PushMeta?): ShowAck = if (meta == null) this else copy(prio = meta.prio, fcmLatMs = meta.latMs)

    /** Per il log: esito e motivo, del blocco `nav` solo op, status, stage, lens e numero di risultati. */
    fun logText(): String = (if (ok) "${result ?: RESULT_SHOWN}${latMs?.let { " in $it ms" } ?: ""}" else reason ?: BAD_CONTENT) +
        (nav?.let { n -> " nav(op=${n.optString("op")} status=${n.optString("status")} stage=${n.optString("stage")} " +
            "lens=${n.optString("lens")} risultati=${n.optJSONArray("results")?.length() ?: 0})" } ?: "")

    override fun toString(): String = "ShowAck(id=$id, ${logText()})"

    companion object {
        const val RESULT_SHOWN = "shown"
        /** In coda dietro una manovra della navigazione in corso: compare dopo la svolta. */
        const val RESULT_DEFERRED = "deferred"
        /** Op della navigazione senza lente (`start`, `stop`, `status`) eseguita. */
        const val RESULT_DONE = "done"

        // Motivi del telefono (gli altri, no_phone, push_failed, phone_timeout, rate, bad_request, li decide il servizio)
        const val DISABLED = "disabled"
        const val EXPIRED = "expired"
        const val FETCH_FAILED = "fetch_failed"
        const val BAD_CONTENT = "bad_content"
        const val GLASSES_DISCONNECTED = "glasses_disconnected"
        const val NOT_WORN = "not_worn"
        const val FOLDED = "folded"
        const val LENS_FAILED = "lens_failed"
        const val FGS_DENIED = "fgs_denied"
        /** Navigazione a voce: `nav.status` diverso da `ok`. */
        const val NAV_FAILED = "nav_failed"

        fun shown(id: String, latMs: Long) = ShowAck(id, true, latMs = latMs)
        fun fail(id: String, reason: String) = ShowAck(id, false, reason = reason)
    }
}
