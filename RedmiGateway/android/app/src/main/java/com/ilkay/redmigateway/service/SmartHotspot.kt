package com.ilkay.redmigateway.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.ilkay.redmigateway.RedmiGatewayApp
import com.ilkay.redmigateway.telecom.CallManager

/**
 * The Redmi's hotspot runs only while the Redmi has no known Wi-Fi.
 *
 * The iPhone has no mobile service of its own and goes online through the Redmi. On a known
 * Wi-Fi (home, office) both phones use that network and the hotspot is turned off, which saves
 * mobile data; away from those networks the hotspot comes back and the iPhone joins it.
 *
 * This Redmi's Wi-Fi chip cannot join a network while its own hotspot runs. So while the hotspot
 * is on and a known network shows up in a scan, the hotspot is turned off to let Android join it;
 * if that does not work within 30 s, the hotspot returns and that network is left alone for ten
 * minutes. Nothing is switched during a call.
 */
object SmartHotspot {
    private const val TAG = "SmartHotspot"
    private const val PREFS = "smart_hotspot"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_KNOWN = "known_ssids"
    private const val CHECK_EVERY_MS = 20_000L
    /** How long a Wi-Fi network must hold before the hotspot is turned off again. */
    internal const val STABLE_MS = 15_000L
    /**
     * How long Wi-Fi must be gone before the hotspot is turned on.
     *
     * Short on purpose. The wait only exists so a one-second drop does not tear the network down,
     * and every second longer is a second the iPhone has no way back to this Redmi. Measured on
     * 22.10.2026: with fifteen seconds here plus the twenty-second ticker, the hotspot came up 21 s
     * after the Wi-Fi link dropped - the person had already concluded it was broken and turned the
     * hotspot on by hand, which is exactly the work this rule is meant to remove.
     */
    internal const val LOST_MS = 5_000L
    private const val TRY_MS = 30_000L
    internal const val SCAN_STEP_1_MS = 60_000L
    internal const val SCAN_STEP_2_MS = 120_000L
    internal const val SCAN_STEP_3_MS = 300_000L
    /** The iPhone is on the hotspot: the same search continues, just on a slower initial cadence. */
    internal const val CLIENT_SCAN_STEP_1_MS = 90_000L
    private const val SCAN_MAX_AGE_MS = 90_000L
    private const val BACKOFF_MS = 10 * 60_000L
    private const val MIN_LEVEL_DBM = -75

    private val context: Context get() = RedmiGatewayApp.instance
    private val handler = Handler(Looper.getMainLooper())

    /** The 5 s, 15 s and 30 s deadlines below must run on time with the screen off. */
    private val wake = ShortWake(TAG)

