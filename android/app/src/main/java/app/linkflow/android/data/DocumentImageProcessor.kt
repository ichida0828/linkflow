package app.linkflow.android.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 書類スキャン撮影画像の白黒コントラスト強調、JPEG 圧縮、単一ページ PDF 化、ファイル名生成を担うユーティリティ。
 */
object DocumentImageProcessor {

    private const val A4_SHORT_PT = 595
    private const val A4_LONG_PT = 842
    private const val PDF_MARGIN_PT = 20f
    private const val DEFAULT_MAX_EDGE_PX = 2400

    /**
     * 元 Bitmap を変更せず、グレースケール化＋高コントラスト強調した新規 Bitmap を返す。
     */
    fun enhanceDocumentBitmap(source: Bitmap): Bitmap {
        val width = source.width.coerceAtLeast(1)
        val height = source.height.coerceAtLeast(1)
        val safeSource = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            source.config == Bitmap.Config.HARDWARE
        ) {
            source.copy(Bitmap.Config.ARGB_8888, false) ?: source
        } else {
            source
        }

        val pixels = IntArray(width * height)
        safeSource.getPixels(pixels, 0, width, 0, 0, width, height)
        for (i in pixels.indices) {
            val px = pixels[i]
            val a = (px ushr 24) and 0xFF
            val r = (px ushr 16) and 0xFF
            val g = (px ushr 8) and 0xFF
            val b = px and 0xFF
            // BT.601 近似輝度に対してコントラスト 1.65 倍 + 明度オフセット +18 を適用
            val lum = (77 * r + 150 * g + 29 * b) shr 8
            val c = (((lum - 128) * 165) / 100 + 146).coerceIn(0, 255)
            pixels[i] = (a shl 24) or (c shl 16) or (c shl 8) or c
        }

