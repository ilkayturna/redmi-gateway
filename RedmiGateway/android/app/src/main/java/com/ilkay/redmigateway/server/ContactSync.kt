package com.ilkay.redmigateway.server

import org.json.JSONArray
import org.json.JSONObject

/** A contact mirrored from the paired iPhone (or saved locally on the Redmi). */
data class SyncedContact(
    val id: String,
    val name: String,
    val numbers: List<String>,
)

/** Tag prefix placed in Android `RawContacts.SOURCE_ID` so synced iPhone contacts stay isolated. */
internal const val RG_IOS_SOURCE_PREFIX = "rg_ios:"

/**
 * Buffers chunked `contacts_sync` protocol frames from the paired iPhone until all parts arrive.
 *
 * Inbound WebSocket frames are capped at 16 KB, so the iPhone splits its address book into <=7.5 KB
 * chunks (`part` 0..`parts`-1, max 200 parts) under a single `syncId`. Incomplete buffers are
 * discarded when a newer `syncId` starts or when the connection closes.
 */
internal class ContactSyncBuffer {
    companion object {
        const val MAX_PARTS = 200
        private const val MAX_NUMBERS_PER_CONTACT = 20
    }

    sealed class PartResult {
        object Buffered : PartResult()
        data class Complete(val syncId: String, val digest: String, val contacts: List<SyncedContact>) : PartResult()
        data class Invalid(val error: String) : PartResult()
    }

    private var activeSyncId: String? = null
    private var activeDigest: String = ""
    private var expectedParts: Int = 0
    private val receivedParts = HashMap<Int, List<SyncedContact>>()

    @Synchronized
    fun accept(json: JSONObject): PartResult {
        val syncId = json.optString("syncId").trim()
        if (syncId.isBlank() || syncId.length > 64) return PartResult.Invalid("bad_sync_id")
        val parts = json.optInt("parts", 0)
        if (parts !in 1..MAX_PARTS) return PartResult.Invalid("bad_parts")
        val part = json.optInt("part", -1)
        if (part !in 0 until parts) return PartResult.Invalid("bad_part")
        val itemsArray = json.optJSONArray("items") ?: return PartResult.Invalid("missing_items")
        val digest = json.optString("digest").trim().take(64)

        if (activeSyncId != syncId) {
            activeSyncId = syncId
            activeDigest = digest
            expectedParts = parts
            receivedParts.clear()
        } else if (expectedParts != parts) {
            return PartResult.Invalid("parts_mismatch")
        }

        val parsed = ArrayList<SyncedContact>(itemsArray.length())
        for (i in 0 until itemsArray.length()) {
            val obj = itemsArray.optJSONObject(i) ?: continue
            val name = obj.optString("name").trim().take(160)
            if (name.isBlank()) continue
            val numbersArr = obj.optJSONArray("numbers") ?: continue
            val numbers = ArrayList<String>(minOf(numbersArr.length(), MAX_NUMBERS_PER_CONTACT))
            for (j in 0 until minOf(numbersArr.length(), MAX_NUMBERS_PER_CONTACT)) {
                val raw = numbersArr.optString(j).trim().take(64)
                if (raw.isNotBlank()) numbers.add(raw)
            }
            if (numbers.isEmpty()) continue
            val id = obj.optString("id").trim().take(128)
            parsed.add(SyncedContact(id = id, name = name, numbers = numbers))
        }

        receivedParts[part] = parsed
        if (receivedParts.size < expectedParts) return PartResult.Buffered

        val assembled = ArrayList<SyncedContact>()
        for (idx in 0 until expectedParts) {
            receivedParts[idx]?.let { assembled.addAll(it) }
        }
        val doneDigest = activeDigest
        clear()
        return PartResult.Complete(syncId = syncId, digest = doneDigest, contacts = assembled)
    }

    @Synchronized
    fun clear() {
        activeSyncId = null
        activeDigest = ""
        expectedParts = 0
        receivedParts.clear()
    }
}

/** Ack frame for one `contacts_sync` chunk matching iOS `AckMessage` expectations. */
internal fun contactsSyncAck(syncId: String, part: Int, success: Boolean, error: String? = null): JSONObject =
    JSONObject()
        .put("type", "ack")
        .put("action", "contacts_sync")
        .put("syncId", syncId)
        .put("part", part)
        .put("success", success)
        .apply { if (error != null) put("error", error) }

