package com.ilkay.redmigateway.push

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.ilkay.redmigateway.service.GatewayService
import org.json.JSONObject

/**
 * Asks a sleeping iPhone to wake up for a live call.
 *
 * Two paths reach it. The region beacon is the fast one, but iOS alone decides when it scans, and
 * a measured call proved it can take most of a minute; a silent push is handed to the system and
 * wakes the app in the background (no banner, no CallKit screen), after which the app opens the
 * control socket within a couple of seconds. The push carries no number and no name, only that a
 * call is waiting, and a call never spends more than two of them.
 *
 * Nothing is sent while no call is live or while a control socket already exists, so the user's
 * data allowance is only touched when the call audio genuinely needs the iPhone.
 */
object CallWakePush {
    private const val TAG = "CallWakePush"
    private val liveStates = setOf("dialing", "connecting", "active", "ringing")
    private val throttle = WakePushThrottle()
    private val handler = Handler(Looper.getMainLooper())

    private val retry = Runnable { sendIfDue() }
    @Volatile private var pendingCallId: String? = null

    /** Silent pushes sent since the app started. */
    val sent: Int get() = throttle.total

    /** How long ago the last silent push went out, -1 when none has. */
    val lastPushAgoMs: Long
        get() = if (throttle.lastAt == 0L) -1L else SystemClock.elapsedRealtime() - throttle.lastAt

    /**
     * Called for every call state change. Sends the first silent push of the call when the iPhone
     * has no control socket, and schedules the single retry ten seconds later.
     */
    fun onCallState(callId: String, state: String, direction: String?) {
        handler.removeCallbacks(retry)
        if (callId.isBlank()) return
        if (state !in liveStates) {
            pendingCallId = null
            return
        }
        if (GatewayService.authenticatedClientCount() > 0) {
            // The iPhone is already reachable: the beacon and the socket are enough.
            pendingCallId = null
            return
        }
        pendingCallId = callId
        sendIfDue()
        handler.postDelayed(retry, WakePushThrottle.RETRY_AFTER_MS)
    }

    /** The control socket opened, so nothing needs waking any more. */
    fun onControlLinkUp() {
        handler.removeCallbacks(retry)
        pendingCallId = null
        // Deliberately does NOT reset the idle backoff. Measured on the device: the iPhone opens
        // the socket, authenticates, and iOS suspends it again about fifty milliseconds later, so
        // resetting here turned the idle wake into a push every fifteen seconds. The backoff is
        // only cleared once a socket has actually stayed up, which noteSocketHealthy does.
    }

    /**
     * Called once a control socket has stayed up long enough to count as recovered, so the idle
     * backoff can start from scratch again.
     */
    fun noteSocketHealthy() {
        if (socketWakeCount > 0) Log.i(TAG, "Socket stayed up after $socketWakeCount wake(s)")
        socketWakeCount = 0
        socketWakeNotBefore = 0L
        lastTransferWakeAt = 0L
    }

    private var socketWakeCount = 0
    private var socketWakeNotBefore = 0L
    private var lastTransferWakeAt = 0L

