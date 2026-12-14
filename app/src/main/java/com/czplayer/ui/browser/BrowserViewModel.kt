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

data class BrowserUiState(
    val isLoading: Boolean = false,
    val folders: List<FolderGroup> = emptyList(),
    val selectedFolderPath: String? = null,
    val searchQuery: String = "",
    val hasAllFilesAccess: Boolean = true
) {
    val currentFolder: FolderGroup?
        get() = folders.firstOrNull { it.folderPath == selectedFolderPath }

    val filteredFolders: List<FolderGroup>
        get() {
            val q = searchQuery.trim()
            if (q.isEmpty()) return folders
            return folders.mapNotNull { folder ->
                val folderMatch = folder.folderName.contains(q, ignoreCase = true)
                if (folderMatch) {
                    folder
                } else {
                    val matchingVideos = folder.videos.filter {
                        it.displayName.contains(q, ignoreCase = true)
                    }
                    if (matchingVideos.isNotEmpty()) folder.copy(videos = matchingVideos) else null
                }
            }
        }

    val filteredCurrentVideos: List<VideoItem>
        get() {
            val videos = currentFolder?.videos.orEmpty()
            val q = searchQuery.trim()
            if (q.isEmpty()) return videos
            return videos.filter { it.displayName.contains(q, ignoreCase = true) }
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

    private val _uiState = MutableStateFlow(BrowserUiState())
    val uiState: StateFlow<BrowserUiState> = _uiState.asStateFlow()

    private var scanJob: Job? = null
    private var lastMediaPermGranted: Boolean = hasReadMediaPermission()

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
            // Do not cancel an already-running scan job
            if (scanJob?.isActive != true) {
                refresh(showSpinner = true)
            }
        } else {
            refreshHistorySilently()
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
                val folders = libraryRepository.scanFolders(
                    onQuickFoldersReady = { quick ->
                        _uiState.update { state ->
                            val stillExists = quick.any { it.folderPath == state.selectedFolderPath }
                            state.copy(
                                isLoading = false,
                                folders = quick,
                                selectedFolderPath = if (stillExists) state.selectedFolderPath else null
                            )
                        }
                    }
                )
                _uiState.update { state ->
                    val stillExists = folders.any { it.folderPath == state.selectedFolderPath }
                    state.copy(
                        isLoading = false,
                        folders = folders,
                        selectedFolderPath = if (stillExists) state.selectedFolderPath else null
                    )
                }
            } finally {
                _uiState.update { it.copy(isLoading = false) }
            }
        }
    }

    private fun refreshHistorySilently() {
        viewModelScope.launch {
            val historyMap = libraryRepository.getAllHistoriesByUri()
            _uiState.update { state ->
                val updatedFolders = state.folders.map { folder ->
                    folder.copy(
                        videos = folder.videos.map { v ->
                            val h = historyMap[v.uri.toString()]
                            if (h != null) {
                                v.copy(lastPositionMs = h.lastPositionMs, playCount = h.playCount)
                            } else {
                                v
                            }
                        }
                    )
                }
                state.copy(isLoading = false, folders = updatedFolders)
            }
        }
    }

    fun selectFolder(folderPath: String?) {
        _uiState.update { it.copy(selectedFolderPath = folderPath) }
    }

    fun setSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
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
}
