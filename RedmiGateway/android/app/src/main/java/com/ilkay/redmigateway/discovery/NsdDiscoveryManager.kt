package com.ilkay.redmigateway.discovery

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.ilkay.redmigateway.RedmiGatewayApp
import com.ilkay.redmigateway.ble.NetworkUtils

class NsdDiscoveryManager(private val context: Context) {

    companion object {
        private const val TAG = "NsdDiscoveryManager"
        const val SERVICE_TYPE = "_redmigateway._tcp"
        private const val DEBOUNCE_MS = 800L
        /** Safety ceiling so MulticastLock never stays held if NSD callbacks never fire. */
        internal const val MULTICAST_LOCK_TIMEOUT_MS = 5_000L
        /** NSD/mDNS is LAN-only; require Wi-Fi transport so cellular/IMS churn never bounces NSD. */
        internal val WIFI_NETWORK_FILTER = NsdNetworkFilter(
            transportType = NetworkCapabilities.TRANSPORT_WIFI,
            capability = NetworkCapabilities.NET_CAPABILITY_INTERNET,
        )
    }

    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private var multicastLock: WifiManager.MulticastLock? = null
    private var activePort: Int = 8787
    private var isRegistered = false
    private var isRegistering = false
    private var isRunning = false
    private var currentRegisteredName: String? = null
    @Volatile private var lastKnownIp: String? = null
    var onIpChangedListener: ((String) -> Unit)? = null

    private val handler = Handler(Looper.getMainLooper())
    private val reRegisterRunnable = Runnable {
        reRegisterService()
    }
    private val delayedRegisterRunnable = Runnable {
        if (isRunning) {
            registerService()
        } else {
            releaseMulticastLock()
        }
    }
    private val multicastLockTimeout: Runnable = Runnable {
        lockGuard.onTimeout()
    }
    private val lockGuard: MulticastLockGuard = MulticastLockGuard(
        acquireLock = { acquirePlatformMulticastLock() },
        releaseLock = { releasePlatformMulticastLock() },
        scheduleTimeout = {
            handler.removeCallbacks(multicastLockTimeout)
            handler.postDelayed(multicastLockTimeout, MULTICAST_LOCK_TIMEOUT_MS)
        },
        cancelTimeout = {
            handler.removeCallbacks(multicastLockTimeout)
        },
        onTimeoutRelease = {
            Log.w(TAG, "Releasing Wi-Fi MulticastLock after ${MULTICAST_LOCK_TIMEOUT_MS}ms safety timeout")
        },
    )

    private val registrationListener = object : NsdManager.RegistrationListener {
        override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
            isRegistered = true
            isRegistering = false
            currentRegisteredName = serviceInfo.serviceName
            Log.i(TAG, "NSD service registered successfully as '${serviceInfo.serviceName}' on port $activePort")
            releaseMulticastLock()
        }

