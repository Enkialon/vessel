package dev.vhyng.virtualengine.runtime

import kotlin.test.assertEquals
import org.junit.Test

class LauncherActivityTest {
    @Test
    fun launcherIntentWinsOverTheFirstActivity() {
        val xml = """
            <manifest package="org.example.app">
              <application>
                <activity android:name=".Setup">
                  <intent-filter>
                    <action android:name="android.intent.action.VIEW" />
                  </intent-filter>
                </activity>
                <activity android:name=".Main">
                  <intent-filter>
                    <action android:name="android.intent.action.MAIN" />
                    <category android:name="android.intent.category.LAUNCHER" />
                  </intent-filter>
                </activity>
              </application>
            </manifest>
        """.trimIndent()
        assertEquals("org.example.app.Main", LauncherActivity.fromManifest(xml))
    }
}
