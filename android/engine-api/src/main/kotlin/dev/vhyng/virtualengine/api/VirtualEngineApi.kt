package dev.vhyng.virtualengine.api

import android.net.Uri
import kotlinx.serialization.Serializable

/**
 * UI-facing engine contract. Callers go through this API instead of writing engine state.
 * Service, broadcast, provider, and alarm stay unsupported: the public SDK cannot host them.
 */
interface VirtualEngineApi {
    suspend fun handshake(): EngineIdentity

    suspend fun probeNative(kind: ProbeKind): String

    suspend fun createSpace(name: String): Long

    suspend fun listSpaces(): List<VirtualSpace>

    suspend fun deleteSpace(spaceId: Long)

    suspend fun installApks(spaceId: Long, apkUris: List<Uri>): InstallResult

    suspend fun listInstalled(spaceId: Long): List<InstalledApp>

    suspend fun prepareLaunch(handle: AppHandle): LaunchDescriptor

    suspend fun releaseLease(slotId: Int, generation: Long): Boolean

    suspend fun uninstall(handle: AppHandle, keepData: Boolean): UninstallResult
}

@Serializable
data class VirtualSpace(
    val id: Long,
    val name: String,
    val state: String,
)

data class AppHandle(
    val spaceId: Long,
    val packageName: String,
)

@Serializable
data class LaunchDescriptor(
    val spaceId: Long,
    val packageName: String,
    val revisionId: String,
    val processName: String,
    val slotId: Int,
    val generation: Long,
    val entryClass: String? = null,
    val activityClass: String? = null,
    val legacyNative: Boolean? = null,
)

@Serializable
data class InstalledApp(
    val spaceId: Long,
    val packageName: String,
    val revisionId: String,
    val versionCode: Long,
    val versionName: String? = null,
    val label: String? = null,
    val entryClass: String? = null,
    val activityClass: String? = null,
    val iconPath: String? = null,
)

@Serializable
data class InstallResult(
    val revisionId: String,
    val packageName: String,
    val createdRevision: Boolean,
)

@Serializable
data class UninstallResult(
    val removed: Boolean,
    val dataDeleted: Boolean,
    val revisionRetained: Boolean,
)

object StubPool {
    const val SIZE = 4

    fun processSuffix(slot: Int): String {
        require(slot in 0 until SIZE) { "slot $slot 不在 0..${SIZE - 1}" }
        return ":guest$slot"
    }
}
