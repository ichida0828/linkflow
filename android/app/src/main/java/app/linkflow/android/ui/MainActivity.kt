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
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import app.linkflow.android.data.AppUpdater
import app.linkflow.android.data.ClipboardHelper
import app.linkflow.android.data.TransferActivity
import app.linkflow.android.data.TrialReminder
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
                // 色を指定していない文字が、暗い配色で黒くならないようにする
                CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onBackground) {
                    LinkFlowMainScreen(
                        app = app,
                        shareNotice = incomingShareNotice.value,
                        onConsumeShareNotice = { incomingShareNotice.value = null },
                    )
                }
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
        // 先に「見えている」にして、裏の操作から戻る瞬間に PC の通知が戻らないようにする
        app.presentationController.setAppVisible(true)
        // 戻ってきたら重ねたボタンを消し、ポインターが出ていれば止めて画面側の操作に戻す
        app.presentationController.stopBackground()
        app.updater.checkIfDue()
    }

    override fun onStop() {
        super.onStop()
        // 発表の画面を開いたまま裏に回ったときは、別のアプリの上に操作ボタンを重ねる。
        // それ以外（別の画面・設定 OFF・未許可・サービス OFF・画面回転）は今までどおりセンサーを解除してポインターを止める
        val startedBackground = !isChangingConfigurations && app.startPresentationBackground()
        if (!startedBackground) app.presentationController.forceStop()
        app.presentationController.setAppVisible(false)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        if (!app.authStore.isPaired() || !app.authStore.canSyncClipboard(BuildConfig.STORE_EDITION)) return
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

        val receivedUris = buildList<Uri> {
            if (action == Intent.ACTION_SEND) {
                IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let { add(it) }
            } else {
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                    ?.let { addAll(it) }
            }
        }
        val sharedUris = receivedUris.filter { isShareableUri(this, it) }
        val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()

        if (!app.authStore.isPaired()) {
            incomingShareNotice.value = "PC と未ペアリングのため共有送信できません。先にペアリングしてください。"
            return
        }

        if (receivedUris.isNotEmpty() && sharedUris.isEmpty()) {
            incomingShareNotice.value = "このファイルは送れません。「送る」画面から選んでください。"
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

private enum class NoticeAction { OPEN_CLOUD, OPEN_UPDATE, OPEN_TRIAL }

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
    // 使い方ガイドの段（空なら出していない）。初めて開いたときに始め、途中で閉じたら続きから出す
    var guideStepName by rememberSaveable {
        val saved = GuideStep.fromName(app.authStore.guideStep)
        // もう使っている人には、ペアリングを解除したあとも自動では出さない
        if (saved == null && app.authStore.isPaired()) app.authStore.onboardingShown = true
        mutableStateOf(initialGuideStep(app.authStore.isPaired(), app.authStore.onboardingShown, saved)?.name.orEmpty())
    }
    val guideStep = GuideStep.fromName(guideStepName)
    // ガイドの中で許可を聞いたら、終えた直後にもう一度まとめて聞かない
    var guideAskedPermissions by rememberSaveable { mutableStateOf(false) }
    val setGuideStep: (GuideStep) -> Unit = { next ->
        guideStepName = next.name
        app.authStore.guideStep = next.name
        if (next.isOverlay) guideAskedPermissions = true
    }
    // 終えた・やめた：次からは自動で出さない
    val finishGuide: () -> Unit = {
        guideStepName = ""
        app.authStore.guideStep = null
        app.authStore.onboardingShown = true
    }
    // 公開版は、クリップボードと最近の写真を自動で送る前に、説明して同意を聞く（ペアリングの直後に 1 回）
    var needsSyncConsent by remember {
        mutableStateOf(BuildConfig.STORE_EDITION && !app.authStore.syncConsentAnswered)
    }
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

    var mediaPermissionDenied by rememberSaveable { mutableStateOf(false) }
    val mediaPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasMediaPermission = granted
        mediaPermissionDenied = !granted
    }

    val startupPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        results[mediaPermission]?.let { hasMediaPermission = it }
    }

    // ペアリングが済んでから権限を要求する（はじめての画面でいきなり聞かない）。
    // 使い方ガイドの間は、写真は写真の段、通知は最後の画面で聞く
    LaunchedEffect(isPaired, guideStep == null, needsSyncConsent) {
        if (!isPaired || needsSyncConsent || guideStep != null || guideAskedPermissions) return@LaunchedEffect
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

    // 外出先の資格がないとき、押せるお知らせを出す
    val cloudRequired = shouldShowCloudRequiredNotice(connectionState.lastError)
    LaunchedEffect(cloudRequired) {
        if (cloudRequired) {
            noticeSeq++
            notice = ActiveNotice(
                id = noticeSeq,
                text = cloudRequirementText(BuildConfig.BILLING_ENABLED),
                tone = NoticeTone.WARNING,
                subText = "同一 Wi-Fi・テザリングは使えます",
                action = NoticeAction.OPEN_CLOUD,
            )
        } else if (notice?.action == NoticeAction.OPEN_CLOUD) {
            notice = null
        }
    }

    // 新しい版のお知らせ。発表中・ファイルの送受信中は出さず、終わってから出す
    val updateState by app.updater.state.collectAsState()
    val presentationOpen by app.presentationController.screenOpen.collectAsState()
    val transferCount by TransferActivity.count.collectAsState()
    val updateVersion = updateState.version.takeIf {
        updateState.phase == AppUpdater.Phase.AVAILABLE && !presentationOpen && transferCount == 0
    }
    LaunchedEffect(updateVersion) {
        if (updateVersion == null) {
            if (notice?.action == NoticeAction.OPEN_UPDATE) notice = null
        } else if (notice == null && app.updater.shouldNotify(updateVersion)) {
            noticeSeq++
            notice = ActiveNotice(
                id = noticeSeq,
                text = "LinkFlow $updateVersion が出ています",
                tone = NoticeTone.WARNING,
                subText = "押すと、更新の画面を開きます",
                action = NoticeAction.OPEN_UPDATE,
            )
        }
    }

    // 無料期間がもうすぐ終わるお知らせ（通知を出せないスマホだけ）。ほかのお知らせがあれば、消えてから出す
    val billingState by app.billing.state.collectAsState()
    LaunchedEffect(billingState.trialReminder, notice == null) {
        val text = billingState.trialReminder
        if (text != null && notice == null) {
            noticeSeq++
            notice = ActiveNotice(
                id = noticeSeq,
                text = TrialReminder.TITLE,
                tone = NoticeTone.WARNING,
                subText = text,
                action = NoticeAction.OPEN_TRIAL,
            )
        }
    }

    // スワイプで止まったページ番号を保存する（ナビはペイジャーの現在位置に追従する）
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }.collect { page = it }
    }

    // ガイドの段に合わせて、下に出す本物のページを切り替える
    LaunchedEffect(guideStep) {
        when (guideStep) {
            GuideStep.PHOTO -> pagerState.scrollToPage(MainPage.SEND.ordinal)
            GuideStep.PAD, GuideStep.MIRROR, GuideStep.PRESENT -> pagerState.scrollToPage(MainPage.CONTROL.ordinal)
            else -> Unit
        }
    }

    if (guideStep == GuideStep.WELCOME) {
        GuideWelcomeScreen(
            onStart = { setGuideStep(GuideStep.CONNECT) },
            onSkipGuide = finishGuide,
        )
        return
    }

    if (guideStep == GuideStep.DONE) {
        val needsNotificationPermission = remember {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
        }
        val leaveGuide: () -> Unit = {
            finishGuide()
            scope.launch { pagerState.scrollToPage(MainPage.SEND.ordinal) }
        }
        val notificationPermLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { leaveGuide() }
        GuideDoneScreen(
            askNotification = needsNotificationPermission,
            onAllowNotification = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    leaveGuide()
                }
            },
            onFinish = leaveGuide,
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
                if (guideStep == GuideStep.CONNECT) setGuideStep(GuideStep.PHOTO)
            },
            onBack = if (isPaired) ({ showPairingScreen = false }) else null,
            onQuitGuide = if (guideStep == GuideStep.CONNECT) finishGuide else null,
        )
        return
    }

    if (needsSyncConsent) {
        SyncConsentScreen(
            onAnswer = { agreed ->
                app.authStore.answerSyncConsent(agreed)
                needsSyncConsent = false
            },
        )
        return
    }

    if (showConnection && guideStep == null) {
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
    // 本物の画面の上に案内を重ねる段。明るくする場所は、段ごとに画面から受け取る
    val overlayStep = guideStep?.takeIf { it.isOverlay }
    val guideTarget = remember(overlayStep) { overlayStep?.let { GuideTarget() } }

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
                userScrollEnabled = overlayStep == null && pageSwipeEnabled(isPointerBusy, isPhotoDragging),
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
                        // ガイド中の失敗は、下の案内が理由と送り直しを出す
                        onNotice = if (overlayStep == null) postNotice else ({ _, _ -> }),
                        onDraggingChange = { isPhotoDragging = it },
                        guideTarget = guideTarget.takeIf { overlayStep == GuideStep.PHOTO },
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
                        guideTab = when (overlayStep) {
                            GuideStep.PAD -> 0
                            GuideStep.MIRROR -> 1
                            GuideStep.PRESENT -> 2
                            else -> null
                        },
                        guideTarget = guideTarget,
                    )
                    MainPage.SETTINGS -> SettingsScreen(
                        authStore = app.authStore,
                        pcClient = app.pcClient,
                        billing = app.billing,
                        updater = app.updater,
                        deviceFingerprint = app.tlsIdentity.fingerprint,
                        isPaired = isPaired,
                        history = history,
                        onServiceToggle = { app.syncForegroundServiceState() },
                        onOpenPairing = { showPairingScreen = true },
                        onPairingCleared = { isPaired = false },
                        onOpenOnboarding = {
                            mediaPermissionDenied = false
                            setGuideStep(
                                guideStepFromSettings(
                                    isPaired = isPaired,
                                    finished = app.authStore.onboardingShown,
                                    saved = GuideStep.fromName(app.authStore.guideStep),
                                ),
                            )
                        },
                        resetSignal = settingsResetSignal,
                        externalSub = settingsExternalSub,
                        onExternalSubConsumed = { settingsExternalSub = null },
                    )
                }
            }

            // 下のお知らせ（チップの上）
            notice?.takeIf { overlayStep == null }?.let { n ->
                BottomNotice(
                    text = if (n.tone == NoticeTone.ERROR) "⚠ ${n.text}" else n.text,
                    icon = when (n.tone) {
                        NoticeTone.ERROR -> Icons.Outlined.ErrorOutline
                        NoticeTone.WARNING ->
                            if (n.action == NoticeAction.OPEN_UPDATE) Icons.Outlined.SystemUpdate else Icons.Outlined.Cloud
                        NoticeTone.SUCCESS -> Icons.Outlined.CheckCircle
                    },
                    tone = n.tone,
                    subText = n.subText,
                    onClick = n.action?.let { action ->
                        {
                            if (action == NoticeAction.OPEN_TRIAL) app.billing.onTrialReminderSeen()
                            notice = null
                            settingsExternalSub = when (action) {
                                NoticeAction.OPEN_CLOUD, NoticeAction.OPEN_TRIAL -> cloudSettingsSub(BuildConfig.BILLING_ENABLED)
                                NoticeAction.OPEN_UPDATE -> SettingsSub.APP
                            }.name
                            scope.launch { pagerState.animateScrollToPage(MainPage.SETTINGS.ordinal) }
                        }
                    },
                    onDismiss = {
                        if (n.action == NoticeAction.OPEN_TRIAL) app.billing.onTrialReminderSeen()
                        if (n.action == NoticeAction.OPEN_UPDATE) updateState.version?.let(app.updater::dismissNotice)
                        notice = null
                    },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        }
    }

    if (overlayStep != null && guideTarget != null) {
        GuideLayer(
            app = app,
            step = overlayStep,
            target = guideTarget,
            connected = routeKind.isConnected(),
            cloudRequired = cloudRequired,
            hasMediaPermission = hasMediaPermission,
            permissionDenied = mediaPermissionDenied,
            touching = isPointerBusy || isPhotoDragging,
            onRequestPermission = { mediaPermLauncher.launch(mediaPermission) },
            onStep = setGuideStep,
            onQuit = finishGuide,
            onLater = {
                // 段の記録は残す。次に開いたときか、設定の「ガイド」から続けられる
                guideStepName = ""
            },
            onOpenCloud = {
                guideStepName = ""
                settingsExternalSub = cloudSettingsSub(BuildConfig.BILLING_ENABLED).name
                scope.launch { pagerState.scrollToPage(MainPage.SETTINGS.ordinal) }
            },
        )
    }
}

