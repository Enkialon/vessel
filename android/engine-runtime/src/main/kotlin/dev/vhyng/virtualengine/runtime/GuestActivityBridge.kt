package dev.vhyng.virtualengine.runtime

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ComponentName
import android.content.pm.ActivityInfo
import android.content.pm.PackageInfo
import android.content.res.AssetManager
import android.content.res.Resources
import android.view.ContextThemeWrapper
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
    const val EXTRA_GUEST_INTENT = "dev.vhyng.virtualengine.extra.GUEST_INTENT"
    private data class Environment(
        val payload: GuestPayload, val archive: PackageInfo, val resources: Resources,
        val classLoader: ClassLoader, val context: GuestContext, val app: Application,
        val instrumentation: Instrumentation,
    )
    private var environment: Environment? = null
    private val hosts = mutableSetOf<Activity>()

    fun retainHost(host: Activity) { hosts += host }
    fun releaseHost(host: Activity): Boolean { hosts -= host; return hosts.isEmpty() }

    fun activityResult(guest: Activity, requestCode: Int, resultCode: Int, data: Intent?) {
        data?.setExtrasClassLoader(guest.classLoader)
        HiddenApiBypass.addHiddenApiExemptions("Landroid/app/Activity;->dispatchActivityResult")
        // Android 16's dispatcher has a reason parameter. It also handles the framework's
        // result bookkeeping before invoking AndroidX / guest overrides.
        val dispatch = Activity::class.java.getDeclaredMethod(
            "dispatchActivityResult", String::class.java, Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Intent::class.java, String::class.java,
        ).apply { isAccessible = true }
        try {
            dispatch.invoke(guest, null, requestCode, resultCode, data, "guest-result")
        } catch (error: java.lang.reflect.InvocationTargetException) {
            // A guest callback failure is a real failure. Retrying would deliver the same
            // result twice and conceal the original exception.
            throw error.targetException
        }
    }

    fun start(host: Activity, payload: GuestPayload): Activity {
        environment?.let { active ->
            check(active.payload.apkPath == payload.apkPath && active.payload.dataDir == payload.dataDir)
            return launchActivity(host, active, guestIntent(host, active.classLoader)
                ?: Intent().setClassName(payload.packageName, ArchiveComponents.launcherClass(
                    File(payload.apkPath), active.archive, payload.activityClass, GuestComponentSettings::enabled)))
        }
        HiddenApiBypass.addHiddenApiExemptions(
            "Landroid/app/",
            "Landroid/content/res/AssetManager",
            "Landroid/content/pm/ApplicationInfo;->credentialProtectedDataDir",
            "Landroid/content/ContentResolver;->mPackageName",
            "Landroid/os/Process;->setArgV0",
        )
        startupStage("客人窗口身份初始化") { GuestWindowIdentity.install(host.packageName) }
        startupStage("客人进程查询初始化") { GuestActivityServices.install() }
        startupStage("客人通知渠道初始化") {
            GuestNotificationChannels.install(host.packageName, payload.packageName, payload.dataDir)
        }
        // Bind Chromium while ActivityThread still names the host Application.
        startupStage("客人 WebView 初始化") { GuestWebView.prepare(host, payload.dataDir) }
        val apk = catalogApk(host, payload.apkPath)
        val resources = resourcesFor(apk, host)
        val classLoader = GuestDex.open(apk, nativeLibraryPath(payload))
        val archive = ArchiveComponents.load(apk, host.packageManager)
        archive.applicationInfo?.apply {
            sourceDir = apk.path
            publicSourceDir = apk.path
        }
        startupStage("客人组件状态初始化") { GuestComponentSettings.install(archive, File(payload.dataDir)) }
        startupStage("客人内容观察者初始化") {
            GuestContentObservers.install(archive.providers.orEmpty().flatMap {
                it.authority.orEmpty().split(';').filter(String::isNotBlank)
            }.toSet())
        }
        val className = ArchiveComponents.launcherClass(
            apk, archive, payload.activityClass, GuestComponentSettings::enabled,
        )
        val activityInfo = archive.activities?.firstOrNull { it.name == className }
            ?: throw EngineException(EngineErrorCode.UNSUPPORTED, "清单里没有 $className")
        val thread = Class.forName("android.app.ActivityThread")
            .getDeclaredMethod("currentActivityThread").invoke(null)
        val info = requireNotNull(archive.applicationInfo).apply {
            dataDir = payload.dataDir
            // ContextImpl uses this path for the default credential-protected context.
            setField(this, "credentialProtectedDataDir", payload.dataDir)
            deviceProtectedDataDir = payload.dataDir
            nativeLibraryDir = nativeLibraryPath(payload)
            uid = android.os.Process.myUid()
            flags = flags and android.content.pm.ApplicationInfo.FLAG_INSTALLED.inv()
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
                val resolver = (it as Context).contentResolver
                setField(resolver, "mPackageName", host.opPackageName)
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
            externalRoot = GuestExternalStorage.root(host.getExternalFilesDir(null), File(payload.dataDir)),
            guestPackageManager = GuestPackageMetadata.create(host.packageManager, payload),
        )
        val instrumentation = host.field<Instrumentation>("mInstrumentation")
        data.activityIntentRouter = { route(host, archive, payload, it) }
        // Application.getProcessName() reads this binding, not the Linux process name.
        // Expose the manifest process to guest code before its Application is created.
        // The actual OS process, UID and system-service attribution remain the host's.
        val binding = thread.field<Any>("mBoundApplication")
        val processName = activityInfo.processName ?: info.processName ?: payload.packageName
        setField(binding, "processName", processName)
        startupStage("客人进程名称初始化") {
            android.os.Process::class.java.getDeclaredMethod("setArgV0", String::class.java)
                .apply { isAccessible = true }.invoke(null, processName)
        }
        setField(binding, "appInfo", info)
        setField(binding, "info", loaded)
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
        // This process slot belongs to one guest; framework currentApplication lookups
        // must see the same Application as the guest context, while its UID stays real.
        setField(thread, "mInitialApplication", app)
        startupStage("Application.attachBaseContext") {
            Application::class.java.getDeclaredMethod("attach", Context::class.java).apply {
                isAccessible = true
            }.invoke(app, data)
        }
        startupStage("客人 Provider 初始化") {
            val install = thread.javaClass.declaredMethods.single {
                it.name == "installProvider" && it.parameterTypes.size == 6
            }.apply { isAccessible = true }
            for (provider in archive.providers.orEmpty().sortedByDescending { it.initOrder }) {
                if (!GuestComponentSettings.enabled(provider.name, provider.enabled)) continue
                val providerProcess = provider.processName ?: info.processName ?: payload.packageName
                if (!provider.multiprocess && providerProcess != Application.getProcessName()) continue
                provider.applicationInfo = info
                // installProvider registers the local transport in ActivityThread's cache.
                // Do not publish it to system_server: the guest is a virtual installation.
                install.invoke(thread, app, null, provider, false, true, true)
            }
        }
        startupStage("Application.onCreate") { instrumentation.callApplicationOnCreate(app) }
        android.util.Log.i("VirtualEngine", "event=guest_application_created process=${Application.getProcessName()}")
        val active = Environment(payload, archive, resources, classLoader, data, app, instrumentation)
        environment = active
        return launchActivity(host, active, guestIntent(host, classLoader)
            ?: Intent().setClassName(payload.packageName, className))
    }

    private fun guestIntent(host: Activity, loader: ClassLoader): Intent? {
        host.intent.setExtrasClassLoader(loader)
        return host.intent.getParcelableExtra(EXTRA_GUEST_INTENT, Intent::class.java)?.apply {
            setExtrasClassLoader(loader)
        }
    }

    private fun route(host: Activity, archive: PackageInfo, payload: GuestPayload, intent: Intent): Intent {
        val component = intent.component ?: return intent
        if (component.packageName != payload.packageName) return intent
        val info = archive.activities.orEmpty().firstOrNull { it.name == component.className }
            ?: throw EngineException(EngineErrorCode.UNSUPPORTED, "客人清单没有声明 Activity ${component.className}")
        check(GuestComponentSettings.enabled(info.name, info.enabled)) { "客人 Activity 已禁用：${info.name}" }
        val currentProcess = Application.getProcessName()
        if (info.processName != null && info.processName != currentProcess) {
            throw EngineException(EngineErrorCode.UNSUPPORTED, "跨客人进程的 Activity 跳转尚未实现")
        }
        return Intent(intent).apply {
            this.component = ComponentName(host.packageName, host.javaClass.name)
            setPackage(host.packageName)
            putExtra(EXTRA_GUEST_INTENT, Intent(intent))
            putExtra("dev.vhyng.virtualengine.extra.SLOT", payload.slotId)
            putExtra("dev.vhyng.virtualengine.extra.GENERATION",
                host.intent.getLongExtra("dev.vhyng.virtualengine.extra.GENERATION", -1L))
        }
    }

    private fun launchActivity(host: Activity, active: Environment, intent: Intent): Activity {
        val requested = requireNotNull(intent.component).className
        val declared = active.archive.activities.orEmpty().firstOrNull { it.name == requested }
            ?: throw EngineException(EngineErrorCode.UNSUPPORTED, "客人清单没有声明 Activity $requested")
        check(GuestComponentSettings.enabled(declared.name, declared.enabled)) { "客人 Activity 已禁用：${declared.name}" }
        val className = declared.targetActivity ?: requested
        val activityInfo = active.archive.activities.orEmpty().firstOrNull { it.name == className } ?: declared
        val themeId = activityInfo.theme.takeIf { it != 0 } ?: active.archive.applicationInfo?.theme ?: 0
        val themed: Context = if (themeId != 0) ContextThemeWrapper(active.context, themeId) else active.context
        val resources = active.resources
        val instrumentation = GuestInstrumentation(active.instrumentation, host) {
            route(host, active.archive, active.payload, it)
        }
        val guest = active.classLoader.loadClass(className).getDeclaredConstructor().newInstance() as Activity
        startupStage("Activity.attach") {
            attach(guest, themed, host, instrumentation, active.app, className, activityInfo, intent)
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
        // Framework perform methods also dispatch the post callbacks used by AndroidX.
        startActivity(guest)
        resume(guest)
        // After the guest has applied its theme/nav color: host is edge-to-edge (target 36),
        // so inset only the content bottom by the live navigationBars height (not a constant)
        // and paint that strip with the guest's navigation bar color — same as a normal install.
        fitNavigationBar(host, guest, decor)
        android.util.Log.i("VirtualEngine", "event=guest_activity_ready component=$className")
        return guest
    }

    private fun fitNavigationBar(host: Activity, guest: Activity, decor: android.view.View) {
        if (android.os.Build.VERSION.SDK_INT < 30) return
        val content = decor.findViewById(android.R.id.content) ?: decor
        // Resolve after guest onCreate/resume so theme/nav colors are real. Never leave the
        // inset strip on the default (white) stub chrome — that reads as a broken bottom bar.
        val navColor = guestNavigationBarColor(guest)
        content.setOnApplyWindowInsetsListener { view, insets ->
            val bottom = insets.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom
            if (view.paddingBottom != bottom) {
                view.setPadding(view.paddingLeft, view.paddingTop, view.paddingRight, bottom)
            }
            if (bottom > 0) view.setBackgroundColor(navColor)
            insets
        }
        decor.setBackgroundColor(navColor)
        host.window.navigationBarColor = navColor
        guest.window.navigationBarColor = navColor
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            host.window.isNavigationBarContrastEnforced = false
            guest.window.isNavigationBarContrastEnforced = false
        }
        clearLightSystemBars(host.window)
        clearLightSystemBars(guest.window)
        decor.post {
            clearLightSystemBars(host.window)
            clearLightSystemBars(guest.window)
        }
        content.requestApplyInsets()
    }

    private fun clearLightSystemBars(window: android.view.Window) {
        window.insetsController?.setSystemBarsAppearance(
            0,
            android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
        )
        @Suppress("DEPRECATION")
        val decor = window.decorView
        @Suppress("DEPRECATION")
        decor.systemUiVisibility = decor.systemUiVisibility and
            android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv() and
            android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
    }

    private fun guestNavigationBarColor(guest: Activity): Int {
        val fromWindow = guest.window.navigationBarColor
        if (!isBlankFill(fromWindow)) return fromWindow
        val background = guest.window.decorView.background
        if (background is android.graphics.drawable.ColorDrawable && !isBlankFill(background.color)) {
            return background.color
        }
        val content = guest.window.decorView.findViewById<android.view.View>(android.R.id.content)
        val contentBg = content?.background
        if (contentBg is android.graphics.drawable.ColorDrawable && !isBlankFill(contentBg.color)) {
            return contentBg.color
        }
        val typed = guest.theme.obtainStyledAttributes(intArrayOf(android.R.attr.windowBackground))
        try {
            val themeBg = typed.getDrawable(0)
            if (themeBg is android.graphics.drawable.ColorDrawable && !isBlankFill(themeBg.color)) {
                return themeBg.color
            }
            // windowBackground may be a drawable instead of a color. getColor resolves the
            // same resource as a ColorStateList and throws when it is not one; "not a color"
            // is a normal answer here, not a guest startup failure.
            val themeColor = try {
                typed.getColor(0, 0)
            } catch (error: android.content.res.Resources.NotFoundException) {
                0
            }
            if (!isBlankFill(themeColor)) return themeColor
        } finally {
            typed.recycle()
        }
        // Transparent/unknown: dark fill matches common immersive guests better than stub white.
        return android.graphics.Color.BLACK
    }

    private fun isBlankFill(color: Int): Boolean =
        color == 0 ||
            color == android.graphics.Color.TRANSPARENT ||
            color == android.graphics.Color.WHITE ||
            color == android.graphics.Color.parseColor("#FFFFFF") ||
            android.graphics.Color.alpha(color) == 0


    fun resume(guest: Activity) = startupStage("Activity.onResume") {
        Activity::class.java.getDeclaredMethod(
            "performResume", Boolean::class.javaPrimitiveType, String::class.java,
        ).apply { isAccessible = true }.invoke(guest, false, "guest-resume")
        Unit
    }

    fun startActivity(guest: Activity) = startupStage("Activity.onStart") {
        Activity::class.java.getDeclaredMethod("performStart", String::class.java)
            .apply { isAccessible = true }.invoke(guest, "guest-start")
        Unit
    }

    fun pause(guest: Activity) = startupStage("Activity.onPause") {
        Activity::class.java.getDeclaredMethod("performPause")
            .apply { isAccessible = true }.invoke(guest)
        Unit
    }

    fun stop(guest: Activity) = startupStage("Activity.onStop") {
        try {
            Activity::class.java.getDeclaredMethod("performStop", Boolean::class.javaPrimitiveType, String::class.java)
                .apply { isAccessible = true }.invoke(guest, false, "guest-stop")
        } finally {
            FilePreferences.awaitPendingWrites()
        }
        Unit
    }

    fun destroy(guest: Activity) = startupStage("Activity.onDestroy") {
        try {
            Activity::class.java.getDeclaredMethod("performDestroy")
                .apply { isAccessible = true }.invoke(guest)
        } finally {
            FilePreferences.awaitPendingWrites()
        }
        Unit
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
        intent: Intent,
    ) {
        val thread = Class.forName("android.app.ActivityThread")
            .getDeclaredMethod("currentActivityThread")
            .invoke(null)
        val token = host.field<Any>("mToken")
        val assist = host.optionalField("mAssistToken")
        val shareable = host.optionalField("mShareableActivityToken")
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
        return GuestResources(assets, host.resources.displayMetrics, host.resources.configuration)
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

