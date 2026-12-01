package app.linkflow.android.data

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * LinkFlow 共通通信プロトコル（Phase 1 / v1）の定数・モデル・パーサ定義。
 * 仕様の正は linkflow/docs/protocol.md。
 */
object Protocol {
    const val SERVICE_NAME = "linkflow"
    const val ROLE_ANDROID = "android"
    const val PROTOCOL_VERSION = 1
    const val PC_PORT = 51820
    const val ANDROID_PORT = 51821
    const val MDNS_SERVICE_TYPE = "_linkflow._tcp."
    const val PING_INTERVAL_MS = 15_000L

    private val FINGERPRINT_REGEX = Regex("^[0-9a-f]{64}$")

    enum class TransportType(val wireValue: String, val displayLabel: String) {
        LAN("lan", "LAN（同一 Wi-Fi）"),
        TETHERING("tethering", "テザリング直結"),
        TAILSCALE("tailscale", "Tailscale"),
        DISCONNECTED("disconnected", "未接続"),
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
    )

    data class PairRequest(
        val pairToken: String,
        val deviceId: String,
        val deviceName: String,
        val androidPort: Int,
        val androidCertFingerprint: String,
        val tailscaleIp: String?,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("pairToken", pairToken)
            put("deviceId", deviceId)
            put("deviceName", deviceName)
            put("androidPort", androidPort)
            put("androidCertFingerprint", androidCertFingerprint)
            put("tailscaleIp", tailscaleIp ?: JSONObject.NULL)
        }
    }

    data class PairResponse(
        val authToken: String,
        val pcId: String,
        val pcName: String,
        val pcTailscaleIp: String?,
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
                    pcTailscaleIp = json.optNullableString("pcTailscaleIp"),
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
        val tailscaleIp: String?,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("ok", ok)
            put("androidPort", androidPort)
            put("tailscaleIp", tailscaleIp ?: JSONObject.NULL)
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

    sealed interface WsInboundEvent {
        data class OpenUrl(val url: String) : WsInboundEvent
        data class Ping(val ts: Long) : WsInboundEvent
        data class Pong(val ts: Long) : WsInboundEvent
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
            ?: throw IllegalArgumentException("接続先ホスト一覧がありません")
        val hosts = buildList {
            for (i in 0 until hostsArray.length()) {
                val h = hostsArray.optString(i).trim()
                if (h.isNotEmpty() && h !in this) add(h)
            }
        }
        require(hosts.isNotEmpty()) { "接続先ホストが1件も指定されていません" }

        return PairingPayload(
            version = version,
            pcId = pcId,
            pcName = pcName,
            hosts = hosts,
            port = port,
            pairToken = pairToken,
            certFingerprint = fingerprint,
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
        tailscaleIp: String?,
    ): String = JSONObject().apply {
        put("type", "hello")
        put("deviceId", deviceId)
        put("deviceName", deviceName)
        put("transport", transport.wireValue)
        put("isMetered", isMetered)
        put("androidPort", androidPort)
        put("tailscaleIp", tailscaleIp ?: JSONObject.NULL)
    }.toString()

    fun buildNetworkStatusJson(
        transport: TransportType,
        isMetered: Boolean,
        tailscaleIp: String?,
    ): String = JSONObject().apply {
        put("type", "network_status")
        put("transport", transport.wireValue)
        put("isMetered", isMetered)
        put("tailscaleIp", tailscaleIp ?: JSONObject.NULL)
    }.toString()

    fun buildPhotoAddedJson(item: PhotoItem): String = JSONObject().apply {
        put("type", "photo_added")
        put("item", item.toJson())
    }.toString()

    fun buildOpenUrlJson(url: String): String = JSONObject().apply {
        put("type", "open_url")
        put("url", url)
    }.toString()

    fun buildPingJson(ts: Long = System.currentTimeMillis()): String = JSONObject().apply {
        put("type", "ping")
        put("ts", ts)
    }.toString()

    fun buildPongJson(ts: Long): String = JSONObject().apply {
        put("type", "pong")
        put("ts", ts)
    }.toString()

    fun parseWsInboundEvent(rawText: String): WsInboundEvent? {
        val json = runCatching { JSONObject(rawText) }.getOrNull() ?: return null
        return when (val type = json.optString("type")) {
            "open_url" -> WsInboundEvent.OpenUrl(json.optString("url"))
            "ping" -> WsInboundEvent.Ping(json.optLong("ts", System.currentTimeMillis()))
            "pong" -> WsInboundEvent.Pong(json.optLong("ts", System.currentTimeMillis()))
            else -> WsInboundEvent.Unknown(type)
        }
    }

    private fun extractQueryParam(rawQuery: String?, key: String): String? {
        if (rawQuery.isNullOrEmpty()) return null
        for (pair in rawQuery.split('&')) {
            val idx = pair.indexOf('=')
            val k = if (idx >= 0) pair.substring(0, idx) else pair
            if (URLDecoder.decode(k, StandardCharsets.UTF_8) == key) {
                val v = if (idx >= 0) pair.substring(idx + 1) else ""
                return URLDecoder.decode(v, StandardCharsets.UTF_8).takeIf { it.isNotEmpty() }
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
