package com.example.aiagent

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object AppLogger {
    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.JAPANESE)
    private const val MAX_LOG_LINES = 200
    @Volatile private var logFile: File? = null
    private val lock = Any()
    private val ring = ArrayDeque<String>(MAX_LOG_LINES)
    private val pendingFileText = StringBuilder()
    @Volatile private var consoleVisible = false
    private val io = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "app-logger").apply { isDaemon = true }
    }
    private var publishScheduled = false
    private var fileFlushScheduled = false

    fun init(ctx: Context) {
        logFile = if (BuildConfig.DEBUG) {
            try { File(ctx.filesDir, "agent.log") } catch (_: Throwable) { null }
        } else null
    }

    private const val MAX_LOG_SIZE = 2L * 1024 * 1024

    fun log(message: String) {
        val timestamp = synchronized(timeFormat) { timeFormat.format(Date()) }
        val formattedMsg = "[$timestamp] $message"
        if (BuildConfig.DEBUG) {
            try { Log.i("AIAgent", message) } catch (_: Throwable) {}
        }
        synchronized(lock) {
            if (ring.size >= MAX_LOG_LINES) ring.removeFirst()
            ring.addLast(formattedMsg)
            if (BuildConfig.DEBUG && logFile != null) {
                pendingFileText.append(formattedMsg).append('\n')
                if (!fileFlushScheduled) {
                    fileFlushScheduled = true
                    io.schedule(::flushFile, 1, TimeUnit.SECONDS)
                }
            }
            if (consoleVisible && !publishScheduled) {
                publishScheduled = true
                io.schedule(::publish, 250, TimeUnit.MILLISECONDS)
            }
        }
    }

    /** 前回セッションのログを末尾N行分読み出す（次回起動時表示用） */
    fun loadRecent(ctx: Context, maxLines: Int = 500): List<String> = if (!BuildConfig.DEBUG) {
        emptyList()
    } else try {
        val f = File(ctx.filesDir, "agent.log")
        if (!f.exists()) emptyList() else f.readLines().takeLast(maxLines)
    } catch (_: Throwable) { emptyList() }

    fun clear() {
        synchronized(lock) {
            ring.clear()
            pendingFileText.setLength(0)
            io.execute {
                try { logFile?.writeText("") } catch (_: Throwable) {}
            }
            if (consoleVisible && !publishScheduled) {
                publishScheduled = true
                io.execute(::publish)
            }
        }
    }

    fun setConsoleVisible(visible: Boolean) {
        consoleVisible = visible
        if (visible) {
            synchronized(lock) {
                if (!publishScheduled) {
                    publishScheduled = true
                    io.execute(::publish)
                }
            }
        }
    }

    private fun publish() {
        val snapshot = synchronized(lock) {
            publishScheduled = false
            ring.toList()
        }
        _logs.value = snapshot
    }

    private fun flushFile() {
        val (file, text) = synchronized(lock) {
            fileFlushScheduled = false
            val target = logFile
            val content = pendingFileText.toString()
            pendingFileText.setLength(0)
            target to content
        }
        if (file == null || text.isEmpty()) return
        try {
            if (file.exists() && file.length() + text.length > MAX_LOG_SIZE) {
                val backup = File(file.parentFile, "agent.log.1")
                if (backup.exists() && !backup.delete()) {
                    Log.w("AIAgent", "Could not delete old log backup")
                }
                if (file.exists() && !file.renameTo(backup)) {
                    Log.w("AIAgent", "Could not rotate log file")
                }
            }
            file.appendText(text)
        } catch (e: Exception) {
            Log.e("AIAgent", "Could not flush log file", e)
        }
    }
}