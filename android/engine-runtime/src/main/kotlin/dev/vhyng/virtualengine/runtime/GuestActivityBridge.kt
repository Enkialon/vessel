package dev.vhyng.virtualengine.runtime

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.AssetManager
import android.content.res.Resources
import android.view.ContextThemeWrapper
import dalvik.system.BaseDexClassLoader
import dev.vhyng.virtualengine.api.EngineErrorCode
import dev.vhyng.virtualengine.api.EngineException
import java.io.File
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * Hosts an ordinary Activity inside a manifest-declared stub.
 * The system still owns the stub. The guest class runs on that stub's token.
 * Hidden API use is limited to android.app and AssetManager, which is what
 * attaching an undeclared Activity requires.
 */
object GuestActivityBridge {
    fun start(host: Activity, payload: GuestPayload): Activity {
        HiddenApiBypass.addHiddenApiExemptions(
            "Landroid/app/",
            "Landroid/content/res/AssetManager",
        )
        val apk = catalogApk(host, payload.apkPath)
        val resources = resourcesFor(apk, host)
        val classLoader = GuestClassLoader(
            apk.path,
            File(host.codeCacheDir, "guest-${payload.slotId}").apply { mkdirs() },
            nativeLibraryPath(payload),
            host.classLoader,
        )
        val archive = host.packageManager.getPackageArchiveInfo(
            apk.path,
            PackageManager.GET_ACTIVITIES or PackageManager.GET_META_DATA,
        ) ?: throw EngineException(EngineErrorCode.INVALID_ARGUMENT, "无法解析 APK 清单")
        archive.applicationInfo?.apply {
            sourceDir = apk.path
            publicSourceDir = apk.path
        }
        val className = LauncherActivity.resolve(apk, payload.activityClass)
        val activityInfo = archive.activities?.firstOrNull { it.name == className }
            ?: throw EngineException(EngineErrorCode.UNSUPPORTED, "清单里没有 $className")
        val themeId = activityInfo.theme.takeIf { it != 0 }
            ?: archive.applicationInfo?.theme
            ?: 0
        val thread = Class.forName("android.app.ActivityThread")
            .getDeclaredMethod("currentActivityThread").invoke(null)
        val info = requireNotNull(archive.applicationInfo).apply {
            dataDir = payload.dataDir
            deviceProtectedDataDir = payload.dataDir
            nativeLibraryDir = nativeLibraryPath(payload)
            uid = android.os.Process.myUid()
        }
        val loaded = startupStage("客人 Context 初始化") {
            val hostLoaded = host.application.field<Any>("mLoadedApk")
            val compatibility = hostLoaded.javaClass.getDeclaredMethod("getCompatibilityInfo")
                .invoke(hostLoaded)
            val method = thread.javaClass.declaredMethods.single {
                it.name == "getPackageInfoNoCheck" && it.parameterTypes.size == 2
            }.apply { isAccessible = true }
            method.invoke(thread, info, compatibility).also {
                setField(it, "mResources", resources)
                setField(it, "mClassLoader", classLoader)
            }
        }
        val appContext = startupStage("客人 Context 初始化") {
            Class.forName("android.app.ContextImpl").getDeclaredMethod(
                "createAppContext", thread.javaClass, loaded.javaClass,
            ).apply { isAccessible = true }.invoke(null, thread, loaded).let {
                // Local package resources belong to the guest; calls into system services
                // must retain the real package and attribution of this host UID.
                setField(it, "mBasePackageName", host.packageName)
                setField(it, "mOpPackageName", host.opPackageName)
                setField(it, "mAttributionSource", host.attributionSource)
                it as Context
            }
        }
        val data = GuestContext(
            base = appContext,
            guestPackage = payload.packageName,
            archivePath = apk.path,
            dataDir = File(payload.dataDir),
            filesDir = File(payload.filesDir),
            cacheDir = File(payload.cacheDir),
            databasesDir = File(payload.databasesDir),
            prefsDir = File(payload.prefsDir),
            guestResources = resources,
            guestClassLoader = classLoader,
        )
        val themed: Context = if (themeId != 0) ContextThemeWrapper(data, themeId) else data
        val instrumentation = host.field<Instrumentation>("mInstrumentation")
        val appClass = archive.applicationInfo?.className ?: Application::class.java.name
        val app = startupStage("Application 构造") {
            classLoader.loadClass(qualify(payload.packageName, appClass))
                .asSubclass(Application::class.java).getDeclaredConstructor().newInstance()
        }
        // attachBaseContext may query applicationContext or create configuration contexts.
        // Publish the Application before invoking that callback, as ContextImpl does.
        data.guestApplication = app
        setField(loaded, "mApplication", app)
        setField(app, "mLoadedApk", loaded)
        startupStage("Application.attachBaseContext") {
            Application::class.java.getDeclaredMethod("attach", Context::class.java).apply {
                isAccessible = true
            }.invoke(app, data)
        }
        startupStage("Application.onCreate") { instrumentation.callApplicationOnCreate(app) }
        val guest = classLoader.loadClass(className).getDeclaredConstructor().newInstance() as Activity
        startupStage("Activity.attach") {
            attach(guest, themed, host, instrumentation, app, className, activityInfo)
        }
        // AppCompat applies an override configuration and then asks ContextThemeWrapper
        // for resources. That lookup must stay on the guest table, not the host's.
        pinGuestResources(guest, resources)
        // Parent stays null so Activity.onApplyThemeResource keeps the guest theme.
        // The public container still shares the stub's window token for child windows.
        guest.window.setContainer(host.window)
        if (themeId != 0) {
            resetTheme(guest)
            guest.setTheme(themeId)
        }
        startupStage("Activity.onCreate") { instrumentation.callActivityOnCreate(guest, null) }
        val decor = guest.window.decorView
        if (decor.parent == null) {
            host.setContentView(decor)
        }
        startupStage("Activity.onStart") { instrumentation.callActivityOnStart(guest) }
        startupStage("Activity.onResume") { instrumentation.callActivityOnResume(guest) }
        return guest
    }

