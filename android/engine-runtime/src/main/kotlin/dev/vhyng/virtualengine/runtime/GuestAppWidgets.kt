package dev.vhyng.virtualengine.runtime

import android.appwidget.AppWidgetManager
import android.content.Context
import android.os.Bundle
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * AppWidgetService enforces "provider package belongs to the calling UID". A virtual
 * guest is installed under the host UID, so every widget query for the guest package
 * throws SecurityException. The guest owns no real launcher widgets; answer queries
 * with empty results instead of forwarding the guest package to the system.
 *
 * The manager is returned per guest Context. Its backing service is proxied, so the
 * host's own AppWidgetManager and the system service singleton stay untouched.
 */
internal object GuestAppWidgets {
    private const val SERVICE = "com.android.internal.appwidget.IAppWidgetService"

    fun wrap(hostContext: Context, real: AppWidgetManager): AppWidgetManager? = runCatching {
        HiddenApiBypass.addHiddenApiExemptions(
            "Landroid/appwidget/AppWidgetManager;",
            "Lcom/android/internal/appwidget/",
        )
        val service = AppWidgetManager::class.java.getDeclaredField("mService")
            .apply { isAccessible = true }.get(real) ?: return null
        val type = Class.forName(SERVICE)
        val proxy = Proxy.newProxyInstance(type.classLoader, arrayOf(type), Bridge(service))
        val constructor = AppWidgetManager::class.java
            .getDeclaredConstructor(Context::class.java, type)
            .apply { isAccessible = true }
        constructor.newInstance(hostContext, proxy)
    }.getOrNull()

    private class Bridge(private val real: Any) : InvocationHandler {
        override fun invoke(proxy: Any, method: Method, raw: Array<out Any?>?): Any? {
            val args = Array<Any?>(raw?.size ?: 0) { raw!![it] }
            return when (method.name) {
                // Queries: a virtual install has no widgets bound.
                "getAppWidgetIds", "getAppWidgetIdsForHost" -> IntArray(0)
                "startListening" -> emptySlice()
                "getInstalledProvidersForProfile" -> emptySlice()
                "getAppWidgetViews", "getAppWidgetInfo", "getWidgetPreview",
                "createAppWidgetConfigIntentSender" -> null
                "getAppWidgetOptions" -> Bundle()
                // Mutations for a provider that has no bound widgets are no-ops.
                "updateAppWidgetIds", "partiallyUpdateAppWidgetIds", "updateAppWidgetOptions",
                "updateAppWidgetProvider", "updateAppWidgetProviderInfo",
                "notifyAppWidgetViewDataChanged", "notifyProviderInheritance",
                "setWidgetPreview", "removeWidgetPreview", "deleteAppWidgetId",
                "deleteHost", "deleteAllHosts", "stopListening", "noteAppWidgetTapped",
                "setBindAppWidgetPermission" -> null
                // Host-side features are not offered to a virtual install.
                "allocateAppWidgetId" -> AppWidgetManager.INVALID_APPWIDGET_ID
                "bindAppWidgetId", "requestPinAppWidget", "isRequestPinAppWidgetSupported",
                "hasBindAppWidgetPermission", "isBoundWidgetPackage" -> false
                else -> forward(method, args)
            }
        }

        private fun forward(method: Method, args: Array<Any?>): Any? = try {
            method.invoke(real, *args)
        } catch (error: InvocationTargetException) {
            throw error.targetException
        }

        private fun emptySlice(): Any =
            Class.forName("android.content.pm.ParceledListSlice")
                .getConstructor(List::class.java).newInstance(emptyList<Any>())
    }
}
