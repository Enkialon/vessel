package dev.vhyng.virtualengine

import android.content.ComponentName
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import androidx.test.platform.app.InstrumentationRegistry
import dev.vhyng.virtualengine.fixtures.FixtureChild
import dev.vhyng.virtualengine.runtime.GuestPayload
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class GuestComponentSettingsTest {
    @Test
    fun guestStatePersistsWhileOtherPackagesAndInstallationIdentityStayWithSystem() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val apk = instrumentation.context.applicationInfo.sourceDir
        val archive = requireNotNull(context.packageManager.getPackageArchiveInfo(apk,
            PackageManager.GET_ACTIVITIES or PackageManager.MATCH_DISABLED_COMPONENTS))
        val component = ComponentName(archive.packageName, FixtureChild::class.java.name)
        val directory = File(context.cacheDir, "component-state-${System.nanoTime()}").apply { mkdirs() }
        val type = context.classLoader.loadClass("dev.vhyng.virtualengine.runtime.GuestComponentSettings")
        val instance = type.getField("INSTANCE").get(null)
        val install = type.getMethod("install", PackageInfo::class.java, File::class.java)
        val systemState = context.packageManager.getComponentEnabledSetting(component)
        val hostComponent = ComponentName(context.packageName, MainActivity::class.java.name)
        val hostState = context.packageManager.getComponentEnabledSetting(hostComponent)
        install.invoke(instance, archive, directory)
        val payload = GuestPayload(0, archive.packageName, apk, directory.resolve("lib").path,
            null, null, directory.path, directory.resolve("files").path,
            directory.resolve("cache").path, directory.resolve("databases").path, directory.resolve("prefs").path)
        val metadata = context.classLoader.loadClass("dev.vhyng.virtualengine.runtime.GuestPackageMetadata")
        val manager = metadata.getMethod("create", PackageManager::class.java, GuestPayload::class.java)
            .invoke(metadata.getField("INSTANCE").get(null), context.packageManager, payload) as PackageManager

        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, manager.getComponentEnabledSetting(component))
        manager.setComponentEnabledSetting(component, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
        install.invoke(instance, archive, directory)
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, manager.getComponentEnabledSetting(component))
        assertFalse(manager.getActivityInfo(component, PackageManager.MATCH_DISABLED_COMPONENTS).enabled)
        assertThrows(PackageManager.NameNotFoundException::class.java) { manager.getActivityInfo(component, 0) }
        assertEquals(hostState, manager.getComponentEnabledSetting(hostComponent))
        assertEquals(systemState, context.packageManager.getComponentEnabledSetting(component))
        assertEquals(0, manager.getApplicationInfo(archive.packageName, 0).flags and ApplicationInfo.FLAG_INSTALLED)
        assertTrue(context.packageManager.getApplicationInfo(archive.packageName, 0).flags and ApplicationInfo.FLAG_INSTALLED != 0)
        assertThrows(IllegalArgumentException::class.java) {
            manager.setComponentEnabledSetting(ComponentName(archive.packageName, "${archive.packageName}.Missing"),
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
        }
    }
}
