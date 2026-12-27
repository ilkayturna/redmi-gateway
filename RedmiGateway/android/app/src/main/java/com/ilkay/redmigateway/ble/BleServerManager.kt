package com.ilkay.redmigateway.ble

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import com.ilkay.redmigateway.RedmiGatewayApp
import com.ilkay.redmigateway.security.BridgeCrypto
import com.ilkay.redmigateway.security.PairingStore
import com.ilkay.redmigateway.telecom.CallManager
import com.ilkay.redmigateway.telecom.IncomingCallPresenter
import org.json.JSONObject
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Bluetooth LE companion: presence, the current IP/port for discovery, and a wake-up path.
 *
 * iOS keeps a Bluetooth connection alive for a suspended app and wakes it on notifications, so
 * the call-state characteristic is how a locked iPhone learns about an incoming call. Once an
 * iPhone is paired with a key (protocol 2), state notifications are sealed with AES-GCM and call
 * control writes must be sealed, fresh and sequence-increasing; plain JSON is only accepted while
 * no keyed pairing exists. BLE never carries call audio.
 */
class BleServerManager(private val context: Context) : CallManager.CallListener, CallManager.WaitingListener {

    companion object {
        private const val TAG = "BleServerManager"
        private const val SEALED_VERSION: Byte = 2
        /** ATT_MTU before any exchange: a notification carries at most this minus the 3 byte header. */
        private const val ATT_DEFAULT_MTU = 23
        private const val ATT_HEADER_BYTES = 3
        private const val MAX_CONTROL_AGE_MS = 60_000L
        private const val SUBSCRIBE_GRACE_MS = 10_000L
        private const val SWIPED_AWAY_GRACE_MS = 3_000L
        private const val BEACON_MAJORS = 4
        private const val PULSE_MS = 10_000L
    /** How long to wait before asking a Bluetooth-linked but socket-less iPhone to reconnect. */
    private const val SOCKET_NUDGE_FIRST_MS = 8_000L
    /**
     * How long a socket must stay up before the idle wake backoff is cleared. Below this the
     * sockets are the fifty millisecond kind that iOS suspends, not a real recovery.
     */
    private const val SOCKET_HEALTHY_MS = 60_000L
        /** How long a manual "take the audio" press asks the iPhone to wake. */
        private const val TRANSFER_WAKE_MS = 8_000L
        private val BLE_STATE_AAD = "phonebridge-ble-state".toByteArray(Charsets.UTF_8)
        private val BLE_CONTROL_AAD = "phonebridge-ble-control".toByteArray(Charsets.UTF_8)
        @Volatile private var current: BleServerManager? = null

        fun diagnostics(): JSONObject {
            val server = current ?: return JSONObject().put("running", false)
            return JSONObject()
                .put("running", server.isServerRunning)
                .put("advertising", server.isAdvertising)
                .put("centrals", server.connectedDevices.size)
                .put("subscribed", server.subscribedDevices.count { it.value.contains(BleConstants.CHAR_STATE_UUID) })
                .put("sealed", PairingStore.pairedClient() != null)
                .put("reconnectPulses", server.reconnectPulses)
                .put("mtu", server.mtuByDevice.values.minOrNull() ?: ATT_DEFAULT_MTU)
                .put("notificationRoom", server.reportedNotificationRoom)
                .put("skippedNotifications", server.skippedNotifications)
                .put("chunkedNotifications", server.chunkedNotifications)
                .put("wakeToConnectMs", server.wakeToConnectMs)
                .put("silentPushesSent", com.ilkay.redmigateway.push.CallWakePush.sent)
                .put("lastSilentPushAgoMs", com.ilkay.redmigateway.push.CallWakePush.lastPushAgoMs)
        }

        /** Bluetooth links to this Redmi that still listen; in practice only the paired iPhone connects. */
        fun linkedCentrals(): Int = current?.listeningCentrals() ?: 0

        /** The iPhone's Bluetooth links die at once, as with a pairing only the iPhone still has (BleBondWatch). */
        fun pairingLooksStale(): Boolean = current?.let { server -> synchronized(server.bondWatch) { server.bondWatch.suspected } } == true

        /**
         * The iPhone is back on the control link. When a wake beacon was asking for it, this is the
         * moment the wake latency is measured to - the number the beacon exists for.
         */
        fun onControlLinkUp() {
            val server = current ?: return
            val started = server.beaconStartedAt
            if (started == 0L) return
            server.beaconStartedAt = 0L
            server.wakeToConnectMs = android.os.SystemClock.elapsedRealtime() - started
            Log.i(TAG, "iPhone connected ${server.wakeToConnectMs} ms after the wake beacon started")
        }

        /**
         * The user asked the iPhone to take the call audio. An iPhone with its screen off may
         * refuse the pickup, and only the region beacon brings the app forward, so the beacon is
         * lit for a few seconds while the request is in flight. A Redmi with no beacon support
         * simply does nothing here.
         */
        fun wakeForAudioTransfer() {
            val server = current ?: return
            server.mainHandler.post {
                server.transferWakeUntil = android.os.SystemClock.elapsedRealtime() + TRANSFER_WAKE_MS
                server.updateCallBeacon()
                if (com.ilkay.redmigateway.service.GatewayService.authenticatedClientCount() == 0 &&
                    server.listeningCentrals() > 0) {
                    server.nudgeMissingSocket()
                }
                server.mainHandler.postDelayed({ server.updateCallBeacon() }, TRANSFER_WAKE_MS + 200)
            }
        }
    }

    private var lastControlSeq = 0L
    /** Highest new journal seq observed while no WebSocket client was connected. */
    @Volatile private var pendingJournalCallSeq = 0L
    @Volatile private var pendingJournalSmsSeq = 0L
    private var journalNudgeAttempts = 0

    // New journal entries change the "k"/"m" fields of the call state, so a sleeping iPhone
    // wakes up for a new SMS or missed call and fetches it.
    private val callJournalListener = object : com.ilkay.redmigateway.journal.CallJournal.Listener {
        override fun onCallJournalEntry(entry: com.ilkay.redmigateway.journal.CallJournal.Entry) {
            notifyJournalChange()
            if (entry.type == "missed") {
                wakeForNews("missed call")
                noteUndeliveredCallJournal(entry.seq)
            }
        }
    }
    private val smsJournalListener = object : com.ilkay.redmigateway.journal.SmsJournal.Listener {
        override fun onSmsJournalEntry(entry: com.ilkay.redmigateway.journal.SmsJournal.Entry) {
            notifyJournalChange()
            if (entry.box == "inbox") {
                wakeForNews("SMS")
                noteUndeliveredSmsJournal(entry.seq)
            }
        }
    }

    private fun noteUndeliveredCallJournal(seq: Long) {
        if (com.ilkay.redmigateway.service.GatewayService.authenticatedClientCount() > 0) return
        mainHandler.post {
            if (seq > pendingJournalCallSeq) {
                pendingJournalCallSeq = seq
                journalNudgeAttempts = 0
                if (listeningCentrals() > 0) scheduleSocketNudge(SOCKET_NUDGE_FIRST_MS)
            }
        }
    }

    private fun noteUndeliveredSmsJournal(seq: Long) {
        if (com.ilkay.redmigateway.service.GatewayService.authenticatedClientCount() > 0) return
        mainHandler.post {
            if (seq > pendingJournalSmsSeq) {
                pendingJournalSmsSeq = seq
                journalNudgeAttempts = 0
                if (listeningCentrals() > 0) scheduleSocketNudge(SOCKET_NUDGE_FIRST_MS)
            }
        }
    }

