package dev.vhyng.virtualengine

import android.net.Uri
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import dev.vhyng.virtualengine.api.AppHandle
import dev.vhyng.virtualengine.api.EngineException
import dev.vhyng.virtualengine.api.EngineErrorCode
import dev.vhyng.virtualengine.host.HostOrchestrator
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test

class GuestActivityNavigationTest {
    @Test
    fun importedGuestUsesManifestProcessAndRoundTripsAnActivityResultThroughHostStubs() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val engine = HostOrchestrator(context)
        for (old in engine.listSpaces().filter { it.name == "Activity navigation fixture" }) {
            val apps = engine.listInstalled(old.id)
            if (apps.all { it.packageName == instrumentation.context.packageName }) {
                for (app in apps) engine.uninstall(AppHandle(old.id, app.packageName), false)
                engine.deleteSpace(old.id)
            }
        }
        val space = engine.createSpace("Activity navigation fixture")
        val installed = engine.installApks(space, listOf(Uri.fromFile(File(instrumentation.context.applicationInfo.sourceDir))))
        // Open the exported home screen explicitly, then use its real launch button.
        // The unexported process stubs must only be started by the host itself.
        val monitor = instrumentation.addMonitor(MainActivity::class.java.name, null, false)
        val command = "am start -W -n ${context.packageName}/dev.vhyng.virtualengine.MainActivity"
        android.os.ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command),
        ).use { it.readBytes() }
        val home = instrumentation.waitForMonitorWithTimeout(monitor, 10_000)
        instrumentation.removeMonitor(monitor)
        assertTrue("The exported host home screen must become available", home != null)
        instrumentation.runOnMainSync {
            home.findViewById<android.widget.Button>(R.id.launchAppButton).performClick()
        }
        val deadline = System.currentTimeMillis() + 30_000
        var passed = false
        while (System.currentTimeMillis() < deadline) {
            val root = instrumentation.uiAutomation.rootInActiveWindow
            if (root?.packageName?.toString() == context.packageName && containsResult(root)) {
                passed = true
                break
            }
            Thread.sleep(100)
        }
        assertTrue("Guest must return its original Intent payload and result within a host-owned window", passed)
        val duplicate = runCatching { engine.prepareLaunch(AppHandle(space, installed.packageName)) }.exceptionOrNull()
        assertTrue("Renaming the guest process must not release its live slot", duplicate is EngineException)
        assertEquals(EngineErrorCode.CONFLICT, (duplicate as EngineException).code)
        // The fixture finishes itself; wait for its process death before releasing its own space.
        Thread.sleep(3_000)
        engine.uninstall(AppHandle(space, installed.packageName), false)
        engine.deleteSpace(space)
    }

    private fun containsResult(node: AccessibilityNodeInfo): Boolean {
        if (node.text?.toString() == "fixture-result-ok") return true
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            if (containsResult(child)) return true
        }
        return false
    }
}
