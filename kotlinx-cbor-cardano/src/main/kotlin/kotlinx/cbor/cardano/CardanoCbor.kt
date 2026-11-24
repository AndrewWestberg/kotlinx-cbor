package kotlinx.cbor.cardano

import kotlinx.cbor.Cbor
import kotlinx.cbor.CborDecodeResult
import kotlinx.cbor.CborException
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.model.CborArray
import kotlinx.cbor.model.CborDataItem
import kotlinx.cbor.model.CborRational
import java.util.function.Function

/**
 * Era-configured Cardano CBOR codec combining [Cbor] with [CardanoEra] rules and domain helpers
 * for [PlutusData], [KeepRaw], [CborSet], [CborOrderedMap], [CborRational], [UnitInterval],
 * [NonNegativeInterval], and [PositiveInterval].
 */
class CardanoCbor
    @JvmOverloads
    constructor(
        val era: CardanoEra = CardanoEra.CONWAY,
    ) {
        private val cbor = Cbor(era.decoderConfig, era.encoderConfig)

        fun decodeFull(bytes: ByteArray): CborDataItem = cbor.decodeFull(bytes)

        fun decodeFull(buffer: LongByteBuffer): CborDataItem = cbor.decodeFull(buffer)

        fun decodeFirst(bytes: ByteArray): CborDecodeResult = cbor.decodeFirst(bytes)

        fun decodeFirst(buffer: LongByteBuffer): CborDataItem = cbor.decodeFirst(buffer)

        fun decodeSequence(bytes: ByteArray): List<CborDataItem> = cbor.decodeSequence(bytes)

        @JvmOverloads
        fun encode(
            item: CborDataItem,
            buffer: LongByteBuffer? = null,
        ): LongByteBuffer = cbor.encode(item, buffer)

        fun encodeToByteArray(item: CborDataItem): ByteArray = cbor.encodeToByteArray(item)

        fun decodePlutusData(bytes: ByteArray): PlutusData = PlutusData.decode(bytes, era)

        fun <T> decodeKeepRaw(
            bytes: ByteArray,
            decoder: Function<CborDataItem, T>,
        ): KeepRaw<T> = KeepRaw.decodeFull(bytes, era, decoder)

        @JvmOverloads
        fun <T> decodeSet(
            bytes: ByteArray,
            nonEmpty: Boolean = false,
            elementDecoder: Function<CborDataItem, T>,
        ): CborSet<T> = CborSet.decode(bytes, era, nonEmpty, elementDecoder)

        fun <T> decodeNonEmptySet(
            bytes: ByteArray,
            elementDecoder: Function<CborDataItem, T>,
        ): CborSet<T> = CborSet.decodeNonEmpty(bytes, era, elementDecoder)

        @JvmOverloads
        fun <K, V> decodeOrderedMap(
            bytes: ByteArray,
            nonEmpty: Boolean = false,
            keyDecoder: Function<CborDataItem, K>,
            valueDecoder: Function<CborDataItem, V>,
        ): CborOrderedMap<K, V> = CborOrderedMap.decode(bytes, era, nonEmpty, keyDecoder, valueDecoder)

        fun <K, V> decodeNonEmptyOrderedMap(
            bytes: ByteArray,
            keyDecoder: Function<CborDataItem, K>,
            valueDecoder: Function<CborDataItem, V>,
        ): CborOrderedMap<K, V> = CborOrderedMap.decodeNonEmpty(bytes, era, keyDecoder, valueDecoder)

        fun decodeRational(bytes: ByteArray): CborRational {
            val item = cbor.decodeFull(bytes)
            val rational = CborRational.fromDataItem(item)
            if ((item as CborArray).chunked) {
                throw CborException("CborRational Tag 30 requires a definite 2-element array, got size=${item.size} chunked=true")
            }
            return rational
        }

        fun decodeUnitInterval(bytes: ByteArray): UnitInterval = UnitInterval.decode(bytes, era)

        fun decodeNonNegativeInterval(bytes: ByteArray): NonNegativeInterval = NonNegativeInterval.decode(bytes, era)

        fun decodePositiveInterval(bytes: ByteArray): PositiveInterval = PositiveInterval.decode(bytes, era)

        companion object {
            @JvmField
            val BYRON = CardanoCbor(CardanoEra.BYRON)

            @JvmField
            val SHELLEY = CardanoCbor(CardanoEra.SHELLEY)

            @JvmField
            val ALLEGRA = CardanoCbor(CardanoEra.ALLEGRA)

            @JvmField
            val MARY = CardanoCbor(CardanoEra.MARY)

            @JvmField
            val ALONZO = CardanoCbor(CardanoEra.ALONZO)

            @JvmField
            val BABBAGE = CardanoCbor(CardanoEra.BABBAGE)

            @JvmField
            val CONWAY = CardanoCbor(CardanoEra.CONWAY)

            @JvmField
            val DIJKSTRA = CardanoCbor(CardanoEra.DIJKSTRA)
        }
    }
