package dev.vhyng.virtualengine.host

import android.content.Context
import android.net.Uri
import dev.vhyng.virtualengine.host.session.GuestSessionCoordinator
import dev.vhyng.virtualengine.api.AppHandle
import dev.vhyng.virtualengine.api.EngineErrorCode
import dev.vhyng.virtualengine.api.ErrorLog
import dev.vhyng.virtualengine.api.EngineException
import dev.vhyng.virtualengine.api.EngineIdentity
import dev.vhyng.virtualengine.api.EngineJson
import dev.vhyng.virtualengine.api.InstallResult
import dev.vhyng.virtualengine.api.InstalledApp
import dev.vhyng.virtualengine.api.LaunchDescriptor
import dev.vhyng.virtualengine.api.ProbeKind
import dev.vhyng.virtualengine.api.UninstallResult
import dev.vhyng.virtualengine.api.VirtualEngineApi
import dev.vhyng.virtualengine.api.VirtualSpace
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class HostOrchestrator internal constructor(
    private val native: NativeGateway,
    private val io: CoroutineDispatcher,
    private val log: (name: String, fields: Map<String, String>) -> Unit,
    private val apks: AndroidApkSource? = null,
) : VirtualEngineApi {
    constructor(context: Context) : this(
        JniNativeGateway,
        Dispatchers.IO,
        { name, fields -> EngineLog.event(name, fields) },
        AndroidApkSource(context.applicationContext),
    ) {
        GuestProcessMarkers.install(context)
        ErrorLog.install(context)
        val root = File(context.applicationContext.filesDir, "virtual-engine")
        JniNativeGateway.open(root.absolutePath)
    }

    override suspend fun handshake(): EngineIdentity = withContext(io) {
        try {
            val identity = EngineJson.decodeIdentity(native.handshakeJson())
            log(
                "handshake",
                mapOf(
                    "result" to "ok",
                    "coreVersion" to identity.coreVersion,
                    "abi" to identity.abi,
                    "backend" to identity.primaryBackend.name,
                ),
            )
            identity
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            val mapped = mapNativeFailure(error)
            log("handshake", mapOf("result" to "error", "code" to mapped.code.name))
            throw mapped
        }
    }

    override suspend fun probeNative(kind: ProbeKind): String = withContext(io) {
        try {
            val value = native.probe(kind.wire)
            log("probe", mapOf("kind" to kind.wire, "result" to "ok"))
            value
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            val mapped = mapNativeFailure(error)
            log(
                "probe",
                mapOf("kind" to kind.wire, "result" to "error", "code" to mapped.code.name),
            )
            throw mapped
        }
    }

    override suspend fun createSpace(name: String): Long =
        nativeCall("create_space") { native.createSpace(name) }

    override suspend fun listSpaces(): List<VirtualSpace> =
        nativeCall("list_spaces") { EngineJson.decodeSpaces(native.listSpacesJson()) }

    override suspend fun deleteSpace(spaceId: Long) {
        nativeCall("delete_space") {
            releaseAbsentGuests()
            native.deleteSpace(spaceId)
        }
    }

    override suspend fun installApks(spaceId: Long, apkUris: List<Uri>): InstallResult =
        nativeCall("install_apks") {
            if (apkUris.isEmpty()) {
                throw EngineException(EngineErrorCode.INVALID_ARGUMENT, "至少选择一个 APK")
            }
            val source = apks ?: throw EngineException(EngineErrorCode.INTERNAL, "没有 APK 来源")
            releaseAbsentGuests()
            ApkInstalls.installUris(native, source, spaceId, apkUris)
        }

    suspend fun installAsset(spaceId: Long, assetName: String): InstallResult =
        nativeCall("install_asset") {
            val source = apks ?: throw EngineException(EngineErrorCode.INTERNAL, "没有 APK 来源")
            releaseAbsentGuests()
            ApkInstalls.installAsset(native, source, spaceId, assetName)
        }

    override suspend fun listInstalled(spaceId: Long): List<InstalledApp> =
        nativeCall("list_installed") { EngineJson.decodeInstalled(native.listInstalledJson(spaceId)) }

    fun prepareInstalledCode() {
        val context = apks?.context ?: return
        DexPreparer.prepareInstalled(context)
    }

    override suspend fun prepareLaunch(handle: AppHandle): LaunchDescriptor =
        nativeCall("prepare_launch") {
            GuestSessionCoordinator.withSessionLock {
                releaseAbsentGuests()
                val running = if (apks != null) GuestSessionCoordinator.reopen(handle) else null
                running ?: EngineJson.decodeLaunch(native.prepareLaunch(handle.spaceId, handle.packageName)).also {
                    if (apks != null) GuestSessionCoordinator.watchStartup(this, it)
                }
            }
        }

    /**
     * Reads the launch parameters for an already-validated lease. Claiming is not
     * readiness: the slot stays STARTING until [noteGuestReady] is called after the
     * in-process guest runtime has been initialized.
     */
    fun launchPayload(slotId: Int, generation: Long): String =
        native.launchPayload(slotId, generation)

    fun noteGuestReady(slotId: Int, generation: Long): Boolean =
        native.noteReady(slotId, generation)

    fun noteGuestStopping(slotId: Int, generation: Long): Boolean =
        native.noteStopping(slotId, generation)

    fun noteGuestDeath(slotId: Int, generation: Long) {
        native.noteDeath(slotId, generation)
    }

    fun cancelLaunch(slotId: Int, generation: Long) {
        native.cancelBeforeStart(slotId, generation)
    }

    suspend fun stopGuest(handle: AppHandle): LaunchDescriptor? =
        nativeCall("stop_guest") { GuestSessionCoordinator.stopGuest(handle) }

    override suspend fun releaseLease(slotId: Int, generation: Long): Boolean =
        nativeCall("release_lease") { native.releaseLease(slotId, generation) }

    override suspend fun uninstall(handle: AppHandle, keepData: Boolean): UninstallResult =
        nativeCall("uninstall") {
            releaseAbsentGuests()
            EngineJson.decodeUninstall(native.uninstall(handle.spaceId, handle.packageName, keepData))
        }

    private fun releaseAbsentGuests() = GuestSessionCoordinator.withSessionLock {
        val alive = GuestProcesses.aliveSlots()
        GuestProcessMarkers.recoverFailedStarts(alive) { slot, generation ->
            native.noteDeath(slot, generation)
        }
        for (slot in 0 until 4) {
            if (slot !in alive) {
                native.confirmProcessAbsent(slot)
            }
        }
    }

    internal fun recoverFailedStarts() {
        GuestProcessMarkers.recoverFailedStarts(GuestProcesses.aliveSlots(), ::noteGuestDeath)
    }

    private suspend fun <T> nativeCall(feature: String, block: () -> T): T = withContext(io) {
        try {
            val value = block()
            log(feature, mapOf("result" to "ok"))
            value
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            val mapped = mapNativeFailure(error)
            log(feature, mapOf("result" to "error", "code" to mapped.code.name))
            throw mapped
        }
    }
}
