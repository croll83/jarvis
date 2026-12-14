package com.jarvis.voice.shared.hub

import com.jarvis.voice.shared.protocol.EndReason
import com.jarvis.voice.shared.protocol.LiveWake
import org.json.JSONArray
import org.json.JSONObject

/**
 * Interpretazione di `live_session_start` dall'orchestrator. Il ramo hub parte SOLO con
 * `backend == "hub"`: senza quel campo il messaggio è quello di oggi (sessione live Hermes)
 * e il comportamento resta invariato.
 */
sealed class HubLiveStart {

    /** Nessun backend hub: vecchio path, invariato. */
    object Legacy : HubLiveStart()

    /** backend hub ma messaggio inutilizzabile: non partire, rispondi con live_session_end(reason). */
    data class Invalid(val callId: String, val reason: String) : HubLiveStart()

    data class Start(
        val callId: String,
        val profile: String,
        val name: String,
        val voice: String,
        val locationId: String,
        val room: String,
        val deliver: List<String>,
        val host: String,
        val port: Int,
        /** Campo `vad` dell'offer (automaticActivityDetection di Gemini). Vuoto = default dell'hub. */
        val vad: Map<String, Any> = emptyMap(),
        /** Fase 3: req_id del live_start a cui risponde (vuoto = sessione nata altrove). */
        val reqId: String = "",
        /** Fase 3: "phrase" | "wake" | "tap" (vuoto = orchestrator senza Fase 3). */
        val origin: String = "",
        /**
         * Fase 3: `offer_extra` dell'orchestrator come testo JSON (oggetto opaco), null se assente.
         * Va nell'offer così com'è, più le sue chiavi al primo livello, come fa il wakeword-server.
         */
        val offerExtra: String? = null,
        /**
         * Campo `device` dell'offer, deciso dal peer e non dall'orchestrator: "glasses" per l'app
         * sugli occhiali Meta (l'hub cambia testi e regole, kind resta "orchestrator"). Vuoto = non mandato.
         */
        val device: String = "",
        /**
         * Campo `video` dell'offer: il peer ha una fotocamera e risponde agli `snapshot` dell'hub
         * (occhiali Meta con il permesso fotocamera). L'hub dà a Gemini lo strumento `guarda` solo
         * se c'è (service.py, `video_allowed`). false = non mandato, come prima.
         */
        val video: Boolean = false,
        /**
         * Fasi 3 e 4: strumenti della lente che il peer sa eseguire (`peer_tools`, solo i nomi), al
         * primo livello dell'offer. Vuoto = non mandato.
         */
        val peerTools: List<String> = emptyList(),
        /** Fasi 3 e 4: capacità del peer (`caps`: captions_phrase, confirm_tap, look). Vuoto = non mandato. */
        val caps: List<String> = emptyList(),
        /**
         * Campo `geo` dell'offer: posizione del telefono ({lat, lon, acc_m, age_s}), decisa dal peer
         * (opzione degli occhiali, permesso di posizione). null = non mandato, come prima.
         */
        val geo: LiveGeo? = null,
    ) : HubLiveStart() {
        /** Sessione nata da live_start (tap): accept tardivo dell'hub e ripiego classico in locale. */
        val fromRequest: Boolean get() = LiveWake.isRequestOrigin(origin)

        /**
         * Primo frame verso l'hub; i campi opzionali vuoti non vengono mandati.
         * [command] != null: sovrascrive `offer_extra.command` col VAD del peer sul buffer del
         * comando (19.12, D1). [via] non vuoto: `offer_extra.via` (da dove è partita la live,
         * [LiveWake.VIA_TAP] e gli altri), deciso dal peer. Con offer_extra assente, [command] null
         * e [via] null l'offer è quello di oggi.
         */
        fun offerJson(command: Boolean? = null, via: String? = null): String {
            val o = JSONObject()
                .put("type", "offer")
                .put("call_id", callId)
                .put("profile", profile)
                .put("name", name)
            if (voice.isNotEmpty()) o.put("voice", voice)
            if (locationId.isNotEmpty()) o.put("location_id", locationId)
            if (room.isNotEmpty()) o.put("room", room)
            if (deliver.isNotEmpty()) o.put("deliver", JSONArray(deliver))
            if (vad.isNotEmpty()) o.put("vad", JSONObject(vad))
            if (device.isNotEmpty()) o.put("device", device)
            if (video) o.put("video", true)
            if (peerTools.isNotEmpty()) o.put("peer_tools", JSONArray(peerTools))
            if (caps.isNotEmpty()) o.put("caps", JSONArray(caps))
            geo?.let { o.put("geo", it.toJson()) }
            var extra = offerExtra?.let { runCatching { JSONObject(it) }.getOrNull() }
            val viaValue = via?.takeIf { it.isNotEmpty() }
            if (extra == null && (command != null || fromRequest || viaValue != null)) extra = JSONObject()
            if (extra != null) {
                if (fromRequest && !extra.has("origin")) extra.put("origin", origin)
                if (command != null) extra.put("command", command)
                // via è del peer: sovrascrive una copia arrivata dall'orchestrator
                if (viaValue != null) extra.put("via", viaValue)
                // device e video sono del peer: l'hub li ignora al primo livello se offer_extra li ha
                // (service.py _device_keys), quindi una copia arrivata dall'orchestrator va tolta
                if (device.isNotEmpty()) extra.remove("device")
                if (video) extra.remove("video")
                // geo è del peer come device e video: una copia in offer_extra farebbe ignorare la sua
                if (geo != null) extra.remove("geo")
                // peer_tools e caps sono sempre e solo del peer: mai da offer_extra (DESIGN-fase3-4.md 7.1)
                extra.remove("peer_tools")
                extra.remove("caps")
                // Le chiavi già nell'offer (call_id, profile, name, vad...) non si toccano
                val keys = extra.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (k !in OFFER_PROTECTED_KEYS && !o.has(k)) o.put(k, extra.get(k))
                }
                o.put("offer_extra", extra)
            }
            return o.toString()
        }
    }

    companion object {
        const val BACKEND_HUB = "hub"
        /** Valore di [Start.device] per l'app sugli occhiali (session.py _on_glasses dell'hub). */
        const val DEVICE_GLASSES = "glasses"
        const val REASON_ERROR = EndReason.ERROR
        const val REASON_UNREACHABLE = EndReason.HUB_UNREACHABLE
        const val MAX_CALL_ID_BYTES = 255
        /** Chiavi dell'offer che offer_extra non può sovrascrivere (come _OFFER_PROTECTED_KEYS). */
        private val OFFER_PROTECTED_KEYS = setOf("type", "call_id", "offer_extra")

        /**
         * VAD meno sensibile per lo watch: speaker a pochi cm dal mic e AEC del watch debole,
         * un residuo d'eco a inizio frase non deve contare come l'utente che interrompe (falso
         * barge-in = risposta tagliata). Stesse chiavi e valori di default del wakeword-server
         * per l'Atom (HUB_VAD_START_SENSITIVITY / HUB_VAD_PREFIX_PADDING_MS).
         */
        val SPEAKER_NEAR_MIC_VAD: Map<String, Any> = mapOf(
            "startOfSpeechSensitivity" to "START_SENSITIVITY_LOW",
            "prefixPaddingMs" to 300,
        )

        fun parse(msg: JSONObject): HubLiveStart {
            if (msg.optString("backend") != BACKEND_HUB) return Legacy
            // call_id lo conia SOLO l'orchestrator: senza, non si parte.
            val callId = msg.optString("call_id").trim()
            if (callId.isEmpty()) return Invalid("", REASON_ERROR)
            // Il framing AUDIO porta id_len su un byte: un call_id più lungo non è inviabile.
            if (callId.toByteArray(Charsets.UTF_8).size > MAX_CALL_ID_BYTES) return Invalid("", REASON_ERROR)
            val hub = msg.optJSONObject("hub")
            val host = hub?.optString("host")?.trim().orEmpty()
            val port = hub?.optInt("port", 0) ?: 0
            if (host.isEmpty() || port !in 1..65535) return Invalid(callId, REASON_UNREACHABLE)
            val deliver = msg.optJSONArray("deliver")?.let { arr ->
                (0 until arr.length()).mapNotNull { i -> arr.optString(i).takeIf { it.isNotEmpty() } }
            } ?: emptyList()
            return Start(
                callId = callId,
                profile = msg.optString("profile"),
                name = msg.optString("name"),
                voice = msg.optString("voice"),
                locationId = msg.optString("location_id"),
                room = msg.optString("room"),
                deliver = deliver,
                host = host,
                port = port,
                reqId = msg.optString("req_id").trim(),
                origin = msg.optString("origin").trim(),
                offerExtra = msg.optJSONObject("offer_extra")?.toString(),
            )
        }
    }
}
