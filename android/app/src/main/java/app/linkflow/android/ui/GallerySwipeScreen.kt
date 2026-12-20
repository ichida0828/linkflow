package app.linkflow.android.ui

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.layout.IntrinsicSize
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Refresh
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
import app.linkflow.android.data.Protocol
import app.linkflow.android.ui.theme.LinkFlowTheme
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

private val ZoneEasing = CubicBezierEasing(0.2f, 0.8f, 0.2f, 1f)

/** 点線の角丸枠を描く */
private fun Modifier.dashedBorder(color: Color, radiusDp: Float = 16f): Modifier = drawBehind {
    val strokeWidth = 1.5.dp.toPx()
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

@Composable
fun GallerySwipeScreen(
    hasMediaPermission: Boolean,
    isPaired: Boolean,
    mediaRepository: MediaRepository,
    pcClient: PcClient,
    onRequestMediaPermission: () -> Unit,
    onOpenPairing: () -> Unit,
    onDraggingChange: (Boolean) -> Unit = {},
    backEnabled: Boolean = true,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val extra = LinkFlowTheme.extra

    val floatingThumbSizeDp = 112.dp
    val floatingThumbSizePx = with(density) { floatingThumbSizeDp.toPx() }
    val modalSwipeThresholdPx = with(density) { 115.dp.toPx() }
    val bandHeightDp = 64.dp
    val fallbackZoneHeightPx = with(density) { 150.dp.toPx() }
    // 1mm ≒ 6.3dp（160dpi 基準）
    val zoneLiftPx = with(density) { 6.dp.toPx() }
    val zoneGapPx = with(density) { 6.dp.toPx() }

    var photos by remember { mutableStateOf<List<LocalPhoto>>(emptyList()) }
    var expandedPhoto by remember { mutableStateOf<LocalPhoto?>(null) }
    var isLoadingPhotos by remember { mutableStateOf(false) }
    var isSending by remember { mutableStateOf(false) }
    var feedbackMessage by remember { mutableStateOf<Pair<Boolean, String>?>(null) }

    // グリッドからの長押しドラッグ状態
    var rootOriginInWindow by remember { mutableStateOf(Offset.Zero) }
    var draggingPhoto by remember { mutableStateOf<LocalPhoto?>(null) }
    var dragPointerInRoot by remember { mutableStateOf(Offset.Zero) }
    var wasInSendZone by remember { mutableStateOf(false) }

    // 見出し「写真」〜「最近の写真」行・点線エリアの位置（ウィンドウ座標。画面外にスクロールした間は null）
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

    fun sendPhoto(photo: LocalPhoto, closeExpandedModal: Boolean = false) {
        if (isSending) return
        if (!isPaired) {
            feedbackMessage = false to "先に PC とペアリングしてください"
            scope.launch { modalCardOffsetY.animateTo(0f, spring(stiffness = Spring.StiffnessMedium)) }
            return
        }

        scope.launch {
            isSending = true
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            vibrateShort(context)
            if (closeExpandedModal) {
                modalCardOffsetY.animateTo(-900f, tween(durationMillis = 220))
            }

            val result = pcClient.uploadToPc(
                fileName = photo.item.name,
                mimeType = photo.item.mimeType,
                kind = Protocol.TransferKind.PHOTO,
                size = photo.item.size,
                streamProvider = { context.contentResolver.openInputStream(photo.contentUri) },
            )

            feedbackMessage = if (result.isSuccess) {
                true to "「${photo.item.name}」を PC へ送信しました"
            } else {
                false to "送信失敗: ${result.exceptionOrNull()?.message ?: "通信エラー"}"
            }

            modalCardOffsetY.snapTo(0f)
            if (closeExpandedModal) {
                expandedPhoto = null
            }
            isSending = false
        }
    }

    // 点線エリアのタップで選んだファイルを PC へ送信（共有受信と同じ処理）
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        if (!isPaired) {
            feedbackMessage = false to "先に PC とペアリングしてください"
            return@rememberLauncherForActivityResult
        }
        if (isSending) return@rememberLauncherForActivityResult
        scope.launch {
            isSending = true
            feedbackMessage = null
            val summary = uploadUrisToPc(context, pcClient, uris, null)
            feedbackMessage = if (summary.okCount == summary.total) {
                if (summary.total == 1) {
                    true to "「${summary.firstFileName}」を PC へ送信しました"
                } else {
                    true to "${summary.okCount} 件のファイルを PC へ送信しました"
                }
            } else {
                false to "送信結果: 成功 ${summary.okCount}/${summary.total} 件（${summary.lastError ?: "エラー"}）"
            }
            isSending = false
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
            userScrollEnabled = draggingPhoto == null,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 28.dp, bottom = 80.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // 見出し行: 写真 / スキャン / 再読み込み
            item(key = "h_title", span = { GridItemSpan(maxLineSpan) }) {
                DisposableEffect(Unit) { onDispose { titleBounds = null } }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp)
                        .onGloballyPositioned { titleBounds = it.boundsInWindow() },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "写真",
                        fontSize = 30.sp,
                        lineHeight = 33.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f),
                    )
                    LfButton(
                        onClick = { DocumentScannerActivity.launch(context) },
                        height = 44.dp,
                        radius = 14.dp,
                        container = extra.priSoft,
                        content = extra.priText,
                        border = null,
                        description = "書類をスキャンして PC へ送信",
                        horizontalPadding = 12.dp,
                        // LfButton の中身は fillMaxSize なので、幅を中身に合わせないと見出し行を占領してしまう
                        modifier = Modifier.width(IntrinsicSize.Max),
                    ) {
                        LfButtonIcon(LinkFlowIcons.Scan, size = 22.dp)
                        LfButtonLabel("スキャン", size = 13)
                    }
                    if (hasMediaPermission) {
                        LfButton(
                            onClick = { reloadPhotos() },
                            height = 44.dp,
                            radius = 14.dp,
                            description = "写真を再読み込み",
                            horizontalPadding = 0.dp,
                            modifier = Modifier.width(44.dp),
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(20.dp))
                        }
                    }
                }
            }

            if (!isPaired) {
                item(key = "h_pair", span = { GridItemSpan(maxLineSpan) }) {
                    Card(modifier = Modifier.padding(bottom = 8.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = "PC とペアリングすると写真を送れます",
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(8.dp))
                            Button(onClick = onOpenPairing) {
                                Text("ペアリング")
                            }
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
                        .padding(bottom = 8.dp)
                        .height(bandHeightDp)
                        .onGloballyPositioned { bandBounds = it.boundsInWindow() }
                        .alpha(if (draggingPhoto != null) 0f else 1f)
                        .clip(RoundedCornerShape(16.dp))
                        .background(extra.zoneRest)
                        .dashedBorder(MaterialTheme.colorScheme.primary)
                        .semantics {
                            role = Role.Button
                            contentDescription = "写真やファイルを選んで PC へ送信"
                        }
                        .clickable(enabled = draggingPhoto == null) {
                            filePicker.launch(arrayOf("*/*"))
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = LinkFlowIcons.SendToPc,
                        contentDescription = null,
                        tint = extra.priText,
                        modifier = Modifier.size(26.dp),
                    )
                }
            }

            if (feedbackMessage != null || isSending) {
                item(key = "h_feedback", span = { GridItemSpan(maxLineSpan) }) {
                    Box(modifier = Modifier.padding(bottom = 8.dp)) {
                        if (isSending && feedbackMessage == null) {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.primaryContainer,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                    Spacer(Modifier.width(8.dp))
                                    Text("PC へ送信しています...", style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        } else if (feedbackMessage != null) {
                            val (ok, msg) = feedbackMessage!!
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = if (ok) extra.okSoft else MaterialTheme.colorScheme.errorContainer,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Icon(
                                        imageVector = if (ok) Icons.Default.Check else Icons.Default.Close,
                                        contentDescription = null,
                                        tint = if (ok) extra.okText else MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = msg,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (ok) extra.okText else MaterialTheme.colorScheme.onErrorContainer,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (!hasMediaPermission) {
                item(key = "h_permission", span = { GridItemSpan(maxLineSpan) }) {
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
                            .onGloballyPositioned { recentBounds = it.boundsInWindow() },
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        Text(text = "最近の写真", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        Text(text = "${photos.size} 枚", fontSize = 13.sp, color = extra.mute)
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
                    var itemOriginInWindow by remember { mutableStateOf(Offset.Zero) }
                    val currentPhoto by rememberUpdatedState(photo)
                    val currentRootOrigin by rememberUpdatedState(rootOriginInWindow)
                    val currentIsSending by rememberUpdatedState(isSending)

                    Box(
                        modifier = Modifier
                            .aspectRatio(1f)
                            .clip(RoundedCornerShape(12.dp))
                            .alpha(if (isDraggingThis) 0.28f else 1f)
                            .onGloballyPositioned { coords ->
                                itemOriginInWindow = coords.positionInWindow()
                            }
                            .pointerInput(photo.item.id) {
                                detectDragGesturesAfterLongPress(
                                    onDragStart = { localOffset ->
                                        if (currentIsSending) return@detectDragGesturesAfterLongPress
                                        feedbackMessage = null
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
                            .clickable(enabled = draggingPhoto == null) {
                                expandedPhoto = photo
                                feedbackMessage = null
                            },
                    ) {
                        AsyncImage(
                            model = photo.contentUri,
                            contentDescription = photo.item.name,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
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
                    .padding(horizontal = 16.dp)
                    .offset { IntOffset(0, animTop.roundToInt()) }
                    .fillMaxWidth()
                    .height(with(density) { animHeight.toDp() })
                    .clip(RoundedCornerShape(16.dp))
                    .background(if (isInSendZone) extra.zoneOver else extra.zoneRest)
                    .dashedBorder(MaterialTheme.colorScheme.primary)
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
        // 端末の「戻る」で拡大表示だけを閉じる（クイックシートが開いている間はシート側を優先）
        BackHandler(enabled = modalPhoto != null && backEnabled) {
            if (!isSending) expandedPhoto = null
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
