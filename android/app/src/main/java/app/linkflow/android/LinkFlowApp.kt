package app.linkflow.android

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import androidx.core.content.ContextCompat
import app.linkflow.android.data.AppUpdater
import app.linkflow.android.data.AuthStore
import app.linkflow.android.data.BatteryMonitor
import app.linkflow.android.data.ClipboardHelper
import app.linkflow.android.billing.createSubscriptionBilling
import app.linkflow.android.data.ClipboardLoopGuard
import app.linkflow.android.data.Entitlement
import app.linkflow.android.data.FileReceiver
import app.linkflow.android.data.FindPhoneRinger
import app.linkflow.android.data.LocalHttpServer
import app.linkflow.android.data.MediaRepository
import app.linkflow.android.data.NetworkMonitor
import app.linkflow.android.data.PcClient
import app.linkflow.android.data.LaserPointerTracker
import app.linkflow.android.data.PcScreenViewerClient
import app.linkflow.android.data.WebRtcP2pHost
import app.linkflow.android.data.PresentationController
import app.linkflow.android.data.PresentationSettings
import app.linkflow.android.data.PhotoSendTracker
import app.linkflow.android.data.PowerProfile
import app.linkflow.android.data.Protocol
import app.linkflow.android.data.ReceiveLog
import app.linkflow.android.data.SubscriptionBilling
import app.linkflow.android.data.TlsHelper
import app.linkflow.android.data.TransferActivity
import app.linkflow.android.service.LinkFlowNotificationListener
import app.linkflow.android.service.LinkFlowService
import app.linkflow.android.ui.DocumentScannerActivity
import app.linkflow.android.ui.PresentationOverlay
import app.linkflow.android.update.createAppUpdater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * アプリ全体の共有コンポーネントを保持する Application クラス。
 */
class LinkFlowApp : Application() {

    lateinit var authStore: AuthStore
        private set
    lateinit var networkMonitor: NetworkMonitor
        private set
    lateinit var mediaRepository: MediaRepository
        private set
    lateinit var fileReceiver: FileReceiver
        private set

    /** 「受け取る」画面に出す、PC から届いたファイル・文字の控え */
    val receiveLog = ReceiveLog()

    /** 「送る」画面の写真ごとの送信の状態。画面を離れても送信が続くよう、アプリ全体で持つ */
    val photoSendTracker = PhotoSendTracker(CoroutineScope(SupervisorJob() + Dispatchers.Default))
    lateinit var clipboardHelper: ClipboardHelper
        private set
    lateinit var batteryMonitor: BatteryMonitor
        private set
    lateinit var findPhoneRinger: FindPhoneRinger
        private set
    lateinit var pcClient: PcClient
        private set
    lateinit var pcScreenViewerClient: PcScreenViewerClient
        private set

    /** 外出先の通信の定期購入。play 版は Play Billing、git 版は何もしない実装 */
    lateinit var billing: SubscriptionBilling
        private set
    lateinit var presentationController: PresentationController
        private set

    /** アプリの更新。git 版は GitHub のリリースから、play 版は何もしない実装（Google Play が更新する） */
    lateinit var updater: AppUpdater
        private set

    @Volatile
    var localHttpPort: Int = 0

    private val ready = CountDownLatch(1)

    /** 各部品の準備（onCreate）が終わるまで待つ。main スレッドからは呼ばない */
    fun awaitReady(timeoutMs: Long): Boolean = ready.await(timeoutMs, TimeUnit.MILLISECONDS)

    val tlsIdentity: TlsHelper.DeviceTlsIdentity by lazy {
        TlsHelper.loadOrCreateIdentity(this)
    }

