package dev.vhyng.virtualengine

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import dev.vhyng.virtualengine.runtime.GuestActivityBridge
import org.junit.Assert.*
import org.junit.Test

class GuestActivityResultTest {
    @Test
    fun platformDispatcherUsesGuestClassLoaderAndNeverRetriesCallbackFailures() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val host = instrumentation.targetContext
        instrumentation.runOnMainSync {
            var calls = 0
            var shouldThrow = false
            val expected = IllegalStateException("fixture callback failure")
            val guest = object : Activity() {
                override fun getClassLoader(): ClassLoader = host.classLoader
                override fun getComponentName() = ComponentName(host, MainActivity::class.java)
                override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
                    calls++
                    assertEquals(41, requestCode)
                    assertEquals(RESULT_OK, resultCode)
                    assertSame(classLoader, data!!.extras!!.classLoader)
                    if (shouldThrow) throw expected
                }
            }
            val data = Intent().putExtra("value", "fixture")
            GuestActivityBridge.activityResult(guest, 41, Activity.RESULT_OK, data)
            assertEquals(1, calls)
            shouldThrow = true
            val failure = assertThrows(IllegalStateException::class.java) {
                GuestActivityBridge.activityResult(guest, 41, Activity.RESULT_OK, data)
            }
            assertSame(expected, failure)
            assertEquals(2, calls)
        }
    }
}
