package dev.vhyng.virtualengine.runtime

import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * Platform compat changes are resolved from the real process package, which is the host.
 * A guest whose manifest targets an older SDK must not inherit host targetSdk semantics.
 * Only changes that would change how the guest loads code are overridden here.
 */
internal object GuestCompatibility {
    /** dalvik.system.DexFile.ENFORCE_READ_ONLY_JAVA_DCL, enforced from targetSdk 34. */
    private const val READ_ONLY_JAVA_DCL = 218865702L
    private const val ENFORCED_SINCE_SDK = 34

    fun install(guestTargetSdk: Int) {
        if (guestTargetSdk <= 0 || guestTargetSdk >= ENFORCED_SINCE_SDK) return
        runCatching {
            HiddenApiBypass.addHiddenApiExemptions(
                "Landroid/compat/Compatibility;",
                "Landroid/compat/Compatibility\$ChangeConfig;",
            )
            val type = Class.forName("android.compat.Compatibility")
            val configType = Class.forName("android.compat.Compatibility\$ChangeConfig")
            val config = configType
                .getConstructor(Set::class.java, Set::class.java)
                .newInstance(emptySet<Long>(), setOf(READ_ONLY_JAVA_DCL))
            type.getDeclaredMethod("setOverrides", configType).invoke(null, config)
            val enabled = type.getDeclaredMethod("isChangeEnabled", Long::class.javaPrimitiveType)
                .invoke(null, READ_ONLY_JAVA_DCL) as Boolean
            android.util.Log.i(
                "VirtualEngine",
                "event=compat_read_only_dcl guestTargetSdk=$guestTargetSdk enabled=$enabled",
            )
        }.onFailure {
            android.util.Log.w("VirtualEngine", "无法对齐客人 targetSdk 兼容性开关", it)
        }
    }
}
