package com.ilkay.redmigateway.service

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.ilkay.redmigateway.RedmiGatewayApp

/**
 * Keeps the CPU up until a short deadline has run.
 *
 * Handler delays count uptime, and uptime stops while the phone sleeps in a pocket. Measured on
 * 23 and 25.10.2026: home Wi-Fi was back at 20:35:07 and 00:32:24, but the hotspot went off only
 * at 20:39:05 and 00:38:42, because the fifteen-second check waited for some unrelated wake. The
 * iPhone spent those minutes on mobile data. The same sleep can hold back the 5 s "Wi-Fi is gone,
 * hotspot on" step, the end of a 30 s join attempt and the 8 s fallback push for an SMS.
 *
 * The app is on the battery optimisation allowlist, so a timed partial wake lock is honoured in
 * Doze. Each use costs a few seconds of CPU per event, never an open-ended lock.
 */
internal class ShortWake internal constructor(
    private val tag: String,
    private val clock: () -> Long,
    private val holder: WakeLockHolder,
) {
    internal interface WakeLockHolder {
        fun acquire(ms: Long)
        fun release()
    }

    private class PlatformWakeLockHolder(private val tag: String) : WakeLockHolder {
        private val lock by lazy {
            (RedmiGatewayApp.instance.getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RedmiGateway:$tag")
                .apply { setReferenceCounted(false) }
        }

        override fun acquire(ms: Long) {
            runCatching { lock.acquire(ms) }
                .onFailure { Log.w("ShortWake", "$tag wake lock not taken: ${it.javaClass.simpleName}") }
        }

        override fun release() {
            runCatching { if (lock.isHeld) lock.release() }
                .onFailure { Log.w("ShortWake", "$tag wake lock release failed: ${it.javaClass.simpleName}") }
        }
    }

    constructor(tag: String) : this(tag, { SystemClock.elapsedRealtime() }, PlatformWakeLockHolder(tag))

    private var awakeUntil = 0L
    private var activeRequests = 0
    @Volatile var isHeld: Boolean = false
        private set

    @Synchronized
    fun stayAwakeFor(ms: Long) {
        if (ms <= 0L) return
        val now = clock()
        // A prior fire-and-forget caller that never called release() expires at awakeUntil.
        if (awakeUntil > 0L && now >= awakeUntil) {
            activeRequests = 0
            isHeld = false
            awakeUntil = 0L
        }
        activeRequests++
        // A non reference counted lock takes the newest timeout, so a short request must not cut a
        // longer one that is still running.
        if (now + ms <= awakeUntil && isHeld) return
        awakeUntil = now + ms
        isHeld = true
        holder.acquire(ms)
    }

    /**
     * Releases the wakelock early once work completes. Safe and idempotent: repeated calls or
     * calls when not held are no-ops, and overlapping requests remain awake until the last ends.
     */
    @Synchronized
    fun release() {
        if (activeRequests > 0) activeRequests--
        if (activeRequests > 0) return
        awakeUntil = 0L
        if (!isHeld) return
        isHeld = false
        holder.release()
    }
}
