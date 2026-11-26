package com.ilkay.redmigateway.ui

import com.ilkay.redmigateway.audio.CallAudioRelay
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallActivityStateTest {

    @Test
    fun keepScreenOnClearedForIphoneAndRestoredForRedmi() {
        assertFalse(shouldKeepScreenOn(CallAudioRelay.Owner.IPHONE))
        assertTrue(shouldKeepScreenOn(CallAudioRelay.Owner.REDMI))
        assertTrue(shouldKeepScreenOn(CallAudioRelay.Owner.PREPARING_IPHONE))
    }

    @Test
    fun proximityLockHeldOnlyWhenNearWithoutSpeakerDuringLiveCall() {
        for (state in listOf("ringing", "active", "dialing", "connecting", "holding")) {
            assertTrue("expected hold for $state", shouldHoldProximityLock(isNear = true, isSpeakerOn = false, callState = state))
            assertFalse("speaker should disable proximity for $state", shouldHoldProximityLock(isNear = true, isSpeakerOn = true, callState = state))
            assertFalse("far should disable proximity for $state", shouldHoldProximityLock(isNear = false, isSpeakerOn = false, callState = state))
        }
        assertFalse(shouldHoldProximityLock(isNear = true, isSpeakerOn = false, callState = "idle"))
        assertFalse(shouldHoldProximityLock(isNear = true, isSpeakerOn = false, callState = "disconnected"))
    }

    @Test
    fun muteStateSyncsOnSameCallAndResetsAcrossCalls() {
        // Same call on Redmi reflects system mic mute
        assertTrue(resolveMuteState(CallAudioRelay.Owner.REDMI, systemMicMuted = true, callChanged = false))
        assertFalse(resolveMuteState(CallAudioRelay.Owner.REDMI, systemMicMuted = false, callChanged = false))

        // Switching to a new call resets stale mute flag
        assertFalse(resolveMuteState(CallAudioRelay.Owner.REDMI, systemMicMuted = true, callChanged = true))

        // While iPhone owns call audio, Redmi UI mute flag stays false
        assertFalse(resolveMuteState(CallAudioRelay.Owner.IPHONE, systemMicMuted = true, callChanged = false))
        assertFalse(resolveMuteState(CallAudioRelay.Owner.PREPARING_IPHONE, systemMicMuted = true, callChanged = false))
    }
}
