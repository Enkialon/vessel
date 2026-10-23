package dev.vhyng.virtualengine.runtime

import dev.vhyng.virtualengine.api.EngineErrorCode
import dev.vhyng.virtualengine.api.EngineException
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

class GuestLoadGateTest {
    @Test
    fun statusNamesCooperativeEntryAndKeepsStandardActivityClosed() {
        val status = GuestLoadGate.status()
        assertTrue(status.contains("合作式入口"))
        assertTrue(status.contains("标准 Activity"))
    }

    @Test
    fun refuseToLoadDoesNotTouchThePath() {
        val path = "/tmp/virtual-engine-m0-should-not-exist.apk"
        val error = assertFailsWith<EngineException> { GuestLoadGate.refuseToLoad(path) }
        assertEquals(EngineErrorCode.UNSUPPORTED, error.code)
        assertFalse(File(path).exists())
    }
}
