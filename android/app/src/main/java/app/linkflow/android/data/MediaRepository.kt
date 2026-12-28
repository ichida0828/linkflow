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
import android.os.Bundle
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

/** 許されている間だけ写真を渡す。許されていなければ、写真が 1 枚もないときと同じに答える */
class GatedPhotoProvider(
    private val delegate: PhotoProvider,
    private val isAllowed: () -> Boolean,
) : PhotoProvider {
    override fun getRecentPhotos(limit: Int): List<Protocol.PhotoItem> =
        if (isAllowed()) delegate.getRecentPhotos(limit) else emptyList()

    override fun loadThumbnailJpeg(photoId: String, maxEdgePx: Int): ByteArray? =
        if (isAllowed()) delegate.loadThumbnailJpeg(photoId, maxEdgePx) else null

    override fun openOriginalPhoto(photoId: String): Pair<Protocol.PhotoItem, InputStream>? =
        if (isAllowed()) delegate.openOriginalPhoto(photoId) else null
}

data class LocalPhoto(
    val item: Protocol.PhotoItem,
    val contentUri: Uri,
)

/**
 * サムネイル JPEG 用の小容量バイト上限付き LRU キャッシュ。
 */
internal class ThumbnailLruCache(
    private val maxBytes: Int = 3 * 1024 * 1024,
    private val maxEntries: Int = 48,
) {
    private val map = LinkedHashMap<String, ByteArray>(16, 0.75f, true)
    private var currentBytes = 0

    @Synchronized
    fun get(key: String): ByteArray? = map[key]

    @Synchronized
    fun put(key: String, bytes: ByteArray) {
        val old = map.remove(key)
        if (old != null) {
            currentBytes -= old.size
        }
        if (bytes.size > maxBytes || maxEntries <= 0) {
            return
        }
        map[key] = bytes
        currentBytes += bytes.size
        val iter = map.entries.iterator()
        while ((currentBytes > maxBytes || map.size > maxEntries) && iter.hasNext()) {
            val eldest = iter.next()
            currentBytes -= eldest.value.size
            iter.remove()
        }
    }

    @Synchronized
    fun clear() {
        map.clear()
        currentBytes = 0
    }

    @Synchronized
    fun entryCount(): Int = map.size

    @Synchronized
    fun totalBytes(): Int = currentBytes
}

/**
 * MediaStore から端末内の最新写真を取得し、サムネイル生成と新規撮影監視を行うリポジトリ。
 */
class MediaRepository(private val context: Context) : PhotoProvider {

    companion object {
        internal val RECENT_PHOTOS_SORT_ORDER: String =
            "${MediaStore.Images.Media.DATE_ADDED} DESC, ${MediaStore.Images.Media.DATE_TAKEN} DESC"

        /**
         * Android 10 (API 29) 以降の MediaStore クエリ用引数（件数上限と降順ソート）を組み立てる。
         *
         * 複数列に QUERY_ARG_SORT_COLUMNS + DESC を使うと先頭列が昇順になる AOSP 仕様を回避するため、
         * ここでは QUERY_ARG_SQL_SORT_ORDER を使って明示的に各列へ DESC を指定する。
         */
        internal fun buildRecentPhotosQueryArgs(
            limit: Int,
            includePendingFilter: Boolean,
        ): Bundle = Bundle().apply {
            putInt(ContentResolver.QUERY_ARG_LIMIT, limit.coerceIn(1, 200))
            putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, RECENT_PHOTOS_SORT_ORDER)
            if (includePendingFilter) {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.Images.Media.IS_PENDING} = 0")
            }
        }
    }

    private val resolver: ContentResolver = context.contentResolver
    private val thumbnailCache = ThumbnailLruCache()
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

        val sortOrder = RECENT_PHOTOS_SORT_ORDER
        val results = mutableListOf<LocalPhoto>()

        val cursor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                resolver.query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    buildRecentPhotosQueryArgs(safeLimit, includePendingFilter = true),
                    null,
                )
            }.getOrNull()
        } else {
            runCatching {
                resolver.query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    null,
                    sortOrder,
                )
            }.getOrNull()
        }

        runCatching {
            cursor?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val nameCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val mimeCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE)
                val sizeCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
                val takenCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_TAKEN)
                val addedCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
                val widthCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.WIDTH)
                val heightCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.HEIGHT)

                while (c.moveToNext() && results.size < safeLimit) {
                    val id = c.getLong(idCol)
                    val name = c.getString(nameCol) ?: "image_$id.jpg"
                    val mime = c.getString(mimeCol) ?: "image/jpeg"
                    val size = c.getLong(sizeCol).coerceAtLeast(0L)
                    val rawTaken = c.getLong(takenCol)
                    val addedSec = c.getLong(addedCol)
                    val takenAt = if (rawTaken > 0L) rawTaken else addedSec * 1000L
                    val width = c.getInt(widthCol).coerceAtLeast(0)
                    val height = c.getInt(heightCol).coerceAtLeast(0)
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
        val cacheKey = "$photoId:$maxEdgePx"
        thumbnailCache.get(cacheKey)?.let { return it }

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
        val jpegBytes = try {
            ByteArrayOutputStream().use { baos ->
                normalized.compress(Bitmap.CompressFormat.JPEG, 82, baos)
                baos.toByteArray()
            }
        } finally {
            if (normalized !== bitmap) normalized.recycle()
            bitmap.recycle()
        }
        thumbnailCache.put(cacheKey, jpegBytes)
        return jpegBytes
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
