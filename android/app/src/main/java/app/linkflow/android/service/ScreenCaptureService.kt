package app.linkflow.android.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import app.linkflow.android.LinkFlowApp
import app.linkflow.android.R
import app.linkflow.android.data.Protocol
import app.linkflow.android.data.TlsHelper
import app.linkflow.android.ui.MainActivity
import app.linkflow.android.ui.ScreenMirrorConsentActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * MediaProjection + VirtualDisplay + ImageReader を用いてスマホ画面をキャプチャし、
 * 証明書ピンニング＋Bearer 認証付き WebSocket (wss://<pc>:51820/ws/phone-screen) へ
 * 第 8.1 節の 8バイトヘッダ＋JPEG バイナリフレームを送信する Foreground Service。
 */
class ScreenCaptureService : Service() {

    companion object {
        const val CHANNEL_ID = "linkflow_screen_capture"
        const val NOTIFICATION_ID = 1004
        const val CONSENT_NOTIFICATION_ID = 1005

        const val ACTION_START = "app.linkflow.android.action.SCREEN_CAPTURE_START"
        const val ACTION_STOP = "app.linkflow.android.action.SCREEN_CAPTURE_STOP"
        const val ACTION_UPDATE_QUALITY = "app.linkflow.android.action.SCREEN_CAPTURE_QUALITY"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_QUALITY = "quality"

        private const val WIDTH_NORMAL = 540
        private const val WIDTH_LOW = 360
        private const val INTERVAL_NORMAL_MS = 83L // 約 12fps
        private const val INTERVAL_LOW_MS = 220L // 5G 従量・省データ時は低 FPS
        private const val JPEG_QUALITY_NORMAL = 68
        private const val JPEG_QUALITY_LOW = 45
        private const val MAX_WS_QUEUE_BYTES = 512L * 1024L

        private val _isCapturing = MutableStateFlow(false)
        val isCapturing: StateFlow<Boolean> = _isCapturing.asStateFlow()

        fun startCapture(
            context: Context,
            resultCode: Int,
            resultData: Intent,
            quality: String,
        ) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, resultData)
                putExtra(EXTRA_QUALITY, Protocol.normalizeScreenQuality(quality))
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stopCapture(context: Context) {
            if (!_isCapturing.value) return
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }

        fun updateQuality(context: Context, quality: String) {
            if (!_isCapturing.value) return
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_UPDATE_QUALITY
                putExtra(EXTRA_QUALITY, Protocol.normalizeScreenQuality(quality))
            }
            runCatching { context.startService(intent) }
        }

        fun showConsentFallbackNotification(context: Context, quality: String) {
            ensureNotificationChannel(context)
            val consentIntent = ScreenMirrorConsentActivity.createLaunchIntent(context, quality)
            val pendingIntent = PendingIntent.getActivity(
                context,
                1005,
                consentIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("PC からスマホ画面ミラーリングが要求されました")
                .setContentText("タップして画面共有を許可してください")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(CONSENT_NOTIFICATION_ID, notification)
        }

        fun cancelConsentNotification(context: Context) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.cancel(CONSENT_NOTIFICATION_ID)
        }

        private fun ensureNotificationChannel(context: Context) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.notification_channel_screen_capture_name),
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    description = context.getString(R.string.notification_channel_screen_capture_desc)
                }
                manager.createNotificationChannel(channel)
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var app: LinkFlowApp

    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var streamWebSocket: WebSocket? = null
    private var pinnedClient: OkHttpClient? = null

    private var requestedQuality: String = Protocol.SCREEN_QUALITY_NORMAL
    private var currentWidth: Int = 0
    private var currentHeight: Int = 0
    private var currentDensityDpi: Int = DisplayMetrics.DENSITY_DEFAULT
    private var currentMinIntervalMs: Long = INTERVAL_NORMAL_MS
    private var currentJpegQuality: Int = JPEG_QUALITY_NORMAL
    private var lastFrameSentAtMs: Long = 0L
    private val stopping = AtomicBoolean(false)
    private val notifiedInactive = AtomicBoolean(false)

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopAndNotify("projection_stopped")
        }
    }

    override fun onCreate() {
        super.onCreate()
        app = application as LinkFlowApp
        ensureNotificationChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopAndNotify("stopped_by_request")
                return START_NOT_STICKY
            }
            ACTION_UPDATE_QUALITY -> {
                val newQuality = Protocol.normalizeScreenQuality(intent.getStringExtra(EXTRA_QUALITY))
                if (requestedQuality != newQuality) {
                    requestedQuality = newQuality
                    captureHandler?.post { reconfigureVirtualDisplay() }
                }
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData = IntentCompat.getParcelableExtra(intent, EXTRA_RESULT_DATA, Intent::class.java)
                val quality = Protocol.normalizeScreenQuality(intent.getStringExtra(EXTRA_QUALITY))

                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    app.pcClient.sendPhoneScreenState(active = false, reason = "invalid_consent_result")
                    stopSelf()
                    return START_NOT_STICKY
                }

                promoteToForeground()
                startProjectionSession(resultCode, resultData, quality)
            }
            else -> {
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        releaseSession(reason = "service_destroyed")
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun promoteToForeground() {
        val foregroundType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else {
            0
        }
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildCaptureNotification(),
            foregroundType,
        )
    }

    private fun startProjectionSession(resultCode: Int, resultData: Intent, quality: String) {
        releaseResourcesOnly()
        stopping.set(false)
        notifiedInactive.set(false)
        requestedQuality = quality

        val projectionManager = getSystemService(MediaProjectionManager::class.java)
        val projection = runCatching {
            projectionManager?.getMediaProjection(resultCode, resultData)
        }.getOrNull()
        if (projection == null) {
            stopAndNotify("media_projection_failed")
            return
        }

        val thread = HandlerThread("LinkFlowScreenCapture").apply { start() }
        val handler = Handler(thread.looper)
        captureThread = thread
        captureHandler = handler
        mediaProjection = projection
        projection.registerCallback(projectionCallback, handler)

        _isCapturing.value = true
        val setupOk = runCatching {
            reconfigureVirtualDisplay(notifyActive = false)
        }.getOrDefault(false)

        if (!setupOk) {
            stopAndNotify("virtual_display_failed")
            return
        }

        connectStreamWebSocket()
    }

    private fun reconfigureVirtualDisplay(notifyActive: Boolean = true): Boolean {
        val projection = mediaProjection ?: return false
        val handler = captureHandler ?: return false

        val (origW, origH, densityDpi) = readScreenMetrics()
        val isMeteredEffective = app.authStore.effectiveMeteredForPc(app.networkMonitor.refresh().isMetered)
        val lowMode = requestedQuality == Protocol.SCREEN_QUALITY_LOW || isMeteredEffective

        val maxWidth = if (lowMode) WIDTH_LOW else WIDTH_NORMAL
        val targetW = origW.coerceAtMost(maxWidth).coerceAtLeast(2)
        val rawH = ((origH.toFloat() / origW.toFloat()) * targetW).roundToInt().coerceAtLeast(2)
        val targetH = if (rawH % 2 == 1) rawH + 1 else rawH

        currentMinIntervalMs = if (lowMode) INTERVAL_LOW_MS else INTERVAL_NORMAL_MS
        currentJpegQuality = if (lowMode) JPEG_QUALITY_LOW else JPEG_QUALITY_NORMAL

        if (targetW == currentWidth && targetH == currentHeight && virtualDisplay != null && imageReader != null) {
            return true
        }

        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.setOnImageAvailableListener(null, null)
        imageReader?.close()
        imageReader = null

        currentWidth = targetW
        currentHeight = targetH
        currentDensityDpi = densityDpi

        val reader = ImageReader.newInstance(targetW, targetH, PixelFormat.RGBA_8888, 2)
        reader.setOnImageAvailableListener({ r -> onFrameAvailable(r) }, handler)
        imageReader = reader

        virtualDisplay = projection.createVirtualDisplay(
            "LinkFlowPhoneScreen",
            targetW,
            targetH,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler,
        )

        if (notifyActive) {
            app.pcClient.sendPhoneScreenState(
                active = true,
                width = targetW,
                height = targetH,
                reason = null,
            )
        }
        return true
    }

    private fun connectStreamWebSocket() {
        val token = app.authStore.authToken
        val fingerprint = app.authStore.pcCertFingerprint
        val hosts = app.pcClient.getCandidateHosts()
        if (token.isNullOrBlank() || fingerprint.isNullOrBlank() || hosts.isEmpty()) {
            stopAndNotify("not_paired_or_no_host")
            return
        }

        val port = app.authStore.pcPort
        val client = TlsHelper.createPinnedOkHttpClient(fingerprint) {
            connectTimeout(4, TimeUnit.SECONDS)
            readTimeout(30, TimeUnit.SECONDS)
            writeTimeout(15, TimeUnit.SECONDS)
        }
        pinnedClient = client

        serviceScope.launch {
            var connected = false
            for (host in hosts) {
                if (stopping.get()) return@launch
                val opened = tryConnectHost(client, host, port, token)
                if (opened) {
                    connected = true
                    break
                }
            }
            if (!connected && !stopping.get()) {
                stopAndNotify("ws_connect_failed")
            }
        }
    }

    private suspend fun tryConnectHost(
        client: OkHttpClient,
        host: String,
        port: Int,
        token: String,
    ): Boolean {
        val openedDeferred = kotlinx.coroutines.CompletableDeferred<Boolean>()
        val request = Request.Builder()
            .url("wss://$host:$port/ws/phone-screen")
            .header("Authorization", "Bearer $token")
            .build()

        val ws = client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    streamWebSocket = webSocket
                    app.pcClient.sendPhoneScreenState(
                        active = true,
                        width = currentWidth,
                        height = currentHeight,
                        reason = null,
                    )
                    openedDeferred.complete(true)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (streamWebSocket === webSocket) streamWebSocket = null
                    if (!openedDeferred.isCompleted) {
                        openedDeferred.complete(false)
                    } else if (!stopping.get()) {
                        stopAndNotify("ws_closed")
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (streamWebSocket === webSocket) streamWebSocket = null
                    if (!openedDeferred.isCompleted) {
                        openedDeferred.complete(false)
                    } else if (!stopping.get()) {
                        stopAndNotify("ws_error")
                    }
                }
            },
        )

        val opened = kotlinx.coroutines.withTimeoutOrNull(4_000L) { openedDeferred.await() } ?: false
        if (!opened) {
            ws.cancel()
            return false
        }
        return true
    }

    private fun onFrameAvailable(reader: ImageReader) {
        val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return
        try {
            val ws = streamWebSocket ?: return
            val now = SystemClock.elapsedRealtime()
            if (now - lastFrameSentAtMs < currentMinIntervalMs) return
            if (ws.queueSize() > MAX_WS_QUEUE_BYTES) return

            val plane = image.planes.firstOrNull() ?: return
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            if (pixelStride <= 0) return

            val width = image.width
            val height = image.height
            val rowPadding = rowStride - pixelStride * width
            val paddedWidth = width + rowPadding / pixelStride

            val rawBitmap = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
            var croppedBitmap: Bitmap? = null
            try {
                buffer.rewind()
                rawBitmap.copyPixelsFromBuffer(buffer)
                val targetBitmap = if (paddedWidth != width) {
                    Bitmap.createBitmap(rawBitmap, 0, 0, width, height).also { croppedBitmap = it }
                } else {
                    rawBitmap
                }
                val jpegBytes = ByteArrayOutputStream().use { baos ->
                    targetBitmap.compress(Bitmap.CompressFormat.JPEG, currentJpegQuality, baos)
                    baos.toByteArray()
                }
                if (jpegBytes.isNotEmpty()) {
                    val frame = Protocol.packScreenFrame(width, height, jpegBytes)
                    if (ws.send(frame.toByteString())) {
                        lastFrameSentAtMs = now
                    }
                }
            } finally {
                croppedBitmap?.recycle()
                rawBitmap.recycle()
            }
        } catch (_: Throwable) {
            // フレームエンコード失敗時は単発フレームをスキップ
        } finally {
            runCatching { image.close() }
        }
    }

    private fun readScreenMetrics(): Triple<Int, Int, Int> {
        val wm = getSystemService(WindowManager::class.java)
        val density = resources.displayMetrics.densityDpi.coerceAtLeast(DisplayMetrics.DENSITY_DEFAULT)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            if (bounds.width() > 0 && bounds.height() > 0) {
                return Triple(bounds.width(), bounds.height(), density)
            }
        }
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay?.getRealMetrics(metrics)
        val w = metrics.widthPixels.takeIf { it > 0 } ?: 1080
        val h = metrics.heightPixels.takeIf { it > 0 } ?: 1920
        val dpi = metrics.densityDpi.takeIf { it > 0 } ?: density
        return Triple(w, h, dpi)
    }

    private fun stopAndNotify(reason: String) {
        releaseSession(reason = reason)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun releaseSession(reason: String) {
        if (stopping.getAndSet(true)) {
            return
        }
        _isCapturing.value = false
        releaseResourcesOnly()
        if (notifiedInactive.compareAndSet(false, true)) {
            app.pcClient.sendPhoneScreenState(
                active = false,
                width = 0,
                height = 0,
                reason = reason,
            )
        }
    }

    private fun releaseResourcesOnly() {
        runCatching { streamWebSocket?.close(1000, "capture_stopped") }
        streamWebSocket = null

        runCatching { virtualDisplay?.release() }
        virtualDisplay = null

        runCatching {
            imageReader?.setOnImageAvailableListener(null, null)
            imageReader?.close()
        }
        imageReader = null

        runCatching {
            mediaProjection?.unregisterCallback(projectionCallback)
            mediaProjection?.stop()
        }
        mediaProjection = null

        runCatching { captureThread?.quitSafely() }
        captureThread = null
        captureHandler = null

        pinnedClient?.dispatcher?.executorService?.shutdown()
        pinnedClient = null
    }

    private fun buildCaptureNotification(): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ScreenCaptureService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("PC へスマホ画面を共有中")
            .setContentText("共有を終了するには「停止」をタップしてください")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent)
            .addAction(R.drawable.ic_notification, "共有を停止", stopIntent)
            .build()
    }
}
