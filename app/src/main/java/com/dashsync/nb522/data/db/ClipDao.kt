package com.dashsync.nb522.data.db

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface ClipDao {
    @Query("SELECT * FROM clips ORDER BY startTimeMs DESC")
    fun observeAll(): Flow<List<ClipEntity>>

    @Query("SELECT * FROM clips ORDER BY startTimeMs ASC")
    suspend fun all(): List<ClipEntity>

    @Query("SELECT * FROM clips WHERE name = :name")
    suspend fun get(name: String): ClipEntity?

    @Query("SELECT * FROM clips WHERE megaHandle = :handle LIMIT 1")
    suspend fun byHandle(handle: String): ClipEntity?

    @Query("SELECT * FROM clips WHERE localPath IS NOT NULL AND megaHandle IS NULL ORDER BY startTimeMs ASC")
    suspend fun pendingUploads(): List<ClipEntity>

    @Query("SELECT * FROM clips WHERE megaHandle IS NOT NULL ORDER BY startTimeMs ASC")
    suspend fun onMega(): List<ClipEntity>

    @Query("UPDATE clips SET onCamera = 0")
    suspend fun clearOnCamera()

    @Upsert
    suspend fun upsert(clip: ClipEntity)

    @Upsert
    suspend fun upsertAll(clips: List<ClipEntity>)

    @Query("DELETE FROM clips WHERE name = :name")
    suspend fun delete(name: String)
}

@Database(entities = [ClipEntity::class], version = 1, exportSchema = true)
abstract class AppDatabase : RoomDatabase() {
    abstract fun clipDao(): ClipDao
}
