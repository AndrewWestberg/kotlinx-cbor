package technology.westberg.kotlinx.cbor.cardano

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.CborParser
import technology.westberg.kotlinx.cbor.CborTokenType
import technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy
import technology.westberg.kotlinx.cbor.MapKeyTracking
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborEmbedded
import technology.westberg.kotlinx.cbor.model.CborTag
import java.util.IdentityHashMap
import java.util.function.Function

/**
 * Wire-slice-preserving CBOR wrapper matching `Annotated` in `cardano-ledger-binary` and `KeepRaw<T>`
 * in `amaru` / `pallas-codec`.
 *
 * Retains the exact wire CBOR bytes of [value] (including non-preferred integer widths, indefinite-length
 * containers, or non-canonical map ordering from historical eras) so callers can re-emit verbatim wire bytes
 * or compute cryptographic digests (such as `Blake2b-256`) externally over [rawBytes] / [rawSlice]
 * (cryptographic hashing itself is outside the scope of `kotlinx-cbor`).
 */
public class KeepRaw<out T> private constructor(
    public val value: T,
    private val retainedBytes: ByteArray,
) {
    /** Exact byte length of the retained CBOR wire slice. */
    public val byteLength: Long
        get() = retainedBytes.size.toLong()

    /** Fresh read-only cursor over the retained CBOR wire bytes. */
    public val rawSlice: LongByteBuffer
        get() = LongByteBuffer.wrap(retainedBytes.copyOf())

    /** Returns a defensive copy of the exact retained CBOR wire bytes. */
    public fun rawBytes(): ByteArray = retainedBytes.copyOf()

    /** Returns the lowercase hexadecimal string of the retained CBOR wire bytes. */
    public fun rawHex(): String = retainedBytes.toHexString()

    /** Parses the retained wire bytes back into a slice-backed [CborDataItem] that re-emits [rawBytes] verbatim. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun toDataItem(era: CardanoEra = CardanoEra.BYRON): CborDataItem =
        toDataItem(era.decoderConfig, era.decoderConfig.streamConstraints.maxDocumentBytes)

    /** Parses the retained wire bytes back into a slice-backed [CborDataItem] under [config] and [maxMessageBytes]. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun toDataItem(
        config: CborDecoderConfig,
        maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
    ): CborDataItem {
        val effectiveConfig = constrainMaxMessageBytes(config, maxMessageBytes)
        if (retainedBytes.size.toLong() > maxMessageBytes) {
            throw CborException("CBOR payload length (${retainedBytes.size} bytes) exceeds maxMessageBytes ($maxMessageBytes)")
        }
        return Cbor.lockRawSlice(Cbor.decodeFull(retainedBytes, effectiveConfig))
    }

    /**
     * Wraps the exact retained CBOR bytes inside CBOR Tag 24 (`#6.24(bstr .cbor T)`), as used by
     * Byron headers/payloads and Babbage/Conway/Dijkstra inline `datum_option` and `script_ref` fields.
     */
    public fun toEmbeddedCborTag24(): CborByteString =
        CborByteString(LongByteBuffer.wrap(retainedBytes.copyOf()), tag = CborTag(CborTag.ENCODED_CBOR))

    /**
     * Appends the exact retained CBOR wire bytes into [buffer] without flipping its cursor
     * (or allocates and returns a new readable [LongByteBuffer] if [buffer] is `null`).
     */
    @JvmOverloads
    public fun encode(buffer: LongByteBuffer? = null): LongByteBuffer {
        if (buffer == null) {
            return LongByteBuffer.wrap(retainedBytes.copyOf())
        }
        buffer.put(LongByteBuffer.wrap(retainedBytes))
        return buffer
    }

    /** Returns the exact retained CBOR wire bytes. */
    public fun encodeToByteArray(): ByteArray = retainedBytes.copyOf()

    /** Transforms the decoded [value] while retaining the exact same underlying CBOR wire slice. */
    public fun <R> map(transform: Function<in T, out R>): KeepRaw<R> =
        KeepRaw(transform.apply(value), retainedBytes)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is KeepRaw<*>) return false
        if (!retainedBytes.contentEquals(other.retainedBytes)) return false
        return valuesEqual(value, other.value)
    }

    override fun hashCode(): Int = retainedBytes.contentHashCode()

    override fun toString(): String = "KeepRaw(value=$value, byteLength=${retainedBytes.size}, rawHex=${rawHex()})"

    public companion object {
        /**
         * Decodes a complete CBOR payload from [bytes] under [era] rules, retaining [bytes] verbatim.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decodeFull(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> = decodeFull(bytes, era.decoderConfig, era.decoderConfig.streamConstraints.maxDocumentBytes, decoder)

        /**
         * Decodes a complete CBOR payload from [bytes] under custom [config] and [maxMessageBytes], retaining [bytes] verbatim.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decodeFull(
            bytes: ByteArray,
            config: CborDecoderConfig,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> {
            val effectiveConfig = constrainMaxMessageBytes(config, maxMessageBytes)
            if (bytes.size.toLong() > maxMessageBytes) {
                throw CborException("CBOR payload length (${bytes.size} bytes) exceeds maxMessageBytes ($maxMessageBytes)")
            }
            val item = Cbor.decodeFull(bytes, effectiveConfig)
            return KeepRaw(decoder.decode(item), bytes.copyOf())
        }

        /**
         * Decodes a complete CBOR payload from [buffer] under [era] rules, advancing `buffer.position` to `buffer.limit`
         * and retaining the exact consumed byte slice.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decodeFull(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.CONWAY,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> = decodeFull(buffer, era.decoderConfig, era.decoderConfig.streamConstraints.maxDocumentBytes, decoder)

        /**
         * Decodes a complete CBOR payload from [buffer] under custom [config] and [maxMessageBytes], advancing
         * `buffer.position` to `buffer.limit` and retaining the exact consumed byte slice.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decodeFull(
            buffer: LongByteBuffer,
            config: CborDecoderConfig,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> {
            val effectiveConfig = constrainMaxMessageBytes(config, maxMessageBytes)
            val startPos = buffer.position()
            val oldLimit = buffer.limit()
            val remaining = buffer.remaining()
            if (remaining > maxMessageBytes) {
                throw CborException("CBOR payload length ($remaining bytes) exceeds maxMessageBytes ($maxMessageBytes)")
            }
            if (remaining > Int.MAX_VALUE.toLong()) {
                throw CborException("KeepRaw retained slice length ($remaining bytes) exceeds ByteArray capacity (${Int.MAX_VALUE})")
            }
            try {
                val item = Cbor.decodeFull(buffer, effectiveConfig)
                val endPos = buffer.position()
                buffer.position(startPos)
                buffer.limit(endPos)
                val raw = buffer.toByteArray()
                buffer.limit(oldLimit)
                buffer.position(endPos)
                return KeepRaw(decoder.decode(item), raw)
            } catch (t: Throwable) {
                buffer.limit(oldLimit)
                buffer.position(startPos)
                throw t
            }
        }

        /**
         * Decodes the first CBOR item from [bytes] under [era] rules, retaining the exact consumed byte prefix.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decodeFirst(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> = decodeFirst(bytes, era.decoderConfig, era.decoderConfig.streamConstraints.maxDocumentBytes, decoder)

        /**
         * Decodes the first CBOR item from [bytes] under custom [config] and [maxMessageBytes],
         * retaining the exact consumed byte prefix.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decodeFirst(
            bytes: ByteArray,
            config: CborDecoderConfig,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> {
            val effectiveConfig = constrainMaxMessageBytes(config, maxMessageBytes)
            val result = Cbor.decodeFirst(bytes, effectiveConfig)
            val consumedLong = result.bytesConsumed
            if (consumedLong > maxMessageBytes) {
                throw CborException("CBOR payload length ($consumedLong bytes) exceeds maxMessageBytes ($maxMessageBytes)")
            }
            if (consumedLong > Int.MAX_VALUE.toLong()) {
                throw CborException("KeepRaw retained slice length ($consumedLong bytes) exceeds ByteArray capacity (${Int.MAX_VALUE})")
            }
            return KeepRaw(decoder.decode(result.item), bytes.copyOfRange(0, consumedLong.toInt()))
        }

        /**
         * Decodes the first CBOR item from [buffer] under [era] rules, advancing `buffer.position`
         * and retaining the exact consumed byte slice.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decodeFirst(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.CONWAY,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> = decodeFirst(buffer, era.decoderConfig, era.decoderConfig.streamConstraints.maxDocumentBytes, decoder)

        /**
         * Decodes the first CBOR item from [buffer] under custom [config] and [maxMessageBytes], advancing `buffer.position`
         * and retaining the exact consumed byte slice.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decodeFirst(
            buffer: LongByteBuffer,
            config: CborDecoderConfig,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> {
            val effectiveConfig = constrainMaxMessageBytes(config, maxMessageBytes)
            val startPos = buffer.position()
            val oldLimit = buffer.limit()
            try {
                val item = Cbor.decodeFirst(buffer, effectiveConfig)
                val consumedLong = buffer.position() - startPos
                if (consumedLong > maxMessageBytes) {
                    throw CborException("CBOR payload length ($consumedLong bytes) exceeds maxMessageBytes ($maxMessageBytes)")
                }
                if (consumedLong > Int.MAX_VALUE.toLong()) {
                    throw CborException("KeepRaw retained slice length ($consumedLong bytes) exceeds ByteArray capacity (${Int.MAX_VALUE})")
                }
                val endPos = buffer.position()
                buffer.position(startPos)
                buffer.limit(startPos + consumedLong)
                val raw = buffer.toByteArray()
                buffer.limit(oldLimit)
                buffer.position(endPos)
                return KeepRaw(decoder.decode(item), raw)
            } catch (t: Throwable) {
                buffer.limit(oldLimit)
                buffer.position(startPos)
                throw t
            }
        }

        /**
         * Creates a [KeepRaw] from an already-parsed [CborDataItem], extracting its zero-loss wire slice
         * via [Cbor.rawBytesOrNull] (or encoding with [era]'s encoder config if constructed in memory).
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> fromDataItem(
            item: CborDataItem,
            era: CardanoEra = CardanoEra.CONWAY,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> {
            val raw = Cbor.rawBytesOrNull(item) ?: Cbor.encodeToByteArray(item, era.encoderConfig)
            return KeepRaw(decoder.decode(item), raw)
        }

        /**
         * Wraps raw CBOR bytes in CBOR Tag 24 (`#6.24(bstr .cbor T)`).
         */
        @JvmStatic
        public fun encodeTag24(rawCborBytes: ByteArray): CborByteString =
            CborByteString(LongByteBuffer.wrap(rawCborBytes.copyOf()), tag = CborTag(CborTag.ENCODED_CBOR))

        /**
         * Wraps the remaining bytes (`position..limit`) of [rawCborBuffer] in CBOR Tag 24 (`#6.24(bstr .cbor T)`)
         * without mutating `rawCborBuffer.position`.
         */
        @JvmStatic
        public fun encodeTag24(rawCborBuffer: LongByteBuffer): CborByteString =
            CborByteString(LongByteBuffer.wrap(rawCborBuffer.toByteArray()), tag = CborTag(CborTag.ENCODED_CBOR))

        /**
         * Decodes wire bytes containing a CBOR Tag 24 (`#6.24(bstr .cbor T)`) embedded CBOR item.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decodeTag24(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> =
            decodeTag24(bytes, era.decoderConfig, era, era.decoderConfig.streamConstraints.maxDocumentBytes, decoder)

        /**
         * Decodes wire bytes containing a CBOR Tag 24 (`#6.24(bstr .cbor T)`) embedded CBOR item
         * under custom [config] and [maxMessageBytes].
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decodeTag24(
            bytes: ByteArray,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.CONWAY,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> {
            val effectiveConfig = constrainMaxMessageBytes(config, maxMessageBytes)
            if (bytes.size.toLong() > maxMessageBytes) {
                throw CborException("CBOR Tag 24 outer payload length (${bytes.size} bytes) exceeds maxMessageBytes ($maxMessageBytes)")
            }
            val innerBytes = unwrapTag24Bytes(bytes, effectiveConfig, era, maxMessageBytes, requireFullInput = true)
            val innerConfig = reduceNestingDepth(effectiveConfig, 1)
            val innerItem = Cbor.decodeFull(innerBytes, innerConfig)
            return KeepRaw(decoder.decode(innerItem), innerBytes)
        }

        /**
         * Decodes a complete CBOR Tag 24 (`#6.24(bstr .cbor T)`) item from [buffer], advancing `buffer.position`
         * to `buffer.limit`.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decodeTag24(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.CONWAY,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> =
            decodeTag24(buffer, era.decoderConfig, era, era.decoderConfig.streamConstraints.maxDocumentBytes, decoder)

        /**
         * Decodes a complete CBOR Tag 24 (`#6.24(bstr .cbor T)`) item from [buffer] under custom [config]
         * and [maxMessageBytes], advancing `buffer.position` to `buffer.limit`.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decodeTag24(
            buffer: LongByteBuffer,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.CONWAY,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> {
            val effectiveConfig = constrainMaxMessageBytes(config, maxMessageBytes)
            val startPos = buffer.position()
            val remaining = buffer.remaining()
            if (remaining > maxMessageBytes) {
                throw CborException("CBOR Tag 24 outer payload length ($remaining bytes) exceeds maxMessageBytes ($maxMessageBytes)")
            }
            try {
                val outerItem = Cbor.decodeFull(buffer, effectiveConfig)
                return decodeEmbeddedTag24(outerItem, effectiveConfig, era, maxMessageBytes, decoder)
            } catch (t: Throwable) {
                buffer.position(startPos)
                throw t
            }
        }

        /**
         * Decodes the first CBOR Tag 24 (`#6.24(bstr .cbor T)`) item from [bytes], ignoring trailing bytes.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decodeFirstTag24(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> =
            decodeFirstTag24(bytes, era.decoderConfig, era, era.decoderConfig.streamConstraints.maxDocumentBytes, decoder)

        /**
         * Decodes the first CBOR Tag 24 (`#6.24(bstr .cbor T)`) item from [bytes] under custom [config]
         * and [maxMessageBytes], ignoring trailing bytes.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decodeFirstTag24(
            bytes: ByteArray,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.CONWAY,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> {
            val effectiveConfig = constrainMaxMessageBytes(config, maxMessageBytes)
            val innerBytes = unwrapTag24Bytes(bytes, effectiveConfig, era, maxMessageBytes, requireFullInput = false)
            val innerConfig = reduceNestingDepth(effectiveConfig, 1)
            val innerItem = Cbor.decodeFull(innerBytes, innerConfig)
            return KeepRaw(decoder.decode(innerItem), innerBytes)
        }

        /**
         * Decodes the first CBOR Tag 24 (`#6.24(bstr .cbor T)`) item from [buffer], advancing `buffer.position`
         * past the consumed Tag 24 item.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decodeFirstTag24(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.CONWAY,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> =
            decodeFirstTag24(buffer, era.decoderConfig, era, era.decoderConfig.streamConstraints.maxDocumentBytes, decoder)

        /**
         * Decodes the first CBOR Tag 24 (`#6.24(bstr .cbor T)`) item from [buffer] under custom [config]
         * and [maxMessageBytes], advancing `buffer.position` past the consumed Tag 24 item.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decodeFirstTag24(
            buffer: LongByteBuffer,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.CONWAY,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> {
            val effectiveConfig = constrainMaxMessageBytes(config, maxMessageBytes)
            val startPos = buffer.position()
            try {
                val outerItem = Cbor.decodeFirst(buffer, effectiveConfig)
                val consumed = buffer.position() - startPos
                if (consumed > maxMessageBytes) {
                    throw CborException("CBOR Tag 24 outer payload length ($consumed bytes) exceeds maxMessageBytes ($maxMessageBytes)")
                }
                return decodeEmbeddedTag24(outerItem, effectiveConfig, era, maxMessageBytes, decoder)
            } catch (t: Throwable) {
                buffer.position(startPos)
                throw t
            }
        }

        /**
         * Decodes a CBOR Tag 24 (`#6.24(bstr .cbor T)`) embedded CBOR item, retaining the exact inner
         * CBOR byte-string payload as the [KeepRaw] slice.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decodeEmbeddedTag24(
            item: CborDataItem,
            era: CardanoEra = CardanoEra.CONWAY,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> =
            decodeEmbeddedTag24(item, era.decoderConfig, era, era.decoderConfig.streamConstraints.maxDocumentBytes, decoder)

        /**
         * Decodes a CBOR Tag 24 (`#6.24(bstr .cbor T)`) embedded CBOR item under custom [config] and
         * [maxMessageBytes], propagating outer nesting depth and retaining the inner CBOR byte-string payload.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decodeEmbeddedTag24(
            item: CborDataItem,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.CONWAY,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> {
            val effectiveConfig = constrainMaxMessageBytes(config, maxMessageBytes)
            val tag = item.tag
            if (tag == null || tag.ulongValue != CborTag.ENCODED_CBOR.toULong() || tag.tag != null) {
                throw CborException("Expected CBOR Tag 24 (#6.24) embedded CBOR byte string, got tag=$tag on ${item.majorType}")
            }
            val bstr =
                item as? CborByteString
                    ?: throw CborException("CBOR Tag 24 (#6.24) must wrap a byte string, got ${item.majorType}")
            if (bstr.chunked && era == CardanoEra.CONWAY) {
                throw CborException("Conway embedded CBOR (#6.24) requires a definite-length byte string")
            }
            val innerLen = bstr.byteLength
            if (innerLen > maxMessageBytes) {
                throw CborException("Embedded CBOR Tag 24 payload length ($innerLen bytes) exceeds maxMessageBytes ($maxMessageBytes)")
            }
            if (innerLen > Int.MAX_VALUE.toLong()) {
                throw CborException("KeepRaw retained slice length ($innerLen bytes) exceeds ByteArray capacity (${Int.MAX_VALUE})")
            }
            val innerItem = CborEmbedded.decode(bstr, effectiveConfig, requireTag = true)
            val innerBytes = bstr.toByteArray()
            return KeepRaw(decoder.decode(innerItem), innerBytes)
        }

        /**
         * Constructs a [KeepRaw] from an in-memory [value] by encoding it with [era]'s [technology.westberg.kotlinx.cbor.CborEncoderConfig].
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> of(
            value: T,
            era: CardanoEra = CardanoEra.CONWAY,
            encoder: CborItemEncoder<T>,
        ): KeepRaw<T> {
            val encoded = Cbor.encodeToByteArray(encoder.encode(value), era.encoderConfig)
            return KeepRaw(value, encoded)
        }

        /**
         * Wraps [value] with an explicit known [rawBytes] CBOR representation.
         */
        @JvmStatic
        public fun <T> unsafeFromRawBytes(
            value: T,
            rawBytes: ByteArray,
        ): KeepRaw<T> = KeepRaw(value, rawBytes.copyOf())

        @JvmSynthetic
        internal fun <T> trustedFromOwnedBytes(
            value: T,
            ownedBytes: ByteArray,
        ): KeepRaw<T> = KeepRaw(value, ownedBytes)

        @JvmSynthetic
        internal fun reduceNestingDepth(
            config: CborDecoderConfig,
            depthConsumed: Int,
        ): CborDecoderConfig {
            if (depthConsumed <= 0) return config
            CardanoConfigCache.reduceCachedOrNull(config, depthConsumed)?.let { return it }
            val maxDepth = minOf(config.maxNestingDepth, config.streamConstraints.maxNestingDepth)
            if (depthConsumed > maxDepth) {
                throw CborException("Maximum CBOR nesting depth ($maxDepth) exceeded by embedded Tag 24 depth ($depthConsumed)")
            }
            val reduced = maxDepth - depthConsumed
            return config.copy(
                maxNestingDepth = reduced,
                streamConstraints = config.streamConstraints.copy(maxNestingDepth = reduced),
            )
        }

        private fun unwrapTag24Bytes(
            bytes: ByteArray,
            effectiveConfig: CborDecoderConfig,
            era: CardanoEra,
            maxMessageBytes: Long,
            requireFullInput: Boolean,
        ): ByteArray {
            val parser = CborParser.fromBytes(bytes, config = effectiveConfig)
            val firstTok =
                parser.nextTokenBlocking()
                    ?: throw CborException("Empty CBOR input for Tag 24 (#6.24)", offset = 0L)
            if (firstTok != CborTokenType.TAG || parser.tagValue != CborTag.ENCODED_CBOR.toULong()) {
                throw CborException("Expected CBOR Tag 24 (#6.24) embedded CBOR byte string, got $firstTok")
            }
            val bodyTok =
                parser.nextTokenBlocking()
                    ?: throw CborException("Truncated CBOR Tag 24 (#6.24) embedded CBOR byte string", offset = parser.streamOffset)
            if (bodyTok == CborTokenType.TAG) {
                throw CborException("Expected single CBOR Tag 24 (#6.24), got nested tag ${parser.tagValue}")
            }
            if (bodyTok != CborTokenType.BYTE_STRING && bodyTok != CborTokenType.START_INDEFINITE_BYTE_STRING) {
                throw CborException("CBOR Tag 24 (#6.24) must wrap a byte string, got $bodyTok")
            }
            if (bodyTok == CborTokenType.START_INDEFINITE_BYTE_STRING && era == CardanoEra.CONWAY) {
                throw CborException("Conway embedded CBOR (#6.24) requires a definite-length byte string")
            }
            if (bodyTok == CborTokenType.BYTE_STRING) {
                val innerLen = parser.currentLength
                if (innerLen > maxMessageBytes) {
                    throw CborException("Embedded CBOR Tag 24 payload length ($innerLen bytes) exceeds maxMessageBytes ($maxMessageBytes)")
                }
                if (innerLen > Int.MAX_VALUE.toLong()) {
                    throw CborException("KeepRaw retained slice length ($innerLen bytes) exceeds ByteArray capacity (${Int.MAX_VALUE})")
                }
            }
            val innerBytes = parser.readBytesBlocking()
            if (innerBytes.size.toLong() > maxMessageBytes) {
                throw CborException(
                    "Embedded CBOR Tag 24 payload length (${innerBytes.size} bytes) exceeds maxMessageBytes ($maxMessageBytes)",
                )
            }
            if (requireFullInput) {
                if (parser.nextTokenBlocking() != null) {
                    throw CborException(
                        "Trailing bytes after CBOR Tag 24 (#6.24) item at offset ${parser.currentOffset}",
                        offset = parser.currentOffset,
                    )
                }
            } else if (parser.streamOffset > maxMessageBytes) {
                throw CborException(
                    "CBOR Tag 24 outer payload length (${parser.streamOffset} bytes) exceeds maxMessageBytes ($maxMessageBytes)",
                )
            }
            return innerBytes
        }

        @JvmSynthetic
        internal fun constrainMaxMessageBytes(
            config: CborDecoderConfig,
            maxMessageBytes: Long,
        ): CborDecoderConfig {
            require(maxMessageBytes >= 0L) { "maxMessageBytes must be >= 0, got $maxMessageBytes" }
            val currentDocMax = config.streamConstraints.maxDocumentBytes
            if (maxMessageBytes >= currentDocMax) {
                return config
            }
            return config.copy(
                streamConstraints = config.streamConstraints.copy(maxDocumentBytes = maxMessageBytes),
            )
        }

        private fun valuesEqual(
            a: Any?,
            b: Any?,
        ): Boolean {
            if (a === b) return true
            if (a == null || b == null) return false
            if (a is ByteArray && b is ByteArray) return a.contentEquals(b)
            if (a is IntArray && b is IntArray) return a.contentEquals(b)
            if (a is LongArray && b is LongArray) return a.contentEquals(b)
            if (a is ShortArray && b is ShortArray) return a.contentEquals(b)
            if (a is BooleanArray && b is BooleanArray) return a.contentEquals(b)
            if (a is CharArray && b is CharArray) return a.contentEquals(b)
            if (a is FloatArray && b is FloatArray) return a.contentEquals(b)
            if (a is DoubleArray && b is DoubleArray) return a.contentEquals(b)
            if (a is Array<*> && b is Array<*>) return a.contentDeepEquals(b)
            if (hasCustomEquals(a.javaClass) || hasCustomEquals(b.javaClass)) {
                return a == b
            }
            return a.javaClass == b.javaClass
        }

        private fun hasCustomEquals(cls: Class<*>): Boolean =
            cls.getMethod("equals", Any::class.java).declaringClass != Any::class.java
    }
}

