package app.linkflow.android.ui

import app.linkflow.android.data.AppUpdater
import app.linkflow.android.data.Entitlement
import app.linkflow.android.data.SubscriptionBilling
import app.linkflow.android.data.periodLabel

/** 画面の下のナビ（左から順）。ページャーのページ番号もこの並びと同じ */
internal enum class MainPage(val label: String) {
    SEND("送る"),
    RECEIVE("受け取る"),
    CONTROL("操作する"),
    SETTINGS("設定"),
    ;

    companion object {
        fun fromIndex(index: Int): MainPage = entries.getOrElse(index) { SEND }
    }
}

/**
 * 左右スワイプでページを移れるか。
 * タッチパッドなどの操作中・写真の長押しドラッグ中・設定の詳細（戻る操作を取り合う）では止める。
 */
internal fun pageSwipeEnabled(
    pointerBusy: Boolean,
    photoDragging: Boolean,
): Boolean = !pointerBusy && !photoDragging

/** 設定の「更新」の行に出す文字 */
internal data class UpdateRowText(val label: String, val value: String?, val note: String?)

internal fun updateRowText(state: AppUpdater.State, currentVersion: String): UpdateRowText = when (state.phase) {
    AppUpdater.Phase.IDLE -> UpdateRowText("更新を確認", currentVersion, state.message)
    AppUpdater.Phase.CHECKING -> UpdateRowText("更新を確認", "確認しています…", null)
    AppUpdater.Phase.LATEST -> UpdateRowText("更新を確認", "$currentVersion が最新です", null)
    AppUpdater.Phase.AVAILABLE -> UpdateRowText(
        "${state.version} に更新する",
        "約 ${(state.sizeBytes + 500_000) / 1_000_000} MB",
        state.message ?: "ダウンロードが終わると、Android のインストールの確認画面が開きます。ペアリングと設定は残ります。",
    )
    AppUpdater.Phase.DOWNLOADING -> UpdateRowText("ダウンロードしています", "${state.percent}%", null)
    AppUpdater.Phase.ERROR -> UpdateRowText("更新を確認", null, state.message)
}

/** 設定の一覧の項目（上の一覧は端末〜アプリ、下の一覧はガイド・ご意見） */
internal enum class SettingsSub(val title: String) {
    DEVICE("端末"),
    TRANSFER("送受信"),
    NOTIF("通知"),
    OPERATE("操作"),
    PHONE("PC から操作"),
    CLOUD_PLAY("外出先"),
    APP("アプリ"),
    GUIDE("ガイド"),
    FEEDBACK("ご意見"),
}

/**
 * 設定の 1 つ目の一覧。
 * 「PC から操作」は β 版機能（Git 版）、「外出先」は購入のある公開版（Play 版）だけに出す。
 */
internal fun primarySettingsList(betaFeatures: Boolean, billingEnabled: Boolean): List<SettingsSub> = buildList {
    add(SettingsSub.DEVICE)
    add(SettingsSub.TRANSFER)
    add(SettingsSub.NOTIF)
    add(SettingsSub.OPERATE)
    if (betaFeatures) add(SettingsSub.PHONE)
    if (billingEnabled) add(SettingsSub.CLOUD_PLAY)
    add(SettingsSub.APP)
}

/** 設定の 2 つ目の一覧 */
internal fun secondarySettingsList(): List<SettingsSub> = listOf(SettingsSub.GUIDE, SettingsSub.FEEDBACK)

/**
 * 端末の詳細に、無料コードの入力（外出先の通信の旧画面）を残すか。
 * 購入のない Git 版だけ。公開版は「外出先」の画面で扱う。
 */
internal fun deviceDetailHasFreeCode(billingEnabled: Boolean): Boolean = !billingEnabled

/** 設定の「通知」の行に出す値。許可が要るときは [needsPermission] を true にして警告の色で出す */
internal data class NotifRowValue(val text: String, val needsPermission: Boolean)

internal fun notificationRowValue(mirrorEnabled: Boolean, hasNotificationAccess: Boolean): NotifRowValue = when {
    !mirrorEnabled -> NotifRowValue("オフ", false)
    !hasNotificationAccess -> NotifRowValue("要許可", true)
    else -> NotifRowValue("オン", false)
}

/**
 * 通知を PC へ送る準備ができているか。端末の許可に加えて、公開版（[consentRequired]）では
 * アプリ内の説明への同意も要る。端末の設定から先に許可だけした場合は、まだ送らない。
 */
internal fun notificationAccessReady(
    hasNotificationAccess: Boolean,
    consentRequired: Boolean,
    consentGiven: Boolean,
): Boolean = hasNotificationAccess && (!consentRequired || consentGiven)

