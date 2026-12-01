package kotlinx.cbor.canonical

import kotlinx.cbor.CanonicalMode
import kotlinx.cbor.CanonicalSortOrder
import kotlinx.cbor.CborException
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.model.CborArray
import kotlinx.cbor.model.CborBignum
import kotlinx.cbor.model.CborByteString
import kotlinx.cbor.model.CborDataItem
import kotlinx.cbor.model.CborFloat
import kotlinx.cbor.model.CborInteger
import kotlinx.cbor.model.CborMajorType
import kotlinx.cbor.model.CborMap
import kotlinx.cbor.model.CborOtherType
import kotlinx.cbor.model.CborSimpleValue
import kotlinx.cbor.model.CborTag
import kotlinx.cbor.model.CborTextString
import kotlinx.cbor.model.isRawSliceLocked
import kotlinx.cbor.selectShortestFloat
import java.lang.foreign.ValueLayout
import java.util.AbstractMap
import java.util.AbstractSet
import java.util.Comparator
import java.util.SortedMap
import java.util.TreeMap
import java.util.function.BiFunction
import java.util.function.Function

/**
 * Represents a [MutableMap] that stores normalized, canonically sorted CBOR data items.
 *
 * Defaults to [CoreDeterministicComparator] (RFC 8949 section 4.2.1 bytewise lexicographic order)
 * and also supports [CanonicalComparator] (RFC 7049 / RFC 8949 section 4.2.3 length-first canonical order).
 *
 * Keys and values inserted into a [CanonicalMap] are normalized iteratively without recursion:
 * non-preferred wire slices are stripped, indefinite containers and strings are flattened to definite length,
 * nested maps are converted into canonically sorted maps, floating-point values are narrowed to their
 * shortest lossless IEEE 754 width, 64-bit `Tag 2` / `Tag 3` bignums are demoted to basic [CborInteger]s
 * (with leading zeros stripped on larger bignums), and `-0.0` inside map keys is canonicalized to `+0.0`.
 */
public class CanonicalMap : TreeMap<CborDataItem, CborDataItem> {
    @get:JvmSynthetic
    internal val sortOrder: CanonicalSortOrder

    public constructor() : this(CanonicalSortOrder.CORE_DETERMINISTIC)

    public constructor(comparator: Comparator<in CborDataItem>) : super(comparator) {
        this.sortOrder =
            if (comparator === CanonicalComparator) {
                CanonicalSortOrder.LENGTH_FIRST
            } else {
                CanonicalSortOrder.CORE_DETERMINISTIC
            }
    }

    public constructor(order: CanonicalSortOrder) : super(
        when (order) {
            CanonicalSortOrder.CORE_DETERMINISTIC -> CoreDeterministicComparator
            CanonicalSortOrder.LENGTH_FIRST -> CanonicalComparator
        },
    ) {
        this.sortOrder = order
    }

    @Throws(CborException::class)
    public constructor(m: Map<out CborDataItem, CborDataItem>) : this(m, CanonicalSortOrder.CORE_DETERMINISTIC)

    @Throws(CborException::class)
    public constructor(
        m: Map<out CborDataItem, CborDataItem>,
        order: CanonicalSortOrder,
    ) : this(order) {
        putAll(m)
    }

    @Throws(CborException::class)
    public constructor(m: SortedMap<CborDataItem, out CborDataItem>) : this(
        if (m.comparator() === CanonicalComparator || (m as? CanonicalMap)?.sortOrder == CanonicalSortOrder.LENGTH_FIRST) {
            CanonicalSortOrder.LENGTH_FIRST
        } else {
            CanonicalSortOrder.CORE_DETERMINISTIC
        },
    ) {
        putAll(m)
    }

    private fun activeComparator(): Comparator<in CborDataItem> = resolveComparator(comparator())

    private fun normalizeKey(key: CborDataItem): CborDataItem =
        normalizeCanonicalItem(key, sortOrder = sortOrder, inMapKey = true)

    private fun normalizeValue(value: CborDataItem): CborDataItem =
        normalizeCanonicalItem(value, sortOrder = sortOrder, inMapKey = false)

    @JvmSynthetic
    internal fun loadPreSortedNormalized(
        keys: Array<CborDataItem?>,
        values: Array<CborDataItem?>,
        count: Int,
    ) {
        if (count <= 0) return
        if (super.isEmpty()) {
            super.putAll(PreSortedCanonicalMapView(keys, values, count, comparator()))
        } else {
            for (i in 0 until count) {
                super.put(keys[i]!!, values[i]!!)
            }
        }
    }

    @JvmSynthetic
    internal fun putNormalizedBatch(pairs: Iterable<Pair<CborDataItem, CborDataItem>>) {
        val initialCap =
            when (pairs) {
                is Collection<*> -> pairs.size
                else -> 16
            }
        if (pairs is Collection<*> && initialCap == 0) return
        var keys = arrayOfNulls<CborDataItem>(maxOf(initialCap, 4))
        var values = arrayOfNulls<CborDataItem>(keys.size)
        var count = 0
        for ((k, v) in pairs) {
            if (count == keys.size) {
                val nextCap = keys.size shl 1
                keys = keys.copyOf(nextCap)
                values = values.copyOf(nextCap)
            }
            keys[count] = normalizeKey(k)
            values[count] = normalizeValue(v)
            count++
        }
        if (count == 0) return
        CanonicalKeyCompare.sortAndRejectDuplicates(keys, values, count, activeComparator())
        loadPreSortedNormalized(keys, values, count)
    }

