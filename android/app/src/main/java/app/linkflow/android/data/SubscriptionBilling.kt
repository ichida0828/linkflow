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

    /** 定期購入のプラン（Play Console の基本プラン） */
    data class Plan(
        /** 基本プランの ID */
        val id: String,
        /** 何か月ごとの支払いか。分からなければ null */
        val months: Int?,
        /** 価格の表示（例: 「¥200 / 月」） */
        val priceText: String,
        /** 価格（通貨の 100 万分の 1 単位）。プランを比べるときに使う */
        val priceMicros: Long,
        /** 無料期間（ISO 8601。例: P2M）。Play が「この人は使える」と返したときだけ入る */
        val freeTrialPeriod: String? = null,
    )

    data class State(
        val status: Status = Status.UNKNOWN,
        /** 選べるプラン（月払い・年払い）。期間の短い順。Play に接続できて商品が取れるまでは空 */
        val plans: List<Plan> = emptyList(),
        /** 無料期間が終わる前のお知らせ。通知を出せないときだけ入り、アプリの中で見せる */
        val trialReminder: String? = null,
        /** 利用者に見せる補足・失敗理由 */
        val message: String? = null,
    )

    val state: StateFlow<State>

    /** Play から購入状態を取り直す（設定画面を開いたとき・購入後に呼ぶ） */
    fun refresh()

    /** [planId] のプランの購入画面（Play のシート）を開く */
    fun launchPurchase(activity: Activity, planId: String)

    /** 購入の管理（解約など）の Play のページ。開けないときは null */
    fun manageSubscriptionUrl(): String?

    /** [State.trialReminder] を利用者が見た（閉じた・押した）。もう出さない */
    fun onTrialReminderSeen() = Unit
}

/** 期間（ISO 8601 の年・月・週・日が 1 つだけのもの）を「1 か月」「7 日」のように表す。読めなければ null */
fun periodLabel(iso: String?): String? {
    val match = Regex("P(\\d+)([YMWD])").matchEntire(iso.orEmpty()) ?: return null
    val count = match.groupValues[1].toIntOrNull()?.takeIf { it > 0 } ?: return null
    return when (match.groupValues[2]) {
        "Y" -> "$count 年"
        "M" -> "$count か月"
        "W" -> "$count 週間"
        else -> "$count 日"
    }
}

/** 課金のない版（git 版）の実装 */
class NoSubscriptionBilling : SubscriptionBilling {
    override val state: StateFlow<SubscriptionBilling.State> =
        MutableStateFlow(SubscriptionBilling.State(status = SubscriptionBilling.Status.UNAVAILABLE))

    override fun refresh() = Unit

    override fun launchPurchase(activity: Activity, planId: String) = Unit

    override fun manageSubscriptionUrl(): String? = null
}
