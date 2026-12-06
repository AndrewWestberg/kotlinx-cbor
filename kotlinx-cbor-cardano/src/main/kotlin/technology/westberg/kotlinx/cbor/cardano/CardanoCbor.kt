package technology.westberg.kotlinx.cbor.cardano

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborCodec
import technology.westberg.kotlinx.cbor.CborDecodeResult
import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborEncoderConfig
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborBignum
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborRational

/**
 * Era-configured Cardano CBOR codec combining [Cbor] with [CardanoEra] rules, custom
 * [CborDecoderConfig] and [CborEncoderConfig] overrides, [maxMessageBytes] enforcement, and symmetric
 * [ByteArray] and [LongByteBuffer] domain helpers for [PlutusData], [KeepRaw], [CborSet],
 * [CborOrderedMap], [CborRational], [UnitInterval], [NonNegativeInterval], and [PositiveInterval].
 *
 * Note that [encode] enforces [maxMessageBytes] on encoded output, whereas [encodeToByteArray] and the
 * typed `encode*` helpers do not enforce [maxMessageBytes] on output.
 *
 * @constructor Creates an era-configured Cardano CBOR codec instance.
 * @property era Cardano ledger era supplying default codec configs, set/interval rules, and Tag `24` behavior.
 * @property decoderConfig Base CBOR decoder configuration (further constrained by [maxMessageBytes]).
 * @property encoderConfig CBOR encoder configuration applied to encoded items.
 * @property maxMessageBytes Maximum permitted CBOR message size in bytes for decoding and [encode] (must be `>= 0`).
 * @throws IllegalArgumentException If [maxMessageBytes] is negative.
 */
