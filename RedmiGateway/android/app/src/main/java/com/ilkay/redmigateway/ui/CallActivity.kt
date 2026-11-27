package com.ilkay.redmigateway.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.ContactsContract
import android.telecom.Call
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.ilkay.redmigateway.R
import com.ilkay.redmigateway.audio.CallAudioRelay
import com.ilkay.redmigateway.databinding.ActivityCallBinding
import com.ilkay.redmigateway.server.ContactResolver
import com.ilkay.redmigateway.server.GatewayWebSocketServer
import com.ilkay.redmigateway.telecom.CallManager
import com.ilkay.redmigateway.telecom.CallUiState
import com.ilkay.redmigateway.telecom.GatewayInCallService
import com.ilkay.redmigateway.telecom.IncomingCallPresenter
import com.ilkay.redmigateway.telecom.RedmiRinger

/**
 * Hardware-grade in-call experience matching Google Phone and Samsung One UI standards.
 * Features a calm solid dark surface, 3x2 64dp circular controls with inverted high-contrast
 * active states, hero caller typography with colored initial fallback, DTMF keypad,
 * and proximity screen management.
 */
class CallActivity : AppCompatActivity(), CallManager.CallListener, CallAudioRelay.Listener, SensorEventListener, ContactResolver.Listener {
    private companion object {
        /** Grace period before re-reading the audio route after a failed confirmation. */
        const val SPEAKER_RECHECK_MS = 1000L
        /** Finite chunk per proximity wake lock acquire so it can never leak indefinitely. */
        const val PROXIMITY_LOCK_CHUNK_MS = 10 * 60 * 1000L
        /** Renew before the 10 min chunk expires on long handset calls. */
        const val PROXIMITY_LOCK_RENEW_MS = 8 * 60 * 1000L
    }

    private lateinit var binding: ActivityCallBinding

    private var sensorManager: SensorManager? = null
    private var proximitySensor: Sensor? = null
    private var proximityWakeLock: PowerManager.WakeLock? = null
    private var isProximityNear = false
    private var isMuted = false
    private var hasContactPhoto = false
    private var currentTrackedCallId: String? = null
    private var lastResolvedNumber: String? = null
    private var lastHeldNumber: String? = null
    private var activeSinceMillis = 0L
    private val durationHandler = Handler(Looper.getMainLooper())
    private val proximityRenew = Runnable { updateProximityLock() }
    private val durationTicker = object : Runnable {
        override fun run() {
            if (CallManager.currentCallState == "active" && activeSinceMillis > 0L) {
                val seconds = (System.currentTimeMillis() - activeSinceMillis).coerceAtLeast(0L) / 1000L
                binding.callDuration.text = "%02d:%02d".format(seconds / 60, seconds % 60)
                durationHandler.postDelayed(this, 1000L)
            }
        }
    }

    /** Route state before the last speaker tap, so a late switch can be told from a real failure. */
    private var speakerWasOn = false

    /** The iPhone link came or went; the transfer keys must follow it while the call is up. */
    private val reachabilityListener: () -> Unit = { updateAudioCard(CallAudioRelay.owner) }

