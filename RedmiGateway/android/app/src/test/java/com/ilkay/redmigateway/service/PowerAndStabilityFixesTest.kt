package com.ilkay.redmigateway.service

import android.net.NetworkCapabilities
import com.ilkay.redmigateway.ble.CallWakePolicy
import com.ilkay.redmigateway.ble.ReconnectPulsePolicy
import com.ilkay.redmigateway.discovery.NsdDiscoveryManager
import com.ilkay.redmigateway.discovery.shouldPropagateIpChange
import com.ilkay.redmigateway.push.executeWithEarlyWakeRelease
import com.ilkay.redmigateway.push.shouldBypassSocketWakeBackoff
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests covering all 6 non-audio power and stability fixes plus adversarial regression cases.
 */
class PowerAndStabilityFixesTest {

    // ---- Fix (a): CallWakePolicy + CallWakePush suppress wake loops on Redmi-owned active calls ----

    @Test
    fun activeRedmiCallSuppressesBleNudgeAndSilentPushBypass() {
        assertFalse(
            CallWakePolicy.needsSocketWake(
                hasLiveCall = true,
                hasWaitingCall = false,
                transferWakeActive = false,
                hasUndeliveredJournal = false,
                audioOnRedmi = true,
                isIncomingRinging = false,
            )
        )
        assertFalse(
            shouldBypassSocketWakeBackoff(
                transferActive = false,
                hasLiveCall = true,
                hasWaitingCall = false,
                audioOnRedmi = true,
                isIncomingRinging = false,
            )
        )
    }

    @Test
    fun transferIncomingWaitingAndIphoneOwnedCallsPreserveImmediateWake() {
        // Manual "iPhone'a aktar" (transferWakeActive = true) MUST wake even when owner is currently REDMI
        assertTrue(
            CallWakePolicy.needsSocketWake(
                hasLiveCall = true,
                hasWaitingCall = false,
                transferWakeActive = true,
                hasUndeliveredJournal = false,
                audioOnRedmi = true,
                isIncomingRinging = false,
            )
        )
        assertTrue(
            shouldBypassSocketWakeBackoff(
                transferActive = true,
                hasLiveCall = true,
                hasWaitingCall = false,
                audioOnRedmi = true,
                isIncomingRinging = false,
            )
        )

        // Incoming ringing call MUST wake even while owner starts as REDMI
        assertTrue(
            CallWakePolicy.needsSocketWake(
                hasLiveCall = true,
                hasWaitingCall = false,
                transferWakeActive = false,
                hasUndeliveredJournal = false,
                audioOnRedmi = true,
                isIncomingRinging = true,
            )
        )
        assertTrue(
            shouldBypassSocketWakeBackoff(
                transferActive = false,
                hasLiveCall = true,
                hasWaitingCall = false,
                audioOnRedmi = true,
                isIncomingRinging = true,
            )
        )

        // Waiting call during an active Redmi call MUST still wake
        assertTrue(
            CallWakePolicy.needsSocketWake(
                hasLiveCall = true,
                hasWaitingCall = true,
                transferWakeActive = false,
                hasUndeliveredJournal = false,
                audioOnRedmi = true,
                isIncomingRinging = false,
            )
        )
        assertTrue(
            shouldBypassSocketWakeBackoff(
                transferActive = false,
                hasLiveCall = true,
                hasWaitingCall = true,
                audioOnRedmi = true,
                isIncomingRinging = false,
            )
        )

        // IPHONE / PREPARING_IPHONE ownership (audioOnRedmi = false) MUST still wake
        assertTrue(
            CallWakePolicy.needsSocketWake(
                hasLiveCall = true,
                hasWaitingCall = false,
                transferWakeActive = false,
                hasUndeliveredJournal = false,
                audioOnRedmi = false,
                isIncomingRinging = false,
            )
        )
        assertTrue(
            shouldBypassSocketWakeBackoff(
                transferActive = false,
                hasLiveCall = true,
                hasWaitingCall = false,
                audioOnRedmi = false,
                isIncomingRinging = false,
            )
        )
    }

    // ---- Fix (b): ReconnectPulsePolicy overnight cap and immediate reset ----

