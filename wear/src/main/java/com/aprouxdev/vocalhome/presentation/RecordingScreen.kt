package com.aprouxdev.vocalhome.presentation

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnScope
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.AlertDialog
import androidx.wear.compose.material3.AlertDialogDefaults
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonDefaults
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.OutlinedButton
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.SwipeToDismissBox
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import androidx.wear.compose.ui.tooling.preview.WearPreviewDevices
import com.aprouxdev.vocalhome.R
import com.aprouxdev.vocalhome.presentation.theme.VocalHomeTheme
import com.aprouxdev.vocalhome.recording.RecordingError
import com.aprouxdev.vocalhome.recording.RecordingState
import com.aprouxdev.vocalhome.recording.RecordingStateHolder
import com.aprouxdev.vocalhome.settings.SettingsProblem
import kotlinx.coroutines.delay

private const val ELAPSED_TICK_MS = 500L

/** A20: how long the Finalizing Cancel edge button stays disabled after replacing Stop. */
private const val FINALIZING_CANCEL_ARM_DELAY_MS = 1_000L

/**
 * Root of the UI. Settings live inside the activity, behind a [SwipeToDismissBox], so the app needs
 * a single activity and no navigation dependency.
 */
@Composable
fun VocalHomeApp(
    onRecord: () -> Unit,
    onStop: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
    onOpenAppSettings: () -> Unit,
) {
    VocalHomeTheme {
        AppScaffold {
            val state by RecordingStateHolder.state.collectAsStateWithLifecycle()
            var showSettings by rememberSaveable { mutableStateOf(false) }

            // Hoisted above the settings switch so that opening/closing settings never replays it.
            TransitionHaptics(state)

            // A Tile/Complication start while settings are open must surface the recording UI, and
            // so must a start that fails without ever going active (permission denied, or a
            // Preparing -> Failed conflated into one frame): the failure dialog only exists there.
            // A Failed can only appear while settings are open through a new start, because the
            // dialog's own "Settings" action acknowledges the failure before opening them.
            val surfaceRecording = state.isActive || state is RecordingState.Failed
            LaunchedEffect(surfaceRecording) {
                if (surfaceRecording) showSettings = false
            }

            if (showSettings) {
                BackHandler { showSettings = false }
                SwipeToDismissBox(onDismissed = { showSettings = false }) { isBackground ->
                    if (isBackground) {
                        RecordingScreen(
                            state = state,
                            onRecord = {},
                            onStop = {},
                            onCancel = {},
                            onDismiss = {},
                            onOpenAppSettings = {},
                            onOpenSettings = {},
                            interactive = false,
                        )
                    } else {
                        SettingsScreen(onDone = { showSettings = false })
                    }
                }
            } else {
                RecordingScreen(
                    state = state,
                    onRecord = onRecord,
                    onStop = onStop,
                    onCancel = onCancel,
                    onDismiss = onDismiss,
                    onOpenAppSettings = onOpenAppSettings,
                    onOpenSettings = { showSettings = true },
                )
            }
        }
    }
}

/**
 * @param interactive false when rendered as the swipe-to-dismiss background of the settings
 *   screen: the error dialog (a separate window) must not be shown there.
 */
