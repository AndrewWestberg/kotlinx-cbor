package technology.westberg.kotlinx.cbor.canonical

import technology.westberg.kotlinx.cbor.CanonicalMode
import technology.westberg.kotlinx.cbor.CanonicalSortOrder
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborBignum
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborFloat
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMajorType
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborOtherType
import technology.westberg.kotlinx.cbor.model.CborSimpleValue
import technology.westberg.kotlinx.cbor.model.CborSimpleValueType
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTextString
import technology.westberg.kotlinx.cbor.model.InvalidatingMutableCollection
import technology.westberg.kotlinx.cbor.model.InvalidatingMutableIterator
import technology.westberg.kotlinx.cbor.model.InvalidatingMutableSet
import technology.westberg.kotlinx.cbor.model.canEmitLockedRawSlice
import technology.westberg.kotlinx.cbor.model.isRawSliceLocked
import technology.westberg.kotlinx.cbor.selectShortestFloat
import java.lang.foreign.ValueLayout
import java.util.AbstractMap
import java.util.AbstractSet
import java.util.Comparator
import java.util.NavigableMap
import java.util.NavigableSet
import java.util.SortedMap
import java.util.SortedSet
import java.util.TreeMap
import java.util.function.BiFunction
import java.util.function.Function
import java.util.function.Predicate

internal const val SUBTREE_HAS_NAN: Int = 1
internal const val SUBTREE_HAS_LOCKED_OR_RAW: Int = 1 shl 1
internal const val SUBTREE_HAS_NEG_ZERO: Int = 1 shl 2
internal const val SUBTREE_MAYBE_OVERSIZED: Int = 1 shl 3

private const val CMAP_FLAG_DIRTY_KEYS: Int = 1
private const val CMAP_FLAG_HAS_NAN_KEY: Int = 1 shl 1
private const val CMAP_FLAG_HAS_LOCKED_OR_RAW_KEY: Int = 1 shl 2
private const val CMAP_FLAG_HAS_NEG_ZERO_VAL: Int = 1 shl 3
private const val CMAP_FLAG_HAS_NAN_VAL: Int = 1 shl 4
private const val CMAP_FLAG_HAS_LOCKED_OR_RAW_VAL: Int = 1 shl 5
private const val CMAP_FLAG_MAYBE_OVERSIZED: Int = 1 shl 6

private const val MAX_FAST_NORM_DEPTH: Int = 6

internal class SubtreeFlagBox {
    var bits: Int = 0
}

/**
 * Represents a [MutableMap] that stores normalized, canonically sorted CBOR data items.
 *
 * Defaults to [CoreDeterministicComparator] (RFC 8949 section 4.2.1 bytewise lexicographic order)
 * and also supports [CanonicalComparator] (RFC 7049 / RFC 8949 section 4.2.3 length-first canonical order).
 *
 * Keys and values inserted into a [CanonicalMap] are normalized using a bounded fast-path recursion with an
 * iterative fallback for deep trees: unlocked non-preferred wire slices are stripped (while raw slices locked via
 * [technology.westberg.kotlinx.cbor.Cbor.lockRawSlice] are preserved verbatim), indefinite containers and strings are
 * flattened to definite length, nested maps are converted into canonically sorted maps, floating-point values are
 * narrowed to their shortest lossless IEEE 754 width, non-canonical IEEE 754 NaN payloads are rejected with
 * [CborException], 64-bit `Tag 2` / `Tag 3` bignums are demoted to basic [CborInteger]s (with leading zeros stripped
 * on larger bignums), and `-0.0` inside map keys is canonicalized to `+0.0`.
 *
 * Batch insertions ([putAll], the [Map] and [SortedMap] constructors, [canonicalMapOf], [lengthFirstMapOf], and
 * [coreDeterministicMapOf]) reject duplicate normalized keys with [CborException].
 */
public class CanonicalMap : TreeMap<CborDataItem, CborDataItem> {
    @get:JvmSynthetic
    internal val sortOrder: CanonicalSortOrder

    @get:JvmSynthetic
    internal var mutationEpoch: Long = 0L
        private set

    private var recordedSize: Int = 0
    private var stateFlags: Int = 0

    @Transient
    private var snapshotKeys: Array<CborDataItem?>? = null

    @Transient
    private var snapshotValues: Array<CborDataItem?>? = null

    @Transient
    private var snapshotCount: Int = -1

    @Transient
    private var enclosingWrappers: Any? = null

    @Transient
    private var flagBox: SubtreeFlagBox? = null

    /**
     * Creates an empty [CanonicalMap] ordered by [CanonicalSortOrder.CORE_DETERMINISTIC].
     */
    public constructor() : this(CanonicalSortOrder.CORE_DETERMINISTIC)

    /**
     * Creates an empty [CanonicalMap] using the supplied `comparator`.
     *
     * Selects [CanonicalSortOrder.LENGTH_FIRST] normalization when `comparator` is [CanonicalComparator],
     * and [CanonicalSortOrder.CORE_DETERMINISTIC] otherwise.
     *
     * @param comparator Comparator used to order normalized keys in this map.
     */
    public constructor(comparator: Comparator<in CborDataItem>) : super(comparator) {
        this.sortOrder =
            if (comparator === CanonicalComparator) {
                CanonicalSortOrder.LENGTH_FIRST
            } else {
                CanonicalSortOrder.CORE_DETERMINISTIC
            }
    }

    /**
     * Creates an empty [CanonicalMap] ordered according to `order`.
     *
     * @param order Canonical key ordering rule ([CanonicalSortOrder.CORE_DETERMINISTIC] or [CanonicalSortOrder.LENGTH_FIRST]).
     */
    public constructor(order: CanonicalSortOrder) : super(
        when (order) {
            CanonicalSortOrder.CORE_DETERMINISTIC -> CoreDeterministicComparator
            CanonicalSortOrder.LENGTH_FIRST -> CanonicalComparator
        },
    ) {
        this.sortOrder = order
    }

    /**
     * Creates a [CanonicalMap] ordered by [CanonicalSortOrder.CORE_DETERMINISTIC] populated from `m`.
     *
     * Normalizes all keys and values and rejects duplicate normalized keys with [CborException].
     *
     * @param m Source map whose entries are normalized and inserted.
     * @throws CborException If any entry fails canonical normalization (such as non-canonical NaN) or two keys collide after normalization.
     */
    @Throws(CborException::class)
    public constructor(m: Map<out CborDataItem, CborDataItem>) : this(m, CanonicalSortOrder.CORE_DETERMINISTIC)

    /**
     * Creates a [CanonicalMap] ordered according to `order` and populated from `m`.
     *
     * Normalizes all keys and values and rejects duplicate normalized keys with [CborException].
     *
     * @param m Source map whose entries are normalized and inserted.
     * @param order Canonical key ordering rule to enforce.
     * @throws CborException If any entry fails canonical normalization (such as non-canonical NaN) or two keys collide after normalization.
     */
    @Throws(CborException::class)
    public constructor(
        m: Map<out CborDataItem, CborDataItem>,
        order: CanonicalSortOrder,
    ) : this(order) {
        putAll(m)
    }

    /**
     * Creates a [CanonicalMap] populated from `m`, inheriting length-first ordering if `m` uses [CanonicalComparator] or length-first [CanonicalMap] ordering.
     *
     * Otherwise uses [CanonicalSortOrder.CORE_DETERMINISTIC]. Normalizes entries and rejects duplicate normalized keys with [CborException].
     *
     * @param m Source sorted map whose entries are normalized and inserted.
     * @throws CborException If any entry fails canonical normalization (such as non-canonical NaN) or two keys collide after normalization.
     */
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

    private fun acquireFlagBox(): SubtreeFlagBox {
        var box = flagBox
        if (box == null) {
            box = SubtreeFlagBox()
            flagBox = box
        }
        box.bits = 0
        return box
    }

    private fun syncIfExternallyShrunk() {
        val actual = super.size
        if (actual == 0 && recordedSize != 0) {
            stateFlags = 0
            recordedSize = 0
            snapshotKeys = null
            snapshotValues = null
            snapshotCount = -1
            mutationEpoch++
            notifyEnclosingWrappers()
        } else if (actual != recordedSize) {
            recordedSize = actual
            snapshotKeys = null
            snapshotValues = null
            snapshotCount = -1
            mutationEpoch++
            notifyEnclosingWrappers()
        }
    }

    private fun onSelfMutated() {
        val actual = super.size
        if (actual == 0) {
            stateFlags = 0
        }
        recordedSize = actual
        snapshotKeys = null
        snapshotValues = null
        snapshotCount = -1
        mutationEpoch++
        notifyEnclosingWrappers()
    }

    @JvmSynthetic
    internal fun markKeysDirty() {
        stateFlags = stateFlags or CMAP_FLAG_DIRTY_KEYS
        snapshotKeys = null
        snapshotValues = null
        snapshotCount = -1
        mutationEpoch++
        notifyEnclosingWrappers()
    }

    @JvmSynthetic
    internal fun addEnclosingWrapper(wrapper: CborMap) {
        when (val existing = enclosingWrappers) {
            null -> enclosingWrappers = wrapper
            is CborMap -> {
                if (existing !== wrapper) {
                    val list = ArrayList<CborMap>(2)
                    list.add(existing)
                    list.add(wrapper)
                    enclosingWrappers = list
                }
            }
            is ArrayList<*> -> {
                @Suppress("UNCHECKED_CAST")
                val list = existing as ArrayList<CborMap>
                for (i in 0 until list.size) {
                    if (list[i] === wrapper) return
                }
                if (list.size < 8) {
                    list.add(wrapper)
                }
            }
        }
    }

    @JvmSynthetic
    internal fun onWrapperMutated() {
        onSelfMutated()
    }

    private fun notifyEnclosingWrappers() {
        when (val w = enclosingWrappers) {
            null -> {}
            is CborMap -> w.invalidateCbor()
            is ArrayList<*> -> {
                for (i in 0 until w.size) {
                    (w[i] as CborMap).invalidateCbor()
                }
            }
        }
    }

    @JvmSynthetic
    internal fun isCleanForSortOrder(expectedOrder: CanonicalSortOrder): Boolean {
        val expectedComparator =
            if (expectedOrder == CanonicalSortOrder.CORE_DETERMINISTIC) {
                CoreDeterministicComparator
            } else {
                CanonicalComparator
            }
        if (comparator() !== expectedComparator) return false
        if (super.isEmpty()) return true
        return (stateFlags and (CMAP_FLAG_DIRTY_KEYS or CMAP_FLAG_HAS_LOCKED_OR_RAW_KEY)) == 0
    }

    @JvmSynthetic
    internal fun isCleanForAnyStandardSortOrder(): Boolean {
        val cmp = comparator()
        if (cmp !== CoreDeterministicComparator && cmp !== CanonicalComparator) return false
        if (super.isEmpty()) return true
        return (stateFlags and (CMAP_FLAG_DIRTY_KEYS or CMAP_FLAG_HAS_LOCKED_OR_RAW_KEY)) == 0
    }

    @JvmSynthetic
    internal fun isCleanForPreSortedEncoding(
        expectedOrder: CanonicalSortOrder,
        disallowNaN: Boolean,
    ): Boolean {
        val expectedComparator =
            if (expectedOrder == CanonicalSortOrder.CORE_DETERMINISTIC) {
                CoreDeterministicComparator
            } else {
                CanonicalComparator
            }
        if (comparator() !== expectedComparator) return false
        if (super.isEmpty()) return true
        val forbidden =
            if (disallowNaN) {
                CMAP_FLAG_DIRTY_KEYS or CMAP_FLAG_HAS_LOCKED_OR_RAW_KEY or CMAP_FLAG_HAS_NAN_KEY
            } else {
                CMAP_FLAG_DIRTY_KEYS or CMAP_FLAG_HAS_LOCKED_OR_RAW_KEY
            }
        return (stateFlags and forbidden) == 0
    }

    @JvmSynthetic
    internal fun isCleanForPlainUniqueKeys(disallowNaN: Boolean): Boolean {
        val cmp = comparator()
        if (cmp !== CoreDeterministicComparator && cmp !== CanonicalComparator) return false
        if (super.isEmpty()) return true
        val forbidden =
            if (disallowNaN) {
                CMAP_FLAG_DIRTY_KEYS or CMAP_FLAG_HAS_NAN_KEY
            } else {
                CMAP_FLAG_DIRTY_KEYS
            }
        return (stateFlags and forbidden) == 0
    }

    @JvmSynthetic
    internal fun hasNegativeZeroInValues(): Boolean =
        !super.isEmpty() && (stateFlags and CMAP_FLAG_HAS_NEG_ZERO_VAL) != 0

