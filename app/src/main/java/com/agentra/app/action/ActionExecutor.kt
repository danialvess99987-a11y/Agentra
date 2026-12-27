package com.agentra.app.action

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.agentra.app.R
import com.agentra.app.service.AgentAccessibilityService
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.Locale
import kotlin.coroutines.resume

/**
 * Executes autonomous device actions using [AccessibilityService.dispatchGesture] and
 * Accessibility Node APIs (no root or INJECT_EVENTS required).
 *
 * Uses actual device screen dimensions (works accurately on POCO C65 720x1600 and any resolution).
 */
class ActionExecutor(private val context: Context) {

    private var accessibilityService: AccessibilityService? = null
    private val handler = Handler(Looper.getMainLooper())
    private var actionOverlay: ActionOverlayView? = null
    private var overlayAttached = false
    private val windowManager: WindowManager by lazy {
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    }

    fun setAccessibilityService(service: AccessibilityService) {
        accessibilityService = service
    }

    private fun ensureService(): AccessibilityService? {
        if (accessibilityService == null) {
            accessibilityService = AgentAccessibilityService.instance
        }
        return accessibilityService
    }

    fun getScreenSize(): Pair<Int, Int> {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = windowManager.currentWindowMetrics.bounds
                bounds.width().coerceAtLeast(1) to bounds.height().coerceAtLeast(1)
            } else {
                val dm = context.resources.displayMetrics
                dm.widthPixels.coerceAtLeast(1) to dm.heightPixels.coerceAtLeast(1)
            }
        } catch (_: Exception) {
            val dm = context.resources.displayMetrics
            dm.widthPixels.coerceAtLeast(720) to dm.heightPixels.coerceAtLeast(1280)
        }
    }

    private fun resolveX(action: Action): Int {
        val (w, _) = getScreenSize()
        return action.normalizedX?.let { (it.coerceIn(0f, 1f) * w).toInt() } ?: (action.x ?: (w / 2))
    }

    private fun resolveY(action: Action): Int {
        val (_, h) = getScreenSize()
        return action.normalizedY?.let { (it.coerceIn(0f, 1f) * h).toInt() } ?: (action.y ?: (h / 2))
    }

    /**
     * Suspend execution entry point used by [com.agentra.app.agent.AgentCore] so gestures and
     * WAIT actions actually complete before the next perception step begins.
     */
    suspend fun executeSuspend(action: Action): ExecutionResult {
        showActionOverlay(action.type.name, action.normalizedX, action.normalizedY)
        val result = when (action.type) {
            ActionType.TAP -> executeTapSuspend(resolveX(action), resolveY(action))
            ActionType.DOUBLE_TAP -> executeDoubleTapSuspend(resolveX(action), resolveY(action))
            ActionType.LONG_PRESS -> executeLongPressSuspend(resolveX(action), resolveY(action), action.duration ?: 1000)
            ActionType.SWIPE -> {
                val (x1, y1, x2, y2) = resolveSwipeBounds(action)
                executeSwipeSuspend(x1, y1, x2, y2)
            }
            ActionType.DRAG -> {
                val (x1, y1, x2, y2) = resolveSwipeBounds(action)
                executeDragSuspend(x1, y1, x2, y2, action.duration ?: 1000)
            }
            ActionType.TYPE -> executeType(action.text ?: "")
            ActionType.PRESS -> executePress(action.key ?: "back")
            ActionType.LAUNCH -> executeLaunch(action.packageName ?: "")
            ActionType.WAIT -> {
                val seconds = (action.duration ?: 2).coerceIn(1, 15)
                delay(seconds * 1000L)
                ExecutionResult(success = true, message = "Waited ${seconds}s")
            }
            ActionType.SCROLL -> executeScrollSuspend(action.direction ?: "up")
            ActionType.HOVER -> executeTapSuspend(resolveX(action), resolveY(action), 20L)
            ActionType.SELECT_TEXT -> executeSelectTextSuspend(action)
            ActionType.COPY -> executeCopy(action.text ?: "")
            ActionType.FINISHED -> ExecutionResult(success = true, message = action.text ?: "Task completed")
            ActionType.CALL_USER -> ExecutionResult(
                success = false,
                requiresUserInput = true,
                message = action.text ?: "User assistance required"
            )
        }
        hideOverlayDelayed()
        return result
    }

    /** Synchronous callback wrapper retained for TestToolsActivity and backward compatibility. */
    fun execute(action: Action, onComplete: (ExecutionResult) -> Unit = {}) {
        showActionOverlay(action.type.name, action.normalizedX, action.normalizedY)
        val result = when (action.type) {
            ActionType.TAP -> executeTapSync(resolveX(action), resolveY(action))
            ActionType.DOUBLE_TAP -> executeDoubleTapSync(resolveX(action), resolveY(action))
            ActionType.LONG_PRESS -> performGestureSync(buildTapPath(resolveX(action), resolveY(action)), (action.duration ?: 1000).toLong())
            ActionType.SWIPE -> {
                val (x1, y1, x2, y2) = resolveSwipeBounds(action)
                val path = Path().apply { moveTo(x1.toFloat(), y1.toFloat()); lineTo(x2.toFloat(), y2.toFloat()) }
                performGestureSync(path, 350L)
            }
            ActionType.DRAG -> {
                val (x1, y1, x2, y2) = resolveSwipeBounds(action)
                val path = Path().apply { moveTo(x1.toFloat(), y1.toFloat()); lineTo(x2.toFloat(), y2.toFloat()) }
                performGestureSync(path, (action.duration ?: 1000).toLong())
            }
            ActionType.TYPE -> executeType(action.text ?: "")
            ActionType.PRESS -> executePress(action.key ?: "back")
            ActionType.LAUNCH -> executeLaunch(action.packageName ?: "")
            ActionType.WAIT -> ExecutionResult(success = true, message = "Waited ${action.duration ?: 2}s")
            ActionType.SCROLL -> {
                val path = buildScrollPath(action.direction ?: "up")
                performGestureSync(path, 450L)
            }
            ActionType.HOVER -> performGestureSync(buildTapPath(resolveX(action), resolveY(action)), 20L)
            ActionType.SELECT_TEXT -> executeSelectTextSync(action)
            ActionType.COPY -> executeCopy(action.text ?: "")
            ActionType.FINISHED -> ExecutionResult(success = true, message = action.text ?: "Task completed")
            ActionType.CALL_USER -> ExecutionResult(
                success = false,
                requiresUserInput = true,
                message = action.text ?: "User assistance required"
            )
        }
        hideOverlayDelayed()
        onComplete(result)
    }

    private data class Quad(val x1: Int, val y1: Int, val x2: Int, val y2: Int)

    private fun resolveSwipeBounds(action: Action): Quad {
        val (w, h) = getScreenSize()
        val x1n = action.params["x1_norm"] as? Float
        val y1n = action.params["y1_norm"] as? Float
        val x2n = action.params["x2_norm"] as? Float
        val y2n = action.params["y2_norm"] as? Float
        return if (x1n != null && y1n != null && x2n != null && y2n != null) {
            Quad((x1n * w).toInt(), (y1n * h).toInt(), (x2n * w).toInt(), (y2n * h).toInt())
        } else {
            Quad(
                (action.params["x1_abs"] as? Int) ?: (w / 2),
                (action.params["y1_abs"] as? Int) ?: (h * 7 / 10),
                (action.params["x2_abs"] as? Int) ?: (w / 2),
                (action.params["y2_abs"] as? Int) ?: (h * 3 / 10)
            )
        }
    }

    // ─── Overlay ────────────────────────────────────────────────────────

    private fun showActionOverlay(actionType: String, normX: Float?, normY: Float?) {
        if (normX == null || normY == null) return
        handler.post {
            val (w, h) = getScreenSize()
            val x = (normX * w).toInt()
            val y = (normY * h).toInt()
            if (actionOverlay == null) {
                actionOverlay = ActionOverlayView(context)
            }
            if (!overlayAttached) {
                try {
                    val params = WindowManager.LayoutParams(
                        WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                        PixelFormat.TRANSLUCENT
                    ).apply { gravity = Gravity.TOP or Gravity.START }
                    windowManager.addView(actionOverlay, params)
                    overlayAttached = true
                } catch (_: Exception) {
                    // Overlay permission not granted — skip visual indicator safely
                }
            }
            actionOverlay?.showAction(actionType, x, y)
        }
    }

    // ─── Touch actions via GestureDescription ───────────────────────────

    private suspend fun executeTapSuspend(x: Int, y: Int, durationMs: Long = 80L): ExecutionResult {
        val service = ensureService() ?: return ExecutionResult(false, "Accessibility service not available")
        return performGestureSuspend(service, buildTapPath(x, y), durationMs, "Tapped at ($x, $y)")
    }

    private fun executeTapSync(x: Int, y: Int): ExecutionResult {
        return performGestureSync(buildTapPath(x, y), 80L, "Tapped at ($x, $y)")
    }

    private suspend fun executeDoubleTapSuspend(x: Int, y: Int): ExecutionResult {
        val service = ensureService() ?: return ExecutionResult(false, "Accessibility service not available")
        val tapPath = buildTapPath(x, y)
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(tapPath, 0L, 60L))
            .addStroke(GestureDescription.StrokeDescription(tapPath, 160L, 60L))
            .build()
        return dispatchGestureSuspend(service, gesture, "Double tapped at ($x, $y)")
    }

    private fun executeDoubleTapSync(x: Int, y: Int): ExecutionResult {
        val service = ensureService() ?: return ExecutionResult(false, "Accessibility service not available")
        val tapPath = buildTapPath(x, y)
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(tapPath, 0L, 60L))
            .addStroke(GestureDescription.StrokeDescription(tapPath, 160L, 60L))
            .build()
        return try {
            val dispatched = service.dispatchGesture(gesture, null, null)
            ExecutionResult(dispatched, if (dispatched) "Double tapped at ($x, $y)" else "Double tap rejected")
        } catch (e: Exception) {
            ExecutionResult(false, "Double tap error: ${e.message}")
        }
    }

    private suspend fun executeLongPressSuspend(x: Int, y: Int, durationMs: Int): ExecutionResult {
        val service = ensureService() ?: return ExecutionResult(false, "Service unavailable")
        return performGestureSuspend(service, buildTapPath(x, y), durationMs.toLong().coerceIn(500L, 3000L), "Long pressed at ($x, $y)")
    }

    private suspend fun executeSwipeSuspend(x1: Int, y1: Int, x2: Int, y2: Int): ExecutionResult {
        val service = ensureService() ?: return ExecutionResult(false, "Service unavailable")
        val path = Path().apply { moveTo(x1.toFloat(), y1.toFloat()); lineTo(x2.toFloat(), y2.toFloat()) }
        return performGestureSuspend(service, path, 350L, "Swiped ($x1,$y1) -> ($x2,$y2)")
    }

    private suspend fun executeDragSuspend(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): ExecutionResult {
        val service = ensureService() ?: return ExecutionResult(false, "Service unavailable")
        val path = Path().apply { moveTo(x1.toFloat(), y1.toFloat()); lineTo(x2.toFloat(), y2.toFloat()) }
        return performGestureSuspend(service, path, durationMs.toLong().coerceIn(400L, 3000L), "Dragged ($x1,$y1) -> ($x2,$y2)")
    }

    private suspend fun executeScrollSuspend(direction: String): ExecutionResult {
        val service = ensureService() ?: return ExecutionResult(false, "Service unavailable")
        return performGestureSuspend(service, buildScrollPath(direction), 450L, "Scrolled $direction")
    }

    private fun buildScrollPath(direction: String): Path {
        val (w, h) = getScreenSize()
        val cx = w / 2f
        val cy = h / 2f
        return Path().apply {
            when (direction.lowercase(Locale.ROOT)) {
                "down" -> {
                    // Scroll content down (finger drags downward)
                    moveTo(cx, h * 0.30f)
                    lineTo(cx, h * 0.72f)
                }
                "left" -> {
                    moveTo(w * 0.80f, cy)
                    lineTo(w * 0.20f, cy)
                }
                "right" -> {
                    moveTo(w * 0.20f, cy)
                    lineTo(w * 0.80f, cy)
                }
                else -> {
                    // "up": scroll content up / reveal items below (finger drags upward)
                    moveTo(cx, h * 0.72f)
                    lineTo(cx, h * 0.28f)
                }
            }
        }
    }

    private fun buildTapPath(x: Int, y: Int): Path =
        Path().apply { moveTo(x.toFloat(), y.toFloat()) }

    private suspend fun performGestureSuspend(
        service: AccessibilityService,
        path: Path,
        durationMs: Long,
        successMsg: String
    ): ExecutionResult {
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureSuspend(service, gesture, successMsg)
    }

    private suspend fun dispatchGestureSuspend(
        service: AccessibilityService,
        gesture: GestureDescription,
        successMsg: String
    ): ExecutionResult = suspendCancellableCoroutine { cont ->
        try {
            val callback = object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(ExecutionResult(true, successMsg))
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(ExecutionResult(false, "Gesture cancelled"))
                }
            }
            val dispatched = service.dispatchGesture(gesture, callback, handler)
            if (!dispatched && cont.isActive) {
                cont.resume(ExecutionResult(false, "Gesture could not be dispatched"))
            }
        } catch (e: Exception) {
            if (cont.isActive) cont.resume(ExecutionResult(false, "Gesture error: ${e.message}"))
        }
    }

    private fun performGestureSync(path: Path, durationMs: Long, successMsg: String = "Gesture executed"): ExecutionResult {
        val service = ensureService() ?: return ExecutionResult(false, "Service unavailable")
        return try {
            val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val ok = service.dispatchGesture(gesture, null, null)
            ExecutionResult(ok, if (ok) successMsg else "Gesture rejected")
        } catch (e: Exception) {
            ExecutionResult(false, "Gesture error: ${e.message}")
        }
    }

    // ─── TYPE & SELECT_TEXT via Accessibility Node API ──────────────────

    private fun executeType(text: String): ExecutionResult {
        val service = ensureService() ?: return ExecutionResult(false, "Service unavailable")
        val root = service.rootInActiveWindow ?: return ExecutionResult(false, "No active window")

        // Strategy 1: focused input field
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null) {
            if (setNodeTextOrPaste(focused, text)) {
                return ExecutionResult(true, "Typed into focused field")
            }
        }

        // Strategy 2: search the tree for an editable node
        val editable = findEditableNode(root)
        if (editable != null) {
            editable.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            editable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            if (setNodeTextOrPaste(editable, text)) {
                return ExecutionResult(true, "Typed into editable field")
            }
        }

        return ExecutionResult(false, "No editable text field found")
    }

    private fun setNodeTextOrPaste(node: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            return true
        }
        // Fallback: copy to clipboard and paste into node
        executeCopy(text)
        return node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
    }

    private fun findEditableNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable && node.isEnabled) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findEditableNode(child)
            if (found != null) return found
        }
        return null
    }

    private suspend fun executeSelectTextSuspend(action: Action): ExecutionResult {
        val syncResult = trySelectFocusedNodeText()
        if (syncResult.success) return syncResult
        // Fallback: long press at coordinates to trigger Android text selection handles
        if (action.normalizedX != null && action.normalizedY != null) {
            return executeLongPressSuspend(resolveX(action), resolveY(action), 800)
        }
        return syncResult
    }

    private fun executeSelectTextSync(action: Action): ExecutionResult {
        val syncResult = trySelectFocusedNodeText()
        if (syncResult.success) return syncResult
        if (action.normalizedX != null && action.normalizedY != null) {
            return performGestureSync(buildTapPath(resolveX(action), resolveY(action)), 800L, "Long-pressed to select text")
        }
        return syncResult
    }

    private fun trySelectFocusedNodeText(): ExecutionResult {
        val service = ensureService() ?: return ExecutionResult(false, "Service unavailable")
        val root = service.rootInActiveWindow ?: return ExecutionResult(false, "No active window")
        val target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findEditableNode(root)
            ?: return ExecutionResult(false, "No text node to select")
        val currentText = target.text?.toString().orEmpty()
        if (currentText.isEmpty()) return ExecutionResult(false, "Text field is empty")
        val args = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, currentText.length)
        }
        val ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args)
        return ExecutionResult(ok, if (ok) "Selected all text (${currentText.length} chars)" else "Could not select text")
    }

    // ─── System Keys, App Launch & Clipboard ────────────────────────────

    private fun executePress(key: String): ExecutionResult {
        val service = ensureService() ?: return ExecutionResult(false, "Service unavailable")
        val normalizedKey = key.lowercase(Locale.ROOT).trim()

        if (normalizedKey == "enter" || normalizedKey == "search" || normalizedKey == "submit") {
            val root = service.rootInActiveWindow
            val focused = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val ok = focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                if (ok) return ExecutionResult(true, "Pressed IME Enter")
            }
            return ExecutionResult(false, "Could not trigger IME Enter on focused field")
        }

        val globalAction = when (normalizedKey) {
            "back" -> AccessibilityService.GLOBAL_ACTION_BACK
            "home" -> AccessibilityService.GLOBAL_ACTION_HOME
            "recent", "recents", "overview" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            "power", "lock" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN
            } else {
                AccessibilityService.GLOBAL_ACTION_POWER_DIALOG
            }
            "notifications" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
            else -> return ExecutionResult(false, "Unknown key: $key")
        }
        return try {
            val ok = service.performGlobalAction(globalAction)
            ExecutionResult(ok, if (ok) "Pressed: $key" else "Failed to press: $key")
        } catch (e: Exception) {
            ExecutionResult(false, e.message ?: "Error")
        }
    }

    private fun executeLaunch(packageOrName: String): ExecutionResult {
        val query = packageOrName.trim()
        if (query.isEmpty()) return ExecutionResult(false, "Empty app name or package")

        return try {
            val pm = context.packageManager
            val resolvedPackage = resolvePackageName(query)

            val directIntent = pm.getLaunchIntentForPackage(resolvedPackage)
            if (directIntent != null) {
                directIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                context.startActivity(directIntent)
                return ExecutionResult(true, "Launched: $resolvedPackage")
            }

            // Fallback: search installed launcher apps by display label (e.g., "Telegram", "YouTube", "Sozlamalar")
            val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            val apps = pm.queryIntentActivities(mainIntent, 0)
            val match = apps.firstOrNull { info ->
                val label = info.loadLabel(pm)?.toString()?.lowercase(Locale.ROOT).orEmpty()
                val pkg = info.activityInfo.packageName.lowercase(Locale.ROOT)
                val q = query.lowercase(Locale.ROOT)
                label == q || label.contains(q) || pkg.contains(q)
            }
            if (match != null) {
                val launchIntent = pm.getLaunchIntentForPackage(match.activityInfo.packageName)
                if (launchIntent != null) {
                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                    context.startActivity(launchIntent)
                    return ExecutionResult(true, "Launched: ${match.loadLabel(pm)} (${match.activityInfo.packageName})")
                }
            }

            ExecutionResult(false, "App not found: $query")
        } catch (e: Exception) {
            ExecutionResult(false, "Launch error: ${e.message}")
        }
    }

    private fun resolvePackageName(input: String): String {
        if (input.contains('.')) return input
        return COMMON_APPS[input.lowercase(Locale.ROOT)] ?: input
    }

    private fun executeCopy(text: String): ExecutionResult {
        return try {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Agentra", text))
            ExecutionResult(true, "Copied to clipboard")
        } catch (e: Exception) {
            ExecutionResult(false, "Clipboard error: ${e.message}")
        }
    }

    private fun hideOverlayDelayed(delayMs: Long = 800) {
        handler.postDelayed({ actionOverlay?.hide() }, delayMs)
    }

    // ─── ActionOverlayView (floating indicator at the tap point) ────────

    inner class ActionOverlayView(context: Context) : FrameLayout(context) {
        private val textView = TextView(context).apply {
            textSize = 14f
            setTextColor(ContextCompat.getColor(context, R.color.primary))
            setBackgroundColor(0xCC000000.toInt())
            setPadding(24, 12, 24, 12)
        }
        private val circleView = View(context).apply {
            setBackgroundResource(R.drawable.ic_action_circle)
        }

        init {
            addView(circleView, LayoutParams(80, 80))
            addView(textView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            visibility = GONE
        }

        fun showAction(actionType: String, x: Int, y: Int) {
            textView.text = actionType
            textView.x = (x + 50).toFloat()
            textView.y = (y - 30).toFloat()
            circleView.x = (x - 40).toFloat()
            circleView.y = (y - 40).toFloat()
            visibility = VISIBLE
            alpha = 1f
            animate().alpha(0.7f).setDuration(300).start()
        }

        fun hide() {
            animate().alpha(0f).setDuration(200).withEndAction { visibility = GONE }.start()
        }
    }

    // ─── Data types ─────────────────────────────────────────────────────

    data class ExecutionResult(
        val success: Boolean,
        val message: String = "",
        val requiresUserInput: Boolean = false
    )

    data class Action(
        val type: ActionType,
        val x: Int? = null,
        val y: Int? = null,
        val normalizedX: Float? = null,
        val normalizedY: Float? = null,
        val text: String? = null,
        val key: String? = null,
        val packageName: String? = null,
        val duration: Int? = null,
        val direction: String? = null,
        val params: Map<String, Any?> = emptyMap()
    )

    enum class ActionType {
        TAP, DOUBLE_TAP, LONG_PRESS, SWIPE, DRAG, TYPE,
        PRESS, LAUNCH, WAIT, SCROLL, HOVER, SELECT_TEXT,
        COPY, FINISHED, CALL_USER
    }

    companion object {
        private val COMMON_APPS = mapOf(
            "whatsapp" to "com.whatsapp",
            "telegram" to "org.telegram.messenger",
            "chrome" to "com.android.chrome",
            "youtube" to "com.google.android.youtube",
            "settings" to "com.android.settings",
            "sozlamalar" to "com.android.settings",
            "настройки" to "com.android.settings",
            "gmail" to "com.google.android.gm",
            "maps" to "com.google.android.apps.maps",
            "camera" to "com.android.camera",
            "messages" to "com.google.android.apps.messaging",
            "phone" to "com.google.android.dialer",
            "instagram" to "com.instagram.android",
            "play store" to "com.android.vending"
        )
    }
}