    override fun put(
        key: CborDataItem,
        value: CborDataItem,
    ): CborDataItem? = super.put(normalizeKey(key), normalizeValue(value))

    override fun putAll(from: Map<out CborDataItem, CborDataItem>) {
        if (from is CborMap) {
            val rawPairs = from.internalEntryPairs()
            if (rawPairs != null) {
                putNormalizedBatch(rawPairs)
                return
            }
        }
        val expectedSize = from.size
        if (expectedSize == 0) return

        // Fast linear copy when copying from an already-normalized CanonicalMap with identical comparator
        if (from is CanonicalMap && from.sortOrder == sortOrder && from.comparator() === comparator()) {
            var allClean = true
            var prevKey: CborDataItem? = null
            var verifyOrder = false
            val cmp = activeComparator()
            for (k in from.keys) {
                if (k is CborArray || k is CborMap) {
                    verifyOrder = true
                }
                if (verifyOrder && prevKey != null && cmp.compare(prevKey, k) >= 0) {
                    allClean = false
                    break
                }
                prevKey = k
            }
            if (allClean) {
                var keys = arrayOfNulls<CborDataItem>(expectedSize)
                var values = arrayOfNulls<CborDataItem>(expectedSize)
                var count = 0
                for ((k, v) in from) {
                    if (count == keys.size) {
                        val nextCap = keys.size shl 1
                        keys = keys.copyOf(nextCap)
                        values = values.copyOf(nextCap)
                    }
                    keys[count] = normalizeKey(k)
                    values[count] = normalizeValue(v)
                    count++
                }
                if (verifyOrder) {
                    CanonicalKeyCompare.sortAndRejectDuplicates(keys, values, count, cmp)
                } else if (count == 1) {
                    val single = keys[0]!!
                    cmp.compare(single, single)
                }
                loadPreSortedNormalized(keys, values, count)
                return
            }
        }

        var keys = arrayOfNulls<CborDataItem>(expectedSize)
        var values = arrayOfNulls<CborDataItem>(expectedSize)
        var count = 0
        for ((k, v) in from) {
            if (count == keys.size) {
                val nextCap = maxOf(keys.size shl 1, 4)
                keys = keys.copyOf(nextCap)
                values = values.copyOf(nextCap)
            }
            keys[count] = normalizeKey(k)
            values[count] = normalizeValue(v)
            count++
        }
        if (count == 0) return
        CanonicalKeyCompare.sortAndRejectDuplicates(keys, values, count, activeComparator())
        loadPreSortedNormalized(keys, values, count)
    }

    override fun putIfAbsent(
        key: CborDataItem,
        value: CborDataItem,
    ): CborDataItem? = super.putIfAbsent(normalizeKey(key), normalizeValue(value))

    override fun replace(
        key: CborDataItem,
        value: CborDataItem,
    ): CborDataItem? = super.replace(normalizeKey(key), normalizeValue(value))

    override fun replace(
        key: CborDataItem,
        oldValue: CborDataItem,
        newValue: CborDataItem,
    ): Boolean = super.replace(normalizeKey(key), normalizeValue(oldValue), normalizeValue(newValue))

    override fun replaceAll(function: BiFunction<in CborDataItem, in CborDataItem, out CborDataItem>) {
        super.replaceAll { k, v ->
            normalizeValue(function.apply(k, v))
        }
    }

    override fun computeIfAbsent(
        key: CborDataItem,
        mappingFunction: Function<in CborDataItem, out CborDataItem>,
    ): CborDataItem =
        super.computeIfAbsent(normalizeKey(key)) { k ->
            val computed: CborDataItem? = mappingFunction.apply(k)
            @Suppress("UNCHECKED_CAST")
            (computed?.let { normalizeValue(it) } as CborDataItem)
        }

    override fun computeIfPresent(
        key: CborDataItem,
        remappingFunction: BiFunction<in CborDataItem, in CborDataItem, out CborDataItem?>,
    ): CborDataItem? =
        super.computeIfPresent(normalizeKey(key)) { k, existing ->
            remappingFunction.apply(k, existing)?.let { normalizeValue(it) }
        }

    override fun compute(
        key: CborDataItem,
        remappingFunction: BiFunction<in CborDataItem, in CborDataItem?, out CborDataItem?>,
    ): CborDataItem? =
        super.compute(normalizeKey(key)) { k, existing ->
            remappingFunction.apply(k, existing)?.let { normalizeValue(it) }
        }

