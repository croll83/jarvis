package com.jarvis.voice.mobile.glasses.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Firma e filtro dei messaggi FCM. I vettori sono quelli del servizio
 * (glasses-remote/tests/push_vector.json): telefono e servizio devono firmare allo stesso modo.
 */
class RemotePushTest {

    private val token = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
    private val key = RemotePush.pushKey(token)

    private val vAsk = mapOf(
        "t" to "cmd", "v" to "1", "id" to "ZGVmZ2hpamtsbW5vcHFycw", "exp" to "1765540804000", "cmd" to "ask",
        "sig" to "N2e2z1_rfF57F5A6nSmzJMhc7rwE6esKvX26JN7L55s",
    )
    private val vStop = mapOf(
        "t" to "cmd", "v" to "1", "id" to "AAAAAAAAAAAAAAAAAAAAAA", "exp" to "1765540804000", "cmd" to "stop",
        "sig" to "AXriryrKnEfG9t7-7fYQRytWkqVVtoYFGK2X7Mgx3T0",
    )
    private val vPair = mapOf(
        "t" to "pair", "v" to "1", "id" to "cGFpcmlkcGFpcmlkcGFpcg", "exp" to "1765540920000",
        "pair_id" to "cGFpcmlkcGFpcmlkcGFpcg", "sig" to "ml1K5J3IZDH_W4FCa2tUkiFDXZY5lYdIhwO0J2VlvqA",
    )
    private val vTest = mapOf(
        "t" to "test", "v" to "1", "id" to "dGVzdGlkdGVzdGlkdGVzdA", "exp" to "1765540810000",
        "sig" to "hG5E7vCHgd1qcg7cYq9_gxKQiN77kbKY502ihQLqn9c",
    )
    private val vAlert = mapOf(
        "t" to "alert", "v" to "1", "id" to "YWxlcnRpZGFsZXJ0aWRhbA", "exp" to "1765627200000", "kind" to "bad_sig",
        "n" to "3", "sig" to "KYMZRYVBP_zJ79_2dtMHC_84EjJNF_0S1MMxkPRaEFk",
    )

    private var now = 1765540800000L
    private val gate = RemotePushGate(clock = { now }, capacity = 4)

    /** Messaggio firmato con la chiave giusta. */
    private fun signed(vararg kv: Pair<String, String>): Map<String, String> {
        val m = mapOf("v" to "1", *kv)
        return m + ("sig" to RemotePush.sign(key, m))
    }

    private fun cmd(id: String, cmd: String = "ask", exp: Long = now + 4_000) =
        signed("t" to "cmd", "id" to id, "cmd" to cmd, "exp" to exp.toString())

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    @Test fun `vettori condivisi con il servizio`() {
        assertEquals("2cdbd18bdb836d11937ff7facd593160b3b8db9eee244ea089fcb28ee2536a69", hex(key))
        assertEquals("jrp1\ncmd\nask\nZGVmZ2hpamtsbW5vcHFycw\n1765540804000", RemotePush.canonical("cmd", "ask", "ZGVmZ2hpamtsbW5vcHFycw", "1765540804000"))
        for (v in listOf(vAsk, vStop, vPair, vTest, vAlert)) {
            assertEquals(v["sig"], RemotePush.sign(key, v))
            assertTrue(RemotePush.verify(key, v))
        }
    }

    @Test fun `firma sbagliata, chiave sbagliata, campo cambiato`() {
        assertFalse(RemotePush.verify(RemotePush.pushKey("altro"), vAsk))
        assertFalse(RemotePush.verify(key, vAsk + ("cmd" to "live")))
        assertFalse(RemotePush.verify(key, vAsk + ("exp" to "1765540809000")))
        assertFalse(RemotePush.verify(key, vAsk - "sig"))
        assertFalse(RemotePush.verify(key, vAsk + ("sig" to "")))
        // il padding base64 non cambia nulla
        assertTrue(RemotePush.verify(key, vAsk + ("sig" to vAsk["sig"] + "=")))
    }

