package com.ilkay.redmigateway.telecom

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class CallUiStateTest {

    @Before
    fun setUp() {
        CallUiState.clearMinimized()
    }

    @After
    fun tearDown() {
        CallUiState.clearMinimized()
    }

    @Test
    fun newCallAutoOpensUntilMarkedMinimized() {
        assertTrue(CallUiState.shouldAutoOpen("call-1"))
        CallUiState.markMinimized("call-1")
        assertFalse(CallUiState.shouldAutoOpen("call-1"))
        // A different call still auto-opens even if the previous call was minimized
        assertTrue(CallUiState.shouldAutoOpen("call-2"))

        CallUiState.clearMinimized()
        assertNull(CallUiState.minimizedCallId)
        assertTrue(CallUiState.shouldAutoOpen("call-1"))
    }

    @Test
    fun blankOrNoneCallIdsNeverAutoOpenOrMinimize() {
        assertFalse(CallUiState.shouldAutoOpen(null))
        assertFalse(CallUiState.shouldAutoOpen(""))
        assertFalse(CallUiState.shouldAutoOpen("none"))

        CallUiState.markMinimized("none")
        assertNull(CallUiState.minimizedCallId)
        CallUiState.markMinimized("")
        assertNull(CallUiState.minimizedCallId)
    }

    @Test
    fun highVisibilityPreservesPocketDarkRuleWhileUpgradingScreenOn() {
        // Pocket-dark rule: screen OFF and Redmi not ringing -> quiet channel (false)
        assertFalse(shouldUseHighVisibilityCallNotification("ringing", redmiRinging = false, screenInteractive = false))
        // Screen ALREADY ON (phone in hand) while ringing -> high visibility (true)
        assertTrue(shouldUseHighVisibilityCallNotification("ringing", redmiRinging = false, screenInteractive = true))
        // Redmi ringing itself -> high visibility (true)
        assertTrue(shouldUseHighVisibilityCallNotification("ringing", redmiRinging = true, screenInteractive = false))
        // Non-ringing states stay on quiet channel
        assertFalse(shouldUseHighVisibilityCallNotification("active", redmiRinging = false, screenInteractive = true))
        assertFalse(shouldUseHighVisibilityCallNotification("dialing", redmiRinging = false, screenInteractive = true))
    }

    @Test
    fun screenWakeLaunchesCallScreenSafelyAndRespectsMinimizedState() {
        // Ringing on locked keyguard -> launch CallActivity
        assertTrue(shouldLaunchCallOnScreenWake("ringing", "c1", keyguardLocked = true, audioOnRedmi = true))
        // Ringing on unlocked screen -> heads-up banner handles it (no jarring takeover)
        assertFalse(shouldLaunchCallOnScreenWake("ringing", "c1", keyguardLocked = false, audioOnRedmi = true))

        // Active call on locked keyguard or with audio on Redmi -> launch CallActivity
        assertTrue(shouldLaunchCallOnScreenWake("active", "c1", keyguardLocked = true, audioOnRedmi = false))
        assertTrue(shouldLaunchCallOnScreenWake("active", "c1", keyguardLocked = false, audioOnRedmi = true))
        assertTrue(shouldLaunchCallOnScreenWake("dialing", "c1", keyguardLocked = false, audioOnRedmi = true))
        // Active call on iPhone while Redmi unlocked (e.g. Maps in hand) -> do not hijack
        assertFalse(shouldLaunchCallOnScreenWake("active", "c1", keyguardLocked = false, audioOnRedmi = false))

        // Minimized call stays minimized on screen wake
        CallUiState.markMinimized("c1")
        assertFalse(shouldLaunchCallOnScreenWake("active", "c1", keyguardLocked = true, audioOnRedmi = true))
        assertFalse(shouldLaunchCallOnScreenWake("ringing", "c1", keyguardLocked = true, audioOnRedmi = true))
    }
}
