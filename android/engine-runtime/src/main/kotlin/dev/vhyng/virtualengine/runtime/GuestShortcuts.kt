package dev.vhyng.virtualengine.runtime

import android.content.Context
import android.content.pm.ShortcutManager
import java.lang.reflect.Proxy
import org.lsposed.hiddenapibypass.HiddenApiBypass

/** A virtual install has no shortcuts registered with Android's launcher. */
internal object GuestShortcuts {
    private const val SERVICE = "android.content.pm.IShortcutService"
    private const val OPERATION = "shortcuts"

    fun create(context: Context): ShortcutManager {
        val manager = try {
            HiddenApiBypass.addHiddenApiExemptions(
                "Landroid/content/pm/ShortcutManager;",
                "Landroid/content/pm/IShortcutService;",
                "Landroid/content/pm/ParceledListSlice;",
            )
            val serviceType = Class.forName(SERVICE)
            val emptySlice = Class.forName("android.content.pm.ParceledListSlice")
                .getConstructor(List::class.java)
            val service = Proxy.newProxyInstance(serviceType.classLoader, arrayOf(serviceType)) { proxy, method, args ->
                when (method.name) {
                    "equals" -> proxy === args?.firstOrNull()
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "GuestShortcuts"
                    "getShortcuts" -> emptySlice.newInstance(emptyList<Any>())
                    // Removing items from an empty namespace has no effect.
                    "removeDynamicShortcuts", "removeAllDynamicShortcuts",
                    "removeLongLivedShortcuts" -> null
                    "isRequestPinItemSupported", "requestPinShortcut",
                    "addDynamicShortcuts", "setDynamicShortcuts", "updateShortcuts" -> false
                    "getMaxShortcutCountPerActivity", "getRemainingCallCount" -> 0
                    else -> GuestBridgeLog.unsupported(
                        OPERATION, "客人快捷方式未注册到系统桌面，当前操作不受支持：${method.name}",
                    )
                }
            }
            ShortcutManager::class.java.getDeclaredConstructor(Context::class.java, serviceType)
                .apply { isAccessible = true }
                .newInstance(context, service)
        } catch (error: ReflectiveOperationException) {
            GuestBridgeLog.unsupported(OPERATION, "当前系统不支持客人快捷方式查询")
        }
        return manager
    }
}
