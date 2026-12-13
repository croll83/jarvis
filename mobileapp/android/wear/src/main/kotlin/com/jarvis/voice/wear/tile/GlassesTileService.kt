package com.jarvis.voice.wear.tile

import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.ColorBuilders
import androidx.wear.protolayout.DimensionBuilders
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.ModifiersBuilders
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.TimelineBuilders
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders
import androidx.wear.tiles.TileService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.jarvis.voice.shared.wear.WatchGlasses
import com.jarvis.voice.wear.GlassesCommandActivity

/**
 * Tile "Jarvis occhiali" (fase 4, DESIGN-fase3-4.md 6.1): due zone, "Live" e "Chiedi". Ognuna apre
 * [GlassesCommandActivity] con il comando, che lo manda al telefono e mostra l'esito. Le Tile non
 * mandano messaggi da sole: fanno da lanciatore.
 */
class GlassesTileService : TileService() {

    private val version = "1"

    override fun onTileRequest(requestParams: RequestBuilders.TileRequest): ListenableFuture<TileBuilders.Tile> {
        val root = LayoutElementBuilders.Column.Builder()
            .setWidth(DimensionBuilders.expand())
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .addContent(label("Jarvis occhiali", 0xFFB0BEC5.toInt()))
            .addContent(spacer())
            .addContent(button("live", "Live", WatchGlasses.CMD_LIVE, 0xFF00ACC1.toInt()))
            .addContent(spacer())
            .addContent(button("ask", "Chiedi", WatchGlasses.CMD_ASK, 0xFF455A64.toInt()))
            .build()
        val tile = TileBuilders.Tile.Builder()
            .setResourcesVersion(version)
            .setTileTimeline(TimelineBuilders.Timeline.fromLayoutElement(root))
            .build()
        return Futures.immediateFuture(tile)
    }

    override fun onTileResourcesRequest(requestParams: RequestBuilders.ResourcesRequest): ListenableFuture<ResourceBuilders.Resources> =
        Futures.immediateFuture(ResourceBuilders.Resources.Builder().setVersion(version).build())

    private fun label(text: String, color: Int) = LayoutElementBuilders.Text.Builder()
        .setText(text)
        .setFontStyle(LayoutElementBuilders.FontStyle.Builder().setColor(ColorBuilders.argb(color)).build())
        .build()

    private fun spacer() = LayoutElementBuilders.Spacer.Builder().setHeight(DimensionBuilders.dp(8f)).build()

    /** Zona toccabile che apre [GlassesCommandActivity] con l'extra `cmd`. */
    private fun button(id: String, text: String, cmd: String, color: Int): LayoutElementBuilders.LayoutElement {
        val launch = ActionBuilders.LaunchAction.Builder()
            .setAndroidActivity(
                ActionBuilders.AndroidActivity.Builder()
                    .setPackageName(packageName)
                    .setClassName(GlassesCommandActivity::class.java.name)
                    .addKeyToExtraMapping(GlassesCommandActivity.EXTRA_CMD, ActionBuilders.AndroidStringExtra.Builder().setValue(cmd).build())
                    .build()
            )
            .build()
        val modifiers = ModifiersBuilders.Modifiers.Builder()
            .setClickable(ModifiersBuilders.Clickable.Builder().setId(id).setOnClick(launch).build())
            .setBackground(
                ModifiersBuilders.Background.Builder()
                    .setColor(ColorBuilders.argb(color))
                    .setCorner(ModifiersBuilders.Corner.Builder().setRadius(DimensionBuilders.dp(24f)).build())
                    .build()
            )
            .build()
        return LayoutElementBuilders.Box.Builder()
            .setWidth(DimensionBuilders.dp(130f))
            .setHeight(DimensionBuilders.dp(48f))
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(modifiers)
            .addContent(label(text, 0xFFFFFFFF.toInt()))
            .build()
    }
}
