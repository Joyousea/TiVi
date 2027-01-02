package com.example

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.util.Log
import com.example.di.AppContainer
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class TiviAutoApp : Application() {

    lateinit var appContainer: AppContainer
        private set

    @Volatile
    var appContainerInitError: Throwable? = null
        private set

    override fun onCreate() {
        super.onCreate()
        recordStage(this, "app_on_create")
        installCrashRecorder()
        runCatching {
            appContainer = AppContainer(applicationContext)
        }.onFailure { err ->
            appContainerInitError = err
            Log.e(TAG, "AppContainer initialization failed", err)
            recordCrashReport(this, "AppContainer.init", Thread.currentThread().name, err)
        }
    }

    fun appContainerOrNull(): AppContainer? =
        if (::appContainer.isInitialized) appContainer else null

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW && ::appContainer.isInitialized) {
            runCatching { appContainer.youtubeResolver.invalidateCachesAndCooldown() }
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        if (::appContainer.isInitialized) {
            runCatching { appContainer.youtubeResolver.invalidateCachesAndCooldown() }
        }
    }

    private fun installCrashRecorder() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val stage = lastRecordedStage(this)
                recordCrashReport(this, stage, thread.name, throwable)
                val prefs = getSharedPreferences(BOOT_PREFS_NAME, Context.MODE_PRIVATE)
                val nextCount = prefs.getInt(KEY_CRASH_LOOP_COUNT, 0) + 1
                prefs.edit()
                    .putBoolean(KEY_INCOMPLETE_STARTUP, true)
                    .putInt(KEY_CRASH_LOOP_COUNT, nextCount)
                    .putString(KEY_LAST_CRASH_STAGE, stage)
                    .commit()
                Log.e(TAG, "Uncaught exception recorded on ${thread.name} at stage=$stage", throwable)
            }
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }

    data class StartupCrashState(
        val hadIncompleteLastStartup: Boolean,
        val previousStage: String,
        val crashLoopCount: Int,
        val safeModeActive: Boolean,
        val safeModeReason: String
    )

    companion object {
        private const val TAG = "TiviAutoApp"
        const val CRASH_LOG_FILE = "last_crash.txt"
        private const val MAX_CRASH_LOG_CHARS = 16_000

        private const val BOOT_PREFS_NAME = "tiviauto_boot_guard"
        private const val KEY_INCOMPLETE_STARTUP = "incomplete_startup"
        private const val KEY_LAST_STAGE = "last_stage"
        private const val KEY_LAST_CRASH_STAGE = "last_crash_stage"
        private const val KEY_CRASH_LOOP_COUNT = "crash_loop_count"
        private const val KEY_SAFE_MODE_MANUAL = "safe_mode_manual"

        fun recordStage(context: Context, stage: String) {
            runCatching {
                val app = context.applicationContext ?: context
                app.getSharedPreferences(BOOT_PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_LAST_STAGE, stage)
                    .putBoolean(KEY_INCOMPLETE_STARTUP, true)
                    .commit()
            }
        }

        fun onActivityStartupBegin(context: Context): StartupCrashState {
            val app = context.applicationContext ?: context
            val prefs = runCatching {
                app.getSharedPreferences(BOOT_PREFS_NAME, Context.MODE_PRIVATE)
            }.getOrNull() ?: return StartupCrashState(false, "unknown", 0, false, "")

            val prevIncomplete = prefs.getBoolean(KEY_INCOMPLETE_STARTUP, false)
            val prevStage = prefs.getString(KEY_LAST_STAGE, "unknown").orEmpty().ifBlank { "unknown" }
            val lastCrashStage = prefs.getString(KEY_LAST_CRASH_STAGE, "").orEmpty()
            val manualSafe = prefs.getBoolean(KEY_SAFE_MODE_MANUAL, false)
            val prevCount = prefs.getInt(KEY_CRASH_LOOP_COUNT, 0)
            // Treat "app_on_create" from a fresh cold boot immediately before MainActivity as healthy.
            val wasGenuineCrash = prevIncomplete && prevStage != "app_on_create" && prevStage != "healthy"
            val nextCount = if (wasGenuineCrash) prevCount + 1 else prevCount
            val safeModeActive = manualSafe || wasGenuineCrash || nextCount >= 1
            val reason = when {
                manualSafe -> "手动安全模式"
                wasGenuineCrash -> "上次在 [$prevStage] 阶段异常退出"
                lastCrashStage.isNotBlank() && nextCount >= 1 -> "上次在 [$lastCrashStage] 发生崩溃"
                else -> ""
            }
            prefs.edit()
                .putBoolean(KEY_INCOMPLETE_STARTUP, true)
                .putString(KEY_LAST_STAGE, "main_on_create")
                .putInt(KEY_CRASH_LOOP_COUNT, nextCount)
                .commit()

            if (wasGenuineCrash && readLastCrashSummary(app.filesDir) == null) {
                runCatching {
                    val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
                    val report = buildString {
                        appendLine("time=$stamp")
                        appendLine("stage=$prevStage")
                        appendLine("exception=NativeOrForceStop: 上次启动未完成（可能为原生崩溃、系统强杀或 WebView/Cronet 异常）")
                    }
                    File(app.filesDir, CRASH_LOG_FILE).writeText(report.take(MAX_CRASH_LOG_CHARS))
                }
            }

            return StartupCrashState(
                hadIncompleteLastStartup = wasGenuineCrash,
                previousStage = prevStage,
                crashLoopCount = nextCount,
                safeModeActive = safeModeActive,
                safeModeReason = reason
            )
        }

        fun markStartupHealthy(context: Context) {
            runCatching {
                val app = context.applicationContext ?: context
                app.getSharedPreferences(BOOT_PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_INCOMPLETE_STARTUP, false)
                    .putString(KEY_LAST_STAGE, "healthy")
                    .putInt(KEY_CRASH_LOOP_COUNT, 0)
                    .commit()
            }
        }

        fun setManualSafeMode(context: Context, enabled: Boolean) {
            runCatching {
                val app = context.applicationContext ?: context
                app.getSharedPreferences(BOOT_PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_SAFE_MODE_MANUAL, enabled)
                    .apply {
                        if (!enabled) {
                            putInt(KEY_CRASH_LOOP_COUNT, 0)
                            putString(KEY_LAST_CRASH_STAGE, "")
                            putBoolean(KEY_INCOMPLETE_STARTUP, false)
                        }
                    }
                    .commit()
            }
        }

        fun lastRecordedStage(context: Context): String = runCatching {
            val app = context.applicationContext ?: context
            app.getSharedPreferences(BOOT_PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_LAST_STAGE, "unknown").orEmpty().ifBlank { "unknown" }
        }.getOrDefault("unknown")

        fun recordCrashReport(context: Context, stage: String, threadName: String, throwable: Throwable) {
            runCatching {
                val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
                val report = buildString {
                    appendLine("time=$stamp")
                    appendLine("stage=$stage")
                    appendLine("thread=$threadName")
                    appendLine("exception=${throwable.javaClass.name}: ${throwable.message}")
                    append(Log.getStackTraceString(throwable))
                }
                File(context.filesDir, CRASH_LOG_FILE).writeText(report.take(MAX_CRASH_LOG_CHARS))
            }
        }

        fun readLastCrashSummary(filesDir: File): String? = runCatching {
            val file = File(filesDir, CRASH_LOG_FILE)
            if (!file.exists()) return@runCatching null
            file.readText().trim().takeIf { it.isNotEmpty() }
        }.getOrNull()

        fun clearLastCrash(filesDir: File) {
            runCatching { File(filesDir, CRASH_LOG_FILE).delete() }
        }
    }
}