@Composable
fun RecordingScreen(
    state: RecordingState,
    onRecord: () -> Unit,
    onStop: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onOpenSettings: () -> Unit,
    interactive: Boolean = true,
) {
    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()
    // Ticked locally from the session's start time; never pushed through the StateFlow.
    val elapsedMs: State<Long>? =
        if (state is RecordingState.Recording) elapsedMsState(state.startedAtElapsedMs) else null

    // While a session is active, keep the last item right above the edge button: the scaffold sizes
    // Stop/Cancel from the space below the last item, so a growing partial transcript (or simply a
    // small screen) would otherwise shrink the primary control to nothing. It also keeps the newest
    // words on screen. Re-applied on every phase or partial-text change. Any other state starts
    // from the top again (a transcript must be read from its beginning).
    val lastActiveIndex = lastActiveItemIndex(state)
    LaunchedEffect(state) {
        if (lastActiveIndex == null) {
            listState.scrollToItem(0)
        } else {
            listState.scrollToItem(lastActiveIndex)
            // scrollToItem only centres the item, which on a small screen still leaves it low enough
            // to squeeze the edge button. Scrolling one more screen forward stops at the end of the
            // column, i.e. with the last item pinned right above the button (full height).
            listState.scrollBy(listState.layoutInfo.viewportSize.height.toFloat())
        }
    }

    // The Finalizing Cancel edge button takes the exact slot of the Stop button the user just
    // pressed: arm it only after a short delay, so a double tap on Stop cannot discard the result.
    val finalizingSessionId = (state as? RecordingState.Finalizing)?.sessionId
    var finalizingCancelArmed by remember(finalizingSessionId) { mutableStateOf(false) }
    LaunchedEffect(finalizingSessionId) {
        if (finalizingSessionId != null) {
            delay(FINALIZING_CANCEL_ARM_DELAY_MS)
            finalizingCancelArmed = true
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        if (state is RecordingState.Recording && elapsedMs != null) {
            val maxDurationMs = state.maxDurationMs
            CircularProgressIndicator(
                progress = {
                    if (maxDurationMs <= 0L) {
                        0f
                    } else {
                        (elapsedMs.value.toFloat() / maxDurationMs).coerceIn(0f, 1f)
                    }
                },
                modifier = Modifier.fillMaxSize().padding(2.dp),
            )
        }

        ScreenScaffold(
            scrollState = listState,
            edgeButton = {
                RecordingEdgeButton(
                    state = state,
                    onRecord = onRecord,
                    onStop = onStop,
                    onCancel = onCancel,
                    finalizingCancelArmed = finalizingCancelArmed,
                )
            },
        ) { contentPadding ->
            TransformingLazyColumn(state = listState, contentPadding = contentPadding) {
                when (state) {
                    RecordingState.Idle,
                    is RecordingState.Failed -> idleItems(transformationSpec, onOpenSettings)

                    RecordingState.Preparing -> {
                        statusHeader(R.string.status_preparing, transformationSpec)
                        progressItem()
                        cancelButtonItem(transformationSpec, onCancel)
                    }

                    is RecordingState.Connecting -> {
                        statusHeader(R.string.status_connecting, transformationSpec)
                        // Audio is already buffered while connecting, so the user may talk now.
                        item { CenteredText(stringResource(R.string.status_speak_now)) }
                        progressItem()
                        cancelButtonItem(transformationSpec, onCancel)
                    }

                    is RecordingState.Recording -> {
                        statusHeader(R.string.status_recording, transformationSpec)
                        item {
                            val totalSeconds = ((elapsedMs?.value ?: 0L) / 1000L).coerceAtLeast(0L)
                            Text(
                                text = stringResource(
                                    R.string.elapsed_format,
                                    totalSeconds / 60L,
                                    totalSeconds % 60L,
                                ),
                                modifier = Modifier.fillMaxWidth(),
                                textAlign = TextAlign.Center,
                                style = MaterialTheme.typography.numeralSmall,
                            )
                        }
                        if (state.partialText.isNotBlank()) {
                            item { CenteredText(state.partialText) }
                        }
                        cancelButtonItem(transformationSpec, onCancel)
                    }

                    is RecordingState.Finalizing -> {
                        statusHeader(R.string.status_finalizing, transformationSpec)
                        if (state.partialText.isNotBlank()) {
                            item { CenteredText(state.partialText, dimmed = true) }
                        }
                        progressItem()
                    }

                    is RecordingState.Completed ->
                        completedItems(state.transcript, transformationSpec, onDismiss, onOpenSettings)
                }
            }
        }
    }

    if (interactive) {
        FailureDialog(
            state = state,
            onRecord = onRecord,
            onDismiss = onDismiss,
            onOpenAppSettings = onOpenAppSettings,
            onOpenSettings = onOpenSettings,
        )
    }
}

@Composable
private fun RecordingEdgeButton(
    state: RecordingState,
    onRecord: () -> Unit,
    onStop: () -> Unit,
    onCancel: () -> Unit,
    finalizingCancelArmed: Boolean,
) {
    when (state) {
        // Failed renders the idle body underneath its dialog.
        RecordingState.Idle,
        is RecordingState.Completed,
        is RecordingState.Failed -> {
            val description = stringResource(R.string.cd_start_recording)
            EdgeButton(
                onClick = onRecord,
                modifier = Modifier.semantics { contentDescription = description },
                buttonSize = EdgeButtonSize.Large,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_mic),
                    contentDescription = null,
                    modifier = Modifier.size(EdgeButtonDefaults.LargeIconSize),
                )
                Text(stringResource(R.string.action_record))
            }
        }

        RecordingState.Preparing,
        is RecordingState.Connecting,
        is RecordingState.Recording -> {
            val description = stringResource(R.string.cd_stop_recording)
            val colors = if (state is RecordingState.Recording) {
                ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                    iconColor = MaterialTheme.colorScheme.onError,
                )
            } else {
                ButtonDefaults.buttonColors()
            }
            EdgeButton(
                onClick = onStop,
                modifier = Modifier.semantics { contentDescription = description },
                buttonSize = EdgeButtonSize.Medium,
                // Preparing: the service has not opened the microphone yet, nothing to stop.
                enabled = state !is RecordingState.Preparing,
                colors = colors,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_stop),
                    contentDescription = null,
                    modifier = Modifier.size(EdgeButtonDefaults.MediumIconSize),
                )
                Text(stringResource(R.string.action_stop))
            }
        }

        is RecordingState.Finalizing -> {
            val description = stringResource(R.string.cd_cancel_recording)
            EdgeButton(
                onClick = onCancel,
                modifier = Modifier.semantics { contentDescription = description },
                buttonSize = EdgeButtonSize.Medium,
                enabled = finalizingCancelArmed,
            ) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    }
}

