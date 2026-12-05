package dev.vhyng.virtualengine.api

import android.app.Application
import android.content.Context
import android.os.Process
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.io.RandomAccessFile
import java.time.Instant

/** One plain-text error log shared by the host and guest processes. */
object ErrorLog {
    private const val FILE_NAME = "error.log"
    private const val MAX_LINES = 500
    private val lock = Any()

    @Volatile
    private var file: File? = null

    fun install(context: Context) {
        file = File(
            context.applicationContext.filesDir,
            "virtual-engine/logs/$FILE_NAME",
        )
    }

    fun record(
        name: String,
        fields: Map<String, String> = emptyMap(),
        error: Throwable? = null,
        exitId: String? = null,
    ): Boolean {
        if (!isError(name, fields)) return false
        val target = file ?: return false
        return runCatching {
            val line = buildString {
                if (exitId != null) append("exit_id=").append(exitId).append(' ')
                append(Instant.now())
                append(" pid=").append(Process.myPid())
                append(" process=").append(Application.getProcessName())
                append(" event=").append(name)
                fields.forEach { (key, value) ->
                    append(' ').append(key).append('=')
                    append(value.replace(Regex("[\\r\\n]"), " "))
                }
                if (error != null) {
                    append(" exception=").append(error.javaClass.name)
                }
                append('\n')
            }
            synchronized(lock) {
                val directory = checkNotNull(target.parentFile)
                directory.mkdirs()
                RandomAccessFile(File(directory, "$FILE_NAME.lock"), "rw").use { lockFile ->
                    lockFile.channel.lock().use {
                        val atomic = AtomicFile(target)
                        val lines = try {
                            atomic.openRead().bufferedReader().use { it.readLines() }
                        } catch (error: FileNotFoundException) {
                            if (target.exists()) throw error
                            emptyList()
                        }
                        if (exitId == null || lines.none { it.startsWith("exit_id=$exitId ") }) {
                            val output = atomic.startWrite()
                            try {
                                val writer = output.bufferedWriter()
                                for (previous in lines.takeLast(MAX_LINES - 1)) {
                                    writer.write(previous)
                                    writer.newLine()
                                }
                                writer.write(line)
                                writer.flush()
                                atomic.finishWrite(output)
                            } catch (error: Throwable) {
                                atomic.failWrite(output)
                                throw error
                            }
                        }
                    }
                }
            }
        }.isSuccess
    }

    private fun isError(name: String, fields: Map<String, String>): Boolean =
        fields["result"] in setOf("error", "unverified") ||
            name.endsWith("failed") ||
            name.endsWith("failure") ||
            name.endsWith("denied") ||
            (name == "session_death" && fields["source"] == "binder")
}
