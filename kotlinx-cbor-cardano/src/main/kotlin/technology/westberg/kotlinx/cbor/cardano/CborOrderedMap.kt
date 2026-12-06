package technology.westberg.kotlinx.cbor.cardano

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.CborStreamConstraints
import technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborMap
import java.util.AbstractMap
import java.util.Collections

/**
 * Order-preserving Cardano CDDL map matching `nonempty_omap<K, V> = {+ K => V}` introduced in
 * `dijkstra.cddl` (for example, `eb_references = nonempty_omap<hash32, uint .size 4>`).
 *
 * Unlike standard canonical ledger maps
 * ([CborEncoderConfig.LENGTH_FIRST_CANONICAL][technology.westberg.kotlinx.cbor.CborEncoderConfig.LENGTH_FIRST_CANONICAL]),
 * entry order in `nonempty_omap` is semantically significant and strictly preserved across decoding,
 * encoding, and equality while still forbidding duplicate keys and canonicalizing nested regular maps.
 *
 * **Equality contract:** [equals] and [hashCode] are strictly order-sensitive and only match other
 * [CborOrderedMap] instances with identical key-value pairs in the same sequence order, which
 * intentionally differs from the unordered `java.util.Map` contract.
 *
 * @param K Map key type.
 * @param V Map value type.
 */
