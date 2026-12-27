package com.ilkay.redmigateway.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import com.ilkay.redmigateway.audio.CallAudioRelay
import com.ilkay.redmigateway.ble.BleServerManager
import com.ilkay.redmigateway.discovery.NsdDiscoveryManager
import com.ilkay.redmigateway.server.GatewayWebSocketServer
import com.ilkay.redmigateway.journal.CallJournal
import com.ilkay.redmigateway.journal.SmsJournal
import com.ilkay.redmigateway.telecom.CallManager
import com.ilkay.redmigateway.ui.CallActivity
import com.ilkay.redmigateway.ui.PhoneActivity

class GatewayService : Service(), GatewayWebSocketServer.ServerListener {

    companion object {
        private const val TAG = "GatewayService"
        private const val CHANNEL_ID = "redmi_gateway_channel"
        private const val NOTIFICATION_ID = 1001

        /**
         * The iPhone reconnects many times an hour and every authentication flips the status line.
         * On 16.10.2026 that produced 460 notification posts in 40 minutes (937 enqueues in the
         * events buffer), each one a NotificationManagerService:post wakelock, for a line the user
         * cannot read that fast anyway. Two rules keep the same information with far fewer posts:
         * the same text is never posted twice, and a change arriving inside this window waits for
         * the quiet moment. The window is short enough that the row still follows the phone.
         */
        private const val NOTIFICATION_MIN_INTERVAL_MS = 15_000L

        private const val PORT = 8787
        private const val SERVER_RESTART_FIRST_MS = 2_000L
        private const val SERVER_RESTART_MAX_MS = 60_000L
        private const val SERVER_HEALTHY_MS = 5 * 60_000L
        /** Health is re-evaluated this often while the service runs (docs/WAVE1-CONTRACT.md section 4). */
        private const val HEALTH_INTERVAL_MS = 15 * 60_000L
        /** Coalesced follow-up after SoftAP state broadcast in case wlan2/ap0 IPv4 binds slightly late. */
        private const val HOTSPOT_IP_FOLLOWUP_DELAY_MS = 1_000L

        const val ACTION_START = "com.ilkay.redmigateway.ACTION_START"
        const val ACTION_STOP = "com.ilkay.redmigateway.ACTION_STOP"

        var isRunning: Boolean = false
            private set

        @Volatile private var instance: GatewayService? = null

        /**
         * Adds the microphone and phone-call types to the foreground service while call audio
         * is relayed, so Android keeps delivering call audio with the screen off.
         */
        /** True while at least one paired iPhone is connected and authenticated. */
        fun hasAuthenticatedClient(): Boolean = authenticatedClientCount() > 0

        fun authenticatedClientCount(): Int = instance?.getAuthenticatedClientCount() ?: 0

        fun setCallAudioForeground(active: Boolean) {
            val service = instance ?: return
            service.handler.post { service.applyForegroundTypes(active) }
        }

        /** The status line changed for a reason other than reachability (the smart hotspot hint). */
        fun refreshStatus() {
            val service = instance ?: return
            service.handler.post { if (isRunning) service.updateNotification(service.statusText()) }
        }
    }

    private var webSocketServer: GatewayWebSocketServer? = null
    // Main thread only, like the notification fields below.
    private var peripheralsStarted = false
    private var serverStartedAt = 0L
    private var serverRestarts = 0
    private val restartWake = ShortWake("ServerRestart")
    private var nsdDiscoveryManager: NsdDiscoveryManager? = null
    private var bleServerManager: BleServerManager? = null
    private val handler = Handler(Looper.getMainLooper())
    // With the smart hotspot on, SmartHotspot decides; otherwise the saved hotspot comes back.
    private val restoreHotspot = Runnable { if (isRunning && !SmartHotspot.enabled) HotspotRestarter.startIfNeeded(this) }
    @Volatile private var callAudioOnIPhone = false
    private val reachabilityListener: () -> Unit = { if (isRunning) updateNotification(statusText()) }

