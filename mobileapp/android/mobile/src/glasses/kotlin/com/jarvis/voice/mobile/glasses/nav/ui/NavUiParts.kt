package com.jarvis.voice.mobile.glasses.nav.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModelProvider
import com.jarvis.voice.glasses.GlassesSdk
import com.jarvis.voice.mobile.R
import com.jarvis.voice.mobile.glasses.nav.NavFavoriteType
import com.jarvis.voice.mobile.glasses.nav.NavTravelMode
import com.jarvis.voice.mobile.ui.JarvisColors
import kotlinx.coroutines.delay

/** Da questa larghezza ci stanno due parti affiancate (Fold aperto). */
internal val WIDE = 720.dp

/** Da questa scala dei caratteri le righe affiancate vanno una sotto l'altra. */
internal const val BIG_FONT = 1.5f

internal fun Context.activity(): ComponentActivity? {
    var c: Context? = this
    while (c is ContextWrapper) {
        if (c is ComponentActivity) return c
        c = c.baseContext
    }
    return null
}

/** Il modello della navigazione, uno per Activity: sopravvive alla piega del telefono. */
@Composable
internal fun navModel(): NavSearchModel {
    val activity = checkNotNull(LocalContext.current.activity()) { "schermata fuori da un'Activity" }
    return remember(activity) { ViewModelProvider(activity)[NavSearchModel::class.java] }
}

/** Cambia a ogni ritorno sulla schermata: permessi e posizione possono essere cambiati fuori. */
@Composable
internal fun rememberResumeTick(): Int {
    val activity = LocalContext.current.activity()
    var tick by remember { mutableIntStateOf(0) }
    DisposableEffect(activity) {
        val o = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) tick++ }
        activity?.lifecycle?.addObserver(o)
        onDispose { activity?.lifecycle?.removeObserver(o) }
    }
    return tick
}

/** Occhiali collegati e aperti, come li vede la voce del navigatore. */
@Composable
internal fun glassesConnected(): Boolean {
    val devices by GlassesSdk.devices.collectAsState()
    return devices.values.firstOrNull()?.let { it.connected && it.hingeOpen != false } == true
}

internal fun openAppSettings(ctx: Context) = openSettings(
    ctx, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null)),
)

internal fun openLocationSettings(ctx: Context) = openSettings(ctx, Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))

private fun openSettings(ctx: Context, intent: Intent) {
    if (ctx !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { ctx.startActivity(intent) }
}

@DrawableRes
internal fun NavFavoriteType.icon(): Int = when (this) {
    NavFavoriteType.HOME -> R.drawable.ic_nav_home
    NavFavoriteType.WORK -> R.drawable.ic_nav_work
    NavFavoriteType.FAMILY -> R.drawable.ic_nav_family
    NavFavoriteType.SCHOOL -> R.drawable.ic_nav_school
    NavFavoriteType.SPORT -> R.drawable.ic_nav_sport
    NavFavoriteType.SHOP -> R.drawable.ic_nav_shop
    NavFavoriteType.OTHER -> R.drawable.ic_nav_star
}

internal fun NavFavoriteType.color(): Color = when (this) {
    NavFavoriteType.HOME -> JarvisColors.cyan
    NavFavoriteType.WORK -> JarvisColors.purple
    NavFavoriteType.FAMILY -> JarvisColors.green
    else -> JarvisColors.gold
}

@DrawableRes
internal fun NavTravelMode.icon(): Int = when (this) {
    NavTravelMode.DRIVING -> R.drawable.ic_nav_car
    NavTravelMode.WALKING -> R.drawable.ic_nav_walk
    NavTravelMode.CYCLING -> R.drawable.ic_nav_bike
}

/** Icona di decorazione in un cerchio colorato. */
@Composable
internal fun RoundIcon(@DrawableRes icon: Int, color: Color, modifier: Modifier = Modifier) {
    Box(modifier.size(40.dp).clip(CircleShape).background(color.copy(alpha = 0.18f)), contentAlignment = Alignment.Center) {
        Icon(painterResource(icon), contentDescription = null, tint = color, modifier = Modifier.size(22.dp))
    }
}

/** Titolo di una parte dell'elenco, con un'azione a destra. */
@Composable
internal fun ListTitle(text: String, action: String? = null, onAction: () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text, color = JarvisColors.textMuted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f).semantics { heading() },
        )
        if (action != null) TextButton(onClick = onAction) { Text(action) }
    }
}

/** Un posto nell'elenco: icona, nome, indirizzo, distanza in linea d'aria. Tutta la riga si tocca. */
@Composable
internal fun PlaceRow(
    @DrawableRes icon: Int,
    color: Color,
    name: String,
    address: String,
    distance: String,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    trailing: @Composable RowScope.() -> Unit = {},
) {
    Row(
        modifier.fillMaxWidth().heightIn(min = 60.dp).clip(RoundedCornerShape(12.dp))
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(vertical = 8.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        RoundIcon(icon, color)
        Column(Modifier.weight(1f)) {
            Text(name, color = JarvisColors.textPrimary, fontSize = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (address.isNotEmpty()) {
                Text(address, color = JarvisColors.textMuted, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        if (distance.isNotEmpty()) Text(distance, color = JarvisColors.textMuted, fontSize = 13.sp)
        trailing()
    }
}

/** Riga con una spiegazione e, se serve, un pulsante. Letta da TalkBack quando compare. */
@Composable
internal fun NoticeRow(text: String, action: String? = null, color: Color = JarvisColors.textPrimary, onAction: () -> Unit = {}) {
    val box = Modifier.fillMaxWidth().padding(vertical = 6.dp).clip(RoundedCornerShape(14.dp)).background(JarvisColors.panel)
        .heightIn(min = 52.dp).padding(start = 14.dp, end = 6.dp).semantics { liveRegion = LiveRegionMode.Polite }
    // Caratteri molto grandi: il pulsante va sotto, così il testo non resta in una colonnina
    if (action != null && LocalDensity.current.fontScale >= BIG_FONT) {
        Column(box) {
            Text(text, color = color, fontSize = 14.sp, modifier = Modifier.padding(top = 10.dp))
            TextButton(onClick = onAction, modifier = Modifier.align(Alignment.End)) { Text(action) }
        }
    } else {
        Row(box, verticalAlignment = Alignment.CenterVertically) {
            Text(text, color = color, fontSize = 14.sp, modifier = Modifier.weight(1f).padding(vertical = 10.dp))
            if (action != null) TextButton(onClick = onAction) { Text(action) }
        }
    }
}

@Composable
internal fun Note(text: String, modifier: Modifier = Modifier) {
    Text(text, color = JarvisColors.textMuted, fontSize = 13.sp, modifier = modifier.padding(vertical = 4.dp))
}

/** Avviso con un'azione ("Aggiunto ai preferiti", "Modifica") che sparisce da solo dopo 8 secondi. */
internal class TimedNotice(val text: String, val action: String?, val onAction: () -> Unit = {})

@Composable
internal fun TimedNoticeRow(notice: TimedNotice?, onGone: () -> Unit) {
    if (notice == null) return
    val gone by rememberUpdatedState(onGone)
    LaunchedEffect(notice) {
        delay(8_000)
        gone()
    }
    NoticeRow(notice.text, notice.action) {
        onGone()
        notice.onAction()
    }
}
