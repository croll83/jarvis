package com.jarvis.voice.mobile.glasses

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.Canvas
import android.location.LocationManager
import android.os.SystemClock
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Density
import androidx.lifecycle.ViewModelProvider
import com.jarvis.voice.glasses.GlassesInfo
import com.jarvis.voice.glasses.GlassesInput.Direction
import com.jarvis.voice.glasses.GlassesLinkState
import com.jarvis.voice.glasses.GlassesSdk
import com.jarvis.voice.glasses.GlassesSession
import com.jarvis.voice.glasses.LensCard
import com.jarvis.voice.glasses.Registration
import com.jarvis.voice.mobile.core.JarvisRuntime
import com.jarvis.voice.mobile.glasses.home.BancoCasa
import com.jarvis.voice.mobile.glasses.home.HomeMenuFlow
import com.jarvis.voice.mobile.glasses.home.HomeProva
import com.jarvis.voice.mobile.glasses.home.HomeSource
import com.jarvis.voice.mobile.glasses.home.LensPreview
import com.jarvis.voice.mobile.glasses.nav.GeoPoint
import com.jarvis.voice.mobile.glasses.nav.Nav
import com.jarvis.voice.mobile.glasses.nav.NavDestination
import com.jarvis.voice.mobile.glasses.nav.NavComputing
import com.jarvis.voice.mobile.glasses.nav.NavEngine
import com.jarvis.voice.mobile.glasses.nav.NavError
import com.jarvis.voice.mobile.glasses.nav.NavFavorite
import com.jarvis.voice.mobile.glasses.nav.NavFavoriteType
import com.jarvis.voice.mobile.glasses.nav.NavFix
import com.jarvis.voice.mobile.glasses.nav.NavPlace
import com.jarvis.voice.mobile.glasses.nav.NavPrefs
import com.jarvis.voice.mobile.glasses.nav.NavResumeRecord
import com.jarvis.voice.mobile.glasses.nav.NavSearchState
import com.jarvis.voice.mobile.glasses.nav.NavSearchStatus
import com.jarvis.voice.mobile.glasses.nav.NavSimulation
import com.jarvis.voice.mobile.glasses.nav.NavState
import com.jarvis.voice.mobile.glasses.nav.NavTarget
import com.jarvis.voice.mobile.glasses.nav.NavTravelMode
import com.jarvis.voice.mobile.glasses.nav.NavTrip
import com.jarvis.voice.mobile.glasses.nav.NavTrips
import com.jarvis.voice.mobile.glasses.nav.ui.NavPosition
import com.jarvis.voice.mobile.glasses.nav.ui.NavSearchModel
import com.jarvis.voice.mobile.glasses.nav.ui.NavUi
import com.jarvis.voice.mobile.glasses.remote.FirebaseInit
import com.jarvis.voice.mobile.ui.AppNavigator
import com.jarvis.voice.mobile.ui.AppRoot
import com.jarvis.voice.mobile.ui.AuroraBackground
import com.jarvis.voice.mobile.ui.HistoryScreen
import com.jarvis.voice.mobile.ui.JarvisTheme
import com.jarvis.voice.mobile.ui.ResponsiveHome
import com.jarvis.voice.mobile.ui.SettingsScreen
import com.jarvis.voice.mobile.ws.DialogTurn
import com.jarvis.voice.mobile.ws.JarvisController
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Immagini delle schermate vere con dati inventati, per guardarle senza telefono. Si accende solo
 * con `-Pscreenshots=/cartella` (vedi mobile/build.gradle.kts).
 *
 * Differenze dal telefono: il volto è [com.jarvis.voice.mobile.ui.JarvisFace] (Rive è nativo), non
 * ci sono barra di stato e tastiera. Posti pubblici di Milano e telefono senza rete:
 * nessuna richiesta a Google.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class)
class ScreenshotTest(private val size: Size) {

    /** [tall] = tutta la schermata in una sola immagine, solo per le opzioni che scorrono. */
    enum class Size(val label: String, val w: Int, val h: Int, val tall: Boolean = false) {
        COVER("copertina", 390, 860),
        INNER("interno", 830, 920),
        COVER_TALL("copertina-intera", 390, 4300, tall = true),
        INNER_TALL("interno-intera", 830, 3300, tall = true),
    }