    private fun stayAwakeFor(ms: Long) = wake.stayAwakeFor(ms)
    @Volatile private var wifiNetwork: Network? = null
    private var wifiSince = 0L
    private var lostSince = 0L
    private var trying: String? = null
    private var tryDeadline = 0L
    private var lastScanAt = 0L
    private var consecutiveScanMisses = 0
    private var lastScanBssids: Set<String> = emptySet()
    private var lastProcessedScanTimestamp = 0L
    private var tickerRunning = false
    /** The last decision written to the diagnostics file, so repeats are not written again. */
    private var lastRecordedAction: HotspotAction? = null
    private val backoff = HashMap<String, Long>()
    private var started = false
    private val wifiToggleObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            handler.post { evaluate() }
        }
    }
    private val reachabilityListener: () -> Unit = { handler.post { evaluate() } }

    private val prefs get() = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, true)
        set(value) {
            prefs.edit().putBoolean(KEY_ENABLED, value).apply()
            handler.post { evaluate() }
        }

    /** Wi-Fi networks the Redmi has joined; only these switch the hotspot off. */
    val knownNetworks: Set<String>
        get() = prefs.getStringSet(KEY_KNOWN, emptySet()).orEmpty().toSet()

    /**
     * A saved network is in range while the Wi-Fi toggle is off, so nothing can join it and the
     * iPhone keeps spending mobile data on the hotspot. Only the user can flip that toggle (an app
     * cannot on Android 10+), so the ongoing notification names the network instead.
     */
    @Volatile var networkWaitingForWifi: String? = null
        private set

    private fun setWaitingNetwork(ssid: String?) {
        if (networkWaitingForWifi == ssid) return
        networkWaitingForWifi = ssid
        GatewayService.refreshStatus()
    }

    fun remember(ssids: Collection<String>) {
        val clean = ssids.map { it.trim().removeSurrounding("\"") }.filter { it.isNotEmpty() && it != WifiManager.UNKNOWN_SSID }
        if (clean.isEmpty()) return
        val updated = knownNetworks + clean
        if (updated != knownNetworks) {
            prefs.edit().putStringSet(KEY_KNOWN, updated).apply()
            Log.i(TAG, "Known Wi-Fi networks: ${updated.size}")
        }
    }

    fun forgetAll() {
        prefs.edit().remove(KEY_KNOWN).apply()
    }

    val hotspotOn: Boolean get() = isHotspotOn()

    fun start(appContext: Context) {
        if (started) return
        started = true
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching { connectivity().registerNetworkCallback(request, callback) }
            .onFailure { Log.w(TAG, "Wi-Fi callback not registered: ${it.javaClass.simpleName}") }
        runCatching {
            context.contentResolver.registerContentObserver(
                Settings.Global.getUriFor(Settings.Global.WIFI_ON),
                false,
                wifiToggleObserver,
            )
        }.onFailure { Log.w(TAG, "wifi_on observer not registered: ${it.javaClass.simpleName}") }
        IPhoneReachability.addListener(reachabilityListener)
        handler.post { evaluate() }
        Log.i(TAG, "Started (enabled=${prefs.getBoolean(KEY_ENABLED, true)}, known=${knownNetworks.size})")
    }

    fun stop(appContext: Context? = null) {
        if (!started) return
        started = false
        stopTicker()
        handler.removeCallbacks(startHotspotCheck)
        handler.removeCallbacks(stableCheck)
        IPhoneReachability.removeListener(reachabilityListener)
        runCatching {
            (appContext ?: context).contentResolver.unregisterContentObserver(wifiToggleObserver)
        }.onFailure { Log.w(TAG, "wifi_on observer not unregistered: ${it.javaClass.simpleName}") }
        val cm = (appContext?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager) ?: connectivity()
        runCatching { cm.unregisterNetworkCallback(callback) }
            .onFailure { Log.w(TAG, "Wi-Fi callback not unregistered: ${it.javaClass.simpleName}") }
        trying = null
        tryDeadline = 0L
        wifiNetwork = null
        wifiSince = 0L
        lostSince = 0L
        lastScanAt = 0L
        resetScanBackoff()
        Log.i(TAG, "Stopped")
    }

    private val callback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = wifiChanged(network, caps)
            override fun onLost(network: Network) = wifiLost(network)
        }
    } else {
        object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = wifiChanged(network, caps)
            override fun onLost(network: Network) = wifiLost(network)
        }
    }

    private fun wifiChanged(network: Network, caps: NetworkCapabilities) {
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return
        val ssid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) (caps.transportInfo as? WifiInfo)?.ssid else null
        handler.post {
            handler.removeCallbacks(startHotspotCheck)
            val joined = wifiNetwork != network
            if (joined) Log.i(TAG, "Wi-Fi with internet joined")
            // Android joins a saved network on its own (IMMUTABLE_RULES Kural 1), also mid-call.
            // That moment preceded the 23.10.2026 drop and was nowhere in the file.
            if (joined && CallManager.currentCallState !in setOf("idle", "disconnected")) {
                // Say whether a hotspot is involved: on 29.10.2026 21:35 the line claimed one while
                // the Redmi had only re-joined home Wi-Fi after a firmware drop.
                val detail = if (isHotspotOn()) "the hotspot stays until it ends" else "no hotspot running"
                com.ilkay.redmigateway.journal.DiagnosticsLog.record(TAG, "Wi-Fi ${ssid ?: "?"} joined during a call; $detail")
            }
            wifiNetwork = network
            ssid?.let { remember(listOf(it)) }
            evaluate()
            // The hotspot goes off once this network has held for STABLE_MS. Check exactly then
            // instead of at the next tick, and stay awake for it (see [wakeLock]).
            // A separate runnable, because every later capability update (signal level, for one)
            // removes startHotspotCheck above.
            if (joined && isHotspotOn()) {
                stayAwakeFor(STABLE_MS + 2_000L)
                handler.removeCallbacks(stableCheck)
                handler.postDelayed(stableCheck, STABLE_MS + 300)
            }
        }
    }

    private fun wifiLost(network: Network) {
        handler.post {
            if (wifiNetwork == network) {
                wifiNetwork = null
                HotspotRestarter.resetBackoff()
                resetScanBackoff()
                Log.i(TAG, "Wi-Fi lost")
                // The ticker alone would leave the iPhone without a network for up to
                // CHECK_EVERY_MS after the link is gone. One extra pass exactly at the threshold
                // makes the hotspot appear as soon as the rule allows, instead of whenever the
                // twenty-second tick happens to land.
                handler.removeCallbacks(startHotspotCheck)
                stayAwakeFor(LOST_MS + 2_000L)
                handler.postDelayed(startHotspotCheck, LOST_MS + 300)
            }
            evaluate()
        }
    }

    /** Runs the rules at the moment one of them becomes due; see [wifiLost] and [tryKnownNetwork]. */
    private val startHotspotCheck = Runnable { evaluate() }

    /** The hotspot-off check once a new Wi-Fi network has held for [STABLE_MS]; see [wifiChanged]. */
    private val stableCheck = Runnable { evaluate() }

    private val ticker = object : Runnable {
        override fun run() {
            tickerRunning = false
            evaluate()
        }
    }

    private fun startTicker() {
        if (!started || tickerRunning) return
        tickerRunning = true
        handler.postDelayed(ticker, CHECK_EVERY_MS)
    }

    private fun stopTicker() {
        handler.removeCallbacks(ticker)
        tickerRunning = false
    }

    private fun syncTicker(
        enabledNow: Boolean,
        wifi: Boolean,
        hotspot: Boolean,
        tryingNow: Boolean,
        wifiToggleOn: Boolean,
        iphoneReachable: Boolean,
        inCall: Boolean,
    ) {
        if (shouldRunHotspotTicker(enabledNow, wifi, hotspot, tryingNow, wifiToggleOn, iphoneReachable, inCall)) {
            startTicker()
        } else {
            stopTicker()
        }
    }

    private fun isIPhoneReachableNow(): Boolean =
        com.ilkay.redmigateway.ble.BleServerManager.linkedCentrals() > 0 || GatewayService.hasAuthenticatedClient()

    private fun resetScanBackoff() {
        consecutiveScanMisses = 0
        lastScanBssids = emptySet()
        lastProcessedScanTimestamp = 0L
    }

    private fun isCallActiveNow(): Boolean = isInCallState(
        callLive = CallManager.isCallLive(),
        callState = CallManager.currentCallState,
        waitingCallId = CallManager.waitingCallId,
    )

    private fun evaluate() {
        if (!started) return
        val now = SystemClock.elapsedRealtime()
        val wifi = wifiNetwork != null
        // A Wi-Fi connection makes the "turn Wi-Fi on" hint stale and resets outdoor scan backoff.
        if (wifi) {
            setWaitingNetwork(null)
            resetScanBackoff()
        }
        if (wifi) {
            if (wifiSince == 0L) wifiSince = now
            lostSince = 0L
        } else {
            wifiSince = 0L
            if (lostSince == 0L) lostSince = now
        }
        val enabledNow = prefs.getBoolean(KEY_ENABLED, true)
        if (!enabledNow) {
            trying = null
            stopTicker()
            return
        }
        val hotspot = isHotspotOn()
        val wifiToggleOn = wifiEnabledByUser()
        val iphoneReachable = isIPhoneReachableNow()
        val inCall = isCallActiveNow()

        trying?.let { ssid ->
            when {
                wifi -> {
                    Log.i(TAG, "Joined $ssid; hotspot stays off")
                    com.ilkay.redmigateway.journal.DiagnosticsLog.record(TAG, "Joined $ssid; hotspot stays off")
                    trying = null
                }
                now > tryDeadline -> {
                    backoff[ssid] = now + BACKOFF_MS
                    trying = null
                    if (iphoneReachable || inCall) {
                        Log.i(TAG, "Could not join $ssid; hotspot back on")
                        // HotspotRestarter drops a repeat within two minutes, so on 30.10.2026 07:08 the
                        // file read as if the hotspot had stayed off for two hours.
                        com.ilkay.redmigateway.journal.DiagnosticsLog.record(TAG, "Could not join $ssid; hotspot back on")
                        HotspotRestarter.startIfNeeded(context)
                    } else {
                        Log.i(TAG, "Could not join $ssid; iPhone absent, leaving hotspot off")
                        com.ilkay.redmigateway.journal.DiagnosticsLog.record(TAG, "Could not join $ssid; iPhone absent, leaving hotspot off")
                    }
                }
            }
            syncTicker(
                enabledNow = true,
                wifi = wifi,
                hotspot = hotspot,
                tryingNow = trying != null,
                wifiToggleOn = wifiToggleOn,
                iphoneReachable = iphoneReachable,
                inCall = inCall,
            )
            return
        }

        // Turning the hotspot off would cut the iPhone's link mid-call, so that waits until the call
        // is over. Turning it on never hurts when the iPhone is reachable (or a call is active):
        // the Wi-Fi is already gone, and the hotspot gives the iPhone its way back.
        val action = decideHotspotAction(
            enabled = true,
            wifi = wifi,
            hotspot = hotspot,
            inCall = inCall,
            wifiStableMs = if (wifi) now - wifiSince else 0L,
            lostForMs = if (wifi) 0L else now - lostSince,
            iphoneReachable = iphoneReachable,
        )
        when (action) {
            HotspotAction.STOP_HOTSPOT -> {
                if (stopHotspot()) {
                    recordDecision(action, "Known Wi-Fi in use; hotspot off to save mobile data")
                }
            }
            HotspotAction.START_HOTSPOT -> {
                recordDecision(action, "No Wi-Fi; hotspot on for the iPhone${if (inCall) " (during a call)" else ""}")
                HotspotRestarter.startIfNeeded(context)
                lostSince = now
            }
            HotspotAction.TRY_KNOWN_NETWORK -> {
                if (wifiToggleOn) {
                    recordDecision(action, "Wi-Fi lost; trying a known network before falling back to the hotspot")
                    tryKnownNetwork(now)
                }
            }
            HotspotAction.NONE -> Unit
        }
        syncTicker(
            enabledNow = true,
            wifi = wifi,
            hotspot = hotspot,
            tryingNow = trying != null,
            wifiToggleOn = wifiToggleOn,
            iphoneReachable = iphoneReachable,
            inCall = inCall,
        )
    }

    /**
     * Writes a decision to logcat and to the diagnostics file, but only when it changes.
     *
     * The evaluation runs every twenty seconds, and the state it is evaluating usually has not
     * changed, so recording every pass would write the same line three times a minute and push
     * real history out of a file that keeps four thousand lines. The first version of this did
     * exactly that and it was visible on the device within the minute: "Wi-Fi lost; trying a known
     * network" appeared at 15:32:13, again at 15:32:33, and again at 15:32:53.
     *
     * What is worth keeping is the transition, which is what a person reading the file later is
     * looking for: when the hotspot went off and when it came back on.
     */
    private fun recordDecision(action: HotspotAction, message: String) {
        if (action == lastRecordedAction) return
        lastRecordedAction = action
        Log.i(TAG, message)
        com.ilkay.redmigateway.journal.DiagnosticsLog.record(TAG, message)
    }

    private fun tryKnownNetwork(now: Long) {
        if (!started || !enabled) return
        val clientConnected = GatewayService.hasAuthenticatedClient()
        // A running call is never interrupted: no scan, no hotspot change (data rule 3).
        if (isCallActiveNow()) return
        // When the stored Wi-Fi toggle is off (wifi_on == 0), Android will not bring STA back
        // up after stopping the hotspot, so periodic scanning only drains battery.
        if (!wifiEnabledByUser()) {
            stopTicker()
            return
        }

        val known = knownNetworks
        if (known.isEmpty()) return
        val eligible = known.filter { (backoff[it] ?: 0L) < now }
        if (eligible.isEmpty()) return

        val wifi = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        // The hotspot runs with the station interface off, so isWifiEnabled() is false while this
        // phone serves the AP (verified here: `Wifi is disabled`, wifi_on=0, soft AP on wlan2).
        // Scanning still works in that state - this build reports "Wifi scanning is always
        // available", and scan results come back with the saved networks in range - so the old
        // check hid every saved network exactly when the hotspot was the thing to switch off.
        if (!wifi.isWifiEnabled && !isHotspotOn()) return

        val fresh = now * 1000 - SCAN_MAX_AGE_MS * 1000
        val recent = runCatching { wifi.scanResults }.getOrDefault(emptyList())
            .filter { it.timestamp >= fresh }
        val candidate = recent
            .asSequence()
            .filter { it.level >= MIN_LEVEL_DBM }
            .mapNotNull { result ->
                @Suppress("DEPRECATION")
                val ssid = result.SSID?.removeSurrounding("\"").orEmpty()
                if (ssid in eligible) ssid to result.level else null
            }
            .maxByOrNull { it.second }?.first

        if (candidate != null) {
            // The hotspot runs with the station down. Whether Android brings the station back after
            // the hotspot stops follows the stored Wi-Fi toggle, and a plain app cannot flip that on
            // Android 10+ (WifiServiceImpl requires NETWORK_SETTINGS). Measured on this device: with
            // the toggle off the station never came up, the join failed and the hotspot returned
            // 40 s later - a needless outage for the iPhone that is on that hotspot. So the hotspot
            // only gives way when the station can actually take over.
            if (!wifiEnabledByUser()) {
                Log.i(TAG, "Saved network $candidate in range but Wi-Fi is switched off; hotspot stays")
                // Once per network, not once per twenty-second pass.
                if (networkWaitingForWifi != candidate) {
                    com.ilkay.redmigateway.journal.DiagnosticsLog.record(TAG, "Saved network $candidate in range but Wi-Fi is off; hotspot stays")
                }
                setWaitingNetwork(candidate)
                return
            }
            resetScanBackoff()
            // A call that started while we were deciding keeps its link (data rule 3).
            if (isCallActiveNow()) {
                Log.i(TAG, "Known Wi-Fi $candidate in range; keeping the hotspot for the running call")
                com.ilkay.redmigateway.journal.DiagnosticsLog.record(TAG, "Known Wi-Fi $candidate in range; keeping hotspot for the call")
                return
            }
            if (!stopHotspot()) {
                Log.i(TAG, "Known Wi-Fi $candidate in range; stopHotspot aborted (call active or error)")
                return
            }
            Log.i(TAG, "Known Wi-Fi $candidate in range" +
                if (clientConnected) " (iPhone on the hotspot); hotspot off to join it" else "; hotspot off to join it")
            com.ilkay.redmigateway.journal.DiagnosticsLog.record(TAG, "Known Wi-Fi $candidate in range; hotspot off to join it")
            trying = candidate
            tryDeadline = now + TRY_MS
            // The iPhone has no network until the join succeeds or the hotspot returns, so the
            // deadline is checked on time and awake, not at the next tick after a sleep.
            stayAwakeFor(TRY_MS + 2_000L)
            handler.removeCallbacks(startHotspotCheck)
            handler.postDelayed(startHotspotCheck, TRY_MS + 300)
            return
        }

        // A fresh scan without the network means the person has left it; the "turn Wi-Fi on" hint
        // in the notification would otherwise stay until some Wi-Fi is joined again.
        if (recent.isNotEmpty()) {
            val latestTs = recent.maxOf { it.timestamp }
            if (latestTs > lastProcessedScanTimestamp) {
                setWaitingNetwork(null)
                lastProcessedScanTimestamp = latestTs
                val currentBssids = recent.mapNotNull { it.BSSID?.takeIf(String::isNotBlank) }.toSet()
                consecutiveScanMisses = nextScanMissCount(consecutiveScanMisses, lastScanBssids, currentBssids)
                lastScanBssids = currentBssids
            }
        }

        // Progressive scan backoff while stationary away from known SSIDs (60s -> 120s -> 300s,
        // or 90s -> 120s -> 300s with iPhone connected), resetting when the surrounding APs change.
        val scanEvery = scanIntervalMs(clientConnected, consecutiveScanMisses)
        if (lastScanAt == 0L || now - lastScanAt >= scanEvery) {
            if (lastScanAt > 0L && recent.isEmpty()) {
                consecutiveScanMisses = (consecutiveScanMisses + 1).coerceAtMost(2)
            }
            lastScanAt = now
            @Suppress("DEPRECATION")
            runCatching { wifi.startScan() }
        }
    }

    private fun connectivity() = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    /**
     * The stored Wi-Fi toggle ("wifi_on"), which is what decides whether Android starts the station
     * interface again once the hotspot stops. [WifiManager.isWifiEnabled] cannot answer this: it
     * reads false while this phone serves the hotspot, even with the toggle on.
     */
    private fun wifiEnabledByUser(): Boolean = runCatching {
        Settings.Global.getInt(context.contentResolver, "wifi_on", 0) == 1
    }.getOrDefault(false)

    private fun isHotspotOn(): Boolean = runCatching {
        val wifi = context.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wifi.javaClass.getMethod("isWifiApEnabled").invoke(wifi) as Boolean
    }.getOrDefault(false)

    private fun stopHotspot(): Boolean {
        // Rule 3 tight guard: re-check immediately before invoking stopTethering so a call
        // starting right after the earlier decision never loses its hotspot link.
        if (isCallActiveNow()) {
            Log.i(TAG, "Aborted stopHotspot: a call became active")
            return false
        }
        return runCatching {
            val manager = context.getSystemService("tethering") ?: error("no tethering service")
            val method = manager.javaClass.getMethod("stopTethering", Int::class.javaPrimitiveType)
            val stopped = com.ilkay.redmigateway.telecom.CallManager.runIfNoActiveCall(
                isExternalCallActive = { isCallActiveNow() }
            ) {
                method.invoke(manager, 0)
                true
            }
            if (!stopped) Log.i(TAG, "Aborted stopHotspot atomically before stopTethering: a call became active")
            stopped
        }.onFailure { Log.w(TAG, "Could not stop the hotspot: ${it.javaClass.simpleName}") }
            .getOrDefault(false)
    }
}

