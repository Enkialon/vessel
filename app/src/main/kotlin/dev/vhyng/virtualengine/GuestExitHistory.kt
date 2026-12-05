package dev.vhyng.virtualengine

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.util.Log
import dev.vhyng.virtualengine.api.ErrorLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal object GuestExitHistory {
    private val lock = Any()
    private val guestProcess = Regex(":guest(?:Legacy)?[0-3]")

    suspend fun collect(context: Context) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            runCatching { collectLocked(context.applicationContext) }
                .onFailure { Log.w("VirtualEngine", "Failed to collect guest exit history", it) }
        }
        Unit
    }

    private fun collectLocked(context: Context) {
        ErrorLog.install(context)
        val preferences = context.getSharedPreferences("guest_exit_history", Context.MODE_PRIVATE)
        val lastTimestamp = preferences.getLong("timestamp", 0)
        val lastIds = preferences.getStringSet("ids_at_timestamp", emptySet()).orEmpty()
        val manager = context.getSystemService(ActivityManager::class.java)
        val history = manager.getHistoricalProcessExitReasons(context.packageName, 0, 0)
        val exits = history.mapNotNull { info ->
            val reason = reasonName(info) ?: return@mapNotNull null
            val suffix = info.processName.removePrefix(context.packageName)
            if (suffix == info.processName || !guestProcess.matches(suffix)) return@mapNotNull null
            val id = "${info.timestamp}:${info.pid}:${info.processName}"
            if (info.timestamp < lastTimestamp || (info.timestamp == lastTimestamp && id in lastIds)) {
                return@mapNotNull null
            }
            Triple(info, reason, id)
        }.sortedBy { (info) -> info.timestamp }

        var timestamp = lastTimestamp
        val ids = lastIds.toMutableSet()
        for ((info, reason, id) in exits) {
            val recorded = ErrorLog.record(
                "guest_exit_failure",
                mapOf(
                    "exit_timestamp" to info.timestamp.toString(),
                    "exit_pid" to info.pid.toString(),
                    "exit_process" to info.processName,
                    "reason" to reason,
                    "status" to info.status.toString(),
                ),
                exitId = id,
            )
            if (!recorded) break
            if (info.timestamp != timestamp) {
                timestamp = info.timestamp
                ids.clear()
            }
            ids.add(id)
        }
        if (timestamp != lastTimestamp || ids != lastIds) {
            preferences.edit().putLong("timestamp", timestamp).putStringSet("ids_at_timestamp", ids).apply()
        }
    }

    private fun reasonName(info: ApplicationExitInfo): String? = when (info.reason) {
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
        ApplicationExitInfo.REASON_SIGNALED -> if (info.status != 9) "SIGNALED" else null
        else -> null
    }
}
