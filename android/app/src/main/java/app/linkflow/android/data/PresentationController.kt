package app.linkflow.android.data

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 発表モード（スマホをレーザーポインターに）の状態と操作をまとめる。
 * 画面（Compose）と MainActivity.dispatchKeyEvent の間の受け渡しに使う。
 * 発表の画面が開いている間だけ本体ボタンを横取りする。
 */
class PresentationController(
    private val pcClient: PcClient,
    val settings: PresentationSettings,
    private val isPaired: () -> Boolean,
    private val tracker: LaserPointerTracker,
) {
    enum class Haptic { POINTER, SLIDE }

    // KeyEvent.ACTION_DOWN / ACTION_UP と同じ値（MainActivity から渡される action と比べる）
    companion object {
        const val ACTION_DOWN = 0
        const val ACTION_UP = 1
        private const val KEY_BACK = PresentationKeys.KEYCODE_BACK
    }

    val isSensorSupported: Boolean get() = tracker.isSupported

    private val _screenOpen = MutableStateFlow(false)
    val screenOpen: StateFlow<Boolean> = _screenOpen.asStateFlow()

    private val _bindings = MutableStateFlow(settings.bindings)
    val bindings: StateFlow<KeyBindings> = _bindings.asStateFlow()

    /** 割り当て待ちの操作（null なら待っていない） */
    private val _capturing = MutableStateFlow<PresentationAction?>(null)
    val capturing: StateFlow<PresentationAction?> = _capturing.asStateFlow()

    private val _pointerActive = MutableStateFlow(false)
    val pointerActive: StateFlow<Boolean> = _pointerActive.asStateFlow()

    private val _haptics = MutableSharedFlow<Haptic>(extraBufferCapacity = 8)
    val haptics: SharedFlow<Haptic> = _haptics.asSharedFlow()

    private val lock = Any()
    private var touchDown = false
    private val keyState = PointerKeyState()

    /** 発表の画面が表示されたら true、離れたら false。離れるときはポインターを必ず止める */
    fun setScreenOpen(open: Boolean) {
        _screenOpen.value = open
        if (!open) {
            _capturing.value = null
            forceStop()
        }
    }

    /** 画面の「押している間ポインター」領域のタッチ状態 */
    fun setTouchPressed(pressed: Boolean) {
        synchronized(lock) { touchDown = pressed }
        refreshPointer()
    }

    /** 画面を離れたとき・アプリがバックグラウンドに行ったときに、ポインターを確実に止める */
    fun forceStop() {
        synchronized(lock) {
            touchDown = false
            keyState.clear()
        }
        refreshPointer()
    }

    private fun refreshPointer() {
        val shouldBeActive = synchronized(lock) { touchDown || keyState.isActive } && tracker.isSupported
        if (shouldBeActive == _pointerActive.value) return
        _pointerActive.value = shouldBeActive
        if (shouldBeActive) {
            _haptics.tryEmit(Haptic.POINTER)
            pcClient.sendRemoteInputAsync(Protocol.RemoteInputCommand.LaserStart(settings.displayTarget))
            tracker.start(settings.sensitivityDeg)
        } else {
            tracker.stop()
            pcClient.sendRemoteInputAsync(Protocol.RemoteInputCommand.LaserStop)
        }
    }

    fun sendSlide(next: Boolean) {
        if (!isPaired()) return
        _haptics.tryEmit(Haptic.SLIDE)
        pcClient.sendRemoteInputAsync(Protocol.RemoteInputCommand.KeyPress(if (next) "right" else "left"))
    }

    fun startCapture(action: PresentationAction) {
        _capturing.value = action
    }

    fun cancelCapture() {
        _capturing.value = null
    }

    /** 割り当てを外す（割り当てなし）。割り当て待ちの操作に対して使う */
    fun clearBinding(action: PresentationAction) {
        saveBindings(PresentationKeys.assign(_bindings.value, action, PresentationKeys.NONE))
        _capturing.value = null
    }

    private fun saveBindings(value: KeyBindings) {
        settings.bindings = value
        _bindings.value = value
    }

    /**
     * MainActivity.dispatchKeyEvent から呼ぶ。処理した（消費する）ときは true。
     * 発表の画面を開いていないときは常に false（音量キーなどは今までどおり）。
     */
    fun handleKeyEvent(keyCode: Int, action: Int, repeatCount: Int): Boolean {
        if (!_screenOpen.value) return false

        // 割り当て待ち: どのキーも記録して消費する（戻るはキャンセル）
        val capturing = _capturing.value
        if (capturing != null) {
            if (keyCode == KEY_BACK) {
                if (action == ACTION_DOWN) _capturing.value = null
                return true
            }
            if (action == ACTION_DOWN && repeatCount == 0 && keyCode > 0) {
                saveBindings(PresentationKeys.assign(_bindings.value, capturing, keyCode))
                _capturing.value = null
            }
            return true
        }

        val mapped = PresentationKeys.actionFor(_bindings.value, keyCode) ?: return false
        when (mapped) {
            PresentationAction.POINTER -> {
                if (action == ACTION_DOWN && repeatCount == 0) {
                    synchronized(lock) { keyState.onKey(keyCode, down = true) }
                    refreshPointer()
                } else if (action == ACTION_UP) {
                    synchronized(lock) { keyState.onKey(keyCode, down = false) }
                    refreshPointer()
                }
            }
            PresentationAction.NEXT, PresentationAction.PREV -> {
                if (action == ACTION_DOWN && repeatCount == 0) {
                    sendSlide(mapped == PresentationAction.NEXT)
                }
            }
        }
        // シャッターを含め、DOWN / UP / repeat とも消費する（カメラアプリの起動や音量表示を防ぐ）
        return true
    }
}
