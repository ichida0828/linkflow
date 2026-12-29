package app.linkflow.android.data

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * クラウド中継（Relay）向けの鍵導出・HELLO ハンドシェイク・AES-256-GCM E2E 暗号化/復号・内部フレーム変換。
 * PC 側 (pc/electron/relayCrypto.ts) とバイナリレベルで 100% 互換（プロトコル v2）。
 */
object RelayCrypto {

    const val PROTOCOL_VERSION: Byte = 0x02
    const val DIR_PC_TO_ANDROID: Byte = 0x00
    const val DIR_ANDROID_TO_PC: Byte = 0x01

    /** HELLO パケットの種別バイト（ヘッダ 2 バイト目） */
    const val HELLO_TYPE: Byte = 0xF0.toByte()
    const val ROLE_PC: Byte = 0x00
    const val ROLE_ANDROID: Byte = 0x01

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

    /** WebRTC P2P のシグナリング（UTF-8 JSON）。常に中継経由でだけ送受信する（docs/protocol.md 13 節） */
    const val FRAME_WEBRTC_SIGNAL: Byte = 0x20

    const val MAX_HTTP_CHUNK_BYTES = 512 * 1024

    private const val HEADER_BYTES = 2
    private const val COUNTER_BYTES = 8
    private const val NONCE_BYTES = 12
    private const val GCM_TAG_BYTES = 16
    private const val GCM_TAG_BITS = 128
    private const val MIN_PACKET_BYTES = HEADER_BYTES + NONCE_BYTES + GCM_TAG_BYTES

    /** 接続ごとのランダム nonce 長 */
    const val SESSION_NONCE_BYTES = 32
    private const val HELLO_MAC_BYTES = 32

    /** HELLO パケット長: 2(ヘッダ) + 1(role) + 32 + 32 + 32(MAC) = 99（MAC 対象は先頭 67 bytes） */
    const val HELLO_PACKET_BYTES = 3 + SESSION_NONCE_BYTES * 2 + HELLO_MAC_BYTES
    private const val HELLO_MAC_INPUT_BYTES = HELLO_PACKET_BYTES - HELLO_MAC_BYTES

    private val AUTH_TOKEN_REGEX = Regex("^[0-9a-f]{64}$")
    private val secureRandom = SecureRandom()

