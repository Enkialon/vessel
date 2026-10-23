package dev.vhyng.virtualengine

import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeScreenTest {
    @Test
    fun homeShowsCoreVersionFromNativeHandshake() {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        val deadline = System.currentTimeMillis() + 10_000
        var text = ""
        while (System.currentTimeMillis() < deadline) {
            scenario.onActivity { activity ->
                text = activity.findViewById<TextView>(R.id.handshakeText).text.toString()
            }
            if (text.contains("0.1.0") && text.contains("arm64-v8a")) {
                break
            }
            Thread.sleep(100)
        }
        assertTrue(text, text.contains("0.1.0") && text.contains("arm64-v8a"))
        scenario.close()
    }
}
