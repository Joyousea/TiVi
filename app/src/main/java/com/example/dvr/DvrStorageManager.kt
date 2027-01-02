package com.example.dvr

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.MediaStore
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * Google Play–compliant DVR storage manager.
 * Zero broad storage permissions: uses app-specific internal/removable volumes
 * (SD cards / USB OTG drives) and optional SAF OpenDocumentTree directories.
 */
class DvrStorageManager(context: Context) {

    private val appContext = context.applicationContext ?: context
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    data class CreatedTarget(
        val pathOrUri: String,
        val storageId: String,
        val storageLabel: String,
        val outputStream: OutputStream,
        val supportsDirectAppend: Boolean
    )

    fun listStorageLocations(): List<DvrStorageLocation> {
        val locations = mutableListOf<DvrStorageLocation>()
        val extDirs = runCatching { appContext.getExternalFilesDirs(RECORDINGS_DIR_NAME) }.getOrNull().orEmpty()
        var removableIdx = 0

        for (dir in extDirs) {
            if (dir == null) continue
            runCatching { if (!dir.exists()) dir.mkdirs() }
            if (!dir.exists() || !dir.canWrite()) continue
            val isRemovable = runCatching { Environment.isExternalStorageRemovable(dir) }.getOrDefault(false)
            val (free, total) = queryStatFs(dir)
            if (isRemovable) {
                removableIdx += 1
                locations.add(
                    DvrStorageLocation(
                        id = "removable_$removableIdx",
                        label = "外置存储 #$removableIdx (SD/U盘)",
                        type = DvrStorageType.REMOVABLE_APP,
                        pathOrUri = dir.absolutePath,
                        freeBytes = free,
                        totalBytes = total,
                        isRemovable = true,
                        isAvailable = true
                    )
                )
            } else {
                locations.add(
                    DvrStorageLocation(
                        id = DEFAULT_STORAGE_ID,
                        label = "设备内部存储",
                        type = DvrStorageType.INTERNAL_APP,
                        pathOrUri = dir.absolutePath,
                        freeBytes = free,
                        totalBytes = total,
                        isRemovable = false,
                        isAvailable = true
                    )
                )
            }
        }

        if (locations.none { it.id == DEFAULT_STORAGE_ID }) {
            val fallback = File(appContext.filesDir, RECORDINGS_DIR_NAME).apply { mkdirs() }
            val (free, total) = queryStatFs(fallback)
            locations.add(
                0,
                DvrStorageLocation(
                    id = DEFAULT_STORAGE_ID,
                    label = "应用内部空间",
                    type = DvrStorageType.INTERNAL_APP,
                    pathOrUri = fallback.absolutePath,
                    freeBytes = free,
                    totalBytes = total,
                    isRemovable = false,
                    isAvailable = true
                )
            )
        }

        val safUriStr = prefs.getString(KEY_SAF_TREE_URI, "").orEmpty()
        if (safUriStr.isNotBlank()) {
            val label = prefs.getString(KEY_SAF_TREE_LABEL, "自定义外接目录").orEmpty().ifBlank { "自定义外接目录" }
            val treeUri = runCatching { Uri.parse(safUriStr) }.getOrNull()
            val available = treeUri != null && canAccessSafTree(treeUri)
            locations.add(
                DvrStorageLocation(
                    id = SAF_STORAGE_ID,
                    label = label,
                    type = DvrStorageType.SAF_TREE,
                    pathOrUri = safUriStr,
                    freeBytes = -1L,
                    totalBytes = -1L,
                    isRemovable = true,
                    isAvailable = available
                )
            )
        }

        return locations
    }

    fun getSelectedStorage(): DvrStorageLocation {
        val all = listStorageLocations()
        val selectedId = prefs.getString(KEY_SELECTED_STORAGE_ID, DEFAULT_STORAGE_ID).orEmpty()
        return all.firstOrNull { it.id == selectedId && it.isAvailable }
            ?: all.firstOrNull { it.isAvailable }
            ?: DvrStorageLocation(
                id = DEFAULT_STORAGE_ID,
                label = "应用内部空间",
                type = DvrStorageType.INTERNAL_APP,
                pathOrUri = File(appContext.filesDir, RECORDINGS_DIR_NAME).apply { mkdirs() }.absolutePath
            )
    }