    override fun merge(
        key: CborDataItem,
        value: CborDataItem,
        remappingFunction: BiFunction<in CborDataItem, in CborDataItem, out CborDataItem?>,
    ): CborDataItem? {
        val normIncoming = normalizeValue(value)
        return super.merge(normalizeKey(key), normIncoming) { existing, incoming ->
            val merged = remappingFunction.apply(existing, incoming)
            if (merged === normIncoming) normIncoming else merged?.let { normalizeValue(it) }
        }
    }

    override val entries: MutableSet<MutableMap.MutableEntry<CborDataItem, CborDataItem>>
        get() {
            val backing = super.entries
            return object : AbstractSet<MutableMap.MutableEntry<CborDataItem, CborDataItem>>() {
                override val size: Int
                    get() = backing.size

                override fun clear() {
                    backing.clear()
                }

                override fun contains(element: MutableMap.MutableEntry<CborDataItem, CborDataItem>): Boolean =
                    backing.contains(element)

                override fun remove(element: MutableMap.MutableEntry<CborDataItem, CborDataItem>): Boolean =
                    backing.remove(element)

                override fun iterator(): MutableIterator<MutableMap.MutableEntry<CborDataItem, CborDataItem>> {
                    val delegateIter = backing.iterator()
                    return object : MutableIterator<MutableMap.MutableEntry<CborDataItem, CborDataItem>> {
                        override fun hasNext(): Boolean = delegateIter.hasNext()

                        override fun next(): MutableMap.MutableEntry<CborDataItem, CborDataItem> {
                            val delegateEntry = delegateIter.next()
                            return object : MutableMap.MutableEntry<CborDataItem, CborDataItem> {
                                override val key: CborDataItem
                                    get() = delegateEntry.key

                                override val value: CborDataItem
                                    get() = delegateEntry.value

                                override fun setValue(newValue: CborDataItem): CborDataItem =
                                    delegateEntry.setValue(normalizeValue(newValue))

                                override fun equals(other: Any?): Boolean = delegateEntry == other

                                override fun hashCode(): Int = delegateEntry.hashCode()

                                override fun toString(): String = delegateEntry.toString()
                            }
                        }

                        override fun remove() {
                            delegateIter.remove()
                        }
                    }
                }
            }
        }

    override fun clone(): Any {
        val copy = CanonicalMap(activeComparator())
        val n = super.size
        if (n == 0) return copy
        val keys = arrayOfNulls<CborDataItem>(n)
        val values = arrayOfNulls<CborDataItem>(n)
        var i = 0
        for ((k, v) in super.entries) {
            keys[i] = k
            values[i] = v
            i++
        }
        copy.loadPreSortedNormalized(keys, values, i)
        return copy
    }

    private companion object {
        @Suppress("UNCHECKED_CAST")
        fun resolveComparator(raw: Comparator<*>?): Comparator<in CborDataItem> =
            (raw as? Comparator<in CborDataItem>) ?: CoreDeterministicComparator
    }
}

/**
 * Lightweight [SortedMap] view over pre-sorted parallel arrays so `TreeMap.putAll` invokes
 * OpenJDK's `buildFromSorted` to construct balanced red-black tree nodes in linear time.
 */
private class PreSortedCanonicalMapView(
    private val keyItems: Array<CborDataItem?>,
    private val valueItems: Array<CborDataItem?>,
    private val count: Int,
    private val mapComparator: Comparator<in CborDataItem>?,
) : AbstractMap<CborDataItem, CborDataItem>(), SortedMap<CborDataItem, CborDataItem> {
    override val size: Int
        get() = count

    override fun comparator(): Comparator<in CborDataItem>? = mapComparator

    override val entries: MutableSet<MutableMap.MutableEntry<CborDataItem, CborDataItem>>
        get() =
            object : AbstractSet<MutableMap.MutableEntry<CborDataItem, CborDataItem>>() {
                override val size: Int
                    get() = count

                override fun iterator(): MutableIterator<MutableMap.MutableEntry<CborDataItem, CborDataItem>> =
                    object :
                        MutableIterator<MutableMap.MutableEntry<CborDataItem, CborDataItem>>,
                        MutableMap.MutableEntry<CborDataItem, CborDataItem> {
                        private var idx = 0
                        private var curKey: CborDataItem? = null
                        private var curVal: CborDataItem? = null

                        override fun hasNext(): Boolean = idx < count

                        override fun next(): MutableMap.MutableEntry<CborDataItem, CborDataItem> {
                            val i = idx
                            if (i >= count) throw NoSuchElementException()
                            curKey = keyItems[i]
                            curVal = valueItems[i]
                            idx = i + 1
                            return this
                        }

                        override fun remove(): Nothing = throw UnsupportedOperationException()

                        override val key: CborDataItem
                            get() = curKey!!

                        override val value: CborDataItem
                            get() = curVal!!

                        override fun setValue(newValue: CborDataItem): CborDataItem =
                            throw UnsupportedOperationException()
                    }
            }

    override fun subMap(
        fromKey: CborDataItem?,
        toKey: CborDataItem?,
    ): SortedMap<CborDataItem, CborDataItem> = throw UnsupportedOperationException()

    override fun headMap(toKey: CborDataItem?): SortedMap<CborDataItem, CborDataItem> =
        throw UnsupportedOperationException()

    override fun tailMap(fromKey: CborDataItem?): SortedMap<CborDataItem, CborDataItem> =
        throw UnsupportedOperationException()

    override fun firstKey(): CborDataItem =
        if (count == 0) throw NoSuchElementException() else keyItems[0]!!

    override fun lastKey(): CborDataItem =
        if (count == 0) throw NoSuchElementException() else keyItems[count - 1]!!
}

