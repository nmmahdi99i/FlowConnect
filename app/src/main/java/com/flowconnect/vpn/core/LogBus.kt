package com.flowconnect.vpn.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class LogEntry(
    val timestamp: String,
    val tag: String,
    val message: String,
    val isError: Boolean = false
)

object LogBus {
    private const val MAX_LOGS = 400
    private val timeLock = Any()
    private val formatter = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs.asStateFlow()

    fun info(tag: String, message: String) {
        append(LogEntry(nowFormatted(), tag, message, isError = false))
    }

    fun error(tag: String, message: String) {
        append(LogEntry(nowFormatted(), tag, message, isError = true))
    }

    fun clear() {
        _logs.value = emptyList()
    }

    private fun nowFormatted(): String = synchronized(timeLock) {
        formatter.format(Date())
    }

    private fun append(entry: LogEntry) {
        _logs.update { current ->
            if (current.size >= MAX_LOGS) {
                current.drop(current.size - MAX_LOGS + 1) + entry
            } else {
                current + entry
            }
        }
    }
}
