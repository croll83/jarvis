package com.jarvis.voice.mobile.glasses.remote

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteDispatcherTest {

    private class FakeTarget : RemoteDispatcher.Target {
        var on = true
        var armed = true
        var glassesState = RemoteState.GLASSES_CONNECTED
        var isBusy = false
        var startOk = true
        val calls = mutableListOf<String>()
        override fun remoteOn() = on
        override fun micArmed() = armed
        override fun glasses() = glassesState
        override fun busy() = isBusy
        override fun start(cmd: RemoteCmd): Boolean { calls += "start:${cmd.wire}"; return startOk }
        override fun stop() { calls += "stop" }
    }

    private val now = 50_000L
    private val target = FakeTarget()
    private val acks = mutableListOf<JSONObject>()
    private val onMain = mutableListOf<String>()
    private var wakes = 0
    private val d = RemoteDispatcher(
        target = target,
        gate = RemoteCommandGate({ now }),
        runOnMain = { onMain += "main"; it() },
        wake = { wakes++ },
        ack = { acks += it },
    )
    private var n = 0

    private fun send(cmd: String, exp: Long = now + 10_000): JSONObject {
        d.onCmd(JSONObject().put("t", "cmd").put("id", "id${++n}").put("cmd", cmd).put("exp", exp))
        return acks.last()
    }

    private fun assertFail(reason: String, ack: JSONObject) {
        assertEquals(false, ack.getBoolean("ok"))
        assertEquals(reason, ack.getString("reason"))
    }

    @Test fun `ask avvia il turno sul thread principale`() {
        val a = send("ask")
        assertEquals("ack", a.getString("t"))
        assertEquals("id1", a.getString("id"))
        assertEquals(true, a.getBoolean("ok"))
        assertEquals("started", a.getString("result"))
        assertEquals(listOf("start:ask"), target.calls)
        assertEquals(1, wakes)
        assertEquals(listOf("main"), onMain)
    }

    @Test fun `live avvia la live`() {
        assertEquals("started", send("live").getString("result"))
        assertEquals(listOf("start:live"), target.calls)
    }

    @Test fun `occupato`() {
        target.isBusy = true
        assertFail(RemoteReason.BUSY, send("ask"))
        assertTrue(target.calls.isEmpty())
    }

    @Test fun `microfono disarmato`() {
        target.armed = false
        assertFail(RemoteReason.MIC_NOT_ARMED, send("live"))
        assertTrue(target.calls.isEmpty())
    }

    @Test fun `telecomando spento`() {
        target.on = false
        assertFail(RemoteReason.DISABLED, send("ask"))
        assertTrue(target.calls.isEmpty())
    }

    @Test fun `occhiali scollegati, ma non se lo stato non si sa`() {
        target.glassesState = RemoteState.GLASSES_DISCONNECTED
        assertFail(RemoteReason.GLASSES_DISCONNECTED, send("ask"))
        target.glassesState = RemoteState.GLASSES_UNKNOWN
        assertEquals(true, send("ask").getBoolean("ok"))
    }

    @Test fun `service non attivo`() {
        target.startOk = false
        assertFail(RemoteReason.MIC_NOT_ARMED, send("ask"))
    }

    @Test fun `stop sempre permesso`() {
        target.on = false
        target.armed = false
        target.isBusy = true
        val a = send("stop")
        assertEquals(true, a.getBoolean("ok"))
        assertEquals("stopped", a.getString("result"))
        assertEquals(listOf("stop"), target.calls)
    }

    @Test fun `scaduto non sveglia e non esegue`() {
        assertFail(RemoteReason.EXPIRED, send("ask", exp = now - 1))
        assertEquals(0, wakes)
        assertTrue(target.calls.isEmpty())
        assertTrue(onMain.isEmpty())
    }

    @Test fun `ripetuto non risponde`() {
        val m = JSONObject().put("t", "cmd").put("id", "same").put("cmd", "ask").put("exp", now + 10_000)
        d.onCmd(m)
        d.onCmd(JSONObject(m.toString()))
        assertEquals(1, acks.size)
        assertEquals(listOf("start:ask"), target.calls)
    }
}
