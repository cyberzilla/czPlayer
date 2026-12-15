package com.czplayer.ui.browser

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.czplayer.core.autoskip.PbfParser
import com.czplayer.core.autoskip.SkipZoneResolver
import com.czplayer.core.security.PinManager
import com.czplayer.core.security.SafeThumbnailHelper
import com.czplayer.data.repository.FolderGroup
import com.czplayer.data.repository.PbfStorageRepository
import com.czplayer.data.repository.VideoItem
import com.czplayer.data.repository.VideoLibraryRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import javax.inject.Inject

enum class BrowserViewMode {
    FOLDERS,
    ALL_VIDEOS
}

enum class BrowserLayoutMode {
    LIST,
    GRID
}

enum class BrowserSortBy {
    TITLE,
    DATE,
    SIZE,
    DURATION,
    RESOLUTION
}

enum class BrowserFilter {
    ALL,
    NEW_ONLY,
    HAS_PBF,
    HAS_SUB
}

data class BrowserUiState(
    val isLoading: Boolean = false,
    val folders: List<FolderGroup> = emptyList(),
    val selectedFolderPath: String? = null,
    val searchQuery: String = "",
    val hasAllFilesAccess: Boolean = true,
    val viewMode: BrowserViewMode = BrowserViewMode.FOLDERS,
    val layoutMode: BrowserLayoutMode = BrowserLayoutMode.LIST,
    val sortBy: BrowserSortBy = BrowserSortBy.TITLE,
    val sortAscending: Boolean = true,
    val activeFilter: BrowserFilter = BrowserFilter.ALL,
    val lastPlayedVideo: VideoItem? = null
) {
    val currentFolder: FolderGroup?
        get() = folders.firstOrNull { it.folderPath == selectedFolderPath }

    val lastPlayedFolderPath: String?
        get() = lastPlayedVideo?.folderPath

    val lastPlayedUriString: String?
        get() = lastPlayedVideo?.uri?.toString()

    val filteredFolders: List<FolderGroup>
        get() {
            val q = searchQuery.trim()
            val mapped = folders.mapNotNull { folder ->
                val filterMatchedVideos = applyVideoFilter(folder.videos)
                if (activeFilter != BrowserFilter.ALL && filterMatchedVideos.isEmpty()) {
                    return@mapNotNull null
                }
                val baseVideos = if (activeFilter == BrowserFilter.ALL) folder.videos else filterMatchedVideos
                if (q.isEmpty()) {
                    folder.copy(videos = baseVideos)
                } else {
                    val folderMatch = folder.folderName.contains(q, ignoreCase = true)
                    if (folderMatch) {
                        folder.copy(videos = baseVideos)
                    } else {
                        val queryVideos = baseVideos.filter { it.displayName.contains(q, ignoreCase = true) }
                        if (queryVideos.isNotEmpty()) folder.copy(videos = queryVideos) else null
                    }
                }
            }
            return sortFolders(mapped)
        }

    val filteredVideos: List<VideoItem>
        get() {
            val source = if (selectedFolderPath != null) {
                currentFolder?.videos.orEmpty()
            } else {
                folders.flatMap { it.videos }
            }
            val byFilter = applyVideoFilter(source)
            val q = searchQuery.trim()
            val byQuery = if (q.isEmpty()) {
                byFilter
            } else {
                byFilter.filter { it.displayName.contains(q, ignoreCase = true) }
            }
            return sortVideos(byQuery)
        }

    private fun applyVideoFilter(videos: List<VideoItem>): List<VideoItem> = when (activeFilter) {
        BrowserFilter.ALL -> videos
        BrowserFilter.NEW_ONLY -> videos.filter { it.isNew }
        BrowserFilter.HAS_PBF -> videos.filter { it.hasPbf }
        BrowserFilter.HAS_SUB -> videos.filter { it.externalSubtitles.isNotEmpty() }
    }

    private fun sortFolders(list: List<FolderGroup>): List<FolderGroup> {
        val comparator = when (sortBy) {
            BrowserSortBy.TITLE -> compareBy<FolderGroup> { it.folderName.lowercase() }
            BrowserSortBy.DATE -> compareBy<FolderGroup> { f -> f.videos.maxOfOrNull { it.dateModifiedSec } ?: 0L }
            BrowserSortBy.SIZE -> compareBy<FolderGroup> { f -> f.videos.sumOf { it.sizeBytes } }
            BrowserSortBy.DURATION -> compareBy<FolderGroup> { f -> f.videos.sumOf { it.durationMs } }
            BrowserSortBy.RESOLUTION -> compareBy<FolderGroup> { f -> f.videos.maxOfOrNull { it.width.toLong() * it.height.toLong() } ?: 0L }
        }
        return if (sortAscending) list.sortedWith(comparator) else list.sortedWith(comparator.reversed())
    }

    private fun sortVideos(list: List<VideoItem>): List<VideoItem> {
        val comparator = when (sortBy) {
            BrowserSortBy.TITLE -> compareBy<VideoItem> { it.displayName.lowercase() }
            BrowserSortBy.DATE -> compareBy<VideoItem> { it.dateModifiedSec }
            BrowserSortBy.SIZE -> compareBy<VideoItem> { it.sizeBytes }
            BrowserSortBy.DURATION -> compareBy<VideoItem> { it.durationMs }
            BrowserSortBy.RESOLUTION -> compareBy<VideoItem> { it.width.toLong() * it.height.toLong() }
        }
        return if (sortAscending) list.sortedWith(comparator) else list.sortedWith(comparator.reversed())
    }
}

