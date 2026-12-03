package dev.vhyng.virtualengine.runtime

import kotlin.test.assertEquals
import org.junit.Test

class LauncherActivityTest {
    @Test
    fun virtualEnabledStateCanEnableAManifestDisabledAlias() {
        val xml = """
            <manifest package="org.example.guest"><application>
              <activity android:name=".Setup" />
              <activity android:name=".Main" />
              <activity-alias android:name=".Icon" android:enabled="false" android:targetActivity=".Main">
                <intent-filter>
                  <action android:name="android.intent.action.MAIN" />
                  <category android:name="android.intent.category.LAUNCHER" />
                </intent-filter>
              </activity-alias>
            </application></manifest>
        """.trimIndent()
        assertEquals("org.example.guest.Main", LauncherActivity.fromManifest(xml) { name, enabled ->
            enabled || name == "org.example.guest.Icon"
        })
        assertEquals(setOf("org.example.guest.Icon"), LauncherActivity.launcherNamesFromManifest(xml))
    }

    @Test
    fun enabledLauncherAliasLoadsItsTargetInsteadOfTheAliasClass() {
        val xml = """
            <manifest package="org.example.guest"><application>
              <activity android:name=".Setup" />
              <activity android:name=".Main" />
              <activity-alias android:name=".DisabledIcon" android:enabled="false" android:targetActivity=".Other">
                <intent-filter>
                  <action android:name="android.intent.action.MAIN" />
                  <category android:name="android.intent.category.LAUNCHER" />
                </intent-filter>
              </activity-alias>
              <activity-alias android:name=".Icon" android:targetActivity=".Main">
                <intent-filter>
                  <action android:name="android.intent.action.MAIN" />
                  <category android:name="android.intent.category.LAUNCHER" />
                </intent-filter>
              </activity-alias>
            </application></manifest>
        """.trimIndent()
        assertEquals("org.example.guest.Main", LauncherActivity.fromManifest(xml))
    }

    @Test
    fun selfClosingActivityDoesNotAbsorbTheNextLauncherFilter() {
        val xml = """
            <manifest package="org.example.guest"><application>
              <activity android:name=".Increase" />
              <activity android:name=".Main">
                <intent-filter>
                  <action android:name="android.intent.action.MAIN" />
                  <category android:name="android.intent.category.LAUNCHER" />
                </intent-filter>
              </activity>
            </application></manifest>
        """.trimIndent()
        assertEquals("org.example.guest.Main", LauncherActivity.fromManifest(xml))
        assertEquals(setOf("org.example.guest.Main"), LauncherActivity.launcherNamesFromManifest(xml))
    }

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
