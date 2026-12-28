package com.itachi.android

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognizerIntent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.itachi.android.system.PermissionHelper
import com.itachi.android.ui.CockpitScreen
import com.itachi.android.ui.DocWorkspaceScreen
import com.itachi.android.ui.ItachiTheme
import com.itachi.android.ui.PermissionsScreen
import com.itachi.android.ui.SettingsScreen
import com.itachi.android.voice.ItachiVoiceService

class MainActivity : ComponentActivity() {

    private val multiPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val app = application as ItachiApp
        app.kernel.refreshAll()
        val micOk = results[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (micOk) {
            app.kernel.showNotice("Permissions updated. Voice & app control ready!")
            if (app.kernel.settings.flag("voice.always_on", false)) {
                runCatching { ItachiVoiceService.start(this) }
            }
        } else {
            app.kernel.showNotice("Allow Microphone permission to use voice commands.")
        }
    }

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val app = application as ItachiApp
        app.kernel.refreshAll()
        if (granted) {
            app.kernel.startVoice()
        } else {
            app.kernel.showNotice("Microphone permission is needed to talk to ITACHI.")
        }
    }

    private val voiceDialogLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val app = application as ItachiApp
        if (res.resultCode == Activity.RESULT_OK && res.data != null) {
            val matches = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            val spoken = matches?.firstOrNull()?.trim().orEmpty()
            if (spoken.isNotEmpty()) {
                app.kernel.ask(spoken, via = "voice")
            } else {
                app.kernel.showNotice("Didn't catch any speech. Try again.")
            }
        }
    }

    private fun launchVoiceFallbackDialog(languageTag: String) {
        val app = application as ItachiApp
        val intent = app.kernel.voice.buildRecognizerIntent(languageTag)
        runCatching {
            voiceDialogLauncher.launch(intent)
        }.onFailure {
            app.kernel.showNotice("No speech recognition app found. Install Google app or type your command.")
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(ItachiVoiceService.EXTRA_WAKE_TRIGGERED, false)) {
            val app = application as ItachiApp
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                app.kernel.startVoice()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        (application as? ItachiApp)?.kernel?.refreshAll()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val kernel = (application as ItachiApp).kernel
        kernel.onVoiceDialogFallback = { langTag ->
            runOnUiThread { launchVoiceFallbackDialog(langTag) }
        }

        // Auto-request missing runtime permissions once on launch
        val missingRuntime = PermissionHelper.runtimePermissions().filter { perm ->
            ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED
        }
        if (missingRuntime.isNotEmpty()) {
            multiPermissionLauncher.launch(missingRuntime.toTypedArray())
        }

        // Restart Always-On service if user enabled it previously
        if (kernel.settings.flag("voice.always_on", false) &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        ) {
            runCatching { ItachiVoiceService.start(this) }
        }

        // Show Permissions Wizard automatically on first run if key permissions are missing
        val initialStatus = PermissionHelper.status(this)
        val firstSetupNeeded = !kernel.settings.flag("perms_wizard_seen", false) &&
            (!initialStatus.micGranted || !initialStatus.accessibilityEnabled)

        setContent {
            ItachiTheme {
                val state by kernel.state.collectAsState()
                var showSettings by remember { mutableStateOf(false) }
                var showPermissions by remember { mutableStateOf(firstSetupNeeded) }
                var showDocs by remember { mutableStateOf(false) }

                LaunchedEffect(state.openSettingsRequested) {
                    if (state.openSettingsRequested) {
                        showPermissions = false
                        showDocs = false
                        showSettings = true
                        kernel.consumeOpenSettings()
                    }
                }

                LaunchedEffect(state.openPermissionsRequested) {
                    if (state.openPermissionsRequested) {
                        showSettings = false
                        showDocs = false
                        showPermissions = true
                        kernel.consumeOpenPermissions()
                    }
                }

                LaunchedEffect(state.openDocsRequested) {
                    if (state.openDocsRequested) {
                        showSettings = false
                        showPermissions = false
                        showDocs = true
                        kernel.consumeOpenDocs()
                    }
                }

                when {
                    showDocs -> DocWorkspaceScreen(
                        kernel = kernel,
                        state = state,
                        onBack = {
                            showDocs = false
                            kernel.refreshAll()
                        }
                    )

                    showPermissions -> PermissionsScreen(
                        status = state.permissions,
                        deepFocus = state.deepFocus,
                        onRequestAllRuntime = {
                            multiPermissionLauncher.launch(PermissionHelper.runtimePermissions())
                        },
                        onContinue = {
                            kernel.settings.setFlag("perms_wizard_seen", true)
                            showPermissions = false
                            kernel.refreshAll()
                        }
                    )

                    showSettings -> SettingsScreen(
                        kernel = kernel,
                        state = state,
                        onOpenPermissions = {
                            showSettings = false
                            showPermissions = true
                        },
                        onBack = {
                            showSettings = false
                            kernel.refreshAll()
                        }
                    )

                    else -> CockpitScreen(
                        kernel = kernel,
                        state = state,
                        onRequestMic = {
                            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                                kernel.startVoice()
                            } else {
                                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            }
                        },
                        onToggleContinuous = {
                            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                                kernel.setContinuousMode(!state.continuousMode)
                            } else {
                                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            }
                        },
                        onOpenSettings = { showSettings = true },
                        onOpenPermissions = { showPermissions = true },
                        onOpenDocs = { showDocs = true }
                    )
                }
            }
        }
    }
}