/**
 * Staged flat-array canonical map builder backing `CborMapBuilder` (`cborMap` DSL).
 * Preserves single-entry `put` overwrite and return-value semantics via open-addressed
 * primitive hash indexing while rejecting duplicate normalized keys inside `putAll` batches,
 * sorting once and building balanced `TreeMap` nodes in linear time on [build].
 */
internal class CanonicalMapStager(
    private val sortOrder: CanonicalSortOrder,
) {
    private val comparator: Comparator<CborDataItem> =
        when (sortOrder) {
            CanonicalSortOrder.CORE_DETERMINISTIC -> CoreDeterministicComparator
            CanonicalSortOrder.LENGTH_FIRST -> CanonicalComparator
        }

    private var keys: Array<CborDataItem?> = EMPTY_ITEMS
    private var values: Array<CborDataItem?> = EMPTY_ITEMS
    private var hashes: IntArray = EMPTY_INTS
    private var count: Int = 0
    private var hashSlots: IntArray? = null
    private var hashMask: Int = 0
    private var alreadySorted: Boolean = true

    @JvmSynthetic
    internal fun put(
        key: CborDataItem,
        value: CborDataItem,
    ): CborDataItem? {
        val normKey = normalizeCanonicalItem(key, sortOrder = sortOrder, inMapKey = true)
        val normVal = normalizeCanonicalItem(value, sortOrder = sortOrder, inMapKey = false)
        comparator.compare(normKey, normKey)
        return upsertNormalized(normKey, normVal)
    }

    @JvmSynthetic
    internal fun putAll(entries: Iterable<Pair<CborDataItem, CborDataItem>>) {
        val initialCap = if (entries is Collection<*>) entries.size else 16
        if (entries is Collection<*> && initialCap == 0) return
        var batchKeys = arrayOfNulls<CborDataItem>(maxOf(initialCap, 4))
        var batchVals = arrayOfNulls<CborDataItem>(batchKeys.size)
        var batchCount = 0
        for ((k, v) in entries) {
            if (batchCount == batchKeys.size) {
                val nextCap = batchKeys.size shl 1
                batchKeys = batchKeys.copyOf(nextCap)
                batchVals = batchVals.copyOf(nextCap)
            }
            batchKeys[batchCount] = normalizeCanonicalItem(k, sortOrder = sortOrder, inMapKey = true)
            batchVals[batchCount] = normalizeCanonicalItem(v, sortOrder = sortOrder, inMapKey = false)
            batchCount++
        }
        if (batchCount == 0) return
        commitValidatedBatch(batchKeys, batchVals, batchCount)
    }

    @JvmSynthetic
    internal fun putAll(map: Map<out CborDataItem, CborDataItem>) {
        if (map is CborMap) {
            val rawPairs = map.internalEntryPairs()
            if (rawPairs != null) {
                putAll(rawPairs)
                return
            }
        }
        val expected = map.size
        if (expected == 0) return
        var batchKeys = arrayOfNulls<CborDataItem>(expected)
        var batchVals = arrayOfNulls<CborDataItem>(expected)
        var batchCount = 0
        for ((k, v) in map) {
            if (batchCount == batchKeys.size) {
                val nextCap = maxOf(batchKeys.size shl 1, 4)
                batchKeys = batchKeys.copyOf(nextCap)
                batchVals = batchVals.copyOf(nextCap)
            }
            batchKeys[batchCount] = normalizeCanonicalItem(k, sortOrder = sortOrder, inMapKey = true)
            batchVals[batchCount] = normalizeCanonicalItem(v, sortOrder = sortOrder, inMapKey = false)
            batchCount++
        }
        if (batchCount == 0) return
        commitValidatedBatch(batchKeys, batchVals, batchCount)
    }

    private fun commitValidatedBatch(
        batchKeys: Array<CborDataItem?>,
        batchVals: Array<CborDataItem?>,
        batchCount: Int,
    ) {
        CanonicalKeyCompare.sortAndRejectDuplicates(batchKeys, batchVals, batchCount, comparator)
        if (count == 0) {
            keys = batchKeys
            values = batchVals
            hashes = EMPTY_INTS
            count = batchCount
            hashSlots = null
            hashMask = 0
            alreadySorted = true
            return
        }
        for (i in 0 until batchCount) {
            upsertNormalized(batchKeys[i]!!, batchVals[i]!!)
        }
    }

    private fun upsertNormalized(
        normKey: CborDataItem,
        normVal: CborDataItem,
    ): CborDataItem? {
        val curCount = count
        if (curCount == 0) {
            keys = arrayOfNulls(8)
            values = arrayOfNulls(8)
            keys[0] = normKey
            values[0] = normVal
            count = 1
            alreadySorted = true
            return null
        }

        // Small-map fast path (<= 4 entries without hash table allocation)
        if (hashSlots == null && curCount < 4) {
            var lastCmp = 0
            for (i in 0 until curCount) {
                val cmp = comparator.compare(keys[i]!!, normKey)
                if (cmp == 0) {
                    val prev = values[i]
                    values[i] = normVal
                    return prev
                }
                lastCmp = cmp
            }
            ensureArrayCapacity(curCount + 1)
            if (alreadySorted && lastCmp > 0) {
                alreadySorted = false
            }
            keys[curCount] = normKey
            values[curCount] = normVal
            count = curCount + 1
            return null
        }

        var table = hashSlots
        if (table == null) {
            table = rebuildHashTable(curCount + 1)
        }

        val rawHash = normKey.hashCode()
        val mask = hashMask
        var slot = mixHash(rawHash) and mask
        while (true) {
            val entryPlusOne = table[slot]
            if (entryPlusOne == 0) break
            val idx = entryPlusOne - 1
            if (hashes[idx] == rawHash && comparator.compare(keys[idx]!!, normKey) == 0) {
                val prev = values[idx]
                values[idx] = normVal
                return prev
            }
            slot = (slot + 1) and mask
        }

        val nextCount = curCount + 1
        ensureArrayCapacity(nextCount)
        if (alreadySorted && comparator.compare(keys[curCount - 1]!!, normKey) >= 0) {
            alreadySorted = false
        }
        keys[curCount] = normKey
        values[curCount] = normVal
        hashes[curCount] = rawHash
        count = nextCount

        if (nextCount > (table.size * 3) ushr 2) {
            rebuildHashTable(nextCount)
        } else {
            table[slot] = nextCount
        }
        return null
    }

    private fun ensureArrayCapacity(required: Int) {
        if (required <= keys.size && (hashSlots == null || required <= hashes.size)) return
        var nextCap = maxOf(keys.size, 8)
        while (nextCap < required) {
            nextCap = nextCap shl 1
        }
        if (keys.size < nextCap) {
            keys = keys.copyOf(nextCap)
            values = values.copyOf(nextCap)
        }
        if (hashSlots != null && hashes.size < nextCap) {
            hashes = hashes.copyOf(nextCap)
        }
    }

    private fun rebuildHashTable(minEntries: Int): IntArray {
        var cap = 16
        while ((cap * 3) ushr 2 < minEntries) {
            cap = cap shl 1
        }
        if (hashes.size < maxOf(keys.size, count)) {
            hashes = hashes.copyOf(maxOf(keys.size, count))
            for (i in 0 until count) {
                hashes[i] = keys[i]!!.hashCode()
            }
        } else if (hashSlots == null) {
            for (i in 0 until count) {
                hashes[i] = keys[i]!!.hashCode()
            }
        }
        val table = IntArray(cap)
        val mask = cap - 1
        for (i in 0 until count) {
            var slot = mixHash(hashes[i]) and mask
            while (table[slot] != 0) {
                slot = (slot + 1) and mask
            }
            table[slot] = i + 1
        }
        hashSlots = table
        hashMask = mask
        return table
    }

    @JvmSynthetic
    internal fun build(): CanonicalMap {
        val result = CanonicalMap(sortOrder)
        val n = count
        if (n == 0) return result
        if (!alreadySorted) {
            CanonicalKeyCompare.sortAndRejectDuplicates(keys, values, n, comparator)
        }
        result.loadPreSortedNormalized(keys, values, n)
        return result
    }

    private companion object {
        val EMPTY_ITEMS: Array<CborDataItem?> = emptyArray()
        val EMPTY_INTS: IntArray = IntArray(0)

        fun mixHash(h: Int): Int {
            val x = h * -0x61c88647
            return x xor (x ushr 16)
        }
    }
}

