package dev.vhyng.virtualengine.runtime

import dev.vhyng.virtualengine.runtime.GuestServiceResolver.Declared
import dev.vhyng.virtualengine.runtime.GuestServiceResolver.Resolution
import kotlin.test.assertEquals
import org.junit.Test

class GuestServiceResolverTest {
    private val guest = "org.example.guest"
    private val process = "org.example.guest"
    private val declared = listOf(
        Declared("org.example.guest.Upload", null, true),
        Declared("org.example.guest.Disabled", null, false),
        Declared("org.example.guest.Remote", "org.example.guest:remote", true),
        Declared("org.example.guest.Aliasable", null, true),
    )

    private fun resolve(
        className: String?,
        packageName: String? = guest,
        enabled: (String, Boolean) -> Boolean = { _, manifest -> manifest },
    ): Resolution = GuestServiceResolver.resolve(
        packageName,
        className,
        guestPackage = guest,
        currentProcess = process,
        declared = declared,
        enabled = enabled,
    )

    @Test
    fun anExplicitDeclaredAndEnabledServiceIsAllowed() {
        assertEquals(
            Resolution.Allowed("org.example.guest.Upload"),
            resolve("org.example.guest.Upload"),
        )
    }

    @Test
    fun anImplicitIntentHasNoVirtualResolutionPath() {
        assertEquals(Resolution.NotExplicit, resolve(null))
    }

    @Test
    fun aServiceOfAnotherPackageStaysARealSystemCall() {
        assertEquals(
            Resolution.ForeignPackage,
            resolve("com.example.other.Service", packageName = "com.example.other"),
        )
    }

    @Test
    fun anUndeclaredServiceFailsInsteadOfBeingForwarded() {
        assertEquals(Resolution.NotDeclared, resolve("org.example.guest.Missing"))
    }

    @Test
    fun aManifestDisabledServiceCanBeEnabledByGuestSettings() {
        assertEquals(Resolution.Disabled, resolve("org.example.guest.Disabled"))
        assertEquals(
            Resolution.Allowed("org.example.guest.Disabled"),
            resolve("org.example.guest.Disabled") { name, _ -> name.endsWith("Disabled") },
        )
    }

    @Test
    fun aServiceDeclaredForAnotherGuestProcessIsNotStartedHere() {
        assertEquals(
            Resolution.ForeignProcess("org.example.guest:remote"),
            resolve("org.example.guest.Remote"),
        )
    }
}
