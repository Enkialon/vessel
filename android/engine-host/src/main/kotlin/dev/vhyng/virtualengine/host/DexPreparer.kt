package dev.vhyng.virtualengine.host

import android.content.Context
import dev.vhyng.virtualengine.runtime.GuestDex
import java.io.File

/** Compiles catalog APKs before they are opened. The oat does not record the host install path. */
internal object DexPreparer {
    fun prepare(apk: File) {
        GuestDex.prepare(apk)
    }

    fun prepareInstalled(context: Context) {
        val catalog = File(context.filesDir, "virtual-engine/catalog")
        for (revision in catalog.listFiles().orEmpty()) {
            if (revision.isDirectory) prepare(File(revision, "base.apk"))
        }
    }
}