/**
 * Creates a length-first canonical [MutableMap] (RFC 7049 section 3.9 / RFC 8949 section 4.2.3),
 * normalizing entries and rejecting colliding normalized keys.
 */
@Throws(CborException::class)
public fun canonicalMapOf(vararg pairs: Pair<CborDataItem, CborDataItem>): MutableMap<CborDataItem, CborDataItem> =
    CanonicalMap(CanonicalSortOrder.LENGTH_FIRST).apply { putNormalizedBatch(pairs.asIterable()) }

/**
 * Explicit alias for [canonicalMapOf] creating a length-first canonical [MutableMap] (RFC 8949 section 4.2.3).
 */
@Throws(CborException::class)
public fun lengthFirstMapOf(vararg pairs: Pair<CborDataItem, CborDataItem>): MutableMap<CborDataItem, CborDataItem> =
    CanonicalMap(CanonicalSortOrder.LENGTH_FIRST).apply { putNormalizedBatch(pairs.asIterable()) }

/**
 * Creates a Core Deterministic [MutableMap] (RFC 8949 section 4.2.1 bytewise lexicographic order),
 * normalizing entries and rejecting colliding normalized keys.
 */
@Throws(CborException::class)
public fun coreDeterministicMapOf(vararg pairs: Pair<CborDataItem, CborDataItem>): MutableMap<CborDataItem, CborDataItem> =
    CanonicalMap(CanonicalSortOrder.CORE_DETERMINISTIC).apply { putNormalizedBatch(pairs.asIterable()) }

