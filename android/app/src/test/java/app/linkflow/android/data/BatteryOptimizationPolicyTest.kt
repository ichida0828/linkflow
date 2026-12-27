package app.linkflow.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BatteryOptimizationPolicyTest {

    @Test
    fun resolveRelayPingIntervalMs_画面と省電力と相手状態で適切に切り替わる() {
        val interactive = PowerProfile(isInteractive = true, isPowerSaveMode = false)
        val interactiveSave = PowerProfile(isInteractive = true, isPowerSaveMode = true)
        val screenOff = PowerProfile(isInteractive = false, isPowerSaveMode = false)
        val screenOffSave = PowerProfile(isInteractive = false, isPowerSaveMode = true)

        assertEquals(30_000L, BatteryOptimizationPolicy.resolveRelayPingIntervalMs(interactive, peerOnline = true))
        assertEquals(60_000L, BatteryOptimizationPolicy.resolveRelayPingIntervalMs(interactive, peerOnline = false))
        assertEquals(60_000L, BatteryOptimizationPolicy.resolveRelayPingIntervalMs(interactiveSave, peerOnline = true))
        assertEquals(60_000L, BatteryOptimizationPolicy.resolveRelayPingIntervalMs(interactiveSave, peerOnline = false))
        assertEquals(60_000L, BatteryOptimizationPolicy.resolveRelayPingIntervalMs(screenOff, peerOnline = true))
        assertEquals(90_000L, BatteryOptimizationPolicy.resolveRelayPingIntervalMs(screenOff, peerOnline = false))
        assertEquals(90_000L, BatteryOptimizationPolicy.resolveRelayPingIntervalMs(screenOffSave, peerOnline = true))
        assertEquals(120_000L, BatteryOptimizationPolicy.resolveRelayPingIntervalMs(screenOffSave, peerOnline = false))
    }

    @Test
    fun resolveDirectWsPingIntervalMs_画面ON通常時のみ15秒でその他は35秒() {
        assertEquals(
            15_000L,
            BatteryOptimizationPolicy.resolveDirectWsPingIntervalMs(PowerProfile(isInteractive = true, isPowerSaveMode = false)),
        )
        assertEquals(
            35_000L,
            BatteryOptimizationPolicy.resolveDirectWsPingIntervalMs(PowerProfile(isInteractive = false, isPowerSaveMode = false)),
        )
        assertEquals(
            35_000L,
            BatteryOptimizationPolicy.resolveDirectWsPingIntervalMs(PowerProfile(isInteractive = true, isPowerSaveMode = true)),
        )
        assertEquals(
            35_000L,
            BatteryOptimizationPolicy.resolveDirectWsPingIntervalMs(PowerProfile(isInteractive = false, isPowerSaveMode = true)),
        )
    }

    @Test
    fun resolveLanRetryIntervalMs_だんだん延ばし_画面が消えている間と省電力中は長くする() {
        val active = PowerProfile(isInteractive = true, isPowerSaveMode = false)
        assertEquals(
            listOf(15_000L, 30_000L, 60_000L, 120_000L, 300_000L, 300_000L),
            (0..5).map { BatteryOptimizationPolicy.resolveLanRetryIntervalMs(active, it) },
        )
        assertEquals(600_000L, BatteryOptimizationPolicy.resolveLanRetryIntervalMs(active.copy(isInteractive = false), 0))
        assertEquals(600_000L, BatteryOptimizationPolicy.resolveLanRetryIntervalMs(active.copy(isPowerSaveMode = true), 0))
    }

    @Test
    fun shouldSendIdlePing_直近通信が間隔未満ならスキップする() {
        assertFalse(BatteryOptimizationPolicy.shouldSendIdlePing(lastActivityMs = 10_000L, nowMs = 24_999L, intervalMs = 15_000L))
        assertTrue(BatteryOptimizationPolicy.shouldSendIdlePing(lastActivityMs = 10_000L, nowMs = 25_000L, intervalMs = 15_000L))
    }

    @Test
    fun shouldSkipDirectLanCandidates_純粋モバイル回線で中継可かつノック無しのみスキップする() {
        val pureCellular = NetworkMonitor.NetworkSnapshot(
            isMetered = true,
            isWifiConnected = false,
            hasCellular = true,
            hasLocalDirectInterface = false,
        )
        assertTrue(BatteryOptimizationPolicy.shouldSkipDirectLanCandidates(pureCellular, canUseRelay = true, hasDirectDiscovery = false))
        // ノック受信済み・中継不可・Wi-Fi・テザリング(localDirectInterface)はスキップしない
        assertFalse(BatteryOptimizationPolicy.shouldSkipDirectLanCandidates(pureCellular, canUseRelay = true, hasDirectDiscovery = true))
        assertFalse(BatteryOptimizationPolicy.shouldSkipDirectLanCandidates(pureCellular, canUseRelay = false, hasDirectDiscovery = false))
        assertFalse(
            BatteryOptimizationPolicy.shouldSkipDirectLanCandidates(
                pureCellular.copy(isWifiConnected = true),
                canUseRelay = true,
                hasDirectDiscovery = false,
            ),
        )
        assertFalse(
            BatteryOptimizationPolicy.shouldSkipDirectLanCandidates(
                pureCellular.copy(hasLocalDirectInterface = true),
                canUseRelay = true,
                hasDirectDiscovery = false,
            ),
        )
    }

    @Test
    fun isCellularInterfaceName_セルラー系のみtrueを返す() {
        assertTrue(NetworkMonitor.isCellularInterfaceName("rmnet_data0"))
        assertTrue(NetworkMonitor.isCellularInterfaceName("v4-rmnet_data2"))
        assertTrue(NetworkMonitor.isCellularInterfaceName("ccmni0"))
        assertTrue(NetworkMonitor.isCellularInterfaceName("tun0"))
        assertFalse(NetworkMonitor.isCellularInterfaceName("wlan0"))
        assertFalse(NetworkMonitor.isCellularInterfaceName("ap0"))
        assertFalse(NetworkMonitor.isCellularInterfaceName("rndis0"))
    }

    @Test
    fun shouldSendBatteryUpdate_画面OFFかつ残量21以上は5パーセント刻みで間引く() {
        val valid75 = BatteryMonitor.BatteryStatus(level = 75, isCharging = false)
        assertFalse(
            BatteryOptimizationPolicy.shouldSendBatteryUpdate(
                prevSent = valid75,
                current = BatteryMonitor.BatteryStatus(level = -1, isCharging = false),
                isInteractive = true,
            ),
        )
        assertTrue(
            BatteryOptimizationPolicy.shouldSendBatteryUpdate(
                prevSent = null,
                current = valid75,
                isInteractive = false,
            ),
        )
        // 充電状態変化は即通知
        assertTrue(
            BatteryOptimizationPolicy.shouldSendBatteryUpdate(
                prevSent = valid75,
                current = valid75.copy(isCharging = true),
                isInteractive = false,
            ),
        )
        // 画面 OFF + 21%以上: 1%..4% 変化はスキップ、5% 変化で通知
        assertFalse(
            BatteryOptimizationPolicy.shouldSendBatteryUpdate(
                prevSent = valid75,
                current = BatteryMonitor.BatteryStatus(level = 72, isCharging = false),
                isInteractive = false,
            ),
        )
        assertTrue(
            BatteryOptimizationPolicy.shouldSendBatteryUpdate(
                prevSent = valid75,
                current = BatteryMonitor.BatteryStatus(level = 70, isCharging = false),
                isInteractive = false,
            ),
        )
        // 画面 ON 時は 1% 変化でも通知
        assertTrue(
            BatteryOptimizationPolicy.shouldSendBatteryUpdate(
                prevSent = valid75,
                current = BatteryMonitor.BatteryStatus(level = 74, isCharging = false),
                isInteractive = true,
            ),
        )
        // 20% 以下は画面 OFF でも 1% 変化で通知
        assertTrue(
            BatteryOptimizationPolicy.shouldSendBatteryUpdate(
                prevSent = BatteryMonitor.BatteryStatus(level = 20, isCharging = false),
                current = BatteryMonitor.BatteryStatus(level = 19, isCharging = false),
                isInteractive = false,
            ),
        )
    }
}