/** Serializes synced contacts for atomic persistence in `filesDir/iphone_contacts.json`. */
internal fun encodeSyncedContacts(contacts: List<SyncedContact>): String {
    val array = JSONArray()
    for (c in contacts) {
        if (c.name.isBlank() || c.numbers.isEmpty()) continue
        val nums = JSONArray()
        c.numbers.forEach { nums.put(it) }
        array.put(
            JSONObject()
                .put("id", c.id)
                .put("name", c.name)
                .put("numbers", nums)
        )
    }
    return JSONObject().put("v", 1).put("items", array).toString()
}

/** Deserializes `filesDir/iphone_contacts.json`; returns empty list on malformed input. */
internal fun decodeSyncedContacts(raw: String): List<SyncedContact> = runCatching {
    val root = JSONObject(raw)
    val items = root.optJSONArray("items") ?: return emptyList()
    val result = ArrayList<SyncedContact>(items.length())
    for (i in 0 until items.length()) {
        val obj = items.optJSONObject(i) ?: continue
        val name = obj.optString("name").trim()
        if (name.isBlank()) continue
        val numsArr = obj.optJSONArray("numbers") ?: continue
        val nums = ArrayList<String>(numsArr.length())
        for (j in 0 until numsArr.length()) {
            val n = numsArr.optString(j).trim()
            if (n.isNotBlank()) nums.add(n)
        }
        if (nums.isEmpty()) continue
        result.add(SyncedContact(id = obj.optString("id").trim(), name = name, numbers = nums))
    }
    result
}.getOrDefault(emptyList())

/** Existing phone row read from Android `ContactsContract` for safe additive upsert planning. */
internal data class ExistingPhoneRow(
    val rawContactId: Long,
    val displayName: String,
    val sourceId: String?,
    val normalizedNumber: String,
)

/** Additive-only write actions into Android `ContactsContract` (never deletes existing contacts). */
internal sealed class ContactUpsertAction {
    data class InsertNew(val sourceId: String, val name: String, val numbers: List<String>) : ContactUpsertAction()
    data class UpdateExisting(val rawContactId: Long, val newName: String?, val numbersToAdd: List<String>) : ContactUpsertAction()
}

/**
 * Plans safe, additive `ContactsContract` writes for synced iPhone contacts:
 * - Never deletes any existing Android contact.
 * - Never duplicates or overwrites a non-`rg_ios:` contact whose normalized phone number already exists.
 * - Updates display name / adds new phone numbers for an already-synced `rg_ios:<id>` RawContact.
 */
internal fun planSafeContactsUpsert(
    synced: List<SyncedContact>,
    existingPhones: List<ExistingPhoneRow>,
    existingSyncedRawBySourceId: Map<String, Pair<Long, String>>,
    normalize: (String) -> String = ContactResolver::normalize,
): List<ContactUpsertAction> {
    val nonSyncedNumbers = HashSet<String>()
    val phonesByRawId = HashMap<Long, MutableSet<String>>()
    for (row in existingPhones) {
        if (row.normalizedNumber.isBlank()) continue
        val isManaged = row.sourceId?.startsWith(RG_IOS_SOURCE_PREFIX) == true
        if (!isManaged) {
            nonSyncedNumbers.add(row.normalizedNumber)
        }
        phonesByRawId.computeIfAbsent(row.rawContactId) { HashSet() }.add(row.normalizedNumber)
    }

    val plannedNewNumbers = HashSet<String>()
    val seenSourceIds = HashSet<String>()
    val actions = ArrayList<ContactUpsertAction>()

    for (contact in synced) {
        val name = contact.name.trim()
        if (name.isBlank()) continue
        val distinctNums = contact.numbers
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinctBy { normalize(it) }
        if (distinctNums.isEmpty()) continue

        val keySuffix = contact.id.trim().ifBlank { normalize(distinctNums.first()) }
        if (keySuffix.isBlank()) continue
        val sourceId = "$RG_IOS_SOURCE_PREFIX$keySuffix"
        if (!seenSourceIds.add(sourceId)) continue

        val existing = existingSyncedRawBySourceId[sourceId]
        if (existing != null) {
            val (rawId, currentName) = existing
            val existingForRaw = phonesByRawId[rawId].orEmpty()
            val toAdd = distinctNums.filter { num ->
                val norm = normalize(num)
                norm.isNotBlank() &&
                    norm !in nonSyncedNumbers &&
                    norm !in existingForRaw &&
                    plannedNewNumbers.add(norm)
            }
            val newName = if (currentName != name) name else null
            if (newName != null || toAdd.isNotEmpty()) {
                actions.add(ContactUpsertAction.UpdateExisting(rawId, newName, toAdd))
            }
        } else {
            val toInsert = distinctNums.filter { num ->
                val norm = normalize(num)
                norm.isNotBlank() &&
                    norm !in nonSyncedNumbers &&
                    plannedNewNumbers.add(norm)
            }
            if (toInsert.isNotEmpty()) {
                actions.add(ContactUpsertAction.InsertNew(sourceId, name, toInsert))
            }
        }
    }
    return actions
}

