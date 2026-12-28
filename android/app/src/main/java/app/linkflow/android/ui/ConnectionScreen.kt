package app.linkflow.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.outlined.DesktopWindows
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.MonitorHeart
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.linkflow.android.BuildConfig
import app.linkflow.android.data.AuthStore
import app.linkflow.android.data.Entitlement
import app.linkflow.android.data.NetworkMonitor
import app.linkflow.android.data.PcClient
import app.linkflow.android.data.Protocol
import app.linkflow.android.ui.theme.LinkFlowTheme

/**
 * 接続（右下のチップを押したときの画面）。
 * 接続状況・接続先・経路・端末の回線と、再接続・ほかの PC への切り替え・診断。
 * 以前の接続シートにあった機能（PC の切り替え・手動再接続・QR ペアリング）はここにある。
 */
@Composable
internal fun ConnectionScreen(
    pcClient: PcClient,
    isPaired: Boolean,
    connectionState: PcClient.ConnectionState,
    networkSnapshot: NetworkMonitor.NetworkSnapshot,
    savedPcName: String? = null,
    onBack: () -> Unit,
    onOpenPairing: () -> Unit,
) {
    val extra = LinkFlowTheme.extra
    val kind = routeKindOf(isPaired, connectionState.status, connectionState.transport)
    var showDiagnosis by rememberSaveable { mutableStateOf(false) }
    var showSwitcher by rememberSaveable { mutableStateOf(false) }

    BackHandler { if (showDiagnosis) showDiagnosis = false else onBack() }

    val activePcId by pcClient.activePcId.collectAsState()
    val pairedPcs = remember(activePcId, isPaired, showSwitcher) { pcClient.pairedPcs() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (showDiagnosis) {
            SubHeader(title = "診断", onBack = { showDiagnosis = false })
            DiagnosisContent(kind = kind, connectionState = connectionState, networkSnapshot = networkSnapshot, savedPcName = savedPcName)
        } else {
            SubHeader(title = "接続", onBack = onBack)

            ListCard(
                rows = listOf(
                    {
                        ListRow(
                            icon = Icons.Outlined.MonitorHeart,
                            label = "接続状況",
                            value = kind.statusText(),
                            valueColor = if (kind.isConnected()) MaterialTheme.colorScheme.onSurface else extra.mute,
                        )
                    },
                    {
                        ListRow(
                            icon = Icons.Outlined.DesktopWindows,
                            label = "接続先",
                            value = connectionState.pcName?.takeIf { it.isNotBlank() } ?: savedPcName ?: "PC",
                        )
                    },
                    {
                        ListRow(
                            icon = Icons.Outlined.Link,
                            label = "経路",
                            value = kind.pathName(),
                        )
                    },
                    {
                        ListRow(
                            icon = Icons.Outlined.PhoneAndroid,
                            label = "端末の回線",
                            value = networkLineLabel(networkSnapshot.isWifiConnected, networkSnapshot.hasCellular),
                        )
                    },
                ),
            )

            ListCard(
                rows = listOf(
                    {
                        ListRow(
                            icon = Icons.AutoMirrored.Outlined.HelpOutline,
                            label = "診断",
                            onClick = { showDiagnosis = true },
                        )
                    },
                ),
            )

            LfButton(
                onClick = { pcClient.reconnectNow() },
                enabled = isPaired,
                height = 52.dp,
                radius = 16.dp,
                modifier = Modifier.fillMaxWidth(),
            ) {
                LfButtonIcon(Icons.Outlined.Refresh)
                LfButtonLabel("再接続", size = 15)
            }
            LfButton(
                onClick = { showSwitcher = !showSwitcher },
                height = 52.dp,
                radius = 16.dp,
                modifier = Modifier.fillMaxWidth(),
            ) {
                LfButtonIcon(Icons.Outlined.SwapHoriz)
                LfButtonLabel("ほかの PC に切り替え", size = 15)
            }

            if (showSwitcher) {
                PcSwitcher(
                    pcs = pairedPcs,
                    activePcId = activePcId,
                    onSelect = { pcClient.switchActivePc(it) },
                    onAdd = onOpenPairing,
                )
            }
        }
    }
}

/** 登録済みの PC の切り替え（同時につなぐのは選んだ 1 台だけ）と、PC の追加 */
@Composable
private fun PcSwitcher(
    pcs: List<AuthStore.PairedPc>,
    activePcId: String?,
    onSelect: (String) -> Unit,
    onAdd: () -> Unit,
) {
    val extra = LinkFlowTheme.extra
    Text(
        text = "同時につなぐのは、選んだ 1 台だけです",
        fontSize = 13.sp,
        color = extra.mute,
        modifier = Modifier.padding(start = 4.dp),
    )
    if (pcs.isNotEmpty()) {
        LfCard(radius = 22.dp) {
            pcs.forEachIndexed { index, pc ->
                if (index > 0) ListDivider()
                val active = pc.pcId == activePcId
                ListRow(
                    icon = Icons.Outlined.DesktopWindows,
                    label = pc.pcName.ifBlank { "PC" },
                    value = if (active) "接続先" else "切り替える",
                    valueColor = if (active) extra.okText else extra.priText,
                    showChevron = false,
                    onClick = if (active) null else ({ onSelect(pc.pcId) }),
                )
            }
        }
    }
    LfButton(
        onClick = onAdd,
        height = 52.dp,
        radius = 16.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        LfButtonIcon(Icons.Default.Add)
        LfButtonLabel("PC を追加（QR ペアリング）", size = 15)
    }
}

/** 診断：いまの経路の説明と、つながらないときの手がかり */
@Composable
private fun DiagnosisContent(
    kind: RouteKind,
    connectionState: PcClient.ConnectionState,
    networkSnapshot: NetworkMonitor.NetworkSnapshot,
    savedPcName: String?,
) {
    val extra = LinkFlowTheme.extra
    val host = connectionState.connectedHost
    val hostText = when {
        host.isNullOrBlank() -> "-"
        host == Protocol.RELAY_VIRTUAL_HOST -> "中継経由"
        else -> host
    }
    Text(
        text = kind.explanation(),
        fontSize = 14.sp,
        color = extra.mute,
        modifier = Modifier.padding(horizontal = 4.dp),
    )
    LfCard(radius = 22.dp) {
        val rows = listOf(
            "接続状況" to kind.statusText(),
            "接続先" to (connectionState.pcName?.takeIf { it.isNotBlank() } ?: savedPcName ?: "-"),
            "接続先のアドレス" to hostText,
            "経路" to kind.pathName(),
            "探す順番" to "同一 Wi-Fi → テザリング → 外出先",
            "Wi-Fi" to (if (networkSnapshot.isWifiConnected) "つながっています" else "つながっていません"),
            "モバイル回線" to (if (networkSnapshot.hasCellular) "あります" else "ありません"),
            "直近のエラー" to (Entitlement.displayMessage(connectionState.lastError, BuildConfig.BILLING_ENABLED)?.takeIf { it.isNotBlank() } ?: "なし"),
        )
        rows.forEachIndexed { index, (label, value) ->
            if (index > 0) ListDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(text = label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(0.9f))
                Text(text = value, fontSize = 14.sp, color = extra.mute, modifier = Modifier.weight(1.3f))
            }
        }
    }
}
