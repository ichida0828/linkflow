package app.linkflow.android.ui

import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.linkflow.android.data.AuthStore
import app.linkflow.android.data.NetworkMonitor
import app.linkflow.android.data.PcClient
import app.linkflow.android.data.Protocol
import app.linkflow.android.ui.theme.LinkFlowTheme
import kotlinx.coroutines.launch

/** 接続状況を 1 つにまとめた表示用の値（ピーク表示・展開中の見出しの両方で使う） */
internal data class RouteUi(
    val color: Color,
    val soft: Color,
    val label: String,
    val peer: String,
    val target: String,
    val path: String,
)

@Composable
internal fun rememberRouteUi(
    isPaired: Boolean,
    connectionState: PcClient.ConnectionState,
): RouteUi {
    val extra = LinkFlowTheme.extra
    val pcName = connectionState.pcName
    val host = connectionState.connectedHost
    val targetLabel = buildString {
        append(pcName ?: "ペアリング済み PC")
        if (!host.isNullOrBlank() && host != Protocol.RELAY_VIRTUAL_HOST) append("（$host）")
    }

    if (!isPaired) {
        return RouteUi(
            color = extra.disconnected.color,
            soft = extra.disconnected.soft,
            label = "未ペアリング",
            peer = "",
            target = "まだ PC とペアリングされていません",
            path = "QR ペアリングで PC と連携してください",
        )
    }

    val connected = connectionState.status == PcClient.ConnectionStatus.CONNECTED
    val transport = connectionState.transport
    if (connected && transport != Protocol.TransportType.DISCONNECTED) {
        val (colors, name, path) = when (transport) {
            Protocol.TransportType.LAN -> Triple(extra.lan, "LAN", "同じ Wi-Fi（mDNS で発見）")
            Protocol.TransportType.TETHERING -> Triple(extra.tethering, "テザリング", "スマホのテザリングに PC が直結")
            Protocol.TransportType.RELAY -> Triple(extra.relay, "クラウド中継", "E2E 暗号化クラウド中継（外出先）")
            Protocol.TransportType.P2P -> Triple(extra.relay, "P2P", "スマホと PC が直接つながっています（外出先・中継は待機）")
            Protocol.TransportType.DISCONNECTED -> Triple(extra.disconnected, "未接続", "")
        }
        return RouteUi(
            color = colors.color,
            soft = colors.soft,
            label = "$name で接続中",
            peer = pcName.orEmpty(),
            target = targetLabel,
            path = path,
        )
    }

    val connecting = connectionState.status == PcClient.ConnectionStatus.CONNECTING
    return RouteUi(
        color = extra.disconnected.color,
        soft = extra.disconnected.soft,
        label = if (connecting) "接続中..." else "未接続（再接続を待っています）",
        peer = "",
        target = if (pcName != null) targetLabel else "探索中",
        path = "LAN → テザリング → クラウド中継 の順に探しています",
    )
}

private val PeekHeight = 38.dp
private val GlowLineHeight = 3.dp

/**
 * ナビゲーションバーの上に常時見えるクイックシート。
 * 上へドラッグ/タップで展開し、下へドラッグ/背景タップ/戻るボタンで閉じる。
 * 呼び出し側はコンテンツ領域いっぱいにこの関数を重ねる（背景スクリムも内部で描く）。
 */
