package com.ilkay.redmigateway.server

import android.content.ContentProviderOperation
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.RawContacts
import android.util.Log
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Cache and resolution hub for contact names received from the paired iPhone
 * or seeded from local bundled contacts.
 */
object ContactResolver {
    private const val TAG = "ContactResolver"
    private const val SYNCED_CONTACTS_FILE = "iphone_contacts.json"
    private const val PENDING_IOS_CONTACTS_FILE = "pending_ios_contacts.json"
    private const val UPSERT_BATCH_SIZE = 50

    data class SeedContact(val name: String, val numbers: List<String>)

    interface Listener {
        fun onContactResolved(number: String, name: String)
    }

    private val cache = ConcurrentHashMap<String, String>()
    private val listeners = CopyOnWriteArrayList<Listener>()
    private val contactsChangedListeners = CopyOnWriteArrayList<() -> Unit>()
    private val seedContactList = CopyOnWriteArrayList<SeedContact>()
    private val syncedContactList = CopyOnWriteArrayList<SyncedContact>()
    private val syncLock = Any()
    private val syncedFileLock = Any()
    private val pendingIosLock = Any()
    @Volatile private var isLoaded = false
    @Volatile private var isSyncedToSystem = false

    fun getSeedContacts(): List<SeedContact> = seedContactList

    fun getSyncedContacts(): List<SyncedContact> = syncedContactList.toList()

    fun addContactsChangedListener(listener: () -> Unit) {
        if (!contactsChangedListeners.contains(listener)) {
            contactsChangedListeners.add(listener)
        }
    }

    fun removeContactsChangedListener(listener: () -> Unit) {
        contactsChangedListeners.remove(listener)
    }

    private fun notifyContactsChanged() {
        for (listener in contactsChangedListeners) {
            runCatching { listener() }
        }
    }

    fun normalize(number: String): String {
        val digits = number.filter { it.isDigit() }
        if (digits.isEmpty()) return number.trim().uppercase()
        if (digits.length == 14 && digits.startsWith("0090")) return digits.takeLast(10)
        if (digits.length == 12 && digits.startsWith("90")) return digits.takeLast(10)
        if (digits.length == 11 && digits.startsWith("0")) return digits.takeLast(10)
        if (digits.length > 10) {
            val last10 = digits.takeLast(10)
            // Only reduce to the last ten when the number actually looks Turkish. This branch used
            // to fire on the last ten digits alone, so a German number ending 5112345678 was cut
            // down to 5112345678 and would then match a Turkish contact: the call would show the
            // wrong person's name, which is worse than showing no name at all. A real Turkish
            // number of this length starts with the country code or the trunk zero, and the two
            // rules above handle the ordinary spellings, so nothing that used to resolve stops
            // resolving.
            val looksTurkish = digits.startsWith("90") || digits.startsWith("0")
            if (last10.startsWith("5") && looksTurkish) return last10
        }
        if (digits.length == 10) return digits
        return digits
    }

