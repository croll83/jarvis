package com.jarvis.voice.mobile.glasses.nav.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.jarvis.voice.mobile.ui.AppNavigator

/**
 * Porta d'ingresso della navigazione nell'app del telefono (DESIGN-ux-app.md 4.4). INTERFACCIA
 * FISSATA: il guscio (DatGlassesBridge) chiama solo questo oggetto. Qui le funzioni sono vuote: le
 * riempie PART-NAV.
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

    /** Home, sotto la barra in alto: casella di ricerca e preferiti, oppure la navigazione in corso. */
    @Composable
    fun HomeTop(modifier: Modifier, nav: AppNavigator) {}

    /** Schermata di [route], a tutta finestra; margini di sistema e tastiera li gestisce lei. */
    @Composable
    fun Screen(route: String, nav: AppNavigator) {}

    /** Riga di stato del pulsante "Impostazioni navigazione", per esempio "4 preferiti". */
    @Composable
    fun settingsSummary(): String = ""
}
