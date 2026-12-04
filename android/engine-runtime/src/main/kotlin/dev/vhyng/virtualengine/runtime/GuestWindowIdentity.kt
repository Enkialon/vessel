package dev.vhyng.virtualengine.runtime

import android.view.WindowManager
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * Windows in a guest process belong to the host UID. System checks reject a guest package name
 * on those windows, so the session call reports the host package instead.
 */
internal object GuestWindowIdentity {
    private var installed = false

    @Synchronized
    fun install(hostPackage: String) {
        if (installed || hostPackage.isBlank()) return
        HiddenApiBypass.addHiddenApiExemptions(
            "Landroid/view/WindowManagerGlobal;",
            "Landroid/view/IWindowSession;",
        )
        val global = Class.forName("android.view.WindowManagerGlobal")
        val sessionField = global.getDeclaredField("sWindowSession").apply { isAccessible = true }
        val current = global.getDeclaredMethod("getWindowSession").apply { isAccessible = true }.invoke(null)
        val type = Class.forName("android.view.IWindowSession")
        val session = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { proxy, method, raw ->
            val args = raw ?: emptyArray()
            when (method.name) {
                "equals" -> proxy === args.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "GuestWindowIdentity"
                else -> {
                    if (method.name.startsWith("add")) {
                        val toastWindow = args.filterIsInstance<WindowManager.LayoutParams>().firstOrNull {
                            it.type == WindowManager.LayoutParams.TYPE_TOAST ||
                                it.title.toString().contains("toast", ignoreCase = true)
                        }
                        if (toastWindow != null) {
                            android.util.Log.i("VirtualEngine", "event=guest_window_trace", Throwable())
                        }
                    }
                    args.filterIsInstance<WindowManager.LayoutParams>().forEach { it.packageName = hostPackage }
                    forward { method.invoke(current, *args) }
                }
            }
        }
        synchronized(global) { sessionField.set(null, session) }
        installed = true
    }

    private inline fun <T> forward(action: () -> T): T = try {
        action()
    } catch (error: InvocationTargetException) {
        throw error.targetException
    }
}