/** つながっていないと判断するまで待つ時間。つなぎ直しの一瞬では案内を変えない */
private const val GUIDE_DISCONNECT_WAIT_MS = 4_000L

/** 「PC に届きました」を見せてから次の段へ移るまでの時間 */
private const val GUIDE_SENT_WAIT_MS = 1_800L

/** 本物の画面に重ねる案内。接続や写真の送信の様子を見て、出す案内と次へ進むときを決める */
@Composable
private fun GuideLayer(
    app: LinkFlowApp,
    step: GuideStep,
    target: GuideTarget,
    connected: Boolean,
    cloudRequired: Boolean,
    hasMediaPermission: Boolean,
    permissionDenied: Boolean,
    touching: Boolean,
    onRequestPermission: () -> Unit,
    onStep: (GuideStep) -> Unit,
    onQuit: () -> Unit,
    onLater: () -> Unit,
    onOpenCloud: () -> Unit,
) {
    var disconnected by remember { mutableStateOf(false) }
    LaunchedEffect(connected) {
        if (!connected) delay(GUIDE_DISCONNECT_WAIT_MS)
        disconnected = !connected
    }

    var photo by remember { mutableStateOf(GuidePhotoProgress.start(app.photoSendTracker.statuses.value)) }
    LaunchedEffect(Unit) {
        app.photoSendTracker.statuses.collect { photo = photo.update(it) }
    }
    val sent = step == GuideStep.PHOTO && photo.result == GuidePhotoProgress.Result.SENT
    LaunchedEffect(sent) {
        if (sent) {
            delay(GUIDE_SENT_WAIT_MS)
            onStep(GuideStep.PAD)
        }
    }

    // 一度触ったら見本は消す。写真は、離しても送れていなければもう一度見せる
    var touched by remember(step) { mutableStateOf(false) }
    LaunchedEffect(step, touching) {
        if (touching) touched = true
    }
    val showHint = when (step) {
        GuideStep.PHOTO -> !touching && photo.result == GuidePhotoProgress.Result.WAITING
        else -> !touching && !touched
    }

    GuideOverlay(
        step = step,
        panel = guidePanelFor(
            step = step,
            disconnected = disconnected,
            cloudRequired = cloudRequired && !connected,
            hasMediaPermission = hasMediaPermission,
            permissionDenied = permissionDenied,
            photoCount = target.photoCount,
            photoResult = photo.result,
        ),
        target = target,
        failureText = guidePhotoFailureText(photo.error),
        showHint = showHint,
        actions = GuideActions(
            onQuit = onQuit,
            onNext = { onStep(step.next()) },
            onRequestPermission = onRequestPermission,
            onResend = { photo.failedKey?.let { target.resend?.invoke(it) } },
            onReconnect = { app.pcClient.reconnectNow() },
            onOpenCloud = onOpenCloud,
            onLater = onLater,
        ),
    )
}
