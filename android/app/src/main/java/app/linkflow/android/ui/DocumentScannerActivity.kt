package app.linkflow.android.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Photo
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import app.linkflow.android.LinkFlowApp
import app.linkflow.android.data.DocumentImageProcessor
import app.linkflow.android.data.Protocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Xperia カメラで書類・写真を撮影し、通常写真 / 白黒書類 / PDF書類へ変換して PC へ送信する画面。
 */
class DocumentScannerActivity : ComponentActivity() {

    companion object {
        const val EXTRA_REQUEST_ID = "extra_request_id"
        const val EXTRA_SCAN_MODE = "extra_scan_mode"

        fun createLaunchIntent(
            context: Context,
            requestId: String? = null,
            initialMode: String? = null,
        ): Intent = Intent(context, DocumentScannerActivity::class.java).apply {
            requestId?.trim()?.takeIf { it.isNotEmpty() }?.let {
                putExtra(EXTRA_REQUEST_ID, it)
            }
            initialMode?.let {
                putExtra(EXTRA_SCAN_MODE, Protocol.normalizeScanMode(it))
            }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }

        fun launch(
            context: Context,
            requestId: String? = null,
            initialMode: String? = null,
        ): Boolean = runCatching {
            context.startActivity(createLaunchIntent(context, requestId, initialMode))
            true
        }.getOrDefault(false)
    }

    private lateinit var app: LinkFlowApp
    private var currentRequestId = mutableStateOf<String?>(null)
    private var currentInitialMode = mutableStateOf(Protocol.SCAN_MODE_PHOTO)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        app = application as LinkFlowApp

        applyIntentExtras(intent)

