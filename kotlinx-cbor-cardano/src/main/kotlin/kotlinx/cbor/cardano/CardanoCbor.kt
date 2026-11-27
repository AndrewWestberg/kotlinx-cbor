package kotlinx.cbor.cardano

import kotlinx.cbor.Cbor
import kotlinx.cbor.CborCodec
import kotlinx.cbor.CborDecodeResult
import kotlinx.cbor.CborDecoderConfig
import kotlinx.cbor.CborEncoderConfig
import kotlinx.cbor.CborException
import kotlinx.cbor.DuplicateMapKeyPolicy
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.model.CborArray
import kotlinx.cbor.model.CborBignum
import kotlinx.cbor.model.CborDataItem
import kotlinx.cbor.model.CborRational

/**
 * Era-configured Cardano CBOR codec combining [Cbor] with [CardanoEra] rules, custom
 * [CborDecoderConfig] / [CborEncoderConfig] overrides, [maxMessageBytes] enforcement, and domain helpers
 * for [PlutusData], [KeepRaw], [CborSet], [CborOrderedMap], [CborRational], [UnitInterval],
 * [NonNegativeInterval], and [PositiveInterval].
 */
class CardanoCbor
    @JvmOverloads
    constructor(
        val era: CardanoEra = CardanoEra.CONWAY,
        val decoderConfig: CborDecoderConfig = era.decoderConfig,
        val encoderConfig: CborEncoderConfig = era.encoderConfig,
        val maxMessageBytes: Long = decoderConfig.streamConstraints.maxDocumentBytes,
    ) {
        private val effectiveDecoderConfig: CborDecoderConfig =
            KeepRaw.constrainMaxMessageBytes(decoderConfig, maxMessageBytes)
        private val cbor: CborCodec = Cbor(effectiveDecoderConfig, encoderConfig)

        private fun checkPayloadSize(bytes: ByteArray) {
            if (bytes.size.toLong() > maxMessageBytes) {
                throw CborException("CBOR payload length (${bytes.size} bytes) exceeds maxMessageBytes ($maxMessageBytes)")
            }
        }

        @Throws(CborException::class)
        fun decodeFull(bytes: ByteArray): CborDataItem {
            checkPayloadSize(bytes)
            return cbor.decodeFull(bytes)
        }

        @Throws(CborException::class)
        fun decodeFull(buffer: LongByteBuffer): CborDataItem {
            val remaining = buffer.remaining()
            if (remaining > maxMessageBytes) {
                throw CborException("CBOR payload length ($remaining bytes) exceeds maxMessageBytes ($maxMessageBytes)")
            }
            return cbor.decodeFull(buffer)
        }

        @Throws(CborException::class)
        fun decodeFirst(bytes: ByteArray): CborDecodeResult {
            val result = cbor.decodeFirst(bytes)
            if (result.bytesConsumed > maxMessageBytes) {
                throw CborException("CBOR item length (${result.bytesConsumed} bytes) exceeds maxMessageBytes ($maxMessageBytes)")
            }
            return result
        }

        @Throws(CborException::class)
        fun decodeFirst(buffer: LongByteBuffer): CborDataItem {
            val startPos = buffer.position()
            val item = cbor.decodeFirst(buffer)
            val consumed = buffer.position() - startPos
            if (consumed > maxMessageBytes) {
                throw CborException("CBOR item length ($consumed bytes) exceeds maxMessageBytes ($maxMessageBytes)")
            }
            return item
        }

        @Throws(CborException::class)
        fun decodeSequence(bytes: ByteArray): List<CborDataItem> {
            checkPayloadSize(bytes)
            return cbor.decodeSequence(bytes)
        }

        @JvmOverloads
        @Throws(CborException::class)
        fun encode(
            item: CborDataItem,
            buffer: LongByteBuffer? = null,
        ): LongByteBuffer = cbor.encode(item, buffer)

        @Throws(CborException::class)
        fun encodeToByteArray(item: CborDataItem): ByteArray = cbor.encodeToByteArray(item)

        @Throws(CborException::class)
        fun decodePlutusData(bytes: ByteArray): PlutusData =
            PlutusData.decode(bytes, effectiveDecoderConfig, era, maxMessageBytes)

        @Throws(CborException::class)
        fun <T> decodeKeepRaw(
            bytes: ByteArray,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> = KeepRaw.decodeFull(bytes, effectiveDecoderConfig, maxMessageBytes, decoder)

        @JvmOverloads
        @Throws(CborException::class)
        fun <T> decodeSet(
            bytes: ByteArray,
            nonEmpty: Boolean = false,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = CborSet.fromDataItem(decodeFull(bytes), era, nonEmpty, elementDecoder)

        @Throws(CborException::class)
        fun <T> decodeNonEmptySet(
            bytes: ByteArray,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = decodeSet(bytes, nonEmpty = true, elementDecoder = elementDecoder)

        @JvmOverloads
        @Throws(CborException::class)
        fun <K, V> decodeOrderedMap(
            bytes: ByteArray,
            nonEmpty: Boolean = false,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> {
            checkPayloadSize(bytes)
            val strictNoDupConfig = effectiveDecoderConfig.copy(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT)
            return CborOrderedMap.fromDataItem(Cbor.decodeFull(bytes, strictNoDupConfig), nonEmpty, keyDecoder, valueDecoder)
        }

        @Throws(CborException::class)
        fun <K, V> decodeNonEmptyOrderedMap(
            bytes: ByteArray,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> = decodeOrderedMap(bytes, nonEmpty = true, keyDecoder = keyDecoder, valueDecoder = valueDecoder)

        @Throws(CborException::class)
        fun decodeRational(bytes: ByteArray): CborRational {
            val item = decodeFull(bytes)
            val rational = CborRational.fromDataItem(item)
            val array = item as CborArray
            if (array.chunked) {
                throw CborException("CborRational Tag 30 requires a definite 2-element array, got size=${array.size} chunked=true")
            }
            if (era >= CardanoEra.CONWAY || effectiveDecoderConfig.validateBignumTags) {
                CborBignum.decode(array[0], requireMinimal = true)
                CborBignum.decode(array[1], requireMinimal = true)
            }
            return rational
        }

        @Throws(CborException::class)
        fun decodeUnitInterval(bytes: ByteArray): UnitInterval =
            UnitInterval.fromDataItem(decodeFull(bytes), era)

        @Throws(CborException::class)
        fun decodeNonNegativeInterval(bytes: ByteArray): NonNegativeInterval =
            NonNegativeInterval.fromDataItem(decodeFull(bytes))

        @Throws(CborException::class)
        fun decodePositiveInterval(bytes: ByteArray): PositiveInterval =
            PositiveInterval.fromDataItem(decodeFull(bytes))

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
