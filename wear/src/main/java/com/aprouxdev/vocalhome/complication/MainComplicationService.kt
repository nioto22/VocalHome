package com.aprouxdev.vocalhome.complication

import android.app.PendingIntent
import android.graphics.drawable.Icon
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.MonochromaticImage
import androidx.wear.watchface.complications.data.MonochromaticImageComplicationData
import androidx.wear.watchface.complications.data.NoDataComplicationData
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import androidx.wear.watchface.complications.datasource.SuspendingComplicationDataSourceService
import com.aprouxdev.vocalhome.R
import com.aprouxdev.vocalhome.recording.RecordingStateHolder
import com.aprouxdev.vocalhome.shortcut.Shortcuts

/**
 * Record/Stop shortcut for watch faces (SHORT_TEXT and icon-only slots).
 *
 * A tap never touches the service: it opens MainActivity with an explicit `start`/`stop` extra and
 * the activity starts the microphone foreground service once RESUMED. Refresh is push-only, driven
 * by [Shortcuts.requestRefresh] when a session becomes active or ends.
 */
class MainComplicationService : SuspendingComplicationDataSourceService() {

    /**
     * Must use the same type switch as [onComplicationRequest]: the framework rejects preview data
     * whose type differs from the requested one, which would break the complication picker.
     */
    override fun getPreviewData(type: ComplicationType): ComplicationData? =
        complicationData(type, active = false, tapAction = null)

    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData {
        val active = RecordingStateHolder.state.value.isActive
        val tapAction = PendingIntent.getActivity(
            this,
            // PendingIntent identity ignores extras, so each launch action needs its own code.
            if (active) Shortcuts.REQUEST_COMPLICATION_STOP else Shortcuts.REQUEST_COMPLICATION_START,
            Shortcuts.openAppIntent(
                this,
                if (active) Shortcuts.LAUNCH_STOP else Shortcuts.LAUNCH_START,
            ),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return complicationData(request.complicationType, active, tapAction)
            ?: NoDataComplicationData()
    }

    private fun complicationData(
        type: ComplicationType,
        active: Boolean,
        tapAction: PendingIntent?,
    ): ComplicationData? {
        val icon = MonochromaticImage.Builder(
            Icon.createWithResource(this, if (active) R.drawable.ic_stop else R.drawable.ic_mic)
        ).build()
        val contentDescription = PlainComplicationText.Builder(
            getString(if (active) R.string.cd_stop_recording else R.string.cd_start_recording)
        ).build()

        return when (type) {
            ComplicationType.SHORT_TEXT ->
                ShortTextComplicationData.Builder(
                    text = PlainComplicationText.Builder(
                        getString(
                            if (active) R.string.complication_text_stop else R.string.complication_text_record
                        )
                    ).build(),
                    contentDescription = contentDescription,
                )
                    .setMonochromaticImage(icon)
                    .setTapAction(tapAction)
                    .build()

            // The manifest spells this type `ICON` (tag name); the Kotlin enum constant is
            // MONOCHROMATIC_IMAGE. Both refer to the same complication type.
            ComplicationType.MONOCHROMATIC_IMAGE ->
                MonochromaticImageComplicationData.Builder(icon, contentDescription)
                    .setTapAction(tapAction)
                    .build()

            else -> null
        }
    }
}
