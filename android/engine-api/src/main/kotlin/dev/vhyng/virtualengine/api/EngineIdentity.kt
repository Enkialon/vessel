package dev.vhyng.virtualengine.api

import kotlinx.serialization.Serializable

@Serializable
enum class RuntimeBackend {
    USERLAND_VIRTUAL,
    SYSTEM_PROFILE,
}

@Serializable
enum class CapabilityStatus {
    SCAFFOLD,
    RESERVED,
    UNSUPPORTED,
}

@Serializable
data class BackendStatus(
    val backend: RuntimeBackend,
    val status: CapabilityStatus,
    val reason: String,
)

@Serializable
data class EngineIdentity(
    val coreVersion: String,
    val abi: String,
    val capabilities: List<String>,
    val primaryBackend: RuntimeBackend,
    val backends: List<BackendStatus>,
)

enum class ProbeKind(val wire: String) {
    OK("ok"),
    ERROR("error"),
    PANIC("panic"),
}
