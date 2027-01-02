package com.example

import android.app.Application
import android.content.ComponentCallbacks2
import android.util.Log
import com.example.di.AppContainer
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class TiviAutoApp : Application() {

    lateinit var appContainer: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        installCrashRecorder()
        appContainer = AppContainer(applicationContext)
    }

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
                val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
                val report = buildString {
                    appendLine("time=$stamp")
                    appendLine("thread=${thread.name}")
                    appendLine("exception=${throwable.javaClass.name}: ${throwable.message}")
                    append(Log.getStackTraceString(throwable))
                }
                val file = File(filesDir, CRASH_LOG_FILE)
                file.writeText(report.take(MAX_CRASH_LOG_CHARS))
                Log.e(TAG, "Uncaught exception recorded on ${thread.name}", throwable)
            }
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }

    companion object {
        private const val TAG = "TiviAutoApp"
        const val CRASH_LOG_FILE = "last_crash.txt"
        private const val MAX_CRASH_LOG_CHARS = 16_000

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
