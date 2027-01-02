package com.example.data.local

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import com.example.dvr.RecordingItem
import com.example.dvr.RecordingStatus
import com.example.model.Channel
import com.example.model.SourceType
import com.example.model.StreamSource
import com.example.model.UserScript
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer

@Entity(tableName = "channels")
data class ChannelEntity(
    @PrimaryKey val id: String,
    val name: String,
    val groupName: String,
    val logo: String,
    val sourcesJson: String,
    val sourceType: String,
    val tvgId: String,
    val sortOrder: Int
) {
    fun toModel(): Channel {
        val sources = runCatching {
            JsonCodec.json.decodeFromString(ListSerializer(StreamSource.serializer()), sourcesJson)
        }.getOrDefault(emptyList()).toMutableList()
        val parsedType = runCatching { SourceType.valueOf(sourceType) }.getOrDefault(SourceType.SUBSCRIPTION)
        return Channel(
            id = id,
            name = name,
            group = groupName,
            logo = logo,
            sources = sources,
            sourceType = parsedType,
            tvgId = tvgId
        )
    }

    companion object {
        fun fromModel(channel: Channel, sortOrder: Int): ChannelEntity = ChannelEntity(
            id = channel.id,
            name = channel.name,
            groupName = channel.group,
            logo = channel.logo,
            sourcesJson = JsonCodec.json.encodeToString(ListSerializer(StreamSource.serializer()), channel.sources),
            sourceType = channel.sourceType.name,
            tvgId = channel.tvgId,
            sortOrder = sortOrder
        )
    }
}

@Entity(tableName = "user_scripts")
data class UserScriptEntity(
    @PrimaryKey val id: String,
    val name: String,
    val matchPattern: String,
    val jsCode: String,
    val enabled: Boolean,
    val sortOrder: Int
) {
    fun toModel(): UserScript = UserScript(
        id = id,
        name = name,
        matchPattern = matchPattern,
        jsCode = jsCode,
        enabled = enabled
    )

    companion object {
        fun fromModel(script: UserScript, sortOrder: Int): UserScriptEntity = UserScriptEntity(
            id = script.id,
            name = script.name,
            matchPattern = script.matchPattern,
            jsCode = script.jsCode,
            enabled = script.enabled,
            sortOrder = sortOrder
        )
    }
}

@Entity(tableName = "dvr_recordings")
data class RecordingEntity(
    @PrimaryKey val id: String,
    val channelId: String,
    val channelName: String,
    val channelGroup: String,
    val programTitle: String,
    val sourceUrl: String,
    val storageId: String,
    val storageLabel: String,
    val filePathOrUri: String,
    val extraPartUrisJson: String,
    val mimeType: String,
    val startedAtMs: Long,
    val endedAtMs: Long,
    val durationSec: Long,
    val bytesWritten: Long,
    val reconnectCount: Int,
    val segmentsStitched: Int,
    val status: String,
    val errorMessage: String,
    val plannedEndAtMs: Long,
    val recordedFormat: String,
    val exportedMp4Uri: String,
    val lastExportNote: String
) {
    fun toModel(): RecordingItem {
        val extras = runCatching {
            JsonCodec.json.decodeFromString(ListSerializer(String.serializer()), extraPartUrisJson)
        }.getOrDefault(emptyList())
        val parsedStatus = runCatching { RecordingStatus.valueOf(status) }.getOrDefault(RecordingStatus.PARTIAL)
        return RecordingItem(
            id = id,
            channelId = channelId,
            channelName = channelName,
            channelGroup = channelGroup,
            programTitle = programTitle,
            sourceUrl = sourceUrl,
            storageId = storageId,
            storageLabel = storageLabel,
            filePathOrUri = filePathOrUri,
            extraPartUris = extras,
            mimeType = mimeType,
            startedAtMs = startedAtMs,
            endedAtMs = endedAtMs,
            durationSec = durationSec,
            bytesWritten = bytesWritten,
            reconnectCount = reconnectCount,
            segmentsStitched = segmentsStitched,
            status = parsedStatus,
            errorMessage = errorMessage,
            plannedEndAtMs = plannedEndAtMs,
            recordedFormat = recordedFormat,
            exportedMp4Uri = exportedMp4Uri,
            lastExportNote = lastExportNote
        )
    }

    companion object {
        fun fromModel(item: RecordingItem): RecordingEntity = RecordingEntity(
            id = item.id,
            channelId = item.channelId,
            channelName = item.channelName,
            channelGroup = item.channelGroup,
            programTitle = item.programTitle,
            sourceUrl = item.sourceUrl,
            storageId = item.storageId,
            storageLabel = item.storageLabel,
            filePathOrUri = item.filePathOrUri,
            extraPartUrisJson = JsonCodec.json.encodeToString(ListSerializer(String.serializer()), item.extraPartUris),
            mimeType = item.mimeType,
            startedAtMs = item.startedAtMs,
            endedAtMs = item.endedAtMs,
            durationSec = item.durationSec,
            bytesWritten = item.bytesWritten,
            reconnectCount = item.reconnectCount,
            segmentsStitched = item.segmentsStitched,
            status = item.status.name,
            errorMessage = item.errorMessage,
            plannedEndAtMs = item.plannedEndAtMs,
            recordedFormat = item.recordedFormat,
            exportedMp4Uri = item.exportedMp4Uri,
            lastExportNote = item.lastExportNote
        )
    }
}