    private val speakerRecheck = Runnable {
        if (!isFinishing && !isDestroyed) {
            val nowSpeaker = GatewayInCallService.isSpeakerOn()
            updateSpeakerLabel()
            binding.help.text = when {
                nowSpeaker != speakerWasOn && nowSpeaker -> "Hoparlör açık."
                nowSpeaker != speakerWasOn -> "Ses ahizede."
                else -> "Hoparlöre geçilemedi."
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // setShowWhenLocked and setTurnScreenOn are API 27; this app declares minSdk 26, so on
        // Android 8.0 they are a NoSuchMethodError and the incoming call screen would crash at
        // the moment it is needed most. The window flags do the same job on 26 and still work
        // afterwards, so they are set either way.
        window.addFlags(
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
        )
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        applyKeepScreenOn(CallAudioRelay.owner)

        // Edge-to-edge dark immersive system UI
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        val insetsController = WindowCompat.getInsetsController(window, window.decorView)
        insetsController.isAppearanceLightStatusBars = false
        insetsController.isAppearanceLightNavigationBars = false

        binding = ActivityCallBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val statusBars = insets.getInsets(WindowInsetsCompat.Type.statusBars())
            val navBars = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            binding.topBarContainer.setPadding(0, statusBars.top, 0, 0)
            binding.bottomContainer.setPadding(0, 0, 0, navBars.bottom)
            insets
        }

        initProximitySensor()
        setupActionButtons()
        setupActiveControls()
        setupDtmfKeypad()
        setupAudioTransfer()
        // Tactile press scale on primary circular controls only (never on DTMF keys).
        UiMotion.attachPressScale(
            binding.mute,
            binding.keypadToggle,
            binding.speaker,
            binding.holdButton,
            binding.gridTransferButton,
            binding.moreButton,
            binding.answer,
            binding.reject,
            binding.hangup,
        )
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (binding.dtmfContainer.visibility == View.VISIBLE) {
                    setKeypadVisible(false)
                } else {
                    minimizeCallScreen()
                }
            }
        })
    }

    private fun minimizeCallScreen() {
        CallUiState.markMinimized(CallManager.currentCallId)
        finish()
    }

    override fun onStart() {
        super.onStart()
        CallManager.addListener(this)
        CallAudioRelay.addListener(this)
        ContactResolver.addListener(this)
        com.ilkay.redmigateway.service.IPhoneReachability.addListener(reachabilityListener)
        CallManager.addWaitingListener(waitingListener)
        IncomingCallPresenter.onChanged = {
            runOnUiThread { onCallStateChanged(CallManager.currentCallId ?: "none", CallManager.currentCallState, CallManager.currentPhoneNumber) }
        }
        updateSpeakerLabel()
        syncMuteFromSystem(callChanged = false)
        updateMuteState()
        updateAudioCard(CallAudioRelay.owner)
        proximitySensor?.let { sensor ->
            sensorManager?.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL)
        }
    }

    override fun onResume() {
        super.onResume()
        updateSpeakerLabel()
        syncMuteFromSystem(callChanged = false)
        updateMuteState()
        applyKeepScreenOn(CallAudioRelay.owner)
        onCallStateChanged(CallManager.currentCallId ?: "none", CallManager.currentCallState, CallManager.currentPhoneNumber)
    }

    override fun onStop() {
        CallManager.removeListener(this)
        CallAudioRelay.removeListener(this)
        ContactResolver.removeListener(this)
        com.ilkay.redmigateway.service.IPhoneReachability.removeListener(reachabilityListener)
        IncomingCallPresenter.onChanged = null
        CallManager.removeWaitingListener(waitingListener)
        sensorManager?.unregisterListener(this)
        isProximityNear = false
        releaseProximityLock()
        durationHandler.removeCallbacks(durationTicker)
        durationHandler.removeCallbacks(speakerRecheck)
        super.onStop()
    }

    override fun onDestroy() {
        durationHandler.removeCallbacks(proximityRenew)
        super.onDestroy()
    }

    private fun initProximitySensor() {
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        proximitySensor = sensorManager?.getDefaultSensor(Sensor.TYPE_PROXIMITY)
        val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (powerManager?.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK) == true) {
            proximityWakeLock = powerManager.newWakeLock(
                PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK,
                "RedmiGateway:CallProximity"
            ).apply {
                // Non-ref-counted so renewing the finite 10 min chunk on long calls stays idempotent
                // and a single release() always releases it cleanly.
                setReferenceCounted(false)
            }
        }
    }

    private fun applyKeepScreenOn(owner: CallAudioRelay.Owner) {
        if (shouldKeepScreenOn(owner)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun syncMuteFromSystem(callChanged: Boolean) {
        val systemMuted = (getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.isMicrophoneMute == true
        isMuted = resolveMuteState(
            owner = CallAudioRelay.owner,
            systemMicMuted = systemMuted,
            callChanged = callChanged,
        )
        if (callChanged && systemMuted && CallAudioRelay.owner == CallAudioRelay.Owner.REDMI) {
            GatewayInCallService.setGatewayMuted(false)
        }
    }

    private fun updateProximityLock() {
        val hold = !isFinishing && !isDestroyed && shouldHoldProximityLock(
            isNear = isProximityNear,
            isSpeakerOn = GatewayInCallService.isSpeakerOn(),
            callState = CallManager.currentCallState,
        )
        if (hold) {
            proximityWakeLock?.acquire(PROXIMITY_LOCK_CHUNK_MS)
            durationHandler.removeCallbacks(proximityRenew)
            durationHandler.postDelayed(proximityRenew, PROXIMITY_LOCK_RENEW_MS)
        } else {
            releaseProximityLock()
        }
    }

    private fun releaseProximityLock() {
        durationHandler.removeCallbacks(proximityRenew)
        if (proximityWakeLock?.isHeld == true) {
            proximityWakeLock?.release()
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if ((keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) &&
            CallManager.currentCallState == "ringing") {
            RedmiRinger.silence()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event?.sensor?.type == Sensor.TYPE_PROXIMITY) {
            val distance = event.values[0]
            val maxRange = proximitySensor?.maximumRange ?: 5f
            isProximityNear = distance < maxRange && distance < 5f
            updateProximityLock()
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun setupActionButtons() {
        binding.answer.setOnClickListener {
            CallManager.answer(CallManager.currentCallId)
        }
        binding.reject.setOnClickListener {
            CallManager.reject(CallManager.currentCallId)
        }
    }

    private fun setupActiveControls() {
        binding.mute.setOnClickListener {
            isMuted = !isMuted
            GatewayInCallService.setGatewayMuted(isMuted)
            updateMuteState()
        }

        binding.speaker.setOnClickListener {
            speakerWasOn = GatewayInCallService.isSpeakerOn()
            GatewayInCallService.toggleSpeaker { success ->
                runOnUiThread {
                    if (success) {
                        updateSpeakerLabel()
                        if (GatewayInCallService.isSpeakerOn()) {
                            releaseProximityLock()
                        } else {
                            updateProximityLock()
                        }
                    } else {
                        // Telecom can switch the endpoint after the confirmation window closes.
                        // Leaving the old label behind invites a second tap that reverses a route
                        // which had in fact changed, so re-read the real route once.
                        binding.help.text = "Hoparlöre geçilemedi"
                        durationHandler.removeCallbacks(speakerRecheck)
                        durationHandler.postDelayed(speakerRecheck, SPEAKER_RECHECK_MS)
                    }
                }
            }
        }

        binding.keypadToggle.setOnClickListener {
            val visible = binding.dtmfContainer.visibility == View.VISIBLE
            setKeypadVisible(!visible)
        }

        binding.dtmfHide.setOnClickListener {
            setKeypadVisible(false)
        }

        binding.holdButton.setOnClickListener {
            val call = CallManager.activeCall
            if (call != null) {
                val callState = runCatching { call.details?.state }.getOrNull() ?: @Suppress("DEPRECATION") call.state
                if (callState == Call.STATE_HOLDING) {
                    runCatching { call.unhold() }
                } else {
                    runCatching { call.hold() }
                }
            }
        }

        binding.gridTransferButton.setOnClickListener {
            when (CallAudioRelay.owner) {
                CallAudioRelay.Owner.IPHONE, CallAudioRelay.Owner.PREPARING_IPHONE ->
                    CallAudioRelay.transferAudioToRedmi()
                CallAudioRelay.Owner.REDMI -> requestIPhoneAudio()
            }
        }

        binding.moreButton.setOnClickListener {
            minimizeCallScreen()
        }

        binding.hangup.setOnClickListener {
            if (!CallManager.hangup(CallManager.currentCallId)) {
                binding.state.text = "Sonlandırılamadı"
            }
        }
    }

    private fun applyActionButtonStyle(
        button: MaterialButton,
        label: TextView,
        active: Boolean,
        activeLabelColorRes: Int = R.color.call_text_primary,
        inactiveIconTintRes: Int = R.color.call_text_primary,
        inactiveLabelColorRes: Int = R.color.call_text_secondary,
    ) {
        if (active) {
            button.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.call_btn_active_bg))
            button.strokeWidth = 0
            button.iconTint = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.call_btn_active_fg))
            button.rippleColor = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.call_ripple_on_light))
            label.setTextColor(ContextCompat.getColor(this, activeLabelColorRes))
        } else {
            button.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.call_btn_bg))
            button.strokeColor = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.call_card_stroke))
            button.strokeWidth = (1f * resources.displayMetrics.density).toInt().coerceAtLeast(1)
            button.iconTint = ColorStateList.valueOf(ContextCompat.getColor(this, inactiveIconTintRes))
            button.rippleColor = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.call_ripple_on_dark))
            label.setTextColor(ContextCompat.getColor(this, inactiveLabelColorRes))
        }
    }

    private fun updateMuteState() {
        binding.muteLabel.text = if (isMuted) "Sesi Aç" else "Sessiz"
        // The label carries the state; mirror it so TalkBack announces the button once, correctly.
        binding.mute.contentDescription = binding.muteLabel.text
        binding.mute.setIconResource(if (isMuted) R.drawable.ic_mic_off else R.drawable.ic_mic)
        applyActionButtonStyle(
            button = binding.mute,
            label = binding.muteLabel,
            active = isMuted,
            activeLabelColorRes = R.color.call_wait_accent,
        )
    }

    private fun updateSpeakerLabel() {
        val isSpeaker = GatewayInCallService.isSpeakerOn()
        binding.speakerLabel.text = if (isSpeaker) "Ahize" else "Hoparlör"
        binding.speaker.contentDescription = binding.speakerLabel.text
        applyActionButtonStyle(
            button = binding.speaker,
            label = binding.speakerLabel,
            active = isSpeaker,
            activeLabelColorRes = R.color.call_route_accent,
        )
    }

    private fun setKeypadVisible(visible: Boolean) {
        binding.dtmfContainer.visibility = if (visible) View.VISIBLE else View.GONE
        binding.controlsGrid.visibility = if (visible) View.GONE else View.VISIBLE
        binding.keypadLabel.text = if (visible) "Gizle" else "Tuşlar"
        binding.keypadToggle.contentDescription = if (visible) "Tuş takımını kapat" else "Tuş takımını aç"
        applyActionButtonStyle(
            button = binding.keypadToggle,
            label = binding.keypadLabel,
            active = visible,
            activeLabelColorRes = R.color.call_route_accent,
        )
    }

    private fun setupDtmfKeypad() {
        val dtmfMap = mapOf(
            binding.dtmf1 to '1', binding.dtmf2 to '2', binding.dtmf3 to '3',
            binding.dtmf4 to '4', binding.dtmf5 to '5', binding.dtmf6 to '6',
            binding.dtmf7 to '7', binding.dtmf8 to '8', binding.dtmf9 to '9',
            binding.dtmfStar to '*', binding.dtmf0 to '0', binding.dtmfHash to '#'
        )
        for ((btn, digit) in dtmfMap) {
            btn.setOnClickListener {
                CallManager.playDtmf(digit)
            }
        }
    }

    private val waitingListener = object : CallManager.WaitingListener {
        override fun onWaitingCallChanged(callId: String?, number: String?) {
            runOnUiThread { showWaiting(callId, number) }
        }
    }

    /** A second call is ringing during this one: hold & accept, decline, or end this call and answer. */
    private fun showWaiting(callId: String?, number: String?) {
        if (callId == null) {
            binding.waitingCard.visibility = View.GONE
            updateAvatarSize()
            return
        }
        val cached = ContactResolver.getCached(number)
        binding.waitingTitle.text = "Bekleyen arama: ${cached ?: number?.takeIf { it.isNotBlank() } ?: "Gizli numara"}"
        binding.waitingCard.visibility = View.VISIBLE
        updateAvatarSize()

        val canHold = CallManager.canHoldCurrentCall()
        binding.waitingHoldAndAnswer.isEnabled = canHold
        binding.waitingHoldAndAnswer.alpha = if (canHold) 1f else 0.45f
        binding.waitingHoldAndAnswer.setOnClickListener {
            if (!CallManager.answer(callId, holdCurrent = true)) {
                Toast.makeText(this, "Mevcut arama bekletilemiyor", Toast.LENGTH_SHORT).show()
            }
        }
        binding.waitingReject.setOnClickListener { CallManager.rejectWaiting() }
        binding.waitingAnswer.setOnClickListener { CallManager.answer(callId, holdCurrent = false) }

        if (cached == null && !number.isNullOrBlank()) {
            GatewayWebSocketServer.requestContactResolution(number)
            if (checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) {
                Thread {
                    val name = runCatching {
                        val lookup = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
                        contentResolver.query(lookup, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { c ->
                            if (c.moveToFirst()) c.getString(0) else null
                        }
                    }.getOrNull()
                    if (!name.isNullOrBlank()) {
                        runOnUiThread {
                            if (CallManager.waitingCallId == callId) {
                                binding.waitingTitle.text = "Bekleyen arama: $name"
                            }
                        }
                    }
                }.start()
            }
        }
    }

    /** Shows the held/secondary call banner with Swap, Merge, and Hangup controls. */
    private fun updateHeldCallCard() {
        val secondary = CallManager.secondaryCallInfo()
        if (secondary == null) {
            binding.heldCallCard.visibility = View.GONE
            lastHeldNumber = null
            updateAvatarSize()
            return
        }
        binding.heldCallCard.visibility = View.VISIBLE
        updateAvatarSize()

        val secNumber = secondary.number
        val cached = ContactResolver.getCached(secNumber)
        val display = cached ?: secNumber?.takeIf { it.isNotBlank() } ?: "Gizli numara"
        val prefix = if (secondary.state == "holding") "Beklemede" else "Diğer arama"
        binding.heldCallTitle.text = "$prefix: $display"

        if (cached == null && !secNumber.isNullOrBlank() && secNumber != lastHeldNumber) {
            lastHeldNumber = secNumber
            GatewayWebSocketServer.requestContactResolution(secNumber)
            if (checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) {
                val targetId = secondary.callId
                Thread {
                    val name = runCatching {
                        val lookup = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(secNumber))
                        contentResolver.query(lookup, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { c ->
                            if (c.moveToFirst()) c.getString(0) else null
                        }
                    }.getOrNull()
                    if (!name.isNullOrBlank()) {
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            val currentSec = CallManager.secondaryCallInfo()
                            if (currentSec?.callId == targetId) {
                                val curPrefix = if (currentSec.state == "holding") "Beklemede" else "Diğer arama"
                                binding.heldCallTitle.text = "$curPrefix: $name"
                            }
                        }
                    }
                }.start()
            }
        }

        val merging = CallManager.isMerging
        val primaryState = CallManager.currentCallState
        val hasActiveAndHolding = (primaryState == "active" && secondary.state == "holding") ||
            (primaryState == "holding" && secondary.state == "active")
        val canMerge = CallManager.canMerge()

        binding.heldCallMergingText.visibility = if (merging) View.VISIBLE else View.GONE

        val canSwap = hasActiveAndHolding && !merging
        binding.swapCallsButton.isEnabled = canSwap
        binding.swapCallsButton.alpha = if (canSwap) 1f else 0.45f

        binding.mergeCallsButton.visibility = if (canMerge || merging) View.VISIBLE else View.GONE
        val mergeEnabled = hasActiveAndHolding && canMerge && !merging
        binding.mergeCallsButton.isEnabled = mergeEnabled
        binding.mergeCallsButton.alpha = if (mergeEnabled) 1f else 0.45f

        binding.heldCallHangup.isEnabled = !merging
        binding.heldCallHangup.alpha = if (!merging) 1f else 0.45f

        binding.swapCallsButton.setOnClickListener { CallManager.swap() }
        binding.mergeCallsButton.setOnClickListener { CallManager.merge() }
        binding.heldCallHangup.setOnClickListener { CallManager.hangup(secondary.callId) }
    }

    /** Shrinks the hero avatar from 112dp to 76dp while a waiting or held card is visible so nothing clips. */
    private fun updateAvatarSize() {
        val compact = binding.waitingCard.visibility == View.VISIBLE || binding.heldCallCard.visibility == View.VISIBLE
        val dp = if (compact) 76 else 112
        val px = (dp * resources.displayMetrics.density).toInt()
        val lp = binding.avatarContainer.layoutParams
        if (lp.width != px || lp.height != px) {
            lp.width = px
            lp.height = px
            binding.avatarContainer.layoutParams = lp
            binding.avatarContainer.radius = px / 2f
        }
        binding.contactInitial.textSize = if (compact) 30f else 42f
    }

    private fun setupAudioTransfer() {
        binding.audioTransferButton.setOnClickListener {
            when (CallAudioRelay.owner) {
                CallAudioRelay.Owner.IPHONE, CallAudioRelay.Owner.PREPARING_IPHONE ->
                    CallAudioRelay.transferAudioToRedmi()
                CallAudioRelay.Owner.REDMI -> requestIPhoneAudio()
            }
        }
    }

    /** True only when there is an authenticated iPhone socket, i.e. a link that can carry audio. */
    private fun iPhoneAudioLinkUp(): Boolean = com.ilkay.redmigateway.service.GatewayService.hasAuthenticatedClient()

    /**
     * Hands the call audio to the iPhone. With no authenticated link there is nothing to hand it
     * to, so say so instead of going silent: the user pressed this once and nothing happened.
     */
    private fun requestIPhoneAudio() {
        if (!iPhoneAudioLinkUp()) {
            Toast.makeText(this, "iPhone bağlantısı yok", Toast.LENGTH_SHORT).show()
            binding.audioStatusDetail.text = "iPhone bağlı değil; önce iPhone uygulaması bağlanmalı."
            return
        }
        CallAudioRelay.requestIPhoneAudio()
        binding.audioStatusDetail.text = "iPhone'a soruluyor. O sırada görüşme Redmi'de sürer."
    }

    /** Shows only the real owner reported by the relay, never an intent. */
    private fun updateAudioCard(owner: CallAudioRelay.Owner) {
        runOnUiThread {
            val onIPhone = owner == CallAudioRelay.Owner.IPHONE
            // While the iPhone owns the call, Redmi mute/speaker would act on a muted device.
            binding.mute.isEnabled = !onIPhone
            binding.mute.alpha = if (!onIPhone) 1f else 0.45f
            binding.muteLabel.alpha = if (!onIPhone) 1f else 0.45f
            binding.speaker.isEnabled = !onIPhone
            binding.speaker.alpha = if (!onIPhone) 1f else 0.45f
            binding.speakerLabel.alpha = if (!onIPhone) 1f else 0.45f
            // The person talks on the iPhone and this phone is in a pocket: let its screen time out
            // instead of keeping a lit hang-up button against the fabric for the whole call.
            applyKeepScreenOn(owner)
            if (!onIPhone) {
                syncMuteFromSystem(callChanged = false)
                updateMuteState()
            }
            val iPhoneConnected = iPhoneAudioLinkUp()
            binding.audioStatusCard.strokeColor = ContextCompat.getColor(this, R.color.call_card_stroke)
            when (owner) {
                CallAudioRelay.Owner.IPHONE -> {
                    binding.audioStatusIcon.setImageResource(R.drawable.ic_transfer_iphone)
                    binding.audioStatusIcon.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.call_route_accent))
                    binding.audioStatusTitle.text = "Görüşme iPhone'da"
                    binding.audioStatusTitle.setTextColor(ContextCompat.getColor(this, R.color.call_route_accent))
                    binding.audioStatusDetail.text = "Bu telefonun mikrofonu ve ahizesi kapalı."
                    binding.audioTransferButton.visibility = View.VISIBLE
                    binding.audioTransferButton.isEnabled = true
                    binding.audioTransferButton.text = "Redmi'ye al"
                    binding.audioTransferButton.setTextColor(ContextCompat.getColor(this, R.color.call_route_accent))
                    binding.audioTransferButton.strokeColor = ContextCompat.getColorStateList(this, R.color.call_route_accent)
                    binding.gridTransferLabel.text = "Redmi'ye Al"
                    applyActionButtonStyle(
                        button = binding.gridTransferButton,
                        label = binding.gridTransferLabel,
                        active = true,
                        activeLabelColorRes = R.color.call_route_accent,
                    )
                }
                CallAudioRelay.Owner.PREPARING_IPHONE -> {
                    binding.audioStatusIcon.setImageResource(R.drawable.ic_transfer_iphone)
                    binding.audioStatusIcon.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.call_route_accent))
                    binding.audioStatusTitle.text = "iPhone hazırlanıyor"
                    binding.audioStatusTitle.setTextColor(ContextCompat.getColor(this, R.color.call_route_accent))
                    binding.audioStatusDetail.text = "iPhone sesi doğrulanana kadar görüşme bu telefonda sürer."
                    binding.audioTransferButton.visibility = View.VISIBLE
                    binding.audioTransferButton.isEnabled = true
                    binding.audioTransferButton.text = "Redmi'de kal"
                    binding.audioTransferButton.setTextColor(ContextCompat.getColor(this, R.color.call_route_accent))
                    binding.audioTransferButton.strokeColor = ContextCompat.getColorStateList(this, R.color.call_route_accent)
                    binding.gridTransferLabel.text = "Redmi'de Kal"
                    applyActionButtonStyle(
                        button = binding.gridTransferButton,
                        label = binding.gridTransferLabel,
                        active = true,
                        activeLabelColorRes = R.color.call_route_accent,
                    )
                }
                CallAudioRelay.Owner.REDMI -> {
                    binding.audioStatusIcon.setImageResource(R.drawable.ic_volume_up)
                    binding.audioStatusIcon.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.call_answer_text))
                    binding.audioStatusTitle.text = "Görüşme bu telefonda"
                    binding.audioStatusTitle.setTextColor(ContextCompat.getColor(this, R.color.call_answer_text))
                    binding.audioStatusDetail.text = when (CallAudioRelay.lastReason) {
                        "iphone_audio_lost", "iphone_not_receiving", "uplink_stalled", "downlink_stalled" ->
                            "iPhone bağlantısı zayıfladı; ses bu telefona alındı."
                        "uplink_path_unavailable" ->
                            "Bu telefon iPhone sesini hatta aktaramadı; görüşme burada sürer."
                        else -> if (iPhoneConnected) "Ahize veya hoparlörden konuşabilirsin." else
                            "iPhone bağlı değil."
                    }
                    // With no authenticated iPhone socket the key must not look ready: it says why
                    // and stays passive instead of doing nothing when tapped.
                    binding.audioTransferButton.visibility = View.VISIBLE
                    binding.audioTransferButton.isEnabled = iPhoneConnected
                    binding.audioTransferButton.text = if (iPhoneConnected) "iPhone'a aktar" else "iPhone bağlı değil"
                    val transferColor = if (iPhoneConnected) R.color.call_answer_text else R.color.call_text_secondary
                    binding.audioTransferButton.setTextColor(ContextCompat.getColor(this, transferColor))
                    binding.audioTransferButton.strokeColor = ContextCompat.getColorStateList(this, transferColor)
                    binding.gridTransferLabel.text = if (iPhoneConnected) "iPhone'a Aktar" else "iPhone bağlı değil"
                    applyActionButtonStyle(
                        button = binding.gridTransferButton,
                        label = binding.gridTransferLabel,
                        active = false,
                        inactiveIconTintRes = if (iPhoneConnected) R.color.call_route_accent else R.color.call_text_secondary,
                        inactiveLabelColorRes = if (iPhoneConnected) R.color.call_route_accent else R.color.call_text_secondary,
                    )
                }
            }
            val gridUsable = owner != CallAudioRelay.Owner.REDMI || iPhoneConnected
            binding.gridTransferButton.isEnabled = gridUsable
            binding.gridTransferButton.alpha = if (gridUsable) 1f else 0.45f
            binding.gridTransferLabel.alpha = if (gridUsable) 1f else 0.45f
            binding.gridTransferButton.contentDescription = binding.gridTransferLabel.text
        }
    }

    override fun onAudioOwnerChanged(owner: CallAudioRelay.Owner, reason: String) {
        updateAudioCard(owner)
    }

    override fun onCallStateChanged(callId: String, state: String, number: String?) {
        runOnUiThread {
            if (state == "idle" || state == "disconnected") {
                if (CallManager.isCallLive()) {
                    return@runOnUiThread
                }
                currentTrackedCallId = null
                isMuted = false
                activeSinceMillis = 0L
                CallUiState.clearMinimized()
                releaseProximityLock()
                finish()
                return@runOnUiThread
            }
            if (callId.isNotBlank() && callId != "none" && callId != currentTrackedCallId) {
                val switchedCall = currentTrackedCallId != null
                currentTrackedCallId = callId
                activeSinceMillis = 0L
                syncMuteFromSystem(callChanged = switchedCall)
                updateMuteState()
            }
            val isConf = CallManager.isConference
            if (isConf) {
                lastResolvedNumber = null
                binding.contactName.visibility = View.VISIBLE
                binding.contactName.text = "Konferans Görüşme"
                val summary = CallManager.getConferenceParticipantSummary()
                binding.number.text = summary ?: (number?.takeIf { it.isNotBlank() } ?: "Konferans Görüşmesi")
                binding.number.textSize = 16f
                binding.avatarContainer.visibility = View.GONE
            } else {
                binding.avatarContainer.visibility = View.VISIBLE
                binding.number.text = number?.takeIf { it.isNotBlank() } ?: "Gizli numara"
                if (number != lastResolvedNumber) {
                    lastResolvedNumber = number
                    resolveContact(number)
                }
            }
            binding.state.text = when {
                isConf -> "Konferans Görüşmesi"
                state == "ringing" -> "Gelen Arama"
                state == "active" -> "Görüşme Sürüyor"
                state == "dialing" || state == "connecting" -> "Aranıyor..."
                state == "holding" -> "Beklemede"
                else -> "Arama Bağlanıyor"
            }

            val holding = state == "holding"
            binding.holdLabel.text = if (holding) "Sürdür" else "Beklet"
            applyActionButtonStyle(
                button = binding.holdButton,
                label = binding.holdLabel,
                active = holding,
                activeLabelColorRes = R.color.call_wait_accent,
            )
            binding.holdButton.contentDescription = binding.holdLabel.text

            val incoming = state == "ringing"
            if (state == "active") {
                if (activeSinceMillis == 0L) {
                    activeSinceMillis = CallManager.activeSinceMillis.takeIf { it > 0L } ?: System.currentTimeMillis()
                }
                binding.callDuration.visibility = View.VISIBLE
                durationHandler.removeCallbacks(durationTicker)
                durationHandler.post(durationTicker)
            } else {
                durationHandler.removeCallbacks(durationTicker)
                binding.callDuration.visibility = View.GONE
            }

            binding.incomingActions.visibility = if (incoming) View.VISIBLE else View.GONE
            binding.activeControls.visibility = if (incoming) View.GONE else View.VISIBLE
            binding.audioStatusCard.visibility = if (state == "active") View.VISIBLE else View.GONE
            if (incoming) {
                setKeypadVisible(false)
            }

            updateAudioCard(CallAudioRelay.owner)
            updateSpeakerLabel()
            updateHeldCallCard()
            if (binding.waitingCard.visibility == View.VISIBLE) {
                val canHold = CallManager.canHoldCurrentCall()
                binding.waitingHoldAndAnswer.isEnabled = canHold
                binding.waitingHoldAndAnswer.alpha = if (canHold) 1f else 0.45f
            }

            binding.help.text = when {
                isConf -> "Konferans görüşmesini bu telefondan da sonlandırabilirsin."
                incoming && IncomingCallPresenter.presentedOnIPhoneCallId == callId ->
                    "iPhone'da da çalıyor. Burada ya da iPhone'da yanıtlayabilirsin."
                incoming -> "Burada yanıtla. iPhone bağlıysa arama orada da görünür."
                else -> "Görüşmeyi bu telefondan da sonlandırabilirsin."
            }
        }
    }

    override fun onLogMessage(message: String) = Unit

    override fun onContactResolved(number: String, name: String) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            val normalizedTarget = ContactResolver.normalize(number)
            val currentNum = CallManager.currentPhoneNumber
            if (currentNum != null && ContactResolver.normalize(currentNum) == normalizedTarget) {
                binding.contactName.text = name
                binding.contactName.visibility = View.VISIBLE
                binding.number.textSize = 16f
                if (!hasContactPhoto) {
                    bindCallerAvatar(name, photoBitmap = null)
                }
            }
            val waitingNum = CallManager.waitingNumber
            if (waitingNum != null && ContactResolver.normalize(waitingNum) == normalizedTarget) {
                binding.waitingTitle.text = "Bekleyen arama: $name"
            }
            val secondary = CallManager.secondaryCallInfo()
            val secNum = secondary?.number
            if (secNum != null && ContactResolver.normalize(secNum) == normalizedTarget) {
                val prefix = if (secondary.state == "holding") "Beklemede" else "Diğer arama"
                binding.heldCallTitle.text = "$prefix: $name"
            }
        }
    }

    /**
     * Renders the hero caller avatar: contact photo when available, else a crisp high-contrast
     * colored Turkish initial matching PhoneViews, else the person silhouette for unknown/numeric callers.
     */
    private fun bindCallerAvatar(name: String?, photoBitmap: Bitmap?) {
        val strokePx = (1f * resources.displayMetrics.density).toInt().coerceAtLeast(1)
        if (photoBitmap != null) {
            hasContactPhoto = true
            binding.avatarContainer.setCardBackgroundColor(ContextCompat.getColor(this, R.color.call_btn_bg))
            binding.avatarContainer.strokeWidth = strokePx
            binding.avatarContainer.strokeColor = ContextCompat.getColor(this, R.color.call_card_stroke)
            binding.contactInitial.visibility = View.GONE
            binding.contactPhoto.visibility = View.VISIBLE
            binding.contactPhoto.imageTintList = null
            binding.contactPhoto.scaleType = ImageView.ScaleType.CENTER_CROP
            binding.contactPhoto.setImageBitmap(photoBitmap)
            return
        }
        hasContactPhoto = false
        val initial = AvatarPalette.initialLetter(name)
        if (initial != null && !name.isNullOrBlank()) {
            binding.avatarContainer.setCardBackgroundColor(AvatarPalette.colorFor(this, name))
            binding.avatarContainer.strokeWidth = 0
            binding.contactInitial.text = initial
            binding.contactInitial.visibility = View.VISIBLE
            binding.contactPhoto.visibility = View.GONE
            binding.contactPhoto.setImageDrawable(null)
        } else {
            binding.avatarContainer.setCardBackgroundColor(ContextCompat.getColor(this, R.color.call_btn_bg))
            binding.avatarContainer.strokeWidth = strokePx
            binding.avatarContainer.strokeColor = ContextCompat.getColor(this, R.color.call_card_stroke)
            binding.contactInitial.visibility = View.GONE
            binding.contactPhoto.visibility = View.VISIBLE
            binding.contactPhoto.scaleType = ImageView.ScaleType.CENTER_INSIDE
            binding.contactPhoto.setImageResource(R.drawable.ic_person_avatar)
            binding.contactPhoto.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.call_text_secondary))
        }
    }

    private fun resolveContact(number: String?) {
        binding.contactName.visibility = View.GONE
        binding.number.textSize = 28f
        bindCallerAvatar(name = null, photoBitmap = null)
        if (number.isNullOrBlank()) return

        val cached = ContactResolver.getCached(number)
        if (cached != null) {
            binding.contactName.text = cached
            binding.contactName.visibility = View.VISIBLE
            binding.number.textSize = 16f
            bindCallerAvatar(name = cached, photoBitmap = null)
        } else {
            GatewayWebSocketServer.requestContactResolution(number)
        }

        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return
        Thread {
            runCatching {
                val lookup = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
                contentResolver.query(lookup, arrayOf(
                    ContactsContract.PhoneLookup.DISPLAY_NAME,
                    ContactsContract.PhoneLookup.PHOTO_THUMBNAIL_URI
                ), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val name = cursor.getString(0)
                        val photoUri = cursor.getString(1)
                        val bitmap = photoUri?.takeIf { it.isNotBlank() }?.let { uriStr ->
                            runCatching {
                                contentResolver.openInputStream(Uri.parse(uriStr))?.use(BitmapFactory::decodeStream)
                            }.getOrNull()
                        }
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            val currentNum = CallManager.currentPhoneNumber
                            if (currentNum != null && ContactResolver.normalize(currentNum) == ContactResolver.normalize(number)) {
                                val effectiveName = name?.takeIf { it.isNotBlank() } ?: ContactResolver.getCached(number) ?: cached
                                if (!effectiveName.isNullOrBlank()) {
                                    binding.contactName.text = effectiveName
                                    binding.contactName.visibility = View.VISIBLE
                                    binding.number.textSize = 16f
                                }
                                bindCallerAvatar(effectiveName, bitmap)
                            }
                        }
                    }
                }
            }
        }.start()
    }
}

/**
 * Whether [CallActivity] should keep the screen awake for the given audio owner.
 * Cleared while the iPhone owns call audio so a face-up Redmi does not burn screen power.
 */
internal fun shouldKeepScreenOn(owner: CallAudioRelay.Owner): Boolean =
    owner != CallAudioRelay.Owner.IPHONE

private val PROXIMITY_ACTIVE_STATES = setOf("ringing", "active", "dialing", "connecting", "holding")

/** Whether the proximity screen-off wake lock should be held (and renewed on long calls). */
internal fun shouldHoldProximityLock(isNear: Boolean, isSpeakerOn: Boolean, callState: String): Boolean =
    isNear && !isSpeakerOn && callState in PROXIMITY_ACTIVE_STATES

/**
 * Resolves the UI mute toggle state from the real system microphone mute and call transitions.
 * Prevents a muted flag from leaking into a subsequent call when [CallActivity] is reused.
 */
internal fun resolveMuteState(
    owner: CallAudioRelay.Owner,
    systemMicMuted: Boolean,
    callChanged: Boolean,
): Boolean = when {
    owner != CallAudioRelay.Owner.REDMI -> false
    callChanged -> false
    else -> systemMicMuted
}
