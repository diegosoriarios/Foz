package com.example.foz.manager

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.LauncherApps
import android.content.res.Configuration
import android.net.Uri
import android.util.Log
import android.Manifest
import com.example.foz.R
import com.example.foz.ai.AssistantMessage
import com.example.foz.ai.LiteRtLmEngine
import com.example.foz.ai.LoadCrashPolicy
import com.example.foz.ai.LlmEngine
import com.example.foz.ai.MediaPipeLlmEngine
import com.example.foz.ai.ToolCall
import com.example.foz.ai.ToolGroup
import com.example.foz.ai.ToolRegistry
import com.example.foz.ai.ToolResult
import com.example.foz.ai.formatPrompt
import com.example.foz.ai.selectToolGroups
import com.example.foz.ai.stripStopTokens
import com.example.foz.data.AppRepository
import com.example.foz.data.CalendarRepository
import com.example.foz.data.ContactsRepository
import com.example.foz.data.NotesRepository
import com.example.foz.data.PrefsManager
import com.example.foz.data.ReminderRepository
import com.example.foz.data.WeatherRepository
import com.example.foz.memory.KeystoreMemoryCipher
import com.example.foz.memory.MemoryFact
import com.example.foz.memory.MemoryPrompts
import com.example.foz.memory.MemoryStore
import com.example.foz.model.ModelCatalog
import com.example.foz.model.ModelDownloader
import com.example.foz.model.ModelRuntime
import com.example.foz.model.ModelSpec
import com.example.foz.reminder.ReminderScheduler
import com.example.foz.ui.common.ErrorHub
import com.example.foz.voice.SpeechRecognizerManager
import com.example.foz.voice.TtsManager
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Owns the on-device assistant: model file lifecycle, engine loading and the
 * conversation state. Fully offline; no data leaves the device.
 */
