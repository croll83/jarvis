package com.jarvis.voice.mobile.glasses.nav

import android.content.SharedPreferences

/**
 * Le poche righe di `jarvis_nav` che servono alla logica pura (preferiti, recenti, contatori delle
 * richieste): così si prova in JVM senza Android. I valori possono essere dati personali (nomi,
 * coordinate): MAI nei log.
 */
interface NavStorage {
    fun get(key: String): String?

    /** Scrive tutto insieme, su disco prima di tornare; null = toglie la chiave. false = non scritto. */
    fun put(values: Map<String, String?>): Boolean

    fun put(key: String, value: String?): Boolean = put(mapOf(key to value))
}

/** [NavStorage] sul file delle preferenze della navigazione ([NavPrefs.FILE]). */
internal class PrefsNavStorage(private val prefs: SharedPreferences) : NavStorage {
    // Una chiave salvata con un altro tipo (versioni di prova) vale come assente
    override fun get(key: String): String? = runCatching { prefs.getString(key, null) }.getOrNull()

    override fun put(values: Map<String, String?>): Boolean = prefs.edit().apply {
        values.forEach { (k, v) -> if (v == null) remove(k) else putString(k, v) }
    }.commit()
}
