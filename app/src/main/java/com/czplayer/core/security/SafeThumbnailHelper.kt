package com.czplayer.core.security

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.LruCache
import android.util.Size
import com.czplayer.core.autoskip.SkipZone
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SafeThumbnailHelper @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private val memoryCache = object : LruCache<String, Bitmap>(96) {}
    private val diskCacheDir = File(context.cacheDir, "safe_thumbs").apply { mkdirs() }
    @OptIn(ExperimentalCoroutinesApi::class)
    private val thumbDispatcher = Dispatchers.IO.limitedParallelism(2)

    /**
     * Selects a timestamp (microseconds) guaranteed to be outside any SkipZone (with safety margin).
     * Returns null if no safe timestamp exists.
     */
    fun pickSafeTimestampUs(durationMs: Long, zones: List<SkipZone>): Long? {
        if (durationMs <= 0L) return null
        val marginMs = 2000L
        fun isSafe(posMs: Long): Boolean =
            zones.none { posMs >= (it.startMs - marginMs).coerceAtLeast(0L) && posMs < (it.endMs + marginMs) }

        val candidates = listOf(
            (durationMs * 0.15).toLong(),
            (durationMs * 0.30).toLong(),
            (durationMs * 0.50).toLong(),
            (durationMs * 0.70).toLong(),
            (durationMs * 0.05).toLong(),
            (durationMs * 0.85).toLong(),
            5_000L,
            1_000L
        ).map { it.coerceIn(0L, (durationMs - 500L).coerceAtLeast(0L)) }

        candidates.firstOrNull { isSafe(it) }?.let { return it * 1000L }

        val step = maxOf(5_000L, durationMs / 25L)
        var t = 0L
        while (t < durationMs) {
            if (isSafe(t)) return t * 1000L
            t += step
        }
        return null
    }

    suspend fun getOrGenerateSafeThumbnail(
        uri: Uri,
        filePath: String?,
        durationMs: Long,
        zones: List<SkipZone>
    ): Bitmap? = withContext(thumbDispatcher) {
        val safeUs = if (zones.isEmpty()) {
            (durationMs * 0.15).toLong().coerceAtLeast(1_000L) * 1000L
        } else {
            pickSafeTimestampUs(durationMs, zones) ?: return@withContext null
        }
        val zoneSig = if (zones.isEmpty()) "0" else zones.joinToString(",") { "${it.startMs}-${it.endMs}" }
        val cacheKey = buildCacheKey(uri, safeUs, zoneSig)

        memoryCache.get(cacheKey)?.let { return@withContext it }

        val diskFile = File(diskCacheDir, "$cacheKey.jpg")
        if (diskFile.exists()) {
            BitmapFactory.decodeFile(diskFile.absolutePath)?.let { bmp ->
                memoryCache.put(cacheKey, bmp)
                return@withContext bmp
            }
        }

        // Fast path on API 29+ when video has no SkipZones: use hardware-cached MediaStore thumbnail
        if (zones.isEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && uri.scheme == "content") {
            val fastThumb = runCatching {
                context.contentResolver.loadThumbnail(uri, Size(320, 180), null)
            }.getOrNull()
            if (fastThumb != null) {
                val scaled = scaleDown(fastThumb, 320, 180)
                memoryCache.put(cacheKey, scaled)
                runCatching {
                    FileOutputStream(diskFile).use { out ->
                        scaled.compress(Bitmap.CompressFormat.JPEG, 82, out)
                    }
                }
                return@withContext scaled
            }
        }

        val retriever = MediaMetadataRetriever()
        val bitmap = try {
            if (!filePath.isNullOrBlank() && File(filePath).canRead()) {
                retriever.setDataSource(filePath)
            } else {
                retriever.setDataSource(context, uri)
            }
            val raw = retriever.getFrameAtTime(safeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: return@withContext null
            scaleDown(raw, 320, 180)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }

        if (bitmap != null) {
            memoryCache.put(cacheKey, bitmap)
            runCatching {
                FileOutputStream(diskFile).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 82, out)
                }
            }
        }
        bitmap
    }

    fun invalidateForUri(uri: Uri) {
        val uriPrefix = "${hashKey(uri.toString())}_"
        memoryCache.snapshot().keys
            .filter { it.startsWith(uriPrefix) }
            .forEach { memoryCache.remove(it) }
        diskCacheDir.listFiles()?.forEach { file ->
            if (file.name.startsWith(uriPrefix)) {
                runCatching { file.delete() }
            }
        }
    }

    internal fun buildCacheKey(uri: Uri, safeUs: Long, zoneSig: String): String =
        "${hashKey(uri.toString())}_${hashKey("${safeUs}_$zoneSig")}"

    private fun scaleDown(src: Bitmap, maxW: Int, maxH: Int): Bitmap {
        val ratio = minOf(maxW.toFloat() / src.width, maxH.toFloat() / src.height, 1f)
        if (ratio >= 1f) return src
        val w = (src.width * ratio).toInt().coerceAtLeast(1)
        val h = (src.height * ratio).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(src, w, h, true)
        if (scaled != src) src.recycle()
        return scaled
    }

    private fun hashKey(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
        return digest.take(12).joinToString("") { "%02x".format(it) }
    }
}
