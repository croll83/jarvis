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

    private var now = 50_000L
    /** Thread principale finto: con [queueMain] i blocchi restano in coda fino a [drainMain]. */
    private var queueMain = false
    private val mainQueue = ArrayDeque<() -> Unit>()
    private val target = FakeTarget()
    private val acks = mutableListOf<JSONObject>()
    private val onMain = mutableListOf<String>()
    private var wakes = 0
    private val d = RemoteDispatcher(
        target = target,
        gate = RemoteCommandGate({ now }),
        runOnMain = { onMain += "main"; if (queueMain) mainQueue.addLast(it) else it() },
        wake = { wakes++ },
        ack = { acks += it },
        clock = { now },
    )

    private fun drainMain() { while (mainQueue.isNotEmpty()) mainQueue.removeFirst()() }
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

    @Test fun `annullato prima dell'esecuzione non parte`() {
        queueMain = true
        d.onCmd(JSONObject().put("t", "cmd").put("id", "c1").put("cmd", "ask").put("exp", now + 4_000))
        d.onCancel(JSONObject().put("t", "cancel").put("id", "c1"))
        drainMain()
        assertFail(RemoteReason.EXPIRED, acks.single())
        assertTrue(target.calls.isEmpty())
    }

    @Test fun `scaduto mentre aspettava il thread principale non parte`() {
        queueMain = true
        d.onCmd(JSONObject().put("t", "cmd").put("id", "c2").put("cmd", "live").put("exp", now + 4_000))
        now += 4_000
        drainMain()
        assertFail(RemoteReason.EXPIRED, acks.single())
        assertTrue(target.calls.isEmpty())
    }

    @Test fun `annullato dopo l'avvio si chiude`() {
        assertEquals(true, send("ask").getBoolean("ok"))
        d.onCancel(JSONObject().put("t", "cancel").put("id", "id1"))
        assertEquals(listOf("start:ask", "stop"), target.calls)
        // un secondo cancel, o quello di un altro comando, non tocca nulla
        d.onCancel(JSONObject().put("t", "cancel").put("id", "id1"))
        d.onCancel(JSONObject().put("t", "cancel").put("id", "altro"))
        assertEquals(listOf("start:ask", "stop"), target.calls)
    }

    @Test fun `cancel di un comando rifiutato non chiude nulla`() {
        target.isBusy = true
        assertFail(RemoteReason.BUSY, send("ask"))
        d.onCancel(JSONObject().put("t", "cancel").put("id", "id1"))
        assertTrue(target.calls.isEmpty())
    }
}
