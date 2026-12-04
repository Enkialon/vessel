package dev.vhyng.virtualengine.runtime

import android.app.Application
import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageInfo
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import dev.vhyng.virtualengine.api.EngineErrorCode
import dev.vhyng.virtualengine.api.EngineException
import dev.vhyng.virtualengine.api.ErrorLog
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy

/**
 * Runs the current guest's own declared Services inside this guest process.
 *
 * The host manifest never declares those classes, so the system cannot start them.
 * The runtime owns the instances instead: one object per component, created and
 * attached to the guest Context, then driven by `onCreate`, `onStartCommand` and
 * `onDestroy` on the main thread. `Service.stopSelf()` is routed back here through the
 * `IActivityManager` proxy handed to `Service.attach`, so a guest Service can stop
 * itself with normal platform semantics.
 *
 * Started Services keep the guest process (and therefore the slot) alive; the host
 * session is told whenever the process becomes busy or idle.
 */
object GuestServices {
    private const val TAG = "VirtualEngine"

    private val lock = Any()
    private val main = Handler(Looper.getMainLooper())
    private val running = LinkedHashMap<String, Instance>()
    private var declared: List<GuestServiceResolver.Declared> = emptyList()
    private var guestPackage = ""
    private var currentProcess = ""
    private var installed = false
    private var nextStartId = 0
    private var notifiedRunning = false

    /** Notified when the process transitions between "has started components" and idle. */
    @Volatile
    var onComponentsChanged: ((Boolean) -> Unit)? = null

    private class Instance(
        val name: String,
        val service: Service,
        val token: IBinder,
    ) {
        var lastStartId: Int = 0
    }

    fun install(archive: PackageInfo, processName: String) {
        guestPackage = archive.packageName
        currentProcess = processName
        declared = archive.services.orEmpty().map {
            GuestServiceResolver.Declared(it.name, it.processName, it.enabled)
        }
        installed = true
    }

    fun hasRunning(): Boolean = synchronized(lock) { running.isNotEmpty() }

    fun start(context: GuestContext, intent: Intent): ComponentName = GuestBridgeLog.observe("service.start") {
        val name = resolveStart(intent)
        // Platform startService returns before onCreate/onStartCommand run. Keeping the
        // same order also prevents a Service callback from re-entering the registry.
        main.post {
            try {
                startOnMain(context, name, intent)
            } catch (error: SecurityException) {
                // The start request has already returned. Keep a platform denial local
                // to the failed Service instead of letting it escape the main looper.
                logError("start_denied", name, error)
                stopOnMain(name)
            }
        }
        ComponentName(context.packageName, name)
    }

    fun stop(context: GuestContext, intent: Intent): Boolean = GuestBridgeLog.observe("service.stop") {
        val name = resolveStop(intent) ?: return@observe false
        val wasRunning = synchronized(lock) { running.containsKey(name) }
        if (wasRunning) main.post { stopOnMain(name) }
        wasRunning
    }

    private fun resolveStart(intent: Intent): String {
        if (!installed) {
            throw EngineException(EngineErrorCode.UNSUPPORTED, "这个客人入口不支持 Service")
        }
        return when (val resolution = GuestServiceResolver.resolve(
            intent.component?.packageName,
            intent.component?.className,
            guestPackage,
            currentProcess,
            declared,
            GuestComponentSettings::enabled,
        )) {
            is GuestServiceResolver.Resolution.Allowed -> resolution.name
            GuestServiceResolver.Resolution.NotExplicit -> throw EngineException(
                EngineErrorCode.UNSUPPORTED, "客人隐式 Service 解析尚未实现，需要显式组件",
            )
            GuestServiceResolver.Resolution.ForeignPackage -> throw EngineException(
                EngineErrorCode.UNSUPPORTED, "只能启动当前客人清单声明的 Service",
            )
            GuestServiceResolver.Resolution.NotDeclared -> throw EngineException(
                EngineErrorCode.UNSUPPORTED, "客人清单没有声明 Service ${intent.component?.className}",
            )
            GuestServiceResolver.Resolution.Disabled -> throw EngineException(
                EngineErrorCode.UNSUPPORTED, "客人 Service 已禁用：${intent.component?.className}",
            )
            is GuestServiceResolver.Resolution.ForeignProcess -> throw EngineException(
                EngineErrorCode.UNSUPPORTED,
                "跨客人进程的 Service 尚未实现：${resolution.processName}",
            )
        }
    }

    private fun resolveStop(intent: Intent): String? {
        if (!installed) return null
        val component = intent.component ?: return null
        if (component.packageName != guestPackage) return null
        val service = declared.firstOrNull { it.name == component.className } ?: return null
        val process = service.processName ?: currentProcess
        return service.name.takeIf { process == currentProcess }
    }

