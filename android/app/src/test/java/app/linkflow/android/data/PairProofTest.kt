package app.linkflow.android.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.KeyFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

/** 中継でのペアリングの本人確認。見本は PC の実装（pc/electron/pairProof.ts）が作ったもの。鍵はこのテスト専用 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PairProofTest {
    private val privateKey = KeyFactory.getInstance("EC")
        .generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(PHONE_KEY)))

    private fun response(edit: JSONObject.() -> Unit = {}): String =
        JSONObject().put(
            "proof",
            JSONObject().put("payload", PAYLOAD).put("cert", CERT).put("signature", SIGNATURE).apply(edit),
        ).toString()

    private fun open(
        body: String = response(),
        request: String = REQUEST,
        fingerprint: String = FINGERPRINT,
        key: java.security.PrivateKey = privateKey,
    ) = PairProof.open(body, request, key, fingerprint)

    private fun assertRejected(block: () -> Unit) {
        assertThrows(PairProof.VerificationException::class.java) { block() }
    }

    @Test
    fun PCの実装が作った返事を確かめて中身を取り出せる() {
        val res = open()
        assertEquals("ab".repeat(32), res.authToken)
        assertEquals("pc-vector", res.pcId)
        assertEquals("研究室の PC", res.pcName)
    }

    @Test
    fun 確かめられない返事は受け付けない() {
        // 別の PC の証明書
        assertRejected { open(fingerprint = "0".repeat(64)) }
        // 途中で差し替えられた要求への返事
        assertRejected { open(request = REQUEST.replace("\"t\"", "\"u\"")) }
        // 中身の書き換え
        assertRejected { open(response { put("payload", PAYLOAD.replace("pc-vector", "pc-other_")) }) }
        assertRejected { open(response { put("signature", Base64.getEncoder().encodeToString(ByteArray(256))) }) }
        // 別のスマホの鍵では開けない
        assertRejected { open(key = PairProof.generateKeyPair().private) }
        // 署名のない、以前の形の返事
        assertRejected { open("""{"authToken":"x","pcId":"pc-vector","pcName":"PC"}""") }
        assertRejected { open("not json") }
    }

    @Test
    fun 要求に使い捨ての公開鍵が入る() {
        val a = JSONObject(PairProof.withKey("""{"pairToken":"t"}""", PairProof.generateKeyPair()))
        val b = JSONObject(PairProof.withKey("""{"pairToken":"t"}""", PairProof.generateKeyPair()))
        assertEquals("t", a.getString("pairToken"))
        assertTrue(a.getString("pairKey").isNotEmpty())
        assertFalse(a.getString("pairKey") == b.getString("pairKey"))
    }

    private companion object {
        const val REQUEST = """{"pairToken":"t","pairKey":"k"}"""
        const val FINGERPRINT = "640e4b840e6e12f59cc65882779fa57af53c7ff10337129b6446c10c7b84fbc7"
        const val PHONE_KEY =
            "MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgCRgia+cllle2H6CQT/p8K3e57GzS3B/GvsFBIb+1bGehRANCAASg" +
            "dgglhN8LIELjCgL7a9PPZvKlSQAqQXD67ckqJPY0S94ZsmBy9e7oEWIX/HfxlAi4oI31XZv18NDUsqs6pfg6"
        const val PAYLOAD =
            """{"v":1,"pcId":"pc-vector","pcName":"研究室の PC","key":"MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE/PJAnEDDXdX2oqlM7fzoJS71v+vwNMem4IxGl/20m6WMOg351HyDq1cZK6og2w/qxM49Ts6kYVDIkjzheqT7uQ==","sealedToken":"n7JGQRKHQpaqFpHHWT0L90qB0bN+8w2h/n1jVFvAwIXudIgGDfcrSTUUhRJxJh7uBFEDThiN4lIX9WXHP7DuNKEldZiUHMtBZqADpzdc/u43ElBcfztbSIvMJns="}"""
        const val CERT =
            "MIIDAjCCAeqgAwIBAgIJbQRxRHuAlC+DMA0GCSqGSIb3DQEBCwUAMB0xGzAZBgNVBAMTEmxpbmtmbG93LXBjLXZlY3RvcjAeFw0y" +
            "NjEyMjkxNjExMDVaFw0zNjEyMjYxNjExMDVaMB0xGzAZBgNVBAMTEmxpbmtmbG93LXBjLXZlY3RvcjCCASIwDQYJKoZIhvcNAQEB" +
            "BQADggEPADCCAQoCggEBANqO6cc5UVie2U4gaG8Q5e8cmN4UPTg61IG29zHESRNAZjYr1uUGKy+3Imbw7oYR7jYwi3CzyrWdQJkz" +
            "vAjAVBSRqMNLe4TUIEE/Kh48EXoyFnW0e+DUGmDc1fH/GWY6b1ghjU94nIrh0nlx5ZyPxoGW6y9pCgwcEv4WyxJ/5wxmi0wNJwd/" +
            "k6JChL7BOjPjmj3o0/GSxtVz/5tcHVC65zpLVIbgfxautRE3ugQHtZILOa56hAOhIomUe5Xk9mO+3D+41aSlJ/BLWNADrxTHIyeE" +
            "J0iqVh8weB9AD+c+vHlKim6zfUb8qfNKiYVmHUrlXNjpZVFc/xFdWsk8QyHvaPkCAwEAAaNFMEMwDAYDVR0TBAUwAwEB/zALBgNV" +
            "HQ8EBAMCAvQwJgYDVR0RBB8wHYYbaHR0cDovL2V4YW1wbGUub3JnL3dlYmlkI21lMA0GCSqGSIb3DQEBCwUAA4IBAQAMiOS/NYQq" +
            "pG3062+ohBceYE4SqK00TmFQeDys13vrYV6HUGlhBAcqdE/GUGyadzcXfMaY51GRHGahSRW7N3wlYbEd5JqDMBNi3Bnod1D7EXKl" +
            "9Vizk31L5fRKUsV7RauMjOeXo0WErPrfLvaejrVEJyoVK0pD+VhaBJvLrd7bRs9ulBSESqsu95/OsATNFH26bJOR5w7GUvrIonYA" +
            "B7CIQcP90oiHkooK2y+HStQ7heoCB1qM0GETNHgfuXvznTPgDPCRl6o8aF+FyWYJ204mYOhXpzdowNFjyI2T1S0Lfi7LWP5e90d3" +
            "wjXhZnUVbQlRxxCxiZKVUP5/BA1+F2H8"
        const val SIGNATURE =
            "hp2Kp7E2/jRZ/kAB59rfu1YUfvKUtY6eOD3YDFVkymughDg4rHXCVaTy6XUT6UXoRmUXk+rWGS+bSvB1ItpxrdKyxU6PN5d3M3mu" +
            "EVB3bsMlOFTpXFY10SV6bac+OiKvn20yF6Oy3f2S6wcmU3PIR7ZW2mcqn+Q14/zYz0b/GyN2I3Axe4S5MEq7Ax9otP35m0+TYyEo" +
            "+TrADk6a3yjwcqHeqbVaXGBZHw1fsGq4nl9w6Fd7jxGpF3b56k8cfQc6d2qaULxjuyl0CLsrIFJJOrkgSCbthW/PH5gSBwdIOVH5" +
            "Bqq6oJiyvWRvb9Mx00NYmDbqdfepanMMozP0d8hfgg=="
    }
}