    private val compose = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() = prepare()
    }).around(compose)

    private val engine = FakeEngine()
    private val nav = object : AppNavigator {
        override fun open(route: String) {}
        override fun back() {}
        override fun home() {}
    }

    // ── home ─────────────────────────────────────────────────────────────────

    @Test fun home() = screen("01-home-senza-preferiti") { ResponsiveHome(wide, nav, false) {} }

    @Test fun homeFavorites() {
        favorites()
        fillHistory()
        screen("02-home-preferiti") { ResponsiveHome(wide, nav, false) {} }
    }

    @Test fun homeNavigating() {
        favorites()
        fillHistory()
        guiding()
        flow<GlassesSession.Status>(GlassesLink.session, "_status").value = GlassesSession.Status.READY
        screen("03-home-navigazione-in-corso") { ResponsiveHome(wide, nav, false) {} }
    }

    @Test fun homeInterrupted() = cover("17-home-navigazione-interrotta") {
        engine.resume = NavResumeRecord(NavDestination.Place("p1", "Museo del Novecento"), NavTravelMode.DRIVING, epoch(16, 14, 0));
        { ResponsiveHome(wide, nav, false) {} }
    }

    @Test fun homeFailed() = cover("18-home-navigazione-non-partita") {
        engine.state.value = NavState.Error(NavError.LOCATION_PERMISSION, "Manca la posizione precisa: concedila e riprova.");
        { ResponsiveHome(wide, nav, false) {} }
    }

    // ── caratteri grandi ─────────────────────────────────────────────────────

    @Test fun bigHome() = big("19-caratteri-home") { favorites(); { ResponsiveHome(wide, nav, false) {} } }

    @Test fun bigPlace() = big("20-caratteri-scheda") {
        here()
        openPlace(NavTravelMode.DRIVING, NavTrip(5_200, 19 * 60, exact = true));
        { NavUi.Screen(NavUi.PLACE, nav) }
    }

    @Test fun bigSettings() = big("21-caratteri-impostazioni") { { SettingsScreen(JarvisRuntime.config, nav) } }

    @Test fun bigNavSettings() = big("22-caratteri-navigazione") { favorites(); { NavUi.Screen(NavUi.SETTINGS, nav) } }

    // ── storico ──────────────────────────────────────────────────────────────

    @Test fun history() {
        // A schermo largo lo storico sta nella home (02)
        assumeTrue(size == Size.COVER)
        fillHistory()
        screen("04-storico") { HistoryScreen(nav) }
    }

    @Test fun historyEmpty() = cover("04-storico-vuoto") { { HistoryScreen(nav) } }

    // ── cerca e scheda ───────────────────────────────────────────────────────

    private fun recents() {
        Nav.recents(app).add("Cinema Anteo", "Piazza Venticinque Aprile 8, Milano", "r1", GeoPoint(45.4803, 9.1872))
        Nav.recents(app).add("Triennale di Milano", "Viale Emilio Alemagna 6, Milano", "r2", GeoPoint(45.4722, 9.1736))
    }

    @Test fun searchEmpty() {
        favorites()
        recents()
        here()
        screen("05-cerca-vuota") { NavUi.Screen(NavUi.SEARCH, nav) }
    }

    @Test fun searchResults() {
        here()
        search(NavSearchStatus.Results, PLACES)
        screen("06-cerca-risultati") { NavUi.Screen(NavUi.SEARCH, nav) }
    }

    @Test fun searchShort() = cover("06-cerca-parola-corta") {
        favorites()
        here()
        model.onText("pal");
        { NavUi.Screen(NavUi.SEARCH, nav) }
    }

    @Test fun searchOffline() {
        favorites()
        recents()
        here()
        search(NavSearchStatus.Offline)
        screen("07-cerca-errore-rete") { NavUi.Screen(NavUi.SEARCH, nav) }
    }

    @Test fun searchQuota() {
        favorites()
        recents()
        here()
        search(NavSearchStatus.DayLimit(epoch(17, 9, 0)))
        screen("08-cerca-quota-finita") { NavUi.Screen(NavUi.SEARCH, nav) }
    }

    @Test fun place() {
        here()
        search(NavSearchStatus.Results, PLACES)
        openPlace(NavTravelMode.DRIVING, NavTrip(5_200, 19 * 60, exact = true))
        screen("09-scheda-posto") { NavUi.Screen(NavUi.PLACE, nav) }
    }

    @Test fun placeSilent() {
        here()
        glasses(connected = false)
        search(NavSearchStatus.Results, PLACES)
        openPlace(NavTravelMode.WALKING, NavTrip(4_300, 57 * 60, exact = true))
        screen("10-scheda-posto-a-piedi-senza-occhiali") { NavUi.Screen(NavUi.PLACE, nav) }
    }

    @Test fun placeNoPermission() = cover("10-scheda-posto-senza-posizione") {
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        model.open(NavTarget.of(PLACES.first()), fromSearch = true);
        { NavUi.Screen(NavUi.PLACE, nav) }
    }

    // ── preferiti ────────────────────────────────────────────────────────────

    @Test fun favoriteEditor() = cover("23-preferito-nuovo") {
        favorites()
        model.draftFrom(NavTarget.of(PLACES.first()));
        { NavUi.Screen(NavUi.SETTINGS, nav) }
    }

    @Test fun navSettingsFirstTime() = cover("12-impostazioni-navigazione-prima-volta") {
        engine.terms = false;
        { NavUi.Screen(NavUi.SETTINGS, nav) }
    }

    // ── impostazioni ─────────────────────────────────────────────────────────

    @Test fun appSettings() {
        favorites()
        screen("11-impostazioni-app", settings = true) { SettingsScreen(JarvisRuntime.config, nav) }
    }

    @Test fun navSettings() {
        favorites()
        screen("12-impostazioni-navigazione", settings = true) { NavUi.Screen(NavUi.SETTINGS, nav) }
    }

    @Test fun navSettingsDevClosed() {
        assumeFalse(size.tall)
        favorites()
        screen("13-navigazione-sviluppo-chiuso", act = { toDev() }) { NavUi.Screen(NavUi.SETTINGS, nav) }
    }

    @Test fun navSettingsDevOpen() {
        favorites()
        screen("14-navigazione-sviluppo-aperto", settings = true, act = { toDev(); openDev() }) { NavUi.Screen(NavUi.SETTINGS, nav) }
    }

    @Test fun glassesSettings() = screen("15-impostazioni-occhiali", settings = true) {
        GlassesSettingsScreen(resumeTick = 0, onWizard = {}, onClose = {})
    }

    @Test fun glassesSettingsDevOpen() = screen("16-occhiali-sviluppo-aperto", settings = true, act = { toDev(); openDev() }) {
        GlassesSettingsScreen(resumeTick = 0, onWizard = {}, onClose = {})
    }

    // ── menu Casa sulla lente ────────────────────────────────────────────────

    /**
     * Il menu vero (HomeMenuFlow) con la Casa di prova, un gesto alla volta. La lente è disegnata per
     * approssimazione, vedi [LensPreview].
     */
    @Test fun homeOnLens() {
        assumeTrue(size == Size.COVER)
        val banco = BancoCasa()
        var senzaRete = false
        var spenta = false
        val prova = HomeProva({ banco.t }, {})
        val fonte = object : HomeSource by prova {
            override fun vista(casa: String?, rev: String?) =
                if (senzaRete) HomeSource.Vista.SenzaRete
                else prova.vista(casa, rev).let {
                    if (spenta && it is HomeSource.Vista.Ok) HomeSource.Vista.Errore("ha_offline", "Casa non raggiungibile", it.vista.case, it.vista.qui) else it
                }
        }
        val menu = HomeMenuFlow(object : HomeMenuFlow.Env by banco {
            override fun source() = fonte
            override fun prova() = true
            override fun hint() = true
            override fun publish(card: LensCard?) {
                banco.pubblicate += card
                banco.lente = card
                card?.let { banco.schedule(0) { menuDi().onShown(it, 0) } }
            }
            private fun menuDi() = checkNotNull(menuInProva)
        }).also { menuInProva = it }
        val card = mutableStateOf<LensCard?>(null)
        var primo = true
        fun foto(name: String) {
            card.value = checkNotNull(banco.slot)
            if (primo) screen(name) { card.value?.let { LensPreview(it) } } else { settle(); shoot(name) }
            primo = false
        }
        fun giu(n: Int = 1) { repeat(n) { menu.onNav(Direction.DOWN) }; banco.avanti(1_100) }
        fun su() { menu.onNav(Direction.UP); banco.avanti(1_100) }
        fun pinch(ms: Long = 1_100) { menu.onSelect(banco.lente, "test"); banco.avanti(ms) }

        menu.open("test", lensOn = false); foto("24-lente-casa-carico")
        banco.avanti(1_100); foto("25-lente-casa-radice")
        pinch(); foto("26-lente-casa-accese")
        menu.onNav(Direction.LEFT); giu(); pinch(); foto("27-lente-casa-stanze")
        pinch(); pinch(); foto("28-lente-casa-stanza")
        giu(); pinch(ms = 20); foto("29-lente-casa-comando-in-corso")
        banco.avanti(2_000); foto("30-lente-casa-luce-accesa")
        su(); su(); foto("31-lente-casa-tasto-indietro")
        pinch(); giu(2); pinch(); giu(); foto("32-lente-casa-stufa-e-non-disponibile")
        menu.onNav(Direction.LEFT); menu.onNav(Direction.LEFT); menu.onNav(Direction.LEFT)
        menu.onNav(Direction.LEFT); banco.avanti(1_100); foto("40-lente-casa-chiudere")
        menu.onNav(Direction.LEFT); banco.avanti(1_100); pinch()
        pinch(); giu(2); pinch(); pinch(); foto("41-lente-casa-icone")
        menu.onNav(Direction.LEFT); menu.onNav(Direction.LEFT); menu.onNav(Direction.LEFT); su()
        giu(3); pinch(); foto("33-lente-casa-varco")
        pinch(); foto("34-lente-casa-conferma")
        pinch(); foto("35-lente-casa-inviato")
        senzaRete = true
        banco.avanti(9_000); foto("36-lente-casa-senza-rete")
        menu.forget(); menu.open("test", lensOn = false); banco.avanti(1_100); foto("37-lente-casa-errore")
        senzaRete = false; spenta = true
        banco.avanti(3_000); foto("42-lente-casa-spenta-altra-casa")
    }

    private var menuInProva: HomeMenuFlow? = null

    /** "Casa di prova" in Sviluppo: si accende, e "Ripristina" la spegne. */
    @Test fun homeProvaSwitchInDev() {
        assumeTrue(size == Size.COVER)
        // Quelle di GlassesLink: il singleton tiene il contesto del primo test, non quello di questo
        val prefs = GlassesLink.prefs
        compose.setContent { JarvisTheme { GlassesSettingsScreen(resumeTick = 0, onWizard = {}, onClose = {}) } }
        settle()
        toDev()
        openDev()
        assertFalse(prefs.homeProva)
        scrollTo("Casa di prova")
        compose.onNodeWithText("Casa di prova").performClick()
        settle()
        assertTrue(prefs.homeProva)
        scrollTo("Esporta log")
        settle()
        shoot("38-occhiali-casa-di-prova")
        scrollTo("Ripristina i valori consigliati")
        compose.onNodeWithText("Ripristina i valori consigliati").performClick()
        settle()
        assertFalse(prefs.homeProva)
    }

    /** Gruppi "Avvio" e "Lente" aperti: Casa fra le scelte del pulsante rapido, non di "Hey Meta". */
    @Test fun homeInGlassesSettings() {
        assumeTrue(size == Size.COVER_TALL)
        compose.setContent {
            JarvisTheme { Surface(Modifier.fillMaxSize(), color = Color.Transparent) { AuroraBackground { GlassesSettingsScreen(0, {}, {}) } } }
        }
        settle()
        for (g in listOf("Avvio", "Lente")) {
            compose.onNodeWithText(g).performClick()
            settle()
        }
        assertEquals(1, compose.onAllNodesWithText("Casa").fetchSemanticsNodes().size)
        compose.onNodeWithText("Casa sugli occhiali").assertExists()
        shoot("39-impostazioni-casa-sugli-occhiali")
        compose.onNodeWithText("Casa sugli occhiali").performClick()
        settle()
        assertEquals(0, compose.onAllNodesWithText("Casa").fetchSemanticsNodes().size)
        assertFalse(GlassesLink.prefs.home)
        GlassesLink.prefs.home = true
    }

    /** Comandi veloci: accesi per chi non li ha mai toccati, si spengono dal gruppo "Avvio". */
    @Test fun quickCommandsInGlassesSettings() {
        assumeTrue(size == Size.COVER_TALL)
        assertTrue(GlassesLink.prefs.quickCommands)
        assertTrue(GlassesLink.controller.quickCommands())
        compose.setContent { JarvisTheme { GlassesSettingsScreen(0, {}, {}) } }
        settle()
        compose.onNodeWithText("Avvio").performClick()
        settle()
        scrollTo("Comandi veloci prima della live")
        compose.onNodeWithText("Comandi veloci prima della live").performClick()
        settle()
        assertFalse(GlassesLink.prefs.quickCommands)
        assertFalse(GlassesLink.controller.quickCommands())
        GlassesLink.prefs.quickCommands = true
    }

    // ── percorso vero fra le schermate ───────────────────────────────────────

    /** L'app intera, dai tasti: home, storico, impostazioni, impostazioni navigazione, Indietro. */
    @Test fun walkThroughTheApp() {
        assumeTrue(size == Size.COVER)
        favorites()
        fillHistory()
        compose.setContent { JarvisTheme { AppRoot(homeRequests = 0) } }
        settle()
        compose.onNodeWithText("Dove andiamo?").assertExists()
        compose.onNodeWithContentDescription("Storico").performClick()
        settle()
        compose.onNodeWithText("Resta finché Jarvis è aperto").assertExists()
        back()
        compose.onNodeWithContentDescription("Impostazioni").performClick()
        settle()
        compose.onNodeWithText("Impostazioni navigazione").performClick()
        settle()
        compose.onNodeWithText("PREFERITI", ignoreCase = true).assertExists()
        back()
        compose.onNodeWithText("Impostazioni occhiali").assertExists()
        back()
        compose.onNodeWithText("Dove andiamo?").performClick()
        settle()
        compose.onNodeWithText("Posto o indirizzo").assertExists()
        back()
        // Un preferito apre la sua scheda; Indietro torna alla home
        compose.onNodeWithText("Palestra").performClick()
        settle()
        compose.onNodeWithText("Avvia").assertExists()
        compose.onNodeWithText("Salvato").assertExists()
        back()
        compose.onNodeWithText("Dove andiamo?").assertExists()
    }

    /** Avvia per il posto già in calcolo torna alla home e basta; per un altro chiede, e parte solo col sì. */
    @Test fun startAsksOnlyForAnotherPlace() {
        assumeTrue(size == Size.COVER)
        favorites()
        val gym = NavDestination.Coordinates(GeoPoint(45.4780, 9.1230), "Palestra")
        compose.setContent { JarvisTheme { AppRoot(homeRequests = 0) } }
        settle()
        compose.onNodeWithText("Palestra").performClick()
        settle()
        // Intanto è partita a voce per lo stesso posto
        engine.run(gym, NavTravelMode.DRIVING)
        compose.onNodeWithText("Avvia").performClick()
        settle()
        assertTrue(engine.starts.isEmpty())
        compose.onNodeWithText("Calcolo il percorso verso Palestra").assertExists()
        // Finita, e poi una verso un altro posto
        engine.state.value = NavState.Idle
        settle()
        compose.onNodeWithText("Palestra").performClick()
        settle()
        engine.run(NavDestination.Place("p1", "Museo del Novecento"), NavTravelMode.DRIVING)
        compose.onNodeWithText("Avvia").performClick()
        settle()
        compose.onNodeWithText("Cambiare destinazione?").assertExists()
        assertTrue(engine.starts.isEmpty())
        compose.onNodeWithText("Cambia").performClick()
        settle()
        assertEquals(listOf<NavDestination>(gym), engine.starts)
    }

    /** "Lente spenta fra le svolte" in Sviluppo: si spegne, e "Ripristina" la riaccende. */
    @Test fun darkSwitchInDev() {
        assumeTrue(size == Size.COVER)
        val prefs = NavPrefs(app)
        compose.setContent { JarvisTheme { NavUi.Screen(NavUi.SETTINGS, nav) } }
        settle()
        toDev()
        openDev()
        assertTrue(prefs.darkBetweenManeuvers)
        scrollTo("Lente spenta fra le svolte")
        compose.onNodeWithText("Lente spenta fra le svolte").performClick()
        settle()
        assertFalse(prefs.darkBetweenManeuvers)
        scrollTo("Ripristina i valori consigliati")
        compose.onNodeWithText("Ripristina i valori consigliati").performClick()
        settle()
        assertTrue(prefs.darkBetweenManeuvers)
    }

    /** Fold aperto: toccare un posto in fondo all'elenco apre la scheda accanto e l'elenco non si muove. */
    @Test fun listStaysPutWhenWide() {
        assumeTrue(size == Size.INNER)
        favorites()
        repeat(10) { i -> Nav.recents(app).add("Posto $i", "Via $i, Milano", "x$i", GeoPoint(45.47 + i / 1000.0, 9.18)) }
        compose.setContent { JarvisTheme { AppRoot(homeRequests = 0) } }
        settle()
        compose.onNodeWithText("Dove andiamo?").performClick()
        settle()
        compose.mainClock.autoAdvance = true
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Posto 0"))
        settle()
        val before = compose.onNodeWithText("Posto 0").fetchSemanticsNode().positionInRoot
        compose.onNodeWithText("Posto 0").performClick()
        settle()
        compose.onNodeWithText("Avvia").assertExists()
        assertEquals(before, compose.onAllNodesWithText("Posto 0")[0].fetchSemanticsNode().positionInRoot)
        back()
        compose.onNodeWithText("Scegli un posto").assertExists()
        assertEquals(before, compose.onNodeWithText("Posto 0").fetchSemanticsNode().positionInRoot)
        back()
        compose.onNodeWithText("Dove andiamo?").assertExists()
    }

    // ── attrezzi ─────────────────────────────────────────────────────────────

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val wide get() = size.w >= 720

    /** Solo a misura di copertina. */
    private fun cover(name: String, prepare: () -> (@Composable () -> Unit)) {
        assumeTrue(size == Size.COVER)
        screen(name, content = prepare())
    }

    /** Copertina con i caratteri ingranditi da Android, 1,3 e 2 volte. */
    private fun big(name: String, prepare: () -> (@Composable () -> Unit)) {
        assumeTrue(size == Size.COVER)
        val content = prepare()
        val scale = mutableFloatStateOf(1.3f)
        screen("$name-1.3x") {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale.floatValue)) { content() }
        }
        scale.floatValue = 2f
        settle()
        shoot("$name-2x")
    }

    private fun screen(name: String, settings: Boolean = false, act: () -> Unit = {}, content: @Composable () -> Unit) {
        assumeTrue(settings || !size.tall)
        compose.setContent {
            // Il testo senza colore, come quello della barra della home, prende quello del tema
            JarvisTheme { Surface(Modifier.fillMaxSize(), color = Color.Transparent) { AuroraBackground { content() } } }
        }
        settle()
        act()
        settle()
        shoot(name)
    }

    private fun shoot(name: String) {
        val out = File(checkNotNull(System.getProperty("jarvis.screenshots"))).apply { mkdirs() }
        // Disegno diretto della finestra: captureToImage aspetta un fotogramma che l'orologio a mano non dà
        val image = compose.runOnUiThread {
            val root = compose.activity.window.decorView
            Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888).also { b ->
                val canvas = Canvas(b)
                root.draw(canvas)
                // Dialoghi e fogli dal basso sono finestre a parte: al centro, sopra la schermata scurita
                windows().filter { it !== root && it.width > 0 }.forEach { w ->
                    canvas.drawColor(0x99000000.toInt())
                    canvas.save()
                    canvas.translate((root.width - w.width) / 2f, (root.height - w.height) / 2f)
                    w.draw(canvas)
                    canvas.restore()
                }
            }
        }
        File(out, "$name-${size.label}.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** Le finestre aperte, l'Activity per prima. */
    @Suppress("UNCHECKED_CAST")
    private fun windows(): List<View> {
        val global = Class.forName("android.view.WindowManagerGlobal")
        return get(global.getMethod("getInstance").invoke(null)!!, "mViews") as List<View>
    }

    /** Un secondo di animazioni, con l'orologio a mano: alcune non finiscono mai. */
    private fun settle() {
        compose.mainClock.autoAdvance = false
        compose.mainClock.advanceTimeBy(1_500)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        compose.mainClock.advanceTimeBy(500)
    }

    private fun back() {
        compose.activity.onBackPressedDispatcher.onBackPressed()
        settle()
    }

    private fun toDev() = scrollTo("Sviluppo")

    private fun openDev() {
        compose.onNodeWithText("Sviluppo").performClick()
        settle()
        if (size.tall) return
        // Fino in fondo e poi su: il titolo resta in cima e si vede la prima parte dell'area
        scrollTo("Ripristina i valori consigliati")
        scrollTo("Sviluppo")
    }

    /** Lo scorrimento è un'animazione: con l'orologio fermo [performScrollTo] non finirebbe mai. */
    private fun scrollTo(text: String) {
        compose.mainClock.autoAdvance = true
        compose.onNodeWithText(text).performScrollTo()
        settle()
    }

    /** Prima dell'Activity: misure dello schermo, permessi, istanze pulite. */
    private fun prepare() {
        RuntimeEnvironment.setQualifiers("it-rIT-w${size.w}dp-h${size.h}dp-port-night-xhdpi")
        // Nessuna rete, per nessuno
        ProxySelector.setDefault(object : ProxySelector() {
            override fun select(uri: URI?) = listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("127.0.0.1", 9)))
            override fun connectFailed(uri: URI?, sa: SocketAddress?, e: IOException?) {}
        })
        val sApp = shadowOf(app)
        sApp.grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        shadowOf(app.getSystemService(LocationManager::class.java)).setLocationEnabled(true)
        shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app.packageName, ComponentActivity::class.java.name))

        // Le istanze uniche restano da un test all'altro
        for (f in listOf("favorites", "recents", "quota", "trips", "tiles", "renderer", "previewRenderer")) set(Nav, f, null)
        set(Nav, "engine", engine)
        // Subito, con l'Application di questo test: GlassesLink tiene quella del primo e le creerebbe da lì
        Nav.favorites(app)
        Nav.recents(app)
        Nav.quota(app)
        // Solo il contesto: GlassesLink.init aprirebbe il DAT e il diario remoto
        if (get(GlassesLink, "appCtx") == null) set(GlassesLink, "appCtx", app)
        GlassesLink.prefs.onboardingDone = true
        // In JVM il suo provider non parte: come in una build vera, senza crearlo
        set(FirebaseInit, "status", FirebaseInit.Status.READY)
        JarvisRuntime.init(app)
        JarvisRuntime.config.url = "ws://jarvis.example:5000"
        JarvisRuntime.config.token = "codice-inventato"
        turns(JarvisRuntime.controller, emptyList())
        turns(JarvisRuntime.relayController, emptyList())
        turns(GlassesLink.controller, emptyList())
        glasses(connected = true)
    }

    private fun glasses(connected: Boolean) {
        flow<Registration>(GlassesSdk, "_registration").value = Registration.REGISTERED
        flow<Map<String, GlassesInfo>>(GlassesSdk, "_devices").value = mapOf(
            "g" to GlassesInfo(
                "g", "Ray-Ban Display", "Ray-Ban Display", "125.0", 82, false,
                if (connected) GlassesLinkState.CONNECTED else GlassesLinkState.DISCONNECTED,
                hingeOpen = connected, worn = connected, compatibility = "", displayCapable = true, thermal = "",
            ),
        )
        flow<Boolean>(GlassesLink, "_attached").value = true
        flow<Boolean>(GlassesLink, "_micArmed").value = true
        flow<GlassesSession.Status>(GlassesLink.session, "_status").value =
            if (connected) GlassesSession.Status.LENS_OFF else GlassesSession.Status.WAITING_DEVICE
    }

    private fun favorites() {
        val store = Nav.favorites(app)
        store.add(NavFavorite("Casa", GeoPoint(45.4706, 9.1797), type = NavFavoriteType.HOME, address = "Piazza Castello, Milano"))
        store.add(NavFavorite("Lavoro", GeoPoint(45.4838, 9.1904), type = NavFavoriteType.WORK, address = "Piazza Gae Aulenti, Milano"))
        store.add(NavFavorite("Palestra", GeoPoint(45.4780, 9.1230), type = NavFavoriteType.SPORT, address = "Piazzale Angelo Moratti, Milano"))
        store.add(NavFavorite("Scuola", GeoPoint(45.4720, 9.1880), type = NavFavoriteType.SCHOOL, address = "Via Brera 28, Milano"))
    }

    private fun fillHistory() {
        turns(JarvisRuntime.controller, listOf(
            DialogTurn("Che tempo fa domani?", "Domani sereno, massima 9 gradi. La mattina c'è nebbia fino alle dieci.", epoch(15, 21, 10)),
            DialogTurn("Accendi la luce della cucina", "Fatto, luce della cucina accesa.", epoch(16, 14, 2)),
        ))
        turns(JarvisRuntime.relayController, listOf(DialogTurn("Metti un timer di dieci minuti", "Timer di dieci minuti avviato.", epoch(16, 14, 10))))
        turns(GlassesLink.controller, listOf(
            DialogTurn("Portami al Duomo", "Ho trovato Duomo di Milano, 19 minuti in auto. Vuoi partire?", epoch(16, 14, 31)),
        ))
    }

    private fun guiding() {
        engine.state.value = NavState.Guiding(
            destinationLabel = "Duomo di Milano", travelMode = NavTravelMode.DRIVING, step = null, distanceToStepM = 240,
            timeToStepS = 30, remainingDistanceM = 3_400, remainingTimeS = 12 * 60, etaEpochMs = epoch(16, 14, 32),
            startedAtMs = 0, updatedAtMs = 0,
        )
    }

    private val model: NavSearchModel get() = ViewModelProvider(compose.activity)[NavSearchModel::class.java]

    private fun here() {
        state<GeoPoint?>(model, "here").value = GeoPoint(45.4796, 9.1439)
        state<NavPosition>(model, "position").value = NavPosition.READY
        // Troppo vecchia perché parta una richiesta di percorso
        set(model, "hereAt", -3_600_000L)
    }

    private fun search(status: NavSearchStatus, places: List<NavPlace> = emptyList()) {
        state<NavSearchState>(model, "search").value = NavSearchState("museo", status, places, "museo", 1)
    }

    private fun openPlace(mode: NavTravelMode, trip: NavTrip) {
        model.open(NavTarget.of(PLACES.first()), fromSearch = true)
        model.selectMode(mode)
        state<NavTrips>(model, "trips").value = NavTrips().with(mode, trip, checkNotNull(model.here), SystemClock.elapsedRealtime())
    }

    private fun turns(c: JarvisController, list: List<DialogTurn>) { flow<List<DialogTurn>>(c, "_history").value = list }

    private fun epoch(day: Int, h: Int, m: Int): Long {
        val today = ZonedDateTime.now(ZoneId.systemDefault()).toLocalDate()
        return today.plusDays((day - 16).toLong()).atTime(h, m).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    }

    /** Motore finto: lo stato lo mette il test, niente SDK di Google. */
    private class FakeEngine : NavEngine {
        override val state = MutableStateFlow<NavState>(NavState.Idle)
        override val location = MutableStateFlow<NavFix?>(null)
        override val navId = MutableStateFlow(0L)
        var terms = true
        var resume: NavResumeRecord? = null
        override fun hasApiKey() = true
        override fun termsAccepted() = terms
        override fun showTerms(activity: Activity, onResult: (Boolean) -> Unit) = onResult(true)
        val starts = mutableListOf<NavDestination>()
        private var routing: NavComputing? = null
        override fun start(destination: NavDestination, travelMode: NavTravelMode) {
            starts += destination
            run(destination, travelMode)
        }
        /** Partita da un'altra parte: percorso in calcolo. */
        fun run(destination: NavDestination, travelMode: NavTravelMode) {
            routing = NavComputing(destination, travelMode)
            state.value = NavState.Routing(destination.label, travelMode)
        }
        override fun computing() = routing.takeIf { state.value is NavState.Routing }
        override fun startSimulated(simulation: NavSimulation) {}
        override fun stop() {}
        override fun interrupted(): NavResumeRecord? = resume
        override fun dismissInterrupted() {}
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun sizes() = Size.entries.map { arrayOf<Any>(it) }

        private val PLACES = listOf(
            NavPlace("p1", "Museo del Novecento", GeoPoint(45.4636, 9.1903), "Piazza del Duomo 8, Milano"),
            NavPlace("p2", "Museo Poldi Pezzoli", GeoPoint(45.4687, 9.1914), "Via Alessandro Manzoni 12, Milano"),
            NavPlace("p3", "Museo Nazionale Scienza e Tecnologia Leonardo da Vinci", GeoPoint(45.4625, 9.1710), "Via San Vittore 21, Milano"),
            NavPlace("p4", "Museo di Storia Naturale", GeoPoint(45.4727, 9.2030), "Corso Venezia 55, Milano"),
            NavPlace("p5", "MUDEC, Museo delle Culture", GeoPoint(45.4518, 9.1613), "Via Tortona 56, Milano"),
        )

        private fun field(o: Any, name: String) = generateSequence<Class<*>>(o.javaClass) { it.superclass }
            .firstNotNullOf { c -> c.declaredFields.firstOrNull { it.name == name } }.apply { isAccessible = true }

        private fun get(o: Any, name: String): Any? = field(o, name).get(o)
        private fun set(o: Any, name: String, v: Any?) = field(o, name).set(o, v)

        @Suppress("UNCHECKED_CAST")
        private fun <T> flow(o: Any, name: String) = get(o, name) as MutableStateFlow<T>

        /** Stato Compose dietro una proprietà `by mutableStateOf`. */
        @Suppress("UNCHECKED_CAST")
        private fun <T> state(o: Any, name: String) = get(o, "$name\$delegate") as MutableState<T>
    }
}