        override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
            isRegistered = false
            isRegistering = false
            Log.w(TAG, "NSD registration failed with error code $errorCode")
            releaseMulticastLock()
        }

        override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
            isRegistered = false
            isRegistering = false
            Log.i(TAG, "NSD service unregistered successfully")
            releaseMulticastLock()
        }

        override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
            isRegistered = false
            isRegistering = false
            Log.w(TAG, "NSD unregistration failed with error code $errorCode")
            releaseMulticastLock()
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            checkNetworkChange("network available")
        }

        override fun onLost(network: Network) {
            checkNetworkChange("network lost")
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            checkNetworkChange("link properties changed")
        }
    }

    fun start(port: Int) {
        this.activePort = port
        if (isRunning) return
        isRunning = true

        registerNetworkCallback()
        registerService()
    }

    fun updatePort(port: Int) {
        if (this.activePort != port) {
            this.activePort = port
            triggerDebouncedReRegistration()
        }
    }

    /**
     * Re-checks local IPv4 interfaces and refreshes NSD + [onIpChangedListener] when the address
     * changed. Used for SoftAP/hotspot transitions that do not fire the Wi-Fi STA NetworkCallback.
     */
    fun refreshLocalNetwork(trigger: String) {
        handler.post {
            if (!isRunning) return@post
            checkNetworkChange(trigger)
        }
    }

    fun stop() {
        if (!isRunning) return
        isRunning = false
        handler.removeCallbacks(reRegisterRunnable)
        handler.removeCallbacks(delayedRegisterRunnable)
        unregisterNetworkCallback()
        unregisterService()
        releaseMulticastLock()
        Log.i(TAG, "NsdDiscoveryManager stopped")
    }

    private fun acquireMulticastLock() {
        lockGuard.acquire()
    }

    private fun releaseMulticastLock() {
        lockGuard.release()
    }

    private fun acquirePlatformMulticastLock() {
        try {
            if (multicastLock == null) {
                // Critical for Xiaomi MIUI / HyperOS power management: non-ref-counted multicast lock
                multicastLock = wifiManager?.createMulticastLock("RedmiGatewayNsdLock")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (multicastLock?.isHeld == false) {
                multicastLock?.acquire()
                Log.d(TAG, "Acquired Wi-Fi MulticastLock")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to acquire MulticastLock: ${e.message}")
        }
    }

    private fun releasePlatformMulticastLock() {
        try {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
                Log.d(TAG, "Released Wi-Fi MulticastLock")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to release MulticastLock: ${e.message}")
        }
    }

    private fun registerNetworkCallback() {
        try {
            val builder = NetworkRequest.Builder()
            WIFI_NETWORK_FILTER.applyTo(
                addTransport = { builder.addTransportType(it) },
                addCapability = { builder.addCapability(it) },
            )
            connectivityManager?.registerNetworkCallback(builder.build(), networkCallback)
        } catch (e: Exception) {
            Log.w(TAG, "Could not register NetworkCallback: ${e.message}")
        }
    }

    private fun unregisterNetworkCallback() {
        try {
            connectivityManager?.unregisterNetworkCallback(networkCallback)
        } catch (e: Exception) {
            Log.w(TAG, "Could not unregister NetworkCallback: ${e.message}")
        }
    }

    @Synchronized
    private fun checkNetworkChange(trigger: String) {
        val currentIp = NetworkUtils.getLocalIPv4Address()
        if (shouldPropagateIpChange(lastKnownIp, currentIp)) {
            Log.i(TAG, "Network change detected ($trigger): old IP=$lastKnownIp, new IP=$currentIp")
            lastKnownIp = currentIp
            triggerDebouncedReRegistration()
            if (currentIp != null) {
                onIpChangedListener?.invoke(currentIp)
            }
        }
    }

    private fun triggerDebouncedReRegistration() {
        handler.removeCallbacks(reRegisterRunnable)
        handler.postDelayed(reRegisterRunnable, DEBOUNCE_MS)
    }

    private fun reRegisterService() {
        if (!isRunning) return
        Log.i(TAG, "Re-registering NSD service on port $activePort...")
        handler.removeCallbacks(delayedRegisterRunnable)
        if (isRegistered || isRegistering) {
            acquireMulticastLock()
            unregisterService()
        }
        // Allow brief interval for unregistration before registering anew; registerService()
        // acquires its own MulticastLock (and fresh 5s safety timeout) right before registering.
        handler.postDelayed(delayedRegisterRunnable, 300L)
    }

    private fun registerService() {
        if (isRegistered || isRegistering || nsdManager == null) {
            releaseMulticastLock()
            return
        }
        isRegistering = true
        acquireMulticastLock()

        val deviceId = RedmiGatewayApp.getOpaqueDeviceId()
        val serviceInfo = NsdServiceInfo().apply {
            serviceType = SERVICE_TYPE
            serviceName = "RedmiGateway-$deviceId"
            port = activePort

            // Non-sensitive operational metadata TXT records
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                setAttribute("v", "2")
                setAttribute("id", deviceId)
                setAttribute("audio", "relay_udp_pcm")
                setAttribute("ble", "1")
                setAttribute("tls", "0")
            }
        }

        try {
            nsdManager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, registrationListener)
            lastKnownIp = NetworkUtils.getLocalIPv4Address()
        } catch (e: Exception) {
            isRegistering = false
            Log.e(TAG, "Exception during NSD service registration: ${e.message}", e)
            releaseMulticastLock()
        }
    }

    private fun unregisterService() {
        if ((isRegistered || isRegistering) && nsdManager != null) {
            try {
                nsdManager.unregisterService(registrationListener)
            } catch (e: Exception) {
                Log.w(TAG, "Exception during NSD unregisterService: ${e.message}")
            }
        }
        isRegistered = false
        isRegistering = false
    }
}

/**
 * Tracks a non-reference-counted MulticastLock with a bounded safety timeout so a missing NSD
 * callback never leaves the Wi-Fi multicast filter disabled indefinitely.
 */
internal class MulticastLockGuard(
    private val acquireLock: () -> Unit,
    private val releaseLock: () -> Unit,
    private val scheduleTimeout: () -> Unit,
    private val cancelTimeout: () -> Unit,
    private val onTimeoutRelease: () -> Unit = {},
) {
    @Volatile var isHeld: Boolean = false
        private set

    @Synchronized
    fun acquire() {
        if (!isHeld) {
            acquireLock()
            isHeld = true
        }
        scheduleTimeout()
    }

    @Synchronized
    fun release() {
        cancelTimeout()
        if (isHeld) {
            isHeld = false
            releaseLock()
        }
    }

    @Synchronized
    fun onTimeout() {
        if (!isHeld) return
        onTimeoutRelease()
        isHeld = false
        releaseLock()
    }
}

/** Captures the NetworkRequest filter applied by [NsdDiscoveryManager] so tests can assert Wi-Fi-only matching. */
internal data class NsdNetworkFilter(
    val transportType: Int,
    val capability: Int,
) {
    fun applyTo(
        addTransport: (Int) -> Unit,
        addCapability: (Int) -> Unit,
    ) {
        addTransport(transportType)
        addCapability(capability)
    }

    fun matches(transports: Set<Int>, capabilities: Set<Int>): Boolean =
        transportType in transports && capability in capabilities
}

/** Returns true only when the active local IPv4 address actually changed. */
internal fun shouldPropagateIpChange(lastKnownIp: String?, currentIp: String?): Boolean =
    currentIp != lastKnownIp