    @Test
    fun overnightIdleReconnectPulsesCapAtLimitAndResetOnCallOrHealthyLink() {
        assertTrue(ReconnectPulsePolicy.shouldScheduleIdlePulse(0, hasActiveCall = false))
        assertTrue(ReconnectPulsePolicy.shouldScheduleIdlePulse(ReconnectPulsePolicy.MAX_IDLE_PULSES - 1, hasActiveCall = false))
        assertFalse(ReconnectPulsePolicy.shouldScheduleIdlePulse(ReconnectPulsePolicy.MAX_IDLE_PULSES, hasActiveCall = false))
        assertFalse(ReconnectPulsePolicy.shouldScheduleIdlePulse(ReconnectPulsePolicy.MAX_IDLE_PULSES + 5, hasActiveCall = false))

        // Active call bypasses idle cap and resetCount() restores fresh budget
        assertTrue(ReconnectPulsePolicy.shouldScheduleIdlePulse(ReconnectPulsePolicy.MAX_IDLE_PULSES + 5, hasActiveCall = true))
        assertEquals(0, ReconnectPulsePolicy.resetCount())
        assertTrue(ReconnectPulsePolicy.shouldScheduleIdlePulse(ReconnectPulsePolicy.resetCount(), hasActiveCall = false))

        // Healthy link disconnect (>= LINK_HEALTHY_MS) resets count back under cap
        val (resetPulses, delay) = ReconnectPulsePolicy.afterLinkEnds(
            heldMs = ReconnectPulsePolicy.LINK_HEALTHY_MS,
            pulses = ReconnectPulsePolicy.MAX_IDLE_PULSES,
        )
        assertEquals(0, resetPulses)
        assertEquals(ReconnectPulsePolicy.GRACE_MS, delay)
        assertTrue(ReconnectPulsePolicy.shouldScheduleIdlePulse(resetPulses))
    }

    // ---- Fix (c): ShortWake idempotent early release + PushNotifier exception/async release ----

    private class FakeWakeHolder : ShortWake.WakeLockHolder {
        var acquires = 0
        var releases = 0
        var lastAcquireMs = 0L
        override fun acquire(ms: Long) {
            acquires++
            lastAcquireMs = ms
        }
        override fun release() {
            releases++
        }
    }

    @Test
    fun shortWakeReleaseIsIdempotentAndHandlesOverlappingRequests() {
        var now = 1_000L
        val holder = FakeWakeHolder()
        val wake = ShortWake("TestWake", clock = { now }, holder = holder)

        // Release when never acquired is a safe no-op
        wake.release()
        assertEquals(0, holder.releases)
        assertFalse(wake.isHeld)

        // Overlapping acquires hold lock until the last request releases
        wake.stayAwakeFor(10_000L)
        now += 1_000L
        wake.stayAwakeFor(10_000L)
        assertTrue(wake.isHeld)
        assertEquals(2, holder.acquires)

        wake.release()
        assertTrue(wake.isHeld)
        assertEquals(0, holder.releases)

        wake.release()
        assertFalse(wake.isHeld)
        assertEquals(1, holder.releases)

        // Repeated release is idempotent
        wake.release()
        wake.release()
        assertEquals(1, holder.releases)
    }

    @Test
    fun pushNotifierReleasesWakeOnEarlySkipExceptionAndAsyncCompletion() {
        var now = 5_000L
        val holder = FakeWakeHolder()
        val wake = ShortWake("PushFallbackTest", clock = { now }, holder = holder)

        // 1. Early skip (e.g. already delivered over WS): released immediately
        wake.stayAwakeFor(10_000L)
        executeWithEarlyWakeRelease(wake) { false }
        assertFalse(wake.isHeld)
        assertEquals(1, holder.releases)

        // 2. Synchronous exception inside work: released immediately in finally
        now += 100L
        wake.stayAwakeFor(10_000L)
        var caught = false
        try {
            executeWithEarlyWakeRelease(wake) { throw IllegalStateException("boom") }
        } catch (_: IllegalStateException) {
            caught = true
        }
        assertTrue(caught)
        assertFalse(wake.isHeld)
        assertEquals(2, holder.releases)

        // 3. Async push dispatch: held until callback invokes onComplete(), and double onComplete is safe
        now += 100L
        wake.stayAwakeFor(10_000L)
        var capturedDone: (() -> Unit)? = null
        executeWithEarlyWakeRelease(wake) { onComplete ->
            capturedDone = onComplete
            true
        }
        assertTrue(wake.isHeld)
        assertEquals(2, holder.releases)

        capturedDone!!.invoke()
        assertFalse(wake.isHeld)
        assertEquals(3, holder.releases)
        capturedDone!!.invoke()
        assertEquals(3, holder.releases)
    }

