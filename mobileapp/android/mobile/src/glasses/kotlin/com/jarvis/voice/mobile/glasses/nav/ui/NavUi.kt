package com.jarvis.voice.mobile.glasses.nav.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.jarvis.voice.mobile.glasses.nav.Nav
import com.jarvis.voice.mobile.glasses.nav.NavKeys
import com.jarvis.voice.mobile.glasses.nav.NavText
import com.jarvis.voice.mobile.ui.AppNavigator

/**
 * Porta d'ingresso della navigazione nell'app del telefono (DESIGN-ux-app.md 4.4). INTERFACCIA
 * FISSATA: il guscio (DatGlassesBridge) chiama solo questo oggetto.
 */
object NavUi {
    /** Tutte le rotte della navigazione cominciano così. */
    const val PREFIX = "nav/"

    /** Ricerca: "Dove andiamo?". */
    const val SEARCH = "nav/search"
    /** La stessa ricerca, per scegliere un posto da mettere nei preferiti. */
    const val SEARCH_ADD = "nav/search-add"
    /** Scheda del posto scelto. Senza un posto scelto (processo ricreato) torna indietro da sola. */
    const val PLACE = "nav/place"
    /** Impostazioni navigazione. */
    const val SETTINGS = "nav/settings"

    /** A schermo largo ricerca e scheda sono una schermata sola: l'elenco resta dov'è toccando un posto. */
    fun screenKey(route: String, wide: Boolean): String = if (wide && route == PLACE) SEARCH else route

    /** Home, sotto la barra in alto: casella di ricerca e preferiti, oppure la navigazione in corso. */
    @Composable
    fun HomeTop(modifier: Modifier, nav: AppNavigator) = NavHomeTop(modifier, nav)

    /** Schermata di [route], a tutta finestra; margini di sistema e tastiera li gestisce lei. */
    @Composable
    fun Screen(route: String, nav: AppNavigator) {
        when (route) {
            SEARCH, PLACE -> NavSearchAndPlace(placeRoute = route == PLACE, nav)
            SEARCH_ADD -> NavSearchAddScreen(nav)
            SETTINGS -> NavSettingsScreen(nav)
        }
    }

    /** Riga di stato del pulsante "Impostazioni navigazione", per esempio "4 preferiti". */
    @Composable
    fun settingsSummary(): String {
        val ctx = LocalContext.current
        val favorites by remember { Nav.favorites(ctx).state }.collectAsState()
        return if (NavKeys.hasMapsApiKey(ctx)) NavText.favorites(favorites.items.size) else "Non disponibile in questa versione"
    }
}
