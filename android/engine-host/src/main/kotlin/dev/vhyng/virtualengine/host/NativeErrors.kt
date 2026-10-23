package dev.vhyng.virtualengine.host

import dev.vhyng.virtualengine.api.EngineErrorCode
import dev.vhyng.virtualengine.api.EngineException

internal fun mapNativeFailure(error: Throwable): EngineException {
    if (error is EngineException) {
        return error
    }
    val native = generateSequence(error) { it.cause }.filterIsInstance<NativeEngineException>().firstOrNull()
    if (native != null) {
        val raw = native.message.orEmpty()
        val parts = raw.split('|', limit = 2)
        val code = EngineErrorCode.fromWire(parts[0]) ?: EngineErrorCode.INTERNAL
        val message = parts.getOrElse(1) { raw }.ifBlank { "native 调用失败" }
        return EngineException(code, message, native)
    }
    val message = error.message ?: error.javaClass.simpleName
    return EngineException(EngineErrorCode.INTERNAL, message, error)
}
