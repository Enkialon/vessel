package dev.vhyng.virtualengine.runtime

import dev.vhyng.virtualengine.api.EngineErrorCode
import dev.vhyng.virtualengine.api.EngineException

/**
 * Public SDK cannot start a Service, receiver, or provider that the host manifest
 * did not declare. These calls stay failures instead of reporting success.
 */
object ComponentGateway {
    fun startService(): Nothing = refuse("startService")

    fun bindService(): Nothing = refuse("bindService")

    fun sendBroadcast(): Nothing = refuse("sendBroadcast")

    fun queryProvider(): Nothing = refuse("queryProvider")

    fun scheduleAlarm(): Nothing = refuse("scheduleAlarm")

    private fun refuse(feature: String): Nothing {
        throw EngineException(
            EngineErrorCode.UNSUPPORTED,
            "$feature 不能代替系统启动未声明组件。公开 SDK 没有这条路径。",
        )
    }
}