/** 設定の「操作」の行に出す値（ポインタ感度。例: 1.5×） */
internal fun pointerSensitivityLabel(value: Float): String = String.format(java.util.Locale.US, "%.1f×", value)

/** 設定の「端末」の行に出す値（ペアリング済みの台数） */
internal fun deviceCountLabel(count: Int): String = "$count 台"

/** 設定の「外出先」の行に出す値（公開版）。取れない状態は出さずに「確認中」 */
internal fun cloudRowValue(status: SubscriptionBilling.Status, hasFreeCode: Boolean): String = when {
    status == SubscriptionBilling.Status.ACTIVE -> "使えます"
    hasFreeCode -> "使えます"
    status == SubscriptionBilling.Status.PENDING -> "確認待ち"
    status == SubscriptionBilling.Status.NOT_SUBSCRIBED -> "未購入"
    else -> "確認中"
}

/**
 * 外出先に資格が要るというお知らせを出すか。中継が資格なし（Entitlement の失敗）と返しているときだけ。
 */
internal fun shouldShowCloudRequiredNotice(connectionError: String?): Boolean =
    connectionError == Entitlement.REQUIRED_MESSAGE

/** 外出先に要るもの（お知らせとガイドの文）。購入のない Git 版は無料コードだけ */
internal fun cloudRequirementText(billingEnabled: Boolean): String =
    if (billingEnabled) "外出先は定期購入が要ります" else "外出先は無料コードが要ります"

/** 外出先の資格を入れる設定の画面。Git 版は「端末」の中に無料コードの欄がある */
internal fun cloudSettingsSub(billingEnabled: Boolean): SettingsSub =
    if (billingEnabled) SettingsSub.CLOUD_PLAY else SettingsSub.DEVICE

/**
 * 購入ボタンと、そのすぐ上に出す説明。
 * [trialLabel] は無料期間の見出し（例: 初月無料）。使えない人・まだ分からないときは null で、無料とは出さない。
 */
internal data class PurchaseOffer(
    val trialLabel: String?,
    val buttonLabel: String,
    val terms: String?,
)

/** 選んだプランの条件。価格が取れるまで（[plan] が null）は示せないので、[PurchaseOffer.terms] は null（購入ボタンも押せなくする） */
internal fun purchaseOffer(plan: SubscriptionBilling.Plan?): PurchaseOffer {
    if (plan == null) return PurchaseOffer(null, "定期購入を始める", null)
    val price = plan.priceText
    val trial = periodLabel(plan.freeTrialPeriod)
    val cancel = "解約は、Google Play の「定期購入」からいつでもできます。"
    return if (trial != null) {
        PurchaseOffer(
            trialLabel = if (plan.freeTrialPeriod == "P1M") "初月無料" else "最初の $trial 無料",
            buttonLabel = "最初の $trial 無料で始める",
            terms = "無料期間の $trial が終わると、$price が自動で請求され、解約するまで続きます。" +
                "無料期間中に解約すれば請求されません。$cancel",
        )
    } else {
        PurchaseOffer(
            trialLabel = null,
            buttonLabel = "定期購入を始める",
            terms = "購入するとすぐに $price が請求され、解約するまで自動で更新されます。$cancel",
        )
    }
}

/** プランの呼び名 */
internal fun planLabel(plan: SubscriptionBilling.Plan): String = when (plan.months) {
    1 -> "月払い"
    12 -> "年払い"
    null -> "定期購入"
    else -> "${plan.months} か月払い"
}

/** 月払いを同じ期間続けるより何 % 安いか（端数は切り捨て）。安くなければ null */
internal fun planSavingPercent(plan: SubscriptionBilling.Plan, plans: List<SubscriptionBilling.Plan>): Int? {
    val months = plan.months?.takeIf { it > 1 } ?: return null
    val monthly = plans.firstOrNull { it.months == 1 }?.priceMicros?.takeIf { it > 0 } ?: return null
    val full = monthly * months
    return ((full - plan.priceMicros) * 100 / full).toInt().takeIf { it > 0 }
}

/** 無料コードの画面のボタン。消せるのは、保存したコードがあって欄を空にしたときだけ */
internal data class FreeCodeAction(val label: String, val enabled: Boolean)

internal fun freeCodeAction(input: String, saved: String?): FreeCodeAction = when {
    input.isNotBlank() -> FreeCodeAction("有効にする", enabled = true)
    saved != null -> FreeCodeAction("コードを消す", enabled = true)
    else -> FreeCodeAction("有効にする", enabled = false)
}

/** 外出先の画面（公開版）で、使っているときの表示にするか。定期購入中か、無料コードを入れてあるとき */
internal fun cloudAccessActive(status: SubscriptionBilling.Status, hasFreeCode: Boolean): Boolean =
    status == SubscriptionBilling.Status.ACTIVE || hasFreeCode
