package dev.vhyng.virtualengine

import android.content.ComponentName
import android.content.Intent
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GuestWebViewIsolationTest {
    @Test
    fun reusedProcessNameKeepsEachDataDirectoryCookiesSeparateAcrossRestarts() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val marker = "web-profile-${System.nanoTime()}"
        val directory = File(context.cacheDir, marker).apply { mkdirs() }
        val monitor = instrumentation.addMonitor(MainActivity::class.java.name, null, false)
        android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
            "am start -W -n ${context.packageName}/dev.vhyng.virtualengine.MainActivity",
        )).use { it.readBytes() }
        val home = instrumentation.waitForMonitorWithTimeout(monitor, 10_000)
        instrumentation.removeMonitor(monitor)
        assertNotNull("A visible host Activity is required by background-start policy", home)
        fun run(scope: String, write: String?, sequence: Int): JSONObject {
            val report = directory.resolve("result-$sequence.json")
            val intent = Intent().setComponent(ComponentName(context.packageName,
                "dev.vhyng.virtualengine.WebViewProfileProbe"))
                .putExtra("scope", directory.resolve(scope).path)
                .putExtra("write", write)
                .putExtra("report", "$marker/${report.name}")
            instrumentation.runOnMainSync { home.startActivity(intent) }
            val deadline = SystemClock.uptimeMillis() + 20_000
            while (!report.isFile && SystemClock.uptimeMillis() < deadline) Thread.sleep(50)
            assertTrue("WebView probe must return a report", report.isFile)
            val result = JSONObject(report.readText())
            assertFalse(result.optString("error"), result.has("error"))
            val pid = result.getInt("pid")
            while (File("/proc/$pid").exists() && SystemClock.uptimeMillis() < deadline) Thread.sleep(50)
            assertFalse("Probe must exit before its process name can be reused", File("/proc/$pid").exists())
            return result
        }
        try {
            val first = run("space-one", "one", 1)
            assertTrue(first.isNull("before"))
            val second = run("space-two", "two", 2)
            assertTrue("Second guest must not inherit the first guest cookie", second.isNull("before"))
            assertNotEquals(first.getInt("pid"), second.getInt("pid"))
            assertEquals("scope=one", run("space-one", null, 3).getString("before"))
            assertEquals("scope=two", run("space-two", null, 4).getString("before"))
        } finally { directory.deleteRecursively() }
    }
}
