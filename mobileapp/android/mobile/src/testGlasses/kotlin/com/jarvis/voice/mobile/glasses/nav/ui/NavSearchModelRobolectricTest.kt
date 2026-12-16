package com.jarvis.voice.mobile.glasses.nav.ui

import android.Manifest
import android.app.Activity
import android.app.Application
import android.os.Looper
import android.os.SystemClock
import com.jarvis.voice.mobile.glasses.nav.GeoPoint
import com.jarvis.voice.mobile.glasses.nav.Nav
import com.jarvis.voice.mobile.glasses.nav.NavDestination
import com.jarvis.voice.mobile.glasses.nav.NavEngine
import com.jarvis.voice.mobile.glasses.nav.NavFavorite
import com.jarvis.voice.mobile.glasses.nav.NavFavoriteType
import com.jarvis.voice.mobile.glasses.nav.NavFix
import com.jarvis.voice.mobile.glasses.nav.NavResumeRecord
import com.jarvis.voice.mobile.glasses.nav.NavSearchStatus
import com.jarvis.voice.mobile.glasses.nav.NavSimulation
import com.jarvis.voice.mobile.glasses.nav.NavState
import com.jarvis.voice.mobile.glasses.nav.NavTarget
import com.jarvis.voice.mobile.glasses.nav.NavTravelMode
import com.jarvis.voice.mobile.glasses.nav.NavTripClient
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/**
 * Casi della review della 0.9.0 su [NavSearchModel], con motore e Google finti. Gira insieme alle
 * immagini (`-Pscreenshots=...`), perché gli serve Robolectric.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NavSearchModelRobolectricTest {

    private val milano = GeoPoint(45.4796, 9.1439)
    private val napoli = GeoPoint(40.8518, 14.2681)
    private val museo = NavTarget("Museo del Novecento", "Piazza del Duomo 8, Milano", GeoPoint(45.4636, 9.1903), "p1")
    private val altro = NavTarget("Ufficio Postale", "Via Uno, Milano", GeoPoint(45.4700, 9.1800), "p2")

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val engine = FakeEngine()
    private val requests = AtomicInteger()
    private lateinit var model: NavSearchModel

    @Before
    fun setUp() {
        for (f in listOf("favorites", "recents", "quota")) set(f, null)
        set("engine", engine)
        val fake = OkHttpClient.Builder().addInterceptor { chain ->
            requests.incrementAndGet()
            val body = """{"places":[{"location":{"latitude":45.4636,"longitude":9.1903}}],
                "routingSummaries":[{"legs":[{"duration":"1140s","distanceMeters":5200}]}]}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        set("trips", NavTripClient(Nav.quota(app), { "KEY" }, { emptyMap() }, SystemClock::elapsedRealtime, fake))
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        model = NavSearchModel(app)
    }

    /** La posizione arriva dalla guida finta: nessun servizio di Google. */
    private fun goTo(p: GeoPoint) {
        engine.location.value = NavFix(p, null, null, 5f, SystemClock.elapsedRealtime(), true)
        engine.state.value = NavState.Routing("altrove", NavTravelMode.DRIVING)
    }

    private fun settle(done: () -> Boolean) {
        val until = System.nanoTime() + 5_000_000_000
        while (!done() && System.nanoTime() < until) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue(done())
    }

    @Test
    fun percorsoChiestoAMilanoNonValeANapoli() {
        goTo(milano)
        model.open(museo, fromSearch = false)
        model.refreshPosition(sheetOpen = true)
        settle { model.trip(NavTravelMode.DRIVING)?.exact == true }
        assertEquals(1, requests.get())
        // Riaprire la schermata dallo stesso punto non costa un'altra richiesta
        model.refreshPosition(sheetOpen = true)
        assertEquals(1, requests.get())
        goTo(napoli)
        model.refreshPosition(sheetOpen = false)
        val t = model.trip(NavTravelMode.DRIVING)!!
        assertFalse(t.exact)
        assertTrue(t.distanceM > 600_000)
    }

    @Test
    fun cambiareMezzoConPosizioneVecchiaLaRilegge() {
        goTo(milano)
        model.open(museo, fromSearch = false)
        model.refreshPosition(sheetOpen = true)
        settle { model.trip(NavTravelMode.DRIVING)?.exact == true }
        SystemClock.sleep(3 * 60_000L)
        model.selectMode(NavTravelMode.WALKING)
        settle { model.trip(NavTravelMode.WALKING)?.exact == true }
        assertEquals(NavTravelMode.WALKING, model.mode)
    }

    @Test
    fun unAltroPostoNonEreditaAvvioNeMessaggi() {
        model.open(museo, fromSearch = false)
        model.clearStart("Per navigare bisogna accettare i termini di Google.")
        model.start = StartRequest(museo, NavTravelMode.DRIVING)
        // Lo stesso posto tiene la richiesta (piega del telefono), un altro no
        model.open(museo, fromSearch = false)
        assertNotNull(model.start)
        model.open(altro, fromSearch = false)
        assertNull(model.start)
        assertNull(model.startMessage)
    }

    @Test
    fun postoSceltoPrimaDellaPausaNienteRicerca() {
        model.onText("casa")
        assertEquals(NavSearchStatus.Waiting, model.search.status)
        model.open(museo, fromSearch = false)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(3))
        assertEquals(NavSearchStatus.Manual, model.search.status)
        assertEquals(0, Nav.quota(app).counts().search)
    }

    @Test
    fun iRecentiNonSaltanoAprendoUnPosto() {
        Nav.recents(app).add("Uno", "", "u1", milano)
        Nav.recents(app).add("Due", "", "u2", milano)
        model.resetSearch()
        assertEquals(listOf("Due", "Uno"), model.recents.map { it.name })
        model.open(NavTarget("Uno", "", milano, "u1"), fromSearch = true)
        assertEquals(listOf("Due", "Uno"), model.recents.map { it.name })
        model.resetSearch()
        assertEquals(listOf("Uno", "Due"), model.recents.map { it.name })
        model.clearRecents()
        assertTrue(model.recents.isEmpty())
        model.recentsNotice!!.onAction()
        assertEquals(listOf("Uno", "Due"), model.recents.map { it.name })
    }

    @Test
    fun preferitoDaGoogleConIconaNeutraECambioPosto() {
        // "Ufficio Postale" non è il lavoro di Marco
        assertEquals(NavFavoriteType.OTHER, model.favoriteOf(altro)!!.type)
        val store = Nav.favorites(app)
        store.add(NavFavorite("Palestra", milano, type = NavFavoriteType.SPORT))
        model.changing = store.items.single()
        assertFalse(model.changePlace(NavTarget("Senza posizione", placeId = "x")))
        assertTrue(model.changePlace(museo))
        assertNull(model.changing)
        assertEquals("Palestra", store.items.single().name)
        assertEquals("p1", store.items.single().placeId)
        model.favoriteNotice!!.onAction()
        assertEquals(milano, store.items.single().point)
        assertNull(store.items.single().placeId)
    }

    private fun set(name: String, v: Any?) = Nav::class.java.getDeclaredField(name).apply { isAccessible = true }.set(Nav, v)

    private class FakeEngine : NavEngine {
        override val state = MutableStateFlow<NavState>(NavState.Idle)
        override val location = MutableStateFlow<NavFix?>(null)
        override val navId = MutableStateFlow(0L)
        override fun hasApiKey() = true
        override fun termsAccepted() = true
        override fun showTerms(activity: Activity, onResult: (Boolean) -> Unit) = onResult(true)
        override fun start(destination: NavDestination, travelMode: NavTravelMode) {}
        override fun startSimulated(simulation: NavSimulation) {}
        override fun stop() {}
        override fun interrupted(): NavResumeRecord? = null
        override fun dismissInterrupted() {}
    }
}
