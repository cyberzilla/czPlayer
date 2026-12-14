package com.czplayer.data.repository

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.OpenableColumns
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import com.czplayer.core.autoskip.PbfDocument
import com.czplayer.core.autoskip.PbfParser
import com.czplayer.core.autoskip.PbfWriter
import com.czplayer.core.autoskip.SkipZone
import com.czplayer.core.autoskip.SkipZoneResolver
import com.czplayer.data.local.CzPlayerDao
import com.czplayer.data.local.SidecarPbfEntity
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PbfStorageRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val dao: CzPlayerDao
) {
    private val safPrefs = context.getSharedPreferences("czplayer_saf_prefs", Context.MODE_PRIVATE)

    fun saveSafTreeUri(treeUri: Uri) {
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
        val existing = safPrefs.getStringSet(KEY_SAF_TREES, emptySet())?.toMutableSet() ?: mutableSetOf()
        existing += treeUri.toString()
        safPrefs.edit().putStringSet(KEY_SAF_TREES, existing).apply()
    }

    fun getSafTreeUris(): List<Uri> =
        safPrefs.getStringSet(KEY_SAF_TREES, emptySet())
            ?.mapNotNull { runCatching { it.toUri() }.getOrNull() }
            .orEmpty()

    fun hasAllFilesAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }

    fun computeVideoKey(displayName: String, sizeBytes: Long, uri: Uri): String {
        val cleanName = displayName.trim().lowercase()
        return if (cleanName.isNotEmpty() && sizeBytes > 0L) {
            "${cleanName}_$sizeBytes"
        } else {
            uri.toString()
        }
    }

    suspend fun loadForVideo(
        videoUri: Uri,
        filePath: String?,
        displayName: String,
        sizeBytes: Long
    ): LoadedPbfResult? = withContext(Dispatchers.IO) {
        // 1. Direct File sibling (.pbf)
        findDirectPbfFile(filePath, displayName)?.let { file ->
            val doc = runCatching {
                FileInputStream(file).use { PbfParser.parse(it) }
            }.getOrNull()
            if (doc != null) {
                return@withContext LoadedPbfResult(
                    document = doc,
                    source = PbfStorageSource.DirectFile(file.absolutePath),
                    isReadOnlyFallback = !file.canWrite()
                )
            }
        }

        // 2. SAF tree sibling (.pbf) — only needed when direct filesystem path is unavailable/unreadable
        val canReadDirectParent = !filePath.isNullOrBlank() &&
            File(filePath).parentFile?.let { it.exists() && it.canRead() } == true
        if (!canReadDirectParent) {
            findSafPbfDocument(displayName)?.let { docFile ->
                val doc = runCatching {
                    context.contentResolver.openInputStream(docFile.uri)?.use { PbfParser.parse(it) }
                }.getOrNull()
                if (doc != null) {
                    return@withContext LoadedPbfResult(
                        document = doc,
                        source = PbfStorageSource.SafDocument(docFile.uri),
                        isReadOnlyFallback = !docFile.canWrite()
                    )
                }
            }
        }

        // 3. Internal Sidecar Cache (Room) for content:// URIs or read-only storage
        val videoKey = computeVideoKey(displayName, sizeBytes, videoUri)
        val sidecar = dao.getSidecarPbf(videoKey) ?: dao.getSidecarPbfByUri(videoUri.toString())
        if (sidecar != null) {
            val doc = runCatching { PbfParser.parse(sidecar.pbfBytes) }.getOrNull()
            if (doc != null) {
                return@withContext LoadedPbfResult(
                    document = doc,
                    source = PbfStorageSource.InternalSidecar(sidecar.videoKey),
                    isReadOnlyFallback = false
                )
            }
        }

        null
    }

    suspend fun loadFromManualUri(pbfUri: Uri, videoUri: Uri, displayName: String, sizeBytes: Long): LoadedPbfResult? =
        withContext(Dispatchers.IO) {
            val bytes = context.contentResolver.openInputStream(pbfUri)?.use { it.readBytes() }
                ?: return@withContext null
            val doc = PbfParser.parse(bytes)
            val key = computeVideoKey(displayName, sizeBytes, videoUri)
            dao.upsertSidecarPbf(
                SidecarPbfEntity(
                    videoKey = key,
                    videoUri = videoUri.toString(),
                    pbfBytes = PbfWriter.serializeToBytes(doc)
                )
            )
            LoadedPbfResult(
                document = doc,
                source = PbfStorageSource.SafDocument(pbfUri),
                isReadOnlyFallback = false
            )
        }

    suspend fun saveForVideo(
        videoUri: Uri,
        filePath: String?,
        displayName: String,
        sizeBytes: Long,
        existingDocument: PbfDocument?,
        skipZones: List<SkipZone>
    ): PbfStorageSource = withContext(Dispatchers.IO) {
        val updatedDoc = PbfWriter.buildUpdatedDocument(existingDocument, skipZones)
        val bytes = PbfWriter.serializeToBytes(updatedDoc)

        // Try direct file write if filePath parent is writable
        if (!filePath.isNullOrBlank()) {
            val videoFile = File(filePath)
            val parent = videoFile.parentFile
            if (parent != null && parent.exists() && parent.canWrite()) {
                val targetFile = findDirectPbfFile(filePath, displayName)
                    ?: File(parent, "${videoFile.nameWithoutExtension}.pbf")
                val wrote = runCatching {
                    FileOutputStream(targetFile, false).use { it.write(bytes) }
                    true
                }.getOrDefault(false)
                if (wrote) {
                    return@withContext PbfStorageSource.DirectFile(targetFile.absolutePath)
                }
            }
        }

        // Try SAF DocumentFile write if a sibling or tree permission exists
        findSafPbfDocument(displayName)?.let { docFile ->
            if (docFile.canWrite()) {
                val wrote = runCatching {
                    context.contentResolver.openOutputStream(docFile.uri, "wt")?.use { it.write(bytes) }
                    true
                }.getOrDefault(false)
                if (wrote) {
                    return@withContext PbfStorageSource.SafDocument(docFile.uri)
                }
            }
        }

        // Fallback: store inside Room Internal Sidecar Cache
        val key = computeVideoKey(displayName, sizeBytes, videoUri)
        dao.upsertSidecarPbf(
            SidecarPbfEntity(
                videoKey = key,
                videoUri = videoUri.toString(),
                pbfBytes = bytes,
                updatedAtMs = System.currentTimeMillis()
            )
        )
        PbfStorageSource.InternalSidecar(key)
    }

    suspend fun exportToUri(targetUri: Uri, document: PbfDocument, skipZones: List<SkipZone>): Boolean =
        withContext(Dispatchers.IO) {
            val updated = PbfWriter.buildUpdatedDocument(document, skipZones)
            val bytes = PbfWriter.serializeToBytes(updated)
            runCatching {
                context.contentResolver.openOutputStream(targetUri, "wt")?.use { it.write(bytes) }
                true
            }.getOrDefault(false)
        }

    suspend fun resolveQuickSkipZonesForThumbnail(
        videoUri: Uri,
        filePath: String?,
        displayName: String,
        sizeBytes: Long,
        rangeMode: Boolean,
        durationMs: Long
    ): List<SkipZone> {
        val loaded = loadForVideo(videoUri, filePath, displayName, sizeBytes) ?: return emptyList()
        return SkipZoneResolver.resolve(loaded.document, rangeMode = rangeMode, videoDurationMs = durationMs)
    }

    fun queryDisplayNameAndSize(uri: Uri): Pair<String, Long> {
        if (uri.scheme == "file") {
            val f = File(uri.path.orEmpty())
            return f.name to f.length()
        }
        var name = uri.lastPathSegment ?: "video.mp4"
        var size = 0L
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (nameIdx >= 0 && !cursor.isNull(nameIdx)) name = cursor.getString(nameIdx)
                        if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                    }
                }
        }
        return name to size
    }

    fun findDirectPbfFile(filePath: String?, displayName: String): File? {
        if (filePath.isNullOrBlank()) return null
        val videoFile = File(filePath)
        val parent = videoFile.parentFile ?: return null
        if (!parent.exists() || !parent.isDirectory || !parent.canRead()) return null

        val baseNoExt = videoFile.nameWithoutExtension
        val fullFileName = videoFile.name.ifBlank { displayName }
        val candidates = setOf(
            "$baseNoExt.pbf".lowercase(),
            "$fullFileName.pbf".lowercase()
        )
        return parent.listFiles()?.firstOrNull { f ->
            f.isFile && f.name.lowercase() in candidates
        }
    }

    private fun findSafPbfDocument(displayName: String): DocumentFile? {
        val baseNoExt = displayName.substringBeforeLast('.', displayName)
        val targets = setOf(
            "$baseNoExt.pbf".lowercase(),
            "$displayName.pbf".lowercase()
        )
        for (treeUri in getSafTreeUris()) {
            val root = DocumentFile.fromTreeUri(context, treeUri) ?: continue
            val match = findFileRecursiveDepthLimited(root, targets, maxDepth = 3)
            if (match != null) return match
        }
        return null
    }

    private fun findFileRecursiveDepthLimited(
        dir: DocumentFile,
        targetNamesLower: Set<String>,
        maxDepth: Int
    ): DocumentFile? {
        if (maxDepth < 0 || !dir.isDirectory) return null
        val files = dir.listFiles()
        for (f in files) {
            if (f.isFile) {
                val n = f.name?.lowercase()
                if (n != null && n in targetNamesLower) return f
            }
        }
        if (maxDepth > 0) {
            for (f in files) {
                if (f.isDirectory) {
                    findFileRecursiveDepthLimited(f, targetNamesLower, maxDepth - 1)?.let { return it }
                }
            }
        }
        return null
    }

    companion object {
        private const val KEY_SAF_TREES = "saf_tree_uris"
    }
}
