package app.linkflow.android.data

import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 中継でのペアリングで、返事をしたのが QR を出した PC 本人かを確かめる。
 * 直接のときは TLS の証明書で確かめられるが、中継ではできないので、PC が QR の証明書の秘密鍵で署名した返事だけを信じる。
 * authToken は使い捨ての鍵で包まれて届くので、QR を見た人が中継の通信を読んでも取り出せない。
 */
object PairProof {
    const val VERSION = 1
    private const val SIGN_CONTEXT = "linkflow-pair-proof-v1"
    private const val SEAL_INFO = "linkflow-pair-seal-v1"
    private const val IV_BYTES = 12

    class VerificationException(message: String) : Exception(message)

    fun generateKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    /** 要求に使い捨ての公開鍵を足す。署名の対象になるので、この文字列をそのまま送る */
    fun withKey(requestBodyJson: String, keyPair: KeyPair): String =
        JSONObject(requestBodyJson).put("pairKey", encode(keyPair.public.encoded)).toString()

    /** PC の返事を確かめて中身を取り出す。確かめられなければ [VerificationException] */
    fun open(
        responseBody: String,
        requestBodyJson: String,
        privateKey: PrivateKey,
        expectedFingerprint: String,
    ): Protocol.PairResponse = try {
        val proof = JSONObject(responseBody).getJSONObject("proof")
        val payload = proof.getString("payload")
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(decode(proof.getString("cert")))) as X509Certificate
        check(TlsHelper.certFingerprint(cert) == Protocol.normalizeFingerprint(expectedFingerprint))

        val requestHash = sha256(requestBodyJson.toByteArray(Charsets.UTF_8))
        val requestHashHex = requestHash.joinToString("") { "%02x".format(it) }
        val valid = Signature.getInstance("SHA256withRSA").run {
            initVerify(cert.publicKey)
            update("$SIGN_CONTEXT\n$requestHashHex\n$payload".toByteArray(Charsets.UTF_8))
            verify(decode(proof.getString("signature")))
        }
        check(valid)

        // ここから先は署名済みの中身
        val json = JSONObject(payload)
        check(json.getInt("v") == VERSION)
        val pcKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(decode(json.getString("key"))))
        val secret = KeyAgreement.getInstance("ECDH").run {
            init(privateKey)
            doPhase(pcKey, true)
            generateSecret()
        }
        val key = RelayCrypto.hkdfSha256(secret, requestHash, SEAL_INFO)
        val sealed = decode(json.getString("sealedToken"))
        val token = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, sealed, 0, IV_BYTES))
            doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
        }
        Protocol.PairResponse(
            authToken = String(token, Charsets.UTF_8),
            pcId = json.getString("pcId"),
            pcName = json.getString("pcName"),
        )
    } catch (e: Exception) {
        throw VerificationException(
            "QR を出した PC からの返事だと確かめられなかったため、ペアリングを中止しました。" +
                "PC の端末一覧に知らない端末があれば解除して、新しい QR でやり直してください。",
        )
    }

    private fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    private fun encode(data: ByteArray): String = Base64.getEncoder().encodeToString(data)

    private fun decode(text: String): ByteArray = Base64.getDecoder().decode(text)
}