    @JvmSynthetic
    internal fun exportSubtreeFlags(): Int {
        if (super.isEmpty()) return 0
        val f = stateFlags
        var out = 0
        if ((f and (CMAP_FLAG_HAS_NAN_KEY or CMAP_FLAG_HAS_NAN_VAL)) != 0) out = out or SUBTREE_HAS_NAN
        if ((f and (CMAP_FLAG_HAS_LOCKED_OR_RAW_KEY or CMAP_FLAG_HAS_LOCKED_OR_RAW_VAL)) != 0) out = out or SUBTREE_HAS_LOCKED_OR_RAW
        if ((f and CMAP_FLAG_HAS_NEG_ZERO_VAL) != 0) out = out or SUBTREE_HAS_NEG_ZERO
        if ((f and CMAP_FLAG_MAYBE_OVERSIZED) != 0) out = out or SUBTREE_MAYBE_OVERSIZED
        return out
    }

    @JvmSynthetic
    internal fun hasCleanSnapshot(): Boolean =
        snapshotKeys != null && snapshotCount == super.size && (stateFlags and CMAP_FLAG_DIRTY_KEYS) == 0

    @JvmSynthetic
    internal fun cleanSnapshotKeysOrNull(): Array<CborDataItem?>? =
        if (hasCleanSnapshot()) snapshotKeys else null

    @JvmSynthetic
    internal fun cleanSnapshotValuesOrNull(): Array<CborDataItem?>? =
        if (hasCleanSnapshot()) snapshotValues else null

    @JvmSynthetic
    internal fun cleanSnapshotCount(): Int = snapshotCount

    @JvmSynthetic
    internal fun ensureCleanSnapshot(): Int {
        val n = super.size
        if (n == 0) {
            snapshotKeys = EMPTY_SNAPSHOT_ITEMS
            snapshotValues = EMPTY_SNAPSHOT_ITEMS
            snapshotCount = 0
            recordedSize = 0
            return 0
        }
        if (snapshotKeys != null && snapshotCount == n && (stateFlags and CMAP_FLAG_DIRTY_KEYS) == 0) {
            return n
        }
        val ks = arrayOfNulls<CborDataItem>(n)
        val vs = arrayOfNulls<CborDataItem>(n)
        var i = 0
        for ((k, v) in super.entries) {
            ks[i] = k
            vs[i] = v
            i++
        }
        snapshotKeys = ks
        snapshotValues = vs
        snapshotCount = i
        recordedSize = i
        return i
    }

    private fun recordKeyInserted(
        normKey: CborDataItem,
        keySubtreeBits: Int,
    ) {
        var f = stateFlags
        if ((keySubtreeBits and SUBTREE_HAS_NAN) != 0) f = f or CMAP_FLAG_HAS_NAN_KEY
        if ((keySubtreeBits and SUBTREE_HAS_LOCKED_OR_RAW) != 0) f = f or CMAP_FLAG_HAS_LOCKED_OR_RAW_KEY
        if ((keySubtreeBits and SUBTREE_MAYBE_OVERSIZED) != 0) f = f or CMAP_FLAG_MAYBE_OVERSIZED
        stateFlags = f
        if (normKey.canPropagateInvalidation()) {
            normKey.registerCanonicalKeySubtree(this)
        }
    }

    private fun recordValueInserted(valSubtreeBits: Int) {
        var f = stateFlags
        if ((valSubtreeBits and SUBTREE_HAS_NEG_ZERO) != 0) f = f or CMAP_FLAG_HAS_NEG_ZERO_VAL
        if ((valSubtreeBits and SUBTREE_HAS_NAN) != 0) f = f or CMAP_FLAG_HAS_NAN_VAL
        if ((valSubtreeBits and SUBTREE_HAS_LOCKED_OR_RAW) != 0) f = f or CMAP_FLAG_HAS_LOCKED_OR_RAW_VAL
        if ((valSubtreeBits and SUBTREE_MAYBE_OVERSIZED) != 0) f = f or CMAP_FLAG_MAYBE_OVERSIZED
        stateFlags = f
    }

    private fun normalizeKey(key: CborDataItem): CborDataItem {
        if (!key.isRawSliceLocked && key !is CborArray && key !is CborMap) {
            if (key.tag != null) {
                CborBignum.validateNormalizableTagChain(key)
            }
            val norm = normalizeScalarItem(key, sortOrder, inMapKey = true)
            val bits = scalarSubtreeFlags(norm)
            if (bits != 0 || norm.canPropagateInvalidation()) {
                recordKeyInserted(norm, bits)
            }
            return norm
        }
        val box = acquireFlagBox()
        val norm = normalizeCanonicalItemWithFlags(key, sortOrder = sortOrder, inMapKey = true, flagBox = box)
        recordKeyInserted(norm, box.bits)
        return norm
    }

    private fun normalizeValue(value: CborDataItem): CborDataItem {
        if (!value.isRawSliceLocked && value !is CborArray && value !is CborMap) {
            if (value.tag != null) {
                CborBignum.validateNormalizableTagChain(value)
            }
            val norm = normalizeScalarItem(value, sortOrder, inMapKey = false)
            val bits = scalarSubtreeFlags(norm)
            if (bits != 0) {
                recordValueInserted(bits)
            }
            return norm
        }
        val box = acquireFlagBox()
        val norm = normalizeCanonicalItemWithFlags(value, sortOrder = sortOrder, inMapKey = false, flagBox = box)
        recordValueInserted(box.bits)
        return norm
    }

    @JvmSynthetic
    internal fun rawEntries(): MutableSet<MutableMap.MutableEntry<CborDataItem, CborDataItem>> = super.entries

    @JvmSynthetic
    internal fun loadPreSortedNormalized(
        keys: Array<CborDataItem?>,
        values: Array<CborDataItem?>,
        count: Int,
        batchMapFlags: Int = 0,
        retainArraysAsSnapshot: Boolean = false,
    ) {
        if (count <= 0) return
        syncIfExternallyShrunk()
        for (i in 0 until count) {
            val k = keys[i]!!
            if (k.canPropagateInvalidation()) {
                k.registerCanonicalKeySubtree(this)
            }
        }
        stateFlags = stateFlags or (batchMapFlags and CMAP_FLAG_DIRTY_KEYS.inv())
        if (super.isEmpty()) {
            super.putAll(PreSortedCanonicalMapView(keys, values, count, comparator()))
            recordedSize = super.size
            if (retainArraysAsSnapshot && recordedSize == count) {
                snapshotKeys = keys
                snapshotValues = values
                snapshotCount = count
            } else {
                snapshotKeys = null
                snapshotValues = null
                snapshotCount = -1
            }
        } else {
            for (i in 0 until count) {
                super.put(keys[i]!!, values[i]!!)
            }
            recordedSize = super.size
            snapshotKeys = null
            snapshotValues = null
            snapshotCount = -1
        }
        mutationEpoch++
        notifyEnclosingWrappers()
    }

    @JvmSynthetic
    internal fun putNormalizedBatch(pairs: Iterable<Pair<CborDataItem, CborDataItem>>) {
        val initialCap =
            when (pairs) {
                is Collection<*> -> pairs.size
                else -> 16
            }
        if (pairs is Collection<*> && initialCap == 0) return
        syncIfExternallyShrunk()
        var keys = arrayOfNulls<CborDataItem>(maxOf(initialCap, 4))
        var values = arrayOfNulls<CborDataItem>(keys.size)
        var count = 0
        var batchFlags = 0
        val box = acquireFlagBox()
        for ((k, v) in pairs) {
            if (count == keys.size) {
                val nextCap = keys.size shl 1
                keys = keys.copyOf(nextCap)
                values = values.copyOf(nextCap)
            }
            box.bits = 0
            val nk = normalizeCanonicalItemWithFlags(k, sortOrder = sortOrder, inMapKey = true, flagBox = box)
            val kBits = box.bits
            if ((kBits and SUBTREE_HAS_NAN) != 0) batchFlags = batchFlags or CMAP_FLAG_HAS_NAN_KEY
            if ((kBits and SUBTREE_HAS_LOCKED_OR_RAW) != 0) batchFlags = batchFlags or CMAP_FLAG_HAS_LOCKED_OR_RAW_KEY

            box.bits = 0
            val nv = normalizeCanonicalItemWithFlags(v, sortOrder = sortOrder, inMapKey = false, flagBox = box)
            val vBits = box.bits
            if ((vBits and SUBTREE_HAS_NEG_ZERO) != 0) batchFlags = batchFlags or CMAP_FLAG_HAS_NEG_ZERO_VAL
            if ((vBits and SUBTREE_HAS_NAN) != 0) batchFlags = batchFlags or CMAP_FLAG_HAS_NAN_VAL
            if ((vBits and SUBTREE_HAS_LOCKED_OR_RAW) != 0) batchFlags = batchFlags or CMAP_FLAG_HAS_LOCKED_OR_RAW_VAL

            keys[count] = nk
            values[count] = nv
            count++
        }
        if (count == 0) return
        CanonicalKeyCompare.sortAndRejectDuplicates(keys, values, count, activeComparator())
        loadPreSortedNormalized(keys, values, count, batchMapFlags = batchFlags, retainArraysAsSnapshot = true)
    }

    /**
     * Associates the canonically normalized [value] with the canonically normalized [key] in this map.
     *
     * Replaces any existing mapping for the normalized key and invalidates enclosing [CborMap] wire slices.
     *
     * @param key Map key to normalize and insert.
     * @param value Map value to normalize and associate with [key].
     * @return The previous value associated with the normalized key, or `null` if none existed.
     * @throws CborException If [key] or [value] fails canonical normalization (such as non-canonical NaN or malformed bignum tags).
     */
    override fun put(
        key: CborDataItem,
        value: CborDataItem,
    ): CborDataItem? {
        syncIfExternallyShrunk()
        val prev = super.put(normalizeKey(key), normalizeValue(value))
        onSelfMutated()
        return prev
    }

    /**
     * Normalizes and inserts all entries from [from], rejecting duplicate normalized keys within the batch.
     *
     * Invalidates enclosing [CborMap] wire slices when entries are added or updated.
     *
     * @param from Source map whose entries are normalized and inserted.
     * @throws CborException If any entry fails canonical normalization or two entries in [from] collide after key normalization.
     */
    override fun putAll(from: Map<out CborDataItem, CborDataItem>) {
        if (from === this) return
        if (from is CborMap) {
            val rawPairs = from.materializeStreamingPairsForEncoding()
            if (rawPairs != null) {
                putNormalizedBatch(rawPairs)
                return
            }
            val backing = from.mapStorageOrNull()
            if (backing is CanonicalMap) {
                putAllFromCanonicalMap(backing)
                return
            }
        }
        if (from is CanonicalMap) {
            putAllFromCanonicalMap(from)
            return
        }
        val expectedSize = from.size
        if (expectedSize == 0) return
        syncIfExternallyShrunk()

        var keys = arrayOfNulls<CborDataItem>(expectedSize)
        var values = arrayOfNulls<CborDataItem>(expectedSize)
        var count = 0
        var batchFlags = 0
        val box = acquireFlagBox()
        for ((k, v) in from) {
            if (count == keys.size) {
                val nextCap = maxOf(keys.size shl 1, 4)
                keys = keys.copyOf(nextCap)
                values = values.copyOf(nextCap)
            }
            box.bits = 0
            val nk = normalizeCanonicalItemWithFlags(k, sortOrder = sortOrder, inMapKey = true, flagBox = box)
            val kBits = box.bits
            if ((kBits and SUBTREE_HAS_NAN) != 0) batchFlags = batchFlags or CMAP_FLAG_HAS_NAN_KEY
            if ((kBits and SUBTREE_HAS_LOCKED_OR_RAW) != 0) batchFlags = batchFlags or CMAP_FLAG_HAS_LOCKED_OR_RAW_KEY

            box.bits = 0
            val nv = normalizeCanonicalItemWithFlags(v, sortOrder = sortOrder, inMapKey = false, flagBox = box)
            val vBits = box.bits
            if ((vBits and SUBTREE_HAS_NEG_ZERO) != 0) batchFlags = batchFlags or CMAP_FLAG_HAS_NEG_ZERO_VAL
            if ((vBits and SUBTREE_HAS_NAN) != 0) batchFlags = batchFlags or CMAP_FLAG_HAS_NAN_VAL
            if ((vBits and SUBTREE_HAS_LOCKED_OR_RAW) != 0) batchFlags = batchFlags or CMAP_FLAG_HAS_LOCKED_OR_RAW_VAL

            keys[count] = nk
            values[count] = nv
            count++
        }
        if (count == 0) return
        CanonicalKeyCompare.sortAndRejectDuplicates(keys, values, count, activeComparator())
        loadPreSortedNormalized(keys, values, count, batchMapFlags = batchFlags, retainArraysAsSnapshot = true)
    }

