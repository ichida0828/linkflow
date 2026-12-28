package app.linkflow.android.data

import android.content.ClipData
import org.robolectric.RuntimeEnvironment
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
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
    fun clipsFromPcCarrySyncedMark() {
        val clip = ClipboardHelper.markSynced(ClipData.newPlainText("LinkFlow", "abc"))
        assertNotNull(clip.description.extras)
        assertTrue(clip.description.extras.getBoolean("app.linkflow.clip.SYNCED"))
    }
}
