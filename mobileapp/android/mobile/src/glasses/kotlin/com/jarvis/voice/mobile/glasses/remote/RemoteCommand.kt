package com.jarvis.voice.mobile.glasses.remote

import com.jarvis.voice.glasses.GlassesLinkState
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Protocollo del canale telefono <-> glasses-remote (TELECOMANDO.md, sezione 3.3): comandi
 * ammessi, controllo di scadenza e duplicati, messaggi in uscita e in entrata. Logica pura,
 * testabile senza Android.
 */

/** Comandi che il servizio può mandare al telefono. Lista chiusa: niente testo libero. */
enum class RemoteCmd(val wire: String) {
    ASK("ask"),
    LIVE("live"),
    STOP("stop");

    companion object {
        fun of(wire: String?): RemoteCmd? = values().firstOrNull { it.wire == wire }
    }
}

/** Motivi di rifiuto mandati nell'ack (gli altri della sezione 3.2 li decide il servizio). */
object RemoteReason {
    const val BUSY = "busy"
    const val MIC_NOT_ARMED = "mic_not_armed"
    const val GLASSES_DISCONNECTED = "glasses_disconnected"
    const val DISABLED = "disabled"
    const val EXPIRED = "expired"
    const val UNKNOWN_CMD = "unknown_cmd"
}

/** Stato che il telefono manda al servizio a ogni cambio (la lente lo mostra). */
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
        .put("t", "state")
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
    }
}

/**
 * Filtro dei `cmd` in arrivo: id già visti (ultimi [capacity]) scartati senza risposta, comandi
 * scaduti o sconosciuti rifiutati con un ack. Un comando arrivato tardi non deve mai accendere il
 * microfono: `exp` è l'orario del servizio + 4 s, il servizio aspetta l'ack 5 s e poi manda
 * `cancel` ([cancel]); [stillValid] ricontrolla entrambe le cose al momento dell'esecuzione.
 * Si assume l'orologio del telefono allineato a quello del server entro circa 1 s (NTP).
 */
class RemoteCommandGate(
    private val clock: () -> Long,
    private val capacity: Int = 64,
) {
    sealed interface Verdict {
        data class Accept(val id: String, val cmd: RemoteCmd, val exp: Long) : Verdict
        data class Reject(val id: String, val reason: String) : Verdict
        /** Senza id valido o già visto: nessuna risposta. */
        data object Drop : Verdict
    }

    private val seen = LinkedHashSet<String>()
    private val cancelled = LinkedHashSet<String>()

    @Synchronized
    fun check(msg: JSONObject): Verdict {
        val id = msg.optString("id", "")
        if (id.isEmpty() || id.length > MAX_ID_LEN) return Verdict.Drop
        if (!seen.add(id)) return Verdict.Drop
        while (seen.size > capacity) seen.remove(seen.first())
        val now = clock()
        val exp = msg.optLong("exp", 0L)
        // Scaduto, oppure troppo nel futuro (orologio del servizio sballato): mai eseguire
        if (exp <= now || exp > now + MAX_FUTURE_MS) return Verdict.Reject(id, RemoteReason.EXPIRED)
        val cmd = RemoteCmd.of(msg.optString("cmd", "")) ?: return Verdict.Reject(id, RemoteReason.UNKNOWN_CMD)
        return Verdict.Accept(id, cmd, exp)
    }

    /** `cancel` del servizio: l'ack non è arrivato in tempo, la lente ha già detto "non risponde". */
    @Synchronized
    fun cancel(id: String) {
        if (id.isEmpty() || id.length > MAX_ID_LEN) return
        cancelled.add(id)
        while (cancelled.size > capacity) cancelled.remove(cancelled.first())
    }

    /** Da chiamare subito prima di eseguire: non annullato e non ancora scaduto. */
    @Synchronized
    fun stillValid(id: String, exp: Long): Boolean = id !in cancelled && exp > clock()

    companion object {
        const val MAX_ID_LEN = 64
        /** Il servizio manda exp = ora + 4 s: oltre 15 s l'orologio di uno dei due è sbagliato. */
        const val MAX_FUTURE_MS = 15_000L
    }
}

/** Richiesta di abbinamento arrivata dal servizio (la lente mostra lo stesso codice). */
data class PairRequest(val pairId: String, val code: String, val ua: String, val ip: String, val exp: Long) {
    companion object {
        private val CODE = Regex("^[0-9]{6}$")

        /** null se il messaggio non è valido (id assente, codice non di 6 cifre). */
        fun parse(msg: JSONObject): PairRequest? {
            val id = msg.optString("pair_id", "")
            val code = msg.optString("code", "")
            if (id.isEmpty() || id.length > RemoteCommandGate.MAX_ID_LEN || !CODE.matches(code)) return null
            return PairRequest(
                pairId = id,
                code = code,
                ua = msg.optString("ua", "").take(MAX_TEXT),
                ip = msg.optString("ip", "").take(MAX_TEXT),
                exp = msg.optLong("exp", 0L),
            )
        }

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

/** Occhiali abbinati, dalla lista del servizio. */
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

/** Messaggi dal telefono al servizio. */
object RemoteMsg {
    const val PROTOCOL_VERSION = 1

    fun hello(app: String): JSONObject = JSONObject().put("t", "hello").put("v", PROTOCOL_VERSION).put("app", app)

    fun ackOk(id: String, result: String): JSONObject =
        JSONObject().put("t", "ack").put("id", id).put("ok", true).put("result", result)

    fun ackFail(id: String, reason: String): JSONObject =
        JSONObject().put("t", "ack").put("id", id).put("ok", false).put("reason", reason)

    fun pairWindow(): JSONObject = JSONObject().put("t", "pair_window").put("open", true)

    fun pairApprove(pairId: String, name: String): JSONObject =
        JSONObject().put("t", "pair_approve").put("pair_id", pairId).put("name", name)

    fun pairDeny(pairId: String): JSONObject = JSONObject().put("t", "pair_deny").put("pair_id", pairId)

    fun devicesGet(): JSONObject = JSONObject().put("t", "devices_get")

    fun revoke(deviceId: String): JSONObject = JSONObject().put("t", "revoke").put("device_id", deviceId)
}
