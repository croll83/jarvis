package com.jarvis.voice.mobile.glasses.remote

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Diario remoto (DIAGNOSI-066.md, sezione 7): coda limitata, pacchetti nel formato di glasses-remote
 * (`diary.py`: `{"v":1,"app","events":[{"t","seq","k","d"}]}`), niente dati sensibili.
 */
class DiaryBufferTest {

    private var now = 1_797_269_429_772L
    private val app = "0.6.7-glasses"

    private fun events(b: DiaryBuffer.Batch) = JSONObject(b.json).getJSONArray("events")

    @Test fun `pacchetto con v, app ed eventi t, seq, k, d`() {
        val d = DiaryBuffer({ now })
        d.add("voice_channel", mapOf("state" to "LISTENING"))
        now += 5
        d.add("launch_app", mapOf("inv" to 99, "attempt" to 1))
        val b = d.batch(DiaryBuffer.MAX_BYTES, app)!!
        val o = JSONObject(b.json)
        // esattamente le chiavi che il servizio accetta
        assertEquals(setOf("v", "app", "events"), o.keys().asSequence().toSet())
        assertEquals(1, o.getInt("v"))
        assertEquals(app, o.getString("app"))
        val ev = o.getJSONArray("events")
        assertEquals(2, ev.length())
        val e0 = ev.getJSONObject(0)
        assertEquals(setOf("t", "seq", "k", "d"), e0.keys().asSequence().toSet())
        assertEquals(1L, e0.getLong("seq"))
        assertEquals(now - 5, e0.getLong("t"))
        assertEquals("voice_channel", e0.getString("k"))
        assertEquals("LISTENING", e0.getJSONObject("d").getString("state"))
        assertEquals(2L, ev.getJSONObject(1).getLong("seq"))
        assertEquals(99, ev.getJSONObject(1).getJSONObject("d").getInt("inv"))
        assertEquals(2L, b.lastSeq)
        d.confirm(b)
        assertEquals(0, d.size)
        assertNull(d.batch(DiaryBuffer.MAX_BYTES, app))
    }

    @Test fun `mai coordinate, token o trascrizioni, con le stesse regole del servizio`() {
        val d = DiaryBuffer({ now })
        d.add("start", mapOf(
            "lat" to 40.85, "lon" to 14.27, "geo" to "{...}", "gps_fix" to true, "location" to "x",
            "token" to "segreto", "phone_token" to "s", "fid" to "f", "transcript" to "accendi la luce",
            "last_transcript" to "x", "stt_text" to "x",
            "Mode" to "x", "k2" to "cifre", "via" to "hey_meta", "lat_ms" to 418,
        ))
        val e = events(d.batch(DiaryBuffer.MAX_BYTES, app)!!).getJSONObject(0).getJSONObject("d")
        assertEquals(setOf("via", "lat_ms"), e.keys().asSequence().toSet())
        assertEquals("hey_meta", e.getString("via"))
        assertTrue(DiaryBuffer.forbiddenKey("acc_geo"))
        assertFalse(DiaryBuffer.forbiddenKey("lat_ms"))
    }

    @Test fun `valori ripuliti e stringhe tagliate`() {
        val d = DiaryBuffer({ now })
        d.add("x", mapOf(
            "long" to "a".repeat(500), "ctl" to "riga\nnuova", "nan" to Double.NaN, "none" to null,
            "flag" to true, "n" to 3L, "e" to Thread.State.NEW,
        ))
        val e = events(d.batch(DiaryBuffer.MAX_BYTES, app)!!).getJSONObject(0).getJSONObject("d")
        assertEquals(DiaryBuffer.MAX_STRING, e.getString("long").length)
        assertEquals("riganuova", e.getString("ctl"))
        assertFalse(e.has("nan"))
        assertFalse(e.has("none"))
        assertTrue(e.getBoolean("flag"))
        assertEquals(3L, e.getLong("n"))
        assertEquals("NEW", e.getString("e"))
        assertEquals("event", DiaryBuffer.cleanName("Brutto Nome"))
        assertEquals("event", DiaryBuffer.cleanName("route2"))
    }

