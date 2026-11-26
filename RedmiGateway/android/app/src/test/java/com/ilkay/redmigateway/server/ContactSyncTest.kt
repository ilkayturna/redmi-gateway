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
}
