package dev.vhyng.virtualengine.runtime

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInfo
import android.util.Base64
import java.lang.reflect.Array as ReflectArray
import java.lang.reflect.Method
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Gives a guest-declared, in-process BroadcastReceiver a host-owned PendingIntent
 * token. Android only accepts packages owned by the calling UID when creating the
 * token, so the system token targets a private dynamic receiver and the original
 * guest Intent stays in this process.
 */
internal object GuestPendingIntentBridge {
    private const val BROADCAST_SENDER = 1
    private const val ACTION_PREFIX = "dev.vhyng.virtualengine.GUEST_PENDING_INTENT."
    private const val EXTRA_ID = "dev.vhyng.virtualengine.extra.PENDING_INTENT_ID"

    private data class Target(
        val intent: Intent,
        val receiverName: String,
        val processName: String,
    )

    private data class Session(
        val context: GuestContext,
        val archive: PackageInfo,
        val guestPackage: String,
        val hostPackage: String,
        val processName: String,
    )

    private val targets = ConcurrentHashMap<String, Target>()
    @Volatile private var session: Session? = null

    fun install(
        context: GuestContext,
        archive: PackageInfo,
        hostPackage: String,
        processName: String,
    ) {
        val current = Session(context, archive, archive.packageName, hostPackage, processName)
        session = current
        registerReceiver(current)
    }

    private var receiverRegistered = false
    private var receiver: BroadcastReceiver? = null
    private var receiverFilter: IntentFilter? = null

