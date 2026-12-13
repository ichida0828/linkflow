package app.linkflow.android.data

/** 発表モードで本体ボタンに割り当てる操作 */
enum class PresentationAction(val label: String) {
    POINTER("ポインター"),
    NEXT("次へ"),
    PREV("前へ"),
}

/** 各操作に割り当てた keyCode。割り当てなしは [PresentationKeys.NONE] */
data class KeyBindings(val pointer: Int, val next: Int, val prev: Int) {
    fun keyFor(action: PresentationAction): Int = when (action) {
        PresentationAction.POINTER -> pointer
        PresentationAction.NEXT -> next
        PresentationAction.PREV -> prev
    }

    fun with(action: PresentationAction, keyCode: Int): KeyBindings = when (action) {
        PresentationAction.POINTER -> copy(pointer = keyCode)
        PresentationAction.NEXT -> copy(next = keyCode)
        PresentationAction.PREV -> copy(prev = keyCode)
    }
}

/**
 * 本体ボタン（keyCode）と発表操作の対応づけ。Android API に依存しない純粋な処理。
 * keyCode の値は android.view.KeyEvent の定数と同じ（テストを JVM だけで動かすため直接持つ）。
 */
object PresentationKeys {
    const val NONE = -1
    const val KEYCODE_BACK = 4
    const val KEYCODE_VOLUME_UP = 24
    const val KEYCODE_VOLUME_DOWN = 25
    const val KEYCODE_CAMERA = 27
    const val KEYCODE_FOCUS = 80

    /**
     * 初期設定。裏にいるときの音量ボタン操作と同じ: 音量−＝ポインター、音量＋＝次へ、前へ＝割り当てなし
     * （前へが割り当てなしのときは、次へをすばやく 2 回押すと前へになる）。シャッターは手動で割り当てる。
     */
    fun defaultBindings(): KeyBindings = KeyBindings(
        pointer = KEYCODE_VOLUME_DOWN,
        next = KEYCODE_VOLUME_UP,
        prev = NONE,
    )

    /** シャッターは半押しで FOCUS、全押しで CAMERA が届く */
    fun isShutterKey(keyCode: Int): Boolean = keyCode == KEYCODE_CAMERA || keyCode == KEYCODE_FOCUS

    /**
     * keyCode に対応する操作を返す。対応なしは null（そのまま通常のキー処理に渡す）。
     * ポインターにシャッター（CAMERA か FOCUS）が割り当てられているときは、両方をポインターとして扱う。
     */
    fun actionFor(bindings: KeyBindings, keyCode: Int): PresentationAction? {
        if (keyCode <= 0) return null
        if (isShutterKey(keyCode) && isShutterKey(bindings.pointer)) return PresentationAction.POINTER
        return when (keyCode) {
            bindings.pointer -> PresentationAction.POINTER
            bindings.next -> PresentationAction.NEXT
            bindings.prev -> PresentationAction.PREV
            else -> null
        }
    }

    /**
     * 操作に keyCode を割り当てる。同じキーが別の操作にあれば外す（1 つのキーは 1 操作だけ）。
     * シャッターは FOCUS と CAMERA が同じ扱いになるので、ポインターとほかの操作でシャッターが重ならないようにする。
     */
    fun assign(bindings: KeyBindings, action: PresentationAction, keyCode: Int): KeyBindings {
        var result = bindings.with(action, keyCode)
        if (keyCode == NONE) return result
        for (other in PresentationAction.entries) {
            if (other == action) continue
            val otherKey = bindings.keyFor(other)
            val shutterClash = isShutterKey(keyCode) && isShutterKey(otherKey) &&
                (action == PresentationAction.POINTER || other == PresentationAction.POINTER)
            if (otherKey == keyCode || shutterClash) {
                result = result.with(other, NONE)
            }
        }
        return result
    }

    /** 画面に出すキー名。主要キーは日本語、それ以外は keyCodeToString を読みやすくしたもの */
    fun keyLabel(keyCode: Int, keyCodeToString: (Int) -> String): String = when (keyCode) {
        NONE -> "割り当てなし"
        KEYCODE_VOLUME_UP -> "音量＋"
        KEYCODE_VOLUME_DOWN -> "音量−"
        KEYCODE_CAMERA -> "シャッター（全押し）"
        KEYCODE_FOCUS -> "シャッター（半押し）"
        else -> keyCodeToString(keyCode)
            .removePrefix("KEYCODE_")
            .replace('_', ' ')
            .lowercase()
            .replaceFirstChar { it.uppercase() }
    }
}

/**
 * ポインター操作に割り当てたキーの押下状態。シャッターの半押し（FOCUS）と全押し（CAMERA）のように
 * 複数のキーが同じ操作になるので、押下中のキーを集合で持ち、1 つでも押されていれば有効とする（OR）。
 */
class PointerKeyState {
    private val held = mutableSetOf<Int>()

    val isActive: Boolean get() = held.isNotEmpty()

    fun onKey(keyCode: Int, down: Boolean): Boolean {
        if (down) held.add(keyCode) else held.remove(keyCode)
        return isActive
    }

    fun clear() = held.clear()
}
