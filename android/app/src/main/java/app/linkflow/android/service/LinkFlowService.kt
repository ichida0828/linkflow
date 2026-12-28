package app.linkflow.android.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import app.linkflow.android.BuildConfig
import app.linkflow.android.LinkFlowApp
import app.linkflow.android.R
import app.linkflow.android.data.BatteryMonitor
import app.linkflow.android.data.BatteryOptimizationPolicy
import app.linkflow.android.data.GatedPhotoProvider
import app.linkflow.android.data.LocalHttpServer
import app.linkflow.android.data.NetworkMonitor
import app.linkflow.android.data.PcClient
import app.linkflow.android.data.Protocol
import app.linkflow.android.data.TlsHelper
import app.linkflow.android.ui.ClipboardSyncActivity
import app.linkflow.android.ui.DocumentScannerActivity
import app.linkflow.android.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * LinkFlow のバックグラウンド常駐 Foreground Service（connectedDevice）。
 * - HTTPS サーバー（:51821）の維持
 * - mDNS (_linkflow._tcp) による PC 発見
 * - WebSocket 接続維持（LAN / テザリング / クラウド中継）
 * - MediaStore の新規撮影・スクショ検知
 */
class LinkFlowService : Service() {

    companion object {
        const val SERVICE_CHANNEL_ID = "linkflow_service"
        const val CAMERA_SCAN_CHANNEL_ID = "linkflow_camera_scan"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_STOP_PRESENTATION = "app.linkflow.android.action.STOP_PRESENTATION"
        private const val CAMERA_SCAN_NOTIFICATION_ID = 1006

        /**
         * Wi-Fi 接続中かつ直結していない（未接続またはクラウド中継中）ときだけ mDNS 探索・MulticastLock を動かす。
         * 外出先（モバイル回線のみ）や直結済みの間は止めて電池消費を抑える。
         */
        internal fun shouldRunNsdDiscovery(
            connectionState: PcClient.ConnectionState,
            networkSnapshot: NetworkMonitor.NetworkSnapshot,
        ): Boolean {
            val directConnected = connectionState.status == PcClient.ConnectionStatus.CONNECTED &&
                !connectionState.transport.viaRelayTunnel
            return !directConnected && networkSnapshot.isWifiConnected
        }

        /**
         * PC からの書類スキャン要求時に、タップで DocumentScannerActivity を開く高優先度通知を表示する。
         */
        fun showCameraScanNotification(context: Context, request: Protocol.CameraScanRequest) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (manager.getNotificationChannel(CAMERA_SCAN_CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CAMERA_SCAN_CHANNEL_ID,
                    context.getString(R.string.notification_channel_camera_scan_name),
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    description = context.getString(R.string.notification_channel_camera_scan_desc)
                }
                manager.createNotificationChannel(channel)
            }

            val scanIntent = DocumentScannerActivity.createLaunchIntent(
                context = context,
                requestId = request.requestId,
                initialMode = request.mode,
            )
            val pendingIntent = PendingIntent.getActivity(
                context,
                CAMERA_SCAN_NOTIFICATION_ID,
                scanIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val modeLabel = when (request.mode) {
                Protocol.SCAN_MODE_DOCUMENT_BW -> "白黒書類"
                Protocol.SCAN_MODE_DOCUMENT_PDF -> "PDF書類"
                else -> "通常写真"
            }
            val notification = NotificationCompat.Builder(context, CAMERA_SCAN_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("PC から書類スキャンが要求されました")
                .setContentText("モード: $modeLabel（タップして撮影を開始）")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .setFullScreenIntent(pendingIntent, true)
                .build()
            manager.notify(CAMERA_SCAN_NOTIFICATION_ID, notification)
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var app: LinkFlowApp
    private var localServer: LocalHttpServer? = null
    private var nsdManager: NsdManager? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var powerStateReceiver: BroadcastReceiver? = null
    private var lastSentBatteryStatus: BatteryMonitor.BatteryStatus? = null

    private val resolveQueue = ConcurrentLinkedQueue<NsdServiceInfo>()
    private val isResolving = AtomicBoolean(false)

    // NSD / MulticastLock の開始・停止を直列化し、二重 acquire/release を防ぐ
    private val nsdLock = Any()

    // HTTPS サーバーはバックグラウンドで起動するため、起動前に onDestroy が来た場合に備える
    private val serverLock = Any()
    private var serverStopped = false

    // 通知は表示内容（タイトル・本文）が変わったときだけ再投稿する
    private data class NotificationContent(
        val title: String,
        val detail: String,
        val presentation: Boolean = false,
    )

    override fun onCreate() {
        super.onCreate()
        app = application as LinkFlowApp

        ensureNotificationChannel()
        startForeground(
            NOTIFICATION_ID,
            buildStatusNotification(buildNotificationContent(app.pcClient.connectionState.value)),
        )

        // 初回は TLS 鍵（RSA-2048）生成で時間がかかるため、メインスレッドを塞がないよう IO で起動する
        serviceScope.launch { startLocalHttpServer() }

        app.networkMonitor.start {
            app.pcClient.onNetworkChanged()
        }

        app.mediaRepository.startObservingNewPhotos(serviceScope) { photo ->
            if (!app.authStore.canSharePhotoList(BuildConfig.STORE_EDITION)) return@startObservingNewPhotos
            val isMetered = app.networkMonitor.refresh().isMetered
            if (!app.authStore.shouldSuppressAutoPhotoPush(isMetered)) {
                app.pcClient.notifyPhotoAdded(photo)
            }
        }

        app.batteryMonitor.start { status ->
            val isInteractive = app.currentPowerProfile().isInteractive
            if (BatteryOptimizationPolicy.shouldSendBatteryUpdate(lastSentBatteryStatus, status, isInteractive)) {
                if (app.pcClient.sendDeviceStatus(status.level, status.isCharging)) {
                    lastSentBatteryStatus = status
                }
            }
        }

        registerPowerStateReceiver()
        app.pcClient.start()

        // 通知: 表示内容が実際に変わったときだけ再投稿（再接続ループでの無駄な更新を防ぐ）
        serviceScope.launch {
            combine(
                app.pcClient.connectionState,
                app.presentationController.backgroundActive,
            ) { state, presentation ->
                // 発表モードの裏の操作中は、操作方法を通知に出す
                if (presentation) {
                    NotificationContent(
                        title = "発表モード中",
                        detail = "画面の端のボタンで操作できます",
                        presentation = true,
                    )
                } else {
                    buildNotificationContent(state)
                }
            }
                .distinctUntilChanged()
                .collect { content ->
                    val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    manager.notify(NOTIFICATION_ID, buildStatusNotification(content))
                }
        }

        // Wi-Fi 接続中かつ直結していないときだけ mDNS 探索と MulticastLock を動かし、外出先や直結中は停止する
        serviceScope.launch {
            combine(
                app.pcClient.connectionState,
                app.networkMonitor.snapshot,
            ) { conn, net ->
                shouldRunNsdDiscovery(conn, net)
            }
                .distinctUntilChanged()
                .collect { shouldRun ->
                    if (shouldRun) startNsdDiscovery() else stopNsdDiscovery()
                }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 通知の「発表モードを終了」
        if (intent?.action == ACTION_STOP_PRESENTATION) {
            app.presentationController.stopBackground()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * Android 15 以降、FGS のタイムアウト時に呼ばれる。クラッシュを避けるため必ず自分で止める。
     * connectedDevice 種別には dataSync のような累計時間上限は無いが、念のための防御。
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf()
    }

    override fun onDestroy() {
        unregisterPowerStateReceiver()
        stopNsdDiscovery()
        app.localHttpPort = 0
        synchronized(serverLock) {
            serverStopped = true
            runCatching { localServer?.stop() }
            localServer = null
        }
        app.networkMonitor.stop()
        app.mediaRepository.stopObservingNewPhotos()
        app.batteryMonitor.stop()
        app.pcClient.stop()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun registerPowerStateReceiver() {
        if (powerStateReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                app.pcClient.onPowerProfileChanged()
                if (intent?.action == Intent.ACTION_SCREEN_ON) {
                    val status = app.batteryMonitor.refreshFromSticky()
                    if (BatteryOptimizationPolicy.shouldSendBatteryUpdate(
                            lastSentBatteryStatus,
                            status,
                            isInteractive = true,
                        )
                    ) {
                        if (app.pcClient.sendDeviceStatus(status.level, status.isCharging)) {
                            lastSentBatteryStatus = status
                        }
                    }
                }
            }
        }
        powerStateReceiver = receiver
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        }
        runCatching {
            registerReceiver(receiver, filter)
        }
    }

    private fun unregisterPowerStateReceiver() {
        val receiver = powerStateReceiver ?: return
        powerStateReceiver = null
        runCatching {
            unregisterReceiver(receiver)
        }
    }

    private fun startLocalHttpServer() {
        // tlsIdentity の初回アクセス（鍵生成）はここで発生する。呼び出し元は IO ディスパッチャ
        if (synchronized(serverLock) { serverStopped }) return
        val server = LocalHttpServer(
            port = Protocol.ANDROID_PORT,
            sslServerSocketFactory = TlsHelper.createServerSslSocketFactory(app.tlsIdentity),
            pcTokensProvider = { app.authStore.getPcTokens() },
            deviceIdProvider = { app.authStore.getOrCreateDeviceId() },
            deviceNameProvider = { app.authStore.getDeviceName() },
            isMeteredProvider = {
                app.authStore.effectiveMeteredForPc(app.networkMonitor.refresh().isMetered)
            },
            photoProvider = GatedPhotoProvider(app.mediaRepository) {
                app.authStore.canSharePhotoList(BuildConfig.STORE_EDITION)
            },
            onKnock = { pcId, hosts, port, remoteIp ->
                app.pcClient.onKnockReceived(hosts, port, remoteIp, fromPcId = pcId)
            },
            onUpload = { transferId, fileName, mimeType, kind, _, stream ->
                val response = app.fileReceiver.receiveTransfer(
                    transferId = transferId,
                    rawFileName = fileName,
                    mimeType = mimeType,
                    kind = kind,
                    inputStream = stream,
                )
                app.pcClient.recordIncomingHistory(
                    kindLabel = kind.displayLabel,
                    title = fileName,
                    detail = "PC から受信しました",
                    success = true,
                )
                response
            },
            onOpenUrl = { url ->
                app.pcClient.recordIncomingHistory("URL", url, "PC から受信して開きました")
                app.openUrlOnDevice(url)
            },
            onClipboardText = { text, hash, origin ->
                if (origin != Protocol.ORIGIN_ANDROID && app.authStore.canSyncClipboard(BuildConfig.STORE_EDITION)) {
                    app.pcClient.recordIncomingHistory(
                        "クリップボード",
                        text.take(60),
                        "PC から受信してコピーしました",
                    )
                    app.clipboardHelper.applyRemoteText(text, hash)
                } else {
                    hash
                }
            },
            onClipboardImage = { pngBytes, hash, origin ->
                if (origin != Protocol.ORIGIN_ANDROID && app.authStore.canSyncClipboard(BuildConfig.STORE_EDITION)) {
                    app.pcClient.recordIncomingHistory(
                        "クリップボード",
                        "画像 (${pngBytes.size / 1024} KB)",
                        "PC から受信してコピーしました",
                    )
                    app.clipboardHelper.applyRemoteImage(pngBytes, hash)
                } else {
                    hash ?: Protocol.sha256Hex(pngBytes)
                }
            },
            onNotificationReply = { key, text ->
                app.handleNotificationReply(key, text)
            },
            onFindPhone = { action ->
                app.handleFindPhoneAction(action)
            },
            onCameraScanRequest = { request ->
                app.handleCameraScanRequest(request)
            },
        )
        synchronized(serverLock) {
            // 起動準備中にサービスが破棄されていたら起動しない
            if (serverStopped) return
            runCatching {
                server.startServer()
                localServer = server
                app.localHttpPort = server.listeningPort
            }
        }
    }

    private fun startNsdDiscovery() {
        synchronized(nsdLock) {
            startNsdDiscoveryLocked()
        }
    }

    private fun startNsdDiscoveryLocked() {
        // すでに探索中なら何もしない（二重開始の防止）
        if (discoveryListener != null) return

        runCatching {
            if (multicastLock?.isHeld != true) {
                val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                multicastLock = wifiManager?.createMulticastLock("linkflow_mdns")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        }

        val manager = getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        nsdManager = manager

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                val type = serviceInfo.serviceType.orEmpty()
                if (!type.contains("_linkflow._tcp")) return
                resolveQueue.offer(serviceInfo)
                drainResolveQueue()
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit

            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                // 開始に失敗した listener は破棄し、次回の開始で作り直せるようにする
                synchronized(nsdLock) {
                    if (discoveryListener === this) discoveryListener = null
                }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                runCatching { manager.stopServiceDiscovery(this) }
            }
        }
        // 開始のたびに新しい listener を作る（停止済みの listener は再利用できない）
        discoveryListener = listener
        runCatching {
            manager.discoverServices(Protocol.MDNS_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure {
            discoveryListener = null
        }
    }

    @Suppress("DEPRECATION")
    private fun drainResolveQueue() {
        if (!isResolving.compareAndSet(false, true)) return
        val next = resolveQueue.poll()
        if (next == null) {
            isResolving.set(false)
            return
        }
        val manager = nsdManager ?: run {
            isResolving.set(false)
            return
        }

        runCatching {
            manager.resolveService(
                next,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        isResolving.set(false)
                        drainResolveQueue()
                    }

                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        val hostAddress = serviceInfo.host?.hostAddress
                        val port = serviceInfo.port.takeIf { it > 0 } ?: Protocol.PC_PORT
                        val pcIdBytes = serviceInfo.attributes?.get("pcId")
                        val pcId = pcIdBytes?.let { String(it, StandardCharsets.UTF_8) }
                        if (!hostAddress.isNullOrBlank()) {
                            app.pcClient.onMdnsHostFound(hostAddress, port, pcId)
                        }
                        isResolving.set(false)
                        drainResolveQueue()
                    }
                },
            )
        }.onFailure {
            isResolving.set(false)
        }
    }

    private fun stopNsdDiscovery() {
        synchronized(nsdLock) {
            discoveryListener?.let { listener ->
                runCatching { nsdManager?.stopServiceDiscovery(listener) }
            }
            discoveryListener = null
            runCatching {
                if (multicastLock?.isHeld == true) {
                    multicastLock?.release()
                }
            }
            multicastLock = null
            resolveQueue.clear()
        }
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(SERVICE_CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                SERVICE_CHANNEL_ID,
                getString(R.string.notification_channel_service_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.notification_channel_service_desc)
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotificationContent(state: PcClient.ConnectionState): NotificationContent {
        val statusTitle = when (state.status) {
            PcClient.ConnectionStatus.CONNECTED -> {
                val target = state.pcName ?: "PC"
                "接続中: ${state.transport.displayLabel}（$target）"
            }
            PcClient.ConnectionStatus.CONNECTING -> {
                if (state.transport.viaRelayTunnel) {
                    "クラウド中継で接続待機中..."
                } else {
                    "PC へ接続中..."
                }
            }
            PcClient.ConnectionStatus.DISCONNECTED -> {
                if (app.authStore.isPaired()) "未接続・PC を探索中" else "未ペアリング（待機中）"
            }
        }
        val detail = when {
            state.status == PcClient.ConnectionStatus.CONNECTED &&
                state.transport == Protocol.TransportType.P2P ->
                "P2P（直接接続）で接続中"
            state.status == PcClient.ConnectionStatus.CONNECTED &&
                state.transport == Protocol.TransportType.RELAY ->
                "クラウド中継（E2E暗号化）で接続中"
            state.connectedHost != null && state.connectedHost != Protocol.RELAY_VIRTUAL_HOST ->
                "接続先: ${state.connectedHost} / HTTPS :${Protocol.ANDROID_PORT}"
            else ->
                "HTTPS :${Protocol.ANDROID_PORT} で待機中"
        }
        return NotificationContent(statusTitle, detail)
    }

    private fun buildStatusNotification(content: NotificationContent): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val sendClipboardIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, ClipboardSyncActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = NotificationCompat.Builder(this, SERVICE_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(content.title)
            .setContentText(content.detail)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent)
        if (content.presentation) {
            val stopPresentationIntent = PendingIntent.getService(
                this,
                2,
                Intent(this, LinkFlowService::class.java).setAction(ACTION_STOP_PRESENTATION),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(R.drawable.ic_notification, "発表モードを終了", stopPresentationIntent)
        } else {
            builder.addAction(R.drawable.ic_clipboard_sync, "クリップボード送信", sendClipboardIntent)
        }
        return builder.build()
    }
}
