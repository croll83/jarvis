package com.jarvis.voice.mobile.glasses.nav

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Preferiti: formato, migrazione dalla 0.8.0, ordine, nomi unici (luoghi pubblici). */
class NavFavoritesStoreTest {

    private var ids = 0
    private fun store(s: NavStorage) = NavFavoritesStore(s) { "id${++ids}" }

    private val v080 = """[
        {"name":"Casa Albani","lat":45.1,"lng":9.1,"aliases":["nido"]},
        {"name":"Ufficio","lat":45.2,"lng":9.2,"aliases":[]},
        {"name":"Casale","lat":45.3,"lng":9.3,"aliases":[]}]"""

    private fun fav(name: String, n: Int = 0) = NavFavorite(name, GeoPoint(45.0 + n / 100.0, 9.0))

    private fun NavFavoritesStore.names() = items.map { it.name }

    @Test
    fun formatoNuovoAndataERitorno() {
        val list = listOf(
            NavFavorite("Duomo", GeoPoint(45.46415, 9.1916), listOf("piazza"), "a", NavFavoriteType.OTHER, "Piazza del Duomo, Milano", "ChIJ1"),
            NavFavorite("Casa al mare", GeoPoint(41.0, 14.0), id = "b", type = NavFavoriteType.SPORT),
        )
        val p = NavFavoritesJson.parse(NavFavoritesJson.write(list))!!
        assertEquals(list, p.items)
        assertEquals(0, p.dropped)
        assertEquals(NavDestination.Place("ChIJ1", "Duomo"), list[0].destination())
        assertEquals(NavDestination.Coordinates(GeoPoint(41.0, 14.0), "Casa al mare"), list[1].destination())
    }

    @Test
    fun la080LeggeIlFormatoNuovo() {
        // Le quattro chiavi che la 0.8.0 pretende ci sono sempre
        val o = JSONArray(NavFavoritesJson.write(listOf(fav("X")))).getJSONObject(0)
        for (k in listOf("name", "lat", "lng", "aliases")) assertTrue(k, o.has(k))
        assertNotNull(o.getJSONArray("aliases"))
    }

    @Test
    fun migrazioneConCopiaUnaVoltaSola() {
        val s = FakeNavStorage(NavFavoritesStore.KEY to v080)
        val st = store(s)
        assertEquals(listOf("Casa Albani", "Ufficio", "Casale"), st.names())
        assertEquals(listOf(NavFavoriteType.HOME, NavFavoriteType.WORK, NavFavoriteType.OTHER), st.items.map { it.type })
        assertEquals(listOf("id1", "id2", "id3"), st.items.map { it.id })
        assertEquals(listOf("nido"), st.items[0].aliases)
        assertEquals(GeoPoint(45.1, 9.1), st.items[0].point)
        assertEquals(v080, s.map[NavFavoritesStore.KEY_BACKUP])

        val writes = s.writes
        val again = store(s)
        assertEquals(st.items, again.items)
        assertEquals(writes, s.writes)
        assertEquals(v080, s.map[NavFavoritesStore.KEY_BACKUP])
    }

    @Test
    fun senzaCopiaNonSiTocca() {
        val s = FakeNavStorage(NavFavoritesStore.KEY to v080)
        s.failing = setOf(NavFavoritesStore.KEY_BACKUP)
        assertEquals(3, store(s).items.size)
        assertEquals(v080, s.map[NavFavoritesStore.KEY])
        // La volta dopo ci riesce
        s.failing = emptySet()
        store(s)
        assertEquals(v080, s.map[NavFavoritesStore.KEY_BACKUP])
        assertTrue(s.map[NavFavoritesStore.KEY]!!.contains("\"id\""))
    }

    @Test
    fun elencoVuotoNienteDaMigrare() {
        val s = FakeNavStorage()
        assertTrue(store(s).items.isEmpty())
        assertEquals(0, s.writes)
    }

    @Test
    fun jsonRottoSiCopiaENonSiRiscriveFinoAlPrimoAggiunto() {
        for (broken in listOf("non json", """[{"name":"x"}]""")) {
            val s = FakeNavStorage(NavFavoritesStore.KEY to broken)
            val st = store(s)
            assertTrue(st.state.value.unreadable)
            assertTrue(st.items.isEmpty())
            assertEquals(broken, s.map[NavFavoritesStore.KEY])
            assertEquals(broken, s.map[NavFavoritesStore.KEY_BACKUP])
            assertTrue(st.add(fav("Duomo")) is NavFavoritesStore.SaveResult.Saved)
            assertFalse(st.state.value.unreadable)
            assertEquals(listOf("Duomo"), store(s).names())
            assertEquals(broken, s.map[NavFavoritesStore.KEY_BACKUP])
        }
    }

    @Test
    fun jsonRottoNonCopreLaCopiaDellaMigrazione() {
        val s = FakeNavStorage(NavFavoritesStore.KEY to "rotto", NavFavoritesStore.KEY_BACKUP to v080)
        store(s).add(fav("Duomo"))
        assertEquals(v080, s.map[NavFavoritesStore.KEY_BACKUP])
        assertEquals("rotto", s.map[NavFavoritesStore.KEY_BACKUP_UNREADABLE])
    }

