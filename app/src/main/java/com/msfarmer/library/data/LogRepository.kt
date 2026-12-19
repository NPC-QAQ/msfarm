package com.msfarmer.library.data

import android.util.Log
import com.msfarmer.library.model.FarmState
import com.msfarmer.library.model.LogEntry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

class LogRepository(private val maxEntries: Int = 250) {
    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs.asStateFlow()

    fun append(state: FarmState, message: String, level: String = "INFO") {
        val entry = LogEntry(
            timestampMs = System.currentTimeMillis(),
            level = level,
            state = state,
            message = message
        )
        runCatching {
            val formatted = "[${state.shortCode}] $message"
            if (level == "WARN" || level == "ERROR") {
                Log.w("MSFarmer", formatted)
            } else {
                Log.d("MSFarmer", formatted)
            }
        }
        _logs.update { current ->
            val updated = current + entry
            if (updated.size > maxEntries) updated.takeLast(maxEntries) else updated
        }
    }

    fun clear() {
        _logs.value = emptyList()
    }
}