internal const val DEFAULT_READER_MAX_NESTING_DEPTH: Int = 65_536

internal object CardanoConfigCache {
    private const val MAX_CACHED_DEPTH: Int = 32

    private class CachedDepthEntry(
        val family: Array<CborDecoderConfig>,
        val consumed: Int,
        val plutusConfig: CborDecoderConfig,
    )

    private val READER_ERA_CONFIGS: Array<CborDecoderConfig>
    private val BY_CONFIG: IdentityHashMap<CborDecoderConfig, CachedDepthEntry>

    init {
        val map = IdentityHashMap<CborDecoderConfig, CachedDepthEntry>(512)
        val seenBases = IdentityHashMap<CborDecoderConfig, CborDecoderConfig>(16)

        fun buildPlutus(c: CborDecoderConfig): CborDecoderConfig =
            if (c.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.KEEP_ALL &&
                c.mapKeyTracking == MapKeyTracking.NONE &&
                !c.validateBignumTags
            ) {
                c
            } else {
                c.copy(
                    duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL,
                    mapKeyTracking = MapKeyTracking.NONE,
                    validateBignumTags = false,
                )
            }

        fun registerFamily(base: CborDecoderConfig) {
            if (map.containsKey(base)) return
            val baseMax = minOf(base.maxNestingDepth, base.streamConstraints.maxNestingDepth)
            val limit = minOf(MAX_CACHED_DEPTH, baseMax)
            val family =
                Array(limit + 1) { d ->
                    if (d == 0) {
                        base
                    } else {
                        val reduced = baseMax - d
                        base.copy(
                            maxNestingDepth = reduced,
                            streamConstraints = base.streamConstraints.copy(maxNestingDepth = reduced),
                        )
                    }
                }
            for (d in 0..limit) {
                val cfg = family[d]
                map[cfg] = CachedDepthEntry(family, d, buildPlutus(cfg))
            }
        }

        val eras = CardanoEra.entries
        READER_ERA_CONFIGS =
            Array(eras.size) { ordinal ->
                val eraBase = eras[ordinal].decoderConfig
                registerFamily(eraBase)
                seenBases.getOrPut(eraBase) {
                    eraBase.copy(
                        maxNestingDepth = DEFAULT_READER_MAX_NESTING_DEPTH,
                        streamConstraints = eraBase.streamConstraints.copy(maxNestingDepth = DEFAULT_READER_MAX_NESTING_DEPTH),
                    ).also { registerFamily(it) }
                }
            }
        BY_CONFIG = map
    }

    @JvmSynthetic
    fun readerConfig(era: CardanoEra): CborDecoderConfig = READER_ERA_CONFIGS[era.ordinal]

    @JvmSynthetic
    fun reduceCachedOrNull(
        config: CborDecoderConfig,
        depthConsumed: Int,
    ): CborDecoderConfig? {
        val entry = BY_CONFIG[config] ?: return null
        val target = entry.consumed + depthConsumed
        return if (target < entry.family.size) entry.family[target] else null
    }

    @JvmSynthetic
    fun plutusConfigOrNull(
        config: CborDecoderConfig,
        maxMessageBytes: Long,
    ): CborDecoderConfig? {
        val entry = BY_CONFIG[config] ?: return null
        if (maxMessageBytes < config.streamConstraints.maxDocumentBytes) return null
        return entry.plutusConfig
    }
}
