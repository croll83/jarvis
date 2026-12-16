package com.jarvis.voice.mobile.glasses

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.jarvis.voice.mobile.ui.CollapsibleGroup
import com.jarvis.voice.mobile.ui.JarvisColors

/**
 * Area "Sviluppo" (DESIGN-ux-app.md 4.3): tutto quello che esiste solo per le prove (simulazioni,
 * anteprima della lente, log, interruttori sperimentali, contatori, device_id). INTERFACCIA FISSATA.
 *
 * UN SOLO INTERRUTTORE: [ENABLED] a false nasconde l'area in tutte le schermate. Per eliminarla del
 * tutto: si cancella questo file e il compilatore indica ogni chiamata a [DevGroup] da togliere.
 * Con false le preferenze di prova valgono come consigliate ([or], nei loro getter): un valore
 * lasciato durante le prove non resta attivo senza una schermata per cambiarlo. Quelle salvate non
 * si cancellano, e il `device_id` degli occhiali resta com'è.
 */
object DevOptions {
    const val ENABLED = true

    /** Preferenza di prova: [saved], oppure [recommended] con l'area nascosta. */
    fun <T> or(recommended: T, enabled: Boolean = ENABLED, saved: () -> T): T = if (enabled) saved() else recommended
}

/** Gruppo "Sviluppo", in fondo alla schermata e chiuso. Con [DevOptions.ENABLED] a false non disegna niente. */
@Composable
fun DevGroup(key: String, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    if (!DevOptions.ENABLED) return
    CollapsibleGroup(
        title = "Sviluppo",
        summary = "Solo per le prove",
        titleColor = JarvisColors.gold,
        key = "dev:$key",
        modifier = modifier,
        content = content,
    )
}
