package dev.vhyng.virtualengine.runtime

import dev.vhyng.virtualengine.api.EngineErrorCode
import dev.vhyng.virtualengine.api.EngineException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.junit.Test

class ComponentGatewayTest {
    @Test
    fun undeclaredComponentsStayUnsupported() {
        listOf(
            { ComponentGateway.startService() },
            { ComponentGateway.bindService() },
            { ComponentGateway.sendBroadcast() },
            { ComponentGateway.queryProvider() },
            { ComponentGateway.scheduleAlarm() },
        ).forEach { call ->
            val error = assertFailsWith<EngineException> { call() }
            assertEquals(EngineErrorCode.UNSUPPORTED, error.code)
        }
    }
}
