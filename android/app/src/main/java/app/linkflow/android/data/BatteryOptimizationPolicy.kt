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

    /** 中継・P2P の間に LAN を試し直す間隔。だんだん延ばし、最後の値を繰り返す */
    private val LAN_RETRY_ACTIVE_MS = longArrayOf(15_000L, 30_000L, 60_000L, 120_000L, 300_000L)
    private const val LAN_RETRY_IDLE_MS = 600_000L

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

    /** 中継・P2P の間に、次に LAN を試すまでの時間。画面が消えている間と省電力中は長くする */
    fun resolveLanRetryIntervalMs(profile: PowerProfile, attempt: Int): Long =
        if (profile.isInteractive && !profile.isPowerSaveMode) {
            LAN_RETRY_ACTIVE_MS[attempt.coerceIn(0, LAN_RETRY_ACTIVE_MS.lastIndex)]
        } else {
            LAN_RETRY_IDLE_MS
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
