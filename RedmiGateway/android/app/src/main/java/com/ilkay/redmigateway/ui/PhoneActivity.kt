package com.ilkay.redmigateway.ui

import android.Manifest
import android.app.role.RoleManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentProviderOperation
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.database.ContentObserver
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import android.telecom.TelecomManager
import android.telephony.PhoneNumberUtils
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.ilkay.redmigateway.R
import com.ilkay.redmigateway.databinding.ActivityPhoneBinding
import com.ilkay.redmigateway.journal.CallJournal
import com.ilkay.redmigateway.server.ContactResolver
import com.ilkay.redmigateway.server.MergedContactRow
import com.ilkay.redmigateway.server.mergeContactRows
import com.ilkay.redmigateway.service.GatewayService
import com.ilkay.redmigateway.service.IPhoneReachability
import com.ilkay.redmigateway.sms.SmsSender
import com.ilkay.redmigateway.telecom.CallManager
import com.ilkay.redmigateway.telecom.CallUiState
import java.text.Collator
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * The Redmi's everyday phone: recents, contacts, keypad and messages, with the iPhone's link
 * state on top. Gateway settings and diagnostics sit behind the gear.
 */
class PhoneActivity : AppCompatActivity(), CallManager.CallListener {
    private data class Person(
        val name: String,
        val number: String,
        val label: String,
        val photo: String?,
        val rawContactId: Long? = null,
    )
    private data class Recent(val number: String, val type: Int, val time: Long, val seconds: Long, val carrier: String?)
    private data class Message(val address: String, val body: String, val time: Long, val sent: Boolean, val failed: Boolean)
    private data class Header(val text: String)
    private data class Conversation(val address: String, val latest: Message)

    private enum class Tab(val itemId: Int, val title: String) {
        RECENTS(R.id.nav_recents, "Son aramalar"),
        CONTACTS(R.id.nav_contacts, "Kişiler"),
        KEYPAD(R.id.nav_keypad, "Tuş takımı"),
        MESSAGES(R.id.nav_messages, "Mesajlar")
    }

    private enum class Kind { INCOMING, OUTGOING, MISSED, OTHER }

    private companion object {
        /** Dialpad row pitch in dp; a 70dp key inside it leaves the 14dp gap between circles. */
        const val PAD_ROW_DP = 84
    }

