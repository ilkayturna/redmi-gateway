package com.ilkay.redmigateway.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteCallPushModeTest {

    @Test
    fun localWifiAddressKeepsVoipPush() {
        assertEquals(
            IncomingCallPushMode.VOIP,
            decideIncomingCallPushMode(
                localAddresses = listOf("192.168.1.111"),
                voipReady = true,
                alertsReady = true,
            )
        )
    }

    @Test
    fun hotspotOrVpnAddressKeepsVoipPush() {
        assertEquals(
            IncomingCallPushMode.VOIP,
            decideIncomingCallPushMode(
                localAddresses = listOf("100.64.12.34"),
                voipReady = true,
                alertsReady = true,
            )
        )
        assertEquals(
            IncomingCallPushMode.VOIP,
            decideIncomingCallPushMode(
                localAddresses = listOf("192.168.43.1", "100.64.12.34"),
                voipReady = true,
                alertsReady = false,
            )
        )
    }

    @Test
    fun pureMobileDataSendsHonestRemoteAlertInsteadOfDoomedVoip() {
        assertEquals(
            IncomingCallPushMode.REMOTE_ALERT,
            decideIncomingCallPushMode(
                localAddresses = emptyList(),
                voipReady = true,
                alertsReady = true,
            )
        )
    }

    @Test
    fun pureMobileDataWithoutAlertTokenNeverFallsBackToDoomedVoip() {
        assertEquals(
            IncomingCallPushMode.NONE,
            decideIncomingCallPushMode(
                localAddresses = emptyList(),
                voipReady = true,
                alertsReady = false,
            )
        )
    }

    @Test
    fun localAddressWithoutVoipTokenReturnsNone() {
        assertEquals(
            IncomingCallPushMode.NONE,
            decideIncomingCallPushMode(
                localAddresses = listOf("192.168.1.50"),
                voipReady = false,
                alertsReady = true,
            )
        )
    }

    @Test
    fun remoteCallCollapseIdAndBodyFollowContract() {
        assertEquals("ring-abc-123", remoteCallCollapseId("abc-123"))
        val longId = "x".repeat(100)
        assertTrue(remoteCallCollapseId(longId).length <= 64)
        assertTrue(remoteCallCollapseId(longId).startsWith("ring-"))
        assertEquals("Redmi'ye arama geliyor (farklı ağ — buradan yanıtlanamaz)", REMOTE_CALL_ALERT_BODY)
    }

    @Test
    fun wakeMissingSocketRefusesIdleCallsByDefault() {
        assertFalse(CallWakePush.wakeMissingSocket())
        assertFalse(CallWakePush.wakeMissingSocket(urgent = false))
        assertFalse(CallWakePush.wakeMissingSocket(urgent = false, bypassBackoff = true))
    }

    @Test
    fun audioTransferWakeBypassesLongBackoffWithShortAntiSpamFloor() {
        val now = 100_000L
        val farBackoff = now + 900_000L // 15-min journal/call backoff active

        // Non-urgent always blocked even if bypassBackoff=true
        assertFalse(canSendSocketWake(urgent = false, bypassBackoff = true, nowMs = now, notBeforeMs = 0L, lastTransferAtMs = 0L))

        // Normal urgent wake respects backoff
        assertFalse(canSendSocketWake(urgent = true, bypassBackoff = false, nowMs = now, notBeforeMs = farBackoff, lastTransferAtMs = 0L))
        assertTrue(canSendSocketWake(urgent = true, bypassBackoff = false, nowMs = farBackoff, notBeforeMs = farBackoff, lastTransferAtMs = 0L))

        // Explicit audio-transfer tap bypasses the 15-min backoff immediately
        assertTrue(canSendSocketWake(urgent = true, bypassBackoff = true, nowMs = now, notBeforeMs = farBackoff, lastTransferAtMs = 0L))

        // Rapid double-tap inside TRANSFER_WAKE_FLOOR_MS is suppressed, then allowed again after floor
        assertFalse(canSendSocketWake(urgent = true, bypassBackoff = true, nowMs = now + TRANSFER_WAKE_FLOOR_MS - 1, notBeforeMs = farBackoff, lastTransferAtMs = now))
        assertTrue(canSendSocketWake(urgent = true, bypassBackoff = true, nowMs = now + TRANSFER_WAKE_FLOOR_MS, notBeforeMs = farBackoff, lastTransferAtMs = now))
    }
}
