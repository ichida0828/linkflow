package app.linkflow.android.ui

import app.linkflow.android.data.AppUpdater
import app.linkflow.android.data.Entitlement
import app.linkflow.android.data.NetworkMonitor
import app.linkflow.android.data.PcClient.ConnectionStatus
import app.linkflow.android.data.Protocol.TransportType
import app.linkflow.android.data.SubscriptionBilling.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import app.linkflow.android.data.SubscriptionBilling.Plan
import app.linkflow.android.data.periodLabel
import org.junit.Test

class UiModelTest {

    @Test
    fun ナビは送る_受け取る_操作する_設定の順() {
        assertEquals(listOf("送る", "受け取る", "操作する", "設定"), MainPage.entries.map { it.label })
        assertEquals(MainPage.CONTROL, MainPage.fromIndex(2))
        assertEquals(MainPage.SEND, MainPage.fromIndex(99))
    }

    @Test
    fun スワイプはパッド操作中と写真ドラッグ中だけ止める() {
        assertTrue(pageSwipeEnabled(pointerBusy = false, photoDragging = false))
        assertFalse(pageSwipeEnabled(pointerBusy = true, photoDragging = false))
        assertFalse(pageSwipeEnabled(pointerBusy = false, photoDragging = true))
    }

    @Test
    fun 設定の一覧は版ごとに項目が違う() {
        assertEquals(
            listOf(SettingsSub.DEVICE, SettingsSub.TRANSFER, SettingsSub.NOTIF, SettingsSub.OPERATE, SettingsSub.PHONE, SettingsSub.APP),
            primarySettingsList(betaFeatures = true, billingEnabled = false),
        )
        assertEquals(
            listOf(SettingsSub.DEVICE, SettingsSub.TRANSFER, SettingsSub.NOTIF, SettingsSub.OPERATE, SettingsSub.CLOUD_PLAY, SettingsSub.APP),
            primarySettingsList(betaFeatures = false, billingEnabled = true),
        )
        assertEquals(listOf(SettingsSub.GUIDE, SettingsSub.FEEDBACK), secondarySettingsList())
    }

    @Test
    fun 無料コードの入力は購入のない版の端末の詳細にだけ残る() {
        assertTrue(deviceDetailHasFreeCode(billingEnabled = false))
        assertFalse(deviceDetailHasFreeCode(billingEnabled = true))
    }

    @Test
    fun 通知の行の値() {
        assertEquals(NotifRowValue("オフ", false), notificationRowValue(false, false))
        assertEquals(NotifRowValue("要許可", true), notificationRowValue(true, false))
        assertEquals(NotifRowValue("オン", false), notificationRowValue(true, true))
    }

    @Test
    fun 感度と台数の表示() {
        assertEquals("1.5×", pointerSensitivityLabel(1.5f))
        assertEquals("3.0×", pointerSensitivityLabel(3f))
        assertEquals("2 台", deviceCountLabel(2))
    }

    @Test
    fun 外出先の行の値() {
        assertEquals("使えます", cloudRowValue(Status.ACTIVE, false))
        assertEquals("使えます", cloudRowValue(Status.NOT_SUBSCRIBED, true))
        assertEquals("確認待ち", cloudRowValue(Status.PENDING, false))
        assertEquals("未購入", cloudRowValue(Status.NOT_SUBSCRIBED, false))
        assertEquals("確認中", cloudRowValue(Status.UNKNOWN, false))
        assertTrue(cloudAccessActive(Status.ACTIVE, false))
        assertTrue(cloudAccessActive(Status.NOT_SUBSCRIBED, true))
        assertFalse(cloudAccessActive(Status.NOT_SUBSCRIBED, false))
    }

    @Test
    fun 外出先のお知らせは資格エラーのときだけ() {
        assertTrue(shouldShowCloudRequiredNotice(Entitlement.REQUIRED_MESSAGE))
        assertFalse(shouldShowCloudRequiredNotice("接続先ホストが未登録です"))
        assertFalse(shouldShowCloudRequiredNotice(null))
    }

    @Test
    fun 購入のない版では外出先のお知らせに購入の話を出さない() {
        assertEquals("外出先は定期購入が要ります", cloudRequirementText(billingEnabled = true))
        assertEquals("外出先は無料コードが要ります", cloudRequirementText(billingEnabled = false))
        assertEquals(SettingsSub.CLOUD_PLAY, cloudSettingsSub(billingEnabled = true))
        // 開いた先に、無料コードの欄がある
        assertEquals(SettingsSub.DEVICE, cloudSettingsSub(billingEnabled = false))
        assertTrue(deviceDetailHasFreeCode(billingEnabled = false))
    }

    @Test
    fun 無料期間が使える人には無料期間と自動請求と価格と解約を出す() {
        val offer = purchaseOffer(monthly.copy(freeTrialPeriod = "P1M"))
        assertEquals("初月無料", offer.trialLabel)
        assertEquals("最初の 1 か月 無料で始める", offer.buttonLabel)
        val terms = offer.terms!!
        for (word in listOf("1 か月", "¥200 / 月", "自動で請求", "解約")) assertTrue(word, terms.contains(word))
    }

    @Test
    fun 一か月でない無料期間は長さを見出しに出す() {
        val offer = purchaseOffer(monthly.copy(freeTrialPeriod = "P7D"))
        assertEquals("最初の 7 日 無料", offer.trialLabel)
    }

