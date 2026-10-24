package dev.vhyng.virtualengine.runtime

import android.content.Context
import android.content.res.loader.ResourcesLoader
import android.content.res.loader.ResourcesProvider
import android.os.ParcelFileDescriptor
import android.view.View
import dalvik.system.DexClassLoader
import dev.vhyng.virtualengine.api.EngineErrorCode
import dev.vhyng.virtualengine.api.EngineException
import java.io.File

object GuestRuntime {
    fun load(context: Context, payload: GuestPayload): View {
        val apk = File(payload.apkPath)
        val catalog = context.filesDir.resolve("virtual-engine/catalog").canonicalFile
        val canonical = apk.canonicalFile
        if (!canonical.path.startsWith(catalog.path + File.separator) || !canonical.isFile) {
            GuestLoadGate.refuseToLoad(payload.apkPath)
        }
        if (!canonical.canRead()) {
            throw EngineException(EngineErrorCode.INVALID_ARGUMENT, "catalog apk 不可读")
        }
        val descriptor = ParcelFileDescriptor.open(canonical, ParcelFileDescriptor.MODE_READ_ONLY)
        val provider = ResourcesProvider.loadFromApk(descriptor)
        val loader = ResourcesLoader()
        loader.addProvider(provider)
        context.resources.addLoaders(loader)
        val nativeDir = File(payload.nativeLibDir).apply { mkdirs() }
        val codeCache = File(context.codeCacheDir, "guest-${payload.slotId}").apply { mkdirs() }
        val classes = DexClassLoader(
            canonical.path,
            codeCache.path,
            nativeDir.path,
            GuestEntrypoint::class.java.classLoader,
        )
        val entryName = payload.entryClass
            ?: throw EngineException(EngineErrorCode.UNSUPPORTED, "这个 APK 没有合作式入口")
        val instance = try {
            classes.loadClass(entryName).getDeclaredConstructor().newInstance()
        } catch (error: ClassNotFoundException) {
            throw EngineException(EngineErrorCode.UNSUPPORTED, "找不到合作式入口 $entryName", error)
        }
        if (instance !is GuestEntrypoint) {
            throw EngineException(EngineErrorCode.UNSUPPORTED, "$entryName 没有实现合作式入口")
        }
        GuestWindowIdentity.install(context.packageName)
        val guest = GuestContext(
            base = context,
            guestPackage = payload.packageName,
            archivePath = canonical.path,
            dataDir = File(payload.dataDir),
            filesDir = File(payload.filesDir),
            cacheDir = File(payload.cacheDir),
            databasesDir = File(payload.databasesDir),
            prefsDir = File(payload.prefsDir),
            guestResources = context.resources,
            externalRoot = GuestExternalStorage.root(context.getExternalFilesDir(null), File(payload.dataDir)),
        )
        return instance.createView(guest)
    }
}

data class GuestPayload(
    val slotId: Int,
    val packageName: String,
    val apkPath: String,
    val nativeLibDir: String,
    val entryClass: String?,
    val activityClass: String?,
    val dataDir: String,
    val filesDir: String,
    val cacheDir: String,
    val databasesDir: String,
    val prefsDir: String,
)