    private lateinit var binding: ActivityPhoneBinding
    private lateinit var views: PhoneViews
    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("phone_screen", MODE_PRIVATE) }
    private val turkish = Locale("tr", "TR")

    private var tab = Tab.RECENTS
    private var openThread: String? = null
    private var suppressNav = false
    private var contacts: List<Person> = emptyList()
    private var contactByKey: Map<String, Person> = emptyMap()
    private var recents: List<Recent> = emptyList()
    private var messages: List<Message> = emptyList()
    private var loaded = false
    private var loading = false
    private var reloadAgain = false
    private var draftNumber = ""
    private var contactQuery = ""
    private val smsDrafts = HashMap<String, String>()
    /** Rebinds the visible list after new data without rebuilding it (keeps scroll, focus, keyboard). */
    private var contentUpdater: (() -> Unit)? = null
    private var keypadMatch: TextView? = null
    private var keypadSaveChip: TextView? = null
    private var expandedRecentKey: String? = null
    private var expandedContactKey: String? = null
    private var recentFilter = CallFilter.ALL
    private var navigatingInternally = false
    private var isResumedNow = false

    private val permissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        ContactResolver.syncToSystemContacts(this)
        loaded = false
        refreshPhoneData()
        render()
    }
    private val dialerRole = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { renderChrome() }
    private val backToThreads = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            openThread = null
            render()
        }
    }
    private val reload = Runnable { refreshPhoneData() }
    private val dataObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            handler.removeCallbacks(reload)
            handler.postDelayed(reload, 400)
        }
    }
    private val reachabilityListener: () -> Unit = { updateStatus() }
    private val contactsChangedListener: () -> Unit = { handler.post { refreshPhoneData() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPhoneBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // Android 15+ draws edge to edge; keep the tabs clear of the status and navigation bars.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        views = PhoneViews(this)
        onBackPressedDispatcher.addCallback(this, backToThreads)

        tab = Tab.values().firstOrNull { it.name == prefs.getString("tab", null) } ?: Tab.RECENTS
        dialNumber(intent)?.let {
            draftNumber = it
            tab = Tab.KEYPAD
        }
        binding.phoneNav.selectedItemId = tab.itemId
        binding.phoneNav.setOnItemSelectedListener { item ->
            if (!suppressNav) {
                Tab.values().firstOrNull { it.itemId == item.itemId }?.let { selectTab(it) }
            }
            true
        }
        binding.phoneNav.setOnItemReselectedListener {
            if (!suppressNav && openThread != null) {
                openThread = null
                render()
            }
        }
        binding.phoneSettings.setOnClickListener { openSettings() }
        binding.phoneStatus.setOnClickListener { openSettings() }
        binding.phoneBack.setOnClickListener { openThread = null; render() }
        binding.phoneCall.setOnClickListener { openThread?.let(::callNumber) }
        binding.currentCallCard.setOnClickListener { openCurrentCall() }
        binding.openCurrentCall.setOnClickListener { openCurrentCall() }

        render()
        if (isCallLive() && CallUiState.shouldAutoOpen(CallManager.currentCallId)) {
            binding.root.post {
                if (isCallLive() && CallUiState.shouldAutoOpen(CallManager.currentCallId)) openCurrentCall()
            }
        }
        requestPermissionsIfNeeded()
        if (!GatewayService.isRunning) startBridge()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val number = dialNumber(intent)
        if (number != null) {
            draftNumber = number
            openThread = null
            selectTab(Tab.KEYPAD, syncNav = true)
        } else if (isCallLive()) {
            CallUiState.clearMinimized()
            binding.root.post { if (isCallLive()) openCurrentCall() }
        }
    }

    override fun onStart() {
        super.onStart()
        CallManager.addListener(this)
        IPhoneReachability.addListener(reachabilityListener)
        ContactResolver.addContactsChangedListener(contactsChangedListener)
        for (uri in listOf(CallLog.Calls.CONTENT_URI, Telephony.Sms.CONTENT_URI, ContactsContract.Contacts.CONTENT_URI)) {
            runCatching { contentResolver.registerContentObserver(uri, true, dataObserver) }
        }
    }

    override fun onResume() {
        super.onResume()
        isResumedNow = true
        navigatingInternally = false
        if (has(Manifest.permission.WRITE_CONTACTS)) {
            ContactResolver.syncToSystemContacts(this)
        }
        renderChrome()
        refreshPhoneData()
        if (isCallLive() && CallUiState.shouldAutoOpen(CallManager.currentCallId)) {
            openCurrentCall()
        }
    }

    override fun onPause() {
        isResumedNow = false
        super.onPause()
    }

    override fun onStop() {
        CallManager.removeListener(this)
        IPhoneReachability.removeListener(reachabilityListener)
        ContactResolver.removeContactsChangedListener(contactsChangedListener)
        runCatching { contentResolver.unregisterContentObserver(dataObserver) }
        handler.removeCallbacks(reload)
        if (!navigatingInternally && !isChangingConfigurations) {
            CallUiState.clearMinimized()
        }
        super.onStop()
    }

    private fun dialNumber(intent: Intent?): String? =
        intent?.data?.takeIf { it.scheme == "tel" }?.schemeSpecificPart?.takeIf { it.isNotBlank() }

    private fun selectTab(next: Tab, syncNav: Boolean = false) {
        tab = next
        openThread = null
        expandedRecentKey = null
        expandedContactKey = null
        prefs.edit().putString("tab", next.name).apply()
        if (syncNav && binding.phoneNav.selectedItemId != next.itemId) {
            suppressNav = true
            binding.phoneNav.selectedItemId = next.itemId
            suppressNav = false
        }
        render()
    }

    // ---- data ----

    private fun has(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun requestPermissionsIfNeeded() {
        val required = listOf(
            Manifest.permission.CALL_PHONE, Manifest.permission.READ_CALL_LOG,
            Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS,
            Manifest.permission.READ_SMS, Manifest.permission.SEND_SMS
        )
        val missing = required.filter { !has(it) }
        if (missing.isNotEmpty()) permissions.launch(missing.toTypedArray())
    }

    private fun refreshPhoneData() {
        if (loading) {
            reloadAgain = true
            return
        }
        loading = true
        kotlin.concurrent.thread(name = "phone-data") {
            val people = readContacts()
            val calls = readRecents()
            val sms = readMessages()
            runOnUiThread {
                loading = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                val changed = !loaded || people != contacts || calls != recents || sms != messages
                val wasLoaded = loaded
                loaded = true
                contacts = people
                contactByKey = people.associateBy { numberKey(it.number) }
                recents = calls
                messages = sms
                if (changed) {
                    val update = contentUpdater
                    if (wasLoaded && update != null) update() else renderContent()
                    renderChrome()
                }
                if (reloadAgain) {
                    reloadAgain = false
                    refreshPhoneData()
                }
            }
        }
    }

    private fun readContacts(): List<Person> {
        val systemRows = ArrayList<MergedContactRow>()
        if (has(Manifest.permission.READ_CONTACTS)) {
            runCatching {
                contentResolver.query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    arrayOf(
                        ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                        ContactsContract.CommonDataKinds.Phone.NUMBER,
                        ContactsContract.CommonDataKinds.Phone.PHOTO_THUMBNAIL_URI,
                        ContactsContract.CommonDataKinds.Phone.TYPE,
                        ContactsContract.CommonDataKinds.Phone.LABEL,
                        ContactsContract.CommonDataKinds.Phone.RAW_CONTACT_ID,
                    ), null, null, ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " COLLATE LOCALIZED ASC"
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val number = cursor.getString(1) ?: continue
                        val label = ContactsContract.CommonDataKinds.Phone.getTypeLabel(
                            resources, cursor.getInt(3), cursor.getString(4)
                        ).toString()
                        systemRows.add(
                            MergedContactRow(
                                name = cursor.getString(0) ?: number,
                                number = number,
                                label = label,
                                photo = cursor.getString(2),
                                rawContactId = cursor.getLong(5),
                            )
                        )
                    }
                }
            }
        }
        val collator = Collator.getInstance(turkish)
        return mergeContactRows(
            system = systemRows,
            synced = ContactResolver.getSyncedContacts(),
            seed = ContactResolver.getSeedContacts(),
            keyOf = ::numberKey,
        ).map { Person(it.name, it.number, it.label, it.photo, it.rawContactId) }
            .sortedWith { a, b -> AlphabetIndex.compareNames(a.name, b.name, collator) }
    }

    private fun readRecents(): List<Recent> {
        if (!has(Manifest.permission.READ_CALL_LOG)) return emptyList()
        val rows = ArrayList<Recent>()
        val carriers = runCatching { CallJournal.get(this).carriers() }.getOrDefault(emptyMap())
        runCatching {
            contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.TYPE, CallLog.Calls.DATE, CallLog.Calls.DURATION, CallLog.Calls._ID),
                null, null, CallLog.Calls.DATE + " DESC"
            )?.use { cursor ->
                while (cursor.moveToNext() && rows.size < 300) {
                    rows.add(Recent(cursor.getString(0).orEmpty(), cursor.getInt(1), cursor.getLong(2), cursor.getLong(3),
                        carriers[cursor.getLong(4)]))
                }
            }
        }
        return rows
    }

    private fun readMessages(): List<Message> {
        if (!has(Manifest.permission.READ_SMS)) return emptyList()
        val rows = ArrayList<Message>()
        runCatching {
            contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.TYPE),
                null, null, Telephony.Sms.DATE + " DESC"
            )?.use { cursor ->
                while (cursor.moveToNext() && rows.size < 2000) {
                    val type = cursor.getInt(3)
                    rows.add(Message(
                        cursor.getString(0).orEmpty(), cursor.getString(1).orEmpty(), cursor.getLong(2),
                        sent = type != Telephony.Sms.MESSAGE_TYPE_INBOX,
                        failed = type == Telephony.Sms.MESSAGE_TYPE_FAILED
                    ))
                }
            }
        }
        return rows
    }

    private fun numberKey(number: String): String {
        val digits = number.filter(Char::isDigit)
        return if (digits.length >= 7) digits.takeLast(10) else number.trim().lowercase(turkish)
    }

    private fun contactFor(number: String): Person? {
        val found = contactByKey[numberKey(number)]
        if (found != null) return found
        val cachedName = ContactResolver.getCached(number)
        if (!cachedName.isNullOrBlank()) return Person(cachedName, number, "Rehber", null)
        return null
    }

    private fun isHidden(number: String) = number.isBlank() || number.startsWith("-")

    /** Senders like "TURKCELL" cannot be called or answered. */
    private fun dialable(address: String) = address.any(Char::isDigit) && address.none(Char::isLetter)

    private fun formatNumber(number: String): String =
        if (dialable(number)) PhoneNumberUtils.formatNumber(number, "TR") ?: number else number

    private fun nameFor(number: String): String = when {
        isHidden(number) -> "Gizli numara"
        else -> contactFor(number)?.name ?: ContactResolver.getCached(number) ?: formatNumber(number)
    }

    // ---- chrome: title, iPhone status, attention, current call, badges ----

    private fun render() {
        renderChrome()
        renderContent()
    }

    private fun renderChrome() {
        val conversation = openThread
        backToThreads.isEnabled = conversation != null
        binding.phoneBack.visibility = visibleIf(conversation != null)
        binding.phoneSettings.visibility = visibleIf(conversation == null)
        binding.phoneCall.visibility = visibleIf(conversation != null && dialable(conversation))
        binding.phoneStatus.visibility = visibleIf(conversation == null)
        binding.phoneNav.visibility = visibleIf(conversation == null)
        binding.phoneNavDivider.visibility = visibleIf(conversation == null)
        if (conversation != null) {
            val person = contactFor(conversation)
            binding.phoneTitle.text = nameFor(conversation)
            binding.phoneTitle.textSize = 20f
            binding.phoneTitleDetail.text = formatNumber(conversation)
            binding.phoneTitleDetail.visibility = visibleIf(person != null)
            binding.phoneCall.contentDescription = "${nameFor(conversation)} ara"
        } else {
            binding.phoneTitle.text = tab.title
            binding.phoneTitle.textSize = 26f
            binding.phoneTitleDetail.visibility = View.GONE
        }
        updateStatus()
        updateAttention()
        updateCallCard()
        updateBadges()
    }

    private fun visibleIf(condition: Boolean) = if (condition) View.VISIBLE else View.GONE

    private fun updateStatus() {
        val status = IPhoneReachability.current()
        // The hotspot is the other half of "is the gateway doing its job": outside it is how the
        // iPhone gets online at all, at home it should be off. Both were only visible in Settings.
        val hotspotOn = com.ilkay.redmigateway.service.SmartHotspot.hotspotOn
        binding.phoneStatusText.text = if (hotspotOn) "${status.short} · hotspot açık" else status.short
        val dot = when (status.level) {
            IPhoneReachability.Level.CONNECTED, IPhoneReachability.Level.BLUETOOTH -> R.color.status_good
            IPhoneReachability.Level.PUSH -> R.color.accent
            IPhoneReachability.Level.OFFLINE -> R.color.status_attention
            IPhoneReachability.Level.UNPAIRED -> R.color.text_muted
        }
        binding.phoneStatusDot.backgroundTintList = ColorStateList.valueOf(views.color(dot))
        binding.phoneStatus.contentDescription = "${status.short}. ${status.detail}" +
            (if (hotspotOn) " Hotspot açık." else "") + " Ayarlar için dokun."
    }

    private fun updateAttention() {
        val dialer = getSystemService(TelecomManager::class.java)?.defaultDialerPackage == packageName
        val card = binding.attentionCard
        when {
            openThread != null -> card.visibility = View.GONE
            !dialer -> {
                card.visibility = View.VISIBLE
                binding.attentionText.text = "Aramalar için bu uygulama varsayılan telefon uygulaması olmalı."
                binding.attentionAction.text = "Ayarla"
                binding.attentionAction.setOnClickListener { requestDialerRole() }
            }
            !GatewayService.isRunning -> {
                card.visibility = View.VISIBLE
                binding.attentionText.text = "Telefon geçidi kapalı; iPhone bağlanamaz."
                binding.attentionAction.text = "Başlat"
                binding.attentionAction.setOnClickListener {
                    startBridge()
                    handler.postDelayed({ renderChrome() }, 1500)
                }
            }
            // AGENTS.md 6.5: when the iPhone has no sound this is the first thing to check, and a
            // ROM update replaces /vendor silently. It was only visible deep in Settings.
            !com.ilkay.redmigateway.server.DiagnosticsReport.vendorAudioFixPresent() -> {
                card.visibility = View.VISIBLE
                binding.attentionText.text = "iPhone ses düzeltmesi yok (sistem güncellemesi silmiş olabilir); aramalarda iPhone'da ses olmaz."
                binding.attentionAction.text = "Ayrıntı"
                binding.attentionAction.setOnClickListener { openSettings() }
            }
            else -> card.visibility = View.GONE
        }
    }

    private fun isCallLive() = CallManager.isCallLive()

    private fun updateCallCard() {
        val live = isCallLive()
        binding.currentCallCard.visibility = visibleIf(live)
        if (!live) return
        val isConf = CallManager.isConference
        if (isConf) {
            binding.currentCallState.text = "Konferans Görüşme"
            val title = CallManager.currentPhoneNumber?.takeIf { it.isNotBlank() } ?: "Birleştirilmiş Arama"
            binding.currentCallNumber.text = title
            binding.currentCallCard.contentDescription = "Konferans Görüşme, $title. Arama ekranını aç."
        } else {
            val number = CallManager.currentPhoneNumber.orEmpty()
            val who = if (number.isBlank()) "Gizli numara" else nameFor(number)
            binding.currentCallState.text = when (CallManager.currentCallState) {
                "ringing" -> "Gelen arama"
                "dialing", "connecting" -> "Aranıyor"
                "holding" -> "Arama beklemede"
                else -> "Görüşme sürüyor"
            }
            binding.currentCallNumber.text = who
            binding.currentCallCard.contentDescription = "${binding.currentCallState.text}, $who. Arama ekranını aç."
        }
    }

    private fun openCurrentCall() {
        if (!isCallLive()) return
        navigatingInternally = true
        startActivity(Intent(this, CallActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        ))
    }

    /** Missed calls since Recents was last looked at. */
    private fun updateBadges() {
        if (!loaded) return
        val now = System.currentTimeMillis()
        if (tab == Tab.RECENTS && openThread == null) prefs.edit().putLong("recents_seen", now).apply()
        val seen = prefs.getLong("recents_seen", 0L)
        val missed = recents.count { kind(it.type) == Kind.MISSED && it.time > seen }
        val badge = binding.phoneNav.getOrCreateBadge(R.id.nav_recents)
        badge.isVisible = missed > 0
        if (missed > 0) badge.number = missed
    }

    // ---- content ----

    private fun renderContent() {
        contentUpdater = null
        keypadMatch = null
        keypadSaveChip = null
        binding.phoneContent.removeAllViews()
        val conversation = openThread
        when {
            conversation != null -> showConversation(conversation)
            tab == Tab.RECENTS -> showRecents()
            tab == Tab.CONTACTS -> showContacts()
            tab == Tab.KEYPAD -> showKeypad()
            else -> showThreads()
        }
    }

    private inner class RowAdapter(var items: List<Any>, val bind: (PhoneViews.Row, Any) -> Unit) : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getViewTypeCount() = 2
        override fun getItemViewType(position: Int) = if (items[position] is Header) 0 else 1
        override fun isEnabled(position: Int) = items[position] !is Header
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val item = items[position]
            if (item is Header) {
                val view = convertView as? TextView ?: views.header()
                view.text = item.text
                return view
            }
            val row = convertView?.tag as? PhoneViews.Row ?: views.row().also { it.root.tag = it }
            bind(row, item)
            return row.root
        }
    }

    private fun listView() = ListView(this).apply {
        divider = null
        dividerHeight = 0
        selector = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
        clipToPadding = false
        // The stock scrollbar renders as a pale sliver on a dark surface; drop it entirely.
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        // Leave room for the compose button so it never covers the last row.
        setPadding(0, views.dp(4), 0, views.dp(104))
    }

    private fun showEmpty(icon: Int, text: String, actionLabel: String? = null, action: (() -> Unit)? = null) {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(views.dp(40), 0, views.dp(40), views.dp(72))
        }
        val badge = FrameLayout(this).apply {
            background = ContextCompat.getDrawable(this@PhoneActivity, R.drawable.pb_empty_circle)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        badge.addView(ImageView(this).apply {
            setImageResource(icon)
            imageTintList = ColorStateList.valueOf(views.color(R.color.text_muted))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, FrameLayout.LayoutParams(views.dp(40), views.dp(40), Gravity.CENTER))
        column.addView(badge, LinearLayout.LayoutParams(views.dp(88), views.dp(88)))
        column.addView(TextView(this).apply {
            this.text = text
            textSize = 15f
            maxLines = 3
            gravity = Gravity.CENTER
            setTextColor(views.color(R.color.text_secondary))
            setPadding(0, views.dp(20), 0, 0)
        })
        if (actionLabel != null && action != null) {
            column.addView(MaterialButton(this).apply {
                this.text = actionLabel
                isAllCaps = false
                textSize = 15f
                minHeight = views.dp(48)
                cornerRadius = views.dp(24)
                setOnClickListener { action() }
            }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = views.dp(20) })
        }
        binding.phoneContent.addView(column, FrameLayout.LayoutParams(-1, -1))
    }

    // Recents

    private fun kind(type: Int) = when (type) {
        CallLog.Calls.INCOMING_TYPE, CallLog.Calls.ANSWERED_EXTERNALLY_TYPE -> Kind.INCOMING
        CallLog.Calls.OUTGOING_TYPE -> Kind.OUTGOING
        CallLog.Calls.MISSED_TYPE, CallLog.Calls.REJECTED_TYPE -> Kind.MISSED
        else -> Kind.OTHER
    }

    private fun recentItems(): List<Any> {
        val grouped = CallLogGrouper.group(
            calls = recents,
            filter = recentFilter,
            numberKey = { numberKey(it.number) },
            isHidden = { isHidden(it.number) },
            isMissed = { kind(it.type) == Kind.MISSED },
            dayKey = { dayNumber(it.time) },
        )
        val items = ArrayList<Any>()
        var header: String? = null
        for (entry in grouped) {
            val title = dayHeader(entry.latest.time)
            if (title != header) {
                items.add(Header(title))
                header = title
            }
            items.add(entry)
        }
        return items
    }

    private fun styleFilterChip(chip: TextView, selected: Boolean) {
        chip.isSelected = selected
        if (selected) {
            chip.background = views.roundedRipple(radiusDp = 24, fillColorRes = R.color.accent)
            chip.setTextColor(views.color(R.color.pb_on_accent))
        } else {
            chip.background = views.roundedRipple(
                radiusDp = 24,
                fillColorRes = R.color.pb_surface_variant,
                strokeColorRes = R.color.pb_divider,
            )
            chip.setTextColor(views.color(R.color.text_primary))
        }
    }

    private fun makeFilterChip(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 14f
        typeface = views.mediumTypeface()
        fontFeatureSettings = "tnum"
        includeFontPadding = false
        gravity = Gravity.CENTER
        minHeight = views.dp(48)
        setPadding(views.dp(18), 0, views.dp(18), 0)
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun toggleRowDrawer(
        list: ListView,
        tappedRow: PhoneViews.Row,
        key: String,
        prevKey: String?,
        bindDrawer: (PhoneViews.Row) -> Unit,
    ) {
        if (prevKey != null && prevKey != key) {
            for (i in 0 until list.childCount) {
                val otherRow = list.getChildAt(i)?.tag as? PhoneViews.Row ?: continue
                if (otherRow.drawer.getTag(R.id.tag_drawer_key) == prevKey) {
                    views.setDrawerExpanded(otherRow, prevKey, expanded = false, animate = true)
                    break
                }
            }
        }
        if (prevKey == key) {
            views.setDrawerExpanded(tappedRow, key, expanded = false, animate = true)
        } else {
            bindDrawer(tappedRow)
            views.setDrawerExpanded(tappedRow, key, expanded = true, animate = true)
        }
    }

    private fun showRecents() {
        if (!has(Manifest.permission.READ_CALL_LOG)) {
            return showEmpty(R.drawable.ic_pb_history, "Arama geçmişi için izin gerekli.", "İzin ver") { requestPermissionsIfNeeded() }
        }
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(views.dp(16), views.dp(4), views.dp(16), views.dp(8))
        }
        lateinit var update: () -> Unit
        val allChip = makeFilterChip("Tümü") {
            if (recentFilter != CallFilter.ALL) {
                recentFilter = CallFilter.ALL
                expandedRecentKey = null
                update()
            }
        }
        val missedChip = makeFilterChip("Cevapsız") {
            if (recentFilter != CallFilter.MISSED) {
                recentFilter = CallFilter.MISSED
                expandedRecentKey = null
                update()
            }
        }
        chipRow.addView(allChip, LinearLayout.LayoutParams(-2, views.dp(48)))
        chipRow.addView(missedChip, LinearLayout.LayoutParams(-2, views.dp(48)).apply { marginStart = views.dp(8) })
        column.addView(chipRow, LinearLayout.LayoutParams(-1, -2))

        val bodyFrame = FrameLayout(this)
        val list = listView()
        lateinit var adapter: RowAdapter
        @Suppress("UNCHECKED_CAST")
        adapter = RowAdapter(emptyList()) { row, item ->
            bindRecent(row, item as GroupedCall<Recent>, list)
        }
        list.adapter = adapter
        bodyFrame.addView(list, FrameLayout.LayoutParams(-1, -1))

        val emptyColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(views.dp(40), 0, views.dp(40), views.dp(72))
            visibility = View.GONE
        }
        val emptyBadge = FrameLayout(this).apply {
            background = ContextCompat.getDrawable(this@PhoneActivity, R.drawable.pb_empty_circle)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val emptyIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_pb_history)
            imageTintList = ColorStateList.valueOf(views.color(R.color.text_muted))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        emptyBadge.addView(emptyIcon, FrameLayout.LayoutParams(views.dp(40), views.dp(40), Gravity.CENTER))
        emptyColumn.addView(emptyBadge, LinearLayout.LayoutParams(views.dp(88), views.dp(88)))
        val emptyText = TextView(this).apply {
            textSize = 15f
            maxLines = 3
            gravity = Gravity.CENTER
            setTextColor(views.color(R.color.text_secondary))
            setPadding(0, views.dp(20), 0, 0)
        }
        emptyColumn.addView(emptyText)
        bodyFrame.addView(emptyColumn, FrameLayout.LayoutParams(-1, -1))
        column.addView(bodyFrame, LinearLayout.LayoutParams(-1, 0, 1f))

        update = {
            val missedTotal = CallLogGrouper.missedCount(recents) { kind(it.type) == Kind.MISSED }
            allChip.text = "Tümü"
            allChip.contentDescription = if (recentFilter == CallFilter.ALL) "Tüm aramalar, seçili" else "Tüm aramalar"
            missedChip.text = if (missedTotal > 0) "Cevapsız · $missedTotal" else "Cevapsız"
            missedChip.contentDescription = if (recentFilter == CallFilter.MISSED) {
                "${missedChip.text}, seçili"
            } else {
                missedChip.text
            }
            styleFilterChip(allChip, recentFilter == CallFilter.ALL)
            styleFilterChip(missedChip, recentFilter == CallFilter.MISSED)

            val items = recentItems()
            adapter.items = items
            adapter.notifyDataSetChanged()
            val isEmpty = items.isEmpty()
            list.visibility = visibleIf(!isEmpty)
            emptyColumn.visibility = visibleIf(isEmpty)
            if (isEmpty) {
                emptyIcon.setImageResource(
                    if (recentFilter == CallFilter.MISSED) R.drawable.ic_pb_call_missed else R.drawable.ic_pb_history
                )
                emptyText.text = when {
                    !loaded -> ""
                    recentFilter == CallFilter.MISSED -> "Cevapsız arama yok"
                    else -> "Henüz arama yok."
                }
            }
        }
        update()
        binding.phoneContent.addView(column, FrameLayout.LayoutParams(-1, -1))
        contentUpdater = { update() }
    }

    private fun recentExpandKey(entry: GroupedCall<Recent>): String = "${entry.latest.time}|${numberKey(entry.latest.number)}"

    private fun bindRecentDrawer(row: PhoneViews.Row, call: Recent, person: Person?, name: String, key: String) {
        views.bindDrawerAction(row.drawerActions[0], R.drawable.ic_pb_call, "Ara", R.color.status_good, "$name ara") {
            expandedRecentKey = null
            views.setDrawerExpanded(row, key, expanded = false, animate = false)
            callNumber(call.number)
        }
        views.bindDrawerAction(row.drawerActions[1], R.drawable.ic_pb_message, "Mesaj", R.color.accent, "$name kişisine mesaj yaz") {
            expandedRecentKey = null
            views.setDrawerExpanded(row, key, expanded = false, animate = false)
            openConversation(call.number)
        }
        if (person == null) {
            views.bindDrawerAction(row.drawerActions[2], R.drawable.ic_pb_person_add, "Kaydet", R.color.text_primary, "Kişilere kaydet") {
                expandedRecentKey = null
                views.setDrawerExpanded(row, key, expanded = false, animate = false)
                showSaveContactDialog(call.number)
            }
        } else {
            views.bindDrawerAction(row.drawerActions[2], R.drawable.ic_pb_person, "Kişi", R.color.text_primary, "$name kişi ayrıntıları") {
                expandedRecentKey = null
                views.setDrawerExpanded(row, key, expanded = false, animate = false)
                showContactDetailSheet(call.number, person)
            }
        }
        views.bindDrawerAction(row.drawerActions[3], R.drawable.ic_pb_copy, "Kopyala", R.color.text_secondary, "Numarayı kopyala") {
            copyNumber(call.number)
        }
    }

    private fun bindRecent(row: PhoneViews.Row, entry: GroupedCall<Recent>, list: ListView) {
        val call = entry.latest
        val hidden = isHidden(call.number)
        val person = if (hidden) null else contactFor(call.number)
        val name = nameFor(call.number)
        val kind = kind(call.type)
        val key = recentExpandKey(entry)
        val canExpand = !hidden && dialable(call.number)
        val expanded = canExpand && expandedRecentKey == key

        row.title.text = if (entry.count > 1) "$name (${entry.count})" else name
        row.title.setTextColor(views.color(if (kind == Kind.MISSED) R.color.status_bad else R.color.text_primary))
        views.bindAvatar(row.avatar, person?.name, person?.photo)
        row.subtitleIcon.visibility = View.VISIBLE
        row.subtitleIcon.setImageResource(when (kind) {
            Kind.OUTGOING -> R.drawable.ic_pb_call_made
            Kind.MISSED -> R.drawable.ic_pb_call_missed
            else -> R.drawable.ic_pb_call_received
        })
        row.subtitleIcon.imageTintList = ColorStateList.valueOf(views.color(
            when (kind) {
                Kind.MISSED -> R.color.status_bad
                Kind.INCOMING -> R.color.status_good
                else -> R.color.text_secondary
            }
        ))
        val parts = mutableListOf(callTypeLabel(call.type))
        if (call.seconds > 0 && kind != Kind.MISSED) parts.add(duration(call.seconds))
        when (call.carrier) {
            "iphone" -> parts.add("iPhone'da")
            "redmi" -> parts.add("Redmi'de")
        }
        row.subtitle.text = parts.joinToString(" · ")
        row.trailing.visibility = View.VISIBLE
        row.trailing.text = timeLabel(call.time)

        if (canExpand) {
            row.action.visibility = View.VISIBLE
            row.action.setImageResource(R.drawable.ic_pb_info)
            row.action.contentDescription = "$name ayrıntıları"
            row.action.setOnClickListener { showContactDetailSheet(call.number, person) }
            row.header.setOnClickListener {
                val prevKey = expandedRecentKey
                expandedRecentKey = if (prevKey == key) null else key
                toggleRowDrawer(list, row, key, prevKey) { targetRow ->
                    bindRecentDrawer(targetRow, call, person, name, key)
                }
            }
            row.header.isClickable = true
        } else {
            row.action.visibility = View.GONE
            row.action.setOnClickListener(null)
            row.header.setOnClickListener(null)
            row.header.isClickable = false
        }

        if (expanded) {
            bindRecentDrawer(row, call, person, name, key)
        }
        views.setDrawerExpanded(row, key, expanded, animate = false)
        row.header.contentDescription = "${row.title.text}, ${parts.joinToString(", ")}, ${timeLabel(call.time)}"
    }

    private fun callTypeLabel(type: Int): String = when (type) {
        CallLog.Calls.INCOMING_TYPE -> "Gelen"
        CallLog.Calls.OUTGOING_TYPE -> "Giden"
        CallLog.Calls.MISSED_TYPE -> "Cevapsız"
        CallLog.Calls.REJECTED_TYPE -> "Reddedildi"
        CallLog.Calls.BLOCKED_TYPE -> "Engellendi"
        CallLog.Calls.ANSWERED_EXTERNALLY_TYPE -> "Başka cihazda"
        CallLog.Calls.VOICEMAIL_TYPE -> "Sesli mesaj"
        else -> "Arama"
    }

    private fun duration(seconds: Long): String = when {
        seconds >= 3600 -> "${seconds / 3600} sa ${seconds / 60 % 60} dk"
        seconds >= 60 -> if (seconds % 60 == 0L) "${seconds / 60} dk" else "${seconds / 60} dk ${seconds % 60} sn"
        else -> "$seconds sn"
    }

    // Contacts

    private fun contactItemsWithIndex(): Pair<List<Any>, Map<String, Int>> {
        val query = contactQuery.trim().lowercase(turkish)
        val digits = query.filter(Char::isDigit)
        val filtered = if (query.isEmpty()) contacts else contacts.filter {
            it.name.lowercase(turkish).contains(query) ||
                (digits.length >= 2 && it.number.filter(Char::isDigit).contains(digits))
        }
        if (query.isNotEmpty()) return filtered to emptyMap()
        val items = ArrayList<Any>()
        val sectionPositions = LinkedHashMap<String, Int>()
        var header: String? = null
        for (person in filtered) {
            val letter = AlphabetIndex.bucketFor(person.name)
            if (letter != header) {
                sectionPositions[letter] = items.size
                items.add(Header(letter))
                header = letter
            }
            items.add(person)
        }
        return items to sectionPositions
    }

    private fun showContacts() {
        if (!has(Manifest.permission.READ_CONTACTS) && contacts.isEmpty()) {
            return showEmpty(R.drawable.ic_pb_person, "Kişiler için izin gerekli.", "İzin ver") { requestPermissionsIfNeeded() }
        }
        val frame = FrameLayout(this)
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val search = EditText(this).apply {
            background = ContextCompat.getDrawable(this@PhoneActivity, R.drawable.pb_field)
            hint = "Kişilerde ara"
            setSingleLine(true)
            textSize = 15f
            includeFontPadding = false
            setTextColor(views.color(R.color.text_primary))
            setHintTextColor(views.color(R.color.text_muted))
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_pb_search, 0, 0, 0)
            compoundDrawablePadding = views.dp(12)
            androidx.core.widget.TextViewCompat.setCompoundDrawableTintList(
                this, ColorStateList.valueOf(views.color(R.color.text_muted))
            )
            setPadding(views.dp(16), 0, views.dp(16), 0)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PERSON_NAME
            setText(contactQuery)
            contentDescription = "Kişilerde ara"
        }
        column.addView(search, LinearLayout.LayoutParams(-1, views.dp(48)).apply {
            setMargins(views.dp(16), views.dp(6), views.dp(16), views.dp(2))
        })
        val empty = TextView(this).apply {
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(views.color(R.color.text_secondary))
            setPadding(views.dp(24), views.dp(40), views.dp(24), 0)
        }
        column.addView(empty, LinearLayout.LayoutParams(-1, -2))

        val listArea = FrameLayout(this)
        val list = listView()
        lateinit var adapter: RowAdapter
        adapter = RowAdapter(emptyList()) { row, item ->
            bindContact(row, item as Person, list)
        }
        list.adapter = adapter
        listArea.addView(list, FrameLayout.LayoutParams(-1, -1))

        var sectionPositions: Map<String, Int> = emptyMap()
        val indexPill = TextView(this).apply {
            textSize = 22f
            typeface = views.mediumTypeface()
            includeFontPadding = false
            gravity = Gravity.CENTER
            setTextColor(views.color(R.color.pb_on_accent))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(views.color(R.color.accent))
            }
            elevation = views.dp(4).toFloat()
            visibility = View.GONE
            alpha = 0f
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        listArea.addView(indexPill, FrameLayout.LayoutParams(views.dp(52), views.dp(52), Gravity.END or Gravity.TOP).apply {
            marginEnd = views.dp(44)
        })

        val scrubber = AlphabetIndexView(this).apply {
            setPadding(views.dp(4), views.dp(4), views.dp(4), views.dp(4))
            onLetterSelected = { letter, centerYInView ->
                AlphabetIndex.targetPosition(letter, sectionPositions)?.let { pos ->
                    list.setSelection(pos)
                }
                indexPill.text = letter
                val maxY = (listArea.height - views.dp(60)).coerceAtLeast(views.dp(8)).toFloat()
                indexPill.translationY = (top + centerYInView - views.dp(26)).coerceIn(views.dp(8).toFloat(), maxY)
                if (indexPill.visibility != View.VISIBLE || indexPill.alpha < 1f) {
                    indexPill.animate().cancel()
                    indexPill.visibility = View.VISIBLE
                    if (UiMotion.isReducedMotion(this@PhoneActivity)) {
                        indexPill.alpha = 1f
                    } else {
                        indexPill.animate()
                            .alpha(1f)
                            .setDuration(UiMotion.INDEX_PILL_DURATION_MS)
                            .setInterpolator(UiMotion.EASE_OUT)
                            .start()
                    }
                }
            }
            onScrubEnd = {
                indexPill.animate().cancel()
                if (UiMotion.isReducedMotion(this@PhoneActivity)) {
                    indexPill.alpha = 0f
                    indexPill.visibility = View.GONE
                } else {
                    indexPill.animate()
                        .alpha(0f)
                        .setDuration(UiMotion.INDEX_PILL_DURATION_MS)
                        .setInterpolator(UiMotion.EASE_OUT)
                        .withEndAction { indexPill.visibility = View.GONE }
                        .start()
                }
            }
        }
        listArea.addView(scrubber, FrameLayout.LayoutParams(views.dp(32), -1, Gravity.END).apply {
            topMargin = views.dp(8)
            bottomMargin = views.dp(88)
        })
        column.addView(listArea, LinearLayout.LayoutParams(-1, 0, 1f))

        fun update() {
            val (items, sections) = contactItemsWithIndex()
            sectionPositions = sections
            adapter.items = items
            adapter.notifyDataSetChanged()
            val showScrubber = contactQuery.isBlank() && contacts.size >= 12
            scrubber.visibility = visibleIf(showScrubber)
            if (!showScrubber) {
                indexPill.animate().cancel()
                indexPill.alpha = 0f
                indexPill.visibility = View.GONE
            }
            // Reserve right padding when scrubber is visible so it never overlaps the (i) info button.
            list.setPadding(0, views.dp(4), if (showScrubber) views.dp(28) else 0, views.dp(104))
            empty.visibility = visibleIf(adapter.items.isEmpty())
            empty.text = when {
                contacts.isEmpty() && loaded -> "Rehberde kişi yok."
                contacts.isEmpty() -> ""
                else -> "\"${contactQuery.trim()}\" bulunamadı."
            }
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                contactQuery = s?.toString().orEmpty()
                expandedContactKey = null
                update()
            }
        })
        update()
        frame.addView(column, FrameLayout.LayoutParams(-1, -1))
        frame.addView(FloatingActionButton(this).apply {
            setImageResource(R.drawable.ic_pb_add)
            backgroundTintList = ColorStateList.valueOf(views.color(R.color.accent))
            imageTintList = ColorStateList.valueOf(views.color(R.color.pb_on_accent))
            contentDescription = "Yeni kişi ekle"
            setOnClickListener { showSaveContactDialog("") }
        }, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
            setMargins(0, 0, views.dp(16), views.dp(16))
        })
        binding.phoneContent.addView(frame, FrameLayout.LayoutParams(-1, -1))
        contentUpdater = { update() }
    }

    private fun contactExpandKey(person: Person): String = "${numberKey(person.number)}|${person.name}"

    private fun bindContactDrawer(row: PhoneViews.Row, person: Person, key: String) {
        views.bindDrawerAction(row.drawerActions[0], R.drawable.ic_pb_call, "Ara", R.color.status_good, "${person.name} ara") {
            expandedContactKey = null
            views.setDrawerExpanded(row, key, expanded = false, animate = false)
            callNumber(person.number)
        }
        views.bindDrawerAction(row.drawerActions[1], R.drawable.ic_pb_message, "Mesaj", R.color.accent, "${person.name} kişisine mesaj yaz") {
            expandedContactKey = null
            views.setDrawerExpanded(row, key, expanded = false, animate = false)
            openConversation(person.number)
        }
        views.bindDrawerAction(row.drawerActions[2], R.drawable.ic_pb_person, "Düzenle", R.color.text_primary, "${person.name} kişisini düzenle") {
            expandedContactKey = null
            views.setDrawerExpanded(row, key, expanded = false, animate = false)
            showSaveContactDialog(person.number, person.name, person.rawContactId)
        }
        views.bindDrawerAction(row.drawerActions[3], R.drawable.ic_pb_copy, "Kopyala", R.color.text_secondary, "Numarayı kopyala") {
            copyNumber(person.number)
        }
    }

    private fun bindContact(row: PhoneViews.Row, person: Person, list: ListView) {
        val key = contactExpandKey(person)
        val canDial = dialable(person.number)
        val expanded = canDial && expandedContactKey == key

        row.title.text = person.name
        row.title.setTextColor(views.color(R.color.text_primary))
        views.bindAvatar(row.avatar, person.name, person.photo)
        row.subtitleIcon.visibility = View.GONE
        row.subtitle.text = listOf(person.label, formatNumber(person.number)).filter { it.isNotBlank() }.joinToString(" · ")
        row.trailing.visibility = View.GONE
        row.header.contentDescription = "${person.name}, ${row.subtitle.text}. Seçenekler için dokun."

        if (canDial) {
            row.header.setOnClickListener {
                val prevKey = expandedContactKey
                expandedContactKey = if (prevKey == key) null else key
                toggleRowDrawer(list, row, key, prevKey) { targetRow ->
                    bindContactDrawer(targetRow, person, key)
                }
            }
            row.header.isClickable = true
            row.action.visibility = View.VISIBLE
            row.action.setImageResource(R.drawable.ic_pb_info)
            row.action.contentDescription = "${person.name} ayrıntıları"
            row.action.setOnClickListener { showContactDetailSheet(person.number, person) }
        } else {
            row.header.setOnClickListener(null)
            row.header.isClickable = false
            row.action.visibility = View.GONE
            row.action.setOnClickListener(null)
        }

        if (expanded) {
            bindContactDrawer(row, person, key)
        }
        views.setDrawerExpanded(row, key, expanded, animate = false)
    }

    // Keypad

    private fun showKeypad() {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(views.dp(20), 0, views.dp(20), views.dp(8))
        }
        // The number lives on its own fixed-height band so the keypad never shifts while typing.
        val numberField = FrameLayout(this)
        val number = EditText(this).apply {
            background = null
            textSize = 40f
            fontFeatureSettings = "tnum"
            includeFontPadding = false
            gravity = Gravity.CENTER
            setSingleLine(true)
            showSoftInputOnFocus = false
            inputType = InputType.TYPE_CLASS_PHONE
            setTextColor(views.color(R.color.text_primary))
            setHintTextColor(views.color(R.color.text_muted))
            setPadding(0, 0, 0, 0)
            setText(draftNumber)
            setSelection(text.length)
            contentDescription = "Aranacak numara"
        }
        // The placeholder is its own view: the hint must not inherit the 40sp number size.
        val placeholder = TextView(this).apply {
            text = "Numara girin"
            textSize = 18f
            includeFontPadding = false
            gravity = Gravity.CENTER
            setTextColor(views.color(R.color.text_muted))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        numberField.addView(number, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER).apply { bottomMargin = views.dp(8) })
        numberField.addView(placeholder, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER).apply { bottomMargin = views.dp(8) })
        // 56dp accent rule pinned to the bottom of the band: the typed number reads as underlined.
        numberField.addView(View(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = views.dp(1).toFloat()
                setColor(views.color(R.color.accent))
            }
        }, FrameLayout.LayoutParams(views.dp(56), views.dp(2), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        column.addView(numberField, LinearLayout.LayoutParams(-1, views.dp(72)))

        val matchBand = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val match = TextView(this).apply {
            textSize = 15f
            includeFontPadding = false
            gravity = Gravity.CENTER
            setTextColor(views.color(R.color.accent))
            minHeight = views.dp(48)
            background = views.selectable()
        }
        val saveChip = TextView(this).apply {
            text = "Kişilere kaydet"
            textSize = 13f
            typeface = views.mediumTypeface()
            includeFontPadding = false
            gravity = Gravity.CENTER
            minHeight = views.dp(48)
            setTextColor(views.color(R.color.accent))
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_pb_person_add, 0, 0, 0)
            compoundDrawablePadding = views.dp(6)
            androidx.core.widget.TextViewCompat.setCompoundDrawableTintList(
                this, ColorStateList.valueOf(views.color(R.color.accent))
            )
            setPadding(views.dp(14), views.dp(8), views.dp(14), views.dp(8))
            background = views.roundedRipple(
                radiusDp = 24,
                fillColorRes = R.color.pb_surface_variant,
                strokeColorRes = R.color.pb_divider,
            )
            visibility = View.GONE
            contentDescription = "Numarayı kişilere kaydet"
        }
        matchBand.addView(match, LinearLayout.LayoutParams(-2, -2))
        matchBand.addView(saveChip, LinearLayout.LayoutParams(-2, -2).apply { marginStart = views.dp(10) })
        column.addView(matchBand, LinearLayout.LayoutParams(-1, -2).apply { topMargin = views.dp(2) })
        keypadMatch = match
        keypadSaveChip = saveChip

        fun insert(text: String) {
            val start = number.selectionStart.coerceAtLeast(0)
            val end = number.selectionEnd.coerceAtLeast(start)
            number.text.replace(start, end, text)
        }
        val keyViews = ArrayList<View>()
        val rowViews = ArrayList<LinearLayout>()
        val keys = listOf(
            "1" to "", "2" to "ABC", "3" to "DEF",
            "4" to "GHİ", "5" to "JKL", "6" to "MNO",
            "7" to "PQRS", "8" to "TUV", "9" to "WXYZ",
            "*" to "", "0" to "+", "#" to ""
        )
        // The pad owns the leftover height and splits it into four equal rows, so there is
        // never a dead band above the keys and the call key stays pinned to the bottom.
        val pad = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        for (rowKeys in keys.chunked(3)) {
            val line = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            for ((digit, letters) in rowKeys) {
                val key = keypadKey(digit, letters)
                key.setOnClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    insert(digit)
                    if (CallManager.currentCallState == "active") CallManager.playDtmf(digit[0])
                }
                if (digit == "0") key.setOnLongClickListener { insert("+"); true }
                val cell = FrameLayout(this)
                cell.addView(key, FrameLayout.LayoutParams(views.dp(70), views.dp(70), Gravity.CENTER))
                line.addView(cell, LinearLayout.LayoutParams(0, -1, 1f))
                keyViews.add(key)
            }
            // Fixed row pitch: the 14dp that is left over becomes the gap between keys.
            pad.addView(line, LinearLayout.LayoutParams(-1, views.dp(PAD_ROW_DP)))
            rowViews.add(line)
        }
        // The pad takes all the leftover height. Its rows have a fixed 84dp pitch, so whatever
        // is left over becomes equal air above and below the block instead of one dead band.
        column.addView(pad, LinearLayout.LayoutParams(-1, 0, 1f))

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        bottom.addView(View(this), LinearLayout.LayoutParams(0, -1, 1f))
        val call = ImageButton(this).apply {
            background = ContextCompat.getDrawable(this@PhoneActivity, R.drawable.pb_call_button)
            setImageResource(R.drawable.ic_pb_call)
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            contentDescription = "Ara"
            elevation = views.dp(2).toFloat()
            setOnClickListener {
                val typed = number.text.toString().trim()
                if (typed.isEmpty()) {
                    // Like most phones: an empty call key brings back the last number dialled.
                    recents.firstOrNull { it.type == CallLog.Calls.OUTGOING_TYPE && !isHidden(it.number) }?.let {
                        number.setText(it.number)
                        number.setSelection(number.text.length)
                    }
                } else {
                    callNumber(typed)
                }
            }
        }
        val callCell = FrameLayout(this)
        callCell.addView(call, FrameLayout.LayoutParams(views.dp(72), views.dp(72), Gravity.CENTER))
        bottom.addView(callCell, LinearLayout.LayoutParams(0, -1, 1f))
        val delete = ImageButton(this).apply {
            background = views.selectable(borderless = true)
            setImageResource(R.drawable.ic_pb_backspace)
            imageTintList = ColorStateList.valueOf(views.color(R.color.text_secondary))
            contentDescription = "Sil"
            setOnClickListener {
                val start = number.selectionStart
                val end = number.selectionEnd
                if (end > start) number.text.delete(start, end)
                else if (start > 0) number.text.delete(start - 1, start)
            }
            setOnLongClickListener {
                number.text.clear()
                true
            }
        }
        val deleteCell = FrameLayout(this)
        deleteCell.addView(delete, FrameLayout.LayoutParams(views.dp(56), views.dp(56), Gravity.CENTER))
        bottom.addView(deleteCell, LinearLayout.LayoutParams(0, -1, 1f))
        column.addView(bottom, LinearLayout.LayoutParams(-1, views.dp(88)))

        // Key diameter follows the row height the pad actually got, clamped to a 48dp touch
        // target so a short screen (notice card + call card) can never shrink the keys away.
        // Row pitch follows the height the pad actually got. 84dp pitch with a 70dp key keeps a
        // Google-Dialer-like gap between circles; a short screen (notice + call card) shrinks
        // both together, and the 48dp floor keeps every key a legal touch target.
        fun fit() {
            val available = pad.height
            if (available <= 0) return
            val rows = rowViews.size
            val row = if (available >= views.dp(PAD_ROW_DP) * rows) views.dp(PAD_ROW_DP)
            else (available / rows).coerceAtLeast(views.dp(54))
            val size = (row - views.dp(14)).coerceIn(views.dp(48), views.dp(70))
            var changed = false
            for (line in rowViews) {
                if (line.layoutParams.height != row) {
                    line.layoutParams.height = row
                    changed = true
                }
            }
            for (key in keyViews) {
                val params = key.layoutParams as? FrameLayout.LayoutParams ?: continue
                if (params.width != size || params.height != size) {
                    // Mutate in place: a fresh LayoutParams would drop the CENTER gravity.
                    params.width = size
                    params.height = size
                    params.gravity = Gravity.CENTER
                    changed = true
                }
            }
            if (changed) pad.requestLayout()
        }
        pad.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) pad.post { fit() }
        }

        fun update() {
            draftNumber = number.text.toString()
            placeholder.visibility = if (draftNumber.isEmpty()) View.VISIBLE else View.GONE
            delete.visibility = if (draftNumber.isEmpty()) View.INVISIBLE else View.VISIBLE
            updateKeypadMatch(number)
        }
        number.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = update()
        })
        update()
        binding.phoneContent.addView(column)
        contentUpdater = { updateKeypadMatch(number) }
    }

    private fun keypadKey(digit: String, letters: String): View {
        val key = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = ContextCompat.getDrawable(this@PhoneActivity, R.drawable.pb_round_key)
            isClickable = true
            isFocusable = true
            contentDescription = if (letters.isEmpty()) digit else "$digit $letters"
        }
        key.addView(TextView(this).apply {
            text = digit
            textSize = 30f
            fontFeatureSettings = "tnum"
            includeFontPadding = false
            gravity = Gravity.CENTER
            setTextColor(views.color(R.color.text_primary))
        })
        if (letters.isNotEmpty()) {
            key.addView(TextView(this).apply {
                text = letters
                textSize = 11f
                includeFontPadding = false
                letterSpacing = 0.06f
                gravity = Gravity.CENTER
                setTextColor(views.color(R.color.text_secondary))
            }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = views.dp(1) })
        }
        return key
    }

    /** Shows whose number is typed, or the first contact it could belong to (tap to use it). */
    private fun updateKeypadMatch(number: EditText) {
        val match = keypadMatch ?: return
        val typed = number.text.toString()
        val digits = typed.filter(Char::isDigit)
        val exact = if (digits.length >= 7) contactFor(typed) else null
        val partial = if (exact == null && digits.length >= 3) {
            contacts.firstOrNull { it.number.filter(Char::isDigit).contains(digits) }
        } else null
        when {
            exact != null -> {
                match.visibility = View.VISIBLE
                match.text = exact.name
                match.setOnClickListener(null)
                match.isClickable = false
            }
            partial != null -> {
                match.visibility = View.VISIBLE
                match.text = "${partial.name} · ${formatNumber(partial.number)}"
                match.contentDescription = "${partial.name} numarasını kullan"
                match.setOnClickListener {
                    number.setText(partial.number)
                    number.setSelection(number.text.length)
                }
            }
            else -> {
                match.text = ""
                match.visibility = View.GONE
                match.setOnClickListener(null)
                match.isClickable = false
            }
        }
        val chip = keypadSaveChip
        if (chip != null) {
            val showSave = exact == null && digits.length >= 3 && dialable(typed)
            chip.visibility = visibleIf(showSave)
            if (showSave) {
                chip.setOnClickListener { showSaveContactDialog(typed.trim()) }
            } else {
                chip.setOnClickListener(null)
            }
        }
    }

    // Messages

    private fun threads(): List<Conversation> = messages.groupBy { numberKey(it.address) }
        .values.mapNotNull { group -> group.maxByOrNull(Message::time)?.let { Conversation(it.address, it) } }
        .sortedByDescending { it.latest.time }

    private fun showThreads() {
        if (!has(Manifest.permission.READ_SMS)) {
            return showEmpty(R.drawable.ic_pb_message, "Mesajlar için izin gerekli.", "İzin ver") { requestPermissionsIfNeeded() }
        }
        val frame = FrameLayout(this)
        val adapter = RowAdapter(threads()) { row, item -> bindThread(row, item as Conversation) }
        if (adapter.items.isEmpty()) {
            showEmpty(R.drawable.ic_pb_message, if (loaded) "Henüz mesaj yok." else "")
        } else {
            val list = listView()
            list.adapter = adapter
            frame.addView(list, FrameLayout.LayoutParams(-1, -1))
            contentUpdater = {
                adapter.items = threads()
                adapter.notifyDataSetChanged()
            }
        }
        frame.addView(FloatingActionButton(this).apply {
            setImageResource(R.drawable.ic_pb_add)
            backgroundTintList = ColorStateList.valueOf(views.color(R.color.accent))
            imageTintList = ColorStateList.valueOf(views.color(R.color.pb_on_accent))
            contentDescription = "Yeni mesaj"
            setOnClickListener { showNewMessage() }
        }, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
            setMargins(0, 0, views.dp(16), views.dp(16))
        })
        binding.phoneContent.addView(frame, FrameLayout.LayoutParams(-1, -1))
    }

    private fun bindThread(row: PhoneViews.Row, thread: Conversation) {
        val person = contactFor(thread.address)
        val name = nameFor(thread.address)
        row.title.text = name
        row.title.setTextColor(views.color(R.color.text_primary))
        views.bindAvatar(row.avatar, person?.name ?: thread.address.takeIf { it.any(Char::isLetter) }, person?.photo)
        row.subtitleIcon.visibility = View.GONE
        val body = thread.latest.body.replace('\n', ' ')
        row.subtitle.text = when {
            thread.latest.failed -> "Gönderilemedi: $body"
            thread.latest.sent -> "Sen: $body"
            else -> body
        }
        row.trailing.visibility = View.VISIBLE
        row.trailing.text = timeLabel(thread.latest.time)
        row.action.visibility = View.GONE
        views.resetDrawer(row)
        row.header.setOnClickListener { openConversation(thread.address) }
        row.header.isClickable = true
        row.header.contentDescription = "$name, ${row.subtitle.text}, ${row.trailing.text}"
    }

    private fun openConversation(address: String) {
        if (tab != Tab.MESSAGES) {
            tab = Tab.MESSAGES
            prefs.edit().putString("tab", tab.name).apply()
            suppressNav = true
            binding.phoneNav.selectedItemId = tab.itemId
            suppressNav = false
        }
        openThread = address
        render()
    }

    private fun conversationItems(address: String): List<Any> {
        val key = numberKey(address)
        val items = ArrayList<Any>()
        var day = -1L
        for (message in messages.filter { numberKey(it.address) == key }.sortedBy(Message::time)) {
            val today = dayNumber(message.time)
            if (today != day) {
                items.add(Header(conversationDay(message.time)))
                day = today
            }
            items.add(message)
        }
        return items
    }

    private fun showConversation(address: String) {
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val list = ListView(this).apply {
            divider = null
            dividerHeight = 0
            selector = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            isStackFromBottom = true
            transcriptMode = AbsListView.TRANSCRIPT_MODE_NORMAL
            clipToPadding = false
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            setPadding(views.dp(12), views.dp(8), views.dp(12), views.dp(8))
        }
        val adapter = object : BaseAdapter() {
            var items = conversationItems(address)
            override fun getCount() = items.size
            override fun getItem(position: Int) = items[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getViewTypeCount() = 2
            override fun getItemViewType(position: Int) = if (items[position] is Header) 0 else 1
            override fun isEnabled(position: Int) = false
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val item = items[position]
                if (item is Header) {
                    val view = convertView as? TextView ?: TextView(this@PhoneActivity).apply {
                        textSize = 12f
                        letterSpacing = 0.06f
                        gravity = Gravity.CENTER
                        setTextColor(views.color(R.color.text_muted))
                        setPadding(0, views.dp(18), 0, views.dp(8))
                        layoutParams = AbsListView.LayoutParams(-1, -2)
                    }
                    view.text = item.text
                    return view
                }
                return bubble(item as Message, convertView as? LinearLayout)
            }
        }
        list.adapter = adapter
        column.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        column.addView(View(this).apply { setBackgroundColor(views.color(R.color.border_subtle)) },
            LinearLayout.LayoutParams(-1, views.dp(1)))
        if (dialable(address)) {
            column.addView(composer(address), LinearLayout.LayoutParams(-1, -2))
        } else {
            column.addView(TextView(this).apply {
                text = "Bu gönderene yanıt verilemez."
                textSize = 14f
                gravity = Gravity.CENTER
                setTextColor(views.color(R.color.text_secondary))
                setBackgroundColor(views.color(R.color.bg_card))
                setPadding(views.dp(16), views.dp(16), views.dp(16), views.dp(16))
            }, LinearLayout.LayoutParams(-1, -2))
        }
        binding.phoneContent.addView(column)
        contentUpdater = {
            adapter.items = conversationItems(address)
            adapter.notifyDataSetChanged()
            renderChrome()
        }
    }

    private fun bubble(message: Message, recycled: LinearLayout?): View {
        val container = recycled ?: LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = AbsListView.LayoutParams(-1, -2)
            setPadding(0, views.dp(2), 0, views.dp(2))
            addView(TextView(this@PhoneActivity).apply {
                textSize = 16f
                includeFontPadding = false
                setTextIsSelectable(true)
                setPadding(views.dp(16), views.dp(10), views.dp(16), views.dp(10))
                maxWidth = (resources.displayMetrics.widthPixels * 0.78).toInt()
            }, LinearLayout.LayoutParams(-2, -2))
            addView(TextView(this@PhoneActivity).apply {
                textSize = 11f
                includeFontPadding = false
                setPadding(views.dp(6), views.dp(3), views.dp(6), 0)
            }, LinearLayout.LayoutParams(-2, -2))
        }
        val text = container.getChildAt(0) as TextView
        val meta = container.getChildAt(1) as TextView
        container.gravity = if (message.sent) Gravity.END else Gravity.START
        text.text = message.body
        text.setTextColor(views.color(if (message.sent) R.color.pb_on_accent else R.color.text_primary))
        text.background = GradientDrawable().apply {
            cornerRadius = views.dp(20).toFloat()
            setColor(views.color(if (message.sent) R.color.accent else R.color.pb_bubble_in))
        }
        val time = SimpleDateFormat("HH:mm", turkish).format(Date(message.time))
        meta.text = if (message.failed) "$time · Gönderilemedi" else time
        meta.setTextColor(views.color(if (message.failed) R.color.status_bad else R.color.text_secondary))
        return container
    }

    private fun composer(address: String): View {
        val key = numberKey(address)
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            setBackgroundColor(views.color(R.color.bg_card))
            setPadding(views.dp(12), views.dp(8), views.dp(12), views.dp(10))
        }
        val input = EditText(this).apply {
            background = ContextCompat.getDrawable(this@PhoneActivity, R.drawable.pb_field)
            hint = "Mesaj"
            textSize = 16f
            minHeight = views.dp(48)
            maxLines = 5
            setTextColor(views.color(R.color.text_primary))
            setHintTextColor(views.color(R.color.text_muted))
            setPadding(views.dp(18), views.dp(12), views.dp(18), views.dp(12))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setText(smsDrafts[key].orEmpty())
            contentDescription = "Mesaj yaz"
        }
        bar.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
        val send = ImageButton(this).apply {
            background = ContextCompat.getDrawable(this@PhoneActivity, R.drawable.pb_send_button)
            setImageResource(R.drawable.ic_pb_send)
            imageTintList = ColorStateList.valueOf(views.color(R.color.pb_on_accent))
            contentDescription = "Gönder"
        }
        bar.addView(send, LinearLayout.LayoutParams(views.dp(48), views.dp(48)).apply { marginStart = views.dp(8) })
        fun updateSend() {
            val ready = input.text.isNotBlank()
            send.isEnabled = ready
            send.alpha = if (ready) 1f else 0.4f
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                smsDrafts[key] = s?.toString().orEmpty()
                updateSend()
            }
        })
        updateSend()
        send.setOnClickListener {
            val body = input.text.toString()
            if (body.isBlank()) return@setOnClickListener
            send.isEnabled = false
            val immediate = SmsSender.send(this, address, body) { sent, _ ->
                runOnUiThread {
                    if (sent) {
                        smsDrafts.remove(key)
                        input.text.clear()
                        refreshPhoneData()
                    } else {
                        Toast.makeText(this, "SMS gönderilemedi", Toast.LENGTH_LONG).show()
                    }
                    updateSend()
                }
            }
            if (immediate != null) {
                updateSend()
                Toast.makeText(this, "SMS gönderilemedi", Toast.LENGTH_LONG).show()
            }
        }
        return bar
    }

    private fun showNewMessage() {
        val options = contacts.filter { dialable(it.number) }.map { "${it.name} · ${formatNumber(it.number)}" to it.number }
        var picked: String? = null
        val input = AutoCompleteTextView(this).apply {
            hint = "Ad veya numara"
            threshold = 1
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PERSON_NAME
            setAdapter(ArrayAdapter(this@PhoneActivity, android.R.layout.simple_dropdown_item_1line, options.map { it.first }))
            setOnItemClickListener { parent, _, position, _ ->
                val label = parent.getItemAtPosition(position) as String
                picked = options.firstOrNull { it.first == label }?.second
            }
        }
        val frame = FrameLayout(this).apply {
            setPadding(views.dp(24), views.dp(8), views.dp(24), 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("Yeni mesaj")
            .setView(frame)
            .setNegativeButton("Vazgeç", null)
            .setPositiveButton("Yaz") { _, _ ->
                val typed = input.text.toString().trim()
                val address = picked
                    ?: contacts.firstOrNull { it.name.equals(typed, ignoreCase = true) && dialable(it.number) }?.number
                    ?: typed.takeIf(::dialable)
                if (address == null) {
                    Toast.makeText(this, "Bir kişi seç veya numara yaz", Toast.LENGTH_SHORT).show()
                } else {
                    openConversation(address)
                }
            }
            .show()
        input.requestFocus()
    }

    // ---- time labels ----

    private fun dayNumber(time: Long): Long = (time + TimeZone.getDefault().getOffset(time)) / 86_400_000L

    private fun daysAgo(time: Long) = dayNumber(System.currentTimeMillis()) - dayNumber(time)

    private fun timeLabel(time: Long): String {
        val days = daysAgo(time)
        val pattern = when {
            days <= 0L -> "HH:mm"
            days == 1L -> return "Dün"
            days < 7L -> "EEEE"
            SimpleDateFormat("yyyy", turkish).format(Date(time)) == SimpleDateFormat("yyyy", turkish).format(Date()) -> "d MMM"
            else -> "d.MM.yyyy"
        }
        return SimpleDateFormat(pattern, turkish).format(Date(time))
    }

    private fun dayHeader(time: Long) = when (daysAgo(time)) {
        0L -> "Bugün"
        1L -> "Dün"
        in 2L..6L -> "Bu hafta"
        else -> "Daha önce"
    }

    private fun conversationDay(time: Long): String = when (daysAgo(time)) {
        0L -> "Bugün"
        1L -> "Dün"
        in 2L..6L -> SimpleDateFormat("EEEE", turkish).format(Date(time))
        else -> SimpleDateFormat("d MMMM yyyy", turkish).format(Date(time))
    }

    // ---- contact details, save/edit dialog, clipboard ----

    private fun copyNumber(number: String) {
        val clipboard = getSystemService(ClipboardManager::class.java) ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText("Telefon", number))
        Toast.makeText(this, "Numara kopyalandı", Toast.LENGTH_SHORT).show()
    }

    private fun showContactDetailSheet(number: String, person: Person?) {
        val currentPerson = person ?: contactFor(number)
        val displayName = currentPerson?.name ?: formatNumber(number)
        val formatted = formatNumber(number)
        val dialog = BottomSheetDialog(this)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(views.color(R.color.bg_card))
            setPadding(views.dp(20), views.dp(12), views.dp(20), views.dp(24))
        }
        // Drag handle
        container.addView(View(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = views.dp(2).toFloat()
                setColor(views.color(R.color.pb_divider))
            }
        }, LinearLayout.LayoutParams(views.dp(36), views.dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = views.dp(16)
        })

        // Avatar + Name + Number + Saved pill
        val avatar = views.avatar(64)
        views.bindAvatar(avatar, currentPerson?.name, currentPerson?.photo)
        container.addView(avatar.root, LinearLayout.LayoutParams(views.dp(64), views.dp(64)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        })
        container.addView(TextView(this).apply {
            text = displayName
            textSize = 20f
            typeface = views.mediumTypeface()
            gravity = Gravity.CENTER
            setTextColor(views.color(R.color.text_primary))
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = views.dp(12) })

        container.addView(TextView(this).apply {
            text = formatted
            textSize = 14f
            fontFeatureSettings = "tnum"
            gravity = Gravity.CENTER
            setTextColor(views.color(R.color.text_secondary))
            background = views.selectable()
            minHeight = views.dp(48)
            setPadding(views.dp(12), views.dp(12), views.dp(12), views.dp(12))
            contentDescription = "$formatted kopyalamak için dokun"
            setOnClickListener { copyNumber(number) }
        }, LinearLayout.LayoutParams(-2, -2).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = views.dp(2)
        })

        container.addView(TextView(this).apply {
            text = if (currentPerson != null) "Kayıtlı kişi" else "Kayıtlı değil"
            textSize = 12f
            typeface = views.mediumTypeface()
            setTextColor(views.color(if (currentPerson != null) R.color.status_good else R.color.text_secondary))
            setPadding(views.dp(10), views.dp(4), views.dp(10), views.dp(4))
            background = GradientDrawable().apply {
                cornerRadius = views.dp(12).toFloat()
                setColor(views.color(R.color.pb_surface_variant))
            }
        }, LinearLayout.LayoutParams(-2, -2).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = views.dp(8)
        })

        // Primary actions: Ara (filled green) + Mesaj (accent)
        val primaryRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        primaryRow.addView(MaterialButton(this).apply {
            text = "Ara"
            isAllCaps = false
            setIconResource(R.drawable.ic_pb_call)
            val onCallGreen = views.color(R.color.call_btn_active_fg)
            iconTint = ColorStateList.valueOf(onCallGreen)
            setTextColor(onCallGreen)
            backgroundTintList = ColorStateList.valueOf(views.color(R.color.pb_call_green))
            cornerRadius = views.dp(24)
            minHeight = views.dp(48)
            setOnClickListener {
                dialog.dismiss()
                callNumber(number)
            }
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = views.dp(8) })
        primaryRow.addView(MaterialButton(this).apply {
            text = "Mesaj"
            isAllCaps = false
            setIconResource(R.drawable.ic_pb_message)
            iconTint = ColorStateList.valueOf(views.color(R.color.pb_on_accent))
            setTextColor(views.color(R.color.pb_on_accent))
            backgroundTintList = ColorStateList.valueOf(views.color(R.color.accent))
            cornerRadius = views.dp(24)
            minHeight = views.dp(48)
            setOnClickListener {
                dialog.dismiss()
                openConversation(number)
            }
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = views.dp(8) })
        container.addView(primaryRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = views.dp(16) })

        // Secondary actions: Kişilere kaydet / Düzenle + Kopyala
        val secondaryRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        secondaryRow.addView(MaterialButton(this).apply {
            text = if (currentPerson != null) "Düzenle" else "Kişilere kaydet"
            isAllCaps = false
            setIconResource(if (currentPerson != null) R.drawable.ic_pb_person else R.drawable.ic_pb_person_add)
            iconTint = ColorStateList.valueOf(views.color(R.color.text_primary))
            setTextColor(views.color(R.color.text_primary))
            backgroundTintList = ColorStateList.valueOf(views.color(R.color.pb_surface_variant))
            cornerRadius = views.dp(24)
            minHeight = views.dp(48)
            setOnClickListener {
                dialog.dismiss()
                showSaveContactDialog(number, currentPerson?.name, currentPerson?.rawContactId)
            }
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = views.dp(8) })
        secondaryRow.addView(MaterialButton(this).apply {
            text = "Kopyala"
            isAllCaps = false
            setIconResource(R.drawable.ic_pb_copy)
            iconTint = ColorStateList.valueOf(views.color(R.color.text_primary))
            setTextColor(views.color(R.color.text_primary))
            backgroundTintList = ColorStateList.valueOf(views.color(R.color.pb_surface_variant))
            cornerRadius = views.dp(24)
            minHeight = views.dp(48)
            setOnClickListener { copyNumber(number) }
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = views.dp(8) })
        container.addView(secondaryRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = views.dp(8) })

        // Optional external Contacts app shortcut
        container.addView(TextView(this).apply {
            text = "Rehberde aç"
            textSize = 14f
            typeface = views.mediumTypeface()
            gravity = Gravity.CENTER
            minHeight = views.dp(48)
            setTextColor(views.color(R.color.accent))
            background = views.selectable()
            setPadding(views.dp(16), views.dp(12), views.dp(16), views.dp(12))
            setOnClickListener {
                dialog.dismiss()
                openInSystemContacts(number, currentPerson?.name)
            }
        }, LinearLayout.LayoutParams(-2, -2).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = views.dp(6)
        })

        // Call history for this number
        val targetKey = numberKey(number)
        val history = recents.filter { numberKey(it.number) == targetKey }
        if (history.isNotEmpty()) {
            container.addView(View(this).apply { setBackgroundColor(views.color(R.color.pb_divider)) },
                LinearLayout.LayoutParams(-1, views.dp(1)).apply { topMargin = views.dp(8); bottomMargin = views.dp(12) })
            container.addView(TextView(this).apply {
                text = "ARAMA GEÇMİŞİ (${history.size})"
                textSize = 12f
                typeface = views.mediumTypeface()
                letterSpacing = 0.06f
                setTextColor(views.color(R.color.text_muted))
            }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = views.dp(8) })

            val dateFmt = SimpleDateFormat("d MMM HH:mm", turkish)
            for (call in history) {
                val callKind = kind(call.type)
                val rowLine = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, views.dp(6), 0, views.dp(6))
                }
                val icon = ImageView(this).apply {
                    setImageResource(when (callKind) {
                        Kind.OUTGOING -> R.drawable.ic_pb_call_made
                        Kind.MISSED -> R.drawable.ic_pb_call_missed
                        else -> R.drawable.ic_pb_call_received
                    })
                    imageTintList = ColorStateList.valueOf(views.color(when (callKind) {
                        Kind.MISSED -> R.color.status_bad
                        Kind.INCOMING -> R.color.status_good
                        else -> R.color.text_secondary
                    }))
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                rowLine.addView(icon, LinearLayout.LayoutParams(views.dp(16), views.dp(16)).apply { marginEnd = views.dp(10) })
                val details = mutableListOf(callTypeLabel(call.type))
                if (call.seconds > 0 && callKind != Kind.MISSED) details.add(duration(call.seconds))
                when (call.carrier) {
                    "iphone" -> details.add("iPhone'da")
                    "redmi" -> details.add("Redmi'de")
                }
                rowLine.addView(TextView(this).apply {
                    text = details.joinToString(" · ")
                    textSize = 14f
                    fontFeatureSettings = "tnum"
                    setTextColor(views.color(if (callKind == Kind.MISSED) R.color.status_bad else R.color.text_primary))
                }, LinearLayout.LayoutParams(0, -2, 1f))
                rowLine.addView(TextView(this).apply {
                    text = dateFmt.format(Date(call.time))
                    textSize = 12f
                    fontFeatureSettings = "tnum"
                    setTextColor(views.color(R.color.text_secondary))
                }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = views.dp(8) })
                container.addView(rowLine, LinearLayout.LayoutParams(-1, -2))
            }
        }

        val scroll = ScrollView(this).apply { addView(container) }
        dialog.setContentView(scroll)
        dialog.show()
    }

    private fun openInSystemContacts(number: String, name: String?) {
        val intent = Intent(ContactsContract.Intents.Insert.ACTION).apply {
            type = ContactsContract.RawContacts.CONTENT_TYPE
            putExtra(ContactsContract.Intents.Insert.PHONE, number)
            if (!name.isNullOrBlank()) putExtra(ContactsContract.Intents.Insert.NAME, name)
        }
        runCatching {
            navigatingInternally = true
            startActivity(intent)
        }.onFailure {
            navigatingInternally = false
            Toast.makeText(this, "Rehber uygulaması açılamadı", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showSaveContactDialog(number: String, existingName: String? = null, existingRawContactId: Long? = null) {
        val isEdit = !existingName.isNullOrBlank()
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(views.dp(24), views.dp(12), views.dp(24), views.dp(4))
        }
        val nameInput = EditText(this).apply {
            background = ContextCompat.getDrawable(this@PhoneActivity, R.drawable.pb_field)
            hint = "Ad Soyad"
            setSingleLine(true)
            textSize = 16f
            setTextColor(views.color(R.color.text_primary))
            setHintTextColor(views.color(R.color.text_muted))
            setPadding(views.dp(16), views.dp(12), views.dp(16), views.dp(12))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PERSON_NAME or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            setText(existingName.orEmpty())
            setSelection(text.length)
        }
        val phoneInput = EditText(this).apply {
            background = ContextCompat.getDrawable(this@PhoneActivity, R.drawable.pb_field)
            hint = "Telefon"
            setSingleLine(true)
            textSize = 16f
            setTextColor(views.color(R.color.text_primary))
            setHintTextColor(views.color(R.color.text_muted))
            setPadding(views.dp(16), views.dp(12), views.dp(16), views.dp(12))
            inputType = InputType.TYPE_CLASS_PHONE
            setText(number)
            setSelection(text.length)
        }
        column.addView(nameInput, LinearLayout.LayoutParams(-1, -2))
        column.addView(phoneInput, LinearLayout.LayoutParams(-1, -2).apply { topMargin = views.dp(12) })

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (isEdit) "Kişiyi düzenle" else "Kişilere kaydet")
            .setView(column)
            .setNegativeButton("Vazgeç", null)
            .setPositiveButton("Kaydet", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val cleanName = nameInput.text.toString().trim()
                val cleanPhone = phoneInput.text.toString().trim()
                if (cleanName.isBlank()) {
                    Toast.makeText(this, "Ad Soyad boş olamaz", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                if (cleanPhone.isBlank()) {
                    Toast.makeText(this, "Telefon numarası boş olamaz", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                saveContactNow(cleanName, cleanPhone, existingRawContactId, number)
                dialog.dismiss()
            }
        }
        dialog.show()
        nameInput.requestFocus()
    }

    private fun saveContactNow(name: String, number: String, existingRawContactId: Long?, originalNumber: String) {
        ContactResolver.saveLocalContact(this, name, number, originalNumber)
        ContactResolver.enqueuePendingIosContact(this, name, listOf(number))
        if (!has(Manifest.permission.WRITE_CONTACTS)) {
            requestPermissionsIfNeeded()
            refreshPhoneData()
            Toast.makeText(this, "Kişi kaydedildi", Toast.LENGTH_SHORT).show()
            return
        }
        kotlin.concurrent.thread(name = "save-contact") {
            val ops = ArrayList<ContentProviderOperation>()
            if (existingRawContactId != null && existingRawContactId > 0L) {
                ops.add(
                    ContentProviderOperation.newUpdate(ContactsContract.Data.CONTENT_URI)
                        .withSelection(
                            "${ContactsContract.Data.RAW_CONTACT_ID} = ? AND ${ContactsContract.Data.MIMETYPE} = ?",
                            arrayOf(existingRawContactId.toString(), ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
                        )
                        .withValue(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, name)
                        .build()
                )
                if (originalNumber.isNotBlank() && originalNumber != number) {
                    ops.add(
                        ContentProviderOperation.newUpdate(ContactsContract.Data.CONTENT_URI)
                            .withSelection(
                                "${ContactsContract.Data.RAW_CONTACT_ID} = ? AND ${ContactsContract.Data.MIMETYPE} = ? AND ${ContactsContract.CommonDataKinds.Phone.NUMBER} = ?",
                                arrayOf(existingRawContactId.toString(), ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE, originalNumber)
                            )
                            .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, number)
                            .build()
                    )
                }
            } else {
                ops.add(
                    ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                        .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null)
                        .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null)
                        .build()
                )
                ops.add(
                    ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                        .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
                        .withValue(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, name)
                        .build()
                )
                ops.add(
                    ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                        .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE)
                        .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, number)
                        .withValue(ContactsContract.CommonDataKinds.Phone.TYPE, ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE)
                        .build()
                )
            }
            runCatching { contentResolver.applyBatch(ContactsContract.AUTHORITY, ops) }
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    refreshPhoneData()
                    Toast.makeText(this, "Kişi kaydedildi", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    // ---- actions ----

    private fun openSettings() {
        navigatingInternally = true
        startActivity(Intent(this, MainActivity::class.java))
    }

    private fun requestDialerRole() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val roleManager = getSystemService(RoleManager::class.java)
        if (roleManager != null && roleManager.isRoleAvailable(RoleManager.ROLE_DIALER) && !roleManager.isRoleHeld(RoleManager.ROLE_DIALER)) {
            dialerRole.launch(roleManager.createRequestRoleIntent(RoleManager.ROLE_DIALER))
        }
    }

    private fun startBridge() {
        ContextCompat.startForegroundService(this, Intent(this, GatewayService::class.java).apply {
            action = GatewayService.ACTION_START
        })
    }

    private fun callNumber(number: String) {
        if (isHidden(number)) return
        if (!CallManager.dial(this, number)) {
            Toast.makeText(this, "Arama başlatılamadı", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCallStateChanged(callId: String, state: String, number: String?) {
        runOnUiThread {
            updateCallCard()
            if (state == "disconnected" || state == "idle") {
                if (!isCallLive()) CallUiState.clearMinimized()
                handler.postDelayed(reload, 1500)
            } else if (isResumedNow && isCallLive() && CallUiState.shouldAutoOpen(callId)) {
                openCurrentCall()
            }
        }
    }

    override fun onLogMessage(message: String) = Unit
}
