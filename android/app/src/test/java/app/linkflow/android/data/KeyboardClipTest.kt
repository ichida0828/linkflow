package app.linkflow.android.data

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.PersistableBundle
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.robolectric.Shadows.shadowOf
import org.robolectric.RuntimeEnvironment
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class KeyboardClipTest {
    private val helper = ClipboardHelper(RuntimeEnvironment.getApplication())

    @Test
    fun stateFollowsPairingAndSyncSetting() {
        assertEquals("not_paired", KeyboardClip.state(paired = false, syncAllowed = true))
        assertEquals("sync_off", KeyboardClip.state(paired = true, syncAllowed = false))
        assertEquals("ready", KeyboardClip.state(paired = true, syncAllowed = true))
    }

    @Test
    fun readLimitedKeepsExactLimitAndRejectsMore() {
        val bytes = ByteArray(40_000) { it.toByte() }
        assertArrayEquals(bytes, KeyboardClip.readLimited(ByteArrayInputStream(bytes), 40_000))
        assertNull(KeyboardClip.readLimited(ByteArrayInputStream(bytes), 39_999))
    }

    @Test
    fun textKeepsContentAndRejectsBlank() {
        assertEquals(" あ\n", helper.textContent(" あ\n")?.text)
        assertEquals(Protocol.sha256Hex(" あ\n"), helper.textContent(" あ\n")?.hash)
        assertNull(helper.textContent(" \n"))
    }

    @Test
    fun autoSyncSkipsOnlySensitiveClips() {
        val clip = ClipData.newPlainText("", "secret")
        assertFalse(ClipboardHelper.isSensitive(null))
        assertFalse(ClipboardHelper.isSensitive(clip.description))
        assertFalse(ClipboardHelper.isSensitive(ClipboardHelper.markSynced(ClipData.newPlainText("", "a")).description))
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        assertTrue(ClipboardHelper.isSensitive(clip.description))
    }

    @Test
    fun sensitiveClipIsNotSentAutomatically() {
        val app = RuntimeEnvironment.getApplication()
        val clip = ClipData.newPlainText("", "secret")
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        app.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        val client = PcClient(AuthStore(app), NetworkMonitor(app), { error("未ペアリングでは使わない") })
        assertEquals(ClipboardHelper.SyncResult.SkippedSensitive, sync(client, force = false))
        // 自分で送ったときは印を見ない（ペアリングしていないので、送信は失敗になる）
        assertTrue(sync(client, force = true) is ClipboardHelper.SyncResult.Failed)
    }

    /** 中で main スレッドに切り替えるので、別スレッドで動かし、その間 main の順番待ちを進める */
    private fun sync(client: PcClient, force: Boolean): ClipboardHelper.SyncResult {
        val result = CoroutineScope(Dispatchers.Default).async { helper.syncCurrentClipboardToPc(client, force) }
        val deadline = System.nanoTime() + 20_000_000_000
        while (!result.isCompleted && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        return runBlocking { withTimeout(1_000) { result.await() } }
    }

    @Test
    fun clipsFromPcCarrySyncedMark() {
        val clip = ClipboardHelper.markSynced(ClipData.newPlainText("LinkFlow", "abc"))
        assertNotNull(clip.description.extras)
        assertTrue(clip.description.extras.getBoolean("app.linkflow.clip.SYNCED"))
    }
}
