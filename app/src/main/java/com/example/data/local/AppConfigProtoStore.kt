package com.example.data.local

import android.content.Context
import android.util.Log
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.dataStoreFile
import com.example.model.AppConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber
import java.io.InputStream
import java.io.OutputStream

/**
 * Binary Protocol Buffers schema persisted via Jetpack Proto DataStore + kotlinx.serialization-protobuf.
 * Field numbers (@ProtoNumber) are permanent for forward/backward schema compatibility.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class AppConfigProto(
    @ProtoNumber(1) val subscriptions: List<String> = emptyList(),
    @ProtoNumber(2) val autoRefreshMinutes: Int = 0,
    @ProtoNumber(3) val lastChannelId: String = "",
    @ProtoNumber(4) val favoriteChannelIds: List<String> = emptyList(),
    @ProtoNumber(5) val lastSyncTimestampMs: Long = 0L,
    @ProtoNumber(6) val epgUrls: List<String> = AppConfig.DEFAULT_EPG_URLS,
    @ProtoNumber(7) val dismissedChannelKeys: List<String> = emptyList(),
    @ProtoNumber(8) val dismissedSourceUrls: List<String> = emptyList(),
    @ProtoNumber(9) val hasStoredConfig: Boolean = false
) {
    fun toModel(): AppConfig = AppConfig(
        subscriptions = subscriptions,
        autoRefreshMinutes = autoRefreshMinutes,
        lastChannelId = lastChannelId,
        favoriteChannelIds = favoriteChannelIds,
        lastSyncTimestampMs = lastSyncTimestampMs,
        epgUrls = epgUrls.ifEmpty { AppConfig.DEFAULT_EPG_URLS },
        dismissedChannelKeys = dismissedChannelKeys,
        dismissedSourceUrls = dismissedSourceUrls
    )

    companion object {
        fun fromModel(config: AppConfig, stored: Boolean = true): AppConfigProto = AppConfigProto(
            subscriptions = config.subscriptions,
            autoRefreshMinutes = config.autoRefreshMinutes,
            lastChannelId = config.lastChannelId,
            favoriteChannelIds = config.favoriteChannelIds,
            lastSyncTimestampMs = config.lastSyncTimestampMs,
            epgUrls = config.epgUrls,
            dismissedChannelKeys = config.dismissedChannelKeys,
            dismissedSourceUrls = config.dismissedSourceUrls,
            hasStoredConfig = stored
        )
    }
}

@OptIn(ExperimentalSerializationApi::class)
object AppConfigProtoSerializer : Serializer<AppConfigProto> {
    override val defaultValue: AppConfigProto = AppConfigProto(hasStoredConfig = false)

    override suspend fun readFrom(input: InputStream): AppConfigProto = try {
        val bytes = input.readBytes()
        if (bytes.isEmpty()) defaultValue
        else ProtoBuf.decodeFromByteArray(AppConfigProto.serializer(), bytes)
    } catch (e: Exception) {
        throw CorruptionException("Unable to decode AppConfigProto protobuf payload", e)
    }

    override suspend fun writeTo(t: AppConfigProto, output: OutputStream) {
        val bytes = ProtoBuf.encodeToByteArray(AppConfigProto.serializer(), t)
        output.write(bytes)
    }
}

class AppConfigProtoStore(context: Context) {
    private val appContext = context.applicationContext ?: context

    private val dataStore: DataStore<AppConfigProto> = DataStoreFactory.create(
        serializer = AppConfigProtoSerializer,
        corruptionHandler = ReplaceFileCorruptionHandler { err ->
            Log.e(TAG, "Corrupt proto config replaced with default", err)
            AppConfigProto(hasStoredConfig = false)
        },
        produceFile = { appContext.dataStoreFile(PROTO_FILE_NAME) }
    )

    val configFlow: Flow<AppConfigProto> = dataStore.data

    val appConfigFlow: Flow<AppConfig> = dataStore.data.map { it.toModel() }

    suspend fun readRaw(): AppConfigProto = runCatching {
        dataStore.data.first()
    }.getOrElse { err ->
        Log.e(TAG, "readRaw failed; returning default proto config", err)
        deleteCorruptFile()
        AppConfigProto(hasStoredConfig = false)
    }

    suspend fun write(config: AppConfig) {
        runCatching {
            dataStore.updateData { AppConfigProto.fromModel(config, stored = true) }
        }.onFailure { err ->
            Log.w(TAG, "write failed for proto config", err)
        }
    }

    suspend fun clear() {
        runCatching {
            dataStore.updateData { AppConfigProto(hasStoredConfig = false) }
        }.onFailure { err ->
            Log.w(TAG, "clear failed; deleting proto config file", err)
            deleteCorruptFile()
        }
    }

    fun deleteCorruptFile(): Boolean = runCatching {
        val target = appContext.dataStoreFile(PROTO_FILE_NAME)
        if (target.exists()) target.delete() else true
    }.getOrDefault(false)

    companion object {
        private const val TAG = "AppConfigProtoStore"
        private const val PROTO_FILE_NAME = "tiviauto_config.pb"

        @Volatile
        private var instance: AppConfigProtoStore? = null

        fun getInstance(context: Context): AppConfigProtoStore =
            instance ?: synchronized(this) {
                instance ?: AppConfigProtoStore(context.applicationContext ?: context)
                    .also { instance = it }
            }
    }
}
