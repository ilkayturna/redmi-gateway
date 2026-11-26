package com.ilkay.redmigateway.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MulticastLockGuardTest {

    @Test
    fun safetyTimeoutIsFiveSeconds() {
        assertEquals(5_000L, NsdDiscoveryManager.MULTICAST_LOCK_TIMEOUT_MS)
    }

    @Test
    fun acquireAndCallbackReleaseAreBalancedAndCancelTimeout() {
        var acquires = 0
        var releases = 0
        var scheduled = 0
        var cancelled = 0
        val guard = MulticastLockGuard(
            acquireLock = { acquires++ },
            releaseLock = { releases++ },
            scheduleTimeout = { scheduled++ },
            cancelTimeout = { cancelled++ },
        )

        guard.acquire()
        assertTrue(guard.isHeld)
        assertEquals(1, acquires)
        assertEquals(1, scheduled)

        guard.release()
        assertFalse(guard.isHeld)
        assertEquals(1, releases)
        assertEquals(1, cancelled)

        // Repeated release is a safe no-op
        guard.release()
        assertEquals(1, releases)
    }

    @Test
    fun missingNsdCallbackReleasesViaSafetyTimeout() {
        var releases = 0
        var timeoutLogs = 0
        val guard = MulticastLockGuard(
            acquireLock = {},
            releaseLock = { releases++ },
            scheduleTimeout = {},
            cancelTimeout = {},
            onTimeoutRelease = { timeoutLogs++ },
        )

        guard.acquire()
        assertTrue(guard.isHeld)

        guard.onTimeout()
        assertFalse(guard.isHeld)
        assertEquals(1, releases)
        assertEquals(1, timeoutLogs)

        // Firing timeout again after already released is a no-op
        guard.onTimeout()
        assertEquals(1, releases)
        assertEquals(1, timeoutLogs)
    }

    @Test
    fun reRegisterSequenceReAcquiresLockAfterUnregisterReleasesIt() {
        var acquires = 0
        var releases = 0
        var scheduled = 0
        val guard = MulticastLockGuard(
            acquireLock = { acquires++ },
            releaseLock = { releases++ },
            scheduleTimeout = { scheduled++ },
            cancelTimeout = {},
        )

        // Step 1: unregister acquires lock, onServiceUnregistered releases it
        guard.acquire()
        guard.release()
        assertFalse(guard.isHeld)

        // Step 2: 300ms later registerService acquires a fresh lock with fresh timeout
        guard.acquire()
        assertTrue(guard.isHeld)
        assertEquals(2, acquires)
        assertEquals(2, scheduled)

        // Step 3: onServiceRegistered releases it
        guard.release()
        assertFalse(guard.isHeld)
        assertEquals(2, releases)
    }
}
