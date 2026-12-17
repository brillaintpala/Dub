package com.youdub.ai

import android.app.Application
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Insert
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "media_jobs")
data class MediaJob(
    @PrimaryKey val id: String,
    val sourceUri: String,
    val title: String,
    val targetLanguage: String,
    val status: String,
    val outputAudio: String? = null,
    val subtitles: String? = null,
    val updatedAt: Long = System.currentTimeMillis()
)

@Dao interface MediaJobDao {
    @Query("SELECT * FROM media_jobs ORDER BY updatedAt DESC") fun observeAll(): Flow<List<MediaJob>>
    @Insert(onConflict = androidx.room.OnConflictStrategy.REPLACE) suspend fun upsert(job: MediaJob)
    @Query("SELECT * FROM media_jobs WHERE id = :id LIMIT 1") suspend fun get(id: String): MediaJob?
}

@Database(entities = [MediaJob::class], version = 1, exportSchema = false)
abstract class YouDubDatabase : RoomDatabase() { abstract fun jobs(): MediaJobDao }

class YouDubApp : Application() {
    val database: YouDubDatabase by lazy { Room.databaseBuilder(this, YouDubDatabase::class.java, "youdub.db").build() }
}
