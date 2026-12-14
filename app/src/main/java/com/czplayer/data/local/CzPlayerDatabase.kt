package com.czplayer.data.local

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow

@Dao
interface CzPlayerDao {
    @Query("SELECT * FROM video_history WHERE uriString = :uriString LIMIT 1")
    suspend fun getHistory(uriString: String): VideoHistoryEntity?

    @Query("SELECT * FROM video_history")
    fun observeAllHistory(): Flow<List<VideoHistoryEntity>>

    @Query("SELECT * FROM video_history")
    suspend fun getAllHistoryList(): List<VideoHistoryEntity>

    @Query("SELECT videoKey FROM sidecar_pbf")
    suspend fun getAllSidecarKeys(): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertHistory(entity: VideoHistoryEntity)

    @Query("SELECT * FROM folder_config WHERE folderPath = :folderPath LIMIT 1")
    suspend fun getFolderConfig(folderPath: String): FolderConfigEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFolderConfig(entity: FolderConfigEntity)

    @Query("SELECT * FROM sidecar_pbf WHERE videoKey = :videoKey LIMIT 1")
    suspend fun getSidecarPbf(videoKey: String): SidecarPbfEntity?

    @Query("SELECT * FROM sidecar_pbf WHERE videoUri = :videoUri LIMIT 1")
    suspend fun getSidecarPbfByUri(videoUri: String): SidecarPbfEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSidecarPbf(entity: SidecarPbfEntity)

    @Query("DELETE FROM sidecar_pbf WHERE videoKey = :videoKey")
    suspend fun deleteSidecarPbf(videoKey: String)
}

@Database(
    entities = [
        VideoHistoryEntity::class,
        FolderConfigEntity::class,
        SidecarPbfEntity::class
    ],
    version = 1,
    exportSchema = true
)
abstract class CzPlayerDatabase : RoomDatabase() {
    abstract fun dao(): CzPlayerDao
}
