package app.linkflow.android.data

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * クラウド中継（Relay）向けの鍵導出・AES-256-GCM E2E 暗号化/復号・内部フレーム変換。
 * PC 側 (pc/electron/relayCrypto.ts) とバイナリレベルで 100% 互換。
 */
object RelayCrypto {

    const val PROTOCOL_VERSION: Byte = 0x01
    const val DIR_PC_TO_ANDROID: Byte = 0x00
    const val DIR_ANDROID_TO_PC: Byte = 0x01

    const val FRAME_WS_JSON: Byte = 0x01
    const val FRAME_PC_SCREEN_CTRL: Byte = 0x02
    const val FRAME_PC_SCREEN_FRAME: Byte = 0x03
    const val FRAME_HTTP_REQ_START: Byte = 0x10
    const val FRAME_HTTP_REQ_CHUNK: Byte = 0x11
    const val FRAME_HTTP_REQ_END: Byte = 0x12
    const val FRAME_HTTP_RES_START: Byte = 0x13
    const val FRAME_HTTP_RES_CHUNK: Byte = 0x14
    const val FRAME_HTTP_RES_END: Byte = 0x15
    const val FRAME_HTTP_ERR: Byte = 0x16

    const val MAX_HTTP_CHUNK_BYTES = 512 * 1024

    private const val HEADER_BYTES = 2
    private const val SESSION_PREFIX_BYTES = 4
    private const val COUNTER_BYTES = 8
    private const val NONCE_BYTES = SESSION_PREFIX_BYTES + COUNTER_BYTES // 12 bytes
    private const val GCM_TAG_BYTES = 16
    private const val GCM_TAG_BITS = 128
    private const val MIN_PACKET_BYTES = HEADER_BYTES + NONCE_BYTES + GCM_TAG_BYTES
    private const val MAX_TRACKED_SESSIONS = 32

    private val AUTH_TOKEN_REGEX = Regex("^[0-9a-f]{64}$")
    private val secureRandom = SecureRandom()

