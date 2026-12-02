package app.linkflow.android

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.core.content.ContextCompat
import app.linkflow.android.data.AuthStore
import app.linkflow.android.data.BatteryMonitor
import app.linkflow.android.data.ClipboardHelper
import app.linkflow.android.data.FileReceiver
import app.linkflow.android.data.FindPhoneRinger
import app.linkflow.android.data.LocalHttpServer
import app.linkflow.android.data.MediaRepository
import app.linkflow.android.data.NetworkMonitor
import app.linkflow.android.data.PcClient
import app.linkflow.android.data.PcScreenViewerClient
import app.linkflow.android.data.Protocol
import app.linkflow.android.data.TlsHelper
import app.linkflow.android.service.LinkFlowAccessibilityService
import app.linkflow.android.service.LinkFlowNotificationListener
import app.linkflow.android.service.LinkFlowService
import app.linkflow.android.service.ScreenCaptureService
import app.linkflow.android.ui.DocumentScannerActivity
import app.linkflow.android.ui.ScreenMirrorConsentActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * アプリ全体の共有コンポーネントを保持する Application クラス。
 */
class LinkFlowApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    lateinit var authStore: AuthStore
        private set
    lateinit var networkMonitor: NetworkMonitor
        private set
    lateinit var mediaRepository: MediaRepository
        private set
    lateinit var fileReceiver: FileReceiver
        private set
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

    val tlsIdentity: TlsHelper.DeviceTlsIdentity by lazy {
        TlsHelper.loadOrCreateIdentity(this)
    }

    override fun onCreate() {
        super.onCreate()
        authStore = AuthStore(this)
        networkMonitor = NetworkMonitor(this)
        mediaRepository = MediaRepository(this)
        fileReceiver = FileReceiver(this)
        clipboardHelper = ClipboardHelper(this)
        batteryMonitor = BatteryMonitor(this)
        findPhoneRinger = FindPhoneRinger(this)
        pcClient = PcClient(
            authStore = authStore,
            networkMonitor = networkMonitor,
            tlsIdentityProvider = { tlsIdentity },
            onOpenUrlFromPc = { url -> openUrlOnDevice(url) },
            onClipboardTextFromPc = { text, hash, _ ->
                if (authStore.clipboardSyncEnabled) {
                    clipboardHelper.applyRemoteText(text, hash)
                }
            },
            onNotificationReplyFromPc = { key, text ->
                handleNotificationReply(key, text)
            },
            onFindPhoneFromPc = { action ->
                handleFindPhoneAction(action)
            },
            onPhoneScreenControlFromPc = { control ->
                handlePhoneScreenControl(control)
            },
            onPhoneControlFromPc = { command ->
                handlePhoneControlCommand(command)
            },
            onSeamlessCursorStateFromPc = { state ->
                handleSeamlessCursorState(state)
            },
            onSeamlessCursorEventFromPc = { event ->
                handleSeamlessCursorEvent(event)
            },
            onCameraScanRequestFromPc = { request ->
                handleCameraScanRequest(request)
            },
            onWebSocketDisconnected = {
                handleWebSocketDisconnected()
            },
            batteryStatusProvider = { batteryMonitor.status.value },
        )
        pcScreenViewerClient = PcScreenViewerClient(
            authStore = authStore,
            pcClient = pcClient,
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

    fun handlePhoneScreenControl(control: Protocol.PhoneScreenControl): Boolean {
        return when (control.action) {
            Protocol.SCREEN_CONTROL_START -> {
                if (ScreenCaptureService.isCapturing.value) {
                    ScreenCaptureService.updateQuality(this, control.quality)
                    true
                } else {
                    val launched = ScreenMirrorConsentActivity.launch(this, control.quality)
                    appScope.launch {
                        delay(350L)
                        if (!ScreenMirrorConsentActivity.isConsentPromptActive &&
                            !ScreenCaptureService.isCapturing.value
                        ) {
                            ScreenCaptureService.showConsentFallbackNotification(this@LinkFlowApp, control.quality)
                        }
                    }
                    if (!launched) {
                        ScreenCaptureService.showConsentFallbackNotification(this, control.quality)
                    }
                    ScreenCaptureService.isCapturing.value
                }
            }
            Protocol.SCREEN_CONTROL_STOP -> {
                ScreenCaptureService.cancelConsentNotification(this)
                ScreenCaptureService.stopCapture(this)
                false
            }
            else -> ScreenCaptureService.isCapturing.value
        }
    }

    fun handlePhoneControlCommand(command: Protocol.PhoneControlCommand): LocalHttpServer.PhoneControlOutcome {
        val service = LinkFlowAccessibilityService.instance
            ?: return LocalHttpServer.PhoneControlOutcome.ACCESSIBILITY_DISABLED
        val ok = service.executeCommand(command, clipboardHelper)
        return if (ok) {
            LocalHttpServer.PhoneControlOutcome.SUCCESS
        } else {
            LocalHttpServer.PhoneControlOutcome.FAILED
        }
    }

    fun handleSeamlessCursorState(state: Protocol.SeamlessCursorState) {
        LinkFlowAccessibilityService.instance?.updateSeamlessCursorState(state.active, state.side)
    }

    fun handleSeamlessCursorEvent(event: Protocol.SeamlessCursorEvent) {
        LinkFlowAccessibilityService.instance?.handleSeamlessCursorEvent(event, clipboardHelper)
    }

    fun handleWebSocketDisconnected() {
        LinkFlowAccessibilityService.instance?.hideSeamlessCursor()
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
}
