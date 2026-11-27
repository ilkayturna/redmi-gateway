package com.ilkay.redmigateway.telecom

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallManagerTest {

    @Test
    fun testInitialState() {
        assertEquals("idle", CallManager.currentCallState)
        assertFalse(CallManager.isCallLive())
        assertFalse(CallManager.isConference)
    }

    @Test
    fun testMaskPhoneNumber() {
        assertEquals("Unknown", CallManager.maskPhoneNumber(null))
        assertEquals("Unknown", CallManager.maskPhoneNumber(""))
        assertEquals("Unknown", CallManager.maskPhoneNumber("   "))
        assertEquals("***", CallManager.maskPhoneNumber("123"))
        assertEquals("***", CallManager.maskPhoneNumber("1234"))
        val masked = CallManager.maskPhoneNumber("05551234567")
        assertTrue(masked.startsWith("055"))
        assertTrue(masked.endsWith("67"))
        assertTrue(masked.contains("***"))
    }

    @Test
    fun testGetCallNonExistent() {
        org.junit.Assert.assertNull(CallManager.getCall("non_existent_id"))
    }

    @Test
    fun testSwapWithoutCallsReturnsFalse() {
        assertFalse(CallManager.swap())
    }

    @Test
    fun testCanMergeWithoutCallsReturnsFalse() {
        assertFalse(CallManager.canMerge())
        assertFalse(CallManager.canHoldCurrentCall())
        org.junit.Assert.assertNull(CallManager.secondaryCallInfo())
    }

    @Test
    fun testFailedMergeDoesNotLockOutIsMerging() {
        // Bug #3: failed merge() must never leave isMerging stuck true for 45s
        assertFalse(CallManager.merge())
        assertFalse(CallManager.isMerging)
    }

    @Test
    fun testCanMergeSnapshotExcludesWaitingAndConferenceChildrenAndRequiresActivePlusHolding() {
        fun info(
            id: String,
            state: String,
            waiting: Boolean = false,
            parentId: String? = null,
            conference: Boolean = false,
        ) = CallManager.CallInfo(
            callId = id,
            state = state,
            number = "05321234567",
            direction = "outgoing",
            conference = conference,
            parentId = parentId,
            waiting = waiting,
        )

        // Single active call cannot merge
        assertFalse(canMergeSnapshot(listOf(info("1", "active")), isMerging = false))
        // Active + waiting call cannot merge
        assertFalse(canMergeSnapshot(listOf(info("1", "active"), info("2", "ringing", waiting = true)), isMerging = false))
        // Active + conference child cannot merge
        assertFalse(
            canMergeSnapshot(
                listOf(
                    info("conf", "active", conference = true),
                    info("child1", "holding", parentId = "conf"),
                ),
                isMerging = false,
            )
        )
        // Two active calls without a holding call cannot merge
        assertFalse(canMergeSnapshot(listOf(info("1", "active"), info("2", "active")), isMerging = false))
        // One top-level active + one top-level holding CAN merge
        assertTrue(canMergeSnapshot(listOf(info("1", "active"), info("2", "holding")), isMerging = false))
        // Already merging -> false
        assertFalse(canMergeSnapshot(listOf(info("1", "active"), info("2", "holding")), isMerging = true))
    }
}
