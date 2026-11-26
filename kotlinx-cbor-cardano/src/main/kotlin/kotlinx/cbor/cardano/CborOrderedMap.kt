package kotlinx.cbor.cardano

import kotlinx.cbor.CanonicalMode
import kotlinx.cbor.Cbor
import kotlinx.cbor.CborDecoderConfig
import kotlinx.cbor.CborEncoderConfig
import kotlinx.cbor.CborException
import kotlinx.cbor.DuplicateMapKeyPolicy
import kotlinx.cbor.model.CborDataItem
import kotlinx.cbor.model.CborMap
import java.util.AbstractMap
import java.util.Collections

/**
 * Order-preserving Cardano CDDL map matching `nonempty_omap<K, V> = {+ K => V}` introduced in
 * `dijkstra.cddl` (e.g., `eb_references = nonempty_omap<hash32, uint .size 4>`).
 *
 * Unlike standard canonical ledger maps ([CborEncoderConfig.LENGTH_FIRST_CANONICAL]), entry order
 * in `nonempty_omap` is semantically significant and strictly preserved across both decoding and
 * encoding while still forbidding duplicate keys.
 */
class CborOrderedMap<K, V> private constructor(
    private val backing: LinkedHashMap<K, V>,
) : AbstractMap<K, V>() {
    override val entries: MutableSet<MutableMap.MutableEntry<K, V>>
        get() = Collections.unmodifiableMap(backing).entries

    override val size: Int
        get() = backing.size

    override fun containsKey(key: K): Boolean = backing.containsKey(key)

    override fun get(key: K): V? = backing[key]

    /** Returns entries as an immutable list in their exact preserved wire/insertion order. */
    fun toEntryList(): List<Pair<K, V>> = backing.entries.map { it.key to it.value }

    @Throws(CborException::class)
    fun toDataItem(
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
        return CborMap(raw)
    }

    /**
     * Encodes this map to CBOR bytes using definite-length headers while strictly preserving
     * entry order (never sorting keys).
     */
    @Throws(CborException::class)
    fun encodeToByteArray(
        keyEncoder: CborItemEncoder<K>,
        valueEncoder: CborItemEncoder<V>,
    ): ByteArray = Cbor.encodeToByteArray(toDataItem(keyEncoder, valueEncoder), ORDER_PRESERVING_ENCODER_CONFIG)

    override fun toString(): String = "CborOrderedMap(entries=$backing)"

    companion object {
        private val ORDER_PRESERVING_ENCODER_CONFIG =
            CborEncoderConfig(
                canonicalMode = CanonicalMode.NONE,
                narrowFloats = false,
                definiteLengthsOnly = true,
                normalizeBignums = true,
            )

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        fun <K, V> of(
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
        fun <K, V> ofNonEmpty(entries: Iterable<Pair<K, V>>): CborOrderedMap<K, V> = of(entries, nonEmpty = true)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        fun <K, V> ofMap(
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
        fun <K, V> decode(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.DIJKSTRA,
            nonEmpty: Boolean = false,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> {
            val strictNoDupConfig: CborDecoderConfig =
                era.decoderConfig.copy(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT)
            return fromDataItem(Cbor.decodeFull(bytes, strictNoDupConfig), nonEmpty, keyDecoder, valueDecoder)
        }

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        fun <K, V> decodeNonEmpty(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.DIJKSTRA,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> = decode(bytes, era, nonEmpty = true, keyDecoder = keyDecoder, valueDecoder = valueDecoder)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        fun <K, V> fromDataItem(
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
            if (nonEmpty && rawMap.isEmpty()) {
                throw CborException("Cardano nonempty_omap ({+ K => V}) must not be empty")
            }
            val result = LinkedHashMap<K, V>(rawMap.size)
            for ((rawKey, rawValue) in rawMap) {
                val decodedKey = keyDecoder.decode(rawKey)
                if (result.containsKey(decodedKey)) {
                    throw CborException("Duplicate decoded key in CborOrderedMap: $decodedKey")
                }
                result[decodedKey] = valueDecoder.decode(rawValue)
            }
            return CborOrderedMap(result)
        }

        @JvmStatic
        @Throws(CborException::class)
        fun <K, V> fromDataItemNonEmpty(
            item: CborDataItem,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> = fromDataItem(item, nonEmpty = true, keyDecoder = keyDecoder, valueDecoder = valueDecoder)
    }
}
