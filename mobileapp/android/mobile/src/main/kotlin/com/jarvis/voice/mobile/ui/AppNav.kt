package com.jarvis.voice.mobile.ui

import androidx.compose.runtime.Stable

/*
 * Navigazione fra le schermate dell'app (DESIGN-ux-app.md 4.1). INTERFACCIA FISSATA fra il guscio
 * (MainActivity) e i moduli del flavor "glasses" (navigazione). Niente librerie: una pila di
 * stringhe, una per schermata, salvata con rememberSaveable. Le rotte non portano mai dati
 * personali (nomi, indirizzi, coordinate): finiscono nello stato salvato da Android.
 */

/** Cosa può chiedere una schermata al guscio. Da chiamare dal thread principale. */
@Stable
interface AppNavigator {
    /** Apre [route] sopra la schermata corrente; se è già in cima non fa niente. */
    fun open(route: String)

    /** Torna indietro di una schermata (come il tasto Indietro di Android). Sulla home non fa niente. */
    fun back()

    /** Torna alla home e svuota la pila. */
    fun home()
}

/** Rotte del guscio. Quelle della navigazione stanno in `NavUi` (prefisso "nav/"). */
object AppRoutes {
    const val HOME = "home"
    const val HISTORY = "history"
    const val SETTINGS = "settings"
}

/**
 * Pila delle schermate, pura e immutabile. [routes] non è mai vuota e parte sempre dalla home.
 */
data class ScreenStack(val routes: List<String> = listOf(AppRoutes.HOME)) {
    val top: String get() = routes.last()
    val canGoBack: Boolean get() = routes.size > 1

    /** [route] in cima; se è già più sotto si torna a quella, così la pila non cresce girando in tondo. */
    fun open(route: String): ScreenStack {
        if (route == AppRoutes.HOME) return home()
        val i = routes.indexOf(route)
        return ScreenStack(if (i >= 0) routes.take(i + 1) else routes + route)
    }

    fun back(): ScreenStack = if (canGoBack) ScreenStack(routes.dropLast(1)) else this

    fun home(): ScreenStack = ScreenStack()

    companion object {
        /** Da uno stato salvato: senza home in testa, o vuoto, si riparte dalla home. */
        fun restore(saved: List<String>): ScreenStack =
            if (saved.firstOrNull() == AppRoutes.HOME) ScreenStack(saved) else ScreenStack()
    }
}
