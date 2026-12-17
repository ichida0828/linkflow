package app.linkflow.android.data

import android.app.Activity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * 外出先の通信の定期購入（Google Play Billing）の窓口。
 * 実装は版ごとのソースセットに置く（play: PlayBillingGateway / git: 何もしない NoSubscriptionBilling）。
 * git 版の APK には課金のコードを入れない。
 */
interface SubscriptionBilling {

    enum class Status(val label: String) {
        /** 課金がない版（git 版） */
        UNAVAILABLE("この版では定期購入は使いません"),
        UNKNOWN("確認中..."),
        NOT_SUBSCRIBED("未購入"),
        PENDING("支払いの確認待ち"),
        ACTIVE("定期購入中"),
    }

    data class State(
        val status: Status = Status.UNKNOWN,
        /** 購入画面を開けるか（Play に接続できて商品が取れたとき） */
        val canPurchase: Boolean = false,
        /** 商品の価格表示（例: 「¥300 / 月」）。分かるときだけ */
        val priceText: String? = null,
        /** 利用者に見せる補足・失敗理由 */
        val message: String? = null,
    )

    val state: StateFlow<State>

    /** Play から購入状態を取り直す（設定画面を開いたとき・購入後に呼ぶ） */
    fun refresh()

    /** 購入画面（Play のシート）を開く */
    fun launchPurchase(activity: Activity)

    /** 購入の管理（解約など）の Play のページ。開けないときは null */
    fun manageSubscriptionUrl(): String?
}

/** 課金のない版（git 版）の実装 */
class NoSubscriptionBilling : SubscriptionBilling {
    override val state: StateFlow<SubscriptionBilling.State> =
        MutableStateFlow(SubscriptionBilling.State(status = SubscriptionBilling.Status.UNAVAILABLE))

    override fun refresh() = Unit

    override fun launchPurchase(activity: Activity) = Unit

    override fun manageSubscriptionUrl(): String? = null
}
