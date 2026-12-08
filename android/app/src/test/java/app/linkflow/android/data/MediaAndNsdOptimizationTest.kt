package app.linkflow.android.data

import android.content.ContentResolver
import android.provider.MediaStore
import app.linkflow.android.service.LinkFlowService
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MediaAndNsdOptimizationTest {

    @Test
    fun shouldRunNsdDiscovery_WiFi接続かつ未直結のときのみtrue() {
        val wifi = NetworkMonitor.NetworkSnapshot(isWifiConnected = true, isMetered = false)
        val cellular = NetworkMonitor.NetworkSnapshot(isWifiConnected = false, hasCellular = true, isMetered = true)

        val disconnected = PcClient.ConnectionState(
            status = PcClient.ConnectionStatus.DISCONNECTED,
            transport = Protocol.TransportType.DISCONNECTED,
        )
        val relayConnected = PcClient.ConnectionState(
            status = PcClient.ConnectionStatus.CONNECTED,
            transport = Protocol.TransportType.RELAY,
        )
        val lanConnected = PcClient.ConnectionState(
            status = PcClient.ConnectionStatus.CONNECTED,
            transport = Protocol.TransportType.LAN,
        )

        // Wi-Fi で未接続・中継接続中は直結昇格のため動かす
        assertTrue(LinkFlowService.shouldRunNsdDiscovery(disconnected, wifi))
        assertTrue(LinkFlowService.shouldRunNsdDiscovery(relayConnected, wifi))
        // すでに LAN 直結しているときは止める
        assertFalse(LinkFlowService.shouldRunNsdDiscovery(lanConnected, wifi))
        // モバイル回線のみ（外出先）のときは中継中も未接続中も止める
        assertFalse(LinkFlowService.shouldRunNsdDiscovery(relayConnected, cellular))
        assertFalse(LinkFlowService.shouldRunNsdDiscovery(disconnected, cellular))
    }

    @Test
    fun thumbnailLruCache_容量上限で古い順に退避し参照時はLRU更新する() {
        val cache = ThumbnailLruCache(maxBytes = 10, maxEntries = 3)
        cache.put("a", byteArrayOf(1, 2, 3, 4)) // 4B
        cache.put("b", byteArrayOf(5, 6, 7, 8)) // 8B
        // "a" を参照して最新側へ移す
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), cache.get("a"))

        // "c" (4B) を入れると 12B > 10B となるため、最も古い "b" が退避される
        cache.put("c", byteArrayOf(9, 10, 11, 12))
        assertNull(cache.get("b"))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), cache.get("a"))
        assertArrayEquals(byteArrayOf(9, 10, 11, 12), cache.get("c"))
        assertEquals(8, cache.totalBytes())
        assertEquals(2, cache.entryCount())

        // 上限を超える単一データは保持しない
        cache.put("huge", ByteArray(11))
        assertNull(cache.get("huge"))
        assertEquals(2, cache.entryCount())

        cache.clear()
        assertEquals(0, cache.entryCount())
        assertEquals(0, cache.totalBytes())
    }

    @Test
    fun buildRecentPhotosQueryArgs_件数上限と降順ソートとフィルタが設定される() {
        val args = MediaRepository.buildRecentPhotosQueryArgs(limit = 24, includePendingFilter = true)
        assertEquals(24, args.getInt(ContentResolver.QUERY_ARG_LIMIT))
        assertEquals(
            "${MediaStore.Images.Media.DATE_ADDED} DESC, ${MediaStore.Images.Media.DATE_TAKEN} DESC",
            args.getString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER),
        )
        assertEquals(
            MediaRepository.RECENT_PHOTOS_SORT_ORDER,
            args.getString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER),
        )
        assertFalse(args.containsKey(ContentResolver.QUERY_ARG_SORT_COLUMNS))
        assertFalse(args.containsKey(ContentResolver.QUERY_ARG_SORT_DIRECTION))
        assertEquals(
            "${MediaStore.Images.Media.IS_PENDING} = 0",
            args.getString(ContentResolver.QUERY_ARG_SQL_SELECTION),
        )

        val clampedLow = MediaRepository.buildRecentPhotosQueryArgs(limit = 0, includePendingFilter = false)
        assertEquals(1, clampedLow.getInt(ContentResolver.QUERY_ARG_LIMIT))
        assertFalse(clampedLow.containsKey(ContentResolver.QUERY_ARG_SQL_SELECTION))

        val clampedHigh = MediaRepository.buildRecentPhotosQueryArgs(limit = 999, includePendingFilter = false)
        assertEquals(200, clampedHigh.getInt(ContentResolver.QUERY_ARG_LIMIT))
    }
}
