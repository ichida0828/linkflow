package app.linkflow.android.data

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AuthStoreTest {

    private lateinit var authStore: AuthStore

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("test_auth_prefs", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        authStore = AuthStore(prefs)
    }

    @Test
    fun deviceId_isGeneratedOnceAndPersisted() {
        val first = authStore.getOrCreateDeviceId()
        val second = authStore.getOrCreateDeviceId()
        assertTrue(first.isNotBlank())
        assertEquals(first, second)
    }

    @Test
    fun saveAndClearPairing_persistsAndRemovesPcInfo() {
        assertFalse(authStore.isPaired())
        assertTrue(authStore.relayEnabled)
        assertEquals(AuthStore.DEFAULT_RELAY_URL, authStore.relayUrl)

        authStore.savePairing(
            pcId = "pc-001",
            pcName = "MY-WIN-PC",
            authToken = "token-secret-123",
            pcCertFingerprint = "AB".repeat(32),
            hosts = listOf("192.168.1.50", "192.168.43.2"),
            pcPort = 51820,
            relayUrl = "https://relay.example.workers.dev/",
        )

        assertTrue(authStore.isPaired())
        assertEquals("pc-001", authStore.pcId)
        assertEquals("MY-WIN-PC", authStore.pcName)
        assertEquals("token-secret-123", authStore.authToken)
        assertEquals("ab".repeat(32), authStore.pcCertFingerprint)
        assertEquals(listOf("192.168.1.50", "192.168.43.2"), authStore.getLastHosts())
        assertEquals("https://relay.example.workers.dev", authStore.relayUrl)

        // relayUrl が空の再ペアリングでは既存の中継 URL を上書きしない
        authStore.savePairing(
            pcId = "pc-001",
            pcName = "MY-WIN-PC",
            authToken = "token-secret-123",
            pcCertFingerprint = "AB".repeat(32),
            hosts = listOf("192.168.1.50"),
            pcPort = 51820,
            relayUrl = null,
        )
        assertEquals("https://relay.example.workers.dev", authStore.relayUrl)

        authStore.addOrPromoteHost("192.168.43.2")
        assertEquals(listOf("192.168.43.2", "192.168.1.50"), authStore.getLastHosts())

        authStore.relayEnabled = false
        assertFalse(authStore.relayEnabled)

        authStore.clearPairing()
        assertFalse(authStore.isPaired())
        assertNull(authStore.pcId)
        assertNull(authStore.authToken)
        assertEquals(AuthStore.DEFAULT_RELAY_URL, authStore.relayUrl)
        assertTrue(authStore.getLastHosts().isEmpty())
    }

    @Test
    fun settings_saveAndRestoreCorrectly() {
        assertEquals(AuthStore.MeteredSyncMode.THUMBNAIL_ONLY, authStore.meteredSyncMode)
        assertTrue(authStore.effectiveMeteredForPc(true))
        assertFalse(authStore.shouldSuppressAutoPhotoPush(true))

        authStore.setDeviceName("Xperia 1 VI")
        authStore.manualPcIp = "192.168.10.5"
        authStore.meteredSyncMode = AuthStore.MeteredSyncMode.FULL_SYNC
        authStore.serviceEnabled = false

        assertEquals("Xperia 1 VI", authStore.getDeviceName())
        assertEquals("192.168.10.5", authStore.manualPcIp)
        assertEquals(AuthStore.MeteredSyncMode.FULL_SYNC, authStore.meteredSyncMode)
        assertFalse(authStore.effectiveMeteredForPc(true))
        assertFalse(authStore.shouldSuppressAutoPhotoPush(true))
        assertFalse(authStore.serviceEnabled)

        authStore.meteredSyncMode = AuthStore.MeteredSyncMode.MANUAL_ONLY
        assertEquals(AuthStore.MeteredSyncMode.MANUAL_ONLY, authStore.meteredSyncMode)
        assertTrue(authStore.effectiveMeteredForPc(true))
        assertTrue(authStore.shouldSuppressAutoPhotoPush(true))
        assertFalse(authStore.shouldSuppressAutoPhotoPush(false))
    }

    @Test
    fun phase2Settings_defaultsPersistAndFilterPackagesCorrectly() {
        assertTrue(authStore.clipboardSyncEnabled)
        assertTrue(authStore.notificationMirrorEnabled)
        assertEquals(AuthStore.FILTER_MODE_ALL, authStore.notificationFilterMode)
        assertTrue(authStore.allowedNotificationPackages.isEmpty())
        assertTrue(authStore.isNotificationPackageAllowed("jp.naver.line.android"))

        authStore.clipboardSyncEnabled = false
        authStore.notificationMirrorEnabled = false
        authStore.notificationFilterMode = AuthStore.FILTER_MODE_ALLOWLIST
        authStore.allowedNotificationPackages = setOf("jp.naver.line.android", "com.Slack")

        assertFalse(authStore.clipboardSyncEnabled)
        assertFalse(authStore.notificationMirrorEnabled)
        assertEquals(AuthStore.FILTER_MODE_ALLOWLIST, authStore.notificationFilterMode)
        assertEquals(setOf("jp.naver.line.android", "com.Slack"), authStore.allowedNotificationPackages)
        assertTrue(authStore.isNotificationPackageAllowed("jp.naver.line.android"))
        assertFalse(authStore.isNotificationPackageAllowed("com.example.other"))

        authStore.notificationFilterMode = "invalid_mode"
        assertEquals(AuthStore.FILTER_MODE_ALL, authStore.notificationFilterMode)
    }

    @Test
    fun onboardingShown_既定はfalse() {
        assertFalse(authStore.onboardingShown)
    }

    @Test
    fun onboardingShown_trueを保存すると読み直してもtrue() {
        authStore.onboardingShown = true
        val reloaded = AuthStore(
            RuntimeEnvironment.getApplication().getSharedPreferences("test_auth_prefs", Context.MODE_PRIVATE),
        )
        assertTrue(reloaded.onboardingShown)
    }

    @Test
    fun onboardingShown_clearPairing後もtrueのまま() {
        authStore.onboardingShown = true
        authStore.clearPairing()
        assertTrue(authStore.onboardingShown)
    }
}