    fun selectStorage(storageId: String) {
        prefs.edit().putString(KEY_SELECTED_STORAGE_ID, storageId).apply()
    }

    fun getSettings(): DvrSettings {
        val formatName = prefs.getString(KEY_RECORD_FORMAT, DvrRecordFormat.TS.name).orEmpty()
        val format = runCatching { DvrRecordFormat.valueOf(formatName) }.getOrDefault(DvrRecordFormat.TS)
        val qualityName = prefs.getString(KEY_QUALITY_POLICY, DvrQualityPolicy.BEST.name).orEmpty()
        val quality = runCatching { DvrQualityPolicy.valueOf(qualityName) }.getOrDefault(DvrQualityPolicy.BEST)
        val reconnectName = prefs.getString(KEY_RECONNECT_POLICY, DvrReconnectPolicy.STANDARD.name).orEmpty()
        val reconnect = runCatching { DvrReconnectPolicy.valueOf(reconnectName) }.getOrDefault(DvrReconnectPolicy.STANDARD)
        val keepOrig = prefs.getBoolean(KEY_KEEP_ORIGINAL_AFTER_REMUX, false)
        val defaultDur = prefs.getInt(KEY_DEFAULT_DURATION_MIN, 0)
        val minFreeMb = prefs.getInt(KEY_MIN_FREE_MB, 100).coerceIn(50, 4096)
        return DvrSettings(
            format = format,
            keepOriginalAfterRemux = keepOrig,
            qualityPolicy = quality,
            reconnectPolicy = reconnect,
            defaultDurationMinutes = defaultDur,
            minFreeSpaceMb = minFreeMb
        )
    }

    fun saveSettings(settings: DvrSettings) {
        prefs.edit()
            .putString(KEY_RECORD_FORMAT, settings.format.name)
            .putBoolean(KEY_KEEP_ORIGINAL_AFTER_REMUX, settings.keepOriginalAfterRemux)
            .putString(KEY_QUALITY_POLICY, settings.qualityPolicy.name)
            .putString(KEY_RECONNECT_POLICY, settings.reconnectPolicy.name)
            .putInt(KEY_DEFAULT_DURATION_MIN, settings.defaultDurationMinutes)
            .putInt(KEY_MIN_FREE_MB, settings.minFreeSpaceMb.coerceIn(50, 4096))
            .apply()
    }

    fun saveSafTreeLocation(treeUri: Uri, label: String): Boolean {
        val takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching {
            appContext.contentResolver.takePersistableUriPermission(treeUri, takeFlags)
        }
        val cleanLabel = label.trim().take(36).ifBlank { "外接存储目录" }
        prefs.edit()
            .putString(KEY_SAF_TREE_URI, treeUri.toString())
            .putString(KEY_SAF_TREE_LABEL, cleanLabel)
            .putString(KEY_SELECTED_STORAGE_ID, SAF_STORAGE_ID)
            .apply()
        return true
    }

    fun createRecordingTarget(fileName: String, mimeType: String): CreatedTarget {
        val storage = getSelectedStorage()
        if (storage.type == DvrStorageType.SAF_TREE) {
            val treeUri = Uri.parse(storage.pathOrUri)
            val created = createSafDocument(treeUri, fileName, mimeType)
            if (created != null) {
                val os = appContext.contentResolver.openOutputStream(created, "wa")
                    ?: appContext.contentResolver.openOutputStream(created, "w")
                if (os != null) {
                    return CreatedTarget(
                        pathOrUri = created.toString(),
                        storageId = storage.id,
                        storageLabel = storage.label,
                        outputStream = os,
                        supportsDirectAppend = true
                    )
                }
            }
            // Fall back safely to default internal app directory if external SAF volume was unplugged
            val fallbackDir = defaultInternalDir()
            val file = uniqueFile(fallbackDir, fileName)
            return CreatedTarget(
                pathOrUri = file.absolutePath,
                storageId = DEFAULT_STORAGE_ID,
                storageLabel = "设备内部存储(回退)",
                outputStream = FileOutputStream(file, false),
                supportsDirectAppend = true
            )
        }

        val dir = File(storage.pathOrUri).apply { mkdirs() }
        val file = uniqueFile(dir, fileName)
        return CreatedTarget(
            pathOrUri = file.absolutePath,
            storageId = storage.id,
            storageLabel = storage.label,
            outputStream = FileOutputStream(file, false),
            supportsDirectAppend = true
        )
    }