/** What the hotspot should do on this pass. */
internal enum class HotspotAction { NONE, STOP_HOTSPOT, START_HOTSPOT, TRY_KNOWN_NETWORK }

/**
 * Whether the 20-second periodic ticker needs to keep running after an evaluation pass.
 * - Stops when disabled, or when the user's Wi-Fi toggle is off (`wifi_on == 0`) outside an active
 *   handover (ContentObserver on `wifi_on` re-arms immediately when Wi-Fi is switched back on).
 * - Stops when on validated Wi-Fi with the hotspot off (NetworkCallback handles Wi-Fi loss).
 * - Stops when off Wi-Fi with the hotspot off and the iPhone absent with no active call
 *   (IPhoneReachability listener re-arms when the iPhone returns).
 */
internal fun shouldRunHotspotTicker(
    enabled: Boolean,
    wifi: Boolean,
    hotspot: Boolean,
    trying: Boolean,
    wifiToggleOn: Boolean = true,
    iphoneReachable: Boolean = true,
    inCall: Boolean = false,
): Boolean {
    if (!enabled) return false
    if (trying) return true
    if (!wifiToggleOn) return false
    if (wifi) return hotspot
    return hotspot || iphoneReachable || inCall
}

/**
 * Progressive Wi-Fi scan cadence while outside on hotspot with no known SSID in range:
 * 60s -> 120s -> 300s (or 90s -> 120s -> 300s when the iPhone is connected to the hotspot).
 */
