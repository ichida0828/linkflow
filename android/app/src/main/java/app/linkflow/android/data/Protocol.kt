package app.linkflow.android.data

import app.linkflow.android.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64

/**
 * LinkFlow 共通通信プロトコル（Phase 1 / Phase 2 / Phase 3 / Phase 4 拡張）の定数・モデル・パーサ定義。
 * 仕様の正は linkflow/docs/protocol.md。
 */
object Protocol {
    const val SERVICE_NAME = "linkflow"
    const val ROLE_ANDROID = "android"
    const val PROTOCOL_VERSION = 1
    const val PC_PORT = 51820

    /** スマホ側の受け口のポート。版ごとに違う（git 版 51821 / play 版 51822）ので BuildConfig から取る */
    val ANDROID_PORT: Int = BuildConfig.ANDROID_PORT
    const val MDNS_SERVICE_TYPE = "_linkflow._tcp."
    const val PING_INTERVAL_MS = 15_000L
    const val RELAY_VIRTUAL_HOST = "__relay__"

    // Phase 2 定数
    const val ORIGIN_PC = "pc"
    const val ORIGIN_ANDROID = "android"
    const val CLIPBOARD_KIND_TEXT = "text"
    const val MAX_CLIPBOARD_TEXT_BYTES = 256 * 1024
    const val MAX_CLIPBOARD_IMAGE_BYTES = 8 * 1024 * 1024
    const val FIND_PHONE_START = "start"
    const val FIND_PHONE_STOP = "stop"

    // Phase 3 定数
    const val SCREEN_QUALITY_NORMAL = "normal"
    const val SCREEN_QUALITY_LOW = "low"
    const val SCREEN_CONTROL_START = "start"
    const val SCREEN_CONTROL_STOP = "stop"
    const val SCREEN_FRAME_HEADER_BYTES = 8
    const val MAX_SCREEN_DIMENSION = 16384

    // Phase 4 定数（シームレスカーソル・書類スキャナ）
    const val HEADER_SCAN_REQUEST_ID = "X-Scan-Request-Id"
    const val SCAN_MODE_PHOTO = "photo"
    const val SCAN_MODE_DOCUMENT_BW = "document_bw"
    const val SCAN_MODE_DOCUMENT_PDF = "document_pdf"
    const val CURSOR_SIDE_RIGHT = "right"
    const val CURSOR_SIDE_LEFT = "left"

    private val FINGERPRINT_REGEX = Regex("^[0-9a-f]{64}$")

    enum class TransportType(val wireValue: String, val displayLabel: String) {
        LAN("lan", "LAN（同一 Wi-Fi）"),
        TETHERING("tethering", "テザリング直結"),
        RELAY("relay", "クラウド中継"),

        /** 中継で相手を見つけたあと、WebRTC の DataChannel で直接つながっている状態（docs/protocol.md 13 節） */
        P2P("p2p", "P2P（直接接続）"),
        DISCONNECTED("disconnected", "未接続"),
        ;

        /** 中継のトンネル（RelayClient）経由で話している経路か（P2P も内部多重化フレームは中継と同じ） */
        val viaRelayTunnel: Boolean get() = this == RELAY || this == P2P
    }

    enum class TransferKind(val wireValue: String, val displayLabel: String) {
        PHOTO("photo", "写真"),
        FILE("file", "ファイル"),
        APK("apk", "APK");

        companion object {
            fun fromWire(value: String?): TransferKind =
                entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: FILE
        }
    }

    data class PairingPayload(
        val version: Int,
        val pcId: String,
        val pcName: String,
        val hosts: List<String>,
        val port: Int,
        val pairToken: String,
        val certFingerprint: String,
        val relayUrl: String? = null,
        /** PC が中継で待機していて、同じ Wi-Fi でなくても中継経由でペアリングできる */
        val relayPair: Boolean = false,
        /** PC が中継でのペアリングの返事に署名できる。true なら、署名のない返事は受け付けない */
        val pairProof: Boolean = false,
    )

    /** 直接のペアリングを短い待ち時間で切り上げて、すぐ中継に回れるようにするか */
    fun canPairViaRelay(payload: PairingPayload): Boolean =
        payload.relayPair && normalizeHttpUrl(payload.relayUrl) != null

    /**
     * 直接のペアリングがすべて失敗したあと、中継を試すか。
     * PC が「だめ」と答えた（401 / 409）ときは、中継でも結果は同じなので試さない。
     */
    fun shouldTryRelayPairing(payload: PairingPayload, directRejectedByPc: Boolean): Boolean =
        !directRejectedByPc && canPairViaRelay(payload)