@Composable
internal fun QuickSheet(
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    isPaired: Boolean,
    connectionState: PcClient.ConnectionState,
    networkSnapshot: NetworkMonitor.NetworkSnapshot,
    pcClient: PcClient,
    onOpenPairing: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val extra = LinkFlowTheme.extra
    val density = LocalDensity.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val route = rememberRouteUi(isPaired, connectionState)

    var urlInput by remember { mutableStateOf("") }
    var isSendingUrl by remember { mutableStateOf(false) }
    var urlFeedback by remember { mutableStateOf<Pair<Boolean, String>?>(null) }

    BackHandler(enabled = expanded) { onExpandedChange(false) }

    // シートを開いたとき、クリップボードに URL があり入力欄が空なら自動で入れる
    LaunchedEffect(expanded) {
        if (expanded && urlInput.isBlank()) {
            val clipText = readClipboardText(context)
            val url = clipText?.let { extractFirstHttpUrl(it) }
            if (url != null && urlInput.isBlank()) {
                urlInput = url
                urlFeedback = null
            }
        }
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val expandedHeight = minOf(maxHeight - 16.dp, 520.dp)
        val sheetHeight by animateDpAsState(
            targetValue = if (expanded) expandedHeight else PeekHeight + GlowLineHeight,
            animationSpec = tween(durationMillis = 320, easing = CubicBezierEasing(0.2f, 0.8f, 0.2f, 1f)),
            label = "quickSheetHeight",
        )

        if (expanded) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(extra.scrim)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClickLabel = "シートを閉じる",
                    ) { onExpandedChange(false) }
                    .semantics { contentDescription = "シートを閉じる" },
            )
        }

        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(sheetHeight)
                .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                .background(extra.sheet),
        ) {
            // 接続経路の色の光る線
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(GlowLineHeight)
                    .background(route.color),
            )

            // ピーク部分（ドラッグ/タップで開閉）
            val dragThresholdPx = with(density) { 20.dp.toPx() }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(PeekHeight)
                    .pointerInput(expanded) {
                        var total = 0f
                        detectVerticalDragGestures(
                            onDragStart = { total = 0f },
                            onDragEnd = {
                                if (total < -dragThresholdPx) onExpandedChange(true)
                                else if (total > dragThresholdPx) onExpandedChange(false)
                            },
                            onDragCancel = { total = 0f },
                            onVerticalDrag = { change, amount ->
                                change.consume()
                                total += amount
                            },
                        )
                    }
                    .semantics {
                        role = Role.Button
                        contentDescription = "接続状況シート"
                        stateDescription = if (expanded) "展開中" else "折りたたみ中"
                    }
                    .clickable(onClickLabel = if (expanded) "シートを閉じる" else "シートを開く") {
                        onExpandedChange(!expanded)
                    }
                    .padding(horizontal = 18.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically),
            ) {
                Box(
                    modifier = Modifier
                        .width(32.dp)
                        .height(3.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(extra.line),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    RouteDot(route = route, size = 8.dp, halo = 4.dp)
                    Text(
                        text = route.label,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (route.peer.isNotEmpty()) {
                        Text(
                            text = route.peer,
                            fontSize = 14.sp,
                            color = extra.mute,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    if (expanded) {
                        Text(
                            text = "下へ引くと閉じる",
                            fontSize = 13.sp,
                            color = extra.mute,
                            maxLines = 1,
                        )
                    }
                }
            }

            // 展開時の中身
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // 2 台以上ペアリングしているときだけ、接続する PC の切り替えを出す
                val activePcId by pcClient.activePcId.collectAsState()
                val pairedPcs = remember(activePcId, isPaired, expanded) { pcClient.pairedPcs() }
                if (pairedPcs.size >= 2) {
                    PcSwitchSection(
                        pcs = pairedPcs,
                        activePcId = activePcId,
                        onSelect = { pcClient.switchActivePc(it) },
                    )
                }
                ConnectionSection(
                    route = route,
                    isPaired = isPaired,
                    networkSnapshot = networkSnapshot,
                    onReconnect = { pcClient.reconnectNow() },
                    onOpenPairing = {
                        onExpandedChange(false)
                        onOpenPairing()
                    },
                )
                UrlSection(
                    urlInput = urlInput,
                    onUrlChange = {
                        urlInput = it
                        urlFeedback = null
                    },
                    isSending = isSendingUrl,
                    feedback = urlFeedback,
                    onPaste = {
                        val clip = readClipboardText(context).orEmpty().trim()
                        if (clip.isNotEmpty()) {
                            urlInput = clip
                            urlFeedback = null
                        }
                    },
                    onSend = {
                        if (isSendingUrl) return@UrlSection
                        scope.launch {
                            isSendingUrl = true
                            val result = pcClient.sendUrlToPc(urlInput)
                            isSendingUrl = false
                            urlFeedback = if (result.isSuccess) {
                                urlInput = ""
                                true to "PC で URL を開きました"
                            } else {
                                false to (result.exceptionOrNull()?.message ?: "送信に失敗しました")
                            }
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun RouteDot(route: RouteUi, size: Dp, halo: Dp) {
    Box(
        modifier = Modifier
            .size(size + halo * 2)
            .clip(CircleShape)
            .background(route.soft),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(size)
                .clip(CircleShape)
                .background(route.color),
        )
    }
}

/** 接続する PC の切り替え（同時につなぐのは選んだ 1 台だけ） */
@Composable
private fun PcSwitchSection(
    pcs: List<AuthStore.PairedPc>,
    activePcId: String?,
    onSelect: (String) -> Unit,
) {
    val extra = LinkFlowTheme.extra
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(extra.surface2)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(text = "接続する PC", fontSize = 13.sp, color = extra.mute)
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            pcs.forEach { pc ->
                val selected = pc.pcId == activePcId
                LfButton(
                    onClick = { onSelect(pc.pcId) },
                    height = 38.dp,
                    container = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
                    content = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                    border = if (selected) null else extra.line,
                    description = if (selected) "${pc.pcName} に接続中" else "${pc.pcName} へ切り替える",
                ) { LfButtonLabel(pc.pcName.ifBlank { "PC" }) }
            }
        }
    }
}

@Composable
private fun ConnectionSection(
    route: RouteUi,
    isPaired: Boolean,
    networkSnapshot: NetworkMonitor.NetworkSnapshot,
    onReconnect: () -> Unit,
    onOpenPairing: () -> Unit,
) {
    val extra = LinkFlowTheme.extra
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(extra.surface2)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            RouteDot(route = route, size = 10.dp, halo = 5.dp)
            Text(
                text = route.label,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
            )
        }

        Column(
            modifier = Modifier.padding(horizontal = 4.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            InfoLine("接続先", route.target)
            InfoLine("経路", route.path)
            val networkLabel = when {
                networkSnapshot.isWifiConnected -> "Wi-Fi"
                networkSnapshot.hasCellular -> "モバイル回線"
                else -> "未検出"
            }
            InfoLine("端末の回線", networkLabel)
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            LfButton(
                onClick = onReconnect,
                enabled = isPaired,
                height = 42.dp,
                container = MaterialTheme.colorScheme.primary,
                content = MaterialTheme.colorScheme.onPrimary,
                border = null,
                modifier = Modifier.weight(1f),
            ) { LfButtonLabel("手動再接続") }
            LfButton(
                onClick = onOpenPairing,
                height = 42.dp,
                container = Color.Transparent,
                modifier = Modifier.weight(1f),
            ) { LfButtonLabel("QR ペアリング") }
        }
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(text = label, fontSize = 13.sp, color = LinkFlowTheme.extra.mute)
        Text(text = value, fontSize = 13.sp, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun UrlSection(
    urlInput: String,
    onUrlChange: (String) -> Unit,
    isSending: Boolean,
    feedback: Pair<Boolean, String>?,
    onPaste: () -> Unit,
    onSend: () -> Unit,
) {
    val extra = LinkFlowTheme.extra
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(extra.surface2)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "URL を PC のブラウザで開く",
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = extra.mute,
            modifier = Modifier.padding(start = 4.dp),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            LfTextField(
                value = urlInput,
                onValueChange = onUrlChange,
                placeholder = "https://...",
                height = 44.dp,
                containerColor = MaterialTheme.colorScheme.background,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                contentDescription = "PC で開く URL",
                modifier = Modifier.weight(1f),
            )
            LfButton(
                onClick = onPaste,
                enabled = !isSending,
                container = Color.Transparent,
                description = "貼り付け",
                horizontalPadding = 0.dp,
                modifier = Modifier.width(44.dp),
            ) { LfButtonIcon(Icons.Default.ContentPaste) }
            LfButton(
                onClick = onSend,
                enabled = !isSending && urlInput.isNotBlank(),
                container = MaterialTheme.colorScheme.primary,
                content = MaterialTheme.colorScheme.onPrimary,
                border = null,
            ) {
                if (isSending) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                }
                LfButtonLabel("PC で開く")
            }
        }
        if (feedback != null) {
            Text(
                text = feedback.second,
                fontSize = 12.sp,
                color = if (feedback.first) extra.okText else MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(start = 4.dp),
            )
        } else {
            Text(
                text = "スマホのクリップボードに URL があると自動で入ります",
                fontSize = 12.sp,
                color = extra.mute,
                modifier = Modifier.padding(start = 4.dp),
            )
        }
    }
}

private fun readClipboardText(context: Context): String? = runCatching {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
}.getOrNull()