@HiltViewModel
class BrowserViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val libraryRepository: VideoLibraryRepository,
    private val pbfStorageRepository: PbfStorageRepository,
    private val safeThumbnailHelper: SafeThumbnailHelper,
    private val pinManager: PinManager
) : ViewModel() {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val _uiState = MutableStateFlow(loadInitialState())
    val uiState: StateFlow<BrowserUiState> = _uiState.asStateFlow()

    private var scanJob: Job? = null
    private var lastMediaPermGranted: Boolean = hasReadMediaPermission()

    private fun loadInitialState(): BrowserUiState {
        val viewMode = runCatching {
            BrowserViewMode.valueOf(prefs.getString(KEY_VIEW_MODE, BrowserViewMode.FOLDERS.name).orEmpty())
        }.getOrDefault(BrowserViewMode.FOLDERS)
        val layoutMode = runCatching {
            BrowserLayoutMode.valueOf(prefs.getString(KEY_LAYOUT_MODE, BrowserLayoutMode.LIST.name).orEmpty())
        }.getOrDefault(BrowserLayoutMode.LIST)
        val sortBy = runCatching {
            BrowserSortBy.valueOf(prefs.getString(KEY_SORT_BY, BrowserSortBy.TITLE.name).orEmpty())
        }.getOrDefault(BrowserSortBy.TITLE)
        val sortAsc = prefs.getBoolean(KEY_SORT_ASC, true)

        return BrowserUiState(
            viewMode = viewMode,
            layoutMode = layoutMode,
            sortBy = sortBy,
            sortAscending = sortAsc
        )
    }

    fun refreshIfNeeded() {
        val current = _uiState.value
        val hasAllFilesNow = pbfStorageRepository.hasAllFilesAccess()
        val hasMediaPermNow = hasReadMediaPermission()
        val permChanged = current.hasAllFilesAccess != hasAllFilesNow || lastMediaPermGranted != hasMediaPermNow
        lastMediaPermGranted = hasMediaPermNow

        if (permChanged) {
            refresh(showSpinner = current.folders.isEmpty())
            return
        }
        if (current.folders.isEmpty()) {
            if (scanJob?.isActive != true) {
                refresh(showSpinner = true)
            }
        } else if (scanJob?.isActive != true) {
            refresh(showSpinner = false)
        }
    }

    fun refresh(showSpinner: Boolean = true) {
        scanJob?.cancel()
        lastMediaPermGranted = hasReadMediaPermission()
        scanJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isLoading = showSpinner,
                    hasAllFilesAccess = pbfStorageRepository.hasAllFilesAccess()
                )
            }
            try {
                val histories = libraryRepository.getAllHistoriesByUri()
                val mostRecentUri = histories.values
                    .filter { it.lastPlayedAtMs > 0L }
                    .maxByOrNull { it.lastPlayedAtMs }
                    ?.uriString

                val folders = libraryRepository.scanFolders(
                    onQuickFoldersReady = { quick ->
                        val lastVideo = mostRecentUri?.let { targetUri ->
                            quick.asSequence().flatMap { it.videos.asSequence() }
                                .firstOrNull { it.uri.toString() == targetUri }
                        }
                        _uiState.update { state ->
                            val stillExists = quick.any { it.folderPath == state.selectedFolderPath }
                            state.copy(
                                isLoading = false,
                                folders = quick,
                                selectedFolderPath = if (stillExists) state.selectedFolderPath else null,
                                lastPlayedVideo = lastVideo
                            )
                        }
                    }
                )
                val lastVideo = mostRecentUri?.let { targetUri ->
                    folders.asSequence().flatMap { it.videos.asSequence() }
                        .firstOrNull { it.uri.toString() == targetUri }
                }
                _uiState.update { state ->
                    val stillExists = folders.any { it.folderPath == state.selectedFolderPath }
                    state.copy(
                        isLoading = false,
                        folders = folders,
                        selectedFolderPath = if (stillExists) state.selectedFolderPath else null,
                        lastPlayedVideo = lastVideo
                    )
                }
            } finally {
                _uiState.update { it.copy(isLoading = false) }
            }
        }
    }

    fun selectFolder(folderPath: String?) {
        _uiState.update { it.copy(selectedFolderPath = folderPath) }
    }

    fun setSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
    }

    fun setFilter(filter: BrowserFilter) {
        _uiState.update { it.copy(activeFilter = filter) }
    }

    fun setViewMode(mode: BrowserViewMode) {
        prefs.edit().putString(KEY_VIEW_MODE, mode.name).apply()
        _uiState.update {
            it.copy(
                viewMode = mode,
                selectedFolderPath = if (mode == BrowserViewMode.ALL_VIDEOS) null else it.selectedFolderPath
            )
        }
    }

    fun setLayoutMode(mode: BrowserLayoutMode) {
        prefs.edit().putString(KEY_LAYOUT_MODE, mode.name).apply()
        _uiState.update { it.copy(layoutMode = mode) }
    }

    fun setSort(sortBy: BrowserSortBy, ascending: Boolean) {
        prefs.edit()
            .putString(KEY_SORT_BY, sortBy.name)
            .putBoolean(KEY_SORT_ASC, ascending)
            .apply()
        _uiState.update { it.copy(sortBy = sortBy, sortAscending = ascending) }
    }

    fun saveSafTree(treeUri: Uri) {
        pbfStorageRepository.saveSafTreeUri(treeUri)
        refresh(showSpinner = true)
    }

    suspend fun loadSafeThumbnail(video: VideoItem): Bitmap? {
        val settings = pinManager.loadAutoSkipSettings()
        val zones = if (video.hasPbf && settings.enabled) {
            val directPath = video.pbfPathOrUri
            if (!directPath.isNullOrBlank()) {
                withContext(Dispatchers.IO) {
                    runCatching {
                        FileInputStream(File(directPath)).use { stream ->
                            val doc = PbfParser.parse(stream)
                            SkipZoneResolver.resolve(doc, settings.rangeMode, video.durationMs)
                        }
                    }.getOrDefault(emptyList())
                }
            } else {
                pbfStorageRepository.resolveQuickSkipZonesForThumbnail(
                    videoUri = video.uri,
                    filePath = video.filePath,
                    displayName = video.displayName,
                    sizeBytes = video.sizeBytes,
                    rangeMode = settings.rangeMode,
                    durationMs = video.durationMs
                )
            }
        } else {
            emptyList()
        }
        return safeThumbnailHelper.getOrGenerateSafeThumbnail(
            uri = video.uri,
            filePath = video.filePath,
            durationMs = video.durationMs,
            zones = zones
        )
    }

    private fun hasReadMediaPermission(): Boolean {
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_VIDEO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
    }

    companion object {
        private const val PREFS_NAME = "czplayer_browser_prefs"
        private const val KEY_VIEW_MODE = "view_mode"
        private const val KEY_LAYOUT_MODE = "layout_mode"
        private const val KEY_SORT_BY = "sort_by"
        private const val KEY_SORT_ASC = "sort_asc"
    }
}