    fun openAppendStream(pathOrUri: String): OutputStream? {
        return if (pathOrUri.startsWith("content://")) {
            val uri = Uri.parse(pathOrUri)
            runCatching { appContext.contentResolver.openOutputStream(uri, "wa") }.getOrNull()
        } else {
            runCatching {
                val f = File(pathOrUri)
                if (f.parentFile?.exists() != false) FileOutputStream(f, true) else null
            }.getOrNull()
        }
    }

    fun getFreeBytesForStorage(storageId: String): Long {
        val loc = listStorageLocations().firstOrNull { it.id == storageId } ?: return -1L
        if (loc.type == DvrStorageType.SAF_TREE) return -1L
        return queryStatFs(File(loc.pathOrUri)).first
    }

    fun deleteRecordingFile(pathOrUri: String): Boolean {
        if (pathOrUri.isBlank()) return false
        return if (pathOrUri.startsWith("content://")) {
            runCatching {
                DocumentsContract.deleteDocument(appContext.contentResolver, Uri.parse(pathOrUri))
            }.getOrDefault(false)
        } else {
            runCatching {
                val f = File(pathOrUri)
                !f.exists() || f.delete()
            }.getOrDefault(false)
        }
    }

    fun toPlayableUri(pathOrUri: String): Uri? {
        if (pathOrUri.isBlank()) return null
        return if (pathOrUri.startsWith("content://")) {
            Uri.parse(pathOrUri)
        } else {
            val f = File(pathOrUri)
            if (f.exists() && f.length() > 0L) Uri.fromFile(f) else null
        }
    }

    fun getFileSizeBytes(pathOrUri: String): Long {
        if (pathOrUri.isBlank()) return 0L
        return if (pathOrUri.startsWith("content://")) {
            runCatching {
                appContext.contentResolver.openAssetFileDescriptor(Uri.parse(pathOrUri), "r")?.use { it.length }
            }.getOrNull()?.takeIf { it >= 0L } ?: 0L
        } else {
            runCatching { File(pathOrUri).length() }.getOrDefault(0L)
        }
    }

    fun createTempRemuxFile(fileName: String): File {
        val dir = File(appContext.cacheDir, "dvr_remux").apply { mkdirs() }
        val clean = fileName.substringAfterLast('/').ifBlank { "export_${System.currentTimeMillis()}.mp4" }
        return uniqueFile(dir, clean)
    }

    fun createTargetInStorage(storageId: String, fileName: String, mimeType: String): CreatedTarget {
        val targetLoc = listStorageLocations().firstOrNull { it.id == storageId && it.isAvailable }
            ?: getSelectedStorage()
        if (targetLoc.type == DvrStorageType.SAF_TREE) {
            val treeUri = Uri.parse(targetLoc.pathOrUri)
            val created = createSafDocument(treeUri, fileName, mimeType)
            if (created != null) {
                val os = appContext.contentResolver.openOutputStream(created, "w")
                if (os != null) {
                    return CreatedTarget(
                        pathOrUri = created.toString(),
                        storageId = targetLoc.id,
                        storageLabel = targetLoc.label,
                        outputStream = os,
                        supportsDirectAppend = true
                    )
                }
            }
        }
        val dir = if (targetLoc.type == DvrStorageType.SAF_TREE) {
            defaultInternalDir()
        } else {
            File(targetLoc.pathOrUri).apply { mkdirs() }
        }
        val file = uniqueFile(dir, fileName)
        return CreatedTarget(
            pathOrUri = file.absolutePath,
            storageId = if (targetLoc.type == DvrStorageType.SAF_TREE) DEFAULT_STORAGE_ID else targetLoc.id,
            storageLabel = if (targetLoc.type == DvrStorageType.SAF_TREE) "设备内部存储" else targetLoc.label,
            outputStream = FileOutputStream(file, false),
            supportsDirectAppend = true
        )
    }