    data class RelayKeys(
        val roomId: String,
        val authProof: String,
        val e2eKey: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is RelayKeys) return false
            return roomId == other.roomId &&
                authProof == other.authProof &&
                e2eKey.contentEquals(other.e2eKey)
        }

        override fun hashCode(): Int {
            var result = roomId.hashCode()
            result = 31 * result + authProof.hashCode()
            result = 31 * result + e2eKey.contentHashCode()
            return result
        }
    }

    data class RelayFrame(
        val type: Byte,
        val payload: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is RelayFrame) return false
            return type == other.type && payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int {
            var result = type.toInt()
            result = 31 * result + payload.contentHashCode()
            return result
        }
    }

    data class HttpChunkPayload(
        val id: String,
        val data: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is HttpChunkPayload) return false
            return id == other.id && data.contentEquals(other.data)
        }

        override fun hashCode(): Int {
            var result = id.hashCode()
            result = 31 * result + data.contentHashCode()
            return result
        }
    }

    /**
     * 64 桁 hex の authToken から roomId / authProof / e2eKey を導出する。
     */
    fun deriveKeys(authTokenHex: String): RelayKeys {
        val normalized = authTokenHex.trim().lowercase()
        require(AUTH_TOKEN_REGEX.matches(normalized)) {
            "authToken は 64 桁の 16 進数である必要があります"
        }
        val authTokenBytes = hexToBytes(normalized)

        val roomId = hmacSha256(
            key = authTokenBytes,
            data = "linkflow-relay-room-v1".toByteArray(StandardCharsets.UTF_8),
        ).toHex()

        val authProof = hmacSha256(
            key = authTokenBytes,
            data = "linkflow-relay-auth-v1".toByteArray(StandardCharsets.UTF_8),
        ).toHex()

        // RFC 5869 HKDF-SHA256 1 ブロック: Extract -> Expand
        val prk = hmacSha256(
            key = "linkflow-e2e-v1".toByteArray(StandardCharsets.UTF_8),
            data = authTokenBytes,
        )
        val infoPlusCounter = "aes-256-gcm".toByteArray(StandardCharsets.UTF_8) + byteArrayOf(0x01)
        val e2eKey = hmacSha256(key = prk, data = infoPlusCounter)

        return RelayKeys(
            roomId = roomId,
            authProof = authProof,
            e2eKey = e2eKey,
        )
    }

    fun packFrame(type: Byte, payload: ByteArray): ByteArray {
        val out = ByteArray(1 + payload.size)
        out[0] = type
        payload.copyInto(out, destinationOffset = 1)
        return out
    }

    fun unpackFrame(bytes: ByteArray): RelayFrame {
        require(bytes.isNotEmpty()) { "内部フレームが空です" }
        return RelayFrame(
            type = bytes[0],
            payload = bytes.copyOfRange(1, bytes.size),
        )
    }

    fun packHttpChunkFrame(type: Byte, requestId: String, chunk: ByteArray): ByteArray {
        val idBytes = requestId.toByteArray(StandardCharsets.UTF_8)
        require(idBytes.size in 1..255) { "HTTP チャンクの requestId 長が不正です: ${idBytes.size}" }
        require(chunk.size <= MAX_HTTP_CHUNK_BYTES) { "HTTP チャンクサイズが上限を超えています: ${chunk.size}" }

        val out = ByteArray(1 + 1 + idBytes.size + chunk.size)
        out[0] = type
        out[1] = idBytes.size.toByte()
        idBytes.copyInto(out, destinationOffset = 2)
        chunk.copyInto(out, destinationOffset = 2 + idBytes.size)
        return out
    }

    fun unpackHttpChunkPayload(payload: ByteArray): HttpChunkPayload {
        require(payload.isNotEmpty()) { "HTTP チャンクペイロードが空です" }
        val idLen = payload[0].toInt() and 0xFF
        require(idLen > 0 && payload.size >= 1 + idLen) { "HTTP チャンクの idLen が不正です" }
        val id = String(payload, 1, idLen, StandardCharsets.UTF_8)
        val data = payload.copyOfRange(1 + idLen, payload.size)
        return HttpChunkPayload(id = id, data = data)
    }

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        require(clean.length % 2 == 0) { "16 進数文字列の長さが偶数ではありません" }
        return ByteArray(clean.length / 2) { i ->
            val hi = Character.digit(clean[i * 2], 16)
            val lo = Character.digit(clean[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "不正な 16 進文字が含まれています" }
            ((hi shl 4) or lo).toByte()
        }
    }

    fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    internal fun randomSessionPrefix(): ByteArray =
        ByteArray(SESSION_PREFIX_BYTES).also { secureRandom.nextBytes(it) }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    /**
     * セッションごとの AES-256-GCM 暗号化/復号およびリプレイ防止を担うステートフル暗号器。
     */
    class RelayCipher(
        e2eKey: ByteArray,
        private val outboundDirection: Byte = DIR_ANDROID_TO_PC,
        private val inboundDirection: Byte = DIR_PC_TO_ANDROID,
        sessionPrefix: ByteArray = randomSessionPrefix(),
    ) {
        private val keySpec: SecretKeySpec
        private val sessionPrefix: ByteArray
        private val lock = Any()
        private var sendCounter: ULong = 0UL
        private val lastCounters = LinkedHashMap<String, ULong>()

        init {
            require(e2eKey.size == 32) { "e2eKey は 32 バイトである必要があります" }
            require(sessionPrefix.size == SESSION_PREFIX_BYTES) {
                "sessionPrefix は $SESSION_PREFIX_BYTES バイトである必要があります"
            }
            require(outboundDirection == DIR_PC_TO_ANDROID || outboundDirection == DIR_ANDROID_TO_PC) {
                "送信方向が不正です"
            }
            require(inboundDirection == DIR_PC_TO_ANDROID || inboundDirection == DIR_ANDROID_TO_PC) {
                "受信方向が不正です"
            }
            this.keySpec = SecretKeySpec(e2eKey.copyOf(), "AES")
            this.sessionPrefix = sessionPrefix.copyOf()
        }

        fun encrypt(plaintext: ByteArray): ByteArray {
            val nonce = synchronized(lock) {
                sendCounter += 1UL
                buildNonce(sessionPrefix, sendCounter)
            }
            return encryptWithNonce(outboundDirection, nonce, plaintext)
        }

        internal fun encryptWithNonce(
            direction: Byte,
            nonce: ByteArray,
            plaintext: ByteArray,
        ): ByteArray {
            require(nonce.size == NONCE_BYTES) { "nonce は $NONCE_BYTES バイトである必要があります" }
            val header = byteArrayOf(PROTOCOL_VERSION, direction)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(GCM_TAG_BITS, nonce))
            cipher.updateAAD(header)
            val ctAndTag = cipher.doFinal(plaintext)

            val packet = ByteArray(HEADER_BYTES + NONCE_BYTES + ctAndTag.size)
            packet[0] = header[0]
            packet[1] = header[1]
            nonce.copyInto(packet, destinationOffset = HEADER_BYTES)
            ctAndTag.copyInto(packet, destinationOffset = HEADER_BYTES + NONCE_BYTES)
            return packet
        }

        fun decrypt(packet: ByteArray): ByteArray {
            if (packet.size < MIN_PACKET_BYTES) {
                throw SecurityException("パケット長が不足しています: ${packet.size}")
            }
            if (packet[0] != PROTOCOL_VERSION) {
                throw SecurityException("未対応の E2E バージョンです: ${packet[0]}")
            }
            if (packet[1] != inboundDirection) {
                throw SecurityException("パケットの方向が不正です: ${packet[1]}")
            }

            val header = packet.copyOfRange(0, HEADER_BYTES)
            val nonce = packet.copyOfRange(HEADER_BYTES, HEADER_BYTES + NONCE_BYTES)
            val prefixHex = nonce.copyOfRange(0, SESSION_PREFIX_BYTES).toHex()
            val counter = readULongBigEndian(nonce, SESSION_PREFIX_BYTES)
            if (counter == 0UL) {
                throw SecurityException("カウンタ 0 は拒否されます")
            }

            synchronized(lock) {
                val last = lastCounters[prefixHex] ?: 0UL
                if (counter <= last) {
                    throw SecurityException("リプレイまたは古いカウンタを検出しました")
                }
            }

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(GCM_TAG_BITS, nonce))
            cipher.updateAAD(header)
            val plaintext = cipher.doFinal(
                packet,
                HEADER_BYTES + NONCE_BYTES,
                packet.size - HEADER_BYTES - NONCE_BYTES,
            )

            // 復号・認証タグ検証が成功したパケットだけカウンタを更新する
            synchronized(lock) {
                val last = lastCounters[prefixHex] ?: 0UL
                if (counter <= last) {
                    throw SecurityException("リプレイまたは古いカウンタを検出しました")
                }
                if (lastCounters.size >= MAX_TRACKED_SESSIONS && !lastCounters.containsKey(prefixHex)) {
                    val oldestKey = lastCounters.keys.firstOrNull()
                    if (oldestKey != null) lastCounters.remove(oldestKey)
                }
                lastCounters[prefixHex] = counter
            }

            return plaintext
        }

        private fun buildNonce(prefix: ByteArray, counter: ULong): ByteArray {
            val out = ByteArray(NONCE_BYTES)
            prefix.copyInto(out, destinationOffset = 0)
            ByteBuffer.wrap(out, SESSION_PREFIX_BYTES, COUNTER_BYTES)
                .order(ByteOrder.BIG_ENDIAN)
                .putLong(counter.toLong())
            return out
        }

        private fun readULongBigEndian(bytes: ByteArray, offset: Int): ULong {
            val signed = ByteBuffer.wrap(bytes, offset, COUNTER_BYTES)
                .order(ByteOrder.BIG_ENDIAN)
                .long
            return signed.toULong()
        }
    }
}
