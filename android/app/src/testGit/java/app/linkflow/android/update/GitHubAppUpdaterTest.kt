package app.linkflow.android.update

import android.content.Context
import app.linkflow.android.data.AppUpdater.Phase
import app.linkflow.android.data.AppUpdater.State
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GitHubAppUpdaterTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val server = MockWebServer()
    private val apk = ByteArray(200_000) { (it % 251).toByte() }
    private val launched = mutableListOf<File>()
    private var canStart = true
    private var trusted = true
    private var now = GitHubAppUpdater.CHECK_INTERVAL_MS * 100
    private val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("test_update", Context.MODE_PRIVATE)

    @Before
    fun setUp() {
        prefs.edit().clear().commit()
        server.start()
    }

    @After
    fun tearDown() = server.shutdown()

    private fun updater(currentVersion: String = "3.3.0") = GitHubAppUpdater(
        currentVersion = currentVersion,
        prefs = prefs,
        downloadDir = File(temp.root, "apks/update"),
        canStart = { canStart },
        verify = { trusted },
        launchInstaller = { launched += it },
        apiUrl = server.url("/latest").toString(),
        isAllowedUrl = { true },
        now = { now },
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    )

    private fun releaseJson(
        version: String = "3.4.0",
        sha256: String = sha256(apk),
        url: String = server.url("/apk").toString(),
        name: String = "LinkFlow-$version.apk",
    ) = """{"tag_name":"v$version","assets":[
        {"name":"LinkFlow-Setup-$version.exe","size":1,"browser_download_url":"$url.exe"},
        {"name":"$name","size":${apk.size},"digest":"sha256:$sha256","browser_download_url":"$url"}]}"""

    private fun sha256(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun enqueueRelease(json: String = releaseJson()) = server.enqueue(MockResponse().setBody(json))
    private fun enqueueApk(bytes: ByteArray = apk) = server.enqueue(MockResponse().setBody(Buffer().write(bytes)))

    private fun GitHubAppUpdater.await(condition: (State) -> Boolean): State = runBlocking {
        withTimeout(10_000) { state.first(condition) }
    }

    private fun GitHubAppUpdater.awaitCheck() = await { it.phase != Phase.CHECKING && it.phase != Phase.IDLE }
    private fun GitHubAppUpdater.awaitDownload() = await { it.phase != Phase.DOWNLOADING }

    @Test
    fun findsNewVersion_downloadsAndOpensInstaller() {
        enqueueRelease()
        enqueueApk()
        val updater = updater()
        updater.check()
        assertEquals(State(Phase.AVAILABLE, "3.4.0", apk.size.toLong()), updater.awaitCheck())
        assertEquals(0, launched.size)

        updater.downloadAndInstall()
        assertNull(updater.awaitDownload().message)
        assertEquals("LinkFlow-3.4.0.apk", launched.single().name)
        assertTrue(apk.contentEquals(launched.single().readBytes()))

        // 確認画面でやめて押し直したときは、ダウンロードし直さない
        updater.downloadAndInstall()
        updater.awaitDownload()
        assertEquals(2, launched.size)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun tapRightAfterCheckFinished_isNotIgnored() = repeat(50) {
        enqueueRelease()
        enqueueApk()
        val updater = updater()
        updater.check()
        // 結果が出た瞬間に押す
        runBlocking(Dispatchers.Unconfined) { updater.state.first { it.phase == Phase.AVAILABLE } }
        updater.downloadAndInstall()
        updater.awaitDownload()
        assertEquals(it + 1, launched.size)
        File(temp.root, "apks").deleteRecursively()
    }

    @Test
    fun sameOrOlderVersion_isLatest() {
        enqueueRelease(releaseJson("3.3.0"))
        val updater = updater()
        updater.check()
        assertEquals(Phase.LATEST, updater.awaitCheck().phase)
    }

    @Test
    fun brokenFile_isNotInstalled() {
        enqueueRelease()
        enqueueApk(apk.copyOf().also { it[10] = 99 })
        val updater = updater()
        updater.check()
        updater.awaitCheck()
        updater.downloadAndInstall()
        assertTrue(updater.awaitDownload().message!!.contains("ダウンロードできませんでした"))
        assertTrue(launched.isEmpty())
    }

    @Test
    fun differentSigner_isNotInstalledAndDeleted() {
        trusted = false
        enqueueRelease()
        enqueueApk()
        val updater = updater()
        updater.check()
        updater.awaitCheck()
        updater.downloadAndInstall()
        assertTrue(updater.awaitDownload().message!!.contains("同じ作者"))
        assertTrue(launched.isEmpty())
        assertFalse(File(temp.root, "apks/update/LinkFlow-3.4.0.apk").exists())
    }

    @Test
    fun whilePresentingOrTransferring_doesNothing() {
        val updater = updater()
        canStart = false
        updater.checkIfDue()
        assertEquals(Phase.IDLE, updater.state.value.phase)
        assertEquals(0, server.requestCount)

        enqueueRelease()
        updater.check()
        updater.awaitCheck()
        updater.downloadAndInstall()
        assertNotNull(updater.state.value.message)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun autoCheck_isOncePerDay_andRespectsSetting() {
        enqueueRelease(releaseJson("3.3.0"))
        updater().run { checkIfDue(); awaitCheck() }
        now += GitHubAppUpdater.CHECK_INTERVAL_MS - 1
        updater().checkIfDue()
        assertEquals(1, server.requestCount)

        now += 1
        updater().run { autoCheckEnabled = false; checkIfDue() }
        assertEquals(1, server.requestCount)

        enqueueRelease(releaseJson("3.3.0"))
        updater().run { autoCheckEnabled = true; checkIfDue(); awaitCheck() }
        assertEquals(2, server.requestCount)
    }

    @Test
    fun foundButNotInstalled_isCheckedAgainAfterRestart() {
        enqueueRelease()
        updater().run { checkIfDue(); awaitCheck() }
        enqueueRelease()
        assertEquals(Phase.AVAILABLE, updater().run { checkIfDue(); awaitCheck() }.phase)
    }

    @Test
    fun failedCheck_isRetriedAfterAnHour() {
        server.enqueue(MockResponse().setResponseCode(500))
        val updater = updater()
        updater.checkIfDue()
        assertEquals(Phase.ERROR, updater.awaitCheck().phase)
        updater.checkIfDue()
        assertEquals(1, server.requestCount)
        now += GitHubAppUpdater.RETRY_INTERVAL_MS
        enqueueRelease()
        updater.checkIfDue()
        updater.await { it.phase == Phase.AVAILABLE }
    }

    @Test
    fun dismissedVersion_isNotNotifiedAgain() {
        val updater = updater()
        assertTrue(updater.shouldNotify("3.4.0"))
        updater.dismissNotice("3.4.0")
        assertFalse(updater.shouldNotify("3.4.0"))
        assertTrue(updater.shouldNotify("3.5.0"))
    }

    @Test
    fun parseRelease_ignoresUnexpectedAssets() {
        val good = "https://github.com/ichida0828/linkflow/releases/download/v3.4.0/LinkFlow-3.4.0.apk"
        assertEquals("3.4.0", parseRelease(releaseJson(url = good))?.version)
        assertNull(parseRelease(releaseJson(url = "https://example.com/LinkFlow-3.4.0.apk")))
        assertNull(parseRelease(releaseJson(url = good, name = "other.apk")))
        assertNull(parseRelease("""{"tag_name":"v3.4.0","assets":[]}"""))
    }

    @Test
    fun versions_areComparedAsNumbers() {
        assertTrue(isNewerVersion("3.10.0", "3.9.9"))
        assertTrue(isNewerVersion("v4.0", "3.9.9"))
        assertFalse(isNewerVersion("3.3.0", "3.3.0"))
        assertFalse(isNewerVersion("3.2.9", "3.3.0"))
        assertFalse(isNewerVersion("3.4.0-beta", "3.3.0"))
    }

    @Test
    fun apkIdentity_requiresSameAppSameSignerAndNewerVersion() {
        val installed = ApkVerifier.Identity("app.linkflow.android", 330, setOf("a"))
        assertTrue(ApkVerifier.isTrustedUpdate(installed, installed.copy(versionCode = 340)))
        assertFalse(ApkVerifier.isTrustedUpdate(installed, installed))
        assertFalse(ApkVerifier.isTrustedUpdate(installed, installed.copy(versionCode = 340, signers = setOf("b"))))
        assertFalse(ApkVerifier.isTrustedUpdate(installed, installed.copy(versionCode = 340, packageName = "x")))
        assertFalse(ApkVerifier.isTrustedUpdate(installed, null))
        val unsigned = installed.copy(signers = emptySet())
        assertFalse(ApkVerifier.isTrustedUpdate(unsigned, unsigned.copy(versionCode = 340)))
    }
}