    @Test
    fun jsonRottoSenzaCopiaNonSiSovrascrive() {
        val s = FakeNavStorage(NavFavoritesStore.KEY to "rotto")
        s.failing = setOf(NavFavoritesStore.KEY_BACKUP)
        assertEquals(NavFavoritesStore.SaveResult.Failed, store(s).add(fav("Duomo")))
        assertEquals("rotto", s.map[NavFavoritesStore.KEY])
    }

    @Test
    fun nomiDoppi() {
        val st = store(FakeNavStorage())
        st.add(fav("Casa"))
        st.add(fav("Bar", 1))
        val dup = st.add(fav(" càsa ", 2))
        assertEquals("Casa", (dup as NavFavoritesStore.SaveResult.Duplicate).existing.name)
        assertEquals(2, st.items.size)
        // Sostituisci: prende il posto dell'altro
        assertTrue(st.add(fav("casa", 2), replace = true) is NavFavoritesStore.SaveResult.Saved)
        assertEquals(listOf("casa", "Bar"), st.names())
        assertEquals(45.02, st.items[0].point.lat, 1e-9)
        assertEquals(NavFavoritesStore.SaveResult.Failed, st.add(fav("  ")))
    }

    @Test
    fun rinominaEIcona() {
        val st = store(FakeNavStorage())
        st.add(NavFavorite("Casa", GeoPoint(45.0, 9.0), aliases = listOf("nido")))
        st.add(fav("Bar", 1))
        val (casa, bar) = st.items
        // Solo l'icona: il suo stesso nome non è un doppione
        assertTrue(st.update(casa.id, "Casa", NavFavoriteType.FAMILY) is NavFavoritesStore.SaveResult.Saved)
        assertEquals(listOf("nido"), st.items[0].aliases)
        assertEquals(bar.id, (st.update(casa.id, "bar", NavFavoriteType.OTHER) as NavFavoritesStore.SaveResult.Duplicate).existing.id)
        st.update(casa.id, "bar", NavFavoriteType.OTHER, replace = true)
        assertEquals(listOf(casa.id), st.items.map { it.id })
        assertEquals(NavFavoritesStore.SaveResult.Failed, st.update("non c'è", "x", NavFavoriteType.OTHER))
    }

    @Test
    fun ordineTogliERimetti() {
        val s = FakeNavStorage()
        val st = store(s)
        listOf("A", "B", "C").forEachIndexed { i, n -> st.add(fav(n, i)) }
        val (a, b, c) = st.items.map { it.id }
        assertTrue(st.move(c, -1))
        assertEquals(listOf("A", "C", "B"), st.names())
        assertFalse(st.move(a, -1))
        assertFalse(st.move(b, 1))
        assertFalse(st.move("non c'è", 1))
        assertEquals(listOf("A", "C", "B"), store(s).names())

        val removed = st.remove(c)!!
        assertEquals(listOf("A", "B"), st.names())
        assertNull(st.remove(c))
        assertTrue(st.restore(removed))
        assertEquals(listOf("A", "C", "B"), st.names())
        assertFalse(st.restore(removed))
        // Intanto ne è nato un altro con quel nome
        st.remove(c)
        st.add(fav("c", 5))
        assertFalse(st.restore(removed))
    }

    @Test
    fun cercaPerPosto() {
        val st = store(FakeNavStorage())
        st.add(NavFavorite("Duomo", GeoPoint(45.46415, 9.1916), placeId = "ChIJ1"))
        st.add(NavFavorite("Punto", GeoPoint(45.4796, 9.1439)))
        assertEquals("Duomo", st.findPlace("ChIJ1", null)?.name)
        assertNull(st.findPlace("ChIJ2", GeoPoint(45.46415, 9.1916)))
        assertEquals("Punto", st.findPlace(null, GeoPoint(45.47965, 9.1439))?.name)
        assertNull(st.findPlace(null, GeoPoint(45.4806, 9.1439)))
        assertNull(st.findPlace(null, null))
    }

    @Test
    fun partenzaDelleSimulazioni() {
        val list = listOf(fav("A").copy(id = "a"), fav("Casa").copy(id = "c", type = NavFavoriteType.HOME))
        assertEquals("c", com.jarvis.voice.mobile.glasses.nav.ui.simOrigin(list, null)?.id)
        assertEquals("a", com.jarvis.voice.mobile.glasses.nav.ui.simOrigin(list, "a")?.id)
        assertEquals("c", com.jarvis.voice.mobile.glasses.nav.ui.simOrigin(list, "tolto")?.id)
        assertNull(com.jarvis.voice.mobile.glasses.nav.ui.simOrigin(emptyList(), "a"))
    }

    @Test
    fun `cambia posto tiene nome, icona, sinonimi e ordine`() {
        val storage = FakeNavStorage()
        val store = NavFavoritesStore(storage)
        store.add(NavFavorite("Palestra", GeoPoint(45.0, 9.0), listOf("gym"), type = NavFavoriteType.SPORT, address = "Via Uno", placeId = "P1"))
        store.add(NavFavorite("Scuola", GeoPoint(45.1, 9.1)))
        val id = store.items.first().id
        val moved = store.movePlace(id, GeoPoint(45.2, 9.2), "Via Due", null)!!
        assertEquals(moved, store.items.first())
        assertEquals(NavFavorite("Palestra", GeoPoint(45.2, 9.2), listOf("gym"), id, NavFavoriteType.SPORT, "Via Due", null), moved)
        assertEquals(store.items, NavFavoritesStore(storage).items)
        assertNull(store.movePlace("altro", GeoPoint(0.0, 0.0), "", null))
    }
}