/** Pure contact row used when merging ContactsContract + synced iPhone + seed contacts. */
internal data class MergedContactRow(
    val name: String,
    val number: String,
    val label: String,
    val photo: String? = null,
    val rawContactId: Long? = null,
)

/**
 * Merges ContactsContract rows, synced iPhone contacts, and bundled seed contacts with strict
 * precedence: system > synced iPhone > seed, deduplicated by [keyOf].
 */
internal fun mergeContactRows(
    system: List<MergedContactRow>,
    synced: List<SyncedContact>,
    seed: List<ContactResolver.SeedContact>,
    keyOf: (String) -> String,
): List<MergedContactRow> {
    val rows = ArrayList<MergedContactRow>(system.size + synced.size)
    val seenKeys = HashSet<String>()
    for (p in system) {
        rows.add(p)
        seenKeys.add(keyOf(p.number))
    }
    for (c in synced) {
        for (num in c.numbers) {
            if (seenKeys.add(keyOf(num))) {
                rows.add(MergedContactRow(name = c.name, number = num, label = "iPhone"))
            }
        }
    }
    for (s in seed) {
        for (num in s.numbers) {
            if (seenKeys.add(keyOf(num))) {
                rows.add(MergedContactRow(name = s.name, number = num, label = "Rehber"))
            }
        }
    }
    return rows.distinctBy { keyOf(it.number) + "|" + it.name }
}

/** A contact created or edited on the Redmi queued for upsert onto the paired iPhone. */
data class PendingIosContact(
    val id: String,
    val name: String,
    val numbers: List<String>,
    val updatedAt: Long,
)

internal const val MAX_PENDING_IOS_CONTACTS = 200
internal const val CONTACT_UPSERT_BATCH_LIMIT = 25
internal const val CONTACT_UPSERT_MAX_FRAME_BYTES = 12_000

/** Serializes queued Redmi->iPhone contact upserts for atomic disk persistence. */
internal fun encodePendingIosContacts(items: List<PendingIosContact>): String {
    val array = JSONArray()
    for (item in items) {
        val cleanName = item.name.trim().take(160)
        val cleanNums = item.numbers.map { it.trim().take(64) }.filter { it.isNotBlank() }.distinct()
        if (item.id.isBlank() || cleanName.isBlank() || cleanNums.isEmpty()) continue
        val nums = JSONArray()
        cleanNums.forEach { nums.put(it) }
        array.put(
            JSONObject()
                .put("id", item.id.trim().take(128))
                .put("name", cleanName)
                .put("numbers", nums)
                .put("updatedAt", item.updatedAt)
        )
    }
    return JSONObject().put("v", 1).put("items", array).toString()
}

/** Deserializes `filesDir/pending_ios_contacts.json`; returns empty list on malformed input. */
internal fun decodePendingIosContacts(raw: String): List<PendingIosContact> = runCatching {
    val root = JSONObject(raw)
    val items = root.optJSONArray("items") ?: return emptyList()
    val result = ArrayList<PendingIosContact>(items.length())
    for (i in 0 until items.length()) {
        val obj = items.optJSONObject(i) ?: continue
        val id = obj.optString("id").trim().take(128)
        val name = obj.optString("name").trim().take(160)
        if (id.isBlank() || name.isBlank()) continue
        val numsArr = obj.optJSONArray("numbers") ?: continue
        val nums = ArrayList<String>(numsArr.length())
        for (j in 0 until numsArr.length()) {
            val n = numsArr.optString(j).trim().take(64)
            if (n.isNotBlank()) nums.add(n)
        }
        if (nums.isEmpty()) continue
        val updatedAt = obj.optLong("updatedAt", 0L)
        result.add(PendingIosContact(id = id, name = name, numbers = nums, updatedAt = updatedAt))
    }
    result
}.getOrDefault(emptyList())

