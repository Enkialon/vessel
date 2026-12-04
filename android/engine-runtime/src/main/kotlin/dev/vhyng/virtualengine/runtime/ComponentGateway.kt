package dev.vhyng.virtualengine.runtime

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent

/**
 * Service calls have one in-process path: the guest's own declared, explicit Services
 * are owned by [GuestServices]. Bound Services, broadcasts, Provider queries and alarms
 * are still not bridged; they stay failures instead of reporting success.
 */
object ComponentGateway {
    fun startService(context: Context, intent: Intent): ComponentName =
        GuestServices.start(requireGuest(context, "start"), intent)

    fun stopService(context: Context, intent: Intent): Boolean =
        GuestServices.stop(requireGuest(context, "stop"), intent)

    fun bindService(): Nothing = refuse("bindService")

    fun sendBroadcast(): Nothing = refuse("sendBroadcast")

    fun queryProvider(): Nothing = refuse("queryProvider")

    fun scheduleAlarm(): Nothing = refuse("scheduleAlarm")

    private fun requireGuest(context: Context, operation: String): GuestContext {
        var current: Context? = context
        while (current != null) {
            if (current is GuestContext) return current
            current = (current as? ContextWrapper)?.baseContext
        }
        GuestBridgeLog.unsupported("service.$operation", "客人 Service 只能从客人 Context 启动")
    }

    private fun refuse(feature: String): Nothing = GuestBridgeLog.unsupported(
        "gateway.$feature", "$feature 不能代替系统启动未声明组件。公开 SDK 没有这条路径。",
    )
}