internal fun scanIntervalMs(clientConnected: Boolean, consecutiveMisses: Int): Long = when {
    consecutiveMisses <= 0 -> if (clientConnected) SmartHotspot.CLIENT_SCAN_STEP_1_MS else SmartHotspot.SCAN_STEP_1_MS
    consecutiveMisses == 1 -> SmartHotspot.SCAN_STEP_2_MS
    else -> SmartHotspot.SCAN_STEP_3_MS
}

/**
 * Detects meaningful environment change (movement) between two Wi-Fi scans by comparing visible
 * BSSIDs. When fewer than half of the union of BSSIDs overlap, the phone has moved.
 */
internal fun scanEnvironmentChanged(previousBssids: Set<String>, currentBssids: Set<String>): Boolean {
    if (previousBssids.isEmpty() && currentBssids.isEmpty()) return false
    if (previousBssids.isEmpty() || currentBssids.isEmpty()) return true
    val overlap = previousBssids.intersect(currentBssids).size
    val union = previousBssids.union(currentBssids).size
    return overlap * 2 < union
}

/** Advances or resets the outdoor scan miss counter after a fresh scan with no known SSID. */
internal fun nextScanMissCount(
    currentMisses: Int,
    previousBssids: Set<String>,
    currentBssids: Set<String>,
): Int = if (previousBssids.isNotEmpty() && scanEnvironmentChanged(previousBssids, currentBssids)) {
    0
} else {
    (currentMisses + 1).coerceAtMost(2)
}

