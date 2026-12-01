package app.linkflow.android.data

import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import javax.net.ssl.SSLServerSocketFactory

/**
 * Android 側ローカル HTTPS サーバー（既定ポート 51821）。
 * /api/health を除く全エンドポイントで Authorization: Bearer <authToken> 認証を要求する。
 */
class LocalHttpServer(
    port: Int = Protocol.ANDROID_PORT,
    private val sslServerSocketFactory: SSLServerSocketFactory? = null,
    private val authTokenProvider: () -> String?,
    private val deviceIdProvider: () -> String,
    private val deviceNameProvider: () -> String,
    private val tailscaleIpProvider: () -> String?,
    private val isMeteredProvider: () -> Boolean,
    private val photoProvider: PhotoProvider,
    private val onKnock: (pcHosts: List<String>, pcPort: Int, remoteIp: String?) -> Unit,
    private val onUpload: (
        transferId: String,
        fileName: String,
        mimeType: String,
        kind: Protocol.TransferKind,
        size: Long,
        inputStream: InputStream,
    ) -> Protocol.UploadResponse,
    private val onOpenUrl: (url: String) -> Unit,
) : NanoHTTPD("0.0.0.0", port) {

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

            if (!isAuthorized(session)) {
                return jsonError(Response.Status.UNAUTHORIZED, "unauthorized")
            }

            when {
                method == Method.POST && uri == "/api/knock" -> handleKnock(session)
                method == Method.POST && uri == "/api/upload" -> handleUpload(session)
                method == Method.POST && uri == "/api/open-url" -> handleOpenUrl(session)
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

    private fun handleKnock(session: IHTTPSession): Response {
        val bodyText = readBodyText(session)
        val json = if (bodyText.isBlank()) JSONObject() else JSONObject(bodyText)
        val req = Protocol.KnockRequest.fromJson(json)
        val rawRemoteIp = session.remoteIpAddress?.trim()?.takeIf { it.isNotEmpty() }
        val remoteIp = normalizeRemoteIp(rawRemoteIp)
        val mergedHosts = buildList {
            req.pcHosts.forEach { if (it !in this) add(it) }
            if (remoteIp != null && remoteIp !in this) add(remoteIp)
        }
        onKnock(mergedHosts, req.pcPort, remoteIp)

        val port = listeningPort.takeIf { it > 0 } ?: Protocol.ANDROID_PORT
        val res = Protocol.KnockResponse(
            ok = true,
            androidPort = port,
            tailscaleIp = tailscaleIpProvider(),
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

    private fun isAuthorized(session: IHTTPSession): Boolean {
        val expected = authTokenProvider()?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val authHeader = headerIgnoreCase(session.headers, "authorization") ?: return false
        val prefix = "Bearer "
        if (!authHeader.startsWith(prefix, ignoreCase = true)) return false
        val provided = authHeader.substring(prefix.length).trim()
        if (provided.isEmpty()) return false
        return MessageDigest.isEqual(
            provided.toByteArray(StandardCharsets.UTF_8),
            expected.toByteArray(StandardCharsets.UTF_8),
        )
    }

    private fun readBodyText(session: IHTTPSession): String {
        val length = headerIgnoreCase(session.headers, "content-length")?.toIntOrNull() ?: 0
        if (length <= 0) return ""
        require(length <= MAX_JSON_BODY_BYTES) { "payload_too_large" }
        val buf = ByteArray(length)
        var offset = 0
        val input = session.inputStream
        while (offset < length) {
            val read = input.read(buf, offset, length - offset)
            if (read <= 0) break
            offset += read
        }
        return String(buf, 0, offset, StandardCharsets.UTF_8)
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