    private fun notifyJournalChange() {
        mainHandler.post { charState?.let { notifyCharacteristicToSubscribers(it, buildStateBytes()) } }
    }
    private val mtuByDevice = java.util.concurrent.ConcurrentHashMap<String, Int>()
    /** Last payload size already reported per device, so the MTU warning is logged once. */
    private val mtuWarned = java.util.concurrent.ConcurrentHashMap<String, Int>()
    /** Notifications that could not fit the ATT MTU; visible in diagnostics. */
    @Volatile private var skippedNotifications = 0
    /** Frames that were split into chunks instead of being dropped. */
    @Volatile private var chunkedNotifications = 0
    /** Bytes per notification the iPhone reported through its control channel, 0 until it does. */
    @Volatile private var reportedNotificationRoom = 0
    private val notifyLock = Any()
    /** Until when a manual "take the audio" press keeps the wake beacon lit. */
    @Volatile private var transferWakeUntil = 0L
    /** When the wake beacon last started, and how long the iPhone then took to connect. */
    @Volatile private var beaconStartedAt = 0L
    @Volatile private var wakeToConnectMs = -1L
    // A long read continues at an offset; it must see the same sealed bytes as its first part.
    @Volatile private var lastStateRead = ByteArray(0)

    private val bluetoothManager: BluetoothManager? =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager?.adapter
    private var advertiser: BluetoothLeAdvertiser? = null
    private var gattServer: BluetoothGattServer? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var activePort: Int = 8787
    @Volatile
    private var activeIp: String? = null

    private val connectedDevices = ConcurrentHashMap.newKeySet<BluetoothDevice>()
    private val subscribedDevices = ConcurrentHashMap<BluetoothDevice, MutableSet<java.util.UUID>>()
    // A swiped-away iPhone app turns call-state updates off, but iOS can keep the Bluetooth link
    // itself up. Such a link reaches nobody. A link kept across a restart of this app has no
    // record either way and still counts, because the iPhone keeps listening on the same handle.
    private val stoppedListening = ConcurrentHashMap.newKeySet<BluetoothDevice>()

    // ---- Socket nudge ----
    //
    // Measured on the device on 16.10.2026: the iPhone held its Bluetooth link for minutes while
    // its WebSocket was gone, and the Redmi did nothing about it. iPhoneLinked() counted the
    // Bluetooth link as "linked", so no reconnect pulse was ever scheduled, and the call state
    // is only pushed over Bluetooth when it changes, so nothing was sent either. The user sees
    // "the iPhone is not connected" and has to open the app by hand, which is the exact complaint
    // this is meant to answer.
    //
    // The iOS side already reacts to a Bluetooth call-state notification by calling
    // reconnectNow(reason: "Bluetooth call state"), so a state frame is all it takes to ask for
    // the socket back. This resends that frame while the socket is missing.
    private var socketNudgeScheduled = false
    private var socketNudges = 0
    /** When the socket first looked healthy in the current run, or null while it does not. */
    private var socketHealthySince: Long? = null
    private val socketNudge = Runnable { socketNudgeScheduled = false; nudgeMissingSocket() }
    private val socketHealthyCheck = Runnable { confirmSocketHealthy() }

    private fun listeningCentrals() = connectedDevices.count { it !in stoppedListening }

    /** When each central connected, so a link that dies at once is told apart from a real one. */
    private val connectedAt = ConcurrentHashMap<String, Long>()
    /** Guarded by its own monitor: the GATT callbacks arrive on binder threads. */
    private val bondWatch = BleBondWatch()

    private fun noteLinkEnded(heldMs: Long?, reachedGatt: Boolean) {
        val changed = synchronized(bondWatch) {
            bondWatch.linkEnded(android.os.SystemClock.elapsedRealtime(), heldMs, reachedGatt)
        }
        if (!changed) return
        CallManager.log("Bluetooth: the iPhone's link drops right after connecting; it probably keeps an old pairing for this Redmi (forget it in the iPhone's Bluetooth settings)")
        mainHandler.post { runCatching { com.ilkay.redmigateway.service.HealthReporter.evaluate(context, "bluetooth pairing") } }
    }

    private fun noteLinkWorks() {
        val changed = synchronized(bondWatch) { bondWatch.linkWorks() }
        if (!changed) return
        CallManager.log("Bluetooth: the iPhone's link works again")
        mainHandler.post { runCatching { com.ilkay.redmigateway.service.HealthReporter.evaluate(context, "bluetooth pairing") } }
    }
    private val clientLastSeq = ConcurrentHashMap<String, Long>()
    private val stateSeq = AtomicLong(0)

    private data class PreparedWriteEntry(
        val characteristic: BluetoothGattCharacteristic,
        val offset: Int,
        val value: ByteArray
    )
    private val preparedWrites = ConcurrentHashMap<BluetoothDevice, MutableList<PreparedWriteEntry>>()

    private var isAdvertising = false
    private var advertiseStarting = false
    private var isServerRunning = false
    private var shouldBeRunning = false
    private var isReceiverRegistered = false

