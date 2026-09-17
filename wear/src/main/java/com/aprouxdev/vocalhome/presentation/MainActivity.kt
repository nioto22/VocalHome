package com.aprouxdev.vocalhome.presentation

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.aprouxdev.vocalhome.recording.RecordingCommands
import com.aprouxdev.vocalhome.recording.RecordingError
import com.aprouxdev.vocalhome.recording.RecordingState
import com.aprouxdev.vocalhome.recording.RecordingStateHolder
import com.aprouxdev.vocalhome.shortcut.Shortcuts
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Single activity. It is also the only place the microphone foreground service is started from
 * (see [onResume]): Tile, Complication and notification all launch this activity instead.
 */
class MainActivity : ComponentActivity() {

    /** A Tile/Complication request (or a post-permission start) to run once RESUMED. */
    private var pendingLaunchAction: String? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result[Manifest.permission.RECORD_AUDIO] == true || RecordingCommands.hasMicPermission(this)) {
            // The FGS may only start while RESUMED. Results are normally delivered before onResume,
            // so the start is deferred to it; start straight away if we are somehow already resumed.
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                RecordingCommands.start(this)
            } else {
                pendingLaunchAction = Shortcuts.LAUNCH_START
            }
        } else if (!RecordingStateHolder.state.value.isActive) {
            RecordingStateHolder.update(RecordingState.Failed(RecordingError.PermissionDenied))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // The manifest theme is the splash theme; this swaps in postSplashScreenTheme.
        installSplashScreen()
        super.onCreate(savedInstanceState)

        // Cold start only: a recreated activity (rotation, process death) must never replay the
        // Tile/Complication request that originally created the task.
        if (savedInstanceState == null) {
            pendingLaunchAction = Shortcuts.launchAction(intent)
            Shortcuts.consume(intent)
        }

        // Repairs a Tile/Complication still offering "Stop" after a process death.
        if (!RecordingStateHolder.state.value.isActive) Shortcuts.requestRefresh(this)

        setContent {
            VocalHomeApp(
                onRecord = ::requestStart,
                onStop = { RecordingCommands.stop(this) },
                onCancel = { RecordingCommands.cancel(this) },
                onDismiss = { RecordingStateHolder.acknowledge() },
                onOpenAppSettings = ::openAppSettings,
            )
        }

        // Material3's KeepScreenOn is internal. Bounded by the session's maxDurationMs.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                RecordingStateHolder.state
                    .map { it.isActive }
                    .distinctUntilChanged()
                    .collect { active ->
                        if (active) {
                            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        } else {
                            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        }
                    }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingLaunchAction = Shortcuts.launchAction(intent)
        Shortcuts.consume(intent)
    }

    override fun onResume() {
        super.onResume()
        // The single place the FGS is started: the microphone while-in-use rule requires the app
        // to be visible. Both commands are idempotent, so a stale Tile label is harmless.
        val action = pendingLaunchAction
        pendingLaunchAction = null
        when (action) {
            Shortcuts.LAUNCH_START -> requestStart()
            Shortcuts.LAUNCH_STOP -> RecordingCommands.stop(this)
        }
    }

    private fun requestStart() {
        if (RecordingStateHolder.state.value.isActive) return
        if (RecordingCommands.hasMicPermission(this)) {
            RecordingCommands.start(this)
            return
        }
        // POST_NOTIFICATIONS is opportunistic: its result never gates the recording.
        val notificationPermission: Array<String> =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                arrayOf(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                emptyArray()
            }
        permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO) + notificationPermission)
    }

    private fun openAppSettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null),
                )
            )
        } catch (e: ActivityNotFoundException) {
            // Some Wear OS builds ship no app-details screen; the dialog has already been dismissed.
        }
    }
}