    @Test fun `comando valido accettato`() {
        assertEquals(RemotePushGate.Verdict.Accept(RemotePush.Cmd("ZGVmZ2hpamtsbW5vcHFycw", RemoteCmd.ASK, 1765540804000)), gate.check(vAsk, key))
        assertEquals(RemotePushGate.Verdict.Accept(RemotePush.Cmd("AAAAAAAAAAAAAAAAAAAAAA", RemoteCmd.STOP, 1765540804000)), gate.check(vStop, key))
        val live = gate.check(cmd("l1", "live"), key) as RemotePushGate.Verdict.Accept
        assertEquals(RemoteCmd.LIVE, (live.msg as RemotePush.Cmd).cmd)
    }

    @Test fun `firma sbagliata scartata senza risposta`() {
        val bad = vAsk + ("sig" to "N2e2z1_rfF57F5A6nSmzJMhc7rwE6esKvX26JN7L55t")
        assertTrue(gate.check(bad, key) is RemotePushGate.Verdict.Drop)
        // e l'id non risulta visto: il messaggio vero passa ancora
        assertTrue(gate.check(vAsk, key) is RemotePushGate.Verdict.Accept)
    }

    @Test fun `scaduto o troppo nel futuro rifiutato con un ack`() {
        assertEquals(RemotePushGate.Verdict.Reject("e1", RemoteReason.EXPIRED), gate.check(cmd("e1", exp = now), key))
        assertEquals(RemotePushGate.Verdict.Reject("e2", RemoteReason.EXPIRED), gate.check(cmd("e2", exp = now - 1), key))
        val far = now + RemotePushGate.MAX_FUTURE_MS + 1
        assertEquals(RemotePushGate.Verdict.Reject("f1", RemoteReason.EXPIRED), gate.check(cmd("f1", exp = far), key))
    }

    @Test fun `ripetuto scartato`() {
        assertTrue(gate.check(cmd("d1"), key) is RemotePushGate.Verdict.Accept)
        assertTrue(gate.check(cmd("d1"), key) is RemotePushGate.Verdict.Drop)
    }

    @Test fun `ricorda solo gli ultimi id`() {
        for (i in 1..5) assertTrue(gate.check(cmd("c$i"), key) is RemotePushGate.Verdict.Accept)
        // c1 è uscito dalla memoria (capacità 4), c5 no
        assertTrue(gate.check(cmd("c1"), key) is RemotePushGate.Verdict.Accept)
        assertTrue(gate.check(cmd("c5"), key) is RemotePushGate.Verdict.Drop)
    }

    @Test fun `id, versione o exp non validi scartati`() {
        assertTrue(gate.check(cmd(""), key) is RemotePushGate.Verdict.Drop)
        assertTrue(gate.check(cmd("x".repeat(65)), key) is RemotePushGate.Verdict.Drop)
        val v2 = mapOf("t" to "cmd", "v" to "2", "id" to "v2", "cmd" to "ask", "exp" to (now + 4_000).toString())
        assertTrue(gate.check(v2 + ("sig" to RemotePush.sign(key, v2)), key) is RemotePushGate.Verdict.Drop)
        assertTrue(gate.check(signed("t" to "cmd", "id" to "x1", "cmd" to "ask", "exp" to "domani"), key) is RemotePushGate.Verdict.Drop)
    }

    @Test fun `comando sconosciuto rifiutato`() {
        assertEquals(RemotePushGate.Verdict.Reject("u1", RemoteReason.UNKNOWN_CMD), gate.check(cmd("u1", "status"), key))
        assertEquals(RemotePushGate.Verdict.Reject("u2", RemoteReason.UNKNOWN_CMD), gate.check(cmd("u2", "turn on lights"), key))
    }

    @Test fun `tipo sconosciuto scartato`() {
        assertTrue(gate.check(signed("t" to "notification", "id" to "n1", "exp" to (now + 4_000).toString()), key) is RemotePushGate.Verdict.Drop)
    }

