package dev.vhyng.virtualengine.runtime

import android.content.ContentResolver
import android.net.Uri
import android.os.IInterface
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import org.lsposed.hiddenapibypass.HiddenApiBypass

/** In-process change notifications for authorities declared by the current guest. */
internal object GuestContentObservers {
    private data class Registration(val uri: Uri, val descendants: Boolean, val observer: IInterface)
    private val registrations = mutableListOf<Registration>()
    private val authorities = mutableSetOf<String>()
    private var installed = false

    @Synchronized
    fun install(guestAuthorities: Set<String>) {
        if (guestAuthorities.isEmpty()) return
        HiddenApiBypass.addHiddenApiExemptions(
            "Landroid/content/ContentResolver;",
            "Landroid/content/IContentService;",
            "Landroid/database/IContentObserver;",
        )
        if (!installed) {
            val field = ContentResolver::class.java.getDeclaredField("sContentService").apply {
                isAccessible = true
            }
            val real = ContentResolver::class.java.getDeclaredMethod("getContentService")
                .apply { isAccessible = true }.invoke(null)
            val type = Class.forName("android.content.IContentService")
            val callback = Class.forName("android.database.IContentObserver").getMethod(
                "onChangeEtc", Boolean::class.javaPrimitiveType, Array<Uri>::class.java,
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            )
            field.set(null, Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { proxy, method, raw ->
                GuestBridgeLog.observe("provider.${method.name}") {
                    val args = raw ?: emptyArray()
                    when (method.name) {
                        "equals" -> proxy === args.firstOrNull()
                        "hashCode" -> System.identityHashCode(proxy)
                        "toString" -> "GuestContentObservers"
                        "registerContentObserver" -> {
                            val uri = args[0] as Uri
                            if (owns(uri)) {
                                synchronized(registrations) {
                                    registrations += Registration(uri, args[1] as Boolean, args[2] as IInterface)
                                }
                                null
                            } else forward { method.invoke(real, *args) }
                        }
                        "unregisterContentObserver" -> {
                            val binder = (args[0] as IInterface).asBinder()
                            synchronized(registrations) {
                                registrations.removeAll { it.observer.asBinder() == binder }
                            }
                            // An observer can also have registrations with the system.
                            forward { method.invoke(real, *args) }
                        }
                        "notifyChange" -> {
                            @Suppress("UNCHECKED_CAST")
                            val uris = args[0] as Array<Uri>
                            val (local, external) = uris.partition { owns(it) }
                            val origin = (args[1] as? IInterface)?.asBinder()
                            val wantsSelf = args[2] as Boolean
                            val flags = args[3] as Int
                            val user = args[4] as Int
                            val snapshot = synchronized(registrations) { registrations.toList() }
                            for (registration in snapshot) {
                                val self = registration.observer.asBinder() == origin
                                if (self && !wantsSelf) continue
                                val matches = local.filter { uri ->
                                    matches(registration.uri, uri, registration.descendants, flags)
                                }
                                if (matches.isNotEmpty()) {
                                    forward { callback.invoke(registration.observer, self, matches.toTypedArray(), flags, user) }
                                }
                            }
                            if (external.isEmpty()) null else {
                                val forwarded = args.copyOf()
                                forwarded[0] = external.toTypedArray()
                                forward { method.invoke(real, *forwarded) }
                            }
                        }
                        // A virtual install has no system sync adapters. The host does not hold
                        // WRITE_SYNC_SETTINGS, so forwarding these calls throws SecurityException
                        // on guest worker threads. Report the virtual state instead.
                        "setIsSyncable", "setIsSyncableAsUser",
                        "setSyncAutomatically", "setSyncAutomaticallyAsUser", "addPeriodicSync",
                        "removePeriodicSync", "requestSync", "cancelSync",
                        "setMasterSyncAutomatically", "setMasterSyncAutomaticallyAsUser",
                        "getSyncStatus", "getSyncStatusAsUser" -> syncFallback(method.name, null)
                        "getIsSyncable", "getIsSyncableAsUser" -> syncFallback(method.name, 0)
                        "getSyncAutomatically", "getSyncAutomaticallyAsUser",
                        "isSyncActive", "isSyncPending", "getMasterSyncAutomatically",
                        "getMasterSyncAutomaticallyAsUser" -> syncFallback(method.name, false)
                        "getPeriodicSyncs", "getPeriodicSyncsAsUser",
                        "getCurrentSyncs", "getCurrentSyncsAsUser" ->
                            syncFallback(method.name, emptyList<Any>())
                        else -> forward { method.invoke(real, *args) }
                    }
                }
            })
            installed = true
        }
        authorities += guestAuthorities
    }

    private fun <T> syncFallback(operation: String, value: T): T =
        GuestBridgeLog.fallback("provider.$operation", "guest_sync_adapter_unavailable", value)

    private fun owns(uri: Uri): Boolean = synchronized(this) { uri.authority in authorities }

    private fun matches(watched: Uri, changed: Uri, descendants: Boolean, flags: Int): Boolean {
        if (watched.authority != changed.authority) return false
        val watch = watched.pathSegments
        val change = changed.pathSegments
        // A change to an ancestor also invalidates a more specific watched URI.
        if (change.size <= watch.size && watch.take(change.size) == change) return true
        return descendants && flags and ContentResolver.NOTIFY_SKIP_NOTIFY_FOR_DESCENDANTS == 0 &&
            change.take(watch.size) == watch
    }

    private inline fun <T> forward(action: () -> T): T = try {
        action()
    } catch (error: InvocationTargetException) {
        throw error.targetException
    }
}
