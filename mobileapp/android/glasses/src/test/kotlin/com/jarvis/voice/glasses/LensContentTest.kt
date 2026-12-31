package com.jarvis.voice.glasses

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/** `LensContent` v1 (DESIGN-fase3-4.md 7.3) e argomenti degli strumenti della lente (4.2). */
class LensContentTest {

    private fun ok(json: String): LensContent {
        val p = LensContent.parse(JSONObject(json))
        assertTrue("atteso valido: $p", p is LensContent.Parsed.Ok)
        return (p as LensContent.Parsed.Ok).content
    }

    private fun bad(json: String) {
        val p = LensContent.parse(JSONObject(json))
        assertTrue("atteso rifiutato: $json", p is LensContent.Parsed.Bad)
    }

    private fun b64(b: ByteArray) = Base64.getEncoder().encodeToString(b)
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3)
    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0)

    @Test fun card_text_list_valid_withDefaults() {
        val card = ok("""{"v":1,"kind":"card","title":"Lista della spesa","body":"Latte, pane, uova"}""")
        assertEquals(LensContent.Kind.CARD, card.kind)
        assertEquals("info", card.icon)
        assertEquals(20, card.ttlS)
        val text = ok("""{"v":1,"kind":"text","body":"Ricordati il caricabatterie\npoi parti","ttl_s":5}""")
        assertEquals("Jarvis", text.title)
        assertEquals(5, text.ttlS)
        val list = ok("""{"v":1,"kind":"list","title":"Spesa","items":["Latte","Pane"],"icon":"spesa","ttl_s":120}""")
        assertEquals(listOf("Latte", "Pane"), list.items)
        assertEquals("spesa", list.icon)
    }

    @Test fun limits() {
        val t60 = "a".repeat(60)
        ok("""{"v":1,"kind":"card","title":"$t60","body":"x"}""")
        bad("""{"v":1,"kind":"card","title":"${t60}a","body":"x"}""")
        ok("""{"v":1,"kind":"card","title":"t","body":"${"b".repeat(1200)}"}""")
        bad("""{"v":1,"kind":"card","title":"t","body":"${"b".repeat(1201)}"}""")
        bad("""{"v":1,"kind":"card","title":"","body":"x"}""")
        bad("""{"v":1,"kind":"card","body":"x"}""")
        bad("""{"v":1,"kind":"card","title":"t"}""")
        bad("""{"v":1,"kind":"list","title":"t","items":[]}""")
        val eleven = JSONArray((1..11).map { "v$it" }).toString()
        bad("""{"v":1,"kind":"list","title":"t","items":$eleven}""")
        bad("""{"v":1,"kind":"list","title":"t","items":["${"x".repeat(81)}"]}""")
        bad("""{"v":1,"kind":"list","title":"t","items":[3]}""")
        bad("""{"v":1,"kind":"card","title":"t","body":"x","ttl_s":4}""")
        bad("""{"v":1,"kind":"card","title":"t","body":"x","ttl_s":121}""")
        bad("""{"v":1,"kind":"card","title":"t","body":"x","ttl_s":"20"}""")
        bad("""{"v":2,"kind":"card","title":"t","body":"x"}""")
        bad("""{"v":1,"kind":"video","title":"t","body":"x"}""")
        // caratteri di controllo: solo l'a capo
        bad("""{"v":1,"kind":"card","title":"t","body":"a\tb"}""")
        // code point come Python: 60 emoji (120 unità UTF-16) sono un titolo valido
        val emoji = "\uD83C\uDF55".repeat(60)
        ok("""{"v":1,"kind":"card","title":"$emoji","body":"x"}""")
        bad("""{"v":1,"kind":"card","title":"$emoji a","body":"x"}""")
    }

    @Test fun takeCodePoints_neverSplitsASurrogatePair() {
        with(LensContent.Companion) {
            val s = "ab\uD83C\uDF55cd"
            assertEquals("ab\uD83C\uDF55", s.takeCodePoints(3))
            assertEquals(5, s.codePointLength())
            assertEquals(s, s.takeCodePoints(10))
        }
    }

    @Test fun icons_andUnknownKeys() {
        for (k in LensContent.ICONS.keys) ok("""{"v":1,"kind":"card","title":"t","body":"x","icon":"$k"}""")
        bad("""{"v":1,"kind":"card","title":"t","body":"x","icon":"razzo"}""")
        bad("""{"v":1,"kind":"card","title":"t","body":"x","colore":"rosso"}""")
        assertEquals(12, LensContent.ICONS.size)
        assertEquals("GLOBE_WESTERN_HEMISPHERE", LensContent.ICONS["posto"])
        assertEquals("I_CIRCLE", LensContent.ICONS["info"])
    }

    @Test fun image_magicBytesAndSize() {
        val j = ok("""{"v":1,"kind":"card","title":"t","body":"x","image":{"mime":"image/jpeg","b64":"${b64(jpeg)}"}}""")
        assertArrayEquals(jpeg, j.image)
        ok("""{"v":1,"kind":"card","title":"t","body":"x","image":{"mime":"image/png","b64":"${b64(png)}"}}""")
        // magic byte sbagliati
        bad("""{"v":1,"kind":"card","title":"t","body":"x","image":{"mime":"image/png","b64":"${b64(jpeg)}"}}""")
        bad("""{"v":1,"kind":"card","title":"t","body":"x","image":{"mime":"image/gif","b64":"${b64(jpeg)}"}}""")
        // troppo grande
        val big = ByteArray(LensContent.MAX_IMAGE_BYTES + 1).also { jpeg.copyInto(it) }
        bad("""{"v":1,"kind":"card","title":"t","body":"x","image":{"mime":"image/jpeg","b64":"${b64(big)}"}}""")
        val max = ByteArray(LensContent.MAX_IMAGE_BYTES).also { jpeg.copyInto(it) }
        ok("""{"v":1,"kind":"card","title":"t","body":"x","image":{"mime":"image/jpeg","b64":"${b64(max)}"}}""")
        // solo per card, chiavi dell'immagine chiuse, base64 rotto
        bad("""{"v":1,"kind":"text","body":"x","image":{"mime":"image/jpeg","b64":"${b64(jpeg)}"}}""")
        bad("""{"v":1,"kind":"card","title":"t","body":"x","image":{"mime":"image/jpeg","b64":"${b64(jpeg)}","url":"x"}}""")
        bad("""{"v":1,"kind":"card","title":"t","body":"x","image":{"mime":"image/jpeg","b64":"%%%"}}""")
    }

    @Test fun toCard_pagesAndBullets() {
        val long = ok("""{"v":1,"kind":"card","title":"Ricetta","body":"${"parola ".repeat(60).trim()}","icon":"cibo"}""")
        val c = long.toCard("s1")
        assertEquals(LensCard.Kind.CARD, c.kind)
        assertEquals("s1", c.tag)
        assertEquals("cibo", c.iconKey)
        assertTrue(c.full.isNotEmpty())
        assertTrue(LensStatus.pageCount(c) > 1)
        val list = ok("""{"v":1,"kind":"list","title":"Spesa","items":["Latte","Pane"]}""").toCard("s2")
        assertEquals("• Latte\n• Pane", list.body)
        assertEquals(LensCard.Kind.LIST, list.kind)
        assertTrue(!list.selectable)
    }

    @Test fun toolArgs() {
        val card = LensContent.fromTool("glasses_show_card", JSONObject("""{"titolo":"Meteo","testo":"Pioggia.","icona":"meteo"}"""))
        assertEquals(LensContent.Tool.Card("Meteo", "Pioggia.", "meteo"), card)
        // icona sconosciuta = info, testi tagliati
        val clipped = LensContent.fromTool("glasses_show_card",
            JSONObject("""{"titolo":"${"t".repeat(50)}","testo":"${"x".repeat(700)}","icona":"razzo"}""")) as LensContent.Tool.Card
        assertEquals(40, clipped.title.length)
        assertEquals(600, clipped.text.length)
        assertEquals("info", clipped.icon)
        assertNull(LensContent.fromTool("glasses_show_card", JSONObject("""{"titolo":"t"}""")))
        val choose = LensContent.fromTool("glasses_show_list",
            JSONObject("""{"titolo":"Parcheggi","voci":["A","B","C","D","E"],"scegli":true}""")) as LensContent.Tool.ListOf
        assertEquals(listOf("A", "B", "C", "D"), choose.items)
        assertTrue(choose.choose)
        val nine = JSONArray((1..9).map { "v$it" })
        val plain = LensContent.fromTool("glasses_show_list", JSONObject().put("titolo", "x").put("voci", nine)) as LensContent.Tool.ListOf
        assertEquals(8, plain.items.size)
        assertNull(LensContent.fromTool("glasses_show_list", JSONObject("""{"titolo":"x","voci":[]}""")))
        assertEquals(LensContent.Tool.Clear, LensContent.fromTool("glasses_clear", JSONObject()))
        assertNull(LensContent.fromTool("glasses_razzo", JSONObject()))
    }

    // ── navigazione a voce: kind "nav" (DESIGN-nav-voce.md 3.3.1) ──

    @Test fun nav_valid() {
        // esempio di 3.3.1
        val c = ok("""{"v": 1, "kind": "nav", "nav": {"op": "search", "query": "farmacia", "nearby": true, "open_now": true}, "ttl_s": 45}""")
        assertEquals(LensContent.Kind.NAV, c.kind)
        assertEquals(45, c.ttlS)
        assertEquals("farmacia", c.nav!!.getString("query"))
        // ttl di default della lista: 45 s
        assertEquals(45, ok("""{"v":1,"kind":"nav","nav":{"op":"status"}}""").ttlS)
        ok("""{"v":1,"kind":"nav","nav":{"op":"choose","n":2,"mode":"cycling","pick":"k3f9a2"}}""")
        ok("""{"v":1,"kind":"nav","nav":{"op":"start","n":4,"mode":"walking","pick":"k3f9a2"}}""")
        ok("""{"v":1,"kind":"nav","nav":{"op":"choose","mode":"driving"}}""")
        ok("""{"v":1,"kind":"nav","nav":{"op":"start"}}""")
        ok("""{"v":1,"kind":"nav","nav":{"op":"stop"}}""")
        ok("""{"v":1,"kind":"nav","nav":{"op":"search","query":"${"q".repeat(120)}"}}""")
        // niente query nel toString
        assertTrue(!c.toString().contains("farmacia"))
    }

    @Test fun nav_invalid() {
        // chiavi vietate con kind nav
        for (k in listOf(""""title":"t"""", """"body":"b"""", """"items":["a"]""", """"icon":"posto"""",
                """"image":{"mime":"image/png","b64":"AA"}""")) {
            bad("""{"v":1,"kind":"nav","nav":{"op":"stop"},$k}""")
        }
        bad("""{"v":1,"kind":"nav"}""")
        bad("""{"v":1,"kind":"nav","nav":"stop"}""")
        // nav con gli altri kind
        bad("""{"v":1,"kind":"card","title":"t","body":"x","nav":{"op":"stop"}}""")
        // n 0 e 5, query vuota o lunga, stop con altri campi
        bad("""{"v":1,"kind":"nav","nav":{"op":"choose","n":0}}""")
        bad("""{"v":1,"kind":"nav","nav":{"op":"choose","n":5}}""")
        bad("""{"v":1,"kind":"nav","nav":{"op":"choose","n":"2"}}""")
        bad("""{"v":1,"kind":"nav","nav":{"op":"search","query":""}}""")
        bad("""{"v":1,"kind":"nav","nav":{"op":"search","query":"${"q".repeat(121)}"}}""")
        bad("""{"v":1,"kind":"nav","nav":{"op":"search","query":"a\tb"}}""")
        bad("""{"v":1,"kind":"nav","nav":{"op":"stop","query":"x"}}""")
        bad("""{"v":1,"kind":"nav","nav":{"op":"stop","n":1}}""")
        bad("""{"v":1,"kind":"nav","nav":{"op":"status","pick":"k3f9a2"}}""")
        bad("""{"v":1,"kind":"nav","nav":{"op":"choose"}}""")
        bad("""{"v":1,"kind":"nav","nav":{"op":"choose","n":1,"pick":"K3F9A2"}}""")
        bad("""{"v":1,"kind":"nav","nav":{"op":"search","query":"x","mode":"bici"}}""")
        bad("""{"v":1,"kind":"nav","nav":{"op":"search","query":"x","open_now":1}}""")
        bad("""{"v":1,"kind":"nav","nav":{"op":"search","query":"x","extra":1}}""")
        bad("""{"v":1,"kind":"nav","nav":{"op":"go"}}""")
        bad("""{"v":1,"kind":"nav","nav":{"op":"stop"},"ttl_s":4}""")
        bad("""{"v":1,"kind":"nav","nav":{"op":"stop"},"ttl_s":121}""")
    }

    @Test fun nav_validateNavPerLaLive() {
        // argomenti della live: l'op dal nome dello strumento, niente op né pick
        assertNull(LensContent.validateNav(JSONObject("""{"query":"x"}"""), withOp = false, allowPick = false, op = "search"))
        assertTrue(LensContent.validateNav(JSONObject("""{"op":"search","query":"x"}"""), withOp = false, allowPick = false, op = "search") != null)
        assertTrue(LensContent.validateNav(JSONObject("""{"n":1,"pick":"k3f9a2"}"""), withOp = false, allowPick = false, op = "choose") != null)
        assertNull(LensContent.validateNav(JSONObject("{}"), withOp = false, allowPick = false, op = "start"))
    }
}
