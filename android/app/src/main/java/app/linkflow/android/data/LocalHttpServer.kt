package app.linkflow.android.data

import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID
import javax.net.ssl.SSLServerSocketFactory

/**
 * Android 側ローカル HTTPS サーバー（ポートは版ごと。git 版 51821 / play 版 51822）。
 * /api/health を除く全エンドポイントで Authorization: Bearer <authToken> 認証を要求する。
 * 登録済みの全 PC のトークンを受け付け（定数時間で比較）、どの PC からかを特定して knock に伝える。
 */
class LocalHttpServer(
    port: Int = Protocol.ANDROID_PORT,
    private val sslServerSocketFactory: SSLServerSocketFactory? = null,
    /** 登録済みの全 PC の pcId → authToken */
    private val pcTokensProvider: () -> Map<String, String>,
    private val deviceIdProvider: () -> String,
    private val deviceNameProvider: () -> String,
    private val isMeteredProvider: () -> Boolean,
    private val photoProvider: PhotoProvider,
    private val onKnock: (pcId: String, pcHosts: List<String>, pcPort: Int, remoteIp: String?) -> Unit,
    private val onUpload: (
        transferId: String,
        fileName: String,
        mimeType: String,
        kind: Protocol.TransferKind,
        size: Long,
        inputStream: InputStream,
    ) -> Protocol.UploadResponse,
    private val onOpenUrl: (url: String) -> Unit,
    private val onClipboardText: ((text: String, hash: String, origin: String) -> String)? = null,
    private val onClipboardImage: ((pngBytes: ByteArray, hash: String?, origin: String) -> String)? = null,
    private val onNotificationReply: ((key: String, text: String) -> NotificationReplyOutcome)? = null,
    private val onFindPhone: ((action: String) -> Boolean)? = null,
    private val onPhoneScreenControl: ((Protocol.PhoneScreenControl) -> Boolean)? = null,
    private val onPhoneControlInput: ((Protocol.PhoneControlCommand) -> PhoneControlOutcome)? = null,
    private val onCameraScanRequest: ((Protocol.CameraScanRequest) -> Unit)? = null,
) : NanoHTTPD("0.0.0.0", port) {

    enum class NotificationReplyOutcome {
        SUCCESS,
        NOT_FOUND,
        FAILED,
    }

    enum class PhoneControlOutcome {
        SUCCESS,
        ACCESSIBILITY_DISABLED,
        FAILED,
    }

    companion object {
        private const val MAX_JSON_BODY_BYTES = 1024 * 1024
        private val PHOTO_THUMB_REGEX = Regex("^/api/photos/([^/]+)/thumb$")
        private val PHOTO_FULL_REGEX = Regex("^/api/photos/([^/]+)/full$")
    }

    fun startServer() {
        if (sslServerSocketFactory != null) {
            makeSecure(sslServerSocketFactory, resolveSafeTlsProtocols(sslServerSocketFactory))
        }
        start(SOCKET_READ_TIMEOUT, false)
    }

    private fun resolveSafeTlsProtocols(factory: SSLServerSocketFactory): Array<String> {
        val supported = runCatching {
            (factory.createServerSocket() as? javax.net.ssl.SSLServerSocket)?.use { socket ->
                socket.supportedProtocols.toSet()
            }
        }.getOrNull().orEmpty()
        val preferred = listOf("TLSv1.3", "TLSv1.2").filter { it in supported }
        return if (preferred.isNotEmpty()) preferred.toTypedArray() else arrayOf("TLSv1.2")
    }

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri.orEmpty()
        val method = session.method

        return try {
            // /api/health のみ無認証で許可
            if (method == Method.GET && uri == "/api/health") {
                return handleHealth()
            }

            val authorizedPcId = authenticatePc(session)
                ?: return jsonError(Response.Status.UNAUTHORIZED, "unauthorized")

            when {
                method == Method.POST && uri == "/api/knock" -> handleKnock(session, authorizedPcId)
                method == Method.POST && uri == "/api/upload" -> handleUpload(session)
                method == Method.POST && uri == "/api/open-url" -> handleOpenUrl(session)
                method == Method.POST && uri == "/api/clipboard" -> handleClipboard(session)
                method == Method.POST && uri == "/api/notifications/reply" -> handleNotificationReply(session)
                method == Method.POST && uri == "/api/find-phone" -> handleFindPhone(session)
                method == Method.POST && uri == "/api/screen/phone/control" -> handlePhoneScreenControl(session)
                method == Method.POST && uri == "/api/screen/phone/control-input" -> handlePhoneControlInput(session)
                method == Method.POST && uri == "/api/camera/scan" -> handleCameraScan(session)
                method == Method.GET && uri == "/api/photos/recent" -> handleRecentPhotos(session)
                method == Method.GET && PHOTO_THUMB_REGEX.matches(uri) -> {
                    val rawId = PHOTO_THUMB_REGEX.matchEntire(uri)!!.groupValues[1]
                    val photoId = decodeUrlComponent(rawId)
                    handlePhotoThumb(photoId)
                }
                method == Method.GET && PHOTO_FULL_REGEX.matches(uri) -> {
                    val rawId = PHOTO_FULL_REGEX.matchEntire(uri)!!.groupValues[1]
                    val photoId = decodeUrlComponent(rawId)
                    handlePhotoFull(photoId)
                }
                else -> jsonError(Response.Status.NOT_FOUND, "not_found")
            }
        } catch (e: IllegalArgumentException) {
            jsonError(Response.Status.BAD_REQUEST, e.message ?: "bad_request")
        } catch (e: Exception) {
            jsonError(Response.Status.INTERNAL_ERROR, "internal_error")
        }
    }

    private fun handleHealth(): Response {
        val payload = Protocol.HealthResponse(
            deviceId = deviceIdProvider(),
            deviceName = deviceNameProvider(),
        ).toJson()
        return jsonOk(payload)
    }

    private fun handleKnock(session: IHTTPSession, pcId: String): Response {
        val bodyText = readBodyText(session)
        val json = if (bodyText.isBlank()) JSONObject() else JSONObject(bodyText)
        val req = Protocol.KnockRequest.fromJson(json)
        val rawRemoteIp = session.remoteIpAddress?.trim()?.takeIf { it.isNotEmpty() }
        val remoteIp = normalizeRemoteIp(rawRemoteIp)
        val mergedHosts = buildList {
            req.pcHosts.forEach { if (it !in this) add(it) }
            if (remoteIp != null && remoteIp !in this) add(remoteIp)
        }
        onKnock(pcId, mergedHosts, req.pcPort, remoteIp)

        val port = listeningPort.takeIf { it > 0 } ?: Protocol.ANDROID_PORT
        val res = Protocol.KnockResponse(
            ok = true,
            androidPort = port,
        ).toJson()
        return jsonOk(res)
    }

    private fun handleUpload(session: IHTTPSession): Response {
        val headers = session.headers
        val transferId = headerIgnoreCase(headers, "x-transfer-id")?.trim().orEmpty()
            .ifEmpty { "tx-${System.currentTimeMillis()}" }
        val encodedFileName = headerIgnoreCase(headers, "x-file-name").orEmpty()
        val fileName = decodeUrlComponent(encodedFileName)
        val mimeType = headerIgnoreCase(headers, "x-mime-type")?.trim().orEmpty()
        val kind = Protocol.TransferKind.fromWire(headerIgnoreCase(headers, "x-transfer-kind"))
        val declaredSize = headerIgnoreCase(headers, "x-file-size")?.toLongOrNull() ?: -1L
        val contentLength = headerIgnoreCase(headers, "content-length")?.toLongOrNull()
            ?: declaredSize.takeIf { it >= 0L }
            ?: -1L

        val boundedStream: InputStream = if (contentLength >= 0L) {
            BoundedInputStream(session.inputStream, contentLength)
        } else {
            session.inputStream
        }

        val uploadResult = onUpload(
            transferId,
            fileName,
            mimeType,
            kind,
            contentLength,
            boundedStream,
        )

        // ストリーム境界がずれないよう未読分があれば破棄し、接続を明示的にクローズ
        if (contentLength >= 0L) {
            val drainBuf = ByteArray(4096)
            while (boundedStream.read(drainBuf) > 0) {
                // drain remaining bytes
            }
        }
        return jsonOk(uploadResult.toJson()).apply {
            addHeader("Connection", "close")
        }
    }

    private fun handleOpenUrl(session: IHTTPSession): Response {
        val bodyText = readBodyText(session)
        val json = runCatching { JSONObject(bodyText) }.getOrNull()
            ?: return jsonError(Response.Status.BAD_REQUEST, "invalid_json")
        val normalizedUrl = Protocol.normalizeHttpUrl(json.optString("url"))
            ?: return jsonError(Response.Status.BAD_REQUEST, "invalid_url")

        onOpenUrl(normalizedUrl)
        return jsonOk(Protocol.OpenUrlResponse(ok = true, url = normalizedUrl).toJson())
    }

    private fun handleClipboard(session: IHTTPSession): Response {
        val contentType = headerIgnoreCase(session.headers, "content-type")
            ?.substringBefore(';')
            ?.trim()
            ?.lowercase()
            .orEmpty()

        return if (contentType == "image/png") {
            val contentLength = headerIgnoreCase(session.headers, "content-length")?.toIntOrNull() ?: -1
            if (contentLength <= 0) {
                return jsonError(Response.Status.BAD_REQUEST, "empty_image_payload")
            }
            if (contentLength > Protocol.MAX_CLIPBOARD_IMAGE_BYTES) {
                return jsonError(Response.Status.BAD_REQUEST, "payload_too_large")
            }
            val pngBytes = readExactBytes(session.inputStream, contentLength)
            if (pngBytes.size != contentLength) {
                return jsonError(Response.Status.BAD_REQUEST, "incomplete_payload")
            }
            val headerHash = headerIgnoreCase(session.headers, "x-clipboard-hash")
                ?.trim()?.lowercase()?.takeIf { Protocol.isValidFingerprint(it) }
            val origin = headerIgnoreCase(session.headers, "x-clipboard-origin")
                ?.trim()?.lowercase()?.ifEmpty { Protocol.ORIGIN_PC } ?: Protocol.ORIGIN_PC
            val computedHash = onClipboardImage?.invoke(pngBytes, headerHash, origin)
                ?: headerHash
                ?: Protocol.sha256Hex(pngBytes)
            jsonOk(Protocol.ClipboardSyncResponse(ok = true, hash = computedHash).toJson())
        } else {
            val bodyText = readBodyText(session)
            val json = runCatching { JSONObject(bodyText) }.getOrNull()
                ?: return jsonError(Response.Status.BAD_REQUEST, "invalid_json")
            val req = Protocol.ClipboardSyncRequest.fromJson(json)
            if (req.kind != Protocol.CLIPBOARD_KIND_TEXT) {
                return jsonError(Response.Status.BAD_REQUEST, "unsupported_clipboard_kind")
            }
            if (req.text.toByteArray(StandardCharsets.UTF_8).size > Protocol.MAX_CLIPBOARD_TEXT_BYTES) {
                return jsonError(Response.Status.BAD_REQUEST, "payload_too_large")
            }
            val resolvedHash = onClipboardText?.invoke(req.text, req.hash, req.origin) ?: req.hash
            jsonOk(Protocol.ClipboardSyncResponse(ok = true, hash = resolvedHash).toJson())
        }
    }

    private fun handleNotificationReply(session: IHTTPSession): Response {
        val bodyText = readBodyText(session)
        val json = runCatching { JSONObject(bodyText) }.getOrNull()
            ?: return jsonError(Response.Status.BAD_REQUEST, "invalid_json")
        val req = Protocol.NotificationReplyRequest.fromJson(json)
        if (req.key.isEmpty() || req.text.isBlank()) {
            return jsonError(Response.Status.BAD_REQUEST, "invalid_reply_request")
        }
        val outcome = onNotificationReply?.invoke(req.key, req.text) ?: NotificationReplyOutcome.NOT_FOUND
        return when (outcome) {
            NotificationReplyOutcome.SUCCESS -> jsonOk(JSONObject().put("ok", true))
            NotificationReplyOutcome.NOT_FOUND -> jsonError(Response.Status.NOT_FOUND, "notification_not_found")
            NotificationReplyOutcome.FAILED -> jsonError(Response.Status.BAD_REQUEST, "reply_failed")
        }
    }

    private fun handleFindPhone(session: IHTTPSession): Response {
        val bodyText = readBodyText(session)
        val json = runCatching { JSONObject(bodyText) }.getOrNull()
            ?: return jsonError(Response.Status.BAD_REQUEST, "invalid_json")
        val req = Protocol.FindPhoneRequest.fromJson(json)
        if (req.action != Protocol.FIND_PHONE_START && req.action != Protocol.FIND_PHONE_STOP) {
            return jsonError(Response.Status.BAD_REQUEST, "invalid_action")
        }
        val active = onFindPhone?.invoke(req.action) ?: (req.action == Protocol.FIND_PHONE_START)
        return jsonOk(Protocol.FindPhoneResponse(ok = true, active = active).toJson())
    }

    private fun handlePhoneScreenControl(session: IHTTPSession): Response {
        val bodyText = readBodyText(session)
        val json = runCatching { JSONObject(bodyText) }.getOrNull()
            ?: return jsonError(Response.Status.BAD_REQUEST, "invalid_json")
        val req = Protocol.PhoneScreenControl.fromJson(json)
        if (req.action != Protocol.SCREEN_CONTROL_START && req.action != Protocol.SCREEN_CONTROL_STOP) {
            return jsonError(Response.Status.BAD_REQUEST, "invalid_action")
        }
        val active = onPhoneScreenControl?.invoke(req) ?: false
        return jsonOk(
            JSONObject()
                .put("ok", true)
                .put("active", active),
        )
    }

    private fun handlePhoneControlInput(session: IHTTPSession): Response {
        val bodyText = readBodyText(session)
        val json = runCatching { JSONObject(bodyText) }.getOrNull()
            ?: return jsonError(Response.Status.BAD_REQUEST, "invalid_json")
        val cmd = Protocol.PhoneControlCommand.fromJson(json)
            ?: return jsonError(Response.Status.BAD_REQUEST, "invalid_phone_control_command")
        val outcome = onPhoneControlInput?.invoke(cmd) ?: PhoneControlOutcome.ACCESSIBILITY_DISABLED
        return when (outcome) {
            PhoneControlOutcome.SUCCESS -> jsonOk(JSONObject().put("ok", true))
            PhoneControlOutcome.ACCESSIBILITY_DISABLED -> jsonError(Response.Status.CONFLICT, "accessibility_disabled")
            PhoneControlOutcome.FAILED -> jsonError(Response.Status.BAD_REQUEST, "phone_control_failed")
        }
    }

    private fun handleCameraScan(session: IHTTPSession): Response {
        val bodyText = readBodyText(session)
        val json = if (bodyText.isBlank()) {
            JSONObject()
        } else {
            runCatching { JSONObject(bodyText) }.getOrNull()
                ?: return jsonError(Response.Status.BAD_REQUEST, "invalid_json")
        }
        val requestId = json.optString("requestId").trim().ifEmpty { UUID.randomUUID().toString() }
        val mode = Protocol.normalizeScanMode(json.optString("mode", Protocol.SCAN_MODE_PHOTO))
        val request = Protocol.CameraScanRequest(requestId = requestId, mode = mode)
        onCameraScanRequest?.invoke(request)
        return jsonOk(
            JSONObject()
                .put("ok", true)
                .put("requestId", request.requestId),
        )
    }

    private fun handleRecentPhotos(session: IHTTPSession): Response {
        val limit = session.parameters["limit"]?.firstOrNull()?.toIntOrNull()?.coerceIn(1, 100) ?: 24
        val items = photoProvider.getRecentPhotos(limit)
        val res = Protocol.RecentPhotosResponse(
            isMetered = isMeteredProvider(),
            items = items,
        ).toJson()
        return jsonOk(res)
    }

    private fun handlePhotoThumb(photoId: String): Response {
        val bytes = photoProvider.loadThumbnailJpeg(photoId, 320)
            ?: return jsonError(Response.Status.NOT_FOUND, "photo_not_found")
        return newFixedLengthResponse(
            Response.Status.OK,
            "image/jpeg",
            ByteArrayInputStream(bytes),
            bytes.size.toLong(),
        )
    }

    private fun handlePhotoFull(photoId: String): Response {
        val (item, stream) = photoProvider.openOriginalPhoto(photoId)
            ?: return jsonError(Response.Status.NOT_FOUND, "photo_not_found")
        return if (item.size > 0L) {
            newFixedLengthResponse(Response.Status.OK, item.mimeType, stream, item.size)
        } else {
            newChunkedResponse(Response.Status.OK, item.mimeType, stream)
        }
    }

    /**
     * Bearer トークンから送ってきた PC の pcId を返す（認証できなければ null）。
     * 全 PC のトークンを打ち切らずに定数時間で比較する。
     */
    private fun authenticatePc(session: IHTTPSession): String? {
        val authHeader = headerIgnoreCase(session.headers, "authorization") ?: return null
        val prefix = "Bearer "
        if (!authHeader.startsWith(prefix, ignoreCase = true)) return null
        val provided = authHeader.substring(prefix.length).trim()
        if (provided.isEmpty()) return null
        val providedBytes = provided.toByteArray(StandardCharsets.UTF_8)
        var matched: String? = null
        for ((pcId, token) in pcTokensProvider()) {
            val expected = token.trim().toByteArray(StandardCharsets.UTF_8)
            val same = expected.isNotEmpty() && MessageDigest.isEqual(providedBytes, expected)
            if (same && matched == null) matched = pcId
        }
        return matched
    }

    private fun readBodyText(session: IHTTPSession): String {
        val length = headerIgnoreCase(session.headers, "content-length")?.toIntOrNull() ?: 0
        if (length <= 0) return ""
        require(length <= MAX_JSON_BODY_BYTES) { "payload_too_large" }
        val buf = readExactBytes(session.inputStream, length)
        return String(buf, StandardCharsets.UTF_8)
    }

    private fun readExactBytes(input: InputStream, length: Int): ByteArray {
        val buf = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(buf, offset, length - offset)
            if (read <= 0) break
            offset += read
        }
        return if (offset == length) buf else buf.copyOf(offset)
    }

    private fun headerIgnoreCase(headers: Map<String, String>, key: String): String? {
        headers[key]?.let { return it }
        val lower = key.lowercase()
        headers[lower]?.let { return it }
        return headers.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value
    }

    private fun decodeUrlComponent(raw: String): String =
        runCatching { URLDecoder.decode(raw, StandardCharsets.UTF_8.name()) }.getOrDefault(raw)

    private fun normalizeRemoteIp(rawIp: String?): String? {
        val trimmed = rawIp?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return if (trimmed.startsWith("::ffff:", ignoreCase = true)) {
            trimmed.substring(7)
        } else {
            trimmed
        }
    }

    private fun jsonOk(json: JSONObject): Response =
        newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", json.toString())

    private fun jsonError(status: Response.Status, error: String): Response =
        newFixedLengthResponse(
            status,
            "application/json; charset=utf-8",
            JSONObject().put("error", error).toString(),
        ).apply {
            // 未消費のリクエストボディが残っていても Keep-Alive を汚染しないよう明示的に切断する
            addHeader("Connection", "close")
        }

    private class BoundedInputStream(
        private val delegate: InputStream,
        private var remaining: Long,
    ) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0L) return -1
            val b = delegate.read()
            if (b >= 0) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0L) return -1
            val toRead = minOf(len.toLong(), remaining).toInt()
            val n = delegate.read(b, off, toRead)
            if (n > 0) remaining -= n
            return n
        }
    }
}
