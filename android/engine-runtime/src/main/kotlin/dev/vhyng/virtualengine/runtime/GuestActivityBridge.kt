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
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.view.ContextThemeWrapper
import android.view.View
import dev.vhyng.virtualengine.api.EngineErrorCode
import dev.vhyng.virtualengine.api.EngineException
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.util.IdentityHashMap

/**
 * Hosts an ordinary Activity inside a manifest-declared stub.
 * The system still owns the stub. The guest class runs on that stub's token.
 *
 * Startup is split into stages:
 * `prepare` validates the APK boundary, the entry component and every required
 * Android 16 framework member without mutating process state; `initialize` builds the
 * in-process guest runtime; `mount` creates one Activity instance and only returns it
 * once it is attached, created, started and resumed.
 *
 * A failure in `initialize` leaves ActivityThread/LoadedApk partially changed. That is
 * not recoverable, so [processUnusable] reports it and the caller ends the guest process
 * through the session death flow. A failure in `mount` releases the half-created
 * Activity and keeps the environment, which is still valid.
 */
object GuestActivityBridge {
    const val EXTRA_GUEST_INTENT = "dev.vhyng.virtualengine.extra.GUEST_INTENT"
    private const val EXTRA_GENERATION = "dev.vhyng.virtualengine.extra.GENERATION"
    private const val TAG = "VirtualEngine"

    private class Prepared(
        val apk: File,
        val archive: PackageInfo,
        val className: String,
        val activityInfo: ActivityInfo,
    )

    private data class Environment(
        val payload: GuestPayload,
        val archive: PackageInfo,
        val resources: Resources,
        val classLoader: ClassLoader,
        val context: GuestContext,
        val app: Application,
        val instrumentation: Instrumentation,
        val launcherClass: String,
    )

    private var environment: Environment? = null
    private var environmentFailure: Throwable? = null
    private var startupSlot = -1
    private var startupGeneration = -1L
    private val mountedComponents = IdentityHashMap<Activity, ComponentName>()

    private data class ResumedActivity(val activity: Activity, val component: ComponentName)

    @Volatile
    private var resumedActivity: ResumedActivity? = null

    /** True after a failed initialization: this process can never host a guest again. */
    fun processUnusable(): Boolean = environmentFailure != null

    fun activityResult(guest: Activity, requestCode: Int, resultCode: Int, data: Intent?) {
        data?.setExtrasClassLoader(guest.classLoader)
        FrameworkAccess.install()
        FrameworkAccess.dispatchActivityResult(guest, null, requestCode, resultCode, data, "guest-result")
    }

    fun newIntent(guest: Activity, outerIntent: Intent) {
        val active = environment ?: return
        val intent = guestIntent(outerIntent, active.classLoader) ?: return
        if (intent.component != mountedComponents[guest]) {
            android.util.Log.w(TAG, stageLog(
                "activity_new_intent", "different_guest_component", "error",
                "code" to EngineErrorCode.UNSUPPORTED.name,
            ))
            return
        }
        startupStage("activity_new_intent") {
            active.instrumentation.callActivityOnNewIntent(guest, intent)
        }
    }

    fun start(host: Activity, payload: GuestPayload, savedState: Bundle? = null): Activity {
        startupSlot = payload.slotId
        startupGeneration = host.intent.getLongExtra(EXTRA_GENERATION, -1L)
        environment?.let { active ->
            if (active.payload.apkPath != payload.apkPath || active.payload.dataDir != payload.dataDir) {
                throw EngineException(
                    EngineErrorCode.CONFLICT,
                    "这个客人进程已经初始化了另一个客人，不能复用",
                )
            }
            return startupStage("mount") {
                mount(host, active, initialIntent(host, active, payload), savedState)
            }
        }
        environmentFailure?.let {
            throw EngineException(EngineErrorCode.UNSUPPORTED, "客人进程环境初始化失败，需要重新启动进程", it)
        }
        val prepared = startupStage("prepare") { prepare(host, payload) }
        val active = try {
            startupStage("initialize") { initialize(host, payload, prepared) }
        } catch (error: Throwable) {
            // Process-level framework state may already be changed and cannot be undone.
            environmentFailure = error
            throw error
        }
        environment = active
        return startupStage("mount") {
            mount(host, active, initialIntent(host, active, payload), savedState)
        }
    }

