package com.ilkay.redmigateway.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CallLogGrouperTest {

    private data class SampleCall(
        val id: Int,
        val number: String,
        val day: Long,
        val missed: Boolean = false,
    )

    private fun normKey(number: String): String {
        val digits = number.filter(Char::isDigit)
        return if (digits.length >= 7) digits.takeLast(10) else number.trim()
    }

    private fun isHidden(number: String): Boolean = number.isBlank() || number.startsWith("-")

    private fun group(calls: List<SampleCall>, filter: CallFilter = CallFilter.ALL): List<GroupedCall<SampleCall>> =
        CallLogGrouper.group(
            calls = calls,
            filter = filter,
            numberKey = { normKey(it.number) },
            isHidden = { isHidden(it.number) },
            isMissed = { it.missed },
            dayKey = { it.day },
        )

    @Test
    fun emptyListReturnsEmptyForAllAndMissed() {
        assertTrue(group(emptyList(), CallFilter.ALL).isEmpty())
        assertTrue(group(emptyList(), CallFilter.MISSED).isEmpty())
        assertEquals(0, CallLogGrouper.missedCount(emptyList<SampleCall>()) { it.missed })
    }

    @Test
    fun groupsConsecutiveCallsFromSameNormalizedNumberOnSameDayAndPreservesEntries() {
        val calls = listOf(
            SampleCall(1, "+90 532 111 22 33", day = 100, missed = true),
            SampleCall(2, "05321112233", day = 100, missed = false),
            SampleCall(3, "5321112233", day = 100, missed = true),
            SampleCall(4, "05339998877", day = 100, missed = false),
            SampleCall(5, "05321112233", day = 100, missed = false),
        )

        val grouped = group(calls)
        assertEquals(3, grouped.size)

        assertEquals(1, grouped[0].latest.id)
        assertEquals(3, grouped[0].count)
        assertEquals(listOf(1, 2, 3), grouped[0].entries.map { it.id })

        assertEquals(4, grouped[1].latest.id)
        assertEquals(1, grouped[1].count)
        assertEquals(listOf(4), grouped[1].entries.map { it.id })

        assertEquals(5, grouped[2].latest.id)
        assertEquals(1, grouped[2].count)
        assertEquals(listOf(5), grouped[2].entries.map { it.id })
    }

    @Test
    fun splitsSameNumberAcrossCalendarDays() {
        val calls = listOf(
            SampleCall(1, "05321112233", day = 101),
            SampleCall(2, "05321112233", day = 101),
            SampleCall(3, "05321112233", day = 100),
            SampleCall(4, "05321112233", day = 100),
        )

        val grouped = group(calls)
        assertEquals(2, grouped.size)
        assertEquals(2, grouped[0].count)
        assertEquals(listOf(1, 2), grouped[0].entries.map { it.id })
        assertEquals(2, grouped[1].count)
        assertEquals(listOf(3, 4), grouped[1].entries.map { it.id })
    }

    @Test
    fun hiddenNumbersAreNeverMergedTogether() {
        val calls = listOf(
            SampleCall(1, "", day = 100, missed = true),
            SampleCall(2, "", day = 100, missed = true),
            SampleCall(3, "-1", day = 100, missed = false),
            SampleCall(4, "-1", day = 100, missed = true),
            SampleCall(5, "-2", day = 100, missed = true),
        )

        val allGrouped = group(calls, CallFilter.ALL)
        assertEquals(5, allGrouped.size)
        assertTrue(allGrouped.all { it.count == 1 && it.entries.size == 1 })

        val missedGrouped = group(calls, CallFilter.MISSED)
        assertEquals(4, missedGrouped.size)
        assertTrue(missedGrouped.all { it.count == 1 && it.entries.size == 1 })
    }

    @Test
    fun missedFilterFiltersFirstThenGroupsConsecutiveMissedCallsAndCountsTotal() {
        val calls = listOf(
            SampleCall(1, "05321112233", day = 100, missed = true),
            SampleCall(2, "05339998877", day = 100, missed = false),
            SampleCall(3, "+905321112233", day = 100, missed = true),
            SampleCall(4, "05321112233", day = 99, missed = true),
            SampleCall(5, "05441112233", day = 99, missed = true),
        )

        assertEquals(4, CallLogGrouper.missedCount(calls) { it.missed })

        val missedGrouped = group(calls, CallFilter.MISSED)
        assertEquals(3, missedGrouped.size)

        // Entries 1 and 3 become consecutive once non-missed entry 2 is filtered out.
        assertEquals(1, missedGrouped[0].latest.id)
        assertEquals(2, missedGrouped[0].count)
        assertEquals(listOf(1, 3), missedGrouped[0].entries.map { it.id })

        // Entry 4 is on previous day, so it stays separate from day 100.
        assertEquals(4, missedGrouped[1].latest.id)
        assertEquals(1, missedGrouped[1].count)

        assertEquals(5, missedGrouped[2].latest.id)
        assertEquals(1, missedGrouped[2].count)
    }
}
