package app.linkflow.android.data

import org.json.JSONObject
import java.util.Base64

/**
 * 外出先の通信（クラウド中継）の利用資格（docs/protocol.md 12 節）。
 * 中継へ接続するとき、資格があればヘッダー X-LinkFlow-Entitlement（JSON を base64url）を付ける。
 *  - 定期購入: {"v":1,"kind":"play","packageName":...,"productId":"linkflow_cloud","purchaseToken":...}
 *  - 無料コード: {"v":1,"kind":"code","code":...,"deviceId":...}
 */
object Entitlement {
    const val HEADER_NAME = "X-LinkFlow-Entitlement"
    const val PLAY_PRODUCT_ID = "linkflow_cloud"

    /** 中継が資格なしのときに返す HTTP ステータス */
    const val HTTP_STATUS_REQUIRED = 402

    const val REQUIRED_MESSAGE = "外出先の通信には定期購入か無料コードが必要です"

    /** 画面に出す文。購入のない Git 版では、購入の話を出さない */
    fun displayMessage(message: String?, billingEnabled: Boolean): String? =
        if (message == REQUIRED_MESSAGE && !billingEnabled) "外出先の通信には無料コードが必要です" else message

    /** 402 のあと、資格が変わらない限り中継へ再接続しない間隔（短い間隔で叩き続けない） */
    const val REQUIRED_RETRY_INTERVAL_MS = 10 * 60 * 1000L

    fun playJson(packageName: String, purchaseToken: String): String =
        JSONObject()
            .put("v", 1)
            .put("kind", "play")
            .put("packageName", packageName)
            .put("productId", PLAY_PRODUCT_ID)
            .put("purchaseToken", purchaseToken)
            .toString()

    fun codeJson(code: String, deviceId: String): String =
        JSONObject()
            .put("v", 1)
            .put("kind", "code")
            .put("code", code)
            .put("deviceId", deviceId)
            .toString()

    /** base64url（パディングなし・改行なし）。ヘッダーに載せられる文字だけになる */
    fun encodeHeader(json: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray(Charsets.UTF_8))

    /**
     * いまの資格からヘッダーの値を作る。資格がなければ null。
     * 定期購入（purchaseToken があり、有効または未確認）を先に使い、なければ無料コードを使う。
     */
    fun headerValue(
        authStore: AuthStore,
        packageName: String,
        billingEnabled: Boolean,
    ): String? {
        if (billingEnabled) {
            val token = authStore.playPurchaseToken
            if (token != null && authStore.playSubscriptionActive != false) {
                return encodeHeader(playJson(packageName, token))
            }
        }
        val code = authStore.freeCode
        if (code != null) {
            return encodeHeader(codeJson(code, authStore.getOrCreateDeviceId()))
        }
        return null
    }
}