    private fun putAllFromCanonicalMap(from: CanonicalMap) {
        val expectedSize = from.size
        if (expectedSize == 0) return
        syncIfExternallyShrunk()

        if (from.sortOrder == sortOrder &&
            from.comparator() === comparator() &&
            (from.stateFlags and CMAP_FLAG_DIRTY_KEYS) == 0 &&
            (from.comparator() === CoreDeterministicComparator || from.comparator() === CanonicalComparator)
        ) {
            val snapKs = from.cleanSnapshotKeysOrNull()
            val snapVs = from.cleanSnapshotValuesOrNull()
            if (snapKs != null && snapVs != null) {
                val n = from.cleanSnapshotCount()
                loadPreSortedNormalized(
                    keys = snapKs.copyOf(n),
                    values = snapVs.copyOf(n),
                    count = n,
                    batchMapFlags = from.stateFlags and CMAP_FLAG_DIRTY_KEYS.inv(),
                    retainArraysAsSnapshot = true,
                )
                return
            }
            var keys = arrayOfNulls<CborDataItem>(expectedSize)
            var values = arrayOfNulls<CborDataItem>(expectedSize)
            var count = 0
            for ((k, v) in from) {
                if (count == keys.size) {
                    val nextCap = keys.size shl 1
                    keys = keys.copyOf(nextCap)
                    values = values.copyOf(nextCap)
                }
                keys[count] = k
                values[count] = v
                count++
            }
            loadPreSortedNormalized(
                keys = keys,
                values = values,
                count = count,
                batchMapFlags = from.stateFlags and CMAP_FLAG_DIRTY_KEYS.inv(),
                retainArraysAsSnapshot = true,
            )
            return
        }

        var keys = arrayOfNulls<CborDataItem>(expectedSize)
        var values = arrayOfNulls<CborDataItem>(expectedSize)
        var count = 0
        var batchFlags = 0
        val box = acquireFlagBox()
        for ((k, v) in from) {
            if (count == keys.size) {
                val nextCap = maxOf(keys.size shl 1, 4)
                keys = keys.copyOf(nextCap)
                values = values.copyOf(nextCap)
            }
            box.bits = 0
            val nk = normalizeCanonicalItemWithFlags(k, sortOrder = sortOrder, inMapKey = true, flagBox = box)
            val kBits = box.bits
            if ((kBits and SUBTREE_HAS_NAN) != 0) batchFlags = batchFlags or CMAP_FLAG_HAS_NAN_KEY
            if ((kBits and SUBTREE_HAS_LOCKED_OR_RAW) != 0) batchFlags = batchFlags or CMAP_FLAG_HAS_LOCKED_OR_RAW_KEY

            box.bits = 0
            val nv = normalizeCanonicalItemWithFlags(v, sortOrder = sortOrder, inMapKey = false, flagBox = box)
            val vBits = box.bits
            if ((vBits and SUBTREE_HAS_NEG_ZERO) != 0) batchFlags = batchFlags or CMAP_FLAG_HAS_NEG_ZERO_VAL
            if ((vBits and SUBTREE_HAS_NAN) != 0) batchFlags = batchFlags or CMAP_FLAG_HAS_NAN_VAL
            if ((vBits and SUBTREE_HAS_LOCKED_OR_RAW) != 0) batchFlags = batchFlags or CMAP_FLAG_HAS_LOCKED_OR_RAW_VAL

            keys[count] = nk
            values[count] = nv
            count++
        }
        if (count == 0) return
        CanonicalKeyCompare.sortAndRejectDuplicates(keys, values, count, activeComparator())
        loadPreSortedNormalized(keys, values, count, batchMapFlags = batchFlags, retainArraysAsSnapshot = true)
    }

    /**
     * Inserts the canonically normalized [value] for the normalized [key] if no mapping already exists.
     *
     * @param key Map key to normalize and check.
     * @param value Map value to normalize and insert if absent.
     * @return The existing value associated with the normalized key, or `null` if the new mapping was inserted.
     * @throws CborException If [key] or [value] fails canonical normalization.
     */
    override fun putIfAbsent(
        key: CborDataItem,
        value: CborDataItem,
    ): CborDataItem? {
        syncIfExternallyShrunk()
        val prev = super.putIfAbsent(normalizeKey(key), normalizeValue(value))
        if (prev == null) onSelfMutated()
        return prev
    }

    /**
     * Removes the mapping for [key] if present and invalidates cached snapshots and enclosing [CborMap] wire slices.
     *
     * @param key Key whose mapping should be removed.
     * @return The previous value associated with [key], or `null` if absent.
     */
    override fun remove(key: CborDataItem): CborDataItem? {
        val sizeBefore = super.size
        val prev = super.remove(key)
        if (prev != null || super.size != sizeBefore) onSelfMutated()
        return prev
    }

    /**
     * Removes the entry for [key] only if currently mapped to [value], invalidating enclosing wire slices on removal.
     *
     * @param key Key whose mapping should be removed.
     * @param value Expected value currently associated with [key].
     * @return `true` if the entry was removed.
     */
    override fun remove(
        key: CborDataItem,
        value: CborDataItem,
    ): Boolean = super.remove(key, value).also { if (it) onSelfMutated() }

    /**
     * Replaces the entry for the normalized [key] with the normalized [value] only if currently mapped.
     *
     * @param key Map key to normalize and look up.
     * @param value Replacement value to normalize.
     * @return The previous value associated with the normalized key, or `null` if absent.
     * @throws CborException If [key] or [value] fails canonical normalization.
     */
    override fun replace(
        key: CborDataItem,
        value: CborDataItem,
    ): CborDataItem? {
        syncIfExternallyShrunk()
        return super.replace(normalizeKey(key), normalizeValue(value)).also { if (it != null) onSelfMutated() }
    }

    /**
     * Replaces the entry for the normalized [key] only if currently mapped to the normalized [oldValue].
     *
     * @param key Map key to normalize and look up.
     * @param oldValue Expected value to normalize and match.
     * @param newValue Replacement value to normalize and store.
     * @return `true` if the value was replaced.
     * @throws CborException If [key], [oldValue], or [newValue] fails canonical normalization.
     */
    override fun replace(
        key: CborDataItem,
        oldValue: CborDataItem,
        newValue: CborDataItem,
    ): Boolean {
        syncIfExternallyShrunk()
        return super.replace(normalizeKey(key), normalizeValue(oldValue), normalizeValue(newValue)).also {
            if (it) onSelfMutated()
        }
    }

    /**
     * Replaces every entry's value with the canonically normalized result of [function].
     *
     * @param function Remapping function computing the new value for each key-value pair.
     * @throws CborException If any computed replacement value fails canonical normalization.
     */
    override fun replaceAll(function: BiFunction<in CborDataItem, in CborDataItem, out CborDataItem>) {
        syncIfExternallyShrunk()
        if (super.isEmpty()) return
        super.replaceAll { k, v ->
            normalizeValue(function.apply(k, v))
        }
        onSelfMutated()
    }

    /**
     * Computes, normalizes, and inserts a value for the normalized [key] if it is not already mapped.
     *
     * @param key Map key to normalize and look up.
     * @param mappingFunction Function invoked to compute a value when [key] is absent.
     * @return The existing or newly computed and normalized value.
     * @throws CborException If [key] or the computed value fails canonical normalization.
     */
    override fun computeIfAbsent(
        key: CborDataItem,
        mappingFunction: Function<in CborDataItem, out CborDataItem>,
    ): CborDataItem {
        syncIfExternallyShrunk()
        var mutated = false
        val res =
            super.computeIfAbsent(normalizeKey(key)) { k ->
                val computed: CborDataItem? = mappingFunction.apply(k)
                @Suppress("UNCHECKED_CAST")
                (
                    computed?.let {
                        mutated = true
                        normalizeValue(it)
                    } as CborDataItem
                )
            }
        if (mutated) onSelfMutated()
        return res
    }

    /**
     * Recomputes and normalizes the value for the normalized [key] if currently mapped, removing it if [remappingFunction] returns `null`.
     *
     * @param key Map key to normalize and look up.
     * @param remappingFunction Function computing the replacement value or `null` to remove the entry.
     * @return The new normalized value, or `null` if absent or removed.
     * @throws CborException If [key] or the non-null replacement value fails canonical normalization.
     */
    override fun computeIfPresent(
        key: CborDataItem,
        remappingFunction: BiFunction<in CborDataItem, in CborDataItem, out CborDataItem?>,
    ): CborDataItem? {
        syncIfExternallyShrunk()
        var invoked = false
        val res =
            super.computeIfPresent(normalizeKey(key)) { k, existing ->
                invoked = true
                remappingFunction.apply(k, existing)?.let { normalizeValue(it) }
            }
        if (invoked) onSelfMutated()
        return res
    }

    /**
     * Computes and normalizes a new mapping for the normalized [key], removing the entry if [remappingFunction] returns `null`.
     *
     * @param key Map key to normalize and look up.
     * @param remappingFunction Function computing the new value from the normalized key and current value (or `null`), or returning `null` to remove.
     * @return The new normalized value, or `null` if removed or absent.
     * @throws CborException If [key] or the non-null computed value fails canonical normalization.
     */
    override fun compute(
        key: CborDataItem,
        remappingFunction: BiFunction<in CborDataItem, in CborDataItem?, out CborDataItem?>,
    ): CborDataItem? {
        syncIfExternallyShrunk()
        val sizeBefore = super.size
        var wrote = false
        val res =
            super.compute(normalizeKey(key)) { k, existing ->
                remappingFunction.apply(k, existing)?.let {
                    wrote = true
                    normalizeValue(it)
                }
            }
        if (wrote || super.size != sizeBefore) onSelfMutated()
        return res
    }

    /**
     * Associates the normalized [value] with the normalized [key], or merges it with the existing value via [remappingFunction].
     *
     * Removes the mapping if [remappingFunction] returns `null`.
     *
     * @param key Map key to normalize and update.
     * @param value Incoming value to normalize and associate or merge.
     * @param remappingFunction Function combining the existing and normalized incoming values, or returning `null` to remove.
     * @return The resulting normalized value, or `null` if removed.
     * @throws CborException If [key], [value], or the merged result fails canonical normalization.
     */
    override fun merge(
        key: CborDataItem,
        value: CborDataItem,
        remappingFunction: BiFunction<in CborDataItem, in CborDataItem, out CborDataItem?>,
    ): CborDataItem? {
        syncIfExternallyShrunk()
        val normIncoming = normalizeValue(value)
        val res =
            super.merge(normalizeKey(key), normIncoming) { existing, incoming ->
                val merged = remappingFunction.apply(existing, incoming)
                if (merged === normIncoming) normIncoming else merged?.let { normalizeValue(it) }
            }
        onSelfMutated()
        return res
    }

    /**
     * Removes all entries from this map and invalidates cached snapshots and enclosing [CborMap] wire slices if non-empty.
     */
    override fun clear() {
        if (super.isEmpty()) return
        super.clear()
        onSelfMutated()
    }

    /**
     * Removes and returns the entry associated with the least key in this map, or `null` if the map is empty.
     *
     * Invalidates cached snapshots and enclosing [CborMap] wire slices when an entry is removed.
     *
     * @return The removed least-key entry, or `null` if empty.
     */
    override fun pollFirstEntry(): MutableMap.MutableEntry<CborDataItem, CborDataItem>? {
        val removed = super.pollFirstEntry()
        if (removed != null) onSelfMutated()
        return removed
    }

    /**
     * Removes and returns the entry associated with the greatest key in this map, or `null` if the map is empty.
     *
     * Invalidates cached snapshots and enclosing [CborMap] wire slices when an entry is removed.
     *
     * @return The removed greatest-key entry, or `null` if empty.
     */
    override fun pollLastEntry(): MutableMap.MutableEntry<CborDataItem, CborDataItem>? {
        val removed = super.pollLastEntry()
        if (removed != null) onSelfMutated()
        return removed
    }

    /**
     * Mutable set view of the normalized keys in canonical order.
     *
     * Removals through this view invalidate cached snapshots and enclosing [CborMap] wire slices.
     */
    override val keys: MutableSet<CborDataItem>
        get() = InvalidatingMutableSet(super.keys, ::onSelfMutated)

    /**
     * Returns a [NavigableSet] view of the normalized keys in canonical order.
     *
     * Removals through this view or any derived sub-view invalidate cached snapshots and enclosing [CborMap] wire slices.
     *
     * @return A navigable set view of the keys in this map.
     */
    override fun navigableKeySet(): NavigableSet<CborDataItem> =
        CanonicalNavigableKeySet(super.navigableKeySet(), ::onSelfMutated)

    /**
     * Returns a reverse-order [NavigableSet] view of the normalized keys.
     *
     * Removals through this view or any derived sub-view invalidate cached snapshots and enclosing [CborMap] wire slices.
     *
     * @return A reverse-order navigable set view of the keys in this map.
     */
    override fun descendingKeySet(): NavigableSet<CborDataItem> =
        CanonicalNavigableKeySet(super.descendingKeySet(), ::onSelfMutated)

    /**
     * Mutable collection view of the normalized values in canonical key order.
     *
     * Removals through this view invalidate cached snapshots and enclosing [CborMap] wire slices.
     */
    override val values: MutableCollection<CborDataItem>
        get() = InvalidatingMutableCollection(super.values, ::onSelfMutated)

