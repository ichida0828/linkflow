package app.linkflow.android.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.outlined.TextFields
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.linkflow.android.data.AuthStore
import app.linkflow.android.data.PcClient
import app.linkflow.android.data.PcScreenViewerClient
import app.linkflow.android.data.PresentationController
import app.linkflow.android.data.Protocol
import app.linkflow.android.ui.theme.LinkFlowTheme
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

/** タッチパッドの枠・区切り線の色（設計書の #33343a） */
private val PadLineColor = Color(0xFF33343A)
private const val MIRROR_TAP_SLOP_PX = 28f
private const val DOUBLE_TAP_WINDOW_MS = 320L
private const val DOUBLE_TAP_DISTANCE_PX = 48f
private const val POINTER_BATCH_INTERVAL_MS = 16L
private const val SCROLL_VERTICAL_GAIN = 3.2f
private const val SCROLL_HORIZONTAL_GAIN = -2.5f
private const val SCROLL_SEND_THRESHOLD = 24

private class KeyDef(
    val icon: ImageVector,
    val label: String,
    val description: String,
    val key: String,
)

private val keyDefs = listOf(
    KeyDef(LinkFlowIcons.Escape, "Esc", "Esc（取り消し）", "escape"),
    KeyDef(Icons.AutoMirrored.Filled.Backspace, "BS", "BackSpace（1文字消す）", "backspace"),
    KeyDef(LinkFlowIcons.Enter, "Enter", "Enter（決定・改行）", "enter"),
    KeyDef(Icons.Default.ContentCopy, "コピー", "コピー（Ctrl+C）", "copy"),
    KeyDef(Icons.Default.ContentPaste, "貼り付け", "貼り付け（Ctrl+V）", "paste"),
    KeyDef(LinkFlowIcons.AltTab, "Alt+Tab", "アプリ切替（Alt+Tab）", "alt_tab"),
)


