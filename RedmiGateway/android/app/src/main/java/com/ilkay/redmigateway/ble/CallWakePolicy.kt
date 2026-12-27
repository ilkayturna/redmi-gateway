package com.ilkay.redmigateway.ble

/**
 * When the Redmi keeps asking a sleeping iPhone to wake up.
 *
 * The iPhone only learns about a call through the region beacon while its app is suspended, and
 * iOS can take far longer than half a minute to deliver that region entry. A measured outgoing call
 * lit the beacon for 30 seconds and the iPhone connected 58 seconds in - by then the beacon was
 * long dark and the user had already given up. The call itself is the real bound: the beacon only
 * burns while the call is live and no control socket exists, and it goes out the moment the iPhone
 * answers. [WAKE_MAX_MS] is a guard against a stuck call state, not a working window.
 */
internal object CallWakePolicy {
    /** Ten minutes: longer than any call that is still worth waking for, short enough to bound. */
    const val WAKE_MAX_MS = 10 * 60_000L
    /** First 60s of an outgoing call uses aggressive high-urgency beacon before stepping down. */
    const val OUTGOING_FAST_MS = 60_000L
    const val BEACON_CHECK_FAST_MS = 500L
    const val BEACON_CHECK_SLOW_MS = 2_000L
    /** Cap socket-missing nudges for a single undelivered journal delta; APNs alert covers the rest. */
    const val MAX_JOURNAL_NUDGES = 2

    enum class BeaconProfile { OFF, HIGH_URGENCY, LOW_POWER }

    /** An outgoing call with no control socket keeps the beacon lit for as long as it lasts. */
    fun outgoingAsksForWake(
        live: Boolean,
        hasControlLink: Boolean,
        addedAtMillis: Long,
        nowMillis: Long
    ): Boolean = live &&
        !hasControlLink &&
        addedAtMillis > 0 &&
        nowMillis - addedAtMillis < WAKE_MAX_MS

    /**
     * Selects the iBeacon transmission profile.
     * Incoming ringing, audio transfer, and reconnect/news pulses always get [BeaconProfile.HIGH_URGENCY].
     * Outgoing calls start at [BeaconProfile.HIGH_URGENCY] for [OUTGOING_FAST_MS] (60s) and then step
     * down to [BeaconProfile.LOW_POWER] until [WAKE_MAX_MS] (10m) to save BLE radio power when the
     * iPhone is away.
     */
    fun beaconProfile(
        ringingHere: Boolean,
        outgoingHere: Boolean,
        transferring: Boolean,
        pulsing: Boolean,
        outgoingAgeMs: Long,
    ): BeaconProfile = when {
        ringingHere || transferring || pulsing -> BeaconProfile.HIGH_URGENCY
        outgoingHere && outgoingAgeMs < OUTGOING_FAST_MS -> BeaconProfile.HIGH_URGENCY
        outgoingHere -> BeaconProfile.LOW_POWER
        else -> BeaconProfile.OFF
    }

    fun beaconCheckIntervalMs(profile: BeaconProfile): Long = when (profile) {
        BeaconProfile.HIGH_URGENCY -> BEACON_CHECK_FAST_MS
        BeaconProfile.LOW_POWER -> BEACON_CHECK_SLOW_MS
        BeaconProfile.OFF -> 0L
    }

    /**
     * Whether a Bluetooth-linked iPhone whose WebSocket is closed actually needs to be woken.
     *
     * iOS intentionally closes the WebSocket ~25s after entering background while keeping BLE up
     * (healthy idle state). When an active call's audio is staying on the Redmi ([audioOnRedmi] = true)
     * and the call is not incoming-ringing, not waiting, and not transferring, repeatedly nudging
     * over BLE + APNs creates a 17-25s wake/drop storm. Only wake when a live call genuinely needs
     * the iPhone (incoming ringing or audio owned/preparing for iPhone), for a waiting call, for
     * an in-flight audio transfer, or for genuinely undelivered news.
     */
    fun needsSocketWake(
        hasLiveCall: Boolean,
        hasWaitingCall: Boolean,
        transferWakeActive: Boolean,
        hasUndeliveredJournal: Boolean,
        audioOnRedmi: Boolean = false,
        isIncomingRinging: Boolean = false,
    ): Boolean {
        val liveCallNeedsWake = hasLiveCall && (isIncomingRinging || !audioOnRedmi)
        return liveCallNeedsWake || hasWaitingCall || transferWakeActive || hasUndeliveredJournal
    }

    /**
     * Whether a newly arrived SMS or missed-call journal entry has not yet been delivered over
     * WebSocket and is still within the bounded nudge budget [MAX_JOURNAL_NUDGES].
     */
    fun hasUndeliveredJournalDelta(
        pendingCallSeq: Long,
        deliveredCallSeq: Long,
        pendingSmsSeq: Long,
        deliveredSmsSeq: Long,
        journalNudgeAttempts: Int,
    ): Boolean {
        if (journalNudgeAttempts >= MAX_JOURNAL_NUDGES) return false
        val callPending = pendingCallSeq > 0L && pendingCallSeq > deliveredCallSeq
        val smsPending = pendingSmsSeq > 0L && pendingSmsSeq > deliveredSmsSeq
        return callPending || smsPending
    }

    /**
     * Whether a control socket has stayed continuously up for at least [thresholdMs] so wake
     * backoff counters can safely reset.
     */
    fun isSocketHealthy(
        healthySinceMs: Long?,
        hasSocket: Boolean,
        nowMs: Long,
        thresholdMs: Long = 60_000L,
    ): Boolean = hasSocket && healthySinceMs != null && nowMs - healthySinceMs >= thresholdMs
}