/**
 * Thread-safe RFC 7049 section 3.9 / RFC 8949 section 4.2.3 length-first canonical comparator.
 */
public object CanonicalComparator : Comparator<CborDataItem> {
    override fun compare(
        o1: CborDataItem,
        o2: CborDataItem,
    ): Int = CanonicalKeyCompare.compare(o1, o2, CanonicalSortOrder.LENGTH_FIRST, "CanonicalComparator")
}

/**
 * Thread-safe RFC 8949 section 4.2.1 Core Deterministic bytewise lexicographic comparator.
 */
public object CoreDeterministicComparator : Comparator<CborDataItem> {
    override fun compare(
        o1: CborDataItem,
        o2: CborDataItem,
    ): Int = CanonicalKeyCompare.compare(o1, o2, CanonicalSortOrder.CORE_DETERMINISTIC, "CoreDeterministicComparator")
}

@JvmSynthetic
internal fun isTagChainNormalized(tag: CborTag?): Boolean {
    var cur = tag
    while (cur != null) {
        if (cur.hasRawWire) return false
        cur = cur.tag
    }
    return true
}

@JvmSynthetic
internal fun normalizeTagChain(tag: CborTag?): CborTag? {
    if (tag == null || isTagChainNormalized(tag)) return tag
    if (tag.tag == null) {
        return CborTag.programmatic(tag.ulongValue, null)
    }
    val chain = ArrayList<CborTag>(2)
    var cur: CborTag? = tag
    while (cur != null) {
        chain.add(cur)
        cur = cur.tag
    }
    var rebuilt: CborTag? = null
    for (i in chain.lastIndex downTo 0) {
        rebuilt = CborTag.programmatic(chain[i].ulongValue, rebuilt)
    }
    return rebuilt
}

private sealed interface CanonicalNormFrame {
    class ArrayFrame(
        val original: CborArray,
        val elements: List<CborDataItem>,
        val normalizedTag: CborTag?,
        val inMapKey: Boolean,
        var replacement: ArrayList<CborDataItem>?,
        var index: Int = 0,
    ) : CanonicalNormFrame

    class MapFrame(
        val entries: Iterator<Pair<CborDataItem, CborDataItem>>,
        val normalizedTag: CborTag?,
        val sortOrder: CanonicalSortOrder,
        val parentInMapKey: Boolean,
        var keys: Array<CborDataItem?>,
        var values: Array<CborDataItem?>,
        var count: Int = 0,
        var pendingEntry: Pair<CborDataItem, CborDataItem>? = null,
        var pendingNormKey: CborDataItem? = null,
        var awaitingKey: Boolean = false,
        var awaitingValue: Boolean = false,
    ) : CanonicalNormFrame
}