    private var charDeviceInfo: BluetoothGattCharacteristic? = null
    private var charState: BluetoothGattCharacteristic? = null
    private var charCallControl: BluetoothGattCharacteristic? = null
    private var charHeartbeat: BluetoothGattCharacteristic? = null

    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                when (state) {
                    BluetoothAdapter.STATE_ON -> {
                        Log.i(TAG, "Bluetooth turned ON: recovering BLE companion server and advertiser")
                        if (shouldBeRunning) {
                            mainHandler.postDelayed({
                                restartBleServer()
                            }, 500L)
                        }
                    }
                    BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                        Log.i(TAG, "Bluetooth turned OFF: safely tearing down BLE GATT server and advertiser")
                        tearDownGattServerAndAdvertiser()
                    }
                }
            }
        }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            isAdvertising = true
            advertiseStarting = false
            Log.i(TAG, "BLE advertising started successfully")
            // A start that raced a freshly linked iPhone is undone here, where its result is known.
            if (beaconCallback == null && shouldBeRunning && iPhoneLinked()) {
                Log.i(TAG, "iPhone linked while advertising started; stopping it")
                stopAdvertising()
            }
        }

        override fun onStartFailure(errorCode: Int) {
            isAdvertising = false
            advertiseStarting = false
            Log.w(TAG, "BLE advertising failed to start, error code: $errorCode")
        }
    }

    private val gattServerCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                Log.i(TAG, "BLE client connected: ${device.address}")
                connectedAt[device.address] = android.os.SystemClock.elapsedRealtime()
                connectedDevices.add(device)
                linkChanged()
                mainHandler.postDelayed({
                    val subscribed = subscribedDevices[device]?.contains(BleConstants.CHAR_STATE_UUID) == true
                    if (connectedDevices.contains(device) && !subscribed) {
                        Log.i(TAG, "BLE client kept its link across a gateway restart; call state still reaches it")
                    }
                }, SUBSCRIBE_GRACE_MS)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                Log.i(TAG, "BLE client disconnected: ${device.address}")
                val reachedGatt = mtuByDevice.containsKey(device.address) || subscribedDevices[device]?.isNotEmpty() == true
                val heldMs = connectedAt.remove(device.address)?.let { android.os.SystemClock.elapsedRealtime() - it }
                mtuByDevice.remove(device.address)
                connectedDevices.remove(device)
                if (connectedDevices.isEmpty()) reportedNotificationRoom = 0
                subscribedDevices.remove(device)
                stoppedListening.remove(device)
                preparedWrites.remove(device)
                linkChanged()
                noteLinkEnded(heldMs, reachedGatt)
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            mtuByDevice[device.address] = mtu
            mtuWarned.remove(device.address)
            Log.i(TAG, "BLE MTU $mtu")
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (!hasConnectPermission()) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
                return
            }

            val value = when (characteristic.uuid) {
                BleConstants.CHAR_DEVICE_INFO_UUID -> buildDeviceInfoJson().toByteArray(Charsets.UTF_8)
                BleConstants.CHAR_STATE_UUID ->
                    if (offset == 0) buildStateBytes().also { lastStateRead = it } else lastStateRead
                BleConstants.CHAR_HEARTBEAT_UUID -> System.currentTimeMillis().toString().toByteArray(Charsets.UTF_8)
                else -> null
            }

            if (value != null) {
                val sliced = if (offset < value.size) value.copyOfRange(offset, value.size) else ByteArray(0)
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, sliced)
            } else {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            if (!hasConnectPermission()) {
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
                }
                return
            }

            // ADV-04: Support prepared write chunks for payloads exceeding MTU
            if (preparedWrite) {
                if (value != null) {
                    val list = preparedWrites.computeIfAbsent(device) {
                        Collections.synchronizedList(mutableListOf())
                    }
                    list.add(PreparedWriteEntry(characteristic, offset, value))
                }
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
                }
                return
            }

            var success = false
            var responseBytes: ByteArray? = null

            if (characteristic.uuid == BleConstants.CHAR_CALL_CONTROL_UUID && value != null) {
                responseBytes = handleCallControlWrite(device, value)
                success = true
            } else if (characteristic.uuid == BleConstants.CHAR_HEARTBEAT_UUID && value != null) {
                success = true
                responseBytes = value
            }

            if (responseNeeded) {
                gattServer?.sendResponse(
                    device,
                    requestId,
                    if (success) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE,
                    offset,
                    responseBytes
                )
            }

            if (characteristic.uuid == BleConstants.CHAR_CALL_CONTROL_UUID && responseBytes != null) {
                notifyCharacteristicToSubscribers(characteristic, responseBytes)
            }
        }

        override fun onExecuteWrite(
            device: BluetoothDevice,
            requestId: Int,
            execute: Boolean
        ) {
            if (!hasConnectPermission()) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
                return
            }

            val entries = preparedWrites.remove(device)
            if (!execute || entries.isNullOrEmpty()) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                return
            }

            val byChar = entries.groupBy { it.characteristic }
            for ((characteristic, chunkList) in byChar) {
                val sorted = chunkList.sortedBy { it.offset }
                val totalSize = sorted.sumOf { it.value.size }
                val combined = ByteArray(totalSize)
                var curr = 0
                for (chunk in sorted) {
                    System.arraycopy(chunk.value, 0, combined, curr, chunk.value.size)
                    curr += chunk.value.size
                }

                if (characteristic.uuid == BleConstants.CHAR_CALL_CONTROL_UUID) {
                    // handleCallControlWrite always returns a reply, including for commands it
                    // rejects, because the iPhone needs an answer either way. The previous
                    // `if (responseBytes != null)` was therefore always true, which the compiler
                    // said out loud; responseBytes was not read anywhere else.
                    notifyCharacteristicToSubscribers(
                        characteristic, handleCallControlWrite(device, combined))
                }
                // A heartbeat write carries no payload to answer with.
            }

            gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
        }

        override fun onDescriptorReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            descriptor: BluetoothGattDescriptor
        ) {
            if (!hasConnectPermission()) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
                return
            }

            if (descriptor.uuid == BleConstants.CCCD_UUID) {
                val charUuid = descriptor.characteristic.uuid
                val subs = subscribedDevices[device]
                val isSubbed = subs?.contains(charUuid) == true
                val response = if (isSubbed) {
                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                } else {
                    BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                }
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, response)
            } else {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            if (!hasConnectPermission()) {
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
                }
                return
            }

            if (descriptor.uuid == BleConstants.CCCD_UUID && value != null) {
                val charUuid = descriptor.characteristic.uuid
                val enabled = value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ||
                    value.contentEquals(BluetoothGattDescriptor.ENABLE_INDICATION_VALUE)

                val subs = subscribedDevices.computeIfAbsent(device) { ConcurrentHashMap.newKeySet() }
                if (enabled) {
                    subs.add(charUuid)
                } else {
                    subs.remove(charUuid)
                }
                if (charUuid == BleConstants.CHAR_STATE_UUID) {
                    Log.i(TAG, "BLE call-state updates ${if (enabled) "enabled" else "disabled"}")
                    if (enabled) stoppedListening.remove(device) else stoppedListening.add(device)
                    if (enabled) noteLinkWorks()
                    linkChanged(quick = !enabled)
                }

                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
                }
            } else {
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
                }
            }
        }
    }

    fun start(port: Int) {
        current = this
        this.activePort = port
        this.shouldBeRunning = true
        registerBluetoothReceiver()
        restartBleServer()
        com.ilkay.redmigateway.service.IPhoneReachability.addListener(reachabilityListener)
        linkChanged()
    }

    fun updatePort(port: Int) {
        this.activePort = port
    }

    private var lastAnnouncedAddresses: List<String> = emptyList()

    fun updateActiveIp(ip: String) {
        val addresses = NetworkUtils.localAddresses()
        val changed = this.activeIp != ip || addresses != lastAnnouncedAddresses
        this.activeIp = ip
        lastAnnouncedAddresses = addresses
        Log.i(TAG, "Active IP updated: $ip (changed=$changed)")
        if (changed && isServerRunning) {
            charDeviceInfo?.let { char ->
                val bytes = buildDeviceInfoJson().toByteArray(Charsets.UTF_8)
                notifyCharacteristicToSubscribers(char, bytes)
            }
            charState?.let { char -> notifyCharacteristicToSubscribers(char, buildStateBytes()) }
        }
    }

    fun stop() {
        if (current === this) current = null
        this.shouldBeRunning = false
        unregisterBluetoothReceiver()
        CallManager.removeListener(this)
        CallManager.removeWaitingListener(this)
        com.ilkay.redmigateway.service.IPhoneReachability.removeListener(reachabilityListener)
        mainHandler.removeCallbacks(reconnectPulse)
        pulseScheduled = false
        nextPulseFromNews = false
        pulseUntil = 0L
        mainHandler.removeCallbacks(socketNudge)
        mainHandler.removeCallbacks(socketHealthyCheck)
        socketNudgeScheduled = false
        socketNudges = 0
        socketHealthySince = null
        pendingJournalCallSeq = 0L
        pendingJournalSmsSeq = 0L
        journalNudgeAttempts = 0
        stopCallBeacon()
        tearDownGattServerAndAdvertiser()
        Log.i(TAG, "BleServerManager stopped")
    }

    private fun registerBluetoothReceiver() {
        if (!isReceiverRegistered) {
            try {
                val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
                context.registerReceiver(bluetoothReceiver, filter)
                isReceiverRegistered = true
                Log.d(TAG, "Registered BluetoothAdapter state receiver")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to register bluetoothReceiver: ${e.message}")
            }
        }
    }

    private fun unregisterBluetoothReceiver() {
        if (isReceiverRegistered) {
            try {
                context.unregisterReceiver(bluetoothReceiver)
                isReceiverRegistered = false
                Log.d(TAG, "Unregistered BluetoothAdapter state receiver")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to unregister bluetoothReceiver: ${e.message}")
            }
        }
    }

    private fun restartBleServer() {
        if (!shouldBeRunning) return
        tearDownGattServerAndAdvertiser()

        if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled) {
            Log.w(TAG, "Bluetooth is not available or disabled; BLE companion will start automatically once enabled")
            return
        }

        if (!hasConnectPermission() || !hasAdvertisePermission()) {
            Log.w(TAG, "Missing Bluetooth permissions; BLE companion server cannot start")
            return
        }

        try {
            setupGattServer()
            startAdvertising()
            CallManager.addListener(this)
            CallManager.addWaitingListener(this)
            com.ilkay.redmigateway.journal.CallJournal.get(context).addListener(callJournalListener)
            com.ilkay.redmigateway.journal.SmsJournal.get(context).addListener(smsJournalListener)
            isServerRunning = true
            Log.i(TAG, "BleServerManager started for port $activePort")
        } catch (e: Exception) {
            Log.e(TAG, "Error starting BleServerManager: ${e.message}", e)
        }
    }

    private fun tearDownGattServerAndAdvertiser() {
        stopAdvertising()
        CallManager.removeListener(this)
        CallManager.removeWaitingListener(this)
        com.ilkay.redmigateway.journal.CallJournal.get(context).removeListener(callJournalListener)
        com.ilkay.redmigateway.journal.SmsJournal.get(context).removeListener(smsJournalListener)
        try {
            gattServer?.clearServices()
            gattServer?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Error closing GATT server: ${e.message}")
        }
        gattServer = null
        connectedDevices.clear()
        reportedNotificationRoom = 0
        subscribedDevices.clear()
        stoppedListening.clear()
        linkChanged()
        clientLastSeq.clear()
        preparedWrites.clear()
        isServerRunning = false
    }

    private fun setupGattServer() {
        gattServer = bluetoothManager?.openGattServer(context, gattServerCallback) ?: return

        val service = BluetoothGattService(
            BleConstants.SERVICE_UUID,
            BluetoothGattService.SERVICE_TYPE_PRIMARY
        )

        // 1. Device Info (Read + Notify)
        val devInfo = BluetoothGattCharacteristic(
            BleConstants.CHAR_DEVICE_INFO_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ
        ).apply {
            addDescriptor(createCccdDescriptor())
        }
        charDeviceInfo = devInfo
        service.addCharacteristic(devInfo)

        // 2. Call State (Read + Notify)
        val stateChar = BluetoothGattCharacteristic(
            BleConstants.CHAR_STATE_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ
        ).apply {
            addDescriptor(createCccdDescriptor())
        }
        charState = stateChar
        service.addCharacteristic(stateChar)

        // 3. Call Control (Write + Write_No_Response + Notify)
        val controlChar = BluetoothGattCharacteristic(
            BleConstants.CHAR_CALL_CONTROL_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE or
                BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE or
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        ).apply {
            addDescriptor(createCccdDescriptor())
        }
        charCallControl = controlChar
        service.addCharacteristic(controlChar)

        // 4. Heartbeat (Read + Write + Notify)
        val hbChar = BluetoothGattCharacteristic(
            BleConstants.CHAR_HEARTBEAT_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ or
                BluetoothGattCharacteristic.PROPERTY_WRITE or
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE
        ).apply {
            addDescriptor(createCccdDescriptor())
        }
        charHeartbeat = hbChar
        service.addCharacteristic(hbChar)

        gattServer?.addService(service)
    }

    private fun createCccdDescriptor(): BluetoothGattDescriptor {
        return BluetoothGattDescriptor(
            BleConstants.CCCD_UUID,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
        )
    }

    private fun startAdvertising() {
        if (advertiser == null) {
            advertiser = bluetoothAdapter?.bluetoothLeAdvertiser
        }
        if (advertiser == null) {
            Log.w(TAG, "BluetoothLeAdvertiser is not supported on this device")
            return
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_POWER)
            .setConnectable(true)
            .setTimeout(0)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .build()

        val opaqueId = RedmiGatewayApp.getOpaqueDeviceId()
        val idBytes = opaqueId.toByteArray(Charsets.UTF_8)

        // Primary advertisement (18 bytes): 128-bit Service UUID (fits within 31-byte legacy limit)
        val advertiseData = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(ParcelUuid(BleConstants.SERVICE_UUID))
            .build()

        // Scan response (26 bytes): 128-bit Service Data containing opaque device ID (merged by CoreBluetooth)
        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceData(ParcelUuid(BleConstants.SERVICE_UUID), idBytes)
            .build()

        try {
            advertiser?.startAdvertising(settings, advertiseData, scanResponse, advertiseCallback)
            advertiseStarting = true
        } catch (e: Exception) {
            advertiseStarting = false
            Log.e(TAG, "Failed to start BLE advertising: ${e.message}", e)
        }
    }

    /**
     * Advertise only while the iPhone has to find this Redmi again.
     *
     * A paired iPhone that already holds a Bluetooth link or an authenticated socket needs no
     * advertisement, yet the balanced advertiser kept transmitting four times a second on three
     * channels for the whole call. That is radio time and heat on a phone whose Wi-Fi retries
     * already run at 25 %. Advertising comes back the moment the link drops, so reconnecting is
     * unchanged. The call wake beacon owns the advertiser while it runs.
     */
    private fun syncIdleAdvertising() {
        if (!shouldBeRunning) return
        if (beaconCallback != null) return
        if (iPhoneLinked()) {
            if (isAdvertising) {
                Log.i(TAG, "iPhone is linked; BLE advertising paused until it must find this Redmi")
                stopAdvertising()
            }
        } else if (!isAdvertising && !advertiseStarting) {
            Log.i(TAG, "iPhone has no link; BLE advertising on")
            startAdvertising()
        }
    }

    // ---- Call wake beacon ----
    //
    // iOS relaunches an app for iBeacon region events even after the person swiped it away,
    // which Bluetooth notifications cannot do. While an incoming call rings and the iPhone has
    // not confirmed showing it, the Redmi advertises an iBeacon whose UUID is derived from the
    // pairing key; the iPhone monitors that region and wakes up to present the call.

    private var beaconCallback: AdvertiseCallback? = null
    private var activeBeaconProfile: CallWakePolicy.BeaconProfile = CallWakePolicy.BeaconProfile.OFF
    private var beaconMajor = 0
    private val beaconCheck = object : Runnable {
        override fun run() {
            updateCallBeacon()
            if (beaconCallback != null) {
                val interval = CallWakePolicy.beaconCheckIntervalMs(activeBeaconProfile)
                    .coerceAtLeast(CallWakePolicy.BEACON_CHECK_FAST_MS)
                mainHandler.postDelayed(this, interval)
            }
        }
    }

    private fun updateCallBeacon() {
        val nowWall = System.currentTimeMillis()
        val ringingHere = CallManager.currentCallState == "ringing" && CallManager.currentDirection == "incoming" &&
            IncomingCallPresenter.presentedOnIPhoneCallId != CallManager.currentCallId
        // An outgoing call wakes the iPhone the same way an incoming one does. A sleeping iPhone
        // holds its Bluetooth link but no socket, so the reconnect pulse (which needs no link at
        // all) never fires and the call audio would stay on the Redmi until somebody opens the app.
        // The call is the bound, not a fixed window: a 30 second one went dark while the iPhone was
        // still waking (measured: it connected 58 seconds into the call).
        val outgoingHere = CallWakePolicy.outgoingAsksForWake(
            live = CallManager.currentCallState in setOf("dialing", "connecting", "active"),
            hasControlLink = com.ilkay.redmigateway.service.GatewayService.authenticatedClientCount() > 0,
            addedAtMillis = CallManager.addedAtMillis,
            nowMillis = nowWall
        ) && CallManager.currentDirection == "outgoing"
        val outgoingAgeMs = if (CallManager.addedAtMillis > 0L) (nowWall - CallManager.addedAtMillis).coerceAtLeast(0L) else 0L
        val pulsing = android.os.SystemClock.elapsedRealtime() < pulseUntil
        // A manual "take the audio" press right now: an iPhone whose screen is off may refuse the
        // pickup, and the region beacon is the only thing that brings the app forward. Bounded to
        // a few seconds, so it never competes with a ringing call.
        val transferring = android.os.SystemClock.elapsedRealtime() < transferWakeUntil &&
            CallManager.currentCallState in setOf("dialing", "connecting", "active")
        val desired = if (shouldBeRunning) {
            CallWakePolicy.beaconProfile(ringingHere, outgoingHere, transferring, pulsing, outgoingAgeMs)
        } else {
            CallWakePolicy.BeaconProfile.OFF
        }
        when {
            desired == CallWakePolicy.BeaconProfile.OFF -> stopCallBeacon(resumeIdle = true)
            beaconCallback == null -> startCallBeacon(desired)
            desired != activeBeaconProfile -> {
                stopCallBeacon(resumeIdle = false)
                startCallBeacon(desired)
            }
        }
    }

    // ---- Reconnect pulse ----
    //
    // A swiped-away iPhone app loses its Bluetooth link, and iOS does not relaunch it for
    // Bluetooth. While the paired iPhone has neither link, the same beacon is shown for a few
    // seconds now and then: iOS relaunches the app for the region entry, it reconnects over
    // Bluetooth and is back to "connected, asleep" without being opened. The pause between
    // pulses lets iOS see the region empty again; nobody hears the pulses while the iPhone is away.

    @Volatile private var reconnectPulses = 0
    private var pulseUntil = 0L
    private val reachabilityListener: () -> Unit = { linkChanged() }
    /** When the iPhone's current link came up, or null while it has none; main thread only. */
    private var linkedSince: Long? = null
    private var pulseScheduled = false
    private var nextPulseFromNews = false
    private val reconnectPulse = Runnable {
        pulseScheduled = false
        val fromNews = nextPulseFromNews
        nextPulseFromNews = false
        pulse(fromNews)
    }

    private fun schedulePulse(delayMs: Long, fromNews: Boolean = false) {
        mainHandler.removeCallbacks(reconnectPulse)
        nextPulseFromNews = fromNews
        pulseScheduled = true
        mainHandler.postDelayed(reconnectPulse, delayMs)
    }

    private fun iPhoneLinked() =
        listeningCentrals() > 0 || com.ilkay.redmigateway.service.GatewayService.authenticatedClientCount() > 0

    /** New SMS or missed call while the iPhone has no link: wake it now instead of at the next pulse. */
    private fun wakeForNews(what: String) {
        mainHandler.post {
            if (iPhoneLinked() || !shouldBeRunning || PairingStore.pairedClient() == null) return@post
            if (android.os.SystemClock.elapsedRealtime() < pulseUntil) return@post
            Log.i(TAG, "New $what while the iPhone has no link; waking it")
            schedulePulse(0, fromNews = true)
        }
    }

    private fun linkChanged(quick: Boolean = false) {
        com.ilkay.redmigateway.service.IPhoneReachability.changed()
        mainHandler.post {
            val linked = iPhoneLinked()
            val now = android.os.SystemClock.elapsedRealtime()
            if (linked || !shouldBeRunning || PairingStore.pairedClient() == null) {
                if (reconnectPulses > 0 || pulseUntil != 0L) Log.i(TAG, "iPhone linked again; reconnect pulses stop")
                mainHandler.removeCallbacks(reconnectPulse)
                pulseScheduled = false
                nextPulseFromNews = false
                // The count survives a link: only one that held starts the backoff over (below).
                if (linked) { if (linkedSince == null) linkedSince = now } else reconnectPulses = 0
                pulseUntil = 0L
                updateCallBeacon()
            } else {
                val heldMs = linkedSince?.let { now - it }
                linkedSince = null
                val (count, delay) = ReconnectPulsePolicy.afterLinkEnds(heldMs, reconnectPulses)
                reconnectPulses = count
                val hasActiveCall = CallManager.currentCallState !in setOf("idle", "disconnected") ||
                    CallManager.waitingCallId != null
                if (quick) {
                    // The app turned call-state updates off: it was swiped away. Wake it at once.
                    reconnectPulses = ReconnectPulsePolicy.resetCount()
                    schedulePulse(SWIPED_AWAY_GRACE_MS)
                } else if (!pulseScheduled && ReconnectPulsePolicy.shouldScheduleIdlePulse(reconnectPulses, hasActiveCall)) {
                    // After a link that worked, a short grace: Bluetooth restarts and range blips
                    // reconnect by themselves. After a woken app that iOS suspended again, the backoff.
                    schedulePulse(delay)
                }
            }
            // A Bluetooth-linked iPhone intentionally closes its WebSocket ~25s after leaving the
            // screen (healthy idle state). Only schedule a socket wake when something active needs
            // the control socket (live/waiting call, audio transfer, or undelivered journal delta).
            val hasSocket = com.ilkay.redmigateway.service.GatewayService.authenticatedClientCount() > 0
            if (hasSocket) {
                mainHandler.removeCallbacks(socketNudge)
                socketNudgeScheduled = false
                if (socketHealthySince == null) {
                    socketHealthySince = now
                    mainHandler.removeCallbacks(socketHealthyCheck)
                    mainHandler.postDelayed(socketHealthyCheck, SOCKET_HEALTHY_MS)
                }
            } else {
                mainHandler.removeCallbacks(socketHealthyCheck)
                socketHealthySince = null
                if (listeningCentrals() > 0 && needsSocketWakeNow(now)) {
                    scheduleSocketNudge(SOCKET_NUDGE_FIRST_MS)
                }
            }
            syncIdleAdvertising()
        }
    }

    private fun pulse(fromNews: Boolean = false) {
        if (iPhoneLinked() || !shouldBeRunning || PairingStore.pairedClient() == null) return
        val hasActiveCall = CallManager.currentCallState !in setOf("idle", "disconnected") ||
            CallManager.waitingCallId != null
        if (!fromNews && !ReconnectPulsePolicy.shouldScheduleIdlePulse(reconnectPulses, hasActiveCall)) {
            Log.i(TAG, "iPhone has no link; idle reconnect pulses capped at $reconnectPulses")
            return
        }
        if (!fromNews) reconnectPulses++
        Log.i(
            TAG,
            if (fromNews) "iPhone has no link; news wake pulse"
            else "iPhone has no link; reconnect pulse $reconnectPulses/${ReconnectPulsePolicy.MAX_IDLE_PULSES}"
        )
        pulseUntil = android.os.SystemClock.elapsedRealtime() + PULSE_MS
        updateCallBeacon()
        // Pulses back off and cap at MAX_IDLE_PULSES while idle overnight so the +1 dBm beacon
        // does not wake a sleeping iPhone every 30 minutes all night. Calls, new SMS/missed-call
        // news, and real iPhone link recoveries reset or bypass the cap immediately.
        if (ReconnectPulsePolicy.shouldScheduleIdlePulse(reconnectPulses, hasActiveCall)) {
            schedulePulse(PULSE_MS + ReconnectPulsePolicy.pauseAfterPulse(reconnectPulses))
        } else {
            Log.i(TAG, "Idle reconnect pulses reached cap (${ReconnectPulsePolicy.MAX_IDLE_PULSES}); pausing overnight beacon bursts")
        }
        mainHandler.postDelayed({ updateCallBeacon() }, PULSE_MS + 100)
    }

    private fun scheduleSocketNudge(delayMs: Long) {
        if (socketNudgeScheduled) return
        socketNudgeScheduled = true
        mainHandler.postDelayed(socketNudge, delayMs)
    }

    private fun clearDeliveredJournalPending() {
        if (pendingJournalCallSeq > 0L && pendingJournalCallSeq <= com.ilkay.redmigateway.push.PushNotifier.deliveredCallSeq) {
            pendingJournalCallSeq = 0L
        }
        if (pendingJournalSmsSeq > 0L && pendingJournalSmsSeq <= com.ilkay.redmigateway.push.PushNotifier.deliveredSmsSeq) {
            pendingJournalSmsSeq = 0L
        }
    }

    private fun isAudioOnRedmiNow(): Boolean =
        com.ilkay.redmigateway.audio.CallAudioRelay.owner == com.ilkay.redmigateway.audio.CallAudioRelay.Owner.REDMI

    private fun isIncomingRingingNow(): Boolean =
        CallManager.currentCallState == "ringing" && CallManager.currentDirection == "incoming"

    private fun needsSocketWakeNow(now: Long): Boolean {
        clearDeliveredJournalPending()
        val hasLiveCall = CallManager.currentCallState !in setOf("idle", "disconnected")
        val hasWaitingCall = CallManager.waitingCallId != null
        val transferActive = now < transferWakeUntil
        val journalDelta = CallWakePolicy.hasUndeliveredJournalDelta(
            pendingCallSeq = pendingJournalCallSeq,
            deliveredCallSeq = com.ilkay.redmigateway.push.PushNotifier.deliveredCallSeq,
            pendingSmsSeq = pendingJournalSmsSeq,
            deliveredSmsSeq = com.ilkay.redmigateway.push.PushNotifier.deliveredSmsSeq,
            journalNudgeAttempts = journalNudgeAttempts,
        )
        return CallWakePolicy.needsSocketWake(
            hasLiveCall = hasLiveCall,
            hasWaitingCall = hasWaitingCall,
            transferWakeActive = transferActive,
            hasUndeliveredJournal = journalDelta,
            audioOnRedmi = isAudioOnRedmiNow(),
            isIncomingRinging = isIncomingRingingNow(),
        )
    }

    private fun confirmSocketHealthy() {
        val now = android.os.SystemClock.elapsedRealtime()
        val hasSocket = shouldBeRunning && com.ilkay.redmigateway.service.GatewayService.authenticatedClientCount() > 0
        if (!hasSocket) {
            socketHealthySince = null
            return
        }
        val since = socketHealthySince ?: now.also { socketHealthySince = it }
        if (CallWakePolicy.isSocketHealthy(since, hasSocket = true, nowMs = now, thresholdMs = SOCKET_HEALTHY_MS)) {
            if (socketNudges > 0) Log.i(TAG, "Socket healthy for ${(now - since) / 1000}s; wakes reset")
            socketNudges = 0
            reconnectPulses = ReconnectPulsePolicy.resetCount()
            com.ilkay.redmigateway.push.CallWakePush.noteSocketHealthy()
        } else {
            val remaining = (SOCKET_HEALTHY_MS - (now - since)).coerceAtLeast(1_000L)
            mainHandler.removeCallbacks(socketHealthyCheck)
            mainHandler.postDelayed(socketHealthyCheck, remaining)
        }
    }

    /**
     * Wakes a Bluetooth-linked iPhone whose WebSocket is closed, ONLY when something active needs
     * the control socket (incoming/waiting call, iPhone-owned call, audio transfer, or genuinely
     * undelivered journal delta). When idle or during a Redmi-only call, nothing is sent.
     */
    private fun nudgeMissingSocket() {
        if (!shouldBeRunning || PairingStore.pairedClient() == null) return
        if (listeningCentrals() == 0) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (com.ilkay.redmigateway.service.GatewayService.authenticatedClientCount() > 0) {
            confirmSocketHealthy()
            return
        }
        mainHandler.removeCallbacks(socketHealthyCheck)
        socketHealthySince = null
        clearDeliveredJournalPending()
        val hasLiveCall = CallManager.currentCallState !in setOf("idle", "disconnected")
        val hasWaitingCall = CallManager.waitingCallId != null
        val transferActive = now < transferWakeUntil
        val audioOnRedmi = isAudioOnRedmiNow()
        val isIncomingRinging = isIncomingRingingNow()
        val journalDelta = CallWakePolicy.hasUndeliveredJournalDelta(
            pendingCallSeq = pendingJournalCallSeq,
            deliveredCallSeq = com.ilkay.redmigateway.push.PushNotifier.deliveredCallSeq,
            pendingSmsSeq = pendingJournalSmsSeq,
            deliveredSmsSeq = com.ilkay.redmigateway.push.PushNotifier.deliveredSmsSeq,
            journalNudgeAttempts = journalNudgeAttempts,
        )
        if (!CallWakePolicy.needsSocketWake(
                hasLiveCall = hasLiveCall,
                hasWaitingCall = hasWaitingCall,
                transferWakeActive = transferActive,
                hasUndeliveredJournal = journalDelta,
                audioOnRedmi = audioOnRedmi,
                isIncomingRinging = isIncomingRinging,
            )
        ) {
            return
        }
        val characteristic = charState
        if (characteristic == null) {
            Log.i(TAG, "Socket missing but the state characteristic is not ready; not nudging")
            return
        }
        val liveCallNeedsWake = hasLiveCall && (isIncomingRinging || !audioOnRedmi)
        if (!liveCallNeedsWake && !hasWaitingCall && !transferActive && journalDelta) {
            journalNudgeAttempts++
        }
        socketNudges++
        val bypassBackoff = com.ilkay.redmigateway.push.shouldBypassSocketWakeBackoff(
            transferActive = transferActive,
            hasLiveCall = hasLiveCall,
            hasWaitingCall = hasWaitingCall,
            audioOnRedmi = audioOnRedmi,
            isIncomingRinging = isIncomingRinging,
        )
        // Never silent: this line is how anyone can tell the nudge is happening at all.
        Log.i(TAG, "iPhone holds a Bluetooth link but no socket; urgent wake nudge $socketNudges (transfer=$transferActive live=$hasLiveCall waiting=$hasWaitingCall onRedmi=$audioOnRedmi ringing=$isIncomingRinging)")
        notifyCharacteristicToSubscribers(characteristic, buildStateBytes())
        com.ilkay.redmigateway.push.CallWakePush.wakeMissingSocket(urgent = true, bypassBackoff = bypassBackoff)
        // Back off as the count grows while the urgent reason remains active.
        val pause = when {
            socketNudges < 4 -> 15_000L
            socketNudges < 10 -> 60_000L
            else -> 5 * 60_000L
        }
        if (needsSocketWakeNow(now)) {
            scheduleSocketNudge(pause)
        }
    }

    private fun startCallBeacon(profile: CallWakePolicy.BeaconProfile) {
        if (!hasAdvertisePermission()) return
        if (beaconCallback != null) return
        // One legacy advertising set: the wake beacon needs the advertiser itself.
        stopAdvertising()
        val key = PairingStore.pairedClient()?.key ?: return
        val advertiser = bluetoothAdapter?.bluetoothLeAdvertiser ?: return
        val uuid = BridgeCrypto.derive(key, "beacon").copyOf(16)
        // iBeacon layout after Apple's company id: type 0x02, length 0x15, UUID, major, minor, power.
        val payload = java.nio.ByteBuffer.allocate(23)
            .put(0x02.toByte()).put(0x15.toByte()).put(uuid)
            .putShort(nextBeaconMajor().toShort()).putShort(1).put((-59).toByte()).array()
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addManufacturerData(0x004C, payload)
            .build()
        val highUrgency = profile == CallWakePolicy.BeaconProfile.HIGH_URGENCY
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(
                if (highUrgency) AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY
                else AdvertiseSettings.ADVERTISE_MODE_LOW_POWER
            )
            .setTxPowerLevel(
                if (highUrgency) AdvertiseSettings.ADVERTISE_TX_POWER_HIGH
                else AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM
            )
            .setConnectable(false)
            .setTimeout(0)
            .build()
        val callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                // The wake latency is measured from here to the iPhone's first authenticated packet.
                if (beaconStartedAt == 0L) beaconStartedAt = android.os.SystemClock.elapsedRealtime()
                val modeLabel = if (highUrgency) "low latency, high power" else "low power, medium power"
                Log.i(TAG, "Call wake beacon on (major $beaconMajor, $modeLabel)")
            }

            override fun onStartFailure(errorCode: Int) {
                Log.w(TAG, "Call wake beacon failed: $errorCode")
                if (beaconCallback === this) {
                    beaconCallback = null
                    activeBeaconProfile = CallWakePolicy.BeaconProfile.OFF
                }
            }
        }
        beaconCallback = callback
        activeBeaconProfile = profile
        try {
            advertiser.startAdvertising(settings, data, callback)
            mainHandler.removeCallbacks(beaconCheck)
            mainHandler.postDelayed(beaconCheck, CallWakePolicy.beaconCheckIntervalMs(profile))
        } catch (e: Exception) {
            beaconCallback = null
            activeBeaconProfile = CallWakePolicy.BeaconProfile.OFF
            Log.w(TAG, "Call wake beacon failed: ${e.javaClass.simpleName}")
        }
    }

    private fun nextBeaconMajor(): Int {
        beaconMajor = beaconMajor % BEACON_MAJORS + 1
        return beaconMajor
    }

    private fun stopCallBeacon(resumeIdle: Boolean = true) {
        val callback = beaconCallback ?: return
        beaconCallback = null
        activeBeaconProfile = CallWakePolicy.BeaconProfile.OFF
        mainHandler.removeCallbacks(beaconCheck)
        runCatching { if (hasAdvertisePermission()) bluetoothAdapter?.bluetoothLeAdvertiser?.stopAdvertising(callback) }
        Log.i(TAG, "Call wake beacon off")
        // The beacon held the advertiser; hand it back if the iPhone still has to find this Redmi.
        if (resumeIdle) mainHandler.post { syncIdleAdvertising() }
    }

    private fun stopAdvertising() {
        if (isAdvertising || advertiseStarting) {
            try {
                advertiser?.stopAdvertising(advertiseCallback)
            } catch (e: Exception) {
                Log.w(TAG, "Error stopping BLE advertising: ${e.message}")
            }
            isAdvertising = false
            advertiseStarting = false
        }
    }

    private fun bleKey(): ByteArray? = PairingStore.pairedClient()?.key?.let { BridgeCrypto.derive(it, "ble") }

    /** Answers are sealed the same way as the request, so only the paired iPhone can read them. */
    private fun controlReply(key: ByteArray?, action: String, callId: String, seq: Long, success: Boolean, error: String? = null): ByteArray {
        val json = JSONObject().put("ack", action).put("callId", callId).put("seq", seq).put("success", success)
        if (error != null) json.put("error", error)
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        return if (key == null) bytes else byteArrayOf(SEALED_VERSION) + BridgeCrypto.seal(key, bytes, BLE_CONTROL_AAD)
    }

    private fun handleCallControlWrite(device: BluetoothDevice, value: ByteArray): ByteArray {
        val key = bleKey()
        val json: JSONObject
        if (key != null) {
            // Keyed pairing exists: only sealed, fresh, increasing commands are accepted.
            if (value.isEmpty() || value[0] != SEALED_VERSION) {
                Log.w(TAG, "Rejected an unsealed BLE command")
                return controlReply(null, "unknown", "", 0, false, "unauthorized")
            }
            val plain = BridgeCrypto.open(key, value.copyOfRange(1, value.size), BLE_CONTROL_AAD)
                ?: return controlReply(null, "unknown", "", 0, false, "unauthorized").also {
                    Log.w(TAG, "Rejected a BLE command that failed authentication")
                }
            json = try { JSONObject(String(plain, Charsets.UTF_8)) } catch (_: Exception) {
                return controlReply(key, "unknown", "", 0, false, "malformed")
            }
            val seq = json.optLong("q", 0)
            val sentAt = json.optLong("t", 0)
            if (seq <= lastControlSeq || kotlin.math.abs(System.currentTimeMillis() - sentAt) > MAX_CONTROL_AGE_MS) {
                return controlReply(key, json.optString("a"), json.optString("id"), seq, false, "stale")
            }
            lastControlSeq = seq
        } else {
            // No keyed pairing: nothing to check a command against. Protocol 1 accepted plain JSON
            // here, which let any Bluetooth device in range answer, reject or end a call during a
            // fresh install or after "eşleşmeyi kaldır". Every iPhone build since 1.0 (33) pairs
            // over the network socket first, so this path has no legitimate user left.
            Log.w(TAG, "Rejected a BLE command: no keyed pairing")
            return controlReply(null, "unknown", "", 0, false, "unauthorized")
        }
        val action = (json.optString("a").ifBlank { json.optString("action") }).lowercase()
        val callId = json.optString("id").ifBlank { json.optString("callId") }
        val seq = json.optLong("q", json.optLong("seq", 0))
        val executed = when (action) {
            "answer" -> CallManager.answer(callId.ifEmpty { null }, json.optBoolean("h", false))
            "reject" -> CallManager.reject(callId.ifEmpty { null })
            "hangup" -> CallManager.hangup(callId.ifEmpty { null })
            "ringing_ack" -> {
                IncomingCallPresenter.onIPhonePresented(callId)
                true
            }
            // The iPhone reports how many bytes one notification may carry
            // (maximumWriteValueLength without response). An older Redmi answers executed=false,
            // which the iPhone ignores, so the feature stays backward compatible.
            "mtu" -> {
                val room = json.optInt("v", 0)
                if (room in BleChunking.MIN_ROOM..BleChunking.MAX_ROOM) {
                    reportedNotificationRoom = room
                    Log.i(TAG, "iPhone accepts $room bytes per notification; longer frames are chunked")
                    true
                } else {
                    false
                }
            }
            else -> false
        }
        Log.i(TAG, "BLE command $action executed=$executed")
        return controlReply(key, action, callId, seq, executed)
    }

    private fun buildDeviceInfoJson(): String {
        val ip = activeIp ?: NetworkUtils.getLocalIPv4Address() ?: ""
        return JSONObject().apply {
            put("id", RedmiGatewayApp.getOpaqueDeviceId())
            put("ip", ip)
            // Wi-Fi and hotspot can be up together; the iPhone tries every address.
            put("ips", org.json.JSONArray(NetworkUtils.localAddresses()))
            put("port", activePort)
            put("v", 2)
            put("ble", if (PairingStore.pairedClient() != null) 2 else 1)
        }.toString()
    }

    /**
     * Current call state for the iPhone. Sealed (version byte 2, nonce, ciphertext, tag) once a
     * keyed pairing exists; compact keys keep it within a typical iOS notification MTU.
     */
    private fun buildStateBytes(): ByteArray {
        val key = bleKey()
        val isConf = CallManager.isConference
        val state = JSONObject()
            .put("s", CallManager.currentCallState)
            .put("id", CallManager.currentCallId ?: "")
            .put("d", CallManager.currentDirection.take(1))
            .put("q", stateSeq.incrementAndGet())
            .put("t", System.currentTimeMillis())
            .put("k", runCatching { com.ilkay.redmigateway.journal.CallJournal.get(context).latestSeq() }.getOrDefault(0L))
            .put("m", runCatching { com.ilkay.redmigateway.journal.SmsJournal.get(context).latestSeq() }.getOrDefault(0L))
            .put("conf", isConf)
        CallManager.currentPhoneNumber?.takeIf { it.isNotBlank() }?.let { state.put("n", it) }
        CallManager.waitingCallId?.let { state.put("wid", it) }
        CallManager.waitingNumber?.takeIf { it.isNotBlank() }?.let { state.put("wn", it) }
        if (key != null) {
            return byteArrayOf(SEALED_VERSION) + BridgeCrypto.seal(key, state.toString().toByteArray(Charsets.UTF_8), BLE_STATE_AAD)
        }
        // Unpaired: the protocol 1 layout sent the caller's number in clear text to anything in
        // range. Nothing reads it any more (see handleCallControlWrite), so nothing is sent.
        return ByteArray(0)
    }

    private fun notifyCharacteristicToSubscribers(
        characteristic: BluetoothGattCharacteristic,
        bytes: ByteArray
    ) {
        if (!hasConnectPermission()) return
        // Call state goes to every connected device. A link can outlive a restart of this app
        // (the Bluetooth stack keeps it); the iPhone then still listens on the same handle,
        // while this new server instance has no record of its subscription.
        val toAll = characteristic.uuid == BleConstants.CHAR_STATE_UUID || characteristic.uuid == BleConstants.CHAR_DEVICE_INFO_UUID
        var delivered = 0
        for (device in connectedDevices) {
            val subs = subscribedDevices[device]
            if (toAll || subs?.contains(characteristic.uuid) == true) {
                val room = notificationRoom(device)
                if (bytes.size <= room) {
                    // Fits whole, and without a header, so an iPhone that never heard of chunking
                    // still reads it as it always did.
                    if (notifyValue(device, characteristic, bytes)) delivered++
                    continue
                }
                val chunks = BleChunking.split(bytes, room)
                if (chunks == null) {
                    // An ATT notification never carries more than MTU-3 bytes, and the MTU stays at
                    // its 23 byte default until the iPhone reports a larger one. A frame that
                    // cannot be sent is counted and reported once per device and size.
                    skippedNotifications++
                    if (mtuWarned.put(device.address, bytes.size) != bytes.size) {
                        Log.w(TAG, "Skipped a ${bytes.size} byte notification: MTU ${room + ATT_HEADER_BYTES} allows $room")
                    }
                    continue
                }
                var allSent = true
                for (chunk in chunks) {
                    if (!notifyValue(device, characteristic, chunk)) {
                        allSent = false
                        break
                    }
                }
                if (allSent) {
                    delivered++
                    chunkedNotifications++
                } else {
                    skippedNotifications++
                }
            }
        }
        // Only a real delivery counts: this line used to be printed before the size check, so a
        // skipped call-state frame looked like a delivered one in the log.
        if (characteristic.uuid == BleConstants.CHAR_STATE_UUID) {
            Log.i(TAG, "BLE call state delivered to $delivered of ${connectedDevices.size} device(s), ${bytes.size} bytes")
        }
    }

    /** How many bytes one notification may carry: what the iPhone reported, else MTU minus header. */
    private fun notificationRoom(device: BluetoothDevice): Int {
        val reported = reportedNotificationRoom
        if (reported > 0) return reported
        return (mtuByDevice[device.address] ?: ATT_DEFAULT_MTU) - ATT_HEADER_BYTES
    }

    private fun notifyValue(
        device: BluetoothDevice,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray
    ): Boolean {
        if (!hasConnectPermission()) return false
        return synchronized(notifyLock) {
            characteristic.value = value
            try {
                gattServer?.notifyCharacteristicChanged(device, characteristic, false) == true
            } catch (e: Exception) {
                Log.w(TAG, "Failed to notify characteristic to ${device.address}: ${e.message}")
                false
            }
        }
    }

    // CallManager.CallListener implementation
    override fun onCallStateChanged(callId: String, state: String, number: String?) {
        charState?.let { notifyCharacteristicToSubscribers(it, buildStateBytes()) }
        mainHandler.post {
            val isLive = state !in setOf("idle", "disconnected")
            if (isLive) {
                reconnectPulses = ReconnectPulsePolicy.resetCount()
            } else if (!iPhoneLinked() && !pulseScheduled && shouldBeRunning && PairingStore.pairedClient() != null) {
                if (ReconnectPulsePolicy.shouldScheduleIdlePulse(reconnectPulses)) {
                    schedulePulse(ReconnectPulsePolicy.GRACE_MS)
                }
            }
            updateCallBeacon()
            if (isLive &&
                com.ilkay.redmigateway.service.GatewayService.authenticatedClientCount() == 0 &&
                listeningCentrals() > 0 &&
                needsSocketWakeNow(android.os.SystemClock.elapsedRealtime())) {
                scheduleSocketNudge(SOCKET_NUDGE_FIRST_MS)
            }
        }
        // The beacon is the fast path, a silent push is the guaranteed one: iOS alone decides when
        // it scans for a region, and a measured call took most of a minute to notice it.
        com.ilkay.redmigateway.push.CallWakePush.onCallState(
            callId, state, CallManager.currentDirection)
    }

    // CallManager.WaitingListener implementation
    override fun onWaitingCallChanged(callId: String?, number: String?) {
        charState?.let { notifyCharacteristicToSubscribers(it, buildStateBytes()) }
        mainHandler.post {
            if (callId != null) {
                reconnectPulses = ReconnectPulsePolicy.resetCount()
            }
            updateCallBeacon()
            if (callId != null &&
                com.ilkay.redmigateway.service.GatewayService.authenticatedClientCount() == 0 &&
                listeningCentrals() > 0) {
                scheduleSocketNudge(SOCKET_NUDGE_FIRST_MS)
            }
        }
    }

    override fun onLogMessage(message: String) {}

    private fun hasConnectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun hasAdvertisePermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_ADVERTISE
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }
}