/**
 * Coalesces [incoming] into [existing] by matching `id` or normalized primary phone number,
 * keeping the newest `updatedAt` and capping total queued items at [maxItems] newest entries.
 */
internal fun mergePendingIosContact(
    existing: List<PendingIosContact>,
    incoming: PendingIosContact,
    normalize: (String) -> String = ContactResolver::normalize,
    maxItems: Int = MAX_PENDING_IOS_CONTACTS,
): List<PendingIosContact> {
    val cleanId = incoming.id.trim().take(128)
    val cleanName = incoming.name.trim().take(160)
    val cleanNums = incoming.numbers.map { it.trim().take(64) }.filter { it.isNotBlank() }.distinct()
    if (cleanId.isBlank() || cleanName.isBlank() || cleanNums.isEmpty()) return existing
    val incomingPrimaryNorm = normalize(cleanNums.first())
    val normalizedIncoming = PendingIosContact(
        id = cleanId,
        name = cleanName,
        numbers = cleanNums,
        updatedAt = incoming.updatedAt,
    )

    val retained = ArrayList<PendingIosContact>(existing.size + 1)
    var winner = normalizedIncoming
    for (item in existing) {
        val itemPrimaryNorm = item.numbers.firstOrNull()?.let { normalize(it) }.orEmpty()
        val sameContact = item.id == cleanId ||
            (incomingPrimaryNorm.isNotBlank() && itemPrimaryNorm == incomingPrimaryNorm)
        if (sameContact) {
            if (item.updatedAt > winner.updatedAt) {
                winner = item
            }
        } else {
            retained.add(item)
        }
    }
    retained.add(winner)
    return if (retained.size <= maxItems) {
        retained
    } else {
        retained.sortedByDescending { it.updatedAt }.take(maxItems).sortedBy { it.updatedAt }
    }
}

/**
 * Picks the prefix of [items] that fits within [maxItems] (<=25) and [maxBytes] (<12 KB) when
 * serialized as a `contact_upsert` WebSocket frame.
 */
internal fun selectContactUpsertBatch(
    syncId: String,
    items: List<PendingIosContact>,
    maxItems: Int = CONTACT_UPSERT_BATCH_LIMIT,
    maxBytes: Int = CONTACT_UPSERT_MAX_FRAME_BYTES,
): List<PendingIosContact> {
    if (items.isEmpty() || maxItems <= 0) return emptyList()
    val candidate = items.take(maxItems)
    val chosen = ArrayList<PendingIosContact>(candidate.size)
    val arr = JSONArray()
    for (item in candidate) {
        val obj = JSONObject()
            .put("id", item.id)
            .put("name", item.name)
            .put("numbers", JSONArray(item.numbers))
        arr.put(obj)
        val probe = JSONObject()
            .put("type", "contact_upsert")
            .put("syncId", syncId)
            .put("items", arr)
        val sizeBytes = probe.toString().toByteArray(Charsets.UTF_8).size
        if (sizeBytes >= maxBytes && chosen.isNotEmpty()) {
            break
        }
        chosen.add(item)
    }
    return chosen
}

/** Builds a `contact_upsert` frame (<=25 items, <12 KB) for delivery to the paired iPhone. */
internal fun buildContactUpsertFrame(syncId: String, items: List<PendingIosContact>): JSONObject {
    val batch = selectContactUpsertBatch(syncId, items)
    val arr = JSONArray()
    for (item in batch) {
        arr.put(
            JSONObject()
                .put("id", item.id)
                .put("name", item.name)
                .put("numbers", JSONArray(item.numbers))
        )
    }
    return JSONObject()
        .put("type", "contact_upsert")
        .put("syncId", syncId)
        .put("items", arr)
}
