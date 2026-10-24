package dev.vhyng.virtualengine.runtime

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy

/**
 * The guest runs as the host UID and cannot read process-exit history.
 * The system throws, and the guest's own proxy turns that into an undeclared
 * exception that kills the process. Report an empty history instead.
 */
internal object GuestActivityServices {
    fun install() {
        val singleton = Class.forName("android.app.ActivityManager")
            .getDeclaredField("IActivityManagerSingleton")
            .apply { isAccessible = true }
            .get(null)
        val instance = Class.forName("android.util.Singleton")
            .getDeclaredField("mInstance")
            .apply { isAccessible = true }
        val get = Class.forName("android.util.Singleton")
            .getDeclaredMethod("get")
            .apply { isAccessible = true }
        val real = get.invoke(singleton) ?: return
        if (Proxy.isProxyClass(real.javaClass) &&
            Proxy.getInvocationHandler(real) is ExitHistory
        ) {
            return
        }
        val type = Class.forName("android.app.IActivityManager")
        val proxy = Proxy.newProxyInstance(type.classLoader, arrayOf(type), ExitHistory(real))
        instance.set(singleton, proxy)
    }

    private class ExitHistory(private val real: Any) : java.lang.reflect.InvocationHandler {
        override fun invoke(proxy: Any, method: java.lang.reflect.Method, raw: Array<out Any>?): Any? {
            val args = raw ?: emptyArray()
            if (method.name == "getHistoricalProcessExitReasons") {
                return try {
                    method.invoke(real, *args)
                } catch (error: InvocationTargetException) {
                    if (error.targetException is SecurityException) null else throw error.targetException
                }
            }
            return try {
                method.invoke(real, *args)
            } catch (error: InvocationTargetException) {
                throw error.targetException
            }
        }
    }
}
