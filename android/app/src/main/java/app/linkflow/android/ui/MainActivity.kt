package app.linkflow.android.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import app.linkflow.android.LinkFlowApp
import app.linkflow.android.data.ClipboardHelper
import app.linkflow.android.ui.theme.LinkFlowTheme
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
            LinkFlowTheme {
                LinkFlowMainScreen(
                    app = app,
                    shareNotice = incomingShareNotice.value,
                    onConsumeShareNotice = { incomingShareNotice.value = null },
                )
            }
        }
    }

    /**
     * 発表モードの画面を開いている間だけ、本体ボタン（音量・シャッターなど）を発表の操作として横取りする。
     * それ以外のときは処理しない（super に渡して今までどおり音量などが効く）。
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (app.presentationController.handleKeyEvent(event.keyCode, event.action, event.repeatCount)) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onStart() {
        super.onStart()
        // 戻ってきたら重ねたボタンを消し、ポインターが出ていれば止めて画面側の操作に戻す
        app.presentationController.stopBackground()
    }

    override fun onStop() {
        super.onStop()
        // 発表の画面を開いたまま裏に回ったときは、別のアプリの上に操作ボタンを重ねる。
        // それ以外（別の画面・設定 OFF・未許可・サービス OFF・画面回転）は今までどおりセンサーを解除してポインターを止める
        val startedBackground = !isChangingConfigurations && app.startPresentationBackground()
        if (!startedBackground) app.presentationController.forceStop()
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
            val intentType = intent.type
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                val summary = uploadUrisToPc(applicationContext, app.pcClient, sharedUris, intentType)
                incomingShareNotice.value = if (summary.okCount == summary.total) {
                    "${summary.okCount} 件のファイルを PC へ送信しました"
                } else {
                    "共有送信結果: 成功 ${summary.okCount}/${summary.total} 件（${summary.lastError ?: "エラー"}）"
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
                // URL ではない文字は PC のクリップボードへ送る
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                    val result = app.clipboardHelper.sendTextToPc(app.pcClient, sharedText, alsoCopyToPhone = false)
                    incomingShareNotice.value = when (result) {
                        is ClipboardHelper.SyncResult.SentText -> "PC のクリップボードへ送りました"
                        ClipboardHelper.SyncResult.Empty -> "送れる文字がありません（大きすぎます）"
                        is ClipboardHelper.SyncResult.Failed -> "PC へ送れませんでした: ${result.reason}"
                        else -> "PC へ送れませんでした"
                    }
                }
            }
        }
    }
}

private const val PAGE_PHOTOS = 0
private const val PAGE_REMOTE = 1
private const val PAGE_SETTINGS = 2

@OptIn(ExperimentalFoundationApi::class)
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
    var showPairingScreen by remember { mutableStateOf(false) }
    // 初回の使い方ガイド。ペアリング済みで未設定なら（既存利用者のアップデート）出さずに表示済みにする
    var showOnboarding by remember {
        mutableStateOf(
            if (app.authStore.onboardingShown) {
                false
            } else if (app.authStore.isPaired()) {
                app.authStore.onboardingShown = true
                false
            } else {
                true
            },
        )
    }

    // ペアリング画面を開いて戻っても同じページ・シート状態に戻れるよう、早期 return より前で保持する
    var page by rememberSaveable { mutableIntStateOf(PAGE_PHOTOS) }
    val pagerState = rememberPagerState(initialPage = page) { 3 }
    var sheetExpanded by rememberSaveable { mutableStateOf(false) }
    var settingsResetSignal by remember { mutableIntStateOf(0) }
    // タッチパッド・ミラー操作中、写真の長押しドラッグ中は左右スワイプでのページ移動を止める
    var isPointerBusy by remember { mutableStateOf(false) }
    var isPhotoDragging by remember { mutableStateOf(false) }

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

    // ガイドを閉じた後に権限を要求する
    LaunchedEffect(showOnboarding) {
        if (showOnboarding) return@LaunchedEffect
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

    // スワイプで止まったページ番号を保存する（ナビはペイジャーの現在位置に追従する）
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }.collect { page = it }
    }

    if (showOnboarding) {
        OnboardingScreen(
            isPaired = isPaired,
            onClose = {
                app.authStore.onboardingShown = true
                showOnboarding = false
            },
            onOpenPairing = {
                app.authStore.onboardingShown = true
                showOnboarding = false
                showPairingScreen = true
            },
        )
        return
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

    val navItems = listOf(
        "写真" to Icons.Outlined.PhotoLibrary,
        "リモコン" to Icons.Outlined.TouchApp,
        "設定" to Icons.Outlined.Settings,
    )
    val extra = LinkFlowTheme.extra

    Scaffold(
        modifier = Modifier.imePadding(),
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            // 標準の NavigationBar は高さ 80dp 固定のため、実機確認の要望に合わせて細い自前のバーにする
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surface)
                    .navigationBarsPadding()
                    .height(52.dp)
                    .selectableGroup(),
            ) {
                navItems.forEachIndexed { index, (label, icon) ->
                    val selected = pagerState.currentPage == index
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .selectable(
                                selected = selected,
                                role = Role.Tab,
                                onClick = {
                                    if (index == PAGE_SETTINGS) {
                                        settingsResetSignal++
                                    }
                                    scope.launch { pagerState.animateScrollToPage(index) }
                                },
                            )
                            .semantics { contentDescription = label },
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(width = 60.dp, height = 32.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(if (selected) extra.priSoft else Color.Transparent),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                icon,
                                contentDescription = null,
                                tint = if (selected) extra.priText else extra.mute,
                            )
                        }
                    }
                }
            }
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            HorizontalPager(
                state = pagerState,
                userScrollEnabled = !isPointerBusy && !isPhotoDragging && !sheetExpanded,
                modifier = Modifier.fillMaxSize(),
            ) { index ->
                when (index) {
                    PAGE_PHOTOS -> GallerySwipeScreen(
                        hasMediaPermission = hasMediaPermission,
                        isPaired = isPaired,
                        mediaRepository = app.mediaRepository,
                        pcClient = app.pcClient,
                        onRequestMediaPermission = { mediaPermLauncher.launch(mediaPermission) },
                        onOpenPairing = { showPairingScreen = true },
                        onDraggingChange = { isPhotoDragging = it },
                        backEnabled = !sheetExpanded,
                    )
                    PAGE_REMOTE -> RemoteControlScreen(
                        isPaired = isPaired,
                        pcClient = app.pcClient,
                        pcScreenViewerClient = app.pcScreenViewerClient,
                        authStore = app.authStore,
                        presentationController = app.presentationController,
                        onOpenPairing = { showPairingScreen = true },
                        onPointerBusyChange = { isPointerBusy = it },
                    )
                    else -> SettingsScreen(
                        authStore = app.authStore,
                        pcClient = app.pcClient,
                        billing = app.billing,
                        deviceFingerprint = app.tlsIdentity.fingerprint,
                        isPaired = isPaired,
                        history = history,
                        onServiceToggle = { app.syncForegroundServiceState() },
                        onOpenPairing = { showPairingScreen = true },
                        onPairingCleared = { isPaired = false },
                        onOpenOnboarding = { showOnboarding = true },
                        backEnabled = !sheetExpanded,
                        resetSignal = settingsResetSignal,
                    )
                }
            }

            QuickSheet(
                expanded = sheetExpanded,
                onExpandedChange = { sheetExpanded = it },
                isPaired = isPaired,
                connectionState = connectionState,
                networkSnapshot = networkSnapshot,
                pcClient = app.pcClient,
                onOpenPairing = { showPairingScreen = true },
            )
        }
    }
}
