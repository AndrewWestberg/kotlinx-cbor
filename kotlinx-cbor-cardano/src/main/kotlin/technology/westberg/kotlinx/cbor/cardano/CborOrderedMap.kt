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
 * `dijkstra.cddl` (e.g., `eb_references = nonempty_omap<hash32, uint .size 4>`).
 *
 * Unlike standard canonical ledger maps (`CborEncoderConfig.LENGTH_FIRST_CANONICAL`), entry order
 * in `nonempty_omap` is semantically significant and strictly preserved across both decoding,
 * encoding, and equality while still forbidding duplicate keys and canonicalizing nested regular maps.
 */
public class CborOrderedMap<K, V> private constructor(
    private val backing: LinkedHashMap<K, V>,
) : AbstractMap<K, V>() {
    override val entries: MutableSet<MutableMap.MutableEntry<K, V>>
        get() = Collections.unmodifiableMap(backing).entries

    override val size: Int
        get() = backing.size

    override fun containsKey(key: K): Boolean = backing.containsKey(key)

    override fun get(key: K): V? = backing[key]

    /** Returns entries as an immutable list in their exact preserved wire/insertion order. */
    public fun toEntryList(): List<Pair<K, V>> = backing.entries.map { it.key to it.value }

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
     * Appends this map encoded under [CardanoEra.DIJKSTRA] rules into [buffer] without flipping its cursor
     * (or allocates and returns a new readable [LongByteBuffer] if [buffer] is `null`).
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun encode(
        buffer: LongByteBuffer? = null,
        keyEncoder: CborItemEncoder<K>,
        valueEncoder: CborItemEncoder<V>,
    ): LongByteBuffer = encode(buffer, CardanoEra.DIJKSTRA, keyEncoder, valueEncoder)

    /**
     * Appends this map encoded under [era] rules into [buffer] without flipping its cursor
     * (or allocates and returns a new readable [LongByteBuffer] if [buffer] is `null`).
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
        buffer.put(LongByteBuffer.wrap(encoded))
        return buffer
    }

    /**
     * Encodes this map to CBOR bytes under [CardanoEra.DIJKSTRA] rules while strictly preserving
     * outer entry order and canonically sorting any nested regular [CborMap] values.
     */
    @Throws(CborException::class)
    public fun encodeToByteArray(
        keyEncoder: CborItemEncoder<K>,
        valueEncoder: CborItemEncoder<V>,
    ): ByteArray = encodeToByteArray(CardanoEra.DIJKSTRA, keyEncoder, valueEncoder)

    /**
     * Encodes this map to CBOR bytes under [era] rules while strictly preserving outer entry order
     * and applying [era]'s [technology.westberg.kotlinx.cbor.CborEncoderConfig] to child keys and values.
     */
    @Throws(CborException::class)
    public fun encodeToByteArray(
        era: CardanoEra,
        keyEncoder: CborItemEncoder<K>,
        valueEncoder: CborItemEncoder<V>,
    ): ByteArray = Cbor.encodeToByteArray(toDataItem(keyEncoder, valueEncoder), era.encoderConfig)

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

    override fun hashCode(): Int {
        var result = 1
        for ((k, v) in backing) {
            val entryHash = 31 * (k?.hashCode() ?: 0) + (v?.hashCode() ?: 0)
            result = 31 * result + entryHash
        }
        return result
    }

    override fun toString(): String = "CborOrderedMap(entries=$backing)"

    public companion object {
        private val STRICT_WIRE_MAP_DECODER_CONFIG =
            CborDecoderConfig(
                duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT,
                allowIndefiniteLength = true,
                validateBignumTags = false,
                streamConstraints = CborStreamConstraints.UNBOUNDED,
            )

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

        @JvmStatic
        @Throws(CborException::class)
        public fun <K, V> ofNonEmpty(entries: Iterable<Pair<K, V>>): CborOrderedMap<K, V> = of(entries, nonEmpty = true)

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
            val strictNoDupConfig = era.decoderConfig.copy(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT)
            return fromVerifiedDataItem(Cbor.decodeFull(buffer, strictNoDupConfig), nonEmpty, keyDecoder, valueDecoder)
        }

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <K, V> decodeNonEmpty(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.DIJKSTRA,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> = decode(bytes, era, nonEmpty = true, keyDecoder = keyDecoder, valueDecoder = valueDecoder)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <K, V> decodeNonEmpty(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.DIJKSTRA,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> = decode(buffer, era, nonEmpty = true, keyDecoder = keyDecoder, valueDecoder = valueDecoder)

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
            val strictNoDupConfig = era.decoderConfig.copy(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT)
            return fromVerifiedDataItem(Cbor.decodeFirst(buffer, strictNoDupConfig), nonEmpty, keyDecoder, valueDecoder)
        }

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <K, V> decodeFirstNonEmpty(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.DIJKSTRA,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> = decodeFirst(bytes, era, nonEmpty = true, keyDecoder = keyDecoder, valueDecoder = valueDecoder)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <K, V> decodeFirstNonEmpty(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.DIJKSTRA,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> = decodeFirst(buffer, era, nonEmpty = true, keyDecoder = keyDecoder, valueDecoder = valueDecoder)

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
