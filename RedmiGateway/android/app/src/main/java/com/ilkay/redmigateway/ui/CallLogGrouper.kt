package com.ilkay.redmigateway.ui

/** Filter modes for the Recents call log tab. */
enum class CallFilter {
    ALL,
    MISSED,
}

/**
 * A group of consecutive call log entries from the same normalized number on the same calendar day.
 * [latest] is always the first entry in [entries], and [count] equals [entries].size.
 */
data class GroupedCall<T>(
    val latest: T,
    val count: Int,
    val entries: List<T>,
)

/**
 * Pure-Kotlin call log grouper matching Google Phone / Samsung One UI behavior:
 * - Applies [filter] first (when [CallFilter.MISSED], keeps only missed calls before grouping).
 * - Merges consecutive calls with the same normalized number on the same calendar day.
 * - Never merges hidden/private numbers together (each hidden call remains distinct).
 */
object CallLogGrouper {

    fun <T> group(
        calls: List<T>,
        filter: CallFilter = CallFilter.ALL,
        numberKey: (T) -> String,
        isHidden: (T) -> Boolean,
        isMissed: (T) -> Boolean,
        dayKey: (T) -> Long,
    ): List<GroupedCall<T>> {
        val source = when (filter) {
            CallFilter.ALL -> calls
            CallFilter.MISSED -> calls.filter(isMissed)
        }
        if (source.isEmpty()) return emptyList()

        val result = ArrayList<GroupedCall<T>>()
        var currentLatest = source[0]
        var currentKey = numberKey(currentLatest)
        var currentDay = dayKey(currentLatest)
        var currentHidden = isHidden(currentLatest)
        var currentEntries = ArrayList<T>().apply { add(currentLatest) }

        for (i in 1 until source.size) {
            val call = source[i]
            val hidden = isHidden(call)
            val key = numberKey(call)
            val day = dayKey(call)

            val canMerge = !currentHidden && !hidden && key == currentKey && day == currentDay
            if (canMerge) {
                currentEntries.add(call)
            } else {
                result.add(GroupedCall(currentLatest, currentEntries.size, currentEntries))
                currentLatest = call
                currentKey = key
                currentDay = day
                currentHidden = hidden
                currentEntries = ArrayList<T>().apply { add(call) }
            }
        }
        result.add(GroupedCall(currentLatest, currentEntries.size, currentEntries))
        return result
    }

    fun <T> missedCount(calls: List<T>, isMissed: (T) -> Boolean): Int = calls.count(isMissed)
}
