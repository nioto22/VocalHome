package com.aprouxdev.vocalhome.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.wear.ongoing.OngoingActivity
import androidx.wear.ongoing.Status
import com.aprouxdev.vocalhome.R
import com.aprouxdev.vocalhome.recording.RecordingCommands
import com.aprouxdev.vocalhome.recording.RecordingState
import com.aprouxdev.vocalhome.shortcut.Shortcuts

/** The foreground-service notification and its Wear OngoingActivity chip. */
class RecordingNotifications(context: Context) {
    private val context: Context = context.applicationContext

    fun ensureChannel() {
        val channel = NotificationChannelCompat
            .Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName(context.getString(R.string.notification_channel_name))
            .setDescription(context.getString(R.string.notification_channel_description))
            .setShowBadge(false)
            .build()
        NotificationManagerCompat.from(context).createNotificationChannel(channel)
    }

    fun build(state: RecordingState): Notification {
        // Platform PendingIntent.getActivity: PendingIntentCompat's result is @Nullable and would
        // not satisfy OngoingActivity.Builder.setTouchIntent(@NonNull).
        val openIntent = PendingIntent.getActivity(
            context,
            Shortcuts.REQUEST_NOTIFICATION_OPEN,
            Shortcuts.openAppIntent(context),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            context,
            Shortcuts.REQUEST_NOTIFICATION_STOP,
            RecordingCommands.intent(context, RecordingCommands.ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val statusText = context.getString(statusStringFor(state))

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(statusText)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_STOPWATCH)
            // Otherwise API 31+ may defer the FGS notification by up to 10 s.
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openIntent)
            .addAction(R.drawable.ic_stop, context.getString(R.string.action_stop), stopIntent)

        // Must be applied to the builder before builder.build().
        OngoingActivity.Builder(context, NOTIFICATION_ID, builder)
            .setStaticIcon(R.drawable.ic_mic)
            .setTouchIntent(openIntent)
            .setCategory(NotificationCompat.CATEGORY_STOPWATCH)
            .setStatus(statusFor(state, statusText))
            .build()
            .apply(context)

        return builder.build()
    }

    /**
     * Rebuilds and reposts the whole notification (OngoingActivity.update would only swap the
     * Status and leave the content text stale). Call on phase changes only, never per partial.
     */
    @SuppressLint("MissingPermission")
    fun update(state: RecordingState) {
        if (!state.isActive) return // finish() removes the notification right after
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        try {
            manager.notify(NOTIFICATION_ID, build(state))
        } catch (e: SecurityException) {
            // Notifications revoked between the check and the call: recording is unaffected.
        }
    }

    private fun statusFor(state: RecordingState, statusText: String): Status =
        if (state is RecordingState.Recording) {
            // StopwatchPart counts up from an elapsedRealtime() base, which startedAtElapsedMs is.
            Status.Builder()
                .addTemplate(context.getString(R.string.ongoing_status_recording))
                .addPart(STATUS_PART_TIME, Status.StopwatchPart(state.startedAtElapsedMs))
                .build()
        } else {
            Status.forPart(Status.TextPart(statusText))
        }

    private fun statusStringFor(state: RecordingState): Int = when (state) {
        RecordingState.Idle -> R.string.status_idle
        RecordingState.Preparing -> R.string.status_preparing
        is RecordingState.Connecting -> R.string.status_connecting
        is RecordingState.Recording -> R.string.status_recording
        is RecordingState.Finalizing -> R.string.status_finalizing
        is RecordingState.Completed -> R.string.status_completed
        is RecordingState.Failed -> R.string.status_failed
    }

    companion object {
        const val NOTIFICATION_ID = 1001
        const val CHANNEL_ID = "recording"
        private const val STATUS_PART_TIME = "time"
    }
}
