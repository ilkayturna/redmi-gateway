package com.ilkay.redmigateway.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallWakePolicyTest {
    private val started = 1_000_000L

    // The regression the user hit: a thirty second window went dark while the iPhone was still
    // waking, and it only connected at 58 seconds.
    @Test fun theBeaconOutlivesTheOldThirtySecondWindow() {
        assertTrue(CallWakePolicy.outgoingAsksForWake(true, false, started, started + 30_000))
        assertTrue(CallWakePolicy.outgoingAsksForWake(true, false, started, started + 58_000))
        assertTrue(CallWakePolicy.outgoingAsksForWake(true, false, started, started + 120_000))
    }

    // Catches the beacon burning for a call that ended or for an iPhone that already answered.
    @Test fun aCallThatIsOverOrAlreadyLinkedStopsAsking() {
        assertFalse(CallWakePolicy.outgoingAsksForWake(false, false, started, started + 10_000))
        assertFalse(CallWakePolicy.outgoingAsksForWake(true, true, started, started + 10_000))
    }

    // Catches a stuck call state keeping the radio lit forever.
    @Test fun theGuardClosesAVeryLongCall() {
        assertTrue(CallWakePolicy.outgoingAsksForWake(true, false, started, started + CallWakePolicy.WAKE_MAX_MS - 1))
        assertFalse(CallWakePolicy.outgoingAsksForWake(true, false, started, started + CallWakePolicy.WAKE_MAX_MS))
    }

    // Catches a call that was never added from starting a wake window out of nowhere.
    @Test fun aCallWithoutAStartTimeDoesNotAsk() {
        assertFalse(CallWakePolicy.outgoingAsksForWake(true, false, 0L, started))
    }

    @Test fun outgoingBeaconStepsDownAfterSixtySeconds() {
        assertEquals(
            CallWakePolicy.BeaconProfile.HIGH_URGENCY,
            CallWakePolicy.beaconProfile(
                ringingHere = false, outgoingHere = true, transferring = false, pulsing = false,
                outgoingAgeMs = 0L
            )
        )
        assertEquals(
            CallWakePolicy.BeaconProfile.HIGH_URGENCY,
            CallWakePolicy.beaconProfile(
                ringingHere = false, outgoingHere = true, transferring = false, pulsing = false,
                outgoingAgeMs = CallWakePolicy.OUTGOING_FAST_MS - 1
            )
        )
        assertEquals(
            CallWakePolicy.BeaconProfile.LOW_POWER,
            CallWakePolicy.beaconProfile(
                ringingHere = false, outgoingHere = true, transferring = false, pulsing = false,
                outgoingAgeMs = CallWakePolicy.OUTGOING_FAST_MS
            )
        )
        assertEquals(
            CallWakePolicy.BeaconProfile.LOW_POWER,
            CallWakePolicy.beaconProfile(
                ringingHere = false, outgoingHere = true, transferring = false, pulsing = false,
                outgoingAgeMs = CallWakePolicy.WAKE_MAX_MS - 1
            )
        )
        assertEquals(CallWakePolicy.BEACON_CHECK_FAST_MS, CallWakePolicy.beaconCheckIntervalMs(CallWakePolicy.BeaconProfile.HIGH_URGENCY))
        assertEquals(CallWakePolicy.BEACON_CHECK_SLOW_MS, CallWakePolicy.beaconCheckIntervalMs(CallWakePolicy.BeaconProfile.LOW_POWER))
    }

    @Test fun ringingTransferAndNewsPulseStayHighUrgency() {
        assertEquals(
            CallWakePolicy.BeaconProfile.HIGH_URGENCY,
            CallWakePolicy.beaconProfile(ringingHere = true, outgoingHere = false, transferring = false, pulsing = false, outgoingAgeMs = 0L)
        )
        assertEquals(
            CallWakePolicy.BeaconProfile.HIGH_URGENCY,
            CallWakePolicy.beaconProfile(ringingHere = false, outgoingHere = true, transferring = true, pulsing = false, outgoingAgeMs = 120_000L)
        )
        assertEquals(
            CallWakePolicy.BeaconProfile.HIGH_URGENCY,
            CallWakePolicy.beaconProfile(ringingHere = false, outgoingHere = false, transferring = false, pulsing = true, outgoingAgeMs = 0L)
        )
        assertEquals(
            CallWakePolicy.BeaconProfile.OFF,
            CallWakePolicy.beaconProfile(ringingHere = false, outgoingHere = false, transferring = false, pulsing = false, outgoingAgeMs = 0L)
        )
    }

    @Test fun idleBluetoothLinkedPhoneIsNotWoken() {
        assertFalse(
            CallWakePolicy.needsSocketWake(
                hasLiveCall = false,
                hasWaitingCall = false,
                transferWakeActive = false,
                hasUndeliveredJournal = false,
            )
        )
    }

    @Test fun urgentReasonsStillWakeBluetoothLinkedPhone() {
        assertTrue(CallWakePolicy.needsSocketWake(hasLiveCall = true, hasWaitingCall = false, transferWakeActive = false, hasUndeliveredJournal = false))
        assertTrue(CallWakePolicy.needsSocketWake(hasLiveCall = false, hasWaitingCall = true, transferWakeActive = false, hasUndeliveredJournal = false))
        assertTrue(CallWakePolicy.needsSocketWake(hasLiveCall = false, hasWaitingCall = false, transferWakeActive = true, hasUndeliveredJournal = false))
        assertTrue(CallWakePolicy.needsSocketWake(hasLiveCall = false, hasWaitingCall = false, transferWakeActive = false, hasUndeliveredJournal = true))
    }

    @Test fun undeliveredJournalDeltaIsBoundedAndClearsOnceDelivered() {
        assertFalse(CallWakePolicy.hasUndeliveredJournalDelta(0L, 0L, 0L, 0L, 0))
        assertTrue(CallWakePolicy.hasUndeliveredJournalDelta(5L, 4L, 0L, 0L, 0))
        assertTrue(CallWakePolicy.hasUndeliveredJournalDelta(0L, 0L, 10L, 9L, 1))
        // Delivered over WebSocket -> no wake needed
        assertFalse(CallWakePolicy.hasUndeliveredJournalDelta(5L, 5L, 10L, 10L, 0))
        // Bounded attempts so an ignored phone in a pocket does not wake 24/7
        assertFalse(CallWakePolicy.hasUndeliveredJournalDelta(5L, 4L, 10L, 9L, CallWakePolicy.MAX_JOURNAL_NUDGES))
    }

    @Test fun socketHealthyThresholdResetsBackoffOnlyAfterSustainedLink() {
        assertFalse(CallWakePolicy.isSocketHealthy(healthySinceMs = null, hasSocket = true, nowMs = 100_000L))
        assertFalse(CallWakePolicy.isSocketHealthy(healthySinceMs = 10_000L, hasSocket = false, nowMs = 100_000L))
        // Brief iOS background suspension (~50ms..59.999s) must not reset backoff
        assertFalse(CallWakePolicy.isSocketHealthy(healthySinceMs = 10_000L, hasSocket = true, nowMs = 69_999L))
        // Sustained 60s socket resets backoff
        assertTrue(CallWakePolicy.isSocketHealthy(healthySinceMs = 10_000L, hasSocket = true, nowMs = 70_000L))
    }
}