    private fun startOnMain(context: GuestContext, name: String, intent: Intent) {
        synchronized(lock) { running[name] }?.let { existing ->
            val startId = ++nextStartId
            existing.lastStartId = startId
            val result = GuestBridgeLog.observe("service.onStartCommand") {
                existing.service.onStartCommand(intent, 0, startId)
            }
            log("start", name, startId, result)
            return
        }
        val instance = GuestBridgeLog.observe("service.create") { createOnMain(context, name) }
        val startId = ++nextStartId
        instance.lastStartId = startId
        // Register before onCreate so a recursive startService from the guest's
        // onCreate/onStartCommand reaches this instance instead of creating another.
        synchronized(lock) { running[name] = instance }
        notifyComponents()
        try {
            GuestBridgeLog.observe("service.onCreate") { invokeOnCreate(instance.service) }
            val result = GuestBridgeLog.observe("service.onStartCommand") {
                instance.service.onStartCommand(intent, 0, startId)
            }
            log("start", name, startId, result)
        } catch (error: Throwable) {
            synchronized(lock) { running.remove(name) }
            notifyComponents()
            runCatching { instance.service.onDestroy() }
                .onFailure { GuestBridgeLog.failure("service.destroy_after_failed_start", it) }
            throw error
        }
    }

    private fun stopOnMain(name: String): Boolean {
        val instance = synchronized(lock) { running[name] } ?: return false
        synchronized(lock) { running.remove(name) }
        runCatching { instance.service.onDestroy() }
            .onFailure {
                GuestBridgeLog.failure("service.destroy", it)
                logError("destroy", name, it)
            }
        notifyComponents()
        log("stop", name, instance.lastStartId, null)
        return true
    }

    private fun notifyComponents() {
        val now = synchronized(lock) { running.isNotEmpty() }
        if (now == notifiedRunning) return
        notifiedRunning = now
        onComponentsChanged?.invoke(now)
    }

    private fun createOnMain(context: GuestContext, name: String): Instance {
        FrameworkAccess.install()
        val application = context.applicationContext as? Application ?: throw EngineException(
            EngineErrorCode.UNSUPPORTED, "客人 Service 需要已初始化的 Application",
        )
        val service = context.classLoader.loadClass(name)
            .asSubclass(Service::class.java)
            .getDeclaredConstructor()
            .newInstance()
        val token = Binder()
        val thread = FrameworkAccess.currentActivityThread()
        val attach = Class.forName("android.app.Service").getDeclaredMethod(
            "attach",
            android.content.Context::class.java,
            Class.forName("android.app.ActivityThread"),
            String::class.java,
            IBinder::class.java,
            Application::class.java,
            Any::class.java,
        ).apply { isAccessible = true }
        try {
            attach.invoke(service, context, thread, name, token, application, activityManager())
        } catch (error: InvocationTargetException) {
            throw error.targetException
        }
        return Instance(name, service, token)
    }

    private fun invokeOnCreate(service: Service) {
        val onCreate = Service::class.java.getDeclaredMethod("onCreate").apply { isAccessible = true }
        try {
            onCreate.invoke(service)
        } catch (error: InvocationTargetException) {
            throw error.targetException
        }
    }

    /**
     * `Service.stopSelf()` and `stopSelfResult()` call `IActivityManager.stopServiceToken`.
     * Route that back to the in-process registry; anything else is not bridged.
     */
    private fun activityManager(): Any {
        val type = Class.forName("android.app.IActivityManager")
        return Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { proxy, method, raw ->
            when (method.name) {
                "stopServiceToken" -> {
                    val component = raw?.getOrNull(0) as? ComponentName
                    val startId = raw?.getOrNull(2) as? Int ?: -1
                    if (component == null) {
                        false
                    } else {
                        val name = component.className
                        val accepted = synchronized(lock) {
                            val instance = running[name]
                            instance != null && (startId < 0 || instance.lastStartId == startId)
                        }
                        // stopSelfResult() reports whether this start request stops the
                        // Service; onDestroy is delivered after the callback returns.
                        if (accepted) main.post { stopOnMain(name) }
                        accepted
                    }
                }
                "equals" -> proxy === raw?.getOrNull(0)
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "GuestServiceManager"
                else -> GuestBridgeLog.unsupported(
                    "service.${method.name}", "Service.${method.name} 还没有桥接",
                )
            }
        }
    }

    private fun log(action: String, name: String, startId: Int, result: Int?) {
        android.util.Log.i(
            TAG,
            "event=guest_service action=$action name=$name startId=$startId" +
                (result?.let { " result=$it" } ?: ""),
        )
    }

    private fun logError(action: String, name: String, error: Throwable) {
        ErrorLog.record(
            "guest_service_denied",
            mapOf("action" to action, "service" to name, "result" to "error"),
            error,
        )
        android.util.Log.e(
            TAG,
            "event=guest_service action=$action name=$name result=error " +
                "reason=${error.javaClass.simpleName}: ${error.message}",
            error,
        )
    }
}
