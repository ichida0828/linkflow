package app.linkflow.android.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import app.linkflow.android.LinkFlowApp
import app.linkflow.android.data.Protocol
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private lateinit var app: LinkFlowApp
    private var incomingShareNotice = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        app = application as LinkFlowApp
        app.syncForegroundServiceState()

        handleShareIntent(intent)

        setContent {
            val scheme = lightColorScheme(
                primary = Color(0xFF0284C7),
                onPrimary = Color.White,
                primaryContainer = Color(0xFFE0F2FE),
                secondary = Color(0xFF0F766E),
                secondaryContainer = Color(0xFFCCFBF1),
            )
            MaterialTheme(colorScheme = scheme) {
                LinkFlowMainScreen(
                    app = app,
                    shareNotice = incomingShareNotice.value,
                    onConsumeShareNotice = { incomingShareNotice.value = null },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        if (!app.authStore.isPaired() || !app.authStore.clipboardSyncEnabled) return
        window.decorView.post {
            lifecycleScope.launch {
                app.clipboardHelper.syncCurrentClipboardToPc(app.pcClient, force = false)
            }
        }
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent == null) return
        val action = intent.action ?: return
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return

        // 再描画や画面回転で二重送信しないよう消費済みにする
        intent.action = null

        val sharedUris = buildList<Uri> {
            if (action == Intent.ACTION_SEND) {
                IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let { add(it) }
            } else {
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                    ?.let { addAll(it) }
            }
        }
        val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()

        if (!app.authStore.isPaired()) {
            incomingShareNotice.value = "PC と未ペアリングのため共有送信できません。先にペアリングしてください。"
            return
        }

        if (sharedUris.isNotEmpty()) {
            // 共有されたファイル・画像・APK を順次 PC へ送信
            app.applicationContext.let {
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                    var okCount = 0
                    var lastErr: String? = null
                    for (uri in sharedUris) {
                        val meta = queryShareMeta(uri, intent.type)
                        val result = app.pcClient.uploadToPc(
                            fileName = meta.fileName,
                            mimeType = meta.mimeType,
                            kind = meta.kind,
                            size = meta.size,
                            streamProvider = { contentResolver.openInputStream(uri) },
                        )
                        if (result.isSuccess) {
                            okCount++
                        } else {
                            lastErr = result.exceptionOrNull()?.message
                        }
                    }
                    incomingShareNotice.value = if (okCount == sharedUris.size) {
                        "${okCount} 件のファイルを PC へ送信しました"
                    } else {
                        "共有送信結果: 成功 $okCount/${sharedUris.size} 件（${lastErr ?: "エラー"}）"
                    }
                }
            }
            return
        }

        if (!sharedText.isNullOrEmpty()) {
            val extractedUrl = extractFirstHttpUrl(sharedText)
            if (extractedUrl != null) {
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                    val result = app.pcClient.sendUrlToPc(extractedUrl)
                    incomingShareNotice.value = if (result.isSuccess) {
                        "URL を PC で開きました: $extractedUrl"
                    } else {
                        "URL 送信失敗: ${result.exceptionOrNull()?.message ?: "通信エラー"}"
                    }
                }
            } else {
                incomingShareNotice.value = "送信可能な http/https URL が見つかりませんでした"
            }
        }
    }

    private data class ShareMeta(
        val fileName: String,
        val mimeType: String,
        val size: Long,
        val kind: Protocol.TransferKind,
    )

    private fun queryShareMeta(uri: Uri, intentType: String?): ShareMeta {
        var displayName: String? = null
        var size = -1L
        runCatching {
            contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) displayName = cursor.getString(nameIdx)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                }
            }
        }

        val mime = contentResolver.getType(uri)
            ?: intentType?.takeIf { it != "*/*" }
            ?: "application/octet-stream"
        val resolvedName = displayName?.takeIf { it.isNotBlank() } ?: run {
            val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "bin"
            "shared_${System.currentTimeMillis()}.$ext"
        }

        val kind = when {
            resolvedName.endsWith(".apk", ignoreCase = true) ||
                mime == "application/vnd.android.package-archive" -> Protocol.TransferKind.APK
            mime.startsWith("image/", ignoreCase = true) -> Protocol.TransferKind.PHOTO
            else -> Protocol.TransferKind.FILE
        }

        return ShareMeta(
            fileName = resolvedName,
            mimeType = mime,
            size = size,
            kind = kind,
        )
    }

    private fun extractFirstHttpUrl(text: String): String? {
        val match = Regex("""https?://\S+""").find(text)?.value ?: return null
        return Protocol.normalizeHttpUrl(match.trimEnd('.', ',', ')', ']', '"', '\''))
    }
}

