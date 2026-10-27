package dev.vhyng.virtualengine

import android.content.ComponentName
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.VersionedPackage
import androidx.test.platform.app.InstrumentationRegistry
import dev.vhyng.virtualengine.runtime.GuestContext
import dev.vhyng.virtualengine.runtime.GuestPayload
import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** The separate launchable fixture is a real installed package, not instrumentation's auto-visible partner. */
class GuestPackageMetadataTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val fixture = "org.example.packagevisibilityfixture"

    private fun manager(apk: File, directory: File): PackageManager {
        val flags = PackageManager.GET_ACTIVITIES or PackageManager.GET_PROVIDERS or
            PackageManager.GET_RECEIVERS or PackageManager.GET_SERVICES or PackageManager.GET_META_DATA or
            PackageManager.GET_PERMISSIONS or PackageManager.MATCH_DISABLED_COMPONENTS
        val archive = requireNotNull(context.packageManager.getPackageArchiveInfo(apk.path, flags))
        val settings = context.classLoader.loadClass("dev.vhyng.virtualengine.runtime.GuestComponentSettings")
        settings.getMethod("install", PackageInfo::class.java, File::class.java)
            .invoke(settings.getField("INSTANCE").get(null), archive, directory)
        val payload = GuestPayload(0, archive.packageName, apk.path, directory.resolve("lib").path,
            null, null, directory.path, directory.resolve("files").path, directory.resolve("cache").path,
            directory.resolve("databases").path, directory.resolve("prefs").path)
        val bridge = context.classLoader.loadClass("dev.vhyng.virtualengine.runtime.GuestPackageMetadata")
        return bridge.getMethod("create", PackageManager::class.java, GuestPayload::class.java)
            .invoke(bridge.getField("INSTANCE").get(null), context.packageManager, payload) as PackageManager
    }

    @Test
    fun selfQueriesHonorFlagsAndUseArchiveWhileExternalPackagesRetainRealIdentity() {
        val source = context.packageManager
        // Requires :fixtures:package-visibility:assembleDebug and adb install of that APK.
        val installed = source.getPackageInfo(fixture, 0)
        val directory = File(context.cacheDir, "package-query-${System.nanoTime()}").apply { mkdirs() }
        try {
            val apk = File(directory, "base.apk")
            File(requireNotNull(installed.applicationInfo).sourceDir).copyTo(apk)
            val manager = manager(apk, directory.resolve("data"))
            val own = manager.getPackageInfo(fixture, 0)
            assertEquals(installed.versionName, own.versionName)
            assertEquals(installed.longVersionCode, own.longVersionCode)
            assertEquals(apk.path, own.applicationInfo!!.sourceDir)
            assertEquals(0, own.applicationInfo!!.flags and ApplicationInfo.FLAG_INSTALLED)
            assertTrue(installed.applicationInfo!!.flags and ApplicationInfo.FLAG_INSTALLED != 0)
            assertNull(own.activities)
            assertNull(own.services)
            assertNull(own.receivers)
            assertNull(own.providers)
            assertNull(own.permissions)
            assertNull(own.requestedPermissions)
            assertNull(own.applicationInfo!!.metaData)

            val flags = PackageManager.GET_ACTIVITIES or PackageManager.GET_META_DATA or PackageManager.GET_PERMISSIONS
            val expected = requireNotNull(source.getPackageArchiveInfo(apk.path, flags))
            val detailed = manager.getPackageInfo(fixture, PackageManager.PackageInfoFlags.of(flags.toLong()))
            assertArrayEquals(expected.activities!!.map { it.name }.toTypedArray(), detailed.activities!!.map { it.name }.toTypedArray())
            assertArrayEquals(expected.requestedPermissions, detailed.requestedPermissions)
            assertArrayEquals(expected.requestedPermissionsFlags, detailed.requestedPermissionsFlags)
            assertEquals(expected.permissions!!.single().protectionLevel, detailed.permissions!!.single().protectionLevel)
            assertEquals("application-metadata", detailed.applicationInfo!!.metaData!!.getString("fixture.application"))
            assertEquals("activity-metadata", detailed.activities!!.single().metaData!!.getString("fixture.activity"))
            val component = ComponentName(fixture, detailed.activities!!.single().name)
            assertNull(manager.getActivityInfo(component, 0).metaData)
            assertEquals("activity-metadata", manager.getActivityInfo(component, PackageManager.GET_META_DATA)
                .metaData!!.getString("fixture.activity"))
            assertNull(manager.getApplicationInfo(fixture, 0).metaData)
            assertEquals("application-metadata", manager.getApplicationInfo(fixture, PackageManager.GET_META_DATA)
                .metaData!!.getString("fixture.application"))
            assertEquals(detailed.applicationInfo!!.targetSdkVersion, manager.getTargetSdkVersion(fixture))

            @Suppress("DEPRECATION")
            val legacy = manager.getPackageInfo(fixture, PackageManager.GET_SIGNATURES)
            @Suppress("DEPRECATION")
            assertArrayEquals(source.getPackageArchiveInfo(apk.path, PackageManager.GET_SIGNATURES)!!.signatures, legacy.signatures)
            val modern = manager.getPackageInfo(fixture, PackageManager.GET_SIGNING_CERTIFICATES)
            assertNotNull(modern.signingInfo)
            assertArrayEquals(source.getPackageArchiveInfo(apk.path, PackageManager.GET_SIGNING_CERTIFICATES)!!
                .signingInfo!!.apkContentsSigners, modern.signingInfo!!.apkContentsSigners)
            assertThrows(PackageManager.NameNotFoundException::class.java) {
                manager.getPackageInfo(VersionedPackage(fixture, installed.longVersionCode + 1), 0)
            }
            assertEquals(installed.longVersionCode, manager.getPackageInfo(VersionedPackage(fixture, installed.longVersionCode), 0).longVersionCode)

            val real = source.getPackageInfo(context.packageName, 0)
            val forwarded = manager.getPackageInfo(context.packageName, 0)
            assertEquals(real.applicationInfo!!.uid, forwarded.applicationInfo!!.uid)
            assertEquals(real.applicationInfo!!.flags, forwarded.applicationInfo!!.flags)
            assertEquals(real.applicationInfo!!.sourceDir, forwarded.applicationInfo!!.sourceDir)
            assertEquals(source.getInstallSourceInfo(fixture).installingPackageName,
                manager.getInstallSourceInfo(fixture).installingPackageName)
            assertEquals(source.getPackageUid(fixture, 0), manager.getPackageUid(fixture, 0))
            assertArrayEquals(source.getPackagesForUid(android.os.Process.myUid()), manager.getPackagesForUid(android.os.Process.myUid()))
            assertEquals(source.checkPermission("android.permission.CAMERA", fixture),
                manager.checkPermission("android.permission.CAMERA", fixture))
            assertThrows(PackageManager.NameNotFoundException::class.java) {
                manager.getPackageInfo("org.example.missing.package", 0)
            }

            val guest = GuestContext(context, fixture, apk.path, directory.resolve("data"), directory.resolve("files"),
                directory.resolve("cache"), directory.resolve("databases"), directory.resolve("prefs"),
                context.resources, guestPackageManager = manager)
            assertEquals(apk.path, guest.queryPackage(fixture).applicationInfo!!.sourceDir)
            assertEquals(0, guest.queryPackage(fixture).applicationInfo!!.flags and ApplicationInfo.FLAG_INSTALLED)
            assertNull(guest.queryPackage(fixture).activities)
        } finally { directory.deleteRecursively() }
    }
}
