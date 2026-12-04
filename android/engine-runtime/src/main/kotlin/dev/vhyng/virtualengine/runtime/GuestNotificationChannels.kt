package dev.vhyng.virtualengine.runtime

import android.app.NotificationChannel
import android.app.NotificationChannelGroup
import android.app.NotificationManager
import android.os.Parcel
import android.os.Parcelable
import dev.vhyng.virtualengine.api.EngineErrorCode
import dev.vhyng.virtualengine.api.EngineException
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.security.MessageDigest
import org.lsposed.hiddenapibypass.HiddenApiBypass

/** Channel metadata is stored under the real host identity, with a namespace per guest data dir.
 * Posting guest notifications still requires a bridge for resources and PendingIntents.
 */
internal object GuestNotificationChannels {
    fun install(hostPackage: String, guestPackage: String, dataDir: String) {
        HiddenApiBypass.addHiddenApiExemptions(
            "Landroid/app/NotificationManager;",
            "Landroid/app/INotificationManager;",
            "Landroid/app/NotificationChannel;",
            "Landroid/app/NotificationChannelGroup;",
            "Landroid/content/pm/ParceledListSlice;",
            "Landroid/content/pm/BaseParceledListSlice;",
        )
        val field = NotificationManager::class.java.getDeclaredField("sService").apply { isAccessible = true }
        val service = NotificationManager::class.java.getDeclaredMethod("getService")
            .apply { isAccessible = true }.invoke(null)
        if (Proxy.isProxyClass(service.javaClass) && Proxy.getInvocationHandler(service) is Channels) return
        val type = Class.forName("android.app.INotificationManager")
        field.set(null, Proxy.newProxyInstance(type.classLoader, arrayOf(type),
            Channels(service, hostPackage, guestPackage, NotificationChannelNamespace(dataDir))))
    }