        val result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        result.setPixels(pixels, 0, width, 0, 0, width, height)
        if (safeSource !== source) {
            safeSource.recycle()
        }
        return result
    }

    /**
     * Bitmap を JPEG バイト配列へ圧縮する。
     */
    fun compressToJpeg(bitmap: Bitmap, quality: Int = 88): ByteArray {
        val clampedQuality = quality.coerceIn(1, 100)
        return ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, clampedQuality, out)
            out.toByteArray()
        }
    }

    /**
     * Bitmap を A4 サイズ（縦横自動判定）の 1 ページ PDF バイト配列へ変換する（PDF 1.4 / JPEG DCTDecode）。
     */
    fun encodeSinglePagePdf(bitmap: Bitmap): ByteArray {
        val srcWidth = bitmap.width.coerceAtLeast(1)
        val srcHeight = bitmap.height.coerceAtLeast(1)
        val isLandscape = srcWidth > srcHeight
        val pageWidth = if (isLandscape) A4_LONG_PT else A4_SHORT_PT
        val pageHeight = if (isLandscape) A4_SHORT_PT else A4_LONG_PT

        val availWidth = (pageWidth - PDF_MARGIN_PT * 2f).coerceAtLeast(1f)
        val availHeight = (pageHeight - PDF_MARGIN_PT * 2f).coerceAtLeast(1f)
        val scale = minOf(availWidth / srcWidth, availHeight / srcHeight)
        val drawWidth = srcWidth * scale
        val drawHeight = srcHeight * scale
        val left = (pageWidth - drawWidth) / 2f
        val bottom = (pageHeight - drawHeight) / 2f

        val safeBitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            bitmap.config == Bitmap.Config.HARDWARE
        ) {
            bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: bitmap
        } else {
            bitmap
        }

        return try {
            val jpegBytes = compressToJpeg(safeBitmap, quality = 90)
            val contentStream = String.format(
                Locale.US,
                "q %.2f 0 0 %.2f %.2f %.2f cm /Im0 Do Q\n",
                drawWidth,
                drawHeight,
                left,
                bottom,
            ).toByteArray(StandardCharsets.US_ASCII)

            val out = ByteArrayOutputStream()
            val offsets = IntArray(6) // obj 1..5 用のバイト開始位置
            fun writeAscii(text: String) {
                out.write(text.toByteArray(StandardCharsets.ISO_8859_1))
            }

            writeAscii("%PDF-1.4\n%\u00E2\u00E3\u00CF\u00D3\n")

            offsets[1] = out.size()
            writeAscii("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")

            offsets[2] = out.size()
            writeAscii("2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n")

            offsets[3] = out.size()
            writeAscii(
                "3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 $pageWidth $pageHeight] " +
                    "/Resources << /XObject << /Im0 4 0 R >> >> /Contents 5 0 R >>\nendobj\n",
            )

            offsets[4] = out.size()
            writeAscii(
                "4 0 obj\n<< /Type /XObject /Subtype /Image /Width $srcWidth /Height $srcHeight " +
                    "/ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode /Length ${jpegBytes.size} >>\nstream\n",
            )
            out.write(jpegBytes)
            writeAscii("\nendstream\nendobj\n")

            offsets[5] = out.size()
            writeAscii("5 0 obj\n<< /Length ${contentStream.size} >>\nstream\n")
            out.write(contentStream)
            writeAscii("endstream\nendobj\n")

            val xrefOffset = out.size()
            writeAscii("xref\n0 6\n0000000000 65535 f \n")
            for (i in 1..5) {
                writeAscii(String.format(Locale.US, "%010d 00000 n \n", offsets[i]))
            }
            writeAscii("trailer\n<< /Size 6 /Root 1 0 R >>\nstartxref\n$xrefOffset\n%%EOF\n")
            out.toByteArray()
        } finally {
            if (safeBitmap !== bitmap) {
                safeBitmap.recycle()
            }
        }
    }

    /**
     * スキャンモードに応じたファイル名（YYYYMMDD_HHmmss_scan.jpg / .pdf）を生成する。
     */
    fun buildScanFileName(
        mode: String,
        timestampMs: Long = System.currentTimeMillis(),
    ): String {
        val normalized = Protocol.normalizeScanMode(mode)
        val ext = if (normalized == Protocol.SCAN_MODE_DOCUMENT_PDF) "pdf" else "jpg"
        val formatter = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
        val stamp = formatter.format(Date(timestampMs))
        return "${stamp}_scan.$ext"
    }

    /**
     * URI から OOM を避けつつ長辺上限付き・EXIF 回転補正済みで Bitmap を読み込む。
     */
    fun decodeSampledAndRotatedBitmap(
        context: Context,
        uri: Uri,
        maxEdgePx: Int = DEFAULT_MAX_EDGE_PX,
    ): Bitmap? {
        val limit = maxEdgePx.coerceAtLeast(320)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val decoded = runCatching {
                val source = ImageDecoder.createSource(context.contentResolver, uri)
                ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val srcW = info.size.width
                    val srcH = info.size.height
                    val longest = max(srcW, srcH)
                    if (longest > limit && srcW > 0 && srcH > 0) {
                        val ratio = limit.toFloat() / longest.toFloat()
                        val targetW = (srcW * ratio).roundToInt().coerceAtLeast(1)
                        val targetH = (srcH * ratio).roundToInt().coerceAtLeast(1)
                        decoder.setTargetSize(targetW, targetH)
                    }
                }
            }.getOrNull()
            if (decoded != null) return decoded
        }

        // API 26-27 または ImageDecoder 失敗時のフォールバック
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, boundsOpts)
        } ?: return null

        val srcW = boundsOpts.outWidth
        val srcH = boundsOpts.outHeight
        if (srcW <= 0 || srcH <= 0) return null

        var sampleSize = 1
        while (max(srcW / sampleSize, srcH / sampleSize) > limit) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val rawBitmap = context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOpts)
        } ?: return null

        val orientation = context.contentResolver.openInputStream(uri)?.use { stream ->
            runCatching {
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        } ?: ExifInterface.ORIENTATION_NORMAL

        return applyExifOrientation(rawBitmap, orientation)
    }

    private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.preScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.preScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.preScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.preScale(-1f, 1f)
            }
            else -> return bitmap
        }
        return runCatching {
            val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            if (rotated !== bitmap) bitmap.recycle()
            rotated
        }.getOrDefault(bitmap)
    }
}
