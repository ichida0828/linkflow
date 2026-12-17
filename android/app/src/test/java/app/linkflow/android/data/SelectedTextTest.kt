package app.linkflow.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SelectedTextTest {
    @Test
    fun keepsTextAsIs() {
        assertEquals("  こんにちは\n", SelectedText.usable("  こんにちは\n"))
    }

    @Test
    fun rejectsBlankOrNull() {
        assertNull(SelectedText.usable(null))
        assertNull(SelectedText.usable(" \n\t"))
    }

    @Test
    fun rejectsTextOverLimit() {
        val ok = "a".repeat(Protocol.MAX_CLIPBOARD_TEXT_BYTES)
        assertEquals(ok, SelectedText.usable(ok))
        // 「あ」は UTF-8 で 3 バイトなので、文字数が少なくても上限を超える
        assertNull(SelectedText.usable("あ".repeat(Protocol.MAX_CLIPBOARD_TEXT_BYTES / 3 + 1)))
    }
}
