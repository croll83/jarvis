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
}
