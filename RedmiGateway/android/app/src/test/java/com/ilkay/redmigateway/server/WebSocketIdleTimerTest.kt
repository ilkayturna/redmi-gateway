package com.ilkay.redmigateway.server

import org.junit.Assert.assertEquals
import org.junit.Test

class WebSocketIdleTimerTest {

    @Test
    fun idleServerWithZeroClientsDisablesConnectionLostTimer() {
        assertEquals(0, desiredConnectionLostTimeoutSec(0))
        assertEquals(0, desiredConnectionLostTimeoutSec(-1))
    }

    @Test
    fun connectedClientEnablesDeadClientDetection() {
        assertEquals(
            GatewayWebSocketServer.ACTIVE_CONNECTION_LOST_TIMEOUT_SEC,
            desiredConnectionLostTimeoutSec(1)
        )
        assertEquals(
            GatewayWebSocketServer.ACTIVE_CONNECTION_LOST_TIMEOUT_SEC,
            desiredConnectionLostTimeoutSec(3)
        )
        assertEquals(60, desiredConnectionLostTimeoutSec(1))
    }
}
