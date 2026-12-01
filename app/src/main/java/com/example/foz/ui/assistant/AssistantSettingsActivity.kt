package com.example.foz.ui.assistant

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import com.example.foz.ui.LauncherViewModel

class AssistantSettingsActivity : AppCompatActivity() {
    private val viewModel: LauncherViewModel by viewModels()

    private val vpnApprovalLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        viewModel.setAdBlockEnabled(result.resultCode == RESULT_OK)
    }

    private val assistantModelPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.setAssistantModel(uri)
        }
    }

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { viewModel.refreshAssistantPermissions() }

    private val calendarReadPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { viewModel.refreshAssistantPermissions() }

    private val calendarWritePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { viewModel.refreshAssistantPermissions() }

    private val contactsPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { viewModel.refreshAssistantPermissions() }

    override fun onResume() {
        super.onResume()
        viewModel.refreshAssistantPermissions()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        viewModel.refreshAssistantPermissions()
        setContent {
            val state by viewModel.uiState.collectAsState()
            val downloadState by viewModel.assistantDownload.collectAsState()
            val hfToken by viewModel.hfToken.collectAsState()
            val downloadedIds = remember(
                state.assistantModelFileName, downloadState
            ) { viewModel.assistantDownloadedModels() }

            androidx.compose.runtime.LaunchedEffect(state.vpnApprovalIntent) {
                state.vpnApprovalIntent?.let { intent ->
                    vpnApprovalLauncher.launch(intent)
                    viewModel.clearVpnApprovalIntent()
                }
            }

            androidx.compose.runtime.SideEffect {
                if (state.monochromeMode) {
                    window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.BLACK))
                    window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER)
                    window.setFormat(android.graphics.PixelFormat.OPAQUE)
                } else {
                    window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
                    window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER)
                    window.setFormat(android.graphics.PixelFormat.TRANSLUCENT)
                }
            }

            val darkTheme = state.monochromeMode || state.isDarkTheme(androidx.compose.foundation.isSystemInDarkTheme())
            com.example.foz.ui.theme.FozTheme(
                darkTheme = darkTheme,
                dynamicColor = state.useDynamicColor && !state.monochromeMode,
                monochromeMode = state.monochromeMode
            ) {
                androidx.compose.material3.Surface(
                    color = androidx.compose.material3.MaterialTheme.colorScheme.background
                ) {
                    AssistantSettingsScreen(
                        state = state,
                        onClose = { finish() },
                        onAssistantEnabledChanged = { viewModel.setAssistantEnabled(it) },
                        onAssistantSpeakChanged = { viewModel.setAssistantSpeakResponses(it) },
                        onAssistantVolumeButtonChanged = { viewModel.setAssistantVolumeButton(it) },
                        onAssistantMicButtonChanged = { viewModel.setAssistantMicButton(it) },
                        onAssistantBubbleChanged = { enabled ->
                            viewModel.setAssistantBubble(enabled)
                            if (enabled && !android.provider.Settings.canDrawOverlays(this)) {
                                try {
                                    startActivity(
                                        Intent(
                                            android.provider.Settings
                                                .ACTION_MANAGE_OVERLAY_PERMISSION,
                                            Uri.parse("package:$packageName")
                                        )
                                    )
                                } catch (_: Exception) {
                                }
                            }
                        },
                        onAssistantScreenContextChanged = { enabled ->
                            viewModel.setAssistantScreenContext(enabled)
                            if (enabled &&
                                !com.example.foz.service.FozAccessibilityService.isEnabled()
                            ) {
                                try {
                                    startActivity(
                                        Intent(
                                            android.provider.Settings
                                                .ACTION_ACCESSIBILITY_SETTINGS
                                        )
                                    )
                                } catch (_: Exception) {
                                }
                            }
                        },
                        onAssistantScreenControlChanged = { enabled ->
                            viewModel.setAssistantScreenControl(enabled)
                            if (enabled &&
                                !com.example.foz.service.FozAccessibilityService.isEnabled()
                            ) {
                                try {
                                    startActivity(
                                        Intent(
                                            android.provider.Settings
                                                .ACTION_ACCESSIBILITY_SETTINGS
                                        )
                                    )
                                } catch (_: Exception) {
                                }
                            }
                        },
                        onAssistantScreenOcrChanged = { viewModel.setAssistantScreenOcr(it) },
                        onOpenAccessibilitySettings = {
                            try {
                                startActivity(
                                    Intent(
                                        android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS
                                    )
                                )
                            } catch (_: Exception) {
                            }
                        },
                        onAssistantKeepLoadedChanged = { viewModel.setAssistantKeepLoaded(it) },
                        onAssistantMemoryChanged = { viewModel.setAssistantMemory(it) },
                        onTestModel = {
                            viewModel.testAssistantModel { result ->
                                android.widget.Toast.makeText(
                                    this@AssistantSettingsActivity,
                                    result,
                                    android.widget.Toast.LENGTH_LONG
                                ).show()
                            }
                        },
                        onAssistantRetryLoad = { viewModel.retryAssistantModelLoad() },
                        onOpenDiagnostics = {
                            try {
                                startActivity(
                                    Intent(this, com.example.foz.ui.diagnostics.DiagnosticsActivity::class.java)
                                )
                            } catch (_: Exception) {
                            }
                        },
                        onLoadMemoryFacts = { viewModel.assistantMemoryFacts() },
                        onDeleteMemoryFact = { subject, id ->
                            viewModel.deleteAssistantMemoryFact(subject, id)
                        },
                        onClearMemorySubject = { viewModel.clearAssistantMemorySubject(it) },
                        onForgetAllMemory = { viewModel.forgetAssistantMemory() },
                        onFreeMemory = { viewModel.freeAssistantMemory() },
                        onAssistantModelPick = {
                            try {
                                assistantModelPicker.launch(arrayOf("*/*"))
                            } catch (_: Exception) {
                            }
                        },
                        onAssistantModelDelete = { viewModel.deleteAssistantModel() },
                        onAssistantOpenDownloadPage = { viewModel.openAssistantDownloadPage() },
                        downloadState = downloadState,
                        hfToken = hfToken,
                        onHfTokenChanged = { viewModel.setHfToken(it) },
                        onDownloadModel = { viewModel.startAssistantModelDownload(it) },
                        onSelectDownloaded = { viewModel.selectAssistantModel(it) },
                        onCancelDownload = { viewModel.cancelAssistantModelDownload() },
                        downloadedIds = downloadedIds,
                        onMicPermissionClick = {
                            if (!state.micPermissionGranted) {
                                micPermissionLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
                            }
                        },
                        onCalendarReadClick = {
                            if (!state.calendarReadGranted) {
                                calendarReadPermissionLauncher.launch(android.Manifest.permission.READ_CALENDAR)
                            }
                        },
                        onCalendarWriteClick = {
                            if (!state.calendarWriteGranted) {
                                calendarWritePermissionLauncher.launch(android.Manifest.permission.WRITE_CALENDAR)
                            }
                        },
                        onContactsClick = {
                            if (!state.contactsReadGranted) {
                                contactsPermissionLauncher.launch(android.Manifest.permission.READ_CONTACTS)
                            }
                        },
                        assistantFreeRamBytes = viewModel.assistantRamInfo().first,
                        assistantTotalRamBytes = viewModel.assistantRamInfo().second
                    )
                }
            }
        }
    }
}