    fun loadSeedContacts(context: Context) {
        if (isLoaded) return
        Thread({
            synchronized(this) {
                if (isLoaded) return@Thread
                isLoaded = true
            }
            try {
                // Load persisted iPhone contacts FIRST so synced names beat stale seed_contacts.vcf.
                loadSyncedContactsFromDisk(context)

                var contactCount = 0
                var numberCount = 0
                var currentFn: String? = null
                var currentN: String? = null
                val currentTels = mutableListOf<String>()

                context.assets.open("seed_contacts.vcf").use { inputStream ->
                    BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8)).use { reader ->
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            val l = line?.trim() ?: continue
                            when {
                                l.equals("BEGIN:VCARD", ignoreCase = true) -> {
                                    currentFn = null
                                    currentN = null
                                    currentTels.clear()
                                }
                                l.startsWith("FN:", ignoreCase = true) || l.startsWith("FN;", ignoreCase = true) -> {
                                    val idx = l.indexOf(':')
                                    if (idx != -1) {
                                        val fn = l.substring(idx + 1).trim()
                                            .replace("\\,", ",")
                                            .replace("\\;", ";")
                                            .replace("\\n", " ")
                                        if (fn.isNotEmpty()) {
                                            currentFn = fn
                                        }
                                    }
                                }
                                l.startsWith("N:", ignoreCase = true) || l.startsWith("N;", ignoreCase = true) -> {
                                    val idx = l.indexOf(':')
                                    if (idx != -1) {
                                        val parts = l.substring(idx + 1).split(';')
                                            .map { it.trim().replace("\\,", ",").replace("\\;", ";") }
                                            .filter { it.isNotEmpty() }
                                        if (parts.isNotEmpty()) {
                                            currentN = parts.reversed().joinToString(" ")
                                        }
                                    }
                                }
                                l.startsWith("TEL", ignoreCase = true) -> {
                                    val idx = l.indexOf(':')
                                    if (idx != -1) {
                                        val tel = l.substring(idx + 1).trim()
                                        if (tel.isNotEmpty()) {
                                            currentTels.add(tel)
                                        }
                                    }
                                }
                                l.equals("END:VCARD", ignoreCase = true) -> {
                                    val name = currentFn ?: currentN
                                    if (!name.isNullOrBlank() && currentTels.isNotEmpty()) {
                                        contactCount++
                                        val nums = currentTels.toList()
                                        seedContactList.add(SeedContact(name, nums))
                                        for (rawTel in nums) {
                                            val normalized = normalize(rawTel)
                                            if (normalized.isNotBlank()) {
                                                cache.putIfAbsent(normalized, name)
                                                numberCount++
                                            }
                                        }
                                    }
                                    currentFn = null
                                    currentN = null
                                    currentTels.clear()
                                }
                            }
                        }
                    }
                }
                Log.i(TAG, "Loaded seed contacts: $contactCount contacts, $numberCount numbers mapped")
                syncToSystemContacts(context)
            } catch (e: Exception) {
                Log.w(TAG, "Could not load seed contacts: ${e.message}")
            }
        }, "ContactResolver-SeedLoader").start()
    }

    fun syncToSystemContacts(context: Context) {
        if (context.checkSelfPermission(android.Manifest.permission.WRITE_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "WRITE_CONTACTS permission not granted, skipping system contacts sync")
            return
        }
        if (seedContactList.isEmpty()) {
            Log.d(TAG, "Seed contacts list is empty, skipping sync")
            return
        }
        if (isSyncedToSystem) return
        Thread({
            synchronized(syncLock) {
                if (isSyncedToSystem) return@Thread
                try {
                    val count = runCatching {
                        context.contentResolver.query(
                            ContactsContract.Contacts.CONTENT_URI,
                            arrayOf(ContactsContract.Contacts._ID),
                            null, null, null
                        )?.use { it.count } ?: 0
                    }.getOrElse { 0 }
                    if (count >= 50) {
                        Log.i(TAG, "System contacts already populated ($count contacts), skipping seed sync")
                        isSyncedToSystem = true
                        return@Thread
                    }

                    Log.i(TAG, "Starting sync of ${seedContactList.size} seed contacts to ContactsContract...")
                    val batch = ArrayList<ContentProviderOperation>()
                    var inBatchCount = 0
                    var totalInserted = 0

                    for (contact in seedContactList) {
                        val rawContactIndex = batch.size
                        batch.add(
                            ContentProviderOperation.newInsert(RawContacts.CONTENT_URI)
                                .withValue(RawContacts.ACCOUNT_TYPE, null)
                                .withValue(RawContacts.ACCOUNT_NAME, null)
                                .build()
                        )
                        batch.add(
                            ContentProviderOperation.newInsert(Data.CONTENT_URI)
                                .withValueBackReference(Data.RAW_CONTACT_ID, rawContactIndex)
                                .withValue(Data.MIMETYPE, StructuredName.CONTENT_ITEM_TYPE)
                                .withValue(StructuredName.DISPLAY_NAME, contact.name)
                                .build()
                        )
                        for (number in contact.numbers) {
                            batch.add(
                                ContentProviderOperation.newInsert(Data.CONTENT_URI)
                                    .withValueBackReference(Data.RAW_CONTACT_ID, rawContactIndex)
                                    .withValue(Data.MIMETYPE, Phone.CONTENT_ITEM_TYPE)
                                    .withValue(Phone.NUMBER, number)
                                    .withValue(Phone.TYPE, Phone.TYPE_MOBILE)
                                    .build()
                            )
                        }
                        inBatchCount++
                        if (inBatchCount >= 50) {
                            runCatching {
                                context.contentResolver.applyBatch(ContactsContract.AUTHORITY, batch)
                                totalInserted += inBatchCount
                            }.onFailure { e ->
                                Log.w(TAG, "Failed to apply batch of contacts: ${e.message}")
                            }
                            batch.clear()
                            inBatchCount = 0
                        }
                    }
                    if (batch.isNotEmpty()) {
                        runCatching {
                            context.contentResolver.applyBatch(ContactsContract.AUTHORITY, batch)
                            totalInserted += inBatchCount
                        }.onFailure { e ->
                            Log.w(TAG, "Failed to apply final batch of contacts: ${e.message}")
                        }
                        batch.clear()
                    }
                    isSyncedToSystem = true
                    Log.i(TAG, "Successfully synced $totalInserted contacts to Android ContactsContract")
                } catch (e: Exception) {
                    Log.w(TAG, "Error syncing seed contacts to system: ${e.message}")
                }
            }
        }, "ContactResolver-SystemSync").start()
    }

    fun put(number: String, name: String) {
        if (name.isBlank()) return
        val normalized = normalize(number)
        cache[normalized] = name.trim()
        for (listener in listeners) {
            runCatching { listener.onContactResolved(number, name.trim()) }
        }
    }

    fun getCached(number: String?): String? {
        if (number.isNullOrBlank()) return null
        return cache[normalize(number)]
    }

    fun addListener(listener: Listener) {
        if (!listeners.contains(listener)) {
            listeners.add(listener)
        }
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    private fun loadSyncedContactsFromDisk(context: Context) {
        val loaded = synchronized(syncedFileLock) {
            val file = File(context.filesDir, SYNCED_CONTACTS_FILE)
            if (!file.exists()) return
            runCatching { decodeSyncedContacts(file.readText(Charsets.UTF_8)) }.getOrDefault(emptyList())
        }
        if (loaded.isEmpty()) return
        syncedContactList.clear()
        syncedContactList.addAll(loaded)
        for (contact in loaded) {
            for (rawTel in contact.numbers) {
                val normalized = normalize(rawTel)
                if (normalized.isNotBlank()) {
                    cache[normalized] = contact.name
                }
            }
        }
        Log.i(TAG, "Loaded ${loaded.size} synced iPhone contacts from disk")
    }

    private fun persistSyncedContactsToDisk(context: Context, contacts: List<SyncedContact>) {
        synchronized(syncedFileLock) {
            runCatching {
                val target = File(context.filesDir, SYNCED_CONTACTS_FILE)
                val tmp = File(context.filesDir, "$SYNCED_CONTACTS_FILE.tmp")
                tmp.writeText(encodeSyncedContacts(contacts), Charsets.UTF_8)
                if (!tmp.renameTo(target)) {
                    target.writeText(encodeSyncedContacts(contacts), Charsets.UTF_8)
                    tmp.delete()
                }
            }.onFailure { Log.w(TAG, "Could not persist synced contacts: ${it.message}") }
        }
    }

    /**
     * Applies a full synced contact list from the paired iPhone:
     * - Tier 1: atomically persists to `filesDir/iphone_contacts.json`, updates in-memory cache
     *   and notifies listeners immediately (works even without WRITE_CONTACTS).
     * - Tier 2: when WRITE_CONTACTS is granted, performs a safe additive upsert into Android
     *   `ContactsContract` tagged with `SOURCE_ID = "rg_ios:<id>"` (never deletes existing
     *   contacts and never duplicates or overwrites non-`rg_ios:` numbers).
     */
    fun applySyncedContacts(context: Context, contacts: List<SyncedContact>) {
        val clean = contacts.mapNotNull { c ->
            val name = c.name.trim()
            val nums = c.numbers.map { it.trim() }.filter { it.isNotBlank() }.distinct()
            if (name.isBlank() || nums.isEmpty()) null else SyncedContact(c.id.trim(), name, nums)
        }
        synchronized(syncedFileLock) {
            syncedContactList.clear()
            syncedContactList.addAll(clean)
        }
        val activeCallNumbers = runCatching {
            buildSet {
                com.ilkay.redmigateway.telecom.CallManager.currentPhoneNumber?.takeIf { it.isNotBlank() }?.let { add(it) }
                com.ilkay.redmigateway.telecom.CallManager.waitingNumber?.takeIf { it.isNotBlank() }?.let { add(it) }
                com.ilkay.redmigateway.telecom.CallManager.secondaryCallInfo()?.number?.takeIf { it.isNotBlank() }?.let { add(it) }
            }
        }.getOrDefault(emptySet())
        val changedActive = applySyncedContactsToCache(clean, cache, activeCallNumbers)
        for ((num, name) in changedActive) {
            for (listener in listeners) {
                runCatching { listener.onContactResolved(num, name) }
            }
        }
        val appContext = context.applicationContext
        Thread({
            persistSyncedContactsToDisk(appContext, clean)
            notifyContactsChanged()
            upsertSyncedContactsToSystem(appContext, clean)
        }, "ContactResolver-IphoneSync").start()
    }

    /**
     * Records a contact created or edited locally on the Redmi into the immediate cache + overlay
     * file so UI updates instantly even before ContactsContract's ContentObserver fires.
     */
    fun saveLocalContact(context: Context, name: String, number: String, originalNumber: String? = null) {
        val cleanName = name.trim()
        val cleanNumber = number.trim()
        if (cleanName.isBlank() || cleanNumber.isBlank()) return
        val norm = normalize(cleanNumber)
        val origNorm = originalNumber?.trim()?.takeIf { it.isNotBlank() }?.let(::normalize)?.takeIf { it.isNotBlank() }
        if (origNorm != null && origNorm != norm) {
            cache.remove(origNorm)
        }
        if (norm.isNotBlank()) cache[norm] = cleanName
        val updated = synchronized(syncedFileLock) {
            val list = updateSyncedListForLocalSave(syncedContactList, cleanName, cleanNumber, originalNumber)
            syncedContactList.clear()
            syncedContactList.addAll(list)
            list
        }
        for (listener in listeners) {
            runCatching { listener.onContactResolved(cleanNumber, cleanName) }
        }
        notifyContactsChanged()
        val appContext = context.applicationContext
        Thread({
            persistSyncedContactsToDisk(appContext, updated)
        }, "ContactResolver-LocalSave").start()
    }

    /**
     * Queues a locally saved/edited Redmi contact for delivery to the paired iPhone via
     * `contact_upsert`, persisting atomically in `filesDir/pending_ios_contacts.json`.
     */
    fun enqueuePendingIosContact(
        context: Context,
        name: String,
        numbers: List<String>,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val cleanName = name.trim().take(160)
        val cleanNums = numbers.map { it.trim().take(64) }.filter { it.isNotBlank() }.distinct()
        if (cleanName.isBlank() || cleanNums.isEmpty()) return
        val primaryNorm = normalize(cleanNums.first())
        if (primaryNorm.isBlank()) return
        val item = PendingIosContact(
            id = "redmi_$primaryNorm",
            name = cleanName,
            numbers = cleanNums,
            updatedAt = nowMs,
        )
        enqueuePendingIosContactToDir(context.applicationContext.filesDir, item)
        GatewayWebSocketServer.flushPendingIosContacts()
    }

    fun peekPendingIosContacts(context: Context, limit: Int = CONTACT_UPSERT_BATCH_LIMIT): List<PendingIosContact> =
        peekPendingIosContactsFromDir(context.applicationContext.filesDir, limit)

    /**
     * Removes only items whose `updatedAt <= ackedUpdatedAt`, preserving concurrent newer edits.
     * Returns the number of items still pending in the queue.
     */
    fun ackPendingIosContacts(context: Context, ackedUpdatedAtById: Map<String, Long>): Int =
        ackPendingIosContactsInDir(context.applicationContext.filesDir, ackedUpdatedAtById)

    internal fun enqueuePendingIosContactToDir(filesDir: File, item: PendingIosContact): List<PendingIosContact> =
        synchronized(pendingIosLock) {
            val current = readPendingIosLocked(filesDir)
            val merged = mergePendingIosContact(current, item)
            writePendingIosLocked(filesDir, merged)
            merged
        }

    internal fun peekPendingIosContactsFromDir(filesDir: File, limit: Int = CONTACT_UPSERT_BATCH_LIMIT): List<PendingIosContact> =
        synchronized(pendingIosLock) {
            if (limit <= 0) return emptyList()
            readPendingIosLocked(filesDir).take(limit)
        }

    internal fun ackPendingIosContactsInDir(filesDir: File, ackedUpdatedAtById: Map<String, Long>): Int =
        synchronized(pendingIosLock) {
            if (ackedUpdatedAtById.isEmpty()) return readPendingIosLocked(filesDir).size
            val current = readPendingIosLocked(filesDir)
            val remaining = current.filter { item ->
                val ackedAt = ackedUpdatedAtById[item.id]
                ackedAt == null || item.updatedAt > ackedAt
            }
            if (remaining.size != current.size) {
                writePendingIosLocked(filesDir, remaining)
            }
            remaining.size
        }

    private fun readPendingIosLocked(filesDir: File): List<PendingIosContact> {
        val file = File(filesDir, PENDING_IOS_CONTACTS_FILE)
        if (!file.exists()) return emptyList()
        return runCatching { decodePendingIosContacts(file.readText(Charsets.UTF_8)) }.getOrDefault(emptyList())
    }

    private fun writePendingIosLocked(filesDir: File, items: List<PendingIosContact>) {
        runCatching {
            val target = File(filesDir, PENDING_IOS_CONTACTS_FILE)
            if (items.isEmpty()) {
                if (target.exists()) target.delete()
                return
            }
            val encoded = encodePendingIosContacts(items)
            val tmp = File(filesDir, "$PENDING_IOS_CONTACTS_FILE.tmp")
            tmp.writeText(encoded, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(encoded, Charsets.UTF_8)
                tmp.delete()
            }
        }.onFailure { Log.w(TAG, "Could not persist pending iOS contacts: ${it.message}") }
    }

    private fun upsertSyncedContactsToSystem(context: Context, contacts: List<SyncedContact>) {
        if (contacts.isEmpty()) return
        if (context.checkSelfPermission(android.Manifest.permission.WRITE_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            Log.i(TAG, "WRITE_CONTACTS not granted; synced contacts kept in Tier 1 local store")
            return
        }
        synchronized(syncLock) {
            runCatching {
                val resolver = context.contentResolver
                val rawSourceById = HashMap<Long, String?>()
                val rawDisplayNameById = HashMap<Long, String>()
                val existingSyncedRawBySourceId = HashMap<String, Pair<Long, String>>()

                resolver.query(
                    RawContacts.CONTENT_URI,
                    arrayOf(RawContacts._ID, RawContacts.SOURCE_ID, RawContacts.DISPLAY_NAME_PRIMARY),
                    "${RawContacts.DELETED} = 0",
                    null,
                    null
                )?.use { c ->
                    while (c.moveToNext()) {
                        val rawId = c.getLong(0)
                        val sourceId = c.getString(1)
                        val displayName = c.getString(2).orEmpty()
                        rawSourceById[rawId] = sourceId
                        rawDisplayNameById[rawId] = displayName
                        if (sourceId != null && sourceId.startsWith(RG_IOS_SOURCE_PREFIX)) {
                            existingSyncedRawBySourceId[sourceId] = rawId to displayName
                        }
                    }
                }

                val existingPhones = ArrayList<ExistingPhoneRow>()
                resolver.query(
                    Phone.CONTENT_URI,
                    arrayOf(Phone.RAW_CONTACT_ID, Phone.DISPLAY_NAME, Phone.NUMBER),
                    null,
                    null,
                    null
                )?.use { c ->
                    while (c.moveToNext()) {
                        val rawId = c.getLong(0)
                        val displayName = c.getString(1) ?: rawDisplayNameById[rawId].orEmpty()
                        val number = c.getString(2) ?: continue
                        val norm = normalize(number)
                        if (norm.isNotBlank()) {
                            existingPhones.add(
                                ExistingPhoneRow(
                                    rawContactId = rawId,
                                    displayName = displayName,
                                    sourceId = rawSourceById[rawId],
                                    normalizedNumber = norm,
                                )
                            )
                        }
                    }
                }

                val actions = planSafeContactsUpsert(
                    synced = contacts,
                    existingPhones = existingPhones,
                    existingSyncedRawBySourceId = existingSyncedRawBySourceId,
                )
                if (actions.isEmpty()) {
                    Log.i(TAG, "ContactsContract already up to date with synced iPhone contacts")
                    return@runCatching
                }

                val batch = ArrayList<ContentProviderOperation>()
                var pendingUnits = 0
                var appliedUnits = 0
                fun flush() {
                    if (batch.isEmpty()) return
                    runCatching {
                        resolver.applyBatch(ContactsContract.AUTHORITY, batch)
                        appliedUnits += pendingUnits
                    }.onFailure { e ->
                        Log.w(TAG, "ContactsContract upsert batch failed: ${e.message}")
                    }
                    batch.clear()
                    pendingUnits = 0
                }

                for (action in actions) {
                    when (action) {
                        is ContactUpsertAction.InsertNew -> {
                            val rawIdx = batch.size
                            batch.add(
                                ContentProviderOperation.newInsert(RawContacts.CONTENT_URI)
                                    .withValue(RawContacts.ACCOUNT_TYPE, null)
                                    .withValue(RawContacts.ACCOUNT_NAME, null)
                                    .withValue(RawContacts.SOURCE_ID, action.sourceId)
                                    .build()
                            )
                            batch.add(
                                ContentProviderOperation.newInsert(Data.CONTENT_URI)
                                    .withValueBackReference(Data.RAW_CONTACT_ID, rawIdx)
                                    .withValue(Data.MIMETYPE, StructuredName.CONTENT_ITEM_TYPE)
                                    .withValue(StructuredName.DISPLAY_NAME, action.name)
                                    .build()
                            )
                            for (num in action.numbers) {
                                batch.add(
                                    ContentProviderOperation.newInsert(Data.CONTENT_URI)
                                        .withValueBackReference(Data.RAW_CONTACT_ID, rawIdx)
                                        .withValue(Data.MIMETYPE, Phone.CONTENT_ITEM_TYPE)
                                        .withValue(Phone.NUMBER, num)
                                        .withValue(Phone.TYPE, Phone.TYPE_MOBILE)
                                        .build()
                                )
                            }
                        }
                        is ContactUpsertAction.UpdateExisting -> {
                            if (action.newName != null) {
                                batch.add(
                                    ContentProviderOperation.newUpdate(Data.CONTENT_URI)
                                        .withSelection(
                                            "${Data.RAW_CONTACT_ID} = ? AND ${Data.MIMETYPE} = ?",
                                            arrayOf(action.rawContactId.toString(), StructuredName.CONTENT_ITEM_TYPE)
                                        )
                                        .withValue(StructuredName.DISPLAY_NAME, action.newName)
                                        .build()
                                )
                            }
                            for (num in action.numbersToAdd) {
                                batch.add(
                                    ContentProviderOperation.newInsert(Data.CONTENT_URI)
                                        .withValue(Data.RAW_CONTACT_ID, action.rawContactId)
                                        .withValue(Data.MIMETYPE, Phone.CONTENT_ITEM_TYPE)
                                        .withValue(Phone.NUMBER, num)
                                        .withValue(Phone.TYPE, Phone.TYPE_MOBILE)
                                        .build()
                                )
                            }
                        }
                    }
                    pendingUnits++
                    if (pendingUnits >= UPSERT_BATCH_SIZE) flush()
                }
                flush()
                Log.i(TAG, "Safe additive upsert applied $appliedUnits contact action(s) to ContactsContract")
                notifyContactsChanged()
            }.onFailure { e ->
                Log.w(TAG, "Error upserting synced contacts to ContactsContract: ${e.message}")
            }
        }
    }

    fun clear() {
        cache.clear()
        seedContactList.clear()
        syncedContactList.clear()
        isLoaded = false
        isSyncedToSystem = false
    }
}

/**
 * Updates [targetCache] from synced contacts and returns ONLY the `(number, name)` pairs whose
 * cached value actually changed AND whose normalized number matches one of [activeCallNumbers].
 * Avoids flooding CallActivity's UI thread with ~1,500 runnables during a full iPhone contact sync.
 */
internal fun applySyncedContactsToCache(
    clean: List<SyncedContact>,
    targetCache: MutableMap<String, String>,
    activeCallNumbers: Set<String>,
): List<Pair<String, String>> {
    val activeNorms = activeCallNumbers.mapNotNull { n -> ContactResolver.normalize(n).takeIf { it.isNotBlank() } }.toSet()
    val toNotify = ArrayList<Pair<String, String>>()
    for (contact in clean) {
        for (num in contact.numbers) {
            val norm = ContactResolver.normalize(num)
            if (norm.isNotBlank()) {
                val previous = targetCache.put(norm, contact.name)
                if (previous != contact.name && norm in activeNorms) {
                    toNotify.add(num to contact.name)
                }
            }
        }
    }
    return toNotify
}

/**
 * Updates the in-memory synced contact overlay in-place when editing a contact's name or phone
 * number, removing the stale [originalNumber] so no duplicate row remains.
 */
internal fun updateSyncedListForLocalSave(
    current: List<SyncedContact>,
    cleanName: String,
    cleanNumber: String,
    originalNumber: String?,
): List<SyncedContact> {
    val norm = ContactResolver.normalize(cleanNumber)
    val origNorm = originalNumber?.trim()?.takeIf { it.isNotBlank() }
        ?.let(ContactResolver::normalize)?.takeIf { it.isNotBlank() }
    val list = current.toMutableList()
    val origIdx = if (origNorm != null && origNorm != norm) {
        list.indexOfFirst { c -> c.numbers.any { ContactResolver.normalize(it) == origNorm } }
    } else -1
    val newIdx = list.indexOfFirst { c -> c.numbers.any { ContactResolver.normalize(it) == norm } }

    when {
        origIdx >= 0 -> {
            val old = list[origIdx]
            val replacedNumbers = old.numbers
                .map { if (ContactResolver.normalize(it) == origNorm) cleanNumber else it }
                .distinctBy { ContactResolver.normalize(it) }
            val newId = if (old.id == "local_$origNorm") "local_$norm" else old.id
            list[origIdx] = old.copy(id = newId, name = cleanName, numbers = replacedNumbers)
            if (newIdx >= 0 && newIdx != origIdx) {
                list.removeAt(newIdx)
            }
        }
        newIdx >= 0 -> {
            val old = list[newIdx]
            val replacedNumbers = old.numbers
                .map { if (ContactResolver.normalize(it) == norm) cleanNumber else it }
                .distinctBy { ContactResolver.normalize(it) }
            list[newIdx] = old.copy(name = cleanName, numbers = replacedNumbers)
        }
        else -> {
            list.add(SyncedContact(id = "local_$norm", name = cleanName, numbers = listOf(cleanNumber)))
        }
    }
    return list
}
