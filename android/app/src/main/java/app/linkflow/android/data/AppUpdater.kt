package app.linkflow.android.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * アプリの更新。Git 版は GitHub のリリースを確認する実装、公開版は何もしない実装を使う
 * （Google Play で配るアプリは、Play 以外の方法で自分を更新してはいけないため）。
 */
interface AppUpdater {

    enum class Phase { IDLE, CHECKING, LATEST, AVAILABLE, DOWNLOADING, ERROR }

    data class State(
        val phase: Phase = Phase.IDLE,
        /** 見つかった新しい版（例「3.4.0」） */
        val version: String? = null,
        val sizeBytes: Long = 0L,
        /** ダウンロードの進み具合 0〜100 */
        val percent: Int = 0,
        /** 失敗したときの案内 */
        val message: String? = null,
    )

    /** このアプリが自分で更新できるか。false なら画面に何も出さない */
    val supported: Boolean
    val state: StateFlow<State>

    /** 自動で確認するか（設定） */
    var autoCheckEnabled: Boolean

    /** アプリを開いたときに呼ぶ。前の確認から 1 日たっていれば確認する */
    fun checkIfDue()

    /** 今すぐ確認する */
    fun check()

    /** 見つかった版をダウンロードし、Android のインストールの確認画面を開く */
    fun downloadAndInstall()

    /** お知らせを出してよい版か（× で閉じた版は、もう知らせない） */
    fun shouldNotify(version: String): Boolean
    fun dismissNotice(version: String)
}

/** 公開版で使う、何もしない実装 */
class NoAppUpdater : AppUpdater {
    override val supported = false
    override val state: StateFlow<AppUpdater.State> = MutableStateFlow(AppUpdater.State()).asStateFlow()
    override var autoCheckEnabled: Boolean
        get() = false
        set(_) = Unit
    override fun checkIfDue() = Unit
    override fun check() = Unit
    override fun downloadAndInstall() = Unit
    override fun shouldNotify(version: String) = false
    override fun dismissNotice(version: String) = Unit
}
