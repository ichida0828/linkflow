package app.linkflow.android.data

/**
 * 発表の画面を開いたまま LinkFlow が裏に回ったときに出す操作の手段（本番は別のアプリの上に重ねるボタン）。
 * [PresentationController] から呼ぶ。テストでは差し替える。
 */
interface PresentationBackgroundUi {
    /** 「他のアプリの上に重ねて表示」が許可されているか */
    fun canShow(): Boolean

    /** 表示する。表示できた（すでに表示中を含む）ら true */
    fun show(): Boolean

    /** 消す。表示していなければ何もしない */
    fun hide()
}
