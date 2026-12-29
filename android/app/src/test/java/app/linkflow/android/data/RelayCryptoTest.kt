package app.linkflow.android.data

import app.linkflow.android.data.RelayCrypto.toHex
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import javax.crypto.AEADBadTagException

class RelayCryptoTest {

    companion object {
        // ===== 固定テストベクタ（PC 側 pc/tests/relay.test.ts と同一の値を持つこと） =====
        private const val TEST_AUTH_TOKEN =
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        private val N_PC = ByteArray(32) { (it + 0x01).toByte() }
        private val N_ANDROID = ByteArray(32) { (it + 0x21).toByte() }
        private const val VEC_PLAINTEXT = "hello-linkflow-e2e-v2"
        private const val EXPECTED_ROOM_ID =
            "4ea1e7f8b70a81b2748474da836f955f6316da8d20c0eebbbe4d152a38222898"
        private const val EXPECTED_AUTH_PROOF =
            "fbceaea115f460641a4b7b2ddfab821b0630fa4756209b4828997cf12c297465"
        private const val VEC_HELLO_MAC_KEY =
            "4b018a1d2294dda73b88bb770641dce42f0c1ad2c6ef1f845e7c6a8d63eaa9f3"
        private const val VEC_BASE_KEY =
            "9970172e86e54769aced9ec9737ae0b07b43bb4c196f134ebeb006ef8cd4441f"
        private const val VEC_K_PC_TO_ANDROID =
            "754e6bd6b9a5ab2f9ff3f67d93a0a337252492a45a109d014090b3ba4b766461"
        private const val VEC_K_ANDROID_TO_PC =
            "ae44ee314502588940e7f63be46fe0f259c816d188b0250ba8a80a7de753942b"
        private const val VEC_HELLO_PC =
            "02f0000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f200000000000000000000000000000000000000000000000000000000000000000648af0cb1e0bc47ae825ac43805f3b0aac2e5313da522d2c6994c471f33f8f72"
        private const val VEC_HELLO_ANDROID =
            "02f0012122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f400102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f204209a3c14a6b0d74da8c2178449f20607c19e0bd2146464a3518be74a1111548"
        private const val VEC_DATA_PC_TO_ANDROID =
            "02000000000000000000000000013737d4435746452721a8049e72abb13a216a68c89f2478e27d3790a3f093523a75c8c00cf0"
    }

    private fun session(role: Byte, nonce: ByteArray? = null): RelayCrypto.RelaySession {
        val keys = RelayCrypto.deriveKeys(TEST_AUTH_TOKEN)
        return if (nonce == null) {
            RelayCrypto.RelaySession(keys.helloMacKey, keys.baseKey, role)
        } else {
            RelayCrypto.RelaySession(keys.helloMacKey, keys.baseKey, role, nonce)
        }
    }

    /** PC 先行のハンドシェイクを完了させる */
    private fun handshake(pc: RelayCrypto.RelaySession, android: RelayCrypto.RelaySession) {
        val reply = android.handleHello(pc.createHello()).reply
        assertNotNull(reply)
        val confirm = pc.handleHello(reply!!).reply
        assertNotNull(confirm)
        assertNull(android.handleHello(confirm!!).reply)
    }

    private fun bytes(s: String) = s.toByteArray(StandardCharsets.UTF_8)

    @Test
    fun deriveKeys_matchesCrossPlatformCompatibilityVectors() {
        val keys = RelayCrypto.deriveKeys(TEST_AUTH_TOKEN)
        // roomId / authProof は v1 から不変
        assertEquals(EXPECTED_ROOM_ID, keys.roomId)
        assertEquals(EXPECTED_AUTH_PROOF, keys.authProof)
        assertEquals(VEC_HELLO_MAC_KEY, keys.helloMacKey.toHex())
        assertEquals(VEC_BASE_KEY, keys.baseKey.toHex())

        val sessionKeys = RelayCrypto.deriveSessionKeys(keys.baseKey, N_PC, N_ANDROID)
        assertEquals(VEC_K_PC_TO_ANDROID, sessionKeys.pcToAndroid.toHex())
        assertEquals(VEC_K_ANDROID_TO_PC, sessionKeys.androidToPc.toHex())
    }