    private class Channels(
        private val real: Any,
        private val host: String,
        private val guest: String,
        private val namespace: NotificationChannelNamespace,
    ) : java.lang.reflect.InvocationHandler {
        override fun invoke(proxy: Any, method: Method, raw: Array<out Any>?): Any? =
            GuestBridgeLog.observe("notification.${method.name}") { dispatch(method, raw) }

        private fun dispatch(method: Method, raw: Array<out Any>?): Any? {
            val args = Array<Any?>(raw?.size ?: 0) { raw!![it] }
            // Only package positions from the platform interface count as identity. Channel IDs,
            // group IDs and attribution tags may themselves happen to equal a package name.
            val packageIndexes = when (method.name) {
                "getNotificationChannels" -> intArrayOf(0, 1)
                "getNotificationChannel", "getConversationNotificationChannel" -> intArrayOf(0, 2)
                "enqueueNotificationWithTag", "cancelNotificationWithTag" -> intArrayOf(0, 1)
                else -> intArrayOf(0)
            }
            if (packageIndexes.none { args.getOrNull(it) == guest }) return forward(method, args)
            when (method.name) {
                "areNotificationsEnabled", "getPackageImportance", "isPackagePaused",
                "areBubblesAllowed", "getBubblePreferenceForPackage" -> {
                    args[0] = host
                    return forward(method, args)
                }
                "createNotificationChannels", "createNotificationChannelGroups" -> {
                    args[0] = host
                    args[1] = slice(list(args[1]).map { outbound(it) })
                    return forward(method, args)
                }
                "deleteNotificationChannel", "deleteNotificationChannelGroup" -> {
                    args[0] = host
                    args[1] = namespace.encode(args[1] as String)
                    return forward(method, args)
                }
                "getNotificationChannel", "getConversationNotificationChannel" -> {
                    // Explicit queries for another package retain the platform's access checks.
                    if (args[2] != guest) return forward(method, args)
                    args[0] = host
                    args[2] = host
                    args[3] = namespace.encode(args[3] as String)
                    return (forward(method, args) as? NotificationChannel)?.let { inbound(it) }
                }
                "getNotificationChannels" -> {
                    if (args[1] != guest) return forward(method, args)
                    args[0] = host
                    args[1] = host
                    return slice(list(forward(method, args)).mapNotNull { inbound(it) })
                }
                "getNotificationChannelGroup" -> {
                    args[0] = host
                    args[1] = namespace.encode(args[1] as String)
                    return forward(method, args)?.let { inbound(it) }
                }
                "getNotificationChannelGroups", "getNotificationChannelGroupsWithoutChannels" -> {
                    args[0] = host
                    return slice(list(forward(method, args)).mapNotNull { inbound(it) })
                }
                "cancelNotificationWithTag", "cancelAllNotifications" -> {
                    // Posting is not bridged, so no guest notification exists under the
                    // host identity. Cancelling nothing is a successful no-op; apps call
                    // cancel() from Activity callbacks, and throwing here aborts onStart.
                    return GuestBridgeLog.fallback(
                        "notification.${method.name}", "guest_notifications_not_posted", null,
                    )
                }
                "enqueueNotificationWithTag", "getAppActiveNotifications" -> throw EngineException(
                    EngineErrorCode.UNSUPPORTED, "客人通知发布、资源和 PendingIntent 桥接尚未实现",
                )
                else -> return forward(method, args)
            }
        }

        private fun outbound(value: Any): Any = when (value) {
            is NotificationChannel -> copy(value, NotificationChannel.CREATOR).apply {
                setField("mId", namespace.encode(id))
                group?.let { setGroup(namespace.encode(it)) }
                parentChannelId?.let { setField("mParentId", namespace.encode(it)) }
            }
            is NotificationChannelGroup -> copy(value, NotificationChannelGroup.CREATOR).apply {
                setField("mId", namespace.encode(id))
            }
            else -> throw EngineException(EngineErrorCode.UNSUPPORTED, "未知通知渠道元数据类型")
        }

        private fun inbound(value: Any): Any? = when (value) {
            is NotificationChannel -> namespace.decode(value.id)?.let { id ->
                copy(value, NotificationChannel.CREATOR).apply {
                    setField("mId", id)
                    setGroup(group?.let(namespace::decode))
                    parentChannelId?.let { parent ->
                        setField("mParentId", namespace.decode(parent))
                    }
                }
            }
            is NotificationChannelGroup -> namespace.decode(value.id)?.let { id ->
                copy(value, NotificationChannelGroup.CREATOR).apply {
                    setField("mId", id)
                    setField("mChannels", channels.mapNotNull { inbound(it) })
                }
            }
            else -> null
        }

        private fun forward(method: Method, args: Array<Any?>): Any? = try {
            method.invoke(real, *args)
        } catch (error: InvocationTargetException) {
            throw error.targetException
        }

        private fun list(value: Any?): List<Any> {
            requireNotNull(value)
            @Suppress("UNCHECKED_CAST")
            return value.javaClass.getMethod("getList").invoke(value) as List<Any>
        }

        private fun slice(values: List<Any>): Any =
            Class.forName("android.content.pm.ParceledListSlice")
                .getConstructor(List::class.java).newInstance(values)

        private fun Any.setField(name: String, value: Any?) {
            javaClass.getDeclaredField(name).apply { isAccessible = true }.set(this, value)
        }

        private fun <T : Parcelable> copy(value: T, creator: Parcelable.Creator<T>): T {
            val parcel = Parcel.obtain()
            return try {
                value.writeToParcel(parcel, 0)
                parcel.setDataPosition(0)
                creator.createFromParcel(parcel)
            } finally {
                parcel.recycle()
            }
        }
    }
}

internal class NotificationChannelNamespace(dataDir: String) {
    private val prefix = "ve:" + MessageDigest.getInstance("SHA-256")
        .digest(dataDir.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) } + ":"

    fun encode(id: String): String {
        // NotificationChannel truncates IDs at 1000 characters. Never silently alias two IDs.
        require(prefix.length + id.length <= 1000) { "通知渠道 ID 过长" }
        return prefix + id
    }

    fun decode(id: String): String? = id.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)
}
