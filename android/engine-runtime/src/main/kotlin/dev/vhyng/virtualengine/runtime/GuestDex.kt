package dev.vhyng.virtualengine.runtime

import dalvik.system.PathClassLoader
import java.io.File

/**
 * The host install directory changes on every update. A guest oat that records that
 * path becomes unusable and is verified from scratch on every open. PathClassLoader
 * is a loader ART knows how to compile, and its parent is the boot loader, which has
 * no APK path, so the oat stays valid across host updates.
 */
object GuestDex {
    fun open(apk: File, nativeDir: String?): ClassLoader =
        PathClassLoader(apk.absolutePath, nativeDir, bootParent())

    fun prepare(apk: File) {
        if (!apk.isFile) return
        try {
            open(apk, null)
        } catch (_: Throwable) {
            // Launch still opens the APK itself.
        }
    }

    private fun bootParent(): ClassLoader =
        ClassLoader.getSystemClassLoader().parent ?: ClassLoader.getSystemClassLoader()
}
