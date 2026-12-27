package com.jarvis.voice.mobile.glasses.remote

import com.jarvis.voice.glasses.GlassesLinkState
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Protocollo tra telefono e glasses-remote (TELECOMANDO.md, sezione 11): comandi ammessi, motivi
 * di rifiuto, stato, ack, abbinamento. Logica pura, testabile senza Android. I messaggi FCM in
 * arrivo li valida [RemotePush], le chiamate HTTP le fa [RemoteApi].
 */

/** Comandi che il servizio può mandare al telefono. Lista chiusa: niente testo libero. */
enum class RemoteCmd(val wire: String) {
    ASK("ask"),
    LIVE("live"),
    /** Apre il menu Casa: niente microfono e mai "occupato". */
    CASA("casa"),
    STOP("stop");

    companion object {
        fun of(wire: String?): RemoteCmd? = values().firstOrNull { it.wire == wire }
    }
}

/**
 * Motivi di rifiuto mandati nell'ack (quelli che il servizio accetta dal telefono; gli altri,
 * `no_phone`, `push_failed`, `phone_timeout`, `rate`, li decide il servizio).
 */
object RemoteReason {
    const val BUSY = "busy"
    /** Android ha rifiutato il microfono al foreground service, anche aperto da un'activity. */
    const val MIC_DENIED = "mic_denied"
    const val GLASSES_DISCONNECTED = "glasses_disconnected"
    const val DISABLED = "disabled"
    const val EXPIRED = "expired"
    /** Il telefono ha mostrato la notifica "tocca per parlare": il comando parte al tocco. */
    const val TAP_NEEDED = "tap_needed"
    /** Servirebbe la notifica "tocca per parlare", ma le notifiche di Jarvis sono spente. */
    const val NOTIFICATIONS_OFF = "notifications_off"
    /** `casa` con "Casa sugli occhiali" spenta nelle impostazioni. */
    const val HOME_OFF = "home_off"
    /** `casa`: occhiali collegati, ma il menu non è arrivato sulla lente. */
    const val LENS_FAILED = "lens_failed"
    /** Comando fuori dalla lista: app più vecchia del servizio. */
    const val UNKNOWN_CMD = "unknown_cmd"
}

/** Stato che il telefono manda al servizio mentre il foreground service è acceso (POST /phone/state). */
data class RemoteState(
    val micArmed: Boolean,
    /** connected | disconnected | unknown, vedi [glassesOf]. */
    val glasses: String,
    /** true = voce e microfono della live sugli occhiali (HFP), false = telefono. */
    val audioOnGlasses: Boolean,
    /** idle | turn | live */
    val mode: String,
    val remoteOn: Boolean,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("mic", if (micArmed) "armed" else "not_armed")
        .put("glasses", glasses)
        .put("audio", if (audioOnGlasses) "glasses" else "phone")
        .put("mode", mode)
        .put("remote_on", remoteOn)

    companion object {
        const val GLASSES_CONNECTED = "connected"
        const val GLASSES_DISCONNECTED = "disconnected"
        const val GLASSES_UNKNOWN = "unknown"

        /**
         * Occhiali visti dal DAT: collegati se almeno uno è CONNECTED; scollegati solo se la
         * registrazione c'è e nessuno è CONNECTED o CONNECTING (l'apertura della sessione aspetta
         * un link CONNECTING, quindi non è un motivo di rifiuto); altrimenti non si sa.
         */
        fun glassesOf(registered: Boolean, links: Collection<GlassesLinkState>): String = when {
            links.any { it == GlassesLinkState.CONNECTED } -> GLASSES_CONNECTED
            links.any { it == GlassesLinkState.CONNECTING } -> GLASSES_UNKNOWN
            registered -> GLASSES_DISCONNECTED
            else -> GLASSES_UNKNOWN
        }

        fun modeOf(live: Boolean, busy: Boolean): String = when {
            live -> "live"
            busy -> "turn"
            else -> "idle"
        }

        /** Stato finale alla chiusura del foreground service: niente microfono, niente turno. */
        fun closed(remoteOn: Boolean) =
            RemoteState(micArmed = false, glasses = GLASSES_UNKNOWN, audioOnGlasses = false, mode = "idle", remoteOn = remoteOn)
    }
}

