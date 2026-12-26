package com.jarvis.voice.mobile.glasses

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.jarvis.voice.glasses.GlassesSession
import com.jarvis.voice.mobile.ui.MainActivity
import com.jarvis.voice.shared.HeadState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Tile "Jarvis occhiali" nelle Impostazioni rapide. Un tocco avvia la live (o il turno classico,
 * da impostazioni) sugli occhiali; con una live o un turno in corso vale come un tap (li chiude).
 * Da impostazioni può invece aprire il menu Casa sulla lente, che non tocca turno e live.
 *
 * Con il foreground service già attivo e con il microfono parte subito; altrimenti apre l'app,
 * perché Android concede il microfono a un service avviato da un'app visibile, e l'ingresso parte
 * appena il microfono è armato. Dal telefono bloccato Android chiede di sbloccare: da bloccato
 * servono le azioni della notifica ([GlassesActions]).
 * TODO(fase 4 DAT, DAT-FASE0.md T6/T6b): avvio a telefono bloccato (activity sopra la schermata
 * di blocco come BirdSpotter), da decidere con le misure.
 */
class GlassesTileService : TileService() {

    private var scope: CoroutineScope? = null

    override fun onStartListening() {
        super.onStartListening()
        GlassesLink.init(this)
        val sc = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        scope = sc
        val c = GlassesLink.controller
        sc.launch {
            combine(c.state, c.liveHub, GlassesLink.session.status) { st, live, ss -> Triple(st, live, ss) }
                .collect { (st, live, ss) -> render(st, live, ss) }
        }
    }

    override fun onStopListening() {
        scope?.cancel()
        scope = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        GlassesLink.init(this)
        val mode = GlassesLink.prefs.tileMode
        if (GlassesLink.start(mode)) return
        // Service non attivo: si apre l'app, che avvia il service e poi l'ingresso
        val i = Intent(this, MainActivity::class.java)
            .putExtra(DatGlassesBridge.EXTRA_START, mode.name)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        openApp(i)
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openApp(i: Intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(
                PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            )
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(i)
        }
    }

    private fun render(st: HeadState, live: Boolean, ss: GlassesSession.Status) {
        val tile = qsTile ?: return
        val busy = live || (st != HeadState.IDLE && st != HeadState.ERROR)
        tile.state = if (busy || ss == GlassesSession.Status.READY) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when {
                live -> "Live in corso"
                busy -> "In ascolto"
                ss == GlassesSession.Status.RECONNECTING -> "Riaggancio..."
                else -> when (GlassesLink.prefs.tileMode) {
                    GlassesLink.Mode.LIVE -> "Avvia live"
                    GlassesLink.Mode.TURN -> "Parla"
                    GlassesLink.Mode.HOME -> "Apri Casa"
                }
            }
        }
        tile.updateTile()
    }
}
