package app.linkflow.android.ui

import app.linkflow.android.data.Entitlement
import app.linkflow.android.data.SubscriptionBilling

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
 * 「外出先は定期購入が要ります」のお知らせを送る画面に出すか。
 * 公開版で、中継が資格なし（Entitlement の失敗）と返しているときだけ。
 */
internal fun shouldShowCloudRequiredNotice(billingEnabled: Boolean, connectionError: String?): Boolean =
    billingEnabled && connectionError == Entitlement.REQUIRED_MESSAGE

/** 外出先の画面（公開版）で「使えます」と出すか。定期購入中か、無料コードを入れてあるとき */
internal fun cloudAccessActive(status: SubscriptionBilling.Status, hasFreeCode: Boolean): Boolean =
    status == SubscriptionBilling.Status.ACTIVE || hasFreeCode
