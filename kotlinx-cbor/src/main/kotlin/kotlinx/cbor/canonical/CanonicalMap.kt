package kotlinx.cbor.canonical

import kotlinx.cbor.CanonicalMode
import kotlinx.cbor.CanonicalSortOrder
import kotlinx.cbor.CborEncoderConfig
import kotlinx.cbor.CborException
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.compareEncodedBytes
import kotlinx.cbor.encodeCanonicalKeyToByteArray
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
import kotlinx.cbor.model.previewCborItem
import kotlinx.cbor.selectShortestFloat
import java.util.AbstractSet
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
    internal fun putAlreadyNormalized(
        normKey: CborDataItem,
        normValue: CborDataItem,
        rejectCollision: Boolean,
    ) {
        if (rejectCollision && super.containsKey(normKey)) {
            throw CborException("Duplicate canonical map key after deterministic normalization: ${previewCborItem(normKey)}")
        }
        super.put(normKey, normValue)
    }

    @JvmSynthetic
    internal fun putNormalizedBatch(pairs: Iterable<Pair<CborDataItem, CborDataItem>>) {
        val staged = TreeMap<CborDataItem, CborDataItem>(activeComparator())
        val normalizedPairs = ArrayList<Pair<CborDataItem, CborDataItem>>()
        for ((k, v) in pairs) {
            val normKey = normalizeKey(k)
            val normVal = normalizeValue(v)
            if (staged.containsKey(normKey)) {
                throw CborException("Duplicate canonical map key after deterministic normalization: ${previewCborItem(normKey)}")
            }
            staged[normKey] = normVal
            normalizedPairs.add(normKey to normVal)
        }
        for ((normKey, normVal) in normalizedPairs) {
            super.put(normKey, normVal)
        }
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
        if (from.isEmpty()) return
        val staged = TreeMap<CborDataItem, CborDataItem>(activeComparator())
        val normalizedPairs = ArrayList<Pair<CborDataItem, CborDataItem>>(from.size)
        for ((k, v) in from) {
            val normKey = normalizeKey(k)
            val normVal = normalizeValue(v)
            if (staged.containsKey(normKey)) {
                throw CborException("Duplicate canonical map key after deterministic normalization: ${previewCborItem(normKey)}")
            }
            staged[normKey] = normVal
            normalizedPairs.add(normKey to normVal)
        }
        for ((normKey, normVal) in normalizedPairs) {
            super.put(normKey, normVal)
        }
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
        for ((k, v) in super.entries) {
            copy.putAlreadyNormalized(k, v, rejectCollision = false)
        }
        return copy
    }

    private companion object {
        @Suppress("UNCHECKED_CAST")
        fun resolveComparator(raw: Comparator<*>?): Comparator<in CborDataItem> =
            (raw as? Comparator<in CborDataItem>) ?: CoreDeterministicComparator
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
    ): Int {
        val o1UnsignedSize = o1.encodedSize()
        val o2UnsignedSize = o2.encodedSize()
        val o1Size = o1UnsignedSize.toLong()
        val o2Size = o2UnsignedSize.toLong()
        require(o1Size >= 0 && o2Size >= 0) {
            val invalidSize = if (o1Size < 0) o1UnsignedSize else o2UnsignedSize
            "CanonicalComparator key encodedSize() ($invalidSize) must not exceed Long.MAX_VALUE (${Long.MAX_VALUE})"
        }
        val b1 = encodeCanonicalKeyToByteArray(o1, CborEncoderConfig.LENGTH_FIRST_CANONICAL)
        val b2 = encodeCanonicalKeyToByteArray(o2, CborEncoderConfig.LENGTH_FIRST_CANONICAL)
        return compareEncodedBytes(b1, b2, CanonicalSortOrder.LENGTH_FIRST)
    }
}

/**
 * Thread-safe RFC 8949 section 4.2.1 Core Deterministic bytewise lexicographic comparator.
 */
