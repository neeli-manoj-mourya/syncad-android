package com.example.syncad.data.fingerprint

/**
 * Memory-efficient fingerprint index backed by a single sorted [LongArray].
 */
class FingerprintRepository {

    // Primitive build buffer to avoid boxing overhead from ArrayList<Long>.
    private var buildBuffer = LongArray(INITIAL_BUILD_CAPACITY)
    private var buildSize = 0

    // Query-phase index.
    private var sortedIndex: LongArray = EMPTY

    val isReady: Boolean get() = sortedIndex.isNotEmpty()
    val entryCount: Int get() = sortedIndex.size

    /** Add a batch of [hashes] during the build phase. */
    fun add(hashes: List<FingerprintHash>) {
        ensureBuildCapacity(buildSize + hashes.size)
        for (fp in hashes) {
            buildBuffer[buildSize++] = pack(fp.hash, fp.anchorTimeMs)
        }
    }

    /** Finalise the index, sort it, and release the build buffer memory pressure. */
    fun finalizeAndSort() {
        sortedIndex = buildBuffer.copyOf(buildSize)
        sortedIndex.sort()

        // Keep a small reusable build buffer for future rebuilds.
        buildBuffer = LongArray(INITIAL_BUILD_CAPACITY)
        buildSize = 0
    }

    /**
     * Iterate all timestamps matching [hash] without allocating temporary arrays.
     * @return number of timestamps visited.
     */
    fun forEachTimestamp(hash: Int, consumer: (Long) -> Unit): Int {
        if (sortedIndex.isEmpty()) return 0
        val lo = lowerBound(hash)
        val hi = upperBound(hash)
        if (lo >= hi) return 0

        var count = 0
        for (i in lo until hi) {
            consumer(sortedIndex[i] and 0xFFFFFFFFL)
            count++
        }
        return count
    }

    /** Compatibility helper; prefer [forEachTimestamp] in hot paths. */
    fun lookup(hash: Int): LongArray {
        if (sortedIndex.isEmpty()) return EMPTY
        val lo = lowerBound(hash)
        val hi = upperBound(hash)
        if (lo >= hi) return EMPTY
        return LongArray(hi - lo) { sortedIndex[lo + it] and 0xFFFFFFFFL }
    }

    /** Snapshot current sorted index for caching. */
    fun snapshotSortedIndex(): LongArray = sortedIndex.copyOf()

    /** Restore a previously cached sorted index. */
    fun restoreSortedIndex(index: LongArray) {
        sortedIndex = index.copyOf()
        buildBuffer = LongArray(INITIAL_BUILD_CAPACITY)
        buildSize = 0
    }

    /** Reset to empty state for a rebuild. */
    fun clear() {
        sortedIndex = EMPTY
        buildBuffer = LongArray(INITIAL_BUILD_CAPACITY)
        buildSize = 0
    }

    private fun ensureBuildCapacity(required: Int) {
        if (required <= buildBuffer.size) return
        var newCapacity = buildBuffer.size.coerceAtLeast(1)
        while (newCapacity < required) {
            newCapacity = (newCapacity * 2).coerceAtMost(MAX_BUILD_CAPACITY)
            if (newCapacity < required && newCapacity == MAX_BUILD_CAPACITY) break
        }
        if (newCapacity < required) {
            newCapacity = required
        }
        buildBuffer = buildBuffer.copyOf(newCapacity)
    }

    private fun pack(hash: Int, timestampMs: Long): Long =
        ((hash.toLong() and 0xFFFFFFFFL) shl 32) or (timestampMs and 0xFFFFFFFFL)

    private fun lowerBound(hash: Int): Int {
        val target = (hash.toLong() and 0xFFFFFFFFL) shl 32
        var lo = 0
        var hi = sortedIndex.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (sortedIndex[mid] < target) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun upperBound(hash: Int): Int {
        val target = ((hash.toLong() and 0xFFFFFFFFL) shl 32) or 0xFFFFFFFFL
        var lo = 0
        var hi = sortedIndex.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (sortedIndex[mid] <= target) lo = mid + 1 else hi = mid
        }
        return lo
    }

    companion object {
        private const val INITIAL_BUILD_CAPACITY = 1 shl 18
        private const val MAX_BUILD_CAPACITY = Int.MAX_VALUE / 2
        private val EMPTY = LongArray(0)
    }
}
