package app.linkflow.android.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import app.linkflow.android.LinkFlowApp
import app.linkflow.android.data.ClipboardHelper
import app.linkflow.android.data.Protocol
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * PC からのリモート操作（タップ・長押し・スワイプ・ナビゲーション・文字入力）を
 * ADB 不要で実行するためのユーザー補助サービス。
 */
class LinkFlowAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: LinkFlowAccessibilityService? = null
            private set

        /**
         * ユーザー補助サービスがシステム設定で有効化されているか判定する。
         */
        fun isServiceEnabled(context: Context): Boolean {
            if (instance != null) return true
            val enabledRaw = runCatching {
                Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                )
            }.getOrNull() ?: return false

            val expectedFull = ComponentName(context, LinkFlowAccessibilityService::class.java).flattenToString()
            val expectedShort = "${context.packageName}/${LinkFlowAccessibilityService::class.java.name}"
            return enabledRaw.split(':').any { entry ->
                val trimmed = entry.trim()
                trimmed.equals(expectedFull, ignoreCase = true) ||
                    trimmed.equals(expectedShort, ignoreCase = true) ||
                    trimmed.endsWith("/.${LinkFlowAccessibilityService::class.java.simpleName}", ignoreCase = true) &&
                    trimmed.startsWith("${context.packageName}/", ignoreCase = true)
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val cursorLock = Any()

    private var isCursorActive = false
    private var cursorX = 0f
    private var cursorY = 0f
    private var cursorOverlayView: View? = null
    private var cursorLayoutParams: WindowManager.LayoutParams? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        hideSeamlessCursor()
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        hideSeamlessCursor()
        if (instance === this) instance = null
        super.onDestroy()
    }

    /**
     * Phase 4: シームレスカーソルの表示状態と開始辺を更新する。
     */
    fun updateSeamlessCursorState(active: Boolean, side: String) {
        if (!active) {
            hideSeamlessCursor()
            return
        }
        val normalizedSide = Protocol.normalizeCursorSide(side)
        val (screenW, screenH) = getRealScreenSize()
        val maxX = (screenW - 1).coerceAtLeast(1).toFloat()
        val maxY = (screenH - 1).coerceAtLeast(1).toFloat()

        mainHandler.post {
            val wasInactive = synchronized(cursorLock) {
                val inactive = !isCursorActive || cursorOverlayView == null
                if (inactive) {
                    cursorX = if (normalizedSide == Protocol.CURSOR_SIDE_LEFT) {
                        (screenW * 0.12f).coerceIn(24f, maxX)
                    } else {
                        (screenW * 0.88f).coerceIn(24f, maxX)
                    }
                    cursorY = (screenH * 0.5f).coerceIn(24f, maxY)
                    isCursorActive = true
                }
                inactive
            }
            if (wasInactive) {
                showOrUpdateCursorOverlayLocked()
            } else {
                updateCursorOverlayPosition()
            }
        }
    }

    /**
     * Phase 4: シームレスカーソルのオーバーレイを即座に非表示にして破棄する。
     */
    fun hideSeamlessCursor() {
        synchronized(cursorLock) {
            isCursorActive = false
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            removeCursorOverlayOnMain()
        } else {
            mainHandler.post { removeCursorOverlayOnMain() }
        }
    }

    /**
     * Phase 4: PC から受信したシームレスカーソル操作イベントを実行する。
     */
    fun handleSeamlessCursorEvent(
        event: Protocol.SeamlessCursorEvent,
        clipboardHelper: ClipboardHelper? = (applicationContext as? LinkFlowApp)?.clipboardHelper,
    ): Boolean {
        return when (event) {
            is Protocol.SeamlessCursorEvent.Move -> {
                val (screenW, screenH) = getRealScreenSize()
                val maxX = (screenW - 1).coerceAtLeast(1).toFloat()
                val maxY = (screenH - 1).coerceAtLeast(1).toFloat()
                val scale = (resources.displayMetrics.density * 0.75f).coerceAtLeast(1.2f)
                synchronized(cursorLock) {
                    cursorX = (cursorX + event.dx * scale).coerceIn(0f, maxX)
                    cursorY = (cursorY + event.dy * scale).coerceIn(0f, maxY)
                }
                mainHandler.post { updateCursorOverlayPosition() }
                true
            }
            is Protocol.SeamlessCursorEvent.Click -> {
                val (x, y) = currentCursorPosition()
                val path = Path().apply { moveTo(x, y) }
                val durationMs = if (event.button == "right") 550L else 50L
                dispatchSingleStroke(path, durationMs = durationMs)
            }
            is Protocol.SeamlessCursorEvent.Scroll -> {
                if (event.dy == 0) return true
                val (x, y) = currentCursorPosition()
                val (_, screenH) = getRealScreenSize()
                val maxY = (screenH - 1).coerceAtLeast(2).toFloat()
                val rawDelta = event.dy.toFloat() * 1.5f
                val minSwipePx = 60f
                val signedDelta = if (abs(rawDelta) < minSwipePx) {
                    if (event.dy > 0) minSwipePx else -minSwipePx
                } else {
                    rawDelta
                }
                val clampedDelta = signedDelta.coerceIn(-screenH * 0.45f, screenH * 0.45f)

                var startY = y - clampedDelta / 2f
                var endY = y + clampedDelta / 2f
                if (startY < 1f) {
                    endY += (1f - startY)
                    startY = 1f
                } else if (startY > maxY - 1f) {
                    endY -= (startY - (maxY - 1f))
                    startY = maxY - 1f
                }
                if (endY < 1f) {
                    startY += (1f - endY)
                    endY = 1f
                } else if (endY > maxY - 1f) {
                    startY -= (endY - (maxY - 1f))
                    endY = maxY - 1f
                }
                startY = startY.coerceIn(1f, maxY - 1f)
                endY = endY.coerceIn(1f, maxY - 1f)

                val path = Path().apply {
                    moveTo(x, startY)
                    lineTo(x, endY)
                }
                dispatchSingleStroke(path, durationMs = 220L)
            }
            is Protocol.SeamlessCursorEvent.TextInput -> {
                executeTextInput(event.text, clipboardHelper)
            }
            is Protocol.SeamlessCursorEvent.Key -> {
                when (event.key) {
                    "back", "home", "recents" -> executeGlobalAction(event.key)
                    "enter" -> executeEnterKey()
                    "backspace" -> executeBackspaceKey()
                    else -> false
                }
            }
        }
    }

    private fun currentCursorPosition(): Pair<Float, Float> {
        val (screenW, screenH) = getRealScreenSize()
        val maxX = (screenW - 1).coerceAtLeast(1).toFloat()
        val maxY = (screenH - 1).coerceAtLeast(1).toFloat()
        return synchronized(cursorLock) {
            cursorX.coerceIn(0f, maxX) to cursorY.coerceIn(0f, maxY)
        }
    }

    private fun showOrUpdateCursorOverlayLocked() {
        val wm = getSystemService(WindowManager::class.java) ?: return
        val sizePx = (32f * resources.displayMetrics.density).roundToInt().coerceAtLeast(32)
        val halfPx = sizePx / 2f
        val (x, y) = currentCursorPosition()

        val existing = cursorOverlayView
        val existingParams = cursorLayoutParams
        if (existing != null && existingParams != null) {
            existingParams.x = (x - halfPx).roundToInt()
            existingParams.y = (y - halfPx).roundToInt()
            runCatching { wm.updateViewLayout(existing, existingParams) }
            return
        }

        val view = CursorOverlayView(this, sizePx)
        val params = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = (x - halfPx).roundToInt()
            this.y = (y - halfPx).roundToInt()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        val added = runCatching {
            wm.addView(view, params)
            true
        }.getOrDefault(false)
        if (added) {
            cursorOverlayView = view
            cursorLayoutParams = params
        }
    }

    private fun updateCursorOverlayPosition() {
        val active = synchronized(cursorLock) { isCursorActive }
        if (!active) return
        val view = cursorOverlayView
        val params = cursorLayoutParams
        if (view == null || params == null) {
            showOrUpdateCursorOverlayLocked()
            return
        }
        val wm = getSystemService(WindowManager::class.java) ?: return
        val halfPx = params.width / 2f
        val (x, y) = currentCursorPosition()
        params.x = (x - halfPx).roundToInt()
        params.y = (y - halfPx).roundToInt()
        runCatching { wm.updateViewLayout(view, params) }
    }

    private fun removeCursorOverlayOnMain() {
        val view = cursorOverlayView ?: run {
            cursorLayoutParams = null
            return
        }
        val wm = getSystemService(WindowManager::class.java)
        runCatching {
            wm?.removeViewImmediate(view)
        }
        cursorOverlayView = null
        cursorLayoutParams = null
    }

    private class CursorOverlayView(
        context: Context,
        private val sizePx: Int,
    ) : View(context) {
        private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(110, 0, 0, 0)
            style = Paint.Style.FILL
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(239, 68, 68)
            style = Paint.Style.FILL
        }
        private val centerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = sizePx / 2f
            val cy = sizePx / 2f
            val outerRadius = (sizePx * 0.44f).coerceAtLeast(4f)
            canvas.drawCircle(cx, cy + 1.5f, outerRadius, shadowPaint)
            canvas.drawCircle(cx, cy, outerRadius, borderPaint)
            canvas.drawCircle(cx, cy, outerRadius * 0.76f, dotPaint)
            canvas.drawCircle(cx, cy, (outerRadius * 0.22f).coerceAtLeast(1.5f), centerPaint)
        }
    }

    /**
     * PC から指示されたスマホ操作コマンドを実行する。
     */
    fun executeCommand(
        command: Protocol.PhoneControlCommand,
        clipboardHelper: ClipboardHelper? = (applicationContext as? LinkFlowApp)?.clipboardHelper,
    ): Boolean {
        return when (command) {
            is Protocol.PhoneControlCommand.Tap -> {
                val (x, y) = ratioToPixel(command.xRatio, command.yRatio)
                val path = Path().apply { moveTo(x, y) }
                dispatchSingleStroke(path, durationMs = 50L)
            }
            is Protocol.PhoneControlCommand.LongPress -> {
                val (x, y) = ratioToPixel(command.xRatio, command.yRatio)
                val path = Path().apply { moveTo(x, y) }
                dispatchSingleStroke(path, durationMs = command.durationMs.coerceIn(300L, 5_000L))
            }
            is Protocol.PhoneControlCommand.Swipe -> {
                val (sx, sy) = ratioToPixel(command.startXRatio, command.startYRatio)
                val (ex, ey) = ratioToPixel(command.endXRatio, command.endYRatio)
                val path = Path().apply {
                    moveTo(sx, sy)
                    lineTo(ex, ey)
                }
                dispatchSingleStroke(path, durationMs = command.durationMs.coerceIn(50L, 5_000L))
            }
            is Protocol.PhoneControlCommand.GlobalAction -> executeGlobalAction(command.command)
            is Protocol.PhoneControlCommand.TextInput -> executeTextInput(command.text, clipboardHelper)
        }
    }

    private fun ratioToPixel(xRatio: Float, yRatio: Float): Pair<Float, Float> {
        val (width, height) = getRealScreenSize()
        val maxX = (width - 1).coerceAtLeast(1).toFloat()
        val maxY = (height - 1).coerceAtLeast(1).toFloat()
        val x = (xRatio.coerceIn(0f, 1f) * maxX).coerceIn(0f, maxX)
        val y = (yRatio.coerceIn(0f, 1f) * maxY).coerceIn(0f, maxY)
        return x to y
    }

    private fun getRealScreenSize(): Pair<Int, Int> {
        val wm = getSystemService(WindowManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            if (bounds.width() > 0 && bounds.height() > 0) {
                return bounds.width() to bounds.height()
            }
        }
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay?.getRealMetrics(metrics)
        val w = metrics.widthPixels.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels.coerceAtLeast(1)
        val h = metrics.heightPixels.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels.coerceAtLeast(1)
        return w to h
    }

    private fun dispatchSingleStroke(path: Path, durationMs: Long): Boolean {
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return runOnMainSync {
            runCatching {
                dispatchGesture(gesture, null, null)
            }.getOrDefault(false)
        }
    }

    private fun executeGlobalAction(command: String): Boolean {
        val actionId = when (command) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "lock_screen" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    GLOBAL_ACTION_LOCK_SCREEN
                } else {
                    return false
                }
            }
            else -> return false
        }
        return runOnMainSync {
            runCatching { performGlobalAction(actionId) }.getOrDefault(false)
        }
    }

    private fun executeTextInput(text: String, clipboardHelper: ClipboardHelper?): Boolean {
        if (text.isEmpty()) return false
        return runOnMainSync {
            val focusedNode = findFocusedEditableNode()
            if (focusedNode != null) {
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                }
                val setOk = runCatching {
                    focusedNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                }.getOrDefault(false)
                if (setOk) {
                    return@runOnMainSync true
                }
            }

            // ACTION_SET_TEXT 非対応欄ではクリップボードへコピーして貼り付けを試行する
            clipboardHelper?.applyRemoteText(text)
            if (focusedNode != null) {
                val pasteOk = runCatching {
                    focusedNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                }.getOrDefault(false)
                if (pasteOk) return@runOnMainSync true
            }
            clipboardHelper != null
        }
    }

    private fun executeEnterKey(): Boolean = runOnMainSync {
        val focusedNode = findFocusedEditableNode() ?: findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: return@runOnMainSync false

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val enterActionId = AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
            val supportsImeEnter = focusedNode.actionList.any { it.id == enterActionId }
            if (supportsImeEnter) {
                val ok = runCatching { focusedNode.performAction(enterActionId) }.getOrDefault(false)
                if (ok) return@runOnMainSync true
            }
        }

        if (isEditableOrAcceptsText(focusedNode)) {
            val currentText = readEditableNodeText(focusedNode)
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "$currentText\n")
            }
            val setOk = runCatching {
                focusedNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            }.getOrDefault(false)
            if (setOk) return@runOnMainSync true
        }

        runCatching { focusedNode.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
    }

    private fun executeBackspaceKey(): Boolean = runOnMainSync {
        val focusedNode = findFocusedEditableNode() ?: return@runOnMainSync false
        val currentText = readEditableNodeText(focusedNode)
        if (currentText.isEmpty()) return@runOnMainSync true

        val selStart = focusedNode.textSelectionStart
        val selEnd = focusedNode.textSelectionEnd
        val (newText, newCursor) = if (selStart in 0..currentText.length && selEnd in 0..currentText.length) {
            val start = minOf(selStart, selEnd)
            val end = maxOf(selStart, selEnd)
            if (start != end) {
                currentText.removeRange(start, end) to start
            } else if (start > 0) {
                val prevStart = Character.offsetByCodePoints(currentText, start, -1)
                currentText.removeRange(prevStart, start) to prevStart
            } else {
                return@runOnMainSync true
            }
        } else {
            val prevStart = Character.offsetByCodePoints(currentText, currentText.length, -1)
            currentText.substring(0, prevStart) to prevStart
        }

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, newText)
        }
        val setOk = runCatching {
            focusedNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }.getOrDefault(false)
        if (setOk) {
            val selArgs = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, newCursor)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, newCursor)
            }
            runCatching { focusedNode.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs) }
        }
        setOk
    }

    private fun readEditableNodeText(node: AccessibilityNodeInfo): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.isShowingHintText) {
            return ""
        }
        return node.text?.toString().orEmpty()
    }

    private fun findFocusedEditableNode(): AccessibilityNodeInfo? {
        val direct = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (direct != null && isEditableOrAcceptsText(direct)) return direct

        val root = rootInActiveWindow
        if (root != null) {
            val fromRoot = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (fromRoot != null && isEditableOrAcceptsText(fromRoot)) return fromRoot
            val searched = searchEditableNode(root)
            if (searched != null) return searched
        }

        for (window in windows.orEmpty()) {
            val winRoot = window.root ?: continue
            val fromWinFocus = winRoot.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (fromWinFocus != null && isEditableOrAcceptsText(fromWinFocus)) return fromWinFocus
            val searched = searchEditableNode(winRoot)
            if (searched != null) return searched
        }
        return direct
    }

    private fun isEditableOrAcceptsText(node: AccessibilityNodeInfo): Boolean {
        if (node.isEditable) return true
        return node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }
    }

    private fun searchEditableNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isFocused && isEditableOrAcceptsText(node)) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val match = searchEditableNode(child)
            if (match != null) return match
        }
        return null
    }

    private fun runOnMainSync(action: () -> Boolean): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return action()
        }
        var result = false
        val latch = CountDownLatch(1)
        mainHandler.post {
            result = runCatching { action() }.getOrDefault(false)
            latch.countDown()
        }
        runCatching { latch.await(1_000L, TimeUnit.MILLISECONDS) }
        return result
    }
}
