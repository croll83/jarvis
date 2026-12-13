package com.jarvis.voice.glasses

import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/**
 * Contenuto per la lente fuori dalla live, `LensContent` v1 (DESIGN-fase3-4.md, 7.3), e argomenti
 * degli strumenti della lente nella live (4.2). Validazione uguale a quella di glasses-remote e
 * dell'orchestrator: chiavi sconosciute, limiti superati, immagine con i magic byte sbagliati =
 * contenuto rifiutato. Senza tipi Android: la Bitmap la fa il renderer.
 */
data class LensContent(
    val kind: Kind,
    val title: String,
    val body: String = "",
    val items: List<String> = emptyList(),
    /** Valore di [ICONS]. */
    val icon: String = DEFAULT_ICON,
    /** JPEG o PNG già decodificato dal base64 (solo per [Kind.CARD]). */
    val image: ByteArray? = null,
    val ttlS: Int = DEFAULT_TTL_S,
) {
    enum class Kind(val wire: String) { CARD("card"), LIST("list"), TEXT("text") }

    sealed class Parsed {
        data class Ok(val content: LensContent) : Parsed()
        data class Bad(val why: String) : Parsed()
    }

    /** Strumento della lente chiamato da Gemini nella live, già interpretato. */
    sealed class Tool {
        data class Card(val title: String, val text: String, val icon: String) : Tool()
        data class ListOf(val title: String, val items: List<String>, val choose: Boolean) : Tool()
        object Clear : Tool() { override fun toString() = "Clear" }
    }

    /**
     * Card per la lente con [tag] (id del contenuto o req_id). Il testo lungo si legge a pagine
     * ([LensStatus.page]); la lista senza scelta diventa righe "• voce".
     */
    fun toCard(tag: String): LensCard {
        val text = when (kind) {
            Kind.LIST -> items.joinToString("\n") { "• $it" }
            else -> body
        }
        return LensCard(
            title = title,
            body = LensStatus.clip(text),
            full = if (text.length > LensStatus.MAX_BODY_CHARS) text else "",
            kind = if (kind == Kind.LIST) LensCard.Kind.LIST else LensCard.Kind.CARD,
            items = if (kind == Kind.LIST) items else emptyList(),
            iconKey = icon,
            imageJpeg = image,
            tag = tag,
        )
    }

    override fun equals(other: Any?): Boolean {
        if (other !is LensContent) return false
        val sameImage = if (image == null || other.image == null) image == null && other.image == null else image.contentEquals(other.image)
        return kind == other.kind && title == other.title && body == other.body &&
            items == other.items && icon == other.icon && ttlS == other.ttlS && sameImage
    }

    override fun hashCode(): Int = listOf(kind, title, body, items, icon, ttlS, image?.contentHashCode()).hashCode()

    companion object {
        const val VERSION = 1
        const val DEFAULT_ICON = "info"
        const val DEFAULT_TTL_S = 20
        const val MIN_TTL_S = 5
        const val MAX_TTL_S = 120
        const val MAX_TITLE = 60
        const val MAX_BODY = 1_200
        const val MAX_ITEMS = 10
        const val MAX_ITEM = 80
        const val MAX_IMAGE_BYTES = 256_000
        const val TEXT_TITLE = "Jarvis"

        // Strumenti della lente nella live (4.2): limiti già applicati dall'hub, ricontrollati qui
        const val TOOL_MAX_TITLE = 40
        const val TOOL_MAX_TEXT = 600
        const val TOOL_MAX_ITEMS = 8
        const val TOOL_MAX_CHOICES = 4

        /** Icone ammesse e IconName del DAT corrispondente (DESIGN-fase3-4.md, 4.2). */
        val ICONS: Map<String, String> = linkedMapOf(
            "info" to "I_CIRCLE",
            "meteo" to "CLOUD",
            "casa" to "HOUSE",
            "calendario" to "CALENDAR",
            "posto" to "GLOBE_WESTERN_HEMISPHERE",
            "auto" to "CAR_FRONT_VIEW",
            "attenzione" to "EXCLAMATION_TRIANGLE",
            "ok" to "CHECKMARK_CIRCLE",
            "musica" to "MUSIC_NOTE",
            "cibo" to "FORK_KNIFE",
            "spesa" to "CART",
            "persona" to "PERSON",
        )

        private val KEYS = setOf("v", "kind", "title", "body", "items", "icon", "image", "ttl_s")
        private val IMAGE_KEYS = setOf("mime", "b64")
        private val JPEG_MAGIC = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
        private val PNG_MAGIC = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

        /** Validazione di `LensContent` v1 (7.3). */
        fun parse(o: JSONObject): Parsed {
            for (k in o.keys()) if (k !in KEYS) return Parsed.Bad("chiave sconosciuta $k")
            if (o.opt("v") != VERSION) return Parsed.Bad("versione ${o.opt("v")}")
            val kind = Kind.values().firstOrNull { it.wire == o.opt("kind") } ?: return Parsed.Bad("kind ${o.opt("kind")}")
            val title = when {
                o.has("title") -> text(o.opt("title"), MAX_TITLE) ?: return Parsed.Bad("title")
                kind == Kind.TEXT -> TEXT_TITLE
                else -> return Parsed.Bad("title mancante")
            }
            var body = ""
            var items = emptyList<String>()
            when (kind) {
                Kind.CARD, Kind.TEXT -> body = text(o.opt("body"), MAX_BODY) ?: return Parsed.Bad("body")
                Kind.LIST -> {
                    val arr = o.opt("items") as? JSONArray ?: return Parsed.Bad("items mancanti")
                    if (arr.length() !in 1..MAX_ITEMS) return Parsed.Bad("items ${arr.length()}")
                    items = (0 until arr.length()).map { i -> text(arr.opt(i), MAX_ITEM) ?: return Parsed.Bad("voce $i") }
                }
            }
            val icon = if (o.has("icon")) {
                (o.opt("icon") as? String)?.takeIf { it in ICONS } ?: return Parsed.Bad("icon")
            } else DEFAULT_ICON
            var image: ByteArray? = null
            if (o.has("image")) {
                if (kind != Kind.CARD) return Parsed.Bad("image solo per card")
                image = image(o.opt("image")) ?: return Parsed.Bad("image")
            }
            val ttl = if (o.has("ttl_s")) {
                val t = o.opt("ttl_s")
                if (t !is Int || t !in MIN_TTL_S..MAX_TTL_S) return Parsed.Bad("ttl_s $t")
                t
            } else DEFAULT_TTL_S
            return Parsed.Ok(LensContent(kind, title, body, items, icon, image, ttl))
        }

        /**
         * Argomenti di un `tool_call` della live. L'hub li ha già tagliati: qui si tagliano di nuovo
         * per sicurezza e si rifiuta solo quello che manca (null = `bad_args`).
         */
        fun fromTool(name: String, args: JSONObject): Tool? = when (name) {
            "glasses_clear" -> Tool.Clear
            "glasses_show_card" -> {
                val t = toolText(args.opt("titolo"), TOOL_MAX_TITLE)
                val x = toolText(args.opt("testo"), TOOL_MAX_TEXT)
                if (t == null || x == null) null
                else Tool.Card(t, x, (args.opt("icona") as? String)?.takeIf { it in ICONS } ?: DEFAULT_ICON)
            }
            "glasses_show_list" -> {
                val t = toolText(args.opt("titolo"), TOOL_MAX_TITLE)
                val choose = args.optBoolean("scegli", false)
                val arr = args.opt("voci") as? JSONArray
                val items = arr?.let { a -> (0 until a.length()).mapNotNull { toolText(a.opt(it), MAX_ITEM) } }
                    ?.take(if (choose) TOOL_MAX_CHOICES else TOOL_MAX_ITEMS)
                if (t == null || items.isNullOrEmpty()) null else Tool.ListOf(t, items, choose)
            }
            else -> null
        }

        private fun toolText(v: Any?, max: Int): String? = (v as? String)?.trim()?.takeIf { it.isNotEmpty() }?.takeCodePoints(max)

        /**
         * Caratteri come li conta Python (code point), non unità UTF-16: un'emoji vale 1 anche qui,
         * come nell'orchestrator, in glasses-remote e nell'hub (review 13/12).
         */
        internal fun String.codePointLength(): Int = codePointCount(0, length)

        /** I primi [n] code point, senza spezzare una coppia surrogata. */
        internal fun String.takeCodePoints(n: Int): String =
            if (codePointLength() <= n) this else substring(0, offsetByCodePoints(0, n))

        /** Stringa da 1 a [max] caratteri, senza caratteri di controllo tranne l'a capo. */
        private fun text(v: Any?, max: Int): String? {
            val s = v as? String ?: return null
            if (s.isEmpty() || s.codePointLength() > max) return null
            if (s.any { it != '\n' && Character.isISOControl(it) }) return null
            return s
        }

        private fun image(v: Any?): ByteArray? {
            val o = v as? JSONObject ?: return null
            for (k in o.keys()) if (k !in IMAGE_KEYS) return null
            val mime = o.opt("mime") as? String ?: return null
            val b64 = o.opt("b64") as? String ?: return null
            // Prima della decodifica: base64 di 256000 byte sono al più 341336 caratteri
            if (b64.length > (MAX_IMAGE_BYTES + 2) / 3 * 4 + 4) return null
            val bytes = runCatching { Base64.getDecoder().decode(b64) }.getOrNull()
                ?: runCatching { Base64.getUrlDecoder().decode(b64) }.getOrNull() ?: return null
            if (bytes.isEmpty() || bytes.size > MAX_IMAGE_BYTES) return null
            val magic = when (mime) {
                "image/jpeg" -> JPEG_MAGIC
                "image/png" -> PNG_MAGIC
                else -> return null
            }
            if (bytes.size < magic.size || !magic.indices.all { bytes[it] == magic[it] }) return null
            return bytes
        }
    }
}
