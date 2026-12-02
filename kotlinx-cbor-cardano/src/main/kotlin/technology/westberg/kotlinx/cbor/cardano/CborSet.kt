package technology.westberg.kotlinx.cbor.cardano

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborEncoderConfig
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborTag
import java.util.AbstractSet
import java.util.Arrays
import java.util.Collections

/**
 * Cardano CDDL `set<T> = #6.258([* T]) / [* T]`, `nonempty_set<T> = #6.258([+ T]) / [+ T]`,
 * and `nonempty_oset<T> = #6.258([+ T]) / [+ T]` (CIP-0099 / Conway & Dijkstra ledgers).
 *
 * - Under [CardanoEra.CONWAY] and [CardanoEra.DIJKSTRA]: accepts both CBOR Tag `258` (`#6.258`)
 *   and untagged arrays per `conway.cddl`, `dijkstra.cddl`, and `cardano-ledger-binary` (`decodeSetNamed`),
 *   emits Tag `258` on encode by default, emits indefinite `0x9f` arrays above 23 elements, strictly
 *   rejects duplicate elements, and rejects empty sets when `nonEmpty = true` (or via [decodeNonEmpty]).
 * - Under [CardanoEra.SHELLEY] through [CardanoEra.BABBAGE] (protocol versions `2..8`): forbids CBOR
 *   Tag `258` on decode, accepts untagged arrays (deduplicating repeated elements in insertion order),
 *   omits Tag `258` on encode by default, and emits indefinite `0x9f` arrays above 23 elements.
 * - Under [CardanoEra.BYRON]: requires CBOR Tag `258` (`#6.258`), enforces strictly ascending duplicate-free
 *   canonical CBOR element order per `cardano-ledger-binary` (`decodeSetSkel`), and emits Tag `258` on encode.
 */
