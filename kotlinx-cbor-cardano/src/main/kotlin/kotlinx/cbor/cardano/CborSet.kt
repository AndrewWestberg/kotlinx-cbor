package kotlinx.cbor.cardano

import kotlinx.cbor.Cbor
import kotlinx.cbor.CborException
import kotlinx.cbor.model.CborArray
import kotlinx.cbor.model.CborDataItem
import kotlinx.cbor.model.CborTag
import java.util.AbstractSet

/**
 * Cardano CDDL `set<T> = #6.258([* T]) / [* T]`, `nonempty_set<T> = #6.258([+ T]) / [+ T]`,
 * and `nonempty_oset<T> = #6.258([+ T]) / [+ T]` (CIP-0099 / Conway & Dijkstra ledgers).
 *
 * - Under [CardanoEra.CONWAY] and [CardanoEra.DIJKSTRA]: accepts both CBOR Tag `258` (`#6.258`)
 *   and untagged arrays per `conway.cddl`, `dijkstra.cddl`, and `cardano-ledger-binary` (`decodeSetNamed`),
 *   emits Tag `258` on encode by default, strictly rejects duplicate elements, and rejects empty
 *   sets when `nonEmpty = true` (or via [decodeNonEmpty]).
 * - Under [CardanoEra.SHELLEY] through [CardanoEra.BABBAGE] (protocol versions `2..8`): forbids CBOR
 *   Tag `258` on decode, accepts untagged arrays (deduplicating repeated elements in insertion order),
 *   and omits Tag `258` on encode by default.
 * - Under [CardanoEra.BYRON]: accepts both untagged and Tag `258` arrays, deduplicating repeated elements
 *   in insertion order and omitting Tag `258` on encode by default.
 */
class CborSet<T> private constructor(
    private val backing: LinkedHashSet<T>,
    val hasTag258: Boolean,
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

    fun toList(): List<T> = ArrayList(backing)

    @JvmOverloads
    @Throws(CborException::class)
    fun toDataItem(
        includeTag258: Boolean = true,
        elementEncoder: CborItemEncoder<T>,
    ): CborArray {
        val items = backing.mapTo(ArrayList(backing.size)) { elementEncoder.encode(it) }
        return CborArray(items, tag = if (includeTag258) CborTag(SET_TAG) else null)
    }

    @JvmOverloads
    @Throws(CborException::class)
    fun encodeToByteArray(
        era: CardanoEra = CardanoEra.CONWAY,
        includeTag258: Boolean = era.encodeSetTag258,
        elementEncoder: CborItemEncoder<T>,
    ): ByteArray = Cbor.encodeToByteArray(toDataItem(includeTag258, elementEncoder), era.encoderConfig)

    override fun toString(): String = "CborSet(elements=$backing, hasTag258=$hasTag258)"

    companion object {
        const val SET_TAG: Long = 258L
        private val SET_TAG_ULONG: ULong = 258uL

        @JvmSynthetic
        internal fun <T> create(
            backing: LinkedHashSet<T>,
            hasTag258: Boolean,
        ): CborSet<T> = CborSet(backing, hasTag258 = hasTag258)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        fun <T> of(
            elements: Iterable<T>,
            nonEmpty: Boolean = false,
            rejectDuplicates: Boolean = true,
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
            return CborSet(set, hasTag258 = true)
        }

        @JvmStatic
        @SafeVarargs
        @Throws(CborException::class)
        fun <T> ofElements(vararg elements: T): CborSet<T> = of(elements.asList(), nonEmpty = false, rejectDuplicates = true)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        fun <T> decode(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
            nonEmpty: Boolean = false,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = fromDataItem(Cbor.decodeFull(bytes, era.decoderConfig), era, nonEmpty, elementDecoder)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        fun <T> decodeNonEmpty(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = decode(bytes, era, nonEmpty = true, elementDecoder = elementDecoder)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        fun <T> fromDataItem(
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
            val result = LinkedHashSet<T>(array.size)
            for (rawElement in array) {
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
        fun <T> fromDataItemNonEmpty(
            item: CborDataItem,
            era: CardanoEra = CardanoEra.CONWAY,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = fromDataItem(item, era, nonEmpty = true, elementDecoder = elementDecoder)
    }
}
