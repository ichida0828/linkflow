package app.linkflow.android.ui

import app.linkflow.android.data.Entitlement
import app.linkflow.android.data.NetworkMonitor
import app.linkflow.android.data.PcClient.ConnectionStatus
import app.linkflow.android.data.Protocol.TransportType
import app.linkflow.android.data.SubscriptionBilling.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
    fun 外出先のお知らせは公開版で資格エラーのときだけ() {
        assertTrue(shouldShowCloudRequiredNotice(true, Entitlement.REQUIRED_MESSAGE))
        assertFalse(shouldShowCloudRequiredNotice(false, Entitlement.REQUIRED_MESSAGE))
        assertFalse(shouldShowCloudRequiredNotice(true, "接続先ホストが未登録です"))
        assertFalse(shouldShowCloudRequiredNotice(true, null))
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
}