    // ---- Fix (d): SmartHotspot pauses ticker when wifi_on == 0 and avoids hotspot when iPhone absent ----

    @Test
    fun smartHotspotPausesTickerWhenWifiToggleOffAndRearmsWhenOn() {
        assertFalse(
            shouldRunHotspotTicker(
                enabled = true,
                wifi = false,
                hotspot = true,
                trying = false,
                wifiToggleOn = false,
                iphoneReachable = true,
                inCall = false,
            )
        )
        assertFalse(
            shouldRunHotspotTicker(
                enabled = true,
                wifi = false,
                hotspot = false,
                trying = false,
                wifiToggleOn = false,
                iphoneReachable = true,
                inCall = false,
            )
        )
        // Re-arms immediately once wifi_on == 1
        assertTrue(
            shouldRunHotspotTicker(
                enabled = true,
                wifi = false,
                hotspot = true,
                trying = false,
                wifiToggleOn = true,
                iphoneReachable = true,
                inCall = false,
            )
        )
    }

    @Test
    fun smartHotspotDoesNotStartHotspotWhenIphoneAbsentUnlessInCall() {
        assertEquals(
            HotspotAction.NONE,
            decideHotspotAction(
                enabled = true,
                wifi = false,
                hotspot = false,
                inCall = false,
                wifiStableMs = 0L,
                lostForMs = SmartHotspot.LOST_MS + 10_000L,
                iphoneReachable = false,
            )
        )
        assertFalse(
            shouldRunHotspotTicker(
                enabled = true,
                wifi = false,
                hotspot = false,
                trying = false,
                wifiToggleOn = true,
                iphoneReachable = false,
                inCall = false,
            )
        )
        // Starts immediately when iPhone is reachable
        assertEquals(
            HotspotAction.START_HOTSPOT,
            decideHotspotAction(
                enabled = true,
                wifi = false,
                hotspot = false,
                inCall = false,
                wifiStableMs = 0L,
                lostForMs = SmartHotspot.LOST_MS,
                iphoneReachable = true,
            )
        )
        // Starts during an active call even if iPhone link dropped first
        assertEquals(
            HotspotAction.START_HOTSPOT,
            decideHotspotAction(
                enabled = true,
                wifi = false,
                hotspot = false,
                inCall = true,
                wifiStableMs = 0L,
                lostForMs = SmartHotspot.LOST_MS,
                iphoneReachable = false,
            )
        )
    }

    // ---- Fix (e): GatewayService foreground notification screen-off dedup & coalescing ----

