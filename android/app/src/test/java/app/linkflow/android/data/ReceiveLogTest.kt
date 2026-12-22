package app.linkflow.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReceiveLogTest {

    @Test
    fun 新しい順に並び_同じものは1件にまとまる() {
        var now = 0L
        val log = ReceiveLog { ++now }
        log.addFile("a.pdf", "/x/a.pdf", "application/pdf", Protocol.TransferKind.FILE)
        log.addFile("b.png", "/x/b.png", "image/png", Protocol.TransferKind.PHOTO)
        log.addFile("a.pdf", "/x/a.pdf", "application/pdf", Protocol.TransferKind.FILE)
        assertEquals(listOf("a.pdf", "b.png"), log.files.value.map { it.name })
    }

    @Test
    fun 件数の上限を超えたら古いものから消える() {
        val log = ReceiveLog()
        repeat(ReceiveLog.MAX_FILES + 5) { i ->
            log.addFile("f$i", "/x/f$i", "text/plain", Protocol.TransferKind.FILE)
        }
        assertEquals(ReceiveLog.MAX_FILES, log.files.value.size)
        assertEquals("f${ReceiveLog.MAX_FILES + 4}", log.files.value.first().name)
    }

    @Test
    fun 空の文字は覚えず_消すと全部なくなる() {
        val log = ReceiveLog()
        log.setClip("  ", null)
        assertNull(log.clip.value)
        log.setClip("https://example.com", "h")
        assertEquals("https://example.com", log.clip.value?.text)
        log.clear()
        assertNull(log.clip.value)
        assertEquals(0, log.files.value.size)
    }

    @Test
    fun アイコンの種類() {
        assertEquals(ReceivedFileIcon.APK, receivedFileIconFor("app.apk", "application/octet-stream", Protocol.TransferKind.FILE))
        assertEquals(ReceivedFileIcon.IMAGE, receivedFileIconFor("a.jpg", "image/jpeg", Protocol.TransferKind.FILE))
        assertEquals(ReceivedFileIcon.DOCUMENT, receivedFileIconFor("a.pdf", "application/pdf", Protocol.TransferKind.FILE))
        assertEquals(ReceivedFileIcon.OTHER, receivedFileIconFor("a.zip", "application/zip", Protocol.TransferKind.FILE))
    }
}