    data class PairRequest(
        val pairToken: String,
        val deviceId: String,
        val deviceName: String,
        val androidPort: Int,
        val androidCertFingerprint: String,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("pairToken", pairToken)
            put("deviceId", deviceId)
            put("deviceName", deviceName)
            put("androidPort", androidPort)
            put("androidCertFingerprint", androidCertFingerprint)
        }
    }

    data class PairResponse(
        val authToken: String,
        val pcId: String,
        val pcName: String,
        val relayUrl: String? = null,
    ) {
        companion object {
            fun fromJson(json: JSONObject): PairResponse {
                val authToken = json.optString("authToken").trim()
                val pcId = json.optString("pcId").trim()
                val pcName = json.optString("pcName").trim()
                require(authToken.isNotEmpty() && pcId.isNotEmpty() && pcName.isNotEmpty()) {
                    "ペアリング応答に必須項目が不足しています"
                }
                return PairResponse(
                    authToken = authToken,
                    pcId = pcId,
                    pcName = pcName,
                    relayUrl = normalizeHttpUrl(json.optNullableString("relayUrl"))?.trimEnd('/'),
                )
            }
        }
    }

    data class HealthResponse(
        val service: String = SERVICE_NAME,
        val role: String = ROLE_ANDROID,
        val deviceId: String,
        val deviceName: String,
        val protocolVersion: Int = PROTOCOL_VERSION,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("service", service)
            put("role", role)
            put("deviceId", deviceId)
            put("deviceName", deviceName)
            put("protocolVersion", protocolVersion)
        }
    }

    data class KnockRequest(
        val pcHosts: List<String>,
        val pcPort: Int,
    ) {
        companion object {
            fun fromJson(json: JSONObject): KnockRequest {
                val arr = json.optJSONArray("pcHosts") ?: JSONArray()
                val hosts = buildList {
                    for (i in 0 until arr.length()) {
                        val host = arr.optString(i).trim()
                        if (host.isNotEmpty()) add(host)
                    }
                }
                val port = json.optInt("pcPort", PC_PORT).takeIf { it in 1..65535 } ?: PC_PORT
                return KnockRequest(pcHosts = hosts, pcPort = port)
            }
        }
    }

    data class KnockResponse(
        val ok: Boolean = true,
        val androidPort: Int = ANDROID_PORT,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("ok", ok)
            put("androidPort", androidPort)
        }
    }

    data class UploadResponse(
        val ok: Boolean,
        val transferId: String,
        val savedPath: String,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("ok", ok)
            put("transferId", transferId)
            put("savedPath", savedPath)
        }

        companion object {
            fun fromJson(json: JSONObject): UploadResponse = UploadResponse(
                ok = json.optBoolean("ok", false),
                transferId = json.optString("transferId"),
                savedPath = json.optString("savedPath"),
            )
        }
    }

    data class OpenUrlResponse(
        val ok: Boolean,
        val url: String,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("ok", ok)
            put("url", url)
        }

        companion object {
            fun fromJson(json: JSONObject): OpenUrlResponse = OpenUrlResponse(
                ok = json.optBoolean("ok", false),
                url = json.optString("url"),
            )
        }
    }

    data class PhotoItem(
        val id: String,
        val name: String,
        val mimeType: String,
        val size: Long,
        val takenAt: Long,
        val width: Int,
        val height: Int,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("id", id)
            put("name", name)
            put("mimeType", mimeType)
            put("size", size)
            put("takenAt", takenAt)
            put("width", width)
            put("height", height)
        }
    }

    data class RecentPhotosResponse(
        val isMetered: Boolean,
        val items: List<PhotoItem>,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("isMetered", isMetered)
            put("items", JSONArray().apply {
                items.forEach { put(it.toJson()) }
            })
        }
    }

    // Phase 2 データモデル

    data class ClipboardSyncRequest(
        val kind: String,
        val text: String,
        val hash: String,
        val origin: String,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("kind", kind)
            put("text", text)
            put("hash", hash)
            put("origin", origin)
        }

        companion object {
            fun fromJson(json: JSONObject): ClipboardSyncRequest {
                val kind = json.optString("kind").trim().lowercase()
                val text = json.optString("text")
                val rawHash = json.optString("hash").trim().lowercase()
                val origin = json.optString("origin", ORIGIN_PC).trim().lowercase().ifEmpty { ORIGIN_PC }
                val effectiveHash = if (isValidFingerprint(rawHash)) rawHash else sha256Hex(text)
                return ClipboardSyncRequest(
                    kind = kind,
                    text = text,
                    hash = effectiveHash,
                    origin = origin,
                )
            }
        }
    }

    data class ClipboardSyncResponse(
        val ok: Boolean = true,
        val hash: String,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("ok", ok)
            put("hash", hash)
        }

        companion object {
            fun fromJson(json: JSONObject): ClipboardSyncResponse = ClipboardSyncResponse(
                ok = json.optBoolean("ok", false),
                hash = json.optString("hash").trim().lowercase(),
            )
        }
    }

    data class NotificationPostedPayload(
        val key: String,
        val packageName: String,
        val appName: String,
        val title: String,
        val text: String,
        val otpCode: String?,
        val canReply: Boolean,
        val postedAt: Long,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("type", "notification_posted")
            put("key", key)
            put("packageName", packageName)
            put("appName", appName)
            put("title", title)
            put("text", text)
            put("otpCode", otpCode ?: JSONObject.NULL)
            put("canReply", canReply)
            put("postedAt", postedAt)
        }
    }

    data class NotificationRemovedPayload(
        val key: String,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("type", "notification_removed")
            put("key", key)
        }
    }

    data class NotificationReplyRequest(
        val key: String,
        val text: String,
    ) {
        companion object {
            fun fromJson(json: JSONObject): NotificationReplyRequest = NotificationReplyRequest(
                key = json.optString("key").trim(),
                text = json.optString("text"),
            )
        }
    }

    sealed interface RemoteInputCommand {
        fun toJson(includeType: Boolean = true): JSONObject

        data class MouseMove(val dx: Int, val dy: Int) : RemoteInputCommand {
            override fun toJson(includeType: Boolean): JSONObject = JSONObject().apply {
                if (includeType) put("type", "remote_input")
                put("action", "mouse_move")
                put("dx", dx)
                put("dy", dy)
            }
        }

        data class MouseClick(
            val button: String = "left",
            val doubleClick: Boolean = false,
        ) : RemoteInputCommand {
            override fun toJson(includeType: Boolean): JSONObject = JSONObject().apply {
                if (includeType) put("type", "remote_input")
                put("action", "mouse_click")
                put("button", button)
                put("doubleClick", doubleClick)
            }
        }

        data class MouseButton(
            val button: String = "left",
            val down: Boolean,
        ) : RemoteInputCommand {
            override fun toJson(includeType: Boolean): JSONObject = JSONObject().apply {
                if (includeType) put("type", "remote_input")
                put("action", "mouse_button")
                put("button", if (button == "right" || button == "middle") button else "left")
                put("down", down)
            }
        }

        data class MouseScroll(val dx: Int = 0, val dy: Int) : RemoteInputCommand {
            override fun toJson(includeType: Boolean): JSONObject = JSONObject().apply {
                if (includeType) put("type", "remote_input")
                put("action", "mouse_scroll")
                put("dx", dx)
                put("dy", dy)
            }
        }

        data class TextInput(val text: String) : RemoteInputCommand {
            override fun toJson(includeType: Boolean): JSONObject = JSONObject().apply {
                if (includeType) put("type", "remote_input")
                put("action", "text_input")
                put("text", text)
            }
        }

        data class KeyPress(val key: String) : RemoteInputCommand {
            override fun toJson(includeType: Boolean): JSONObject = JSONObject().apply {
                if (includeType) put("type", "remote_input")
                put("action", "key_press")
                put("key", key)
            }
        }

        data class Media(val command: String) : RemoteInputCommand {
            override fun toJson(includeType: Boolean): JSONObject = JSONObject().apply {
                if (includeType) put("type", "remote_input")
                put("action", "media")
                put("command", command)
            }
        }

        data class Power(val command: String) : RemoteInputCommand {
            override fun toJson(includeType: Boolean): JSONObject = JSONObject().apply {
                if (includeType) put("type", "remote_input")
                put("action", "power")
                put("command", command)
            }
        }

        // 発表モード（スマホをレーザーポインターにする）
        /** ポインター開始。display は "external"（外部画面）または "primary"（メイン画面） */
        data class LaserStart(val display: String = "external") : RemoteInputCommand {
            override fun toJson(includeType: Boolean): JSONObject = JSONObject().apply {
                if (includeType) put("type", "remote_input")
                put("action", "laser_start")
                put("display", if (display == "primary") "primary" else "external")
            }
        }

        /** ポインター移動。画面の幅・高さに対する割合（-1〜1）。右が +dx、下が +dy */
        data class LaserMove(val dx: Float, val dy: Float) : RemoteInputCommand {
            override fun toJson(includeType: Boolean): JSONObject = JSONObject().apply {
                if (includeType) put("type", "remote_input")
                put("action", "laser_move")
                put("dx", dx.coerceIn(-1f, 1f).toDouble())
                put("dy", dy.coerceIn(-1f, 1f).toDouble())
            }
        }

        data object LaserStop : RemoteInputCommand {
            override fun toJson(includeType: Boolean): JSONObject = JSONObject().apply {
                if (includeType) put("type", "remote_input")
                put("action", "laser_stop")
            }
        }

        // Phase 3 拡張（正規化絶対座標 0.0..1.0）
        data class MouseAbsMove(val xRatio: Float, val yRatio: Float) : RemoteInputCommand {
            override fun toJson(includeType: Boolean): JSONObject = JSONObject().apply {
                if (includeType) put("type", "remote_input")
                put("action", "mouse_abs_move")
                put("xRatio", xRatio.coerceIn(0f, 1f).toDouble())
                put("yRatio", yRatio.coerceIn(0f, 1f).toDouble())
            }
        }

        data class MouseAbsClick(
            val xRatio: Float,
            val yRatio: Float,
            val button: String = "left",
            val doubleClick: Boolean = false,
        ) : RemoteInputCommand {
            override fun toJson(includeType: Boolean): JSONObject = JSONObject().apply {
                if (includeType) put("type", "remote_input")
                put("action", "mouse_abs_click")
                put("xRatio", xRatio.coerceIn(0f, 1f).toDouble())
                put("yRatio", yRatio.coerceIn(0f, 1f).toDouble())
                put("button", if (button == "right") "right" else "left")
                put("doubleClick", doubleClick)
            }
        }

        data class MouseDrag(
            val startXRatio: Float,
            val startYRatio: Float,
            val endXRatio: Float,
            val endYRatio: Float,
        ) : RemoteInputCommand {
            override fun toJson(includeType: Boolean): JSONObject = JSONObject().apply {
                if (includeType) put("type", "remote_input")
                put("action", "mouse_drag")
                put("startXRatio", startXRatio.coerceIn(0f, 1f).toDouble())
                put("startYRatio", startYRatio.coerceIn(0f, 1f).toDouble())
                put("endXRatio", endXRatio.coerceIn(0f, 1f).toDouble())
                put("endYRatio", endYRatio.coerceIn(0f, 1f).toDouble())
            }
        }
    }

    // Phase 3 データモデル（双方向リモート画面操作）

    /**
     * 第 8.1 節 バイナリ映像フレーム（width: uint32BE, height: uint32BE, jpegBytes）。
     */
    data class ScreenFrame(
        val width: Int,
        val height: Int,
        val jpegBytes: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ScreenFrame) return false
            return width == other.width &&
                height == other.height &&
                jpegBytes.contentEquals(other.jpegBytes)
        }

        override fun hashCode(): Int {
            var result = width
            result = 31 * result + height
            result = 31 * result + jpegBytes.contentHashCode()
            return result
        }
    }

    data class PhoneScreenControl(
        val action: String,
        val quality: String = SCREEN_QUALITY_NORMAL,
    ) {
        companion object {
            fun fromJson(json: JSONObject): PhoneScreenControl {
                val action = json.optString("action").trim().lowercase()
                val rawQuality = json.optString("quality", SCREEN_QUALITY_NORMAL).trim().lowercase()
                val quality = normalizeScreenQuality(rawQuality)
                return PhoneScreenControl(action = action, quality = quality)
            }
        }
    }

    data class PhoneScreenState(
        val active: Boolean,
        val width: Int = 0,
        val height: Int = 0,
        val reason: String? = null,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("type", "phone_screen_state")
            put("active", active)
            put("width", width.coerceAtLeast(0))
            put("height", height.coerceAtLeast(0))
            put("reason", reason ?: JSONObject.NULL)
        }
    }

    sealed interface PhoneControlCommand {
        data class Tap(val xRatio: Float, val yRatio: Float) : PhoneControlCommand

        data class LongPress(
            val xRatio: Float,
            val yRatio: Float,
            val durationMs: Long = 600L,
        ) : PhoneControlCommand

        data class Swipe(
            val startXRatio: Float,
            val startYRatio: Float,
            val endXRatio: Float,
            val endYRatio: Float,
            val durationMs: Long = 280L,
        ) : PhoneControlCommand

        data class GlobalAction(val command: String) : PhoneControlCommand

        data class TextInput(val text: String) : PhoneControlCommand

        companion object {
            private val ALLOWED_GLOBAL_ACTIONS = setOf(
                "back",
                "home",
                "recents",
                "notifications",
                "lock_screen",
            )

            fun fromJson(json: JSONObject): PhoneControlCommand? {
                val action = json.optString("action").trim().lowercase()
                return when (action) {
                    "tap" -> {
                        val x = json.optValidRatio("xRatio") ?: return null
                        val y = json.optValidRatio("yRatio") ?: return null
                        Tap(xRatio = x, yRatio = y)
                    }
                    "long_press" -> {
                        val x = json.optValidRatio("xRatio") ?: return null
                        val y = json.optValidRatio("yRatio") ?: return null
                        val duration = json.optLong("durationMs", 600L).coerceIn(100L, 5_000L)
                        LongPress(xRatio = x, yRatio = y, durationMs = duration)
                    }
                    "swipe" -> {
                        val sx = json.optValidRatio("startXRatio") ?: return null
                        val sy = json.optValidRatio("startYRatio") ?: return null
                        val ex = json.optValidRatio("endXRatio") ?: return null
                        val ey = json.optValidRatio("endYRatio") ?: return null
                        val duration = json.optLong("durationMs", 280L).coerceIn(50L, 5_000L)
                        Swipe(
                            startXRatio = sx,
                            startYRatio = sy,
                            endXRatio = ex,
                            endYRatio = ey,
                            durationMs = duration,
                        )
                    }
                    "global_action" -> {
                        val cmd = json.optString("command").trim().lowercase()
                        if (cmd !in ALLOWED_GLOBAL_ACTIONS) return null
                        GlobalAction(command = cmd)
                    }
                    "text_input" -> {
                        if (!json.has("text") || json.isNull("text")) return null
                        val text = json.optString("text")
                        if (text.isEmpty()) return null
                        TextInput(text = text)
                    }
                    else -> null
                }
            }
        }
    }

    data class PcScreenQuality(
        val quality: String,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("type", "pc_screen_quality")
            put("quality", normalizeScreenQuality(quality))
        }
    }

    data class DeviceStatusPayload(
        val batteryLevel: Int,
        val isCharging: Boolean,
        val ts: Long = System.currentTimeMillis(),
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("type", "device_status")
            put("batteryLevel", batteryLevel.coerceIn(0, 100))
            put("isCharging", isCharging)
            put("ts", ts)
        }
    }

    data class FindPhoneRequest(
        val action: String,
    ) {
        companion object {
            fun fromJson(json: JSONObject): FindPhoneRequest = FindPhoneRequest(
                action = json.optString("action").trim().lowercase(),
            )
        }
    }

    data class FindPhoneResponse(
        val ok: Boolean = true,
        val active: Boolean,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("ok", ok)
            put("active", active)
        }
    }

    // Phase 4 データモデル（シームレスカーソル・書類スキャナ）

    data class SeamlessCursorState(
        val active: Boolean,
        val side: String = CURSOR_SIDE_RIGHT,
    ) {
        companion object {
            fun fromJson(json: JSONObject): SeamlessCursorState = SeamlessCursorState(
                active = json.optBoolean("active", false),
                side = normalizeCursorSide(json.optString("side", CURSOR_SIDE_RIGHT)),
            )
        }
    }

    sealed interface SeamlessCursorEvent {
        data class Move(val dx: Int, val dy: Int) : SeamlessCursorEvent
        data class Click(val button: String = "left") : SeamlessCursorEvent
        data class Scroll(val dy: Int) : SeamlessCursorEvent
        data class TextInput(val text: String) : SeamlessCursorEvent
        data class Key(val key: String) : SeamlessCursorEvent

        companion object {
            private val ALLOWED_KEYS = setOf(
                "back",
                "home",
                "recents",
                "enter",
                "backspace",
            )

            fun fromJson(json: JSONObject): SeamlessCursorEvent? {
                val action = json.optString("action").trim().lowercase()
                return when (action) {
                    "move" -> {
                        val dx = json.optInt("dx", 0)
                        val dy = json.optInt("dy", 0)
                        Move(dx = dx, dy = dy)
                    }
                    "click" -> {
                        val rawButton = json.optString("button", "left").trim().lowercase()
                        val button = if (rawButton == "right") "right" else "left"
                        Click(button = button)
                    }
                    "scroll" -> {
                        val dy = json.optInt("dy", 0)
                        Scroll(dy = dy)
                    }
                    "text_input" -> {
                        if (!json.has("text") || json.isNull("text")) return null
                        val text = json.optString("text")
                        if (text.isEmpty()) return null
                        TextInput(text = text)
                    }
                    "key" -> {
                        val key = json.optString("key").trim().lowercase()
                        if (key !in ALLOWED_KEYS) return null
                        Key(key = key)
                    }
                    else -> null
                }
            }
        }
    }

    data class CameraScanRequest(
        val requestId: String,
        val mode: String = SCAN_MODE_PHOTO,
    ) {
        companion object {
            fun fromJson(json: JSONObject): CameraScanRequest? {
                val requestId = json.optString("requestId").trim()
                if (requestId.isEmpty()) return null
                val mode = normalizeScanMode(json.optString("mode", SCAN_MODE_PHOTO))
                return CameraScanRequest(requestId = requestId, mode = mode)
            }
        }
    }

    sealed interface WsInboundEvent {
        data class OpenUrl(val url: String) : WsInboundEvent
        data class Ping(val ts: Long) : WsInboundEvent
        data class Pong(val ts: Long) : WsInboundEvent
        data class ClipboardSync(
            val kind: String,
            val text: String,
            val hash: String,
            val origin: String,
            val ts: Long,
        ) : WsInboundEvent
        data class NotificationReply(val key: String, val text: String) : WsInboundEvent
        data class FindPhone(val action: String) : WsInboundEvent
        data class PhoneScreenControlEvent(val control: PhoneScreenControl) : WsInboundEvent
        data class PhoneControlEvent(val command: PhoneControlCommand) : WsInboundEvent
        data class SeamlessCursorStateEvent(val state: SeamlessCursorState) : WsInboundEvent
        data class SeamlessCursorEventInbound(val event: SeamlessCursorEvent) : WsInboundEvent
        data class CameraScanRequestEvent(val request: CameraScanRequest) : WsInboundEvent
        data class RemoteInputError(val message: String) : WsInboundEvent
        data class Unknown(val type: String) : WsInboundEvent
    }

    /**
     * `linkflow://pair?data=<base64url>` 形式のペアリング URI を解析・検証する。
     */
    fun parsePairingUri(rawInput: String): PairingPayload {
        val trimmed = rawInput.trim()
        require(trimmed.isNotEmpty()) { "ペアリングコードが空です" }

        val uri = runCatching { URI(trimmed) }.getOrElse {
            throw IllegalArgumentException("ペアリング URI の形式が不正です", it)
        }
        require(uri.scheme.equals("linkflow", ignoreCase = true) && uri.host.equals("pair", ignoreCase = true)) {
            "linkflow://pair?data=... 形式のコードを指定してください"
        }

        val dataParam = extractQueryParam(uri.rawQuery, "data")
            ?: throw IllegalArgumentException("ペアリングコードに data パラメータがありません")

        val decodedJson = runCatching {
            val bytes = Base64.getUrlDecoder().decode(dataParam)
            String(bytes, StandardCharsets.UTF_8)
        }.getOrElse {
            throw IllegalArgumentException("ペアリングデータの Base64URL デコードに失敗しました", it)
        }

        val json = runCatching { JSONObject(decodedJson) }.getOrElse {
            throw IllegalArgumentException("ペアリングデータの JSON 解析に失敗しました", it)
        }

        val version = json.optInt("v", -1)
        require(version == PROTOCOL_VERSION) {
            "未対応のプロトコルバージョンです: v=$version"
        }

        val pcId = json.optString("pcId").trim()
        val pcName = json.optString("pcName").trim()
        val pairToken = json.optString("pairToken").trim()
        val fingerprint = normalizeFingerprint(json.optString("certFingerprint"))
        val port = json.optInt("port", PC_PORT)

        require(pcId.isNotEmpty()) { "pcId が指定されていません" }
        require(pcName.isNotEmpty()) { "pcName が指定されていません" }
        require(pairToken.isNotEmpty()) { "pairToken が指定されていません" }
        require(port in 1..65535) { "ポート番号が不正です: $port" }
        require(isValidFingerprint(fingerprint)) {
            "証明書フィンガープリントの形式が不正です（64桁の16進数が必要です）"
        }

        val hostsArray = json.optJSONArray("hosts")
        val hosts = buildList {
            if (hostsArray != null) {
                for (i in 0 until hostsArray.length()) {
                    val h = hostsArray.optString(i).trim()
                    if (h.isNotEmpty() && h !in this) add(h)
                }
            }
        }
        val relayUrl = normalizeHttpUrl(json.optNullableString("relayUrl"))?.trimEnd('/')
        require(hosts.isNotEmpty() || relayUrl != null) {
            "接続先ホストまたは中継サーバー URL が指定されていません"
        }

        return PairingPayload(
            version = version,
            pcId = pcId,
            pcName = pcName,
            hosts = hosts,
            port = port,
            pairToken = pairToken,
            certFingerprint = fingerprint,
            relayUrl = relayUrl,
            relayPair = json.optBoolean("relayPair", false),
            pairProof = json.optInt("pairProof", 0) >= PairProof.VERSION,
        )
    }

    /**
     * URL が http:// または https:// スキームかつホスト部を持つか検証する。
     */
    fun isValidHttpUrl(rawUrl: String?): Boolean = normalizeHttpUrl(rawUrl) != null

    /**
     * 有効な http/https URL をトリムして返す。無効な場合は null。
     */
    fun normalizeHttpUrl(rawUrl: String?): String? {
        val candidate = rawUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val uri = runCatching { URI(candidate) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (uri.host.isNullOrBlank()) return null
        return candidate
    }

    fun normalizeFingerprint(raw: String): String =
        raw.trim().replace(":", "").lowercase()

    fun isValidFingerprint(fingerprint: String): Boolean =
        FINGERPRINT_REGEX.matches(normalizeFingerprint(fingerprint))

    fun buildHelloJson(
        deviceId: String,
        deviceName: String,
        transport: TransportType,
        isMetered: Boolean,
        androidPort: Int = ANDROID_PORT,
        lanIps: List<String> = emptyList(),
    ): String = JSONObject().apply {
        put("type", "hello")
        put("deviceId", deviceId)
        put("deviceName", deviceName)
        put("transport", transport.wireValue)
        put("isMetered", isMetered)
        put("androidPort", androidPort)
        if (lanIps.isNotEmpty()) put("lanIps", JSONArray(lanIps))
    }.toString()

    /** lanIps は中継・P2P の間だけ入れる。PC が同じ LAN にいると分かれば、直結へ戻すために呼びかけてくる */
    fun buildNetworkStatusJson(
        transport: TransportType,
        isMetered: Boolean,
        lanIps: List<String> = emptyList(),
    ): String = JSONObject().apply {
        put("type", "network_status")
        put("transport", transport.wireValue)
        put("isMetered", isMetered)
        if (lanIps.isNotEmpty()) put("lanIps", JSONArray(lanIps))
    }.toString()

    fun buildPhotoAddedJson(item: PhotoItem): String = JSONObject().apply {
        put("type", "photo_added")
        put("item", item.toJson())
    }.toString()

    /** nextPingInMs は「何も通信がなければ、次はこの時間後に送る」という予告。PC が切断に早く気づくために使う */
    fun buildPingJson(
        ts: Long = System.currentTimeMillis(),
        nextPingInMs: Long? = null,
    ): String = JSONObject().apply {
        put("type", "ping")
        put("ts", ts)
        if (nextPingInMs != null) put("nextPingInMs", nextPingInMs)
    }.toString()

    fun buildPongJson(ts: Long): String = JSONObject().apply {
        put("type", "pong")
        put("ts", ts)
    }.toString()

    // Phase 2 WebSocket ビルダー & SHA-256 ユーティリティ

    fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(StandardCharsets.UTF_8))

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun buildClipboardSyncJson(
        text: String,
        hash: String = sha256Hex(text),
        origin: String = ORIGIN_ANDROID,
        ts: Long = System.currentTimeMillis(),
    ): String = JSONObject().apply {
        put("type", "clipboard_sync")
        put("kind", CLIPBOARD_KIND_TEXT)
        put("text", text)
        put("hash", hash.trim().lowercase())
        put("origin", origin)
        put("ts", ts)
    }.toString()

    fun buildNotificationPostedJson(
        key: String,
        packageName: String,
        appName: String,
        title: String,
        text: String,
        otpCode: String?,
        canReply: Boolean,
        postedAt: Long,
    ): String = NotificationPostedPayload(
        key = key,
        packageName = packageName,
        appName = appName,
        title = title,
        text = text,
        otpCode = otpCode,
        canReply = canReply,
        postedAt = postedAt,
    ).toJson().toString()

    fun buildNotificationRemovedJson(key: String): String =
        NotificationRemovedPayload(key = key).toJson().toString()

    fun buildDeviceStatusJson(
        batteryLevel: Int,
        isCharging: Boolean,
        ts: Long = System.currentTimeMillis(),
    ): String = DeviceStatusPayload(
        batteryLevel = batteryLevel,
        isCharging = isCharging,
        ts = ts,
    ).toJson().toString()

    /** 発表モードの開始・終了。発表中は PC が通知を出さない */
    fun buildPresentationStateJson(active: Boolean): String = JSONObject().apply {
        put("type", "presentation_state")
        put("active", active)
    }.toString()

    fun buildRemoteInputJson(command: RemoteInputCommand): String =
        command.toJson(includeType = true).toString()

    // Phase 3 バイナリフレーム・WebSocket ビルダー

    fun normalizeScreenQuality(raw: String?): String =
        if (raw?.trim().equals(SCREEN_QUALITY_LOW, ignoreCase = true)) {
            SCREEN_QUALITY_LOW
        } else {
            SCREEN_QUALITY_NORMAL
        }

    /**
     * 第 8.1 節準拠で 8 バイト BigEndian ヘッダ（width, height）＋ JPEG バイト列をパックする。
     */
    fun packScreenFrame(width: Int, height: Int, jpegBytes: ByteArray): ByteArray {
        require(width in 1..MAX_SCREEN_DIMENSION) { "画面幅が不正です: $width" }
        require(height in 1..MAX_SCREEN_DIMENSION) { "画面高さが不正です: $height" }
        require(jpegBytes.isNotEmpty()) { "JPEG ペイロードが空です" }
        return ByteBuffer.allocate(SCREEN_FRAME_HEADER_BYTES + jpegBytes.size)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(width)
            .putInt(height)
            .put(jpegBytes)
            .array()
    }

    /**
     * 第 8.1 節準拠のバイナリフレームをデコードする。破損・不正ヘッダ時は null を返す。
     */
    fun unpackScreenFrame(bytes: ByteArray): ScreenFrame? {
        if (bytes.size <= SCREEN_FRAME_HEADER_BYTES) return null
        val header = ByteBuffer.wrap(bytes, 0, SCREEN_FRAME_HEADER_BYTES)
            .order(ByteOrder.BIG_ENDIAN)
        val rawWidth = header.int.toLong() and 0xFFFFFFFFL
        val rawHeight = header.int.toLong() and 0xFFFFFFFFL
        if (rawWidth !in 1L..MAX_SCREEN_DIMENSION.toLong() ||
            rawHeight !in 1L..MAX_SCREEN_DIMENSION.toLong()
        ) {
            return null
        }
        val payload = bytes.copyOfRange(SCREEN_FRAME_HEADER_BYTES, bytes.size)
        if (payload.isEmpty()) return null
        return ScreenFrame(
            width = rawWidth.toInt(),
            height = rawHeight.toInt(),
            jpegBytes = payload,
        )
    }

    fun buildPhoneScreenStateJson(
        active: Boolean,
        width: Int = 0,
        height: Int = 0,
        reason: String? = null,
    ): String = PhoneScreenState(
        active = active,
        width = width,
        height = height,
        reason = reason,
    ).toJson().toString()

    fun buildPcScreenQualityJson(quality: String): String =
        PcScreenQuality(quality = normalizeScreenQuality(quality)).toJson().toString()

    fun normalizeScanMode(raw: String?): String = when (raw?.trim()?.lowercase()) {
        SCAN_MODE_DOCUMENT_BW -> SCAN_MODE_DOCUMENT_BW
        SCAN_MODE_DOCUMENT_PDF -> SCAN_MODE_DOCUMENT_PDF
        else -> SCAN_MODE_PHOTO
    }

    fun normalizeCursorSide(raw: String?): String =
        if (raw?.trim().equals(CURSOR_SIDE_LEFT, ignoreCase = true)) {
            CURSOR_SIDE_LEFT
        } else {
            CURSOR_SIDE_RIGHT
        }

    fun parseWsInboundEvent(rawText: String): WsInboundEvent? {
        val json = runCatching { JSONObject(rawText) }.getOrNull() ?: return null
        return when (val type = json.optString("type")) {
            "open_url" -> WsInboundEvent.OpenUrl(json.optString("url"))
            "ping" -> WsInboundEvent.Ping(json.optLong("ts", System.currentTimeMillis()))
            "pong" -> WsInboundEvent.Pong(json.optLong("ts", System.currentTimeMillis()))
            "clipboard_sync" -> {
                val kind = json.optString("kind").trim().lowercase()
                val text = json.optString("text")
                val rawHash = json.optString("hash").trim().lowercase()
                val hash = if (isValidFingerprint(rawHash)) rawHash else sha256Hex(text)
                val origin = json.optString("origin", ORIGIN_PC).trim().lowercase()
                val ts = json.optLong("ts", System.currentTimeMillis())
                WsInboundEvent.ClipboardSync(
                    kind = kind,
                    text = text,
                    hash = hash,
                    origin = origin,
                    ts = ts,
                )
            }
            "notification_reply" -> WsInboundEvent.NotificationReply(
                key = json.optString("key").trim(),
                text = json.optString("text"),
            )
            "find_phone" -> WsInboundEvent.FindPhone(
                action = json.optString("action").trim().lowercase(),
            )
            "phone_screen_control" -> WsInboundEvent.PhoneScreenControlEvent(
                control = PhoneScreenControl.fromJson(json),
            )
            "phone_control" -> {
                val cmd = PhoneControlCommand.fromJson(json)
                if (cmd != null) WsInboundEvent.PhoneControlEvent(cmd) else WsInboundEvent.Unknown(type)
            }
            "seamless_cursor_state" -> WsInboundEvent.SeamlessCursorStateEvent(
                state = SeamlessCursorState.fromJson(json),
            )
            "seamless_cursor_event" -> {
                val ev = SeamlessCursorEvent.fromJson(json)
                if (ev != null) WsInboundEvent.SeamlessCursorEventInbound(ev) else WsInboundEvent.Unknown(type)
            }
            "camera_scan_request" -> {
                val req = CameraScanRequest.fromJson(json)
                if (req != null) WsInboundEvent.CameraScanRequestEvent(req) else WsInboundEvent.Unknown(type)
            }
            "remote_input_error" -> {
                val msg = json.optString("message").trim().ifEmpty { "PC 側でリモコン入力を実行できませんでした" }
                WsInboundEvent.RemoteInputError(message = msg)
            }
            else -> WsInboundEvent.Unknown(type)
        }
    }

    private fun extractQueryParam(rawQuery: String?, key: String): String? {
        if (rawQuery.isNullOrEmpty()) return null
        for (pair in rawQuery.split('&')) {
            val idx = pair.indexOf('=')
            val k = if (idx >= 0) pair.substring(0, idx) else pair
            if (URLDecoder.decode(k, "UTF-8") == key) {
                val v = if (idx >= 0) pair.substring(idx + 1) else ""
                return URLDecoder.decode(v, "UTF-8").takeIf { it.isNotEmpty() }
            }
        }
        return null
    }
}

private fun JSONObject.optNullableString(key: String): String? =
    if (!has(key) || isNull(key)) {
        null
    } else {
        optString(key).trim().takeIf { it.isNotEmpty() }
    }

private fun JSONObject.optValidRatio(key: String): Float? {
    if (!has(key) || isNull(key)) return null
    val raw = optDouble(key, Double.NaN)
    if (raw.isNaN() || raw.isInfinite()) return null
    return raw.toFloat().coerceIn(0f, 1f)
}
