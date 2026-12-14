package com.czplayer.data.repository

import android.net.Uri
import com.czplayer.core.autoskip.PbfDocument

data class VideoItem(
    val uri: Uri,
    val filePath: String?,
    val displayName: String,
    val folderPath: String,
    val folderName: String,
    val sizeBytes: Long,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val dateModifiedSec: Long,
    val hasPbf: Boolean = false,
    val pbfPathOrUri: String? = null,
    val externalSubtitles: List<ExternalSubtitleFile> = emptyList(),
    val lastPositionMs: Long = 0L,
    val playCount: Int = 0
) {
    val isNew: Boolean get() = playCount == 0 && lastPositionMs <= 0L

    val resolutionLabel: String
        get() = if (width > 0 && height > 0) "${width}×${height}" else "—"

    val progressFraction: Float
        get() = if (durationMs > 0L && lastPositionMs > 0L) {
            (lastPositionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }
}

data class ExternalSubtitleFile(
    val displayName: String,
    val pathOrUri: String,
    val extension: String
)

data class FolderGroup(
    val folderPath: String,
    val folderName: String,
    val videos: List<VideoItem>
) {
    val newCount: Int get() = videos.count { it.isNew }
}

sealed interface PbfStorageSource {
    data class DirectFile(val path: String) : PbfStorageSource
    data class SafDocument(val uri: Uri) : PbfStorageSource
    data class InternalSidecar(val videoKey: String) : PbfStorageSource
}

data class LoadedPbfResult(
    val document: PbfDocument,
    val source: PbfStorageSource,
    val isReadOnlyFallback: Boolean
)