@JvmSynthetic
internal fun normalizeCanonicalItem(
    root: CborDataItem,
    sortOrder: CanonicalSortOrder,
    inMapKey: Boolean,
): CborDataItem {
    // Fast scalar check without allocating ArrayDeque for the overwhelming majority of calls
    if (root.isRawSliceLocked) {
        return root
    }
    if (root !is CborArray && root !is CborMap) {
        if (root.tag != null) {
            CborBignum.validateNormalizableTagChain(root)
        }
        return normalizeScalarItem(root, sortOrder, inMapKey)
    }

    val stack = ArrayDeque<CanonicalNormFrame>()
    var currentItem = root
    var currentInMapKey = inMapKey
    var completed: CborDataItem

    while (true) {
        val item = currentItem
        if (item.isRawSliceLocked) {
            completed = item
        } else {
            if (item.tag != null) {
                CborBignum.validateNormalizableTagChain(item)
            }
            when (item) {
                is CborArray -> {
                    item.semanticItems()
                    val elems = item.rawItems
                    val normTag = normalizeTagChain(item.tag)
                    if (elems.isEmpty()) {
                        completed =
                            if (!item.chunked && !item.hasRawWire && normTag === item.tag) {
                                item
                            } else {
                                CborArray(items = ArrayList(0), tag = normTag, chunked = false)
                            }
                    } else {
                        val forceCopy = item.chunked || item.hasRawWire || normTag !== item.tag
                        val frame =
                            CanonicalNormFrame.ArrayFrame(
                                original = item,
                                elements = elems,
                                normalizedTag = normTag,
                                inMapKey = currentInMapKey,
                                replacement = if (forceCopy) ArrayList(elems.size) else null,
                                index = 1,
                            )
                        stack.addLast(frame)
                        currentItem = elems[0]
                        continue
                    }
                }
                is CborMap -> {
                    val rawPairs = item.internalEntryPairs()
                    item.semanticItems()
                    val backing = item.rawItems
                    val normTag = normalizeTagChain(item.tag)
                    val expectedComparator =
                        if (sortOrder == CanonicalSortOrder.CORE_DETERMINISTIC) {
                            CoreDeterministicComparator
                        } else {
                            CanonicalComparator
                        }
                    if (rawPairs == null &&
                        backing is CanonicalMap &&
                        backing.sortOrder == sortOrder &&
                        backing.comparator() === expectedComparator &&
                        !item.chunked &&
                        !item.hasRawWire &&
                        normTag === item.tag &&
                        !currentInMapKey
                    ) {
                        completed = item
                    } else if (rawPairs == null && backing.isEmpty()) {
                        completed = CborMap(items = CanonicalMap(sortOrder), tag = normTag, chunked = false)
                    } else {
                        val estimatedSize = rawPairs?.size ?: backing.size
                        val iter =
                            if (rawPairs != null) {
                                rawPairs.iterator()
                            } else {
                                backing.entries.asSequence().map { it.key to it.value }.iterator()
                            }
                        if (!iter.hasNext()) {
                            completed = CborMap(items = CanonicalMap(sortOrder), tag = normTag, chunked = false)
                        } else {
                            val first = iter.next()
                            val initialCap = maxOf(estimatedSize, 4)
                            val frame =
                                CanonicalNormFrame.MapFrame(
                                    entries = iter,
                                    normalizedTag = normTag,
                                    sortOrder = sortOrder,
                                    parentInMapKey = currentInMapKey,
                                    keys = arrayOfNulls(initialCap),
                                    values = arrayOfNulls(initialCap),
                                    pendingEntry = first,
                                    awaitingKey = true,
                                )
                            stack.addLast(frame)
                            currentItem = first.first
                            currentInMapKey = true
                            continue
                        }
                    }
                }
                else -> {
                    completed = normalizeScalarItem(item, sortOrder, currentInMapKey)
                }
            }
        }

        while (true) {
            if (stack.isEmpty()) return completed
            when (val top = stack.last()) {
                is CanonicalNormFrame.ArrayFrame -> {
                    val doneIdx = top.index - 1
                    var out = top.replacement
                    if (out != null) {
                        out.add(completed)
                    } else if (completed !== top.elements[doneIdx]) {
                        out = ArrayList(top.elements.size)
                        for (j in 0 until doneIdx) {
                            out.add(top.elements[j])
                        }
                        out.add(completed)
                        top.replacement = out
                    }
                    if (top.index < top.elements.size) {
                        currentItem = top.elements[top.index++]
                        currentInMapKey = top.inMapKey
                        break
                    }
                    stack.removeLast()
                    val finalList = top.replacement
                    completed =
                        if (finalList == null) {
                            top.original
                        } else {
                            CborArray(items = finalList, tag = top.normalizedTag, chunked = false)
                        }
                }
                is CanonicalNormFrame.MapFrame -> {
                    if (top.awaitingKey) {
                        top.pendingNormKey = completed
                        top.awaitingKey = false
                        top.awaitingValue = true
                        currentItem = top.pendingEntry!!.second
                        currentInMapKey = top.parentInMapKey
                        break
                    }
                    if (top.awaitingValue) {
                        val idx = top.count
                        if (idx == top.keys.size) {
                            val nextCap = top.keys.size shl 1
                            top.keys = top.keys.copyOf(nextCap)
                            top.values = top.values.copyOf(nextCap)
                        }
                        top.keys[idx] = top.pendingNormKey!!
                        top.values[idx] = completed
                        top.count = idx + 1
                        top.pendingNormKey = null
                        top.pendingEntry = null
                        top.awaitingValue = false
                    }
                    if (top.entries.hasNext()) {
                        val nextEntry = top.entries.next()
                        top.pendingEntry = nextEntry
                        top.awaitingKey = true
                        currentItem = nextEntry.first
                        currentInMapKey = true
                        break
                    }
                    stack.removeLast()
                    val target = CanonicalMap(top.sortOrder)
                    val mapComparator =
                        if (top.sortOrder == CanonicalSortOrder.CORE_DETERMINISTIC) {
                            CoreDeterministicComparator
                        } else {
                            CanonicalComparator
                        }
                    CanonicalKeyCompare.sortAndRejectDuplicates(top.keys, top.values, top.count, mapComparator)
                    target.loadPreSortedNormalized(top.keys, top.values, top.count)
                    completed = CborMap(items = target, tag = top.normalizedTag, chunked = false)
                }
            }
        }
    }
}

