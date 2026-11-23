package kotlinx.cbor.canonical

import kotlinx.cbor.CanonicalSortOrder
import kotlinx.cbor.Cbor
import kotlinx.cbor.CborEncoderConfig
import kotlinx.cbor.compareEncodedBytes
import kotlinx.cbor.model.CborDataItem
import java.util.SortedMap
import java.util.TreeMap

/**
 * Represents a [MutableMap] that stores canonically sorted CBOR data items.
 *
 * Defaults to [CanonicalComparator] (RFC 7049 / RFC 8949 section 4.2.3 length-first canonical order)
 * and also supports [CoreDeterministicComparator] (RFC 8949 section 4.2.1 bytewise lexicographic order).
 */
class CanonicalMap : TreeMap<CborDataItem, CborDataItem> {
    constructor() : super(CanonicalComparator)

    constructor(comparator: Comparator<in CborDataItem>) : super(comparator)

    constructor(order: CanonicalSortOrder) : super(
        when (order) {
            CanonicalSortOrder.CORE_DETERMINISTIC -> CoreDeterministicComparator
            CanonicalSortOrder.LENGTH_FIRST -> CanonicalComparator
        },
    )

    constructor(m: MutableMap<out CborDataItem, out CborDataItem>) : super(CanonicalComparator) {
        putAll(m)
    }

    constructor(m: SortedMap<CborDataItem, out CborDataItem>) : super(m)
}

fun canonicalMapOf(vararg pairs: Pair<CborDataItem, CborDataItem>): MutableMap<CborDataItem, CborDataItem> =
    CanonicalMap(CanonicalSortOrder.LENGTH_FIRST).apply { putAll(pairs) }

fun coreDeterministicMapOf(vararg pairs: Pair<CborDataItem, CborDataItem>): MutableMap<CborDataItem, CborDataItem> =
    CanonicalMap(CanonicalSortOrder.CORE_DETERMINISTIC).apply { putAll(pairs) }

/**
 * Thread-safe RFC 7049 section 3.9 / RFC 8949 section 4.2.3 length-first canonical comparator.
 */
object CanonicalComparator : Comparator<CborDataItem> {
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
        val b1 = Cbor.encodeToByteArray(o1, CborEncoderConfig.LENGTH_FIRST_CANONICAL)
        val b2 = Cbor.encodeToByteArray(o2, CborEncoderConfig.LENGTH_FIRST_CANONICAL)
        return compareEncodedBytes(b1, b2, CanonicalSortOrder.LENGTH_FIRST)
    }
}

/**
 * Thread-safe RFC 8949 section 4.2.1 Core Deterministic bytewise lexicographic comparator.
 */
object CoreDeterministicComparator : Comparator<CborDataItem> {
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
        val b1 = Cbor.encodeToByteArray(o1, CborEncoderConfig.CORE_DETERMINISTIC)
        val b2 = Cbor.encodeToByteArray(o2, CborEncoderConfig.CORE_DETERMINISTIC)
        return compareEncodedBytes(b1, b2, CanonicalSortOrder.CORE_DETERMINISTIC)
    }
}
