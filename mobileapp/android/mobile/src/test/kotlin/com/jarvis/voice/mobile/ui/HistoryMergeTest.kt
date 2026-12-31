package com.jarvis.voice.mobile.ui

import com.jarvis.voice.mobile.ws.DialogTurn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/** Storico unico: ordine, limite, ora e dispositivo in parole. */
class HistoryMergeTest {

    private val zone = ZoneId.of("Europe/Rome")
    private fun at(s: String) = LocalDateTime.parse(s).atZone(zone).toInstant().toEpochMilli()
    private fun turn(ts: Long) = DialogTurn(user = "t$ts", ts = ts)

    @Test
    fun `i tre dispositivi si intrecciano per ora, i più recenti in fondo`() {
        val m = mergeHistory(
            phone = listOf(turn(10), turn(40)),
            watch = listOf(turn(30)),
            glasses = listOf(turn(20), turn(50)),
        )
        assertEquals(listOf(10L, 20L, 30L, 40L, 50L), m.map { it.turn.ts })
        assertEquals(
            listOf(TurnSource.PHONE, TurnSource.GLASSES, TurnSource.WATCH, TurnSource.PHONE, TurnSource.GLASSES),
            m.map { it.source },
        )
    }

    @Test
    fun `oltre il limite restano i più recenti`() {
        val m = mergeHistory((1L..50L).map(::turn), (51L..100L).map(::turn), (101L..150L).map(::turn))
        assertEquals(MAX_MERGED_HISTORY, m.size)
        assertEquals(51L, m.first().turn.ts)
        assertEquals(150L, m.last().turn.ts)
    }

    @Test
    fun `senza turni la lista è vuota`() {
        assertTrue(mergeHistory(emptyList(), emptyList(), emptyList()).isEmpty())
    }

    @Test
    fun `quando, in parole`() {
        val now = at("2026-12-16T15:00:00")
        assertEquals("oggi 14:02", turnWhen(at("2026-12-16T14:02:00"), now, zone))
        assertEquals("oggi 00:00", turnWhen(at("2026-12-16T00:00:00"), now, zone))
        assertEquals("ieri 23:59", turnWhen(at("2026-12-15T23:59:00"), now, zone))
        assertEquals("12 dic 08:30", turnWhen(at("2026-12-12T08:30:00"), now, zone))
    }

    @Test
    fun `i dispositivi hanno un nome`() {
        assertEquals(listOf("telefono", "orologio", "occhiali"), TurnSource.values().map { it.label })
    }
}