    @Test fun `abbinamento, avviso e prova`() {
        assertEquals(
            RemotePushGate.Verdict.Accept(RemotePush.Pair("cGFpcmlkcGFpcmlkcGFpcg", "cGFpcmlkcGFpcmlkcGFpcg", 1765540920000)),
            gate.check(vPair, key),
        )
        assertEquals(
            RemotePushGate.Verdict.Accept(RemotePush.Alert("YWxlcnRpZGFsZXJ0aWRhbA", "bad_sig", 3, 1765627200000)),
            gate.check(vAlert, key),
        )
        assertEquals(RemotePushGate.Verdict.Accept(RemotePush.Test("dGVzdGlkdGVzdGlkdGVzdA", 1765540810000)), gate.check(vTest, key))
    }

    @Test fun `abbinamento scaduto o senza pair_id scartato`() {
        now = 1765540920000L
        assertTrue(gate.check(vPair, key) is RemotePushGate.Verdict.Drop)
        assertTrue(gate.check(signed("t" to "pair", "id" to "p2", "exp" to (now + 60_000).toString()), key) is RemotePushGate.Verdict.Drop)
    }

    @Test fun `abbinamento con pair_id diverso dall'id firmato scartato`() {
        val m = signed("t" to "pair", "id" to "p3", "exp" to (now + 60_000).toString()) + ("pair_id" to "altro")
        assertTrue(gate.check(m, key) is RemotePushGate.Verdict.Drop)
        val ok = signed("t" to "pair", "id" to "p4", "exp" to (now + 60_000).toString()) + ("pair_id" to "p4")
        assertEquals(RemotePushGate.Verdict.Accept(RemotePush.Pair("p4", "p4", now + 60_000)), gate.check(ok, key))
    }

    @Test fun `avviso in ritardo accettato comunque`() {
        now = 1765627200000L + 3_600_000L
        assertTrue(gate.check(vAlert, key) is RemotePushGate.Verdict.Accept)
    }

    @Test fun `prova scaduta rifiutata con un ack`() {
        now = 1765540810000L
        assertEquals(RemotePushGate.Verdict.Reject("dGVzdGlkdGVzdGlkdGVzdA", RemoteReason.EXPIRED), gate.check(vTest, key))
    }

    // ── fase 4: "mostra sugli occhiali" (DESIGN-fase3-4.md 7.4) ─────────────

    private val vShow = mapOf(
        "t" to "show", "v" to "1", "id" to "c2hvd2lkc2hvd2lkc2hvdw", "exp" to "1765540830000",
        "sig" to "AhTrTKkiUjPLKW5isX3WG6DQ7V49XI6QIJb5FJf_XFI",
    )

    @Test fun `vettore show condiviso con il servizio`() {
        assertEquals("jrp1\nshow\n\nc2hvd2lkc2hvd2lkc2hvdw\n1765540830000", RemotePush.canonical("show", "", "c2hvd2lkc2hvd2lkc2hvdw", "1765540830000"))
        assertEquals("", RemotePush.subject(vShow))
        assertEquals(vShow["sig"], RemotePush.sign(key, vShow))
        assertTrue(RemotePush.verify(key, vShow))
    }

    @Test fun `show valido accettato, exp a 20 s non e troppo nel futuro`() {
        now = 1765540810000L   // exp = ora + 20 s, come lo manda glasses-remote
        assertEquals(RemotePushGate.Verdict.Accept(RemotePush.Show("c2hvd2lkc2hvd2lkc2hvdw", 1765540830000L)), gate.check(vShow, key))
    }

    @Test fun `show scaduto rifiutato con un ack, id non base64url scartato`() {
        now = 1765540830000L
        assertEquals(RemotePushGate.Verdict.Reject("c2hvd2lkc2hvd2lkc2hvdw", RemoteReason.EXPIRED), gate.check(vShow, key))
        now = 1765540800000L
        val weird = signed("t" to "show", "id" to "../phone/devices", "exp" to (now + 20_000).toString())
        assertTrue(gate.check(weird, key) is RemotePushGate.Verdict.Drop)
        val far = signed("t" to "show", "id" to "abc", "exp" to (now + 40_000).toString())
        assertEquals(RemotePushGate.Verdict.Reject("abc", RemoteReason.EXPIRED), gate.check(far, key))
    }
}