    /**
     * Mutable set view of the map entries in canonical key order.
     *
     * Calling `setValue` on an entry normalizes the replacement value and invalidates enclosing [CborMap] wire slices.
     */
    override val entries: MutableSet<MutableMap.MutableEntry<CborDataItem, CborDataItem>>
        get() = CanonicalEntrySet(super.entries, ::normalizeValue, ::onSelfMutated)

    private fun wrapNavigableView(view: NavigableMap<CborDataItem, CborDataItem>): NavigableMap<CborDataItem, CborDataItem> =
        CanonicalNavigableMapView(
            delegate = view,
            normalizeKey = ::normalizeKey,
            normalizeValue = ::normalizeValue,
            syncIfExternallyShrunk = ::syncIfExternallyShrunk,
            onMutate = ::onSelfMutated,
        )

    /**
     * Returns a reverse-order [NavigableMap] view of the mappings in this map.
     *
     * Writes through this view enforce canonical normalization and mutations invalidate cached snapshots and enclosing [CborMap] wire slices.
     *
     * @return A reverse-order navigable view backed by this map.
     */
    override fun descendingMap(): NavigableMap<CborDataItem, CborDataItem> =
        wrapNavigableView(super.descendingMap())

    /**
     * Returns a [NavigableMap] view of the portion of this map whose keys range from [fromKey] to [toKey].
     *
     * Writes through this view enforce canonical normalization and mutations invalidate cached snapshots and enclosing [CborMap] wire slices.
     *
     * @param fromKey Low endpoint of the keys in the returned map.
     * @param fromInclusive `true` if the low endpoint is to be included in the returned view.
     * @param toKey High endpoint of the keys in the returned map.
     * @param toInclusive `true` if the high endpoint is to be included in the returned view.
     * @return A navigable submap view backed by this map.
     */
    override fun subMap(
        fromKey: CborDataItem,
        fromInclusive: Boolean,
        toKey: CborDataItem,
        toInclusive: Boolean,
    ): NavigableMap<CborDataItem, CborDataItem> =
        wrapNavigableView(super.subMap(fromKey, fromInclusive, toKey, toInclusive))

    /**
     * Returns a [SortedMap] view of the portion of this map whose keys range from [fromKey], inclusive, to [toKey], exclusive.
     *
     * Writes through this view enforce canonical normalization and mutations invalidate cached snapshots and enclosing [CborMap] wire slices.
     *
     * @param fromKey Low endpoint (inclusive) of the keys in the returned map.
     * @param toKey High endpoint (exclusive) of the keys in the returned map.
     * @return A sorted submap view backed by this map.
     */
    override fun subMap(
        fromKey: CborDataItem,
        toKey: CborDataItem,
    ): SortedMap<CborDataItem, CborDataItem> =
        wrapNavigableView(super.subMap(fromKey, true, toKey, false))

    /**
     * Returns a [NavigableMap] view of the portion of this map whose keys are less than (or equal to, if [inclusive] is `true`) [toKey].
     *
     * Writes through this view enforce canonical normalization and mutations invalidate cached snapshots and enclosing [CborMap] wire slices.
     *
     * @param toKey High endpoint of the keys in the returned map.
     * @param inclusive `true` if the high endpoint is to be included in the returned view.
     * @return A navigable head-map view backed by this map.
     */
    override fun headMap(
        toKey: CborDataItem,
        inclusive: Boolean,
    ): NavigableMap<CborDataItem, CborDataItem> =
        wrapNavigableView(super.headMap(toKey, inclusive))

    /**
     * Returns a [SortedMap] view of the portion of this map whose keys are strictly less than [toKey].
     *
     * Writes through this view enforce canonical normalization and mutations invalidate cached snapshots and enclosing [CborMap] wire slices.
     *
     * @param toKey High endpoint (exclusive) of the keys in the returned map.
     * @return A sorted head-map view backed by this map.
     */
    override fun headMap(toKey: CborDataItem): SortedMap<CborDataItem, CborDataItem> =
        wrapNavigableView(super.headMap(toKey, false))

    /**
     * Returns a [NavigableMap] view of the portion of this map whose keys are greater than (or equal to, if [inclusive] is `true`) [fromKey].
     *
     * Writes through this view enforce canonical normalization and mutations invalidate cached snapshots and enclosing [CborMap] wire slices.
     *
     * @param fromKey Low endpoint of the keys in the returned map.
     * @param inclusive `true` if the low endpoint is to be included in the returned view.
     * @return A navigable tail-map view backed by this map.
     */
    override fun tailMap(
        fromKey: CborDataItem,
        inclusive: Boolean,
    ): NavigableMap<CborDataItem, CborDataItem> =
        wrapNavigableView(super.tailMap(fromKey, inclusive))

    /**
     * Returns a [SortedMap] view of the portion of this map whose keys are greater than or equal to [fromKey].
     *
     * Writes through this view enforce canonical normalization and mutations invalidate cached snapshots and enclosing [CborMap] wire slices.
     *
     * @param fromKey Low endpoint (inclusive) of the keys in the returned map.
     * @return A sorted tail-map view backed by this map.
     */
    override fun tailMap(fromKey: CborDataItem): SortedMap<CborDataItem, CborDataItem> =
        wrapNavigableView(super.tailMap(fromKey, true))

    /**
     * Returns a shallow copy of this [CanonicalMap] preserving its comparator, normalized entries, and metadata flags.
     *
     * The returned clone has independent wrapper tracking and snapshot state.
     *
     * @return A cloned [CanonicalMap] instance.
     */
    override fun clone(): Any {
        syncIfExternallyShrunk()
        val copy = CanonicalMap(activeComparator())
        val n = super.size
        if (n == 0) return copy
        val snapKs = cleanSnapshotKeysOrNull()
        val snapVs = cleanSnapshotValuesOrNull()
        val keys: Array<CborDataItem?>
        val values: Array<CborDataItem?>
        val count: Int
        if (snapKs != null && snapVs != null) {
            keys = snapKs.copyOf(n)
            values = snapVs.copyOf(n)
            count = n
        } else {
            keys = arrayOfNulls(n)
            values = arrayOfNulls(n)
            var i = 0
            for ((k, v) in super.entries) {
                keys[i] = k
                values[i] = v
                i++
            }
            count = i
        }
        val wasDirty = (stateFlags and CMAP_FLAG_DIRTY_KEYS) != 0
        copy.loadPreSortedNormalized(
            keys = keys,
            values = values,
            count = count,
            batchMapFlags = stateFlags,
            retainArraysAsSnapshot = !wasDirty,
        )
        if (wasDirty) copy.markKeysDirty()
        return copy
    }

    private companion object {
        val EMPTY_SNAPSHOT_ITEMS: Array<CborDataItem?> = emptyArray()

        @Suppress("UNCHECKED_CAST")
        fun resolveComparator(raw: Comparator<*>?): Comparator<in CborDataItem> =
            (raw as? Comparator<in CborDataItem>) ?: CoreDeterministicComparator
    }
}

private class CanonicalEntrySet(
    private val backing: MutableSet<MutableMap.MutableEntry<CborDataItem, CborDataItem>>,
    private val normalizeValue: (CborDataItem) -> CborDataItem,
    private val onMutate: () -> Unit,
) : AbstractSet<MutableMap.MutableEntry<CborDataItem, CborDataItem>>() {
    override val size: Int
        get() = backing.size

    override fun clear() {
        if (backing.isNotEmpty()) {
            backing.clear()
            onMutate()
        }
    }

    override fun contains(element: MutableMap.MutableEntry<CborDataItem, CborDataItem>): Boolean =
        backing.contains(element)

    override fun remove(element: MutableMap.MutableEntry<CborDataItem, CborDataItem>): Boolean =
        backing.remove(element).also { if (it) onMutate() }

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
                        delegateEntry.setValue(normalizeValue(newValue)).also { onMutate() }

                    override fun equals(other: Any?): Boolean = delegateEntry == other

                    override fun hashCode(): Int = delegateEntry.hashCode()

                    override fun toString(): String = delegateEntry.toString()
                }
            }

            override fun remove() {
                delegateIter.remove()
                onMutate()
            }
        }
    }
}

private class CanonicalNavigableKeySet(
    private val delegate: NavigableSet<CborDataItem>,
    private val onMutate: () -> Unit,
) : NavigableSet<CborDataItem> {
    override val size: Int
        get() = delegate.size

    override fun isEmpty(): Boolean = delegate.isEmpty()

    override fun contains(element: CborDataItem): Boolean = delegate.contains(element)

    override fun containsAll(elements: Collection<CborDataItem>): Boolean = delegate.containsAll(elements)

    override fun comparator(): Comparator<in CborDataItem>? = delegate.comparator()

    override fun first(): CborDataItem = delegate.first()

    override fun last(): CborDataItem = delegate.last()

    override fun lower(e: CborDataItem): CborDataItem? = delegate.lower(e)

    override fun floor(e: CborDataItem): CborDataItem? = delegate.floor(e)

    override fun ceiling(e: CborDataItem): CborDataItem? = delegate.ceiling(e)

    override fun higher(e: CborDataItem): CborDataItem? = delegate.higher(e)

    override fun add(element: CborDataItem): Boolean = delegate.add(element).also { if (it) onMutate() }

    override fun addAll(elements: Collection<CborDataItem>): Boolean = delegate.addAll(elements).also { if (it) onMutate() }

    override fun remove(element: CborDataItem): Boolean = delegate.remove(element).also { if (it) onMutate() }

    override fun removeAll(elements: Collection<CborDataItem>): Boolean = delegate.removeAll(elements).also { if (it) onMutate() }

    override fun retainAll(elements: Collection<CborDataItem>): Boolean = delegate.retainAll(elements).also { if (it) onMutate() }

    override fun removeIf(filter: Predicate<in CborDataItem>): Boolean = delegate.removeIf(filter).also { if (it) onMutate() }

    override fun clear() {
        if (delegate.isNotEmpty()) {
            delegate.clear()
            onMutate()
        }
    }

    override fun pollFirst(): CborDataItem? = delegate.pollFirst().also { if (it != null) onMutate() }

    override fun pollLast(): CborDataItem? = delegate.pollLast().also { if (it != null) onMutate() }

    override fun iterator(): MutableIterator<CborDataItem> = InvalidatingMutableIterator(delegate.iterator(), onMutate)

    override fun descendingIterator(): MutableIterator<CborDataItem> = InvalidatingMutableIterator(delegate.descendingIterator(), onMutate)

    override fun descendingSet(): NavigableSet<CborDataItem> = CanonicalNavigableKeySet(delegate.descendingSet(), onMutate)

    override fun subSet(
        fromElement: CborDataItem,
        fromInclusive: Boolean,
        toElement: CborDataItem,
        toInclusive: Boolean,
    ): NavigableSet<CborDataItem> =
        CanonicalNavigableKeySet(delegate.subSet(fromElement, fromInclusive, toElement, toInclusive), onMutate)

    override fun subSet(
        fromElement: CborDataItem,
        toElement: CborDataItem,
    ): SortedSet<CborDataItem> =
        CanonicalNavigableKeySet(delegate.subSet(fromElement, true, toElement, false), onMutate)

    override fun headSet(
        toElement: CborDataItem,
        inclusive: Boolean,
    ): NavigableSet<CborDataItem> =
        CanonicalNavigableKeySet(delegate.headSet(toElement, inclusive), onMutate)

    override fun headSet(toElement: CborDataItem): SortedSet<CborDataItem> =
        CanonicalNavigableKeySet(delegate.headSet(toElement, false), onMutate)

    override fun tailSet(
        fromElement: CborDataItem,
        inclusive: Boolean,
    ): NavigableSet<CborDataItem> =
        CanonicalNavigableKeySet(delegate.tailSet(fromElement, inclusive), onMutate)

    override fun tailSet(fromElement: CborDataItem): SortedSet<CborDataItem> =
        CanonicalNavigableKeySet(delegate.tailSet(fromElement, true), onMutate)

    override fun equals(other: Any?): Boolean = delegate == other

    override fun hashCode(): Int = delegate.hashCode()

    override fun toString(): String = delegate.toString()
}