    @Synchronized
    private fun registerReceiver(current: Session) {
        if (receiverRegistered) return
        val filter = IntentFilter()
        val dispatch = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val id = intent.getStringExtra(EXTRA_ID) ?: return
                val active = session ?: return
                val target = targets[id] ?: return
                if (target.processName != active.processName) {
                    GuestBridgeLog.unsupported(
                        "pending_intent.broadcast",
                        "跨客人进程的 BroadcastReceiver 尚未实现",
                    )
                }
                val info = active.archive.receivers.orEmpty().firstOrNull {
                    it.name == target.receiverName
                } ?: GuestBridgeLog.unsupported(
                    "pending_intent.broadcast", "客人清单没有声明 BroadcastReceiver ${target.receiverName}",
                )
                if (!GuestComponentSettings.enabled(info.name, info.enabled)) {
                    GuestBridgeLog.unsupported(
                        "pending_intent.broadcast", "客人 BroadcastReceiver 已禁用：${info.name}",
                    )
                }
                GuestBridgeLog.observe("pending_intent.broadcast.dispatch") {
                    val instance = active.context.classLoader.loadClass(info.name)
                        .asSubclass(BroadcastReceiver::class.java)
                        .getDeclaredConstructor().newInstance()
                    instance.onReceive(active.context, Intent(target.intent).apply {
                        setExtrasClassLoader(active.context.classLoader)
                    })
                }
                if (intent.getBooleanExtra("dev.vhyng.virtualengine.extra.ONE_SHOT", false)) {
                    targets.remove(id)
                }
            }
        }
        receiver = dispatch
        receiverFilter = filter
        // Actions are installed on demand before a system PendingIntent can be sent.
        // NOT_EXPORTED keeps other apps from invoking the virtual receiver directly.
    }

    @Synchronized
    private fun ensureAction(action: String) {
        val filter = receiverFilter ?: return
        if (filter.hasAction(action)) return
        filter.addAction(action)
        val current = session ?: return
        val dispatch = receiver ?: return
        if (receiverRegistered) current.context.unregisterReceiver(dispatch)
        current.context.registerReceiver(dispatch, filter, Context.RECEIVER_NOT_EXPORTED)
        receiverRegistered = true
    }

    /**
     * Rewrites only explicit broadcasts to this guest's declared receivers.
     *
     * @return true when the caller must return null without touching the system.
     */
    fun rewrite(method: Method, args: Array<Any?>): Boolean {
        val call = session ?: return false
        if (method.name != "getIntentSender" && method.name != "getIntentSenderWithFeature") return false
        if ((args.getOrNull(0) as? Int) != BROADCAST_SENDER) return false

        val intentIndex = method.parameterTypes.indexOfFirst { it.isArray && Intent::class.java.isAssignableFrom(it.componentType) }
        if (intentIndex < 0) return false
        val rawIntents = args.getOrNull(intentIndex) as? Array<*> ?: return false
        val guestIntent = rawIntents.lastOrNull() as? Intent ?: return false
        val component = guestIntent.component ?: return false
        if (component.packageName != call.guestPackage) return false

        val info = call.archive.receivers.orEmpty().firstOrNull { it.name == component.className }
        if (info == null) {
            GuestBridgeLog.fallback(
                "pending_intent.broadcast",
                "客人清单没有声明 BroadcastReceiver ${component.className}",
                Unit,
            )
            return true
        }
        if (!GuestComponentSettings.enabled(info.name, info.enabled)) {
            GuestBridgeLog.fallback("pending_intent.broadcast", "客人 BroadcastReceiver 已禁用：${info.name}", Unit)
            return true
        }
        val receiverProcess = info.processName ?: call.guestPackage
        if (receiverProcess != call.processName) {
            GuestBridgeLog.fallback("pending_intent.broadcast", "跨客人进程的 BroadcastReceiver 尚未实现", Unit)
            return true
        }
        if (rawIntents.size != 1) {
            GuestBridgeLog.fallback("pending_intent.broadcast", "多 Intent PendingIntent 尚未实现", Unit)
            return true
        }

        val requestCodeIndex = if (method.name == "getIntentSenderWithFeature") 5 else 4
        val flagsIndex = if (method.name == "getIntentSenderWithFeature") 8 else 7
        val requestCode = args.getOrNull(requestCodeIndex) as? Int
        val flags = args.getOrNull(flagsIndex) as? Int
        if (requestCode == null || flags == null) {
            GuestBridgeLog.fallback("pending_intent.broadcast", "系统 PendingIntent 参数格式不受支持", Unit)
            return true
        }

        val id = identity(call.guestPackage, component.className, requestCode, guestIntent)
        val noCreate = flags and 0x2000_0000 != 0
        if (noCreate && !targets.containsKey(id)) {
            // FLAG_NO_CREATE asks for an existing token or null. Throwing here escapes
            // through a reflective proxy and kills the guest process.
            GuestBridgeLog.fallback("pending_intent.broadcast", "PendingIntent 目标已不在当前客人会话中", Unit)
            return true
        }
        targets[id] = Target(Intent(guestIntent), component.className, receiverProcess)

        val action = ACTION_PREFIX + id
        ensureAction(action)
        val proxy = Intent(action).apply {
            setPackage(call.hostPackage)
            putExtra(EXTRA_ID, id)
            putExtra("dev.vhyng.virtualengine.extra.ONE_SHOT", flags and 0x4000_0000 != 0)
        }
        val replacement = ReflectArray.newInstance(method.parameterTypes[intentIndex].componentType, 1)
        ReflectArray.set(replacement, 0, proxy)
        args[intentIndex] = replacement
        val resolvedTypesIndex = method.parameterTypes.indexOfFirst {
            it.isArray && String::class.java == it.componentType
        }
        if (resolvedTypesIndex >= 0 && args.getOrNull(resolvedTypesIndex) is Array<*>) {
            val types = (args[resolvedTypesIndex] as Array<*>).clone()
            if (types.isNotEmpty()) ReflectArray.set(types, 0, null)
            args[resolvedTypesIndex] = types
        }
        args[1] = call.hostPackage
        // Guest UID and package attribution are never sent to system_server. The OS
        // token belongs to the real host UID; only the opaque proxy action is exposed.
        return false
    }

    private fun identity(packageName: String, receiver: String, requestCode: Int, intent: Intent): String {
        val canonical = buildString {
            append(packageName).append('\n').append(receiver).append('\n').append(requestCode).append('\n')
            append(intent.action.orEmpty()).append('\n').append(intent.dataString.orEmpty()).append('\n')
            append(intent.type.orEmpty()).append('\n').append(intent.identifier.orEmpty()).append('\n')
            append(intent.`package`.orEmpty()).append('\n')
            append(intent.categories.orEmpty().sorted().joinToString("\n"))
        }
        return Base64.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray()),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
        )
    }
}
