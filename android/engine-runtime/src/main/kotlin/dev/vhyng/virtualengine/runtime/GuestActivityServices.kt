package dev.vhyng.virtualengine.runtime

import android.content.Context
import android.os.Build
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * The guest runs as the host UID and cannot read process-exit history.
 * The system throws, and the guest's own proxy turns that into an undeclared
 * exception that kills the process. Report an empty history instead.
 *
 * registerReceiver* is also enforced against the host targetSdk. Guests compiled
 * for older SDKs often omit RECEIVER_EXPORTED / NOT_EXPORTED; without a default the
 * call fails and Chromium / SSO init can leave WebViewFactoryProvider null.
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
        override fun invoke(proxy: Any, method: Method, raw: Array<out Any>?): Any? {
            val args = patchReceiverFlags(method, Array<Any?>(raw?.size ?: 0) { raw!![it] })
            if (GuestPendingIntentBridge.rewrite(method, args)) return null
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

        private fun patchReceiverFlags(method: Method, args: Array<Any?>): Array<Any?> {
            if (Build.VERSION.SDK_INT < 33) return args
            if (!method.name.startsWith("registerReceiver")) return args
            var flagsIndex = -1
            for (i in method.parameterTypes.indices.reversed()) {
                if (method.parameterTypes[i] == Integer.TYPE) {
                    flagsIndex = i
                    break
                }
            }
            if (flagsIndex < 0 || flagsIndex >= args.size) return args
            val flags = args[flagsIndex] as? Int ?: return args
            val mask = Context.RECEIVER_EXPORTED or Context.RECEIVER_NOT_EXPORTED
            if (flags and mask != 0) return args
            args[flagsIndex] = flags or Context.RECEIVER_NOT_EXPORTED
            return args
        }
    }
}
