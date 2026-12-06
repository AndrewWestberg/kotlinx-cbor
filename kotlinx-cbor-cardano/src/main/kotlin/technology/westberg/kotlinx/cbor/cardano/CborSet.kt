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
 * and `nonempty_oset<T> = #6.258([+ T]) / [+ T]` (CIP-0099 / Conway and Dijkstra ledgers).
 *
 * - Under [CardanoEra.CONWAY] and [CardanoEra.DIJKSTRA]: accepts both CBOR Tag `258` (`#6.258`)
 *   and untagged arrays per `conway.cddl`, `dijkstra.cddl`, and `cardano-ledger-binary` (`decodeSetNamed`),
 *   emits Tag `258` on encode by default, emits indefinite `0x9f` arrays above 23 elements, strictly
 *   rejects duplicate elements, and rejects empty sets when `nonEmpty = true` (or via [decodeNonEmpty]).
 * - Under [CardanoEra.SHELLEY] through [CardanoEra.BABBAGE] (protocol versions `2` through `8`): forbids CBOR
 *   Tag `258` on decode, accepts untagged arrays (deduplicating repeated elements in insertion order),
 *   omits Tag `258` on encode by default, and emits indefinite `0x9f` arrays above 23 elements.
 * - Under [CardanoEra.BYRON]: requires CBOR Tag `258` (`#6.258`), enforces strictly ascending duplicate-free
 *   canonical CBOR element order per `cardano-ledger-binary` (`decodeSetSkel`), and emits Tag `258` on encode.
 *
 * **Equality contract:** [equals] and [hashCode] are both order-sensitive and [hasTag258]-sensitive,
 * and [equals] returns `false` for non-[CborSet] instances. This intentionally differs from the
 * unordered `java.util.Set` equality contract so wire order and Tag `258` presence remain distinguishable.
 *
 * @param T Set element type.
 * @property hasTag258 Whether this set carried (or was constructed with) CBOR Tag `258` (`#6.258`).
 */
