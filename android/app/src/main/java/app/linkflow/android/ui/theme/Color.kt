package app.linkflow.android.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

/** 接続経路（LAN / テザリング / Tailscale / 未接続）の色と、その淡い背景色 */
@Immutable
data class RouteColors(
    val color: Color,
    val soft: Color,
)

/**
 * Material の ColorScheme に収まらないアプリ固有の色。
 * 値はデザインモック（Main.dc.html）の D / L / RD / RL に合わせている。
 */
@Immutable
data class LinkFlowExtraColors(
    val isDark: Boolean,
    val surface2: Color,
    val line: Color,
    val mute: Color,
    val priSoft: Color,
    val priText: Color,
    val ok: Color,
    val okSoft: Color,
    val okText: Color,
    val pad: Color,
    val padInk: Color,
    val padMute: Color,
    val padLine: Color,
    val scrim: Color,
    val sheet: Color,
    val off: Color,
    val danger: Color,
    val sleepButton: Color,
    val lan: RouteColors,
    val tethering: RouteColors,
    val tailscale: RouteColors,
    val disconnected: RouteColors,
    // ドラッグ固定中（アンバー）
    val dragBorder: Color,
    val dragSoft: Color,
    val dragInk: Color,
    // 写真の「PC へ送る」エリア
    val zoneRest: Color,
    val zoneOver: Color,
)

internal val DarkExtra = LinkFlowExtraColors(
    isDark = true,
    surface2 = Color(0xFF1E1F23),
    line = Color(0xFF2A2C31),
    mute = Color(0xFFA1A1AA),
    priSoft = Color(0x331A66F5),
    priText = Color(0xFF7FAEFF),
    ok = Color(0xFF34D399),
    okSoft = Color(0x2E34D399),
    okText = Color(0xFF6EE7B7),
    pad = Color(0xFF0A0A0B),
    padInk = Color(0xFFF4F4F5),
    padMute = Color(0xFFA1A1AA),
    padLine = Color(0x33A1A1AA),
    scrim = Color(0x99000000),
    sheet = Color(0xFF141416),
    off = Color(0xFF3F3F46),
    danger = Color(0xFFEF4444),
    sleepButton = Color(0xFFDC2626),
    lan = RouteColors(Color(0xFF34D399), Color(0x3334D399)),
    tethering = RouteColors(Color(0xFFFBBF24), Color(0x33FBBF24)),
    tailscale = RouteColors(Color(0xFFC084FC), Color(0x38C084FC)),
    disconnected = RouteColors(Color(0xFF6B7280), Color(0x336B7280)),
    dragBorder = Color(0xFFF59E0B),
    dragSoft = Color(0x2EF59E0B),
    dragInk = Color(0xFFFCD34D),
    zoneRest = Color(0xFF0B1A36),
    zoneOver = Color(0xFF123473),
)

internal val LightExtra = LinkFlowExtraColors(
    isDark = false,
    surface2 = Color(0xFFEDEDF0),
    line = Color(0xFFDCDCE0),
    mute = Color(0xFF55555E),
    priSoft = Color(0x1A1A66F5),
    priText = Color(0xFF1450C8),
    ok = Color(0xFF059669),
    okSoft = Color(0x24059669),
    okText = Color(0xFF047857),
    pad = Color(0xFF0A0A0B),
    padInk = Color(0xFFF4F4F5),
    padMute = Color(0xFFA1A1AA),
    padLine = Color(0x33A1A1AA),
    scrim = Color(0x59000000),
    sheet = Color(0xFFFFFFFF),
    off = Color(0xFFB4B4BC),
    danger = Color(0xFFDC2626),
    sleepButton = Color(0xFFDC2626),
    lan = RouteColors(Color(0xFF059669), Color(0x24059669)),
    tethering = RouteColors(Color(0xFFB45309), Color(0x24B45309)),
    tailscale = RouteColors(Color(0xFF9333EA), Color(0x249333EA)),
    disconnected = RouteColors(Color(0xFF6B7280), Color(0x296B7280)),
    dragBorder = Color(0xFFF59E0B),
    dragSoft = Color(0x2EF59E0B),
    dragInk = Color(0xFFB45309),
    zoneRest = Color(0xFFE8F0FE),
    zoneOver = Color(0xFFD2E1FD),
)

// Material ColorScheme 用の基本色
internal val DarkBg = Color(0xFF000000)
internal val DarkSurface = Color(0xFF141416)
internal val DarkInk = Color(0xFFFFFFFF)
internal val LightBg = Color(0xFFF5F5F7)
internal val LightSurface = Color(0xFFFFFFFF)
internal val LightInk = Color(0xFF0A0A0A)
internal val Primary = Color(0xFF1A66F5)
internal val OnPrimary = Color(0xFFFFFFFF)