    // Notification coalescing (see NOTIFICATION_MIN_INTERVAL_MS). All three fields are touched on
    // the main thread only: updateNotification runs from this handler or from IPhoneReachability's
    // listener, which posts to the main thread.
    private var lastPostedNotificationText: String? = null
    private var lastPostedInCall: Boolean? = null
    private var lastPostedNotificationAt = 0L
    private var pendingNotificationText: String? = null
    private val postPendingNotification = Runnable {
        val text = pendingNotificationText ?: return@Runnable
        pendingNotificationText = null
        val inCall = CallManager.currentCallState !in setOf("idle", "disconnected")
        if (text == lastPostedNotificationText && inCall == lastPostedInCall) return@Runnable
        if (!isScreenInteractive() && inCall == lastPostedInCall) return@Runnable
        postNotificationNow(text)
    }
    private var screenOnReceiverRegistered = false
    private val screenOnReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_ON && isRunning) {
                handler.post { if (isRunning) updateNotification(statusText()) }
            }
        }
    }
    private var wifiApStateReceiverRegistered = false
    private var pendingHotspotApState = -1
    private val hotspotNetworkFollowUp = Runnable {
        val apState = pendingHotspotApState
        pendingHotspotApState = -1
        if (!isRunning || apState == -1) return@Runnable
        propagateHotspotState(apState)
    }
    private val wifiApStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != WIFI_AP_STATE_CHANGED_ACTION || !isRunning) return
            val apState = intent.getIntExtra(EXTRA_WIFI_AP_STATE, -1)
            if (!shouldRefreshNetworkForWifiApState(apState)) return
            handler.post {
                if (!isRunning) return@post
                propagateHotspotState(apState)
                pendingHotspotApState = apState
                handler.removeCallbacks(hotspotNetworkFollowUp)
                handler.postDelayed(hotspotNetworkFollowUp, HOTSPOT_IP_FOLLOWUP_DELAY_MS)
            }
        }
    }

    // Health re-evaluation (main thread only). The timer counts uptime, so in deep sleep it waits
    // for the next wake; the battery broadcast below covers the change that matters most.
    private val healthTick = Runnable {
        if (!isRunning) return@Runnable
        evaluateHealth("periodic")
        scheduleHealthTick()
    }
    private var batteryReceiverRegistered = false
    private var lastBatteryBand: String? = null

    /**
     * ACTION_BATTERY_CHANGED arrives for every percent and every temperature step; battery APNs
     * hysteresis runs directly on the sticky/passive broadcast with 0 extra wakeups, and health
     * re-evaluates only when the band or low/critical alert threshold changes.
     */
    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val battery = HealthReporter.batteryFrom(intent)
            runCatching { HealthReporter.onBatteryChanged(context, battery) }
                .onFailure { Log.w(TAG, "Battery alert check failed", it) }
            val band = battery?.band ?: "unknown"
            val alertKey = batteryAlertKey(battery)
            val combined = "$band|${alertKey ?: ""}"
            if (combined == lastBatteryBand) return
            val first = lastBatteryBand == null
            lastBatteryBand = combined
            // Registering delivers the sticky state at once; the start-up evaluation covers that one.
            if (!first) evaluateHealth("battery $band")
        }
    }

    inner class LocalBinder : Binder() {
        fun getService(): GatewayService = this@GatewayService
    }

    private val binder = LocalBinder()

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "onCreate")
        instance = this
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        Log.d(TAG, "onStartCommand action=$action")

        when (action) {
            ACTION_START -> {
                startGateway()
                if (isRunning) {
                    handler.removeCallbacks(restoreHotspot)
                    handler.postDelayed(restoreHotspot, 10_000L)
                }
                // Telecom's own missed-call row goes, and this app owns the notification from now on.
                com.ilkay.redmigateway.telecom.MissedCalls.takeOver(this)
                reportHealth()
            }
            ACTION_STOP -> stopGateway()
        }

        return START_STICKY
    }

    private fun startGateway() {
        if (isRunning) {
            Log.d(TAG, "Gateway already running")
            return
        }

        Log.i(TAG, "Starting Gateway Service...")
        val initialText = statusText()
        val initialInCall = CallManager.currentCallState !in setOf("idle", "disconnected")
        val notification = buildNotification(initialText)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        lastPostedNotificationText = initialText
        lastPostedInCall = initialInCall
        lastPostedNotificationAt = SystemClock.elapsedRealtime()

        try {
            val bleManager = BleServerManager(this)
            bleServerManager = bleManager
            nsdDiscoveryManager = NsdDiscoveryManager(this).apply {
                onIpChangedListener = { newIp ->
                    bleManager.updateActiveIp(newIp)
                }
            }
            webSocketServer = newWebSocketServer()
            CallJournal.get(this).start()
            SmsJournal.get(this).start()
            com.ilkay.redmigateway.push.PushNotifier.start(this)
            SmartHotspot.start(this)
            CallAudioRelay.clearStaleIsolation(this)
            IPhoneReachability.addListener(reachabilityListener)
            registerBatteryReceiver()
            registerScreenOnReceiver()
            registerWifiApStateReceiver()
            isRunning = true
            CallManager.log("Gateway Foreground Service started on port 8787")
        } catch (e: Exception) {
            Log.e(TAG, "Error starting WebSocket server", e)
            CallManager.log("Failed to start WebSocket server: ${e.message}")
            stopGateway()
        }
    }

    private fun newWebSocketServer() = GatewayWebSocketServer(this, PORT).apply {
        serverListener = this@GatewayService
        start()
    }

    /**
     * The control server died on its own (see GatewayWebSocketServer.stop). A new one is started on
     * the same port, sooner the first time and backing off if it keeps failing, so a fault that
     * repeats does not spin. Bluetooth and Bonjour keep running: they only announce the port.
     */
    override fun onServerStoppedUnexpectedly() {
        handler.post {
            if (!isRunning) return@post
            val now = SystemClock.elapsedRealtime()
            // A server that ran for a while before failing starts the backoff from the beginning.
            if (serverStartedAt != 0L && now - serverStartedAt > SERVER_HEALTHY_MS) serverRestarts = 0
            val delay = minOf(SERVER_RESTART_MAX_MS, SERVER_RESTART_FIRST_MS shl minOf(serverRestarts, 5))
            serverRestarts++
            CallManager.log("WebSocket server stopped unexpectedly; restarting in ${delay / 1000} s (attempt $serverRestarts)")
            restartWake.stayAwakeFor(delay + 3_000L)
            handler.removeCallbacks(restartServer)
            handler.postDelayed(restartServer, delay)
        }
    }

    private val restartServer = Runnable {
        if (!isRunning) return@Runnable
        webSocketServer?.detach()
        try {
            webSocketServer = newWebSocketServer()
            CallManager.log("WebSocket server restarted")
        } catch (e: Exception) {
            Log.e(TAG, "WebSocket server restart failed", e)
            CallManager.log("WebSocket server restart failed: ${e.javaClass.simpleName}")
            onServerStoppedUnexpectedly()
        }
    }

    private fun stopGateway() {
        Log.i(TAG, "Stopping Gateway Service...")
        handler.removeCallbacks(restoreHotspot)
        handler.removeCallbacks(restartServer)
        handler.removeCallbacks(healthTick)
        handler.removeCallbacks(postPendingNotification)
        handler.removeCallbacks(hotspotNetworkFollowUp)
        pendingNotificationText = null
        pendingHotspotApState = -1
        unregisterBatteryReceiver()
        unregisterScreenOnReceiver()
        unregisterWifiApStateReceiver()
        peripheralsStarted = false
        serverRestarts = 0
        SmartHotspot.stop(this)
        IPhoneReachability.removeListener(reachabilityListener)
        nsdDiscoveryManager?.stop()
        nsdDiscoveryManager = null
        bleServerManager?.stop()
        bleServerManager = null
        try {
            webSocketServer?.stopServer()
            webSocketServer = null
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping WebSocket server", e)
        }

        isRunning = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        CallManager.log("Gateway Foreground Service stopped")
    }

    override fun onServerStarted(port: Int) {
        handler.post {
            serverStartedAt = SystemClock.elapsedRealtime()
            val currentIp = com.ilkay.redmigateway.ble.NetworkUtils.getLocalIPv4Address()
            if (currentIp != null) {
                bleServerManager?.updateActiveIp(currentIp)
            }
            // A restarted server keeps the same port; starting Bluetooth again would register its
            // receivers twice.
            if (peripheralsStarted) return@post
            peripheralsStarted = true
            nsdDiscoveryManager?.start(port)
            bleServerManager?.start(port)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Telefon Geçidi",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Foreground service maintaining cellular gateway link"
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    /**
     * At every service start: did the ROM change, and can the phone still carry call audio? Then
     * the same evaluation every 15 minutes (and on battery band changes) while the service runs.
     *
     * This is the only place the loss of a precondition is announced without the user opening a
     * screen. A failure here must not take the service down with it — the gateway still carries
     * calls without the sound, and a crash would take those away too.
     */
    private fun reportHealth() {
        runCatching {
            val build = UpdateWatch.currentBuild()
            val romChanged = UpdateWatch.check(this, build)
            if (romChanged) CallManager.log("ROM build changed: $build")
        }.onFailure { Log.w(TAG, "ROM build check failed", it) }
        evaluateHealth("service start")
        if (isRunning) scheduleHealthTick()
    }

    private fun evaluateHealth(reason: String) {
        runCatching { HealthReporter.evaluate(this, reason) }
            .onFailure { Log.w(TAG, "Health check failed ($reason)", it) }
    }

    private fun scheduleHealthTick() {
        handler.removeCallbacks(healthTick)
        handler.postDelayed(healthTick, HEALTH_INTERVAL_MS)
    }

    private fun registerBatteryReceiver() {
        if (batteryReceiverRegistered) return
        runCatching {
            // Not exported: the system still delivers its own protected broadcast.
            androidx.core.content.ContextCompat.registerReceiver(
                this, batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
            )
            batteryReceiverRegistered = true
        }.onFailure {
            Log.w(TAG, "Battery receiver not registered", it)
            CallManager.log("Battery receiver not registered: ${it.javaClass.simpleName}; health follows the 15 min timer only")
        }
    }

    private fun unregisterBatteryReceiver() {
        if (!batteryReceiverRegistered) return
        runCatching { unregisterReceiver(batteryReceiver) }
            .onFailure { Log.w(TAG, "Battery receiver not unregistered", it) }
        batteryReceiverRegistered = false
        lastBatteryBand = null
    }

    private fun registerScreenOnReceiver() {
        if (screenOnReceiverRegistered) return
        runCatching {
            androidx.core.content.ContextCompat.registerReceiver(
                this,
                screenOnReceiver,
                IntentFilter(Intent.ACTION_SCREEN_ON),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            screenOnReceiverRegistered = true
        }.onFailure { Log.w(TAG, "Screen-on receiver not registered", it) }
    }

    private fun unregisterScreenOnReceiver() {
        if (!screenOnReceiverRegistered) return
        runCatching { unregisterReceiver(screenOnReceiver) }
            .onFailure { Log.w(TAG, "Screen-on receiver not unregistered", it) }
        screenOnReceiverRegistered = false
    }

    private fun propagateHotspotState(apState: Int) {
        handleWifiApStateChange(
            apState = apState,
            resolveIp = { com.ilkay.redmigateway.ble.NetworkUtils.getLocalIPv4Address() },
            updateActiveIp = { ip -> bleServerManager?.updateActiveIp(ip) },
            refreshNsd = { reason -> nsdDiscoveryManager?.refreshLocalNetwork(reason) },
        )
    }

    private fun registerWifiApStateReceiver() {
        if (wifiApStateReceiverRegistered) return
        runCatching {
            androidx.core.content.ContextCompat.registerReceiver(
                this,
                wifiApStateReceiver,
                IntentFilter(WIFI_AP_STATE_CHANGED_ACTION),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            wifiApStateReceiverRegistered = true
        }.onFailure { Log.w(TAG, "Wi-Fi AP state receiver not registered", it) }
    }

    private fun unregisterWifiApStateReceiver() {
        if (!wifiApStateReceiverRegistered) return
        runCatching { unregisterReceiver(wifiApStateReceiver) }
            .onFailure { Log.w(TAG, "Wi-Fi AP state receiver not unregistered", it) }
        wifiApStateReceiverRegistered = false
    }

    private fun isScreenInteractive(): Boolean = runCatching {
        (getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager)?.isInteractive ?: true
    }.getOrDefault(true)

    private fun buildNotification(text: String): Notification {
        // The ongoing notification always leads back to the call while one exists.
        val inCall = CallManager.currentCallState !in setOf("idle", "disconnected")
        val launchIntent = Intent(this, if (inCall) CallActivity::class.java else PhoneActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Telefon Geçidi")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_call)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification(text: String) {
        val inCall = CallManager.currentCallState !in setOf("idle", "disconnected")
        val now = SystemClock.elapsedRealtime()
        val elapsed = if (lastPostedNotificationAt == 0L) Long.MAX_VALUE else (now - lastPostedNotificationAt).coerceAtLeast(0L)
        when (
            decideNotificationPost(
                text = text,
                inCall = inCall,
                lastPostedText = lastPostedNotificationText,
                lastPostedInCall = lastPostedInCall,
                elapsedSinceLastPostMs = elapsed,
                minIntervalMs = NOTIFICATION_MIN_INTERVAL_MS,
                screenInteractive = isScreenInteractive(),
            )
        ) {
            NotificationPostAction.SKIP,
            NotificationPostAction.DEFER_UNTIL_SCREEN_ON -> {
                handler.removeCallbacks(postPendingNotification)
                pendingNotificationText = null
            }
            NotificationPostAction.POST_NOW -> {
                handler.removeCallbacks(postPendingNotification)
                pendingNotificationText = null
                postNotificationNow(text)
            }
            NotificationPostAction.DEFER_INTERVAL -> {
                pendingNotificationText = text
                handler.removeCallbacks(postPendingNotification)
                val waitMs = (lastPostedNotificationAt + NOTIFICATION_MIN_INTERVAL_MS - now).coerceAtLeast(1L)
                handler.postDelayed(postPendingNotification, waitMs)
            }
        }
    }

    private fun postNotificationNow(text: String) {
        lastPostedNotificationText = text
        lastPostedInCall = CallManager.currentCallState !in setOf("idle", "disconnected")
        lastPostedNotificationAt = SystemClock.elapsedRealtime()
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun applyForegroundTypes(callAudio: Boolean) {
        if (!isRunning || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        if (callAudio) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
        }
        callAudioOnIPhone = callAudio
        try {
            val text = statusText()
            startForeground(NOTIFICATION_ID, buildNotification(text), types)
            lastPostedNotificationText = text
            lastPostedInCall = CallManager.currentCallState !in setOf("idle", "disconnected")
            lastPostedNotificationAt = SystemClock.elapsedRealtime()
        } catch (error: Exception) {
            Log.w(TAG, "Could not change foreground service types", error)
            CallManager.log("Foreground call audio type rejected: ${error.message}")
        }
    }

    override fun onClientCountChanged(authenticatedCount: Int) {
        IPhoneReachability.changed()
        // A press the user made while the iPhone was asleep is replayed the moment it is back, and
        // the wake latency of the call beacon is measured to exactly this moment.
        if (authenticatedCount > 0) {
            BleServerManager.onControlLinkUp()
            // The iPhone is reachable again, so nothing needs waking and the retry push is cancelled.
            com.ilkay.redmigateway.push.CallWakePush.onControlLinkUp()
            CallAudioRelay.onControlClientAvailable()
        }
    }

    /** The ongoing notification: call audio on the iPhone, otherwise how the iPhone is reached. */
    private fun statusText(): String = when {
        callAudioOnIPhone -> "Görüşme sesi iPhone'da"
        else -> SmartHotspot.networkWaitingForWifi
            ?.let { "Ev/iş ağı \"$it\" menzilde · Wi-Fi'ı aç, iPhone mobil veri harcamasın" }
            ?: IPhoneReachability.notificationText()
    }

    override fun onServerError(error: String) {
        CallManager.log("Server Error: $error")
    }

    fun getAuthenticatedClientCount(): Int {
        return webSocketServer?.authenticatedCount() ?: 0
    }

    override fun onDestroy() {
        stopGateway()
        if (instance === this) instance = null
        super.onDestroy()
    }
}

internal enum class NotificationPostAction {
    SKIP,
    POST_NOW,
    DEFER_INTERVAL,
    DEFER_UNTIL_SCREEN_ON,
}

/**
 * Decides whether a foreground status notification update should post immediately, wait out the
 * coalescing interval, defer until the screen wakes, or be skipped altogether.
 *
 * While the screen is off, cosmetic reachability flips ("bağlı" <-> "uyuyor") are deferred until
 * ACTION_SCREEN_ON so they do not wake NotificationManagerService. In-call transitions always post
 * immediately so tapping the ongoing notification reaches CallActivity or PhoneActivity accurately.
 */
internal fun decideNotificationPost(
    text: String,
    inCall: Boolean,
    lastPostedText: String?,
    lastPostedInCall: Boolean?,
    elapsedSinceLastPostMs: Long,
    minIntervalMs: Long,
    screenInteractive: Boolean,
): NotificationPostAction {
    if (text == lastPostedText && inCall == lastPostedInCall) return NotificationPostAction.SKIP
    val inCallFlipped = lastPostedInCall != null && inCall != lastPostedInCall
    if (inCallFlipped) return NotificationPostAction.POST_NOW
    if (!screenInteractive) return NotificationPostAction.DEFER_UNTIL_SCREEN_ON
    return if (lastPostedText == null || elapsedSinceLastPostMs >= minIntervalMs) {
        NotificationPostAction.POST_NOW
    } else {
        NotificationPostAction.DEFER_INTERVAL
    }
}

internal const val WIFI_AP_STATE_CHANGED_ACTION = "android.net.wifi.WIFI_AP_STATE_CHANGED"
internal const val EXTRA_WIFI_AP_STATE = "wifi_state"
internal const val WIFI_AP_STATE_DISABLING = 10
internal const val WIFI_AP_STATE_DISABLED = 11
internal const val WIFI_AP_STATE_ENABLING = 12
internal const val WIFI_AP_STATE_ENABLED = 13
internal const val WIFI_AP_STATE_FAILED = 14

/**
 * SoftAP enable/disable does not trigger ConnectivityManager's Wi-Fi STA NetworkCallback.
 * Refresh local IP and NSD only on terminal SoftAP states (ENABLED / DISABLED), ignoring
 * transient DISABLING / ENABLING / FAILED transitions.
 */
internal fun shouldRefreshNetworkForWifiApState(apState: Int): Boolean =
    apState == WIFI_AP_STATE_ENABLED || apState == WIFI_AP_STATE_DISABLED

/**
 * Propagates a terminal SoftAP transition to BLE active-IP advertising and NSD refresh without
 * relaxing [NsdDiscoveryManager.WIFI_NETWORK_FILTER] to cellular or IMS networks.
 */
internal fun handleWifiApStateChange(
    apState: Int,
    resolveIp: () -> String?,
    updateActiveIp: (String) -> Unit,
    refreshNsd: (String) -> Unit,
): Boolean {
    if (!shouldRefreshNetworkForWifiApState(apState)) return false
    val reason = if (apState == WIFI_AP_STATE_ENABLED) "hotspot enabled" else "hotspot disabled"
    resolveIp()?.let(updateActiveIp)
    refreshNsd(reason)
    return true
}