private fun normalizeScalarItem(
    item: CborDataItem,
    sortOrder: CanonicalSortOrder,
    inMapKey: Boolean,
): CborDataItem =
    when (item) {
        is CborInteger -> {
            val normTag = normalizeTagChain(item.tag)
            if (!item.hasRawWire && normTag === item.tag) {
                item
            } else {
                CborInteger.trusted(
                    ulongValue = item.ulongValue,
                    majorType = item.majorType,
                    tag = normTag,
                    cbor = null,
                )
            }
        }
        is CborByteString -> {
            val innerTag = item.tag
            if (innerTag != null && (innerTag.ulongValue == 2uL || innerTag.ulongValue == 3uL)) {
                val normOuterTag = normalizeTagChain(innerTag.tag)
                val cachedBuf = if (!item.chunked) item.cachedBufferOrNull() else null
                if (cachedBuf != null) {
                    val seg = cachedBuf.contentSlice()
                    val size = seg.byteSize()
                    if (size > 8L && seg.get(ValueLayout.JAVA_BYTE, 0L) != 0.toByte() &&
                        !item.hasRawWire && !innerTag.hasRawWire && normOuterTag === innerTag.tag
                    ) {
                        return item
                    }
                    if (size <= 8L) {
                        var u = 0uL
                        var p = 0L
                        while (p < size && seg.get(ValueLayout.JAVA_BYTE, p) == 0.toByte()) {
                            p++
                        }
                        while (p < size) {
                            u = (u shl 8) or (seg.get(ValueLayout.JAVA_BYTE, p).toULong() and 0xffuL)
                            p++
                        }
                        val major =
                            if (innerTag.ulongValue == 3uL) {
                                CborMajorType.NEGATIVE_INTEGER
                            } else {
                                CborMajorType.POSITIVE_INTEGER
                            }
                        return CborInteger.trusted(
                            ulongValue = u,
                            majorType = major,
                            tag = normOuterTag,
                            cbor = null,
                        )
                    }
                }
                val rawMag = CborBignum.extractByteStringBytes(item)
                var firstNonZero = 0
                while (firstNonZero < rawMag.size && rawMag[firstNonZero] == 0.toByte()) {
                    firstNonZero++
                }
                val minLen = rawMag.size - firstNonZero
                if (minLen <= 8) {
                    var u = 0uL
                    for (i in firstNonZero until rawMag.size) {
                        u = (u shl 8) or (rawMag[i].toInt() and 0xff).toULong()
                    }
                    val major =
                        if (innerTag.ulongValue == 3uL) {
                            CborMajorType.NEGATIVE_INTEGER
                        } else {
                            CborMajorType.POSITIVE_INTEGER
                        }
                    CborInteger.trusted(
                        ulongValue = u,
                        majorType = major,
                        tag = normOuterTag,
                        cbor = null,
                    )
                } else if (!item.chunked && !item.hasRawWire && firstNonZero == 0 && !innerTag.hasRawWire && normOuterTag === innerTag.tag) {
                    item
                } else {
                    val stripped = if (firstNonZero == 0) rawMag else rawMag.copyOfRange(firstNonZero, rawMag.size)
                    CborByteString(
                        buffer = LongByteBuffer.wrap(stripped),
                        tag = CborTag(innerTag.ulongValue.toLong(), normOuterTag),
                        chunked = false,
                    )
                }
            } else {
                val normTag = normalizeTagChain(item.tag)
                if (!item.chunked && !item.hasRawWire && normTag === item.tag) {
                    item
                } else {
                    CborByteString(
                        buffer = item.toLongByteBuffer(),
                        tag = normTag,
                        chunked = false,
                    )
                }
            }
        }
        is CborTextString -> {
            val normTag = normalizeTagChain(item.tag)
            if (!item.chunked && !item.hasRawWire && normTag === item.tag) {
                item
            } else {
                CborTextString(
                    value = item.value,
                    tag = normTag,
                    chunked = false,
                )
            }
        }
        is CborSimpleValue -> {
            val normTag = normalizeTagChain(item.tag)
            val u = item.unsignedValue.toInt() and 0xff
            val targetType =
                if (u < 24) {
                    CborOtherType.SIMPLE_VALUE
                } else {
                    CborOtherType.SIMPLE_VALUE_NEXT_BYTE
                }
            if (!item.hasRawWire && item.type == targetType && normTag === item.tag) {
                item
            } else {
                CborSimpleValue.trusted(
                    value = item.value,
                    type = targetType,
                    tag = normTag,
                    cbor = null,
                )
            }
        }
        is CborFloat -> {
            val rawBits = item.value.toRawBits()
            val effectiveValue =
                if (inMapKey && (rawBits and Long.MAX_VALUE) == 0L) {
                    Double.fromBits(0L)
                } else {
                    item.value
                }
            val canonicalMode =
                if (sortOrder == CanonicalSortOrder.CORE_DETERMINISTIC) {
                    CanonicalMode.CORE_DETERMINISTIC
                } else {
                    CanonicalMode.LENGTH_FIRST
                }
            val targetType =
                selectShortestFloat(
                    value = effectiveValue,
                    canonicalizeNaN = false,
                    canonicalMode = canonicalMode,
                    onHalf = { CborOtherType.IEEE_754_HALF_PRECISION_FLOAT },
                    onSingle = { CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT },
                    onDouble = { CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT },
                )
            val normTag = normalizeTagChain(item.tag)
            if (!item.hasRawWire &&
                item.type == targetType &&
                rawBits == effectiveValue.toRawBits() &&
                normTag === item.tag
            ) {
                item
            } else {
                CborFloat.trustedWithWidthCode(
                    value = effectiveValue,
                    type = targetType,
                    tag = normTag,
                    widthCode = 0,
                )
            }
        }
        is CborArray, is CborMap -> error("Unreachable container in normalizeScalarItem")
    }
