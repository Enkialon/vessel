package dev.vhyng.virtualengine.api

import android.app.Application
import android.content.Context
import android.os.Process
import java.io.File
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
    ) {
        if (!isError(name, fields)) return
        val target = file ?: return
        runCatching {
            val line = buildString {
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
                target.parentFile?.mkdirs()
                target.appendText(line)
                trim(target)
            }
        }
    }

    private fun isError(name: String, fields: Map<String, String>): Boolean =
        fields["result"] in setOf("error", "unverified") ||
            name.endsWith("failed") ||
            name.endsWith("failure") ||
            name.endsWith("denied") ||
            (name == "session_death" && fields["source"] == "binder")

    private fun trim(target: File) {
        if (!target.isFile) return
        val lines = target.readLines()
        if (lines.size <= MAX_LINES) return
        target.writeText(lines.takeLast(MAX_LINES).joinToString(separator = "\n", postfix = "\n"))
    }
}