@Composable
private fun LinkFlowMainScreen(
    app: LinkFlowApp,
    shareNotice: String?,
    onConsumeShareNotice: () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    val mediaPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        Manifest.permission.READ_MEDIA_IMAGES
    } else {
        Manifest.permission.READ_EXTERNAL_STORAGE
    }

    var hasMediaPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, mediaPermission) == PackageManager.PERMISSION_GRANTED,
        )
    }
    var isPaired by remember { mutableStateOf(app.authStore.isPaired()) }
    var meteredSyncMode by remember { mutableStateOf(app.authStore.meteredSyncMode) }
    var selectedTab by remember { mutableIntStateOf(0) }
    var showPairingScreen by remember { mutableStateOf(false) }

    val connectionState by app.pcClient.connectionState.collectAsState()
    val networkSnapshot by app.networkMonitor.snapshot.collectAsState()
    val history by app.pcClient.history.collectAsState()

    val mediaPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasMediaPermission = granted
    }

    val startupPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        results[mediaPermission]?.let { hasMediaPermission = it }
    }

    LaunchedEffect(Unit) {
        val needed = buildList {
            if (!hasMediaPermission) add(mediaPermission)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (needed.isNotEmpty()) {
            startupPermLauncher.launch(needed.toTypedArray())
        }
    }

    LaunchedEffect(shareNotice) {
        if (shareNotice != null) {
            scope.launch {
                snackbarHostState.showSnackbar(shareNotice)
                onConsumeShareNotice()
            }
        }
    }

    if (showPairingScreen) {
        PairingScreen(
            pcClient = app.pcClient,
            onPairedSuccess = {
                isPaired = app.authStore.isPaired()
                showPairingScreen = false
                app.syncForegroundServiceState()
            },
            onBack = { showPairingScreen = false },
        )
        return
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.Default.PhotoLibrary, contentDescription = null) },
                    label = { Text("写真スワイプ") },
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.Default.TouchApp, contentDescription = null) },
                    label = { Text("リモコン") },
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { Icon(Icons.Default.SwapVert, contentDescription = null) },
                    label = { Text("接続・URL") },
                )
                NavigationBarItem(
                    selected = selectedTab == 3,
                    onClick = { selectedTab = 3 },
                    icon = { Icon(Icons.Default.Settings, contentDescription = null) },
                    label = { Text("設定") },
                )
            }
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            when (selectedTab) {
                0 -> GallerySwipeScreen(
                    hasMediaPermission = hasMediaPermission,
                    isPaired = isPaired,
                    connectionState = connectionState,
                    mediaRepository = app.mediaRepository,
                    pcClient = app.pcClient,
                    onRequestMediaPermission = { mediaPermLauncher.launch(mediaPermission) },
                    onOpenPairing = { showPairingScreen = true },
                )
                1 -> RemoteControlScreen(
                    isPaired = isPaired,
                    connectionState = connectionState,
                    clipboardHelper = app.clipboardHelper,
                    pcClient = app.pcClient,
                    pcScreenViewerClient = app.pcScreenViewerClient,
                    onOpenPairing = { showPairingScreen = true },
                )
                2 -> SendReceiveScreen(
                    isPaired = isPaired,
                    connectionState = connectionState,
                    networkSnapshot = networkSnapshot,
                    meteredSyncMode = meteredSyncMode,
                    history = history,
                    pcClient = app.pcClient,
                    onOpenPairing = { showPairingScreen = true },
                )
                else -> SettingsScreen(
                    authStore = app.authStore,
                    pcClient = app.pcClient,
                    deviceFingerprint = app.tlsIdentity.fingerprint,
                    isPaired = isPaired,
                    onServiceToggle = { app.syncForegroundServiceState() },
                    onMeteredSyncModeChanged = { meteredSyncMode = it },
                    onOpenPairing = { showPairingScreen = true },
                    onPairingCleared = { isPaired = false },
                )
            }
        }
    }
}