    @Test
    fun hello_matchesFixedTestVectors() {
        val keys = RelayCrypto.deriveKeys(TEST_AUTH_TOKEN)
        val pcHello = RelayCrypto.buildHello(keys.helloMacKey, RelayCrypto.ROLE_PC, N_PC, null)
        assertEquals(VEC_HELLO_PC, pcHello.toHex())
        assertEquals(99, pcHello.size)
        val androidHello = RelayCrypto.buildHello(keys.helloMacKey, RelayCrypto.ROLE_ANDROID, N_ANDROID, N_PC)
        assertEquals(VEC_HELLO_ANDROID, androidHello.toHex())

        // PC の HELLO を Android として検証できる
        val parsed = RelayCrypto.parseHello(keys.helloMacKey, RelayCrypto.hexToBytes(VEC_HELLO_PC), RelayCrypto.ROLE_PC)
        assertNotNull(parsed)
        assertArrayEquals(N_PC, parsed!!.nonce)
        assertArrayEquals(ByteArray(32), parsed.seenPeerNonce)
    }

    @Test
    fun data_matchesFixedTestVector() {
        val pc = session(RelayCrypto.ROLE_PC, N_PC)
        val android = session(RelayCrypto.ROLE_ANDROID, N_ANDROID)
        handshake(pc, android)

        val packet = pc.encrypt(bytes(VEC_PLAINTEXT))
        assertEquals(VEC_DATA_PC_TO_ANDROID, packet.toHex())

        // 既知パケット（TypeScript 実装が生成したもの）を Android 側で復号できる
        val decrypted = android.decrypt(RelayCrypto.hexToBytes(VEC_DATA_PC_TO_ANDROID))
        assertEquals(VEC_PLAINTEXT, String(decrypted, StandardCharsets.UTF_8))
    }