public class CborOrderedMap<K, V> private constructor(
    private val backing: LinkedHashMap<K, V>,
) : AbstractMap<K, V>() {
    /**
     * Unmodifiable view of the map entries in their preserved wire or insertion order.
     */
    override val entries: MutableSet<MutableMap.MutableEntry<K, V>>
        get() = Collections.unmodifiableMap(backing).entries

    /**
     * Number of key-value entries in this map.
     */
    override val size: Int
        get() = backing.size

    /**
     * Returns `true` if this map contains a mapping for [key].
     *
     * @param key Key whose presence is tested.
     * @return `true` if [key] is present, or `false` otherwise.
     */
    override fun containsKey(key: K): Boolean = backing.containsKey(key)

    /**
     * Returns the value mapped to [key], or `null` if [key] is absent.
     *
     * @param key Key whose associated value is retrieved.
     * @return Mapped value for [key], or `null` when absent.
     */
    override fun get(key: K): V? = backing[key]

    /**
     * Returns entries as an immutable list in their exact preserved wire or insertion order.
     *
     * @return Ordered list of `(key, value)` pairs.
     */
    public fun toEntryList(): List<Pair<K, V>> = backing.entries.map { it.key to it.value }

    /**
     * Converts this map into an order-preserving [CborMap] using [keyEncoder] and [valueEncoder].
     *
     * @param keyEncoder Encoder mapping each key of type [K] to a [CborDataItem].
     * @param valueEncoder Encoder mapping each value of type [V] to a [CborDataItem].
     * @return Untagged [CborMap] with entry order preservation enabled.
     * @throws CborException If encoding a key or value fails, or if two distinct keys encode to equal CBOR items.
     */
    @Throws(CborException::class)
    public fun toDataItem(
        keyEncoder: CborItemEncoder<K>,
        valueEncoder: CborItemEncoder<V>,
    ): CborMap {
        val raw = LinkedHashMap<CborDataItem, CborDataItem>(backing.size)
        for ((k, v) in backing) {
            val encodedKey = keyEncoder.encode(k)
            val encodedValue = valueEncoder.encode(v)
            if (raw.put(encodedKey, encodedValue) != null) {
                throw CborException("Duplicate encoded CBOR key in CborOrderedMap: $encodedKey")
            }
        }
        return CborMap(raw, preserveEntryOrder = true)
    }

    /**
     * Appends this map encoded under [CardanoEra.DIJKSTRA] rules into [buffer] without flipping its cursor.
     *
     * If [buffer] is `null`, allocates and returns a new readable [LongByteBuffer] containing the encoded bytes.
     *
     * @param buffer Optional destination buffer to append to, or `null` to allocate a new readable buffer.
     * @param keyEncoder Encoder mapping each key of type [K] to a [CborDataItem].
     * @param valueEncoder Encoder mapping each value of type [V] to a [CborDataItem].
     * @return Destination [buffer] (with advanced position) or newly allocated readable [LongByteBuffer].
     * @throws CborException If encoding fails or two keys encode to duplicate CBOR items.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun encode(
        buffer: LongByteBuffer? = null,
        keyEncoder: CborItemEncoder<K>,
        valueEncoder: CborItemEncoder<V>,
    ): LongByteBuffer = encode(buffer, CardanoEra.DIJKSTRA, keyEncoder, valueEncoder)

    /**
     * Appends this map encoded under [era] rules into [buffer] without flipping its cursor.
     *
     * If [buffer] is `null`, allocates and returns a new readable [LongByteBuffer] containing the encoded bytes.
     *
     * @param buffer Optional destination buffer to append to, or `null` to allocate a new readable buffer.
     * @param era Cardano era supplying the [CborEncoderConfig][technology.westberg.kotlinx.cbor.CborEncoderConfig] for child items.
     * @param keyEncoder Encoder mapping each key of type [K] to a [CborDataItem].
     * @param valueEncoder Encoder mapping each value of type [V] to a [CborDataItem].
     * @return Destination [buffer] (with advanced position) or newly allocated readable [LongByteBuffer].
     * @throws CborException If encoding fails or two keys encode to duplicate CBOR items.
     */
    @Throws(CborException::class)
    public fun encode(
        buffer: LongByteBuffer?,
        era: CardanoEra,
        keyEncoder: CborItemEncoder<K>,
        valueEncoder: CborItemEncoder<V>,
    ): LongByteBuffer {
        val encoded = encodeToByteArray(era, keyEncoder, valueEncoder)
        if (buffer == null) {
            return LongByteBuffer.wrap(encoded)
        }
        return buffer.put(encoded, 0, encoded.size)
    }

    /**
     * Encodes this map to CBOR bytes under [CardanoEra.DIJKSTRA] rules while strictly preserving
     * outer entry order and canonically sorting any nested regular [CborMap] values.
     *
     * @param keyEncoder Encoder mapping each key of type [K] to a [CborDataItem].
     * @param valueEncoder Encoder mapping each value of type [V] to a [CborDataItem].
     * @return Encoded CBOR byte array.
     * @throws CborException If encoding fails or two keys encode to duplicate CBOR items.
     */
    @Throws(CborException::class)
    public fun encodeToByteArray(
        keyEncoder: CborItemEncoder<K>,
        valueEncoder: CborItemEncoder<V>,
    ): ByteArray = encodeToByteArray(CardanoEra.DIJKSTRA, keyEncoder, valueEncoder)

    /**
     * Encodes this map to CBOR bytes under [era] rules while strictly preserving outer entry order
     * and applying [era]'s [CborEncoderConfig][technology.westberg.kotlinx.cbor.CborEncoderConfig] to child keys and values.
     *
     * @param era Cardano era supplying the [CborEncoderConfig][technology.westberg.kotlinx.cbor.CborEncoderConfig] for child items.
     * @param keyEncoder Encoder mapping each key of type [K] to a [CborDataItem].
     * @param valueEncoder Encoder mapping each value of type [V] to a [CborDataItem].
     * @return Encoded CBOR byte array.
     * @throws CborException If encoding fails or two keys encode to duplicate CBOR items.
     */
    @Throws(CborException::class)
    public fun encodeToByteArray(
        era: CardanoEra,
        keyEncoder: CborItemEncoder<K>,
        valueEncoder: CborItemEncoder<V>,
    ): ByteArray = Cbor.encodeToByteArray(toDataItem(keyEncoder, valueEncoder), era.encoderConfig)

    /**
     * Compares this map to [other] using strictly order-sensitive entry equality.
     *
     * Unlike the standard `java.util.Map` equality contract, returns `true` only when [other] is a
     * [CborOrderedMap] with the same size and equal `(key, value)` pairs in the exact same iteration order.
     *
     * @param other Object to compare against.
     * @return `true` if [other] is a [CborOrderedMap] with identical ordered entries, or `false` otherwise.
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CborOrderedMap<*, *>) return false
        if (backing.size != other.backing.size) return false
        val leftIter = backing.entries.iterator()
        val rightIter = other.backing.entries.iterator()
        while (leftIter.hasNext() && rightIter.hasNext()) {
            val left = leftIter.next()
            val right = rightIter.next()
            if (left.key != right.key || left.value != right.value) return false
        }
        return !leftIter.hasNext() && !rightIter.hasNext()
    }

    /**
     * Computes an order-sensitive hash code across all entries in iteration order.
     *
     * Differs from standard `java.util.Map.hashCode` to stay consistent with order-sensitive [equals].
     *
     * @return Order-sensitive hash code for this map.
     */
    override fun hashCode(): Int {
        var result = 1
        for ((k, v) in backing) {
            val entryHash = 31 * (k?.hashCode() ?: 0) + (v?.hashCode() ?: 0)
            result = 31 * result + entryHash
        }
        return result
    }

    /**
     * Returns a string representation of this ordered map and its entries.
     *
     * @return Human-readable representation of this map.
     */
    override fun toString(): String = "CborOrderedMap(entries=$backing)"

    /**
     * Factory and decoding methods for constructing and parsing [CborOrderedMap] instances.
     */
    public companion object {
        private val STRICT_WIRE_MAP_DECODER_CONFIG =
            CborDecoderConfig(
                duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT,
                allowIndefiniteLength = true,
                validateBignumTags = false,
                streamConstraints = CborStreamConstraints.UNBOUNDED,
            )

        /**
         * Creates a [CborOrderedMap] from [entries] in iteration order, rejecting duplicate keys.
         *
         * @param K Map key type.
         * @param V Map value type.
         * @param entries Ordered sequence of `(key, value)` pairs.
         * @param nonEmpty When `true`, rejects empty [entries] to match CDDL `{+ K => V}`.
         * @return New [CborOrderedMap] preserving the order of [entries].
         * @throws CborException If [entries] contains duplicate keys, or is empty when [nonEmpty] is `true`.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <K, V> of(
            entries: Iterable<Pair<K, V>>,
            nonEmpty: Boolean = false,
        ): CborOrderedMap<K, V> {
            val map = LinkedHashMap<K, V>()
            for ((k, v) in entries) {
                if (map.containsKey(k)) {
                    throw CborException("Duplicate key in CborOrderedMap: $k")
                }
                map[k] = v
            }
            if (nonEmpty && map.isEmpty()) {
                throw CborException("Non-empty CborOrderedMap ({+ K => V}) must contain at least one entry")
            }
            return CborOrderedMap(map)
        }

        /**
         * Creates a non-empty [CborOrderedMap] (`{+ K => V}`) from [entries] in iteration order.
         *
         * @param K Map key type.
         * @param V Map value type.
         * @param entries Non-empty ordered sequence of `(key, value)` pairs.
         * @return New non-empty [CborOrderedMap] preserving the order of [entries].
         * @throws CborException If [entries] is empty or contains duplicate keys.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun <K, V> ofNonEmpty(entries: Iterable<Pair<K, V>>): CborOrderedMap<K, V> = of(entries, nonEmpty = true)

        /**
         * Creates a [CborOrderedMap] by copying [map] in its iteration order.
         *
         * @param K Map key type.
         * @param V Map value type.
         * @param map Source map whose iteration order is preserved.
         * @param nonEmpty When `true`, rejects an empty [map] to match CDDL `{+ K => V}`.
         * @return New [CborOrderedMap] containing a defensive copy of [map].
         * @throws CborException If [map] is empty when [nonEmpty] is `true`.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <K, V> ofMap(
            map: Map<K, V>,
            nonEmpty: Boolean = false,
        ): CborOrderedMap<K, V> {
            if (nonEmpty && map.isEmpty()) {
                throw CborException("Non-empty CborOrderedMap ({+ K => V}) must contain at least one entry")
            }
            return CborOrderedMap(LinkedHashMap(map))
        }

        /**
         * Decodes a complete untagged CBOR map from [bytes] under [era] rules with [DuplicateMapKeyPolicy.REJECT] enforced.
         *
         * @param K Decoded key type.
         * @param V Decoded value type.
         * @param bytes Complete CBOR-encoded map payload.
         * @param era Cardano era supplying base decoder settings (duplicate map keys are always rejected).
         * @param nonEmpty When `true`, rejects an empty map to match CDDL `{+ K => V}`.
         * @param keyDecoder Decoder mapping each CBOR key item to [K].
         * @param valueDecoder Decoder mapping each CBOR value item to [V].
         * @return Decoded [CborOrderedMap] preserving wire entry order.
         * @throws CborException If [bytes] is malformed, has trailing bytes, is tagged or not a map, contains duplicate raw or decoded keys, or is empty when [nonEmpty] is `true`.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <K, V> decode(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.DIJKSTRA,
            nonEmpty: Boolean = false,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> {
            val strictNoDupConfig = era.decoderConfig.copy(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT)
            return fromVerifiedDataItem(Cbor.decodeFull(bytes, strictNoDupConfig), nonEmpty, keyDecoder, valueDecoder)
        }

        /**
         * Decodes a complete untagged CBOR map from [buffer] under [era] rules with [DuplicateMapKeyPolicy.REJECT] enforced.
         *
         * Advances `buffer.position()` to `buffer.limit()` on success.
         *
         * @param K Decoded key type.
         * @param V Decoded value type.
         * @param buffer Readable buffer containing a complete CBOR-encoded map payload.
         * @param era Cardano era supplying base decoder settings (duplicate map keys are always rejected).
         * @param nonEmpty When `true`, rejects an empty map to match CDDL `{+ K => V}`.
         * @param keyDecoder Decoder mapping each CBOR key item to [K].
         * @param valueDecoder Decoder mapping each CBOR value item to [V].
         * @return Decoded [CborOrderedMap] preserving wire entry order.
         * @throws CborException If [buffer] is malformed, has trailing bytes, is tagged or not a map, contains duplicate raw or decoded keys, or is empty when [nonEmpty] is `true`.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <K, V> decode(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.DIJKSTRA,
            nonEmpty: Boolean = false,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> {
            buffer.validateCursorBounds()
            val strictNoDupConfig = era.decoderConfig.copy(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT)
            return fromVerifiedDataItem(Cbor.decodeFull(buffer, strictNoDupConfig), nonEmpty, keyDecoder, valueDecoder)
        }

        /**
         * Decodes a complete non-empty untagged CBOR map (`{+ K => V}`) from [bytes] under [era] rules.
         *
         * @param K Decoded key type.
         * @param V Decoded value type.
         * @param bytes Complete CBOR-encoded non-empty map payload.
         * @param era Cardano era supplying base decoder settings (duplicate map keys are always rejected).
         * @param keyDecoder Decoder mapping each CBOR key item to [K].
         * @param valueDecoder Decoder mapping each CBOR value item to [V].
         * @return Decoded non-empty [CborOrderedMap] preserving wire entry order.
         * @throws CborException If [bytes] is malformed, has trailing bytes, is empty, is tagged or not a map, or contains duplicate raw or decoded keys.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <K, V> decodeNonEmpty(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.DIJKSTRA,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> = decode(bytes, era, nonEmpty = true, keyDecoder = keyDecoder, valueDecoder = valueDecoder)

        /**
         * Decodes a complete non-empty untagged CBOR map (`{+ K => V}`) from [buffer] under [era] rules.
         *
         * Advances `buffer.position()` to `buffer.limit()` on success.
         *
         * @param K Decoded key type.
         * @param V Decoded value type.
         * @param buffer Readable buffer containing a complete CBOR-encoded non-empty map payload.
         * @param era Cardano era supplying base decoder settings (duplicate map keys are always rejected).
         * @param keyDecoder Decoder mapping each CBOR key item to [K].
         * @param valueDecoder Decoder mapping each CBOR value item to [V].
         * @return Decoded non-empty [CborOrderedMap] preserving wire entry order.
         * @throws CborException If [buffer] is malformed, has trailing bytes, is empty, is tagged or not a map, or contains duplicate raw or decoded keys.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <K, V> decodeNonEmpty(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.DIJKSTRA,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> = decode(buffer, era, nonEmpty = true, keyDecoder = keyDecoder, valueDecoder = valueDecoder)

        /**
         * Decodes the first untagged CBOR map from [bytes] under [era] rules, ignoring trailing bytes.
         *
         * Always enforces [DuplicateMapKeyPolicy.REJECT] regardless of [era]'s default duplicate policy.
         *
         * @param K Decoded key type.
         * @param V Decoded value type.
         * @param bytes CBOR bytes starting with an untagged map.
         * @param era Cardano era supplying base decoder settings.
         * @param nonEmpty When `true`, rejects an empty map to match CDDL `{+ K => V}`.
         * @param keyDecoder Decoder mapping each CBOR key item to [K].
         * @param valueDecoder Decoder mapping each CBOR value item to [V].
         * @return Decoded [CborOrderedMap] preserving wire entry order.
         * @throws CborException If the leading item is malformed, tagged or not a map, contains duplicate raw or decoded keys, or is empty when [nonEmpty] is `true`.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <K, V> decodeFirst(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.DIJKSTRA,
            nonEmpty: Boolean = false,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> {
            val strictNoDupConfig = era.decoderConfig.copy(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT)
            val result = Cbor.decodeFirst(bytes, strictNoDupConfig)
            return fromVerifiedDataItem(result.item, nonEmpty, keyDecoder, valueDecoder)
        }

        /**
         * Decodes the first untagged CBOR map from [buffer] under [era] rules, advancing `buffer.position()` past the consumed item.
         *
         * Always enforces [DuplicateMapKeyPolicy.REJECT] regardless of [era]'s default duplicate policy.
         *
         * @param K Decoded key type.
         * @param V Decoded value type.
         * @param buffer Readable buffer starting with an untagged CBOR map.
         * @param era Cardano era supplying base decoder settings.
         * @param nonEmpty When `true`, rejects an empty map to match CDDL `{+ K => V}`.
         * @param keyDecoder Decoder mapping each CBOR key item to [K].
         * @param valueDecoder Decoder mapping each CBOR value item to [V].
         * @return Decoded [CborOrderedMap] preserving wire entry order.
         * @throws CborException If the leading item is malformed, tagged or not a map, contains duplicate raw or decoded keys, or is empty when [nonEmpty] is `true`.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <K, V> decodeFirst(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.DIJKSTRA,
            nonEmpty: Boolean = false,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> {
            buffer.validateCursorBounds()
            val strictNoDupConfig = era.decoderConfig.copy(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT)
            return fromVerifiedDataItem(Cbor.decodeFirst(buffer, strictNoDupConfig), nonEmpty, keyDecoder, valueDecoder)
        }

        /**
         * Decodes the first non-empty untagged CBOR map (`{+ K => V}`) from [bytes] under [era] rules, ignoring trailing bytes.
         *
         * @param K Decoded key type.
         * @param V Decoded value type.
         * @param bytes CBOR bytes starting with a non-empty untagged map.
         * @param era Cardano era supplying base decoder settings (duplicate map keys are always rejected).
         * @param keyDecoder Decoder mapping each CBOR key item to [K].
         * @param valueDecoder Decoder mapping each CBOR value item to [V].
         * @return Decoded non-empty [CborOrderedMap] preserving wire entry order.
         * @throws CborException If the leading item is malformed, empty, tagged or not a map, or contains duplicate raw or decoded keys.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <K, V> decodeFirstNonEmpty(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.DIJKSTRA,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> = decodeFirst(bytes, era, nonEmpty = true, keyDecoder = keyDecoder, valueDecoder = valueDecoder)

        /**
         * Decodes the first non-empty untagged CBOR map (`{+ K => V}`) from [buffer] under [era] rules, advancing `buffer.position()` past the consumed item.
         *
         * @param K Decoded key type.
         * @param V Decoded value type.
         * @param buffer Readable buffer starting with a non-empty untagged CBOR map.
         * @param era Cardano era supplying base decoder settings (duplicate map keys are always rejected).
         * @param keyDecoder Decoder mapping each CBOR key item to [K].
         * @param valueDecoder Decoder mapping each CBOR value item to [V].
         * @return Decoded non-empty [CborOrderedMap] preserving wire entry order.
         * @throws CborException If the leading item is malformed, empty, tagged or not a map, or contains duplicate raw or decoded keys.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <K, V> decodeFirstNonEmpty(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.DIJKSTRA,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> = decodeFirst(buffer, era, nonEmpty = true, keyDecoder = keyDecoder, valueDecoder = valueDecoder)

        /**
         * Converts an untagged [CborMap] data item into a [CborOrderedMap] while preserving wire entry order.
         *
         * If [item] retains an attached raw CBOR wire slice (via [Cbor.rawSliceOrNull]), that wire slice is
         * re-validated with [DuplicateMapKeyPolicy.REJECT] so duplicate wire keys overwritten during an earlier
         * lenient decode are still rejected. Duplicate raw CBOR keys in [CborMap.entryPairs] and duplicate
         * decoded keys produced by [keyDecoder] are also rejected.
         *
         * @param K Decoded key type.
         * @param V Decoded value type.
         * @param item Untagged [CborMap] to convert.
         * @param nonEmpty When `true`, rejects an empty map to match CDDL `{+ K => V}`.
         * @param keyDecoder Decoder mapping each CBOR key item to [K].
         * @param valueDecoder Decoder mapping each CBOR value item to [V].
         * @return Converted [CborOrderedMap] preserving entry order.
         * @throws CborException If [item] is tagged or not a [CborMap], contains duplicate wire, raw, or decoded keys, or is empty when [nonEmpty] is `true`.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <K, V> fromDataItem(
            item: CborDataItem,
            nonEmpty: Boolean = false,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> {
            if (item.tag != null) {
                throw CborException("Expected untagged CBOR map for CborOrderedMap, got tag=${item.tag}")
            }
            val rawMap =
                item as? CborMap
                    ?: throw CborException("CborOrderedMap requires a CBOR map payload, got ${item.majorType}")
            Cbor.rawSliceOrNull(rawMap)?.let { rawSlice ->
                Cbor.decodeFull(rawSlice, STRICT_WIRE_MAP_DECODER_CONFIG)
            }
            return fromVerifiedDataItem(rawMap, nonEmpty, keyDecoder, valueDecoder)
        }

        /**
         * Converts a non-empty untagged [CborMap] data item (`{+ K => V}`) into a [CborOrderedMap].
         *
         * Re-validates any attached raw CBOR wire slice (via [Cbor.rawSliceOrNull]) with
         * [DuplicateMapKeyPolicy.REJECT] and rejects empty maps as well as duplicate wire, raw, or decoded keys.
         *
         * @param K Decoded key type.
         * @param V Decoded value type.
         * @param item Non-empty untagged [CborMap] to convert.
         * @param keyDecoder Decoder mapping each CBOR key item to [K].
         * @param valueDecoder Decoder mapping each CBOR value item to [V].
         * @return Converted non-empty [CborOrderedMap] preserving entry order.
         * @throws CborException If [item] is tagged, not a [CborMap], empty, or contains duplicate wire, raw, or decoded keys.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun <K, V> fromDataItemNonEmpty(
            item: CborDataItem,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> = fromDataItem(item, nonEmpty = true, keyDecoder = keyDecoder, valueDecoder = valueDecoder)

        @JvmSynthetic
        internal fun <K, V> ofOwnedUniqueMap(owned: LinkedHashMap<K, V>): CborOrderedMap<K, V> =
            CborOrderedMap(owned)

        @JvmSynthetic
        internal fun <K, V> fromVerifiedDataItem(
            item: CborDataItem,
            nonEmpty: Boolean,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> {
            if (item.tag != null) {
                throw CborException("Expected untagged CBOR map for CborOrderedMap, got tag=${item.tag}")
            }
            val rawMap =
                item as? CborMap
                    ?: throw CborException("CborOrderedMap requires a CBOR map payload, got ${item.majorType}")
            val pairs = rawMap.entryPairs
            if (nonEmpty && pairs.isEmpty()) {
                throw CborException("Cardano nonempty_omap ({+ K => V}) must not be empty")
            }
            val seenRawKeys = HashSet<CborDataItem>(pairs.size * 2)
            val result = LinkedHashMap<K, V>(pairs.size)
            for ((rawKey, rawValue) in pairs) {
                if (!seenRawKeys.add(rawKey)) {
                    throw CborException("Duplicate CBOR map key in CborOrderedMap: $rawKey")
                }
                val decodedKey = keyDecoder.decode(rawKey)
                if (result.containsKey(decodedKey)) {
                    throw CborException("Duplicate decoded key in CborOrderedMap: $decodedKey")
                }
                result[decodedKey] = valueDecoder.decode(rawValue)
            }
            return CborOrderedMap(result)
        }
    }
}
