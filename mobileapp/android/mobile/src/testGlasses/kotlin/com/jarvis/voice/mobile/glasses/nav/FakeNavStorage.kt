package com.jarvis.voice.mobile.glasses.nav

/** [NavStorage] in memoria; [failing] = chiavi che non si riescono a scrivere. */
class FakeNavStorage(vararg initial: Pair<String, String>) : NavStorage {
    val map = initial.toMap(LinkedHashMap())
    var failing: Set<String> = emptySet()
    var writes = 0

    override fun get(key: String): String? = map[key]

    override fun put(values: Map<String, String?>): Boolean {
        if (values.keys.any { it in failing }) return false
        writes++
        values.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
        return true
    }
}