public class CardanoCbor
    @JvmOverloads
    constructor(
        public val era: CardanoEra = CardanoEra.CONWAY,
        public val decoderConfig: CborDecoderConfig = era.decoderConfig,
        public val encoderConfig: CborEncoderConfig = era.encoderConfig,
        public val maxMessageBytes: Long = decoderConfig.streamConstraints.maxDocumentBytes,
    ) {
        private val effectiveDecoderConfig: CborDecoderConfig =
            KeepRaw.constrainMaxMessageBytes(decoderConfig, maxMessageBytes)
        private val usesEraDefaultDecoderPolicy: Boolean = decoderConfig === era.decoderConfig
        private val strictNoDupDecoderConfig: CborDecoderConfig =
            effectiveDecoderConfig.copy(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT)
        private val cbor: CborCodec = Cbor(effectiveDecoderConfig, encoderConfig)

        private fun checkPayloadSize(bytes: ByteArray) {
            if (bytes.size.toLong() > maxMessageBytes) {
                throw CborException("CBOR payload length (${bytes.size} bytes) exceeds maxMessageBytes ($maxMessageBytes)")
            }
        }

        private fun checkPayloadSize(buffer: LongByteBuffer) {
            buffer.validateCursorBounds()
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
            return buffer.put(encoded, 0, encoded.size)
        }

        // --- Core CborDataItem decode / encode ---

        /**
         * Decodes a complete [CborDataItem] from [bytes], rejecting trailing bytes and payloads exceeding [maxMessageBytes].
         *
         * @param bytes Complete CBOR payload bytes.
         * @return Decoded [CborDataItem].
         * @throws CborException If [bytes] exceeds [maxMessageBytes], is malformed, or contains trailing bytes.
         */
        @Throws(CborException::class)
        public fun decodeFull(bytes: ByteArray): CborDataItem {
            checkPayloadSize(bytes)
            return cbor.decodeFull(bytes)
        }

        /**
         * Decodes a complete [CborDataItem] from [buffer], advancing `buffer.position()` to `buffer.limit()`.
         *
         * @param buffer Readable buffer containing a complete CBOR payload.
         * @return Decoded [CborDataItem].
         * @throws CborException If remaining bytes exceed [maxMessageBytes], the payload is malformed, or trailing bytes exist.
         */
        @Throws(CborException::class)
        public fun decodeFull(buffer: LongByteBuffer): CborDataItem {
            checkPayloadSize(buffer)
            return cbor.decodeFull(buffer)
        }

        /**
         * Decodes the first [CborDataItem] from [bytes], ignoring trailing bytes while enforcing [maxMessageBytes] on the consumed item.
         *
         * @param bytes CBOR bytes starting with an item to decode.
         * @return [CborDecodeResult] containing the decoded item and consumed byte count.
         * @throws CborException If the leading item is malformed or exceeds [maxMessageBytes].
         */
        @Throws(CborException::class)
        public fun decodeFirst(bytes: ByteArray): CborDecodeResult {
            val result = cbor.decodeFirst(bytes)
            if (result.bytesConsumed > maxMessageBytes) {
                throw CborException("CBOR item length (${result.bytesConsumed} bytes) exceeds maxMessageBytes ($maxMessageBytes)")
            }
            return result
        }

        /**
         * Decodes the first [CborDataItem] from [buffer], advancing `buffer.position()` past the consumed item.
         *
         * If the consumed byte length exceeds [maxMessageBytes], `buffer.position()` is restored before throwing.
         *
         * @param buffer Readable buffer starting with a CBOR item.
         * @return Decoded [CborDataItem].
         * @throws CborException If the leading item is malformed or exceeds [maxMessageBytes].
         */
        @Throws(CborException::class)
        public fun decodeFirst(buffer: LongByteBuffer): CborDataItem {
            buffer.validateCursorBounds()
            val startPos = buffer.position()
            val item = cbor.decodeFirst(buffer)
            val consumed = buffer.position() - startPos
            if (consumed > maxMessageBytes) {
                buffer.position(startPos)
                throw CborException("CBOR item length ($consumed bytes) exceeds maxMessageBytes ($maxMessageBytes)")
            }
            return item
        }

        /**
         * Decodes an RFC 8742 CBOR sequence of zero or more items from [bytes].
         *
         * @param bytes Concatenated CBOR sequence payload.
         * @return Ordered list of decoded [CborDataItem] elements.
         * @throws CborException If [bytes] exceeds [maxMessageBytes] or contains malformed CBOR.
         */
        @Throws(CborException::class)
        public fun decodeSequence(bytes: ByteArray): List<CborDataItem> {
            checkPayloadSize(bytes)
            return cbor.decodeSequence(bytes)
        }

        /**
         * Decodes an RFC 8742 CBOR sequence of zero or more items from [buffer], advancing `buffer.position()` to `buffer.limit()`.
         *
         * @param buffer Readable buffer containing a CBOR sequence payload.
         * @return Ordered list of decoded [CborDataItem] elements.
         * @throws CborException If remaining bytes exceed [maxMessageBytes] or the buffer contains malformed CBOR.
         */
        @Throws(CborException::class)
        public fun decodeSequence(buffer: LongByteBuffer): List<CborDataItem> {
            checkPayloadSize(buffer)
            return cbor.decodeSequence(buffer)
        }

        /**
         * Encodes [item] under [encoderConfig] into [buffer] while enforcing [maxMessageBytes] on the encoded output.
         *
         * If [buffer] is `null`, allocates and returns a new readable [LongByteBuffer]. If [buffer] is non-null,
         * appends the encoded bytes without flipping `buffer` (advancing `buffer.position()` while preserving
         * `buffer.limit()`). Unlike [encodeToByteArray] and the typed `encode*` helpers, this method enforces
         * [maxMessageBytes] on the encoded payload length.
         *
         * @param item CBOR data item to encode.
         * @param buffer Optional destination buffer to append to, or `null` to allocate a new readable buffer.
         * @return Destination [buffer] (with advanced position) or newly allocated readable [LongByteBuffer].
         * @throws CborException If encoding fails or the encoded output length exceeds [maxMessageBytes].
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun encode(
            item: CborDataItem,
            buffer: LongByteBuffer? = null,
        ): LongByteBuffer {
            if (buffer == null) {
                val out = cbor.encode(item)
                checkPayloadSize(out)
                return out
            }
            val startPos = buffer.position()
            val savedLimit = buffer.limit()
            cbor.encode(item, buffer)
            val endPos = buffer.limit()
            buffer.limit(savedLimit)
            buffer.position(endPos)
            val written = endPos - startPos
            if (written > maxMessageBytes) {
                throw CborException("CBOR payload length ($written bytes) exceeds maxMessageBytes ($maxMessageBytes)")
            }
            return buffer
        }

        /**
         * Encodes [item] to a byte array under [encoderConfig] without enforcing [maxMessageBytes] on output.
         *
         * @param item CBOR data item to encode.
         * @return Encoded CBOR byte array.
         * @throws CborException If encoding fails.
         */
        @Throws(CborException::class)
        public fun encodeToByteArray(item: CborDataItem): ByteArray = cbor.encodeToByteArray(item)

        // --- PlutusData ---

        /**
         * Decodes a complete [PlutusData] payload from [bytes] under this codec's decoder config and [maxMessageBytes].
         *
         * @param bytes Complete CBOR-encoded [PlutusData] payload.
         * @return Decoded [PlutusData] AST retaining container wire forms.
         * @throws CborException If [bytes] exceeds [maxMessageBytes], is malformed, has trailing bytes, or violates Plutus CBOR constraints.
         */
        @Throws(CborException::class)
        public fun decodePlutusData(bytes: ByteArray): PlutusData =
            PlutusData.decode(bytes, effectiveDecoderConfig, era, maxMessageBytes)

        /**
         * Decodes a complete [PlutusData] payload from [buffer] under this codec's decoder config and [maxMessageBytes].
         *
         * Advances `buffer.position()` to `buffer.limit()` on success and restores the cursor on failure.
         *
         * @param buffer Readable buffer containing a complete CBOR-encoded [PlutusData] payload.
         * @return Decoded [PlutusData] AST retaining container wire forms.
         * @throws CborException If remaining bytes exceed [maxMessageBytes], the payload is malformed or has trailing bytes, or Plutus CBOR constraints fail.
         */
        @Throws(CborException::class)
        public fun decodePlutusData(buffer: LongByteBuffer): PlutusData =
            PlutusData.decode(buffer, effectiveDecoderConfig, era, maxMessageBytes)

        /**
         * Decodes the first [PlutusData] item from [bytes], ignoring trailing bytes while enforcing [maxMessageBytes].
         *
         * @param bytes CBOR bytes starting with a [PlutusData] item.
         * @return Decoded [PlutusData] AST retaining container wire forms.
         * @throws CborException If the leading item exceeds [maxMessageBytes], is malformed, or violates Plutus CBOR constraints.
         */
        @Throws(CborException::class)
        public fun decodeFirstPlutusData(bytes: ByteArray): PlutusData =
            PlutusData.decodeFirst(bytes, effectiveDecoderConfig, era, maxMessageBytes)

        /**
         * Decodes the first [PlutusData] item from [buffer], advancing `buffer.position()` past the consumed item.
         *
         * Restores the cursor on failure and enforces [maxMessageBytes] on the consumed item.
         *
         * @param buffer Readable buffer starting with a [PlutusData] item.
         * @return Decoded [PlutusData] AST retaining container wire forms.
         * @throws CborException If the leading item exceeds [maxMessageBytes], is malformed, or violates Plutus CBOR constraints.
         */
        @Throws(CborException::class)
        public fun decodeFirstPlutusData(buffer: LongByteBuffer): PlutusData =
            PlutusData.decodeFirst(buffer, effectiveDecoderConfig, era, maxMessageBytes)

        /**
         * Encodes [data] into [buffer] (or a newly allocated readable [LongByteBuffer] when `null`), preserving
         * decoded container wire forms without enforcing [maxMessageBytes] on output.
         *
         * @param data [PlutusData] value to encode.
         * @param buffer Optional destination buffer to append to, or `null` to allocate a new readable buffer.
         * @return Destination [buffer] (with advanced position) or newly allocated readable [LongByteBuffer].
         * @throws CborException If [era] does not support Plutus or CBOR serialization fails.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun encodePlutusData(
            data: PlutusData,
            buffer: LongByteBuffer? = null,
        ): LongByteBuffer {
            PlutusData.requirePlutusEra(era)
            return data.encode(buffer)
        }

        /**
         * Encodes [data] into [buffer] (or a newly allocated readable [LongByteBuffer] when `null`) with
         * explicit container framing control, without enforcing [maxMessageBytes] on output.
         *
         * @param data [PlutusData] value to encode.
         * @param buffer Optional destination buffer to append to, or `null` to allocate a new readable buffer.
         * @param indefiniteNonEmptyLists When `true`, forces canonical Plutus Core indefinite lists; when `false`, forces definite containers.
         * @return Destination [buffer] (with advanced position) or newly allocated readable [LongByteBuffer].
         * @throws CborException If [era] does not support Plutus or CBOR serialization fails.
         */
        @Throws(CborException::class)
        public fun encodePlutusData(
            data: PlutusData,
            buffer: LongByteBuffer? = null,
            indefiniteNonEmptyLists: Boolean,
        ): LongByteBuffer {
            PlutusData.requirePlutusEra(era)
            return data.encode(buffer, indefiniteNonEmptyLists)
        }

        /**
         * Encodes [data] to a CBOR byte array preserving decoded container wire forms, without enforcing
         * [maxMessageBytes] on output.
         *
         * @param data [PlutusData] value to encode.
         * @return Encoded CBOR byte array.
         * @throws CborException If [era] does not support Plutus or CBOR serialization fails.
         */
        @Throws(CborException::class)
        public fun encodePlutusDataToByteArray(data: PlutusData): ByteArray {
            PlutusData.requirePlutusEra(era)
            return data.encodeToByteArray()
        }

        /**
         * Encodes [data] to a CBOR byte array with explicit container framing control, without enforcing
         * [maxMessageBytes] on output.
         *
         * @param data [PlutusData] value to encode.
         * @param indefiniteNonEmptyLists When `true`, forces canonical Plutus Core indefinite lists; when `false`, forces definite containers.
         * @return Encoded CBOR byte array.
         * @throws CborException If [era] does not support Plutus or CBOR serialization fails.
         */
        @Throws(CborException::class)
        public fun encodePlutusDataToByteArray(
            data: PlutusData,
            indefiniteNonEmptyLists: Boolean,
        ): ByteArray {
            PlutusData.requirePlutusEra(era)
            return data.encodeToByteArray(indefiniteNonEmptyLists)
        }

        // --- KeepRaw & Tag 24 ---

        /**
         * Decodes a complete CBOR item from [bytes] via [decoder] while retaining [bytes] verbatim in a [KeepRaw].
         *
         * @param T Decoded domain value type.
         * @param bytes Complete CBOR payload bytes.
         * @param decoder Decoder converting the parsed [CborDataItem] into [T].
         * @return [KeepRaw] holding the decoded value and retained wire bytes.
         * @throws CborException If [bytes] exceeds [maxMessageBytes], is malformed, has trailing bytes, or [decoder] fails.
         */
        @Throws(CborException::class)
        public fun <T> decodeKeepRaw(
            bytes: ByteArray,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> =
            KeepRaw.decodeFullInternal(
                bytes = bytes,
                config = effectiveDecoderConfig,
                maxMessageBytes = maxMessageBytes,
                eraOverride = era,
                eraDefaulted = usesEraDefaultDecoderPolicy,
                decoder = decoder,
            )

        /**
         * Decodes a complete CBOR item from [buffer] via [decoder] while retaining the exact consumed wire slice in a [KeepRaw].
         *
         * Advances `buffer.position()` to `buffer.limit()` on success and restores the cursor on failure.
         *
         * @param T Decoded domain value type.
         * @param buffer Readable buffer containing a complete CBOR payload.
         * @param decoder Decoder converting the parsed [CborDataItem] into [T].
         * @return [KeepRaw] holding the decoded value and retained wire bytes.
         * @throws CborException If remaining bytes exceed [maxMessageBytes] or `Int.MAX_VALUE`, the payload is malformed or has trailing bytes, or [decoder] fails.
         */
        @Throws(CborException::class)
        public fun <T> decodeKeepRaw(
            buffer: LongByteBuffer,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> =
            KeepRaw.decodeFullInternal(
                buffer = buffer,
                config = effectiveDecoderConfig,
                maxMessageBytes = maxMessageBytes,
                eraOverride = era,
                eraDefaulted = usesEraDefaultDecoderPolicy,
                decoder = decoder,
            )

        /**
         * Decodes the first CBOR item from [bytes] via [decoder] while retaining the consumed byte prefix in a [KeepRaw].
         *
         * Trailing bytes after the first item are ignored.
         *
         * @param T Decoded domain value type.
         * @param bytes CBOR bytes starting with an item to decode.
         * @param decoder Decoder converting the parsed [CborDataItem] into [T].
         * @return [KeepRaw] holding the decoded value and retained wire prefix.
         * @throws CborException If the leading item exceeds [maxMessageBytes] or `Int.MAX_VALUE`, is malformed, or [decoder] fails.
         */
        @Throws(CborException::class)
        public fun <T> decodeFirstKeepRaw(
            bytes: ByteArray,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> =
            KeepRaw.decodeFirstInternal(
                bytes = bytes,
                config = effectiveDecoderConfig,
                maxMessageBytes = maxMessageBytes,
                eraOverride = era,
                eraDefaulted = usesEraDefaultDecoderPolicy,
                decoder = decoder,
            )

        /**
         * Decodes the first CBOR item from [buffer] via [decoder] while retaining the consumed wire slice in a [KeepRaw].
         *
         * Advances `buffer.position()` past the consumed item on success and restores the cursor on failure.
         *
         * @param T Decoded domain value type.
         * @param buffer Readable buffer starting with a CBOR item.
         * @param decoder Decoder converting the parsed [CborDataItem] into [T].
         * @return [KeepRaw] holding the decoded value and retained wire slice.
         * @throws CborException If the leading item exceeds [maxMessageBytes] or `Int.MAX_VALUE`, is malformed, or [decoder] fails.
         */
        @Throws(CborException::class)
        public fun <T> decodeFirstKeepRaw(
            buffer: LongByteBuffer,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> =
            KeepRaw.decodeFirstInternal(
                buffer = buffer,
                config = effectiveDecoderConfig,
                maxMessageBytes = maxMessageBytes,
                eraOverride = era,
                eraDefaulted = usesEraDefaultDecoderPolicy,
                decoder = decoder,
            )

        /**
         * Decodes a complete CBOR Tag 24 (`#6.24(bstr .cbor T)`) embedded CBOR item from [bytes], retaining
         * the inner CBOR bytes in a [KeepRaw].
         *
         * When [era] is [CardanoEra.CONWAY], indefinite-length Tag 24 byte strings are rejected.
         *
         * @param T Decoded inner domain value type.
         * @param bytes Complete CBOR bytes encoding a Tag 24 item.
         * @param decoder Decoder converting the embedded inner [CborDataItem] into [T].
         * @return [KeepRaw] holding the decoded inner value and exact inner CBOR bytes.
         * @throws CborException If [bytes] exceeds [maxMessageBytes], is malformed, has trailing bytes, is not a valid Tag 24 item for [era], or [decoder] fails.
         */
        @Throws(CborException::class)
        public fun <T> decodeTag24(
            bytes: ByteArray,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> =
            KeepRaw.decodeTag24Internal(
                bytes = bytes,
                config = effectiveDecoderConfig,
                era = era,
                maxMessageBytes = maxMessageBytes,
                eraDefaulted = usesEraDefaultDecoderPolicy,
                decoder = decoder,
            )

        /**
         * Decodes a complete CBOR Tag 24 (`#6.24(bstr .cbor T)`) embedded CBOR item from [buffer], retaining
         * the inner CBOR bytes in a [KeepRaw].
         *
         * Advances `buffer.position()` to `buffer.limit()` on success and restores `buffer.position()` on failure.
         * When [era] is [CardanoEra.CONWAY], indefinite-length Tag 24 byte strings are rejected.
         *
         * @param T Decoded inner domain value type.
         * @param buffer Readable buffer containing a complete Tag 24 item.
         * @param decoder Decoder converting the embedded inner [CborDataItem] into [T].
         * @return [KeepRaw] holding the decoded inner value and exact inner CBOR bytes.
         * @throws CborException If remaining bytes exceed [maxMessageBytes], the payload is malformed or has trailing bytes, is not a valid Tag 24 item for [era], or [decoder] fails.
         */
        @Throws(CborException::class)
        public fun <T> decodeTag24(
            buffer: LongByteBuffer,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> =
            KeepRaw.decodeTag24Internal(
                buffer = buffer,
                config = effectiveDecoderConfig,
                era = era,
                maxMessageBytes = maxMessageBytes,
                eraDefaulted = usesEraDefaultDecoderPolicy,
                decoder = decoder,
            )

        /**
         * Decodes the first CBOR Tag 24 (`#6.24(bstr .cbor T)`) item from [bytes], ignoring trailing bytes and
         * retaining the inner CBOR bytes in a [KeepRaw].
         *
         * When [era] is [CardanoEra.CONWAY], indefinite-length Tag 24 byte strings are rejected.
         *
         * @param T Decoded inner domain value type.
         * @param bytes CBOR bytes starting with a Tag 24 item.
         * @param decoder Decoder converting the embedded inner [CborDataItem] into [T].
         * @return [KeepRaw] holding the decoded inner value and exact inner CBOR bytes.
         * @throws CborException If the leading item exceeds [maxMessageBytes], is malformed, is not a valid Tag 24 item for [era], or [decoder] fails.
         */
        @Throws(CborException::class)
        public fun <T> decodeFirstTag24(
            bytes: ByteArray,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> =
            KeepRaw.decodeFirstTag24Internal(
                bytes = bytes,
                config = effectiveDecoderConfig,
                era = era,
                maxMessageBytes = maxMessageBytes,
                eraDefaulted = usesEraDefaultDecoderPolicy,
                decoder = decoder,
            )

        /**
         * Decodes the first CBOR Tag 24 (`#6.24(bstr .cbor T)`) item from [buffer], advancing `buffer.position()`
         * past the consumed item and retaining the inner CBOR bytes in a [KeepRaw].
         *
         * Restores `buffer.position()` on failure. When [era] is [CardanoEra.CONWAY], indefinite-length Tag 24
         * byte strings are rejected.
         *
         * @param T Decoded inner domain value type.
         * @param buffer Readable buffer starting with a Tag 24 item.
         * @param decoder Decoder converting the embedded inner [CborDataItem] into [T].
         * @return [KeepRaw] holding the decoded inner value and exact inner CBOR bytes.
         * @throws CborException If the leading item exceeds [maxMessageBytes], is malformed, is not a valid Tag 24 item for [era], or [decoder] fails.
         */
        @Throws(CborException::class)
        public fun <T> decodeFirstTag24(
            buffer: LongByteBuffer,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> =
            KeepRaw.decodeFirstTag24Internal(
                buffer = buffer,
                config = effectiveDecoderConfig,
                era = era,
                maxMessageBytes = maxMessageBytes,
                eraDefaulted = usesEraDefaultDecoderPolicy,
                decoder = decoder,
            )

        /**
         * Decodes a parsed CBOR Tag 24 (`#6.24(bstr .cbor T)`) embedded CBOR item, retaining the exact inner
         * CBOR bytes in a [KeepRaw].
         *
         * @param T Decoded inner domain value type.
         * @param item Parsed [CborDataItem] tagged with CBOR Tag 24 (`#6.24`).
         * @param decoder Decoder converting the embedded inner [CborDataItem] into [T].
         * @return [KeepRaw] holding the decoded inner value and exact inner CBOR bytes.
         * @throws CborException If [item] is not a valid Tag 24 byte string for [era], exceeds [maxMessageBytes], or [decoder] fails.
         */
        @Throws(CborException::class)
        public fun <T> decodeEmbeddedTag24(
            item: CborDataItem,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> =
            KeepRaw.decodeEmbeddedTag24Internal(
                item = item,
                config = effectiveDecoderConfig,
                era = era,
                maxMessageBytes = maxMessageBytes,
                eraDefaulted = usesEraDefaultDecoderPolicy,
                decoder = decoder,
            )

        /**
         * Streams a complete CBOR Tag 24 (`#6.24(bstr .cbor plutus_data)`) item from [bytes] directly into
         * [PlutusData] via [PlutusData.readFromBlocking], retaining the inner CBOR bytes in [KeepRaw].
         *
         * @param bytes Complete CBOR bytes encoding a Tag 24 [PlutusData] item.
         * @return [KeepRaw] holding the streamed [PlutusData] value and exact inner CBOR bytes.
         * @throws CborException If [bytes] exceeds [maxMessageBytes], is malformed, has trailing bytes, is not a valid Tag 24 item for [era], or violates Plutus CBOR rules.
         */
        @Throws(CborException::class)
        public fun decodeTag24PlutusData(bytes: ByteArray): KeepRaw<PlutusData> =
            PlutusData.decodeTag24(bytes, effectiveDecoderConfig, era, maxMessageBytes)

        /**
         * Streams a complete CBOR Tag 24 (`#6.24(bstr .cbor plutus_data)`) item from [buffer] directly into
         * [PlutusData] via [PlutusData.readFromBlocking], advancing `buffer.position()` to `buffer.limit()`.
         *
         * Restores `buffer.position()` on failure.
         *
         * @param buffer Readable buffer containing a complete Tag 24 [PlutusData] item.
         * @return [KeepRaw] holding the streamed [PlutusData] value and exact inner CBOR bytes.
         * @throws CborException If remaining bytes exceed [maxMessageBytes], the payload is malformed or has trailing bytes, is not a valid Tag 24 item for [era], or violates Plutus CBOR rules.
         */
        @Throws(CborException::class)
        public fun decodeTag24PlutusData(buffer: LongByteBuffer): KeepRaw<PlutusData> =
            PlutusData.decodeTag24(buffer, effectiveDecoderConfig, era, maxMessageBytes)

        /**
         * Streams the first CBOR Tag 24 (`#6.24(bstr .cbor plutus_data)`) item from [bytes] via
         * [PlutusData.readFromBlocking], ignoring trailing bytes and retaining the inner CBOR bytes in [KeepRaw].
         *
         * @param bytes CBOR bytes starting with a Tag 24 [PlutusData] item.
         * @return [KeepRaw] holding the streamed [PlutusData] value and exact inner CBOR bytes.
         * @throws CborException If the leading item exceeds [maxMessageBytes], is malformed, is not a valid Tag 24 item for [era], or violates Plutus CBOR rules.
         */
        @Throws(CborException::class)
        public fun decodeFirstTag24PlutusData(bytes: ByteArray): KeepRaw<PlutusData> =
            PlutusData.decodeFirstTag24(bytes, effectiveDecoderConfig, era, maxMessageBytes)

        /**
         * Streams the first CBOR Tag 24 (`#6.24(bstr .cbor plutus_data)`) item from [buffer] via
         * [PlutusData.readFromBlocking], advancing `buffer.position()` past the consumed item.
         *
         * Restores `buffer.position()` on failure.
         *
         * @param buffer Readable buffer starting with a Tag 24 [PlutusData] item.
         * @return [KeepRaw] holding the streamed [PlutusData] value and exact inner CBOR bytes.
         * @throws CborException If the leading item exceeds [maxMessageBytes], is malformed, is not a valid Tag 24 item for [era], or violates Plutus CBOR rules.
         */
        @Throws(CborException::class)
        public fun decodeFirstTag24PlutusData(buffer: LongByteBuffer): KeepRaw<PlutusData> =
            PlutusData.decodeFirstTag24(buffer, effectiveDecoderConfig, era, maxMessageBytes)

        /**
         * Streams a parsed CBOR Tag 24 (`#6.24(bstr .cbor plutus_data)`) item directly into [PlutusData] via
         * [PlutusData.readFromBlocking], retaining the inner CBOR bytes in [KeepRaw].
         *
         * @param item Parsed [CborDataItem] tagged with CBOR Tag 24 (`#6.24`).
         * @return [KeepRaw] holding the streamed [PlutusData] value and exact inner CBOR bytes.
         * @throws CborException If [item] is not a valid Tag 24 byte string for [era], exceeds [maxMessageBytes], or violates Plutus CBOR rules.
         */
        @Throws(CborException::class)
        public fun decodeEmbeddedTag24PlutusData(item: CborDataItem): KeepRaw<PlutusData> =
            PlutusData.decodeEmbeddedTag24(item, effectiveDecoderConfig, era, maxMessageBytes)

        /**
         * Appends the verbatim retained wire bytes of [item] into [buffer] without flipping its cursor
         * (or allocates a new readable [LongByteBuffer] when `null`), without enforcing [maxMessageBytes] on output.
         *
         * @param item [KeepRaw] wrapper whose retained wire bytes are written verbatim.
         * @param buffer Optional destination buffer to append to, or `null` to allocate a new readable buffer.
         * @return Destination [buffer] (with advanced position) or newly allocated readable [LongByteBuffer].
         * @throws CborException If [buffer] has invalid cursor bounds or insufficient remaining space.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun encodeKeepRaw(
            item: KeepRaw<*>,
            buffer: LongByteBuffer? = null,
        ): LongByteBuffer = item.encode(buffer)

        /**
         * Returns a defensive copy of the verbatim retained wire bytes of [item], without enforcing
         * [maxMessageBytes] on output.
         *
         * @param item [KeepRaw] wrapper whose retained wire bytes are returned.
         * @return Retained CBOR wire bytes.
         */
        public fun encodeKeepRawToByteArray(item: KeepRaw<*>): ByteArray = item.encodeToByteArray()

        /**
         * Encodes [item] wrapped in CBOR Tag 24 (`#6.24(bstr .cbor T)`) into [buffer] (or a new readable
         * [LongByteBuffer] when `null`), without enforcing [maxMessageBytes] on output.
         *
         * @param item [KeepRaw] wrapper whose retained wire bytes are wrapped in Tag 24.
         * @param buffer Optional destination buffer to append to, or `null` to allocate a new readable buffer.
         * @return Destination [buffer] (with advanced position) or newly allocated readable [LongByteBuffer].
         * @throws CborException If CBOR serialization fails.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun encodeTag24(
            item: KeepRaw<*>,
            buffer: LongByteBuffer? = null,
        ): LongByteBuffer = appendOrWrap(buffer, encodeTag24ToByteArray(item))

        /**
         * Encodes [rawCborBytes] wrapped in CBOR Tag 24 (`#6.24(bstr .cbor T)`) into [buffer] (or a new readable
         * [LongByteBuffer] when `null`), without enforcing [maxMessageBytes] on output.
         *
         * @param rawCborBytes Raw CBOR payload bytes to wrap in Tag 24.
         * @param buffer Optional destination buffer to append to, or `null` to allocate a new readable buffer.
         * @return Destination [buffer] (with advanced position) or newly allocated readable [LongByteBuffer].
         * @throws CborException If CBOR serialization fails.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun encodeTag24(
            rawCborBytes: ByteArray,
            buffer: LongByteBuffer? = null,
        ): LongByteBuffer = appendOrWrap(buffer, encodeTag24ToByteArray(rawCborBytes))

        /**
         * Encodes [item] wrapped in CBOR Tag 24 (`#6.24(bstr .cbor T)`) to a byte array, without enforcing
         * [maxMessageBytes] on output.
         *
         * @param item [KeepRaw] wrapper whose retained wire bytes are wrapped in Tag 24.
         * @return Encoded Tag 24 CBOR byte array.
         * @throws CborException If CBOR serialization fails.
         */
        @Throws(CborException::class)
        public fun encodeTag24ToByteArray(item: KeepRaw<*>): ByteArray = encodeToByteArray(item.toEmbeddedCborTag24())

        /**
         * Encodes [rawCborBytes] wrapped in CBOR Tag 24 (`#6.24(bstr .cbor T)`) to a byte array, without
         * enforcing [maxMessageBytes] on output.
         *
         * @param rawCborBytes Raw CBOR payload bytes to wrap in Tag 24.
         * @return Encoded Tag 24 CBOR byte array.
         * @throws CborException If CBOR serialization fails.
         */
        @Throws(CborException::class)
        public fun encodeTag24ToByteArray(rawCborBytes: ByteArray): ByteArray = encodeToByteArray(KeepRaw.encodeTag24(rawCborBytes))

        // --- CborSet ---

        /**
         * Decodes a complete [CborSet] from [bytes] under [era] set validation rules and [maxMessageBytes].
         *
         * @param T Decoded element type.
         * @param bytes Complete CBOR-encoded set payload.
         * @param nonEmpty When `true`, rejects an empty set to match CDDL `[+ T]`.
         * @param elementDecoder Decoder mapping each CBOR element item to [T].
         * @return Decoded [CborSet] preserving wire element order and Tag `258` presence.
         * @throws CborException If [bytes] exceeds [maxMessageBytes], is malformed, has trailing bytes, violates [era] set rules, or is empty when [nonEmpty] is `true`.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decodeSet(
            bytes: ByteArray,
            nonEmpty: Boolean = false,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = CborSet.decodeFullInternal(bytes, effectiveDecoderConfig, era, maxMessageBytes, nonEmpty, elementDecoder)

        /**
         * Decodes a complete [CborSet] from [buffer] under [era] set validation rules and [maxMessageBytes],
         * advancing `buffer.position()` to `buffer.limit()`.
         *
         * @param T Decoded element type.
         * @param buffer Readable buffer containing a complete CBOR-encoded set payload.
         * @param nonEmpty When `true`, rejects an empty set to match CDDL `[+ T]`.
         * @param elementDecoder Decoder mapping each CBOR element item to [T].
         * @return Decoded [CborSet] preserving wire element order and Tag `258` presence.
         * @throws CborException If remaining bytes exceed [maxMessageBytes], the payload is malformed or has trailing bytes, violates [era] set rules, or is empty when [nonEmpty] is `true`.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decodeSet(
            buffer: LongByteBuffer,
            nonEmpty: Boolean = false,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = CborSet.decodeFullInternal(buffer, effectiveDecoderConfig, era, maxMessageBytes, nonEmpty, elementDecoder)

        /**
         * Decodes a complete non-empty [CborSet] (`[+ T]`) from [bytes] under [era] set validation rules.
         *
         * @param T Decoded element type.
         * @param bytes Complete CBOR-encoded non-empty set payload.
         * @param elementDecoder Decoder mapping each CBOR element item to [T].
         * @return Decoded non-empty [CborSet].
         * @throws CborException If [bytes] exceeds [maxMessageBytes], is malformed, has trailing bytes, is empty, or violates [era] set rules.
         */
        @Throws(CborException::class)
        public fun <T> decodeNonEmptySet(
            bytes: ByteArray,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = decodeSet(bytes, nonEmpty = true, elementDecoder = elementDecoder)

        /**
         * Decodes a complete non-empty [CborSet] (`[+ T]`) from [buffer] under [era] set validation rules,
         * advancing `buffer.position()` to `buffer.limit()`.
         *
         * @param T Decoded element type.
         * @param buffer Readable buffer containing a complete CBOR-encoded non-empty set payload.
         * @param elementDecoder Decoder mapping each CBOR element item to [T].
         * @return Decoded non-empty [CborSet].
         * @throws CborException If remaining bytes exceed [maxMessageBytes], the payload is malformed or has trailing bytes, is empty, or violates [era] set rules.
         */
        @Throws(CborException::class)
        public fun <T> decodeNonEmptySet(
            buffer: LongByteBuffer,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = decodeSet(buffer, nonEmpty = true, elementDecoder = elementDecoder)

        /**
         * Decodes the first [CborSet] from [bytes] under [era] set validation rules, ignoring trailing bytes.
         *
         * @param T Decoded element type.
         * @param bytes CBOR bytes starting with a set payload.
         * @param nonEmpty When `true`, rejects an empty set to match CDDL `[+ T]`.
         * @param elementDecoder Decoder mapping each CBOR element item to [T].
         * @return Decoded [CborSet].
         * @throws CborException If the leading item exceeds [maxMessageBytes], is malformed, violates [era] set rules, or is empty when [nonEmpty] is `true`.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decodeFirstSet(
            bytes: ByteArray,
            nonEmpty: Boolean = false,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = CborSet.decodeFirstInternal(bytes, effectiveDecoderConfig, era, maxMessageBytes, nonEmpty, elementDecoder)

        /**
         * Decodes the first [CborSet] from [buffer] under [era] set validation rules, advancing `buffer.position()`
         * past the consumed item.
         *
         * @param T Decoded element type.
         * @param buffer Readable buffer starting with a set payload.
         * @param nonEmpty When `true`, rejects an empty set to match CDDL `[+ T]`.
         * @param elementDecoder Decoder mapping each CBOR element item to [T].
         * @return Decoded [CborSet].
         * @throws CborException If the leading item exceeds [maxMessageBytes], is malformed, violates [era] set rules, or is empty when [nonEmpty] is `true`.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> decodeFirstSet(
            buffer: LongByteBuffer,
            nonEmpty: Boolean = false,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = CborSet.decodeFirstInternal(buffer, effectiveDecoderConfig, era, maxMessageBytes, nonEmpty, elementDecoder)

        /**
         * Decodes the first non-empty [CborSet] (`[+ T]`) from [bytes] under [era] set validation rules,
         * ignoring trailing bytes.
         *
         * @param T Decoded element type.
         * @param bytes CBOR bytes starting with a non-empty set payload.
         * @param elementDecoder Decoder mapping each CBOR element item to [T].
         * @return Decoded non-empty [CborSet].
         * @throws CborException If the leading item exceeds [maxMessageBytes], is malformed, is empty, or violates [era] set rules.
         */
        @Throws(CborException::class)
        public fun <T> decodeFirstNonEmptySet(
            bytes: ByteArray,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = decodeFirstSet(bytes, nonEmpty = true, elementDecoder = elementDecoder)

        /**
         * Decodes the first non-empty [CborSet] (`[+ T]`) from [buffer] under [era] set validation rules,
         * advancing `buffer.position()` past the consumed item.
         *
         * @param T Decoded element type.
         * @param buffer Readable buffer starting with a non-empty set payload.
         * @param elementDecoder Decoder mapping each CBOR element item to [T].
         * @return Decoded non-empty [CborSet].
         * @throws CborException If the leading item exceeds [maxMessageBytes], is malformed, is empty, or violates [era] set rules.
         */
        @Throws(CborException::class)
        public fun <T> decodeFirstNonEmptySet(
            buffer: LongByteBuffer,
            elementDecoder: CborItemDecoder<T>,
        ): CborSet<T> = decodeFirstSet(buffer, nonEmpty = true, elementDecoder = elementDecoder)

        /**
         * Encodes [set] under [era] framing and [encoderConfig] into [buffer] (or a newly allocated readable
         * [LongByteBuffer] when `null`), without enforcing [maxMessageBytes] on output.
         *
         * @param T Set element type.
         * @param set [CborSet] to encode.
         * @param buffer Optional destination buffer to append to, or `null` to allocate a new readable buffer.
         * @param includeTag258 Whether to prefix the array with CBOR Tag `258` (`#6.258`).
         * @param elementEncoder Encoder mapping each element of type [T] to a [CborDataItem].
         * @return Destination [buffer] (with advanced position) or newly allocated readable [LongByteBuffer].
         * @throws CborException If encoding any element or serializing the CBOR array fails.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> encodeSet(
            set: CborSet<T>,
            buffer: LongByteBuffer? = null,
            includeTag258: Boolean = era.encodeSetTag258,
            elementEncoder: CborItemEncoder<T>,
        ): LongByteBuffer = appendOrWrap(buffer, encodeSetToByteArray(set, includeTag258, elementEncoder))

        /**
         * Encodes [set] under [era] framing and [encoderConfig] to a CBOR byte array, without enforcing
         * [maxMessageBytes] on output.
         *
         * @param T Set element type.
         * @param set [CborSet] to encode.
         * @param includeTag258 Whether to prefix the array with CBOR Tag `258` (`#6.258`).
         * @param elementEncoder Encoder mapping each element of type [T] to a [CborDataItem].
         * @return Encoded CBOR byte array.
         * @throws CborException If encoding any element or serializing the CBOR array fails.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun <T> encodeSetToByteArray(
            set: CborSet<T>,
            includeTag258: Boolean = era.encodeSetTag258,
            elementEncoder: CborItemEncoder<T>,
        ): ByteArray = encodeToByteArray(set.toDataItem(era, includeTag258, elementEncoder))

        // --- CborOrderedMap ---

        /**
         * Decodes a complete untagged [CborOrderedMap] from [bytes], always enforcing [DuplicateMapKeyPolicy.REJECT]
         * regardless of [decoderConfig]'s duplicate map key policy.
         *
         * @param K Decoded key type.
         * @param V Decoded value type.
         * @param bytes Complete CBOR-encoded map payload.
         * @param nonEmpty When `true`, rejects an empty map to match CDDL `{+ K => V}`.
         * @param keyDecoder Decoder mapping each CBOR key item to [K].
         * @param valueDecoder Decoder mapping each CBOR value item to [V].
         * @return Decoded [CborOrderedMap] preserving wire entry order.
         * @throws CborException If [bytes] exceeds [maxMessageBytes], is malformed, has trailing bytes, is tagged or not a map, contains duplicate keys, or is empty when [nonEmpty] is `true`.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun <K, V> decodeOrderedMap(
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

        /**
         * Decodes a complete untagged [CborOrderedMap] from [buffer], advancing `buffer.position()` to `buffer.limit()`
         * and always enforcing [DuplicateMapKeyPolicy.REJECT] regardless of [decoderConfig].
         *
         * @param K Decoded key type.
         * @param V Decoded value type.
         * @param buffer Readable buffer containing a complete CBOR-encoded map payload.
         * @param nonEmpty When `true`, rejects an empty map to match CDDL `{+ K => V}`.
         * @param keyDecoder Decoder mapping each CBOR key item to [K].
         * @param valueDecoder Decoder mapping each CBOR value item to [V].
         * @return Decoded [CborOrderedMap] preserving wire entry order.
         * @throws CborException If remaining bytes exceed [maxMessageBytes], the payload is malformed or has trailing bytes, is tagged or not a map, contains duplicate keys, or is empty when [nonEmpty] is `true`.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun <K, V> decodeOrderedMap(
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

        /**
         * Decodes a complete non-empty untagged [CborOrderedMap] (`{+ K => V}`) from [bytes], always enforcing
         * [DuplicateMapKeyPolicy.REJECT].
         *
         * @param K Decoded key type.
         * @param V Decoded value type.
         * @param bytes Complete CBOR-encoded non-empty map payload.
         * @param keyDecoder Decoder mapping each CBOR key item to [K].
         * @param valueDecoder Decoder mapping each CBOR value item to [V].
         * @return Decoded non-empty [CborOrderedMap] preserving wire entry order.
         * @throws CborException If [bytes] exceeds [maxMessageBytes], is malformed, has trailing bytes, is empty, is tagged or not a map, or contains duplicate keys.
         */
        @Throws(CborException::class)
        public fun <K, V> decodeNonEmptyOrderedMap(
            bytes: ByteArray,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> = decodeOrderedMap(bytes, nonEmpty = true, keyDecoder = keyDecoder, valueDecoder = valueDecoder)

        /**
         * Decodes a complete non-empty untagged [CborOrderedMap] (`{+ K => V}`) from [buffer], advancing
         * `buffer.position()` to `buffer.limit()` and always enforcing [DuplicateMapKeyPolicy.REJECT].
         *
         * @param K Decoded key type.
         * @param V Decoded value type.
         * @param buffer Readable buffer containing a complete CBOR-encoded non-empty map payload.
         * @param keyDecoder Decoder mapping each CBOR key item to [K].
         * @param valueDecoder Decoder mapping each CBOR value item to [V].
         * @return Decoded non-empty [CborOrderedMap] preserving wire entry order.
         * @throws CborException If remaining bytes exceed [maxMessageBytes], the payload is malformed or has trailing bytes, is empty, is tagged or not a map, or contains duplicate keys.
         */
        @Throws(CborException::class)
        public fun <K, V> decodeNonEmptyOrderedMap(
            buffer: LongByteBuffer,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> = decodeOrderedMap(buffer, nonEmpty = true, keyDecoder = keyDecoder, valueDecoder = valueDecoder)

        /**
         * Decodes the first untagged [CborOrderedMap] from [bytes], ignoring trailing bytes and always enforcing
         * [DuplicateMapKeyPolicy.REJECT].
         *
         * @param K Decoded key type.
         * @param V Decoded value type.
         * @param bytes CBOR bytes starting with an untagged map.
         * @param nonEmpty When `true`, rejects an empty map to match CDDL `{+ K => V}`.
         * @param keyDecoder Decoder mapping each CBOR key item to [K].
         * @param valueDecoder Decoder mapping each CBOR value item to [V].
         * @return Decoded [CborOrderedMap] preserving wire entry order.
         * @throws CborException If the leading item exceeds [maxMessageBytes], is malformed, is tagged or not a map, contains duplicate keys, or is empty when [nonEmpty] is `true`.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun <K, V> decodeFirstOrderedMap(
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

        /**
         * Decodes the first untagged [CborOrderedMap] from [buffer], advancing `buffer.position()` past the
         * consumed item and always enforcing [DuplicateMapKeyPolicy.REJECT].
         *
         * Restores `buffer.position()` to its pre-call value on any failure.
         *
         * @param K Decoded key type.
         * @param V Decoded value type.
         * @param buffer Readable buffer starting with an untagged CBOR map.
         * @param nonEmpty When `true`, rejects an empty map to match CDDL `{+ K => V}`.
         * @param keyDecoder Decoder mapping each CBOR key item to [K].
         * @param valueDecoder Decoder mapping each CBOR value item to [V].
         * @return Decoded [CborOrderedMap] preserving wire entry order.
         * @throws CborException If the leading item exceeds [maxMessageBytes], is malformed, is tagged or not a map, contains duplicate keys, or is empty when [nonEmpty] is `true`.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun <K, V> decodeFirstOrderedMap(
            buffer: LongByteBuffer,
            nonEmpty: Boolean = false,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> {
            buffer.validateCursorBounds()
            val startPos = buffer.position()
            try {
                val item = Cbor.decodeFirst(buffer, strictNoDupDecoderConfig)
                val consumed = buffer.position() - startPos
                if (consumed > maxMessageBytes) {
                    throw CborException("CBOR item length ($consumed bytes) exceeds maxMessageBytes ($maxMessageBytes)")
                }
                return CborOrderedMap.fromVerifiedDataItem(item, nonEmpty, keyDecoder, valueDecoder)
            } catch (t: Throwable) {
                buffer.position(startPos)
                throw t
            }
        }

        /**
         * Decodes the first non-empty untagged [CborOrderedMap] (`{+ K => V}`) from [bytes], ignoring trailing
         * bytes and always enforcing [DuplicateMapKeyPolicy.REJECT].
         *
         * @param K Decoded key type.
         * @param V Decoded value type.
         * @param bytes CBOR bytes starting with a non-empty untagged map.
         * @param keyDecoder Decoder mapping each CBOR key item to [K].
         * @param valueDecoder Decoder mapping each CBOR value item to [V].
         * @return Decoded non-empty [CborOrderedMap] preserving wire entry order.
         * @throws CborException If the leading item exceeds [maxMessageBytes], is malformed, is empty, is tagged or not a map, or contains duplicate keys.
         */
        @Throws(CborException::class)
        public fun <K, V> decodeFirstNonEmptyOrderedMap(
            bytes: ByteArray,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> = decodeFirstOrderedMap(bytes, nonEmpty = true, keyDecoder = keyDecoder, valueDecoder = valueDecoder)

        /**
         * Decodes the first non-empty untagged [CborOrderedMap] (`{+ K => V}`) from [buffer], advancing
         * `buffer.position()` past the consumed item and always enforcing [DuplicateMapKeyPolicy.REJECT].
         *
         * Restores `buffer.position()` to its pre-call value on any failure.
         *
         * @param K Decoded key type.
         * @param V Decoded value type.
         * @param buffer Readable buffer starting with a non-empty untagged CBOR map.
         * @param keyDecoder Decoder mapping each CBOR key item to [K].
         * @param valueDecoder Decoder mapping each CBOR value item to [V].
         * @return Decoded non-empty [CborOrderedMap] preserving wire entry order.
         * @throws CborException If the leading item exceeds [maxMessageBytes], is malformed, is empty, is tagged or not a map, or contains duplicate keys.
         */
        @Throws(CborException::class)
        public fun <K, V> decodeFirstNonEmptyOrderedMap(
            buffer: LongByteBuffer,
            keyDecoder: CborItemDecoder<K>,
            valueDecoder: CborItemDecoder<V>,
        ): CborOrderedMap<K, V> = decodeFirstOrderedMap(buffer, nonEmpty = true, keyDecoder = keyDecoder, valueDecoder = valueDecoder)

        /**
         * Encodes [map] under [encoderConfig] into [buffer] (or a newly allocated readable [LongByteBuffer]
         * when `null`) while strictly preserving outer entry order, without enforcing [maxMessageBytes] on output.
         *
         * @param K Map key type.
         * @param V Map value type.
         * @param map [CborOrderedMap] to encode.
         * @param buffer Optional destination buffer to append to, or `null` to allocate a new readable buffer.
         * @param keyEncoder Encoder mapping each key of type [K] to a [CborDataItem].
         * @param valueEncoder Encoder mapping each value of type [V] to a [CborDataItem].
         * @return Destination [buffer] (with advanced position) or newly allocated readable [LongByteBuffer].
         * @throws CborException If encoding fails or two keys encode to duplicate CBOR items.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun <K, V> encodeOrderedMap(
            map: CborOrderedMap<K, V>,
            buffer: LongByteBuffer? = null,
            keyEncoder: CborItemEncoder<K>,
            valueEncoder: CborItemEncoder<V>,
        ): LongByteBuffer = appendOrWrap(buffer, encodeOrderedMapToByteArray(map, keyEncoder, valueEncoder))

        /**
         * Encodes [map] under [encoderConfig] to a CBOR byte array while strictly preserving outer entry order,
         * without enforcing [maxMessageBytes] on output.
         *
         * @param K Map key type.
         * @param V Map value type.
         * @param map [CborOrderedMap] to encode.
         * @param keyEncoder Encoder mapping each key of type [K] to a [CborDataItem].
         * @param valueEncoder Encoder mapping each value of type [V] to a [CborDataItem].
         * @return Encoded CBOR byte array.
         * @throws CborException If encoding fails or two keys encode to duplicate CBOR items.
         */
        @Throws(CborException::class)
        public fun <K, V> encodeOrderedMapToByteArray(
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

        /**
         * Decodes a complete CBOR Tag `30` [CborRational] from [bytes].
         *
         * Always rejects chunked (indefinite-length) arrays, and enforces minimal bignum encoding when [era]
         * is [CardanoEra.CONWAY] or newer or when [CborDecoderConfig.validateBignumTags] is `true`.
         *
         * @param bytes Complete CBOR-encoded Tag `30` rational payload.
         * @return Decoded [CborRational].
         * @throws CborException If [bytes] exceeds [maxMessageBytes], is malformed, has trailing bytes, uses a chunked array, or violates rational or Conway+ minimal-bignum constraints.
         */
        @Throws(CborException::class)
        public fun decodeRational(bytes: ByteArray): CborRational = parseDefiniteRational(decodeFull(bytes))

        /**
         * Decodes a complete CBOR Tag `30` [CborRational] from [buffer], advancing `buffer.position()` to `buffer.limit()`.
         *
         * Always rejects chunked (indefinite-length) arrays, and enforces minimal bignum encoding when [era]
         * is [CardanoEra.CONWAY] or newer or when [CborDecoderConfig.validateBignumTags] is `true`.
         *
         * @param buffer Readable buffer containing a complete CBOR-encoded Tag `30` rational payload.
         * @return Decoded [CborRational].
         * @throws CborException If remaining bytes exceed [maxMessageBytes], the payload is malformed or has trailing bytes, uses a chunked array, or violates rational or Conway+ minimal-bignum constraints.
         */
        @Throws(CborException::class)
        public fun decodeRational(buffer: LongByteBuffer): CborRational = parseDefiniteRational(decodeFull(buffer))

        /**
         * Decodes the first CBOR Tag `30` [CborRational] from [bytes], ignoring trailing bytes.
         *
         * Always rejects chunked (indefinite-length) arrays, and enforces minimal bignum encoding when [era]
         * is [CardanoEra.CONWAY] or newer or when [CborDecoderConfig.validateBignumTags] is `true`.
         *
         * @param bytes CBOR bytes starting with a Tag `30` rational item.
         * @return Decoded [CborRational].
         * @throws CborException If the leading item exceeds [maxMessageBytes], is malformed, uses a chunked array, or violates rational or Conway+ minimal-bignum constraints.
         */
        @Throws(CborException::class)
        public fun decodeFirstRational(bytes: ByteArray): CborRational = parseDefiniteRational(decodeFirst(bytes).item)

        /**
         * Decodes the first CBOR Tag `30` [CborRational] from [buffer], advancing `buffer.position()` past the consumed item.
         *
         * Always rejects chunked (indefinite-length) arrays, and enforces minimal bignum encoding when [era]
         * is [CardanoEra.CONWAY] or newer or when [CborDecoderConfig.validateBignumTags] is `true`.
         *
         * @param buffer Readable buffer starting with a Tag `30` rational item.
         * @return Decoded [CborRational].
         * @throws CborException If the leading item exceeds [maxMessageBytes], is malformed, uses a chunked array, or violates rational or Conway+ minimal-bignum constraints.
         */
        @Throws(CborException::class)
        public fun decodeFirstRational(buffer: LongByteBuffer): CborRational = parseDefiniteRational(decodeFirst(buffer))

        /**
         * Encodes [rational] under [encoderConfig] into [buffer] (or a newly allocated readable [LongByteBuffer]
         * when `null`), without enforcing [maxMessageBytes] on output.
         *
         * @param rational [CborRational] value to encode.
         * @param buffer Optional destination buffer to append to, or `null` to allocate a new readable buffer.
         * @return Destination [buffer] (with advanced position) or newly allocated readable [LongByteBuffer].
         * @throws CborException If CBOR serialization fails.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun encodeRational(
            rational: CborRational,
            buffer: LongByteBuffer? = null,
        ): LongByteBuffer = appendOrWrap(buffer, encodeRationalToByteArray(rational))

        /**
         * Encodes [rational] under [encoderConfig] to a CBOR byte array, without enforcing [maxMessageBytes] on output.
         *
         * @param rational [CborRational] value to encode.
         * @return Encoded CBOR byte array.
         * @throws CborException If CBOR serialization fails.
         */
        @Throws(CborException::class)
        public fun encodeRationalToByteArray(rational: CborRational): ByteArray = encodeToByteArray(rational.toDataItem())

        /**
         * Decodes a complete [UnitInterval] from [bytes] under [era] validation rules and [maxMessageBytes].
         *
         * @param bytes Complete CBOR-encoded interval payload.
         * @return Decoded reduced [UnitInterval].
         * @throws CborException If [bytes] exceeds [maxMessageBytes], is malformed, has trailing bytes, or violates [era] interval rules.
         */
        @Throws(CborException::class)
        public fun decodeUnitInterval(bytes: ByteArray): UnitInterval =
            UnitInterval.fromDataItem(decodeFull(bytes), era)

        /**
         * Decodes a complete [UnitInterval] from [buffer] under [era] validation rules and [maxMessageBytes],
         * advancing `buffer.position()` to `buffer.limit()`.
         *
         * @param buffer Readable buffer containing a complete CBOR-encoded interval payload.
         * @return Decoded reduced [UnitInterval].
         * @throws CborException If remaining bytes exceed [maxMessageBytes], the payload is malformed or has trailing bytes, or violates [era] interval rules.
         */
        @Throws(CborException::class)
        public fun decodeUnitInterval(buffer: LongByteBuffer): UnitInterval =
            UnitInterval.fromDataItem(decodeFull(buffer), era)

        /**
         * Decodes the first [UnitInterval] from [bytes] under [era] validation rules, ignoring trailing bytes.
         *
         * @param bytes CBOR bytes starting with an interval item.
         * @return Decoded reduced [UnitInterval].
         * @throws CborException If the leading item exceeds [maxMessageBytes], is malformed, or violates [era] interval rules.
         */
        @Throws(CborException::class)
        public fun decodeFirstUnitInterval(bytes: ByteArray): UnitInterval =
            UnitInterval.fromDataItem(decodeFirst(bytes).item, era)

        /**
         * Decodes the first [UnitInterval] from [buffer] under [era] validation rules, advancing `buffer.position()`
         * past the consumed item.
         *
         * @param buffer Readable buffer starting with an interval item.
         * @return Decoded reduced [UnitInterval].
         * @throws CborException If the leading item exceeds [maxMessageBytes], is malformed, or violates [era] interval rules.
         */
        @Throws(CborException::class)
        public fun decodeFirstUnitInterval(buffer: LongByteBuffer): UnitInterval =
            UnitInterval.fromDataItem(decodeFirst(buffer), era)

        /**
         * Encodes [interval] under [encoderConfig] into [buffer] (or a newly allocated readable [LongByteBuffer]
         * when `null`), without enforcing [maxMessageBytes] on output.
         *
         * @param interval [UnitInterval] value to encode.
         * @param buffer Optional destination buffer to append to, or `null` to allocate a new readable buffer.
         * @return Destination [buffer] (with advanced position) or newly allocated readable [LongByteBuffer].
         * @throws CborException If CBOR serialization fails.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun encodeUnitInterval(
            interval: UnitInterval,
            buffer: LongByteBuffer? = null,
        ): LongByteBuffer = appendOrWrap(buffer, encodeUnitIntervalToByteArray(interval))

        /**
         * Encodes [interval] under [encoderConfig] to a CBOR byte array, without enforcing [maxMessageBytes] on output.
         *
         * @param interval [UnitInterval] value to encode.
         * @return Encoded CBOR byte array.
         * @throws CborException If CBOR serialization fails.
         */
        @Throws(CborException::class)
        public fun encodeUnitIntervalToByteArray(interval: UnitInterval): ByteArray =
            encodeToByteArray(interval.toDataItem())

        /**
         * Decodes a complete [NonNegativeInterval] from [bytes] under [era] validation rules and [maxMessageBytes].
         *
         * @param bytes Complete CBOR-encoded interval payload.
         * @return Decoded reduced [NonNegativeInterval].
         * @throws CborException If [bytes] exceeds [maxMessageBytes], is malformed, has trailing bytes, or violates [era] interval rules.
         */
        @Throws(CborException::class)
        public fun decodeNonNegativeInterval(bytes: ByteArray): NonNegativeInterval =
            NonNegativeInterval.fromDataItem(decodeFull(bytes), era)

        /**
         * Decodes a complete [NonNegativeInterval] from [buffer] under [era] validation rules and [maxMessageBytes],
         * advancing `buffer.position()` to `buffer.limit()`.
         *
         * @param buffer Readable buffer containing a complete CBOR-encoded interval payload.
         * @return Decoded reduced [NonNegativeInterval].
         * @throws CborException If remaining bytes exceed [maxMessageBytes], the payload is malformed or has trailing bytes, or violates [era] interval rules.
         */
        @Throws(CborException::class)
        public fun decodeNonNegativeInterval(buffer: LongByteBuffer): NonNegativeInterval =
            NonNegativeInterval.fromDataItem(decodeFull(buffer), era)

        /**
         * Decodes the first [NonNegativeInterval] from [bytes] under [era] validation rules, ignoring trailing bytes.
         *
         * @param bytes CBOR bytes starting with an interval item.
         * @return Decoded reduced [NonNegativeInterval].
         * @throws CborException If the leading item exceeds [maxMessageBytes], is malformed, or violates [era] interval rules.
         */
        @Throws(CborException::class)
        public fun decodeFirstNonNegativeInterval(bytes: ByteArray): NonNegativeInterval =
            NonNegativeInterval.fromDataItem(decodeFirst(bytes).item, era)

        /**
         * Decodes the first [NonNegativeInterval] from [buffer] under [era] validation rules, advancing
         * `buffer.position()` past the consumed item.
         *
         * @param buffer Readable buffer starting with an interval item.
         * @return Decoded reduced [NonNegativeInterval].
         * @throws CborException If the leading item exceeds [maxMessageBytes], is malformed, or violates [era] interval rules.
         */
        @Throws(CborException::class)
        public fun decodeFirstNonNegativeInterval(buffer: LongByteBuffer): NonNegativeInterval =
            NonNegativeInterval.fromDataItem(decodeFirst(buffer), era)

        /**
         * Encodes [interval] under [encoderConfig] into [buffer] (or a newly allocated readable [LongByteBuffer]
         * when `null`), without enforcing [maxMessageBytes] on output.
         *
         * @param interval [NonNegativeInterval] value to encode.
         * @param buffer Optional destination buffer to append to, or `null` to allocate a new readable buffer.
         * @return Destination [buffer] (with advanced position) or newly allocated readable [LongByteBuffer].
         * @throws CborException If CBOR serialization fails.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun encodeNonNegativeInterval(
            interval: NonNegativeInterval,
            buffer: LongByteBuffer? = null,
        ): LongByteBuffer = appendOrWrap(buffer, encodeNonNegativeIntervalToByteArray(interval))

        /**
         * Encodes [interval] under [encoderConfig] to a CBOR byte array, without enforcing [maxMessageBytes] on output.
         *
         * @param interval [NonNegativeInterval] value to encode.
         * @return Encoded CBOR byte array.
         * @throws CborException If CBOR serialization fails.
         */
        @Throws(CborException::class)
        public fun encodeNonNegativeIntervalToByteArray(interval: NonNegativeInterval): ByteArray =
            encodeToByteArray(interval.toDataItem())

        /**
         * Decodes a complete [PositiveInterval] from [bytes] under [era] validation rules and [maxMessageBytes].
         *
         * @param bytes Complete CBOR-encoded interval payload.
         * @return Decoded reduced [PositiveInterval].
         * @throws CborException If [bytes] exceeds [maxMessageBytes], is malformed, has trailing bytes, or violates [era] interval rules.
         */
        @Throws(CborException::class)
        public fun decodePositiveInterval(bytes: ByteArray): PositiveInterval =
            PositiveInterval.fromDataItem(decodeFull(bytes), era)

        /**
         * Decodes a complete [PositiveInterval] from [buffer] under [era] validation rules and [maxMessageBytes],
         * advancing `buffer.position()` to `buffer.limit()`.
         *
         * @param buffer Readable buffer containing a complete CBOR-encoded interval payload.
         * @return Decoded reduced [PositiveInterval].
         * @throws CborException If remaining bytes exceed [maxMessageBytes], the payload is malformed or has trailing bytes, or violates [era] interval rules.
         */
        @Throws(CborException::class)
        public fun decodePositiveInterval(buffer: LongByteBuffer): PositiveInterval =
            PositiveInterval.fromDataItem(decodeFull(buffer), era)

        /**
         * Decodes the first [PositiveInterval] from [bytes] under [era] validation rules, ignoring trailing bytes.
         *
         * @param bytes CBOR bytes starting with an interval item.
         * @return Decoded reduced [PositiveInterval].
         * @throws CborException If the leading item exceeds [maxMessageBytes], is malformed, or violates [era] interval rules.
         */
        @Throws(CborException::class)
        public fun decodeFirstPositiveInterval(bytes: ByteArray): PositiveInterval =
            PositiveInterval.fromDataItem(decodeFirst(bytes).item, era)

        /**
         * Decodes the first [PositiveInterval] from [buffer] under [era] validation rules, advancing
         * `buffer.position()` past the consumed item.
         *
         * @param buffer Readable buffer starting with an interval item.
         * @return Decoded reduced [PositiveInterval].
         * @throws CborException If the leading item exceeds [maxMessageBytes], is malformed, or violates [era] interval rules.
         */
        @Throws(CborException::class)
        public fun decodeFirstPositiveInterval(buffer: LongByteBuffer): PositiveInterval =
            PositiveInterval.fromDataItem(decodeFirst(buffer), era)

        /**
         * Encodes [interval] under [encoderConfig] into [buffer] (or a newly allocated readable [LongByteBuffer]
         * when `null`), without enforcing [maxMessageBytes] on output.
         *
         * @param interval [PositiveInterval] value to encode.
         * @param buffer Optional destination buffer to append to, or `null` to allocate a new readable buffer.
         * @return Destination [buffer] (with advanced position) or newly allocated readable [LongByteBuffer].
         * @throws CborException If CBOR serialization fails.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun encodePositiveInterval(
            interval: PositiveInterval,
            buffer: LongByteBuffer? = null,
        ): LongByteBuffer = appendOrWrap(buffer, encodePositiveIntervalToByteArray(interval))

        /**
         * Encodes [interval] under [encoderConfig] to a CBOR byte array, without enforcing [maxMessageBytes] on output.
         *
         * @param interval [PositiveInterval] value to encode.
         * @return Encoded CBOR byte array.
         * @throws CborException If CBOR serialization fails.
         */
        @Throws(CborException::class)
        public fun encodePositiveIntervalToByteArray(interval: PositiveInterval): ByteArray =
            encodeToByteArray(interval.toDataItem())

        /**
         * Shared era-preset [CardanoCbor] codec singletons and lookup helper.
         */
        public companion object {
            /**
             * Shared [CardanoCbor] codec preset configured for [CardanoEra.BYRON].
             */
            @JvmField
            public val BYRON: CardanoCbor = CardanoCbor(CardanoEra.BYRON)

            /**
             * Shared [CardanoCbor] codec preset configured for [CardanoEra.SHELLEY].
             */
            @JvmField
            public val SHELLEY: CardanoCbor = CardanoCbor(CardanoEra.SHELLEY)

            /**
             * Shared [CardanoCbor] codec preset configured for [CardanoEra.ALLEGRA].
             */
            @JvmField
            public val ALLEGRA: CardanoCbor = CardanoCbor(CardanoEra.ALLEGRA)

            /**
             * Shared [CardanoCbor] codec preset configured for [CardanoEra.MARY].
             */
            @JvmField
            public val MARY: CardanoCbor = CardanoCbor(CardanoEra.MARY)

            /**
             * Shared [CardanoCbor] codec preset configured for [CardanoEra.ALONZO].
             */
            @JvmField
            public val ALONZO: CardanoCbor = CardanoCbor(CardanoEra.ALONZO)

            /**
             * Shared [CardanoCbor] codec preset configured for [CardanoEra.BABBAGE].
             */
            @JvmField
            public val BABBAGE: CardanoCbor = CardanoCbor(CardanoEra.BABBAGE)

            /**
             * Shared [CardanoCbor] codec preset configured for [CardanoEra.CONWAY].
             */
            @JvmField
            public val CONWAY: CardanoCbor = CardanoCbor(CardanoEra.CONWAY)

            /**
             * Shared [CardanoCbor] codec preset configured for [CardanoEra.DIJKSTRA].
             */
            @JvmField
            public val DIJKSTRA: CardanoCbor = CardanoCbor(CardanoEra.DIJKSTRA)

            /**
             * Returns the shared [CardanoCbor] preset singleton configured for [era].
             *
             * @param era Target Cardano ledger era.
             * @return Preconfigured [CardanoCbor] singleton for [era].
             */
            @JvmStatic
            public fun of(era: CardanoEra): CardanoCbor =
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
