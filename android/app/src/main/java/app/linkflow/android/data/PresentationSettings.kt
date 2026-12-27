package app.linkflow.android.data

import android.content.Context
import android.content.SharedPreferences

/**
 * 発表モードの設定（本体ボタンの割り当て・出す画面・感度）を SharedPreferences で保存する。
 */
class PresentationSettings(
    private val prefs: SharedPreferences,
) {

    constructor(context: Context) : this(
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
    )

    companion object {
        private const val PREFS_NAME = "linkflow_presentation_prefs"
        private const val KEY_POINTER = "key_pointer"
        private const val KEY_NEXT = "key_next"
        private const val KEY_PREV = "key_prev"
        private const val KEY_DISPLAY = "display_target"
        private const val KEY_SENSITIVITY_DEG = "sensitivity_deg"
        private const val KEY_OVERLAY_ENABLED = "overlay_enabled"
        private const val KEY_QUIET_NOTIFICATIONS = "quiet_notifications"
        private const val KEY_OVERLAY_Y = "overlay_y_fraction"
        private const val KEY_OVERLAY_LEFT = "overlay_on_left"
        const val DISPLAY_EXTERNAL = "external"
        const val DISPLAY_PRIMARY = "primary"
    }

    private fun prefKey(action: PresentationAction): String = when (action) {
        PresentationAction.POINTER -> KEY_POINTER
        PresentationAction.NEXT -> KEY_NEXT
        PresentationAction.PREV -> KEY_PREV
    }

    /** 保存が無い操作は既定の割り当て。「割り当てなし」は NONE（-1）を保存して区別する */
    var bindings: KeyBindings
        get() {
            val defaults = PresentationKeys.defaultBindings()
            return KeyBindings(
                pointer = prefs.getInt(KEY_POINTER, defaults.pointer),
                next = prefs.getInt(KEY_NEXT, defaults.next),
                prev = prefs.getInt(KEY_PREV, defaults.prev),
            )
        }
        set(value) {
            prefs.edit().apply {
                PresentationAction.entries.forEach { putInt(prefKey(it), value.keyFor(it)) }
            }.apply()
        }

    /** 出す画面。"external"（既定）か "primary" */
    var displayTarget: String
        get() = if (prefs.getString(KEY_DISPLAY, DISPLAY_EXTERNAL) == DISPLAY_PRIMARY) DISPLAY_PRIMARY else DISPLAY_EXTERNAL
        set(value) = prefs.edit()
            .putString(KEY_DISPLAY, if (value == DISPLAY_PRIMARY) DISPLAY_PRIMARY else DISPLAY_EXTERNAL)
            .apply()

    /** 左右この角度で画面の幅（度）。15〜60、既定 30 */
    var sensitivityDeg: Float
        get() = LaserMath.clampSensitivity(prefs.getFloat(KEY_SENSITIVITY_DEG, LaserMath.DEFAULT_SENSITIVITY_DEG))
        set(value) = prefs.edit().putFloat(KEY_SENSITIVITY_DEG, LaserMath.clampSensitivity(value)).apply()

    /** 発表の画面を開いたまま裏に回ったとき、別のアプリの上に操作ボタンを重ねるか（既定 ON） */
    var overlayEnabled: Boolean
        get() = prefs.getBoolean(KEY_OVERLAY_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_OVERLAY_ENABLED, value).apply()

    /** 発表の画面を開いている間、PC に LinkFlow の通知を出さないか（既定 ON） */
    var quietNotifications: Boolean
        get() = prefs.getBoolean(KEY_QUIET_NOTIFICATIONS, true)
        set(value) = prefs.edit().putBoolean(KEY_QUIET_NOTIFICATIONS, value).apply()

    /** 重ねたボタンの高さ（画面の高さに対する割合 0〜1） */
    var overlayYFraction: Float
        get() = OverlayPlacement.clampFraction(prefs.getFloat(KEY_OVERLAY_Y, OverlayPlacement.DEFAULT_Y_FRACTION))
        set(value) = prefs.edit().putFloat(KEY_OVERLAY_Y, OverlayPlacement.clampFraction(value)).apply()

    /** 重ねたボタンを左端に寄せるか（既定は右端） */
    var overlayOnLeft: Boolean
        get() = prefs.getBoolean(KEY_OVERLAY_LEFT, false)
        set(value) = prefs.edit().putBoolean(KEY_OVERLAY_LEFT, value).apply()
}