    private inline fun <T> startupStage(stage: String, action: () -> T): T = try {
        action()
    } catch (error: Exception) {
        val cause = if (error is java.lang.reflect.InvocationTargetException) {
            error.targetException
        } else error
        throw IllegalStateException(
            "$stage 失败：${cause.javaClass.simpleName}: ${cause.message}", cause)
    }

    private fun attach(
        guest: Activity,
        context: Context,
        host: Activity,
        instrumentation: Instrumentation,
        app: Application,
        className: String,
        info: ActivityInfo,
    ) {
        val thread = Class.forName("android.app.ActivityThread")
            .getDeclaredMethod("currentActivityThread")
            .invoke(null)
        val token = host.field<Any>("mToken")
        val assist = host.optionalField("mAssistToken")
        val shareable = host.optionalField("mShareableActivityToken")
        val packageName = info.packageName?.takeIf { it.isNotBlank() } ?: context.packageName
        val intent = Intent().setClassName(packageName, className)
        val attach = Activity::class.java.declaredMethods
            .filter { it.name == "attach" }
            .maxByOrNull { it.parameterTypes.size }
            ?: throw EngineException(EngineErrorCode.UNSUPPORTED, "这个系统没有 Activity.attach")
        attach.isAccessible = true
        val ibinders = mutableListOf(token, assist, shareable, null)
        val strings = mutableListOf<Any?>(null, host.packageName)
        val args = attach.parameterTypes.map { type ->
            when {
                type == Context::class.java -> context
                type.name == "android.app.ActivityThread" -> thread
                type == Instrumentation::class.java -> instrumentation
                type == android.os.IBinder::class.java -> ibinders.removeFirstOrNull()
                type == Int::class.javaPrimitiveType -> 0
                type == Application::class.java -> app
                type == Intent::class.java -> intent
                type == ActivityInfo::class.java -> info
                type == CharSequence::class.java ->
                    runCatching { info.loadLabel(host.packageManager).toString() }.getOrDefault(className)
                type == Activity::class.java -> null
                type == String::class.java -> strings.removeFirstOrNull()
                type == android.content.res.Configuration::class.java -> host.resources.configuration
                type == android.view.Window::class.java -> null
                else -> null
            }
        }.toTypedArray()
        attach.invoke(guest, *args)
    }

    private fun catalogApk(context: Context, path: String): File {
        val apk = File(path)
        val catalog = context.filesDir.resolve("virtual-engine/catalog").canonicalFile
        val canonical = apk.canonicalFile
        if (!canonical.path.startsWith(catalog.path + File.separator) || !canonical.isFile || !canonical.canRead()) {
            GuestLoadGate.refuseToLoad(path)
        }
        return canonical
    }

