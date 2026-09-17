package com.aprouxdev.vocalhome.shortcut

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.wear.tiles.TileService
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceUpdateRequester
import com.aprouxdev.vocalhome.complication.MainComplicationService
import com.aprouxdev.vocalhome.presentation.MainActivity
import com.aprouxdev.vocalhome.tile.MainTileService

/**
 * Contract between the shortcut surfaces (Tile, Complication, notification) and MainActivity.
 *
 * A Tile or Complication NEVER starts the service itself: a microphone foreground service may only
 * be started while the app is visible, so every surface launches MainActivity, which checks the
 * permission and starts the service from onResume.
 *
 * The actions are explicit START/STOP rather than a toggle: Tile and Complication refreshes are
 * rate-limited by the system, so a label can be stale. With explicit actions a stale tap is a
 * harmless no-op that just opens the app; a toggle could stop a recording the user meant to start.
 */
object Shortcuts {
    const val EXTRA_LAUNCH_ACTION = "com.aprouxdev.vocalhome.extra.LAUNCH_ACTION"
    const val LAUNCH_START = "start"
    const val LAUNCH_STOP = "stop"

    /** Request codes: PendingIntent identity ignores extras, so each variant needs its own. */
    const val REQUEST_OPEN_APP = 100
    const val REQUEST_COMPLICATION_START = 101
    const val REQUEST_COMPLICATION_STOP = 102
    const val REQUEST_NOTIFICATION_OPEN = 201
    const val REQUEST_NOTIFICATION_STOP = 202

    fun openAppIntent(context: Context, launchAction: String? = null): Intent =
        Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .apply { if (launchAction != null) putExtra(EXTRA_LAUNCH_ACTION, launchAction) }

    /**
     * Returns the launch action carried by [intent], or null.
     *
     * Intents relaunched from the recents list carry FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY and are
     * ignored: without that guard, reopening from recents a task that a Tile tap had created would
     * replay `start` and begin a recording on its own.
     */
    fun launchAction(intent: Intent?): String? {
        if (intent == null) return null
        return launchAction(intent.flags, intent.getStringExtra(EXTRA_LAUNCH_ACTION))
    }

    /** Pure decision behind [launchAction] (JVM-unit-testable). */
    internal fun launchAction(intentFlags: Int, extra: String?): String? {
        if (intentFlags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return null
        return when (extra) {
            LAUNCH_START -> LAUNCH_START
            LAUNCH_STOP -> LAUNCH_STOP
            else -> null
        }
    }

    /** Strips the extra so a configuration change or a later onResume never replays the request. */
    fun consume(intent: Intent?) {
        intent?.removeExtra(EXTRA_LAUNCH_ACTION)
    }

    /** Call ONLY when RecordingState.isActive flips, never per partial: both surfaces are throttled. */
    fun requestRefresh(context: Context) {
        val app = context.applicationContext
        try {
            TileService.getUpdater(app).requestUpdate(MainTileService::class.java)
        } catch (e: RuntimeException) {
            // The tile may not be installed on any carousel; never let this break a session.
        }
        try {
            ComplicationDataSourceUpdateRequester
                .create(app, ComponentName(app, MainComplicationService::class.java))
                .requestUpdateAll()
        } catch (e: RuntimeException) {
            // Same for the complication.
        }
    }
}
