package app.linkflow.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.KeyboardReturn
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.filled.VolumeDown
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.ModeStandby
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.linkflow.android.data.ClipboardHelper
import app.linkflow.android.data.PcClient
import app.linkflow.android.data.PcScreenViewerClient
import app.linkflow.android.data.Protocol
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

private enum class PendingPowerAction(
    val command: String,
    val title: String,
    val description: String,
) {
    LOCK("lock", "PC をロックしますか？", "接続中の PC をロック画面に切り替えます。"),
    SLEEP("sleep", "PC をスリープしますか？", "接続中の PC をスリープ状態に移行します。"),
}

private const val TOUCHPAD_MOVE_SLOP_PX = 12f
private const val MIRROR_TAP_SLOP_PX = 28f
private const val DOUBLE_TAP_WINDOW_MS = 320L
private const val DOUBLE_TAP_DISTANCE_PX = 48f
private const val POINTER_BATCH_INTERVAL_MS = 16L
private const val SCROLL_VERTICAL_GAIN = 3.2f
private const val SCROLL_HORIZONTAL_GAIN = -2.5f
private const val SCROLL_SEND_THRESHOLD = 24

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RemoteControlScreen(
    isPaired: Boolean,
    connectionState: PcClient.ConnectionState,
    clipboardHelper: ClipboardHelper,
    pcClient: PcClient,
    pcScreenViewerClient: PcScreenViewerClient,
    onOpenPairing: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val scrollState = rememberScrollState()

    var selectedSubTab by remember { mutableIntStateOf(0) }
    var sensitivity by remember { mutableFloatStateOf(1.5f) }
    var textInput by remember { mutableStateOf("") }
    var isSendingClipboard by remember { mutableStateOf(false) }
    var isSendingText by remember { mutableStateOf(false) }
    var isDragLocked by remember { mutableStateOf(false) }
    var feedbackMessage by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var pendingPowerAction by remember { mutableStateOf<PendingPowerAction?>(null) }

    var isPointerBusy by remember { mutableStateOf(false) }

    val currentSensitivity by rememberUpdatedState(sensitivity)
    val latestDragLocked by rememberUpdatedState(isDragLocked)
    val latestRemoteInputError by pcClient.lastRemoteInputError.collectAsState()

    LaunchedEffect(latestRemoteInputError) {
        val err = latestRemoteInputError
        if (err != null) {
            feedbackMessage = false to "PC 操作エラー: ${err.second}"
        }
    }

    fun releaseDragLockIfNeeded() {
        if (latestDragLocked) {
            isDragLocked = false
            if (isPaired) {
                pcClient.sendRemoteInputAsync(
                    Protocol.RemoteInputCommand.MouseButton(button = "left", down = false),
                )
            }
        }
    }

    DisposableEffect(selectedSubTab) {
        if (selectedSubTab != 0) {
            releaseDragLockIfNeeded()
        }
        onDispose {}
    }

    DisposableEffect(Unit) {
        onDispose {
            releaseDragLockIfNeeded()
        }
    }

    fun sendCommand(command: Protocol.RemoteInputCommand, feedbackOnError: Boolean = true) {
        if (!isPaired) {
            feedbackMessage = false to "先に PC とペアリングしてください"
            return
        }
        scope.launch {
            val res = pcClient.sendRemoteInput(command)
            if (res.isFailure && feedbackOnError) {
                feedbackMessage = false to (res.exceptionOrNull()?.message ?: "操作の送信に失敗しました")
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .verticalScroll(scrollState, enabled = !isPointerBusy),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "PC リモコン",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = when (connectionState.status) {
                        PcClient.ConnectionStatus.CONNECTED ->
                            "接続中: ${connectionState.pcName ?: "PC"}（${connectionState.transport.displayLabel}）"
                        PcClient.ConnectionStatus.CONNECTING -> "PC へ接続中..."
                        PcClient.ConnectionStatus.DISCONNECTED ->
                            if (isPaired) "未接続（操作時に REST フォールバックを試行）" else "未ペアリング"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (!isPaired) {
                Button(onClick = onOpenPairing) {
                    Text("ペアリング")
                }
            }
        }

        // モード切替タブ（タッチパッド / PC画面ミラー）
        TabRow(selectedTabIndex = selectedSubTab) {
            Tab(
                selected = selectedSubTab == 0,
                onClick = { selectedSubTab = 0 },
                text = { Text("タッチパッド") },
                icon = { Icon(Icons.Default.TouchApp, contentDescription = null, modifier = Modifier.size(18.dp)) },
            )
            Tab(
                selected = selectedSubTab == 1,
                onClick = { selectedSubTab = 1 },
                text = { Text("PC画面ミラー") },
                icon = { Icon(Icons.Default.DesktopWindows, contentDescription = null, modifier = Modifier.size(18.dp)) },
            )
        }

        if (feedbackMessage != null) {
            val (ok, msg) = feedbackMessage!!
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = if (ok) Color(0xFFDCFCE7) else MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (ok) Color(0xFF14532D) else MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }

        if (selectedSubTab == 1) {
            PcScreenMirrorSection(
                isPaired = isPaired,
                pcClient = pcClient,
                pcScreenViewerClient = pcScreenViewerClient,
                textInput = textInput,
                onTextInputChange = { textInput = it },
                isSendingText = isSendingText,
                onSendText = {
                    val content = textInput
                    if (content.isEmpty() || isSendingText) return@PcScreenMirrorSection
                    if (!isPaired) {
                        feedbackMessage = false to "先に PC とペアリングしてください"
                        return@PcScreenMirrorSection
                    }
                    scope.launch {
                        isSendingText = true
                        val res = pcClient.sendRemoteInput(Protocol.RemoteInputCommand.TextInput(content))
                        isSendingText = false
                        if (res.isSuccess) {
                            textInput = ""
                            feedbackMessage = true to "テキストを送信しました"
                        } else {
                            feedbackMessage = false to (res.exceptionOrNull()?.message ?: "テキスト送信に失敗しました")
                        }
                    }
                },
                onSendCommand = { cmd -> sendCommand(cmd) },
                onPointerInteractionChanged = { busy -> isPointerBusy = busy },
                onOpenPairing = onOpenPairing,
            )
            return@Column
        }

        // クリップボード即送信ボタン
        Button(
            onClick = {
                if (isSendingClipboard) return@Button
                if (!isPaired) {
                    feedbackMessage = false to "先に PC とペアリングしてください"
                    return@Button
                }
                scope.launch {
                    isSendingClipboard = true
                    val result = clipboardHelper.syncCurrentClipboardToPc(pcClient, force = true)
                    isSendingClipboard = false
                    feedbackMessage = when (result) {
                        is ClipboardHelper.SyncResult.SentText -> true to "クリップボードのテキストを PC へ送信しました"
                        is ClipboardHelper.SyncResult.SentImage -> true to "クリップボードの画像を PC へ送信しました"
                        ClipboardHelper.SyncResult.Empty -> false to "送信できるテキストまたは画像がありません"
                        ClipboardHelper.SyncResult.IgnoredByLoopGuard -> true to "直前に同期した内容と同一です"
                        is ClipboardHelper.SyncResult.Failed -> false to "送信失敗: ${result.reason}"
                    }
                }
            },
            enabled = !isSendingClipboard,
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (isSendingClipboard) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onPrimary,
                )
                Spacer(Modifier.width(8.dp))
            } else {
                Icon(Icons.Default.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
            }
            Text("スマホのクリップボードを PC へ即送信")
        }

        // タッチパッド領域（1本指移動・タップ左クリック・2本指タップ右クリック・2本指スクロール）
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = Color(0xFF0F172A),
                    border = BorderStroke(
                        width = if (isDragLocked) 2.5.dp else 1.5.dp,
                        color = if (isDragLocked) Color(0xFFF59E0B) else MaterialTheme.colorScheme.primary.copy(alpha = 0.6f),
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(210.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .pointerInput(isPaired) {
                            awaitEachGesture {
                                val firstDown = awaitFirstDown(requireUnconsumed = false)
                                isPointerBusy = true
                                try {
                                    val downTime = System.currentTimeMillis()
                                    val startPos = firstDown.position
                                    var maxPointers = 1
                                    var totalDistance = 0f
                                    var movedBeyondSlop = false
                                    var accumMoveX = 0f
                                    var accumMoveY = 0f
                                    var accumScrollX = 0f
                                    var accumScrollY = 0f
                                    var lastMoveSentAt = 0L
                                    var lastScrollSentAt = 0L
                                    var prevPositions = mapOf(firstDown.id to firstDown.position)
                                    var prevCentroid = firstDown.position

                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val pressed = event.changes.filter { it.pressed }
                                        if (pressed.isEmpty()) break

                                        if (pressed.size > maxPointers) {
                                            maxPointers = pressed.size
                                        }

                                        val now = System.currentTimeMillis()
                                        if (pressed.size == 1 && maxPointers == 1) {
                                            val p = pressed[0]
                                            val prev = prevPositions[p.id] ?: p.position
                                            val delta = p.position - prev
                                            totalDistance += delta.getDistance()
                                            p.consume()

                                            accumMoveX += delta.x * currentSensitivity
                                            accumMoveY += delta.y * currentSensitivity

                                            if (!movedBeyondSlop && (p.position - startPos).getDistance() >= TOUCHPAD_MOVE_SLOP_PX) {
                                                movedBeyondSlop = true
                                            }

                                            if (isPaired && movedBeyondSlop && now - lastMoveSentAt >= POINTER_BATCH_INTERVAL_MS) {
                                                val dx = accumMoveX.roundToInt()
                                                val dy = accumMoveY.roundToInt()
                                                if (dx != 0 || dy != 0) {
                                                    accumMoveX -= dx
                                                    accumMoveY -= dy
                                                    lastMoveSentAt = now
                                                    pcClient.sendRemoteInputAsync(
                                                        Protocol.RemoteInputCommand.MouseMove(dx = dx, dy = dy),
                                                    )
                                                }
                                            }
                                            prevCentroid = p.position
                                        } else if (pressed.size >= 2) {
                                            val centroid = pressed.fold(Offset.Zero) { acc, c -> acc + c.position } /
                                                pressed.size.toFloat()
                                            if (prevPositions.size >= 2) {
                                                val delta = centroid - prevCentroid
                                                totalDistance += delta.getDistance()
                                                pressed.forEach { it.consume() }

                                                accumScrollX += delta.x * SCROLL_HORIZONTAL_GAIN
                                                accumScrollY += delta.y * SCROLL_VERTICAL_GAIN

                                                if (isPaired && now - lastScrollSentAt >= POINTER_BATCH_INTERVAL_MS) {
                                                    val sx = accumScrollX.roundToInt()
                                                    val sy = accumScrollY.roundToInt()
                                                    if (abs(sx) >= SCROLL_SEND_THRESHOLD || abs(sy) >= SCROLL_SEND_THRESHOLD) {
                                                        accumScrollX -= sx
                                                        accumScrollY -= sy
                                                        lastScrollSentAt = now
                                                        pcClient.sendRemoteInputAsync(
                                                            Protocol.RemoteInputCommand.MouseScroll(dx = sx, dy = sy),
                                                        )
                                                    }
                                                }
                                            }
                                            prevCentroid = centroid
                                        }

                                        prevPositions = pressed.associate { it.id to it.position }
                                    }

                                    // 終了時に残った移動量・スクロール量をフラッシュ
                                    if (isPaired && movedBeyondSlop && maxPointers == 1) {
                                        val remX = accumMoveX.roundToInt()
                                        val remY = accumMoveY.roundToInt()
                                        if (remX != 0 || remY != 0) {
                                            pcClient.sendRemoteInputAsync(
                                                Protocol.RemoteInputCommand.MouseMove(dx = remX, dy = remY),
                                            )
                                        }
                                    } else if (isPaired && maxPointers >= 2 && totalDistance >= TOUCHPAD_MOVE_SLOP_PX) {
                                        val remSx = accumScrollX.roundToInt()
                                        val remSy = accumScrollY.roundToInt()
                                        if (abs(remSx) >= 8 || abs(remSy) >= 8) {
                                            pcClient.sendRemoteInputAsync(
                                                Protocol.RemoteInputCommand.MouseScroll(dx = remSx, dy = remSy),
                                            )
                                        }
                                    }

                                    val elapsed = System.currentTimeMillis() - downTime
                                    if (!movedBeyondSlop && totalDistance < 24f && elapsed < 350L) {
                                        if (maxPointers >= 2) {
                                            sendCommand(
                                                Protocol.RemoteInputCommand.MouseClick(
                                                    button = "right",
                                                    doubleClick = false,
                                                ),
                                                feedbackOnError = true,
                                            )
                                        } else {
                                            sendCommand(
                                                Protocol.RemoteInputCommand.MouseClick(
                                                    button = "left",
                                                    doubleClick = false,
                                                ),
                                                feedbackOnError = true,
                                            )
                                        }
                                    }
                                } finally {
                                    isPointerBusy = false
                                }
                            }
                        },
                ) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Default.TouchApp,
                                contentDescription = null,
                                tint = if (isDragLocked) Color(0xFFFCD34D) else Color.White.copy(alpha = 0.7f),
                                modifier = Modifier.size(32.dp),
                            )
                            Text(
                                text = if (isDragLocked) "タッチパッド（ドラッグ固定中）" else "タッチパッド",
                                color = Color.White,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "1本指: 移動・タップで左クリック / 2本指: スクロール・タップで右クリック",
                                color = Color.White.copy(alpha = 0.72f),
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                    }
                }

                // 左/右クリックボタン
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilledTonalButton(
                        onClick = {
                            if (isDragLocked) isDragLocked = false
                            sendCommand(Protocol.RemoteInputCommand.MouseClick(button = "left"))
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("左クリック")
                    }
                    FilledTonalButton(
                        onClick = {
                            sendCommand(Protocol.RemoteInputCommand.MouseClick(button = "right"))
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("右クリック")
                    }
                }

                // ダブルクリック・ドラッグ固定ボタン
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = {
                            if (isDragLocked) isDragLocked = false
                            sendCommand(Protocol.RemoteInputCommand.MouseClick(button = "left", doubleClick = true))
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("ダブルクリック")
                    }
                    if (isDragLocked) {
                        Button(
                            onClick = {
                                isDragLocked = false
                                sendCommand(Protocol.RemoteInputCommand.MouseButton(button = "left", down = false))
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFFD97706),
                            ),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("ドラッグ解除（左離す）")
                        }
                    } else {
                        OutlinedButton(
                            onClick = {
                                if (!isPaired) {
                                    feedbackMessage = false to "先に PC とペアリングしてください"
                                    return@OutlinedButton
                                }
                                isDragLocked = true
                                sendCommand(Protocol.RemoteInputCommand.MouseButton(button = "left", down = true))
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("ドラッグ固定（左押し）")
                        }
                    }
                }

                // 感度スライダー
                Column {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("ポインタ感度", style = MaterialTheme.typography.bodySmall)
                        Text(
                            text = String.format("%.1fx", sensitivity),
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Slider(
                        value = sensitivity,
                        onValueChange = { sensitivity = it },
                        valueRange = 0.5f..3.0f,
                    )
                }
            }
        }

        // 特殊キー
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "キーボード・ショートカット",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(onClick = { sendCommand(Protocol.RemoteInputCommand.KeyPress("enter")) }) {
                        Icon(Icons.AutoMirrored.Filled.KeyboardReturn, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Enter")
                    }
                    OutlinedButton(onClick = { sendCommand(Protocol.RemoteInputCommand.KeyPress("backspace")) }) {
                        Icon(Icons.AutoMirrored.Filled.Backspace, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("BS")
                    }
                    OutlinedButton(onClick = { sendCommand(Protocol.RemoteInputCommand.KeyPress("escape")) }) {
                        Text("Esc")
                    }
                    OutlinedButton(onClick = { sendCommand(Protocol.RemoteInputCommand.KeyPress("copy")) }) {
                        Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("コピー")
                    }
                    OutlinedButton(onClick = { sendCommand(Protocol.RemoteInputCommand.KeyPress("paste")) }) {
                        Icon(Icons.Default.ContentPaste, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("貼り付け")
                    }
                    OutlinedButton(onClick = { sendCommand(Protocol.RemoteInputCommand.KeyPress("alt_tab")) }) {
                        Text("Alt+Tab")
                    }
                }

                // 矢印キー
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilledTonalButton(
                        onClick = { sendCommand(Protocol.RemoteInputCommand.KeyPress("left")) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, contentDescription = "左")
                    }
                    FilledTonalButton(
                        onClick = { sendCommand(Protocol.RemoteInputCommand.KeyPress("up")) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Default.KeyboardArrowUp, contentDescription = "上")
                    }
                    FilledTonalButton(
                        onClick = { sendCommand(Protocol.RemoteInputCommand.KeyPress("down")) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Default.KeyboardArrowDown, contentDescription = "下")
                    }
                    FilledTonalButton(
                        onClick = { sendCommand(Protocol.RemoteInputCommand.KeyPress("right")) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = "右")
                    }
                }
            }
        }

        // 日本語テキスト送信欄
        TextInputCard(
            textInput = textInput,
            onTextInputChange = { textInput = it },
            isSendingText = isSendingText,
            onSend = {
                val content = textInput
                if (content.isEmpty() || isSendingText) return@TextInputCard
                if (!isPaired) {
                    feedbackMessage = false to "先に PC とペアリングしてください"
                    return@TextInputCard
                }
                scope.launch {
                    isSendingText = true
                    val res = pcClient.sendRemoteInput(
                        Protocol.RemoteInputCommand.TextInput(content),
                    )
                    isSendingText = false
                    if (res.isSuccess) {
                        textInput = ""
                        feedbackMessage = true to "テキストを送信しました"
                    } else {
                        feedbackMessage = false to (res.exceptionOrNull()?.message ?: "テキスト送信に失敗しました")
                    }
                }
            },
        )

        // メディア・音量操作
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "メディア・音量",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilledTonalButton(
                        onClick = { sendCommand(Protocol.RemoteInputCommand.Media("prev")) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Default.SkipPrevious, contentDescription = "前へ")
                    }
                    FilledTonalButton(
                        onClick = { sendCommand(Protocol.RemoteInputCommand.Media("play_pause")) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = "再生/一時停止")
                    }
                    FilledTonalButton(
                        onClick = { sendCommand(Protocol.RemoteInputCommand.Media("next")) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Default.SkipNext, contentDescription = "次へ")
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = { sendCommand(Protocol.RemoteInputCommand.Media("vol_down")) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.AutoMirrored.Filled.VolumeDown, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("音量−")
                    }
                    OutlinedButton(
                        onClick = { sendCommand(Protocol.RemoteInputCommand.Media("vol_mute")) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.AutoMirrored.Filled.VolumeOff, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("消音")
                    }
                    OutlinedButton(
                        onClick = { sendCommand(Protocol.RemoteInputCommand.Media("vol_up")) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.AutoMirrored.Filled.VolumeUp, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("音量＋")
                    }
                }
            }
        }

        // PC ロック・スリープ（確認ダイアログ付き）
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "PC 電源操作",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = { pendingPowerAction = PendingPowerAction.LOCK },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("PC をロック")
                    }
                    Button(
                        onClick = { pendingPowerAction = PendingPowerAction.SLEEP },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                        ),
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Default.ModeStandby, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("スリープ")
                    }
                }
            }
        }
    }

    val dialogAction = pendingPowerAction
    if (dialogAction != null) {
        AlertDialog(
            onDismissRequest = { pendingPowerAction = null },
            title = { Text(dialogAction.title) },
            text = { Text(dialogAction.description) },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingPowerAction = null
                        sendCommand(Protocol.RemoteInputCommand.Power(dialogAction.command))
                    },
                ) {
                    Text("実行する", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingPowerAction = null }) {
                    Text("キャンセル")
                }
            },
        )
    }
}

