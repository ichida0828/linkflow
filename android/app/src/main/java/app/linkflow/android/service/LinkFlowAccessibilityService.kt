package app.linkflow.android.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import app.linkflow.android.LinkFlowApp
import app.linkflow.android.data.ClipboardHelper
import app.linkflow.android.data.Protocol
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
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