    private fun prepare(host: Activity, payload: GuestPayload): Prepared {
        // Resolve every framework member before touching ActivityThread.
        FrameworkAccess.verify()
        val apk = catalogApk(host, payload.apkPath)
        val archive = ArchiveComponents.load(apk, host.packageManager)
        archive.applicationInfo?.apply {
            sourceDir = apk.path
            publicSourceDir = apk.path
        }
        // Guest component overrides are part of the entry decision, so load them here
        // before selecting the launcher. Nothing in ActivityThread is touched yet.
        startupStage("component_settings") {
            GuestComponentSettings.install(archive, File(payload.dataDir))
        }
        val className = startupStage("entry_component") {
            ArchiveComponents.launcherClass(
                apk, archive, payload.activityClass, GuestComponentSettings::enabled,
            )
        }
        val activityInfo = archive.activities?.firstOrNull { it.name == className }
            ?: throw EngineException(EngineErrorCode.UNSUPPORTED, "清单里没有 $className")
        if (!GuestComponentSettings.enabled(activityInfo.name, activityInfo.enabled)) {
            throw EngineException(EngineErrorCode.UNSUPPORTED, "客人入口 Activity 已禁用：$className")
        }
        return Prepared(apk, archive, className, activityInfo)
    }

    private fun initialize(host: Activity, payload: GuestPayload, prepared: Prepared): Environment {
        val apk = prepared.apk
        val archive = prepared.archive
        startupStage("window_identity") { GuestWindowIdentity.install(host.packageName) }
        startupStage("activity_services") { GuestActivityServices.install() }
        startupStage("notification_channels") {
            GuestNotificationChannels.install(host.packageName, payload.packageName, payload.dataDir)
        }
        // Bind Chromium while ActivityThread still names the host Application.
        startupStage("webview") { GuestWebView.prepare(host, payload.dataDir) }
        val resources = startupStage("resources") { resourcesFor(apk, host) }
        val classLoader = startupStage("class_loader") { GuestDex.open(apk, nativeLibraryPath(payload)) }
        startupStage("content_observers") {
            GuestContentObservers.install(archive.providers.orEmpty().flatMap {
                it.authority.orEmpty().split(';').filter(String::isNotBlank)
            }.toSet())
        }
        val className = prepared.className
        val activityInfo = prepared.activityInfo
        val thread = startupStage("activity_thread") { FrameworkAccess.currentActivityThread() }
        val info = requireNotNull(archive.applicationInfo).apply {
            dataDir = payload.dataDir
            // ContextImpl uses this path for the default credential-protected context.
            FrameworkAccess.setField(this, "credentialProtectedDataDir", payload.dataDir)
            deviceProtectedDataDir = payload.dataDir
            nativeLibraryDir = nativeLibraryPath(payload)
            uid = Process.myUid()
            flags = flags and android.content.pm.ApplicationInfo.FLAG_INSTALLED.inv()
        }
        startupStage("target_sdk") { GuestCompatibility.install(info.targetSdkVersion) }
        val loaded = startupStage("loaded_apk") {
            val hostLoaded = FrameworkAccess.field<Any>(host.application, "mLoadedApk")
            val compatibility = hostLoaded.javaClass.getDeclaredMethod("getCompatibilityInfo")
                .invoke(hostLoaded)
            FrameworkAccess.getPackageInfoNoCheck(thread, info, compatibility).also {
                FrameworkAccess.setField(it, "mResources", resources)
                FrameworkAccess.setField(it, "mClassLoader", classLoader)
            }
        }
        val appContext = startupStage("app_context") {
            FrameworkAccess.createAppContext(thread, loaded).let {
                // Local package resources belong to the guest; calls into system services
                // must retain the real package and attribution of this host UID.
                FrameworkAccess.setField(it, "mBasePackageName", host.packageName)
                FrameworkAccess.setField(it, "mOpPackageName", host.opPackageName)
                FrameworkAccess.setField(it, "mAttributionSource", host.attributionSource)
                val resolver = (it as Context).contentResolver
                FrameworkAccess.setField(resolver, "mPackageName", host.opPackageName)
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
        val processName = activityInfo.processName ?: info.processName ?: payload.packageName
        startupStage("pending_intent_bridge") {
            GuestPendingIntentBridge.install(data, archive, host.packageName, processName)
        }
        val instrumentation = FrameworkAccess.field<Instrumentation>(host, "mInstrumentation")
        data.activityIntentRouter = { route(host, archive, payload, it) }
        // Application.getProcessName() reads this binding, not the Linux process name.
        // Expose the manifest process to guest code before its Application is created.
        // The actual OS process, UID and system-service attribution remain the host's.
        startupStage("process_name") {
            val binding = FrameworkAccess.field<Any>(thread, "mBoundApplication")
            FrameworkAccess.setField(binding, "processName", processName)
            FrameworkAccess.setArgV0(processName)
            FrameworkAccess.setField(binding, "appInfo", info)
            FrameworkAccess.setField(binding, "info", loaded)
        }
        startupStage("guest_services") { GuestServices.install(archive, processName) }
        val appClass = archive.applicationInfo?.className ?: Application::class.java.name
        val app = startupStage("application_create") {
            classLoader.loadClass(qualify(payload.packageName, appClass))
                .asSubclass(Application::class.java).getDeclaredConstructor().newInstance()
        }
        // attachBaseContext may query applicationContext or create configuration contexts.
        // Publish the Application before invoking that callback, as ContextImpl does.
        data.guestApplication = app
        FrameworkAccess.setField(loaded, "mApplication", app)
        FrameworkAccess.setField(app, "mLoadedApk", loaded)
        // This process slot belongs to one guest; framework currentApplication lookups
        // must see the same Application as the guest context, while its UID stays real.
        FrameworkAccess.setField(thread, "mInitialApplication", app)
        startupStage("application_attach") { FrameworkAccess.applicationAttach(app, data) }
        startupStage("providers") {
            for (provider in archive.providers.orEmpty().sortedByDescending { it.initOrder }) {
                if (!GuestComponentSettings.enabled(provider.name, provider.enabled)) continue
                provider.applicationInfo = info
                // A guest slot emulates one process. Providers declared for another guest
                // process (:downloader, :pushservice, ...) have no process to start in,
                // and a virtual authority is unknown to system_server. Install them in
                // this process so ContentResolver lookups resolve locally.
                // installProvider registers the local transport in ActivityThread's cache.
                // Do not publish it to system_server: the guest is a virtual installation.
                GuestBridgeLog.observe("provider.install") {
                    FrameworkAccess.installProvider(thread, app, provider)
                }
            }
        }
        startupStage("application_create_callback") { instrumentation.callApplicationOnCreate(app) }
        android.util.Log.i(TAG, stageLog("initialize", "application_created", "ok"))
        return Environment(
            payload, archive, resources, classLoader, data, app, instrumentation, className,
        )
    }

    private fun initialIntent(host: Activity, active: Environment, payload: GuestPayload): Intent =
        guestIntent(host.intent, active.classLoader)
            ?: Intent().setClassName(payload.packageName, active.launcherClass)

    private fun guestIntent(outerIntent: Intent, loader: ClassLoader): Intent? {
        outerIntent.setExtrasClassLoader(loader)
        return outerIntent.getParcelableExtra(EXTRA_GUEST_INTENT, Intent::class.java)?.apply {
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
            // The slot owns one task. Guest document flags must not create another
            // task backed by the same manifest stub and session.
            flags = flags and (Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK).inv()
            // Android sees the same manifest stub for every Activity in the slot.
            // Its SINGLE_TOP check is valid only if the logical guest target also matches.
            if (flags and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0 && resumedActivity?.component != component) {
                flags = flags and Intent.FLAG_ACTIVITY_SINGLE_TOP.inv()
                android.util.Log.i(TAG, stageLog("activity_route", "different_guest_single_top", "ok"))
            }
            this.component = ComponentName(host.packageName, host.javaClass.name)
            setPackage(host.packageName)
            putExtra(EXTRA_GUEST_INTENT, Intent(intent))
            putExtra("dev.vhyng.virtualengine.extra.SLOT", payload.slotId)
            putExtra(EXTRA_GENERATION, host.intent.getLongExtra(EXTRA_GENERATION, -1L))
        }
    }

    private fun mount(
        host: Activity,
        active: Environment,
        intent: Intent,
        savedState: Bundle?,
    ): Activity {
        val component = requireNotNull(intent.component) { "客人启动 Intent 没有组件" }
        val requested = component.className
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
        val guest = startupStage("activity_create") {
            active.classLoader.loadClass(className).getDeclaredConstructor().newInstance() as Activity
        }
        mountedComponents[guest] = component
        try {
            startupStage("activity_attach") {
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
            startupStage("activity_create_callback") {
                instrumentation.callActivityOnCreate(guest, savedState)
            }
            val decor = guest.window.decorView
            decor.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            if (decor.parent == null) {
                host.setContentView(decor)
            }
            // Framework perform methods also dispatch the post callbacks used by AndroidX.
            startActivity(guest)
            // performRestoreInstanceState runs between onStart and onResume in the framework.
            savedState?.let { restoreInstanceState(guest, it) }
            resume(guest)
            // After the guest has applied its theme/nav color: host is edge-to-edge (target 36),
            // so inset only the content bottom by the live navigationBars height (not a constant)
            // and paint that strip with the guest's navigation bar color — same as a normal install.
            startupStage("navigation_bar") { fitNavigationBar(host, guest, decor) }
            GuestWindowFocus.install(guest.window, decor)
        } catch (error: Throwable) {
            // The instance never became a live mount. Destroy what was attached so the
            // environment stays usable for the next Activity.
            runCatching { FrameworkAccess.performDestroy(guest) }
            forgetActivity(guest)
            throw error
        }
        android.util.Log.i(TAG, stageLog("mount", "activity_ready", "ok", "component" to className))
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

    fun resume(guest: Activity) = startupStage("activity_resume") {
        resumedActivity = mountedComponents[guest]?.let { ResumedActivity(guest, it) }
        try {
            FrameworkAccess.performResume(guest, false, "guest-resume")
        } catch (error: Throwable) {
            clearResumedActivity(guest)
            throw error
        }
        Unit
    }

    fun startActivity(guest: Activity) = startupStage("activity_start") {
        FrameworkAccess.performStart(guest, "guest-start")
        Unit
    }

    fun pause(guest: Activity) = startupStage("activity_pause") {
        clearResumedActivity(guest)
        FrameworkAccess.performPause(guest)
        Unit
    }

    fun stop(guest: Activity) = startupStage("activity_stop") {
        try {
            FrameworkAccess.performStop(guest, false, "guest-stop")
        } finally {
            FilePreferences.awaitPendingWrites()
        }
        Unit
    }

    fun destroy(guest: Activity) = startupStage("activity_destroy") {
        try {
            FrameworkAccess.performDestroy(guest)
        } finally {
            forgetActivity(guest)
            FilePreferences.awaitPendingWrites()
        }
        Unit
    }

    private fun clearResumedActivity(guest: Activity) {
        if (resumedActivity?.activity === guest) resumedActivity = null
    }

    private fun forgetActivity(guest: Activity) {
        clearResumedActivity(guest)
        mountedComponents.remove(guest)
    }

    /** Saves the guest instance state so a configuration-change handover can restore it. */
    fun saveInstanceState(guest: Activity, outState: Bundle) {
        outState.setClassLoader(guest.classLoader)
        FrameworkAccess.performSaveInstanceState(guest, outState)
    }

    fun restoreInstanceState(guest: Activity, state: Bundle) {
        state.setClassLoader(guest.classLoader)
        FrameworkAccess.performRestoreInstanceState(guest, state)
    }

    /**
     * Runs one startup stage. The original exception is kept as the cause, and a
     * framework signature outside the supported range is reported as `UNSUPPORTED`
     * together with the stage and the member.
     */
    private inline fun <T> startupStage(stage: String, action: () -> T): T = try {
        val value = action()
        android.util.Log.i(TAG, stageLog(stage, stage, "ok"))
        value
    } catch (error: Throwable) {
        val cause = unwrap(error)
        val failure = when (cause) {
            is EngineException -> EngineException(
                cause.code,
                "阶段 $stage：${cause.message.orEmpty().removePrefix("[${cause.code}] ")}",
                cause,
            )
            is FrameworkUnavailable -> EngineException(
                EngineErrorCode.UNSUPPORTED,
                "阶段 $stage：${cause.member} 不在 Android 16 支持范围",
                cause,
            )
            else -> EngineException(
                EngineErrorCode.INTERNAL,
                "阶段 $stage：${cause.javaClass.simpleName}: ${cause.message}",
                cause,
            )
        }
        android.util.Log.e(TAG, stageLog(stage, stage, "error", "code" to failure.code.name), cause)
        throw failure
    }

    private fun unwrap(error: Throwable): Throwable =
        if (error is InvocationTargetException) error.targetException else error

    private fun stageLog(
        stage: String,
        label: String,
        result: String,
        vararg extra: Pair<String, String>,
    ): String {
        val fields = buildList {
            add("event=guest_stage")
            add("stage=$stage")
            add("label=$label")
            add("slot=$startupSlot")
            add("generation=$startupGeneration")
            add("pid=${Process.myPid()}")
            add("result=$result")
            extra.forEach { (key, value) -> add("$key=${value.replace(Regex("[\\r\\n]"), " ")}") }
        }
        return fields.joinToString(" ")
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
        val thread = FrameworkAccess.currentActivityThread()
        val token = FrameworkAccess.field<IBinder>(host, "mToken")
        val assist = FrameworkAccess.fieldOrNull<IBinder>(host, "mAssistToken")
        val shareable = FrameworkAccess.fieldOrNull<IBinder>(host, "mShareableActivityToken")
        FrameworkAccess.attach(
            guest,
            FrameworkAccess.AttachArguments(
                context = context,
                thread = thread,
                instrumentation = instrumentation,
                token = token,
                ident = 0,
                application = app,
                intent = intent,
                info = info,
                title = runCatching { info.loadLabel(host.packageManager).toString() }
                    .getOrDefault(className),
                parent = null,
                id = null,
                lastNonConfigurationInstances = null,
                configuration = host.resources.configuration,
                referrer = host.packageName,
                voiceInteractor = null,
                window = null,
                activityConfigCallback = null,
                assistToken = assist,
                shareableActivityToken = shareable,
                initialCallerInfoAccessToken = null,
            ),
        )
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

    private fun qualify(packageName: String, raw: String): String = when {
        raw.startsWith(".") -> packageName + raw
        raw.contains('.') -> raw
        else -> "$packageName.$raw"
    }
}
