package com.jarvis.voice.glasses

/**
 * Fuoco del menu Casa (DESIGN-casa-occhiali.md, 6.1 e 9): circolare sulle righe più il tasto in
 * fondo ("Indietro" o "Chiudi"), che è la posizione [size]. A differenza di [ListFocus] (che si
 * ferma ai bordi e non arriva al tasto) da qui si torna indietro con un solo swipe in su dalla
 * prima voce. Solo la decisione, testabile in JVM.
 */
object HomeFocus {
    /** Righe visibili oltre al tasto in fondo: se la prova C1 dice che non ci stanno si scende a 3. */
    const val ROWS = 4

    /** Su o giù fra le [size] righe e il tasto in fondo; gli altri versi non muovono il fuoco. */
    fun onNav(focus: Int, direction: GlassesInput.Direction, size: Int): Int {
        val n = size.coerceAtLeast(0) + 1
        val d = when (direction) {
            GlassesInput.Direction.UP -> -1
            GlassesInput.Direction.DOWN -> 1
            else -> 0
        }
        return Math.floorMod(focus.coerceIn(0, n - 1) + d, n)
    }

    /**
     * Prima riga visibile: la finestra di [ROWS] righe resta dov'era ([first]) e scorre di quanto
     * basta quando il fuoco esce. Col fuoco sul tasto in fondo si vedono le ultime righe.
     */
    fun first(first: Int, focus: Int, size: Int): Int {
        val max = (size - ROWS).coerceAtLeast(0)
        val f = first.coerceIn(0, max)
        return when {
            focus >= size -> max
            focus < f -> focus.coerceAtLeast(0)
            focus >= f + ROWS -> focus - ROWS + 1
            else -> f
        }
    }
}
