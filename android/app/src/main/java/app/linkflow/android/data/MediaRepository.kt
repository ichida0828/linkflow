package app.linkflow.android.data

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Size
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 写真一覧・サムネイル・原本ストリームを提供するインターフェース（テスト差し替え対応）。
 */
interface PhotoProvider {
    fun getRecentPhotos(limit: Int): List<Protocol.PhotoItem>
    fun loadThumbnailJpeg(photoId: String, maxEdgePx: Int = 320): ByteArray?
    fun openOriginalPhoto(photoId: String): Pair<Protocol.PhotoItem, InputStream>?
}

data class LocalPhoto(
    val item: Protocol.PhotoItem,
    val contentUri: Uri,
)

/**
 * MediaStore から端末内の最新写真を取得し、サムネイル生成と新規撮影監視を行うリポジトリ。
 */
class MediaRepository(private val context: Context) : PhotoProvider {

    private val resolver: ContentResolver = context.contentResolver
    private var observer: ContentObserver? = null
    private var debounceJob: Job? = null
    private var lastKnownTopPhotoId: String? = null

    fun getRecentLocalPhotos(limit: Int = 40): List<LocalPhoto> {
        val safeLimit = limit.coerceIn(1, 200)
        val projection = buildList {
            add(MediaStore.Images.Media._ID)
            add(MediaStore.Images.Media.DISPLAY_NAME)
            add(MediaStore.Images.Media.MIME_TYPE)
            add(MediaStore.Images.Media.SIZE)
            add(MediaStore.Images.Media.DATE_TAKEN)
            add(MediaStore.Images.Media.DATE_ADDED)
            add(MediaStore.Images.Media.WIDTH)
            add(MediaStore.Images.Media.HEIGHT)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(MediaStore.Images.Media.IS_PENDING)
            }
        }.toTypedArray()