    @Test
    fun gatewayNotificationDefersCosmeticChangesWhileScreenOffAndPostsCallFlipsImmediately() {
        // Identical content -> SKIP regardless of screen state
        assertEquals(
            NotificationPostAction.SKIP,
            decideNotificationPost(
                text = "iPhone bağlı",
                inCall = false,
                lastPostedText = "iPhone bağlı",
                lastPostedInCall = false,
                elapsedSinceLastPostMs = 60_000L,
                minIntervalMs = 15_000L,
                screenInteractive = true,
            )
        )
        // Screen off + cosmetic status flip -> DEFER_UNTIL_SCREEN_ON
        assertEquals(
            NotificationPostAction.DEFER_UNTIL_SCREEN_ON,
            decideNotificationPost(
                text = "iPhone uyuyor (Bluetooth)",
                inCall = false,
                lastPostedText = "iPhone bağlı",
                lastPostedInCall = false,
                elapsedSinceLastPostMs = 60_000L,
                minIntervalMs = 15_000L,
                screenInteractive = false,
            )
        )
        // Screen off + in-call state flip -> POST_NOW immediately
        assertEquals(
            NotificationPostAction.POST_NOW,
            decideNotificationPost(
                text = "Görüşme sesi iPhone'da",
                inCall = true,
                lastPostedText = "iPhone bağlı",
                lastPostedInCall = false,
                elapsedSinceLastPostMs = 1_000L,
                minIntervalMs = 15_000L,
                screenInteractive = false,
            )
        )
        // Screen turns back on with stale notification -> POST_NOW
        assertEquals(
            NotificationPostAction.POST_NOW,
            decideNotificationPost(
                text = "iPhone uyuyor (Bluetooth)",
                inCall = false,
                lastPostedText = "iPhone bağlı",
                lastPostedInCall = false,
                elapsedSinceLastPostMs = 60_000L,
                minIntervalMs = 15_000L,
                screenInteractive = true,
            )
        )
        // Screen on inside min interval -> DEFER_INTERVAL
        assertEquals(
            NotificationPostAction.DEFER_INTERVAL,
            decideNotificationPost(
                text = "iPhone uyuyor (Bluetooth)",
                inCall = false,
                lastPostedText = "iPhone bağlı",
                lastPostedInCall = false,
                elapsedSinceLastPostMs = 3_000L,
                minIntervalMs = 15_000L,
                screenInteractive = true,
            )
        )
    }

    // ---- Fix (f): NsdDiscoveryManager requires TRANSPORT_WIFI ----

