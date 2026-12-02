package app.linkflow.android.data

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.charset.StandardCharsets

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DocumentImageProcessorTest {

    @Test
    fun enhanceDocumentBitmap_returnsNewGrayscaleBitmapWithoutMutatingSource() {
        val source = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        source.eraseColor(Color.rgb(220, 210, 190))
        val darkColor = Color.rgb(30, 50, 90)
        for (y in 10 until 30) {
            for (x in 10 until 40) {
                source.setPixel(x, y, darkColor)
            }
        }

        val beforePixel = source.getPixel(5, 5)
        val enhanced = DocumentImageProcessor.enhanceDocumentBitmap(source)

        assertNotSame(source, enhanced)
        assertEquals(64, enhanced.width)
        assertEquals(64, enhanced.height)
        assertEquals(beforePixel, source.getPixel(5, 5))

        // グレースケール化されているため R/G/B が一致する
        val bgPixel = enhanced.getPixel(5, 5)
        assertEquals(Color.red(bgPixel), Color.green(bgPixel))
        assertEquals(Color.green(bgPixel), Color.blue(bgPixel))

        val fgPixel = enhanced.getPixel(20, 20)
        assertEquals(Color.red(fgPixel), Color.green(fgPixel))
        assertEquals(Color.green(fgPixel), Color.blue(fgPixel))
        assertTrue(Color.red(bgPixel) > Color.red(fgPixel))
    }

    @Test
    fun compressToJpeg_outputsValidJpegBytes() {
        val bitmap = Bitmap.createBitmap(48, 32, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
        }
        val bytes = DocumentImageProcessor.compressToJpeg(bitmap, quality = 85)
        assertTrue(bytes.size > 4)
        assertEquals(0xFF.toByte(), bytes[0])
        assertEquals(0xD8.toByte(), bytes[1])
    }

    @Test
    fun encodeSinglePagePdf_outputsPdfHeaderAndNonEmptyBytes() {
        val bitmap = Bitmap.createBitmap(120, 160, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.LTGRAY)
        }
        val pdfBytes = DocumentImageProcessor.encodeSinglePagePdf(bitmap)
        assertTrue(pdfBytes.size > 16)
        val header = String(pdfBytes, 0, 5, StandardCharsets.US_ASCII)
        assertEquals("%PDF-", header)
    }

    @Test
    fun buildScanFileName_generatesExpectedExtensionAndTimestampPattern() {
        val ts = 1733011200000L
        val photoName = DocumentImageProcessor.buildScanFileName(Protocol.SCAN_MODE_PHOTO, ts)
        val bwName = DocumentImageProcessor.buildScanFileName(Protocol.SCAN_MODE_DOCUMENT_BW, ts)
        val pdfName = DocumentImageProcessor.buildScanFileName(Protocol.SCAN_MODE_DOCUMENT_PDF, ts)

        assertTrue(Regex("""^\d{8}_\d{6}_scan\.jpg$""").matches(photoName))
        assertTrue(Regex("""^\d{8}_\d{6}_scan\.jpg$""").matches(bwName))
        assertTrue(Regex("""^\d{8}_\d{6}_scan\.pdf$""").matches(pdfName))
    }
}
