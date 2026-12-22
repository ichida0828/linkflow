package app.linkflow.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.linkflow.android.data.PcClient
import app.linkflow.android.data.Protocol
import app.linkflow.android.ui.theme.LinkFlowTheme

/** 接続の種類。チップの点の色・略称・「接続」画面の文言がこれで決まる */
internal enum class RouteKind { UNPAIRED, CONNECTING, DISCONNECTED, LAN, TETHERING, P2P, RELAY }

internal fun routeKindOf(
    isPaired: Boolean,
    status: PcClient.ConnectionStatus,
    transport: Protocol.TransportType,
): RouteKind {
    if (!isPaired) return RouteKind.UNPAIRED
    if (status == PcClient.ConnectionStatus.CONNECTED) {
        when (transport) {
            Protocol.TransportType.LAN -> return RouteKind.LAN
            Protocol.TransportType.TETHERING -> return RouteKind.TETHERING
            Protocol.TransportType.P2P -> return RouteKind.P2P
            Protocol.TransportType.RELAY -> return RouteKind.RELAY
            Protocol.TransportType.DISCONNECTED -> Unit
        }
    }
    return if (status == PcClient.ConnectionStatus.CONNECTING) RouteKind.CONNECTING else RouteKind.DISCONNECTED
}

/** つながっているか（「再接続」ボタンを出すかの判断に使う） */
internal fun RouteKind.isConnected(): Boolean =
    this == RouteKind.LAN || this == RouteKind.TETHERING || this == RouteKind.P2P || this == RouteKind.RELAY

/** チップの右に出す経路の略称（設計書: LAN / テザリング / P2P / クラウド中継 / 未接続） */
internal fun RouteKind.abbreviation(): String = when (this) {
    RouteKind.LAN -> "LAN"
    RouteKind.TETHERING -> "テザリング"
    RouteKind.P2P -> "P2P"
    RouteKind.RELAY -> "クラウド中継"
    RouteKind.CONNECTING -> "接続中"
    RouteKind.DISCONNECTED -> "未接続"
    RouteKind.UNPAIRED -> "未ペアリング"
}

/** 「接続」画面の「経路」の値（設計書: 同一 Wi-Fi・テザリング・外出先（直接）・外出先（中継）） */
internal fun RouteKind.pathName(): String = when (this) {
    RouteKind.LAN -> "同一 Wi-Fi（LAN）"
    RouteKind.TETHERING -> "テザリング"
    RouteKind.P2P -> "外出先（直接）"
    RouteKind.RELAY -> "外出先（中継）"
    RouteKind.CONNECTING -> "探しています"
    RouteKind.DISCONNECTED -> "つながっていません"
    RouteKind.UNPAIRED -> "ペアリングしていません"
}

/** 「接続」画面の「接続状況」の値 */
internal fun RouteKind.statusText(): String = when (this) {
    RouteKind.LAN -> "LAN で接続中"
    RouteKind.TETHERING -> "テザリングで接続中"
    RouteKind.P2P -> "P2P で接続中"
    RouteKind.RELAY -> "クラウド中継で接続中"
    RouteKind.CONNECTING -> "接続中…"
    RouteKind.DISCONNECTED -> "未接続"
    RouteKind.UNPAIRED -> "未ペアリング"
}

/** 診断に出す、経路ごとの説明 */
internal fun RouteKind.explanation(): String = when (this) {
    RouteKind.LAN -> "同じ Wi-Fi の中で、PC と直接つながっています。"
    RouteKind.TETHERING -> "スマホのテザリングに PC がつながっています。"
    RouteKind.P2P -> "外出先で、スマホと PC が直接つながっています（中継は待機）。"
    RouteKind.RELAY -> "外出先で、暗号化した中継を通してつながっています。"
    RouteKind.CONNECTING -> "同一 Wi-Fi → テザリング → 外出先 の順に PC を探しています。"
    RouteKind.DISCONNECTED -> "PC が見つかっていません。同一 Wi-Fi → テザリング → 外出先 の順に探し続けます。"
    RouteKind.UNPAIRED -> "PC とペアリングすると、ここに状況が出ます。"
}

/** 端末の回線の表示名 */
internal fun networkLineLabel(isWifiConnected: Boolean, hasCellular: Boolean): String = when {
    isWifiConnected -> "Wi-Fi"
    hasCellular -> "モバイル回線"
    else -> "未検出"
}

/** チップ・接続画面で使う、経路の色 */
@Composable
internal fun routeColor(kind: RouteKind): Color {
    val extra = LinkFlowTheme.extra
    return when (kind) {
        RouteKind.LAN -> extra.lan.color
        RouteKind.TETHERING -> extra.tethering.color
        RouteKind.P2P -> extra.p2p.color
        RouteKind.RELAY -> extra.relay.color
        else -> extra.disconnected.color
    }
}

/**
 * 画面の右下に出す接続のチップ（`● 相手の名前  経路の略称  >`）。押すと「接続」画面。
 * つながっていないときは左に「再接続」ボタンも出す。
 */
@Composable
internal fun ConnectionChipBar(
    kind: RouteKind,
    peerName: String,
    onOpenConnection: () -> Unit,
    onReconnect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val extra = LinkFlowTheme.extra
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!kind.isConnected() && kind != RouteKind.UNPAIRED) {
            // 押せる大きさは 48dp 以上にし、見た目は設計書の細いボタンのまま
            Box(
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .clickable(role = Role.Button, onClickLabel = "PC へつなぎ直す", onClick = onReconnect)
                    .semantics { contentDescription = "再接続" },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .height(32.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(extra.priSoft)
                        .padding(horizontal = 14.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "再接続",
                        color = extra.priText,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                    )
                }
            }
        }
        val label = "${peerName.ifBlank { "PC" }}  ${kind.abbreviation()}"
        Box(
            modifier = Modifier
                .heightIn(min = 48.dp)
                .clickable(role = Role.Button, onClickLabel = "接続の詳細を開く", onClick = onOpenConnection)
                .semantics { contentDescription = "接続の状況：$label" },
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, extra.line),
            ) {
                Row(
                    modifier = Modifier
                        .height(36.dp)
                        .padding(start = 12.dp, end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(routeColor(kind)),
                    )
                    Text(
                        text = peerName.ifBlank { "PC" },
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 150.dp),
                    )
                    Text(
                        text = kind.abbreviation(),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (kind.isConnected()) MaterialTheme.colorScheme.onSurface else extra.mute,
                        maxLines = 1,
                    )
                    Icon(
                        Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        tint = extra.mute,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}