        val selection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "${MediaStore.Images.Media.IS_PENDING} = 0"
        } else {
            null
        }

        val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC, ${MediaStore.Images.Media.DATE_TAKEN} DESC"
        val results = mutableListOf<LocalPhoto>()

        runCatching {
            resolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                null,
                sortOrder,
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
                val takenCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_TAKEN)
                val addedCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
                val widthCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.WIDTH)
                val heightCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.HEIGHT)

                while (cursor.moveToNext() && results.size < safeLimit) {
                    val id = cursor.getLong(idCol)
                    val name = cursor.getString(nameCol) ?: "image_$id.jpg"
                    val mime = cursor.getString(mimeCol) ?: "image/jpeg"
                    val size = cursor.getLong(sizeCol).coerceAtLeast(0L)
                    val rawTaken = cursor.getLong(takenCol)
                    val addedSec = cursor.getLong(addedCol)
                    val takenAt = if (rawTaken > 0L) rawTaken else addedSec * 1000L
                    val width = cursor.getInt(widthCol).coerceAtLeast(0)
                    val height = cursor.getInt(heightCol).coerceAtLeast(0)
                    val contentUri = ContentUris.withAppendedId(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        id,
                    )

                    results += LocalPhoto(
                        item = Protocol.PhotoItem(
                            id = id.toString(),
                            name = name,
                            mimeType = mime,
                            size = size,
                            takenAt = takenAt,
                            width = width,
                            height = height,
                        ),
                        contentUri = contentUri,
                    )
                }
            }
        }
        return results
    }

    override fun getRecentPhotos(limit: Int): List<Protocol.PhotoItem> =
        getRecentLocalPhotos(limit).map { it.item }

    override fun loadThumbnailJpeg(photoId: String, maxEdgePx: Int): ByteArray? {
        val numericId = photoId.toLongOrNull() ?: return null
        val contentUri = ContentUris.withAppendedId(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            numericId,
        )

        val decodedBitmap: Bitmap? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                resolver.loadThumbnail(contentUri, Size(maxEdgePx, maxEdgePx), null)
            }.getOrNull()
        } else {
            null
        } ?: decodeScaledBitmap(contentUri, maxEdgePx)

        val bitmap = decodedBitmap ?: return null
        val normalized = scaleToMaxEdge(bitmap, maxEdgePx)
        return try {
            ByteArrayOutputStream().use { baos ->
                normalized.compress(Bitmap.CompressFormat.JPEG, 82, baos)
                baos.toByteArray()
            }
        } finally {
            if (normalized !== bitmap) normalized.recycle()
            bitmap.recycle()
        }
    }

    override fun openOriginalPhoto(photoId: String): Pair<Protocol.PhotoItem, InputStream>? {
        val numericId = photoId.toLongOrNull() ?: return null
        val contentUri = ContentUris.withAppendedId(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            numericId,
        )
        val item = queryPhotoById(numericId) ?: return null
        val stream = runCatching { resolver.openInputStream(contentUri) }.getOrNull() ?: return null
        return item to stream
    }

    fun startObservingNewPhotos(
        scope: CoroutineScope,
        onNewPhoto: (Protocol.PhotoItem) -> Unit,
    ) {
        stopObservingNewPhotos()
        lastKnownTopPhotoId = getRecentPhotos(1).firstOrNull()?.id

        val newObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                debounceJob?.cancel()
                debounceJob = scope.launch(Dispatchers.IO) {
                    delay(750L)
                    val latest = getRecentPhotos(1).firstOrNull() ?: return@launch
                    if (latest.id != lastKnownTopPhotoId) {
                        lastKnownTopPhotoId = latest.id
                        onNewPhoto(latest)
                    }
                }
            }
        }
        observer = newObserver
        runCatching {
            resolver.registerContentObserver(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                true,
                newObserver,
            )
        }
    }

    fun stopObservingNewPhotos() {
        debounceJob?.cancel()
        debounceJob = null
        observer?.let {
            runCatching { resolver.unregisterContentObserver(it) }
        }
        observer = null
    }

    private fun queryPhotoById(numericId: Long): Protocol.PhotoItem? {
        val contentUri = ContentUris.withAppendedId(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            numericId,
        )
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.MIME_TYPE,
            MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.WIDTH,
            MediaStore.Images.Media.HEIGHT,
        )
        return runCatching {
            resolver.query(contentUri, projection, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val name = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME))
                    ?: "image_$numericId.jpg"
                val mime = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE))
                    ?: "image/jpeg"
                val size = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)).coerceAtLeast(0L)
                val rawTaken = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_TAKEN))
                val addedSec = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED))
                val takenAt = if (rawTaken > 0L) rawTaken else addedSec * 1000L
                val width = cursor.getInt(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.WIDTH)).coerceAtLeast(0)
                val height = cursor.getInt(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.HEIGHT)).coerceAtLeast(0)
                Protocol.PhotoItem(
                    id = numericId.toString(),
                    name = name,
                    mimeType = mime,
                    size = size,
                    takenAt = takenAt,
                    width = width,
                    height = height,
                )
            }
        }.getOrNull()
    }

    private fun decodeScaledBitmap(contentUri: Uri, maxEdgePx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(contentUri)?.use {
            BitmapFactory.decodeStream(it, null, bounds)
        }
        val origMax = max(bounds.outWidth, bounds.outHeight)
        if (origMax <= 0) return null

        var sampleSize = 1
        while (origMax / (sampleSize * 2) >= maxEdgePx) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val raw = resolver.openInputStream(contentUri)?.use {
            BitmapFactory.decodeStream(it, null, decodeOpts)
        } ?: return null

        val orientation = resolver.openInputStream(contentUri)?.use { input ->
            runCatching {
                ExifInterface(input).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        } ?: ExifInterface.ORIENTATION_NORMAL

        val rotationDegrees = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        if (rotationDegrees == 0f) return raw

        val matrix = Matrix().apply { postRotate(rotationDegrees) }
        val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
        if (rotated !== raw) raw.recycle()
        return rotated
    }

    private fun scaleToMaxEdge(bitmap: Bitmap, maxEdgePx: Int): Bitmap {
        val curMax = max(bitmap.width, bitmap.height)
        if (curMax <= maxEdgePx || curMax <= 0) return bitmap
        val ratio = maxEdgePx.toFloat() / curMax.toFloat()
        val targetW = (bitmap.width * ratio).roundToInt().coerceAtLeast(1)
        val targetH = (bitmap.height * ratio).roundToInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
    }
}
