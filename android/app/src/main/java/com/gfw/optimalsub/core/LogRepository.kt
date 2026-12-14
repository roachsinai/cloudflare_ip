package com.gfw.optimalsub.core

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

enum class LogLevel {
    INFO,
    SUCCESS,
    WARN,
    ERROR,
}

enum class LogCategory(val tag: String) {
    SYSTEM("系统"),
    NETWORK("网络"),
    CFST("测速"),
    SEED("种子"),
    SUB("订阅"),
    CLASH("Clash"),
}

data class LogEntry(
    val id: Long,
    val timestampMs: Long,
    val level: LogLevel,
    val category: LogCategory,
    val message: String,
) {
    fun formatLine(): String {
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(timestampMs))
        val lvl = when (level) {
            LogLevel.INFO -> "INFO"
            LogLevel.SUCCESS -> "OK"
            LogLevel.WARN -> "WARN"
            LogLevel.ERROR -> "ERR"
        }
        return "[$time][$lvl][${category.tag}] $message"
    }
}

class LogRepository(context: Context) {
    private val logDir = File(context.applicationContext.filesDir, "optimal_ip").apply { mkdirs() }
    private val logFile = File(logDir, "app.log")
    private val idGen = AtomicLong(1L)
    private val lock = Any()

    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs.asStateFlow()

    fun info(category: LogCategory, message: String) = append(LogLevel.INFO, category, message)
    fun success(category: LogCategory, message: String) = append(LogLevel.SUCCESS, category, message)
    fun warn(category: LogCategory, message: String) = append(LogLevel.WARN, category, message)
    fun error(category: LogCategory, message: String) = append(LogLevel.ERROR, category, message)

    fun append(level: LogLevel, category: LogCategory, message: String) {
        val entry = LogEntry(
            id = idGen.getAndIncrement(),
            timestampMs = System.currentTimeMillis(),
            level = level,
            category = category,
            message = message,
        )
        synchronized(lock) {
            val next = (_logs.value + entry).let { list ->
                if (list.size > MAX_MEMORY_ENTRIES) list.takeLast(MAX_MEMORY_ENTRIES) else list
            }
            _logs.value = next
            appendToFile(entry.formatLine())
        }
    }

    fun clear() {
        synchronized(lock) {
            _logs.value = emptyList()
            try {
                if (logFile.exists()) logFile.writeText("")
            } catch (_: Exception) {
            }
        }
    }

    fun exportText(): String {
        return _logs.value.joinToString("\n") { it.formatLine() }
    }

    private fun appendToFile(line: String) {
        try {
            if (logFile.exists() && logFile.length() > MAX_FILE_BYTES) {
                val tail = logFile.readText().takeLast(KEEP_FILE_CHARS)
                logFile.writeText(tail)
            }
            logFile.appendText("$line\n")
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val MAX_MEMORY_ENTRIES = 400
        private const val MAX_FILE_BYTES = 2 * 1024 * 1024L
        private const val KEEP_FILE_CHARS = 512 * 1024
    }
}