class AssistantManager private constructor(private val appContext: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Swapped when the selected model needs the other runtime. */
    @Volatile
    private var engine: LlmEngine = MediaPipeLlmEngine()

    /** Spec of the active model (chat template, context size, runtime). */
    @Volatile
    private var activeSpec: ModelSpec = ModelCatalog.DEFAULT
    private val prefsManager = PrefsManager(appContext)
    private val voice = SpeechRecognizerManager(appContext)
    private val tts = TtsManager(appContext)
    private val notesRepository = NotesRepository(appContext)
    private val calendarRepository = CalendarRepository(appContext)
    private val contactsRepository = ContactsRepository(appContext)
    private val reminderRepository = ReminderRepository(appContext)
    private val reminderScheduler = ReminderScheduler(appContext)
    private val memoryStore = MemoryStore(
        File(appContext.filesDir, MEMORY_DIR),
        KeystoreMemoryCipher()
    )
    @Volatile
    private var memoryEnabled: Boolean = true
    private val weatherRepository = WeatherRepository()
    private val appRepository = AppRepository(
        packageManager = appContext.packageManager,
        launcherApps = appContext.getSystemService(LauncherApps::class.java)
    )
    private val toolRegistry = ToolRegistry(
        context = appContext,
        prefsManager = prefsManager,
        notesRepository = notesRepository,
        calendarRepository = calendarRepository,
        contactsRepository = contactsRepository,
        reminderRepository = reminderRepository,
        reminderScheduler = reminderScheduler,
        memoryStore = memoryStore,
        screenReader = {
            if (prefsManager.assistantScreenContextEnabledSync() ||
                prefsManager.assistantScreenControlEnabledSync()
            ) {
                withBusyMarker {
                    com.example.foz.service.FozAccessibilityService.snapshot()
                }
            } else {
                null
            }
        },
        screenReaderFresh = {
            if (prefsManager.assistantScreenContextEnabledSync() ||
                prefsManager.assistantScreenControlEnabledSync()
            ) {
                withBusyMarker {
                    com.example.foz.service.FozAccessibilityService.freshSnapshot()
                }
            } else {
                null
            }
        },
        screenAction = { action, arg ->
            if (prefsManager.assistantScreenControlEnabledSync()) {
                withBusyMarker {
                    com.example.foz.service.FozAccessibilityService.performAction(action, arg)
                }
            } else {
                null
            }
        },
        weatherProvider = {
            try {
                prefsManager.lastWeather.firstOrNull()?.let { json ->
                    weatherRepository.fromJson(json)
                }
            } catch (_: Throwable) {
                null
            }
        },
        findApp = { name -> findInstalledApp(name) },
        launchApp = { app -> launchInstalledApp(app.packageName, app.className, app.name) },
        onForegroundHandoff = { onForegroundHandoff() }
    )
    private val activityManager = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager

    /** Screen actions used by the current query (see SCREEN_TOOL_BUDGET). */
    private var screenToolCalls = 0

    @Volatile
    private var suspendedQuery: SuspendedQuery? = null

    @Volatile
    private var cancelRequested = false

    @Volatile
    private var keepLoaded = false

    private var idleUnloadJob: Job? = null

    @Volatile
    private var speakEnabled = true

    /**
     * Consecutive process deaths during model load. >= 1 blocks automatic
     * loads until an explicit retry from settings succeeds (crash-loop
     * breaker; see [LoadCrashPolicy]).
     */
    @Volatile
    private var loadCrashStreak = 0

    private val _state = MutableStateFlow(AssistantRuntimeState())
    val state: StateFlow<AssistantRuntimeState> = _state.asStateFlow()

    private val _messages = MutableStateFlow<List<AssistantMessage>>(emptyList())
    val messages: StateFlow<List<AssistantMessage>> = _messages.asStateFlow()

    private val componentCallbacks = object : ComponentCallbacks2 {
        override fun onTrimMemory(level: Int) {
            when {
                // Launcher UI hidden: release unless the user opted into residency.
                level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> unloadIfPossible(force = false)
                // System under real pressure (foreground low/critical) or background levels.
                level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> unloadIfPossible(force = true)
                level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> unloadIfPossible(force = false)
                level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> unloadIfPossible(force = true)
            }
        }

        override fun onConfigurationChanged(newConfig: Configuration) = Unit

        override fun onLowMemory() = unloadIfPossible(force = true)
    }

    init {
        // Diagnostics history: hydrate from prefs, persist new entries.
        ErrorHub.persistSink = { entries ->
            scope.launch {
                try {
                    prefsManager.setAssistantErrorLog(ErrorHub.toJson(entries))
                } catch (_: Throwable) {
                }
            }
        }
        scope.launch {
            try {
                ErrorHub.hydrate(ErrorHub.fromJson(prefsManager.assistantErrorLogSync()))
            } catch (_: Throwable) {
            }
        }
        scope.launch {
            voice.state.collect { vs ->
                _state.update {
                    it.copy(
                        isListening = vs.isListening,
                        partialText = vs.partialText,
                        voiceError = vs.error
                    )
                }
            }
        }
        scope.launch {
            // Route runtime errors (load failures, blocked loads, copy
            // errors) into the shared hub for banners + Diagnostics history.
            var lastError: String? = null
            _state.collect { runtime ->
                val message = runtime.error ?: return@collect
                if (message != lastError) {
                    lastError = message
                    ErrorHub.record(message)
                }
            }
        }
        scope.launch {
            prefsManager.assistantSpeakResponses.collect { enabled ->
                setSpeakEnabled(enabled)
            }
        }
        scope.launch {
            prefsManager.assistantScreenOcrEnabled.collect { enabled ->
                com.example.foz.service.FozAccessibilityService.ocrAllowed = enabled
            }
        }
        scope.launch {
            prefsManager.assistantKeepLoaded.collect { enabled ->
                keepLoaded = enabled
                if (enabled) {
                    cancelIdleUnload()
                } else {
                    onAssistantIdle()
                }
            }
        }
        scope.launch {
            prefsManager.assistantModelFileName.collect { fileName ->
                if (fileName == null) {
                    if (_state.value.status != AssistantRuntimeModelStatus.COPYING) {
                        _state.update { it.copy(status = AssistantRuntimeModelStatus.NONE, fileName = null, error = null) }
                    }
                } else {
                    _state.update {
                        val newStatus = when (it.status) {
                            AssistantRuntimeModelStatus.COPYING -> AssistantRuntimeModelStatus.SELECTED
                            AssistantRuntimeModelStatus.NONE -> AssistantRuntimeModelStatus.SELECTED
                            else -> it.status
                        }
                        it.copy(status = newStatus, fileName = fileName, error = null)
                    }
                }
            }
        }
        scope.launch {
            // Restore the last conversation once (survives process death).
            try {
                val json = prefsManager.assistantHistory.firstOrNull()
                if (!json.isNullOrBlank()) {
                    val restored = parseHistory(json)
                    if (restored.isNotEmpty()) _messages.value = restored
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Could not restore assistant history", t)
            }
        }
        scope.launch {
            // Crash-loop breaker: leftover "load started" or "generating"
            // markers mean the previous process died during an assistant
            // operation (native crash or system kill — invisible to
            // CrashGuard); bump and persist the streak so automatic loads
            // stay blocked until a manual retry succeeds.
            try {
                val pendingLoad = prefsManager.assistantLoadStartTimestampSync()
                val pendingBusy = prefsManager.assistantBusyStartTimestampSync()
                // A leftover marker after an Android system restart is not
                // a Foz death: consume the marker and keep the streak
                // untouched so the launcher does not block itself for an
                // OEM-level restart it did not cause.
                val systemRestarted = CrashGuard.consumeSystemRestart(appContext)
                val decision = LoadCrashPolicy.onProcessStart(
                    pendingStartTimestampMs =
                        if (systemRestarted) 0L else maxOf(pendingLoad, pendingBusy),
                    previousStreak = prefsManager.assistantLoadCrashStreakSync()
                )
                loadCrashStreak = decision.newStreak
                prefsManager.setAssistantLoadStartTimestamp(null)
                prefsManager.setAssistantBusyStartTimestamp(null)
                prefsManager.setAssistantLoadCrashStreak(decision.newStreak)
                if (decision.blockAutoLoad) {
                    Log.w(TAG, "Previous process died during assistant work; auto loads blocked")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Crash policy evaluation failed", t)
            }
        }
        scope.launch {
            _messages.collect { messages ->
                val keep = messages.filter { !it.isToolActivity }.takeLast(MAX_PERSISTED_MESSAGES)
                try {
                    prefsManager.setAssistantHistory(toHistoryJson(keep))
                } catch (_: Throwable) {
                }
            }
        }
        appContext.registerComponentCallbacks(componentCallbacks)
    }

    val modelDirectory: File
        get() = File(appContext.filesDir, MODEL_DIR).apply { mkdirs() }

    /** In-app HuggingFace download; completion marks the file as the active model. */
    val modelDownloader: ModelDownloader by lazy {
        ModelDownloader(scope, modelDirectory) { spec -> onModelDownloaded(spec) }
    }

    private fun onModelDownloaded(spec: ModelSpec) {
        scope.launch {
            activeSpec = spec
            prefsManager.setAssistantModelFileName(spec.fileName)
            prefsManager.setAssistantModelId(spec.id)
            _state.update {
                it.copy(
                    status = AssistantRuntimeModelStatus.SELECTED,
                    fileName = spec.fileName,
                    error = null
                )
            }
        }
    }

    /** Switches the active model to an already-downloaded [spec]. */
    fun selectModel(spec: ModelSpec) {
        scope.launch {
            engine.close()
            cancelRequested = false
            activeSpec = spec
            prefsManager.setAssistantModelFileName(spec.fileName)
            prefsManager.setAssistantModelId(spec.id)
            _state.update {
                it.copy(
                    status = AssistantRuntimeModelStatus.SELECTED,
                    fileName = spec.fileName,
                    error = null,
                    partialAnswer = null
                )
            }
            Log.i(TAG, "Active model switched to ${spec.id}")
        }
    }

    private fun cancelIdleUnload() {
        idleUnloadJob?.cancel()
        idleUnloadJob = null
    }

    /**
     * Arms the 3-minute idle sweep. No-op while the model should stay resident,
     * while a query is suspended waiting for permission/confirmation, or while busy.
     */
    fun onAssistantIdle() {
        val current = _state.value
        if (current.status != AssistantRuntimeModelStatus.LOADED) return
        if (current.thinking || current.isListening) return
        if (current.pendingPermission != null || current.pendingConfirmation != null) return
        if (suspendedQuery != null) return
        if (keepLoaded) return
        cancelIdleUnload()
        idleUnloadJob = scope.launch {
            delay(IDLE_UNLOAD_TIMEOUT_MS)
            unloadIfPossible(force = true)
        }
    }

    private fun unloadIfPossible(force: Boolean) {
        val current = _state.value
        if (current.status != AssistantRuntimeModelStatus.LOADED) return
        if (current.thinking || current.isListening) return
        if (!force && keepLoaded) return
        scope.launch {
            engine.close()
            cancelRequested = false
            _state.update {
                it.copy(
                    status = if (it.fileName != null) {
                        AssistantRuntimeModelStatus.SELECTED
                    } else {
                        AssistantRuntimeModelStatus.NONE
                    },
                    partialAnswer = null
                )
            }
            Log.i(TAG, "Model unloaded from memory")
        }
    }

    /** Manually releases model memory (settings action). */
    fun unloadModel() {
        cancelIdleUnload()
        unloadIfPossible(force = true)
    }

    fun modelFile(): File? {
        val fileName = _state.value.fileName ?: return null
        return File(modelDirectory, fileName).takeIf { it.exists() }
    }

    /** Model files present on disk (active or downloaded for later switch). */
    fun downloadedModelFileNames(): List<String> {
        return modelDirectory.listFiles()
            ?.map { it.name }
            ?.filterNot { it.endsWith(".part") }
            ?: emptyList()
    }

    fun deviceRamInfo(): Pair<Long, Long> {
        val info = ActivityManager.MemoryInfo()
        activityManager?.getMemoryInfo(info)
        return info.availMem to info.totalMem
    }

    /**
     * Copies the picked .task file into internal storage, then marks it as the
     * active model. Safe to call repeatedly; the newest pick wins.
     */
    fun selectModelFromUri(uri: Uri) {
        scope.launch {
            _state.update { it.copy(status = AssistantRuntimeModelStatus.COPYING, error = null) }
            try {
                val fileName = withContext(Dispatchers.IO) { copyModelToInternalStorage(uri) }
                val spec = ModelCatalog.forFile(fileName)
                activeSpec = spec
                prefsManager.setAssistantModelFileName(fileName)
                prefsManager.setAssistantModelId(spec.id)
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to copy model file", t)
                _state.update {
                    it.copy(
                        status = if (it.fileName != null) AssistantRuntimeModelStatus.SELECTED else AssistantRuntimeModelStatus.ERROR,
                        error = t.message ?: "Copy failed"
                    )
                }
            }
        }
    }

    private fun copyModelToInternalStorage(uri: Uri): String {
        val fileName = sanitizeFileName(queryDisplayName(uri) ?: DEFAULT_MODEL_FILE_NAME)
        val target = File(modelDirectory, fileName)
        val temp = File(modelDirectory, "$fileName.part")
        appContext.contentResolver.openInputStream(uri)?.use { input ->
            temp.outputStream().use { output ->
                input.copyTo(output, bufferSize = DEFAULT_BUFFER_SIZE * 16)
            }
        } ?: throw IllegalStateException("Cannot open selected file")
        if (temp.length() < MIN_MODEL_BYTES) {
            temp.delete()
            throw IllegalStateException("Selected file is too small to be a model")
        }
        if (target.exists()) target.delete()
        if (!temp.renameTo(target)) {
            throw IllegalStateException("Could not finalize model file")
        }
        // Remove other model files so only the active one occupies storage.
        modelDirectory.listFiles()?.forEach { file ->
            if (file != target) file.delete()
        }
        return fileName
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            appContext.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val index = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun sanitizeFileName(name: String): String {
        val cleaned = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return if (cleaned.endsWith(".task") || cleaned.endsWith(".litertlm")) cleaned
        else "$cleaned.task"
    }

    /** Returns the engine matching [spec]'s runtime, swapping out the other one. */
    private fun ensureEngineFor(spec: ModelSpec): LlmEngine {
        val wantedClass = when (spec.runtime) {
            ModelRuntime.LITERT_LM -> LiteRtLmEngine::class
            ModelRuntime.MEDIAPIPE_TASK -> MediaPipeLlmEngine::class
        }
        val current = engine
        if (current::class == wantedClass) return current
        current.close()
        val fresh = when (spec.runtime) {
            ModelRuntime.LITERT_LM -> LiteRtLmEngine()
            ModelRuntime.MEDIAPIPE_TASK -> MediaPipeLlmEngine()
        }
        engine = fresh
        return fresh
    }

    fun deleteModel() {
        engine.close()
        modelDownloader.cancel()
        suspendedQuery = null
        cancelIdleUnload()
        activeSpec = ModelCatalog.DEFAULT
        scope.launch {
            prefsManager.setAssistantModelFileName(null)
            _state.update {
                it.copy(
                    status = AssistantRuntimeModelStatus.NONE,
                    fileName = null,
                    error = null,
                    pendingPermission = null,
                    pendingConfirmation = null,
                    partialAnswer = null
                )
            }
            withContext(Dispatchers.IO) {
                modelDirectory.listFiles()?.forEach { it.delete() }
            }
            _messages.value = emptyList()
        }
    }

    /**
     * Loads the selected model. [auto] marks the passive paths (bubble tap,
     * panel open, mic button, keep-loaded warm-up); when the crash-loop
     * breaker or crash safe mode is active those are refused with a friendly
     * error, and only an explicit retry (auto=false from settings) loads.
     */
    fun ensureModelLoaded(
        onError: (String) -> Unit = {},
        onReady: () -> Unit = {},
        auto: Boolean = true
    ) {
        val current = _state.value
        if (current.status == AssistantRuntimeModelStatus.LOADED) {
            cancelIdleUnload()
            scope.launch { withContext(Dispatchers.Main) { onReady() } }
            return
        }
        if (current.status == AssistantRuntimeModelStatus.LOADING ||
            current.status == AssistantRuntimeModelStatus.COPYING
        ) {
            return
        }
        val file = modelFile()
        if (file == null) {
            onError(appContext.getString(R.string.assistant_error_no_model))
            return
        }
        val safeMode = try {
            CrashGuard.consumeStartupState(appContext) == CrashGuard.Recovery.SAFE_MODE
        } catch (_: Throwable) {
            false
        }
        val effectiveAuto = auto && !safeMode
        if (LoadCrashPolicy.decideLoad(loadCrashStreak, effectiveAuto) ==
            LoadCrashPolicy.LoadDecision.BLOCKED_BY_CRASH_STREAK
        ) {
            Log.w(
                TAG,
                "Load refused (auto=$auto, safeMode=$safeMode, streak=$loadCrashStreak)"
            )
            val message = appContext.getString(R.string.assistant_error_load_blocked)
            _state.update {
                it.copy(status = AssistantRuntimeModelStatus.ERROR, error = message)
            }
            onError(message)
            return
        }
        cancelIdleUnload()
        // Native-crash guard: the engine maps the model file into memory;
        // loading under memory pressure (e.g. while a heavy app holds the
        // foreground) killed the process deterministically. Refuse early.
        val memory = ActivityManager.MemoryInfo()
        activityManager?.getMemoryInfo(memory)
        val required = file.length() + LOAD_MEMORY_HEADROOM_BYTES
        if (memory.lowMemory || memory.availMem < required) {
            Log.w(
                TAG,
                "Load refused: availMem=${memory.availMem / (1024 * 1024)}MB, " +
                    "needs~${required / (1024 * 1024)}MB"
            )
            val message = appContext.getString(R.string.assistant_error_low_memory)
            _state.update {
                it.copy(status = AssistantRuntimeModelStatus.ERROR, error = message)
            }
            onError(message)
            return
        }
        scope.launch {
            _state.update { it.copy(status = AssistantRuntimeModelStatus.LOADING, error = null) }
            try {
                prefsManager.setAssistantLoadStartTimestamp(System.currentTimeMillis())
                val spec = ModelCatalog.forFile(file.name)
                activeSpec = spec
                val activeEngine = ensureEngineFor(spec)
                Log.i(TAG, "Loading model ${file.name} with maxTokens=${spec.maxTokens}")
                // Breadcrumb: survives a native death during load so the
                // Diagnostics log shows which phase was in flight.
                ErrorHub.record("model load started (${file.name})")
                activeEngine.load(appContext, file, spec.maxTokens)
                prefsManager.setAssistantLoadStartTimestamp(null)
                if (!effectiveAuto) {
                    // Explicit user action succeeded: the model is trusted again.
                    loadCrashStreak = 0
                    prefsManager.setAssistantLoadCrashStreak(0)
                }
                _state.update { it.copy(status = AssistantRuntimeModelStatus.LOADED, error = null) }
                withContext(Dispatchers.Main) { onReady() }
            } catch (t: Throwable) {
                Log.e(TAG, "Model load failed", t)
                prefsManager.setAssistantLoadStartTimestamp(null)
                _state.update {
                    it.copy(
                        status = AssistantRuntimeModelStatus.ERROR,
                        error = t.message ?: "Load failed"
                    )
                }
            }
        }
    }

    /**
     * Marks "assistant is generating" for the duration of [block]. The
     * marker survives process death, letting the crash-loop breaker detect
     * deaths during generation (native crashes and system kills can't be
     * caught in-process).
     */
    private suspend fun <T> withBusyMarker(block: suspend () -> T): T {
        try {
            prefsManager.setAssistantBusyStartTimestamp(System.currentTimeMillis())
        } catch (_: Throwable) {
        }
        try {
            return block()
        } finally {
            try {
                prefsManager.setAssistantBusyStartTimestamp(null)
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * A tool handed the foreground to another app. The model would sit
     * resident while that app runs — a common lmkd kill setup — so arm a
     * short forced unload unless the user opted into residency.
     */
    fun onForegroundHandoff() {
        if (keepLoaded) return
        if (_state.value.status != AssistantRuntimeModelStatus.LOADED) return
        cancelIdleUnload()
        idleUnloadJob = scope.launch {
            delay(HANDOFF_UNLOAD_TIMEOUT_MS)
            unloadIfPossible(force = true)
        }
    }

    fun sendMessage(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        val current = _state.value
        if (current.thinking || current.pendingConfirmation != null) return

        tts.stop()
        _messages.value = _messages.value + AssistantMessage(isFromUser = true, text = trimmed)
        if (current.status == AssistantRuntimeModelStatus.LOADED) {
            startToolLoop()
            return
        }
        // The model is not resident (unloaded, still loading, or blocked by
        // the crash-loop breaker). The user's message is kept regardless;
        // try to load, then either run the query or visibly explain why it
        // could not run.
        scope.launch {
            ensureModelLoaded()
            val deadline = System.currentTimeMillis() + MODEL_LOAD_WAIT_TIMEOUT_MS
            while (System.currentTimeMillis() < deadline) {
                when (_state.value.status) {
                    AssistantRuntimeModelStatus.LOADED -> {
                        startToolLoop()
                        return@launch
                    }
                    AssistantRuntimeModelStatus.LOADING,
                    AssistantRuntimeModelStatus.COPYING -> delay(250)
                    else -> {
                        reportMessageFailure(
                            _state.value.error
                                ?: appContext.getString(R.string.assistant_error_not_ready)
                        )
                        return@launch
                    }
                }
            }
            reportMessageFailure(appContext.getString(R.string.assistant_error_not_ready))
        }
    }

    private fun startToolLoop() {
        screenToolCalls = 0
        runToolLoop(
            _messages.value
                .filter { !it.isToolActivity }
                .takeLast(MAX_HISTORY_MESSAGES)
                .toMutableList()
        )
    }

    /** Appends a visible assistant-side failure and records it in the error hub. */
    private fun reportMessageFailure(reason: String) {
        _messages.value = _messages.value + AssistantMessage(isFromUser = false, text = reason)
        ErrorHub.record(reason)
    }

    /**
     * Runs the tool-calling loop. The model may request tools; results are fed
     * back until a final answer is produced, a permission or confirmation is
     * required, or the iteration budget runs out. [resume] continues a query
     * that was suspended waiting for a permission grant or user confirmation.
     */
    private fun runToolLoop(
        loopHistory: MutableList<AssistantMessage>,
        resume: ResumeAction? = null,
        startIterations: Int = 0
    ) {
        _state.update { it.copy(thinking = true) }

        scope.launch {
            try {
                var pending = resume
                var iterations = startIterations
                // True once this query starts touching the screen; the UI
                // collapses to the bubble and stays out of the way until the
                // task finishes or needs the user.
                var screenActing = false
                // Pick tool groups from the original request so the prompt fits
                // small contexts (Qwen 2.5 1.5B has only 1280 tokens).
                val firstUserText = loopHistory.firstOrNull { it.isFromUser }?.text.orEmpty()
                val screenEnabled =
                    prefsManager.assistantScreenControlEnabledSync() ||
                        prefsManager.assistantScreenContextEnabledSync()
                val toolGroups = selectToolGroups(firstUserText, screenEnabled)
                var promptTokens = 0
                while (true) {
                    if (iterations >= MAX_TOOL_ITERATIONS) {
                        appendAssistantMessage(appContext.getString(R.string.assistant_error_complex))
                        return@launch
                    }
                    iterations++

                    val forcedDispatch = pending as? ResumeAction.Dispatch
                    val toolCall: ToolCall
                    val modelText: String?
                    if (forcedDispatch != null) {
                        pending = null
                        toolCall = forcedDispatch.call
                        modelText = null
                    } else {
                        val inject = pending as? ResumeAction.Inject
                        if (inject != null) {
                            pending = null
                            loopHistory += AssistantMessage(
                                isFromUser = true,
                                text = "[TOOL_RESULT] ${inject.payload}"
                            )
                        }
                        val onPartial: (String) -> Unit = { partial ->
                            // Never show raw tool-call JSON in the live bubble.
                            val visible = if (looksLikeToolCall(partial)) null else partial
                            _state.update { it.copy(partialAnswer = visible?.takeLast(MAX_PARTIAL_CHARS)) }
                        }
                        // Breadcrumb: survives a native engine death so the
                        // Diagnostics log shows what was in flight.
                        ErrorHub.record("assistant generation (iteration $iterations)")
                        val output = withContext(Dispatchers.Default) {
                            withBusyMarker {
                                if (engine.supportsChat) {
                                    // Native chat templates (LiteRT-LM): history as-is,
                                    // tool results are the [TOOL_RESULT] user turns.
                                    val last = loopHistory.lastOrNull()
                                        ?: AssistantMessage(isFromUser = true, text = "")
                                    engine.chat(
                                        systemPrompt = buildSystemPrompt(
                                            groups = toolGroups,
                                            compact = true,
                                            includeTools = true,
                                            includeMemory = memoryEnabled
                                        ),
                                        history = loopHistory.dropLast(1),
                                        input = last.text,
                                        onPartial = onPartial
                                    )
                                } else {
                                    val built = buildBudgetedPrompt(loopHistory, toolGroups)
                                    promptTokens = built.tokens
                                    engine.generateStreaming(built.text, onPartial)
                                }
                            }
                        }
                        val cancelled = cancelRequested
                        cancelRequested = false
                        _state.update { it.copy(partialAnswer = null) }
                        val candidate = stripStopTokens(activeSpec.family, output)
                        if (cancelled) {
                            when {
                                candidate.isBlank() -> appendAssistantMessage(
                                    appContext.getString(R.string.assistant_generation_stopped)
                                )
                                toolRegistry.parseToolCall(candidate) != null ->
                                    appendAssistantMessage(
                                        appContext.getString(R.string.assistant_generation_stopped)
                                    )
                                else -> appendAssistantMessage(candidate)
                            }
                            return@launch
                        }
                        val parsed = toolRegistry.parseToolCall(candidate)
                        if (parsed == null) {
                            if (candidate.isBlank()) {
                                ErrorHub.record(
                                    "blank output model=${activeSpec.id} ctx=${activeSpec.maxTokens} " +
                                        "prompt≈$promptTokens tokens"
                                )
                                val fallback = fallbackAnswer(firstUserText)
                                if (fallback.isNotBlank()) {
                                    appendAssistantMessage(fallback)
                                    maybeExtractMemory(loopHistory, fallback)
                                } else {
                                    appendAssistantMessage(
                                        appContext.getString(R.string.assistant_error_no_output)
                                    )
                                }
                            } else {
                                appendAssistantMessage(candidate)
                                maybeExtractMemory(loopHistory, candidate)
                            }
                            return@launch
                        }
                        toolCall = parsed
                        modelText = candidate
                    }

                    if (!toolRegistry.toolNames.contains(toolCall.tool)) {
                        loopHistory += AssistantMessage(
                            isFromUser = false,
                            text = modelText ?: JSONObject().put("tool", toolCall.tool).toString()
                        )
                        loopHistory += AssistantMessage(
                            isFromUser = true,
                            text = "[TOOL_RESULT] " + JSONObject().put("error", "Unknown tool").toString()
                        )
                        continue
                    }

                    _messages.value += AssistantMessage(
                        isFromUser = false,
                        text = friendlyToolLabel(toolCall),
                        isToolActivity = true
                    )

                    // Breadcrumb: names the last tool in flight if the
                    // process dies natively (OCR, gestures, engine).
                    ErrorHub.record("tool: ${toolCall.tool}")
                    val isScreenTool = toolCall.tool in SCREEN_TOOLS
                    if (isScreenTool && !screenActing) {
                        screenActing = true
                        _state.update { it.copy(agentActing = true) }
                        // Let the assistant surface step aside so the target
                        // app is uncovered before the first action lands.
                        delay(200)
                    }
                    val result = withContext(Dispatchers.IO) {
                        if (toolCall.tool in SCREEN_TOOLS &&
                            ++screenToolCalls > SCREEN_TOOL_BUDGET
                        ) {
                            ToolResult.Error(
                                "Screen task stopped after $SCREEN_TOOL_BUDGET screen actions " +
                                    "to stay stable. Summarize what you already did and tell " +
                                    "the user how to finish it."
                            )
                        } else {
                            toolRegistry.dispatch(
                                toolCall,
                                confirmed = forcedDispatch?.confirmed == true
                            )
                        }
                    }

                    when (result) {
                        is ToolResult.NeedsPermission -> {
                            suspendedQuery = SuspendedQuery(loopHistory, toolCall, iterations)
                            _state.update {
                                it.copy(
                                    thinking = false,
                                    agentActing = false,
                                    pendingPermission = result.permission
                                )
                            }
                            return@launch
                        }

                        is ToolResult.NeedsConfirmation -> {
                            suspendedQuery = SuspendedQuery(loopHistory, toolCall, iterations)
                            _state.update {
                                it.copy(
                                    thinking = false,
                                    agentActing = false,
                                    pendingConfirmation = result.label
                                )
                            }
                            return@launch
                        }

                        is ToolResult.Error -> {
                            loopHistory += AssistantMessage(
                                isFromUser = false,
                                text = modelText ?: toolCallAsPromptText(toolCall)
                            )
                            loopHistory += AssistantMessage(
                                isFromUser = true,
                                text = "[TOOL_RESULT] " + JSONObject().put("error", result.message).toString()
                            )
                        }

                        is ToolResult.Success -> {
                            loopHistory += AssistantMessage(
                                isFromUser = false,
                                text = modelText ?: toolCallAsPromptText(toolCall)
                            )
                            if (result.data.has("screen")) {
                                trimOldSnapshots(loopHistory)
                            }
                            loopHistory += AssistantMessage(
                                isFromUser = true,
                                text = "[TOOL_RESULT] " + result.data.toString()
                            )
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Query processing failed", t)
                ErrorHub.record(
                    "query failed model=${activeSpec.id}: " +
                        "${t.javaClass.simpleName}: ${t.message?.take(120)}"
                )
                appendAssistantMessage(appContext.getString(R.string.assistant_error_generating))
            } finally {
                _state.update { it.copy(thinking = false, agentActing = false) }
                onAssistantIdle()
            }
        }
    }

    private fun toolCallAsPromptText(call: ToolCall): String {
        return JSONObject().put("tool", call.tool).put("arguments", call.arguments).toString()
    }

    private fun toHistoryJson(messages: List<AssistantMessage>): String {
        val array = org.json.JSONArray()
        messages.forEach { message ->
            array.put(
                JSONObject()
                    .put("u", message.isFromUser)
                    .put("t", message.text)
            )
        }
        return array.toString()
    }

    private fun parseHistory(json: String): List<AssistantMessage> {
        return try {
            val array = org.json.JSONArray(json)
            (0 until array.length()).mapNotNull { i ->
                val obj = array.optJSONObject(i) ?: return@mapNotNull null
                val text = obj.optString("t")
                if (text.isBlank()) {
                    null
                } else {
                    AssistantMessage(isFromUser = obj.optBoolean("u"), text = text)
                }
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun looksLikeToolCall(partial: String): Boolean {
        val stripped = partial.trim().removePrefix("```json").trim()
        return stripped.startsWith("{")
    }

    /** Stops the in-flight generation; the partial answer (if any) is kept. */
    fun stopGeneration() {
        if (_state.value.thinking) {
            cancelRequested = true
            _state.update { it.copy(agentActing = false) }
            engine.cancelGeneration()
        }
    }

    /**
     * Runs a minimal no-tools prompt so the user can verify the selected model
     * actually produces output. Reports via [onResult] on the main thread.
     */
    fun runSelfTest(onResult: (String) -> Unit) {
        scope.launch {
            val summary = if (!engine.isLoaded) {
                appContext.getString(R.string.assistant_error_not_ready)
            } else {
                val answer = fallbackAnswer("Reply with the single word OK.")
                if (answer.isBlank()) {
                    "No output (ctx ${activeSpec.maxTokens})"
                } else {
                    "\"${answer.take(60)}\" (ctx ${activeSpec.maxTokens})"
                }
            }
            ErrorHub.record("model test ${activeSpec.id}: $summary")
            withContext(Dispatchers.Main) { onResult(summary) }
        }
    }

    private fun appendAssistantMessage(text: String) {
        _messages.value = _messages.value + AssistantMessage(isFromUser = false, text = text)
        if (speakEnabled && text.isNotBlank()) {
            tts.speak(text)
        }
    }

    /**
     * Called after a runtime permission is granted/denied mid-conversation.
     * On grant, the suspended tool call is dispatched directly — no re-run
     * of the whole question is needed.
     */
    fun onPermissionResult(granted: Boolean) {
        val suspended = suspendedQuery
        suspendedQuery = null
        _state.update { it.copy(pendingPermission = null) }
        if (suspended == null) return
        if (!granted) {
            appendAssistantMessage(appContext.getString(R.string.assistant_error_permission_denied))
            return
        }
        if (_state.value.status != AssistantRuntimeModelStatus.LOADED || _state.value.thinking) return
        runToolLoop(
            loopHistory = suspended.loopHistory,
            resume = ResumeAction.Dispatch(suspended.pendingCall, confirmed = false),
            startIterations = suspended.iterations
        )
    }

    /**
     * Called when the user answers a Yes/No confirmation chip for a risky
     * tool (hide app, delete note, clear notifications).
     */
    fun onConfirmationResult(accepted: Boolean) {
        val suspended = suspendedQuery
        suspendedQuery = null
        _state.update { it.copy(pendingConfirmation = null) }
        if (suspended == null) return
        if (_state.value.status != AssistantRuntimeModelStatus.LOADED || _state.value.thinking) return
        if (!accepted) {
            runToolLoop(
                loopHistory = suspended.loopHistory,
                resume = ResumeAction.Inject(JSONObject().put("cancelled", true).toString()),
                startIterations = suspended.iterations
            )
            return
        }
        runToolLoop(
            loopHistory = suspended.loopHistory,
            resume = ResumeAction.Dispatch(suspended.pendingCall, confirmed = true),
            startIterations = suspended.iterations
        )
    }

    private suspend fun findInstalledApp(name: String): com.example.foz.model.AppInfo? {
        val normalized = name.trim().lowercase(Locale.ROOT)
        if (normalized.isEmpty()) return null
        val apps = try {
            appRepository.getLaunchableApps()
        } catch (_: Throwable) {
            return null
        }
        return apps.firstOrNull { it.name.lowercase(Locale.ROOT) == normalized }
            ?: apps.firstOrNull { it.name.lowercase(Locale.ROOT).startsWith(normalized) }
            ?: apps.firstOrNull { it.name.lowercase(Locale.ROOT).contains(normalized) }
    }

    private suspend fun launchInstalledApp(packageName: String, className: String, appName: String): Boolean {
        return withContext(Dispatchers.Main) {
            try {
                val intent = Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                    setClassName(packageName, className)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                appContext.startActivity(intent)
                true
            } catch (t: Throwable) {
                Log.w(TAG, "Could not launch $appName", t)
                false
            }
        }
    }

    private fun friendlyToolLabel(call: ToolCall): String {
        val range = call.arguments.optString("range")
        val name = call.arguments.optString("name")
        val query = call.arguments.optString("query")
        return when (call.tool) {
            "get_events" -> appContext.getString(R.string.tool_activity_get_events, range.ifBlank { "today" })
            "create_event" -> appContext.getString(R.string.tool_activity_create_event)
            "add_note" -> appContext.getString(R.string.tool_activity_add_note)
            "list_notes", "search_notes", "delete_note" -> appContext.getString(R.string.tool_activity_notes)
            "get_weather" -> appContext.getString(R.string.tool_activity_weather)
            "open_app" -> appContext.getString(R.string.tool_activity_open_app, name)
            "set_alarm" -> appContext.getString(R.string.tool_activity_alarm)
            "set_timer" -> appContext.getString(R.string.tool_activity_timer)
            "set_reminder", "get_reminders", "delete_reminder" ->
                appContext.getString(R.string.tool_activity_reminder)
            "recall_memory" -> appContext.getString(R.string.tool_activity_memory)
            "read_screen" -> appContext.getString(R.string.tool_activity_screen)
            "screen_tap", "screen_scroll", "screen_back", "screen_home" ->
                appContext.getString(R.string.tool_activity_screen_action)
            "set_theme" -> appContext.getString(R.string.tool_activity_theme)
            "set_ad_block" -> appContext.getString(R.string.tool_activity_ad_block)
            "pin_app" -> appContext.getString(R.string.tool_activity_pin_app, name)
            "hide_app" -> appContext.getString(R.string.tool_activity_hide_app, name)
            "rename_app" -> appContext.getString(R.string.tool_activity_rename_app, name)
            "battery" -> appContext.getString(R.string.tool_activity_battery)
            "media_control" -> appContext.getString(R.string.tool_activity_media)
            "notifications" -> appContext.getString(R.string.tool_activity_notifications)
            "web_search" -> appContext.getString(R.string.tool_activity_web_search)
            "youtube_search" -> appContext.getString(R.string.tool_activity_youtube)
            "navigate_to" -> appContext.getString(R.string.tool_activity_navigate)
            "open_url" -> appContext.getString(R.string.tool_activity_open_url)
            "send_message" -> appContext.getString(R.string.tool_activity_send_message)
            "call" -> appContext.getString(R.string.tool_activity_call)
            "search_contacts" -> appContext.getString(R.string.tool_activity_contacts)
            else -> appContext.getString(R.string.tool_activity_generic)
        }
    }

    fun setSpeakEnabled(enabled: Boolean) {
        speakEnabled = enabled
        if (!enabled) {
            tts.stop()
        }
    }

    fun startListening() {
        val current = _state.value
        if (current.status != AssistantRuntimeModelStatus.LOADED ||
            current.thinking ||
            current.isListening
        ) {
            return
        }
        tts.stop()
        cancelIdleUnload()
        voice.startListening(
            onFinalResult = { text -> sendMessage(text) },
            onError = { _ -> }
        )
    }

    fun stopListening() {
        voice.stopListening()
        onAssistantIdle()
    }

    fun stopSpeaking() {
        tts.stop()
    }

    fun clearConversation() {
        if (_state.value.thinking) return
        tts.stop()
        suspendedQuery = null
        _state.update {
            it.copy(
                pendingPermission = null,
                pendingConfirmation = null,
                partialAnswer = null,
                agentActing = false
            )
        }
        _messages.value = emptyList()
    }

    private data class BuiltPrompt(val text: String, val tokens: Int)

    /**
     * Builds a prompt that fits the active model's context. Tries the full
     * tool+memory prompt first, then drops memory, then narrows to the topic's
     * own tools, then trims. History is added newest-first within budget.
     */
    private fun buildBudgetedPrompt(
        history: List<AssistantMessage>,
        groups: Set<ToolGroup>
    ): BuiltPrompt {
        val maxTokens = activeSpec.maxTokens.coerceAtLeast(512)
        val reserve = (maxTokens / 4).coerceIn(192, 512)
        val budget = (maxTokens - reserve).coerceAtLeast(256)

        var system = buildSystemPrompt(
            groups, compact = true, includeTools = true, includeMemory = memoryEnabled
        )
        if (engine.countTokens(system) > budget) {
            system = buildSystemPrompt(
                groups, compact = true, includeTools = true, includeMemory = false
            )
        }
        val specific = groups - ToolGroup.CORE
        if (engine.countTokens(system) > budget && specific.isNotEmpty()) {
            system = buildSystemPrompt(
                specific, compact = true, includeTools = true, includeMemory = false
            )
        }
        if (engine.countTokens(system) > budget) {
            system = buildSystemPrompt(
                emptySet(), compact = true, includeTools = false, includeMemory = false
            )
        }
        if (engine.countTokens(system) > budget) {
            system = trimToTokens(system, budget)
        }

        val selected = ArrayList<AssistantMessage>()
        var used = engine.countTokens(system)
        for (message in history.asReversed()) {
            val cap = if (isScreenSnapshot(message.text)) MAX_SNAPSHOT_CHARS else MAX_MESSAGE_CHARS
            val text = message.text.trim().take(cap)
            val tokens = engine.countTokens(text) + 4
            if (used + tokens > budget) break
            selected.add(0, message.copy(text = text))
            used += tokens
        }
        if (selected.isEmpty()) {
            history.lastOrNull()?.let { newest ->
                val cap = if (isScreenSnapshot(newest.text)) MAX_SNAPSHOT_CHARS else MAX_MESSAGE_CHARS
                val available = (budget - used).coerceAtLeast(64)
                selected.add(
                    newest.copy(text = trimToTokens(newest.text.trim().take(cap), available))
                )
            }
        }
        val prompt = formatPrompt(activeSpec.family, system, selected)
        return BuiltPrompt(prompt, engine.countTokens(prompt))
    }

    private fun trimToTokens(text: String, maxTokens: Int): String {
        if (maxTokens <= 0) return ""
        if (engine.countTokens(text) <= maxTokens) return text
        var end = text.length
        while (end > 0 && engine.countTokens(text.substring(0, end)) > maxTokens) {
            end = (end * 8) / 10
        }
        return text.substring(0, end).trimEnd()
    }

    private fun buildSystemPrompt(
        groups: Set<ToolGroup>,
        compact: Boolean = true,
        includeTools: Boolean = true,
        includeMemory: Boolean = false
    ): String {
        val now = LocalDateTime.now()
        val formatted = now.format(
            DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy, h:mm a", Locale.getDefault())
        )
        var prompt = SYSTEM_PROMPT_TEMPLATE.format(formatted)
        if (includeTools) {
            prompt += toolRegistry.promptSection(
                toolRegistry.toolNamesForGroups(groups),
                compact = compact
            ) + "\n"
        }
        if (includeMemory && memoryEnabled) {
            val factsBySubject = MemoryStore.SUBJECTS.associateWith { memoryStore.readSubject(it) }
            MemoryPrompts.memorySection(factsBySubject)?.let { prompt += it }
        }
        return prompt
    }

    private fun isScreenSnapshot(text: String): Boolean =
        text.startsWith("[TOOL_RESULT]") && text.contains("\"screen\"")

    /** Replaces older screen snapshots with a stub so only the latest stays in context. */
    private fun trimOldSnapshots(history: MutableList<AssistantMessage>) {
        for (i in history.indices) {
            val message = history[i]
            if (isScreenSnapshot(message.text)) {
                history[i] = message.copy(
                    text = "[TOOL_RESULT] {\"screen\": \"[earlier screen omitted]\"}"
                )
            }
        }
    }

    /** Minimal no-tools turn so chat still works if the main prompt overflows. */
    private suspend fun fallbackAnswer(userText: String): String {
        return try {
            stripStopTokens(activeSpec.family, generateStandalone(MINIMAL_SYSTEM_PROMPT, userText))
        } catch (t: Throwable) {
            Log.w(TAG, "Fallback answer failed", t)
            ""
        }
    }

    /** One-turn generation that works for both runtimes and chat templates. */
    private suspend fun generateStandalone(system: String, user: String): String {
        return if (engine.supportsChat) {
            engine.chat(system, emptyList(), user, {})
        } else {
            withContext(Dispatchers.Default) {
                engine.generateStreaming(
                    formatPrompt(
                        activeSpec.family,
                        system,
                        listOf(AssistantMessage(isFromUser = true, text = user))
                    ),
                    {}
                )
            }
        }
    }

    // ---------- User memory ----------

    fun setAssistantMemoryEnabled(enabled: Boolean) {
        memoryEnabled = enabled
    }

    fun assistantMemoryEnabled(): Boolean = memoryEnabled

    fun memoryFacts(): Map<String, List<MemoryFact>> =
        MemoryStore.SUBJECTS.associateWith { memoryStore.readSubject(it) }

    fun memoryFactCount(): Int = memoryStore.totalCount()

    fun deleteMemoryFact(subject: String, factId: String) = memoryStore.deleteFact(subject, factId)

    fun clearMemorySubject(subject: String) = memoryStore.clearSubject(subject)

    /** Deletes all memory files AND the encryption key (crypto-shred). */
    fun forgetAssistantMemory() = memoryStore.forgetEverything()

    /**
     * Fire-and-forget extraction of durable user facts after a completed
     * plain answer. Never blocks or delays the reply; failures are silent.
     */
    private fun maybeExtractMemory(loopHistory: List<AssistantMessage>, answerText: String) {
        if (!memoryEnabled || !engine.isLoaded) return
        val userText = loopHistory.firstOrNull { it.isFromUser }?.text ?: return
        scope.launch(Dispatchers.IO) {
            try {
                // A new user query may have started; yield to it.
                if (_state.value.thinking) return@launch
                val factsBySubject = MemoryStore.SUBJECTS.associateWith { memoryStore.readSubject(it) }
                val prompt = MemoryPrompts.extractionPrompt(
                    MemoryPrompts.existingSummary(factsBySubject),
                    userText.take(MAX_MESSAGE_CHARS),
                    answerText.take(MAX_MESSAGE_CHARS)
                )
                val extracted = MemoryPrompts.parseExtraction(
                    withBusyMarker {
                        generateStandalone(
                            "You follow instructions exactly and output only what was asked.",
                            prompt
                        )
                    }
                )
                if (extracted.isEmpty()) return@launch
                var added = 0
                extracted.forEach { (subject, text) ->
                    added += memoryStore.addFacts(subject, listOf(text))
                }
                if (added > 0) Log.i(TAG, "Memory: stored $added new fact(s)")
            } catch (t: Throwable) {
                Log.w(TAG, "Memory extraction skipped", t)
            }
        }
    }

    companion object {
        private const val TAG = "AssistantManager"
        private const val MODEL_DIR = "assistant"
        private const val MEMORY_DIR = "assistant_memory"
        private const val DEFAULT_MODEL_FILE_NAME = "gemma-3-1b-it-int4.task"
        private const val MIN_MODEL_BYTES = 100L * 1024 * 1024 // 100 MB sanity floor
        private const val MAX_HISTORY_MESSAGES = 6
        private const val MAX_MESSAGE_CHARS = 500
        /** Tool-result turns carrying a screen snapshot get a bigger budget. */
        private const val MAX_SNAPSHOT_CHARS = 1600
        private const val MAX_PARTIAL_CHARS = 220
        private const val MAX_TOOL_ITERATIONS = 6
        private const val MAX_PERSISTED_MESSAGES = 20
        private const val IDLE_UNLOAD_TIMEOUT_MS = 3L * 60 * 1000
        /** Unload window after handing the foreground to another app. */
        private const val HANDOFF_UNLOAD_TIMEOUT_MS = 60L * 1000
        /** How long sendMessage waits for a pending model load before failing. */
        private const val MODEL_LOAD_WAIT_TIMEOUT_MS = 120L * 1000
        /** Headroom over the model file size required to attempt a load. */
        private const val LOAD_MEMORY_HEADROOM_BYTES = 512L * 1024 * 1024
        /**
         * Screen actions allowed per query before the assistant must wrap up:
         * each one captures the screen (OCR = native code) and grows context,
         * and overuse was implicated in deterministic native deaths.
         */
        private const val SCREEN_TOOL_BUDGET = 4
        private val SCREEN_TOOLS = setOf(
            "read_screen",
            "tap_element",
            "screen_tap",
            "screen_type",
            "screen_scroll",
            "screen_back",
            "screen_home"
        )

        private const val MINIMAL_SYSTEM_PROMPT =
            "You are Foz Assistant. Answer briefly and helpfully in the user's language. " +
                "If you are not sure, say so."

        private val SYSTEM_PROMPT_TEMPLATE =
            "You are Foz Assistant, a personal assistant running fully offline inside the Foz launcher " +
                "on the user's phone. Current date and time: %s. " +
                "Answer in the same language the user writes in. Be concise and helpful. " +
                "If you are not sure about a fact, say so honestly instead of guessing.\n" +
                "- Screen tools: every screen action returns a fresh numbered screen. Base the next " +
                "action and your final answer ONLY on that content; if the task is not done yet, use " +
                "another tool instead of claiming success.\n" +
                "- To fill a text field inside an app: tap the field (tap_element or screen_tap), " +
                "then screen_type with the text. The user reviews and presses send.\n" +
                "- send_message only opens the chat with the text pre-filled; the user presses send. " +
                "Never say a message was sent.\n\n"

        @Volatile
        private var instance: AssistantManager? = null

        fun getInstance(context: Context): AssistantManager {
            return instance ?: synchronized(this) {
                instance ?: AssistantManager(context.applicationContext).also { instance = it }
            }
        }

        /**
         * Tools report short permission labels ("READ_CALENDAR"); the system
         * needs fully-qualified names. Everything else passes through.
         */
        fun resolvePermissionName(raw: String): String = when (raw) {
            "READ_CALENDAR" -> Manifest.permission.READ_CALENDAR
            "WRITE_CALENDAR" -> Manifest.permission.WRITE_CALENDAR
            "READ_CONTACTS" -> Manifest.permission.READ_CONTACTS
            else -> raw
        }
    }

    fun hasMicPermission(): Boolean =
        appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
}

enum class AssistantRuntimeModelStatus {
    NONE,
    COPYING,
    SELECTED,
    LOADING,
    LOADED,
    ERROR
}

data class AssistantRuntimeState(
    val status: AssistantRuntimeModelStatus = AssistantRuntimeModelStatus.NONE,
    val fileName: String? = null,
    val error: String? = null,
    val thinking: Boolean = false,
    val partialAnswer: String? = null,
    val isListening: Boolean = false,
    val partialText: String? = null,
    val voiceError: String? = null,
    val pendingPermission: String? = null,
    val pendingConfirmation: String? = null,
    /** Assistant is actively controlling the screen; the UI steps aside. */
    val agentActing: Boolean = false
)

/** A query paused mid-loop, waiting for a permission grant or confirmation. */
private data class SuspendedQuery(
    val loopHistory: MutableList<AssistantMessage>,
    val pendingCall: ToolCall,
    val iterations: Int
)

/** How a suspended query continues when the user responds. */
private sealed interface ResumeAction {
    data class Dispatch(val call: ToolCall, val confirmed: Boolean) : ResumeAction
    data class Inject(val payload: String) : ResumeAction
}