public class CborSet<T> private constructor(
    private val backing: Set<T>,
    public val hasTag258: Boolean,
) : AbstractSet<T>() {
    /**
     * Number of elements in this set.
     */
    override val size: Int
        get() = backing.size

    /**
     * Returns an unmodifiable iterator over this set's elements in their preserved wire or insertion order.
     *
     * Calling `remove()` on the returned iterator always throws [UnsupportedOperationException].
     *
     * @return Read-only iterator preserving element order.
     */
    override fun iterator(): MutableIterator<T> {
        val iter = backing.iterator()
        return object : MutableIterator<T> {
            override fun hasNext(): Boolean = iter.hasNext()

            override fun next(): T = iter.next()

            override fun remove(): Nothing = throw UnsupportedOperationException("CborSet is immutable")
        }
    }

    /**
     * Returns `true` if this set contains [element].
     *
     * @param element Element whose presence is tested.
     * @return `true` if [element] is present, or `false` otherwise.
     */
    override fun contains(element: T): Boolean = backing.contains(element)

    /**
     * Returns a defensive copy of this set's elements as a list in their preserved wire or insertion order.
     *
     * @return Ordered list containing this set's elements.
     */
    public fun toList(): List<T> = ArrayList(backing)

    /**
     * Converts this set into a [CborArray] without era-specific duplicate or Tag `258` constraints,
     * defaulting [includeTag258] to [hasTag258].
     *
     * Emits an indefinite-length array (`0x9f`) when the set contains more than 23 elements.
     *
     * @param includeTag258 Whether to attach CBOR Tag `258` (`#6.258`) to the returned array (defaults to [hasTag258]).
     * @param elementEncoder Encoder mapping each element of type [T] to a [CborDataItem].
     * @return Encoded [CborArray] data item.
     * @throws CborException If encoding any element fails.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun toDataItem(
        includeTag258: Boolean = hasTag258,
        elementEncoder: CborItemEncoder<T>,
    ): CborArray {
        val items = backing.mapTo(ArrayList(backing.size)) { elementEncoder.encode(it) }
        val indefinite = items.size > 23
        return CborArray(
            items = items,
            tag = if (includeTag258) CborTag(SET_TAG) else null,
            chunked = indefinite,
            preserveIndefiniteFraming = indefinite,
        )
    }

    /**
     * Converts this set into a [CborArray] under [era] framing, Tag `258`, duplicate, and Byron canonical ordering rules.
     *
     * Emits an indefinite-length array (`0x9f`) when [era] is not [CardanoEra.BYRON] and the set
     * contains more than 23 elements. Under [CardanoEra.BYRON], elements are sorted in strictly ascending
     * [CborEncoderConfig.LENGTH_FIRST_CANONICAL] order and duplicate encoded items are rejected. When
     * [CardanoEra.rejectDuplicateSetElements] is `true`, duplicate encoded items are rejected.
     *
     * @param era Cardano era determining framing, Tag `258` validation, Byron canonical ordering, and duplicate rejection.
     * @param includeTag258 Whether to attach CBOR Tag `258` (`#6.258`) to the returned array.
     * @param elementEncoder Encoder mapping each element of type [T] to a [CborDataItem].
     * @return Encoded [CborArray] data item.
     * @throws CborException If [includeTag258] violates [era] Tag `258` rules, duplicate encoded items occur when forbidden, or encoding fails.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun toDataItem(
        era: CardanoEra,
        includeTag258: Boolean = era.encodeSetTag258,
        elementEncoder: CborItemEncoder<T>,
    ): CborArray {
        if (includeTag258 && !era.allowSetTag258) {
            throw CborException("Cardano era $era forbids CBOR Tag 258 (#6.258) on CborSet")
        }
        if (!includeTag258 && era.requireSetTag258) {
            throw CborException("Cardano era $era requires CBOR Tag 258 (#6.258) on CborSet")
        }
        val items = backing.mapTo(ArrayList(backing.size)) { elementEncoder.encode(it) }
        if (era == CardanoEra.BYRON) {
            if (items.size > 1) {
                val pairs =
                    ArrayList<Pair<CborDataItem, ByteArray>>(items.size).also { list ->
                        for (item in items) {
                            list.add(item to Cbor.encodeToByteArray(item, CborEncoderConfig.LENGTH_FIRST_CANONICAL))
                        }
                    }
                pairs.sortWith { a, b -> compareLengthFirstCanonical(a.second, b.second) }
                for (i in 1 until pairs.size) {
                    if (compareLengthFirstCanonical(pairs[i - 1].second, pairs[i].second) == 0) {
                        throw CborException("Duplicate encoded element in $era CborSet (Tag 258): ${pairs[i].first}")
                    }
                }
                for (i in pairs.indices) {
                    items[i] = pairs[i].first
                }
            }
        } else if (era.rejectDuplicateSetElements && items.size > 1) {
            val seenItems = HashSet<CborDataItem>(items.size * 2)
            val seenEncoded = HashSet<EncodedElementKey>(items.size * 2)
            for (item in items) {
                if (!seenItems.add(item) || !seenEncoded.add(EncodedElementKey(Cbor.encodeToByteArray(item, era.encoderConfig)))) {
                    throw CborException("Duplicate encoded element in $era CborSet: $item")
                }
            }
        }
        val indefinite = era != CardanoEra.BYRON && items.size > 23
        return CborArray(
            items = items,
            tag = if (includeTag258) CborTag(SET_TAG) else null,
            chunked = indefinite,
            preserveIndefiniteFraming = indefinite,
        )
    }

    /**
     * Appends this set encoded under [era] rules into [buffer] without flipping its cursor.
     *
     * If [buffer] is `null`, allocates and returns a new readable [LongByteBuffer] containing the encoded bytes.
     *
     * @param buffer Optional destination buffer to append to, or `null` to allocate a new readable buffer.
     * @param era Cardano era supplying framing rules and [CborEncoderConfig].
     * @param includeTag258 Whether to prefix the array with CBOR Tag `258` (`#6.258`).
     * @param elementEncoder Encoder mapping each element of type [T] to a [CborDataItem].
     * @return Destination [buffer] (with advanced position) or newly allocated readable [LongByteBuffer].
     * @throws CborException If encoding any element or serializing the CBOR array fails.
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
        return buffer.put(encoded, 0, encoded.size)
    }

    /**
     * Encodes this set to CBOR bytes under [era] rules using [elementEncoder].
     *
     * @param era Cardano era supplying framing rules and [CborEncoderConfig].
     * @param includeTag258 Whether to prefix the array with CBOR Tag `258` (`#6.258`).
     * @param elementEncoder Encoder mapping each element of type [T] to a [CborDataItem].
     * @return Encoded CBOR byte array.
     * @throws CborException If encoding any element or serializing the CBOR array fails.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun encodeToByteArray(
        era: CardanoEra = CardanoEra.CONWAY,
        includeTag258: Boolean = era.encodeSetTag258,
        elementEncoder: CborItemEncoder<T>,
    ): ByteArray = Cbor.encodeToByteArray(toDataItem(era, includeTag258, elementEncoder), era.encoderConfig)

    /**
     * Compares this set to [other] using strictly order-sensitive and [hasTag258]-sensitive equality.
     *
     * Unlike the standard `java.util.Set` equality contract, returns `true` only when [other] is a
     * [CborSet] with the same [hasTag258] value, the same size, and equal elements in the exact same
     * iteration order.
     *
     * @param other Object to compare against.
     * @return `true` if [other] is a [CborSet] with matching [hasTag258] and identical ordered elements, or `false` otherwise.
     */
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

    /**
     * Computes an order-sensitive and [hasTag258]-sensitive hash code for this set.
     *
     * Differs from standard `java.util.Set.hashCode` to remain consistent with [equals].
     *
     * @return Order-sensitive and tag-sensitive hash code.
     */
    override fun hashCode(): Int {
        var result = hasTag258.hashCode()
        for (element in backing) {
            result = 31 * result + (element?.hashCode() ?: 0)
        }
        return result
    }

    /**
     * Returns a string representation of this set, its elements, and its [hasTag258] flag.
     *
     * @return Human-readable representation of this set.
     */
    override fun toString(): String = "CborSet(elements=$backing, hasTag258=$hasTag258)"

    /**
     * Constants, factory methods, and decoders for [CborSet].
     */
    public companion object {
        /**
         * CBOR semantic tag number (`258`) for mathematical finite sets (`#6.258`).
         */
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

        /**
         * Creates a [CborSet] from [elements] in iteration order.
         *
         * @param T Set element type.
         * @param elements Source elements in desired order.
         * @param nonEmpty When `true`, rejects empty [elements] to match CDDL `[+ T]`.
         * @param rejectDuplicates When `true`, throws [CborException] on duplicate elements; when `false`, deduplicates in insertion order.
         * @param hasTag258 Value to record in [CborSet.hasTag258].
         * @return New [CborSet] preserving insertion order.
         * @throws CborException If a duplicate element is encountered while [rejectDuplicates] is `true`, or if the set is empty while [nonEmpty] is `true`.
         */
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

        /**
         * Creates a [CborSet] with `hasTag258 = true` from [elements] in argument order, rejecting duplicates.
         *
         * @param T Set element type.
         * @param elements Unique elements in desired order.
         * @return New [CborSet] containing [elements].
         * @throws CborException If [elements] contains duplicate values.
         */
        @JvmStatic
        @SafeVarargs
        @Throws(CborException::class)
        public fun <T> ofElements(vararg elements: T): CborSet<T> = of(elements.asList(), nonEmpty = false, rejectDuplicates = true)

        /**
         * Decodes a complete CBOR set from [bytes] under [era] rules.
         *
         * @param T Decoded element type.
         * @param bytes Complete CBOR-encoded set payload.
         * @param era Cardano era supplying CBOR decoder configuration, Tag `258` policy, and duplicate policy.
         * @param nonEmpty When `true`, rejects an empty set to match CDDL `[+ T]`.
         * @param elementDecoder Decoder mapping each CBOR element item to [T].
         * @return Decoded [CborSet] preserving wire element order and Tag `258` presence.
         * @throws CborException If [bytes] is malformed, has trailing bytes, violates [era] Tag `258`, duplicate, or Byron ordering rules, or is empty when [nonEmpty] is `true`.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decode(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
            nonEmpty: Boolean = false,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = decodeFullInternal(bytes, era.decoderConfig, era, era.decoderConfig.streamConstraints.maxDocumentBytes, nonEmpty, elementDecoder)

        /**
         * Decodes a complete CBOR set from [buffer] under [era] rules, advancing `buffer.position()` to `buffer.limit()`.
         *
         * @param T Decoded element type.
         * @param buffer Readable buffer containing a complete CBOR-encoded set payload.
         * @param era Cardano era supplying CBOR decoder configuration, Tag `258` policy, and duplicate policy.
         * @param nonEmpty When `true`, rejects an empty set to match CDDL `[+ T]`.
         * @param elementDecoder Decoder mapping each CBOR element item to [T].
         * @return Decoded [CborSet] preserving wire element order and Tag `258` presence.
         * @throws CborException If [buffer] is malformed, has trailing bytes, violates [era] Tag `258`, duplicate, or Byron ordering rules, or is empty when [nonEmpty] is `true`.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decode(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.CONWAY,
            nonEmpty: Boolean = false,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = decodeFullInternal(buffer, era.decoderConfig, era, era.decoderConfig.streamConstraints.maxDocumentBytes, nonEmpty, elementDecoder)

        /**
         * Decodes a complete non-empty CBOR set (`[+ T]`) from [bytes] under [era] rules.
         *
         * @param T Decoded element type.
         * @param bytes Complete CBOR-encoded non-empty set payload.
         * @param era Cardano era supplying CBOR decoder configuration, Tag `258` policy, and duplicate policy.
         * @param elementDecoder Decoder mapping each CBOR element item to [T].
         * @return Decoded non-empty [CborSet] preserving wire element order and Tag `258` presence.
         * @throws CborException If [bytes] is malformed, has trailing bytes, is empty, or violates [era] set validation rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decodeNonEmpty(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = decode(bytes, era, nonEmpty = true, elementDecoder = elementDecoder)

        /**
         * Decodes a complete non-empty CBOR set (`[+ T]`) from [buffer] under [era] rules, advancing `buffer.position()` to `buffer.limit()`.
         *
         * @param T Decoded element type.
         * @param buffer Readable buffer containing a complete CBOR-encoded non-empty set payload.
         * @param era Cardano era supplying CBOR decoder configuration, Tag `258` policy, and duplicate policy.
         * @param elementDecoder Decoder mapping each CBOR element item to [T].
         * @return Decoded non-empty [CborSet] preserving wire element order and Tag `258` presence.
         * @throws CborException If [buffer] is malformed, has trailing bytes, is empty, or violates [era] set validation rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decodeNonEmpty(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.CONWAY,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = decode(buffer, era, nonEmpty = true, elementDecoder = elementDecoder)

        /**
         * Decodes the first CBOR set from [bytes] under [era] rules, ignoring trailing bytes.
         *
         * @param T Decoded element type.
         * @param bytes CBOR bytes starting with a set payload.
         * @param era Cardano era supplying CBOR decoder configuration, Tag `258` policy, and duplicate policy.
         * @param nonEmpty When `true`, rejects an empty set to match CDDL `[+ T]`.
         * @param elementDecoder Decoder mapping each CBOR element item to [T].
         * @return Decoded [CborSet] preserving wire element order and Tag `258` presence.
         * @throws CborException If the leading item is malformed, violates [era] set validation rules, or is empty when [nonEmpty] is `true`.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decodeFirst(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
            nonEmpty: Boolean = false,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = decodeFirstInternal(bytes, era.decoderConfig, era, era.decoderConfig.streamConstraints.maxDocumentBytes, nonEmpty, elementDecoder)

        /**
         * Decodes the first CBOR set from [buffer] under [era] rules, advancing `buffer.position()` past the consumed item.
         *
         * @param T Decoded element type.
         * @param buffer Readable buffer starting with a CBOR set payload.
         * @param era Cardano era supplying CBOR decoder configuration, Tag `258` policy, and duplicate policy.
         * @param nonEmpty When `true`, rejects an empty set to match CDDL `[+ T]`.
         * @param elementDecoder Decoder mapping each CBOR element item to [T].
         * @return Decoded [CborSet] preserving wire element order and Tag `258` presence.
         * @throws CborException If the leading item is malformed, violates [era] set validation rules, or is empty when [nonEmpty] is `true`.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decodeFirst(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.CONWAY,
            nonEmpty: Boolean = false,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = decodeFirstInternal(buffer, era.decoderConfig, era, era.decoderConfig.streamConstraints.maxDocumentBytes, nonEmpty, elementDecoder)

        /**
         * Decodes the first non-empty CBOR set (`[+ T]`) from [bytes] under [era] rules, ignoring trailing bytes.
         *
         * @param T Decoded element type.
         * @param bytes CBOR bytes starting with a non-empty set payload.
         * @param era Cardano era supplying CBOR decoder configuration, Tag `258` policy, and duplicate policy.
         * @param elementDecoder Decoder mapping each CBOR element item to [T].
         * @return Decoded non-empty [CborSet] preserving wire element order and Tag `258` presence.
         * @throws CborException If the leading item is malformed, empty, or violates [era] set validation rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decodeFirstNonEmpty(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = decodeFirst(bytes, era, nonEmpty = true, elementDecoder = elementDecoder)

        /**
         * Decodes the first non-empty CBOR set (`[+ T]`) from [buffer] under [era] rules, advancing `buffer.position()` past the consumed item.
         *
         * @param T Decoded element type.
         * @param buffer Readable buffer starting with a non-empty CBOR set payload.
         * @param era Cardano era supplying CBOR decoder configuration, Tag `258` policy, and duplicate policy.
         * @param elementDecoder Decoder mapping each CBOR element item to [T].
         * @return Decoded non-empty [CborSet] preserving wire element order and Tag `258` presence.
         * @throws CborException If the leading item is malformed, empty, or violates [era] set validation rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decodeFirstNonEmpty(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.CONWAY,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = decodeFirst(buffer, era, nonEmpty = true, elementDecoder = elementDecoder)

        /**
         * Converts a [CborDataItem] into a [CborSet] enforcing [era] Tag `258`, duplicate, and ordering rules.
         *
         * Under [CardanoEra.BYRON], elements must additionally appear in strictly ascending
         * [CborEncoderConfig.LENGTH_FIRST_CANONICAL] byte order.
         *
         * @param T Decoded element type.
         * @param item CBOR array item (tagged `#6.258` or untagged as permitted by [era]).
         * @param era Cardano era supplying Tag `258`, duplicate, and ordering rules.
         * @param nonEmpty When `true`, rejects an empty array to match CDDL `[+ T]`.
         * @param elementDecoder Decoder mapping each CBOR element item to [T].
         * @return Converted [CborSet] preserving wire element order and Tag `258` presence.
         * @throws CborException If [item] has an invalid or disallowed tag, is not a [CborArray], violates [era] duplicate or Byron ordering rules, or is empty when [nonEmpty] is `true`.
         */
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
                val decoded = elementDecoder.decode(rawElement)
                if (seenRaw != null &&
                    !KeepRaw.isPlutusBearingLedgerValue(decoded) &&
                    !seenRaw.add(rawElement)
                ) {
                    throw CborException("Duplicate CBOR element in $era CborSet (Tag 258): $rawElement")
                }
                if (!result.add(decoded) && era.rejectDuplicateSetElements) {
                    throw CborException("Duplicate decoded element in $era CborSet (Tag 258): $decoded")
                }
            }
            return CborSet(result, hasTag258 = hasTag)
        }

        @JvmSynthetic
        internal fun <T> decodeFullInternal(
            bytes: ByteArray,
            config: technology.westberg.kotlinx.cbor.CborDecoderConfig,
            era: CardanoEra,
            maxMessageBytes: Long,
            nonEmpty: Boolean,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> {
            if (bytes.size.toLong() > maxMessageBytes) {
                throw CborException("CBOR payload length (${bytes.size} bytes) exceeds maxMessageBytes ($maxMessageBytes)")
            }
            val effective = KeepRaw.constrainMaxMessageBytes(config, maxMessageBytes)
            if (effective.duplicateMapKeyPolicy == technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy.REJECT ||
                effective.duplicateMapKeyPolicy == technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST
            ) {
                val item = Cbor.decodeLazyFull(bytes, CardanoConfigCache.keepAllConfig(effective))
                val set = fromDataItem(item, era, nonEmpty, elementDecoder)
                if (!KeepRaw.isPlutusBearingLedgerValue(set) &&
                    effective.duplicateMapKeyPolicy == technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy.REJECT
                ) {
                    Cbor.decodeFull(bytes, effective)
                }
                return set
            }
            return fromDataItem(Cbor.decodeFull(bytes, effective), era, nonEmpty, elementDecoder)
        }

        @JvmSynthetic
        internal fun <T> decodeFullInternal(
            buffer: LongByteBuffer,
            config: technology.westberg.kotlinx.cbor.CborDecoderConfig,
            era: CardanoEra,
            maxMessageBytes: Long,
            nonEmpty: Boolean,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> {
            val effective = KeepRaw.constrainMaxMessageBytes(config, maxMessageBytes)
            buffer.validateCursorBounds()
            val remaining = buffer.remaining()
            if (remaining > maxMessageBytes) {
                throw CborException("CBOR payload length ($remaining bytes) exceeds maxMessageBytes ($maxMessageBytes)")
            }
            val startPos = buffer.position()
            try {
                if (effective.duplicateMapKeyPolicy == technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy.REJECT ||
                    effective.duplicateMapKeyPolicy == technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST
                ) {
                    val item = Cbor.decodeFull(buffer, CardanoConfigCache.keepAllConfig(effective))
                    val set = fromDataItem(item, era, nonEmpty, elementDecoder)
                    if (!KeepRaw.isPlutusBearingLedgerValue(set) &&
                        effective.duplicateMapKeyPolicy == technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy.REJECT
                    ) {
                        buffer.position(startPos)
                        Cbor.decodeFull(buffer, effective)
                    }
                    return set
                }
                return fromDataItem(Cbor.decodeFull(buffer, effective), era, nonEmpty, elementDecoder)
            } catch (t: Throwable) {
                buffer.position(startPos)
                throw t
            }
        }

        @JvmSynthetic
        internal fun <T> decodeFirstInternal(
            bytes: ByteArray,
            config: technology.westberg.kotlinx.cbor.CborDecoderConfig,
            era: CardanoEra,
            maxMessageBytes: Long,
            nonEmpty: Boolean,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> {
            val effective = KeepRaw.constrainMaxMessageBytes(config, maxMessageBytes)
            if (effective.duplicateMapKeyPolicy == technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy.REJECT ||
                effective.duplicateMapKeyPolicy == technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST
            ) {
                val res = Cbor.decodeFirst(bytes, CardanoConfigCache.keepAllConfig(effective))
                if (res.bytesConsumed > maxMessageBytes) {
                    throw CborException("CBOR item length (${res.bytesConsumed} bytes) exceeds maxMessageBytes ($maxMessageBytes)")
                }
                val set = fromDataItem(res.item, era, nonEmpty, elementDecoder)
                if (!KeepRaw.isPlutusBearingLedgerValue(set) &&
                    effective.duplicateMapKeyPolicy == technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy.REJECT
                ) {
                    Cbor.decodeFirst(bytes, effective)
                }
                return set
            }
            val res = Cbor.decodeFirst(bytes, effective)
            if (res.bytesConsumed > maxMessageBytes) {
                throw CborException("CBOR item length (${res.bytesConsumed} bytes) exceeds maxMessageBytes ($maxMessageBytes)")
            }
            return fromDataItem(res.item, era, nonEmpty, elementDecoder)
        }

        @JvmSynthetic
        internal fun <T> decodeFirstInternal(
            buffer: LongByteBuffer,
            config: technology.westberg.kotlinx.cbor.CborDecoderConfig,
            era: CardanoEra,
            maxMessageBytes: Long,
            nonEmpty: Boolean,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> {
            val effective = KeepRaw.constrainMaxMessageBytes(config, maxMessageBytes)
            buffer.validateCursorBounds()
            val startPos = buffer.position()
            try {
                if (effective.duplicateMapKeyPolicy == technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy.REJECT ||
                    effective.duplicateMapKeyPolicy == technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST
                ) {
                    val item = Cbor.decodeFirst(buffer, CardanoConfigCache.keepAllConfig(effective))
                    val consumed = buffer.position() - startPos
                    if (consumed > maxMessageBytes) {
                        throw CborException("CBOR item length ($consumed bytes) exceeds maxMessageBytes ($maxMessageBytes)")
                    }
                    val set = fromDataItem(item, era, nonEmpty, elementDecoder)
                    if (!KeepRaw.isPlutusBearingLedgerValue(set) &&
                        effective.duplicateMapKeyPolicy == technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy.REJECT
                    ) {
                        buffer.position(startPos)
                        Cbor.decodeFirst(buffer, effective)
                    }
                    return set
                }
                val item = Cbor.decodeFirst(buffer, effective)
                val consumed = buffer.position() - startPos
                if (consumed > maxMessageBytes) {
                    throw CborException("CBOR item length ($consumed bytes) exceeds maxMessageBytes ($maxMessageBytes)")
                }
                return fromDataItem(item, era, nonEmpty, elementDecoder)
            } catch (t: Throwable) {
                buffer.position(startPos)
                throw t
            }
        }

        /**
         * Converts a non-empty [CborDataItem] (`[+ T]`) into a [CborSet] enforcing [era] set validation rules.
         *
         * @param T Decoded element type.
         * @param item Non-empty CBOR array item (tagged `#6.258` or untagged as permitted by [era]).
         * @param era Cardano era supplying Tag `258`, duplicate, and ordering rules.
         * @param elementDecoder Decoder mapping each CBOR element item to [T].
         * @return Converted non-empty [CborSet] preserving wire element order and Tag `258` presence.
         * @throws CborException If [item] is empty, not a [CborArray], or violates [era] Tag `258`, duplicate, or Byron ordering rules.
         */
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

    private class EncodedElementKey(
        private val bytes: ByteArray,
    ) {
        private val hash: Int = bytes.contentHashCode()

        override fun hashCode(): Int = hash

        override fun equals(other: Any?): Boolean =
            this === other || (other is EncodedElementKey && bytes.contentEquals(other.bytes))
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
