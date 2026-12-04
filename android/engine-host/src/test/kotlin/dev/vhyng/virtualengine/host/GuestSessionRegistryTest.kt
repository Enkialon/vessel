package dev.vhyng.virtualengine.host

import dev.vhyng.virtualengine.host.session.GuestSessionRegistry
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class GuestSessionRegistryTest {
    private var now = 1_000L
    private val registry = GuestSessionRegistry(handoverMs = 3_000, finishMs = 800) { now }

    @Test
    fun sameProcessClaimIsIdempotent() {
        val first = assertIs<GuestSessionRegistry.Claim.Created>(registry.claim(1, 7, pid = 100))
        assertTrue(registry.setPayload(1, 7, 100, "payload"))
        val again = assertIs<GuestSessionRegistry.Claim.Repeated>(registry.claim(1, 7, pid = 100))
        assertEquals("payload", again.payload)
        assertEquals(first.session.pid, again.session.pid)
    }

    @Test
    fun aSecondProcessCannotClaimTheSameGeneration() {
        registry.claim(1, 7, pid = 100)
        assertIs<GuestSessionRegistry.Claim.Conflict>(registry.claim(1, 7, pid = 200))
    }

    @Test
    fun aNewGenerationCannotClaimASlotThatIsStillOccupied() {
        registry.claim(1, 7, pid = 100)
        assertIs<GuestSessionRegistry.Claim.Conflict>(registry.claim(1, 8, pid = 100))
    }

    @Test
    fun rotationRemountsInsideTheHandoverWindow() {
        registry.claim(1, 7, pid = 100)
        registry.mount(1, 7, 100, instance = 1)
        registry.unmount(1, 7, 100, instance = 1, finishing = false)
        now += 2_000
        assertTrue(registry.expired().isEmpty(), "the window is still open")

        registry.mount(1, 7, 100, instance = 2)
        now += 10_000
        assertTrue(registry.expired().isEmpty(), "a mount cancels the pending stop")
        assertTrue(registry.session(1, 7, 100)?.isMounted == true)
    }

    @Test
    fun handoverTimeoutHandsTheSessionToTheServiceOnce() {
        registry.claim(1, 7, pid = 100)
        registry.mount(1, 7, 100, instance = 1)
        registry.unmount(1, 7, 100, instance = 1, finishing = false)
        now += 3_001
        val expired = registry.expired()
        assertEquals(listOf(100), expired.map { it.pid })
        val session = expired.single()
        registry.markStopping(session)
        assertTrue(registry.expired().isEmpty(), "an accepted stop is sent once")
        assertIs<GuestSessionRegistry.Claim.Conflict>(registry.claim(1, 7, 100))
        assertIs<GuestSessionRegistry.Claim.Conflict>(registry.claim(1, 8, 200))
        assertFalse(registry.mount(1, 7, 100, instance = 2))
        assertEquals(session, registry.session(1, 7, 100))
        registry.remove(1, 7, 100)
        assertIs<GuestSessionRegistry.Claim.Created>(registry.claim(1, 8, 200))
    }

    @Test
    fun aStaleUnmountDoesNotDetachANewerInstance() {
        registry.claim(1, 7, pid = 100)
        registry.mount(1, 7, 100, instance = 1)
        registry.mount(1, 7, 100, instance = 2)
        registry.unmount(1, 7, 100, instance = 1, finishing = true)
        assertTrue(registry.session(1, 7, 100)?.isMounted == true)
        val next = registry.session(1, 7, 100)
        assertTrue(next!!.mounts.contains(2))
    }

    @Test
    fun aFinishingActivityCannotEndASessionAnotherInstanceStillUses() {
        registry.claim(1, 7, pid = 100)
        registry.mount(1, 7, 100, instance = 1)
        registry.mount(1, 7, 100, instance = 2)
        registry.unmount(1, 7, 100, instance = 1, finishing = true)
        // Instance 2 is still mounted (it is the successor that was just launched).
        assertFalse(registry.requestStop(1, 7, 100))
        now += 10_000
        assertTrue(registry.expired().isEmpty())
    }

    @Test
    fun finishingWithoutSuccessorUsesTheShortWindow() {
        registry.claim(1, 7, pid = 100)
        registry.mount(1, 7, 100, instance = 1)
        registry.unmount(1, 7, 100, instance = 1, finishing = true)
        now += 801
        assertEquals(1, registry.expired().size)
    }

    @Test
    fun aLateCallbackFromThePreviousGenerationIsIgnored() {
        registry.claim(1, 7, pid = 100)
        registry.mount(1, 7, 100, instance = 1)
        registry.unmount(1, 7, 100, instance = 1, finishing = true)
        now += 10_000
        registry.markStopping(registry.expired().single())
        registry.remove(1, 7, 100)

        registry.claim(1, 8, pid = 200)
        registry.mount(1, 8, 200, instance = 3)
        // Old generation teardown arrives after the new lease started.
        assertFalse(registry.unmount(1, 7, 100, instance = 1, finishing = true))
        assertFalse(registry.requestStop(1, 7, 100))
        assertNull(registry.remove(1, 7, 100))
        now += 10_000
        assertTrue(registry.expired().isEmpty())
        assertTrue(registry.session(1, 8, 200)?.isMounted == true)
    }

    @Test
    fun aFailedPayloadCanBeRetried() {
        registry.claim(1, 7, pid = 100)
        registry.discard(1, 7, 100)
        assertIs<GuestSessionRegistry.Claim.Created>(registry.claim(1, 7, pid = 100))
    }

    @Test
    fun aStartedComponentKeepsTheProcessAliveAfterTheUiIsGone() {
        registry.claim(1, 7, pid = 100)
        registry.mount(1, 7, 100, instance = 1)
        registry.setComponents(1, 7, 100, running = true)
        registry.unmount(1, 7, 100, instance = 1, finishing = true)
        assertFalse(registry.requestStop(1, 7, 100))
        now += 10_000
        assertTrue(registry.expired().isEmpty(), "a started Service still needs the process")
    }

    @Test
    fun stoppingTheLastComponentOpensTheIdleWindow() {
        registry.claim(1, 7, pid = 100)
        registry.mount(1, 7, 100, instance = 1)
        registry.setComponents(1, 7, 100, running = true)
        registry.unmount(1, 7, 100, instance = 1, finishing = true)
        now += 10_000
        assertTrue(registry.expired().isEmpty())

        registry.setComponents(1, 7, 100, running = false)
        now += 801
        assertEquals(1, registry.expired().size)
    }

    @Test
    fun aComponentStartingInsideTheHandoverWindowCancelsTheStop() {
        registry.claim(1, 7, pid = 100)
        registry.mount(1, 7, 100, instance = 1)
        registry.unmount(1, 7, 100, instance = 1, finishing = true)
        registry.setComponents(1, 7, 100, running = true)
        now += 10_000
        assertTrue(registry.expired().isEmpty())
    }
}
