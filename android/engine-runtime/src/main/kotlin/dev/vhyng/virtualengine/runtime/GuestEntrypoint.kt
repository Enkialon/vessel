package dev.vhyng.virtualengine.runtime

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.view.View

interface PackageQuery {
    fun queryPackage(name: String): PackageInfo
}

interface GuestEntrypoint {
    fun createView(guest: Context): View
}

object PackageVisibilityAdapter {
    var enabled: Boolean = true

    fun lookup(
        base: PackageManager,
        virtualName: String,
        archivePath: String,
        requested: String,
        flags: Int,
    ): PackageInfo {
        if (enabled && requested == virtualName) {
            return base.getPackageArchiveInfo(archivePath, flags)
                ?: throw PackageManager.NameNotFoundException(requested)
        }
        return base.getPackageInfo(requested, flags)
    }
}
