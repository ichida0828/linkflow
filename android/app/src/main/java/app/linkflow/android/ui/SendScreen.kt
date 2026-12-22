package app.linkflow.android.ui

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.HourglassEmpty
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.linkflow.android.data.LocalPhoto
import app.linkflow.android.data.MediaRepository
import app.linkflow.android.data.PcClient
import app.linkflow.android.data.PhotoSendTracker
import app.linkflow.android.data.Protocol
import app.linkflow.android.data.sendFailureNotice
import app.linkflow.android.data.uploadProgressFraction
import app.linkflow.android.ui.theme.LinkFlowTheme
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

private val ZoneEasing = CubicBezierEasing(0.2f, 0.8f, 0.2f, 1f)

/** 点線の角丸枠を描く */
private fun Modifier.dashedBorder(color: Color, radiusDp: Float = 20f): Modifier = drawBehind {
    val strokeWidth = 2.dp.toPx()
    val inset = strokeWidth / 2f
    drawRoundRect(
        color = color,
        topLeft = Offset(inset, inset),
        size = androidx.compose.ui.geometry.Size(size.width - strokeWidth, size.height - strokeWidth),
        cornerRadius = CornerRadius(radiusDp.dp.toPx()),
        style = Stroke(
            width = strokeWidth,
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(10.dp.toPx(), 7.dp.toPx())),
        ),
    )
}

/** 「送る」画面の写真ごとの状態の表示に使う、いま順番待ち・送信中か */
/** ガイドの写真の段で明るくする場所（送信エリア〜写真 2 段）と、見本に使う写真の位置 */
internal data class GuidePhotoArea(val bounds: Rect, val sample: Rect, val sampleIndex: Int)

internal fun guidePhotoArea(band: Rect?, recent: Rect?, photoCount: Int, gapPx: Float): GuidePhotoArea? {
    if (band == null || recent == null || photoCount <= 0) return null
    val cell = (band.width - gapPx * 2) / 3f
    if (cell <= 0f) return null
    val rows = if (photoCount > 3) 2 else 1
    val top = recent.bottom + gapPx
    val index = if (photoCount >= 2) 1 else 0
    val left = band.left + index * (cell + gapPx)
    return GuidePhotoArea(
        bounds = Rect(band.left, band.top, band.right, top + rows * cell + (rows - 1) * gapPx),
        sample = Rect(left, top, left + cell, top + cell),
        sampleIndex = index,
    )
}

private fun PhotoSendTracker.Status?.isBusy(): Boolean =
    this?.state == PhotoSendTracker.State.QUEUED || this?.state == PhotoSendTracker.State.SENDING

