package dev.vhyng.virtualengine

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.os.Looper
import androidx.test.platform.app.InstrumentationRegistry
import dev.vhyng.virtualengine.runtime.GuestContext
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class GuestPreferencesTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val host get() = instrumentation.targetContext

    private fun guest(root: File): GuestContext = GuestContext(
        host, "org.example.guest", host.applicationInfo.sourceDir,
        root.resolve("data"), root.resolve("files"), root.resolve("cache"),
        root.resolve("databases"), root.resolve("prefs"), host.resources,
    )

    private fun freshProcessRead(file: File): SharedPreferences =
        host.classLoader.loadClass("dev.vhyng.virtualengine.runtime.FilePreferences")
            .getDeclaredConstructor(File::class.java, Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.newInstance(file, 36) as SharedPreferences

    private fun directory() = File(host.cacheDir, "preferences-${System.nanoTime()}").apply { mkdirs() }

    @Test
    fun valuesRetainTheirTypesAcrossDiskAndSetsCannotMutateTheStore() {
        val root = directory()
        try {
            val prefs = guest(root).getSharedPreferences("settings", Context.MODE_PRIVATE)
            val set = linkedSetOf("", "a\u0001b", "tab\tline\n\\end")
            val editor = prefs.edit().putString("number-text", "007").putInt("count", 7)
                .putLong("large", 9_007_199_254_740_993L).putBoolean("enabled", true)
                .putFloat("nan", Float.NaN).putFloat("negative-zero", -0.0f)
                .putStringSet("empty-set", mutableSetOf()).putStringSet("set", set)
            set.clear()
            assertTrue(editor.commit())
            val fromDisk = freshProcessRead(root.resolve("prefs/settings.prefs"))
            assertEquals("007", fromDisk.getString("number-text", null))
            assertEquals(7, fromDisk.getInt("count", -1))
            assertEquals(9_007_199_254_740_993L, fromDisk.getLong("large", -1))
            assertTrue(fromDisk.getBoolean("enabled", false))
            assertTrue(fromDisk.getFloat("nan", 0f).isNaN())
            assertEquals((-0.0f).toRawBits(), fromDisk.getFloat("negative-zero", 0f).toRawBits())
            assertEquals(emptySet<String>(), fromDisk.getStringSet("empty-set", null))
            assertEquals(setOf("", "a\u0001b", "tab\tline\n\\end"), fromDisk.getStringSet("set", null))
            assertTrue(fromDisk.all["count"] is Int)
            assertTrue(fromDisk.all["enabled"] is Boolean)
            assertThrows(ClassCastException::class.java) { fromDisk.getString("count", null) }
            assertThrows(ClassCastException::class.java) { fromDisk.getBoolean("number-text", false) }
            prefs.getStringSet("set", null)!!.clear()
            assertEquals(3, prefs.getStringSet("set", null)!!.size)
            assertTrue(prefs.edit().clear().commit())
        } finally { root.deleteRecursively() }
    }

    @Test
    fun contextsShareEditsWhileDataDirectoriesStayIsolatedAndApplyCannotOverwriteNewerCommit() {
        val root = directory()
        try {
            val context = guest(root.resolve("one"))
            val first = context.getSharedPreferences("settings", 0)
            val second = guest(root.resolve("one")).getSharedPreferences("settings", 0)
            val configured = context.createConfigurationContext(Configuration(host.resources.configuration))
                .getSharedPreferences("settings", 0)
            assertSame(first, second)
            assertSame(first, configured)
            val earlierEditor = second.edit().putString("second", "kept")
            assertTrue(first.edit().putString("first", "kept").commit())
            assertTrue(earlierEditor.commit())
            assertEquals("kept", first.getString("first", null))
            assertEquals("kept", first.getString("second", null))
            repeat(30) { first.edit().putInt("sequence", it).apply() }
            assertTrue(second.edit().putInt("sequence", 30).commit())
            assertEquals(30, freshProcessRead(root.resolve("one/prefs/settings.prefs")).getInt("sequence", -1))
            assertFalse(guest(root.resolve("two")).getSharedPreferences("settings", 0).contains("first"))
        } finally { root.deleteRecursively() }
    }

    @Test
    fun listenersRunOnMainThreadAndHonorNoOpClearAndUnregister() {
        val root = directory()
        try {
            val prefs = guest(root).getSharedPreferences("events", 0)
            val events = mutableListOf<String?>()
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { source, key ->
                assertSame(prefs, source)
                assertSame(Looper.getMainLooper(), Looper.myLooper())
                events += key
            }
            prefs.registerOnSharedPreferenceChangeListener(listener)
            prefs.edit().putInt("value", 1).apply()
            prefs.edit().putInt("value", 1).apply()
            assertTrue(prefs.edit().clear().putBoolean("remaining", true).commit())
            instrumentation.waitForIdleSync()
            assertEquals(listOf("value", null, "remaining"), events)
            assertFalse(prefs.contains("value"))
            assertTrue(prefs.getBoolean("remaining", false))
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
            assertTrue(prefs.edit().putInt("after-unregister", 2).commit())
            instrumentation.waitForIdleSync()
            assertEquals(3, events.size)
        } finally { root.deleteRecursively() }
    }

    @Test
    fun legacyFilesRemainReadableAndDiskWriteFailuresAreNotReportedAsSuccess() {
        val root = directory()
        try {
            root.resolve("prefs").mkdirs()
            val file = root.resolve("prefs/legacy.prefs")
            file.writeText("count\t7\nnumber-text\t007\nenabled\ttrue\nmessage\tline\\nnext\n")
            val prefs = guest(root).getSharedPreferences("legacy", 0)
            assertEquals(7, prefs.getInt("count", 0))
            assertEquals("007", prefs.getString("number-text", null))
            assertTrue(prefs.getBoolean("enabled", false))
            assertEquals("line\nnext", prefs.getString("message", null))
            assertTrue(prefs.edit().putInt("count", 8).commit())
            val reopened = freshProcessRead(file)
            assertEquals(8, reopened.getInt("count", 0))
            assertEquals("007", reopened.getString("number-text", null))
            assertTrue(reopened.getBoolean("enabled", false))
            val blocker = root.resolve("not-a-directory").apply { writeText("blocked") }
            val failed = freshProcessRead(File(blocker, "settings.prefs"))
            assertFalse(failed.edit().putString("key", "memory-only").commit())
            assertEquals("memory-only", failed.getString("key", null))
        } finally { root.deleteRecursively() }
    }
}
