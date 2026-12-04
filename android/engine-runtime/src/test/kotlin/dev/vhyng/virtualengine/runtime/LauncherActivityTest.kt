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

    @Test
    fun mainAndLauncherInSeparateFiltersDoNotMarkTheComponentAsALauncher() {
        val xml = """
            <manifest package="org.example.app"><application>
              <activity android:name=".Split">
                <intent-filter>
                  <action android:name="android.intent.action.MAIN" />
                </intent-filter>
                <intent-filter>
                  <category android:name="android.intent.category.LAUNCHER" />
                </intent-filter>
              </activity>
              <activity android:name=".Main">
                <intent-filter>
                  <action android:name="android.intent.action.MAIN" />
                  <category android:name="android.intent.category.LAUNCHER" />
                </intent-filter>
              </activity>
            </application></manifest>
        """.trimIndent()
        assertEquals("org.example.app.Main", LauncherActivity.fromManifest(xml))
        assertEquals(setOf("org.example.app.Main"), LauncherActivity.launcherNamesFromManifest(xml))
    }

    @Test
    fun theFirstEnabledLauncherInManifestOrderWins() {
        val xml = """
            <manifest package="org.example.app"><application>
              <activity android:name=".First">
                <intent-filter>
                  <action android:name="android.intent.action.MAIN" />
                  <category android:name="android.intent.category.LAUNCHER" />
                </intent-filter>
              </activity>
              <activity android:name=".Second">
                <intent-filter>
                  <action android:name="android.intent.action.MAIN" />
                  <category android:name="android.intent.category.LAUNCHER" />
                </intent-filter>
              </activity>
            </application></manifest>
        """.trimIndent()
        assertEquals("org.example.app.First", LauncherActivity.fromManifest(xml))
        assertEquals(
            listOf("org.example.app.First", "org.example.app.Second"),
            LauncherActivity.launcherNamesFromManifest(xml).toList(),
        )
    }

    @Test
    fun aDisabledLauncherIsSkippedUnlessOverridden() {
        val xml = """
            <manifest package="org.example.app"><application>
              <activity android:name=".Icon" android:enabled="false">
                <intent-filter>
                  <action android:name="android.intent.action.MAIN" />
                  <category android:name="android.intent.category.LAUNCHER" />
                </intent-filter>
              </activity>
              <activity android:name=".Main">
                <intent-filter>
                  <action android:name="android.intent.action.MAIN" />
                  <category android:name="android.intent.category.LAUNCHER" />
                </intent-filter>
              </activity>
            </application></manifest>
        """.trimIndent()
        assertEquals("org.example.app.Main", LauncherActivity.fromManifest(xml))
        assertEquals(
            "org.example.app.Icon",
            LauncherActivity.fromManifest(xml) { name, enabled ->
                enabled || name == "org.example.app.Icon"
            },
        )
    }

    @Test
    fun noLauncherFallsBackToTheFirstEnabledComponentAsBefore() {
        val xml = """
            <manifest package="org.example.app"><application>
              <activity android:name=".First" />
              <activity android:name=".Second" />
            </application></manifest>
        """.trimIndent()
        assertEquals("org.example.app.First", LauncherActivity.fromManifest(xml))
        assertEquals(emptySet(), LauncherActivity.launcherNamesFromManifest(xml))
    }

    @Test
    fun structureIsParsedFromXmlInsteadOfSearchingTheComponentText() {
        val xml = """
            <manifest package="org.example.app"><application>
              <activity android:name=".Decoy">
                <meta-data android:name="android.intent.action.MAIN" android:value="android.intent.category.LAUNCHER" />
              </activity>
              <activity android:name=".Main">
                <intent-filter>
                  <action android:name="android.intent.action.MAIN" />
                  <category android:name="android.intent.category.LAUNCHER" />
                </intent-filter>
              </activity>
            </application></manifest>
        """.trimIndent()
        assertEquals("org.example.app.Main", LauncherActivity.fromManifest(xml))
    }
}
