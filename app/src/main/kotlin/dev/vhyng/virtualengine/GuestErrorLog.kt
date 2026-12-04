package dev.vhyng.virtualengine

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Process
import android.util.Log
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal object GuestErrorLog {
    private const val TAG = "VirtualEngine"
    private const val MAX_RECORDS = 200
    private const val MAX_TRACE_BYTES = 512 * 1024

    suspend fun collect(context: Context) = withContext(Dispatchers.IO) {
        try {
            val manager = context.getSystemService(ActivityManager::class.java)
            val history = manager.getHistoricalProcessExitReasons(
                context.packageName,
                Process.myUid(),
                1000,
            )
            val directory = logDirectory(context)
            val known = knownIds(directory)
            val records = history
                .filter(::isError)
                .filterNot { id(it) in known }
                .map { errorRecord(context, it) }

            if (records.isNotEmpty()) {
                directory.mkdirs()
                File(directory, "errors.jsonl").appendText(
                    records.joinToString(separator = "\n", postfix = "\n"),
                )
                trim(logFile(context), MAX_RECORDS)
            }
        } catch (error: Throwable) {
            Log.w(TAG, "Failed to collect guest error history", error)
        }
    }

    private fun isError(info: ApplicationExitInfo): Boolean = when (info.reason) {
        ApplicationExitInfo.REASON_ANR,
        ApplicationExitInfo.REASON_CRASH,
        ApplicationExitInfo.REASON_CRASH_NATIVE,
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE,
        ApplicationExitInfo.REASON_LOW_MEMORY -> true
        ApplicationExitInfo.REASON_SIGNALED -> info.status != 9
        else -> false
    }

    private suspend fun errorRecord(context: Context, info: ApplicationExitInfo): String {
        val tracePath = copyTrace(context, info)
        val record = JSONObject()
            .put("timestamp", info.timestamp)
            .put("pid", info.pid)
            .put("process", info.processName)
            .put("reason", reasonName(info.reason))
            .put("status", info.status)
            .put("description", info.description.orEmpty())
            .put("pssBytes", info.pss)
            .put("rssBytes", info.rss)
        if (tracePath != null) {
            record.put("trace", tracePath)
        }
        return record.toString()
    }

    private suspend fun copyTrace(context: Context, info: ApplicationExitInfo): String? {
        val input = runCatching { info.traceInputStream }.getOrNull() ?: return null
        val traceDirectory = File(logDirectory(context), "traces")
        traceDirectory.mkdirs()
        val file = File(traceDirectory, "${info.timestamp}-${info.pid}.trace")
        return try {
            input.use { source ->
                file.outputStream().use { output ->
                    copyAtMost(source, output, MAX_TRACE_BYTES)
                }
            }
            "traces/${file.name}"
        } catch (error: Throwable) {
            file.delete()
            null
        }
    }

    private fun copyAtMost(input: InputStream, output: OutputStream, limit: Int): Long {
        val buffer = ByteArray(8 * 1024)
        var copied = 0L
        while (copied < limit) {
            val read = input.read(buffer, 0, minOf(buffer.size, (limit - copied).toInt()))
            if (read < 0) break
            output.write(buffer, 0, read)
            copied += read
        }
        return copied
    }

    private fun knownIds(directory: File): Set<String> {
        val file = File(directory, "errors.jsonl")
        if (!file.isFile) return emptySet()
        return file.useLines { lines ->
            lines.mapNotNull { line ->
                runCatching {
                    val value = JSONObject(line)
                    "${value.getLong("timestamp")}:${value.getInt("pid")}:${value.getString("process")}"
                }.getOrNull()
            }.toSet()
        }
    }

    private fun trim(file: File, maxRecords: Int) {
        val lines = file.readLines()
        if (lines.size <= maxRecords) return
        file.writeText(lines.takeLast(maxRecords).joinToString(separator = "\n", postfix = "\n"))
    }

    private fun id(info: ApplicationExitInfo) = "${info.timestamp}:${info.pid}:${info.processName}"

    private fun reasonName(reason: Int) = when (reason) {
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        else -> "UNKNOWN"
    }

    private fun logDirectory(context: Context) =
        File(context.applicationContext.filesDir, "virtual-engine/error-history")

    private fun logFile(context: Context) = File(logDirectory(context), "errors.jsonl")
}
