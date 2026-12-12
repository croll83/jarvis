package com.jarvis.voice.glasses

import android.content.Context
import android.os.Build

/** Versioni minime per DAT 1.1 sul Meta Ray-Ban Display (DAT-JARVIS.md sezione 3). */
object GlassesRequirements {
    /** Package dell'app Meta AI (ex Meta View); il DAT lo dichiara nelle sue <queries>. */
    const val META_AI_PACKAGE = "com.facebook.stella"
    /** Developer Mode verificata dal 09/12/2026: Meta AI V300 o successiva. */
    const val META_AI_MIN_MAJOR = 300
    /** Firmware del Display: V130 o successivo (SDK 1.1 e correzione HFP #210). */
    const val FIRMWARE_MIN_MAJOR = 130

    /** Primo numero di una versione ("300.0.0.12" → 300, "V130.0.1" → 130); null se manca. */
    fun major(version: String?): Int? {
        val v = version?.trim()?.trimStart('v', 'V') ?: return null
        val digits = v.takeWhile { it.isDigit() }
        return digits.toIntOrNull()
    }

    fun metaAiOk(versionName: String?): Boolean = (major(versionName) ?: -1) >= META_AI_MIN_MAJOR
    fun firmwareOk(firmware: String?): Boolean = (major(firmware) ?: -1) >= FIRMWARE_MIN_MAJOR

    /** App Meta AI installata: versione (versionName) o null se assente. */
    data class MetaAi(val versionName: String, val versionCode: Long) {
        val ok: Boolean get() = metaAiOk(versionName)
    }

    fun metaAi(context: Context): MetaAi? = runCatching {
        val pi = context.packageManager.getPackageInfo(META_AI_PACKAGE, 0)
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode
        else @Suppress("DEPRECATION") pi.versionCode.toLong()
        MetaAi(pi.versionName ?: "", code)
    }.getOrNull()   // NameNotFoundException: non installata
}
