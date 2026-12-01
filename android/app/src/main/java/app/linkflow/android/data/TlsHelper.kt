package app.linkflow.android.data

import android.content.Context
import okhttp3.OkHttpClient
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Date
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocketFactory
import javax.net.ssl.SSLSession
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * 自己署名 RSA-2048 X.509 証明書の生成・PKCS12 永続化・SHA-256 ピンニング検証を担うヘルパー。
 */
object TlsHelper {

    private const val KEYSTORE_FILENAME = "linkflow-device.p12"
    private const val KEY_ALIAS = "linkflow-android"
    private const val INTERNAL_STORE_PASS = "linkflow-local-keystore-v1"
    private const val VALIDITY_MILLIS = 10L * 365L * 24L * 60L * 60L * 1000L

    data class DeviceTlsIdentity(
        val privateKey: PrivateKey,
        val certificate: X509Certificate,
        val keyStore: KeyStore,
        val keyPassword: CharArray,
        val fingerprint: String,
    )

    /**
     * 端末固有の証明書＋秘密鍵を PKCS12 ファイルから読み込む。未作成時は生成して保存する。
     */
    @Synchronized
    fun loadOrCreateIdentity(context: Context): DeviceTlsIdentity {
        val file = File(context.filesDir, KEYSTORE_FILENAME)
        return loadOrCreateIdentity(file)
    }

    @Synchronized
    fun loadOrCreateIdentity(
        p12File: File,
        password: CharArray = INTERNAL_STORE_PASS.toCharArray(),
    ): DeviceTlsIdentity {
        if (p12File.exists()) {
            val loaded = runCatching {
                val ks = KeyStore.getInstance("PKCS12")
                p12File.inputStream().use { ks.load(it, password) }
                val key = ks.getKey(KEY_ALIAS, password) as? PrivateKey
                val cert = ks.getCertificate(KEY_ALIAS) as? X509Certificate
                if (key != null && cert != null) {
                    DeviceTlsIdentity(
                        privateKey = key,
                        certificate = cert,
                        keyStore = ks,
                        keyPassword = password,
                        fingerprint = certFingerprint(cert),
                    )
                } else {
                    null
                }
            }.getOrNull()
            if (loaded != null) return loaded
        }

        val generated = generateSelfSignedIdentity(password)
        p12File.parentFile?.mkdirs()
        p12File.outputStream().use { out ->
            generated.keyStore.store(out, password)
        }
        return generated
    }

    fun generateSelfSignedIdentity(
        password: CharArray = INTERNAL_STORE_PASS.toCharArray(),
    ): DeviceTlsIdentity {
        val keyGen = KeyPairGenerator.getInstance("RSA")
        keyGen.initialize(2048, SecureRandom())
        val keyPair = keyGen.generateKeyPair()

        val now = System.currentTimeMillis()
        val notBefore = Date(now - 60_000L)
        val notAfter = Date(now + VALIDITY_MILLIS)
        val serial = BigInteger(128, SecureRandom()).abs()
        val subject = X500Name("CN=LinkFlow-Android, O=LinkFlow")

        val builder = JcaX509v3CertificateBuilder(
            subject,
            serial,
            notBefore,
            notAfter,
            subject,
            keyPair.public,
        )
        val signer = JcaContentSignerBuilder("SHA256withRSA").build(keyPair.private)
        val holder = builder.build(signer)
        val certificate = JcaX509CertificateConverter().getCertificate(holder)

        val ks = KeyStore.getInstance("PKCS12")
        ks.load(null, null)
        ks.setKeyEntry(KEY_ALIAS, keyPair.private, password, arrayOf(certificate))

        return DeviceTlsIdentity(
            privateKey = keyPair.private,
            certificate = certificate,
            keyStore = ks,
            keyPassword = password,
            fingerprint = certFingerprint(certificate),
        )
    }

    /**
     * DER バイト列の SHA-256 をコロンなし小文字64桁 hex として返す。
     */
    fun certFingerprint(cert: X509Certificate): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * 相手証明書の SHA-256 フィンガープリントが厳格一致する場合のみ許可する TrustManager。
     */
    fun createPinningTrustManager(expectedFingerprint: String): X509TrustManager {
        val expected = Protocol.normalizeFingerprint(expectedFingerprint)
        require(Protocol.isValidFingerprint(expected)) {
            "期待される証明書フィンガープリントが不正です"
        }
        val expectedBytes = expected.toByteArray(Charsets.UTF_8)

        return object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                verifyChain(chain)
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                verifyChain(chain)
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

            private fun verifyChain(chain: Array<out X509Certificate>?) {
                val leaf = chain?.firstOrNull()
                    ?: throw CertificateException("相手証明書が提示されませんでした")
                val actualBytes = certFingerprint(leaf).toByteArray(Charsets.UTF_8)
                if (!MessageDigest.isEqual(actualBytes, expectedBytes)) {
                    throw CertificateException("証明書フィンガープリントが一致しません")
                }
            }
        }
    }

    /**
     * ホスト名検証の代わりに TLS セッション上の証明書フィンガープリント一致を確認する HostnameVerifier。
     */
    fun createPinningHostnameVerifier(expectedFingerprint: String): HostnameVerifier {
        val expected = Protocol.normalizeFingerprint(expectedFingerprint)
        val expectedBytes = expected.toByteArray(Charsets.UTF_8)
        return HostnameVerifier { _: String?, session: SSLSession? ->
            val leaf = runCatching { session?.peerCertificates?.firstOrNull() as? X509Certificate }.getOrNull()
                ?: return@HostnameVerifier false
            val actualBytes = certFingerprint(leaf).toByteArray(Charsets.UTF_8)
            MessageDigest.isEqual(actualBytes, expectedBytes)
        }
    }

    fun createPinnedOkHttpClient(
        expectedFingerprint: String,
        configure: OkHttpClient.Builder.() -> Unit = {},
    ): OkHttpClient {
        val trustManager = createPinningTrustManager(expectedFingerprint)
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
        }
        return OkHttpClient.Builder()
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            .hostnameVerifier(createPinningHostnameVerifier(expectedFingerprint))
            .apply(configure)
            .build()
    }

    fun createServerSslSocketFactory(identity: DeviceTlsIdentity): SSLServerSocketFactory {
        return createIdentitySslContext(identity).serverSocketFactory
    }

    fun createIdentitySslSocketFactory(identity: DeviceTlsIdentity): javax.net.ssl.SSLSocketFactory {
        return createIdentitySslContext(identity).socketFactory
    }

    private fun createIdentitySslContext(identity: DeviceTlsIdentity): SSLContext {
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(identity.keyStore, identity.keyPassword)
        }
        return SSLContext.getInstance("TLS").apply {
            init(kmf.keyManagers, null, SecureRandom())
        }
    }
}