public object CoreDeterministicComparator : Comparator<CborDataItem> {
    override fun compare(
        o1: CborDataItem,
        o2: CborDataItem,
    ): Int {
        val o1UnsignedSize = o1.encodedSize()
        val o2UnsignedSize = o2.encodedSize()
        val o1Size = o1UnsignedSize.toLong()
        val o2Size = o2UnsignedSize.toLong()
        require(o1Size >= 0 && o2Size >= 0) {
            val invalidSize = if (o1Size < 0) o1UnsignedSize else o2UnsignedSize
            "CoreDeterministicComparator key encodedSize() ($invalidSize) must not exceed Long.MAX_VALUE (${Long.MAX_VALUE})"
        }
        val b1 = encodeCanonicalKeyToByteArray(o1, CborEncoderConfig.CORE_DETERMINISTIC)
        val b2 = encodeCanonicalKeyToByteArray(o2, CborEncoderConfig.CORE_DETERMINISTIC)
        return compareEncodedBytes(b1, b2, CanonicalSortOrder.CORE_DETERMINISTIC)
    }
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
    val chain = ArrayList<CborTag>(2)
    var cur: CborTag? = tag
    while (cur != null) {
        chain.add(cur)
        cur = cur.tag
    }
    var rebuilt: CborTag? = null
    for (i in chain.lastIndex downTo 0) {
        rebuilt = CborTag(chain[i].ulongValue.toLong(), rebuilt)
    }
    return rebuilt
}

private sealed interface CanonicalNormFrame {
    class ArrayFrame(
        val elements: List<CborDataItem>,
        val normalizedTag: CborTag?,
        val inMapKey: Boolean,
        val output: ArrayList<CborDataItem>,
        var index: Int = 0,
    ) : CanonicalNormFrame

    class MapFrame(
        val entries: Iterator<Pair<CborDataItem, CborDataItem>>,
        val normalizedTag: CborTag?,
        val sortOrder: CanonicalSortOrder,
        val parentInMapKey: Boolean,
        val target: CanonicalMap,
        val rejectCollisions: Boolean,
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
                        val frame =
                            CanonicalNormFrame.ArrayFrame(
                                elements = elems,
                                normalizedTag = normTag,
                                inMapKey = currentInMapKey,
                                output = ArrayList(elems.size),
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
                    if (rawPairs == null &&
                        backing is CanonicalMap &&
                        backing.sortOrder == sortOrder &&
                        !item.chunked &&
                        !item.hasRawWire &&
                        normTag === item.tag &&
                        !currentInMapKey
                    ) {
                        completed = item
                    } else if (rawPairs == null && backing.isEmpty()) {
                        completed = CborMap(items = CanonicalMap(sortOrder), tag = normTag, chunked = false)
                    } else {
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
                            val frame =
                                CanonicalNormFrame.MapFrame(
                                    entries = iter,
                                    normalizedTag = normTag,
                                    sortOrder = sortOrder,
                                    parentInMapKey = currentInMapKey,
                                    target = CanonicalMap(sortOrder),
                                    rejectCollisions =
                                        rawPairs != null ||
                                            backing !is CanonicalMap ||
                                            backing.sortOrder != sortOrder ||
                                            currentInMapKey,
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
                    top.output.add(completed)
                    if (top.index < top.elements.size) {
                        currentItem = top.elements[top.index++]
                        currentInMapKey = top.inMapKey
                        break
                    }
                    stack.removeLast()
                    completed = CborArray(items = top.output, tag = top.normalizedTag, chunked = false)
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
                        top.target.putAlreadyNormalized(
                            normKey = top.pendingNormKey!!,
                            normValue = completed,
                            rejectCollision = top.rejectCollisions,
                        )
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
                    completed = CborMap(items = top.target, tag = top.normalizedTag, chunked = false)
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
                val rawMag = CborBignum.extractByteStringBytes(item)
                var firstNonZero = 0
                while (firstNonZero < rawMag.size && rawMag[firstNonZero] == 0.toByte()) {
                    firstNonZero++
                }
                val minLen = rawMag.size - firstNonZero
                val normOuterTag = normalizeTagChain(innerTag.tag)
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
            if (!item.hasRawWire && normTag === item.tag) {
                item
            } else {
                CborSimpleValue.trusted(
                    value = item.value,
                    type = item.type,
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
                CborFloat.trusted(
                    value = effectiveValue,
                    type = targetType,
                    tag = normTag,
                    cbor = null,
                )
            }
        }
        is CborArray, is CborMap -> error("Unreachable container in normalizeScalarItem")
    }
