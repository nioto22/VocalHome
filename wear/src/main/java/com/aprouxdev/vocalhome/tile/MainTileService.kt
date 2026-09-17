package com.aprouxdev.vocalhome.tile

import android.content.ComponentName
import android.content.Context
import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.ResourceBuilders.Resources
import androidx.wear.protolayout.TimelineBuilders
import androidx.wear.protolayout.material3.Typography
import androidx.wear.protolayout.material3.materialScope
import androidx.wear.protolayout.material3.primaryLayout
import androidx.wear.protolayout.material3.text
import androidx.wear.protolayout.material3.textEdgeButton
import androidx.wear.protolayout.modifiers.LayoutModifier
import androidx.wear.protolayout.modifiers.clickable
import androidx.wear.protolayout.modifiers.contentDescription
import androidx.wear.protolayout.types.layoutString
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.RequestBuilders.ResourcesRequest
import androidx.wear.tiles.TileBuilders
import androidx.wear.tiles.TileService
import androidx.wear.tiles.tooling.preview.Preview
import androidx.wear.tiles.tooling.preview.TilePreviewData
import androidx.wear.tooling.preview.devices.WearDevices
import com.aprouxdev.vocalhome.R
import com.aprouxdev.vocalhome.presentation.MainActivity
import com.aprouxdev.vocalhome.recording.RecordingStateHolder
import com.aprouxdev.vocalhome.shortcut.Shortcuts
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/** Text only: no image resources, so the resources version never changes. */
private const val RESOURCES_VERSION = "0"

/**
 * Record/Stop tile. The button launches MainActivity with an explicit `start`/`stop` extra; the
 * activity starts the microphone foreground service once RESUMED. There is no freshness interval:
 * the tile is refreshed on demand through [Shortcuts.requestRefresh].
 */
class MainTileService : TileService() {
    override fun onTileRequest(requestParams: RequestBuilders.TileRequest): ListenableFuture<TileBuilders.Tile> =
        Futures.immediateFuture(
            tile(requestParams, this, active = RecordingStateHolder.state.value.isActive)
        )

    override fun onTileResourcesRequest(requestParams: ResourcesRequest): ListenableFuture<Resources> =
        Futures.immediateFuture(resources(requestParams))
}

private fun resources(requestParams: ResourcesRequest): Resources =
    Resources.Builder()
        .setVersion(RESOURCES_VERSION)
        .build()

private fun tile(
    requestParams: RequestBuilders.TileRequest,
    context: Context,
    active: Boolean,
): TileBuilders.Tile {
    val activity = ComponentName(context, MainActivity::class.java)
    val recordOrStop = ActionBuilders.launchAction(
        activity,
        mapOf<String, ActionBuilders.AndroidExtra>(
            Shortcuts.EXTRA_LAUNCH_ACTION to ActionBuilders.stringExtra(
                if (active) Shortcuts.LAUNCH_STOP else Shortcuts.LAUNCH_START
            )
        ),
    )

    return TileBuilders.Tile.Builder()
        .setResourcesVersion(RESOURCES_VERSION)
        .setTileTimeline(
            TimelineBuilders.Timeline.fromLayoutElement(
                materialScope(context, requestParams.deviceConfiguration) {
                    primaryLayout(
                        titleSlot = { text(context.getString(R.string.app_name).layoutString) },
                        mainSlot = {
                            text(
                                context.getString(
                                    if (active) R.string.tile_state_active else R.string.tile_state_idle
                                ).layoutString,
                                typography = Typography.BODY_MEDIUM,
                                maxLines = 3,
                            )
                        },
                        bottomSlot = {
                            textEdgeButton(
                                onClick = clickable(
                                    action = recordOrStop,
                                    id = if (active) "stop" else "record",
                                ),
                                modifier = LayoutModifier.contentDescription(
                                    context.getString(
                                        if (active) R.string.cd_stop_recording else R.string.cd_start_recording
                                    )
                                ),
                            ) {
                                text(
                                    context.getString(
                                        if (active) R.string.action_stop else R.string.action_record
                                    ).layoutString
                                )
                            }
                        },
                        onClick = clickable(action = ActionBuilders.launchAction(activity), id = "open"),
                    )
                }
            )
        )
        .build()
}

@Preview(device = WearDevices.SMALL_ROUND)
@Preview(device = WearDevices.LARGE_ROUND)
fun tilePreview(context: Context) = TilePreviewData(::resources) {
    tile(it, context, active = false)
}