    @Test
    fun handleHello_rejectsBadMacWrongRoleWrongLengthAndWrongVersion() {
        val keys = RelayCrypto.deriveKeys(TEST_AUTH_TOKEN)
        val pc = session(RelayCrypto.ROLE_PC, N_PC)
        val android = session(RelayCrypto.ROLE_ANDROID, N_ANDROID)
        val good = pc.createHello()

        val badMac = good.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x01).toByte() }
        assertFalse(android.handleHello(badMac).valid)

        val badBody = good.copyOf().also { it[10] = (it[10].toInt() xor 0x01).toByte() }
        assertFalse(android.handleHello(badBody).valid)

        // 別の authToken で署名された HELLO
        val other = RelayCrypto.deriveKeys("ab".repeat(32))
        val foreign = RelayCrypto.buildHello(other.helloMacKey, RelayCrypto.ROLE_PC, N_PC, null)
        assertFalse(android.handleHello(foreign).valid)

        // 自分と同じ role の HELLO（反射攻撃）
        assertFalse(pc.handleHello(good).valid)
        assertNull(RelayCrypto.parseHello(keys.helloMacKey, good, RelayCrypto.ROLE_ANDROID))

        // 長さ違い
        assertFalse(android.handleHello(good.copyOf(98)).valid)
        assertFalse(android.handleHello(good + byteArrayOf(0)).valid)

        // 版違い
        val v1 = good.copyOf().also { it[0] = 0x01 }
        assertFalse(android.handleHello(v1).valid)

        // 不正 HELLO を受けても未確立のまま。正規の HELLO も、返事でなければ確立しない
        assertFalse(android.isEstablished)
        assertTrue(android.handleHello(good).valid)
        assertFalse(android.isEstablished)
        handshake(pc, android)
        assertTrue(android.isEstablished)
    }

    @Test
    fun handshake_terminatesInAnyOrderAndReachesSameKeys() {
        fun run(first: String) {
            val pc = session(RelayCrypto.ROLE_PC)
            val android = session(RelayCrypto.ROLE_ANDROID)
            val toPc = ArrayDeque<ByteArray>()
            val toAndroid = ArrayDeque<ByteArray>()
            if (first == "pc" || first == "both") toAndroid.addLast(pc.createHello())
            if (first == "android" || first == "both") toPc.addLast(android.createHello())
            var rounds = 0
            while (toPc.isNotEmpty() || toAndroid.isNotEmpty()) {
                rounds++
                assertTrue("ハンドシェイクが終了しません", rounds < 10)
                toAndroid.removeFirstOrNull()?.let { p ->
                    android.handleHello(p).reply?.let { toPc.addLast(it) }
                }
                toPc.removeFirstOrNull()?.let { p ->
                    pc.handleHello(p).reply?.let { toAndroid.addLast(it) }
                }
            }
            assertTrue(pc.isEstablished)
            assertTrue(android.isEstablished)
            assertArrayEquals(android.localNonce, pc.getPeerNonce())
            assertArrayEquals(pc.localNonce, android.getPeerNonce())
            assertEquals("p2a", String(android.decrypt(pc.encrypt(bytes("p2a"))), StandardCharsets.UTF_8))
            assertEquals("a2p", String(pc.decrypt(android.encrypt(bytes("a2p"))), StandardCharsets.UTF_8))
        }
        run("pc")
        run("android")
        run("both")
    }

    @Test
    fun notEstablished_cannotEncryptOrDecrypt() {
        val pc = session(RelayCrypto.ROLE_PC)
        val android = session(RelayCrypto.ROLE_ANDROID)
        assertThrows(IllegalStateException::class.java) { pc.encrypt(bytes("x")) }
        assertThrows(SecurityException::class.java) { android.decrypt(ByteArray(64)) }
        handshake(pc, android)
        pc.dropSession()
        assertFalse(pc.isEstablished)
        assertThrows(IllegalStateException::class.java) { pc.encrypt(bytes("x")) }
    }

    private fun counterOf(packet: ByteArray): Long = ByteBuffer.wrap(packet, 6, 8).long

    @Test
    fun counters_resetPerSessionAndKeysChangeOnRehandshake() {
        val pc = session(RelayCrypto.ROLE_PC, N_PC)
        val android1 = session(RelayCrypto.ROLE_ANDROID, N_ANDROID)
        val android2 = session(RelayCrypto.ROLE_ANDROID, ByteArray(32) { 0x77 })

        handshake(pc, android1)
        val s1p1 = pc.encrypt(bytes("s1-1"))
        val s1p2 = pc.encrypt(bytes("s1-2"))
        assertEquals(1L, counterOf(s1p1))
        assertEquals(2L, counterOf(s1p2))
        assertEquals("a1", String(pc.decrypt(android1.encrypt(bytes("a1"))), StandardCharsets.UTF_8))

        // Android が新 nonce で再接続。PC は返事を確かめてから鍵を張り直し、カウンタが 1 に戻る
        val r = pc.handleHello(android2.createHello())
        assertFalse(r.newSession)
        assertNotNull(r.reply)
        assertTrue(pc.handleHello(android2.handleHello(r.reply!!).reply!!).newSession)
        val s2p1 = pc.encrypt(bytes("s2-1"))
        assertEquals(1L, counterOf(s2p1))
        assertEquals("s2-1", String(android2.decrypt(s2p1), StandardCharsets.UTF_8))
        assertNotEquals(s1p1.copyOfRange(14, s1p1.size).toHex(), s2p1.copyOfRange(14, s2p1.size).toHex())

        // 受信カウンタも新セッションでリセットされる
        val a2p1 = android2.encrypt(bytes("a2-1"))
        assertEquals(1L, counterOf(a2p1))
        assertEquals("a2-1", String(pc.decrypt(a2p1), StandardCharsets.UTF_8))
    }

    @Test
    fun decrypt_rejectsReplayTamperingDirectionAndV1Packets() {
        val pc = session(RelayCrypto.ROLE_PC)
        val android = session(RelayCrypto.ROLE_ANDROID)
        handshake(pc, android)

        val p1 = pc.encrypt(bytes("first"))
        val p2 = pc.encrypt(bytes("second"))
        val p3 = pc.encrypt(bytes("third"))

        assertEquals("first", String(android.decrypt(p1), StandardCharsets.UTF_8))
        // 同一パケットの再送
        assertThrows(SecurityException::class.java) { android.decrypt(p1) }
        // counter=3 を受理した後の counter=2（古い）
        assertEquals("third", String(android.decrypt(p3), StandardCharsets.UTF_8))
        assertThrows(SecurityException::class.java) { android.decrypt(p2) }

        // 改ざんはカウンタを汚染しない
        val p4 = pc.encrypt(bytes("fourth"))
        val tamperedTag = p4.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte() }
        assertThrows(AEADBadTagException::class.java) { android.decrypt(tamperedTag) }
        val tamperedBody = p4.copyOf().also { it[14] = (it[14].toInt() xor 0x01).toByte() }
        assertThrows(AEADBadTagException::class.java) { android.decrypt(tamperedBody) }
        assertEquals("fourth", String(android.decrypt(p4), StandardCharsets.UTF_8))

        // 方向不一致（自分が送ったパケット / 方向バイト書き換え）
        val p5 = pc.encrypt(bytes("fifth"))
        assertThrows(SecurityException::class.java) { pc.decrypt(p5) }
        val flipped = p5.copyOf().also { it[1] = RelayCrypto.DIR_ANDROID_TO_PC }
        assertThrows(SecurityException::class.java) { android.decrypt(flipped) }

        // v1 パケット
        val p6 = pc.encrypt(bytes("sixth"))
        val asV1 = p6.copyOf().also { it[0] = 0x01 }
        assertThrows(SecurityException::class.java) { android.decrypt(asV1) }

        // counter=0 / nonce 先頭が非 0 / 長さ不足
        val zeroCounter = p6.copyOf().also { for (i in 6 until 14) it[i] = 0 }
        assertThrows(SecurityException::class.java) { android.decrypt(zeroCounter) }
        val badPrefix = p6.copyOf().also { it[2] = 0x01 }
        assertThrows(SecurityException::class.java) { android.decrypt(badPrefix) }
        assertThrows(SecurityException::class.java) { android.decrypt(ByteArray(10)) }

        // 失敗で汚染されていなければ未使用の p6 は受理できる
        assertEquals("sixth", String(android.decrypt(p6), StandardCharsets.UTF_8))
    }

    @Test
    fun oldSessionPackets_failAfterRehandshake() {
        fun mk(role: Byte, b: Int) = session(role, ByteArray(32) { b.toByte() })

        val pcOld = mk(RelayCrypto.ROLE_PC, 0x01)
        val andOld = mk(RelayCrypto.ROLE_ANDROID, 0x02)
        handshake(pcOld, andOld)
        val recordedFromPc = pcOld.encrypt(bytes("recorded-pc"))
        val recordedFromAndroid = andOld.encrypt(bytes("recorded-android"))

        val pcNew = mk(RelayCrypto.ROLE_PC, 0x03)
        val andNew = mk(RelayCrypto.ROLE_ANDROID, 0x04)
        handshake(pcNew, andNew)

        // 悪意ある中継による旧セッションの再生は認証失敗で捨てられる
        assertThrows(AEADBadTagException::class.java) { andNew.decrypt(recordedFromPc) }
        assertThrows(AEADBadTagException::class.java) { pcNew.decrypt(recordedFromAndroid) }
        assertEquals("fresh", String(andNew.decrypt(pcNew.encrypt(bytes("fresh"))), StandardCharsets.UTF_8))

        // PC は同じ接続のまま Android だけ再接続した場合も、旧 Android セッションの録画は通らない
        val andNew2 = mk(RelayCrypto.ROLE_ANDROID, 0x05)
        val r = pcNew.handleHello(andNew2.createHello())
        pcNew.handleHello(andNew2.handleHello(r.reply!!).reply!!)
        assertThrows(AEADBadTagException::class.java) { pcNew.decrypt(recordedFromAndroid) }
        assertEquals("again", String(andNew2.decrypt(pcNew.encrypt(bytes("again"))), StandardCharsets.UTF_8))
    }

    @Test
    fun replayedHelloAfterFakeOffline_neverRestoresSameKey() {
        val pc = session(RelayCrypto.ROLE_PC)
        val android = session(RelayCrypto.ROLE_ANDROID)
        val firstHello = pc.createHello()
        handshake(pc, android)
        val confirmHello = pc.createHello()
        val recorded = pc.encrypt(bytes("recorded"))
        assertEquals("recorded", String(android.decrypt(recorded), StandardCharsets.UTF_8))

        // つながったままの再送では何も変わらない
        listOf(firstHello, confirmHello).forEach {
            assertFalse(android.handleHello(it).newSession)
            assertThrows(SecurityException::class.java) { android.decrypt(recorded) }
        }

        // 中継が偽の「相手がオフライン」のあとに録画を送り直す
        val oldNonce = android.localNonce.copyOf()
        android.dropSession()
        assertFalse(oldNonce.contentEquals(android.localNonce))
        listOf(firstHello, confirmHello).forEach {
            assertFalse(android.handleHello(it).newSession)
            assertFalse(android.isEstablished)
        }

        // 本物の相手とは、新しい鍵でつなぎ直せる
        handshake(pc, android)
        assertThrows(AEADBadTagException::class.java) { android.decrypt(recorded) }
        assertEquals("ok", String(android.decrypt(pc.encrypt(bytes("ok"))), StandardCharsets.UTF_8))
    }

    @Test
    fun replayedHelloFromPreviousPeer_isIgnored() {
        val android = session(RelayCrypto.ROLE_ANDROID)
        val pc1 = session(RelayCrypto.ROLE_PC)
        val pc2 = session(RelayCrypto.ROLE_PC)
        handshake(pc1, android)
        val hello1 = pc1.createHello()
        handshake(pc2, android)

        val r = android.handleHello(hello1)
        assertFalse(r.valid)
        assertNull(r.reply)
        assertArrayEquals(pc2.localNonce, android.getPeerNonce())
    }

    @Test
    fun framesAndHttpChunks_roundTripCorrectly() {
        val wsPayload = """{"type":"ping","ts":123}""".toByteArray(StandardCharsets.UTF_8)
        val packedWs = RelayCrypto.packFrame(RelayCrypto.FRAME_WS_JSON, wsPayload)
        val unpackedWs = RelayCrypto.unpackFrame(packedWs)
        assertEquals(RelayCrypto.FRAME_WS_JSON, unpackedWs.type)
        assertArrayEquals(wsPayload, unpackedWs.payload)

        val chunkBytes = ByteArray(1024) { (it % 251).toByte() }
        val packedChunk = RelayCrypto.packHttpChunkFrame(
            RelayCrypto.FRAME_HTTP_REQ_CHUNK,
            "req-uuid-001",
            chunkBytes,
        )
        val unpackedFrame = RelayCrypto.unpackFrame(packedChunk)
        assertEquals(RelayCrypto.FRAME_HTTP_REQ_CHUNK, unpackedFrame.type)
        val unpackedChunk = RelayCrypto.unpackHttpChunkPayload(unpackedFrame.payload)
        assertEquals("req-uuid-001", unpackedChunk.id)
        assertArrayEquals(chunkBytes, unpackedChunk.data)
    }
}