public class CborSet<T> private constructor(
    private val backing: Set<T>,
    public val hasTag258: Boolean,
) : AbstractSet<T>() {
    override val size: Int
        get() = backing.size

    override fun iterator(): MutableIterator<T> {
        val iter = backing.iterator()
        return object : MutableIterator<T> {
            override fun hasNext(): Boolean = iter.hasNext()

            override fun next(): T = iter.next()

            override fun remove(): Nothing = throw UnsupportedOperationException("CborSet is immutable")
        }
    }

    override fun contains(element: T): Boolean = backing.contains(element)

    public fun toList(): List<T> = ArrayList(backing)

    @JvmOverloads
    @Throws(CborException::class)
    public fun toDataItem(
        includeTag258: Boolean = true,
        elementEncoder: CborItemEncoder<T>,
    ): CborArray = toDataItem(CardanoEra.CONWAY, includeTag258, elementEncoder)

    @JvmOverloads
    @Throws(CborException::class)
    public fun toDataItem(
        era: CardanoEra,
        includeTag258: Boolean = era.encodeSetTag258,
        elementEncoder: CborItemEncoder<T>,
    ): CborArray {
        val items = backing.mapTo(ArrayList(backing.size)) { elementEncoder.encode(it) }
        val indefinite = era != CardanoEra.BYRON && items.size > 23
        return CborArray(
            items = items,
            tag = if (includeTag258) CborTag(SET_TAG) else null,
            chunked = indefinite,
            preserveIndefiniteFraming = indefinite,
        )
    }

    /**
     * Appends this set encoded under [era] rules into [buffer] without flipping its cursor
     * (or allocates and returns a new readable [LongByteBuffer] if [buffer] is `null`).
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun encode(
        buffer: LongByteBuffer? = null,
        era: CardanoEra = CardanoEra.CONWAY,
        includeTag258: Boolean = era.encodeSetTag258,
        elementEncoder: CborItemEncoder<T>,
    ): LongByteBuffer {
        val encoded = encodeToByteArray(era, includeTag258, elementEncoder)
        if (buffer == null) {
            return LongByteBuffer.wrap(encoded)
        }
        buffer.put(LongByteBuffer.wrap(encoded))
        return buffer
    }

    @JvmOverloads
    @Throws(CborException::class)
    public fun encodeToByteArray(
        era: CardanoEra = CardanoEra.CONWAY,
        includeTag258: Boolean = era.encodeSetTag258,
        elementEncoder: CborItemEncoder<T>,
    ): ByteArray = Cbor.encodeToByteArray(toDataItem(era, includeTag258, elementEncoder), era.encoderConfig)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CborSet<*>) return false
        if (hasTag258 != other.hasTag258) return false
        if (backing.size != other.backing.size) return false
        val leftIter = backing.iterator()
        val rightIter = other.backing.iterator()
        while (leftIter.hasNext() && rightIter.hasNext()) {
            if (leftIter.next() != rightIter.next()) return false
        }
        return !leftIter.hasNext() && !rightIter.hasNext()
    }

    override fun hashCode(): Int {
        var result = hasTag258.hashCode()
        for (element in backing) {
            result = 31 * result + (element?.hashCode() ?: 0)
        }
        return result
    }

    override fun toString(): String = "CborSet(elements=$backing, hasTag258=$hasTag258)"

    public companion object {
        public const val SET_TAG: Long = 258L
        private val SET_TAG_ULONG: ULong = 258uL

        @JvmSynthetic
        internal fun <T> create(
            backing: Set<T>,
            hasTag258: Boolean,
        ): CborSet<T> = CborSet(backing, hasTag258 = hasTag258)

        @JvmSynthetic
        internal fun <T> empty(hasTag258: Boolean): CborSet<T> = CborSet(emptySet(), hasTag258 = hasTag258)

        @JvmSynthetic
        internal fun <T> singleton(
            element: T,
            hasTag258: Boolean,
        ): CborSet<T> = CborSet(Collections.singleton(element), hasTag258 = hasTag258)

        @JvmSynthetic
        internal fun <T> ofOwnedUniqueArray(
            elements: Array<Any?>,
            hasTag258: Boolean,
        ): CborSet<T> = CborSet(SmallOrderedSet(elements), hasTag258 = hasTag258)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> of(
            elements: Iterable<T>,
            nonEmpty: Boolean = false,
            rejectDuplicates: Boolean = true,
            hasTag258: Boolean = true,
        ): CborSet<T> {
            val set = LinkedHashSet<T>()
            for (elem in elements) {
                if (!set.add(elem) && rejectDuplicates) {
                    throw CborException("Duplicate element in CborSet: $elem")
                }
            }
            if (nonEmpty && set.isEmpty()) {
                throw CborException("Non-empty CborSet (#6.258([+ T])) must contain at least one element")
            }
            return CborSet(set, hasTag258 = hasTag258)
        }

        @JvmStatic
        @SafeVarargs
        @Throws(CborException::class)
        public fun <T> ofElements(vararg elements: T): CborSet<T> = of(elements.asList(), nonEmpty = false, rejectDuplicates = true)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decode(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
            nonEmpty: Boolean = false,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = fromDataItem(Cbor.decodeFull(bytes, era.decoderConfig), era, nonEmpty, elementDecoder)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decode(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.CONWAY,
            nonEmpty: Boolean = false,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = fromDataItem(Cbor.decodeFull(buffer, era.decoderConfig), era, nonEmpty, elementDecoder)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decodeNonEmpty(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = decode(bytes, era, nonEmpty = true, elementDecoder = elementDecoder)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decodeNonEmpty(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.CONWAY,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = decode(buffer, era, nonEmpty = true, elementDecoder = elementDecoder)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decodeFirst(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
            nonEmpty: Boolean = false,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = fromDataItem(Cbor.decodeFirst(bytes, era.decoderConfig).item, era, nonEmpty, elementDecoder)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decodeFirst(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.CONWAY,
            nonEmpty: Boolean = false,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = fromDataItem(Cbor.decodeFirst(buffer, era.decoderConfig), era, nonEmpty, elementDecoder)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decodeFirstNonEmpty(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = decodeFirst(bytes, era, nonEmpty = true, elementDecoder = elementDecoder)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decodeFirstNonEmpty(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.CONWAY,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = decodeFirst(buffer, era, nonEmpty = true, elementDecoder = elementDecoder)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> fromDataItem(
            item: CborDataItem,
            era: CardanoEra = CardanoEra.CONWAY,
            nonEmpty: Boolean = false,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> {
            val tag = item.tag
            val hasTag =
                if (tag != null) {
                    if (tag.ulongValue != SET_TAG_ULONG || tag.tag != null) {
                        throw CborException("Expected CBOR Tag 258 (#6.258) for CborSet, got tag=$tag")
                    }
                    if (!era.allowSetTag258) {
                        throw CborException("Cardano era $era forbids CBOR Tag 258 (#6.258) on CborSet")
                    }
                    true
                } else {
                    if (era.requireSetTag258) {
                        throw CborException("Cardano era $era requires CBOR Tag 258 (#6.258) on CborSet")
                    }
                    false
                }
            val array =
                item as? CborArray
                    ?: throw CborException("CborSet requires a CBOR array payload, got ${item.majorType}")
            if (nonEmpty && array.isEmpty()) {
                throw CborException("Cardano non-empty CborSet (#6.258([+ T])) must not be empty")
            }
            val seenRaw = if (era.rejectDuplicateSetElements) HashSet<CborDataItem>(array.size) else null
            val enforceByronAscending = era == CardanoEra.BYRON
            var prevCanonicalKey: ByteArray? = null
            val result = LinkedHashSet<T>(array.size)
            for (rawElement in array) {
                if (enforceByronAscending) {
                    val canonicalKey = Cbor.encodeToByteArray(rawElement, CborEncoderConfig.LENGTH_FIRST_CANONICAL)
                    val prev = prevCanonicalKey
                    if (prev != null && compareLengthFirstCanonical(prev, canonicalKey) >= 0) {
                        throw CborException(
                            "Byron CborSet (Tag 258) requires strictly ascending duplicate-free canonical element order, got $rawElement",
                        )
                    }
                    prevCanonicalKey = canonicalKey
                }
                if (seenRaw != null && !seenRaw.add(rawElement)) {
                    throw CborException("Duplicate CBOR element in $era CborSet (Tag 258): $rawElement")
                }
                val decoded = elementDecoder.decode(rawElement)
                if (!result.add(decoded) && era.rejectDuplicateSetElements) {
                    throw CborException("Duplicate decoded element in $era CborSet (Tag 258): $decoded")
                }
            }
            return CborSet(result, hasTag258 = hasTag)
        }

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> fromDataItemNonEmpty(
            item: CborDataItem,
            era: CardanoEra = CardanoEra.CONWAY,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = fromDataItem(item, era, nonEmpty = true, elementDecoder = elementDecoder)

        private fun compareLengthFirstCanonical(
            left: ByteArray,
            right: ByteArray,
        ): Int {
            if (left.size != right.size) {
                return left.size.compareTo(right.size)
            }
            return Arrays.compareUnsigned(left, right)
        }
    }

    private class SmallOrderedSet<T>(
        private val elements: Array<Any?>,
    ) : AbstractSet<T>() {
        override val size: Int
            get() = elements.size

        override fun contains(element: T): Boolean {
            for (item in elements) {
                if (item == element) return true
            }
            return false
        }

        override fun iterator(): MutableIterator<T> =
            object : MutableIterator<T> {
                private var cursor = 0

                override fun hasNext(): Boolean = cursor < elements.size

                override fun next(): T {
                    if (cursor >= elements.size) throw NoSuchElementException()
                    @Suppress("UNCHECKED_CAST")
                    return elements[cursor++] as T
                }

                override fun remove(): Nothing = throw UnsupportedOperationException("CborSet is immutable")
            }
    }
}
