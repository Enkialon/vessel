package dev.vhyng.virtualengine.host

import dev.vhyng.virtualengine.api.EngineErrorCode
import dev.vhyng.virtualengine.api.EngineException
import dev.vhyng.virtualengine.api.ProbeKind
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Test

class HostOrchestratorTest {
    @Test
    fun handshakeParsesNativeJson() = runBlocking {
        val engine = orchestrator(handshake = SAMPLE)
        val identity = engine.handshake()
        assertEquals("0.1.0", identity.coreVersion)
        assertEquals("arm64-v8a", identity.abi)
    }

    @Test
    fun malformedHandshakeIsInternal() = runBlocking {
        val error = assertFailsWith<EngineException> {
            orchestrator(handshake = "not-json").handshake()
        }
        assertEquals(EngineErrorCode.INTERNAL, error.code)
    }

    @Test
    fun panicProbeKeepsNativePanic() = runBlocking {
        val error = assertFailsWith<EngineException> {
            orchestrator(probe = { throw NativeEngineException("NATIVE_PANIC|rust panic captured at jni boundary") })
                .probeNative(ProbeKind.PANIC)
        }
        assertEquals(EngineErrorCode.NATIVE_PANIC, error.code)
    }

    @Test
    fun emptyInstallIsInvalidAndReadsStayDelegated() = runBlocking {
        val engine = orchestrator()
        assertEquals(11L, engine.createSpace("A"))
        assertEquals(emptyList(), engine.listInstalled(11L))
        assertEquals(false, engine.releaseLease(0, 1))
        assertEquals(
            EngineErrorCode.INVALID_ARGUMENT,
            assertFailsWith<EngineException> { engine.installApks(11L, emptyList()) }.code,
        )
    }

    private fun orchestrator(
        handshake: String = SAMPLE,
        probe: (String) -> String = { "ok" },
    ): HostOrchestrator {
        val gateway = object : NativeGateway {
            override fun handshakeJson(): String = handshake

            override fun probe(kind: String): String = probe(kind)

            override fun createSpace(name: String): Long = 11L

            override fun listSpacesJson(): String = "[]"

            override fun deleteSpace(spaceId: Long) = Unit

            override fun listInstalledJson(spaceId: Long): String = "[]"

            override fun releaseLease(slotId: Int, generation: Long): Boolean = false
        }
        return HostOrchestrator(gateway, Dispatchers.Unconfined, log = { _, _ -> })
    }

    private companion object {
        const val SAMPLE =
            """{"coreVersion":"0.1.0","abi":"arm64-v8a","capabilities":["handshake"],"primaryBackend":"USERLAND_VIRTUAL","backends":[{"backend":"USERLAND_VIRTUAL","status":"SCAFFOLD","reason":"scaffold"},{"backend":"SYSTEM_PROFILE","status":"RESERVED","reason":"reserved"}]}"""
    }
}