    override fun onCreate() {
        super.onCreate()
        authStore = AuthStore(this)
        networkMonitor = NetworkMonitor(this)
        mediaRepository = MediaRepository(this)
        fileReceiver = FileReceiver(this, promptApkInstall = !BuildConfig.STORE_EDITION) { name, location, mimeType, kind ->
            receiveLog.addFile(name, location, mimeType, kind)
        }
        // 最後に PC と同期した内容のハッシュ（中身ではない）を保存し、
        // アプリが終了されてから開き直しても同じ内容を何度も送らないようにする
        val clipboardPrefs = getSharedPreferences(CLIPBOARD_PREFS_NAME, MODE_PRIVATE)
        clipboardHelper = ClipboardHelper(
            this,
            ClipboardLoopGuard(
                initialSentHash = clipboardPrefs.getString(KEY_LAST_SENT_CLIPBOARD_HASH, null),
                onSentHashChanged = { hash ->
                    clipboardPrefs.edit().putString(KEY_LAST_SENT_CLIPBOARD_HASH, hash).apply()
                },
            ),
        )
        batteryMonitor = BatteryMonitor(this)
        findPhoneRinger = FindPhoneRinger(this)
        pcClient = PcClient(
            authStore = authStore,
            networkMonitor = networkMonitor,
            tlsIdentityProvider = { tlsIdentity },
            onOpenUrlFromPc = { url -> openUrlOnDevice(url) },
            onClipboardTextFromPc = { text, hash, _ ->
                if (authStore.canSyncClipboard(BuildConfig.STORE_EDITION)) {
                    clipboardHelper.applyRemoteText(text, hash)
                    receiveLog.setClip(text, hash)
                }
            },
            onNotificationReplyFromPc = { key, text ->
                handleNotificationReply(key, text)
            },
            onFindPhoneFromPc = { action ->
                handleFindPhoneAction(action)
            },
            onCameraScanRequestFromPc = { request ->
                handleCameraScanRequest(request)
            },
            batteryStatusProvider = { batteryMonitor.status.value },
            localServerPortProvider = { localHttpPort },
            powerProfileProvider = { currentPowerProfile() },
            entitlementHeaderProvider = {
                Entitlement.headerValue(authStore, packageName, BuildConfig.BILLING_ENABLED)
            },
            // PC を切り替えたら、前の PC の画面ミラーを止める
            onActivePcChanged = { pcScreenViewerClient.disconnect() },
            // 外出先の WebRTC P2P（中継でつながったあとに直接つなぐ）。Git 版・Play 版どちらでも使う
            p2pHostFactory = { events -> WebRtcP2pHost(this, events) },
        )
        billing = createSubscriptionBilling(this, authStore) { pcClient.onEntitlementChanged() }
        // play 版: 起動時に購入状態を取り直す（購入の復元・期限切れの反映）。git 版は何もしない
        billing.refresh()
        pcScreenViewerClient = PcScreenViewerClient(
            authStore = authStore,
            pcClient = pcClient,
        )
        val presentationSettings = PresentationSettings(this)
        presentationController = PresentationController(
            pcClient = pcClient,
            settings = presentationSettings,
            isPaired = { authStore.isPaired() },
            tracker = LaserPointerTracker(this) { dx, dy ->
                pcClient.sendRemoteInputAsync(Protocol.RemoteInputCommand.LaserMove(dx, dy))
            },
            backgroundUi = PresentationOverlay(
                context = this,
                settings = presentationSettings,
                onPointer = { pressed -> presentationController.setOverlayPointerPressed(pressed) },
                onSlide = { next -> presentationController.sendOverlaySlide(next) },
            ),
            // 「次へ」の 2 回押し待ちの確定は main Looper で行う
            scheduler = { delayMs, task ->
                val handler = android.os.Handler(android.os.Looper.getMainLooper())
                handler.postDelayed(task, delayMs)
                ({ handler.removeCallbacks(task) })
            },
            clock = { android.os.SystemClock.uptimeMillis() },
            onQuietChange = { pcClient.setPresentationQuiet(it) },
        )
        updater = createAppUpdater(this) {
            !presentationController.screenOpen.value &&
                !presentationController.backgroundActive.value &&
                !TransferActivity.isBusy
        }
        ready.countDown()
    }

    /**
     * 発表の画面を開いたままアプリが裏に回ったとき、別のアプリの上に操作ボタンを重ねる。始められたら true。
     * 裏でセンサーを使い続けるには常駐サービス（フォアグラウンド）が要るため、
     * 「常駐サービス」設定が OFF のときは始めない（OFF の設定を勝手に上書きしない）。
     */
    fun startPresentationBackground(): Boolean {
        if (!authStore.serviceEnabled) return false
        if (!presentationController.startBackground()) return false
        syncForegroundServiceState()
        return true
    }

    fun currentPowerProfile(): PowerProfile {
        val pm = getSystemService(PowerManager::class.java)
        return PowerProfile(
            isInteractive = pm?.isInteractive ?: true,
            isPowerSaveMode = pm?.isPowerSaveMode ?: false,
        )
    }

    fun openUrlOnDevice(url: String) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching {
            startActivity(intent)
        }
    }

    fun handleNotificationReply(key: String, text: String): LocalHttpServer.NotificationReplyOutcome {
        val listener = LinkFlowNotificationListener.instance
            ?: return LocalHttpServer.NotificationReplyOutcome.NOT_FOUND
        return listener.replyToNotification(key, text)
    }

    fun handleFindPhoneAction(action: String): Boolean = when (action) {
        Protocol.FIND_PHONE_START -> findPhoneRinger.startRinging()
        Protocol.FIND_PHONE_STOP -> findPhoneRinger.stopRinging()
        else -> findPhoneRinger.isActive()
    }

    fun handleCameraScanRequest(request: Protocol.CameraScanRequest) {
        pcClient.recordIncomingHistory(
            kindLabel = "書類スキャン",
            title = "撮影リクエスト受信 (${request.mode})",
            detail = "requestId: ${request.requestId.take(12)}",
        )
        LinkFlowService.showCameraScanNotification(this, request)
        DocumentScannerActivity.launch(
            context = this,
            requestId = request.requestId,
            initialMode = request.mode,
        )
    }

    fun syncForegroundServiceState() {
        val serviceIntent = Intent(this, LinkFlowService::class.java)
        if (authStore.serviceEnabled) {
            runCatching {
                ContextCompat.startForegroundService(this, serviceIntent)
            }
        } else {
            stopService(serviceIntent)
        }
    }

    private companion object {
        const val CLIPBOARD_PREFS_NAME = "linkflow_clipboard"
        const val KEY_LAST_SENT_CLIPBOARD_HASH = "last_sent_hash"
    }
}