@Dao
interface ChannelDao {
    @Query("SELECT * FROM channels ORDER BY sortOrder ASC")
    fun observeAll(): Flow<List<ChannelEntity>>

    @Query("SELECT * FROM channels ORDER BY sortOrder ASC")
    suspend fun getAll(): List<ChannelEntity>

    @Query("SELECT COUNT(*) FROM channels")
    suspend fun count(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<ChannelEntity>)

    @Query("DELETE FROM channels")
    suspend fun clearAll()

    @Transaction
    suspend fun replaceAll(items: List<ChannelEntity>) {
        clearAll()
        if (items.isNotEmpty()) upsertAll(items)
    }
}

@Dao
interface UserScriptDao {
    @Query("SELECT * FROM user_scripts ORDER BY sortOrder ASC")
    fun observeAll(): Flow<List<UserScriptEntity>>

    @Query("SELECT * FROM user_scripts ORDER BY sortOrder ASC")
    suspend fun getAll(): List<UserScriptEntity>

    @Query("SELECT COUNT(*) FROM user_scripts")
    suspend fun count(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<UserScriptEntity>)

    @Query("DELETE FROM user_scripts")
    suspend fun clearAll()

    @Transaction
    suspend fun replaceAll(items: List<UserScriptEntity>) {
        clearAll()
        if (items.isNotEmpty()) upsertAll(items)
    }
}

@Dao
interface RecordingDao {
    @Query("SELECT * FROM dvr_recordings ORDER BY startedAtMs DESC")
    fun observeAll(): Flow<List<RecordingEntity>>

    @Query("SELECT * FROM dvr_recordings ORDER BY startedAtMs DESC")
    suspend fun getAll(): List<RecordingEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: RecordingEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<RecordingEntity>)

    @Query("DELETE FROM dvr_recordings WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM dvr_recordings")
    suspend fun clearAll()

    @Transaction
    suspend fun replaceAll(items: List<RecordingEntity>) {
        clearAll()
        if (items.isNotEmpty()) upsertAll(items)
    }
}

@Database(
    entities = [ChannelEntity::class, UserScriptEntity::class, RecordingEntity::class],
    version = 1,
    exportSchema = false
)
abstract class TiviDatabase : RoomDatabase() {
    abstract fun channelDao(): ChannelDao
    abstract fun userScriptDao(): UserScriptDao
    abstract fun recordingDao(): RecordingDao

    companion object {
        private const val DB_NAME = "tiviauto_pro.db"

        @Volatile
        private var instance: TiviDatabase? = null

        fun getInstance(context: Context): TiviDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext ?: context,
                    TiviDatabase::class.java,
                    DB_NAME
                )
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .also { instance = it }
            }

        fun deleteDatabaseFiles(context: Context): Boolean = runCatching {
            val appCtx = context.applicationContext ?: context
            val dbFile = appCtx.getDatabasePath(DB_NAME)
            val parent = dbFile.parentFile ?: return@runCatching false
            var ok = true
            listOf(
                DB_NAME,
                "$DB_NAME-wal",
                "$DB_NAME-shm",
                "$DB_NAME-journal"
            ).forEach { name ->
                val f = java.io.File(parent, name)
                if (f.exists() && !f.delete()) {
                    ok = false
                }
            }
            ok
        }.getOrDefault(false)
    }
}
