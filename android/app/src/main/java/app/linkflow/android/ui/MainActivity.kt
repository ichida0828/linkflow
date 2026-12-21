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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import app.linkflow.android.BuildConfig
import app.linkflow.android.LinkFlowApp
import app.linkflow.android.data.ClipboardHelper
import app.linkflow.android.ui.theme.LinkFlowTheme
import kotlinx.coroutines.delay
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

/** 画面の下に出すお知らせ（1 つだけ）。成功は数秒で自動的に消える */
private data class ActiveNotice(
    val id: Long,
    val text: String,
    val tone: NoticeTone,
    val subText: String? = null,
    val action: NoticeAction? = null,
)

private enum class NoticeAction { OPEN_CLOUD }

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LinkFlowMainScreen(
    app: LinkFlowApp,
    shareNotice: String?,
    onConsumeShareNotice: () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current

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
    // 使い方ガイドは設定の「ガイド」から開いたときだけ出す（起動時に自動では出さない）
    var showGuide by remember { mutableStateOf(false) }
    var showConnection by rememberSaveable { mutableStateOf(false) }

    // ペアリング画面を開いて戻っても同じページに戻れるよう、早期 return より前で保持する
    var page by rememberSaveable { mutableIntStateOf(MainPage.SEND.ordinal) }
    val pagerState = rememberPagerState(initialPage = page) { MainPage.entries.size }
    var settingsResetSignal by remember { mutableIntStateOf(0) }
    var settingsExternalSub by remember { mutableStateOf<String?>(null) }
    // タッチパッド・ミラー操作中、写真の長押しドラッグ中は左右スワイプでのページ移動を止める
    var isPointerBusy by remember { mutableStateOf(false) }
    var isPhotoDragging by remember { mutableStateOf(false) }

    val connectionState by app.pcClient.connectionState.collectAsState()
    val networkSnapshot by app.networkMonitor.snapshot.collectAsState()
    val history by app.pcClient.history.collectAsState()
    val scope = rememberCoroutineScope()

    // お知らせ（失敗・完了・外出先の案内）
    var notice by remember { mutableStateOf<ActiveNotice?>(null) }
    var noticeSeq by remember { mutableStateOf(0L) }
    val postNotice: (String, NoticeTone) -> Unit = { text, tone ->
        noticeSeq++
        notice = ActiveNotice(noticeSeq, text, tone)
    }
    LaunchedEffect(notice?.id) {
        val n = notice ?: return@LaunchedEffect
        if (n.tone == NoticeTone.SUCCESS) {
            delay(4000)
            if (notice?.id == n.id) notice = null
        }
    }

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

    // ペアリングが済んでから権限を要求する（はじめての画面でいきなり聞かない）
    LaunchedEffect(isPaired) {
        if (!isPaired) return@LaunchedEffect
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

    // 共有で受けた結果のお知らせ
    LaunchedEffect(shareNotice) {
        if (shareNotice != null) {
            val failed = shareNotice.contains("失敗") || shareNotice.contains("できません") ||
                shareNotice.contains("送れませんでした")
            postNotice(shareNotice, if (failed) NoticeTone.ERROR else NoticeTone.SUCCESS)
            onConsumeShareNotice()
        }
    }

    // 外出先の資格がないとき（公開版）、クリックできるお知らせを出す
    val cloudRequired = shouldShowCloudRequiredNotice(BuildConfig.BILLING_ENABLED, connectionState.lastError)
    LaunchedEffect(cloudRequired) {
        if (cloudRequired) {
            noticeSeq++
            notice = ActiveNotice(
                id = noticeSeq,
                text = "外出先は定期購入が要ります",
                tone = NoticeTone.WARNING,
                subText = "同一 Wi-Fi・テザリングは使えます",
                action = NoticeAction.OPEN_CLOUD,
            )
        } else if (notice?.action == NoticeAction.OPEN_CLOUD) {
            notice = null
        }
    }

    // スワイプで止まったページ番号を保存する（ナビはペイジャーの現在位置に追従する）
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }.collect { page = it }
    }

    if (showGuide) {
        OnboardingScreen(
            isPaired = isPaired,
            onClose = { showGuide = false },
            onOpenPairing = {
                showGuide = false
                showPairingScreen = true
            },
        )
        return
    }

    // 未ペアリング：はじめて開いたときの「PC とつなぐ」。ペアリング済みで開いたときは戻れる
    if (!isPaired || showPairingScreen) {
        PairingScreen(
            pcClient = app.pcClient,
            onPairedSuccess = {
                isPaired = app.authStore.isPaired()
                showPairingScreen = false
                app.syncForegroundServiceState()
            },
            onBack = if (isPaired) ({ showPairingScreen = false }) else null,
        )
        return
    }

    if (showConnection) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
        ) { innerPadding ->
            Box(Modifier.fillMaxSize().padding(innerPadding)) {
                ConnectionScreen(
                    pcClient = app.pcClient,
                    isPaired = isPaired,
                    connectionState = connectionState,
                    networkSnapshot = networkSnapshot,
                    savedPcName = app.authStore.pcName,
                    onBack = { showConnection = false },
                    onOpenPairing = {
                        showConnection = false
                        showPairingScreen = true
                    },
                )
            }
        }
        return
    }

    val routeKind = routeKindOf(isPaired, connectionState.status, connectionState.transport)
    val currentPage = MainPage.fromIndex(pagerState.currentPage)

    Scaffold(
        modifier = Modifier.imePadding(),
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            Column(Modifier.navigationBarsPadding()) {
                ConnectionChipBar(
                    kind = routeKind,
                    peerName = connectionState.pcName?.takeIf { it.isNotBlank() } ?: app.authStore.pcName ?: "PC",
                    onOpenConnection = { showConnection = true },
                    onReconnect = { app.pcClient.reconnectNow() },
                )
                MainNavBar(
                    selected = currentPage,
                    onSelect = { target ->
                        if (target == MainPage.SETTINGS) settingsResetSignal++
                        scope.launch { pagerState.animateScrollToPage(target.ordinal) }
                    },
                )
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
                userScrollEnabled = pageSwipeEnabled(isPointerBusy, isPhotoDragging),
                modifier = Modifier.fillMaxSize(),
            ) { index ->
                when (MainPage.fromIndex(index)) {
                    MainPage.SEND -> SendScreen(
                        hasMediaPermission = hasMediaPermission,
                        isPaired = isPaired,
                        mediaRepository = app.mediaRepository,
                        pcClient = app.pcClient,
                        tracker = app.photoSendTracker,
                        onRequestMediaPermission = { mediaPermLauncher.launch(mediaPermission) },
                        onNotice = postNotice,
                        onDraggingChange = { isPhotoDragging = it },
                    )
                    MainPage.RECEIVE -> ReceiveScreen(
                        receiveLog = app.receiveLog,
                        clipboardHelper = app.clipboardHelper,
                        onNotice = postNotice,
                    )
                    MainPage.CONTROL -> RemoteControlScreen(
                        isPaired = isPaired,
                        pcClient = app.pcClient,
                        pcScreenViewerClient = app.pcScreenViewerClient,
                        authStore = app.authStore,
                        presentationController = app.presentationController,
                        onOpenPairing = { showPairingScreen = true },
                        onPointerBusyChange = { isPointerBusy = it },
                    )
                    MainPage.SETTINGS -> SettingsScreen(
                        authStore = app.authStore,
                        pcClient = app.pcClient,
                        billing = app.billing,
                        deviceFingerprint = app.tlsIdentity.fingerprint,
                        isPaired = isPaired,
                        history = history,
                        onServiceToggle = { app.syncForegroundServiceState() },
                        onOpenPairing = { showPairingScreen = true },
                        onPairingCleared = { isPaired = false },
                        onOpenOnboarding = { showGuide = true },
                        resetSignal = settingsResetSignal,
                        externalSub = settingsExternalSub,
                        onExternalSubConsumed = { settingsExternalSub = null },
                    )
                }
            }

            // 下のお知らせ（チップの上）
            notice?.let { n ->
                BottomNotice(
                    text = if (n.tone == NoticeTone.ERROR) "⚠ ${n.text}" else if (n.action != null) "☁ ${n.text}" else n.text,
                    icon = when (n.tone) {
                        NoticeTone.ERROR -> Icons.Outlined.ErrorOutline
                        NoticeTone.WARNING -> Icons.Outlined.Cloud
                        NoticeTone.SUCCESS -> Icons.Outlined.CheckCircle
                    },
                    tone = n.tone,
                    subText = n.subText,
                    onClick = if (n.action == NoticeAction.OPEN_CLOUD) {
                        {
                            notice = null
                            settingsExternalSub = SettingsSub.CLOUD_PLAY.name
                            scope.launch { pagerState.animateScrollToPage(MainPage.SETTINGS.ordinal) }
                        }
                    } else {
                        null
                    },
                    onDismiss = { notice = null },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        }
    }
}
