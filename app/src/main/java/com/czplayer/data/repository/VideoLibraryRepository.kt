package com.czplayer.data.repository

import android.content.ContentUris
import android.content.Context
import android.os.Build
import android.provider.MediaStore
import com.czplayer.data.local.CzPlayerDao
import com.czplayer.data.local.FolderConfigEntity
import com.czplayer.data.local.VideoHistoryEntity
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class VideoLibraryRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val dao: CzPlayerDao,
    private val pbfStorageRepository: PbfStorageRepository
) {
    private val subtitleExtensions = setOf("ass", "ssa", "srt", "vtt", "sub")

    private data class DirAuxIndex(
        val pbfByLowerName: Map<String, String>,
        val subsInDir: List<Pair<String, ExternalSubtitleFile>>
    )

    fun observeHistory(): Flow<List<VideoHistoryEntity>> = dao.observeAllHistory()

    suspend fun getHistory(uriString: String): VideoHistoryEntity? = dao.getHistory(uriString)

    suspend fun savePlaybackState(entity: VideoHistoryEntity) {
        dao.upsertHistory(entity)
    }

    suspend fun getFolderConfig(folderPath: String): FolderConfigEntity? =
        dao.getFolderConfig(folderPath)

    suspend fun saveFolderConfig(config: FolderConfigEntity) {
        dao.upsertFolderConfig(config)
    }

    suspend fun getAllHistoriesByUri(): Map<String, VideoHistoryEntity> = withContext(Dispatchers.IO) {
        dao.getAllHistoryList().associateBy { it.uriString }
    }

    suspend fun scanFolders(
        onQuickFoldersReady: ((List<FolderGroup>) -> Unit)? = null
    ): List<FolderGroup> = withContext(Dispatchers.IO) {
        val historyMap = dao.getAllHistoryList().associateBy { it.uriString }
        val sidecarKeys = dao.getAllSidecarKeys().toHashSet()
        val rawVideos = queryMediaStoreVideos()

        // Phase 1 (<100ms): group & display immediately using MediaStore + DB history only
        if (onQuickFoldersReady != null) {
            val quickEnriched = rawVideos.map { item ->
                val history = historyMap[item.uri.toString()]
                val key = pbfStorageRepository.computeVideoKey(item.displayName, item.sizeBytes, item.uri)
                item.copy(
                    hasPbf = key in sidecarKeys,
                    lastPositionMs = history?.lastPositionMs ?: 0L,
                    playCount = history?.playCount ?: 0
                )
            }
            onQuickFoldersReady(groupVideosByFolder(quickEnriched))
        }

        // Phase 2: index only .pbf and subtitle filenames per directory using File.list() (zero stat() syscalls)
        val dirIndexCache = HashMap<String, DirAuxIndex>()
        val enriched = rawVideos.map { item ->
            val history = historyMap[item.uri.toString()]
            val filePath = item.filePath
            val parentPath = filePath?.let { p ->
                val slash = p.lastIndexOf('/')
                if (slash > 0) p.substring(0, slash) else null
            }

            val dirIndex = if (parentPath != null) {
                dirIndexCache.getOrPut(parentPath) { buildDirAuxIndex(parentPath) }
            } else {
                EMPTY_DIR_INDEX
            }

            val baseName = item.displayName.substringBeforeLast('.', item.displayName).lowercase()
            val fullNameLower = item.displayName.lowercase()

            val pbfPath = dirIndex.pbfByLowerName["$baseName.pbf"]
                ?: dirIndex.pbfByLowerName["$fullNameLower.pbf"]
            val sidecarMatch = if (pbfPath == null) {
                val key = pbfStorageRepository.computeVideoKey(item.displayName, item.sizeBytes, item.uri)
                key in sidecarKeys
            } else {
                false
            }

            val subs = if (dirIndex.subsInDir.isEmpty()) {
                emptyList()
            } else {
                dirIndex.subsInDir.mapNotNull { (subNoExtLower, subFile) ->
                    if (subNoExtLower == baseName || subNoExtLower.startsWith("$baseName.")) {
                        subFile
                    } else {
                        null
                    }
                }
            }

            item.copy(
                hasPbf = pbfPath != null || sidecarMatch,
                pbfPathOrUri = pbfPath,
                externalSubtitles = subs,
                lastPositionMs = history?.lastPositionMs ?: 0L,
                playCount = history?.playCount ?: 0
            )
        }

        groupVideosByFolder(enriched)
    }

    fun findSiblingSubtitles(filePath: String?, displayName: String): List<ExternalSubtitleFile> {
        if (filePath.isNullOrBlank()) return emptyList()
        val slash = filePath.lastIndexOf('/')
        if (slash <= 0) return emptyList()
        val parentPath = filePath.substring(0, slash)
        val fileName = filePath.substring(slash + 1)
        val base = fileName.substringBeforeLast('.', fileName).lowercase()
        val dirIndex = buildDirAuxIndex(parentPath)
        return dirIndex.subsInDir.mapNotNull { (subNoExtLower, subFile) ->
            if (subNoExtLower == base || subNoExtLower.startsWith("$base.")) subFile else null
        }
    }

    private fun buildDirAuxIndex(dirPath: String): DirAuxIndex {
        val names = runCatching {
            val dir = File(dirPath)
            if (dir.isDirectory && dir.canRead()) dir.list() else null
        }.getOrNull() ?: return EMPTY_DIR_INDEX

        var pbfs: HashMap<String, String>? = null
        var subs: ArrayList<Pair<String, ExternalSubtitleFile>>? = null

        for (name in names) {
            val dot = name.lastIndexOf('.')
            if (dot <= 0 || dot == name.length - 1) continue
            val ext = name.substring(dot + 1).lowercase()
            if (ext == "pbf") {
                val map = pbfs ?: HashMap<String, String>(4).also { pbfs = it }
                map[name.lowercase()] = "$dirPath/$name"
            } else if (ext in subtitleExtensions) {
                val list = subs ?: ArrayList<Pair<String, ExternalSubtitleFile>>(4).also { subs = it }
                val baseLower = name.substring(0, dot).lowercase()
                list += baseLower to ExternalSubtitleFile(
                    displayName = name,
                    pathOrUri = "$dirPath/$name",
                    extension = ext
                )
            }
        }
        return DirAuxIndex(
            pbfByLowerName = pbfs ?: emptyMap(),
            subsInDir = subs ?: emptyList()
        )
    }

    private fun groupVideosByFolder(videos: List<VideoItem>): List<FolderGroup> {
        return videos
            .groupBy { it.folderPath }
            .map { (path, list) ->
                val folderName = list.firstOrNull()?.folderName
                    ?: File(path).name.ifBlank { "Internal Storage" }
                FolderGroup(
                    folderPath = path,
                    folderName = folderName,
                    videos = list.sortedBy { it.displayName.lowercase() }
                )
            }
            .sortedBy { it.folderName.lowercase() }
    }

    @Suppress("DEPRECATION")
    private fun queryMediaStoreVideos(): List<VideoItem> {
        val result = mutableListOf<VideoItem>()
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }

        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DATA,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.WIDTH,
            MediaStore.Video.Media.HEIGHT,
            MediaStore.Video.Media.DATE_MODIFIED,
            MediaStore.Video.Media.BUCKET_DISPLAY_NAME
        )

        val selection = "${MediaStore.Video.Media.SIZE} > 0"
        val sortOrder = "${MediaStore.Video.Media.DATE_MODIFIED} DESC"
        context.contentResolver.query(collection, projection, selection, null, sortOrder)?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
            val dataCol = cursor.getColumnIndex(MediaStore.Video.Media.DATA)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
            val durCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
            val widthCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.WIDTH)
            val heightCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.HEIGHT)
            val modCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_MODIFIED)
            val bucketCol = cursor.getColumnIndex(MediaStore.Video.Media.BUCKET_DISPLAY_NAME)

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val displayName = cursor.getString(nameCol) ?: continue
                val filePath = if (dataCol >= 0) cursor.getString(dataCol) else null
                val size = cursor.getLong(sizeCol)
                if (size <= 0L) continue

                val duration = cursor.getLong(durCol)
                val width = cursor.getInt(widthCol)
                val height = cursor.getInt(heightCol)
                val modified = cursor.getLong(modCol)
                val bucket = if (bucketCol >= 0) cursor.getString(bucketCol) else null

                val contentUri = ContentUris.withAppendedId(collection, id)
                val parentPath = filePath?.let { p ->
                    val slash = p.lastIndexOf('/')
                    if (slash > 0) p.substring(0, slash) else null
                } ?: (bucket ?: "Unknown")
                val folderName = bucket ?: parentPath.substringAfterLast('/', "Storage").ifBlank { "Storage" }

                result += VideoItem(
                    uri = contentUri,
                    filePath = filePath,
                    displayName = displayName,
                    folderPath = parentPath,
                    folderName = folderName,
                    sizeBytes = size,
                    durationMs = duration,
                    width = width,
                    height = height,
                    dateModifiedSec = modified
                )
            }
        }
        return result
    }

    companion object {
        private val EMPTY_DIR_INDEX = DirAuxIndex(emptyMap(), emptyList())
    }
}
