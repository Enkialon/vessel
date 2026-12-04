package dev.vhyng.virtualengine

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import androidx.test.platform.app.InstrumentationRegistry
import dev.vhyng.virtualengine.runtime.ArchiveComponents
import dev.vhyng.virtualengine.runtime.LauncherActivity
import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ArchiveComponentsMetadataTest {
    @Test
    fun cachedManifestPreservesSdkLevelsFlagsAndApplicationMetadata() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(context.cacheDir, "manifest-metadata-${System.nanoTime()}").apply { mkdirs() }
        try {
            val apk = File(dir, "base.apk")
            val original = PackageInfo().apply {
                packageName = "org.example.guest"
                applicationInfo = ApplicationInfo().apply {
                    packageName = "org.example.guest"
                    minSdkVersion = 23
                    targetSdkVersion = 34
                    flags = ApplicationInfo.FLAG_HAS_CODE or ApplicationInfo.FLAG_SUPPORTS_RTL
                    name = "GuestApplication"
                    permission = "org.example.permission.GUEST"
                    taskAffinity = "org.example.guest.task"
                    appComponentFactory = "org.example.GuestComponentFactory"
                    labelRes = 123
                    nonLocalizedLabel = "Guest fixture"
                    icon = 456
                    logo = 789
                    descriptionRes = 321
                }
            }
            ArchiveComponents.write(original, emptySet(), ArchiveComponents.fileFor(apk))
            repeat(2) {
                val app = requireNotNull(ArchiveComponents.load(apk, context.packageManager).applicationInfo)
                val source = requireNotNull(original.applicationInfo)
                assertEquals(source.minSdkVersion, app.minSdkVersion)
                assertEquals(source.targetSdkVersion, app.targetSdkVersion)
                assertEquals(source.flags, app.flags)
                assertEquals(source.name, app.name)
                assertEquals(source.permission, app.permission)
                assertEquals(source.taskAffinity, app.taskAffinity)
                assertEquals(source.appComponentFactory, app.appComponentFactory)
                assertEquals(source.labelRes, app.labelRes)
                assertEquals(source.nonLocalizedLabel, app.nonLocalizedLabel)
                assertEquals(source.icon, app.icon)
                assertEquals(source.logo, app.logo)
                assertEquals(source.descriptionRes, app.descriptionRes)
                // Every load must give the caller its own mutable framework objects.
                app.targetSdkVersion = 0
                app.flags = 0
            }
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun oldCacheIsRebuiltFromTheActualApkInsteadOfDefaultingSdkLevelsToZero() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val dir = File(context.cacheDir, "manifest-migration-${System.nanoTime()}").apply { mkdirs() }
        try {
            val apk = File(dir, "base.apk")
            File(instrumentation.context.applicationInfo.sourceDir).copyTo(apk)
            val old = JSONObject().put("schema", 2).put("packageName", "org.example.stale")
            ArchiveComponents.fileFor(apk).writeText(old.toString())
            val expected = requireNotNull(context.packageManager.getPackageArchiveInfo(apk.path, 0))
            val restored = ArchiveComponents.load(apk, context.packageManager)
            assertEquals(expected.packageName, restored.packageName)
            assertEquals(expected.applicationInfo!!.minSdkVersion, restored.applicationInfo!!.minSdkVersion)
            assertEquals(expected.applicationInfo!!.targetSdkVersion, restored.applicationInfo!!.targetSdkVersion)
            assertTrue(restored.applicationInfo!!.targetSdkVersion > 0)
            assertEquals(expected.applicationInfo!!.flags, restored.applicationInfo!!.flags)
            assertEquals(ArchiveComponents.SCHEMA, JSONObject(ArchiveComponents.fileFor(apk).readText()).getInt("schema"))
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun cacheHitSelectsTheSameLauncherAsAFreshParse() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val dir = File(context.cacheDir, "launcher-cache-${System.nanoTime()}").apply { mkdirs() }
        try {
            val source = File(instrumentation.context.applicationInfo.sourceDir)
            val first = File(dir, "first/base.apk").apply { parentFile.mkdirs() }
            val second = File(dir, "second/base.apk").apply { parentFile.mkdirs() }
            source.copyTo(first)
            source.copyTo(second)

            // Write the same structured launcher list the install path persists.
            val flags = android.content.pm.PackageManager.GET_ACTIVITIES
            val info = requireNotNull(context.packageManager.getPackageArchiveInfo(first.path, flags))
            val names = LauncherActivity.launcherNames(first)
            ArchiveComponents.write(info, names, ArchiveComponents.fileFor(first))
            val cachedClass = ArchiveComponents.launcherClass(
                first, ArchiveComponents.load(first, context.packageManager), null,
            )

            // No cache for the second copy: it goes through the fresh APK parse and
            // rebuilds the cache before answering.
            val freshClass = ArchiveComponents.launcherClass(
                second, ArchiveComponents.load(second, context.packageManager), null,
            )

            assertEquals(freshClass, cachedClass)
            assertEquals(
                names.toList(),
                JSONObject(ArchiveComponents.fileFor(second).readText())
                    .getJSONArray("launchers").let { array ->
                        List(array.length()) { array.getString(it) }
                    },
            )
        } finally {
            dir.deleteRecursively()
        }
    }
}
