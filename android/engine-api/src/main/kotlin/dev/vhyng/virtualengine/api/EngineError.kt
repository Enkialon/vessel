package dev.vhyng.virtualengine.api

enum class EngineErrorCode {
    INVALID_ARGUMENT,
    NATIVE_FAILURE,
    NATIVE_PANIC,
    UNSUPPORTED,
    NOT_FOUND,
    CONFLICT,
    INTERNAL,
    ;

    companion object {
        fun fromWire(raw: String): EngineErrorCode? = entries.find { it.name == raw }
    }
}

class EngineException(
    val code: EngineErrorCode,
    message: String,
    cause: Throwable? = null,
) : Exception("[$code] $message", cause)
