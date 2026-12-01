package app.linkflow.android.ui

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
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
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import app.linkflow.android.data.LocalPhoto
import app.linkflow.android.data.MediaRepository
import app.linkflow.android.data.PcClient
import app.linkflow.android.data.Protocol
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
fun GallerySwipeScreen(
    hasMediaPermission: Boolean,
    isPaired: Boolean,
    connectionState: PcClient.ConnectionState,
    mediaRepository: MediaRepository,
    pcClient: PcClient,
    onRequestMediaPermission: () -> Unit,
    onOpenPairing: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current

    // 上部ドロップゾーン判定高さ（指が画面上部 175dp 以内に入ったら送信対象）
    val sendZoneHeightDp = 152.dp
    val sendZoneTriggerPx = with(density) { 175.dp.toPx() }
    val floatingThumbSizeDp = 112.dp
    val floatingThumbSizePx = with(density) { floatingThumbSizeDp.toPx() }
    val modalSwipeThresholdPx = with(density) { 115.dp.toPx() }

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

    val modalCardOffsetY = remember { Animatable(0f) }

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

    val isInSendZone = draggingPhoto != null && dragPointerInRoot.y <= sendZoneTriggerPx

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onGloballyPositioned { coords ->
                rootOriginInWindow = coords.positionInWindow()
            },
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "写真スワイプ送信",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = when (connectionState.status) {
                            PcClient.ConnectionStatus.CONNECTED ->
                                "接続中: ${connectionState.pcName ?: "PC"}（${connectionState.transport.displayLabel}）"
                            PcClient.ConnectionStatus.CONNECTING -> "PC へ接続中..."
                            PcClient.ConnectionStatus.DISCONNECTED ->
                                if (isPaired) "PC 未接続（送信時に自動探索します）" else "未ペアリング"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (hasMediaPermission) {
                    IconButton(onClick = { reloadPhotos() }) {
                        Icon(Icons.Default.Refresh, contentDescription = "写真を再読み込み")
                    }
                }
            }

            if (!isPaired) {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    ),
                ) {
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

            AnimatedVisibility(visible = feedbackMessage != null || isSending) {
                if (isSending && feedbackMessage == null) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                            Text("PC へ写真を送信しています...", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                } else if (feedbackMessage != null) {
                    val (ok, msg) = feedbackMessage!!
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (ok) Color(0xFFDCFCE7) else MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Default.CheckCircle,
                                contentDescription = null,
                                tint = if (ok) Color(0xFF15803D) else MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = msg,
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (ok) Color(0xFF14532D) else MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                    }
                }
            }

            if (!hasMediaPermission) {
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
                return@Column
            }

            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Default.ArrowUpward,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "写真を長押しして画面上部へスワイプで PC へ即送信（タップで拡大）",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }

            if (isLoadingPhotos && photos.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            } else if (photos.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = "端末内に表示できる写真がありません",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    userScrollEnabled = draggingPhoto == null,
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(photos, key = { it.item.id }) { photo ->
                        val isDraggingThis = draggingPhoto?.item?.id == photo.item.id
                        var itemOriginInWindow by remember { mutableStateOf(Offset.Zero) }
                        val currentPhoto by rememberUpdatedState(photo)
                        val currentRootOrigin by rememberUpdatedState(rootOriginInWindow)
                        val currentIsSending by rememberUpdatedState(isSending)

                        Box(
                            modifier = Modifier
                                .aspectRatio(1f)
                                .clip(RoundedCornerShape(10.dp))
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
                                            val originInRoot = itemOriginInWindow - currentRootOrigin
                                            draggingPhoto = currentPhoto
                                            dragPointerInRoot = originInRoot + localOffset
                                            wasInSendZone = dragPointerInRoot.y <= sendZoneTriggerPx
                                        },
                                        onDrag = { change, dragAmount ->
                                            if (draggingPhoto?.item?.id != currentPhoto.item.id) return@detectDragGesturesAfterLongPress
                                            change.consume()
                                            dragPointerInRoot += dragAmount
                                            val nowInZone = dragPointerInRoot.y <= sendZoneTriggerPx
                                            if (nowInZone && !wasInSendZone) {
                                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                                vibrateShort(context)
                                            }
                                            wasInSendZone = nowInZone
                                        },
                                        onDragEnd = {
                                            if (draggingPhoto?.item?.id != currentPhoto.item.id) return@detectDragGesturesAfterLongPress
                                            val shouldSend = dragPointerInRoot.y <= sendZoneTriggerPx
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
        }

        // 長押しドラッグ中の画面上部ドロップゾーン
        AnimatedVisibility(
            visible = draggingPhoto != null,
            enter = fadeIn(tween(150)) + slideInVertically(tween(180)) { -it },
            exit = fadeOut(tween(150)) + slideOutVertically(tween(180)) { -it },
            modifier = Modifier.align(Alignment.TopCenter),
        ) {
            Surface(
                color = if (isInSendZone) {
                    MaterialTheme.colorScheme.primary
                } else {
                    Color(0xFF0F172A).copy(alpha = 0.92f)
                },
                shape = RoundedCornerShape(bottomStart = 24.dp, bottomEnd = 24.dp),
                shadowElevation = 10.dp,
                border = BorderStroke(
                    width = 2.dp,
                    color = if (isInSendZone) Color.White else MaterialTheme.colorScheme.primary.copy(alpha = 0.7f),
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(sendZoneHeightDp),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 20.dp, vertical = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        imageVector = if (isInSendZone) Icons.Default.CloudUpload else Icons.Default.ArrowUpward,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(34.dp),
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = if (isInSendZone) "ここで指を離すと PC へ送信！" else "画面上部までドラッグして PC へ送信",
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    draggingPhoto?.let { active ->
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = active.item.name,
                            color = Color.White.copy(alpha = 0.85f),
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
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
