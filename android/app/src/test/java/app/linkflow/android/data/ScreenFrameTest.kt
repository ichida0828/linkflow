package app.linkflow.android.data

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ScreenFrameTest {

    @Test
    fun packAndUnpack_roundTripAndBigEndianHeader() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x11, 0x22, 0xFF.toByte(), 0xD9.toByte())
        val packed = Protocol.packScreenFrame(width = 540, height = 1200, jpegBytes = jpeg)

        assertEquals(8 + jpeg.size, packed.size)
        val header = ByteBuffer.wrap(packed, 0, 8).order(ByteOrder.BIG_ENDIAN)
        assertEquals(540, header.int)
        assertEquals(1200, header.int)

        val unpacked = Protocol.unpackScreenFrame(packed)
        assertNotNull(unpacked)
        assertEquals(540, unpacked!!.width)
        assertEquals(1200, unpacked.height)
        assertArrayEquals(jpeg, unpacked.jpegBytes)
    }

    @Test
    fun unpackScreenFrame_rejectsCorruptedFrames() {
        // 空・8バイト未満
        assertNull(Protocol.unpackScreenFrame(ByteArray(0)))
        assertNull(Protocol.unpackScreenFrame(ByteArray(7)))

        // 8バイトちょうど（JPEG ペイロードなし）
        val headerOnly = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putInt(540).putInt(1200).array()
        assertNull(Protocol.unpackScreenFrame(headerOnly))

        // 幅または高さが 0
        val zeroWidth = ByteBuffer.allocate(10).order(ByteOrder.BIG_ENDIAN)
            .putInt(0).putInt(1200).put(byteArrayOf(1, 2)).array()
        assertNull(Protocol.unpackScreenFrame(zeroWidth))

        val zeroHeight = ByteBuffer.allocate(10).order(ByteOrder.BIG_ENDIAN)
            .putInt(540).putInt(0).put(byteArrayOf(1, 2)).array()
        assertNull(Protocol.unpackScreenFrame(zeroHeight))

        // 符号なし 32bit 範囲の異常値（負値 / 上限超過）
        val hugeDim = ByteBuffer.allocate(10).order(ByteOrder.BIG_ENDIAN)
            .putInt(-1).putInt(1200).put(byteArrayOf(1, 2)).array()
        assertNull(Protocol.unpackScreenFrame(hugeDim))
    }

    @Test(expected = IllegalArgumentException::class)
    fun packScreenFrame_rejectsEmptyJpeg() {
        Protocol.packScreenFrame(540, 1200, ByteArray(0))
    }

    @Test(expected = IllegalArgumentException::class)
    fun packScreenFrame_rejectsZeroWidth() {
        Protocol.packScreenFrame(0, 1200, byteArrayOf(1, 2))
    }
}
