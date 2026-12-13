package app.linkflow.android.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import app.linkflow.android.data.OverlayPlacement
import app.linkflow.android.data.PresentationBackgroundUi
import app.linkflow.android.data.PresentationSettings
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 発表モードで、別のアプリ（原稿など）の上に重ねる操作ボタン。
 * 上から「つまみ（ドラッグで移動）」「前へ」「ポインター（押している間だけ点が出る）」「次へ」を縦に並べる。
 * 画面の右端（または左端）に寄せ、少し透けさせて下のアプリを読めるようにする。
 * 窓はフォーカスを取らず、ボタンの外のタッチは下のアプリにそのまま届く。
 */
class PresentationOverlay(
    private val context: Context,
    private val settings: PresentationSettings,
    private val onPointer: (pressed: Boolean) -> Unit,
    private val onSlide: (next: Boolean) -> Unit,
) : PresentationBackgroundUi {
    private val windowManager = context.getSystemService(WindowManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var root: View? = null
    private var params: WindowManager.LayoutParams? = null
    private var pointerDown = false

    override fun canShow(): Boolean = Settings.canDrawOverlays(context)

    override fun show(): Boolean {
        if (!canShow()) return false
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { show() }
            return true
        }
        if (root != null) return true
        return runCatching { attach() }.isSuccess
    }

    override fun hide() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { hide() }
            return
        }
        releasePointer()
        val view = root ?: return
        root = null
        params = null
        runCatching { windowManager.removeViewImmediate(view) }
    }

    private fun dp(value: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, context.resources.displayMetrics).roundToInt()

    private fun screenSize(): Pair<Int, Int> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = windowManager.currentWindowMetrics.bounds
            return b.width() to b.height()
        }
        val m = context.resources.displayMetrics
        return m.widthPixels to m.heightPixels
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attach() {
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(6f), dp(4f), dp(6f), dp(8f))
            background = GradientDrawable().apply {
                cornerRadius = dp(28f).toFloat()
                setColor(0xE01C1C22.toInt())
            }
        }

        // つまみ：ここをドラッグして位置を動かす
        val handle = FrameLayout(context).apply {
            contentDescription = "ボタンの位置を動かす"
            addView(
                View(context).apply {
                    background = GradientDrawable().apply {
                        cornerRadius = dp(2f).toFloat()
                        setColor(0x99FFFFFF.toInt())
                    }
                },
                FrameLayout.LayoutParams(dp(24f), dp(4f), Gravity.CENTER),
            )
        }
        panel.addView(handle, LinearLayout.LayoutParams(dp(56f), dp(22f)))

        val prev = slideButton("前へ", "前へ（スライドを戻す）") { onSlide(false) }
        panel.addView(prev, LinearLayout.LayoutParams(dp(56f), dp(44f)))

        val pointer = View(context).apply {
            contentDescription = "押している間ポインターを表示"
            background = pointerBackground(pressed = false)
        }
        panel.addView(
            pointer,
            LinearLayout.LayoutParams(dp(56f), dp(56f)).apply { setMargins(0, dp(6f), 0, dp(6f)) },
        )

        val next = slideButton("次へ", "次へ（スライドを送る）") { onSlide(true) }
        panel.addView(next, LinearLayout.LayoutParams(dp(56f), dp(44f)))

        pointer.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    pointerDown = true
                    v.background = pointerBackground(pressed = true)
                    vibrate(longArrayOf(0L, 35L))
                    onPointer(true)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.background = pointerBackground(pressed = false)
                    releasePointer()
                }
            }
            true
        }

        val onLeft = settings.overlayOnLeft
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                // 原稿を読んでいる間に画面が消えないようにする
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or (if (onLeft) Gravity.START else Gravity.END)
            x = dp(4f)
            y = 0
            alpha = 0.92f
            title = "LinkFlow 発表モード"
        }

        // 高さは大きさが決まってから合わせる
        panel.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val (_, screenH) = screenSize()
        lp.y = OverlayPlacement.yFor(settings.overlayYFraction, screenH, panel.measuredHeight)

        handle.setOnTouchListener(DragListener(panel))

        windowManager.addView(panel, lp)
        root = panel
        params = lp
    }

    private fun releasePointer() {
        if (!pointerDown) return
        pointerDown = false
        onPointer(false)
    }

    private fun slideButton(label: String, description: String, action: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            contentDescription = description
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            background = GradientDrawable().apply {
                cornerRadius = dp(14f).toFloat()
                setColor(0x33FFFFFF)
            }
            isClickable = true
            setOnClickListener {
                vibrate(longArrayOf(0L, 15L))
                action()
            }
        }

    private fun pointerBackground(pressed: Boolean): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (pressed) 0xFFFF5A5F.toInt() else 0xFFD93A40.toInt())
            setStroke(dp(if (pressed) 4f else 2f), if (pressed) 0xFFFFFFFF.toInt() else 0x80FFFFFF.toInt())
        }

    /** つまみのドラッグで上下に動かし、離した位置で左右どちらの端に寄せるかを決めて保存する */
    private inner class DragListener(private val panel: View) : View.OnTouchListener {
        private var startRawY = 0f
        private var startY = 0

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouch(v: View, event: MotionEvent): Boolean {
            val lp = params ?: return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawY = event.rawY
                    startY = lp.y
                }
                MotionEvent.ACTION_MOVE -> {
                    val (_, screenH) = screenSize()
                    val maxY = (screenH - panel.height).coerceAtLeast(0)
                    lp.y = (startY + (event.rawY - startRawY)).roundToInt().coerceIn(0, maxY)
                    runCatching { windowManager.updateViewLayout(panel, lp) }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val (screenW, screenH) = screenSize()
                    val moved = abs(event.rawY - startRawY) > 1f
                    val left = OverlayPlacement.snapToLeft(event.rawX, screenW)
                    if (left != settings.overlayOnLeft || moved) {
                        settings.overlayOnLeft = left
                        settings.overlayYFraction = OverlayPlacement.fractionFor(lp.y, screenH, panel.height)
                        lp.gravity = Gravity.TOP or (if (left) Gravity.START else Gravity.END)
                        runCatching { windowManager.updateViewLayout(panel, lp) }
                    }
                }
            }
            return true
        }
    }

    private fun vibrate(pattern: LongArray) {
        runCatching {
            val effect = VibrationEffect.createWaveform(pattern, -1)
            val vibrator: Vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            vibrator.vibrate(effect)
        }
    }
}
