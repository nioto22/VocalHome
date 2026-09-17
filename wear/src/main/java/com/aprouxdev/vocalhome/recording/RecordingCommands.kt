package com.aprouxdev.vocalhome.recording

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.aprouxdev.vocalhome.service.RecordingService

/** The only way UI and notification code drives RecordingService. */
object RecordingCommands {
    const val ACTION_START = "com.aprouxdev.vocalhome.action.START_RECORDING"
    const val ACTION_STOP = "com.aprouxdev.vocalhome.action.STOP_RECORDING"
    const val ACTION_CANCEL = "com.aprouxdev.vocalhome.action.CANCEL_RECORDING"

    fun hasMicPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun intent(context: Context, action: String): Intent =
        Intent(context, RecordingService::class.java).setAction(action)

    /**
     * MUST be called while an Activity of this app is RESUMED and after RECORD_AUDIO has been
     * granted: a microphone foreground service may only start while the app is visible
     * (while-in-use rule, API 30+; hard failure on API 34+).
     *
     * Uses startService, NOT startForegroundService: the service promotes itself with
     * startForeground once its own pre-checks pass, so a bail-out can never trigger the
     * "did not then call startForeground" crash.
     *
     * Returns false when the start was refused or a session is already active.
     */
    fun start(context: Context): Boolean {
        // The CAS comes FIRST and guards everything below it: a second trigger arriving in the
        // same frame loses and becomes a no-op, and no failure published here can ever clobber
        // the state of a session that is already running.
        if (!RecordingStateHolder.tryBeginPreparing()) return false
        if (!hasMicPermission(context)) {
            RecordingStateHolder.update(RecordingState.Failed(RecordingError.PermissionDenied))
            return false
        }
        return try {
            context.startService(intent(context, ACTION_START))
            true
        } catch (e: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException (API 31+) extends IllegalStateException.
            RecordingStateHolder.update(RecordingState.Failed(RecordingError.ForegroundNotAllowed))
            false
        } catch (e: SecurityException) {
            RecordingStateHolder.update(RecordingState.Failed(RecordingError.ForegroundNotAllowed))
            false
        }
    }

    /** Idempotent. No-op when nothing is active, so it never spawns an idle service. */
    fun stop(context: Context): Boolean = deliverIfActive(context, ACTION_STOP)

    /** Idempotent. No-op when nothing is active. */
    fun cancel(context: Context): Boolean = deliverIfActive(context, ACTION_CANCEL)

    private fun deliverIfActive(context: Context, action: String): Boolean {
        if (!RecordingStateHolder.state.value.isActive) return false
        return try {
            context.startService(intent(context, action)) != null
        } catch (e: IllegalStateException) {
            false
        } catch (e: SecurityException) {
            false
        }
    }
}