/**
 * Index of the last list item emitted for an active [state] in [RecordingScreen], or null for the
 * other states. MUST match the `when` that builds the list (an off-by-one only scrolls to a
 * neighbour: the column clamps the index).
 */
private fun lastActiveItemIndex(state: RecordingState): Int? = when (state) {
    // header, progress, cancel
    RecordingState.Preparing -> 2
    // header, speak now, progress, cancel
    is RecordingState.Connecting -> 3
    // header, elapsed, [partial], cancel
    is RecordingState.Recording -> if (state.partialText.isNotBlank()) 3 else 2
    // header, [partial], progress
    is RecordingState.Finalizing -> if (state.partialText.isNotBlank()) 2 else 1
    RecordingState.Idle, is RecordingState.Completed, is RecordingState.Failed -> null
}

private fun TransformingLazyColumnScope.idleItems(
    spec: TransformationSpec,
    onOpenSettings: () -> Unit,
) {
    statusHeader(R.string.status_idle, spec)
    settingsButtonItem(spec, onOpenSettings)
}

private fun TransformingLazyColumnScope.completedItems(
    transcript: String,
    spec: TransformationSpec,
    onDismiss: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    statusHeader(R.string.status_completed, spec)
    item {
        // Read-only surface: Card and TitleCard both require an onClick.
        Card(
            onClick = {},
            modifier = Modifier.fillMaxWidth().transformedHeight(this, spec),
            transformation = SurfaceTransformation(spec),
        ) {
            if (transcript.isBlank()) {
                Text(
                    text = stringResource(R.string.transcript_empty),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            } else {
                Text(text = transcript, style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
    item {
        FilledTonalButton(
            onClick = onDismiss,
            modifier = Modifier.fillMaxWidth().transformedHeight(this, spec),
            transformation = SurfaceTransformation(spec),
            label = { Text(stringResource(R.string.action_dismiss)) },
        )
    }
    settingsButtonItem(spec, onOpenSettings)
}

private fun TransformingLazyColumnScope.statusHeader(
    @StringRes textRes: Int,
    spec: TransformationSpec,
) {
    item {
        ListHeader(
            modifier = Modifier.fillMaxWidth().transformedHeight(this, spec),
            transformation = SurfaceTransformation(spec),
        ) {
            Text(text = stringResource(textRes), textAlign = TextAlign.Center)
        }
    }
}

private fun TransformingLazyColumnScope.progressItem() {
    item {
        Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(modifier = Modifier.size(36.dp))
        }
    }
}

private fun TransformingLazyColumnScope.cancelButtonItem(
    spec: TransformationSpec,
    onCancel: () -> Unit,
) {
    item {
        val description = stringResource(R.string.cd_cancel_recording)
        OutlinedButton(
            onClick = onCancel,
            modifier = Modifier
                .fillMaxWidth()
                .transformedHeight(this, spec)
                .semantics { contentDescription = description },
            transformation = SurfaceTransformation(spec),
            label = { Text(stringResource(R.string.action_cancel)) },
        )
    }
}

private fun TransformingLazyColumnScope.settingsButtonItem(
    spec: TransformationSpec,
    onOpenSettings: () -> Unit,
) {
    item {
        FilledTonalButton(
            onClick = onOpenSettings,
            modifier = Modifier.fillMaxWidth().transformedHeight(this, spec),
            transformation = SurfaceTransformation(spec),
            label = { Text(stringResource(R.string.action_settings)) },
        )
    }
}

@Composable
private fun CenteredText(text: String, dimmed: Boolean = false) {
    Text(
        text = text,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        color = if (dimmed) MaterialTheme.colorScheme.onSurfaceVariant else Color.Unspecified,
        textAlign = TextAlign.Center,
        style = MaterialTheme.typography.bodyMedium,
    )
}

@Composable
private fun elapsedMsState(startedAtElapsedMs: Long): State<Long> =
    produceState(
        initialValue = SystemClock.elapsedRealtime() - startedAtElapsedMs,
        key1 = startedAtElapsedMs,
    ) {
        while (true) {
            value = SystemClock.elapsedRealtime() - startedAtElapsedMs
            delay(ELAPSED_TICK_MS)
        }
    }

/** Keeps the last failure so the dialog's exit animation still has content to show. */
private class LastFailure {
    var value: RecordingState.Failed? = null
}

@Composable
private fun FailureDialog(
    state: RecordingState,
    onRecord: () -> Unit,
    onDismiss: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val failed = state as? RecordingState.Failed
    val lastFailure = remember { LastFailure() }
    if (failed != null) lastFailure.value = failed
    val shown = lastFailure.value ?: return

    val primaryAction = shown.error.primaryAction()
    val detail = shown.error.technicalDetail()

    AlertDialog(
        visible = failed != null,
        onDismissRequest = onDismiss,
        edgeButton = {
            AlertDialogDefaults.EdgeButton(
                onClick = {
                    // Clear the result first, otherwise the dialog would reappear on return.
                    onDismiss()
                    when (primaryAction) {
                        FailureAction.OPEN_SETTINGS -> onOpenSettings()
                        FailureAction.OPEN_APP_SETTINGS -> onOpenAppSettings()
                        FailureAction.RETRY -> onRecord()
                    }
                },
            ) {
                Text(text = stringResource(primaryAction.label), textAlign = TextAlign.Center)
            }
        },
        title = { Text(stringResource(R.string.status_failed)) },
        icon = { Icon(painter = painterResource(R.drawable.ic_stop), contentDescription = null) },
        text = { Text(recordingErrorText(shown.error)) },
        content = {
            if (detail != null) {
                item { CenteredText(detail, dimmed = true) }
            }
            if (shown.partialText.isNotBlank()) {
                item { CenteredText(shown.partialText, dimmed = true) }
            }
            item {
                FilledTonalButton(
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.action_dismiss)) },
                )
            }
        },
    )
}

/** Vibrates on entering Recording/Completed (confirm) and Failed (reject), never on first display. */
@Composable
private fun TransitionHaptics(state: RecordingState) {
    val haptics = LocalHapticFeedback.current
    val phase = phaseKey(state)
    var lastPhase by rememberSaveable { mutableStateOf(phase) }
    LaunchedEffect(phase) {
        if (phase == lastPhase) return@LaunchedEffect
        lastPhase = phase
        when (state) {
            is RecordingState.Recording,
            is RecordingState.Completed -> haptics.performHapticFeedback(HapticFeedbackType.Confirm)

            is RecordingState.Failed -> haptics.performHapticFeedback(HapticFeedbackType.Reject)
            else -> Unit
        }
    }
}

/** Changes on every phase or session change, but not on a partial-text update. */
private fun phaseKey(state: RecordingState): String = when (state) {
    RecordingState.Idle -> "idle"
    RecordingState.Preparing -> "preparing"
    is RecordingState.Connecting -> "connecting:${state.sessionId}"
    is RecordingState.Recording -> "recording:${state.sessionId}"
    is RecordingState.Finalizing -> "finalizing:${state.sessionId}"
    is RecordingState.Completed -> "completed:${state.sessionId}"
    // Retry can go Failed -> Preparing -> Failed within one frame; the error tells them apart.
    // Never embed the error's text: this key is saved with the activity state, and server or
    // transport strings must not reach that Bundle (TransactionTooLargeException on onStop).
    is RecordingState.Failed -> "failed:${state.error::class.simpleName}:${state.error.hashCode()}"
}

private enum class FailureAction(@get:StringRes val label: Int) {
    OPEN_SETTINGS(R.string.action_settings),
    OPEN_APP_SETTINGS(R.string.action_open_app_settings),
    RETRY(R.string.action_retry),
}

private fun RecordingError.primaryAction(): FailureAction = when (this) {
    RecordingError.Unauthorized,
    is RecordingError.InvalidSettings,
    is RecordingError.ConnectionFailed -> FailureAction.OPEN_SETTINGS

    RecordingError.PermissionDenied -> FailureAction.OPEN_APP_SETTINGS

    RecordingError.MicrophoneUnavailable,
    RecordingError.ForegroundNotAllowed,
    RecordingError.ReadyTimeout,
    is RecordingError.Server,
    RecordingError.NetworkTooSlow,
    RecordingError.StopTimeout,
    is RecordingError.ConnectionLost,
    is RecordingError.ProtocolViolation,
    RecordingError.Interrupted -> FailureAction.RETRY
}

/** Raw technical detail shown under the message; there is no localised string for it. */
private fun RecordingError.technicalDetail(): String? {
    val raw = when (this) {
        is RecordingError.ConnectionFailed -> detail
        is RecordingError.Server -> message
        is RecordingError.ProtocolViolation -> detail
        else -> null
    }
    return raw?.takeIf { it.isNotBlank() }
}

/** The single, exhaustive RecordingError -> string mapping. */
@StringRes
internal fun RecordingError.messageRes(): Int = when (this) {
    RecordingError.PermissionDenied -> R.string.error_permission_denied
    RecordingError.MicrophoneUnavailable -> R.string.error_microphone_unavailable
    RecordingError.ForegroundNotAllowed -> R.string.error_foreground_not_allowed
    // Same text as the settings screen shows for the same problem.
    is RecordingError.InvalidSettings -> problem.messageRes()
    RecordingError.Unauthorized -> R.string.error_unauthorized
    is RecordingError.ConnectionFailed -> R.string.error_connection_failed
    RecordingError.ReadyTimeout -> R.string.error_ready_timeout
    is RecordingError.Server -> R.string.error_server
    RecordingError.NetworkTooSlow -> R.string.error_network_too_slow
    RecordingError.StopTimeout -> R.string.error_stop_timeout
    is RecordingError.ConnectionLost -> R.string.error_connection_lost
    is RecordingError.ProtocolViolation -> R.string.error_protocol
    RecordingError.Interrupted -> R.string.error_interrupted
}

@StringRes
internal fun SettingsProblem.messageRes(): Int = when (this) {
    SettingsProblem.EMPTY_URL -> R.string.settings_error_url_empty
    SettingsProblem.INVALID_URL -> R.string.settings_error_url_invalid
    SettingsProblem.CLEARTEXT_NOT_ALLOWED -> R.string.settings_error_url_cleartext
    SettingsProblem.INVALID_TOKEN -> R.string.settings_error_token_invalid
    SettingsProblem.INVALID_LANGUAGE -> R.string.settings_error_language_invalid
}

@Composable
internal fun recordingErrorText(error: RecordingError): String =
    if (error is RecordingError.Server) {
        stringResource(error.messageRes(), error.code)
    } else {
        stringResource(error.messageRes())
    }

@WearPreviewDevices
@Composable
private fun IdlePreview() {
    VocalHomeTheme {
        AppScaffold {
            RecordingScreen(
                state = RecordingState.Idle,
                onRecord = {},
                onStop = {},
                onCancel = {},
                onDismiss = {},
                onOpenAppSettings = {},
                onOpenSettings = {},
            )
        }
    }
}

@WearPreviewDevices
@Composable
private fun RecordingPreview() {
    VocalHomeTheme {
        AppScaffold {
            RecordingScreen(
                state = RecordingState.Recording(
                    sessionId = "preview",
                    startedAtElapsedMs = SystemClock.elapsedRealtime() - 12_000L,
                    maxDurationMs = 60_000L,
                    partialText = "allume la lumière du",
                ),
                onRecord = {},
                onStop = {},
                onCancel = {},
                onDismiss = {},
                onOpenAppSettings = {},
                onOpenSettings = {},
            )
        }
    }
}
