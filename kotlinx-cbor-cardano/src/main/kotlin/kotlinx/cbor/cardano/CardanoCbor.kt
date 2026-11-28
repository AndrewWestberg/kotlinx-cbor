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
 * [CborDecoderConfig] / [CborEncoderConfig] overrides, [maxMessageBytes] enforcement, and symmetric
 * [ByteArray] and [LongByteBuffer] domain helpers for [PlutusData], [KeepRaw], [CborSet],
 * [CborOrderedMap], [CborRational], [UnitInterval], [NonNegativeInterval], and [PositiveInterval].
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
        private val strictNoDupDecoderConfig: CborDecoderConfig =
            effectiveDecoderConfig.copy(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT)
        private val cbor: CborCodec = Cbor(effectiveDecoderConfig, encoderConfig)

        private fun checkPayloadSize(bytes: ByteArray) {
            if (bytes.size.toLong() > maxMessageBytes) {
                throw CborException("CBOR payload length (${bytes.size} bytes) exceeds maxMessageBytes ($maxMessageBytes)")
            }
        }

        private fun checkPayloadSize(buffer: LongByteBuffer) {
            val remaining = buffer.remaining()
            if (remaining > maxMessageBytes) {
                throw CborException("CBOR payload length ($remaining bytes) exceeds maxMessageBytes ($maxMessageBytes)")
            }
        }

        private fun appendOrWrap(
            buffer: LongByteBuffer?,
            encoded: ByteArray,
        ): LongByteBuffer {
            if (buffer == null) {
                return LongByteBuffer.wrap(encoded)
            }
            buffer.put(LongByteBuffer.wrap(encoded))
            return buffer
        }

        // --- Core CborDataItem decode / encode ---

        @Throws(CborException::class)
        fun decodeFull(bytes: ByteArray): CborDataItem {
            checkPayloadSize(bytes)
            return cbor.decodeFull(bytes)
        }

        @Throws(CborException::class)
        fun decodeFull(buffer: LongByteBuffer): CborDataItem {
            checkPayloadSize(buffer)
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

        @Throws(CborException::class)
        fun decodeSequence(buffer: LongByteBuffer): List<CborDataItem> {
            checkPayloadSize(buffer)
            return cbor.decodeSequence(buffer)
        }

        @JvmOverloads
        @Throws(CborException::class)
        fun encode(
            item: CborDataItem,
            buffer: LongByteBuffer? = null,
        ): LongByteBuffer = appendOrWrap(buffer, encodeToByteArray(item))

        @Throws(CborException::class)
        fun encodeToByteArray(item: CborDataItem): ByteArray = cbor.encodeToByteArray(item)

        // --- PlutusData ---

        @Throws(CborException::class)
        fun decodePlutusData(bytes: ByteArray): PlutusData =
            PlutusData.decode(bytes, effectiveDecoderConfig, era, maxMessageBytes)

        @Throws(CborException::class)
        fun decodePlutusData(buffer: LongByteBuffer): PlutusData =
            PlutusData.decode(buffer, effectiveDecoderConfig, era, maxMessageBytes)

        @Throws(CborException::class)
        fun decodeFirstPlutusData(bytes: ByteArray): PlutusData =
            PlutusData.decodeFirst(bytes, effectiveDecoderConfig, era, maxMessageBytes)

        @Throws(CborException::class)
        fun decodeFirstPlutusData(buffer: LongByteBuffer): PlutusData =
            PlutusData.decodeFirst(buffer, effectiveDecoderConfig, era, maxMessageBytes)

        @JvmOverloads
        @Throws(CborException::class)
        fun encodePlutusData(
            data: PlutusData,
            buffer: LongByteBuffer? = null,
        ): LongByteBuffer = data.encode(buffer)

        @Throws(CborException::class)
        fun encodePlutusData(
            data: PlutusData,
            buffer: LongByteBuffer? = null,
            indefiniteNonEmptyLists: Boolean,
        ): LongByteBuffer = data.encode(buffer, indefiniteNonEmptyLists)

        @Throws(CborException::class)
        fun encodePlutusDataToByteArray(data: PlutusData): ByteArray = data.encodeToByteArray()

        @Throws(CborException::class)
        fun encodePlutusDataToByteArray(
            data: PlutusData,
            indefiniteNonEmptyLists: Boolean,
        ): ByteArray = data.encodeToByteArray(indefiniteNonEmptyLists)

        // --- KeepRaw & Tag 24 ---

        @Throws(CborException::class)
        fun <T> decodeKeepRaw(
            bytes: ByteArray,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> = KeepRaw.decodeFull(bytes, effectiveDecoderConfig, maxMessageBytes, decoder)

        @Throws(CborException::class)
        fun <T> decodeKeepRaw(
            buffer: LongByteBuffer,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> = KeepRaw.decodeFull(buffer, effectiveDecoderConfig, maxMessageBytes, decoder)

        @Throws(CborException::class)
        fun <T> decodeFirstKeepRaw(
            bytes: ByteArray,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> = KeepRaw.decodeFirst(bytes, effectiveDecoderConfig, maxMessageBytes, decoder)

        @Throws(CborException::class)
        fun <T> decodeFirstKeepRaw(
            buffer: LongByteBuffer,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> = KeepRaw.decodeFirst(buffer, effectiveDecoderConfig, maxMessageBytes, decoder)

        @Throws(CborException::class)
        fun <T> decodeTag24(
            bytes: ByteArray,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> = KeepRaw.decodeTag24(bytes, effectiveDecoderConfig, era, maxMessageBytes, decoder)

        @Throws(CborException::class)
        fun <T> decodeTag24(
            buffer: LongByteBuffer,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> = KeepRaw.decodeTag24(buffer, effectiveDecoderConfig, era, maxMessageBytes, decoder)

        @Throws(CborException::class)
        fun <T> decodeFirstTag24(
            bytes: ByteArray,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> = KeepRaw.decodeFirstTag24(bytes, effectiveDecoderConfig, era, maxMessageBytes, decoder)

        @Throws(CborException::class)
        fun <T> decodeFirstTag24(
            buffer: LongByteBuffer,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> = KeepRaw.decodeFirstTag24(buffer, effectiveDecoderConfig, era, maxMessageBytes, decoder)

        @JvmOverloads
        fun encodeKeepRaw(
            item: KeepRaw<*>,
            buffer: LongByteBuffer? = null,
        ): LongByteBuffer = item.encode(buffer)

        fun encodeKeepRawToByteArray(item: KeepRaw<*>): ByteArray = item.encodeToByteArray()

        @JvmOverloads
        @Throws(CborException::class)
        fun encodeTag24(
            item: KeepRaw<*>,
            buffer: LongByteBuffer? = null,
        ): LongByteBuffer = appendOrWrap(buffer, encodeTag24ToByteArray(item))

        @JvmOverloads
        @Throws(CborException::class)
        fun encodeTag24(
            rawCborBytes: ByteArray,
            buffer: LongByteBuffer? = null,
        ): LongByteBuffer = appendOrWrap(buffer, encodeTag24ToByteArray(rawCborBytes))

        @Throws(CborException::class)
        fun encodeTag24ToByteArray(item: KeepRaw<*>): ByteArray = encodeToByteArray(item.toEmbeddedCborTag24())

        @Throws(CborException::class)
        fun encodeTag24ToByteArray(rawCborBytes: ByteArray): ByteArray = encodeToByteArray(KeepRaw.encodeTag24(rawCborBytes))

        // --- CborSet ---

        @JvmOverloads
        @Throws(CborException::class)
        fun <T> decodeSet(
            bytes: ByteArray,
            nonEmpty: Boolean = false,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = CborSet.fromDataItem(decodeFull(bytes), era, nonEmpty, elementDecoder)

        @JvmOverloads
        @Throws(CborException::class)
        fun <T> decodeSet(
            buffer: LongByteBuffer,
            nonEmpty: Boolean = false,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = CborSet.fromDataItem(decodeFull(buffer), era, nonEmpty, elementDecoder)

        @Throws(CborException::class)
        fun <T> decodeNonEmptySet(
            bytes: ByteArray,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = decodeSet(bytes, nonEmpty = true, elementDecoder = elementDecoder)

        @Throws(CborException::class)
        fun <T> decodeNonEmptySet(
            buffer: LongByteBuffer,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = decodeSet(buffer, nonEmpty = true, elementDecoder = elementDecoder)

        @JvmOverloads
        @Throws(CborException::class)
        fun <T> decodeFirstSet(
            bytes: ByteArray,
            nonEmpty: Boolean = false,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = CborSet.fromDataItem(decodeFirst(bytes).item, era, nonEmpty, elementDecoder)

        @JvmOverloads
        @Throws(CborException::class)
        fun <T> decodeFirstSet(
            buffer: LongByteBuffer,
            nonEmpty: Boolean = false,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = CborSet.fromDataItem(decodeFirst(buffer), era, nonEmpty, elementDecoder)

        @Throws(CborException::class)
        fun <T> decodeFirstNonEmptySet(
            bytes: ByteArray,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = decodeFirstSet(bytes, nonEmpty = true, elementDecoder = elementDecoder)

        @Throws(CborException::class)
        fun <T> decodeFirstNonEmptySet(
            buffer: LongByteBuffer,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = decodeFirstSet(buffer, nonEmpty = true, elementDecoder = elementDecoder)

        @JvmOverloads
        @Throws(CborException::class)
        fun <T> encodeSet(
            set: CborSet<T>,
            buffer: LongByteBuffer? = null,
            includeTag258: Boolean = era.encodeSetTag258,
            elementEncoder: CborItemEncoder<T>,
        ): LongByteBuffer = appendOrWrap(buffer, encodeSetToByteArray(set, includeTag258, elementEncoder))

        @JvmOverloads
        @Throws(CborException::class)
        fun <T> encodeSetToByteArray(
            set: CborSet<T>,
            includeTag258: Boolean = era.encodeSetTag258,
            elementEncoder: CborItemEncoder<T>,
        ): ByteArray = encodeToByteArray(set.toDataItem(era, includeTag258, elementEncoder))

        // --- CborOrderedMap ---

        @JvmOverloads
        @Throws(CborException::class)
        fun <K, V> decodeOrderedMap(
            bytes: ByteArray,
            nonEmpty: Boolean = false,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> {
            checkPayloadSize(bytes)
            return CborOrderedMap.fromVerifiedDataItem(
                Cbor.decodeFull(bytes, strictNoDupDecoderConfig),
                nonEmpty,
                keyDecoder,
                valueDecoder,
            )
        }

        @JvmOverloads
        @Throws(CborException::class)
        fun <K, V> decodeOrderedMap(
            buffer: LongByteBuffer,
            nonEmpty: Boolean = false,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> {
            checkPayloadSize(buffer)
            return CborOrderedMap.fromVerifiedDataItem(
                Cbor.decodeFull(buffer, strictNoDupDecoderConfig),
                nonEmpty,
                keyDecoder,
                valueDecoder,
            )
        }

        @Throws(CborException::class)
        fun <K, V> decodeNonEmptyOrderedMap(
            bytes: ByteArray,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> = decodeOrderedMap(bytes, nonEmpty = true, keyDecoder = keyDecoder, valueDecoder = valueDecoder)

        @Throws(CborException::class)
        fun <K, V> decodeNonEmptyOrderedMap(
            buffer: LongByteBuffer,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> = decodeOrderedMap(buffer, nonEmpty = true, keyDecoder = keyDecoder, valueDecoder = valueDecoder)

        @JvmOverloads
        @Throws(CborException::class)
        fun <K, V> decodeFirstOrderedMap(
            bytes: ByteArray,
            nonEmpty: Boolean = false,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> {
            val result = Cbor.decodeFirst(bytes, strictNoDupDecoderConfig)
            if (result.bytesConsumed > maxMessageBytes) {
                throw CborException("CBOR item length (${result.bytesConsumed} bytes) exceeds maxMessageBytes ($maxMessageBytes)")
            }
            return CborOrderedMap.fromVerifiedDataItem(result.item, nonEmpty, keyDecoder, valueDecoder)
        }

        @JvmOverloads
        @Throws(CborException::class)
        fun <K, V> decodeFirstOrderedMap(
            buffer: LongByteBuffer,
            nonEmpty: Boolean = false,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> {
            val startPos = buffer.position()
            val item = Cbor.decodeFirst(buffer, strictNoDupDecoderConfig)
            val consumed = buffer.position() - startPos
            if (consumed > maxMessageBytes) {
                throw CborException("CBOR item length ($consumed bytes) exceeds maxMessageBytes ($maxMessageBytes)")
            }
            return CborOrderedMap.fromVerifiedDataItem(item, nonEmpty, keyDecoder, valueDecoder)
        }

        @Throws(CborException::class)
        fun <K, V> decodeFirstNonEmptyOrderedMap(
            bytes: ByteArray,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> = decodeFirstOrderedMap(bytes, nonEmpty = true, keyDecoder = keyDecoder, valueDecoder = valueDecoder)

        @Throws(CborException::class)
        fun <K, V> decodeFirstNonEmptyOrderedMap(
            buffer: LongByteBuffer,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> = decodeFirstOrderedMap(buffer, nonEmpty = true, keyDecoder = keyDecoder, valueDecoder = valueDecoder)

        @JvmOverloads
        @Throws(CborException::class)
        fun <K, V> encodeOrderedMap(
            map: CborOrderedMap<K, V>,
            buffer: LongByteBuffer? = null,
            keyEncoder: CborItemEncoder<K>,
            valueEncoder: CborItemEncoder<V>,
        ): LongByteBuffer = appendOrWrap(buffer, encodeOrderedMapToByteArray(map, keyEncoder, valueEncoder))

        @Throws(CborException::class)
        fun <K, V> encodeOrderedMapToByteArray(
            map: CborOrderedMap<K, V>,
            keyEncoder: CborItemEncoder<K>,
            valueEncoder: CborItemEncoder<V>,
        ): ByteArray = encodeToByteArray(map.toDataItem(keyEncoder, valueEncoder))

        // --- CborRational & Cardano Intervals ---

        private fun parseDefiniteRational(item: CborDataItem): CborRational {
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
        fun decodeRational(bytes: ByteArray): CborRational = parseDefiniteRational(decodeFull(bytes))

        @Throws(CborException::class)
        fun decodeRational(buffer: LongByteBuffer): CborRational = parseDefiniteRational(decodeFull(buffer))

        @Throws(CborException::class)
        fun decodeFirstRational(bytes: ByteArray): CborRational = parseDefiniteRational(decodeFirst(bytes).item)

        @Throws(CborException::class)
        fun decodeFirstRational(buffer: LongByteBuffer): CborRational = parseDefiniteRational(decodeFirst(buffer))

        @JvmOverloads
        @Throws(CborException::class)
        fun encodeRational(
            rational: CborRational,
            buffer: LongByteBuffer? = null,
        ): LongByteBuffer = appendOrWrap(buffer, encodeRationalToByteArray(rational))

        @Throws(CborException::class)
        fun encodeRationalToByteArray(rational: CborRational): ByteArray = encodeToByteArray(rational.toDataItem())

        @Throws(CborException::class)
        fun decodeUnitInterval(bytes: ByteArray): UnitInterval =
            UnitInterval.fromDataItem(decodeFull(bytes), era)

        @Throws(CborException::class)
        fun decodeUnitInterval(buffer: LongByteBuffer): UnitInterval =
            UnitInterval.fromDataItem(decodeFull(buffer), era)

        @Throws(CborException::class)
        fun decodeFirstUnitInterval(bytes: ByteArray): UnitInterval =
            UnitInterval.fromDataItem(decodeFirst(bytes).item, era)

        @Throws(CborException::class)
        fun decodeFirstUnitInterval(buffer: LongByteBuffer): UnitInterval =
            UnitInterval.fromDataItem(decodeFirst(buffer), era)

        @JvmOverloads
        @Throws(CborException::class)
        fun encodeUnitInterval(
            interval: UnitInterval,
            buffer: LongByteBuffer? = null,
        ): LongByteBuffer = appendOrWrap(buffer, encodeUnitIntervalToByteArray(interval))

        @Throws(CborException::class)
        fun encodeUnitIntervalToByteArray(interval: UnitInterval): ByteArray =
            encodeToByteArray(interval.toDataItem())

        @Throws(CborException::class)
        fun decodeNonNegativeInterval(bytes: ByteArray): NonNegativeInterval =
            NonNegativeInterval.fromDataItem(decodeFull(bytes), era)

        @Throws(CborException::class)
        fun decodeNonNegativeInterval(buffer: LongByteBuffer): NonNegativeInterval =
            NonNegativeInterval.fromDataItem(decodeFull(buffer), era)

        @Throws(CborException::class)
        fun decodeFirstNonNegativeInterval(bytes: ByteArray): NonNegativeInterval =
            NonNegativeInterval.fromDataItem(decodeFirst(bytes).item, era)

        @Throws(CborException::class)
        fun decodeFirstNonNegativeInterval(buffer: LongByteBuffer): NonNegativeInterval =
            NonNegativeInterval.fromDataItem(decodeFirst(buffer), era)

        @JvmOverloads
        @Throws(CborException::class)
        fun encodeNonNegativeInterval(
            interval: NonNegativeInterval,
            buffer: LongByteBuffer? = null,
        ): LongByteBuffer = appendOrWrap(buffer, encodeNonNegativeIntervalToByteArray(interval))

        @Throws(CborException::class)
        fun encodeNonNegativeIntervalToByteArray(interval: NonNegativeInterval): ByteArray =
            encodeToByteArray(interval.toDataItem())

        @Throws(CborException::class)
        fun decodePositiveInterval(bytes: ByteArray): PositiveInterval =
            PositiveInterval.fromDataItem(decodeFull(bytes), era)

        @Throws(CborException::class)
        fun decodePositiveInterval(buffer: LongByteBuffer): PositiveInterval =
            PositiveInterval.fromDataItem(decodeFull(buffer), era)

        @Throws(CborException::class)
        fun decodeFirstPositiveInterval(bytes: ByteArray): PositiveInterval =
            PositiveInterval.fromDataItem(decodeFirst(bytes).item, era)

        @Throws(CborException::class)
        fun decodeFirstPositiveInterval(buffer: LongByteBuffer): PositiveInterval =
            PositiveInterval.fromDataItem(decodeFirst(buffer), era)

        @JvmOverloads
        @Throws(CborException::class)
        fun encodePositiveInterval(
            interval: PositiveInterval,
            buffer: LongByteBuffer? = null,
        ): LongByteBuffer = appendOrWrap(buffer, encodePositiveIntervalToByteArray(interval))

        @Throws(CborException::class)
        fun encodePositiveIntervalToByteArray(interval: PositiveInterval): ByteArray =
            encodeToByteArray(interval.toDataItem())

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

            @JvmStatic
            fun of(era: CardanoEra): CardanoCbor =
                when (era) {
                    CardanoEra.BYRON -> BYRON
                    CardanoEra.SHELLEY -> SHELLEY
                    CardanoEra.ALLEGRA -> ALLEGRA
                    CardanoEra.MARY -> MARY
                    CardanoEra.ALONZO -> ALONZO
                    CardanoEra.BABBAGE -> BABBAGE
                    CardanoEra.CONWAY -> CONWAY
                    CardanoEra.DIJKSTRA -> DIJKSTRA
                }
        }
    }
