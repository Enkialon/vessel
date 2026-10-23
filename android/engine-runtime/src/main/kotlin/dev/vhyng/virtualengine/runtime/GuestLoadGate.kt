package dev.vhyng.virtualengine.runtime

import dev.vhyng.virtualengine.api.EngineErrorCode
import dev.vhyng.virtualengine.api.EngineException

/**
 * Arbitrary paths stay closed. Cooperative loading goes through [GuestRuntime]
 * after the host has approved the slot.
 */
object GuestLoadGate {
    fun status(): String =
        "合作式入口可以在预声明进程里加载。任意路径和未声明的标准 Activity 不会被当成已经跑起来。"

    fun refuseToLoad(apkPath: String): Nothing {
        throw EngineException(
            EngineErrorCode.UNSUPPORTED,
            "拒绝加载 $apkPath。只有宿主批准的 catalog APK 可以进入 DexClassLoader。",
        )
    }
}
