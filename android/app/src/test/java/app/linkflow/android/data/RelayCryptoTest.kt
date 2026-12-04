package app.linkflow.android.data

import app.linkflow.android.data.RelayCrypto.toHex
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.charset.StandardCharsets
import javax.crypto.AEADBadTagException

class RelayCryptoTest {

    companion object {
        private const val TEST_AUTH_TOKEN =
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        private const val EXPECTED_ROOM_ID =
            "4ea1e7f8b70a81b2748474da836f955f6316da8d20c0eebbbe4d152a38222898"
        private const val EXPECTED_AUTH_PROOF =
            "fbceaea115f460641a4b7b2ddfab821b0630fa4756209b4828997cf12c297465"
        private const val EXPECTED_E2E_KEY_HEX =
            "5278e29cabe2ef7018433bfd42b13638a002fe94c80cd3e89e1a80aace8c6ba8"
        private const val TEST_NONCE_HEX = "00112233445566778899aabb"
        private const val EXPECTED_PACKET_HEX =
            "010000112233445566778899aabbebdaddefb02cfe65cb4546302d7e541a972f1242104186f39bead38d5db5a71ddde6"
    }

    @Test
    fun deriveKeys_matchesCrossPlatformCompatibilityVectors() {
        val keys = RelayCrypto.deriveKeys(TEST_AUTH_TOKEN)
        assertEquals(EXPECTED_ROOM_ID, keys.roomId)
        assertEquals(EXPECTED_AUTH_PROOF, keys.authProof)
        assertEquals(EXPECTED_E2E_KEY_HEX, keys.e2eKey.toHex())
    }

    @Test
    fun encryptAndDecrypt_matchesFixedTestVector() {
        val keys = RelayCrypto.deriveKeys(TEST_AUTH_TOKEN)
        val pcCipher = RelayCrypto.RelayCipher(
            e2eKey = keys.e2eKey,
            outboundDirection = RelayCrypto.DIR_PC_TO_ANDROID,
            inboundDirection = RelayCrypto.DIR_ANDROID_TO_PC,
        )
        val androidCipher = RelayCrypto.RelayCipher(
            e2eKey = keys.e2eKey,
            outboundDirection = RelayCrypto.DIR_ANDROID_TO_PC,
            inboundDirection = RelayCrypto.DIR_PC_TO_ANDROID,
        )

        val plaintext = "hello-linkflow-e2e".toByteArray(StandardCharsets.UTF_8)
        val nonce = RelayCrypto.hexToBytes(TEST_NONCE_HEX)
        val encrypted = pcCipher.encryptWithNonce(
            direction = RelayCrypto.DIR_PC_TO_ANDROID,
            nonce = nonce,
            plaintext = plaintext,
        )
        assertEquals(EXPECTED_PACKET_HEX, encrypted.toHex())

        val decrypted = androidCipher.decrypt(RelayCrypto.hexToBytes(EXPECTED_PACKET_HEX))
        assertArrayEquals(plaintext, decrypted)
    }

    @Test
    fun decrypt_rejectsReplayTamperingAndDirectionMismatch() {
        val keys = RelayCrypto.deriveKeys(TEST_AUTH_TOKEN)
        val pcCipher = RelayCrypto.RelayCipher(
            e2eKey = keys.e2eKey,
            outboundDirection = RelayCrypto.DIR_PC_TO_ANDROID,
            inboundDirection = RelayCrypto.DIR_ANDROID_TO_PC,
            sessionPrefix = RelayCrypto.hexToBytes("a1b2c3d4"),
        )
        val androidCipher = RelayCrypto.RelayCipher(
            e2eKey = keys.e2eKey,
            outboundDirection = RelayCrypto.DIR_ANDROID_TO_PC,
            inboundDirection = RelayCrypto.DIR_PC_TO_ANDROID,
        )

        val p1 = pcCipher.encrypt("first".toByteArray(StandardCharsets.UTF_8))
        val p2 = pcCipher.encrypt("second".toByteArray(StandardCharsets.UTF_8))

        // 改ざんされたパケット（タグ破損）がリプレイカウンタを汚染しないこと
        val tamperedTag = p2.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte() }
        assertThrows(AEADBadTagException::class.java) {
            androidCipher.decrypt(tamperedTag)
        }

        // 改ざん後に正規の p2 と p1: p2 を先に復号すると p1（古いカウンタ）と p2 再送は拒否される
        assertEquals("second", String(androidCipher.decrypt(p2), StandardCharsets.UTF_8))
        assertThrows(SecurityException::class.java) {
            androidCipher.decrypt(p2)
        }
        assertThrows(SecurityException::class.java) {
            androidCipher.decrypt(p1)
        }

        // AAD（ヘッダ）不一致やバージョン不一致は拒否される
        val badVersion = p2.copyOf().also { it[0] = 0x02 }
        assertThrows(SecurityException::class.java) {
            androidCipher.decrypt(badVersion)
        }

        // 方向不一致（Android -> PC のパケットを Android 側で復号しようとする）は拒否される
        val fromAndroid = androidCipher.encrypt("loopback".toByteArray(StandardCharsets.UTF_8))
        assertThrows(SecurityException::class.java) {
            androidCipher.decrypt(fromAndroid)
        }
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
