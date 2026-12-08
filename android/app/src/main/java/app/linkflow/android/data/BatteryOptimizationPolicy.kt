package app.linkflow.android.data

import kotlin.math.abs

/**
 * 端末の画面点灯状態と Android 省電力（バッテリーセーバー）状態。
 */
data class PowerProfile(
    val isInteractive: Boolean = true,
    val isPowerSaveMode: Boolean = false,
)

/**
 * 電池最適化のための通信間隔・送信判定をまとめた純粋ポリシー。
 */
object BatteryOptimizationPolicy {
    private const val RELAY_PING_ACTIVE_PEER_ONLINE_MS = 30_000L
    private const val RELAY_PING_BALANCED_MS = 60_000L
    private const val RELAY_PING_IDLE_MS = 90_000L
    private const val RELAY_PING_POWER_SAVE_IDLE_MS = 120_000L

    private const val DIRECT_WS_PING_ACTIVE_MS = 15_000L
    private const val DIRECT_WS_PING_IDLE_MS = 35_000L

    private const val BATTERY_CRITICAL_THRESHOLD = 20
    private const val BATTERY_IDLE_STEP_PERCENT = 5

    const val DIRECT_DISCOVERY_FRESH_MS = 30_000L

    fun resolveRelayPingIntervalMs(profile: PowerProfile, peerOnline: Boolean): Long = when {
        profile.isInteractive && peerOnline && !profile.isPowerSaveMode -> RELAY_PING_ACTIVE_PEER_ONLINE_MS
        profile.isInteractive -> RELAY_PING_BALANCED_MS
        peerOnline && !profile.isPowerSaveMode -> RELAY_PING_BALANCED_MS
        peerOnline -> RELAY_PING_IDLE_MS
        !profile.isPowerSaveMode -> RELAY_PING_IDLE_MS
        else -> RELAY_PING_POWER_SAVE_IDLE_MS
    }

    fun resolveDirectWsPingIntervalMs(profile: PowerProfile): Long =
        if (profile.isInteractive && !profile.isPowerSaveMode) {
            DIRECT_WS_PING_ACTIVE_MS
        } else {
            DIRECT_WS_PING_IDLE_MS
        }

    fun shouldSendIdlePing(lastActivityMs: Long, nowMs: Long, intervalMs: Long): Boolean =
        nowMs - lastActivityMs >= intervalMs

    fun shouldSkipDirectLanCandidates(
        snapshot: NetworkMonitor.NetworkSnapshot,
        canUseRelay: Boolean,
        hasDirectDiscovery: Boolean,
    ): Boolean = !snapshot.isWifiConnected &&
        !snapshot.hasLocalDirectInterface &&
        snapshot.hasCellular &&
        canUseRelay &&
        !hasDirectDiscovery

    fun shouldSendBatteryUpdate(
        prevSent: BatteryMonitor.BatteryStatus?,
        current: BatteryMonitor.BatteryStatus,
        isInteractive: Boolean,
    ): Boolean {
        if (!current.isValid) return false
        if (prevSent == null || !prevSent.isValid) return true
        if (current.isCharging != prevSent.isCharging) return true
        if (current.level <= BATTERY_CRITICAL_THRESHOLD || isInteractive) {
            return current.level != prevSent.level
        }
        return abs(current.level - prevSent.level) >= BATTERY_IDLE_STEP_PERCENT
    }
}