@Composable
internal fun SendScreen(
    hasMediaPermission: Boolean,
    isPaired: Boolean,
    mediaRepository: MediaRepository,
    pcClient: PcClient,
    tracker: PhotoSendTracker,
    onRequestMediaPermission: () -> Unit,
    onNotice: (text: String, tone: NoticeTone) -> Unit,
    onDraggingChange: (Boolean) -> Unit = {},
    backEnabled: Boolean = true,
    /** 使い方ガイドの写真の段のときだけ渡す。タップでの拡大・ファイル選び・スクロールを止める */
    guideTarget: GuideTarget? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val extra = LinkFlowTheme.extra

    val floatingThumbSizeDp = 112.dp
    val floatingThumbSizePx = with(density) { floatingThumbSizeDp.toPx() }
    val modalSwipeThresholdPx = with(density) { 115.dp.toPx() }
    val bandHeightDp = 76.dp
    val fallbackZoneHeightPx = with(density) { 150.dp.toPx() }
    // 1mm ≒ 6.3dp（160dpi 基準）
    val zoneLiftPx = with(density) { 6.dp.toPx() }
    val zoneGapPx = with(density) { 6.dp.toPx() }

    var photos by remember { mutableStateOf<List<LocalPhoto>>(emptyList()) }
    var expandedPhoto by remember { mutableStateOf<LocalPhoto?>(null) }
    var isLoadingPhotos by remember { mutableStateOf(false) }
    var photosLoaded by remember { mutableStateOf(false) }
    // 「ファイルを選んで送る」の送信中（写真の 1 枚ずつの状態とは別）
    var isPickerSending by remember { mutableStateOf(false) }

    // 写真ごとの送信の状態（順番待ち・送信中・送った・失敗）
    val statuses by tracker.statuses.collectAsState()

    // 失敗したら、画面の下にお知らせを出す（同じ失敗で何度も出さない）
    var notifiedFailures by remember { mutableStateOf(emptySet<String>()) }
    LaunchedEffect(statuses) {
        val failed = statuses.filterValues { it.state == PhotoSendTracker.State.FAILED }
        failed.filterKeys { it !in notifiedFailures }.values.firstOrNull()?.let {
            onNotice(sendFailureNotice(it.error), NoticeTone.ERROR)
        }
        notifiedFailures = failed.keys
    }

    // グリッドからの長押しドラッグ状態
    var rootOriginInWindow by remember { mutableStateOf(Offset.Zero) }
    var draggingPhoto by remember { mutableStateOf<LocalPhoto?>(null) }
    var dragPointerInRoot by remember { mutableStateOf(Offset.Zero) }
    var wasInSendZone by remember { mutableStateOf(false) }

    // 見出し「送る」〜「最近の写真」行・点線エリアの位置（ウィンドウ座標。画面外にスクロールした間は null）
    var titleBounds by remember { mutableStateOf<Rect?>(null) }
    var recentBounds by remember { mutableStateOf<Rect?>(null) }
    var bandBounds by remember { mutableStateOf<Rect?>(null) }

    // ドラッグ開始時に決める「伸びた送信エリア」の範囲（ルート座標）と、点線エリア側の開始位置
    var zoneTopPx by remember { mutableFloatStateOf(0f) }
    var zoneBottomPx by remember { mutableFloatStateOf(0f) }
    var bandTopPx by remember { mutableFloatStateOf(0f) }
    var bandHeightPx by remember { mutableFloatStateOf(0f) }
    var zoneExpanded by remember { mutableStateOf(false) }

    val modalCardOffsetY = remember { Animatable(0f) }
    val gridState = rememberLazyGridState()

    fun reloadPhotos() {
        if (!hasMediaPermission) return
        scope.launch {
            isLoadingPhotos = true
            val list = withContext(Dispatchers.IO) { mediaRepository.getRecentLocalPhotos(60) }
            photos = list
            isLoadingPhotos = false
            photosLoaded = true
        }
    }

    LaunchedEffect(hasMediaPermission) {
        if (hasMediaPermission) reloadPhotos()
    }

    // 親（ページャー）に、ドラッグ中は左右スワイプを止めてもらうため状態を伝える
    LaunchedEffect(draggingPhoto != null) {
        onDraggingChange(draggingPhoto != null)
    }
    DisposableEffect(Unit) {
        onDispose { onDraggingChange(false) }
    }

    // ドラッグ開始 → 点線エリアの位置から、見出し上端〜「最近の写真」行の下端まで伸ばす
    LaunchedEffect(draggingPhoto != null) {
        if (draggingPhoto != null) {
            zoneExpanded = false
            androidx.compose.runtime.withFrameNanos { }
            androidx.compose.runtime.withFrameNanos { }
            zoneExpanded = true
        } else {
            zoneExpanded = false
        }
    }

    // 写真 1 枚を送る順番に入れる。送信中の円の中の赤い四角で、その写真の送信だけ止められる
    fun sendPhoto(photo: LocalPhoto, closeExpandedModal: Boolean = false) {
        if (!isPaired) {
            onNotice("先に PC とペアリングしてください", NoticeTone.ERROR)
            scope.launch { modalCardOffsetY.animateTo(0f, spring(stiffness = Spring.StiffnessMedium)) }
            return
        }
        if (statuses[photo.item.id].isBusy()) return

        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        vibrateShort(context)
        val appContext = context.applicationContext
        tracker.enqueue(photo.item.id) { onProgress ->
            pcClient.uploadToPc(
                fileName = photo.item.name,
                mimeType = photo.item.mimeType,
                kind = Protocol.TransferKind.PHOTO,
                size = photo.item.size,
                onProgress = { sent, total -> onProgress(uploadProgressFraction(sent, total)) },
                streamProvider = { appContext.contentResolver.openInputStream(photo.contentUri) },
            )
        }
        if (closeExpandedModal) {
            scope.launch {
                modalCardOffsetY.animateTo(-900f, tween(durationMillis = 220))
                expandedPhoto = null
                modalCardOffsetY.snapTo(0f)
            }
        }
    }

    // ガイド中：明るくする場所・見本の写真・送り直し方を案内へ伝える
    if (guideTarget != null) {
        val area = guidePhotoArea(bandBounds, recentBounds, photos.size, with(density) { 10.dp.toPx() })
        // 動かしている間は送信エリアが見出しまで伸びるので、明るい場所も合わせて伸ばす
        val titleTop = titleBounds?.top?.takeIf { draggingPhoto != null }
        val loadedCount = if (photosLoaded) photos.size else null
        SideEffect {
            guideTarget.photoCount = loadedCount
            guideTarget.resend = { id -> photos.firstOrNull { it.item.id == id }?.let { sendPhoto(it) } }
            guideTarget.bounds = area?.bounds?.let { if (titleTop != null) it.copy(top = titleTop) else it }
            guideTarget.sampleBounds = area?.sample
            guideTarget.samplePhoto = area?.let { photos.getOrNull(it.sampleIndex)?.contentUri }
        }
        LaunchedEffect(guideTarget) {
            expandedPhoto = null
            gridState.scrollToItem(0)
        }
    }

    // 点線エリアのタップで選んだファイルを PC へ送信（共有受信と同じ処理）
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        if (!isPaired) {
            onNotice("先に PC とペアリングしてください", NoticeTone.ERROR)
            return@rememberLauncherForActivityResult
        }
        if (isPickerSending) return@rememberLauncherForActivityResult
        scope.launch {
            isPickerSending = true
            val summary = uploadUrisToPc(context, pcClient, uris, null)
            isPickerSending = false
            if (summary.okCount == summary.total) {
                val text = if (summary.total == 1) {
                    "「${summary.firstFileName}」を PC へ送信しました"
                } else {
                    "${summary.okCount} 件のファイルを PC へ送信しました"
                }
                onNotice(text, NoticeTone.SUCCESS)
            } else {
                onNotice(sendFailureNotice(summary.lastError), NoticeTone.ERROR)
            }
        }
    }

    // ドラッグ座標は毎フレーム変わるため、真偽が切り替わったときだけ再コンポーズさせる
    val isInSendZone by remember {
        derivedStateOf { draggingPhoto != null && dragPointerInRoot.y <= zoneBottomPx }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onGloballyPositioned { coords ->
                rootOriginInWindow = coords.positionInWindow()
            },
    ) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(3),
            state = gridState,
            userScrollEnabled = draggingPhoto == null && guideTarget == null,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 96.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // 見出し行: 送る / スキャン / 再読み込み
            item(key = "h_title", span = { GridItemSpan(maxLineSpan) }) {
                DisposableEffect(Unit) { onDispose { titleBounds = null } }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 6.dp)
                        .onGloballyPositioned { titleBounds = it.boundsInWindow() },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PageTitle(text = "送る", modifier = Modifier.weight(1f))
                    LfButton(
                        onClick = { DocumentScannerActivity.launch(context) },
                        height = 48.dp,
                        radius = 14.dp,
                        container = extra.priSoft,
                        content = extra.priText,
                        border = null,
                        description = "書類をスキャンして PC へ送信",
                        horizontalPadding = 14.dp,
                    ) {
                        LfButtonIcon(Icons.Outlined.CameraAlt, size = 20.dp)
                        LfButtonLabel("スキャン", size = 14)
                    }
                    if (hasMediaPermission) {
                        LfButton(
                            onClick = { reloadPhotos() },
                            height = 48.dp,
                            radius = 14.dp,
                            description = "写真を再読み込み",
                            horizontalPadding = 0.dp,
                            modifier = Modifier.width(48.dp),
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(22.dp))
                        }
                    }
                }
            }

            // 「PC へ送る」点線エリア（タップでファイルを選んで送信）
            item(key = "h_band", span = { GridItemSpan(maxLineSpan) }) {
                DisposableEffect(Unit) { onDispose { bandBounds = null } }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 6.dp)
                        .height(bandHeightDp)
                        .onGloballyPositioned { bandBounds = it.boundsInWindow() }
                        .alpha(if (draggingPhoto != null) 0f else 1f)
                        .clip(RoundedCornerShape(20.dp))
                        .background(extra.zoneRest)
                        .dashedBorder(extra.dropLine)
                        .semantics {
                            role = Role.Button
                            contentDescription = "PC へ送る（写真をここへドラッグ、タップでファイルを選ぶ）"
                        }
                        .clickable(enabled = draggingPhoto == null && !isPickerSending && guideTarget == null) {
                            filePicker.launch(arrayOf("*/*"))
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    if (isPickerSending) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(28.dp),
                            strokeWidth = 3.dp,
                            color = extra.dropLine,
                        )
                    } else {
                        Icon(
                            imageVector = LinkFlowIcons.SendToPc,
                            contentDescription = null,
                            tint = extra.dropLine,
                            modifier = Modifier.size(30.dp),
                        )
                    }
                }
            }

            if (!hasMediaPermission) {
                // ガイド中は、下の案内が許可を聞く
                if (guideTarget == null) item(key = "h_permission", span = { GridItemSpan(maxLineSpan) }) {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Default.PhotoLibrary,
                                contentDescription = null,
                                modifier = Modifier.size(48.dp),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text = "写真の一覧表示には端末内メディアへのアクセス権限が必要です。",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Button(onClick = onRequestMediaPermission) {
                                Text("写真アクセスを許可する")
                            }
                        }
                    }
                }
            } else {
                // 「最近の写真」行
                item(key = "h_recent", span = { GridItemSpan(maxLineSpan) }) {
                    DisposableEffect(Unit) { onDispose { recentBounds = null } }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp)
                            .onGloballyPositioned { recentBounds = it.boundsInWindow() },
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        Text(text = "最近の写真", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        Text(text = "${photos.size} 枚", fontSize = 14.sp, color = extra.mute)
                    }
                }

                if (isLoadingPhotos && photos.isEmpty()) {
                    item(key = "h_loading", span = { GridItemSpan(maxLineSpan) }) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(240.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator()
                        }
                    }
                } else if (photos.isEmpty()) {
                    item(key = "h_empty", span = { GridItemSpan(maxLineSpan) }) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(240.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "端末内に表示できる写真がありません",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                items(photos, key = { it.item.id }) { photo ->
                    val isDraggingThis = draggingPhoto?.item?.id == photo.item.id
                    val status = statuses[photo.item.id]
                    var itemOriginInWindow by remember { mutableStateOf(Offset.Zero) }
                    val currentPhoto by rememberUpdatedState(photo)
                    val currentRootOrigin by rememberUpdatedState(rootOriginInWindow)
                    val stateLabel = when (status?.state) {
                        PhotoSendTracker.State.SENT -> "送信済み"
                        PhotoSendTracker.State.SENDING -> "送信中"
                        PhotoSendTracker.State.QUEUED -> "順番待ち"
                        PhotoSendTracker.State.FAILED -> "送信に失敗"
                        null -> null
                    }

                    Box(
                        modifier = Modifier
                            .aspectRatio(1f)
                            .clip(RoundedCornerShape(16.dp))
                            .alpha(if (isDraggingThis) 0.28f else 1f)
                            .onGloballyPositioned { coords ->
                                itemOriginInWindow = coords.positionInWindow()
                            }
                            .pointerInput(photo.item.id) {
                                detectDragGesturesAfterLongPress(
                                    onDragStart = { localOffset ->
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        vibrateShort(context)

                                        // 伸びる送信エリアの範囲を、いまの見出しの位置から決める
                                        val rootTop = currentRootOrigin.y
                                        val title = titleBounds
                                        val recent = recentBounds
                                        if (title != null && recent != null) {
                                            // 実機確認で約 1mm 上げてほしいとのことなので、ゾーン全体を zoneLiftPx だけ上へずらす
                                            zoneTopPx = (title.top - rootTop - zoneLiftPx).coerceAtLeast(0f)
                                            zoneBottomPx = recent.bottom - rootTop + zoneGapPx - zoneLiftPx
                                        } else {
                                            // 見出しがスクロールで画面外のとき: 画面上端から一定の高さ
                                            zoneTopPx = 0f
                                            zoneBottomPx = fallbackZoneHeightPx
                                        }
                                        val band = bandBounds
                                        if (band != null) {
                                            bandTopPx = band.top - rootTop
                                            bandHeightPx = band.height
                                        } else {
                                            bandTopPx = zoneTopPx
                                            bandHeightPx = zoneBottomPx - zoneTopPx
                                        }

                                        val originInRoot = itemOriginInWindow - currentRootOrigin
                                        draggingPhoto = currentPhoto
                                        dragPointerInRoot = originInRoot + localOffset
                                        wasInSendZone = dragPointerInRoot.y <= zoneBottomPx
                                    },
                                    onDrag = { change, dragAmount ->
                                        if (draggingPhoto?.item?.id != currentPhoto.item.id) return@detectDragGesturesAfterLongPress
                                        change.consume()
                                        dragPointerInRoot += dragAmount
                                        val nowInZone = dragPointerInRoot.y <= zoneBottomPx
                                        if (nowInZone && !wasInSendZone) {
                                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                            vibrateShort(context)
                                        }
                                        wasInSendZone = nowInZone
                                    },
                                    onDragEnd = {
                                        if (draggingPhoto?.item?.id != currentPhoto.item.id) return@detectDragGesturesAfterLongPress
                                        val shouldSend = dragPointerInRoot.y <= zoneBottomPx
                                        val target = draggingPhoto
                                        draggingPhoto = null
                                        wasInSendZone = false
                                        if (shouldSend && target != null) {
                                            sendPhoto(target, closeExpandedModal = false)
                                        }
                                    },
                                    onDragCancel = {
                                        if (draggingPhoto?.item?.id == currentPhoto.item.id) {
                                            draggingPhoto = null
                                            wasInSendZone = false
                                        }
                                    },
                                )
                            }
                            .clickable(enabled = draggingPhoto == null && guideTarget == null) {
                                expandedPhoto = photo
                            }
                            .semantics {
                                contentDescription = if (stateLabel != null) {
                                    "${photo.item.name}（$stateLabel）"
                                } else {
                                    photo.item.name
                                }
                            },
                    ) {
                        AsyncImage(
                            model = photo.contentUri,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                        PhotoStatusOverlay(
                            status = status,
                            onCancel = { tracker.cancel(photo.item.id) },
                        )
                    }
                }
            }
        }

        // 長押しドラッグ中: 点線エリアが見出し上端〜「最近の写真」行の下端まで伸びる
        if (draggingPhoto != null) {
            val animTop by animateFloatAsState(
                targetValue = if (zoneExpanded) zoneTopPx else bandTopPx,
                animationSpec = tween(300, easing = ZoneEasing),
                label = "zoneTop",
            )
            val animHeight by animateFloatAsState(
                targetValue = if (zoneExpanded) (zoneBottomPx - zoneTopPx) else bandHeightPx,
                animationSpec = tween(300, easing = ZoneEasing),
                label = "zoneHeight",
            )
            val iconScale by animateFloatAsState(
                targetValue = if (isInSendZone) 1.25f else 1f,
                animationSpec = tween(150),
                label = "zoneIconScale",
            )
            val textAlpha by animateFloatAsState(
                targetValue = if (zoneExpanded) 1f else 0f,
                animationSpec = tween(200, delayMillis = 100),
                label = "zoneTextAlpha",
            )
            Column(
                modifier = Modifier
                    .padding(horizontal = 20.dp)
                    .offset { IntOffset(0, animTop.roundToInt()) }
                    .fillMaxWidth()
                    .height(with(density) { animHeight.toDp() })
                    .clip(RoundedCornerShape(20.dp))
                    .background(if (isInSendZone) extra.zoneOver else extra.zoneRest)
                    .dashedBorder(extra.dropLine)
                    .semantics { contentDescription = "写真をここへドラッグすると PC へ送信" },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
            ) {
                Icon(
                    imageVector = LinkFlowIcons.SendToPc,
                    contentDescription = null,
                    tint = extra.priText,
                    modifier = Modifier
                        .size(30.dp)
                        .graphicsLayer {
                            scaleX = iconScale
                            scaleY = iconScale
                        },
                )
                Text(
                    text = if (isInSendZone) "離すと PC へ送信" else "ここへドラッグで PC へ送信",
                    color = extra.priText,
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp,
                    maxLines = 1,
                    modifier = Modifier.alpha(textAlpha),
                )
            }
        }

        // 指に追従するフローティング写真サムネイル
        val activeDrag = draggingPhoto
        if (activeDrag != null) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                shadowElevation = 14.dp,
                border = BorderStroke(
                    width = 3.dp,
                    color = if (isInSendZone) Color.White else MaterialTheme.colorScheme.primary,
                ),
                modifier = Modifier
                    .offset {
                        IntOffset(
                            x = (dragPointerInRoot.x - floatingThumbSizePx / 2f).roundToInt(),
                            y = (dragPointerInRoot.y - floatingThumbSizePx * 0.78f).roundToInt(),
                        )
                    }
                    .size(floatingThumbSizeDp)
                    .graphicsLayer {
                        val scale = if (isInSendZone) 0.90f else 1.06f
                        scaleX = scale
                        scaleY = scale
                    },
            ) {
                AsyncImage(
                    model = activeDrag.contentUri,
                    contentDescription = activeDrag.item.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        // タップ時の拡大プレビューオーバーレイ（ここでも上スワイプまたはボタンで送信可能）
        val modalPhoto = expandedPhoto
        val isSending = modalPhoto != null && statuses[modalPhoto.item.id].isBusy()
        // 端末の「戻る」で拡大表示だけを閉じる
        BackHandler(enabled = modalPhoto != null && backEnabled) {
            expandedPhoto = null
        }
        if (modalPhoto != null) {
            val progress = (-modalCardOffsetY.value / modalSwipeThresholdPx).coerceIn(0f, 1.5f)
            val readyToSend = modalCardOffsetY.value <= -modalSwipeThresholdPx

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.72f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) {
                        if (!isSending) expandedPhoto = null
                    },
                contentAlignment = Alignment.Center,
            ) {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp)
                        .height(420.dp)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) { }
                        .graphicsLayer {
                            translationY = modalCardOffsetY.value
                            val scale = 1f - (progress * 0.04f).coerceAtMost(0.08f)
                            scaleX = scale
                            scaleY = scale
                            alpha = (1f - abs(modalCardOffsetY.value) / 1100f).coerceIn(0.35f, 1f)
                        }
                        .pointerInput(modalPhoto.item.id, isSending) {
                            detectVerticalDragGestures(
                                onDragEnd = {
                                    if (modalCardOffsetY.value <= -modalSwipeThresholdPx && !isSending) {
                                        sendPhoto(modalPhoto, closeExpandedModal = true)
                                    } else {
                                        scope.launch {
                                            modalCardOffsetY.animateTo(
                                                0f,
                                                spring(
                                                    dampingRatio = Spring.DampingRatioMediumBouncy,
                                                    stiffness = Spring.StiffnessMedium,
                                                ),
                                            )
                                        }
                                    }
                                },
                                onDragCancel = {
                                    scope.launch {
                                        modalCardOffsetY.animateTo(0f, spring(stiffness = Spring.StiffnessMedium))
                                    }
                                },
                                onVerticalDrag = { change, dragAmount ->
                                    change.consume()
                                    if (!isSending) {
                                        scope.launch {
                                            val next = (modalCardOffsetY.value + dragAmount).coerceAtMost(24f)
                                            modalCardOffsetY.snapTo(next)
                                        }
                                    }
                                },
                            )
                        },
                    shape = RoundedCornerShape(20.dp),
                    border = if (readyToSend) {
                        BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
                    } else {
                        null
                    },
                ) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        AsyncImage(
                            model = modalPhoto.contentUri,
                            contentDescription = modalPhoto.item.name,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )

                        Surface(
                            color = if (readyToSend) {
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.92f)
                            } else {
                                Color.Black.copy(alpha = 0.56f)
                            },
                            shape = RoundedCornerShape(20.dp),
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 12.dp),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    imageVector = Icons.Default.ArrowUpward,
                                    contentDescription = null,
                                    tint = Color.White,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    text = if (readyToSend) "離して PC へ送信！" else "上にスワイプで PC へ即送信",
                                    color = Color.White,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }

                        IconButton(
                            onClick = { if (!isSending) expandedPhoto = null },
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(8.dp)
                                .background(Color.Black.copy(alpha = 0.5f), RoundedCornerShape(50)),
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "閉じる",
                                tint = Color.White,
                            )
                        }

                        Row(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .background(Color.Black.copy(alpha = 0.62f))
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = modalPhoto.item.name,
                                    color = Color.White,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "${formatBytes(modalPhoto.item.size)}  ${modalPhoto.item.width}x${modalPhoto.item.height}",
                                    color = Color.White.copy(alpha = 0.8f),
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            OutlinedButton(
                                onClick = { sendPhoto(modalPhoto, closeExpandedModal = true) },
                                enabled = !isSending,
                                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.8f)),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            ) {
                                if (isSending) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        color = Color.White,
                                        strokeWidth = 2.dp,
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.Send,
                                        contentDescription = null,
                                        tint = Color.White,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text("送信", color = Color.White)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun vibrateShort(context: Context) {
    runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val manager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            manager.defaultVibrator.vibrate(
                VibrationEffect.createOneShot(35L, VibrationEffect.DEFAULT_AMPLITUDE),
            )
        } else {
            @Suppress("DEPRECATION")
            val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            vibrator.vibrate(VibrationEffect.createOneShot(35L, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) return "${bytes}B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format("%.1fKB", kb)
    val mb = kb / 1024.0
    return String.format("%.1fMB", mb)
}

/** 写真の上に重ねる、送信の状態の表示（送った・送信中・順番待ち・失敗） */
@Composable
private fun PhotoStatusOverlay(
    status: PhotoSendTracker.Status?,
    onCancel: () -> Unit,
) {
    val state = status?.state ?: return
    val extra = LinkFlowTheme.extra
    when (state) {
        PhotoSendTracker.State.SENT -> {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopEnd) {
                Box(
                    modifier = Modifier
                        .padding(8.dp)
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(extra.ok)
                        .border(2.dp, Color.White, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Default.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                }
            }
        }

        PhotoSendTracker.State.SENDING -> {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.5f)),
                contentAlignment = Alignment.Center,
            ) {
                val progress = status.progress
                if (progress != null) {
                    CircularProgressIndicator(
                        progress = { progress },
                        modifier = Modifier.size(52.dp),
                        color = Color.White,
                        trackColor = Color.White.copy(alpha = 0.3f),
                        strokeWidth = 4.dp,
                    )
                } else {
                    CircularProgressIndicator(
                        modifier = Modifier.size(52.dp),
                        color = Color.White,
                        trackColor = Color.White.copy(alpha = 0.3f),
                        strokeWidth = 4.dp,
                    )
                }
                // 円の真ん中の赤い四角が中止ボタン（押せる大きさは 48dp、見た目は設計書の小さな赤い四角）
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(role = Role.Button, onClick = onCancel)
                        .semantics { contentDescription = "この写真の送信を中止" },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(20.dp)
                            .clip(RoundedCornerShape(5.dp))
                            .background(extra.danger),
                    )
                }
            }
        }

        PhotoSendTracker.State.QUEUED -> {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.5f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Outlined.HourglassEmpty,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(28.dp),
                )
            }
        }

        PhotoSendTracker.State.FAILED -> {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.5f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Outlined.WarningAmber,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(32.dp),
                )
            }
        }
    }
}
