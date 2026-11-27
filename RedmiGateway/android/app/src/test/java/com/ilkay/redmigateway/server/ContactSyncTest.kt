package com.ilkay.redmigateway.server

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContactSyncTest {

    private fun partFrame(
        syncId: String,
        digest: String,
        part: Int,
        parts: Int,
        items: List<Triple<String, String, List<String>>>,
    ): JSONObject {
        val arr = JSONArray()
        for ((id, name, nums) in items) {
            arr.put(
                JSONObject()
                    .put("id", id)
                    .put("name", name)
                    .put("numbers", JSONArray(nums))
            )
        }
        return JSONObject()
            .put("type", "contacts_sync")
            .put("syncId", syncId)
            .put("digest", digest)
            .put("part", part)
            .put("parts", parts)
            .put("items", arr)
    }

    @Test
    fun buffersMultiPartSyncAndCompletesInPartOrder() {
        val buffer = ContactSyncBuffer()
        val p1 = buffer.accept(
            partFrame("sync-1", "deadbeef01234567", part = 1, parts = 2, listOf(Triple("id2", "Mehmet", listOf("+905331112233"))))
        )
        assertTrue(p1 is ContactSyncBuffer.PartResult.Buffered)

        val p0 = buffer.accept(
            partFrame("sync-1", "deadbeef01234567", part = 0, parts = 2, listOf(Triple("id1", "Ayşe", listOf("05321234567"))))
        )
        assertTrue(p0 is ContactSyncBuffer.PartResult.Complete)
        val complete = p0 as ContactSyncBuffer.PartResult.Complete
        assertEquals("sync-1", complete.syncId)
        assertEquals("deadbeef01234567", complete.digest)
        assertEquals(listOf("Ayşe", "Mehmet"), complete.contacts.map { it.name })
    }

    @Test
    fun rejectsMalformedChunksAndPartsOutOfRange() {
        val buffer = ContactSyncBuffer()
        assertTrue(buffer.accept(partFrame("", "abc", 0, 1, emptyList())) is ContactSyncBuffer.PartResult.Invalid)
        assertTrue(buffer.accept(partFrame("s1", "abc", 0, 0, emptyList())) is ContactSyncBuffer.PartResult.Invalid)
        assertTrue(buffer.accept(partFrame("s1", "abc", 0, 201, emptyList())) is ContactSyncBuffer.PartResult.Invalid)
        assertTrue(buffer.accept(partFrame("s1", "abc", 2, 2, emptyList())) is ContactSyncBuffer.PartResult.Invalid)
        assertTrue(buffer.accept(JSONObject().put("type", "contacts_sync").put("syncId", "s1").put("part", 0).put("parts", 1)) is ContactSyncBuffer.PartResult.Invalid)
    }

    @Test
    fun newSyncIdOrClearDiscardsIncompleteBuffer() {
        val buffer = ContactSyncBuffer()
        assertTrue(buffer.accept(partFrame("old", "d1", 0, 3, listOf(Triple("1", "Old", listOf("05551112233"))))) is ContactSyncBuffer.PartResult.Buffered)

        // New syncId resets buffer cleanly
        val done = buffer.accept(partFrame("new", "d2", 0, 1, listOf(Triple("2", "New", listOf("05559998877")))))
        assertTrue(done is ContactSyncBuffer.PartResult.Complete)
        assertEquals(listOf("New"), (done as ContactSyncBuffer.PartResult.Complete).contacts.map { it.name })

        // Disconnect clear() drops partial sync
        assertTrue(buffer.accept(partFrame("half", "d3", 0, 2, listOf(Triple("3", "Half", listOf("05550001122"))))) is ContactSyncBuffer.PartResult.Buffered)
        buffer.clear()
        assertTrue(buffer.accept(partFrame("half", "d3", 1, 2, listOf(Triple("4", "Half2", listOf("05550001123"))))) is ContactSyncBuffer.PartResult.Buffered)
    }

    @Test
    fun contactsSyncAckMatchesIosWireContract() {
        val ok = contactsSyncAck("sync-42", 3, success = true)
        assertEquals("ack", ok.getString("type"))
        assertEquals("contacts_sync", ok.getString("action"))
        assertEquals("sync-42", ok.getString("syncId"))
        assertEquals(3, ok.getInt("part"))
        assertTrue(ok.getBoolean("success"))
        assertFalse(ok.has("error"))

        val err = contactsSyncAck("sync-42", 3, success = false, error = "bad_part")
        assertFalse(err.getBoolean("success"))
        assertEquals("bad_part", err.getString("error"))
    }

    @Test
    fun encodeAndDecodeSyncedContactsRoundTripsCleanly() {
        val contacts = listOf(
            SyncedContact("cn-1", "İlkay Turna", listOf("+90 532 123 45 67", "05329876543")),
            SyncedContact("cn-2", "Şule Öztürk", listOf("+905421112233")),
        )
        val encoded = encodeSyncedContacts(contacts)
        val decoded = decodeSyncedContacts(encoded)
        assertEquals(contacts, decoded)
        assertEquals(emptyList<SyncedContact>(), decodeSyncedContacts("not-json"))
    }

    @Test
    fun mergePrecedenceSystemBeatsSyncedBeatsSeedAndDedupesByKey() {
        val system = listOf(MergedContactRow("System Ali", "+90 532 111 22 33", "Cep", rawContactId = 10L))
        val synced = listOf(
            SyncedContact("c1", "iPhone Ali", listOf("05321112233")),
            SyncedContact("c2", "iPhone Veli", listOf("+905334445566")),
        )
        val seed = listOf(
            ContactResolver.SeedContact("Seed Veli", listOf("05334445566")),
            ContactResolver.SeedContact("Seed Zeynep", listOf("05347778899")),
        )
        val merged = mergeContactRows(system, synced, seed) { ContactResolver.normalize(it) }
        assertEquals(listOf("System Ali", "iPhone Veli", "Seed Zeynep"), merged.map { it.name })
        assertEquals(10L, merged[0].rawContactId)
    }

    @Test
    fun safeUpsertNeverOverwritesLocalContactsAndUpdatesManagedOnes() {
        val existingPhones = listOf(
            // User's own Google/local contact (NOT rg_ios:) -> must NOT be duplicated or overwritten
            ExistingPhoneRow(rawContactId = 1L, displayName = "Local Hasan", sourceId = null, normalizedNumber = "5321112233"),
            // Previously synced rg_ios contact -> can be updated cleanly
            ExistingPhoneRow(rawContactId = 2L, displayName = "Eski İsim", sourceId = "rg_ios:cn-2", normalizedNumber = "5334445566"),
        )
        val existingSynced = mapOf("rg_ios:cn-2" to (2L to "Eski İsim"))
        val synced = listOf(
            SyncedContact("cn-1", "iPhone Hasan", listOf("+90 532 111 22 33")),
            SyncedContact("cn-2", "Yeni İsim", listOf("05334445566", "05339990000")),
            SyncedContact("cn-3", "Yeni Kişi", listOf("05351234567")),
        )

        val actions = planSafeContactsUpsert(synced, existingPhones, existingSynced)
        assertEquals(2, actions.size)

        val update = actions[0] as ContactUpsertAction.UpdateExisting
        assertEquals(2L, update.rawContactId)
        assertEquals("Yeni İsim", update.newName)
        assertEquals(listOf("05339990000"), update.numbersToAdd)

        val insert = actions[1] as ContactUpsertAction.InsertNew
        assertEquals("rg_ios:cn-3", insert.sourceId)
        assertEquals("Yeni Kişi", insert.name)
        assertEquals(listOf("05351234567"), insert.numbers)
    }

    // ---- Redmi -> iPhone PendingIosContact queue, framing, VPN guard & Bug #1/#4 (v2.0.28) ----

    @Test
    fun pendingIosContactsEncodeDecodeMergeAndCapAt200() {
        val initial = listOf(
            PendingIosContact("redmi_5321112233", "Ali", listOf("+90 532 111 22 33"), updatedAt = 100L),
        )
        // Coalesce by normalized primary number with newer edit
        val merged1 = mergePendingIosContact(
            initial,
            PendingIosContact("other_id", "Ali Yeni", listOf("05321112233"), updatedAt = 200L),
        )
        assertEquals(1, merged1.size)
        assertEquals("Ali Yeni", merged1.single().name)
        assertEquals(200L, merged1.single().updatedAt)

        // Older edit must not overwrite newer one
        val mergedOlder = mergePendingIosContact(
            merged1,
            PendingIosContact("other_id", "Eski", listOf("05321112233"), updatedAt = 150L),
        )
        assertEquals("Ali Yeni", mergedOlder.single().name)

        // Round-trip serialization
        val raw = encodePendingIosContacts(merged1)
        assertEquals(merged1, decodePendingIosContacts(raw))
        assertEquals(emptyList<PendingIosContact>(), decodePendingIosContacts("{broken"))

        // Cap at 200 newest
        var queue = emptyList<PendingIosContact>()
        for (i in 1..215) {
            queue = mergePendingIosContact(
                queue,
                PendingIosContact("redmi_532000%04d".format(i), "Kişi $i", listOf("0532000%04d".format(i)), updatedAt = i.toLong()),
            )
        }
        assertEquals(MAX_PENDING_IOS_CONTACTS, queue.size)
        assertEquals(16L, queue.minOf { it.updatedAt })
        assertEquals(215L, queue.maxOf { it.updatedAt })
    }

    @Test
    fun buildContactUpsertFrameCapsBatchSizeAndBytes() {
        val items = (1..40).map { i ->
            PendingIosContact(
                id = "redmi_532000%04d".format(i),
                name = "Uzun İsimli Kişi $i " + "A".repeat(80),
                numbers = listOf("+90 532 000 %04d".format(i)),
                updatedAt = i.toLong(),
            )
        }
        val frame = buildContactUpsertFrame("sync-up-1", items)
        assertEquals("contact_upsert", frame.getString("type"))
        assertEquals("sync-up-1", frame.getString("syncId"))
        val arr = frame.getJSONArray("items")
        assertTrue("batch capped at <=25", arr.length() in 1..CONTACT_UPSERT_BATCH_LIMIT)
        val wireBytes = frame.toString().toByteArray(Charsets.UTF_8).size
        assertTrue("frame must stay <12KB (was $wireBytes)", wireBytes < CONTACT_UPSERT_MAX_FRAME_BYTES)

        // Very large items hit byte cap before 25 items (25 * ~700B > 12KB)
        val hugeItems = (1..25).map { i ->
            PendingIosContact(
                id = "redmi_533000%04d".format(i),
                name = "N".repeat(160),
                numbers = (1..20).map { j -> "+90 533 %03d %04d 0000 1111".format(j, i) },
                updatedAt = i.toLong(),
            )
        }
        val hugeFrame = buildContactUpsertFrame("sync-huge", hugeItems)
        val hugeBytes = hugeFrame.toString().toByteArray(Charsets.UTF_8).size
        assertTrue("huge batch must stay <12KB (was $hugeBytes)", hugeBytes < CONTACT_UPSERT_MAX_FRAME_BYTES)
        assertTrue("huge batch split below 25", hugeFrame.getJSONArray("items").length() < 25)
    }

    @Test
    fun atomicPendingQueueAckPreservesConcurrentNewerEdits() {
        val tmpDir = java.nio.file.Files.createTempDirectory("pending_ios_test").toFile()
        try {
            val c1 = PendingIosContact("redmi_5321112233", "Ayşe", listOf("05321112233"), updatedAt = 1_000L)
            val c2 = PendingIosContact("redmi_5334445566", "Veli", listOf("05334445566"), updatedAt = 1_000L)
            ContactResolver.enqueuePendingIosContactToDir(tmpDir, c1)
            ContactResolver.enqueuePendingIosContactToDir(tmpDir, c2)

            // Snapshot in-flight batch at updatedAt=1000
            val inFlight = ContactResolver.peekPendingIosContactsFromDir(tmpDir, 25).associate { it.id to it.updatedAt }
            assertEquals(2, inFlight.size)

            // Concurrent edit updates c2 while batch is in flight
            val c2Newer = PendingIosContact("redmi_5334445566", "Veli Güncel", listOf("05334445566"), updatedAt = 2_000L)
            ContactResolver.enqueuePendingIosContactToDir(tmpDir, c2Newer)

            // Ack of older batch drops c1 (1000 <= 1000) but KEEPS c2 (2000 > 1000)!
            val remaining = ContactResolver.ackPendingIosContactsInDir(tmpDir, inFlight)
            assertEquals(1, remaining)
            val left = ContactResolver.peekPendingIosContactsFromDir(tmpDir, 25)
            assertEquals(1, left.size)
            assertEquals("Veli Güncel", left.single().name)
            assertEquals(2_000L, left.single().updatedAt)

            // Ack of newer edit empties the queue
            assertEquals(0, ContactResolver.ackPendingIosContactsInDir(tmpDir, mapOf(c2Newer.id to 2_000L)))
            assertTrue(ContactResolver.peekPendingIosContactsFromDir(tmpDir, 25).isEmpty())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun isRemoteVpnIpDetectsCgnat10064Slash10Only() {
        assertTrue(isRemoteVpnIp("100.64.0.0"))
        assertTrue(isRemoteVpnIp("100.64.0.1"))
        assertTrue(isRemoteVpnIp("100.100.42.7"))
        assertTrue(isRemoteVpnIp("100.127.255.255"))
        assertTrue(isRemoteVpnIp("::ffff:100.88.1.2"))

        assertFalse(isRemoteVpnIp("100.63.255.255"))
        assertFalse(isRemoteVpnIp("100.128.0.0"))
        assertFalse(isRemoteVpnIp("192.168.1.100"))
        assertFalse(isRemoteVpnIp("192.168.43.10"))
        assertFalse(isRemoteVpnIp("10.0.0.5"))
        assertFalse(isRemoteVpnIp("172.20.10.2"))
        assertFalse(isRemoteVpnIp(null))
        assertFalse(isRemoteVpnIp(""))
        assertFalse(isRemoteVpnIp("unknown"))
        assertFalse(isRemoteVpnIp("100.64.0.999"))
    }

    @Test
    fun applySyncedContactsToCacheDoesNotFloodListenersForInactiveContacts() {
        val cache = HashMap<String, String>()
        cache["5321112233"] = "Unchanged Active"
        val contacts = (1..1_000).map { i ->
            SyncedContact("id_$i", "Kişi $i", listOf("0530000%04d".format(i)))
        } + listOf(
            SyncedContact("active_same", "Unchanged Active", listOf("+90 532 111 22 33")),
            SyncedContact("active_new", "Changed Active", listOf("+90 533 222 33 44")),
            SyncedContact("waiting_new", "Waiting Caller", listOf("0534 333 44 55")),
        )

        val notifications = applySyncedContactsToCache(
            clean = contacts,
            targetCache = cache,
            activeCallNumbers = setOf("05321112233", "05332223344", "+905343334455"),
        )
        assertEquals(1_003, cache.size)
        // Only the 2 changed active/waiting contacts fire; 1,000 idle + 1 unchanged active do NOT fire
        assertEquals(2, notifications.size)
        assertEquals(setOf("Changed Active", "Waiting Caller"), notifications.map { it.second }.toSet())
    }

    @Test
    fun localContactNumberEditReplacesInPlaceWithoutDuplicate() {
        val before = listOf(
            SyncedContact("local_5321112233", "Eski Ad", listOf("0532 111 22 33")),
            SyncedContact("c_other", "Diğer", listOf("0535 000 11 22")),
        )
        val after = updateSyncedListForLocalSave(
            current = before,
            cleanName = "Yeni Ad",
            cleanNumber = "+90 533 999 88 77",
            originalNumber = "0532 111 22 33",
        )
        assertEquals(2, after.size)
        val edited = after[0]
        assertEquals("local_5339998877", edited.id)
        assertEquals("Yeni Ad", edited.name)
        assertEquals(listOf("+90 533 999 88 77"), edited.numbers)
        assertTrue(after.none { c -> c.numbers.any { ContactResolver.normalize(it) == "5321112233" } })
    }
}