/**
 * Esito di un comando, per POST /phone/ack. [prio] è la priorità con cui FCM ha consegnato il
 * messaggio (`high` o `normal`: `normal` = declassato), [latMs] il ritardo tra l'invio a FCM e
 * l'arrivo sul telefono.
 */
data class RemoteAck(
    val id: String,
    val ok: Boolean,
    /** started | stopped, solo con [ok]. */
    val result: String? = null,
    /** Uno di [RemoteReason], solo senza [ok]. */
    val reason: String? = null,
    val prio: String? = null,
    val latMs: Long? = null,
) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("ok", ok).apply {
        if (ok) put("result", result ?: RESULT_STARTED) else put("reason", reason ?: RemoteReason.UNKNOWN_CMD)
        prio?.let { put("prio", it) }
        latMs?.let { put("lat_ms", it.coerceAtLeast(0L)) }
    }

    companion object {
        const val RESULT_STARTED = "started"
        const val RESULT_STOPPED = "stopped"

        fun ok(id: String, result: String, meta: PushMeta?) =
            RemoteAck(id, true, result = result, prio = meta?.prio, latMs = meta?.latMs)

        fun fail(id: String, reason: String, meta: PushMeta?) =
            RemoteAck(id, false, reason = reason, prio = meta?.prio, latMs = meta?.latMs)
    }
}

/** Come è arrivato un messaggio FCM: priorità di consegna e ritardo misurato. */
data class PushMeta(val prio: String, val latMs: Long?) {
    companion object {
        const val HIGH = "high"
        const val NORMAL = "normal"
    }
}

/** Richiesta di abbinamento, da GET /phone/pair/pending (la lente mostra lo stesso codice). */
data class PairRequest(val pairId: String, val code: String, val ua: String, val ip: String, val exp: Long) {
    companion object {
        private val CODE = Regex("^[0-9]{6}$")

        /** null se il messaggio non è valido (id assente, codice non di 6 cifre). */
        fun parse(msg: JSONObject): PairRequest? {
            val id = msg.optString("pair_id", "")
            val code = msg.optString("code", "")
            if (id.isEmpty() || id.length > MAX_ID_LEN || !CODE.matches(code)) return null
            return PairRequest(
                pairId = id,
                code = code,
                ua = msg.optString("ua", "").take(MAX_TEXT),
                ip = msg.optString("ip", "").take(MAX_TEXT),
                exp = msg.optLong("exp", 0L),
            )
        }

        const val MAX_ID_LEN = 64
        private const val MAX_TEXT = 200
    }
}

/**
 * Codice di abbinamento scritto da Marco (letto sulla lente) contro quello della richiesta. Il
 * telefono non mostra il codice: chi occupa la richiesta con il proprio browser non viene
 * approvato per distrazione, perché Marco non può scrivere un codice che sulla lente non c'è.
 */
object PairCode {
    /** Codici sbagliati dopo cui la richiesta si nega da sola. */
    const val MAX_WRONG = 2

    fun normalize(typed: String): String = typed.filter { it.isDigit() }.take(6)

    fun matches(typed: String, code: String): Boolean {
        val t = normalize(typed)
        return t.length == 6 && MessageDigest.isEqual(t.toByteArray(), code.toByteArray())
    }
}

/** Occhiali abbinati, dalla lista del servizio (`{"list":[...]}`). */
data class PairedDevice(val deviceId: String, val name: String, val created: Long, val lastUsed: Long) {
    companion object {
        fun parseList(msg: JSONObject): List<PairedDevice> {
            val arr: JSONArray = msg.optJSONArray("list") ?: return emptyList()
            return (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("device_id", "")
                if (id.isEmpty()) return@mapNotNull null
                PairedDevice(id, o.optString("name", "").take(80), o.optLong("created", 0L), o.optLong("last_used", 0L))
            }
        }
    }
}
