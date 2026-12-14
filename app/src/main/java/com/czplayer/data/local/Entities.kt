package com.czplayer.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "video_history")
data class VideoHistoryEntity(
    @PrimaryKey val uriString: String,
    val displayName: String,
    val folderPath: String,
    val durationMs: Long = 0L,
    val lastPositionMs: Long = 0L,
    val decoderMode: String = "AUTO",
    val playbackSpeed: Float = 1.0f,
    val subtitleDelayMs: Long = 0L,
    val externalSubtitleUri: String? = null,
    val subtitleCharset: String = "AUTO",
    val audioTrackId: Int? = null,
    val subtitleTrackId: Int? = null,
    val aspectRatioMode: String = "FIT",
    val lastPlayedAtMs: Long = 0L,
    val playCount: Int = 0
)

@Entity(tableName = "folder_config")
data class FolderConfigEntity(
    @PrimaryKey val folderPath: String,
    val defaultDecoderMode: String = "AUTO",
    val autoSkipEnabled: Boolean = true,
    val updatedAtMs: Long = System.currentTimeMillis()
)

@Entity(tableName = "sidecar_pbf")
data class SidecarPbfEntity(
    @PrimaryKey val videoKey: String,
    val videoUri: String,
    val pbfBytes: ByteArray,
    val updatedAtMs: Long = System.currentTimeMillis()
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SidecarPbfEntity) return false
        return videoKey == other.videoKey && pbfBytes.contentEquals(other.pbfBytes)
    }

    override fun hashCode(): Int = 31 * videoKey.hashCode() + pbfBytes.contentHashCode()
}