    private fun resourcesFor(apk: File, host: Activity): Resources {
        val assets = AssetManager::class.java.getDeclaredConstructor().newInstance()
        val add = AssetManager::class.java.getDeclaredMethod("addAssetPath", String::class.java)
        add.isAccessible = true
        for (path in frameworkAssetPaths()) {
            add.invoke(assets, path)
        }
        val cookie = add.invoke(assets, apk.path) as Int
        if (cookie == 0) {
            throw EngineException(EngineErrorCode.INVALID_ARGUMENT, "无法加载 APK 资源")
        }
        return Resources(assets, host.resources.displayMetrics, host.resources.configuration)
    }

    private fun frameworkAssetPaths(): List<String> {
        val discovered = runCatching {
            val getApkAssets = AssetManager::class.java.getDeclaredMethod("getApkAssets")
            getApkAssets.isAccessible = true
            val loaded = getApkAssets.invoke(Resources.getSystem().assets) as Array<*>
            loaded.mapNotNull { item ->
                val method = item?.javaClass?.getDeclaredMethod("getAssetPath") ?: return@mapNotNull null
                method.isAccessible = true
                method.invoke(item) as? String
            }
        }.getOrDefault(emptyList())
        return (discovered + "/system/framework/framework-res.apk")
            .distinct()
            .filter { File(it).isFile }
    }

    private fun nativeLibraryPath(payload: GuestPayload): String? {
        val dir = File(payload.nativeLibDir)
        return if (dir.isDirectory) dir.path else null
    }

    private fun pinGuestResources(start: Context, resources: Resources) {
        var current: Context? = start
        while (current != null && current !is GuestContext) {
            val field = findField(current.javaClass, "mResources")
            if (field != null && field.type.name == Resources::class.java.name) {
                field.isAccessible = true
                field.set(current, resources)
            }
            current = (current as? ContextWrapper)?.baseContext
        }
    }

    private fun resetTheme(start: Context) {
        var current: Context? = start
        while (current != null && current !is GuestContext) {
            findField(current.javaClass, "mTheme")?.let { field ->
                field.isAccessible = true
                field.set(current, null)
            }
            findField(current.javaClass, "mThemeResource")?.let { field ->
                field.isAccessible = true
                field.setInt(current, 0)
            }
            current = (current as? ContextWrapper)?.baseContext
        }
    }

    private fun findField(start: Class<*>, name: String): java.lang.reflect.Field? {
        var type: Class<*>? = start
        while (type != null) {
            val field = runCatching { type.getDeclaredField(name) }.getOrNull()
            if (field != null) return field
            type = type.superclass
        }
        return null
    }

    private fun setField(target: Any, name: String, value: Any?) {
        val found = generateSequence(target.javaClass) { it.superclass }
            .mapNotNull { type -> runCatching { type.getDeclaredField(name) }.getOrNull() }
            .firstOrNull()
            ?: throw NoSuchFieldException("${target.javaClass.name}.$name")
        found.isAccessible = true
        found.set(target, value)
    }

    private fun qualify(packageName: String, raw: String): String = when {
        raw.startsWith(".") -> packageName + raw
        raw.contains('.') -> raw
        else -> "$packageName.$raw"
    }

    private fun Activity.optionalField(name: String): Any? = runCatching { field<Any>(name) }.getOrNull()

    private inline fun <reified T> Any.field(name: String): T {
        val found = generateSequence(javaClass) { it.superclass }
            .mapNotNull { type -> runCatching { type.getDeclaredField(name) }.getOrNull() }
            .firstOrNull()
            ?: throw NoSuchFieldException(name)
        found.isAccessible = true
        return found.get(this) as T
    }
}

private class GuestClassLoader(
    dexPath: String,
    optimizedDirectory: File,
    librarySearchPath: String?,
    parent: ClassLoader,
) : BaseDexClassLoader(dexPath, optimizedDirectory, librarySearchPath, parent) {
    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        if (isFramework(name)) return super.loadClass(name, resolve)
        findLoadedClass(name)?.let { return it }
        return try {
            findClass(name)
        } catch (_: ClassNotFoundException) {
            super.loadClass(name, resolve)
        }
    }

    private fun isFramework(name: String): Boolean =
        name.startsWith("java.") ||
            name.startsWith("javax.") ||
            name.startsWith("android.") ||
            name.startsWith("dalvik.") ||
            name.startsWith("libcore.") ||
            name.startsWith("sun.") ||
            name.startsWith("jdk.") ||
            name.startsWith("com.android.internal.")
}
