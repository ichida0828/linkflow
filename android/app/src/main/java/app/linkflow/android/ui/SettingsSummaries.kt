package app.linkflow.android.ui

/** 設定の一覧で「通知ミラーリング」の下に出す、いまの状態。許可が無いと転送されないので、オンとは出さない */
internal fun notificationSummary(
    mirrorEnabled: Boolean,
    hasNotificationAccess: Boolean,
    allowlistMode: Boolean,
    allowedCount: Int,
): String = when {
    !mirrorEnabled -> "オフ"
    !hasNotificationAccess -> "通知へのアクセスの許可が必要です"
    allowlistMode -> "オン・選んだアプリ $allowedCount 件"
    else -> "オン・すべてのアプリ"
}

/** 設定の一覧で「外出先の通信」の下に出す、いまの状態。購入は Play 版だけ */
internal fun cloudAccessSummary(
    billingEnabled: Boolean,
    subscriptionActive: Boolean,
    hasFreeCode: Boolean,
): String = when {
    billingEnabled && subscriptionActive -> "定期購入中"
    hasFreeCode -> "無料コード入力済み"
    billingEnabled -> "未設定（同じ Wi-Fi・テザリングは無料）"
    else -> "無料コードの入力（お持ちの場合だけ）"
}

/** 「外出先の通信」を開いたときの説明。Git 版には購入が無いので、購入が要るとは書かない */
internal fun cloudAccessDescription(billingEnabled: Boolean): String =
    if (billingEnabled) {
        "Wi-Fi の外から PC につなぐ「外出先の通信」には、定期購入か無料コードが必要です。" +
            "同じ Wi-Fi・テザリングでの接続はこれまでどおり無料です。"
    } else {
        "Wi-Fi の外から PC につなぐときに使うコードです。無料コードをお持ちの場合だけ入れてください。" +
            "同じ Wi-Fi・テザリングでの接続には要りません。"
    }