    /**
     * Play-policy compliant zero-permission export to Movies/TiviAutoPro on Android 10+.
     * On API 24-28 falls back to app recordings directory.
     */
    fun createMoviesExportUri(fileName: String, mimeType: String = "video/mp4"): Pair<Uri, String>? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Video.Media.MIME_TYPE, mimeType)
                    put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/TiviAutoPro")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val uri = appContext.contentResolver.insert(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    values
                ) ?: return@runCatching null
                uri to "系统影片库 (Movies/TiviAutoPro)"
            }.getOrNull()
        } else {
            null
        }
    }

    fun markMoviesExportReady(uri: Uri) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                }
                appContext.contentResolver.update(uri, values, null, null)
            }
        }
    }

    fun deleteMediaStoreEntry(uri: Uri) {
        runCatching { appContext.contentResolver.delete(uri, null, null) }
    }

    fun copyPathOrUriToOutputStream(srcPathOrUri: String, destOut: OutputStream): Long {
        val input: InputStream = if (srcPathOrUri.startsWith("content://")) {
            appContext.contentResolver.openInputStream(Uri.parse(srcPathOrUri))
                ?: throw IllegalStateException("无法读取录像源文件")
        } else {
            FileInputStream(File(srcPathOrUri))
        }
        return input.use { src ->
            val buf = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val read = src.read(buf)
                if (read <= 0) break
                destOut.write(buf, 0, read)
                total += read
            }
            destOut.flush()
            total
        }
    }

    fun copyFileToUri(sourceFile: File, destUri: Uri): Long {
        return appContext.contentResolver.openOutputStream(destUri, "w")?.use { out ->
            copyPathOrUriToOutputStream(sourceFile.absolutePath, out)
        } ?: throw IllegalStateException("无法写入目标文件位置")
    }

    private fun createSafDocument(treeUri: Uri, fileName: String, mimeType: String): Uri? {
        return runCatching {
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            DocumentsContract.createDocument(appContext.contentResolver, parentUri, mimeType, fileName)
        }.getOrNull()
    }

    private fun canAccessSafTree(treeUri: Uri): Boolean {
        val persisted = appContext.contentResolver.persistedUriPermissions.any {
            it.uri == treeUri && it.isWritePermission
        }
        if (!persisted) return false
        return runCatching {
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            appContext.contentResolver.query(
                parentUri,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                null,
                null,
                null
            )?.use { it.moveToFirst() } == true
        }.getOrDefault(false)
    }

    private fun defaultInternalDir(): File {
        val ext = runCatching { appContext.getExternalFilesDir(RECORDINGS_DIR_NAME) }.getOrNull()
        val chosen = if (ext != null && (ext.exists() || ext.mkdirs()) && ext.canWrite()) ext
        else File(appContext.filesDir, RECORDINGS_DIR_NAME)
        chosen.mkdirs()
        return chosen
    }

    private fun uniqueFile(dir: File, fileName: String): File {
        val candidate = File(dir, fileName)
        if (!candidate.exists()) return candidate
        val base = fileName.substringBeforeLast('.')
        val ext = fileName.substringAfterLast('.', "ts")
        for (i in 2..99) {
            val next = File(dir, "${base}_$i.$ext")
            if (!next.exists()) return next
        }
        return File(dir, "${base}_${System.currentTimeMillis()}.$ext")
    }

    private fun queryStatFs(dir: File): Pair<Long, Long> = runCatching {
        val stat = StatFs(dir.absolutePath)
        stat.availableBytes to stat.totalBytes
    }.getOrDefault(-1L to -1L)

    companion object {
        private const val PREFS_NAME = "tiviauto_dvr_prefs"
        private const val KEY_SELECTED_STORAGE_ID = "selected_storage_id"
        private const val KEY_SAF_TREE_URI = "saf_tree_uri"
        private const val KEY_SAF_TREE_LABEL = "saf_tree_label"
        private const val KEY_RECORD_FORMAT = "record_format"
        private const val KEY_KEEP_ORIGINAL_AFTER_REMUX = "keep_original_after_remux"
        private const val KEY_QUALITY_POLICY = "quality_policy"
        private const val KEY_RECONNECT_POLICY = "reconnect_policy"
        private const val KEY_DEFAULT_DURATION_MIN = "default_duration_min"
        private const val KEY_MIN_FREE_MB = "min_free_mb"
        private const val RECORDINGS_DIR_NAME = "recordings"
        const val DEFAULT_STORAGE_ID = "internal_app"
        const val SAF_STORAGE_ID = "saf_tree"
    }
}
