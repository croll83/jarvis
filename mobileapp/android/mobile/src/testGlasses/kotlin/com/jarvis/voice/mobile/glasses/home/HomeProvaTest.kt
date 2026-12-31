package com.jarvis.voice.mobile.glasses.home

import com.jarvis.voice.glasses.HomeCards
import com.jarvis.voice.glasses.HomeIcons
import com.jarvis.voice.mobile.glasses.home.HomeSource.Esito
import com.jarvis.voice.mobile.glasses.home.HomeSource.Vista
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Casa di prova (area Sviluppo): si comporta come il server, senza rete. */
class HomeProvaTest {

    private var t = 1_000L
    private val casa = HomeProva({ t }, { t += it })
    private fun vista(id: String? = null, rev: String? = null) = (casa.vista(id, rev) as Vista.Ok).vista

    @Test fun `due case e una decina di stanze, etichette nei limiti`() {
        val a = vista(); val b = vista("casa_b")
        assertEquals(listOf("Casa A", "Casa B"), a.case.map { it.nome })
        assertEquals(10, (a.pagine.keys + b.pagine.keys).count { it.startsWith("s.") })
        for (v in listOf(a, b)) {
            for (r in v.righe.values) assertTrue(HomeCards.label(r.titolo, r.stato).length <= HomeCards.LABEL_MAX)
            for (p in v.pagine.values) { assertTrue(p.pagine.all { it in v.pagine }); assertTrue(p.righe.all { it in v.righe }) }
        }
        assertTrue(casa.vista("casa_z", null) is Vista.Errore)
    }

    @Test fun `icone varie, tutte conosciute e con un disegno per le immagini`() {
        val nomi = listOf(vista(), vista("casa_b")).flatMap { v -> v.righe.values.map { it.icona } + v.pagine.values.map { it.icona } }.filter { it.isNotEmpty() }
        for (n in nomi) assertTrue(n, HomeIcons.of(n, "").isNotEmpty())
        assertTrue(nomi.map { HomeIcons.of(it, "") }.toSet().size >= 15)
        for (n in HomeIcons.TABLE.keys) assertTrue(n, n in ICONE_LENTE)
    }

    @Test fun `luce - fatto subito, stato nuovo dopo un poco`() {
        val v = vista()
        val id = v.righe.entries.first { it.value.tipo == HomeVista.Tipo.TOG && it.value.accesa }.key
        assertEquals(Vista.Uguale, casa.vista(null, v.rev))
        assertEquals(Esito.Fatto, casa.azione("g", "casa_a", id, "off"))
        assertTrue(vista().righe.getValue(id).accesa)
        t += HomeProva.RITARDO_CASA_MS
        val dopo = vista(rev = v.rev)
        assertFalse(dopo.righe.getValue(id).accesa)
    }

    @Test fun `varco - mai senza conferma, monouso, si muove e poi è aperto`() {
        val id = vista().righe.entries.single { it.value.tipo == HomeVista.Tipo.POR }.key
        val c = casa.azione("g", "casa_a", id, "apri") as Esito.Conferma
        assertEquals("chiusa", vista().righe.getValue(id).stato)
        assertEquals(Esito.Fatto, casa.conferma(c.id, true))
        assertEquals("si apre", vista().righe.getValue(id).stato)
        assertTrue(casa.conferma(c.id, true) is Esito.Errore)
        t += HomeProva.PORTA_MS
        assertEquals("aperta", vista().righe.getValue(id).stato)
        assertTrue(casa.azione("g2", "casa_a", id, "apri") is Esito.Errore)
        val scaduta = casa.azione("g3", "casa_a", id, "chiudi") as Esito.Conferma
        t += 31_000
        assertEquals("scaduta", (casa.conferma(scaduta.id, true) as Esito.Errore).codice)
    }

    @Test fun `il menu ci gira sopra`() {
        val banco = BancoCasa()
        val flow = HomeMenuFlow(object : HomeMenuFlow.Env by banco {
            override fun source() = casa
            override fun prova() = true
        })
        flow.open("test"); banco.avanti(500)
        assertEquals("PROVA · Casa A", banco.slot?.title)
        flow.close("test")
    }

    /** Il repo è pubblico: nei file del menu Casa solo entità inventate. */
    @Test fun `nessun entity_id vero nei file del menu`() {
        val radice = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").exists() }
        val file = radice.walkTopDown()
            .onEnter { it.name !in setOf("build", ".gradle", ".git", ".kotlin") }
            .filter { it.extension == "kt" && (it.parentFile?.name == "home" || it.name.startsWith("Home")) }.toList()
        assertTrue("file trovati: ${file.size}", file.size >= 10)
        val entita = Regex("""\b(light|switch|cover|climate|button|script|sensor|binary_sensor|alarm_control_panel|lock|scene|automation|input_boolean|camera|media_player)\.(\w+)""")
        for (x in file) for (m in entita.findAll(x.readText())) {
            assertTrue("${x.name}: ${m.value}", m.groupValues[2].startsWith("esempio"))
        }
    }
}
