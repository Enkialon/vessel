package dev.vhyng.virtualengine

import android.app.Application
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import dev.vhyng.virtualengine.api.EngineErrorCode
import dev.vhyng.virtualengine.api.EngineException
import dev.vhyng.virtualengine.fixtures.FixtureService
import dev.vhyng.virtualengine.runtime.ArchiveComponents
import dev.vhyng.virtualengine.runtime.GuestContext
import dev.vhyng.virtualengine.runtime.GuestServices
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Generic fixture: a Service declared by the guest APK, started and stopped in-process. */
class GuestServicesTest {
    private lateinit var fixture: File
    private lateinit var guest: GuestContext

    @Before
    fun setUp() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.context
        fixture = File(context.cacheDir, "guest-services-${System.nanoTime()}").apply { mkdirs() }
        val apk = File(context.applicationInfo.sourceDir)
        val archive = ArchiveComponents.load(apk, context.packageManager)
        guest = GuestContext(
            base = context,
            guestPackage = archive.packageName,
            archivePath = apk.path,
            dataDir = fixture,
            filesDir = File(fixture, "files"),
            cacheDir = File(fixture, "cache"),
            databasesDir = File(fixture, "databases"),
            prefsDir = File(fixture, "prefs"),
            guestResources = context.resources,
            guestClassLoader = context.classLoader,
        ).apply {
            guestApplication = context.applicationContext as Application
        }
        GuestServices.install(archive, "fixture")
        FixtureService.reset()
    }

    @After
    fun tearDown() {
        GuestServices.stop(guest, fixtureIntent())
        fixture.deleteRecursively()
    }

    @Test
    fun onCreateAndRepeatedStartHavePlatformSemantics() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        GuestServices.start(guest, fixtureIntent().putExtra("extra", "one"))
        instrumentation.waitForIdleSync()
        assertEquals(1, FixtureService.CREATED.get())
        assertEquals(1, FixtureService.STARTED.get())
        assertEquals("one", FixtureService.lastExtra)
        assertTrue(GuestServices.hasRunning())

        GuestServices.start(guest, fixtureIntent().putExtra("extra", "two"))
        instrumentation.waitForIdleSync()
        // A repeated start delivers onStartCommand again without a second instance.
        assertEquals(1, FixtureService.CREATED.get())
        assertEquals(2, FixtureService.STARTED.get())
        assertEquals("two", FixtureService.lastExtra)
    }

    @Test
    fun stopDestroysOnceAndAnIdleStopReturnsFalse() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        GuestServices.start(guest, fixtureIntent())
        instrumentation.waitForIdleSync()
        assertTrue(GuestServices.stop(guest, fixtureIntent()))
        instrumentation.waitForIdleSync()
        assertFalse(GuestServices.hasRunning())
        assertFalse(GuestServices.stop(guest, fixtureIntent()))
        assertEquals(1, FixtureService.DESTROYED.get())
    }

    @Test
    fun anUndeclaredOrImplicitServiceFailsExplicitly() {
        val undeclared = Intent()
            .setClassName(guest.packageName, "org.example.guest.MissingService")
        assertUnsupported { GuestServices.start(guest, undeclared) }

        val implicit = Intent("org.example.guest.START").setPackage(guest.packageName)
        assertUnsupported { GuestServices.start(guest, implicit) }
    }

    private fun assertUnsupported(block: () -> Unit) {
        try {
            block()
        } catch (error: EngineException) {
            assertEquals(EngineErrorCode.UNSUPPORTED, error.code)
            return
        }
        throw AssertionError("expected UNSUPPORTED")
    }

    private fun fixtureIntent(): Intent = Intent()
        .setClassName(guest.packageName, FixtureService::class.java.name)
}
