package com.example.foz

import android.app.WallpaperManager
import android.app.role.RoleManager
import android.appwidget.AppWidgetManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import com.example.foz.model.AppInfo
import com.example.foz.model.AppShortcut
import com.example.foz.receiver.PackageChangeReceiver
import com.example.foz.ui.LauncherUiState
import com.example.foz.ui.LauncherViewModel
import com.example.foz.ui.home.components.WidgetPickerDialog
import com.example.foz.ui.home.HomeScreen
import com.example.foz.ui.settings.SettingsActivity
import com.example.foz.ui.theme.FozTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val viewModel: LauncherViewModel by viewModels()
    private lateinit var packageChangeReceiver: PackageChangeReceiver
    private val packageReplacedReceiver = PackageChangeReceiver {
        // The process survives some update flows (e.g. Apply Changes); reload the app
        // list as soon as the system finishes replacing the package, and re-create the
        // widget host views so they pick up providers' fresh RemoteViews.
        viewModel.refreshApps()
        viewModel.onOwnPackageReplaced()
    }
    private val wallpaperChangedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_WALLPAPER_CHANGED) {
                viewModel.onWallpaperChanged()
            }
        }
    }
    private val setWallpaperLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { }
    private val launcherRoleRequestLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        viewModel.refreshLauncherRoleStatus()
    }
    private val vpnApprovalLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            viewModel.setAdBlockEnabled(true)
        } else {
            viewModel.setAdBlockEnabled(false)
        }
    }
    private val widgetBindLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        val widgetId = data?.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, -1) ?: -1
        
        if (result.resultCode == RESULT_OK) {
            if (widgetId != -1) {
                val info = AppWidgetManager.getInstance(this).getAppWidgetInfo(widgetId)
                if (info?.configure != null) {
                    startConfigureWidget(widgetId)
                }
                viewModel.addWidgetId(widgetId)
            }
        } else {
            if (widgetId != -1) {
                viewModel.deleteWidgetId(widgetId)
            }
        }
    }

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        if (permissions[android.Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            permissions[android.Manifest.permission.ACCESS_COARSE_LOCATION] == true
        ) {
            viewModel.refreshWeather()
        }
    }

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        viewModel.onMicPermissionResult(granted)
    }

    private val assistantPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        viewModel.onAssistantPermissionResult(permissions.values.all { it })
    }

    private val calendarPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        viewModel.onCalendarPermissionResult(granted)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        com.example.foz.manager.CrashGuard.install(this)
        enableEdgeToEdge()
        applyTransparentNavigationBar()
        packageChangeReceiver = PackageChangeReceiver {
            viewModel.refreshApps()
        }

        lifecycleScope.launch {
            if (viewModel.isWeatherEnabled()) {
                requestPermissionLauncher.launch(
                    arrayOf(
                        android.Manifest.permission.ACCESS_FINE_LOCATION,
                        android.Manifest.permission.ACCESS_COARSE_LOCATION
                    )
                )
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(
                packageReplacedReceiver,
                IntentFilter(Intent.ACTION_MY_PACKAGE_REPLACED),
                RECEIVER_NOT_EXPORTED
            )
        } else {
            registerReceiver(
                packageReplacedReceiver,
                IntentFilter(Intent.ACTION_MY_PACKAGE_REPLACED)
            )
        }

        setContent {
            val state by viewModel.uiState.collectAsState()
            
            androidx.compose.runtime.LaunchedEffect(state.vpnApprovalIntent) {
                state.vpnApprovalIntent?.let { intent ->
                    vpnApprovalLauncher.launch(intent)
                    viewModel.clearVpnApprovalIntent()
                }
            }

            androidx.compose.runtime.LaunchedEffect(state.assistantMicPermissionNeeded) {
                if (state.assistantMicPermissionNeeded) {
                    micPermissionLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
                    viewModel.clearAssistantMicPermissionNeeded()
                }
            }

            androidx.compose.runtime.LaunchedEffect(state.assistantPendingPermission) {
                val permission = state.assistantPendingPermission ?: return@LaunchedEffect
                val resolved =
                    com.example.foz.manager.AssistantManager.resolvePermissionName(permission)
                val toRequest = if (resolved == android.Manifest.permission.WRITE_CALENDAR &&
                    checkSelfPermission(android.Manifest.permission.READ_CALENDAR) !=
                    android.content.pm.PackageManager.PERMISSION_GRANTED
                ) {
                    arrayOf(
                        android.Manifest.permission.READ_CALENDAR,
                        android.Manifest.permission.WRITE_CALENDAR
                    )
                } else {
                    arrayOf(resolved)
                }
                assistantPermissionLauncher.launch(toRequest)
                viewModel.clearAssistantPendingPermission()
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
            FozTheme(
                darkTheme = darkTheme,
                dynamicColor = state.useDynamicColor && !state.monochromeMode,
                wallpaperChangeToken = state.wallpaperChangeToken,
                monochromeMode = state.monochromeMode
            ) {
                LauncherRoot(viewModel = viewModel, state = state)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        viewModel.refreshLauncherRoleStatus()
        registerReceiver(
            packageChangeReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addAction(Intent.ACTION_PACKAGE_CHANGED)
                addDataScheme("package")
            }
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(
                wallpaperChangedReceiver,
                IntentFilter(Intent.ACTION_WALLPAPER_CHANGED),
                RECEIVER_NOT_EXPORTED
            )
        } else {
            registerReceiver(
                wallpaperChangedReceiver,
                IntentFilter(Intent.ACTION_WALLPAPER_CHANGED)
            )
        }
        viewModel.startWidgetListening()
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshLauncherRoleStatus()
        viewModel.refreshAppsIfStale()
        viewModel.refreshUsageStats()
        viewModel.refreshCalendarEvents()
        viewModel.resetNavigationIfBlocked()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Transitions involving other apps' windows (e.g. widget tap actions) can
        // leave a contrast scrim over the transparent navigation bar on some OEMs
        if (hasFocus) applyTransparentNavigationBar()
    }

    private fun applyTransparentNavigationBar() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Any new intent to the launcher while it's running (like pressing Home) should reset state
        viewModel.resetNavigationIfBlocked()
    }

    override fun onStop() {
        unregisterReceiver(packageChangeReceiver)
        unregisterReceiver(wallpaperChangedReceiver)
        viewModel.stopWidgetListening()
        super.onStop()
    }

    override fun onDestroy() {
        unregisterReceiver(packageReplacedReceiver)
        super.onDestroy()
    }

    private var volumeDownLongPressHandled = false

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && event != null) {
            val state = viewModel.uiState.value
            val assistantReady = state.assistantEnabled &&
                (state.assistantModelStatus == "loaded" || state.assistantModelStatus == "selected")
            if (assistantReady && state.assistantVolumeButtonEnabled && event.repeatCount > 0) {
                if (!volumeDownLongPressHandled) {
                    volumeDownLongPressHandled = true
                    viewModel.onMicTapped()
                }
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && volumeDownLongPressHandled) {
            volumeDownLongPressHandled = false
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    @Composable
    private fun LauncherRoot(viewModel: LauncherViewModel, state: LauncherUiState) {
        val assistantMessages by viewModel.assistantMessages.collectAsState()

        val widgetViews by androidx.compose.runtime.remember(
            state.widgetIds,
            state.widgetRecreateToken
        ) {
            androidx.compose.runtime.mutableStateOf(viewModel.widgetHostViews())
        }

        LaunchedEffect(Unit) {
            viewModel.refreshApps()
        }

        HomeScreen(
            state = state,
            widgetViews = widgetViews,
            onLaunchApp = { app -> launchApp(app) },
            onLongPressApp = { app -> viewModel.onAppLongPress(app) },
            onSwipeUp = { viewModel.openSwipeUpPanel() },
            onSwipeDown = {
                viewModel.showNotificationShade()
            },
            onCloseDrawer = { viewModel.closeDrawer() },
            onCloseSwipeUpPanel = { viewModel.closeSwipeUpPanel() },
            onOpenDrawerAtLetter = { letter -> viewModel.openDrawerAtLetter(letter) },
            onRequestedSectionConsumed = { viewModel.clearRequestedSectionLetter() },
            onSearchChange = { viewModel.setSearchQuery(it) },
            onOpenAppInfo = { app -> 
                try {
                    startActivity(viewModel.appInfoIntent(app.packageName))
                } catch (e: Exception) {
                    Toast.makeText(this, "Unable to open app info", Toast.LENGTH_SHORT).show()
                }
            },
            onUninstallApp = { app -> 
                try {
                    startActivity(viewModel.uninstallIntent(app.packageName))
                } catch (e: Exception) {
                    Toast.makeText(this, "Unable to start uninstall", Toast.LENGTH_SHORT).show()
                }
            },
            onLaunchShortcut = { shortcut -> launchShortcut(shortcut) },
            onTogglePinned = { app -> viewModel.togglePinned(app) },
            onMovePinned = { app, direction -> viewModel.movePinned(app, direction) },
            onDismissAppActions = { viewModel.dismissAppActions() },
            onRenameApp = { app, newName -> viewModel.renameApp(app.packageName, newName) },
            onSetAppToRename = { app -> viewModel.setAppToRename(app) },
            onHideApp = { app, hide -> viewModel.hideApp(app.packageName, hide) },
            onSetCustomIcon = { app, iconName -> viewModel.setCustomIcon(app.packageName, iconName) },
            onSetAppToSelectIcon = { app -> viewModel.setAppToSelectIcon(app) },
            onRemoveWidget = { widgetId -> viewModel.removeWidgetId(widgetId) },
            onMoveWidget = { widgetId, direction -> viewModel.moveWidget(widgetId, direction) },
            onResizeWidget = { widgetId, height -> viewModel.resizeWidget(widgetId, height) },
            onSetWidgetDragResize = { widgetId, enabled -> viewModel.setWidgetDragResize(widgetId, enabled) },
            onConfigureWidget = { widgetId -> startConfigureWidget(widgetId) },
            onOpenWallpaperPicker = { openWallpaperPicker() },
            onRequestLauncherRole = { requestLauncherRole() },
            onDismissLauncherOnboarding = { viewModel.dismissLauncherOnboarding() },
            onToggleOnboardingFavorite = { app -> viewModel.toggleOnboardingFavorite(app.packageName) },
            onCompleteInitialOnboarding = { viewModel.completeInitialOnboarding() },
            onOpenSettings = { startActivity(Intent(this, SettingsActivity::class.java)) },
            onMediaPlayPause = { if (state.mediaState?.isPlaying == true) viewModel.mediaPause() else viewModel.mediaPlay() },
            onMediaNext = { viewModel.mediaNext() },
            onMediaPrevious = { viewModel.mediaPrevious() },
            onMediaDismiss = { viewModel.dismissMedia() },
            onToggleDebugNotifications = { viewModel.toggleDebugNotifications() },
            onShowAppNotifications = { pkg -> viewModel.showAppNotifications(pkg) },
            onDismissNotification = { key -> viewModel.dismissNotification(key) },
            onDismissAllNotifications = { pkg -> viewModel.dismissAllNotifications(pkg) },
            onTriggerNotificationAction = { action, replyText ->
                viewModel.triggerNotificationAction(action, replyText)
            },
            onTriggerNotificationContent = { notification -> 
                viewModel.triggerNotificationContent(notification)
                viewModel.showAppNotifications(null) // Close dialog on click
            },
            onMuteApp = { app, muted -> viewModel.muteApp(app.packageName, muted) },
            onOpenContact = { contact -> viewModel.openContact(contact) },
            onSearchWeb = { query -> viewModel.searchWeb(query) },
            onOpenUrl = { url -> viewModel.openUrl(url) },
            onDismissBreakReminder = { viewModel.dismissBreakReminder() },
            onClearError = { viewModel.clearError() },
            onOpenNotificationSettings = { viewModel.openNotificationListenerSettings() },
            onShowWeatherForecast = { viewModel.showWeatherForecast() },
            onDismissWeatherForecast = { viewModel.dismissWeatherForecast() },
            onMicTapped = { viewModel.onMicTapped() },
            assistantMessages = assistantMessages,
            onAssistantSend = { text -> viewModel.sendAssistantMessage(text) },
            onAssistantClear = { viewModel.clearAssistantConversation() },
            onAssistantDismiss = { viewModel.closeAssistantPanel() },
            onAssistantStartVoice = { viewModel.startAssistantListening() },
            onAssistantStopVoice = { viewModel.stopAssistantListening() },
            onAssistantStopGeneration = { viewModel.stopAssistantGeneration() },
            onAssistantConfirm = { accepted -> viewModel.confirmAssistantAction(accepted) },
            onShowAgenda = { viewModel.showAgenda() },
            onDismissAgenda = { viewModel.dismissAgenda() },
            onRequestCalendarPermission = {
                calendarPermissionLauncher.launch(android.Manifest.permission.READ_CALENDAR)
            },
            onOpenFolder = { folderId -> viewModel.openFolder(folderId) },
            onDismissFolder = { viewModel.dismissFolder() },
            onShowFolderActions = { folderId -> viewModel.showFolderActions(folderId) },
            onRenameFolder = { folderId, name -> viewModel.renameFolder(folderId, name) },
            onDeleteFolder = { folderId -> viewModel.deleteFolder(folderId) },
            onMoveFolder = { folderId, direction -> viewModel.moveFolder(folderId, direction) },
            onAddAppToFolder = { app, folderId -> viewModel.addAppToFolder(app, folderId) },
            onRemoveAppFromFolder = { app, folderId -> viewModel.removeAppFromFolder(app, folderId) },
            onCreateFolder = { name, app -> viewModel.createFolder(name, app) },
            onShowFolderPicker = { app -> viewModel.showFolderPicker(app) }
        )

        if (state.showWidgetPicker) {
            WidgetPickerDialog(
                widgets = state.availableWidgets,
                onWidgetSelected = { widgetInfo ->
                    viewModel.dismissWidgetPicker()
                    requestWidgetBind(widgetInfo.providerInfo)
                },
                onDismiss = { viewModel.dismissWidgetPicker() }
            )
        }
    }

    private fun launchApp(app: AppInfo) {
        val intent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            setClassName(app.packageName, app.className)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            startActivity(intent)
            viewModel.resetNavigationIfBlocked()
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Unable to launch ${app.name}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun launchShortcut(shortcut: AppShortcut) {
        viewModel.startShortcut(shortcut)
        viewModel.resetNavigationIfBlocked()
    }

    private fun startConfigureWidget(widgetId: Int) {
        try {
            // Use the system configuration intent
            val appWidgetManager = AppWidgetManager.getInstance(this)
            val info = appWidgetManager.getAppWidgetInfo(widgetId) ?: return
            val intent = Intent(AppWidgetManager.ACTION_APPWIDGET_CONFIGURE).apply {
                component = info.configure
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
            }
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "Unable to configure widget", Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestWidgetBind(info: android.appwidget.AppWidgetProviderInfo) {
        val widgetId = viewModel.allocateWidgetId()
        val bound = AppWidgetManager.getInstance(this).bindAppWidgetIdIfAllowed(widgetId, info.provider)
        if (bound) {
            if (info.configure != null) {
                startConfigureWidget(widgetId)
            }
            viewModel.addWidgetId(widgetId)
        } else {
            val intent = Intent(AppWidgetManager.ACTION_APPWIDGET_BIND).apply {
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, info.provider)
            }
            widgetBindLauncher.launch(intent)
        }
    }

    private fun openWallpaperPicker() {
        val intent = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
            Intent(Intent.ACTION_SET_WALLPAPER)
        } else {
            Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER)
        }
        try {
            setWallpaperLauncher.launch(intent)
        } catch (_: ActivityNotFoundException) {
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this, "Unable to open wallpaper settings", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun requestLauncherRole() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleManager = getSystemService(RoleManager::class.java)
            if (roleManager?.isRoleAvailable(RoleManager.ROLE_HOME) == true) {
                launcherRoleRequestLauncher.launch(roleManager.createRequestRoleIntent(RoleManager.ROLE_HOME))
                return
            }
        }
        openDefaultLauncherSettings()
    }

    private fun openDefaultLauncherSettings() {
        val intents = listOf(
            Intent(Settings.ACTION_HOME_SETTINGS),
            Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = "package:$packageName".toUri()
            }
        )
        val launched = intents.any { intent ->
            try {
                startActivity(intent)
                true
            } catch (_: ActivityNotFoundException) {
                false
            }
        }
        if (!launched) {
            Toast.makeText(this, "Unable to open launcher settings", Toast.LENGTH_SHORT).show()
        }
    }
}
