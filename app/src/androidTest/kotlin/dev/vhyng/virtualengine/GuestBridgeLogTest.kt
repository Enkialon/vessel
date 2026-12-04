package dev.vhyng.virtualengine

import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import dev.vhyng.virtualengine.api.EngineErrorCode
import dev.vhyng.virtualengine.api.EngineException
import dev.vhyng.virtualengine.runtime.ComponentGateway
import dev.vhyng.virtualengine.runtime.GuestBridgeLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GuestBridgeLogTest {
    @Test
    fun repeatedCaughtFailuresLeaveOneSessionEventWithStackFrames() {
        val generation = SystemClock.elapsedRealtimeNanos()
        val pid = Process.myPid()
        GuestBridgeLog.configure(slot = 1, generation = generation, debuggable = true)
        try {
            repeat(2) {
                val error = runCatching { ComponentGateway.queryProvider() }.exceptionOrNull()
                assertEquals(EngineErrorCode.UNSUPPORTED, (error as EngineException).code)
            }
        } finally {
            GuestBridgeLog.configure(slot = 1, generation = generation, debuggable = false)
        }

        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val command = "logcat -d --pid=$pid -b main -v brief -s VirtualEngine:W"
        val logs = ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }
        val session = "event=guest_bridge slot=1 generation=$generation pid=$pid"
        val events = logs.lineSequence().filter { session in it }.toList()
        assertEquals(1, events.size)
        assertTrue("operation=gateway.queryProvider result=unsupported" in events.single())
        assertTrue("ComponentGateway.queryProvider" in logs.substringAfter(session))
    }
}