/** Combined active-call check used to guard Rule 3 immediately before stopping the hotspot. */
internal fun isInCallState(callLive: Boolean, callState: String, waitingCallId: String?): Boolean =
    callLive || callState !in setOf("idle", "disconnected") || waitingCallId != null

/**
 * The hotspot rules, which are the ones the user asked to keep: a known network means the hotspot
 * goes off to save mobile data, no network at all means it comes on so the iPhone has a way back,
 * and neither of those ever happens in the middle of a call because that would cut the iPhone's
 * link while the call audio is running over it.
 *
 * Extracted from evaluate() so it can be asserted on. The rules were only ever described in
 * comments, and a wrong turn here costs the user mobile data or the call audio, which is exactly
 * the kind of thing a comment does not protect.
 *
 * @param enabled the user's switch for this behaviour
 * @param wifi true when a Wi-Fi network is currently connected
 * @param hotspot true when the hotspot is currently up
 * @param inCall true while a call is anything other than idle or disconnected
 * @param wifiStableMs how long the current Wi-Fi has been connected, ignored when wifi is false
 * @param lostForMs how long Wi-Fi has been gone, ignored when wifi is true
 */
internal fun decideHotspotAction(
    enabled: Boolean,
    wifi: Boolean,
    hotspot: Boolean,
    inCall: Boolean,
    wifiStableMs: Long,
    lostForMs: Long,
    iphoneReachable: Boolean = true,
): HotspotAction {
    if (!enabled) return HotspotAction.NONE
    return when {
        // Off to save mobile data, but only once the network has proven stable and never mid-call.
        wifi && hotspot && !inCall && wifiStableMs >= SmartHotspot.STABLE_MS -> HotspotAction.STOP_HOTSPOT
        // Back on so the iPhone can reach this Redmi (skip when iPhone is absent and no call is active).
        !wifi && !hotspot && lostForMs >= SmartHotspot.LOST_MS && (iphoneReachable || inCall) -> HotspotAction.START_HOTSPOT
        // While the hotspot is up, keep looking for a known network to hand back to.
        !wifi && hotspot && !inCall -> HotspotAction.TRY_KNOWN_NETWORK
        else -> HotspotAction.NONE
    }
}

/** adb only (DUMP): seeds the known networks from the Redmi's saved Wi-Fi list. */
class KnownWifiReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != "com.ilkay.redmigateway.KNOWN_WIFI") return
        SmartHotspot.start(context)
        intent.getStringArrayExtra("ssids")?.let { SmartHotspot.remember(it.toList()) }
    }
}
