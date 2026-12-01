package com.example.foz.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.app.NotificationCompat
import com.example.foz.R
import com.example.foz.ui.common.ErrorHub
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Read-only accessibility service used for on-screen context: when the user
 * asks about what is on their screen, the active window's node tree is
 * compacted into a numbered list of elements ("[3] button \"Enviar\" (990,2200)").
 * Snapshots are transient — never stored or logged — and the feature is
 * opt-in via Assistant settings.
 *
 * When screen control is also enabled in settings, the assistant may
 * additionally tap/scroll/navigate/type through [performAction]; tap_element aims
 * at a numbered element's exact bounds and type_text fills the first visible
 * editable field (the user still reviews and sends). When the node tree is too
 * sparse (canvas-rendered apps), an on-device ML Kit OCR pass over a screenshot
 * provides the same numbered format (Android 11+).
 */
class FozAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        showTransparencyNotice()
    }

    override fun onAccessibilityEvent(event: android.view.accessibility.AccessibilityEvent?) {
        lastContentChangeMs = SystemClock.uptimeMillis()
        lastForegroundPackage = event?.packageName?.toString()
    }

    override fun onInterrupt() = Unit

    /** Root of the most relevant non-Foz window, or null. */
    private fun nonFozRoot(): AccessibilityNodeInfo? {
        val active = rootInActiveWindow
        if (active != null && active.packageName != packageName) return active
        return windows.asSequence()
            .mapNotNull { it.root }
            .firstOrNull { it.packageName != packageName }
    }

    private fun screenRect(): Rect {
        val dm = resources.displayMetrics
        return Rect(0, 0, dm.widthPixels, dm.heightPixels)
    }

    private suspend fun tap(target: String): String {
        val query = target.trim()
        if (query.isEmpty()) return "No target text given for tap."
        val root = nonFozRoot() ?: return "No screen available to interact with."
        val match = findNode(root, query)
            ?: return "Element \"$query\" not found on screen."
        val bounds = Rect().also { match.getBoundsInScreen(it) }
        if (bounds.isEmpty || !Rect.intersects(bounds, screenRect())) {
            return "Found \"$query\" but it is not visible on screen; scroll and try again."
        }
        if (match.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return "Tapped \"$query\"."
        }
        return if (dispatchTap(bounds.exactCenterX(), bounds.exactCenterY())) {
            "Tapped \"$query\"."
        } else {
            "Could not tap \"$query\"."
        }
    }

    private suspend fun tapElement(raw: String): String {
        val index = raw.trim().toIntOrNull()
            ?: return "tap_element needs the numeric index of an element from the last screen read."
        if (index < 1) return "Element index starts at 1."
        val bounds = elementBounds[index]
            ?: return "Element $index is not in the last screen read; call read_screen again."
        if (bounds.isEmpty || !Rect.intersects(bounds, screenRect())) {
            return "Element $index is not visible on screen; scroll and read the screen again."
        }
        // Prefer a real node click: it works even when gesture injection is
        // restricted by the OEM and hits the actual element, not just a point.
        val node = elementRefs[index]
        if (node != null) {
            try {
                if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return "Tapped element $index."
                }
            } catch (_: Throwable) {
            }
            // Some elements are non-clickable but wrapped by a clickable parent.
            var parent = try { node.parent } catch (_: Throwable) { null }
            var depth = 0
            while (parent != null && depth < 4) {
                try {
                    if (parent.isClickable &&
                        parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    ) {
                        return "Tapped element $index."
                    }
                } catch (_: Throwable) {
                }
                parent = try { parent.parent } catch (_: Throwable) { null }
                depth++
            }
        }
        return if (dispatchTap(bounds.exactCenterX(), bounds.exactCenterY())) {
            "Tapped element $index."
        } else {
            "Could not tap element $index."
        }
    }

    private suspend fun scroll(direction: String): String {
        val dir = direction.trim().lowercase()
        if (dir !in listOf("up", "down", "left", "right")) {
            return "Unknown scroll direction \"$direction\". Use up, down, left or right."
        }
        val root = nonFozRoot()
        if (root != null) {
            val scrollable = findScrollable(root)
            if (scrollable != null) {
                val action = when (dir) {
                    "up" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                    "down" -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    "left" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id
                    else -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id
                }
                if (scrollable.performAction(action)) return "Scrolled $dir."
            }
        }
        val dm = resources.displayMetrics
        val cx = dm.widthPixels / 2f
        val cy = dm.heightPixels / 2f
        val distY = dm.heightPixels * 0.35f
        val distX = dm.widthPixels * 0.35f
        val (startX, startY, endX, endY) = when (dir) {
            "up" -> listOf(cx, cy - distY, cx, cy + distY)
            "down" -> listOf(cx, cy + distY, cx, cy - distY)
            "left" -> listOf(cx + distX, cy, cx - distX, cy)
            else -> listOf(cx - distX, cy, cx + distX, cy)
        }
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 300))
            .build()
        return if (dispatchGestureAwaitResult(gesture)) {
            "Scrolled $dir."
        } else {
            "Could not scroll."
        }
    }

    /**
     * Dispatches a tap and suspends until the system confirms completion.
     * Without [GestureResultCallback] a cancelled gesture (OEM restriction,
     * service disconnect) would never surface as a failure.
     */
    /**
     * Inserts [text] into the first visible editable field of the active
     * app. ACTION_SET_TEXT is tried first; some apps refuse it, so an
     * ACTION_PASTE fallback follows. The user still reviews and sends.
     */
    private fun typeText(text: String): String {
        if (text.isBlank()) return "No text given to type."
        val root = nonFozRoot() ?: return "No screen available to type into."
        val field = findEditable(root)
            ?: return "No text field found on screen. Tap one with tap_element first."
        field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val setTextArgs = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                text
            )
        }
        if (field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArgs)) {
            return "Typed the text into the field."
        }
        // SET_TEXT is refused by some apps; fall back to clipboard + paste.
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return "Could not insert the text into the field."
        clipboard.setPrimaryClip(ClipData.newPlainText("foz", text))
        return if (field.performAction(AccessibilityNodeInfo.ACTION_PASTE)) {
            "Pasted the text into the field."
        } else {
            "Could not insert the text into the field."
        }
    }

    /** Depth-first search for the first visible editable node. */
    private fun findEditable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val screen = screenRect()
        val bounds = Rect()
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        var visited = 0
        while (stack.isNotEmpty() && visited < MAX_NODES) {
            val node = stack.removeLast()
            visited++
            if (node.isEditable) {
                node.getBoundsInScreen(bounds)
                if (!bounds.isEmpty && Rect.intersects(bounds, screen)) return node
            }
            for (i in 0 until node.childCount) {
                try {
                    node.getChild(i)?.let { stack.add(it) }
                } catch (_: Throwable) {
                }
            }
        }
        return null
    }

    private suspend fun dispatchTap(x: Float, y: Float): Boolean {
        // A tiny non-zero stroke is accepted by every version; a zero-length
        // path is treated as empty and can be rejected or cancelled.
        val path = Path().apply {
            moveTo(x, y)
            lineTo(x + 1f, y + 1f)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 40))
            .build()
        return dispatchGestureAwaitResult(gesture)
    }

    /** Suspends until the gesture completes (true) or is cancelled (false). */
    private suspend fun dispatchGestureAwaitResult(gesture: GestureDescription): Boolean =
        suspendCancellableCoroutine { cont ->
            val dispatched = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                null
            )
            if (!dispatched && cont.isActive) cont.resume(false)
        }

    /** Depth-first search for a node whose text/contentDescription contains [query]. */
    private fun findNode(
        root: AccessibilityNodeInfo,
        query: String
    ): AccessibilityNodeInfo? {
        val needle = query.lowercase()
        var fallback: AccessibilityNodeInfo? = null
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        var visited = 0
        while (stack.isNotEmpty() && visited < MAX_NODES) {
            val node = stack.removeLast()
            visited++
            val label = node.text?.toString()
                ?: node.contentDescription?.toString()
            if (label?.contains(needle, ignoreCase = true) == true) {
                if (node.isClickable || node.isEditable) return node
                if (fallback == null) fallback = node
            }
            for (i in 0 until node.childCount) {
                try {
                    node.getChild(i)?.let { stack.add(it) }
                } catch (_: Throwable) {
                }
            }
        }
        return fallback
    }

    /** First visible scrollable node, or null. */
    private fun findScrollable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val screen = screenRect()
        val bounds = Rect()
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        var visited = 0
        while (stack.isNotEmpty() && visited < MAX_NODES) {
            val node = stack.removeLast()
            visited++
            if (node.isScrollable) {
                node.getBoundsInScreen(bounds)
                if (!bounds.isEmpty && Rect.intersects(bounds, screen)) return node
            }
            for (i in 0 until node.childCount) {
                try {
                    node.getChild(i)?.let { stack.add(it) }
                } catch (_: Throwable) {
                }
            }
        }
        return null
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        pendingSnapshot = null
        clearElements()
        hideTransparencyNotice()
        super.onDestroy()
    }

    private fun showTransparencyNotice() {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    SCREEN_CHANNEL_ID,
                    getString(R.string.accessibility_service_description),
                    NotificationManager.IMPORTANCE_MIN
                )
            )
        }
        val notification = NotificationCompat.Builder(this, SCREEN_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_assistant_bubble)
            .setContentTitle(getString(R.string.screen_notice_title))
            .setContentText(getString(R.string.screen_notice_text))
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()
        try {
            manager.notify(SCREEN_NOTICE_ID, notification)
        } catch (_: Throwable) {
        }
    }

    private fun hideTransparencyNotice() {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.cancel(SCREEN_NOTICE_ID)
    }

    companion object {
        private const val SCREEN_CHANNEL_ID = "assistant_screen"
        private const val SCREEN_NOTICE_ID = 4001
        private const val MAX_CHARS = 2500
        private const val MAX_NODES = 250
        private const val MAX_LABEL_CHARS = 120
        /** Tree captures shorter than this trigger the OCR fallback. */
        private const val SPARSE_BODY_CHARS = 40

        @Volatile
        private var instance: FozAccessibilityService? = null

        /** Bounds by element index for the most recent snapshot (tree or OCR). */
        private val elementBounds = ConcurrentHashMap<Int, Rect>()

        /** Live node per element index so taps can click the real element. */
        private val elementRefs = ConcurrentHashMap<Int, AccessibilityNodeInfo>()

        /** Off by default: the ML Kit OCR pass is native and crash-prone. */
        @Volatile
        var ocrAllowed: Boolean = false

        @Volatile
        private var lastContentChangeMs: Long = 0L

        @Volatile
        private var lastForegroundPackage: String? = null

        /** True only when the user enabled Foz in system Accessibility settings. */
        fun isEnabled(): Boolean = instance != null

        /** Last time an accessibility event reported a content change. */
        fun lastContentChangeAt(): Long = lastContentChangeMs

        private fun clearElements() {
            elementBounds.clear()
            elementRefs.values.forEach { node ->
                try {
                    node.recycle()
                } catch (_: Throwable) {
                }
            }
            elementRefs.clear()
        }

        /**
         * Waits until the target window content stops changing (two equal
         * signatures ~250 ms apart) or [timeoutMs] elapses. Called after every
         * action so the feedback snapshot reflects the settlement, not a
         * mid-transition frame.
         */
        suspend fun settle(timeoutMs: Long = 1500L) {
            val service = instance ?: return
            val start = SystemClock.uptimeMillis()
            var lastSignature: String? = null
            var stableSince = start
            while (SystemClock.uptimeMillis() - start < timeoutMs) {
                val root = service.nonFozRoot()
                val signature = if (root == null) {
                    "<no-screen>"
                } else {
                    buildString {
                        append(root.packageName).append('|')
                        collectSignature(root, this)
                    }
                }
                val now = SystemClock.uptimeMillis()
                if (signature != lastSignature) {
                    lastSignature = signature
                    stableSince = now
                } else if (now - stableSince >= 250) {
                    return
                }
                delay(100)
            }
        }

        /** Cheap content fingerprint used by [settle]. */
        private fun collectSignature(node: AccessibilityNodeInfo, sb: StringBuilder) {
            if (sb.length > 800) return
            val label = node.text?.toString() ?: node.contentDescription?.toString()
            if (!label.isNullOrBlank()) sb.append(label.take(40)).append(';')
            val childCount = try { node.childCount } catch (_: Throwable) { 0 }
            for (i in 0 until childCount.coerceAtMost(20)) {
                try {
                    node.getChild(i)?.let { collectSignature(it, sb) }
                } catch (_: Throwable) {
                }
            }
        }

        /**
         * Stashes a tree-only snapshot of the current screen BEFORE Foz's own
         * overlay covers it (bubble tap). Consumed by the next [snapshot] call.
         */
        fun stashScreen() {
            pendingSnapshot = captureTree()
        }

        /**
         * Current screen as numbered elements. Returns the pre-overlay stash
         * from a bubble tap if present, otherwise captures visible windows
         * (skipping Foz's own windows so the overlay never describes itself),
         * falling back to on-device OCR when the tree is too sparse.
         */
        suspend fun snapshot(): String? {
            pendingSnapshot?.let {
                pendingSnapshot = null
                return it
            }
            return captureWithOcrFallback()
        }

        /**
         * Fresh (never stashed) capture — used as feedback after screen
         * actions, where stale pre-overlay content would mislead the model.
         */
        suspend fun freshSnapshot(): String? = captureWithOcrFallback()

        /**
         * Executes one screen-control action and suspends until it lands.
         * Returns a short human/model-readable result, or null when the
         * service is disabled.
         */
        suspend fun performAction(action: String, arg: String): String? {
            val service = instance ?: return null
            val outcome = when (action) {
                "tap" -> service.tap(arg)
                "tap_element" -> service.tapElement(arg)
                "type_text" -> service.typeText(arg)
                "scroll" -> service.scroll(arg)
                "back" ->
                    if (service.performGlobalAction(GLOBAL_ACTION_BACK)) "Pressed back."
                    else "Could not press back."
                "home" ->
                    if (service.performGlobalAction(GLOBAL_ACTION_HOME)) "Pressed home."
                    else "Could not press home."
                else -> "Unknown screen action."
            }
            // Let the next window/tree settle before the caller reads it back.
            settle()
            return outcome
        }

        @Volatile
        private var pendingSnapshot: String? = null

        private fun sourceName(root: AccessibilityNodeInfo, service: FozAccessibilityService): String {
            return try {
                service.packageManager
                    .getApplicationLabel(
                        service.packageManager.getApplicationInfo(
                            root.packageName.toString(), 0
                        )
                    )
                    .toString()
            } catch (_: Throwable) {
                root.packageName.toString()
            }
        }

        /** Tree-only capture, safe to call synchronously (bubble tap path). */
        private fun captureTree(): String? {
            val service = instance ?: return null
            val root = service.nonFozRoot() ?: return null
            val body = walk(root)
            if (body.isNullOrEmpty()) return null
            return header(sourceName(root, service)) + body
        }

        /** Tree capture with the OCR fallback when the tree body is too sparse. */
        private suspend fun captureWithOcrFallback(): String? {
            val service = instance ?: return null
            val root = service.nonFozRoot() ?: return null
            val name = sourceName(root, service)
            val body = walk(root)
            if (!body.isNullOrEmpty() && body.length >= SPARSE_BODY_CHARS) {
                return header(name) + body
            }
            if (ocrAllowed && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // Breadcrumb: ML Kit OCR runs native code that has been
                // implicated in native deaths; the entry survives the crash.
                ErrorHub.record("OCR pass ($name)")
                ocrBody(name)?.let { return it }
            }
            if (body.isNullOrEmpty()) return null
            return header(name) + body
        }

        private fun header(source: String): String =
            "Screen of $source. Elements are numbered; press one with tap_element:\n"

        /**
         * Depth-first walk that renders every labeled node as a numbered
         * element with its on-screen center, registering bounds so
         * tap_element can aim without re-matching text.
         */
        private fun walk(root: AccessibilityNodeInfo): String? {
            val service = instance ?: return null
            clearElements()
            val sb = StringBuilder()
            val bounds = Rect()
            val stack = ArrayDeque<AccessibilityNodeInfo>()
            stack.add(root)
            var visited = 0
            var index = 0
            while (stack.isNotEmpty() && sb.length < MAX_CHARS && visited < MAX_NODES) {
                val node = stack.removeLast()
                visited++
                val label = node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                    ?: node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                if (label != null) {
                    index++
                    node.getBoundsInScreen(bounds)
                    elementBounds[index] = Rect(bounds)
                    try {
                        elementRefs[index] = AccessibilityNodeInfo.obtain(node)
                    } catch (_: Throwable) {
                    }
                    val kind = when {
                        node.isEditable -> "input"
                        node.isClickable -> "button"
                        else -> null
                    }
                    val cx = (bounds.left + bounds.right) / 2
                    val cy = (bounds.top + bounds.bottom) / 2
                    sb.append('[').append(index).append("] ")
                    if (kind != null) sb.append(kind).append(' ')
                    sb.append('"')
                        .append(label.take(MAX_LABEL_CHARS).replace("\"", "'"))
                        .append("\" (")
                        .append(cx).append(',').append(cy)
                        .append(")\n")
                }
                for (i in 0 until node.childCount) {
                    try {
                        node.getChild(i)?.let { stack.add(it) }
                    } catch (_: Throwable) {
                    }
                }
                if (sb.length >= MAX_CHARS) break
            }
            val text = sb.toString().trim()
            return text.ifEmpty { null }
        }

        /**
         * On-device OCR pass (Android 11+): screenshots the display through
         * the accessibility service, runs ML Kit text recognition locally and
         * renders recognized lines in the same numbered-element format.
         */
        private suspend fun ocrBody(source: String): String? {
            val service = instance ?: return null
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
            val bitmap = takeScreenshotBitmap(service) ?: return null
            val text = try {
                recognizeText(bitmap)
            } catch (_: Throwable) {
                null
            }
            bitmap.recycle()
            text ?: return null
            clearElements()
            val sb = StringBuilder()
            var index = 0
            outer@ for (block in text.textBlocks) {
                for (line in block.lines) {
                    val value = line.text.trim()
                    if (value.isEmpty()) continue
                    index++
                    line.boundingBox?.let { elementBounds[index] = Rect(it) }
                    val cx = line.boundingBox?.let { (it.left + it.right) / 2 } ?: 0
                    val cy = line.boundingBox?.let { (it.top + it.bottom) / 2 } ?: 0
                    sb.append('[').append(index).append("] \"")
                        .append(value.take(MAX_LABEL_CHARS).replace("\"", "'"))
                        .append("\" (").append(cx).append(',').append(cy).append(")\n")
                    if (sb.length >= MAX_CHARS || index >= MAX_NODES) break@outer
                }
            }
            val body = sb.toString().trim()
            if (body.isEmpty()) return null
            return "Screen of $source (recognized with OCR). Elements are numbered; press one with tap_element:\n$body"
        }

        @Suppress("NewApi")
        private suspend fun takeScreenshotBitmap(
            service: FozAccessibilityService
        ): Bitmap? {
            return suspendCancellableCoroutine { cont ->
                val callback = object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        val soft = try {
                            Bitmap.wrapHardwareBuffer(
                                result.hardwareBuffer,
                                result.colorSpace
                            )?.copy(Bitmap.Config.ARGB_8888, false)
                        } catch (_: Throwable) {
                            null
                        } finally {
                            try {
                                result.hardwareBuffer.close()
                            } catch (_: Throwable) {
                            }
                        }
                        if (cont.isActive) cont.resume(soft)
                    }

                    override fun onFailure(errorCode: Int) {
                        if (cont.isActive) cont.resume(null)
                    }
                }
                val executor = service.mainExecutor
                try {
                    // API 34+: takeScreenshot(int displayId, executor, callback)
                    AccessibilityService::class.java
                        .getMethod(
                            "takeScreenshot",
                            Int::class.javaPrimitiveType,
                            java.util.concurrent.Executor::class.java,
                            AccessibilityService.TakeScreenshotCallback::class.java
                        )
                        .invoke(service, 0, executor, callback)
                } catch (_: NoSuchMethodException) {
                    try {
                        // API 30-33: takeScreenshot(Display, executor, callback)
                        AccessibilityService::class.java
                            .getMethod(
                                "takeScreenshot",
                                android.view.Display::class.java,
                                java.util.concurrent.Executor::class.java,
                                AccessibilityService.TakeScreenshotCallback::class.java
                            )
                            .invoke(service, service.display, executor, callback)
                    } catch (_: Throwable) {
                        if (cont.isActive) cont.resume(null)
                    }
                } catch (_: Throwable) {
                    if (cont.isActive) cont.resume(null)
                }
            }
        }

        private suspend fun recognizeText(bitmap: Bitmap): com.google.mlkit.vision.text.Text? {
            return suspendCancellableCoroutine { cont ->
                try {
                    TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                        .process(InputImage.fromBitmap(bitmap, 0))
                        .addOnSuccessListener { if (cont.isActive) cont.resume(it) }
                        .addOnFailureListener { if (cont.isActive) cont.resume(null) }
                } catch (_: Throwable) {
                    if (cont.isActive) cont.resume(null)
                }
            }
        }
    }
}