    /**
     * Ask a Bluetooth-reachable but socket-less iPhone to open its control socket.
     *
     * Idle Bluetooth-linked phones intentionally close their WebSocket in the background (healthy
     * sleep state), so this refuses to push unless [urgent] is true (live/waiting call, pending
     * audio transfer, or genuinely undelivered journal delta).
     *
     * @param urgent true only when something active actually needs the control socket right now
     * @param bypassBackoff true for user-initiated "iPhone'a aktar" audio transfers, which bypass
     *                      the long journal/call backoff subject only to [TRANSFER_WAKE_FLOOR_MS]
     * @return true when a push actually went out, so the caller can log what happened rather than
     *         assume it did.
     */
    fun wakeMissingSocket(urgent: Boolean = false, bypassBackoff: Boolean = false): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (!canSendSocketWake(urgent, bypassBackoff, now, socketWakeNotBefore, lastTransferWakeAt)) return false
        if (GatewayService.authenticatedClientCount() > 0) return false
        val callId = if (bypassBackoff) {
            lastTransferWakeAt = now
            "transfer-$now"
        } else {
            socketWakeCount++
            val pause = idleWakePauseMs(socketWakeCount)
            socketWakeNotBefore = now + pause
            "socket-$socketWakeCount"
        }
        val payload = wakePayload(callId)
        val started = ApnsSender.sendBackground(payload) { problem ->
            if (problem != null) Log.w(TAG, "Socket wake push: $problem")
        }
        if (started) {
            if (bypassBackoff) {
                Log.i(TAG, "Call/transfer wake push sent (bypassed backoff)")
            } else {
                val pauseSec = ((socketWakeNotBefore - now) / 1000L).coerceAtLeast(0L)
                Log.i(TAG, "Socket wake push sent (wake $socketWakeCount, next in ${pauseSec}s)")
            }
        } else {
            Log.w(TAG, "Socket wake push not sent: the iPhone has registered no alert token yet")
        }
        return started
    }

    /**
     * The silent push body. Only what the app needs to react: no number, no name.
     *
     * Extracted so it can be asserted on. The claim that this carries no personal data is part
     * of the data-protection promise to the user, and while the body was built inline nothing
     * stopped someone adding the caller's number to it and no test would have noticed.
     */
    internal fun wakePayload(callId: String): JSONObject =
        JSONObject().put("a", "wake").put("callId", callId.take(64))

    private fun sendIfDue() {
        val callId = pendingCallId ?: return
        if (GatewayService.authenticatedClientCount() > 0) {
            pendingCallId = null
            return
        }
        if (!throttle.onTick(callId, SystemClock.elapsedRealtime())) return
        val payload = wakePayload(callId)
        val started = ApnsSender.sendBackground(payload) { problem ->
            if (problem != null) Log.w(TAG, "Silent wake push: $problem")
        }
        if (started) {
            Log.i(TAG, "Silent wake push sent (${throttle.total} this session)")
        } else {
            // The iPhone registers the alert token when the app is opened; without it the beacon
            // is the only way through, which is why the beacon window was widened.
            Log.w(TAG, "Silent wake push not sent: the iPhone has registered no alert token yet")
        }
    }
}

/**
 * How long to wait before the next idle wake, given how many have already gone out.
 *
 * Kept out of the class so it can be asserted on directly, because the first version of this
 * cleared its backoff on every socket open instead. Measured on the device, the iPhone opens the
 * socket, authenticates, and iOS suspends it about fifty milliseconds later, so "the socket came
 * back" was true many times a minute and the idle wake became a push every fifteen seconds. The
 * schedule is the thing that has to stay long, so a test pins it rather than a comment.
 *
 * @param sent how many idle wakes have gone out since a socket last stayed up
 * @return milliseconds to wait before the next one
 */
/** Minimum spacing between explicit "iPhone'a aktar" transfer wake pushes so double-taps don't spam. */
internal const val TRANSFER_WAKE_FLOOR_MS = 4_000L

/**
 * Gate for [CallWakePush.wakeMissingSocket]:
 * - Non-urgent (idle) callers are always blocked.
 * - Normal urgent wakes respect the exponential [notBeforeMs] backoff.
 * - Explicit audio-transfer wakes ([bypassBackoff] = true) bypass long journal/call backoff and
 *   only enforce a short [transferFloorMs] anti-spam floor.
 */
internal fun canSendSocketWake(
    urgent: Boolean,
    bypassBackoff: Boolean,
    nowMs: Long,
    notBeforeMs: Long,
    lastTransferAtMs: Long,
    transferFloorMs: Long = TRANSFER_WAKE_FLOOR_MS,
): Boolean {
    if (!urgent) return false
    if (bypassBackoff) {
        return lastTransferAtMs == 0L || nowMs - lastTransferAtMs >= transferFloorMs
    }
    return nowMs >= notBeforeMs
}

/**
 * Incoming ringing calls, waiting calls, user-initiated audio transfers, and calls whose audio is
 * owned/preparing for the iPhone must never be starved by a 15-minute background journal wake
 * backoff (iOS closes sockets ~1s after finishCatchUp so SOCKET_HEALTHY_MS never resets
 * socketWakeCount). Active calls staying on the Redmi ([audioOnRedmi] = true, not incoming
 * ringing, not transferring) must NOT bypass backoff into a 4-second silent push loop.
 */
internal fun shouldBypassSocketWakeBackoff(
    transferActive: Boolean,
    hasLiveCall: Boolean,
    hasWaitingCall: Boolean,
    audioOnRedmi: Boolean = false,
    isIncomingRinging: Boolean = false,
): Boolean {
    val liveCallNeedsBypass = hasLiveCall && (isIncomingRinging || !audioOnRedmi)
    return transferActive || liveCallNeedsBypass || hasWaitingCall
}

internal fun idleWakePauseMs(sent: Int): Long = when {
    sent < 3 -> 60_000L
    sent < 6 -> 120_000L
    sent < 10 -> 300_000L
    else -> 900_000L
}
