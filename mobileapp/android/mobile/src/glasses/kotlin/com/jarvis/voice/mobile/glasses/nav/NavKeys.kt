package com.jarvis.voice.mobile.glasses.nav

import android.content.Context
import android.content.pm.PackageManager
import com.jarvis.voice.mobile.R
import java.security.MessageDigest

/**
 * Chiave Google Maps Platform e intestazioni Android per le chiamate REST (DESIGN-navigazione.md,
 * 4.2 e 4.3). INTERFACCIA FISSATA.
 *
 * La chiave arriva da `local.properties` (`maps_api_key`, in CI dal secret `MAPS_API_KEY`) come
 * stringa di risorsa del solo flavor glasses. È ristretta ad Android: pacchetto `com.jarvis.voice`
 * più lo SHA-1 del certificato. Il Navigation SDK manda pacchetto e impronta da solo; le nostre
 * chiamate REST (Map Tiles, Places) devono mandare `X-Android-Package` e `X-Android-Cert`,
 * altrimenti 403 (verificato con curl il 14/12).
 *
 * L'impronta si legge a runtime dal certificato che ha firmato QUESTO APK, mai scritta nel codice:
 * le build della CI (certificato `CN=JARVIS`, quello registrato nella chiave) funzionano; una build
 * di debug locale, firmata con la chiave di debug, manda la sua impronta e riceve 403 finché lo
 * SHA-1 di debug non viene aggiunto alla chiave in Google Cloud.
 *
 * Né la chiave né l'impronta vanno nei log.
 */
object NavKeys {

    /** Testo per la schermata Navigazione e per gli errori quando la build non ha la chiave. */
    const val MISSING_KEY_MESSAGE = "Chiave mancante: navigazione non disponibile in questa build"

    const val HEADER_PACKAGE = "X-Android-Package"
    const val HEADER_CERT = "X-Android-Cert"

    @Volatile
    private var certSha1: String? = null

    /** Chiave della build, vuota se manca. */
    fun mapsApiKey(context: Context): String = context.getString(R.string.jarvis_maps_api_key).trim()

    fun hasMapsApiKey(context: Context): Boolean = mapsApiKey(context).isNotEmpty()

    /**
     * SHA-1 del certificato di firma dell'APK installato, esadecimale maiuscolo senza due punti
     * (il formato che Google si aspetta in `X-Android-Cert`); vuoto se non si riesce a leggerlo.
     */
    fun androidCertSha1(context: Context): String {
        certSha1?.let { return it }
        val value = runCatching {
            val info = context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.GET_SIGNING_CERTIFICATES,
            )
            val signing = info.signingInfo ?: return@runCatching ""
            // Certificato che ha firmato il contenuto di questo APK (senza quelli passati di
            // un'eventuale rotazione): è quello di cui la chiave conosce lo SHA-1
            val signer = signing.apkContentsSigners.firstOrNull() ?: return@runCatching ""
            hexUpper(MessageDigest.getInstance("SHA-1").digest(signer.toByteArray()))
        }.getOrDefault("")
        if (value.isNotEmpty()) certSha1 = value
        return value
    }

    /** Intestazioni per le chiamate REST con la chiave ristretta ad Android. */
    fun androidHeaders(context: Context): Map<String, String> = mapOf(
        HEADER_PACKAGE to context.packageName,
        HEADER_CERT to androidCertSha1(context),
    )

    /** Byte in esadecimale maiuscolo senza separatori. */
    internal fun hexUpper(bytes: ByteArray): String {
        val digits = "0123456789ABCDEF"
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            out.append(digits[v ushr 4]).append(digits[v and 0x0F])
        }
        return out.toString()
    }
}
