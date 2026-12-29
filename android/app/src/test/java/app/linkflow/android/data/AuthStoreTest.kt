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
    fun 同意が要る版では_答えるまでクリップボードも写真も送らない() {
        assertFalse(authStore.canSyncClipboard(consentRequired = true))
        assertFalse(authStore.canSharePhotoList(consentRequired = true))
        // Git 版は今までどおり
        assertTrue(authStore.canSyncClipboard(consentRequired = false))
        assertTrue(authStore.canSharePhotoList(consentRequired = false))

        authStore.answerSyncConsent(agreed = true)
        assertTrue(authStore.canSyncClipboard(consentRequired = true))
        assertTrue(authStore.canSharePhotoList(consentRequired = true))
    }

    @Test
    fun 同意しなければ両方オフになり_あとから1つずつ変えられる() {
        authStore.answerSyncConsent(agreed = false)
        assertTrue(authStore.syncConsentAnswered)
        assertFalse(authStore.canSyncClipboard(consentRequired = true))
        assertFalse(authStore.canSharePhotoList(consentRequired = true))

        authStore.photoListEnabled = true
        assertTrue(authStore.canSharePhotoList(consentRequired = true))
        assertFalse(authStore.canSyncClipboard(consentRequired = true))
    }

    @Test
    fun 許されていない間は写真を1枚も渡さない() {
        var allowed = false
        val photo = Protocol.PhotoItem(id = "1", name = "a.jpg", takenAt = 0L, size = 3L, width = 1, height = 1, mimeType = "image/jpeg")
        val gated = GatedPhotoProvider(
            object : PhotoProvider {
                override fun getRecentPhotos(limit: Int) = listOf(photo)
                override fun loadThumbnailJpeg(photoId: String, maxEdgePx: Int) = ByteArray(3)
                override fun openOriginalPhoto(photoId: String) = photo to ByteArray(3).inputStream()
            },
        ) { allowed }
        assertTrue(gated.getRecentPhotos(10).isEmpty())
        assertNull(gated.loadThumbnailJpeg("1", 320))
        assertNull(gated.openOriginalPhoto("1"))

        allowed = true
        assertEquals(listOf(photo), gated.getRecentPhotos(10))
        assertEquals(3, gated.loadThumbnailJpeg("1", 320)!!.size)
        assertEquals(photo, gated.openOriginalPhoto("1")!!.first)
    }

    @Test
    fun 同意が要る版では_同意するまで通知を送らない() {
        // 転送のスイッチは初めからオン。それだけでは送らない
        assertTrue(authStore.notificationMirrorEnabled)
        assertFalse(authStore.canMirrorNotifications(consentRequired = true))
        assertTrue(authStore.canMirrorNotifications(consentRequired = false))

        authStore.notificationConsentGiven = true
        assertTrue(authStore.canMirrorNotifications(consentRequired = true))

        authStore.notificationMirrorEnabled = false
        assertFalse(authStore.canMirrorNotifications(consentRequired = true))
        assertFalse(authStore.canMirrorNotifications(consentRequired = false))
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

        authStore.setDeviceName("Test Phone")
        authStore.manualPcIp = "192.168.1.103"
        authStore.meteredSyncMode = AuthStore.MeteredSyncMode.FULL_SYNC
        authStore.serviceEnabled = false

        assertEquals("Test Phone", authStore.getDeviceName())
        assertEquals("192.168.1.103", authStore.manualPcIp)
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
    fun guideStep_途中の段を保存し_nullで消える() {
        assertNull(authStore.guideStep)
        authStore.guideStep = "PAD"
        assertEquals("PAD", authStore.guideStep)
        authStore.guideStep = null
        assertNull(authStore.guideStep)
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

    @Test
    fun isLegacyRelayUrl_ハッシュ一覧にあればtrue_末尾スラッシュ付きでもtrue() {
        val hashes = setOf("1f5de126b7a88d9379ca970e2ff26148ae9366dd7a1588bf9bcab6c5a37ec079")
        assertTrue(AuthStore.isLegacyRelayUrl("https://relay.example.com", hashes))
        assertTrue(AuthStore.isLegacyRelayUrl("https://relay.example.com/", hashes))
        assertTrue(AuthStore.isLegacyRelayUrl(" https://relay.example.com/ ", hashes))
        assertFalse(AuthStore.isLegacyRelayUrl("https://other.example.com", hashes))
        assertFalse(AuthStore.isLegacyRelayUrl("https://relay.example.com", emptySet()))
    }

    @Test
    fun isLegacyRelayUrl_既定URLは旧扱いにならない() {
        assertFalse(AuthStore.isLegacyRelayUrl(AuthStore.DEFAULT_RELAY_URL))
        assertTrue(AuthStore.LEGACY_RELAY_URL_SHA256.isNotEmpty())
    }

    @Test
    fun relayUrl_自前のURLはそのまま残る() {
        authStore.relayUrl = "https://relay.example.com"
        assertEquals("https://relay.example.com", authStore.relayUrl)
    }

    private fun pair(id: String, relayUrl: String?) = authStore.savePairing(
        pcId = id,
        pcName = id,
        authToken = "token-$id",
        pcCertFingerprint = "AB".repeat(32),
        hosts = emptyList(),
        relayUrl = relayUrl,
    )

    @Test
    fun relayUrl_別のPCとペアリングしてもほかのPCの中継先は変わらない() {
        pair("pc-a", AuthStore.DEFAULT_RELAY_URL)
        pair("pc-b", "https://other.example.com")
        assertEquals("https://other.example.com", authStore.relayUrl)

        authStore.setActivePc("pc-a")
        assertEquals(AuthStore.DEFAULT_RELAY_URL, authStore.relayUrl)

        // 設定画面での変更も、いまの PC だけに効く
        authStore.relayUrl = "https://mine.example.com"
        assertEquals("https://mine.example.com", authStore.relayUrl)
        authStore.setActivePc("pc-b")
        assertEquals("https://other.example.com", authStore.relayUrl)

        authStore.removePc("pc-b")
        assertEquals("https://mine.example.com", authStore.relayUrl)
    }

    @Test
    fun relayUrl_以前の版の共通の設定は引き継ぐ() {
        authStore.relayUrl = "https://mine.example.com" // まだ PC がないので共通の設定に入る
        pair("pc-a", null)
        assertEquals("https://mine.example.com", authStore.relayUrl)
        // 空にすると「使わない」
        authStore.relayUrl = ""
        assertEquals("", authStore.relayUrl)
    }

    @Test
    fun isOfficialRelay_既定のURLだけがtrue() {
        assertTrue(AuthStore.isOfficialRelay(AuthStore.DEFAULT_RELAY_URL))
        assertTrue(AuthStore.isOfficialRelay(AuthStore.DEFAULT_RELAY_URL + "/"))
        assertFalse(AuthStore.isOfficialRelay(AuthStore.DEFAULT_RELAY_URL + ".example.com"))
        assertFalse(AuthStore.isOfficialRelay(AuthStore.DEFAULT_RELAY_URL.replace("https", "http")))
        assertFalse(AuthStore.isOfficialRelay(""))
    }
}