        setContent {
            val scheme = lightColorScheme(
                primary = Color(0xFF0284C7),
                onPrimary = Color.White,
                primaryContainer = Color(0xFFE0F2FE),
                secondary = Color(0xFF0F766E),
                secondaryContainer = Color(0xFFCCFBF1),
            )
            MaterialTheme(colorScheme = scheme) {
                DocumentScannerScreen(
                    app = app,
                    requestId = currentRequestId.value,
                    initialMode = currentInitialMode.value,
                    createTempFile = { createScanTempFile() },
                    toFileProviderUri = { file ->
                        FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
                    },
                    onSentSuccess = {
                        Toast.makeText(this, "PC へスキャン結果を送信しました", Toast.LENGTH_SHORT).show()
                        finish()
                    },
                    onClose = { finish() },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyIntentExtras(intent)
    }

    private fun applyIntentExtras(intent: Intent?) {
        currentRequestId.value = intent?.getStringExtra(EXTRA_REQUEST_ID)?.trim()?.takeIf { it.isNotEmpty() }
        currentInitialMode.value = Protocol.normalizeScanMode(intent?.getStringExtra(EXTRA_SCAN_MODE))
    }

    private fun createScanTempFile(): File {
        val dir = File(cacheDir, "scans").apply { mkdirs() }
        return File(dir, "scan_${System.currentTimeMillis()}.jpg")
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DocumentScannerScreen(
    app: LinkFlowApp,
    requestId: String?,
    initialMode: String,
    createTempFile: () -> File,
    toFileProviderUri: (File) -> Uri,
    onSentSuccess: () -> Unit,
    onClose: () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()

    var selectedMode by rememberSaveable(requestId, initialMode) { mutableStateOf(initialMode) }
    var pendingCapturePath by rememberSaveable { mutableStateOf<String?>(null) }
    var capturedFilePath by rememberSaveable { mutableStateOf<String?>(null) }

    var originalBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var previewBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var isDecoding by remember { mutableStateOf(false) }
    var isSending by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }

    val takePictureLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.TakePicture(),
    ) { success ->
        val path = pendingCapturePath
        if (success && path != null) {
            val file = File(path)
            if (file.exists() && file.length() > 0L) {
                capturedFilePath?.let { oldPath ->
                    if (oldPath != path) {
                        runCatching { File(oldPath).delete() }
                    }
                }
                capturedFilePath = path
                statusMessage = null
            } else {
                statusMessage = "撮影画像を取得できませんでした"
            }
        } else {
            path?.let { runCatching { File(it).delete() } }
            pendingCapturePath = null
            if (capturedFilePath == null) {
                statusMessage = "撮影がキャンセルされました"
            }
        }
    }

    fun launchCameraCapture() {
        val file = createTempFile()
        pendingCapturePath = file.absolutePath
        val uri = toFileProviderUri(file)
        runCatching {
            takePictureLauncher.launch(uri)
        }.onFailure { err ->
            statusMessage = "カメラの起動に失敗しました: ${err.message ?: "不明なエラー"}"
        }
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            launchCameraCapture()
        } else {
            statusMessage = "撮影にはカメラ権限が必要です。設定または再度ボタンを押して許可してください。"
        }
    }

    fun startCaptureWithPermissionCheck() {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CAMERA,
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            launchCameraCapture()
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    // 撮影済みファイルが変わったら OOM 防止付きで読み込み
    LaunchedEffect(capturedFilePath) {
        val path = capturedFilePath
        if (path == null) {
            originalBitmap = null
            previewBitmap = null
            return@LaunchedEffect
        }
        isDecoding = true
        val decoded = withContext(Dispatchers.IO) {
            DocumentImageProcessor.decodeSampledAndRotatedBitmap(
                context = context,
                uri = Uri.fromFile(File(path)),
            )
        }
        originalBitmap = decoded
        isDecoding = false
        if (decoded == null) {
            statusMessage = "撮影画像の読み込みに失敗しました"
        }
    }

    // 選択モードに応じてプレビュー Bitmap を更新
    LaunchedEffect(originalBitmap, selectedMode) {
        val src = originalBitmap
        if (src == null) {
            previewBitmap = null
            return@LaunchedEffect
        }
        previewBitmap = if (selectedMode == Protocol.SCAN_MODE_PHOTO) {
            src
        } else {
            withContext(Dispatchers.Default) {
                DocumentImageProcessor.enhanceDocumentBitmap(src)
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("書類スキャン・PC 送信") },
                navigationIcon = {
                    IconButton(
                        onClick = {
                            capturedFilePath?.let { runCatching { File(it).delete() } }
                            pendingCapturePath?.let { runCatching { File(it).delete() } }
                            onClose()
                        },
                        enabled = !isSending,
                    ) {
                        Icon(Icons.Default.Close, contentDescription = "閉じる")
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (requestId != null) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "PC からの撮影リクエスト（ID: ${requestId.take(12)}）",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }

            // モード選択（撮影前・プレビュー後どちらでも切り替え可）
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "保存・変換モード",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(
                        selected = selectedMode == Protocol.SCAN_MODE_PHOTO,
                        onClick = { if (!isSending) selectedMode = Protocol.SCAN_MODE_PHOTO },
                        label = { Text("通常写真") },
                        leadingIcon = {
                            Icon(Icons.Default.Photo, contentDescription = null, modifier = Modifier.size(18.dp))
                        },
                    )
                    FilterChip(
                        selected = selectedMode == Protocol.SCAN_MODE_DOCUMENT_BW,
                        onClick = { if (!isSending) selectedMode = Protocol.SCAN_MODE_DOCUMENT_BW },
                        label = { Text("白黒書類") },
                        leadingIcon = {
                            Icon(Icons.Default.Description, contentDescription = null, modifier = Modifier.size(18.dp))
                        },
                    )
                    FilterChip(
                        selected = selectedMode == Protocol.SCAN_MODE_DOCUMENT_PDF,
                        onClick = { if (!isSending) selectedMode = Protocol.SCAN_MODE_DOCUMENT_PDF },
                        label = { Text("PDF書類") },
                        leadingIcon = {
                            Icon(Icons.Default.PictureAsPdf, contentDescription = null, modifier = Modifier.size(18.dp))
                        },
                    )
                }
            }

            // プレビュー領域
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xFF111827).copy(alpha = 0.06f)),
                    contentAlignment = Alignment.Center,
                ) {
                    when {
                        isDecoding -> {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                CircularProgressIndicator()
                                Text("画像を読み込み中...", style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                        previewBitmap != null -> {
                            Image(
                                bitmap = previewBitmap!!.asImageBitmap(),
                                contentDescription = "スキャン結果プレビュー",
                                contentScale = ContentScale.Fit,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(8.dp),
                            )
                        }
                        else -> {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                                modifier = Modifier.padding(24.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.CameraAlt,
                                    contentDescription = null,
                                    modifier = Modifier.size(56.dp),
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                                Text(
                                    text = "モードを選んでカメラで撮影してください",
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Button(
                                    onClick = { startCaptureWithPermissionCheck() },
                                    enabled = !isSending,
                                ) {
                                    Icon(Icons.Default.CameraAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("カメラで撮影")
                                }
                            }
                        }
                    }
                }
            }

            if (statusMessage != null) {
                Text(
                    text = statusMessage!!,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            if (!app.authStore.isPaired()) {
                Text(
                    text = "※ PC と未ペアリングのため送信できません。先にペアリングしてください。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            // 下部ボタン群
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    onClick = { startCaptureWithPermissionCheck() },
                    enabled = !isSending && !isDecoding,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (originalBitmap == null) "撮影する" else "撮り直す")
                }

                Button(
                    onClick = {
                        val src = originalBitmap ?: return@Button
                        if (isSending) return@Button
                        scope.launch {
                            isSending = true
                            statusMessage = null
                            val result = withContext(Dispatchers.IO) {
                                runCatching {
                                    val payload = when (selectedMode) {
                                        Protocol.SCAN_MODE_DOCUMENT_BW -> {
                                            val enhanced = DocumentImageProcessor.enhanceDocumentBitmap(src)
                                            try {
                                                DocumentImageProcessor.compressToJpeg(enhanced, 88)
                                            } finally {
                                                enhanced.recycle()
                                            }
                                        }
                                        Protocol.SCAN_MODE_DOCUMENT_PDF -> {
                                            val enhanced = DocumentImageProcessor.enhanceDocumentBitmap(src)
                                            try {
                                                DocumentImageProcessor.encodeSinglePagePdf(enhanced)
                                            } finally {
                                                enhanced.recycle()
                                            }
                                        }
                                        else -> DocumentImageProcessor.compressToJpeg(src, 90)
                                    }
                                    val fileName = DocumentImageProcessor.buildScanFileName(selectedMode)
                                    val mimeType = if (selectedMode == Protocol.SCAN_MODE_DOCUMENT_PDF) {
                                        "application/pdf"
                                    } else {
                                        "image/jpeg"
                                    }
                                    val kind = if (selectedMode == Protocol.SCAN_MODE_DOCUMENT_PDF) {
                                        Protocol.TransferKind.FILE
                                    } else {
                                        Protocol.TransferKind.PHOTO
                                    }
                                    app.pcClient.uploadBytes(
                                        bytes = payload,
                                        fileName = fileName,
                                        mimeType = mimeType,
                                        kind = kind,
                                        scanRequestId = requestId,
                                    ).getOrThrow()
                                }
                            }
                            isSending = false
                            if (result.isSuccess) {
                                capturedFilePath?.let { runCatching { File(it).delete() } }
                                pendingCapturePath?.let { runCatching { File(it).delete() } }
                                onSentSuccess()
                            } else {
                                statusMessage = result.exceptionOrNull()?.message ?: "送信に失敗しました"
                            }
                        }
                    },
                    enabled = originalBitmap != null && !isDecoding && !isSending && app.authStore.isPaired(),
                    modifier = Modifier.weight(1f),
                ) {
                    if (isSending) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("送信中...")
                    } else {
                        Icon(Icons.Default.Send, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("PC へ送信")
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
        }
    }
}