    data class RelayKeys(
        val roomId: String,
        val authProof: String,
        /** HELLO パケットの HMAC 鍵 */
        val helloMacKey: ByteArray,
        /** セッション鍵導出の基底鍵 */
        val baseKey: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is RelayKeys) return false
            return roomId == other.roomId &&
                authProof == other.authProof &&
                helloMacKey.contentEquals(other.helloMacKey) &&
                baseKey.contentEquals(other.baseKey)
        }

        override fun hashCode(): Int {
            var result = roomId.hashCode()
            result = 31 * result + authProof.hashCode()
            result = 31 * result + helloMacKey.contentHashCode()
            result = 31 * result + baseKey.contentHashCode()
            return result
        }
    }

    /** 検証済み HELLO の中身 */
    class ParsedHello(
        val role: Byte,
        val nonce: ByteArray,
        /** 相手が把握している「自分の nonce」（未知なら全 0） */
        val seenPeerNonce: ByteArray,
    )

    /** セッション鍵（方向別） */
    class SessionKeys(
        val pcToAndroid: ByteArray,
        val androidToPc: ByteArray,
    )

    /** HELLO 処理結果 */
    class HelloResult(
        /** HELLO が有効（MAC・role・長さが正しい）だったか */
        val valid: Boolean,
        /** 新しい peer nonce によりセッション鍵が張り直されたか */
        val newSession: Boolean,
        /** 返信すべき HELLO（不要なら null） */
        val reply: ByteArray?,
    )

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
     * 64 桁 hex の authToken から roomId / authProof（v1 から不変）と、v2 の helloMacKey / baseKey を導出する。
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

        return RelayKeys(
            roomId = roomId,
            authProof = authProof,
            helloMacKey = hkdfSha256(authTokenBytes, ByteArray(0), "linkflow-relay-hello-v2"),
            baseKey = hkdfSha256(authTokenBytes, ByteArray(0), "linkflow-relay-base-v2"),
        )
    }

    /**
     * RFC 5869 HKDF-SHA256（出力 32 バイト＝ Expand 1 ブロック）。
     * salt が空のときは RFC どおり HashLen 個の 0 を salt として扱う（Node の hkdfSync と同じ結果）。
     */
    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: String): ByteArray {
        val effectiveSalt = if (salt.isEmpty()) ByteArray(32) else salt
        val prk = hmacSha256(key = effectiveSalt, data = ikm)
        val infoPlusCounter = info.toByteArray(StandardCharsets.UTF_8) + byteArrayOf(0x01)
        return hmacSha256(key = prk, data = infoPlusCounter)
    }

    /** 両者の nonce（PC 側が先頭）から方向別セッション鍵を導出する。 */
    fun deriveSessionKeys(baseKey: ByteArray, pcNonce: ByteArray, androidNonce: ByteArray): SessionKeys {
        val salt = pcNonce + androidNonce
        return SessionKeys(
            pcToAndroid = hkdfSha256(baseKey, salt, "linkflow-relay-pc-to-android-v2"),
            androidToPc = hkdfSha256(baseKey, salt, "linkflow-relay-android-to-pc-v2"),
        )
    }

    /**
     * HELLO パケット（99 bytes）を組み立てる。
     * [0x02][0xF0][role][myNonce 32][seenPeerNonce 32（未知なら全 0）][HMAC-SHA256(helloMacKey, 先頭 67 bytes)]
     */
    fun buildHello(helloMacKey: ByteArray, role: Byte, myNonce: ByteArray, seenPeerNonce: ByteArray?): ByteArray {
        require(myNonce.size == SESSION_NONCE_BYTES) { "nonce は $SESSION_NONCE_BYTES バイトである必要があります" }
        require(seenPeerNonce == null || seenPeerNonce.size == SESSION_NONCE_BYTES) {
            "seenPeerNonce は $SESSION_NONCE_BYTES バイトである必要があります"
        }
        val body = byteArrayOf(PROTOCOL_VERSION, HELLO_TYPE, role) +
            myNonce +
            (seenPeerNonce ?: ByteArray(SESSION_NONCE_BYTES))
        return body + hmacSha256(helloMacKey, body)
    }

    /**
     * HELLO を検証して中身を返す。長さ・版・種別・role・MAC のいずれかが不正なら null（例外は出さない）。
     */
    fun parseHello(helloMacKey: ByteArray, packet: ByteArray, expectedPeerRole: Byte): ParsedHello? {
        if (packet.size != HELLO_PACKET_BYTES) return null
        if (packet[0] != PROTOCOL_VERSION || packet[1] != HELLO_TYPE) return null
        if (packet[2] != expectedPeerRole) return null
        val expectedMac = hmacSha256(helloMacKey, packet.copyOfRange(0, HELLO_MAC_INPUT_BYTES))
        val actualMac = packet.copyOfRange(HELLO_MAC_INPUT_BYTES, HELLO_PACKET_BYTES)
        if (!MessageDigest.isEqual(expectedMac, actualMac)) return null
        return ParsedHello(
            role = packet[2],
            nonce = packet.copyOfRange(3, 3 + SESSION_NONCE_BYTES),
            seenPeerNonce = packet.copyOfRange(3 + SESSION_NONCE_BYTES, 3 + SESSION_NONCE_BYTES * 2),
        )
    }

    /** バイト列が HELLO パケットの形（長さ・版・種別）をしているか。MAC 検証は parseHello で行う。 */
    fun looksLikeHello(packet: ByteArray): Boolean =
        packet.size == HELLO_PACKET_BYTES && packet[0] == PROTOCOL_VERSION && packet[1] == HELLO_TYPE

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

    internal fun randomSessionNonce(): ByteArray =
        ByteArray(SESSION_NONCE_BYTES).also { secureRandom.nextBytes(it) }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    /**
     * 1 本のリレー WebSocket 接続に対する E2E セッション。
     * HELLO ハンドシェイクで方向別セッション鍵を導出し、AES-256-GCM で暗号化・復号する。
     * データパケット: [0x02][direction][12B nonce = 4B 0 + 8B BE counter][ciphertext][16B tag]、AAD = 先頭 2 bytes
     * 全メソッドは内部ロックで直列化される。
     */
    class RelaySession(
        helloMacKey: ByteArray,
        baseKey: ByteArray,
        private val localRole: Byte,
        localNonce: ByteArray = randomSessionNonce(),
    ) {
        private val helloMacKey: ByteArray = helloMacKey.copyOf()
        private val baseKey: ByteArray = baseKey.copyOf()
        @Volatile
        var localNonce: ByteArray = localNonce.copyOf()
            private set
        private val localDirection: Byte
        private val peerDirection: Byte
        private val lock = Any()
        private var peerNonce: ByteArray? = null

        /** 相手に「受け取った」と返した（seen に入れて送った）最後の相手 nonce */
        private var confirmedPeerNonce: ByteArray? = null

        /** 今の localNonce と組み合わせて鍵を作ったことのある相手 nonce */
        private val usedPeerNonces = mutableListOf<ByteArray>()
        private var outboundKey: SecretKeySpec? = null
        private var inboundKey: SecretKeySpec? = null
        private var txCounter: ULong = 0UL
        private var lastRxCounter: ULong = 0UL

        init {
            require(localRole == ROLE_PC || localRole == ROLE_ANDROID) { "role が不正です" }
            require(localNonce.size == SESSION_NONCE_BYTES) {
                "localNonce は $SESSION_NONCE_BYTES バイトである必要があります"
            }
            localDirection = if (localRole == ROLE_PC) DIR_PC_TO_ANDROID else DIR_ANDROID_TO_PC
            peerDirection = if (localRole == ROLE_PC) DIR_ANDROID_TO_PC else DIR_PC_TO_ANDROID
        }

        /** 相手 nonce が確定し、データを送受信できる状態か */
        val isEstablished: Boolean
            get() = synchronized(lock) { peerNonce != null }

        fun getPeerNonce(): ByteArray? = synchronized(lock) { peerNonce?.copyOf() }

        /** 確立済みの相手 nonce（なければ全 0）を seen に入れた HELLO を作る。 */
        fun createHello(): ByteArray = synchronized(lock) { helloFor(peerNonce) }

        private fun helloFor(seen: ByteArray?): ByteArray {
            if (seen != null) confirmedPeerNonce = seen
            return buildHello(helloMacKey, localRole, localNonce, seen)
        }

        /**
         * 受信した HELLO を処理する。不正な HELLO は無視（valid=false）。
         * HELLO は録画して送り直せるので、seen に今の localNonce が入っているもの（＝今の接続への返事）でだけ鍵を作る。
         * それ以外には、相手の nonce を seen に入れた HELLO を返して、返事を求める。
         * 同じ localNonce で一度使った相手 nonce には戻らない（同じ鍵でカウンタが 0 に戻るのを防ぐ）。
         */
        fun handleHello(packet: ByteArray): HelloResult = synchronized(lock) {
            val peerRole = if (localRole == ROLE_PC) ROLE_ANDROID else ROLE_PC
            val hello = parseHello(helloMacKey, packet, peerRole)
                ?: return@synchronized HelloResult(valid = false, newSession = false, reply = null)

            val isCurrent = peerNonce?.contentEquals(hello.nonce) == true
            if (!isCurrent && usedPeerNonces.any { it.contentEquals(hello.nonce) }) {
                return@synchronized HelloResult(valid = false, newSession = false, reply = null)
            }
            if (!hello.seenPeerNonce.contentEquals(localNonce)) {
                return@synchronized HelloResult(valid = true, newSession = false, reply = helloFor(hello.nonce))
            }
            if (isCurrent) return@synchronized HelloResult(valid = true, newSession = false, reply = null)

            peerNonce = hello.nonce
            usedPeerNonces.add(hello.nonce)
            val pcNonce = if (localRole == ROLE_PC) localNonce else hello.nonce
            val androidNonce = if (localRole == ROLE_PC) hello.nonce else localNonce
            val keys = deriveSessionKeys(baseKey, pcNonce, androidNonce)
            outboundKey = SecretKeySpec(if (localRole == ROLE_PC) keys.pcToAndroid else keys.androidToPc, "AES")
            inboundKey = SecretKeySpec(if (localRole == ROLE_PC) keys.androidToPc else keys.pcToAndroid, "AES")
            txCounter = 0UL
            lastRxCounter = 0UL
            // 相手の nonce をまだ返していなければ返す（相手も、これを受け取るまで鍵を作らない）
            val confirmed = confirmedPeerNonce?.contentEquals(hello.nonce) == true
            HelloResult(valid = true, newSession = true, reply = if (confirmed) null else helloFor(hello.nonce))
        }

        /**
         * セッションを破棄する（相手がオフラインになったとき）。
         * 「オフライン」の知らせは中継が送るもので信用できないため、localNonce も作り直し、同じ鍵が二度とできないようにする。
         */
        fun dropSession() = synchronized(lock) {
            localNonce = randomSessionNonce()
            usedPeerNonces.clear()
            confirmedPeerNonce = null
            peerNonce = null
            outboundKey = null
            inboundKey = null
            txCounter = 0UL
            lastRxCounter = 0UL
        }

        /** 平文を暗号化して DATA パケットを作る。セッション未確立なら IllegalStateException。 */
        fun encrypt(plaintext: ByteArray): ByteArray = synchronized(lock) {
            val key = outboundKey ?: throw IllegalStateException("E2E セッションが未確立です")
            txCounter += 1UL
            encryptWithCounter(key, txCounter, plaintext)
        }

        /** 固定テストベクタ検証用: カウンタを指定して暗号化する（状態は変えない）。 */
        internal fun encryptWithCounter(counter: ULong, plaintext: ByteArray): ByteArray = synchronized(lock) {
            val key = outboundKey ?: throw IllegalStateException("E2E セッションが未確立です")
            encryptWithCounter(key, counter, plaintext)
        }

        private fun encryptWithCounter(key: SecretKeySpec, counter: ULong, plaintext: ByteArray): ByteArray {
            val nonce = ByteArray(NONCE_BYTES)
            ByteBuffer.wrap(nonce, NONCE_BYTES - COUNTER_BYTES, COUNTER_BYTES)
                .order(ByteOrder.BIG_ENDIAN)
                .putLong(counter.toLong())
            val header = byteArrayOf(PROTOCOL_VERSION, localDirection)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, nonce))
            cipher.updateAAD(header)
            val ctAndTag = cipher.doFinal(plaintext)
            return header + nonce + ctAndTag
        }

        /**
         * DATA パケットを検証・復号する。
         * バージョン不一致（v1 含む）、方向不一致、counter が現セッションの最終値以下は SecurityException、
         * GCM 認証失敗は AEADBadTagException。旧セッションのパケットは鍵が違うため認証に失敗して捨てられる。
         */
        fun decrypt(packet: ByteArray): ByteArray = synchronized(lock) {
            val key = inboundKey ?: throw SecurityException("E2E セッションが未確立です")
            if (packet.size < MIN_PACKET_BYTES) {
                throw SecurityException("パケット長が不足しています: ${packet.size}")
            }
            if (packet[0] != PROTOCOL_VERSION) {
                throw SecurityException("未対応の E2E バージョンです: ${packet[0]}")
            }
            if (packet[1] != peerDirection) {
                throw SecurityException("パケットの方向が不正です: ${packet[1]}")
            }
            val header = packet.copyOfRange(0, HEADER_BYTES)
            val nonce = packet.copyOfRange(HEADER_BYTES, HEADER_BYTES + NONCE_BYTES)
            for (i in 0 until NONCE_BYTES - COUNTER_BYTES) {
                if (nonce[i] != 0.toByte()) throw SecurityException("nonce 形式が不正です")
            }
            val counter = ByteBuffer.wrap(nonce, NONCE_BYTES - COUNTER_BYTES, COUNTER_BYTES)
                .order(ByteOrder.BIG_ENDIAN)
                .long
                .toULong()
            if (counter == 0UL || counter <= lastRxCounter) {
                throw SecurityException("リプレイまたは古いカウンタを検出しました")
            }

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, nonce))
            cipher.updateAAD(header)
            val plaintext = cipher.doFinal(
                packet,
                HEADER_BYTES + NONCE_BYTES,
                packet.size - HEADER_BYTES - NONCE_BYTES,
            )
            // 復号・認証タグ検証が成功したパケットだけカウンタを更新する
            lastRxCounter = counter
            plaintext
        }
    }
}