@Composable
fun RemoteControlScreen(
    isPaired: Boolean,
    pcClient: PcClient,
    pcScreenViewerClient: PcScreenViewerClient,
    authStore: AuthStore,
    presentationController: PresentationController,
    onOpenPairing: () -> Unit,
    onPointerBusyChange: (Boolean) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val scrollState = rememberScrollState()
    val extra = LinkFlowTheme.extra

    var selectedSubTab by rememberSaveable { mutableIntStateOf(0) }
    // パッドの下の切り替え（キー / 文字 / 音楽 / 電源）
    var padSubTab by rememberSaveable { mutableIntStateOf(0) }
    // ポインタ感度は設定画面で変更し AuthStore に保存される。ここでは読むだけ
    val sensitivity = remember { authStore.pointerSensitivity }
    var textInput by remember { mutableStateOf("") }
    var isSendingText by remember { mutableStateOf(false) }
    var isDragLocked by remember { mutableStateOf(false) }
    var feedbackMessage by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var pendingPowerAction by remember { mutableStateOf<PendingPowerAction?>(null) }

    var isPointerBusy by remember { mutableStateOf(false) }

    val currentSensitivity by rememberUpdatedState(sensitivity)
    val latestDragLocked by rememberUpdatedState(isDragLocked)
    val latestRemoteInputError by pcClient.lastRemoteInputError.collectAsState()

    // ポインタ操作中は親のページャー（左右スワイプ）も止める
    LaunchedEffect(isPointerBusy) {
        onPointerBusyChange(isPointerBusy)
    }
    DisposableEffect(Unit) {
        onDispose { onPointerBusyChange(false) }
    }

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

    fun sendText() {
        val content = textInput
        if (content.isEmpty() || isSendingText) return
        if (!isPaired) {
            feedbackMessage = false to "先に PC とペアリングしてください"
            return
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
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState, enabled = !isPointerBusy)
            .padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        PageTitle(text = "操作する")
        // パッド / 画面 / 発表（今のリモコン・PC 画面ミラー・発表モード）
        LfIconSegmented(
            items = listOf(
                LinkFlowIcons.Pad to "パッド",
                LinkFlowIcons.Mirror to "画面",
                LinkFlowIcons.Present to "発表",
            ),
            selectedIndex = selectedSubTab,
            onSelect = { selectedSubTab = it },
        )

        if (!isPaired) {
            LfButton(
                onClick = onOpenPairing,
                height = 40.dp,
                container = extra.priSoft,
                content = extra.priText,
                border = null,
                modifier = Modifier.fillMaxWidth(),
            ) { LfButtonLabel("PC とペアリングする") }
        }

        if (feedbackMessage != null) {
            val (ok, msg) = feedbackMessage!!
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = if (ok) extra.okSoft else MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (ok) extra.okText else MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }

        if (selectedSubTab == 2) {
            PresentationSection(
                isPaired = isPaired,
                controller = presentationController,
                onPointerBusyChange = { busy -> isPointerBusy = busy },
            )
            return@Column
        }

        if (selectedSubTab == 1) {
            PcScreenMirrorSection(
                isPaired = isPaired,
                pcClient = pcClient,
                pcScreenViewerClient = pcScreenViewerClient,
                textInput = textInput,
                onTextInputChange = { textInput = it },
                isSendingText = isSendingText,
                onSendText = { sendText() },
                onSendCommand = { cmd -> sendCommand(cmd) },
                onPointerInteractionChanged = { busy -> isPointerBusy = busy },
                onOpenPairing = onOpenPairing,
            )
            return@Column
        }

        // タッチパッド（1本指移動・タップ左クリック・2本指タップ右クリック・2本指スクロール）
        // 下端に左/右クリックボタンを内蔵する
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .height(260.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(extra.pad)
                .border(
                    width = if (isDragLocked) 2.dp else 1.dp,
                    color = if (isDragLocked) extra.dragBorder else PadLineColor,
                    shape = RoundedCornerShape(22.dp),
                ),
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .semantics { contentDescription = "タッチパッド" }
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
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.padding(horizontal = 16.dp),
                ) {
                    if (isDragLocked) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = extra.dragSoft,
                        ) {
                            Text(
                                text = "ドラッグ固定中（左ボタン押しっぱなし）",
                                color = extra.dragInk,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                            )
                        }
                    }
                    Icon(
                        Icons.Outlined.TouchApp,
                        contentDescription = null,
                        tint = extra.padMute,
                        modifier = Modifier.size(44.dp),
                    )
                    Text(
                        text = "1本指：移動・タップで左クリック",
                        color = extra.padMute,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(top = 10.dp),
                    )
                    Text(text = "2本指：スクロール・タップで右クリック", color = extra.padMute, fontSize = 13.sp)
                }
            }

            // 左/右クリックボタン（マウスの左半分・右半分を塗ったアイコン）
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(PadLineColor),
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(64.dp),
            ) {
                PadClickButton(
                    icon = LinkFlowIcons.MouseLeft,
                    label = "左クリック",
                    modifier = Modifier.weight(1f),
                    onClick = {
                        if (isDragLocked) isDragLocked = false
                        sendCommand(Protocol.RemoteInputCommand.MouseClick(button = "left"))
                    },
                )
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .fillMaxHeight()
                        .background(PadLineColor),
                )
                PadClickButton(
                    icon = LinkFlowIcons.MouseRight,
                    label = "右クリック",
                    modifier = Modifier.weight(1f),
                    onClick = {
                        sendCommand(Protocol.RemoteInputCommand.MouseClick(button = "right"))
                    },
                )
            }
        }

        // ダブルクリック・ドラッグ固定
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            LfButton(
                onClick = {
                    if (isDragLocked) isDragLocked = false
                    sendCommand(Protocol.RemoteInputCommand.MouseClick(button = "left", doubleClick = true))
                },
                height = 52.dp,
                radius = 15.dp,
                modifier = Modifier.weight(1f),
            ) {
                LfButtonIcon(LinkFlowIcons.DoubleClick)
                LfButtonLabel("ダブルクリック")
            }
            if (isDragLocked) {
                LfButton(
                    onClick = {
                        isDragLocked = false
                        sendCommand(Protocol.RemoteInputCommand.MouseButton(button = "left", down = false))
                    },
                    height = 52.dp,
                    radius = 15.dp,
                    container = extra.dragSoft,
                    content = extra.dragInk,
                    border = extra.dragBorder,
                    modifier = Modifier.weight(1f),
                ) {
                    LfButtonIcon(LinkFlowIcons.DragLock)
                    LfButtonLabel("ドラッグ固定を解除")
                }
            } else {
                LfButton(
                    onClick = {
                        if (!isPaired) {
                            feedbackMessage = false to "先に PC とペアリングしてください"
                            return@LfButton
                        }
                        isDragLocked = true
                        sendCommand(Protocol.RemoteInputCommand.MouseButton(button = "left", down = true))
                    },
                    height = 52.dp,
                    radius = 15.dp,
                    container = extra.surface2,
                    modifier = Modifier.weight(1f),
                ) {
                    LfButtonIcon(LinkFlowIcons.DragLock)
                    LfButtonLabel("ドラッグ固定")
                }
            }
        }

        // キー / 文字 / 音楽 / 電源 の切り替え（アイコンだけ）
        LfIconSegmented(
            items = listOf(
                Icons.Outlined.Keyboard to "キー",
                Icons.Outlined.TextFields to "文字",
                Icons.Outlined.MusicNote to "音楽",
                Icons.Outlined.PowerSettingsNew to "電源",
            ),
            selectedIndex = padSubTab,
            onSelect = { padSubTab = it },
        )

        when (padSubTab) {
            0 -> {
                // キー 3×2（Enter・1 字消す・Esc・コピー・貼り付け・アプリ切替）
                keyDefs.chunked(3).forEach { rowKeys ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        rowKeys.forEach { k ->
                            LfButton(
                                onClick = { sendCommand(Protocol.RemoteInputCommand.KeyPress(k.key)) },
                                height = 52.dp,
                                radius = 15.dp,
                                description = k.description,
                                horizontalPadding = 0.dp,
                                modifier = Modifier.weight(1f),
                            ) {
                                if (k.key == "escape") {
                                    LfButtonLabel("Esc", size = 15)
                                } else {
                                    LfButtonIcon(k.icon, size = 22.dp)
                                }
                            }
                        }
                    }
                }

                // 矢印キー
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    listOf(
                        Triple(Icons.AutoMirrored.Filled.KeyboardArrowLeft, "左キー", "left"),
                        Triple(Icons.Default.KeyboardArrowUp, "上キー", "up"),
                        Triple(Icons.Default.KeyboardArrowDown, "下キー", "down"),
                        Triple(Icons.AutoMirrored.Filled.KeyboardArrowRight, "右キー", "right"),
                    ).forEach { (icon, desc, key) ->
                        LfButton(
                            onClick = { sendCommand(Protocol.RemoteInputCommand.KeyPress(key)) },
                            height = 52.dp,
                            radius = 15.dp,
                            description = desc,
                            horizontalPadding = 0.dp,
                            modifier = Modifier.weight(1f),
                        ) { LfButtonIcon(icon, size = 22.dp) }
                    }
                }
            }

            1 -> {
                // 日本語テキスト送信欄
                PcTextSendRow(
                    textInput = textInput,
                    onTextInputChange = { textInput = it },
                    isSendingText = isSendingText,
                    onSend = { sendText() },
                    fieldHeight = 52.dp,
                )
            }

            2 -> {
                // メディア・音量（アイコンのみ 1 列）
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val media = listOf(
                        Triple(Icons.Default.SkipPrevious, "前の曲", "prev"),
                        Triple(LinkFlowIcons.PlayPause, "再生・一時停止", "play_pause"),
                        Triple(Icons.Default.SkipNext, "次の曲", "next"),
                        Triple(Icons.AutoMirrored.Filled.VolumeDown, "音量を下げる", "vol_down"),
                        Triple(Icons.AutoMirrored.Filled.VolumeOff, "消音", "vol_mute"),
                        Triple(Icons.AutoMirrored.Filled.VolumeUp, "音量を上げる", "vol_up"),
                    )
                    media.forEach { (icon, desc, cmd) ->
                        val primary = cmd == "play_pause"
                        LfButton(
                            onClick = { sendCommand(Protocol.RemoteInputCommand.Media(cmd)) },
                            height = 52.dp,
                            radius = 15.dp,
                            container = if (primary) MaterialTheme.colorScheme.primary else extra.surface2,
                            content = if (primary) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                            border = null,
                            description = desc,
                            horizontalPadding = 0.dp,
                            modifier = Modifier.weight(1f),
                        ) { LfButtonIcon(icon) }
                    }
                }
            }

            else -> {
                // PC 電源操作（確認ダイアログ付き）
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        LfButton(
                            onClick = { pendingPowerAction = PendingPowerAction.LOCK },
                            height = 52.dp,
                            radius = 15.dp,
                            modifier = Modifier.weight(1f),
                        ) {
                            LfButtonIcon(Icons.Default.Lock)
                            LfButtonLabel("PC をロック", size = 15)
                        }
                        LfButton(
                            onClick = { pendingPowerAction = PendingPowerAction.SLEEP },
                            height = 52.dp,
                            radius = 15.dp,
                            container = extra.sleepButton,
                            content = Color.White,
                            border = null,
                            modifier = Modifier.weight(1f),
                        ) {
                            LfButtonIcon(LinkFlowIcons.Moon)
                            LfButtonLabel("スリープ", size = 15)
                        }
                    }
                    Text(
                        text = "どちらも実行前に確認が出ます",
                        fontSize = 12.sp,
                        color = extra.mute,
                    )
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
private fun PadClickButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val extra = LinkFlowTheme.extra
    Surface(
        onClick = onClick,
        color = Color.Transparent,
        contentColor = extra.padInk,
        modifier = modifier
            .fillMaxHeight()
            .semantics { contentDescription = label },
    ) {
        Row(
            modifier = Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(26.dp))
        }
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
    val extra = LinkFlowTheme.extra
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

    // 制御バー（接続状態・停止/再接続・画質切替）
    LfCard(radius = 22.dp) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(RoundedCornerShape(50))
                        .background(
                            if (viewerStatus.state == PcScreenViewerClient.ConnectionState.CONNECTED) {
                                extra.ok
                            } else {
                                extra.disconnected.color
                            },
                        ),
                )
                Text(
                    text = viewerStatus.state.displayLabel,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                val detail = when {
                    !isPaired -> "PC とペアリングすると画面を表示できます"
                    viewerStatus.errorMessage != null -> viewerStatus.errorMessage!!
                    currentFrame != null -> "${currentFrame!!.width}×${currentFrame!!.height} を縮小"
                    else -> "PC からの映像待機中..."
                }
                Text(
                    text = detail,
                    fontSize = 13.sp,
                    color = if (viewerStatus.errorMessage != null) MaterialTheme.colorScheme.error else extra.mute,
                    maxLines = 2,
                    modifier = Modifier.weight(1f),
                )
            }

            if (!isPaired) {
                LfButton(
                    onClick = onOpenPairing,
                    container = MaterialTheme.colorScheme.primary,
                    content = MaterialTheme.colorScheme.onPrimary,
                    border = null,
                    modifier = Modifier.fillMaxWidth(),
                ) { LfButtonLabel("ペアリング") }
            } else {
                val active = viewerStatus.state == PcScreenViewerClient.ConnectionState.CONNECTED ||
                    viewerStatus.state == PcScreenViewerClient.ConnectionState.CONNECTING
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    LfButton(
                        onClick = { pcScreenViewerClient.disconnect() },
                        enabled = active,
                        container = Color.Transparent,
                        modifier = Modifier.weight(1f),
                    ) { LfButtonLabel("停止") }
                    LfButton(
                        onClick = { pcScreenViewerClient.connect() },
                        container = Color.Transparent,
                        modifier = Modifier.weight(1f),
                    ) { LfButtonLabel("再接続") }
                }
            }

            // 画質切替。クラウド中継だけのときは省データに固定し、P2P で直接つながっている間だけ高画質を選べる
            if (viewerStatus.viaRelay && !viewerStatus.p2p) {
                Text(
                    text = "クラウド中継中は省データ画質で表示します（P2P でつながると高画質を選べます）",
                    fontSize = 12.sp,
                    color = extra.mute,
                )
            } else if (viewerStatus.viaRelay) {
                LfSegmented(
                    segments = listOf(LfSegment("省データ"), LfSegment("高画質")),
                    selectedIndex = if (viewerStatus.quality == Protocol.SCREEN_QUALITY_LOW) 0 else 1,
                    onSelect = { index ->
                        pcScreenViewerClient.setQuality(
                            if (index == 0) Protocol.SCREEN_QUALITY_LOW else Protocol.SCREEN_QUALITY_NORMAL,
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                    segmentHeight = 36.dp,
                    outerRadius = 12.dp,
                    innerRadius = 9.dp,
                )
            } else {
                // 画質切替（標準 / 省データ）
                LfSegmented(
                    segments = listOf(LfSegment("標準画質"), LfSegment("省データ")),
                    selectedIndex = if (viewerStatus.quality == Protocol.SCREEN_QUALITY_LOW) 1 else 0,
                    onSelect = { index ->
                        pcScreenViewerClient.setQuality(
                            if (index == 1) Protocol.SCREEN_QUALITY_LOW else Protocol.SCREEN_QUALITY_NORMAL,
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                    segmentHeight = 36.dp,
                    outerRadius = 12.dp,
                    innerRadius = 9.dp,
                )
            }
        }
    }

    // ライブ PC 画面表示＋絶対座標タッチ領域（右上に拡大ボタン）
    Box(modifier = Modifier.fillMaxWidth()) {
        PcMirrorCanvas(
            isPaired = isPaired,
            pcClient = pcClient,
            viewerStatus = viewerStatus,
            currentFrame = currentFrame,
            onSendCommand = onSendCommand,
            onPointerInteractionChanged = onPointerInteractionChanged,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 10f),
        )
        LfButton(
            onClick = { isFullscreenMirror = true },
            enabled = currentFrame != null,
            height = 40.dp,
            container = Color.Black.copy(alpha = 0.7f),
            content = Color.White,
            border = null,
            description = "拡大して操作",
            horizontalPadding = 0.dp,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(8.dp)
                .width(40.dp),
        ) {
            Icon(Icons.Default.Fullscreen, contentDescription = null, modifier = Modifier.size(18.dp))
        }
    }

    Text(
        text = "タップ＝クリック・2回タップ＝ダブルクリック・長押し＝右クリック・なぞる＝ドラッグ・2本指＝スクロール",
        fontSize = 13.sp,
        color = extra.mute,
    )

    // クイックキー（Enter / BS / Esc）＋文字入力バー
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        keyDefs.take(3).forEach { k ->
            LfButton(
                onClick = { onSendCommand(Protocol.RemoteInputCommand.KeyPress(k.key)) },
                height = 42.dp,
                description = k.description,
                horizontalPadding = 4.dp,
                modifier = Modifier.weight(1f),
            ) {
                LfButtonIcon(k.icon, size = 17.dp)
                LfButtonLabel(k.label, size = 13, weight = FontWeight.Medium)
            }
        }
    }

    LfCard(radius = 22.dp) {
        Box(modifier = Modifier.padding(14.dp)) {
            PcTextSendRow(
                textInput = textInput,
                onTextInputChange = onTextInputChange,
                isSendingText = isSendingText,
                onSend = onSendText,
                fieldHeight = 48.dp,
            )
        }
    }

    if (isFullscreenMirror) {
        Dialog(
            onDismissRequest = { isFullscreenMirror = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Surface(
                color = Color.Black,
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
                            keyDefs.take(3).forEach { k ->
                                LfButton(
                                    onClick = { onSendCommand(Protocol.RemoteInputCommand.KeyPress(k.key)) },
                                    height = 40.dp,
                                    container = Color.Transparent,
                                    content = Color.White,
                                    border = extra.padLine,
                                    description = k.description,
                                    horizontalPadding = 10.dp,
                                ) {
                                    LfButtonIcon(k.icon, size = 16.dp)
                                    LfButtonLabel(k.label, size = 13)
                                }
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
private fun PcTextSendRow(
    textInput: String,
    onTextInputChange: (String) -> Unit,
    isSendingText: Boolean,
    onSend: () -> Unit,
    fieldHeight: androidx.compose.ui.unit.Dp,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LfTextField(
            value = textInput,
            onValueChange = onTextInputChange,
            placeholder = "PC へ入力する文字（日本語可）",
            height = fieldHeight,
            contentDescription = "PC へ入力する文字",
            modifier = Modifier.weight(1f),
        )
        LfButton(
            onClick = onSend,
            enabled = textInput.isNotEmpty() && !isSendingText,
            height = fieldHeight,
            container = MaterialTheme.colorScheme.primary,
            content = MaterialTheme.colorScheme.onPrimary,
            border = null,
            description = "PC へ送信",
            horizontalPadding = 0.dp,
            modifier = Modifier.width(54.dp),
        ) {
            if (isSendingText) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onPrimary,
                )
            } else {
                Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, modifier = Modifier.size(20.dp))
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
        color = LinkFlowTheme.extra.pad,
        border = androidx.compose.foundation.BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)),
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
