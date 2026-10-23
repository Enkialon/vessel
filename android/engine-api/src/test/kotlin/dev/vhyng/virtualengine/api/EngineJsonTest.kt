package dev.vhyng.virtualengine.api

import kotlin.test.assertEquals
import kotlin.test.assertFails
import org.junit.Test

class EngineJsonTest {
    @Test
    fun decodesHandshakeContract() {
        val identity = EngineJson.decodeIdentity(
            """
            {"coreVersion":"0.1.0","abi":"arm64-v8a","capabilities":["handshake","structured-errors"],"primaryBackend":"USERLAND_VIRTUAL","backends":[{"backend":"USERLAND_VIRTUAL","status":"SCAFFOLD","reason":"scaffold"},{"backend":"SYSTEM_PROFILE","status":"RESERVED","reason":"reserved"}]}
            """.trim(),
        )
        assertEquals("0.1.0", identity.coreVersion)
        assertEquals(RuntimeBackend.USERLAND_VIRTUAL, identity.primaryBackend)
        assertEquals(CapabilityStatus.RESERVED, identity.backends[1].status)
    }

    @Test
    fun rejectsUnknownFields() {
        assertFails {
            EngineJson.decodeIdentity(
                """
                {"coreVersion":"0.1.0","abi":"arm64-v8a","capabilities":[],"primaryBackend":"USERLAND_VIRTUAL","backends":[],"extra":true}
                """.trim(),
            )
        }
    }

    @Test
    fun wireCodesRoundTrip() {
        assertEquals(EngineErrorCode.NATIVE_PANIC, EngineErrorCode.fromWire("NATIVE_PANIC"))
        assertEquals(EngineErrorCode.NOT_FOUND, EngineErrorCode.fromWire("NOT_FOUND"))
        assertEquals(EngineErrorCode.CONFLICT, EngineErrorCode.fromWire("CONFLICT"))
        assertEquals(null, EngineErrorCode.fromWire("OK"))
    }

    @Test
    fun decodesSpaceList() {
        val spaces = EngineJson.decodeSpaces(
            """[{"id":2,"name":"空间 A","state":"ACTIVE"}]""",
        )
        assertEquals(2L, spaces.single().id)
        assertEquals("空间 A", spaces.single().name)
    }
}
