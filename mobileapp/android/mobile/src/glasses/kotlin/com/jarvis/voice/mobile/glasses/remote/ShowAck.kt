package com.jarvis.voice.mobile.glasses.remote

import org.json.JSONObject

/**
 * Esito di un contenuto per la lente (D), per POST /phone/show/ack (DESIGN-fase3-4.md, 7.4):
 * `{"id","ok":true,"result":"shown","lat_ms"}` oppure `{"id","ok":false,"reason"}`.
 */
data class ShowAck(
    val id: String,
    val ok: Boolean,
    val reason: String? = null,
    /** Dalla ricezione del messaggio FCM alla card sulla lente. */
    val latMs: Long? = null,
) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("ok", ok).apply {
        if (ok) {
            put("result", RESULT_SHOWN)
            latMs?.let { put("lat_ms", it.coerceAtLeast(0L)) }
        } else {
            put("reason", reason ?: BAD_CONTENT)
        }
    }

    companion object {
        const val RESULT_SHOWN = "shown"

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

        fun shown(id: String, latMs: Long) = ShowAck(id, true, latMs = latMs)
        fun fail(id: String, reason: String) = ShowAck(id, false, reason = reason)
    }
}
