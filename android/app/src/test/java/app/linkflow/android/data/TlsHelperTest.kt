package app.linkflow.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.cert.CertificateException

class TlsHelperTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun generateAndPersistIdentity_returnsSameFingerprintOnReload() {
        val p12File = File(tempFolder.root, "device.p12")

        val first = TlsHelper.loadOrCreateIdentity(p12File)
        assertTrue(p12File.exists())
        assertTrue(Protocol.isValidFingerprint(first.fingerprint))
        assertEquals(64, first.fingerprint.length)
        assertEquals(first.fingerprint.lowercase(), first.fingerprint)

        val reloaded = TlsHelper.loadOrCreateIdentity(p12File)
        assertEquals(first.fingerprint, reloaded.fingerprint)
        assertEquals(first.certificate, reloaded.certificate)
    }

    @Test
    fun pinningTrustManager_acceptsMatchingAndRejectsMismatch() {
        val identityA = TlsHelper.generateSelfSignedIdentity()
        val identityB = TlsHelper.generateSelfSignedIdentity()
        assertNotEquals(identityA.fingerprint, identityB.fingerprint)

        val trustManager = TlsHelper.createPinningTrustManager(identityA.fingerprint)

        // 一致する場合は例外なし
        trustManager.checkServerTrusted(arrayOf(identityA.certificate), "RSA")

        // 不一致の場合は CertificateException
        var rejected = false
        try {
            trustManager.checkServerTrusted(arrayOf(identityB.certificate), "RSA")
        } catch (_: CertificateException) {
            rejected = true
        }
        assertTrue("異なる証明書が拒否されるべき", rejected)
    }

    @Test(expected = CertificateException::class)
    fun pinningTrustManager_rejectsEmptyChain() {
        val identity = TlsHelper.generateSelfSignedIdentity()
        val trustManager = TlsHelper.createPinningTrustManager(identity.fingerprint)
        trustManager.checkServerTrusted(emptyArray(), "RSA")
    }
}
