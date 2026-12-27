package com.jarvis.voice.mobile.glasses.remote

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
        var lastFromWebApp: Boolean? = null
        val calls = mutableListOf<String>()
        override fun remoteOn() = on
        override fun micArmed() = armed
        override fun glasses() = glassesState
        override fun busy() = isBusy
        override fun start(cmd: RemoteCmd, fromWebApp: Boolean): Boolean {
            calls += "start:${cmd.wire}"
            lastFromWebApp = fromWebApp
            return startOk
        }
        /** Esito del menu Casa: null = sulla lente. */
        var homeResult: String? = null
        override fun openHome(waitMs: Long): String? {
            calls += "home:$waitMs"
            return homeResult
        }
        override fun stop() { calls += "stop" }
    }

    private var now = 50_000L
    /** Thread principale finto: con [queueMain] i blocchi restano in coda fino a [drainMain]. */
    private var queueMain = false
    private val mainQueue = ArrayDeque<() -> Unit>()
    /** HTTP finto: con [queueIo] gli ack restano in coda fino a [drainIo]. */
    private var queueIo = false
    private val ioQueue = ArrayDeque<() -> Unit>()
    /** Risposta del servizio per un id preciso (altrimenti [keep]). */
    private val keepFor = mutableMapOf<String, Boolean?>()
    private val target = FakeTarget()
    private val acks = mutableListOf<RemoteAck>()
    /** Risposta del servizio all'ack: true = keep, false = chiudi, null = rete giù. */
    private var keep: Boolean? = true
    private val micDenied = mutableListOf<String>()
    /** La notifica "tocca per parlare" si può mostrare (notifiche accese). */
    private var tapShown = false
    private val d = RemoteDispatcher(
        target = target,
        runOnMain = { if (queueMain) mainQueue.addLast(it) else it() },
        runIo = { if (queueIo) ioQueue.addLast(it) else it() },
        ack = { acks += it; if (it.id in keepFor) keepFor[it.id] else keep },
        onMicDenied = { micDenied += it.id; tapShown },
        clock = { now },
    )
    private val meta = PushMeta(PushMeta.HIGH, 300)

    private fun drainMain() { while (mainQueue.isNotEmpty()) mainQueue.removeFirst()() }
    private fun drainIo() { while (ioQueue.isNotEmpty()) ioQueue.removeFirst()() }
    private var n = 0

    private fun cmd(c: RemoteCmd, exp: Long = now + 4_000) = RemotePush.Cmd("id${++n}", c, exp)

    private fun send(c: RemoteCmd, exp: Long = now + 4_000, tapped: Boolean = false, checkGlasses: Boolean = true): RemoteAck? {
        val before = acks.size
        d.dispatch(cmd(c, exp), meta, tapped = tapped, checkGlasses = checkGlasses)
        return acks.drop(before).lastOrNull()
    }

    private fun assertFail(reason: String, ack: RemoteAck?) {
        assertEquals(false, ack!!.ok)
        assertEquals(reason, ack.reason)
    }

    @Test fun `ask avvia il turno e manda l'ack con priorita e latenza`() {
        val a = send(RemoteCmd.ASK)!!
        assertEquals("id1", a.id)
        assertEquals(true, a.ok)
        assertEquals(RemoteAck.RESULT_STARTED, a.result)
        assertEquals("high", a.prio)
        assertEquals(300L, a.latMs)
        assertEquals(listOf("start:ask"), target.calls)
        // Comando delle Web App: la live parte con via "webapp"
        assertEquals(true, target.lastFromWebApp)
    }

    @Test fun `live avvia la live`() {
        assertEquals(RemoteAck.RESULT_STARTED, send(RemoteCmd.LIVE)!!.result)
        assertEquals(listOf("start:live"), target.calls)
    }

    @Test fun `occupato`() {
        target.isBusy = true
        assertFail(RemoteReason.BUSY, send(RemoteCmd.ASK))
        assertTrue(target.calls.isEmpty())
    }

    @Test fun `microfono negato propone la notifica`() {
        target.armed = false
        tapShown = true
        // notifica mostrata: la lente dice di toccarla, come per il ripiego di RemoteWake
        assertFail(RemoteReason.TAP_NEEDED, send(RemoteCmd.LIVE))
        assertTrue(target.calls.isEmpty())
        assertEquals(listOf("id1"), micDenied)
        // notifiche spente: resta mic_denied
        tapShown = false
        assertFail(RemoteReason.MIC_DENIED, send(RemoteCmd.ASK))
        assertEquals(listOf("id1", "id2"), micDenied)
    }

    @Test fun `telecomando spento`() {
        target.on = false
        assertFail(RemoteReason.DISABLED, send(RemoteCmd.ASK))
        assertTrue(target.calls.isEmpty())
    }

    @Test fun `occhiali scollegati, ma non se lo stato non si sa o il processo e freddo`() {
        target.glassesState = RemoteState.GLASSES_DISCONNECTED
        assertFail(RemoteReason.GLASSES_DISCONNECTED, send(RemoteCmd.ASK))
        assertEquals(true, send(RemoteCmd.ASK, checkGlasses = false)!!.ok)
        target.glassesState = RemoteState.GLASSES_UNKNOWN
        target.calls.clear()
        target.isBusy = false
        assertEquals(true, send(RemoteCmd.ASK)!!.ok)
    }

    @Test fun `service non attivo`() {
        target.startOk = false
        assertFail(RemoteReason.MIC_DENIED, send(RemoteCmd.ASK))
    }

    @Test fun `stop sempre permesso`() {
        target.on = false
        target.armed = false
        target.isBusy = true
        val a = send(RemoteCmd.STOP)!!
        assertEquals(true, a.ok)
        assertEquals(RemoteAck.RESULT_STOPPED, a.result)
        assertEquals(listOf("stop"), target.calls)
    }

    @Test fun `scaduto mentre aspettava il thread principale non parte`() {
        queueMain = true
        d.dispatch(cmd(RemoteCmd.LIVE, exp = now + 4_000), meta)
        now += 4_000
        drainMain()
        assertFail(RemoteReason.EXPIRED, acks.single())
        assertTrue(target.calls.isEmpty())
    }

    @Test fun `keep false chiude il comando appena avviato`() {
        keep = false
        assertEquals(true, send(RemoteCmd.ASK)!!.ok)
        assertEquals(listOf("start:ask", "stop"), target.calls)
    }

    @Test fun `ack non consegnato chiude il comando`() {
        keep = null
        assertEquals(true, send(RemoteCmd.LIVE)!!.ok)
        assertEquals(listOf("start:live", "stop"), target.calls)
    }

    @Test fun `keep false su un rifiuto non chiude nulla`() {
        keep = false
        target.isBusy = true
        assertFail(RemoteReason.BUSY, send(RemoteCmd.ASK))
        assertTrue(target.calls.isEmpty())
    }

    @Test fun `keep false di un comando vecchio non chiude quello nuovo`() {
        queueIo = true
        keepFor["id1"] = false
        d.dispatch(cmd(RemoteCmd.ASK), meta)
        // prima che arrivi la risposta all'ack Marco ferma e riparte con una live
        d.dispatch(cmd(RemoteCmd.STOP), meta)
        d.dispatch(cmd(RemoteCmd.LIVE), meta)
        drainIo()
        assertEquals(listOf("start:ask", "stop", "start:live"), target.calls)
        assertEquals(listOf("id1", "id2", "id3"), acks.map { it.id })
    }

    @Test fun `dalla notifica parte anche scaduto e senza ack`() {
        val a = send(RemoteCmd.ASK, exp = now - 30_000, tapped = true)
        assertEquals(null, a)
        assertEquals(listOf("start:ask"), target.calls)
    }

    @Test fun `dalla notifica a telecomando spento non parte`() {
        target.on = false
        send(RemoteCmd.ASK, tapped = true)
        assertTrue(target.calls.isEmpty())
        assertTrue(acks.isEmpty())
        assertTrue(micDenied.isEmpty())
    }

    // ── casa: il menu sulla lente, senza microfono ──────────────────────────

    @Test fun `casa apre il menu e risponde quando e sulla lente`() {
        queueIo = true
        d.dispatch(cmd(RemoteCmd.CASA), meta)
        // L'attesa della lente non sta sul thread principale, e l'ack non parte prima
        assertTrue(target.calls.isEmpty() && acks.isEmpty())
        drainIo()
        assertEquals(listOf("home:10000"), target.calls)
        assertEquals(RemoteAck.ok("id1", RemoteAck.RESULT_STARTED, meta), acks.single())
    }

    @Test fun `casa senza microfono e durante una live, mai un turno e mai occupato`() {
        target.armed = false
        target.isBusy = true
        assertEquals(true, send(RemoteCmd.CASA)!!.ok)
        assertEquals(listOf("home:10000"), target.calls)
        assertTrue(micDenied.isEmpty())
    }

    @Test fun `casa riporta il motivo della lente`() {
        for (r in listOf(RemoteReason.HOME_OFF, RemoteReason.LENS_FAILED, RemoteReason.GLASSES_DISCONNECTED)) {
            target.homeResult = r
            assertFail(r, send(RemoteCmd.CASA))
        }
        assertTrue(target.calls.none { it.startsWith("start") || it == "stop" })
    }

    @Test fun `casa rifiutata senza toccare la lente`() {
        assertFail(RemoteReason.EXPIRED, send(RemoteCmd.CASA, exp = now))
        target.glassesState = RemoteState.GLASSES_DISCONNECTED
        assertFail(RemoteReason.GLASSES_DISCONNECTED, send(RemoteCmd.CASA))
        target.on = false
        assertFail(RemoteReason.DISABLED, send(RemoteCmd.CASA))
        assertTrue(target.calls.isEmpty())
        // Service appena nato: lo stato degli occhiali non si sa ancora, decide l'attesa
        target.on = true
        assertEquals(true, send(RemoteCmd.CASA, checkGlasses = false)!!.ok)
    }

    @Test fun `casa in ritardo aspetta solo il tempo che resta`() {
        send(RemoteCmd.CASA, exp = now + 1_000)
        assertEquals(listOf("home:7000"), target.calls)
    }

    @Test fun `casa, un ack perso o keep false non chiudono il menu ne la live sotto`() {
        send(RemoteCmd.LIVE)
        keep = null
        send(RemoteCmd.CASA)
        keep = false
        send(RemoteCmd.CASA)
        assertEquals(listOf("start:live", "home:10000", "home:10000"), target.calls)
    }

    @Test fun `casa dalla notifica parte anche scaduta e senza ack`() {
        assertEquals(null, send(RemoteCmd.CASA, exp = now - 30_000, tapped = true))
        assertEquals(listOf("home:10000"), target.calls)
    }

    // ── fase 4: comandi dell'orologio ───────────────────────────────────────

    @Test fun `orologio con telecomando spento parte lo stesso, esito al suo AckSink`() {
        target.on = false
        val watch = mutableListOf<RemoteAck>()
        val sinkDispatcher = RemoteDispatcher(
            target = target,
            runOnMain = { it() },
            runIo = { it() },
            ack = AckSink { a -> watch += a; true },
            clock = { now },
        )
        sinkDispatcher.dispatch(cmd(RemoteCmd.LIVE), null, requireRemoteOn = false)
        assertEquals(listOf("start:live"), target.calls)
        // Pulsante dell'orologio: non è una Web App (via "tap")
        assertEquals(false, target.lastFromWebApp)
        assertEquals(1, watch.size)
        assertTrue(watch[0].ok)
        assertEquals(RemoteAck.RESULT_STARTED, watch[0].result)
        // le Web App invece restano spente
        sinkDispatcher.dispatch(cmd(RemoteCmd.ASK), null)
        assertEquals(RemoteReason.DISABLED, watch.last().reason)
        assertEquals(listOf("start:live"), target.calls)
    }

    @Test fun `orologio con occhiali occupati riceve busy`() {
        target.isBusy = true
        val watch = mutableListOf<RemoteAck>()
        RemoteDispatcher(target, { it() }, { it() }, AckSink { a -> watch += a; true }, clock = { now })
            .dispatch(cmd(RemoteCmd.LIVE), null, requireRemoteOn = false)
        assertEquals(RemoteReason.BUSY, watch.single().reason)
        assertEquals(com.jarvis.voice.shared.wear.WatchGlasses.REASON_BUSY, watch.single().reason)
    }
}
