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
    private val backgroundSession: PresentationBackgroundSession? = null,
    /** 「次へ」の 2 回押し待ちを確定するタイマー。delayMs 後に task を実行し、返した関数でキャンセルする（本番は main Looper の Handler） */
    private val scheduler: (delayMs: Long, task: Runnable) -> (() -> Unit) = { _, _ -> {} },
    /** 時刻（ミリ秒、単調増加）。テストで差し替える */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    /** POINTER: 表示した、POINTER_OFF: 出しっぱなしのポインターを押下で消した（短く 2 回）、SLIDE: 前へ/次へを送った */
    enum class Haptic { POINTER, POINTER_OFF, SLIDE }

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

    /** LinkFlow が裏にいる間の音量ボタン操作を受け付けているか */
    private val _backgroundActive = MutableStateFlow(false)
    val backgroundActive: StateFlow<Boolean> = _backgroundActive.asStateFlow()

    private val _haptics = MutableSharedFlow<Haptic>(extraBufferCapacity = 8)
    val haptics: SharedFlow<Haptic> = _haptics.asSharedFlow()

    private val lock = Any()
    private var touchDown = false
    private var bgPointerOn = false
    private val pointerGesture = PointerPressGesture()
    private val nextGesture = DoublePressGesture()
    private var pendingCancel: (() -> Unit)? = null

    /** 発表の画面が表示されたら true、離れたら false。離れるときはポインターを必ず止める */
    fun setScreenOpen(open: Boolean) {
        _screenOpen.value = open
        if (!open) {
            _capturing.value = null
            // 裏の操作中に Activity だけ破棄されても、裏の操作は止めない（戻ったときに onStart で止める）
            if (!_backgroundActive.value) forceStop()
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
            bgPointerOn = false
            pointerGesture.clear()
        }
        refreshPointer()
        // 「次へ」の 2 回押し待ちが残っていれば、期限を待たず「次へ」として送る
        dispatchNext(nextGesture.flushNow())
        scheduleNextFlush()
    }

    private fun refreshPointer() {
        val shouldBeActive = synchronized(lock) { touchDown || pointerGesture.isActive || bgPointerOn } && tracker.isSupported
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

    /**
     * 発表の画面を開いたままアプリが裏に回ったとき（MainActivity.onStop）に呼ぶ。
     * 音量ボタンでの裏の操作を始められたら true。始められない（設定 OFF・未ペアリング・発表の画面でない）ときは false。
     */
    fun startBackground(): Boolean {
        val session = backgroundSession ?: return false
        if (!_screenOpen.value || !settings.backgroundControlEnabled || !isPaired()) return false
        if (_backgroundActive.value) return true
        // 画面側の押下状態は持ち越さない
        forceStop()
        _capturing.value = null
        if (!session.start()) return false
        _backgroundActive.value = true
        return true
    }

    /** 裏の操作を止める。ポインターが表示中なら止めて laser_stop を送る。戻ってきたとき・通知の終了で呼ぶ */
    fun stopBackground() {
        if (!_backgroundActive.value) return
        _backgroundActive.value = false
        backgroundSession?.stop()
        forceStop()
    }

    /** 裏の音量ボタン操作。送れない（未ペアリング・未接続）ときは何もしない */
    internal fun handleBackgroundAction(action: BackgroundVolumeGesture.Action) {
        if (!_backgroundActive.value || !isPaired()) return
        when (action) {
            BackgroundVolumeGesture.Action.TOGGLE_POINTER -> {
                if (!tracker.isSupported) return
                synchronized(lock) { bgPointerOn = !bgPointerOn }
                refreshPointer()
                backgroundSession?.vibrate(
                    if (_pointerActive.value) {
                        PresentationBackgroundSession.Vibe.POINTER_ON
                    } else {
                        PresentationBackgroundSession.Vibe.POINTER_OFF
                    },
                )
            }
            BackgroundVolumeGesture.Action.NEXT, BackgroundVolumeGesture.Action.PREV -> {
                backgroundSession?.vibrate(PresentationBackgroundSession.Vibe.SLIDE)
                runCatching {
                    pcClient.sendRemoteInputAsync(
                        Protocol.RemoteInputCommand.KeyPress(
                            if (action == BackgroundVolumeGesture.Action.NEXT) "right" else "left",
                        ),
                    )
                }
            }
        }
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

    /** 本体ボタンの割り当てを初期設定（ポインター＝音量−、次へ＝音量＋、前へ＝割り当てなし）に戻す */
    fun resetBindings() {
        saveBindings(PresentationKeys.defaultBindings())
        _capturing.value = null
    }

    private fun saveBindings(value: KeyBindings) {
        settings.bindings = value
        _bindings.value = value
        // 割り当てが変わったら 2 回押し待ちは打ち切る（保留中の「次へ」は送る）
        dispatchNext(nextGesture.flushNow())
        scheduleNextFlush()
    }

    private fun dispatchNext(actions: List<DoublePressGesture.Action>) {
        actions.forEach { sendSlide(next = it == DoublePressGesture.Action.NEXT) }
    }

    /** 保留中の「次へ」があれば、確定する時刻に tick するタイマーを張り直す */
    private fun scheduleNextFlush() {
        pendingCancel?.invoke()
        pendingCancel = null
        val at = nextGesture.pendingFlushAtMs() ?: return
        pendingCancel = scheduler((at - clock()).coerceAtLeast(1L)) {
            pendingCancel = null
            dispatchNext(nextGesture.tick(clock()))
            scheduleNextFlush()
        }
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
                // 繰り返し信号（repeatCount > 0）は無視する。短押し/長押しの判定は PointerPressGesture
                val down = action == ACTION_DOWN && repeatCount == 0
                if (down || action == ACTION_UP) {
                    val wasActive = _pointerActive.value
                    val result = synchronized(lock) { pointerGesture.onKey(keyCode, down, clock()) }
                    refreshPointer()
                    // 出しっぱなしを押下で消したときは、裏と同じく短く 2 回振動する
                    if (result.toggledOff && wasActive && !_pointerActive.value) {
                        _haptics.tryEmit(Haptic.POINTER_OFF)
                    }
                }
            }
            PresentationAction.PREV -> {
                if (action == ACTION_DOWN && repeatCount == 0) sendSlide(next = false)
            }
            PresentationAction.NEXT -> {
                if (action == ACTION_DOWN && repeatCount == 0) {
                    if (_bindings.value.prev == PresentationKeys.NONE) {
                        // 前へが割り当てなし: 350ms 以内の 2 回押しで前へ。1 回目は待ってから送る
                        dispatchNext(nextGesture.onPress(clock()))
                        scheduleNextFlush()
                    } else {
                        sendSlide(next = true)
                    }
                }
            }
        }
        // シャッターを含め、DOWN / UP / repeat とも消費する（カメラアプリの起動や音量表示を防ぐ）
        return true
    }
}