    @Test
    fun nsdDiscoveryNetworkFilterRequiresWifiTransportAndRejectsCellularOnly() {
        val transportsAdded = mutableListOf<Int>()
        val capabilitiesAdded = mutableListOf<Int>()
        NsdDiscoveryManager.WIFI_NETWORK_FILTER.applyTo(
            addTransport = { transportsAdded += it },
            addCapability = { capabilitiesAdded += it },
        )
        assertEquals(listOf(NetworkCapabilities.TRANSPORT_WIFI), transportsAdded)
        assertEquals(listOf(NetworkCapabilities.NET_CAPABILITY_INTERNET), capabilitiesAdded)

        assertTrue(
            NsdDiscoveryManager.WIFI_NETWORK_FILTER.matches(
                transports = setOf(NetworkCapabilities.TRANSPORT_WIFI),
                capabilities = setOf(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            )
        )
        // Cellular/IMS transitions without TRANSPORT_WIFI must NOT match
        assertFalse(
            NsdDiscoveryManager.WIFI_NETWORK_FILTER.matches(
                transports = setOf(NetworkCapabilities.TRANSPORT_CELLULAR),
                capabilities = setOf(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            )
        )
    }

    // ---- Package 3 polish: Active Redmi call + undelivered journal & SoftAP IP/NSD propagation ----

    @Test
    fun activeRedmiCallWithUndeliveredJournalWakesWithinBudgetWithoutBackoffBypass() {
        val journalPending = CallWakePolicy.hasUndeliveredJournalDelta(
            pendingCallSeq = 0L,
            deliveredCallSeq = 0L,
            pendingSmsSeq = 5L,
            deliveredSmsSeq = 4L,
            journalNudgeAttempts = 0,
        )
        assertTrue(journalPending)
        // Undelivered journal delta during an active Redmi-owned call MUST still wake iPhone
        assertTrue(
            CallWakePolicy.needsSocketWake(
                hasLiveCall = true,
                hasWaitingCall = false,
                transferWakeActive = false,
                hasUndeliveredJournal = journalPending,
                audioOnRedmi = true,
                isIncomingRinging = false,
            )
        )
        // Must NOT bypass exponential silent-push backoff into a 4s loop while audio stays on Redmi
        assertFalse(
            shouldBypassSocketWakeBackoff(
                transferActive = false,
                hasLiveCall = true,
                hasWaitingCall = false,
                audioOnRedmi = true,
                isIncomingRinging = false,
            )
        )
        // Once journal nudge budget is exhausted, wake stops instead of looping on the active call
        val journalExhausted = CallWakePolicy.hasUndeliveredJournalDelta(
            pendingCallSeq = 0L,
            deliveredCallSeq = 0L,
            pendingSmsSeq = 5L,
            deliveredSmsSeq = 4L,
            journalNudgeAttempts = CallWakePolicy.MAX_JOURNAL_NUDGES,
        )
        assertFalse(journalExhausted)
        assertFalse(
            CallWakePolicy.needsSocketWake(
                hasLiveCall = true,
                hasWaitingCall = false,
                transferWakeActive = false,
                hasUndeliveredJournal = journalExhausted,
                audioOnRedmi = true,
                isIncomingRinging = false,
            )
        )
    }

    @Test
    fun softApStateTransitionsPropagateHotspotIpAndNsdWhileCellularRemainsIgnored() {
        // Cellular/IMS without Wi-Fi remains excluded by NsdDiscoveryManager's NetworkRequest filter
        assertFalse(
            NsdDiscoveryManager.WIFI_NETWORK_FILTER.matches(
                transports = setOf(NetworkCapabilities.TRANSPORT_CELLULAR),
                capabilities = setOf(
                    NetworkCapabilities.NET_CAPABILITY_INTERNET,
                    NetworkCapabilities.NET_CAPABILITY_IMS,
                ),
            )
        )

        // Only terminal SoftAP states (ENABLED / DISABLED) trigger IP + NSD refresh
        assertTrue(shouldRefreshNetworkForWifiApState(WIFI_AP_STATE_ENABLED))
        assertTrue(shouldRefreshNetworkForWifiApState(WIFI_AP_STATE_DISABLED))
        assertFalse(shouldRefreshNetworkForWifiApState(WIFI_AP_STATE_DISABLING))
        assertFalse(shouldRefreshNetworkForWifiApState(WIFI_AP_STATE_ENABLING))
        assertFalse(shouldRefreshNetworkForWifiApState(WIFI_AP_STATE_FAILED))
        assertFalse(shouldRefreshNetworkForWifiApState(-1))

        val propagatedIps = mutableListOf<String>()
        val nsdTriggers = mutableListOf<String>()

        // SoftAP enabled propagates hotspot IP to BLE and triggers NSD refresh
        assertTrue(
            handleWifiApStateChange(
                apState = WIFI_AP_STATE_ENABLED,
                resolveIp = { "192.168.43.1" },
                updateActiveIp = { propagatedIps += it },
                refreshNsd = { nsdTriggers += it },
            )
        )
        assertEquals(listOf("192.168.43.1"), propagatedIps)
        assertEquals(listOf("hotspot enabled"), nsdTriggers)

        // SoftAP disabled skips BLE IP update when no LAN IP exists, but still refreshes NSD
        assertTrue(
            handleWifiApStateChange(
                apState = WIFI_AP_STATE_DISABLED,
                resolveIp = { null },
                updateActiveIp = { propagatedIps += it },
                refreshNsd = { nsdTriggers += it },
            )
        )
        assertEquals(listOf("192.168.43.1"), propagatedIps)
        assertEquals(listOf("hotspot enabled", "hotspot disabled"), nsdTriggers)

        // Transient SoftAP states do not bounce BLE or NSD
        assertFalse(
            handleWifiApStateChange(
                apState = WIFI_AP_STATE_ENABLING,
                resolveIp = { "192.168.43.1" },
                updateActiveIp = { propagatedIps += it },
                refreshNsd = { nsdTriggers += it },
            )
        )
        assertEquals(listOf("192.168.43.1"), propagatedIps)
        assertEquals(listOf("hotspot enabled", "hotspot disabled"), nsdTriggers)

        // NSD IP-change guard detects Wi-Fi <-> SoftAP transitions and stays idempotent on follow-up
        assertTrue(shouldPropagateIpChange(null, "192.168.43.1"))
        assertTrue(shouldPropagateIpChange("192.168.1.111", "192.168.43.1"))
        assertFalse(shouldPropagateIpChange("192.168.43.1", "192.168.43.1"))
        assertTrue(shouldPropagateIpChange("192.168.43.1", null))
        assertFalse(shouldPropagateIpChange(null, null))
    }
}