    @Test
    fun 無料コードのボタンは何も入れていなければ押せない() {
        assertEquals(FreeCodeAction("有効にする", enabled = false), freeCodeAction(input = "", saved = null))
        assertEquals(FreeCodeAction("有効にする", enabled = true), freeCodeAction(input = "ABCD", saved = null))
        assertEquals(FreeCodeAction("有効にする", enabled = true), freeCodeAction(input = "ABCD", saved = "WXYZ"))
        // 保存したコードがあるときだけ、欄を空にして消せる
        assertEquals(FreeCodeAction("コードを消す", enabled = true), freeCodeAction(input = " ", saved = "WXYZ"))
    }

    @Test
    fun 無料期間が使えない人には無料と出さない() {
        val offer = purchaseOffer(monthly)
        assertNull(offer.trialLabel)
        assertFalse(offer.buttonLabel.contains("無料"))
        assertFalse(offer.terms!!.contains("無料"))
        assertTrue(offer.terms.contains("¥200 / 月"))
    }

    @Test
    fun 価格が取れないうちは条件も無料も出さない() {
        val offer = purchaseOffer(null)
        assertNull(offer.terms)
        assertNull(offer.trialLabel)
        assertFalse(offer.buttonLabel.contains("無料"))
    }

    private val monthly = Plan(id = "monthly", months = 1, priceText = "¥200 / 月", priceMicros = 200_000_000)
    private val yearly = Plan(id = "yearly", months = 12, priceText = "¥1,200 / 年", priceMicros = 1_200_000_000)

    @Test
    fun 選んだプランの価格を条件に出す() {
        assertTrue(purchaseOffer(yearly.copy(freeTrialPeriod = "P2M")).terms!!.contains("¥1,200 / 年 が自動で請求"))
        assertEquals("月払い", planLabel(monthly))
        assertEquals("年払い", planLabel(yearly))
    }

    @Test
    fun 年払いの割引は月払いと比べて安いときだけ出す() {
        assertEquals(50, planSavingPercent(yearly, listOf(monthly, yearly)))
        assertNull(planSavingPercent(monthly, listOf(monthly, yearly)))
        assertNull(planSavingPercent(yearly, listOf(yearly)))
        assertNull(planSavingPercent(yearly.copy(priceMicros = 2_400_000_000), listOf(monthly, yearly)))
    }

    @Test
    fun 期間の表示() {
        assertEquals("1 か月", periodLabel("P1M"))
        assertEquals("7 日", periodLabel("P7D"))
        assertEquals("2 週間", periodLabel("P2W"))
        assertEquals("1 年", periodLabel("P1Y"))
        for (bad in listOf(null, "", "P0D", "P1M7D", "1M")) assertNull(periodLabel(bad))
    }

    @Test
    fun 公開版は端末の許可だけでは通知を送る準備ができたとしない() {
        assertFalse(notificationAccessReady(hasNotificationAccess = true, consentRequired = true, consentGiven = false))
        assertTrue(notificationAccessReady(hasNotificationAccess = true, consentRequired = true, consentGiven = true))
        assertFalse(notificationAccessReady(hasNotificationAccess = false, consentRequired = true, consentGiven = true))
        assertTrue(notificationAccessReady(hasNotificationAccess = true, consentRequired = false, consentGiven = false))
    }

    @Test
    fun 経路の判定と表示() {
        assertEquals(RouteKind.UNPAIRED, routeKindOf(false, ConnectionStatus.CONNECTED, TransportType.LAN))
        assertEquals(RouteKind.LAN, routeKindOf(true, ConnectionStatus.CONNECTED, TransportType.LAN))
        assertEquals(RouteKind.TETHERING, routeKindOf(true, ConnectionStatus.CONNECTED, TransportType.TETHERING))
        assertEquals(RouteKind.P2P, routeKindOf(true, ConnectionStatus.CONNECTED, TransportType.P2P))
        assertEquals(RouteKind.RELAY, routeKindOf(true, ConnectionStatus.CONNECTED, TransportType.RELAY))
        assertEquals(RouteKind.CONNECTING, routeKindOf(true, ConnectionStatus.CONNECTING, TransportType.DISCONNECTED))
        assertEquals(RouteKind.DISCONNECTED, routeKindOf(true, ConnectionStatus.DISCONNECTED, TransportType.DISCONNECTED))
        assertEquals("クラウド中継", RouteKind.RELAY.abbreviation())
        assertEquals("外出先（中継）", RouteKind.RELAY.pathName())
        assertEquals("未接続", RouteKind.DISCONNECTED.abbreviation())
        assertTrue(RouteKind.LAN.isConnected())
        assertFalse(RouteKind.CONNECTING.isConnected())
    }

    @Test
    fun 端末の回線の表示() {
        assertEquals("Wi-Fi", networkLineLabel(isWifiConnected = true, hasCellular = true))
        assertEquals("モバイル回線", networkLineLabel(isWifiConnected = false, hasCellular = true))
        assertEquals("未検出", networkLineLabel(isWifiConnected = false, hasCellular = false))
        // 型の参照（NetworkSnapshot の既定値が回線なしであること）
        assertFalse(NetworkMonitor.NetworkSnapshot().isWifiConnected)
    }

    @Test
    fun updateRow_showsNextActionAndReason() {
        val found = AppUpdater.State(AppUpdater.Phase.AVAILABLE, version = "3.4.0", sizeBytes = 39_656_804)
        assertEquals("3.4.0 に更新する", updateRowText(found, "3.3.0").label)
        assertEquals("約 40 MB", updateRowText(found, "3.3.0").value)
        assertEquals("理由", updateRowText(found.copy(message = "理由"), "3.3.0").note)
        assertEquals("45%", updateRowText(found.copy(phase = AppUpdater.Phase.DOWNLOADING, percent = 45), "3.3.0").value)
        assertEquals("3.3.0 が最新です", updateRowText(AppUpdater.State(AppUpdater.Phase.LATEST), "3.3.0").value)
    }
}
