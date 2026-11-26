package com.ilkay.redmigateway.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartHotspotPowerTest {

    @Test
    fun tickerStopsWhenOnValidatedWifiWithoutHotspot() {
        assertFalse(shouldRunHotspotTicker(enabled = true, wifi = true, hotspot = false, trying = false))
        assertFalse(shouldRunHotspotTicker(enabled = false, wifi = false, hotspot = true, trying = false))
    }

    @Test
    fun tickerRunsWhenWifiLostOrHotspotActiveOrTrying() {
        assertTrue(shouldRunHotspotTicker(enabled = true, wifi = false, hotspot = false, trying = false))
        assertTrue(shouldRunHotspotTicker(enabled = true, wifi = false, hotspot = true, trying = false))
        assertTrue(shouldRunHotspotTicker(enabled = true, wifi = true, hotspot = true, trying = false))
        assertTrue(shouldRunHotspotTicker(enabled = true, wifi = true, hotspot = false, trying = true))
    }

    @Test
    fun scanIntervalBacksOffProgressively60To120To180() {
        assertEquals(60_000L, scanIntervalMs(clientConnected = false, consecutiveMisses = 0))
        assertEquals(120_000L, scanIntervalMs(clientConnected = false, consecutiveMisses = 1))
        assertEquals(180_000L, scanIntervalMs(clientConnected = false, consecutiveMisses = 2))
        assertEquals(180_000L, scanIntervalMs(clientConnected = false, consecutiveMisses = 10))
    }

    @Test
    fun scanIntervalPreservesSlowerInitialClientCadenceAndBacksOff() {
        assertEquals(90_000L, scanIntervalMs(clientConnected = true, consecutiveMisses = 0))
        assertEquals(120_000L, scanIntervalMs(clientConnected = true, consecutiveMisses = 1))
        assertEquals(180_000L, scanIntervalMs(clientConnected = true, consecutiveMisses = 2))
    }

    @Test
    fun scanMissCountGrowsWhenStationaryAndResetsOnMovement() {
        val cafeAps = setOf("aa:bb:cc:01", "aa:bb:cc:02", "aa:bb:cc:03")
        val sameCafeAps = setOf("aa:bb:cc:01", "aa:bb:cc:02", "aa:bb:cc:04")
        val streetAps = setOf("11:22:33:01", "11:22:33:02", "11:22:33:03")

        assertFalse(scanEnvironmentChanged(cafeAps, sameCafeAps))
        assertTrue(scanEnvironmentChanged(cafeAps, streetAps))

        var misses = nextScanMissCount(0, emptySet(), cafeAps)
        assertEquals(1, misses)
        misses = nextScanMissCount(misses, cafeAps, sameCafeAps)
        assertEquals(2, misses)
        misses = nextScanMissCount(misses, sameCafeAps, sameCafeAps)
        assertEquals(2, misses)

        // Moving to a new neighborhood resets backoff back to 60s cadence
        misses = nextScanMissCount(misses, sameCafeAps, streetAps)
        assertEquals(0, misses)
    }

    @Test
    fun rule3InCallGuardCatchesAllLiveAndWaitingCalls() {
        assertFalse(isInCallState(callLive = false, callState = "idle", waitingCallId = null))
        assertFalse(isInCallState(callLive = false, callState = "disconnected", waitingCallId = null))
        assertTrue(isInCallState(callLive = true, callState = "idle", waitingCallId = null))
        assertTrue(isInCallState(callLive = false, callState = "ringing", waitingCallId = null))
        assertTrue(isInCallState(callLive = false, callState = "active", waitingCallId = null))
        assertTrue(isInCallState(callLive = false, callState = "dialing", waitingCallId = null))
        assertTrue(isInCallState(callLive = false, callState = "holding", waitingCallId = null))
        assertTrue(isInCallState(callLive = false, callState = "idle", waitingCallId = "w-1"))
    }

    @Test
    fun hotspotRestarterBackoffGrowsAndResets() {
        val backoff = HotspotRetryBackoff()
        assertTrue(backoff.canAttempt(1_000L))

        assertEquals(30_000L, backoff.onFailure(1_000L))
        assertFalse(backoff.canAttempt(30_999L))
        assertTrue(backoff.canAttempt(31_000L))

        assertEquals(60_000L, backoff.onFailure(31_000L))
        assertFalse(backoff.canAttempt(90_999L))
        assertTrue(backoff.canAttempt(91_000L))

        assertEquals(120_000L, backoff.onFailure(91_000L))
        assertEquals(300_000L, backoff.onFailure(211_000L))
        assertEquals(300_000L, backoff.onFailure(511_000L))
        assertEquals(5, backoff.failureCount)

        backoff.onSuccess()
        assertEquals(0, backoff.failureCount)
        assertTrue(backoff.canAttempt(511_001L))

        backoff.onFailure(600_000L)
        backoff.reset()
        assertEquals(0, backoff.failureCount)
        assertTrue(backoff.canAttempt(600_001L))
    }
}
