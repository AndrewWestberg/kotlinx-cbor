package kotlinx.cbor.cardano

import kotlinx.cbor.Cbor
import kotlinx.cbor.CborCodec
import kotlinx.cbor.CborDecodeResult
import kotlinx.cbor.CborException
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.model.CborArray
import kotlinx.cbor.model.CborDataItem
import kotlinx.cbor.model.CborRational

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
        private val cbor: CborCodec = Cbor(era.decoderConfig, era.encoderConfig)

        @Throws(CborException::class)
        fun decodeFull(bytes: ByteArray): CborDataItem = cbor.decodeFull(bytes)

        @Throws(CborException::class)
        fun decodeFull(buffer: LongByteBuffer): CborDataItem = cbor.decodeFull(buffer)

        @Throws(CborException::class)
        fun decodeFirst(bytes: ByteArray): CborDecodeResult = cbor.decodeFirst(bytes)

        @Throws(CborException::class)
        fun decodeFirst(buffer: LongByteBuffer): CborDataItem = cbor.decodeFirst(buffer)

        @Throws(CborException::class)
        fun decodeSequence(bytes: ByteArray): List<CborDataItem> = cbor.decodeSequence(bytes)

        @JvmOverloads
        @Throws(CborException::class)
        fun encode(
            item: CborDataItem,
            buffer: LongByteBuffer? = null,
        ): LongByteBuffer = cbor.encode(item, buffer)

        @Throws(CborException::class)
        fun encodeToByteArray(item: CborDataItem): ByteArray = cbor.encodeToByteArray(item)

        @Throws(CborException::class)
        fun decodePlutusData(bytes: ByteArray): PlutusData = PlutusData.decode(bytes, era)

        @Throws(CborException::class)
        fun <T> decodeKeepRaw(
            bytes: ByteArray,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> = KeepRaw.decodeFull(bytes, era, decoder)

        @JvmOverloads
        @Throws(CborException::class)
        fun <T> decodeSet(
            bytes: ByteArray,
            nonEmpty: Boolean = false,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = CborSet.decode(bytes, era, nonEmpty, elementDecoder)

        @Throws(CborException::class)
        fun <T> decodeNonEmptySet(
            bytes: ByteArray,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = CborSet.decodeNonEmpty(bytes, era, elementDecoder)

        @JvmOverloads
        @Throws(CborException::class)
        fun <K, V> decodeOrderedMap(
            bytes: ByteArray,
            nonEmpty: Boolean = false,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> = CborOrderedMap.decode(bytes, era, nonEmpty, keyDecoder, valueDecoder)

        @Throws(CborException::class)
        fun <K, V> decodeNonEmptyOrderedMap(
            bytes: ByteArray,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> = CborOrderedMap.decodeNonEmpty(bytes, era, keyDecoder, valueDecoder)

        @Throws(CborException::class)
        fun decodeRational(bytes: ByteArray): CborRational {
            val item = cbor.decodeFull(bytes)
            val rational = CborRational.fromDataItem(item)
            if ((item as CborArray).chunked) {
                throw CborException("CborRational Tag 30 requires a definite 2-element array, got size=${item.size} chunked=true")
            }
            return rational
        }

        @Throws(CborException::class)
        fun decodeUnitInterval(bytes: ByteArray): UnitInterval = UnitInterval.decode(bytes, era)

        @Throws(CborException::class)
        fun decodeNonNegativeInterval(bytes: ByteArray): NonNegativeInterval = NonNegativeInterval.decode(bytes, era)

        @Throws(CborException::class)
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