private class CanonicalNavigableMapView(
    private val delegate: NavigableMap<CborDataItem, CborDataItem>,
    private val normalizeKey: (CborDataItem) -> CborDataItem,
    private val normalizeValue: (CborDataItem) -> CborDataItem,
    private val syncIfExternallyShrunk: () -> Unit,
    private val onMutate: () -> Unit,
) : NavigableMap<CborDataItem, CborDataItem> {
    private fun wrap(view: NavigableMap<CborDataItem, CborDataItem>): NavigableMap<CborDataItem, CborDataItem> =
        CanonicalNavigableMapView(view, normalizeKey, normalizeValue, syncIfExternallyShrunk, onMutate)

    override val size: Int
        get() = delegate.size

    override fun isEmpty(): Boolean = delegate.isEmpty()

    override fun containsKey(key: CborDataItem): Boolean = delegate.containsKey(key)

    override fun containsValue(value: CborDataItem): Boolean = delegate.containsValue(value)

    override fun get(key: CborDataItem): CborDataItem? = delegate[key]

    override fun getOrDefault(
        key: CborDataItem,
        defaultValue: CborDataItem,
    ): CborDataItem = delegate.getOrDefault(key, defaultValue)

    override fun comparator(): Comparator<in CborDataItem>? = delegate.comparator()

    override fun firstKey(): CborDataItem = delegate.firstKey()

    override fun lastKey(): CborDataItem = delegate.lastKey()

    override fun lowerKey(key: CborDataItem): CborDataItem? = delegate.lowerKey(key)

    override fun floorKey(key: CborDataItem): CborDataItem? = delegate.floorKey(key)

    override fun ceilingKey(key: CborDataItem): CborDataItem? = delegate.ceilingKey(key)

    override fun higherKey(key: CborDataItem): CborDataItem? = delegate.higherKey(key)

    override fun firstEntry(): MutableMap.MutableEntry<CborDataItem, CborDataItem>? = delegate.firstEntry()

    override fun lastEntry(): MutableMap.MutableEntry<CborDataItem, CborDataItem>? = delegate.lastEntry()

    override fun lowerEntry(key: CborDataItem): MutableMap.MutableEntry<CborDataItem, CborDataItem>? = delegate.lowerEntry(key)

    override fun floorEntry(key: CborDataItem): MutableMap.MutableEntry<CborDataItem, CborDataItem>? = delegate.floorEntry(key)

    override fun ceilingEntry(key: CborDataItem): MutableMap.MutableEntry<CborDataItem, CborDataItem>? = delegate.ceilingEntry(key)

    override fun higherEntry(key: CborDataItem): MutableMap.MutableEntry<CborDataItem, CborDataItem>? = delegate.higherEntry(key)

    override fun put(
        key: CborDataItem,
        value: CborDataItem,
    ): CborDataItem? {
        syncIfExternallyShrunk()
        val prev = delegate.put(normalizeKey(key), normalizeValue(value))
        onMutate()
        return prev
    }

    override fun putAll(from: Map<out CborDataItem, CborDataItem>) {
        if (from.isEmpty()) return
        for ((k, v) in from) {
            put(k, v)
        }
    }

    override fun putIfAbsent(
        key: CborDataItem,
        value: CborDataItem,
    ): CborDataItem? {
        syncIfExternallyShrunk()
        val prev = delegate.putIfAbsent(normalizeKey(key), normalizeValue(value))
        if (prev == null) onMutate()
        return prev
    }

    override fun remove(key: CborDataItem): CborDataItem? {
        val sizeBefore = delegate.size
        val prev = delegate.remove(key)
        if (prev != null || delegate.size != sizeBefore) onMutate()
        return prev
    }

    override fun remove(
        key: CborDataItem,
        value: CborDataItem,
    ): Boolean = delegate.remove(key, value).also { if (it) onMutate() }

    override fun replace(
        key: CborDataItem,
        value: CborDataItem,
    ): CborDataItem? {
        syncIfExternallyShrunk()
        return delegate.replace(normalizeKey(key), normalizeValue(value)).also { if (it != null) onMutate() }
    }

    override fun replace(
        key: CborDataItem,
        oldValue: CborDataItem,
        newValue: CborDataItem,
    ): Boolean {
        syncIfExternallyShrunk()
        return delegate.replace(normalizeKey(key), normalizeValue(oldValue), normalizeValue(newValue)).also {
            if (it) onMutate()
        }
    }

    override fun replaceAll(function: BiFunction<in CborDataItem, in CborDataItem, out CborDataItem>) {
        syncIfExternallyShrunk()
        if (delegate.isEmpty()) return
        var mutated = false
        try {
            delegate.replaceAll { k, v ->
                val normalized = normalizeValue(function.apply(k, v))
                mutated = true
                normalized
            }
        } finally {
            if (mutated) onMutate()
        }
    }

    override fun computeIfAbsent(
        key: CborDataItem,
        mappingFunction: Function<in CborDataItem, out CborDataItem>,
    ): CborDataItem {
        syncIfExternallyShrunk()
        var mutated = false
        val res =
            delegate.computeIfAbsent(normalizeKey(key)) { k ->
                val computed: CborDataItem? = mappingFunction.apply(k)
                @Suppress("UNCHECKED_CAST")
                (
                    computed?.let {
                        mutated = true
                        normalizeValue(it)
                    } as CborDataItem
                )
            }
        if (mutated) onMutate()
        return res
    }

    override fun computeIfPresent(
        key: CborDataItem,
        remappingFunction: BiFunction<in CborDataItem, in CborDataItem, out CborDataItem?>,
    ): CborDataItem? {
        syncIfExternallyShrunk()
        var invoked = false
        val res =
            delegate.computeIfPresent(normalizeKey(key)) { k, existing ->
                invoked = true
                remappingFunction.apply(k, existing)?.let { normalizeValue(it) }
            }
        if (invoked) onMutate()
        return res
    }

    override fun compute(
        key: CborDataItem,
        remappingFunction: BiFunction<in CborDataItem, in CborDataItem?, out CborDataItem?>,
    ): CborDataItem? {
        syncIfExternallyShrunk()
        val sizeBefore = delegate.size
        var wrote = false
        val res =
            delegate.compute(normalizeKey(key)) { k, existing ->
                remappingFunction.apply(k, existing)?.let {
                    wrote = true
                    normalizeValue(it)
                }
            }
        if (wrote || delegate.size != sizeBefore) onMutate()
        return res
    }

    override fun merge(
        key: CborDataItem,
        value: CborDataItem,
        remappingFunction: BiFunction<in CborDataItem, in CborDataItem, out CborDataItem?>,
    ): CborDataItem? {
        syncIfExternallyShrunk()
        val normIncoming = normalizeValue(value)
        val res =
            delegate.merge(normalizeKey(key), normIncoming) { existing, incoming ->
                val merged = remappingFunction.apply(existing, incoming)
                if (merged === normIncoming) normIncoming else merged?.let { normalizeValue(it) }
            }
        onMutate()
        return res
    }

    override fun clear() {
        if (delegate.isEmpty()) return
        delegate.clear()
        onMutate()
    }

    override fun pollFirstEntry(): MutableMap.MutableEntry<CborDataItem, CborDataItem>? {
        val removed = delegate.pollFirstEntry()
        if (removed != null) onMutate()
        return removed
    }

    override fun pollLastEntry(): MutableMap.MutableEntry<CborDataItem, CborDataItem>? {
        val removed = delegate.pollLastEntry()
        if (removed != null) onMutate()
        return removed
    }

    override val keys: MutableSet<CborDataItem>
        get() = CanonicalNavigableKeySet(delegate.navigableKeySet(), onMutate)

    override val values: MutableCollection<CborDataItem>
        get() = InvalidatingMutableCollection(delegate.values, onMutate)

    override val entries: MutableSet<MutableMap.MutableEntry<CborDataItem, CborDataItem>>
        get() = CanonicalEntrySet(delegate.entries, normalizeValue, onMutate)

    override fun navigableKeySet(): NavigableSet<CborDataItem> =
        CanonicalNavigableKeySet(delegate.navigableKeySet(), onMutate)

    override fun descendingKeySet(): NavigableSet<CborDataItem> =
        CanonicalNavigableKeySet(delegate.descendingKeySet(), onMutate)

    override fun descendingMap(): NavigableMap<CborDataItem, CborDataItem> =
        wrap(delegate.descendingMap())

    override fun subMap(
        fromKey: CborDataItem,
        fromInclusive: Boolean,
        toKey: CborDataItem,
        toInclusive: Boolean,
    ): NavigableMap<CborDataItem, CborDataItem> =
        wrap(delegate.subMap(fromKey, fromInclusive, toKey, toInclusive))

    override fun subMap(
        fromKey: CborDataItem,
        toKey: CborDataItem,
    ): SortedMap<CborDataItem, CborDataItem> =
        wrap(delegate.subMap(fromKey, true, toKey, false))

    override fun headMap(
        toKey: CborDataItem,
        inclusive: Boolean,
    ): NavigableMap<CborDataItem, CborDataItem> =
        wrap(delegate.headMap(toKey, inclusive))

    override fun headMap(toKey: CborDataItem): SortedMap<CborDataItem, CborDataItem> =
        wrap(delegate.headMap(toKey, false))

    override fun tailMap(
        fromKey: CborDataItem,
        inclusive: Boolean,
    ): NavigableMap<CborDataItem, CborDataItem> =
        wrap(delegate.tailMap(fromKey, inclusive))

    override fun tailMap(fromKey: CborDataItem): SortedMap<CborDataItem, CborDataItem> =
        wrap(delegate.tailMap(fromKey, true))

    override fun equals(other: Any?): Boolean = delegate == other

    override fun hashCode(): Int = delegate.hashCode()

    override fun toString(): String = delegate.toString()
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
 * Staged flat-array builder for [CanonicalMap].
 *
 * Preserves single-entry [put] overwrite and return-value semantics via open-addressed primitive
 * hash indexing while rejecting duplicate normalized keys inside [putAll] batches, sorting once
 * and constructing a snapshot-backed [CanonicalMap] in linear time on [build].
 *
 * @property sortOrder Deterministic key sort order applied to staged entries.
 */
public class CanonicalMapBuilder
    @JvmOverloads
    public constructor(
        public val sortOrder: CanonicalSortOrder = CanonicalSortOrder.CORE_DETERMINISTIC,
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
        private var snapshotShared: Boolean = false
        private var stagedMapFlags: Int = 0
        private var flagBox: SubtreeFlagBox? = null

        private fun detachSharedArraysIfNeeded() {
            if (!snapshotShared) return
            val cap = maxOf(keys.size, count)
            keys = keys.copyOf(cap)
            values = values.copyOf(cap)
            snapshotShared = false
        }

        private fun acquireFlagBox(): SubtreeFlagBox {
            var box = flagBox
            if (box == null) {
                box = SubtreeFlagBox()
                flagBox = box
            }
            box.bits = 0
            return box
        }

        private fun normalizeStagedKey(key: CborDataItem): CborDataItem {
            if (!key.isRawSliceLocked && key !is CborArray && key !is CborMap) {
                if (key.tag != null) {
                    CborBignum.validateNormalizableTagChain(key)
                }
                val norm = normalizeScalarItem(key, sortOrder, inMapKey = true)
                val bits = scalarSubtreeFlags(norm)
                if ((bits and SUBTREE_HAS_NAN) != 0) stagedMapFlags = stagedMapFlags or CMAP_FLAG_HAS_NAN_KEY
                if ((bits and SUBTREE_HAS_LOCKED_OR_RAW) != 0) stagedMapFlags = stagedMapFlags or CMAP_FLAG_HAS_LOCKED_OR_RAW_KEY
                return norm
            }
            val box = acquireFlagBox()
            val norm = normalizeCanonicalItemWithFlags(key, sortOrder = sortOrder, inMapKey = true, flagBox = box)
            val bits = box.bits
            if ((bits and SUBTREE_HAS_NAN) != 0) stagedMapFlags = stagedMapFlags or CMAP_FLAG_HAS_NAN_KEY
            if ((bits and SUBTREE_HAS_LOCKED_OR_RAW) != 0) stagedMapFlags = stagedMapFlags or CMAP_FLAG_HAS_LOCKED_OR_RAW_KEY
            return norm
        }

        private fun normalizeStagedValue(value: CborDataItem): CborDataItem {
            if (!value.isRawSliceLocked && value !is CborArray && value !is CborMap) {
                if (value.tag != null) {
                    CborBignum.validateNormalizableTagChain(value)
                }
                val norm = normalizeScalarItem(value, sortOrder, inMapKey = false)
                val bits = scalarSubtreeFlags(norm)
                if ((bits and SUBTREE_HAS_NEG_ZERO) != 0) stagedMapFlags = stagedMapFlags or CMAP_FLAG_HAS_NEG_ZERO_VAL
                if ((bits and SUBTREE_HAS_NAN) != 0) stagedMapFlags = stagedMapFlags or CMAP_FLAG_HAS_NAN_VAL
                return norm
            }
            val box = acquireFlagBox()
            val norm = normalizeCanonicalItemWithFlags(value, sortOrder = sortOrder, inMapKey = false, flagBox = box)
            val bits = box.bits
            if ((bits and SUBTREE_HAS_NEG_ZERO) != 0) stagedMapFlags = stagedMapFlags or CMAP_FLAG_HAS_NEG_ZERO_VAL
            if ((bits and SUBTREE_HAS_NAN) != 0) stagedMapFlags = stagedMapFlags or CMAP_FLAG_HAS_NAN_VAL
            if ((bits and SUBTREE_HAS_LOCKED_OR_RAW) != 0) stagedMapFlags = stagedMapFlags or CMAP_FLAG_HAS_LOCKED_OR_RAW_VAL
            return norm
        }

        /**
         * Normalizes [key] and [value] and stages the entry in this builder, replacing any previously staged entry with an equal normalized key.
         *
         * @param key CBOR map key to normalize and stage.
         * @param value CBOR map value to normalize and stage.
         * @return Previously staged normalized value for [key], or `null` if none existed.
         * @throws CborException If [key] or [value] fails canonical normalization.
         */
        @Throws(CborException::class)
        public fun put(
            key: CborDataItem,
            value: CborDataItem,
        ): CborDataItem? {
            val normKey = normalizeStagedKey(key)
            val normVal = normalizeStagedValue(value)
            return upsertNormalized(normKey, normVal)
        }

        /**
         * Normalizes and stages all `(key, value)` pairs from [entries], rejecting duplicate normalized keys within [entries].
         *
         * @param entries Iterable of CBOR key-value pairs to normalize and stage.
         * @throws CborException If any entry fails canonical normalization or [entries] contains colliding normalized keys.
         */
        @Throws(CborException::class)
        public fun putAll(entries: Iterable<Pair<CborDataItem, CborDataItem>>) {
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
                batchKeys[batchCount] = normalizeStagedKey(k)
                batchVals[batchCount] = normalizeStagedValue(v)
                batchCount++
            }
            if (batchCount == 0) return
            commitValidatedBatch(batchKeys, batchVals, batchCount)
        }

        /**
         * Normalizes and stages all entries from [map], rejecting duplicate normalized keys within [map].
         *
         * @param map Source map of CBOR key-value entries to normalize and stage.
         * @throws CborException If any entry fails canonical normalization or [map] contains colliding normalized keys.
         */
        @Throws(CborException::class)
        public fun putAll(map: Map<out CborDataItem, CborDataItem>) {
            if (map is CborMap) {
                val rawPairs = map.materializeStreamingPairsForEncoding()
                if (rawPairs != null) {
                    putAll(rawPairs)
                    return
                }
                val backing = map.mapStorageOrNull()
                if (backing is CanonicalMap) {
                    putAllFromCanonicalMap(backing)
                    return
                }
            }
            if (map is CanonicalMap) {
                putAllFromCanonicalMap(map)
                return
            }
            val expected = map.size
            if (expected == 0) return
            var batchKeys = arrayOfNulls<CborDataItem>(expected)
            var batchVals = arrayOfNulls<CborDataItem>(expected)
            var batchCount = 0
            val sourceEntries = if (map is CanonicalMap) map.rawEntries() else map.entries
            for ((k, v) in sourceEntries) {
                if (batchCount == batchKeys.size) {
                    val nextCap = maxOf(batchKeys.size shl 1, 4)
                    batchKeys = batchKeys.copyOf(nextCap)
                    batchVals = batchVals.copyOf(nextCap)
                }
                batchKeys[batchCount] = normalizeStagedKey(k)
                batchVals[batchCount] = normalizeStagedValue(v)
                batchCount++
            }
            if (batchCount == 0) return
            commitValidatedBatch(batchKeys, batchVals, batchCount)
        }

        private fun putAllFromCanonicalMap(from: CanonicalMap) {
            val expected = from.size
            if (expected == 0) return
            if (from.isCleanForSortOrder(sortOrder)) {
                val exported = from.exportSubtreeFlags()
                if ((exported and SUBTREE_HAS_NAN) != 0) stagedMapFlags = stagedMapFlags or CMAP_FLAG_HAS_NAN_KEY or CMAP_FLAG_HAS_NAN_VAL
                if ((exported and SUBTREE_HAS_LOCKED_OR_RAW) != 0) stagedMapFlags = stagedMapFlags or CMAP_FLAG_HAS_LOCKED_OR_RAW_VAL
                if ((exported and SUBTREE_HAS_NEG_ZERO) != 0) stagedMapFlags = stagedMapFlags or CMAP_FLAG_HAS_NEG_ZERO_VAL

                val snapKs = from.cleanSnapshotKeysOrNull()
                val snapVs = from.cleanSnapshotValuesOrNull()
                if (count == 0 && snapKs != null && snapVs != null) {
                    val n = from.cleanSnapshotCount()
                    keys = snapKs.copyOf(n)
                    values = snapVs.copyOf(n)
                    hashes = EMPTY_INTS
                    count = n
                    hashSlots = null
                    hashMask = 0
                    alreadySorted = true
                    snapshotShared = false
                    return
                }
                var batchKeys = arrayOfNulls<CborDataItem>(expected)
                var batchVals = arrayOfNulls<CborDataItem>(expected)
                var batchCount = 0
                for ((k, v) in from) {
                    if (batchCount == batchKeys.size) {
                        val nextCap = batchKeys.size shl 1
                        batchKeys = batchKeys.copyOf(nextCap)
                        batchVals = batchVals.copyOf(nextCap)
                    }
                    batchKeys[batchCount] = k
                    batchVals[batchCount] = v
                    batchCount++
                }
                if (count == 0) {
                    keys = batchKeys
                    values = batchVals
                    hashes = EMPTY_INTS
                    count = batchCount
                    hashSlots = null
                    hashMask = 0
                    alreadySorted = true
                    snapshotShared = false
                } else {
                    for (i in 0 until batchCount) {
                        upsertNormalized(batchKeys[i]!!, batchVals[i]!!)
                    }
                }
                return
            }

            var batchKeys = arrayOfNulls<CborDataItem>(expected)
            var batchVals = arrayOfNulls<CborDataItem>(expected)
            var batchCount = 0
            for ((k, v) in from) {
                if (batchCount == batchKeys.size) {
                    val nextCap = maxOf(batchKeys.size shl 1, 4)
                    batchKeys = batchKeys.copyOf(nextCap)
                    batchVals = batchVals.copyOf(nextCap)
                }
                batchKeys[batchCount] = normalizeStagedKey(k)
                batchVals[batchCount] = normalizeStagedValue(v)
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
                snapshotShared = false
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
                snapshotShared = false
                return null
            }

            // Small-map fast path (<= 4 entries without hash table allocation)
            if (hashSlots == null && curCount < 4) {
                var lastCmp = 0
                for (i in 0 until curCount) {
                    val cmp = comparator.compare(keys[i]!!, normKey)
                    if (cmp == 0) {
                        detachSharedArraysIfNeeded()
                        val prev = values[i]
                        values[i] = normVal
                        return prev
                    }
                    lastCmp = cmp
                }
                ensureArrayCapacity(curCount + 1)
                detachSharedArraysIfNeeded()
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
                    detachSharedArraysIfNeeded()
                    val prev = values[idx]
                    values[idx] = normVal
                    return prev
                }
                slot = (slot + 1) and mask
            }

            val nextCount = curCount + 1
            ensureArrayCapacity(nextCount)
            detachSharedArraysIfNeeded()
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
                snapshotShared = false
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

        /**
         * Finalizes staged entries into a new [CanonicalMap] ordered by [sortOrder].
         *
         * @return Newly constructed [CanonicalMap] containing all staged entries.
         * @throws CborException If duplicate normalized keys exist across unsorted staged entries.
         */
        @Throws(CborException::class)
        public fun build(): CanonicalMap {
            val result = CanonicalMap(sortOrder)
            val n = count
            if (n == 0) return result
            if (!alreadySorted) {
                CanonicalKeyCompare.sortAndRejectDuplicates(keys, values, n, comparator)
                alreadySorted = true
                hashSlots = null
                hashMask = 0
            }
            val snapshotKeys = keys.copyOf(n)
            val snapshotValues = values.copyOf(n)
            result.loadPreSortedNormalized(
                keys = snapshotKeys,
                values = snapshotValues,
                count = n,
                batchMapFlags = stagedMapFlags,
                retainArraysAsSnapshot = true,
            )
            snapshotShared = true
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
 * Creates a length-first canonical [MutableMap] (RFC 7049 section 3.9 / RFC 8949 section 4.2.3).
 *
 * Normalizes all entries and rejects colliding normalized keys with [CborException].
 *
 * @param pairs Key-value pairs to normalize and insert.
 * @return A new [CanonicalMap] using [CanonicalSortOrder.LENGTH_FIRST].
 * @throws CborException If any entry fails canonical normalization or two keys collide after normalization.
 */
@Throws(CborException::class)
public fun canonicalMapOf(vararg pairs: Pair<CborDataItem, CborDataItem>): MutableMap<CborDataItem, CborDataItem> =
    CanonicalMap(CanonicalSortOrder.LENGTH_FIRST).apply { putNormalizedBatch(pairs.asIterable()) }

/**
 * Explicit alias for [canonicalMapOf] creating a length-first canonical [MutableMap] (RFC 8949 section 4.2.3).
 *
 * Normalizes all entries and rejects colliding normalized keys with [CborException].
 *
 * @param pairs Key-value pairs to normalize and insert.
 * @return A new [CanonicalMap] using [CanonicalSortOrder.LENGTH_FIRST].
 * @throws CborException If any entry fails canonical normalization or two keys collide after normalization.
 */
@Throws(CborException::class)
public fun lengthFirstMapOf(vararg pairs: Pair<CborDataItem, CborDataItem>): MutableMap<CborDataItem, CborDataItem> =
    CanonicalMap(CanonicalSortOrder.LENGTH_FIRST).apply { putNormalizedBatch(pairs.asIterable()) }

/**
 * Creates a Core Deterministic [MutableMap] (RFC 8949 section 4.2.1 bytewise lexicographic order).
 *
 * Normalizes all entries and rejects colliding normalized keys with [CborException].
 *
 * @param pairs Key-value pairs to normalize and insert.
 * @return A new [CanonicalMap] using [CanonicalSortOrder.CORE_DETERMINISTIC].
 * @throws CborException If any entry fails canonical normalization or two keys collide after normalization.
 */
@Throws(CborException::class)
public fun coreDeterministicMapOf(vararg pairs: Pair<CborDataItem, CborDataItem>): MutableMap<CborDataItem, CborDataItem> =
    CanonicalMap(CanonicalSortOrder.CORE_DETERMINISTIC).apply { putNormalizedBatch(pairs.asIterable()) }

/**
 * Thread-safe RFC 7049 section 3.9 / RFC 8949 section 4.2.3 length-first canonical comparator.
 */
public object CanonicalComparator : Comparator<CborDataItem> {
    /**
     * Compares [o1] and [o2] by their length-first canonical CBOR encodings.
     *
     * Shorter deterministically encoded representations sort first, breaking ties by unsigned bytewise lexicographic order.
     *
     * @param o1 First CBOR data item to compare.
     * @param o2 Second CBOR data item to compare.
     * @return Negative if [o1] precedes [o2], zero if their canonical encodings are identical, or positive otherwise.
     * @throws CborException If either item cannot be deterministically encoded (such as non-canonical NaN).
     */
    override fun compare(
        o1: CborDataItem,
        o2: CborDataItem,
    ): Int = CanonicalKeyCompare.compare(o1, o2, CanonicalSortOrder.LENGTH_FIRST, "CanonicalComparator")
}

/**
 * Thread-safe RFC 8949 section 4.2.1 Core Deterministic bytewise lexicographic comparator.
 */
public object CoreDeterministicComparator : Comparator<CborDataItem> {
    /**
     * Compares [o1] and [o2] by unsigned bytewise lexicographic order of their Core Deterministic CBOR encodings.
     *
     * @param o1 First CBOR data item to compare.
     * @param o2 Second CBOR data item to compare.
     * @return Negative if [o1] precedes [o2], zero if their Core Deterministic encodings are identical, or positive otherwise.
     * @throws CborException If either item cannot be deterministically encoded (such as non-canonical NaN).
     */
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

private fun scalarSubtreeFlags(normItem: CborDataItem): Int {
    when (normItem) {
        is CborFloat -> {
            val v = normItem.value
            if (v.isNaN()) return SUBTREE_HAS_NAN
            if (v.toRawBits() == Long.MIN_VALUE) return SUBTREE_HAS_NEG_ZERO
        }
        is CborByteString -> {
            val buf = normItem.cachedBufferOrNull()
            if (buf != null && buf.limit > (1L shl 30)) return SUBTREE_MAYBE_OVERSIZED
        }
        is CborTextString -> {
            val buf = normItem.cachedBufferOrNull()
            if (buf != null && buf.limit > (1L shl 30)) return SUBTREE_MAYBE_OVERSIZED
            val s = normItem.cachedValueOrNull()
            if (s != null && s.length > (1 shl 28)) return SUBTREE_MAYBE_OVERSIZED
        }
        else -> {}
    }
    return 0
}

private fun comparatorNameForOrder(sortOrder: CanonicalSortOrder): String =
    if (sortOrder == CanonicalSortOrder.CORE_DETERMINISTIC) {
        "CoreDeterministicComparator"
    } else {
        "CanonicalComparator"
    }

@JvmSynthetic
internal fun normalizeCanonicalItem(
    root: CborDataItem,
    sortOrder: CanonicalSortOrder,
    inMapKey: Boolean,
): CborDataItem = normalizeCanonicalItemWithFlags(root, sortOrder, inMapKey, SubtreeFlagBox())

@JvmSynthetic
internal fun normalizeCanonicalItemWithFlags(
    root: CborDataItem,
    sortOrder: CanonicalSortOrder,
    inMapKey: Boolean,
    flagBox: SubtreeFlagBox,
): CborDataItem {
    if (root.canEmitLockedRawSlice()) {
        flagBox.bits = flagBox.bits or SUBTREE_HAS_LOCKED_OR_RAW
        if (inMapKey) {
            flagBox.bits =
                flagBox.bits or
                CanonicalKeyCompare.validateSingleCanonicalKey(root, sortOrder, comparatorNameForOrder(sortOrder))
        }
        return root
    }
    if (root !is CborArray && root !is CborMap) {
        if (root.tag != null) {
            CborBignum.validateNormalizableTagChain(root)
        }
        val norm = normalizeScalarItem(root, sortOrder, inMapKey)
        flagBox.bits = flagBox.bits or scalarSubtreeFlags(norm)
        return norm
    }

    val savedBits = flagBox.bits
    val fastResult = normalizeCompositeFast(root, sortOrder, inMapKey, 0, flagBox)
    if (fastResult != null) {
        if (inMapKey && (root.hasRawWire || (flagBox.bits and SUBTREE_MAYBE_OVERSIZED) != 0)) {
            CanonicalKeyCompare.rawEncodedSizeValidating(root, comparatorNameForOrder(sortOrder))
        }
        return fastResult
    }

    flagBox.bits = savedBits
    return normalizeCanonicalItemIterative(root, sortOrder, inMapKey, flagBox)
}

private fun normalizeCompositeFast(
    item: CborDataItem,
    sortOrder: CanonicalSortOrder,
    inMapKey: Boolean,
    depth: Int,
    flagBox: SubtreeFlagBox,
): CborDataItem? {
    if (item.canEmitLockedRawSlice()) {
        flagBox.bits = flagBox.bits or SUBTREE_HAS_LOCKED_OR_RAW
        if (inMapKey) {
            flagBox.bits =
                flagBox.bits or
                CanonicalKeyCompare.validateSingleCanonicalKey(item, sortOrder, comparatorNameForOrder(sortOrder))
        }
        return item
    }
    if (item !is CborArray && item !is CborMap) {
        if (item.tag != null) {
            CborBignum.validateNormalizableTagChain(item)
        }
        val norm = normalizeScalarItem(item, sortOrder, inMapKey)
        flagBox.bits = flagBox.bits or scalarSubtreeFlags(norm)
        return norm
    }
    if (depth >= MAX_FAST_NORM_DEPTH) return null
    if (item.tag != null) {
        CborBignum.validateNormalizableTagChain(item)
    }

    when (item) {
        is CborArray -> {
            item.ensureMaterializedForRead()
            val normTag = normalizeTagChain(item.tag)
            val arr = item.rawArrayOrNull()
            if (arr != null) {
                val n = arr.size
                if (n == 0) {
                    return if (!item.chunked && !item.hasRawWire && item.headerWidthIndicator < 0 && normTag === item.tag) {
                        item
                    } else {
                        CborArray.owned(items = ArrayList(0), tag = normTag, chunked = false)
                    }
                }
                val forceCopy = item.chunked || item.hasRawWire || item.headerWidthIndicator >= 0 || normTag !== item.tag
                var out: ArrayList<CborDataItem>? = if (forceCopy) ArrayList(n) else null
                for (i in 0 until n) {
                    val child = arr[i]
                    val normChild = normalizeCompositeFast(child, sortOrder, inMapKey, depth + 1, flagBox) ?: return null
                    if (out != null) {
                        out.add(normChild)
                    } else if (normChild !== child) {
                        out = ArrayList(n)
                        for (j in 0 until i) out.add(arr[j])
                        out.add(normChild)
                    }
                }
                return if (out == null) item else CborArray.owned(items = out, tag = normTag, chunked = false)
            }

            val list = item.rawListOrNull()!!
            val n = list.size
            if (n == 0) {
                return if (!item.chunked && !item.hasRawWire && item.headerWidthIndicator < 0 && normTag === item.tag) {
                    item
                } else {
                    CborArray.owned(items = ArrayList(0), tag = normTag, chunked = false)
                }
            }
            val forceCopy = item.chunked || item.hasRawWire || item.headerWidthIndicator >= 0 || normTag !== item.tag
            var out: ArrayList<CborDataItem>? = if (forceCopy) ArrayList(n) else null
            for (i in 0 until n) {
                val child = list[i]
                val normChild = normalizeCompositeFast(child, sortOrder, inMapKey, depth + 1, flagBox) ?: return null
                if (out != null) {
                    out.add(normChild)
                } else if (normChild !== child) {
                    out = ArrayList(n)
                    for (j in 0 until i) out.add(list[j])
                    out.add(normChild)
                }
            }
            return if (out == null) item else CborArray.owned(items = out, tag = normTag, chunked = false)
        }

        is CborMap -> {
            val rawPairs = item.materializeStreamingPairsForEncoding()
            item.ensureMaterializedForRead()
            val normTag = normalizeTagChain(item.tag)
            val backing = if (rawPairs == null) item.mapStorageOrNull() else null

            if (rawPairs == null &&
                backing is CanonicalMap &&
                backing.isCleanForSortOrder(sortOrder) &&
                (!inMapKey || !backing.hasNegativeZeroInValues())
            ) {
                flagBox.bits = flagBox.bits or backing.exportSubtreeFlags()
                return if (!item.chunked && !item.hasRawWire && item.headerWidthIndicator < 0 && normTag === item.tag) {
                    item
                } else {
                    CborMap(items = backing.clone() as CanonicalMap, tag = normTag, chunked = false)
                }
            }

            val flatKvs = if (rawPairs == null && backing == null) item.flatKvsOrNull() else null
            if (rawPairs != null) {
                val n = rawPairs.size
                if (n == 0) return CborMap(items = CanonicalMap(sortOrder), tag = normTag, chunked = false)
                val ks = arrayOfNulls<CborDataItem>(n)
                val vs = arrayOfNulls<CborDataItem>(n)
                var mapFlags = 0
                for (i in 0 until n) {
                    val (rk, rv) = rawPairs[i]
                    val before = flagBox.bits
                    flagBox.bits = 0
                    val nk = normalizeCompositeFast(rk, sortOrder, true, depth + 1, flagBox) ?: return null
                    val kBits = flagBox.bits
                    if ((kBits and SUBTREE_HAS_NAN) != 0) mapFlags = mapFlags or CMAP_FLAG_HAS_NAN_KEY
                    if ((kBits and SUBTREE_HAS_LOCKED_OR_RAW) != 0) mapFlags = mapFlags or CMAP_FLAG_HAS_LOCKED_OR_RAW_KEY
                    flagBox.bits = 0
                    val nv = normalizeCompositeFast(rv, sortOrder, inMapKey, depth + 1, flagBox) ?: return null
                    val vBits = flagBox.bits
                    if ((vBits and SUBTREE_HAS_NEG_ZERO) != 0) mapFlags = mapFlags or CMAP_FLAG_HAS_NEG_ZERO_VAL
                    if ((vBits and SUBTREE_HAS_NAN) != 0) mapFlags = mapFlags or CMAP_FLAG_HAS_NAN_VAL
                    if ((vBits and SUBTREE_HAS_LOCKED_OR_RAW) != 0) mapFlags = mapFlags or CMAP_FLAG_HAS_LOCKED_OR_RAW_VAL
                    flagBox.bits = before or kBits or vBits
                    ks[i] = nk
                    vs[i] = nv
                }
                val target = CanonicalMap(sortOrder)
                val mapCmp = if (sortOrder == CanonicalSortOrder.CORE_DETERMINISTIC) CoreDeterministicComparator else CanonicalComparator
                CanonicalKeyCompare.sortAndRejectDuplicates(ks, vs, n, mapCmp)
                target.loadPreSortedNormalized(ks, vs, n, batchMapFlags = mapFlags, retainArraysAsSnapshot = true)
                return CborMap(items = target, tag = normTag, chunked = false)
            }

            if (flatKvs != null) {
                val n = flatKvs.size ushr 1
                if (n == 0) return CborMap(items = CanonicalMap(sortOrder), tag = normTag, chunked = false)
                val ks = arrayOfNulls<CborDataItem>(n)
                val vs = arrayOfNulls<CborDataItem>(n)
                var mapFlags = 0
                for (i in 0 until n) {
                    val base = i shl 1
                    val before = flagBox.bits
                    flagBox.bits = 0
                    val nk = normalizeCompositeFast(flatKvs[base], sortOrder, true, depth + 1, flagBox) ?: return null
                    val kBits = flagBox.bits
                    if ((kBits and SUBTREE_HAS_NAN) != 0) mapFlags = mapFlags or CMAP_FLAG_HAS_NAN_KEY
                    if ((kBits and SUBTREE_HAS_LOCKED_OR_RAW) != 0) mapFlags = mapFlags or CMAP_FLAG_HAS_LOCKED_OR_RAW_KEY
                    flagBox.bits = 0
                    val nv = normalizeCompositeFast(flatKvs[base + 1], sortOrder, inMapKey, depth + 1, flagBox) ?: return null
                    val vBits = flagBox.bits
                    if ((vBits and SUBTREE_HAS_NEG_ZERO) != 0) mapFlags = mapFlags or CMAP_FLAG_HAS_NEG_ZERO_VAL
                    if ((vBits and SUBTREE_HAS_NAN) != 0) mapFlags = mapFlags or CMAP_FLAG_HAS_NAN_VAL
                    if ((vBits and SUBTREE_HAS_LOCKED_OR_RAW) != 0) mapFlags = mapFlags or CMAP_FLAG_HAS_LOCKED_OR_RAW_VAL
                    flagBox.bits = before or kBits or vBits
                    ks[i] = nk
                    vs[i] = nv
                }
                val target = CanonicalMap(sortOrder)
                val mapCmp = if (sortOrder == CanonicalSortOrder.CORE_DETERMINISTIC) CoreDeterministicComparator else CanonicalComparator
                CanonicalKeyCompare.sortAndRejectDuplicates(ks, vs, n, mapCmp)
                target.loadPreSortedNormalized(ks, vs, n, batchMapFlags = mapFlags, retainArraysAsSnapshot = true)
                return CborMap(items = target, tag = normTag, chunked = false)
            }

            val map = backing!!
            val expected = map.size
            if (expected == 0) return CborMap(items = CanonicalMap(sortOrder), tag = normTag, chunked = false)
            var ks = arrayOfNulls<CborDataItem>(expected)
            var vs = arrayOfNulls<CborDataItem>(expected)
            var count = 0
            var mapFlags = 0
            for ((rk, rv) in map) {
                if (count == ks.size) {
                    val nextCap = maxOf(ks.size shl 1, 4)
                    ks = ks.copyOf(nextCap)
                    vs = vs.copyOf(nextCap)
                }
                val before = flagBox.bits
                flagBox.bits = 0
                val nk = normalizeCompositeFast(rk, sortOrder, true, depth + 1, flagBox) ?: return null
                val kBits = flagBox.bits
                if ((kBits and SUBTREE_HAS_NAN) != 0) mapFlags = mapFlags or CMAP_FLAG_HAS_NAN_KEY
                if ((kBits and SUBTREE_HAS_LOCKED_OR_RAW) != 0) mapFlags = mapFlags or CMAP_FLAG_HAS_LOCKED_OR_RAW_KEY
                flagBox.bits = 0
                val nv = normalizeCompositeFast(rv, sortOrder, inMapKey, depth + 1, flagBox) ?: return null
                val vBits = flagBox.bits
                if ((vBits and SUBTREE_HAS_NEG_ZERO) != 0) mapFlags = mapFlags or CMAP_FLAG_HAS_NEG_ZERO_VAL
                if ((vBits and SUBTREE_HAS_NAN) != 0) mapFlags = mapFlags or CMAP_FLAG_HAS_NAN_VAL
                if ((vBits and SUBTREE_HAS_LOCKED_OR_RAW) != 0) mapFlags = mapFlags or CMAP_FLAG_HAS_LOCKED_OR_RAW_VAL
                flagBox.bits = before or kBits or vBits
                ks[count] = nk
                vs[count] = nv
                count++
            }
            val target = CanonicalMap(sortOrder)
            val mapCmp = if (sortOrder == CanonicalSortOrder.CORE_DETERMINISTIC) CoreDeterministicComparator else CanonicalComparator
            CanonicalKeyCompare.sortAndRejectDuplicates(ks, vs, count, mapCmp)
            target.loadPreSortedNormalized(ks, vs, count, batchMapFlags = mapFlags, retainArraysAsSnapshot = true)
            return CborMap(items = target, tag = normTag, chunked = false)
        }
    }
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
        val rawPairs: List<Pair<CborDataItem, CborDataItem>>?,
        val mapIter: Iterator<Map.Entry<CborDataItem, CborDataItem>>?,
        val normalizedTag: CborTag?,
        val sortOrder: CanonicalSortOrder,
        val parentInMapKey: Boolean,
        var keys: Array<CborDataItem?>,
        var values: Array<CborDataItem?>,
        var count: Int = 0,
        var pairIndex: Int = 0,
        var pendingValue: CborDataItem? = null,
        var pendingNormKey: CborDataItem? = null,
        var awaitingKey: Boolean = false,
        var awaitingValue: Boolean = false,
    ) : CanonicalNormFrame
}

private fun normalizeCanonicalItemIterative(
    root: CborDataItem,
    sortOrder: CanonicalSortOrder,
    inMapKey: Boolean,
    flagBox: SubtreeFlagBox,
): CborDataItem {
    if (inMapKey) {
        CanonicalKeyCompare.rawEncodedSizeValidating(root, comparatorNameForOrder(sortOrder))
    }
    val stack = ArrayDeque<CanonicalNormFrame>()
    var currentItem = root
    var currentInMapKey = inMapKey
    var completed: CborDataItem

    while (true) {
        val item = currentItem
        if (item.canEmitLockedRawSlice()) {
            flagBox.bits = flagBox.bits or SUBTREE_HAS_LOCKED_OR_RAW
            if (currentInMapKey) {
                flagBox.bits =
                    flagBox.bits or
                    CanonicalKeyCompare.validateSingleCanonicalKey(item, sortOrder, comparatorNameForOrder(sortOrder))
            }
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
                            if (!item.chunked && !item.hasRawWire && item.headerWidthIndicator < 0 && normTag === item.tag) {
                                item
                            } else {
                                CborArray.owned(items = ArrayList(0), tag = normTag, chunked = false)
                            }
                    } else {
                        val forceCopy = item.chunked || item.hasRawWire || item.headerWidthIndicator >= 0 || normTag !== item.tag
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
                    val rawPairs = item.materializeStreamingPairsForEncoding()
                    item.semanticItems()
                    val backing = item.rawItems
                    val normTag = normalizeTagChain(item.tag)
                    if (rawPairs == null &&
                        backing is CanonicalMap &&
                        backing.isCleanForSortOrder(sortOrder) &&
                        (!currentInMapKey || !backing.hasNegativeZeroInValues())
                    ) {
                        flagBox.bits = flagBox.bits or backing.exportSubtreeFlags()
                        completed =
                            if (!item.chunked && !item.hasRawWire && item.headerWidthIndicator < 0 && normTag === item.tag) {
                                item
                            } else {
                                CborMap(items = backing.clone() as CanonicalMap, tag = normTag, chunked = false)
                            }
                    } else if (rawPairs == null && backing.isEmpty()) {
                        completed = CborMap.owned(items = CanonicalMap(sortOrder), tag = normTag, chunked = false)
                    } else if (rawPairs != null) {
                        if (rawPairs.isEmpty()) {
                            completed = CborMap.owned(items = CanonicalMap(sortOrder), tag = normTag, chunked = false)
                        } else {
                            val first = rawPairs[0]
                            val initialCap = maxOf(rawPairs.size, 4)
                            val frame =
                                CanonicalNormFrame.MapFrame(
                                    rawPairs = rawPairs,
                                    mapIter = null,
                                    normalizedTag = normTag,
                                    sortOrder = sortOrder,
                                    parentInMapKey = currentInMapKey,
                                    keys = arrayOfNulls(initialCap),
                                    values = arrayOfNulls(initialCap),
                                    pairIndex = 1,
                                    pendingValue = first.second,
                                    awaitingKey = true,
                                )
                            stack.addLast(frame)
                            currentItem = first.first
                            currentInMapKey = true
                            continue
                        }
                    } else {
                        val rawEntrySet = if (backing is CanonicalMap) backing.rawEntries() else backing.entries
                        val iter = rawEntrySet.iterator()
                        if (!iter.hasNext()) {
                            completed = CborMap(items = CanonicalMap(sortOrder), tag = normTag, chunked = false)
                        } else {
                            val first = iter.next()
                            val initialCap = maxOf(backing.size, 4)
                            val frame =
                                CanonicalNormFrame.MapFrame(
                                    rawPairs = null,
                                    mapIter = iter,
                                    normalizedTag = normTag,
                                    sortOrder = sortOrder,
                                    parentInMapKey = currentInMapKey,
                                    keys = arrayOfNulls(initialCap),
                                    values = arrayOfNulls(initialCap),
                                    pendingValue = first.value,
                                    awaitingKey = true,
                                )
                            stack.addLast(frame)
                            currentItem = first.key
                            currentInMapKey = true
                            continue
                        }
                    }
                }
                else -> {
                    val norm = normalizeScalarItem(item, sortOrder, currentInMapKey)
                    flagBox.bits = flagBox.bits or scalarSubtreeFlags(norm)
                    completed = norm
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
                            CborArray.owned(items = finalList, tag = top.normalizedTag, chunked = false)
                        }
                }
                is CanonicalNormFrame.MapFrame -> {
                    if (top.awaitingKey) {
                        top.pendingNormKey = completed
                        top.awaitingKey = false
                        top.awaitingValue = true
                        currentItem = top.pendingValue!!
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
                        top.pendingValue = null
                        top.awaitingValue = false
                    }
                    val rp = top.rawPairs
                    if (rp != null) {
                        if (top.pairIndex < rp.size) {
                            val nextPair = rp[top.pairIndex++]
                            top.pendingValue = nextPair.second
                            top.awaitingKey = true
                            currentItem = nextPair.first
                            currentInMapKey = true
                            break
                        }
                    } else {
                        val iter = top.mapIter!!
                        if (iter.hasNext()) {
                            val nextEntry = iter.next()
                            top.pendingValue = nextEntry.value
                            top.awaitingKey = true
                            currentItem = nextEntry.key
                            currentInMapKey = true
                            break
                        }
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
                    var nestedFlags = 0
                    if ((flagBox.bits and SUBTREE_HAS_NAN) != 0) nestedFlags = nestedFlags or CMAP_FLAG_HAS_NAN_KEY or CMAP_FLAG_HAS_NAN_VAL
                    if ((flagBox.bits and SUBTREE_HAS_LOCKED_OR_RAW) != 0) {
                        nestedFlags = nestedFlags or CMAP_FLAG_HAS_LOCKED_OR_RAW_KEY or CMAP_FLAG_HAS_LOCKED_OR_RAW_VAL
                    }
                    if ((flagBox.bits and SUBTREE_HAS_NEG_ZERO) != 0) nestedFlags = nestedFlags or CMAP_FLAG_HAS_NEG_ZERO_VAL
                    target.loadPreSortedNormalized(
                        keys = top.keys,
                        values = top.values,
                        count = top.count,
                        batchMapFlags = nestedFlags,
                        retainArraysAsSnapshot = true,
                    )
                    completed = CborMap.owned(items = target, tag = top.normalizedTag, chunked = false)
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
            if (inMapKey && (item.tag != null || item.hasRawWire)) {
                CanonicalKeyCompare.validateScalarTagChainSize(
                    item = item,
                    comparatorName = comparatorNameForOrder(sortOrder),
                    bodyBytes = item.rawByteSizeOrNull()?.toULong() ?: 9uL,
                )
            }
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
            if (inMapKey) {
                CanonicalKeyCompare.validateByteStringSizeForKey(item, comparatorNameForOrder(sortOrder))
            }
            val innerTag = item.tag
            if (innerTag != null && (innerTag.ulongValue == 2uL || innerTag.ulongValue == 3uL)) {
                val normOuterTag = normalizeTagChain(innerTag.tag)
                val major =
                    if (innerTag.ulongValue == 3uL) {
                        CborMajorType.NEGATIVE_INTEGER
                    } else {
                        CborMajorType.POSITIVE_INTEGER
                    }
                if (!item.chunked && item.rawChunks == null) {
                    val rawArr = item.rawPayloadByteArrayOrNull()
                    if (rawArr != null) {
                        val off = item.rawPayloadByteArrayOffset()
                        val len = item.rawPayloadByteArrayLength()
                        if (len > 8 && rawArr[off] != 0.toByte() &&
                            !item.hasRawWire && !innerTag.hasRawWire && normOuterTag === innerTag.tag
                        ) {
                            return item
                        }
                        val end = off + len
                        var p = off
                        while (p < end && rawArr[p] == 0.toByte()) {
                            p++
                        }
                        val minLen = end - p
                        return if (minLen <= 8) {
                            var u = 0uL
                            while (p < end) {
                                u = (u shl 8) or (rawArr[p].toULong() and 0xffuL)
                                p++
                            }
                            CborInteger.trusted(
                                ulongValue = u,
                                majorType = major,
                                tag = normOuterTag,
                                cbor = null,
                            )
                        } else if (!item.hasRawWire && p == off && !innerTag.hasRawWire && normOuterTag === innerTag.tag) {
                            item
                        } else {
                            val stripped = rawArr.copyOfRange(p, end)
                            CborByteString(
                                buffer = LongByteBuffer.wrap(stripped),
                                tag = CborTag.programmatic(innerTag.ulongValue, normOuterTag),
                                chunked = false,
                            )
                        }
                    }

                    val cachedBuf = item.cachedBufferOrNull()
                    if (cachedBuf != null) {
                        val seg = cachedBuf.contentSlice()
                        val size = seg.byteSize()
                        if (size > 8L && seg.get(ValueLayout.JAVA_BYTE, 0L) != 0.toByte() &&
                            !item.hasRawWire && !innerTag.hasRawWire && normOuterTag === innerTag.tag
                        ) {
                            return item
                        }
                        var p = 0L
                        while (p < size && seg.get(ValueLayout.JAVA_BYTE, p) == 0.toByte()) {
                            p++
                        }
                        val minLen = size - p
                        if (minLen <= 8L) {
                            var u = 0uL
                            while (p < size) {
                                u = (u shl 8) or (seg.get(ValueLayout.JAVA_BYTE, p).toULong() and 0xffuL)
                                p++
                            }
                            return CborInteger.trusted(
                                ulongValue = u,
                                majorType = major,
                                tag = normOuterTag,
                                cbor = null,
                            )
                        }
                        if (!item.hasRawWire && p == 0L && !innerTag.hasRawWire && normOuterTag === innerTag.tag) {
                            return item
                        }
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
                    CborInteger.trusted(
                        ulongValue = u,
                        majorType = major,
                        tag = normOuterTag,
                        cbor = null,
                    )
                } else if (!item.chunked && item.rawChunks == null && !item.hasRawWire && firstNonZero == 0 && !innerTag.hasRawWire && normOuterTag === innerTag.tag) {
                    item
                } else {
                    val stripped = if (firstNonZero == 0) rawMag else rawMag.copyOfRange(firstNonZero, rawMag.size)
                    CborByteString.fromOwnedBuffer(
                        buffer = LongByteBuffer.wrap(stripped),
                        tag = CborTag.programmatic(innerTag.ulongValue, normOuterTag),
                    )
                }
            } else {
                val normTag = normalizeTagChain(item.tag)
                if (!item.chunked && item.rawChunks == null && !item.hasRawWire && normTag === item.tag) {
                    item
                } else {
                    CborByteString.fromOwnedBuffer(
                        buffer = item.toLongByteBuffer(),
                        tag = normTag,
                    )
                }
            }
        }
        is CborTextString -> {
            if (inMapKey) {
                CanonicalKeyCompare.validateTextStringForKey(item, comparatorNameForOrder(sortOrder))
            } else {
                CanonicalKeyCompare.textStringTotalUtf8LengthValidating(item, comparatorNameForOrder(sortOrder))
            }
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
            if (inMapKey) {
                if (item.cborSimpleValueType == CborSimpleValueType.RESERVED || item.type == CborOtherType.BREAK) {
                    throw CborException("Reserved simple value type")
                }
                if (item.tag != null || item.hasRawWire) {
                    CanonicalKeyCompare.validateScalarTagChainSize(
                        item = item,
                        comparatorName = comparatorNameForOrder(sortOrder),
                        bodyBytes = item.rawByteSizeOrNull()?.toULong() ?: 2uL,
                    )
                }
            }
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
            if (inMapKey && (item.tag != null || item.hasRawWire)) {
                CanonicalKeyCompare.validateScalarTagChainSize(
                    item = item,
                    comparatorName = comparatorNameForOrder(sortOrder),
                    bodyBytes = item.rawByteSizeOrNull()?.toULong() ?: 9uL,
                )
            }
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