    @Test fun `coda limitata, i piu vecchi si perdono e si contano`() {
        val d = DiaryBuffer({ now }, maxEvents = 5)
        repeat(8) { d.add("e", mapOf("i" to it)) }
        assertEquals(5, d.size)
        assertEquals(3, d.pendingDropped)
        val b = d.batch(DiaryBuffer.MAX_BYTES, app)!!
        val ev = events(b)
        // primo evento: quanti se ne sono persi (seq 0, non confondibile con gli eventi veri)
        assertEquals("diary_dropped", ev.getJSONObject(0).getString("k"))
        assertEquals(0L, ev.getJSONObject(0).getLong("seq"))
        assertEquals(3, ev.getJSONObject(0).getJSONObject("d").getInt("n"))
        assertEquals(3, ev.getJSONObject(1).getJSONObject("d").getInt("i"))
        assertEquals(5, b.count)
        d.confirm(b)
        assertEquals(0, d.pendingDropped)
        d.add("e")
        assertEquals("e", events(d.batch(DiaryBuffer.MAX_BYTES, app)!!).getJSONObject(0).getString("k"))
    }

    @Test fun `pacchetti sotto i limiti di byte e di eventi, in ordine`() {
        val d = DiaryBuffer({ now })
        repeat(120) { d.add("route", mapOf("health" to "BLOCKED", "why" to "controllo ".repeat(5), "i" to it)) }
        var next = 0
        var batches = 0
        while (true) {
            val b = d.batch(2_000, app) ?: break
            assertTrue(b.json.toByteArray().size <= 2_000)
            val ev = events(b)
            assertTrue(ev.length() <= DiaryBuffer.MAX_BATCH_EVENTS)
            for (i in 0 until ev.length()) assertEquals(next++, ev.getJSONObject(i).getJSONObject("d").getInt("i"))
            d.confirm(b)
            batches++
        }
        assertEquals(120, next)
        assertTrue(batches > 1)
        // con tanto spazio il tetto è il numero di eventi del servizio
        repeat(120) { d.add("e") }
        assertEquals(DiaryBuffer.MAX_BATCH_EVENTS, d.batch(DiaryBuffer.MAX_BYTES * 4, app)!!.count)
    }

    @Test fun `un evento che da solo supera il limite si butta`() {
        val d = DiaryBuffer({ now })
        val big = "abcdefghijklmnop".map { "k_$it" }.associateWith { "x".repeat(150) }
        d.add("big", big)
        d.add("small", mapOf("ok" to true))
        val b = d.batch(600, app)!!
        assertEquals(1, b.count)
        val ev = events(b)
        assertEquals("diary_dropped", ev.getJSONObject(0).getString("k"))
        assertEquals("small", ev.getJSONObject(1).getString("k"))
    }

    @Test fun `un pacchetto non consegnato resta in coda`() {
        val d = DiaryBuffer({ now })
        d.add("a")
        val first = d.batch(DiaryBuffer.MAX_BYTES, app)!!
        d.add("b")
        // invio fallito: niente confirm, il prossimo pacchetto riparte dallo stesso evento
        val again = d.batch(DiaryBuffer.MAX_BYTES, app)!!
        assertEquals(first.lastSeq + 1, again.lastSeq)
        assertEquals("a", events(again).getJSONObject(0).getString("k"))
        d.confirm(again)
        assertEquals(0, d.size)
    }

    @Test fun `eventi del pacchetto in volo tolti per coda piena, persi solo se non arriva`() {
        // Consegnato: quelli tolti mentre era in volo sono arrivati, non vanno in diary_dropped
        val ok = DiaryBuffer({ now }, maxEvents = 4)
        repeat(4) { ok.add("a") }
        val b = ok.batch(DiaryBuffer.MAX_BYTES, app)!!
        repeat(2) { ok.add("b") }
        assertEquals(0, ok.pendingDropped)
        ok.confirm(b)
        assertEquals(0, ok.pendingDropped)
        assertEquals(2, ok.size)
        assertEquals("b", events(ok.batch(DiaryBuffer.MAX_BYTES, app)!!).getJSONObject(0).getString("k"))

        // Non consegnato: al prossimo pacchetto si contano
        val lost = DiaryBuffer({ now }, maxEvents = 4)
        repeat(4) { lost.add("a") }
        lost.batch(DiaryBuffer.MAX_BYTES, app)!!
        repeat(2) { lost.add("b") }
        val again = lost.batch(DiaryBuffer.MAX_BYTES, app)!!
        val ev = events(again)
        assertEquals("diary_dropped", ev.getJSONObject(0).getString("k"))
        assertEquals(2, ev.getJSONObject(0).getJSONObject("d").getInt("n"))
        lost.confirm(again)
        assertEquals(0, lost.pendingDropped)
        assertEquals(0, lost.size)
    }

    @Test fun `clear conta gli eventi buttati`() {
        val d = DiaryBuffer({ now })
        repeat(4) { d.add("e") }
        d.clear()
        assertEquals(0, d.size)
        assertEquals(4, d.pendingDropped)
    }
}
