package dev.vhyng.virtualengine.runtime

import android.os.Process
import android.util.Log
import dev.vhyng.virtualengine.api.EngineErrorCode
import dev.vhyng.virtualengine.api.EngineException
import dev.vhyng.virtualengine.api.ErrorLog
import java.lang.reflect.InvocationTargetException

/** Debug Logcat evidence from the bridge before a guest can catch or ignore a failure. */
object GuestBridgeLog {
    private const val TAG = "VirtualEngine"
    private const val MAX_SIGNATURES = 128

    private class Session(val slot: Int, val generation: Long, val pid: Int, val debuggable: Boolean) {
        val signatures = LinkedHashSet<String>()
    }

    @Volatile
    private var session: Session? = null

    fun configure(slot: Int, generation: Long, debuggable: Boolean) {
        if (slot < 0 || generation < 0) {
            session = null
            return
        }
        val current = session
        if (current?.slot == slot && current.generation == generation) return
        session = Session(slot, generation, Process.myPid(), debuggable)
    }

    internal inline fun <T> observe(operation: String, action: () -> T): T {
        try {
            return action()
        } catch (error: Throwable) {
            failure(operation, error)
            throw error
        }
    }

    internal fun unsupported(operation: String, message: String): Nothing {
        val error = EngineException(EngineErrorCode.UNSUPPORTED, message)
        failure(operation, error)
        throw error
    }

    internal fun failure(operation: String, error: Throwable) {
        val active = session ?: return
        runCatching {
            val cause = (error as? InvocationTargetException)?.targetException ?: error
            val code = (cause as? EngineException)?.code
            val result = if (code == EngineErrorCode.UNSUPPORTED) "unsupported" else "error"
            val signature = "$operation/$result/${cause.javaClass.name}/${code?.name}/${cause.stackTrace.firstOrNull()}"
            if (record(active, signature)) {
                ErrorLog.record(
                    "guest_bridge_failure",
                    mapOf(
                        "slot" to active.slot.toString(),
                        "generation" to active.generation.toString(),
                        "operation" to operation,
                        "result" to result,
                    ),
                    cause,
                )
                if (!active.debuggable) return@runCatching
                Log.w(
                    TAG,
                    header(active, operation, result) +
                        " exception=${cause.javaClass.name}" + (code?.let { " code=${it.name}" } ?: ""),
                    stackForLog(cause),
                )
            }
        }
    }

    internal fun <T> fallback(operation: String, reason: String, value: T): T {
        val active = session?.takeIf { it.debuggable } ?: return value
        runCatching {
            if (record(active, "$operation/fallback/$reason")) {
                Log.w(TAG, header(active, operation, "fallback") + " reason=$reason")
            }
        }
        return value
    }

    private fun record(session: Session, signature: String): Boolean = synchronized(session.signatures) {
        if (signature in session.signatures) return@synchronized false
        if (session.signatures.size == MAX_SIGNATURES) {
            session.signatures.remove(session.signatures.first())
        }
        session.signatures.add(signature)
    }

    private fun header(session: Session, operation: String, result: String): String =
        "event=guest_bridge slot=${session.slot} generation=${session.generation} pid=${session.pid} " +
            "operation=$operation result=$result"

    // Retain the original frame locations and cause types. Exception messages can contain guest values.
    private fun stackForLog(error: Throwable, depth: Int = 0): Throwable {
        val cause = if (depth < 3) {
            error.cause?.takeUnless { it === error }?.let { stackForLog(it, depth + 1) }
        } else {
            null
        }
        return Throwable(error.javaClass.name, cause).apply {
            stackTrace = error.stackTrace.take(24).toTypedArray()
        }
    }
}
