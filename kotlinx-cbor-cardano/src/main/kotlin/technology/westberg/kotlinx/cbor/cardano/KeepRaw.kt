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
 * in `amaru` and `pallas-codec`.
 *
 * Retains the exact wire CBOR bytes of [value] (including non-preferred integer widths, indefinite-length
 * containers, or non-canonical map ordering from historical eras) so callers can re-emit verbatim wire bytes
 * or compute cryptographic digests (such as `Blake2b-256`) externally over [rawBytes] or [rawSlice]
 * (cryptographic hashing itself is outside the scope of `kotlinx-cbor`).
 *
 * @param T Decoded domain value type.
 * @property value Decoded domain value parsed from or paired with the retained CBOR wire bytes.
 */
public class KeepRaw<out T> private constructor(
    public val value: T,
    private val retainedBytes: ByteArray,
) {
    /**
     * Exact byte length of the retained CBOR wire slice.
     */
    public val byteLength: Long
        get() = retainedBytes.size.toLong()

    /**
     * Fresh read-only zero-copy [LongByteBuffer] cursor over the retained CBOR wire bytes
     * (`isReadOnly == true`, `position() == 0`, `limit() == byteLength`).
     */
    public val rawSlice: LongByteBuffer
        get() = LongByteBuffer.wrap(retainedBytes).asReadOnly()

    /**
     * Returns a defensive copy of the exact retained CBOR wire bytes.
     *
     * @return Newly allocated byte array containing the retained wire bytes.
     */
    public fun rawBytes(): ByteArray = retainedBytes.copyOf()

    /**
     * Returns the lowercase hexadecimal string of the retained CBOR wire bytes.
     *
     * @return Lowercase hex encoding of the retained wire bytes.
     */
    public fun rawHex(): String = retainedBytes.toHexString()

    /**
     * Parses the retained wire bytes back into a slice-backed [CborDataItem] that re-emits [rawBytes] verbatim.
     *
     * Defaults to [CardanoEra.BYRON] (rather than [CardanoEra.CONWAY], which [KeepRaw.decodeFull] defaults to) so
     * retained historical wire slices containing duplicate map keys or non-canonical encodings parse without
     * spurious rejection.
     *
     * @param era Cardano era supplying the [CborDecoderConfig] used to parse the retained wire bytes.
     * @return Slice-backed [CborDataItem] whose locked raw slice reproduces the retained wire bytes verbatim.
     * @throws CborException If the retained bytes are not valid CBOR under [era] rules.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun toDataItem(era: CardanoEra = CardanoEra.BYRON): CborDataItem =
        toDataItem(era.decoderConfig, era.decoderConfig.streamConstraints.maxDocumentBytes)

    /**
     * Parses the retained wire bytes back into a slice-backed [CborDataItem] under [config] and [maxMessageBytes].
     *
     * @param config Custom CBOR decoder configuration.
     * @param maxMessageBytes Maximum permitted wire byte length (must be `>= 0`).
     * @return Slice-backed [CborDataItem] whose locked raw slice reproduces the retained wire bytes verbatim.
     * @throws IllegalArgumentException If [maxMessageBytes] is negative.
     * @throws CborException If the retained bytes exceed [maxMessageBytes] or fail to decode under [config].
     */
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
     * Wraps the exact retained CBOR bytes inside CBOR Tag 24 (`#6.24(bstr .cbor T)`).
     *
     * Used by Byron headers and payloads as well as Babbage, Conway, and Dijkstra inline
     * `datum_option` and `script_ref` fields.
     *
     * @return Definite-length [CborByteString] tagged with [CborTag.ENCODED_CBOR] containing a defensive copy of the retained bytes.
     */
    public fun toEmbeddedCborTag24(): CborByteString =
        CborByteString(LongByteBuffer.wrap(retainedBytes.copyOf()), tag = CborTag(CborTag.ENCODED_CBOR))

    /**
     * Appends the exact retained CBOR wire bytes into [buffer] without flipping its cursor.
     *
     * If [buffer] is `null`, allocates and returns a new readable [LongByteBuffer] containing a defensive
     * copy of the retained wire bytes.
     *
     * @param buffer Optional destination buffer to append to, or `null` to allocate a new readable buffer.
     * @return Destination [buffer] (with advanced position) or newly allocated readable [LongByteBuffer].
     */
    @JvmOverloads
    public fun encode(buffer: LongByteBuffer? = null): LongByteBuffer {
        if (buffer == null) {
            return LongByteBuffer.wrap(retainedBytes.copyOf())
        }
        buffer.put(LongByteBuffer.wrap(retainedBytes))
        return buffer
    }

    /**
     * Returns a defensive copy of the exact retained CBOR wire bytes.
     *
     * @return Byte array containing the retained wire bytes.
     */
    public fun encodeToByteArray(): ByteArray = retainedBytes.copyOf()

    /**
     * Transforms the decoded [value] while retaining the exact same underlying CBOR wire slice.
     *
     * @param R Transformed value type.
     * @param transform Function mapping [value] to a new value of type [R].
     * @return New [KeepRaw] holding the transformed value and the same retained wire bytes.
     */
    public fun <R> map(transform: Function<in T, out R>): KeepRaw<R> =
        KeepRaw(transform.apply(value), retainedBytes)

    /**
     * Compares this wrapper to [other] by exact retained wire bytes and decoded [value] equality.
     *
     * Retained wire bytes must match byte-for-byte first; then [value] is compared using content equality
     * for primitive and object arrays, standard `equals` when either value type overrides `Any.equals`,
     * or exact runtime class equality when neither overrides `Any.equals`.
     *
     * @param other Object to compare against.
     * @return `true` if [other] is a [KeepRaw] with identical wire bytes and equal decoded values, or `false` otherwise.
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is KeepRaw<*>) return false
        if (!retainedBytes.contentEquals(other.retainedBytes)) return false
        return valuesEqual(value, other.value)
    }

    /**
     * Computes a hash code from the retained CBOR wire bytes.
     *
     * Consistent with [equals] because equal [KeepRaw] instances always share identical wire bytes.
     *
     * @return Content hash code of the retained wire bytes.
     */
    override fun hashCode(): Int = retainedBytes.contentHashCode()

    /**
     * Returns a string representation containing [value], [byteLength], and [rawHex].
     *
     * @return Human-readable representation of this [KeepRaw] instance.
     */
    override fun toString(): String = "KeepRaw(value=$value, byteLength=${retainedBytes.size}, rawHex=${rawHex()})"

    /**
     * Decoding, Tag 24 unwrapping, and factory methods for [KeepRaw].
     */
    public companion object {
        /**
         * Decodes a complete CBOR payload from [bytes] under [era] rules, retaining [bytes] verbatim.
         *
         * Defaults to [CardanoEra.CONWAY] (unlike [KeepRaw.toDataItem], which defaults to [CardanoEra.BYRON]).
         *
         * @param T Decoded domain value type.
         * @param bytes Complete CBOR payload bytes to decode and retain.
         * @param era Cardano era supplying the decoder configuration.
         * @param decoder Decoder converting the parsed [CborDataItem] into [T].
         * @return [KeepRaw] holding the decoded value and a defensive copy of [bytes].
         * @throws CborException If [bytes] is malformed, has trailing bytes, exceeds configured limits, or [decoder] rejects the item.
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
         *
         * @param T Decoded domain value type.
         * @param bytes Complete CBOR payload bytes to decode and retain.
         * @param config Custom CBOR decoder configuration.
         * @param maxMessageBytes Maximum permitted payload length in bytes (must be `>= 0`).
         * @param decoder Decoder converting the parsed [CborDataItem] into [T].
         * @return [KeepRaw] holding the decoded value and a defensive copy of [bytes].
         * @throws IllegalArgumentException If [maxMessageBytes] is negative.
         * @throws CborException If [bytes] exceeds [maxMessageBytes], is malformed, has trailing bytes, or [decoder] rejects the item.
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
         * Decodes a complete CBOR payload from [buffer] under [era] rules, retaining the exact consumed byte slice.
         *
         * Advances `buffer.position()` to `buffer.limit()` on success, and restores both `position()` and
         * `limit()` to their pre-call values if decoding fails.
         *
         * @param T Decoded domain value type.
         * @param buffer Readable buffer containing a complete CBOR payload.
         * @param era Cardano era supplying the decoder configuration (defaults to [CardanoEra.CONWAY]).
         * @param decoder Decoder converting the parsed [CborDataItem] into [T].
         * @return [KeepRaw] holding the decoded value and the exact consumed wire bytes.
         * @throws CborException If [buffer] is malformed, has trailing bytes, exceeds limits or `ByteArray` capacity, or [decoder] rejects the item.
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
         * Decodes a complete CBOR payload from [buffer] under custom [config] and [maxMessageBytes], retaining the exact consumed byte slice.
         *
         * Advances `buffer.position()` to `buffer.limit()` on success, and restores both `position()` and
         * `limit()` to their pre-call values if decoding or [decoder] fails.
         *
         * @param T Decoded domain value type.
         * @param buffer Readable buffer containing a complete CBOR payload.
         * @param config Custom CBOR decoder configuration.
         * @param maxMessageBytes Maximum permitted payload length in bytes (must be `>= 0`).
         * @param decoder Decoder converting the parsed [CborDataItem] into [T].
         * @return [KeepRaw] holding the decoded value and the exact consumed wire bytes.
         * @throws IllegalArgumentException If [maxMessageBytes] is negative.
         * @throws CborException If remaining bytes exceed [maxMessageBytes] or `Int.MAX_VALUE`, the payload is malformed or has trailing bytes, or [decoder] fails.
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
         *
         * Trailing bytes after the first CBOR item are ignored.
         *
         * @param T Decoded domain value type.
         * @param bytes CBOR bytes starting with an item to decode.
         * @param era Cardano era supplying the decoder configuration (defaults to [CardanoEra.CONWAY]).
         * @param decoder Decoder converting the parsed [CborDataItem] into [T].
         * @return [KeepRaw] holding the decoded value and the consumed wire prefix.
         * @throws CborException If the leading item is malformed, exceeds limits, or [decoder] rejects it.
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
         *
         * Trailing bytes after the first CBOR item are ignored.
         *
         * @param T Decoded domain value type.
         * @param bytes CBOR bytes starting with an item to decode.
         * @param config Custom CBOR decoder configuration.
         * @param maxMessageBytes Maximum permitted item byte length (must be `>= 0`).
         * @param decoder Decoder converting the parsed [CborDataItem] into [T].
         * @return [KeepRaw] holding the decoded value and the consumed wire prefix.
         * @throws IllegalArgumentException If [maxMessageBytes] is negative.
         * @throws CborException If the leading item is malformed, exceeds [maxMessageBytes] or `Int.MAX_VALUE`, or [decoder] rejects it.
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
         * Decodes the first CBOR item from [buffer] under [era] rules, retaining the exact consumed byte slice.
         *
         * Advances `buffer.position()` past the consumed item on success, and restores both `position()` and
         * `limit()` to their pre-call values if decoding fails.
         *
         * @param T Decoded domain value type.
         * @param buffer Readable buffer starting with a CBOR item.
         * @param era Cardano era supplying the decoder configuration (defaults to [CardanoEra.CONWAY]).
         * @param decoder Decoder converting the parsed [CborDataItem] into [T].
         * @return [KeepRaw] holding the decoded value and the consumed wire slice.
         * @throws CborException If the leading item is malformed, exceeds limits or `Int.MAX_VALUE`, or [decoder] rejects it.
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
         * Decodes the first CBOR item from [buffer] under custom [config] and [maxMessageBytes], retaining the exact consumed byte slice.
         *
         * Advances `buffer.position()` past the consumed item on success, and restores both `position()` and
         * `limit()` to their pre-call values if decoding or [decoder] fails.
         *
         * @param T Decoded domain value type.
         * @param buffer Readable buffer starting with a CBOR item.
         * @param config Custom CBOR decoder configuration.
         * @param maxMessageBytes Maximum permitted item byte length (must be `>= 0`).
         * @param decoder Decoder converting the parsed [CborDataItem] into [T].
         * @return [KeepRaw] holding the decoded value and the consumed wire slice.
         * @throws IllegalArgumentException If [maxMessageBytes] is negative.
         * @throws CborException If the leading item is malformed, exceeds [maxMessageBytes] or `Int.MAX_VALUE`, or [decoder] rejects it.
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
         * via [Cbor.rawBytesOrNull] or encoding it with [era]'s
         * [CborEncoderConfig][technology.westberg.kotlinx.cbor.CborEncoderConfig] if constructed in memory.
         *
         * @param T Decoded domain value type.
         * @param item Parsed or in-memory CBOR data item.
         * @param era Cardano era supplying the fallback encoder configuration (defaults to [CardanoEra.CONWAY]).
         * @param decoder Decoder converting [item] into [T].
         * @return [KeepRaw] holding the decoded value and extracted or encoded wire bytes.
         * @throws CborException If encoding an unattached item or running [decoder] fails.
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
         *
         * @param rawCborBytes Raw CBOR payload bytes to wrap (defensively copied).
         * @return Definite-length [CborByteString] tagged with [CborTag.ENCODED_CBOR].
         */
        @JvmStatic
        public fun encodeTag24(rawCborBytes: ByteArray): CborByteString =
            CborByteString(LongByteBuffer.wrap(rawCborBytes.copyOf()), tag = CborTag(CborTag.ENCODED_CBOR))

        /**
         * Wraps the remaining bytes of [rawCborBuffer] in CBOR Tag 24 (`#6.24(bstr .cbor T)`) without
         * mutating `rawCborBuffer.position()`.
         *
         * @param rawCborBuffer Readable buffer whose remaining bytes (`position()` through `limit()`) are copied into the Tag 24 byte string.
         * @return Definite-length [CborByteString] tagged with [CborTag.ENCODED_CBOR].
         * @throws IllegalArgumentException If `rawCborBuffer.remaining()` exceeds `Int.MAX_VALUE`.
         */
        @JvmStatic
        public fun encodeTag24(rawCborBuffer: LongByteBuffer): CborByteString =
            CborByteString(LongByteBuffer.wrap(rawCborBuffer.toByteArray()), tag = CborTag(CborTag.ENCODED_CBOR))

        /**
         * Decodes a complete CBOR Tag 24 (`#6.24(bstr .cbor T)`) embedded CBOR item from [bytes],
         * retaining the inner CBOR payload bytes.
         *
         * When [era] is [CardanoEra.CONWAY], indefinite-length (chunked) Tag 24 byte strings are rejected.
         *
         * @param T Decoded inner domain value type.
         * @param bytes Complete CBOR bytes encoding a Tag 24 item.
         * @param era Cardano era supplying decoder rules and Conway definite-length Tag 24 enforcement.
         * @param decoder Decoder converting the embedded inner [CborDataItem] into [T].
         * @return [KeepRaw] holding the decoded inner value and exact inner CBOR bytes.
         * @throws CborException If [bytes] is malformed, has trailing bytes, is not a valid Tag 24 byte string for [era], exceeds limits, or [decoder] fails.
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
         * Decodes a complete CBOR Tag 24 (`#6.24(bstr .cbor T)`) embedded CBOR item from [bytes]
         * under custom [config] and [maxMessageBytes], retaining the inner CBOR payload bytes.
         *
         * When [era] is [CardanoEra.CONWAY], indefinite-length (chunked) Tag 24 byte strings are rejected.
         * Outer nesting depth is propagated into the inner decode by decrementing the allowed nesting depth by one.
         *
         * @param T Decoded inner domain value type.
         * @param bytes Complete CBOR bytes encoding a Tag 24 item.
         * @param config Custom CBOR decoder configuration.
         * @param era Cardano era controlling Conway definite-length Tag 24 validation.
         * @param maxMessageBytes Maximum permitted outer and inner payload length in bytes (must be `>= 0`).
         * @param decoder Decoder converting the embedded inner [CborDataItem] into [T].
         * @return [KeepRaw] holding the decoded inner value and exact inner CBOR bytes.
         * @throws IllegalArgumentException If [maxMessageBytes] is negative.
         * @throws CborException If [bytes] is malformed, has trailing bytes, is not a valid Tag 24 byte string for [era], exceeds [maxMessageBytes] or nesting depth, or [decoder] fails.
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
         * Decodes a complete CBOR Tag 24 (`#6.24(bstr .cbor T)`) item from [buffer], retaining the inner CBOR bytes.
         *
         * Advances `buffer.position()` to `buffer.limit()` on success and restores `buffer.position()` to its
         * pre-call value on any failure. When [era] is [CardanoEra.CONWAY], indefinite-length Tag 24 byte strings
         * are rejected.
         *
         * @param T Decoded inner domain value type.
         * @param buffer Readable buffer containing a complete Tag 24 CBOR item.
         * @param era Cardano era supplying decoder rules and Conway definite-length Tag 24 enforcement.
         * @param decoder Decoder converting the embedded inner [CborDataItem] into [T].
         * @return [KeepRaw] holding the decoded inner value and exact inner CBOR bytes.
         * @throws CborException If [buffer] is malformed, has trailing bytes, is not a valid Tag 24 byte string for [era], exceeds limits, or [decoder] fails.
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
         * and [maxMessageBytes], retaining the inner CBOR bytes.
         *
         * Advances `buffer.position()` to `buffer.limit()` on success and restores `buffer.position()` to its
         * pre-call value on any failure. When [era] is [CardanoEra.CONWAY], indefinite-length Tag 24 byte strings
         * are rejected.
         *
         * @param T Decoded inner domain value type.
         * @param buffer Readable buffer containing a complete Tag 24 CBOR item.
         * @param config Custom CBOR decoder configuration.
         * @param era Cardano era controlling Conway definite-length Tag 24 validation.
         * @param maxMessageBytes Maximum permitted outer and inner payload length in bytes (must be `>= 0`).
         * @param decoder Decoder converting the embedded inner [CborDataItem] into [T].
         * @return [KeepRaw] holding the decoded inner value and exact inner CBOR bytes.
         * @throws IllegalArgumentException If [maxMessageBytes] is negative.
         * @throws CborException If [buffer] is malformed, has trailing bytes, is not a valid Tag 24 byte string for [era], exceeds [maxMessageBytes] or `Int.MAX_VALUE`, or [decoder] fails.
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
         *
         * When [era] is [CardanoEra.CONWAY], indefinite-length (chunked) Tag 24 byte strings are rejected.
         *
         * @param T Decoded inner domain value type.
         * @param bytes CBOR bytes starting with a Tag 24 item.
         * @param era Cardano era supplying decoder rules and Conway definite-length Tag 24 enforcement.
         * @param decoder Decoder converting the embedded inner [CborDataItem] into [T].
         * @return [KeepRaw] holding the decoded inner value and exact inner CBOR bytes.
         * @throws CborException If the leading item is malformed, is not a valid Tag 24 byte string for [era], exceeds limits, or [decoder] fails.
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
         *
         * When [era] is [CardanoEra.CONWAY], indefinite-length (chunked) Tag 24 byte strings are rejected.
         *
         * @param T Decoded inner domain value type.
         * @param bytes CBOR bytes starting with a Tag 24 item.
         * @param config Custom CBOR decoder configuration.
         * @param era Cardano era controlling Conway definite-length Tag 24 validation.
         * @param maxMessageBytes Maximum permitted outer and inner payload length in bytes (must be `>= 0`).
         * @param decoder Decoder converting the embedded inner [CborDataItem] into [T].
         * @return [KeepRaw] holding the decoded inner value and exact inner CBOR bytes.
         * @throws IllegalArgumentException If [maxMessageBytes] is negative.
         * @throws CborException If the leading item is malformed, is not a valid Tag 24 byte string for [era], exceeds [maxMessageBytes] or nesting depth, or [decoder] fails.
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
         * Decodes the first CBOR Tag 24 (`#6.24(bstr .cbor T)`) item from [buffer], retaining the inner CBOR bytes.
         *
         * Advances `buffer.position()` past the consumed Tag 24 item on success and restores `buffer.position()`
         * to its pre-call value on any failure. When [era] is [CardanoEra.CONWAY], indefinite-length Tag 24
         * byte strings are rejected.
         *
         * @param T Decoded inner domain value type.
         * @param buffer Readable buffer starting with a Tag 24 CBOR item.
         * @param era Cardano era supplying decoder rules and Conway definite-length Tag 24 enforcement.
         * @param decoder Decoder converting the embedded inner [CborDataItem] into [T].
         * @return [KeepRaw] holding the decoded inner value and exact inner CBOR bytes.
         * @throws CborException If the leading item is malformed, is not a valid Tag 24 byte string for [era], exceeds limits, or [decoder] fails.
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
         * and [maxMessageBytes], retaining the inner CBOR bytes.
         *
         * Advances `buffer.position()` past the consumed Tag 24 item on success and restores `buffer.position()`
         * to its pre-call value on any failure. When [era] is [CardanoEra.CONWAY], indefinite-length Tag 24
         * byte strings are rejected.
         *
         * @param T Decoded inner domain value type.
         * @param buffer Readable buffer starting with a Tag 24 CBOR item.
         * @param config Custom CBOR decoder configuration.
         * @param era Cardano era controlling Conway definite-length Tag 24 validation.
         * @param maxMessageBytes Maximum permitted outer and inner payload length in bytes (must be `>= 0`).
         * @param decoder Decoder converting the embedded inner [CborDataItem] into [T].
         * @return [KeepRaw] holding the decoded inner value and exact inner CBOR bytes.
         * @throws IllegalArgumentException If [maxMessageBytes] is negative.
         * @throws CborException If the leading item is malformed, is not a valid Tag 24 byte string for [era], exceeds [maxMessageBytes] or `Int.MAX_VALUE`, or [decoder] fails.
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
         *
         * When [era] is [CardanoEra.CONWAY], indefinite-length (chunked) Tag 24 byte strings are rejected.
         *
         * @param T Decoded inner domain value type.
         * @param item Parsed [CborByteString] tagged with [CborTag.ENCODED_CBOR].
         * @param era Cardano era supplying decoder rules and Conway definite-length Tag 24 enforcement.
         * @param decoder Decoder converting the embedded inner [CborDataItem] into [T].
         * @return [KeepRaw] holding the decoded inner value and exact inner CBOR bytes.
         * @throws CborException If [item] is not a valid Tag 24 byte string for [era], its inner CBOR is malformed or exceeds limits, or [decoder] fails.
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
         * [maxMessageBytes], retaining the inner CBOR byte-string payload.
         *
         * When [era] is [CardanoEra.CONWAY], indefinite-length (chunked) Tag 24 byte strings are rejected.
         *
         * @param T Decoded inner domain value type.
         * @param item Parsed [CborByteString] tagged with [CborTag.ENCODED_CBOR].
         * @param config Custom CBOR decoder configuration for decoding the embedded payload.
         * @param era Cardano era controlling Conway definite-length Tag 24 validation.
         * @param maxMessageBytes Maximum permitted embedded payload length in bytes (must be `>= 0`).
         * @param decoder Decoder converting the embedded inner [CborDataItem] into [T].
         * @return [KeepRaw] holding the decoded inner value and exact inner CBOR bytes.
         * @throws IllegalArgumentException If [maxMessageBytes] is negative.
         * @throws CborException If [item] is not a valid Tag 24 byte string for [era], exceeds [maxMessageBytes] or `Int.MAX_VALUE`, fails to decode, or [decoder] fails.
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
         * Constructs a [KeepRaw] from an in-memory [value] by encoding it with [era]'s
         * [CborEncoderConfig][technology.westberg.kotlinx.cbor.CborEncoderConfig].
         *
         * @param T Domain value type.
         * @param value In-memory value to wrap and encode.
         * @param era Cardano era supplying the [CborEncoderConfig][technology.westberg.kotlinx.cbor.CborEncoderConfig] (defaults to [CardanoEra.CONWAY]).
         * @param encoder Encoder converting [value] into a [CborDataItem].
         * @return [KeepRaw] holding [value] and its encoded CBOR bytes.
         * @throws CborException If [encoder] or CBOR serialization fails.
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
         * Wraps [value] with an explicit known [rawBytes] CBOR representation without re-decoding or validating [rawBytes].
         *
         * @param T Domain value type.
         * @param value Domain value to associate with [rawBytes].
         * @param rawBytes Known CBOR wire bytes (defensively copied).
         * @return [KeepRaw] holding [value] and a copy of [rawBytes].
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
