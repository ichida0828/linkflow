package app.linkflow.android.data

import java.time.Instant
import java.time.Period
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit

/**
 * 無料期間が終わる前のお知らせの計算（play 版で使う）。
 * Play Billing は無料期間の終わりを返さないので、購入した日時と、購入したときに選んだ期間から求める。
 * Google 側の期限とは少しずれることがあるため、知らせる時期を決めるのにだけ使い、日付は利用者に見せない。
 */
object TrialReminder {
    /** 何日前に知らせるか。解約するか考えて手続きできるだけの余裕を取る */
    const val DAYS_BEFORE = 3L

    /** 無料期間が終わる日時。期間（ISO 8601。例: P2M）を読めなければ null */
    fun endsAtMs(purchaseTimeMs: Long, period: String?, zone: ZoneId = ZoneId.systemDefault()): Long? {
        val length = runCatching { Period.parse(period.orEmpty()) }.getOrNull() ?: return null
        if (length.isZero || length.isNegative) return null
        return start(purchaseTimeMs, zone).plus(length).toInstant().toEpochMilli()
    }

    fun remindAtMs(endsAtMs: Long): Long = endsAtMs - TimeUnit.DAYS.toMillis(DAYS_BEFORE)

    /** 今知らせるか。解約済みの人（[willRenew] が false）には請求が来ないので知らせない */
    fun isDue(nowMs: Long, endsAtMs: Long?, willRenew: Boolean, shown: Boolean): Boolean =
        endsAtMs != null && willRenew && !shown && nowMs >= remindAtMs(endsAtMs) && nowMs < endsAtMs

    const val TITLE = "無料期間がもうすぐ終わります"

    /** 日付は書かない。計算した日と Google 側の期限がずれると、誤った案内になるため */
    fun body(price: String?): String =
        "このあと${price?.let { " $it が" } ?: "料金が"}自動で請求されます。" +
            "続けないときは、「購入の管理」から早めに解約してください。"

    /** アプリの中のお知らせに出す 1 行。押すと「外出先」が開き、購入の管理へ進める */
    fun shortBody(price: String?): String = "このあと${price?.let { " $it が" } ?: "料金が"}請求されます"

    private fun start(ms: Long, zone: ZoneId): ZonedDateTime = Instant.ofEpochMilli(ms).atZone(zone)
}
