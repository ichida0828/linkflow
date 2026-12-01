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
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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
    val swipeThresholdPx = with(density) { 115.dp.toPx() }

    var photos by remember { mutableStateOf<List<LocalPhoto>>(emptyList()) }
    var selectedPhoto by remember { mutableStateOf<LocalPhoto?>(null) }
    var isLoadingPhotos by remember { mutableStateOf(false) }
    var isSending by remember { mutableStateOf(false) }
    var feedbackMessage by remember { mutableStateOf<Pair<Boolean, String>?>(null) }

    val cardOffsetY = remember { Animatable(0f) }

    fun reloadPhotos() {
        if (!hasMediaPermission) return
        scope.launch {
            isLoadingPhotos = true
            val list = withContext(Dispatchers.IO) { mediaRepository.getRecentLocalPhotos(48) }
            photos = list
            if (selectedPhoto == null || list.none { it.item.id == selectedPhoto?.item?.id }) {
                selectedPhoto = list.firstOrNull()
            }
            isLoadingPhotos = false
        }
    }

    LaunchedEffect(hasMediaPermission) {
        if (hasMediaPermission) reloadPhotos()
    }

    fun sendPhoto(photo: LocalPhoto) {
        if (isSending) return
        if (!isPaired) {
            feedbackMessage = false to "先に PC とペアリングしてください"
            scope.launch { cardOffsetY.animateTo(0f, spring(stiffness = Spring.StiffnessMedium)) }
            return
        }

        scope.launch {
            isSending = true
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            vibrateShort(context)
            cardOffsetY.animateTo(-900f, tween(durationMillis = 220))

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

            cardOffsetY.snapTo(0f)
            isSending = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column {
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

        AnimatedVisibility(visible = feedbackMessage != null) {
            val (ok, msg) = feedbackMessage ?: (true to "")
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

        // 選択写真のプレビューカード（上スワイプで送信）
        val current = selectedPhoto
        if (current != null) {
            val progress = (-cardOffsetY.value / swipeThresholdPx).coerceIn(0f, 1.5f)
            val readyToSend = cardOffsetY.value <= -swipeThresholdPx

            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(230.dp)
                    .graphicsLayer {
                        translationY = cardOffsetY.value
                        val scale = 1f - (progress * 0.04f).coerceAtMost(0.08f)
                        scaleX = scale
                        scaleY = scale
                        alpha = (1f - abs(cardOffsetY.value) / 1100f).coerceIn(0.35f, 1f)
                    }
                    .pointerInput(current.item.id, isSending) {
                        detectVerticalDragGestures(
                            onDragEnd = {
                                if (cardOffsetY.value <= -swipeThresholdPx && !isSending) {
                                    sendPhoto(current)
                                } else {
                                    scope.launch {
                                        cardOffsetY.animateTo(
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
                                    cardOffsetY.animateTo(0f, spring(stiffness = Spring.StiffnessMedium))
                                }
                            },
                            onVerticalDrag = { change, dragAmount ->
                                change.consume()
                                if (!isSending) {
                                    scope.launch {
                                        val next = (cardOffsetY.value + dragAmount).coerceAtMost(24f)
                                        cardOffsetY.snapTo(next)
                                    }
                                }
                            },
                        )
                    },
                shape = RoundedCornerShape(18.dp),
                border = if (readyToSend) {
                    BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
                } else {
                    null
                },
                elevation = CardDefaults.cardElevation(defaultElevation = 4.dp),
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    AsyncImage(
                        model = current.contentUri,
                        contentDescription = current.item.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )

                    // 上部スワイプガイド
                    Surface(
                        color = if (readyToSend) {
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.92f)
                        } else {
                            Color.Black.copy(alpha = 0.56f)
                        },
                        shape = RoundedCornerShape(20.dp),
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 10.dp),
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

                    // 下部ファイル情報＋タップ送信ボタン
                    Row(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .background(Color.Black.copy(alpha = 0.58f))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = current.item.name,
                                color = Color.White,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "${formatBytes(current.item.size)}  ${current.item.width}x${current.item.height}",
                                color = Color.White.copy(alpha = 0.8f),
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        OutlinedButton(
                            onClick = { sendPhoto(current) },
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

        Text(
            text = "最新の写真（タップで選択）",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
        )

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
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(photos, key = { it.item.id }) { photo ->
                    val isSelected = selectedPhoto?.item?.id == photo.item.id
                    Box(
                        modifier = Modifier
                            .aspectRatio(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .border(
                                width = if (isSelected) 3.dp else 0.dp,
                                color = if (isSelected) MaterialTheme.colorScheme.primary else Color.Transparent,
                                shape = RoundedCornerShape(10.dp),
                            )
                            .clickable {
                                selectedPhoto = photo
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