@Composable
private fun PcScreenMirrorSection(
    isPaired: Boolean,
    pcClient: PcClient,
    pcScreenViewerClient: PcScreenViewerClient,
    textInput: String,
    onTextInputChange: (String) -> Unit,
    isSendingText: Boolean,
    onSendText: () -> Unit,
    onSendCommand: (Protocol.RemoteInputCommand) -> Unit,
    onPointerInteractionChanged: (Boolean) -> Unit,
    onOpenPairing: () -> Unit,
) {
    val viewerStatus by pcScreenViewerClient.status.collectAsState()
    val currentFrame by pcScreenViewerClient.currentFrame.collectAsState()
    var isFullscreenMirror by remember { mutableStateOf(false) }

    // タブ選択中のみ /ws/pc-screen へ接続し、タブ切替や画面離脱時は確実に切断して PC キャプチャを停止する
    DisposableEffect(isPaired) {
        if (isPaired) {
            pcScreenViewerClient.connect()
        }
        onDispose {
            pcScreenViewerClient.disconnect()
        }
    }

    // 制御バー（接続状態・画質切替・拡大表示・停止/再接続）
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "状態: ${viewerStatus.state.displayLabel}",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    val detail = when {
                        !isPaired -> "PC とペアリングすると画面を表示できます"
                        viewerStatus.errorMessage != null -> viewerStatus.errorMessage!!
                        currentFrame != null ->
                            "解像度 ${currentFrame!!.width}x${currentFrame!!.height}（${if (viewerStatus.quality == Protocol.SCREEN_QUALITY_LOW) "省データ" else "標準"}）"
                        else -> "PC からの映像待機中..."
                    }
                    Text(
                        text = detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (viewerStatus.errorMessage != null) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }

                if (!isPaired) {
                    Button(onClick = onOpenPairing) {
                        Text("ペアリング")
                    }
                } else if (viewerStatus.state == PcScreenViewerClient.ConnectionState.CONNECTED ||
                    viewerStatus.state == PcScreenViewerClient.ConnectionState.CONNECTING
                ) {
                    OutlinedButton(onClick = { pcScreenViewerClient.disconnect() }) {
                        Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("停止")
                    }
                } else {
                    Button(onClick = { pcScreenViewerClient.connect() }) {
                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("再接続")
                    }
                }
            }

            // 画質切替（標準 / 省データ）＋ 拡大表示ボタン
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val isNormal = viewerStatus.quality != Protocol.SCREEN_QUALITY_LOW
                if (isNormal) {
                    Button(
                        onClick = { pcScreenViewerClient.setQuality(Protocol.SCREEN_QUALITY_NORMAL) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("標準画質")
                    }
                    OutlinedButton(
                        onClick = { pcScreenViewerClient.setQuality(Protocol.SCREEN_QUALITY_LOW) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("省データ")
                    }
                } else {
                    OutlinedButton(
                        onClick = { pcScreenViewerClient.setQuality(Protocol.SCREEN_QUALITY_NORMAL) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("標準画質")
                    }
                    Button(
                        onClick = { pcScreenViewerClient.setQuality(Protocol.SCREEN_QUALITY_LOW) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("省データ")
                    }
                }
                FilledTonalButton(
                    onClick = { isFullscreenMirror = true },
                    enabled = currentFrame != null,
                ) {
                    Icon(Icons.Default.Fullscreen, contentDescription = "拡大表示", modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("拡大")
                }
            }
        }
    }

    // ライブ PC 画面表示＋絶対座標タッチ領域
    PcMirrorCanvas(
        isPaired = isPaired,
        pcClient = pcClient,
        viewerStatus = viewerStatus,
        currentFrame = currentFrame,
        onSendCommand = onSendCommand,
        onPointerInteractionChanged = onPointerInteractionChanged,
        modifier = Modifier
            .fillMaxWidth()
            .height(340.dp),
    )

    Text(
        text = "操作ヒント: タップ=左クリック・ダブルタップ=ダブルクリック・長押し=右クリック・ドラッグ=移動/選択・2本指=スクロール",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    // クイックキー＋文字入力バー
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OutlinedButton(
            onClick = { onSendCommand(Protocol.RemoteInputCommand.KeyPress("enter")) },
            modifier = Modifier.weight(1f),
        ) {
            Text("Enter")
        }
        OutlinedButton(
            onClick = { onSendCommand(Protocol.RemoteInputCommand.KeyPress("backspace")) },
            modifier = Modifier.weight(1f),
        ) {
            Text("BS")
        }
        OutlinedButton(
            onClick = { onSendCommand(Protocol.RemoteInputCommand.KeyPress("escape")) },
            modifier = Modifier.weight(1f),
        ) {
            Text("Esc")
        }
    }

    TextInputCard(
        textInput = textInput,
        onTextInputChange = onTextInputChange,
        isSendingText = isSendingText,
        onSend = onSendText,
    )

    if (isFullscreenMirror) {
        Dialog(
            onDismissRequest = { isFullscreenMirror = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Surface(
                color = Color(0xFF020617),
                modifier = Modifier.fillMaxSize(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(
                                onClick = { onSendCommand(Protocol.RemoteInputCommand.KeyPress("enter")) },
                            ) {
                                Text("Enter", color = Color.White)
                            }
                            OutlinedButton(
                                onClick = { onSendCommand(Protocol.RemoteInputCommand.KeyPress("backspace")) },
                            ) {
                                Text("BS", color = Color.White)
                            }
                            OutlinedButton(
                                onClick = { onSendCommand(Protocol.RemoteInputCommand.KeyPress("escape")) },
                            ) {
                                Text("Esc", color = Color.White)
                            }
                        }
                        IconButton(onClick = { isFullscreenMirror = false }) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "閉じる",
                                tint = Color.White,
                            )
                        }
                    }

                    PcMirrorCanvas(
                        isPaired = isPaired,
                        pcClient = pcClient,
                        viewerStatus = viewerStatus,
                        currentFrame = currentFrame,
                        onSendCommand = onSendCommand,
                        onPointerInteractionChanged = {},
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun PcMirrorCanvas(
    isPaired: Boolean,
    pcClient: PcClient,
    viewerStatus: PcScreenViewerClient.ViewerStatus,
    currentFrame: PcScreenViewerClient.PcScreenFrame?,
    onSendCommand: (Protocol.RemoteInputCommand) -> Unit,
    onPointerInteractionChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val latestFrame by rememberUpdatedState(currentFrame)
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    var lastTapTimeMs by remember { mutableStateOf(0L) }
    var lastTapOffset by remember { mutableStateOf<Offset?>(null) }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = Color(0xFF0B1120),
        border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)),
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .onSizeChanged { canvasSize = it }
            .pointerInput(isPaired) {
                awaitEachGesture {
                    val firstDown = awaitFirstDown(requireUnconsumed = false)
                    onPointerInteractionChanged(true)
                    val startPos = firstDown.position
                    var lastPos = startPos
                    var maxPointers = 1
                    var movedBeyondSlop = false
                    var longPressTriggered = false
                    var scrollPositioned = false
                    var prevPositions = mapOf(firstDown.id to firstDown.position)
                    var prevCentroid = firstDown.position
                    var accumScrollX = 0f
                    var accumScrollY = 0f
                    var lastScrollSentAt = 0L

                    val longPressJob = scope.launch {
                        kotlinx.coroutines.delay(450L)
                        if (!movedBeyondSlop && maxPointers == 1 && !longPressTriggered && isPaired) {
                            val f = latestFrame
                            val ratio = if (f != null) {
                                mapOffsetToScreenRatio(startPos, canvasSize, f.width, f.height)
                            } else {
                                null
                            }
                            if (ratio != null) {
                                longPressTriggered = true
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                onSendCommand(
                                    Protocol.RemoteInputCommand.MouseAbsClick(
                                        xRatio = ratio.first,
                                        yRatio = ratio.second,
                                        button = "right",
                                        doubleClick = false,
                                    ),
                                )
                            }
                        }
                    }

                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.filter { it.pressed }
                            if (pressed.isEmpty()) break

                            if (pressed.size > maxPointers) {
                                maxPointers = pressed.size
                                longPressJob.cancel()
                            }

                            if (pressed.size == 1 && maxPointers == 1) {
                                val p = pressed[0]
                                p.consume()
                                lastPos = p.position
                                if ((p.position - startPos).getDistance() >= MIRROR_TAP_SLOP_PX) {
                                    movedBeyondSlop = true
                                    longPressJob.cancel()
                                }
                                prevCentroid = p.position
                            } else if (pressed.size >= 2) {
                                longPressJob.cancel()
                                movedBeyondSlop = true
                                val centroid = pressed.fold(Offset.Zero) { acc, c -> acc + c.position } /
                                    pressed.size.toFloat()
                                val now = System.currentTimeMillis()
                                if (prevPositions.size >= 2) {
                                    if (!scrollPositioned && isPaired) {
                                        scrollPositioned = true
                                        val f = latestFrame
                                        val ratio = if (f != null) {
                                            mapOffsetToScreenRatio(centroid, canvasSize, f.width, f.height)
                                        } else {
                                            null
                                        }
                                        if (ratio != null) {
                                            pcClient.sendRemoteInputAsync(
                                                Protocol.RemoteInputCommand.MouseAbsMove(
                                                    xRatio = ratio.first,
                                                    yRatio = ratio.second,
                                                ),
                                            )
                                        }
                                    }
                                    val delta = centroid - prevCentroid
                                    pressed.forEach { it.consume() }
                                    accumScrollX += delta.x * SCROLL_HORIZONTAL_GAIN
                                    accumScrollY += delta.y * SCROLL_VERTICAL_GAIN
                                    if (isPaired && now - lastScrollSentAt >= POINTER_BATCH_INTERVAL_MS) {
                                        val sx = accumScrollX.roundToInt()
                                        val sy = accumScrollY.roundToInt()
                                        if (abs(sx) >= SCROLL_SEND_THRESHOLD || abs(sy) >= SCROLL_SEND_THRESHOLD) {
                                            accumScrollX -= sx
                                            accumScrollY -= sy
                                            lastScrollSentAt = now
                                            pcClient.sendRemoteInputAsync(
                                                Protocol.RemoteInputCommand.MouseScroll(dx = sx, dy = sy),
                                            )
                                        }
                                    }
                                }
                                prevCentroid = centroid
                            }

                            prevPositions = pressed.associate { it.id to it.position }
                        }

                        if (!longPressTriggered && maxPointers == 1 && isPaired) {
                            val f = latestFrame
                            if (f != null) {
                                val startRatio = mapOffsetToScreenRatio(startPos, canvasSize, f.width, f.height)
                                val endRatio = mapOffsetToScreenRatio(lastPos, canvasSize, f.width, f.height)
                                if (startRatio != null && endRatio != null) {
                                    if (!movedBeyondSlop) {
                                        val now = System.currentTimeMillis()
                                        val prevOffset = lastTapOffset
                                        val isDoubleTap = prevOffset != null &&
                                            (now - lastTapTimeMs) <= DOUBLE_TAP_WINDOW_MS &&
                                            (startPos - prevOffset).getDistance() <= DOUBLE_TAP_DISTANCE_PX
                                        if (isDoubleTap) {
                                            lastTapTimeMs = 0L
                                            lastTapOffset = null
                                        } else {
                                            lastTapTimeMs = now
                                            lastTapOffset = startPos
                                        }
                                        onSendCommand(
                                            Protocol.RemoteInputCommand.MouseAbsClick(
                                                xRatio = startRatio.first,
                                                yRatio = startRatio.second,
                                                button = "left",
                                                doubleClick = isDoubleTap,
                                            ),
                                        )
                                    } else {
                                        lastTapTimeMs = 0L
                                        lastTapOffset = null
                                        onSendCommand(
                                            Protocol.RemoteInputCommand.MouseDrag(
                                                startXRatio = startRatio.first,
                                                startYRatio = startRatio.second,
                                                endXRatio = endRatio.first,
                                                endYRatio = endRatio.second,
                                            ),
                                        )
                                    }
                                }
                            }
                        }
                    } finally {
                        longPressJob.cancel()
                        onPointerInteractionChanged(false)
                    }
                }
            },
    ) {
        val frame = currentFrame
        if (frame != null) {
            Image(
                bitmap = frame.bitmap.asImageBitmap(),
                contentDescription = "PC 画面ミラー",
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(16.dp),
                ) {
                    if (viewerStatus.state == PcScreenViewerClient.ConnectionState.CONNECTING) {
                        CircularProgressIndicator(color = Color.White, modifier = Modifier.size(28.dp))
                    } else {
                        Icon(
                            imageVector = Icons.Default.DesktopWindows,
                            contentDescription = null,
                            tint = Color.White.copy(alpha = 0.7f),
                            modifier = Modifier.size(36.dp),
                        )
                    }
                    Text(
                        text = when (viewerStatus.state) {
                            PcScreenViewerClient.ConnectionState.CONNECTING -> "PC 画面ストリームへ接続中..."
                            PcScreenViewerClient.ConnectionState.CONNECTED -> "フレーム受信待機中..."
                            PcScreenViewerClient.ConnectionState.ERROR -> viewerStatus.errorMessage ?: "接続に失敗しました"
                            PcScreenViewerClient.ConnectionState.DISCONNECTED -> "ミラーリング停止中"
                        },
                        color = Color.White,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = "タップ: 左クリック / ダブルタップ: ダブルクリック / 長押し: 右クリック / 2本指: スクロール",
                        color = Color.White.copy(alpha = 0.72f),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }
    }
}

@Composable
private fun TextInputCard(
    textInput: String,
    onTextInputChange: (String) -> Unit,
    isSendingText: Boolean,
    onSend: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "テキスト入力送信（日本語可）",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = textInput,
                    onValueChange = onTextInputChange,
                    label = { Text("PC へ入力する文字") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = onSend,
                    enabled = textInput.isNotEmpty() && !isSendingText,
                ) {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "送信", modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}

private fun mapOffsetToScreenRatio(
    offset: Offset,
    containerSize: IntSize,
    frameWidth: Int,
    frameHeight: Int,
): Pair<Float, Float>? {
    if (containerSize.width <= 0 || containerSize.height <= 0 || frameWidth <= 0 || frameHeight <= 0) {
        return null
    }
    val cw = containerSize.width.toFloat()
    val ch = containerSize.height.toFloat()
    val fw = frameWidth.toFloat()
    val fh = frameHeight.toFloat()
    val scale = minOf(cw / fw, ch / fh)
    val drawW = fw * scale
    val drawH = fh * scale
    val left = (cw - drawW) / 2f
    val top = (ch - drawH) / 2f
    val xRatio = ((offset.x - left) / drawW).coerceIn(0f, 1f)
    val yRatio = ((offset.y - top) / drawH).coerceIn(0f, 1f)
    return xRatio to yRatio
}
