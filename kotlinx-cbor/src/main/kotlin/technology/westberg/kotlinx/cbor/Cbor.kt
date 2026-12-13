package technology.westberg.kotlinx.cbor

import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import technology.westberg.kotlinx.cbor.canonical.CanonicalMap
import technology.westberg.kotlinx.cbor.model.*
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

/**
 * Result of [Cbor.decodeFirst] or [CborCodec.decodeFirst] over a byte array slice, pairing the decoded [item] with [bytesConsumed].
 *
 * @constructor Creates a decode result pairing a root item with its consumed byte length.
 * @property item The decoded root [CborDataItem].
 * @property bytesConsumed Exact number of wire bytes consumed to decode [item].
 */
public data class CborDecodeResult(
    val item: CborDataItem,
    val bytesConsumed: Long,
)

/**
 * Configured instance RFC 8949 CBOR codec pairing a [CborDecoderConfig] with a [CborEncoderConfig].
 *
 * Supports generic RFC 8949 decoding/encoding as well as Core Deterministic and length-first canonical modes.
 *
 * @constructor Creates a codec using the supplied decoder and encoder configurations.
 * @property decoderConfig Configuration applied to all decode, diagnostic parse, and parser-creation operations.
 * @property encoderConfig Configuration applied to all encode and generator-creation operations.
 */
public class CborCodec
    @JvmOverloads
    constructor(
        public val decoderConfig: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        public val encoderConfig: CborEncoderConfig = CborEncoderConfig.DEFAULT,
    ) {
        /**
         * Decodes a single CBOR data item from [bytes] and rejects trailing bytes.
         *
         * @param bytes Complete CBOR wire payload.
         * @return The decoded root [CborDataItem].
         * @throws CborException If the input is empty, malformed, violates [decoderConfig], or has trailing bytes.
         */
        @Throws(CborException::class)
        public fun decodeFull(bytes: ByteArray): CborDataItem = Cbor.decodeFull(bytes, 0, bytes.size, decoderConfig)

        /**
         * Decodes a single CBOR data item from a slice of [bytes] and rejects trailing bytes.
         *
         * Reads exactly [length] bytes starting at [offset].
         *
         * @param bytes Backing byte array containing the CBOR payload.
         * @param offset Inclusive starting index within [bytes].
         * @param length Number of bytes to decode.
         * @return The decoded root [CborDataItem].
         * @throws IllegalArgumentException If [offset] and [length] are out of bounds for [bytes].
         * @throws CborException If the slice is empty, malformed, violates [decoderConfig], or has trailing bytes.
         */
        @Throws(CborException::class)
        public fun decodeFull(
            bytes: ByteArray,
            offset: Int,
            length: Int,
        ): CborDataItem = Cbor.decodeFull(bytes, offset, length, decoderConfig)

        /**
         * Decodes a single CBOR data item from the remaining bytes of [buffer] and rejects trailing bytes.
         *
         * On success, advances `buffer.position` to `buffer.limit`.
         *
         * @param buffer Buffer whose remaining bytes (`position` to `limit`) contain one CBOR item.
         * @return The decoded root [CborDataItem].
         * @throws CborException If the remaining bytes are empty, malformed, violate [decoderConfig], or have trailing bytes.
         */
        @Throws(CborException::class)
        public fun decodeFull(buffer: LongByteBuffer): CborDataItem = Cbor.decodeFull(buffer, decoderConfig)

        /**
         * Decodes a single CBOR data item from the remaining bytes of [buffer] and rejects trailing bytes.
         *
         * On success, advances `buffer.position()` to `buffer.limit()`.
         *
         * @param buffer Buffer whose remaining bytes contain one CBOR item.
         * @return The decoded root [CborDataItem].
         * @throws CborException If the remaining bytes are empty, malformed, violate [decoderConfig], or have trailing bytes.
         */
        @Throws(CborException::class)
        public fun decodeFull(buffer: ByteBuffer): CborDataItem = Cbor.decodeFull(buffer, decoderConfig)

        /**
         * Validates a single CBOR data item in [bytes] under [decoderConfig], rejects trailing bytes, and returns a
         * slice-locked root [CborDataItem] (`Cbor.isRawSliceLocked(item) == true`) without eagerly materializing child nodes.
         *
         * Container children are materialized lazily one level at a time only if elements or entries are inspected or mutated,
         * and mutating any descendant unlocks/invalidates only the mutated ancestor path.
         *
         * @param bytes Complete CBOR wire payload.
         * @return The slice-locked root [CborDataItem].
         * @throws CborException If the input is empty, malformed, violates [decoderConfig], or has trailing bytes.
         */
        @Throws(CborException::class)
        public fun decodeLazyFull(bytes: ByteArray): CborDataItem = Cbor.decodeLazyFull(bytes, 0, bytes.size, decoderConfig)

        /**
         * Validates a single CBOR data item in a slice of [bytes] under [decoderConfig], rejects trailing bytes, and returns a
         * slice-locked root [CborDataItem] (`Cbor.isRawSliceLocked(item) == true`) without eagerly materializing child nodes.
         *
         * Reads exactly [length] bytes starting at [offset]. Container children are materialized lazily one level at a time
         * only if elements or entries are inspected or mutated, and mutating any descendant unlocks/invalidates only the mutated
         * ancestor path.
         *
         * @param bytes Backing byte array containing the CBOR payload.
         * @param offset Inclusive starting index within [bytes].
         * @param length Number of bytes to decode.
         * @return The slice-locked root [CborDataItem].
         * @throws IllegalArgumentException If [offset] and [length] are out of bounds for [bytes].
         * @throws CborException If the slice is empty, malformed, violates [decoderConfig], or has trailing bytes.
         */
        @Throws(CborException::class)
        public fun decodeLazyFull(
            bytes: ByteArray,
            offset: Int,
            length: Int,
        ): CborDataItem = Cbor.decodeLazyFull(bytes, offset, length, decoderConfig)

        /**
         * Validates a single CBOR data item in the remaining bytes of [buffer] under [decoderConfig], rejects trailing bytes,
         * and returns a slice-locked root [CborDataItem] (`Cbor.isRawSliceLocked(item) == true`) without eagerly materializing child nodes.
         *
         * On success, advances `buffer.position` to `buffer.limit`.
         *
         * @param buffer Buffer whose remaining bytes (`position` to `limit`) contain one CBOR item.
         * @return The slice-locked root [CborDataItem].
         * @throws CborException If the remaining bytes are empty, malformed, violate [decoderConfig], or have trailing bytes.
         */
        @Throws(CborException::class)
        public fun decodeLazyFull(buffer: LongByteBuffer): CborDataItem = Cbor.decodeLazyFull(buffer, decoderConfig)

        /**
         * Validates a single CBOR data item in the remaining bytes of [buffer] under [decoderConfig], rejects trailing bytes,
         * and returns a slice-locked root [CborDataItem] (`Cbor.isRawSliceLocked(item) == true`) without eagerly materializing child nodes.
         *
         * On success, advances `buffer.position()` to `buffer.limit()`.
         *
         * @param buffer Buffer whose remaining bytes contain one CBOR item.
         * @return The slice-locked root [CborDataItem].
         * @throws CborException If the remaining bytes are empty, malformed, violate [decoderConfig], or have trailing bytes.
         */
        @Throws(CborException::class)
        public fun decodeLazyFull(buffer: ByteBuffer): CborDataItem = Cbor.decodeLazyFull(buffer, decoderConfig)

        /**
         * Decodes the first CBOR data item from a slice of [bytes] without rejecting trailing bytes.
         *
         * Reads from [offset] for up to [length] bytes and returns both the decoded item and the exact byte count consumed.
         *
         * @param bytes Backing byte array containing one or more CBOR items.
         * @param offset Inclusive starting index within [bytes].
         * @param length Maximum number of bytes available to decode.
         * @return A [CborDecodeResult] containing the decoded item and bytes consumed.
         * @throws IllegalArgumentException If [offset] and [length] are out of bounds for [bytes].
         * @throws CborException If no valid CBOR item can be decoded under [decoderConfig].
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirst(
            bytes: ByteArray,
            offset: Int = 0,
            length: Int = bytes.size - offset,
        ): CborDecodeResult = Cbor.decodeFirst(bytes, offset, length, decoderConfig)

        /**
         * Decodes the first CBOR data item from the remaining bytes of [buffer] while leaving trailing bytes unread.
         *
         * On success, advances `buffer.position` by the exact number of bytes consumed.
         *
         * @param buffer Buffer whose remaining bytes begin with a CBOR item.
         * @return The decoded root [CborDataItem].
         * @throws CborException If no valid CBOR item can be decoded under [decoderConfig].
         */
        @Throws(CborException::class)
        public fun decodeFirst(buffer: LongByteBuffer): CborDataItem = Cbor.decodeFirst(buffer, decoderConfig)

        /**
         * Decodes the first CBOR data item from the remaining bytes of [buffer] while leaving trailing bytes unread.
         *
         * On success, advances `buffer.position()` by the exact number of bytes consumed.
         *
         * @param buffer Buffer whose remaining bytes begin with a CBOR item.
         * @return The decoded root [CborDataItem].
         * @throws CborException If no valid CBOR item can be decoded under [decoderConfig].
         */
        @Throws(CborException::class)
        public fun decodeFirst(buffer: ByteBuffer): CborDataItem = Cbor.decodeFirst(buffer, decoderConfig)

        /**
         * Decodes an RFC 8742 CBOR Sequence (zero or more concatenated root CBOR data items) from [bytes].
         *
         * @param bytes Byte array containing zero or more concatenated CBOR items.
         * @return Decoded root items in wire order, or an empty list if [bytes] is empty.
         * @throws CborException If any item in the sequence is truncated, malformed, or violates [decoderConfig].
         */
        @Throws(CborException::class)
        public fun decodeSequence(bytes: ByteArray): List<CborDataItem> = Cbor.decodeSequence(bytes, decoderConfig)

        /**
         * Decodes an RFC 8742 CBOR Sequence (zero or more concatenated root CBOR data items) from the remaining bytes of [buffer].
         *
         * On success, advances `buffer.position` to `buffer.limit`.
         *
         * @param buffer Buffer whose remaining bytes contain zero or more concatenated CBOR items.
         * @return Decoded root items in wire order, or an empty list if [buffer] has no remaining bytes.
         * @throws CborException If any item in the sequence is truncated, malformed, or violates [decoderConfig].
         */
        @Throws(CborException::class)
        public fun decodeSequence(buffer: LongByteBuffer): List<CborDataItem> = Cbor.decodeSequence(buffer, decoderConfig)

        /**
         * Encodes [item] according to [encoderConfig] into [buffer] or a newly allocated [LongByteBuffer].
         *
         * When [buffer] is provided, bytes are written starting at `buffer.position` up to `buffer.limit`,
         * and `buffer.flip()` is invoked before returning so the returned buffer is ready to read from `0` to the end of
         * the written bytes (if encoding fails or overflows, `buffer.position` is restored). When [buffer] is `null`,
         * a freshly sized [LongByteBuffer] ready to read (`position == 0`, `limit == encodedLength`) is returned.
         *
         * @param item CBOR data item to encode.
         * @param buffer Optional writable destination buffer, or `null` to allocate a new buffer.
         * @return A readable [LongByteBuffer] positioned at `0` with `limit` at the end of the encoded bytes.
         * @throws CborException If encoding fails under [encoderConfig] or [buffer] overflows.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun encode(
            item: CborDataItem,
            buffer: LongByteBuffer? = null,
        ): LongByteBuffer = Cbor.encode(item, encoderConfig, buffer)

        /**
         * Encodes [item] according to [encoderConfig] into a newly allocated [ByteArray].
         *
         * @param item CBOR data item to encode.
         * @return Exact encoded CBOR wire bytes.
         * @throws CborException If encoding fails under [encoderConfig] or the encoded payload exceeds JVM array limits.
         */
        @Throws(CborException::class)
        public fun encodeToByteArray(item: CborDataItem): ByteArray = Cbor.encodeToByteArray(item, encoderConfig)

        /**
         * Parses a single [CborDataItem] from RFC 8949 / RFC 8610 diagnostic notation using [decoderConfig].
         *
         * @param diagnostic CBOR diagnostic notation string representing one item.
         * @return The parsed [CborDataItem].
         * @throws CborException If the diagnostic syntax is invalid or the item violates [decoderConfig].
         */
        @Throws(CborException::class)
        public fun parseDiagnostic(diagnostic: String): CborDataItem = Cbor.parseDiagnostic(diagnostic, decoderConfig)

        /**
         * Parses an RFC 8742 CBOR Sequence from diagnostic notation using [decoderConfig].
         *
         * @param diagnostic CBOR diagnostic notation string containing zero or more items.
         * @return Parsed root items in source order.
         * @throws CborException If the diagnostic syntax is invalid or any item violates [decoderConfig].
         */
        @Throws(CborException::class)
        public fun parseDiagnosticSequence(diagnostic: String): List<CborDataItem> =
            Cbor.parseDiagnosticSequence(diagnostic, decoderConfig)

        /**
         * Formats [item] in RFC 8949 Section 8 / EDN diagnostic notation.
         *
         * Preserves width indicators and non-preferred bignum tags by default.
         *
         * @param item CBOR data item to format.
         * @param interpretBignums Whether `Tag 2` / `Tag 3` bignums are rendered as decimal integers when valid.
         * @param encodingIndicators Whether non-preferred width and indefinite-length encoding indicators are included.
         * @return Formatted CBOR diagnostic notation string.
         * @throws CborException If [item] cannot be formatted.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun formatDiagnostic(
            item: CborDataItem,
            interpretBignums: Boolean = true,
            encodingIndicators: Boolean = true,
        ): String = Cbor.formatDiagnostic(item, interpretBignums, encodingIndicators)

        /**
         * Formats [items] as a comma-delimited RFC 8742 Section 4.2 CBOR Sequence in diagnostic notation.
         *
         * Preserves width indicators and non-preferred bignum tags by default.
         *
         * @param items Sequence of CBOR data items to format.
         * @param interpretBignums Whether `Tag 2` / `Tag 3` bignums are rendered as decimal integers when valid.
         * @param encodingIndicators Whether non-preferred width and indefinite-length encoding indicators are included.
         * @return Comma-delimited CBOR diagnostic notation string.
         * @throws CborException If any item cannot be formatted.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun formatDiagnosticSequence(
            items: Iterable<CborDataItem>,
            interpretBignums: Boolean = true,
            encodingIndicators: Boolean = true,
        ): String = Cbor.formatDiagnosticSequence(items, interpretBignums, encodingIndicators)

        /**
         * Encodes [item] according to [encoderConfig] and wraps the encoded bytes in a `Tag 24` [CborByteString].
         *
         * @param item CBOR data item to embed.
         * @param enclosingTag Optional outer tag chain wrapping the `Tag 24` tag.
         * @return A `Tag 24`-tagged [CborByteString] containing the encoded CBOR bytes.
         * @throws CborException If encoding [item] fails.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun encodeEmbeddedCbor(
            item: CborDataItem,
            enclosingTag: CborTag? = null,
        ): CborByteString = CborEmbedded.encode(item, encoderConfig, enclosingTag)

        /**
         * Encodes [items] as a concatenated CBOR sequence according to [encoderConfig] and wraps the bytes in a `Tag 24` [CborByteString].
         *
         * @param items CBOR data items to encode sequentially and embed.
         * @param enclosingTag Optional outer tag chain wrapping the `Tag 24` tag.
         * @return A `Tag 24`-tagged [CborByteString] containing the concatenated encoded CBOR bytes.
         * @throws CborException If encoding any item fails.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun encodeEmbeddedCborSequence(
            items: Iterable<CborDataItem>,
            enclosingTag: CborTag? = null,
        ): CborByteString = CborEmbedded.encodeSequence(items, encoderConfig, enclosingTag)

        /**
         * Unwraps a definite or chunked `Tag 24` [CborByteString] and decodes the single embedded CBOR item according to [decoderConfig].
         *
         * @param item Outer CBOR data item expected to be a (typically `Tag 24`-tagged) [CborByteString].
         * @param requireTag Whether `Tag 24` must be present on [item].
         * @param ignoreOuterTags Whether additional outer tags enclosing `Tag 24` are permitted.
         * @return The decoded embedded [CborDataItem].
         * @throws CborException If [item] is not a valid embedded CBOR byte string or the embedded payload is invalid.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeEmbeddedCbor(
            item: CborDataItem,
            requireTag: Boolean = true,
            ignoreOuterTags: Boolean = false,
        ): CborDataItem = CborEmbedded.decode(item, decoderConfig, requireTag, ignoreOuterTags)

        /**
         * Decodes outer CBOR wire [bytes] and the enclosed `Tag 24` embedded CBOR item according to [decoderConfig].
         *
         * @param bytes Outer CBOR wire bytes encoding an embedded CBOR byte string.
         * @param requireTag Whether `Tag 24` must be present on the decoded outer byte string.
         * @param ignoreOuterTags Whether additional outer tags enclosing `Tag 24` are permitted.
         * @return The decoded embedded [CborDataItem].
         * @throws CborException If either the outer wire item or embedded CBOR payload is invalid.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeEmbeddedCbor(
            bytes: ByteArray,
            requireTag: Boolean = true,
            ignoreOuterTags: Boolean = false,
        ): CborDataItem = CborEmbedded.decode(bytes, decoderConfig, requireTag, ignoreOuterTags)

        /**
         * Unwraps a definite or chunked `Tag 24` [CborByteString] and decodes zero or more concatenated embedded CBOR items according to [decoderConfig].
         *
         * @param item Outer CBOR data item expected to be a (typically `Tag 24`-tagged) [CborByteString].
         * @param requireTag Whether `Tag 24` must be present on [item].
         * @param ignoreOuterTags Whether additional outer tags enclosing `Tag 24` are permitted.
         * @return Decoded embedded items in wire order.
         * @throws CborException If [item] is not a valid embedded CBOR byte string or the embedded sequence is invalid.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeEmbeddedCborSequence(
            item: CborDataItem,
            requireTag: Boolean = true,
            ignoreOuterTags: Boolean = false,
        ): List<CborDataItem> = CborEmbedded.decodeSequence(item, decoderConfig, requireTag, ignoreOuterTags)

        /**
         * Decodes outer CBOR wire [bytes] and the enclosed `Tag 24` embedded CBOR sequence according to [decoderConfig].
         *
         * @param bytes Outer CBOR wire bytes encoding an embedded CBOR byte string.
         * @param requireTag Whether `Tag 24` must be present on the decoded outer byte string.
         * @param ignoreOuterTags Whether additional outer tags enclosing `Tag 24` are permitted.
         * @return Decoded embedded items in wire order.
         * @throws CborException If either the outer wire item or embedded CBOR sequence is invalid.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeEmbeddedCborSequence(
            bytes: ByteArray,
            requireTag: Boolean = true,
            ignoreOuterTags: Boolean = false,
        ): List<CborDataItem> = CborEmbedded.decodeSequence(bytes, decoderConfig, requireTag, ignoreOuterTags)

        /**
         * Creates a zero-copy [CborParser] configured with [decoderConfig] over a slice of [bytes].
         *
         * Reads [length] bytes starting at [offset] without copying.
         *
         * @param bytes Backing byte array to parse.
         * @param offset Inclusive starting index within [bytes].
         * @param length Number of bytes exposed to the parser.
         * @return A zero-copy [CborParser] bound to the slice.
         * @throws IllegalArgumentException If [offset] and [length] are out of bounds for [bytes].
         */
        @JvmOverloads
        public fun createParser(
            bytes: ByteArray,
            offset: Int = 0,
            length: Int = bytes.size - offset,
        ): CborParser = CborParser.fromBytes(bytes, offset, length, decoderConfig)

        /**
         * Creates a zero-copy [CborParser] configured with [decoderConfig] over the remaining bytes of [buffer].
         *
         * Snapshots the remaining slice (`position` to `limit`) and immediately advances `buffer.position` to `buffer.limit`.
         *
         * @param buffer Source buffer whose remaining bytes will be parsed.
         * @return A zero-copy [CborParser] bound to the snapshotted slice.
         * @throws CborException If [buffer] has invalid cursor bounds.
         */
        @Throws(CborException::class)
        public fun createParser(buffer: LongByteBuffer): CborParser = CborParser.fromBuffer(buffer, decoderConfig)

        /**
         * Creates a zero-copy [CborParser] configured with [decoderConfig] over the remaining bytes of [buffer].
         *
         * Snapshots the remaining slice (`position` to `limit`) and immediately advances `buffer.position()` to `buffer.limit()`.
         *
         * @param buffer Source buffer whose remaining bytes will be parsed.
         * @return A zero-copy [CborParser] bound to the snapshotted slice.
         */
        public fun createParser(buffer: ByteBuffer): CborParser = CborParser.fromBuffer(buffer, decoderConfig)

        /**
         * Creates a streaming [CborParser] configured with [decoderConfig] over [pipe].
         *
         * @param pipe Bounded asynchronous byte pipe supplying CBOR wire bytes.
         * @param closePipeOnClose Whether closing the parser also closes [pipe].
         * @return A streaming [CborParser] reading from [pipe].
         */
        @JvmOverloads
        public fun createParser(
            pipe: CborBytePipe,
            closePipeOnClose: Boolean = false,
        ): CborParser = CborParser(pipe, decoderConfig, closePipeOnClose)

        /**
         * Creates a synchronous growable byte-array [CborGenerator] configured with [encoderConfig].
         *
         * @param initialCapacity Initial backing byte-array capacity in bytes.
         * @param chunkSize Internal staging chunk size in bytes.
         * @return A synchronous [CborGenerator] targeting an in-memory byte array.
         * @throws IllegalArgumentException If [initialCapacity] is negative or [chunkSize] is smaller than [CborGenerator.MIN_CHUNK_SIZE].
         */
        @JvmOverloads
        public fun createGenerator(
            initialCapacity: Int = CborGenerator.DEFAULT_INITIAL_CAPACITY,
            chunkSize: Int = CborBytePipe.DEFAULT_CHUNK_SIZE,
        ): CborGenerator = CborGenerator.forByteArray(encoderConfig, initialCapacity, chunkSize)

        /**
         * Creates a synchronous [CborGenerator] configured with [encoderConfig] writing to [output].
         *
         * @param output Destination output stream receiving encoded CBOR bytes.
         * @param chunkSize Internal staging buffer size in bytes before flushing to [output].
         * @param closeOutputOnClose Whether closing the generator also closes [output].
         * @return A synchronous [CborGenerator] writing to [output].
         * @throws IllegalArgumentException If [chunkSize] is smaller than [CborGenerator.MIN_CHUNK_SIZE].
         */
        @JvmOverloads
        public fun createGenerator(
            output: OutputStream,
            chunkSize: Int = CborBytePipe.DEFAULT_CHUNK_SIZE,
            closeOutputOnClose: Boolean = false,
        ): CborGenerator = CborGenerator.toOutputStream(output, encoderConfig, chunkSize, closeOutputOnClose)

        /**
         * Creates a synchronous [CborGenerator] configured with [encoderConfig] writing into [buffer].
         *
         * @param buffer Writable destination buffer receiving encoded CBOR bytes.
         * @param chunkSize Internal staging buffer size in bytes before flushing to [buffer].
         * @return A synchronous [CborGenerator] writing into [buffer].
         * @throws IllegalArgumentException If [chunkSize] is smaller than [CborGenerator.MIN_CHUNK_SIZE].
         */
        @JvmOverloads
        public fun createGenerator(
            buffer: LongByteBuffer,
            chunkSize: Int = CborBytePipe.DEFAULT_CHUNK_SIZE,
        ): CborGenerator = CborGenerator.toBuffer(buffer, encoderConfig, chunkSize)

        /**
         * Creates an asynchronous [CborGenerator] configured with [encoderConfig] writing into [pipe].
         *
         * @param pipe Bounded asynchronous byte pipe receiving encoded CBOR chunks.
         * @param chunkSize Internal staging chunk size in bytes before flushing to [pipe].
         * @param closePipeOnClose Whether closing the generator also closes [pipe].
         * @return An asynchronous [CborGenerator] writing into [pipe].
         * @throws IllegalArgumentException If [chunkSize] is smaller than [CborGenerator.MIN_CHUNK_SIZE].
         */
        @JvmOverloads
        public fun createGenerator(
            pipe: CborBytePipe,
            chunkSize: Int = CborBytePipe.DEFAULT_CHUNK_SIZE,
            closePipeOnClose: Boolean = false,
        ): CborGenerator = CborGenerator(pipe, encoderConfig, chunkSize, closePipeOnClose)

        /**
         * Returns a deep-cloned copy of [item] whose retained CBOR wire slices and byte-string buffers are detached from any enclosing buffer or container.
         *
         * Copies retained slices up to `Int.MAX_VALUE - 8` bytes into a compact heap [ByteArray] and falls back to a
         * garbage-collected off-heap auto arena for payloads larger than 2 GiB, without re-parsing CBOR wire bytes.
         *
         * @param T Concrete [CborDataItem] subtype of [item].
         * @param item Decoded or in-memory CBOR item to detach.
         * @return A detached deep copy of [item] holding no parent links to any enclosing container.
         */
        public fun <T : CborDataItem> detachRawSlice(item: T): T = Cbor.detachRawSlice(item)
    }

/**
 * Static RFC 8949 CBOR codec entry point and preset [CborCodec] factory.
 */
public object Cbor {
    /** Default RFC 8949 generic codec instance. */
    @JvmField
    public val DEFAULT: CborCodec = CborCodec(CborDecoderConfig.DEFAULT, CborEncoderConfig.DEFAULT)

    /** RFC 8949 Core Deterministic codec instance (Section 4.2.1). */
    @JvmField
    public val CORE_DETERMINISTIC: CborCodec = CborCodec(CborDecoderConfig.CORE_DETERMINISTIC, CborEncoderConfig.CORE_DETERMINISTIC)

    /** RFC 8949 Section 4.2.3 / RFC 7049 length-first canonical codec instance. */
    @JvmField
    public val LENGTH_FIRST_CANONICAL: CborCodec =
        CborCodec(CborDecoderConfig.LENGTH_FIRST_CANONICAL, CborEncoderConfig.LENGTH_FIRST_CANONICAL)

    /**
     * Returns a configured [CborCodec] instance for Java and Kotlin callers.
     *
     * @param decoderConfig Decoder configuration for the codec.
     * @param encoderConfig Encoder configuration for the codec.
     * @return A configured [CborCodec] instance.
     */
    @JvmStatic
    @JvmOverloads
    public fun configured(
        decoderConfig: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        encoderConfig: CborEncoderConfig = CborEncoderConfig.DEFAULT,
    ): CborCodec = CborCodec(decoderConfig, encoderConfig)

    /**
     * Kotlin-only operator alias for [configured], returning a configured [CborCodec].
     *
     * Hidden from Java callers via `@JvmSynthetic`; Java callers should use [configured].
     *
     * @param decoderConfig Decoder configuration for the codec.
     * @param encoderConfig Encoder configuration for the codec.
     * @return A configured [CborCodec] instance.
     */
    @JvmSynthetic
    public operator fun invoke(
        decoderConfig: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        encoderConfig: CborEncoderConfig = CborEncoderConfig.DEFAULT,
    ): CborCodec = CborCodec(decoderConfig, encoderConfig)

    /**
     * Decodes a single CBOR data item from [bytes] and rejects trailing bytes.
     *
     * @param bytes Complete CBOR wire payload.
     * @param config Decoder configuration controlling validation and resource bounds.
     * @return The decoded root [CborDataItem].
     * @throws CborException If [bytes] is empty, malformed, violates [config], or has trailing bytes.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeFull(
        bytes: ByteArray,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
    ): CborDataItem = decodeFull(bytes, 0, bytes.size, config)

    /**
     * Decodes a single CBOR data item from a slice of [bytes] and rejects trailing bytes.
     *
     * Reads exactly [length] bytes starting at [offset].
     *
     * @param bytes Backing byte array containing the CBOR payload.
     * @param offset Inclusive starting index within [bytes].
     * @param length Number of bytes to decode.
     * @param config Decoder configuration controlling validation and resource bounds.
     * @return The decoded root [CborDataItem].
     * @throws IllegalArgumentException If [offset] and [length] are out of bounds for [bytes].
     * @throws CborException If the slice is empty, malformed, violates [config], or has trailing bytes.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeFull(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
    ): CborDataItem {
        validateArrayBounds(bytes.size, offset, length)
        val segment = MemorySegment.ofArray(bytes).asSlice(offset.toLong(), length.toLong())
        val (item, consumed) = decodeSegmentFirst(segment, baseOffset = 0L, config = config)
        if (consumed != segment.byteSize()) {
            val trailing = segment.get(ValueLayout.JAVA_BYTE, consumed).toInt() and 0xff
            throw CborException(
                message = "Trailing bytes after CBOR data item at offset $consumed (${formatHexByte(trailing)}) in $",
                offset = consumed,
                offendingByte = trailing,
                containerPath = "$",
            )
        }
        return item
    }

    /**
     * Decodes a single CBOR data item from the remaining bytes of [buffer] and rejects trailing bytes.
     *
     * On success, advances `buffer.position` to `buffer.limit`.
     *
     * @param buffer Buffer whose remaining bytes contain one CBOR item.
     * @param config Decoder configuration controlling validation and resource bounds.
     * @return The decoded root [CborDataItem].
     * @throws CborException If the remaining bytes are empty, malformed, violate [config], or have trailing bytes.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeFull(
        buffer: LongByteBuffer,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
    ): CborDataItem {
        val slice = buffer.checkedSlice()
        val (item, consumed) = decodeSegmentFirst(slice, baseOffset = 0L, config = config)
        if (consumed != slice.byteSize()) {
            val trailing = slice.get(ValueLayout.JAVA_BYTE, consumed).toInt() and 0xff
            throw CborException(
                message = "Trailing bytes after CBOR data item at offset $consumed (${formatHexByte(trailing)}) in $",
                offset = consumed,
                offendingByte = trailing,
                containerPath = "$",
            )
        }
        buffer.position(buffer.position() + consumed)
        return item
    }

    /**
     * Decodes a single CBOR data item from the remaining bytes of [buffer] and rejects trailing bytes.
     *
     * On success, advances `buffer.position()` to `buffer.limit()`.
     *
     * @param buffer Buffer whose remaining bytes contain one CBOR item.
     * @param config Decoder configuration controlling validation and resource bounds.
     * @return The decoded root [CborDataItem].
     * @throws CborException If the remaining bytes are empty, malformed, violate [config], or have trailing bytes.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeFull(
        buffer: ByteBuffer,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
    ): CborDataItem {
        val slice = MemorySegment.ofBuffer(buffer)
        val (item, consumed) = decodeSegmentFirst(slice, baseOffset = 0L, config = config)
        if (consumed != slice.byteSize()) {
            val trailing = slice.get(ValueLayout.JAVA_BYTE, consumed).toInt() and 0xff
            throw CborException(
                message = "Trailing bytes after CBOR data item at offset $consumed (${formatHexByte(trailing)}) in $",
                offset = consumed,
                offendingByte = trailing,
                containerPath = "$",
            )
        }
        buffer.position(buffer.limit())
        return item
    }

    /**
     * Validates a single CBOR data item in [bytes] under [config], rejects trailing bytes, and returns a
     * slice-locked root [CborDataItem] ([isRawSliceLocked] `== true`) without eagerly materializing child nodes.
     *
     * Container children are materialized lazily one container level at a time only when callers read or mutate elements,
     * locking untouched child slices and linking parent invalidation so mutating a child unlocks only its ancestor path.
     *
     * @param bytes Complete CBOR wire payload.
     * @param config Decoder configuration controlling validation and resource bounds.
     * @return The slice-locked root [CborDataItem].
     * @throws CborException If [bytes] is empty, malformed, violates [config], or has trailing bytes.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeLazyFull(
        bytes: ByteArray,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
    ): CborDataItem = decodeLazyFull(bytes, 0, bytes.size, config)

    /**
     * Validates a single CBOR data item in a slice of [bytes] under [config], rejects trailing bytes, and returns a
     * slice-locked root [CborDataItem] ([isRawSliceLocked] `== true`) without eagerly materializing child nodes.
     *
     * Reads exactly [length] bytes starting at [offset]. Container children are materialized lazily one container level at a time
     * only when callers read or mutate elements, locking untouched child slices and linking parent invalidation so mutating a child
     * unlocks only its ancestor path.
     *
     * @param bytes Backing byte array containing the CBOR payload.
     * @param offset Inclusive starting index within [bytes].
     * @param length Number of bytes to decode.
     * @param config Decoder configuration controlling validation and resource bounds.
     * @return The slice-locked root [CborDataItem].
     * @throws IllegalArgumentException If [offset] and [length] are out of bounds for [bytes].
     * @throws CborException If the slice is empty, malformed, violates [config], or has trailing bytes.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeLazyFull(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
    ): CborDataItem {
        validateArrayBounds(bytes.size, offset, length)
        return CborSliceParsers.decodeLazyFullByteArray(bytes, offset, length, config, initialDepth = 0)
    }

    /**
     * Kotlin-only helper that validates a single CBOR data item in [bytes] under [config], rejects trailing bytes, and returns a
     * slice-locked root [CborDataItem] ([isRawSliceLocked] `== true`), optionally marking root and lazily materialized child
     * containers with AST-fidelity flags (`preserveChunkedFraming`, `preserveIndefiniteFraming`, `preserveEntryOrder`, and
     * `allowDuplicateKeys`).
     *
     * @param bytes Byte array containing a single complete CBOR item.
     * @param config Decoder configuration controlling validation and resource bounds.
     * @param preserveAstFidelity Whether root and lazily materialized child items keep chunked framing, indefinite array framing,
     *   entry order, and duplicate map keys if their raw slice lock is later invalidated.
     * @return The slice-locked root [CborDataItem].
     * @throws CborException If [bytes] is empty, malformed, violates [config], or has trailing bytes.
     */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun decodeLazyFull(
        bytes: ByteArray,
        config: CborDecoderConfig,
        preserveAstFidelity: Boolean,
    ): CborDataItem =
        CborSliceParsers.decodeLazyFullByteArray(
            bytes = bytes,
            offset = 0,
            length = bytes.size,
            config = config,
            initialDepth = 0,
            preserveAstFidelity = preserveAstFidelity,
        )

    /**
     * Validates a single CBOR data item in the remaining bytes of [buffer] under [config], rejects trailing bytes, and returns a
     * slice-locked root [CborDataItem] ([isRawSliceLocked] `== true`) without eagerly materializing child nodes.
     *
     * On success, advances `buffer.position` to `buffer.limit`.
     *
     * @param buffer Buffer whose remaining bytes contain one CBOR item.
     * @param config Decoder configuration controlling validation and resource bounds.
     * @return The slice-locked root [CborDataItem].
     * @throws CborException If the remaining bytes are empty, malformed, violate [config], or have trailing bytes.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeLazyFull(
        buffer: LongByteBuffer,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
    ): CborDataItem = CborSliceParsers.decodeLazyFullBuffer(buffer, config, initialDepth = 0)

    /**
     * Validates a single CBOR data item in the remaining bytes of [buffer] under [config], rejects trailing bytes, and returns a
     * slice-locked root [CborDataItem] ([isRawSliceLocked] `== true`) without eagerly materializing child nodes.
     *
     * On success, advances `buffer.position()` to `buffer.limit()`.
     *
     * @param buffer Buffer whose remaining bytes contain one CBOR item.
     * @param config Decoder configuration controlling validation and resource bounds.
     * @return The slice-locked root [CborDataItem].
     * @throws CborException If the remaining bytes are empty, malformed, violate [config], or have trailing bytes.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeLazyFull(
        buffer: ByteBuffer,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
    ): CborDataItem {
        val slice = MemorySegment.ofBuffer(buffer)
        val item = CborSliceParsers.decodeLazyFullSegment(slice, config, initialDepth = 0)
        buffer.position(buffer.limit())
        return item
    }

    /**
     * Decodes the first CBOR data item from [bytes] without rejecting trailing bytes.
     *
     * @param bytes Byte array starting with a CBOR item.
     * @param config Decoder configuration controlling validation and resource bounds.
     * @return A [CborDecodeResult] containing the decoded item and exact bytes consumed.
     * @throws CborException If no valid CBOR item can be decoded under [config].
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeFirst(
        bytes: ByteArray,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
    ): CborDecodeResult = decodeFirst(bytes, 0, bytes.size, config)

    /**
     * Decodes the first CBOR data item from a slice of [bytes] without rejecting trailing bytes.
     *
     * Reads up to [length] bytes starting at [offset].
     *
     * @param bytes Backing byte array containing one or more CBOR items.
     * @param offset Inclusive starting index within [bytes].
     * @param length Maximum number of bytes available to decode.
     * @param config Decoder configuration controlling validation and resource bounds.
     * @return A [CborDecodeResult] containing the decoded item and exact bytes consumed.
     * @throws IllegalArgumentException If [offset] and [length] are out of bounds for [bytes].
     * @throws CborException If no valid CBOR item can be decoded under [config].
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeFirst(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
    ): CborDecodeResult {
        validateArrayBounds(bytes.size, offset, length)
        val segment = MemorySegment.ofArray(bytes).asSlice(offset.toLong(), length.toLong())
        return decodeSegmentFirst(segment, baseOffset = 0L, config = config)
    }

    /**
     * Decodes the first CBOR data item from the remaining bytes of [buffer] while leaving trailing bytes unread.
     *
     * On success, advances `buffer.position` by the exact number of bytes consumed.
     *
     * @param buffer Buffer whose remaining bytes begin with a CBOR item.
     * @param config Decoder configuration controlling validation and resource bounds.
     * @return The decoded root [CborDataItem].
     * @throws CborException If no valid CBOR item can be decoded under [config].
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeFirst(
        buffer: LongByteBuffer,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
    ): CborDataItem {
        val slice = buffer.checkedSlice()
        val (item, consumed) = decodeSegmentFirst(slice, baseOffset = 0L, config = config)
        buffer.position(buffer.position() + consumed)
        return item
    }

    /**
     * Decodes the first CBOR data item from the remaining bytes of [buffer] while leaving trailing bytes unread.
     *
     * On success, advances `buffer.position()` by the exact number of bytes consumed.
     *
     * @param buffer Buffer whose remaining bytes begin with a CBOR item.
     * @param config Decoder configuration controlling validation and resource bounds.
     * @return The decoded root [CborDataItem].
     * @throws CborException If no valid CBOR item can be decoded under [config].
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeFirst(
        buffer: ByteBuffer,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
    ): CborDataItem {
        val slice = MemorySegment.ofBuffer(buffer)
        val (item, consumed) = decodeSegmentFirst(slice, baseOffset = 0L, config = config)
        buffer.position(buffer.position() + consumed.toInt())
        return item
    }

    /**
     * Decodes an RFC 8742 CBOR Sequence (zero or more concatenated root CBOR data items) from [bytes].
     *
     * @param bytes Byte array containing zero or more concatenated CBOR items.
     * @param config Decoder configuration controlling validation and resource bounds.
     * @return Decoded root items in wire order, or an empty list if [bytes] is empty.
     * @throws CborException If any item in the sequence is truncated, malformed, or violates [config].
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeSequence(
        bytes: ByteArray,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
    ): List<CborDataItem> {
        if (bytes.isEmpty()) return emptyList()
        return CborSliceParsers.decodeSequenceSegment(MemorySegment.ofArray(bytes), config, initialDepth = 0)
    }

    /**
     * Decodes an RFC 8742 CBOR Sequence (zero or more concatenated root CBOR data items) from the remaining bytes of [buffer].
     *
     * On success, advances `buffer.position` to `buffer.limit`.
     *
     * @param buffer Buffer whose remaining bytes contain zero or more concatenated CBOR items.
     * @param config Decoder configuration controlling validation and resource bounds.
     * @return Decoded root items in wire order, or an empty list if [buffer] has no remaining bytes.
     * @throws CborException If any item in the sequence is truncated, malformed, or violates [config].
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeSequence(
        buffer: LongByteBuffer,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
    ): List<CborDataItem> {
        val slice = buffer.checkedSlice()
        if (!buffer.hasRemaining()) return emptyList()
        val items = CborSliceParsers.decodeSequenceSegment(slice, config, initialDepth = 0)
        buffer.position(buffer.position() + slice.byteSize())
        return items
    }

    /**
     * Encodes [item] according to [config] into [buffer] or a newly allocated [LongByteBuffer].
     *
     * When [buffer] is provided, bytes are written starting at `buffer.position` up to `buffer.limit`,
     * and `buffer.flip()` is invoked before returning (on failure or overflow, `buffer.position` is restored).
     * When [buffer] is `null`, a freshly sized [LongByteBuffer] ready to read (`position == 0`, `limit == encodedLength`) is returned.
     *
     * @param item CBOR data item to encode.
     * @param config Encoder configuration controlling canonicalization and wire-slice reuse.
     * @param buffer Optional writable destination buffer, or `null` to allocate a new buffer.
     * @return A readable [LongByteBuffer] positioned at `0` with `limit` at the end of the encoded bytes.
     * @throws CborException If encoding fails under [config] or [buffer] overflows.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun encode(
        item: CborDataItem,
        config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
        buffer: LongByteBuffer? = null,
    ): LongByteBuffer = CborDirectEncoder.encodeToBuffer(item, config, buffer)

    /**
     * Encodes [item] according to [config] into a newly allocated [ByteArray].
     *
     * @param item CBOR data item to encode.
     * @param config Encoder configuration controlling canonicalization and wire-slice reuse.
     * @return Exact encoded CBOR wire bytes.
     * @throws CborException If encoding fails under [config] or the encoded payload exceeds JVM array limits.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun encodeToByteArray(
        item: CborDataItem,
        config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
    ): ByteArray = CborDirectEncoder.encodeToByteArray(item, config)

    /**
     * Parses a single [CborDataItem] from RFC 8949 Section 8 / RFC 8610 Appendix G diagnostic notation.
     *
     * Applies [config] constraints and validation rules to the parsed item.
     *
     * @param diagnostic CBOR diagnostic notation string representing one item.
     * @param config Decoder configuration controlling validation and resource bounds.
     * @return The parsed [CborDataItem].
     * @throws CborException If the diagnostic syntax is invalid or the item violates [config].
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun parseDiagnostic(
        diagnostic: String,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
    ): CborDataItem = parseCborDiagnostic(diagnostic, config)

    /**
     * Parses an RFC 8742 CBOR Sequence from diagnostic notation.
     *
     * Accepts zero or more comma-separated or whitespace-separated root CBOR data items and applies [config] constraints.
     *
     * @param diagnostic CBOR diagnostic notation string representing zero or more items.
     * @param config Decoder configuration controlling validation and resource bounds.
     * @return Parsed root items in source order.
     * @throws CborException If the diagnostic syntax is invalid or any item violates [config].
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun parseDiagnosticSequence(
        diagnostic: String,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
    ): List<CborDataItem> = parseCborDiagnosticSequence(diagnostic, config)

    /**
     * Formats [item] in RFC 8949 Section 8 / EDN diagnostic notation.
     *
     * Preserves width indicators and non-preferred bignum tags by default.
     *
     * @param item CBOR data item to format.
     * @param interpretBignums Whether `Tag 2` / `Tag 3` bignums are rendered as decimal integers when valid.
     * @param encodingIndicators Whether non-preferred width and indefinite-length encoding indicators are included.
     * @return Formatted CBOR diagnostic notation string.
     * @throws CborException If [item] cannot be formatted.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun formatDiagnostic(
        item: CborDataItem,
        interpretBignums: Boolean = true,
        encodingIndicators: Boolean = true,
    ): String = CborDiagnosticNotation.format(item, interpretBignums = interpretBignums, encodingIndicators = encodingIndicators)

    /**
     * Formats [items] as a comma-delimited RFC 8742 Section 4.2 CBOR Sequence in diagnostic notation.
     *
     * Preserves width indicators and non-preferred bignum tags by default.
     *
     * @param items Sequence of CBOR data items to format.
     * @param interpretBignums Whether `Tag 2` / `Tag 3` bignums are rendered as decimal integers when valid.
     * @param encodingIndicators Whether non-preferred width and indefinite-length encoding indicators are included.
     * @return Comma-delimited CBOR diagnostic notation string.
     * @throws CborException If any item cannot be formatted.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun formatDiagnosticSequence(
        items: Iterable<CborDataItem>,
        interpretBignums: Boolean = true,
        encodingIndicators: Boolean = true,
    ): String =
        CborDiagnosticNotation.formatSequence(
            items = items,
            interpretBignums = interpretBignums,
            encodingIndicators = encodingIndicators,
        )

    /**
     * Encodes [item] according to [config] and wraps the encoded bytes in a `Tag 24` [CborByteString].
     *
     * @param item CBOR data item to embed.
     * @param config Encoder configuration controlling canonicalization and wire-slice reuse.
     * @param enclosingTag Optional outer tag chain wrapping the `Tag 24` tag.
     * @return A `Tag 24`-tagged [CborByteString] containing the encoded CBOR bytes.
     * @throws CborException If encoding [item] fails.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun encodeEmbeddedCbor(
        item: CborDataItem,
        config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
        enclosingTag: CborTag? = null,
    ): CborByteString = CborEmbedded.encode(item, config, enclosingTag)

    /**
     * Wraps pre-encoded [rawCborBytes] in a `Tag 24` [CborByteString] without re-encoding.
     *
     * @param rawCborBytes Pre-encoded CBOR wire bytes to embed verbatim.
     * @param enclosingTag Optional outer tag chain wrapping the `Tag 24` tag.
     * @return A `Tag 24`-tagged [CborByteString] containing [rawCborBytes].
     */
    @JvmStatic
    @JvmOverloads
    public fun encodeEmbeddedCborBytes(
        rawCborBytes: ByteArray,
        enclosingTag: CborTag? = null,
    ): CborByteString = CborEmbedded.encodeBytes(rawCborBytes, enclosingTag)

    /**
     * Encodes [items] as a concatenated CBOR sequence according to [config] and wraps the bytes in a `Tag 24` [CborByteString].
     *
     * @param items CBOR data items to encode sequentially and embed.
     * @param config Encoder configuration controlling canonicalization and wire-slice reuse.
     * @param enclosingTag Optional outer tag chain wrapping the `Tag 24` tag.
     * @return A `Tag 24`-tagged [CborByteString] containing the concatenated encoded CBOR bytes.
     * @throws CborException If encoding any item fails.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun encodeEmbeddedCborSequence(
        items: Iterable<CborDataItem>,
        config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
        enclosingTag: CborTag? = null,
    ): CborByteString = CborEmbedded.encodeSequence(items, config, enclosingTag)

    /**
     * Unwraps a definite or chunked `Tag 24` [CborByteString] and decodes the single embedded CBOR item.
     *
     * @param item Outer CBOR data item expected to be a (typically `Tag 24`-tagged) [CborByteString].
     * @param config Decoder configuration applied to the embedded CBOR item.
     * @param requireTag Whether `Tag 24` must be present on [item].
     * @param ignoreOuterTags Whether additional outer tags enclosing `Tag 24` are permitted.
     * @return The decoded embedded [CborDataItem].
     * @throws CborException If [item] is not a valid embedded CBOR byte string or the embedded payload is invalid.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeEmbeddedCbor(
        item: CborDataItem,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        requireTag: Boolean = true,
        ignoreOuterTags: Boolean = false,
    ): CborDataItem = CborEmbedded.decode(item, config, requireTag, ignoreOuterTags)

    /**
     * Decodes outer CBOR wire [bytes] and the enclosed `Tag 24` embedded CBOR item.
     *
     * @param bytes Outer CBOR wire bytes encoding an embedded CBOR byte string.
     * @param config Decoder configuration applied to both outer and embedded decoding.
     * @param requireTag Whether `Tag 24` must be present on the decoded outer byte string.
     * @param ignoreOuterTags Whether additional outer tags enclosing `Tag 24` are permitted.
     * @return The decoded embedded [CborDataItem].
     * @throws CborException If either the outer wire item or embedded CBOR payload is invalid.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeEmbeddedCbor(
        bytes: ByteArray,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        requireTag: Boolean = true,
        ignoreOuterTags: Boolean = false,
    ): CborDataItem = CborEmbedded.decode(bytes, config, requireTag, ignoreOuterTags)

    /**
     * Unwraps a definite or chunked `Tag 24` [CborByteString] and decodes zero or more concatenated embedded CBOR items.
     *
     * @param item Outer CBOR data item expected to be a (typically `Tag 24`-tagged) [CborByteString].
     * @param config Decoder configuration applied to the embedded CBOR sequence.
     * @param requireTag Whether `Tag 24` must be present on [item].
     * @param ignoreOuterTags Whether additional outer tags enclosing `Tag 24` are permitted.
     * @return Decoded embedded items in wire order.
     * @throws CborException If [item] is not a valid embedded CBOR byte string or the embedded sequence is invalid.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeEmbeddedCborSequence(
        item: CborDataItem,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        requireTag: Boolean = true,
        ignoreOuterTags: Boolean = false,
    ): List<CborDataItem> = CborEmbedded.decodeSequence(item, config, requireTag, ignoreOuterTags)

    /**
     * Decodes outer CBOR wire [bytes] and the enclosed `Tag 24` embedded CBOR sequence.
     *
     * @param bytes Outer CBOR wire bytes encoding an embedded CBOR byte string.
     * @param config Decoder configuration applied to both outer and embedded decoding.
     * @param requireTag Whether `Tag 24` must be present on the decoded outer byte string.
     * @param ignoreOuterTags Whether additional outer tags enclosing `Tag 24` are permitted.
     * @return Decoded embedded items in wire order.
     * @throws CborException If either the outer wire item or embedded CBOR sequence is invalid.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeEmbeddedCborSequence(
        bytes: ByteArray,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        requireTag: Boolean = true,
        ignoreOuterTags: Boolean = false,
    ): List<CborDataItem> = CborEmbedded.decodeSequence(bytes, config, requireTag, ignoreOuterTags)

    /**
     * Returns a genuinely read-only [LongByteBuffer] (`isReadOnly == true`) over the exact parsed CBOR wire bytes of [item], or `null` if unavailable.
     *
     * Includes any enclosing [CborTag] headers when both [item] and every enclosing tag retain their original wire bytes.
     * Returns `null` if [item] was constructed in memory, if any enclosing [CborTag] lacks retained wire bytes, or if
     * subsequent container mutation invalidated the retained slice.
     *
     * @param item CBOR data item whose retained wire slice is requested.
     * @return A read-only [LongByteBuffer] over the exact parsed CBOR bytes, or `null`.
     */
    @JvmStatic
    public fun rawSliceOrNull(item: CborDataItem): LongByteBuffer? {
        val firstTag = item.tag
        if (firstTag == null) {
            val body = item.cbor ?: return null
            val readOnly = if (body.isReadOnly) body else body.asReadOnly()
            return readOnly.asLongByteBuffer()
        }
        if (item.isMultiSlabRawWire() && item.cbor == null) {
            return null
        }
        var totalBytes = item.rawByteSizeOrNull() ?: return null
        if (firstTag.tag == null) {
            val tagBytes = firstTag.rawByteSizeOrNull() ?: return null
            totalBytes += tagBytes
            if (totalBytes <= Int.MAX_VALUE) {
                val combined = ByteArray(totalBytes.toInt())
                val afterTag = firstTag.writeRawWireToByteArray(combined, 0)
                item.writeRawWireToByteArray(combined, afterTag)
                return LongByteBuffer.wrap(combined).asReadOnly()
            }
            val combined = java.lang.foreign.Arena.ofAuto().allocate(totalBytes)
            val afterTag = firstTag.writeRawWireToSegment(combined, 0L)
            item.writeRawWireToSegment(combined, afterTag)
            return combined.asReadOnly().asLongByteBuffer()
        }
        val tags = ArrayList<CborTag>(4)
        var current: CborTag? = firstTag
        while (current != null) {
            val tagBytes = current.rawByteSizeOrNull() ?: return null
            tags.add(current)
            totalBytes += tagBytes
            current = current.tag
        }
        if (totalBytes > Int.MAX_VALUE) {
            val combined = java.lang.foreign.Arena.ofAuto().allocate(totalBytes)
            var pos = 0L
            for (i in tags.lastIndex downTo 0) {
                pos = tags[i].writeRawWireToSegment(combined, pos)
            }
            item.writeRawWireToSegment(combined, pos)
            return combined.asReadOnly().asLongByteBuffer()
        }
        val combined = ByteArray(totalBytes.toInt())
        var pos = 0
        for (i in tags.lastIndex downTo 0) {
            pos = tags[i].writeRawWireToByteArray(combined, pos)
        }
        item.writeRawWireToByteArray(combined, pos)
        return LongByteBuffer.wrap(combined).asReadOnly()
    }

    /**
     * Returns a [ByteArray] copy of the exact parsed CBOR wire bytes of [item], or `null` if unavailable.
     *
     * Includes any enclosing [CborTag] headers when both [item] and every enclosing tag retain their original wire bytes.
     * Returns `null` if [item] was constructed in memory, if any enclosing [CborTag] lacks retained wire bytes, or if
     * subsequent container mutation invalidated the retained slice.
     *
     * @param item CBOR data item whose retained wire bytes are requested.
     * @return A newly allocated [ByteArray] containing the exact parsed CBOR bytes, or `null`.
     */
    @JvmStatic
    public fun rawBytesOrNull(item: CborDataItem): ByteArray? {
        if (item.tag == null && (item is CborInteger || item is CborSimpleValue || item is CborFloat)) {
            val len = item.rawByteSizeOrNull()?.toInt() ?: return null
            val out = ByteArray(len)
            item.writeRawWireToByteArray(out, 0)
            return out
        }
        return rawSliceOrNull(item)?.toByteArray()
    }

    /**
     * Locks [item]'s retained wire slice so encoders emit its exact parsed CBOR bytes verbatim until invalidated by container mutation.
     *
     * Takes precedence even when `retainParsedSlices = false` or canonical encoding mode is active. Has no effect if
     * [item] was constructed in memory without a complete parsed wire slice.
     *
     * @param T Concrete [CborDataItem] subtype of [item].
     * @param item Decoded CBOR data item to lock.
     * @return The same [item] instance for fluent chaining.
     */
    @JvmStatic
    public fun <T : CborDataItem> lockRawSlice(item: T): T {
        item.markRawSliceLocked()
        return item
    }

    /**
     * Returns whether [item] holds a complete parsed wire slice that is currently locked via [lockRawSlice].
     *
     * @param item CBOR data item to inspect.
     * @return `true` if [item] has a locked wire slice that has not been invalidated by container mutation.
     */
    @JvmStatic
    public fun isRawSliceLocked(item: CborDataItem): Boolean = item.checkRawSliceLocked()

    /**
     * Returns a deep-cloned copy of [item] whose retained CBOR wire slices and byte-string buffers are detached from any enclosing buffer or container.
     *
     * Copies retained slices up to `Int.MAX_VALUE - 8` bytes into a compact heap [ByteArray] and falls back to a
     * garbage-collected off-heap auto arena for payloads larger than 2 GiB, holding no parent links to any enclosing
     * [CborArray] or [CborMap] and without re-parsing CBOR wire bytes.
     *
     * @param T Concrete [CborDataItem] subtype of [item].
     * @param item Decoded or in-memory CBOR item to detach.
     * @return A detached deep copy of [item].
     */
    @JvmStatic
    public fun <T : CborDataItem> detachRawSlice(item: T): T = detachDataItemTree(item, unmodifiableMaps = false)

    /**
     * Kotlin-only variant of [detachRawSlice] that marks detached [CborMap] instances in the returned tree as unmodifiable.
     *
     * Hidden from Java callers via `@JvmSynthetic`. Copies retained slices up to `Int.MAX_VALUE - 8` bytes into a
     * compact heap [ByteArray] and falls back to a garbage-collected off-heap auto arena for payloads larger than 2 GiB.
     *
     * @param T Concrete [CborDataItem] subtype of [item].
     * @param item Decoded or in-memory CBOR item to detach.
     * @return A detached deep copy of [item] with unmodifiable map storage.
     */
    @JvmSynthetic
    public fun <T : CborDataItem> detachRawSliceUnmodifiable(item: T): T = detachDataItemTree(item, unmodifiableMaps = true)

    /**
     * Kotlin-only helper reporting whether [map] retains an explicit duplicate-preserving entry list.
     *
     * Hidden from Java callers via `@JvmSynthetic`.
     *
     * @param map Decoded or in-memory CBOR map to inspect.
     * @return `true` if [map] holds preserved duplicate key-value pairs from `KEEP_ALL` decoding or `CborMap.fromEntries`.
     */
    @JvmSynthetic
    public fun hasRetainedDuplicatePairs(map: CborMap): Boolean = map.internalEntryPairs() != null

    private fun validateArrayBounds(
        size: Int,
        offset: Int,
        length: Int,
    ) {
        require(offset >= 0 && length >= 0 && offset <= size - length) {
            "Slice (offset=$offset, length=$length) out of bounds for array of size $size"
        }
    }

    private fun decodeSegmentFirst(
        segment: MemorySegment,
        baseOffset: Long,
        config: CborDecoderConfig,
    ): CborDecodeResult =
        CborSliceParsers.decodeFirst(
            segment = segment,
            baseOffset = baseOffset,
            config = config,
            initialDepth = 0,
        )
}

private const val MAX_DETACH_HEAP_SLICE_BYTES: Long = (Int.MAX_VALUE - 8).toLong()

private fun mixSpanBaseHash(hash: Int): Int {
    val h = hash * -0x61c88647
    return h xor (h ushr 16)
}

private fun <T : CborDataItem> detachDataItemTree(
    root: T,
    unmodifiableMaps: Boolean = false,
): T {
    val rootRaw = if (root is CborDiscreteNumber || root is CborOther) null else root.rawWireOrNull()
    var compactBytes: ByteArray? = null
    var compactSeg: MemorySegment? = null
    var rootTotalBytes = 0L

    var singleBase: Any? = null
    var singleIsNative = false
    var singleSrcStart = 0L
    var singleSrcEnd = 0L

    var spanCount = 0
    var spanBases: Array<Any?>? = null
    var spanSrcStarts: LongArray? = null
    var spanSrcEnds: LongArray? = null
    var spanDstStarts: LongArray? = null
    var spanHashHeads: IntArray? = null
    var spanHashNext: IntArray? = null

    when (rootRaw) {
        is ByteArray -> {
            val off = root.rawWireOffset()
            val len = root.rawWireLength()
            if (off >= 0 && len >= 0 && off <= rootRaw.size - len) {
                singleBase = rootRaw
                singleSrcStart = off.toLong()
                singleSrcEnd = (off + len).toLong()
                rootTotalBytes = len.toLong()
                compactBytes = rootRaw.copyOfRange(off, off + len)
            }
        }
        is MemorySegment -> {
            val segOff = root.rawWireOffset().toLong()
            val segLen = if (root.rawWireLength() >= 0) root.rawWireLength().toLong() else rootRaw.byteSize()
            if (segOff >= 0L && segLen >= 0L && segOff <= rootRaw.byteSize() - segLen) {
                val addr = rootRaw.address() + segOff
                val hb = if (rootRaw.isNative) null else rootRaw.heapBase().orElse(null) as? ByteArray
                if (hb != null) {
                    singleBase = hb
                    singleIsNative = false
                } else if (rootRaw.isNative) {
                    singleBase = rootRaw
                    singleIsNative = true
                }
                singleSrcStart = addr
                singleSrcEnd = addr + segLen
                rootTotalBytes = segLen
                if (segLen <= MAX_DETACH_HEAP_SLICE_BYTES) {
                    val lenInt = segLen.toInt()
                    val out = ByteArray(lenInt)
                    if (lenInt > 0) {
                        MemorySegment.copy(rootRaw, ValueLayout.JAVA_BYTE, segOff, out, 0, lenInt)
                    }
                    compactBytes = out
                } else {
                    val out = java.lang.foreign.Arena.ofAuto().allocate(segLen)
                    MemorySegment.copy(rootRaw, segOff, out, 0L, segLen)
                    compactSeg = out
                }
            }
        }
        is MultiSlabSlice -> {
            val segs = rootRaw.segments
            val n = segs.size
            val totalLen = rootRaw.byteLength
            rootTotalBytes = totalLen
            val bases = arrayOfNulls<Any>(n)
            val srcStarts = LongArray(n)
            val srcEnds = LongArray(n)
            val dstStarts = LongArray(n)
            var dstCursor = 0L
            if (totalLen <= MAX_DETACH_HEAP_SLICE_BYTES) {
                val out = ByteArray(totalLen.toInt())
                for (i in 0 until n) {
                    val seg = segs[i]
                    val segBytes = seg.byteSize()
                    bases[i] = if (seg.isNative) null else seg.heapBase().orElse(null) as? ByteArray
                    val addr = seg.address()
                    srcStarts[i] = addr
                    srcEnds[i] = addr + segBytes
                    dstStarts[i] = dstCursor
                    val chunkInt = segBytes.toInt()
                    if (chunkInt > 0) {
                        MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, 0L, out, dstCursor.toInt(), chunkInt)
                        dstCursor += segBytes
                    }
                }
                compactBytes = out
            } else {
                val out = java.lang.foreign.Arena.ofAuto().allocate(totalLen)
                for (i in 0 until n) {
                    val seg = segs[i]
                    val segBytes = seg.byteSize()
                    bases[i] = if (seg.isNative) null else seg.heapBase().orElse(null) as? ByteArray
                    val addr = seg.address()
                    srcStarts[i] = addr
                    srcEnds[i] = addr + segBytes
                    dstStarts[i] = dstCursor
                    if (segBytes > 0L) {
                        MemorySegment.copy(seg, 0L, out, dstCursor, segBytes)
                        dstCursor += segBytes
                    }
                }
                compactSeg = out
            }
            spanCount = n
            spanBases = bases
            spanSrcStarts = srcStarts
            spanSrcEnds = srcEnds
            spanDstStarts = dstStarts
            if (n > 8) {
                var cap = 16
                while (cap < n * 2) cap = cap shl 1
                val mask = cap - 1
                val heads = IntArray(cap) { -1 }
                val next = IntArray(n) { -1 }
                for (i in n - 1 downTo 0) {
                    val b = bases[i] ?: continue
                    val slot = mixSpanBaseHash(System.identityHashCode(b)) and mask
                    next[i] = heads[slot]
                    heads[slot] = i
                }
                spanHashHeads = heads
                spanHashNext = next
            }
        }
    }

    var detachedWireObj: Any? = null
    var detachedWireOff = 0
    var detachedWireLen = -1

    fun assignCompactTargetRange(
        dstStart: Long,
        byteLen: Long,
    ) {
        val cBytes = compactBytes
        if (cBytes != null) {
            detachedWireObj = cBytes
            detachedWireOff = dstStart.toInt()
            detachedWireLen = byteLen.toInt()
            return
        }
        val cSeg = compactSeg!!
        if (dstStart <= Int.MAX_VALUE.toLong() && byteLen <= Int.MAX_VALUE.toLong()) {
            detachedWireObj = cSeg
            detachedWireOff = dstStart.toInt()
            detachedWireLen = byteLen.toInt()
        } else {
            detachedWireObj = cSeg.asSlice(dstStart, byteLen)
            detachedWireOff = 0
            detachedWireLen = -1
        }
    }

    fun findSpanIndex(
        base: ByteArray?,
        isNative: Boolean,
        srcAddr: Long,
        byteLen: Long,
    ): Int {
        if (spanCount == 0) return -1
        val bases = spanBases!!
        val starts = spanSrcStarts!!
        val ends = spanSrcEnds!!
        val endAddr = srcAddr + byteLen
        if (!isNative && base != null) {
            val heads = spanHashHeads
            if (heads != null) {
                val next = spanHashNext!!
                var i = heads[mixSpanBaseHash(System.identityHashCode(base)) and (heads.size - 1)]
                while (i >= 0) {
                    if (bases[i] === base && srcAddr >= starts[i] && endAddr <= ends[i]) {
                        return i
                    }
                    i = next[i]
                }
                return -1
            }
            for (i in 0 until spanCount) {
                if (bases[i] === base && srcAddr >= starts[i] && endAddr <= ends[i]) {
                    return i
                }
            }
            return -1
        }
        if (isNative) {
            for (i in 0 until spanCount) {
                if (bases[i] == null && srcAddr >= starts[i] && endAddr <= ends[i]) {
                    return i
                }
            }
        }
        return -1
    }

    fun detachNonScalarWire(item: CborDataItem) {
        detachedWireObj = null
        detachedWireOff = 0
        detachedWireLen = -1
        if (!item.hasRawWire) return
        val raw = item.rawWireOrNull() ?: return
        val hasCompactTarget = compactBytes != null || compactSeg != null

        if (hasCompactTarget && raw === rootRaw &&
            (
                (raw !is ByteArray && raw !is MemorySegment) ||
                    (item.rawWireOffset() == root.rawWireOffset() && item.rawWireLength() == root.rawWireLength())
            )
        ) {
            assignCompactTargetRange(0L, rootTotalBytes)
            return
        }

        when (raw) {
            is ByteArray -> {
                val off = item.rawWireOffset()
                val len = item.rawWireLength()
                val offLong = off.toLong()
                val lenLong = len.toLong()
                if (hasCompactTarget) {
                    if (!singleIsNative && singleBase === raw && offLong >= singleSrcStart && offLong + lenLong <= singleSrcEnd) {
                        assignCompactTargetRange(offLong - singleSrcStart, lenLong)
                        return
                    }
                    val spanIdx = findSpanIndex(raw, isNative = false, srcAddr = offLong, byteLen = lenLong)
                    if (spanIdx >= 0) {
                        val dstStart = spanDstStarts!![spanIdx] + (offLong - spanSrcStarts!![spanIdx])
                        assignCompactTargetRange(dstStart, lenLong)
                        return
                    }
                }
                val copy = raw.copyOfRange(off, off + len)
                detachedWireObj = copy
                detachedWireOff = 0
                detachedWireLen = len
            }
            is MemorySegment -> {
                val segOff = item.rawWireOffset().toLong()
                val segLen = if (item.rawWireLength() >= 0) item.rawWireLength().toLong() else raw.byteSize()
                val addr = raw.address() + segOff
                if (hasCompactTarget) {
                    val isNat = raw.isNative
                    val hb = if (isNat) null else raw.heapBase().orElse(null) as? ByteArray
                    if (singleIsNative && isNat && singleBase != null && addr >= singleSrcStart && addr + segLen <= singleSrcEnd) {
                        assignCompactTargetRange(addr - singleSrcStart, segLen)
                        return
                    }
                    if (!singleIsNative && hb != null && singleBase === hb && addr >= singleSrcStart && addr + segLen <= singleSrcEnd) {
                        assignCompactTargetRange(addr - singleSrcStart, segLen)
                        return
                    }
                    val spanIdx = findSpanIndex(hb, isNative = isNat, srcAddr = addr, byteLen = segLen)
                    if (spanIdx >= 0) {
                        val dstStart = spanDstStarts!![spanIdx] + (addr - spanSrcStarts!![spanIdx])
                        assignCompactTargetRange(dstStart, segLen)
                        return
                    }
                }
                if (segLen <= MAX_DETACH_HEAP_SLICE_BYTES) {
                    val lenInt = segLen.toInt()
                    val copy = ByteArray(lenInt)
                    if (lenInt > 0) {
                        MemorySegment.copy(raw, ValueLayout.JAVA_BYTE, segOff, copy, 0, lenInt)
                    }
                    detachedWireObj = copy
                    detachedWireOff = 0
                    detachedWireLen = lenInt
                } else {
                    val copy = java.lang.foreign.Arena.ofAuto().allocate(segLen)
                    MemorySegment.copy(raw, segOff, copy, 0L, segLen)
                    detachedWireObj = copy
                    detachedWireOff = 0
                    detachedWireLen = -1
                }
            }
            is MultiSlabSlice -> {
                val totalLen = raw.byteLength
                val dSegs = raw.segments
                if (hasCompactTarget && spanCount > 0 && dSegs.isNotEmpty()) {
                    val firstSeg = dSegs[0]
                    val firstNat = firstSeg.isNative
                    val firstHb = if (firstNat) null else firstSeg.heapBase().orElse(null) as? ByteArray
                    val firstAddr = firstSeg.address()
                    val firstLen = firstSeg.byteSize()
                    val startIdx = findSpanIndex(firstHb, isNative = firstNat, srcAddr = firstAddr, byteLen = firstLen)
                    val endIdx = startIdx + dSegs.size - 1
                    if (startIdx >= 0 && endIdx < spanCount) {
                        val starts = spanSrcStarts!!
                        val ends = spanSrcEnds!!
                        val dsts = spanDstStarts!!
                        val bases = spanBases!!
                        val lastSeg = dSegs[dSegs.lastIndex]
                        val lastNat = lastSeg.isNative
                        val lastHb = if (lastNat) null else lastSeg.heapBase().orElse(null) as? ByteArray
                        val lastEndAddr = lastSeg.address() + lastSeg.byteSize()
                        val matchesEnd =
                            (if (lastNat) bases[endIdx] == null else bases[endIdx] === lastHb) &&
                                lastSeg.address() >= starts[endIdx] &&
                                lastEndAddr <= ends[endIdx]
                        if (matchesEnd) {
                            val dstStart = dsts[startIdx] + (firstAddr - starts[startIdx])
                            val dstEnd = dsts[endIdx] + (lastEndAddr - starts[endIdx])
                            if (dstEnd - dstStart == totalLen && dstEnd <= rootTotalBytes) {
                                assignCompactTargetRange(dstStart, totalLen)
                                return
                            }
                        }
                    }
                }
                if (totalLen <= MAX_DETACH_HEAP_SLICE_BYTES) {
                    val copy = ByteArray(totalLen.toInt())
                    var dstPos = 0
                    for (seg in dSegs) {
                        val n = seg.byteSize().toInt()
                        if (n > 0) {
                            MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, 0L, copy, dstPos, n)
                            dstPos += n
                        }
                    }
                    detachedWireObj = copy
                    detachedWireOff = 0
                    detachedWireLen = copy.size
                } else {
                    val copy = java.lang.foreign.Arena.ofAuto().allocate(totalLen)
                    var dstPos = 0L
                    for (seg in dSegs) {
                        val n = seg.byteSize()
                        if (n > 0L) {
                            MemorySegment.copy(seg, 0L, copy, dstPos, n)
                            dstPos += n
                        }
                    }
                    detachedWireObj = copy
                    detachedWireOff = 0
                    detachedWireLen = -1
                }
            }
        }
    }

    fun detachTagChain(tag: CborTag?): CborTag? = tag

    fun isLeaf(item: CborDataItem): Boolean =
        when (item) {
            is CborInteger, is CborSimpleValue, is CborFloat -> true
            is CborByteString ->
                (!item.chunked && item.rawChunks == null) ||
                    (item.rawChunks as? LazySliceByteChunkList)?.isMaterialized == false
            is CborTextString ->
                !item.chunked ||
                    (item.rawChunksOrNull as? LazySliceTextChunkList)?.isMaterialized == false
            is CborArray -> item.lazyStorageOrNull()?.isMaterialized == false
            is CborMap -> item.lazyStorageOrNull()?.isMaterialized == false
        }

    fun finishFlags(
        orig: CborDataItem,
        cloned: CborDataItem,
    ): CborDataItem {
        if (orig is CborByteString && cloned is CborByteString) {
            cloned.parsedDepth = orig.parsedDepth
        } else if (orig is CborArray && cloned is CborArray) {
            cloned.headerWidthIndicator = orig.headerWidthIndicator
            if (cloned.headerWidthIndicator >= 0 && !cloned.hasRawWire) {
                cloned.registerCachedSubtree()
            }
        } else if (orig is CborMap && cloned is CborMap) {
            cloned.headerWidthIndicator = orig.headerWidthIndicator
            if (cloned.headerWidthIndicator >= 0 && !cloned.hasRawWire) {
                cloned.registerCachedSubtree()
            }
        }
        if (orig.rawSliceLocked && cloned.hasCompleteRawSlice()) {
            cloned.rawSliceLocked = true
        }
        if (orig.droppedDuplicateSliceHazard && cloned.hasRawWire) {
            cloned.droppedDuplicateSliceHazard = true
        }
        return cloned
    }

    fun detachLeaf(item: CborDataItem): CborDataItem {
        val newTag = detachTagChain(item.tag)
        val cloned: CborDataItem =
            when (item) {
                is CborInteger ->
                    CborInteger.trustedWithWidthCode(
                        item.ulongValue,
                        item.majorType,
                        newTag,
                        item.wireWidthCode,
                        item.cachedBigIntegerOrNull(),
                    )
                is CborSimpleValue -> {
                    val code = item.wireWidthCode
                    when {
                        code != 0 -> CborSimpleValue.trustedWithWidthCode(item.value, item.type, newTag, code)
                        item.cborSimpleValueType == CborSimpleValueType.RESERVED ->
                            CborSimpleValue(CborSimpleValueType.RESERVED, newTag)
                        else -> CborSimpleValue.trustedWithWidthCode(item.value, item.type, newTag, 0)
                    }
                }
                is CborFloat -> CborFloat.trustedWithWidthCode(item.value, item.type, newTag, item.wireWidthCode)
                is CborByteString -> {
                    val lazyChunks = item.rawChunks as? LazySliceByteChunkList
                    if (lazyChunks != null && !lazyChunks.isMaterialized) {
                        detachNonScalarWire(item)
                        val w = detachedWireObj!!
                        val copyLazy = lazyChunks.copyForDetachedWire(w, detachedWireOff, detachedWireLen)
                        CborByteString.trustedSlice(
                            newTag,
                            w,
                            detachedWireOff,
                            detachedWireLen,
                            chunked = true,
                            chunks = copyLazy,
                            preserveChunkedFraming = item.preserveChunkedFraming,
                        ).also {
                            copyLazy.owner = it
                        }
                    } else {
                        detachNonScalarWire(item)
                        val w = detachedWireObj
                        if (w != null) {
                            CborByteString.trustedSlice(
                                newTag,
                                w,
                                detachedWireOff,
                                detachedWireLen,
                                preserveChunkedFraming = item.preserveChunkedFraming,
                            )
                        } else {
                            CborByteString(
                                buffer = LongByteBuffer.wrap(item.toByteArray()),
                                tag = newTag,
                                chunked = false,
                                preserveChunkedFraming = item.preserveChunkedFraming,
                            )
                        }
                    }
                }
                is CborTextString -> {
                    val lazyChunks = item.rawChunksOrNull as? LazySliceTextChunkList
                    if (lazyChunks != null && !lazyChunks.isMaterialized) {
                        detachNonScalarWire(item)
                        val w = detachedWireObj!!
                        val copyLazy = lazyChunks.copyForDetachedWire(w, detachedWireOff, detachedWireLen)
                        CborTextString.trustedSlice(
                            newTag,
                            w,
                            detachedWireOff,
                            detachedWireLen,
                            chunked = true,
                            chunks = copyLazy,
                            value = item.cachedValueOrNull(),
                        )
                    } else {
                        detachNonScalarWire(item)
                        val w = detachedWireObj
                        if (w != null) {
                            CborTextString.trustedSlice(newTag, w, detachedWireOff, detachedWireLen, value = item.cachedValueOrNull())
                        } else {
                            CborTextString(item.value, tag = newTag)
                        }
                    }
                }
                is CborArray -> {
                    val lazy = item.lazyStorageOrNull()!!
                    detachNonScalarWire(item)
                    val w = detachedWireObj!!
                    val copyLazy = lazy.copyForDetachedWire(w, detachedWireOff, detachedWireLen, unmodifiableMaps)
                    CborArray.trustedLazy(
                        lazyItems = copyLazy,
                        tag = newTag,
                        cbor = w,
                        chunked = item.chunked,
                        preserveIndefiniteFraming = item.preserveIndefiniteFraming,
                        wireOffset = detachedWireOff,
                        wireLength = detachedWireLen,
                    )
                }
                is CborMap -> {
                    val lazy = item.lazyStorageOrNull()!!
                    detachNonScalarWire(item)
                    val w = detachedWireObj!!
                    val effectiveUnmodifiable = unmodifiableMaps || item.isUnmodifiable
                    val copyLazy = lazy.copyForDetachedWire(w, detachedWireOff, detachedWireLen, effectiveUnmodifiable)
                    CborMap.trustedLazy(
                        lazyItems = copyLazy,
                        tag = newTag,
                        cbor = w,
                        chunked = item.chunked,
                        preserveEntryOrder = item.preserveEntryOrder,
                        allowDuplicateKeys = item.allowDuplicateKeys,
                        unmodifiable = effectiveUnmodifiable,
                        wireOffset = detachedWireOff,
                        wireLength = detachedWireLen,
                    )
                }
            }
        return finishFlags(item, cloned)
    }

    if (isLeaf(root)) {
        @Suppress("UNCHECKED_CAST")
        return detachLeaf(root) as T
    }

    class DetachStep(val orig: CborDataItem) {
        val srcArray: Array<CborDataItem>?
        val childList: List<CborDataItem>?
        val explicitPairs: List<Pair<CborDataItem, CborDataItem>>?
        val srcFlatKvs: Array<CborDataItem>?
        val mapIter: Iterator<Map.Entry<CborDataItem, CborDataItem>>?

        var index: Int = 0
        var inMapValue: Boolean = false
        var builtKey: CborDataItem? = null
        var curMapValue: CborDataItem? = null

        val byteChunks: ArrayList<CborByteString>?
        val textChunks: ArrayList<CborTextString>?
        val dstArray: Array<CborDataItem?>?
        val arrayItems: ArrayList<CborDataItem>?
        val dstFlatKvs: Array<CborDataItem?>?
        val mapItems: LinkedHashMap<CborDataItem, CborDataItem>?
        val rawPairs: ArrayList<Pair<CborDataItem, CborDataItem>>?

        init {
            when (orig) {
                is CborArray -> {
                    orig.ensureMaterializedForRead()
                    val arr = orig.rawArrayOrNull()
                    srcArray = arr
                    childList = if (arr == null) orig.rawListOrNull() else null
                    explicitPairs = null
                    srcFlatKvs = null
                    mapIter = null
                    byteChunks = null
                    textChunks = null
                    dstArray = if (arr != null && arr.isNotEmpty()) arrayOfNulls(arr.size) else null
                    arrayItems = if (arr == null) ArrayList(childList!!.size) else null
                    dstFlatKvs = null
                    mapItems = null
                    rawPairs = null
                }
                is CborMap -> {
                    orig.ensureMaterializedForRead()
                    val pairs = orig.internalEntryPairs()
                    val kvs = if (pairs == null) orig.flatKvsOrNull() else null
                    val backingMap = if (pairs == null && kvs == null) orig.mapStorageOrNull() else null
                    srcArray = null
                    childList = null
                    explicitPairs = pairs
                    srcFlatKvs = kvs
                    mapIter = backingMap?.entries?.iterator()
                    byteChunks = null
                    textChunks = null
                    dstArray = null
                    arrayItems = null
                    if (kvs != null) {
                        dstFlatKvs = if (kvs.isEmpty()) null else arrayOfNulls(kvs.size)
                        mapItems = null
                        rawPairs = null
                    } else {
                        dstFlatKvs = null
                        val entryCount = pairs?.size ?: backingMap!!.size
                        val cap =
                            if (entryCount > 12) {
                                minOf((entryCount.toLong() * 4L) / 3L + 2L, Int.MAX_VALUE.toLong()).toInt()
                            } else {
                                maxOf(4, entryCount * 2)
                            }
                        mapItems = LinkedHashMap(cap)
                        rawPairs = if (pairs != null) ArrayList(pairs.size) else null
                    }
                }
                is CborByteString -> {
                    val kids = if (orig.chunked) orig.chunkItems() else orig.rawChunks
                    srcArray = null
                    childList = kids
                    explicitPairs = null
                    srcFlatKvs = null
                    mapIter = null
                    byteChunks = ArrayList(kids?.size ?: 0)
                    textChunks = null
                    dstArray = null
                    arrayItems = null
                    dstFlatKvs = null
                    mapItems = null
                    rawPairs = null
                }
                is CborTextString -> {
                    val kids = orig.previewChunks()
                    srcArray = null
                    childList = kids
                    explicitPairs = null
                    srcFlatKvs = null
                    mapIter = null
                    byteChunks = null
                    textChunks = ArrayList(kids.size)
                    dstArray = null
                    arrayItems = null
                    dstFlatKvs = null
                    mapItems = null
                    rawPairs = null
                }
                else -> error("Unexpected container ${orig.javaClass.simpleName}")
            }
        }
    }

    val work = ArrayList<DetachStep>(8)
    work.add(DetachStep(root))

    while (true) {
        val top = work[work.lastIndex]
        val container = top.orig
        if (container !is CborMap) {
            val sArr = top.srcArray
            if (sArr != null) {
                if (top.index < sArr.size) {
                    val slot = top.index++
                    val child = sArr[slot]
                    if (!isLeaf(child)) {
                        work.add(DetachStep(child))
                    } else {
                        top.dstArray!![slot] = detachLeaf(child)
                    }
                    continue
                }
            } else {
                val kids = top.childList!!
                if (top.index < kids.size) {
                    val child = kids[top.index++]
                    if (!isLeaf(child)) {
                        work.add(DetachStep(child))
                    } else {
                        val built = detachLeaf(child)
                        when (container) {
                            is CborByteString -> top.byteChunks!!.add(built as CborByteString)
                            is CborTextString -> top.textChunks!!.add(built as CborTextString)
                            is CborArray -> top.arrayItems!!.add(built)
                            else -> error("Unexpected container ${container.javaClass.simpleName}")
                        }
                    }
                    continue
                }
            }
        } else {
            val kvs = top.srcFlatKvs
            if (kvs != null) {
                if (top.index < kvs.size) {
                    if (!top.inMapValue) {
                        top.inMapValue = true
                        val k = kvs[top.index]
                        if (!isLeaf(k)) {
                            work.add(DetachStep(k))
                        } else {
                            top.builtKey = detachLeaf(k)
                        }
                        continue
                    } else {
                        top.inMapValue = false
                        val base = top.index
                        top.index = base + 2
                        val v = kvs[base + 1]
                        if (!isLeaf(v)) {
                            work.add(DetachStep(v))
                        } else {
                            val dst = top.dstFlatKvs!!
                            dst[base] = top.builtKey!!
                            dst[base + 1] = detachLeaf(v)
                            top.builtKey = null
                        }
                        continue
                    }
                }
            } else {
                val pairs = top.explicitPairs
                if (pairs != null) {
                    if (top.index < pairs.size) {
                        val pair = pairs[top.index]
                        if (!top.inMapValue) {
                            top.inMapValue = true
                            val k = pair.first
                            if (!isLeaf(k)) {
                                work.add(DetachStep(k))
                            } else {
                                top.builtKey = detachLeaf(k)
                            }
                            continue
                        } else {
                            top.inMapValue = false
                            top.index++
                            val v = pair.second
                            if (!isLeaf(v)) {
                                work.add(DetachStep(v))
                            } else {
                                val kBuilt = top.builtKey!!
                                top.builtKey = null
                                val vBuilt = detachLeaf(v)
                                top.mapItems!![kBuilt] = vBuilt
                                top.rawPairs!!.add(kBuilt to vBuilt)
                            }
                            continue
                        }
                    }
                } else {
                    val iter = top.mapIter!!
                    if (!top.inMapValue) {
                        if (iter.hasNext()) {
                            val entry = iter.next()
                            top.curMapValue = entry.value
                            top.inMapValue = true
                            val k = entry.key
                            if (!isLeaf(k)) {
                                work.add(DetachStep(k))
                            } else {
                                top.builtKey = detachLeaf(k)
                            }
                            continue
                        }
                    } else {
                        val v = top.curMapValue!!
                        top.curMapValue = null
                        top.inMapValue = false
                        if (!isLeaf(v)) {
                            work.add(DetachStep(v))
                        } else {
                            val kBuilt = top.builtKey!!
                            top.builtKey = null
                            top.mapItems!![kBuilt] = detachLeaf(v)
                        }
                        continue
                    }
                }
            }
        }

        work.removeAt(work.lastIndex)
        val newTag = detachTagChain(container.tag)
        detachNonScalarWire(container)
        val newBody = detachedWireObj
        val newOff = detachedWireOff
        val newLen = detachedWireLen
        val finishedRaw: CborDataItem =
            when (container) {
                is CborByteString ->
                    if (newBody != null) {
                        CborByteString.trustedSlice(
                            newTag,
                            newBody,
                            newOff,
                            newLen,
                            chunked = container.chunked,
                            chunks = top.byteChunks!!,
                            preserveChunkedFraming = container.preserveChunkedFraming,
                        )
                    } else if (container.chunked) {
                        CborByteString(
                            buffer = null,
                            tag = newTag,
                            chunked = true,
                            chunks = top.byteChunks!!,
                            preserveChunkedFraming = container.preserveChunkedFraming,
                        )
                    } else {
                        CborByteString(
                            buffer = LongByteBuffer.wrap(container.toByteArray()),
                            tag = newTag,
                            chunked = false,
                            chunks = top.byteChunks!!,
                            preserveChunkedFraming = container.preserveChunkedFraming,
                        )
                    }
                is CborTextString ->
                    if (newBody != null) {
                        CborTextString.trustedSlice(newTag, newBody, newOff, newLen, chunked = true, chunks = top.textChunks!!)
                    } else {
                        CborTextString(value = null, tag = newTag, chunked = true, chunks = top.textChunks!!)
                    }
                is CborArray ->
                    if (top.srcArray != null) {
                        @Suppress("UNCHECKED_CAST")
                        val builtArr =
                            if (top.dstArray == null) {
                                EMPTY_DATA_ITEM_ARRAY
                            } else {
                                top.dstArray as Array<CborDataItem>
                            }
                        CborArray.trustedArray(
                            items = builtArr,
                            tag = newTag,
                            cbor = newBody,
                            chunked = container.chunked,
                            preserveIndefiniteFraming = container.preserveIndefiniteFraming,
                            wireOffset = newOff,
                            wireLength = newLen,
                        )
                    } else {
                        CborArray.trusted(
                            items = top.arrayItems!!,
                            tag = newTag,
                            cbor = newBody,
                            chunked = container.chunked,
                            preserveIndefiniteFraming = container.preserveIndefiniteFraming,
                            wireOffset = newOff,
                            wireLength = newLen,
                        )
                    }
                is CborMap ->
                    if (top.srcFlatKvs != null) {
                        @Suppress("UNCHECKED_CAST")
                        val builtKvs =
                            if (top.dstFlatKvs == null) {
                                EMPTY_DATA_ITEM_ARRAY
                            } else {
                                top.dstFlatKvs as Array<CborDataItem>
                            }
                        CborMap.trustedFlat(
                            kvs = builtKvs,
                            tag = newTag,
                            cbor = newBody,
                            chunked = container.chunked,
                            preserveEntryOrder = container.preserveEntryOrder,
                            allowDuplicateKeys = container.allowDuplicateKeys,
                            unmodifiable = unmodifiableMaps,
                            wireOffset = newOff,
                            wireLength = newLen,
                        )
                    } else if (unmodifiableMaps) {
                        CborMap.trustedUnmodifiable(
                            items = top.mapItems!!,
                            tag = newTag,
                            cbor = newBody,
                            chunked = container.chunked,
                            rawEntryPairs = top.rawPairs,
                            preserveEntryOrder = container.preserveEntryOrder,
                            allowDuplicateKeys = container.allowDuplicateKeys,
                            wireOffset = newOff,
                            wireLength = newLen,
                        )
                    } else {
                        CborMap.trusted(
                            items = top.mapItems!!,
                            tag = newTag,
                            cbor = newBody,
                            chunked = container.chunked,
                            rawEntryPairs = top.rawPairs,
                            preserveEntryOrder = container.preserveEntryOrder,
                            allowDuplicateKeys = container.allowDuplicateKeys,
                            wireOffset = newOff,
                            wireLength = newLen,
                        )
                    }
                else -> error("Unexpected container ${container.javaClass.simpleName}")
            }
        val finished = finishFlags(container, finishedRaw)
        if (work.isEmpty()) {
            @Suppress("UNCHECKED_CAST")
            return finished as T
        }

        val parent = work[work.lastIndex]
        when (parent.orig) {
            is CborByteString -> parent.byteChunks!!.add(finished as CborByteString)
            is CborTextString -> parent.textChunks!!.add(finished as CborTextString)
            is CborArray ->
                if (parent.srcArray != null) {
                    parent.dstArray!![parent.index - 1] = finished
                } else {
                    parent.arrayItems!!.add(finished)
                }
            is CborMap -> {
                if (parent.inMapValue) {
                    parent.builtKey = finished
                } else {
                    val kBuilt = parent.builtKey!!
                    parent.builtKey = null
                    if (parent.srcFlatKvs != null) {
                        val dst = parent.dstFlatKvs!!
                        val base = parent.index - 2
                        dst[base] = kBuilt
                        dst[base + 1] = finished
                    } else {
                        parent.mapItems!![kBuilt] = finished
                        parent.rawPairs?.add(kBuilt to finished)
                    }
                }
            }
            else -> error("Unexpected parent container")
        }
    }
}

@JvmSynthetic
internal fun encodeCanonicalKeyToByteArray(
    item: CborDataItem,
    config: CborEncoderConfig,
): ByteArray = CborDirectEncoder.encodeToByteArray(item, config, inMapKey = true)

@JvmSynthetic
internal fun writeConfiguredItem(
    out: OutputStream,
    root: CborDataItem,
    config: CborEncoderConfig,
    inMapKey: Boolean = false,
) {
    try {
        CborGenerator.encodeItemToOutputStream(out, root, config, inMapKey)
    } catch (e: CharacterCodingException) {
        throw CborException("Invalid UTF-8 string", e)
    }
}

@JvmSynthetic
internal fun validatePlainMapPairUniqueKeys(
    pairs: List<Pair<CborDataItem, CborDataItem>>,
    normalizeBignums: Boolean,
    canonicalizeNaN: Boolean = false,
    seenScratch: HashSet<CborDataItem>? = null,
) {
    if (pairs.size <= 1) {
        if (normalizeBignums && pairs.size == 1) {
            val k = pairs[0].first
            if (!k.isRawSliceLocked && k.tag != null) {
                CborBignum.validateNormalizableTagChain(k)
            }
        }
        return
    }
    val seen = seenScratch?.also { it.clear() } ?: HashSet(pairs.size * 2)
    try {
        for ((k, _) in pairs) {
            val effectiveKey = normalizePlainKeyForDuplicateCheck(k, normalizeBignums, canonicalizeNaN)
            if (!seen.add(effectiveKey)) {
                throw CborException(
                    "Duplicate map key ${previewCborItem(effectiveKey)} during CBOR encoding (enable allowDuplicateMapKeys to permit duplicate keys)",
                )
            }
        }
    } finally {
        seenScratch?.clear()
    }
}

@JvmSynthetic
internal fun validatePlainCborMapUniqueKeysFlat(
    map: CborMap,
    kvs: Array<CborDataItem>,
    normalizeBignums: Boolean,
    canonicalizeNaN: Boolean = false,
    seenScratch: HashSet<CborDataItem>? = null,
) {
    if (map.hasVerifiedPlainKeys(normalizeBignums, canonicalizeNaN)) return
    val count = kvs.size ushr 1
    if (count == 0) {
        map.markPlainKeysVerified(PLAIN_KEYS_BASIC or PLAIN_KEYS_NORMALIZED)
        return
    }
    if (count == 1) {
        val k = kvs[0]
        if (normalizeBignums && !k.isRawSliceLocked && k.tag != null) {
            CborBignum.validateNormalizableTagChain(k)
        }
        return
    }
    var needsHashSet = false
    var allStrictlyImmutable = true
    var hasUnlockedCompositeKey = false
    var hasIntegerKey = false
    var bignumByteStringCount = 0
    var nanFloatCount = 0
    var hasTaggedKey = false
    var i = 0
    while (i < kvs.size) {
        val k = kvs[i]
        val kTag = k.tag
        if (kTag != null) {
            hasTaggedKey = true
            if (normalizeBignums && !k.isRawSliceLocked) {
                CborBignum.validateNormalizableTagChain(k)
            }
        }
        when (k) {
            is CborInteger -> {
                hasIntegerKey = true
            }
            is CborSimpleValue -> {}
            is CborFloat -> {
                if (!k.isRawSliceLocked && k.value.isNaN()) {
                    nanFloatCount++
                    if (canonicalizeNaN && nanFloatCount > 1) {
                        needsHashSet = true
                        break
                    }
                }
            }
            is CborTextString -> {
                if (k.chunked) {
                    needsHashSet = true
                    break
                }
            }
            is CborByteString -> {
                if (k.chunked || k.rawChunks != null || !k.hasUnescapedBuffer) {
                    needsHashSet = true
                    break
                }
                if (normalizeBignums && kTag != null && (kTag.ulongValue == 2uL || kTag.ulongValue == 3uL)) {
                    bignumByteStringCount++
                    if (bignumByteStringCount > 1 || hasIntegerKey) {
                        needsHashSet = true
                        break
                    }
                }
            }
            is CborArray -> {
                if (!k.hasRawWire) {
                    needsHashSet = true
                    break
                }
                if (!k.isRawSliceLocked) {
                    if (normalizeBignums || canonicalizeNaN) {
                        needsHashSet = true
                        break
                    }
                    hasUnlockedCompositeKey = true
                }
                allStrictlyImmutable = false
            }
            is CborMap -> {
                if (k.isUnmodifiable || !k.hasRawWire) {
                    needsHashSet = true
                    break
                }
                if (!k.isRawSliceLocked) {
                    if (normalizeBignums || canonicalizeNaN) {
                        needsHashSet = true
                        break
                    }
                    hasUnlockedCompositeKey = true
                }
                allStrictlyImmutable = false
            }
        }
        if (bignumByteStringCount > 0 && hasIntegerKey) {
            needsHashSet = true
            break
        }
        i += 2
    }
    if (!needsHashSet) {
        if (allStrictlyImmutable || map.hasRawWire) {
            val mask =
                if (bignumByteStringCount == 0 &&
                    nanFloatCount <= 1 &&
                    !hasUnlockedCompositeKey &&
                    (!hasTaggedKey || normalizeBignums)
                ) {
                    PLAIN_KEYS_BASIC or PLAIN_KEYS_NORMALIZED
                } else if (!normalizeBignums && !canonicalizeNaN) {
                    PLAIN_KEYS_BASIC
                } else {
                    0
                }
            if (mask != 0) {
                map.markPlainKeysVerified(mask)
            }
        }
        return
    }
    val seen = seenScratch?.also { it.clear() } ?: HashSet(count * 2)
    try {
        var j = 0
        while (j < kvs.size) {
            val effectiveKey = normalizePlainKeyForDuplicateCheck(kvs[j], normalizeBignums, canonicalizeNaN)
            if (!seen.add(effectiveKey)) {
                throw CborException("Duplicate map key ${previewCborItem(effectiveKey)}")
            }
            j += 2
        }
    } finally {
        seenScratch?.clear()
    }
}

@JvmSynthetic
internal fun validatePlainCborMapUniqueKeysKvSlice(
    map: CborMap,
    entries: Map<CborDataItem, CborDataItem>,
    kvStack: Array<CborDataItem?>,
    base: Int,
    count: Int,
    normalizeBignums: Boolean,
    canonicalizeNaN: Boolean = false,
) {
    if (map.hasVerifiedPlainKeys(normalizeBignums, canonicalizeNaN)) return
    val rawBacking =
        if (entries is CborMap) {
            entries.ensureMaterializedForRead()
            entries.mapStorageOrNull() ?: entries
        } else {
            entries
        }
    val backing = (rawBacking as? LazySliceMutableMap)?.ensureMaterialized() ?: rawBacking
    if (backing is CanonicalMap && backing.isCleanForPlainUniqueKeys(canonicalizeNaN)) return
    if (count == 0) {
        map.markPlainKeysVerified(PLAIN_KEYS_BASIC or PLAIN_KEYS_NORMALIZED)
        return
    }
    if (count == 1) {
        if (normalizeBignums) {
            val k = kvStack[base]!!
            if (!k.isRawSliceLocked && k.tag != null) {
                CborBignum.validateNormalizableTagChain(k)
            }
        }
        return
    }
    val endIdx = base + (count shl 1)
    if (backing is java.util.HashMap<*, *>) {
        var needsHashSet = false
        var allStrictlyImmutable = true
        var hasUnlockedCompositeKey = false
        var hasIntegerKey = false
        var bignumByteStringCount = 0
        var nanFloatCount = 0
        var hasTaggedKey = false
        var i = base
        while (i < endIdx) {
            val k = kvStack[i]!!
            val kTag = k.tag
            if (kTag != null) {
                hasTaggedKey = true
                if (normalizeBignums && !k.isRawSliceLocked) {
                    CborBignum.validateNormalizableTagChain(k)
                }
            }
            when (k) {
                is CborInteger -> hasIntegerKey = true
                is CborSimpleValue -> {}
                is CborFloat -> {
                    if (!k.isRawSliceLocked && k.value.isNaN()) {
                        nanFloatCount++
                        if (canonicalizeNaN && nanFloatCount > 1) {
                            needsHashSet = true
                            break
                        }
                    }
                }
                is CborTextString -> {
                    if (k.chunked) {
                        needsHashSet = true
                        break
                    }
                }
                is CborByteString -> {
                    if (k.chunked || k.rawChunks != null || !k.hasUnescapedBuffer) {
                        needsHashSet = true
                        break
                    }
                    if (normalizeBignums && kTag != null && (kTag.ulongValue == 2uL || kTag.ulongValue == 3uL)) {
                        bignumByteStringCount++
                        if (bignumByteStringCount > 1 || hasIntegerKey) {
                            needsHashSet = true
                            break
                        }
                    }
                }
                is CborArray -> {
                    if (!k.hasRawWire) {
                        needsHashSet = true
                        break
                    }
                    if (!k.isRawSliceLocked) {
                        if (normalizeBignums || canonicalizeNaN) {
                            needsHashSet = true
                            break
                        }
                        hasUnlockedCompositeKey = true
                    }
                    allStrictlyImmutable = false
                }
                is CborMap -> {
                    if (k.isUnmodifiable || !k.hasRawWire) {
                        needsHashSet = true
                        break
                    }
                    if (!k.isRawSliceLocked) {
                        if (normalizeBignums || canonicalizeNaN) {
                            needsHashSet = true
                            break
                        }
                        hasUnlockedCompositeKey = true
                    }
                    allStrictlyImmutable = false
                }
            }
            if (bignumByteStringCount > 0 && hasIntegerKey) {
                needsHashSet = true
                break
            }
            i += 2
        }
        if (!needsHashSet) {
            if (allStrictlyImmutable || map.hasRawWire) {
                val mask =
                    if (bignumByteStringCount == 0 &&
                        nanFloatCount <= 1 &&
                        !hasUnlockedCompositeKey &&
                        (!hasTaggedKey || normalizeBignums)
                    ) {
                        PLAIN_KEYS_BASIC or PLAIN_KEYS_NORMALIZED
                    } else if (!normalizeBignums && !canonicalizeNaN) {
                        PLAIN_KEYS_BASIC
                    } else {
                        0
                    }
                if (mask != 0) {
                    map.markPlainKeysVerified(mask)
                }
            }
            return
        }
    }
    val seen = HashSet<CborDataItem>(count * 2)
    var j = base
    while (j < endIdx) {
        val effectiveKey = normalizePlainKeyForDuplicateCheck(kvStack[j]!!, normalizeBignums, canonicalizeNaN)
        if (!seen.add(effectiveKey)) {
            throw CborException("Duplicate map key ${previewCborItem(effectiveKey)}")
        }
        j += 2
    }
}

@JvmSynthetic
internal fun validatePlainCborMapUniqueKeys(
    map: CborMap,
    entries: Map<CborDataItem, CborDataItem>,
    normalizeBignums: Boolean,
    canonicalizeNaN: Boolean = false,
    seenScratch: HashSet<CborDataItem>? = null,
) {
    if (map.hasVerifiedPlainKeys(normalizeBignums, canonicalizeNaN)) return
    val rawBacking =
        if (entries is CborMap) {
            entries.ensureMaterializedForRead()
            entries.mapStorageOrNull() ?: entries
        } else {
            entries
        }
    val backing = (rawBacking as? LazySliceMutableMap)?.ensureMaterialized() ?: rawBacking
    if (backing is CanonicalMap && backing.isCleanForPlainUniqueKeys(canonicalizeNaN)) return
    val size = backing.size
    if (size == 0) {
        map.markPlainKeysVerified(PLAIN_KEYS_BASIC or PLAIN_KEYS_NORMALIZED)
        return
    }
    if (size == 1) {
        if (normalizeBignums) {
            val k = backing.keys.first()
            if (!k.isRawSliceLocked && k.tag != null) {
                CborBignum.validateNormalizableTagChain(k)
            }
        }
        return
    }
    if (backing is java.util.HashMap<*, *>) {
        var needsHashSet = false
        var allStrictlyImmutable = true
        var hasUnlockedCompositeKey = false
        var hasIntegerKey = false
        var bignumByteStringCount = 0
        var nanFloatCount = 0
        var hasTaggedKey = false
        for (entry in backing.entries) {
            val k = entry.key
            val kTag = k.tag
            if (kTag != null) {
                hasTaggedKey = true
                if (normalizeBignums && !k.isRawSliceLocked) {
                    CborBignum.validateNormalizableTagChain(k)
                }
            }
            when (k) {
                is CborInteger -> {
                    hasIntegerKey = true
                }
                is CborSimpleValue -> {}
                is CborFloat -> {
                    if (!k.isRawSliceLocked && k.value.isNaN()) {
                        nanFloatCount++
                        if (canonicalizeNaN && nanFloatCount > 1) {
                            needsHashSet = true
                            break
                        }
                    }
                }
                is CborTextString -> {
                    if (k.chunked) {
                        needsHashSet = true
                        break
                    }
                }
                is CborByteString -> {
                    if (k.chunked || k.rawChunks != null || !k.hasUnescapedBuffer) {
                        needsHashSet = true
                        break
                    }
                    if (normalizeBignums && kTag != null && (kTag.ulongValue == 2uL || kTag.ulongValue == 3uL)) {
                        bignumByteStringCount++
                        if (bignumByteStringCount > 1 || hasIntegerKey) {
                            needsHashSet = true
                            break
                        }
                    }
                }
                is CborArray -> {
                    if (!k.hasRawWire) {
                        needsHashSet = true
                        break
                    }
                    if (!k.isRawSliceLocked) {
                        if (normalizeBignums || canonicalizeNaN) {
                            needsHashSet = true
                            break
                        }
                        hasUnlockedCompositeKey = true
                    }
                    allStrictlyImmutable = false
                }
                is CborMap -> {
                    if (k.isUnmodifiable || !k.hasRawWire) {
                        needsHashSet = true
                        break
                    }
                    if (!k.isRawSliceLocked) {
                        if (normalizeBignums || canonicalizeNaN) {
                            needsHashSet = true
                            break
                        }
                        hasUnlockedCompositeKey = true
                    }
                    allStrictlyImmutable = false
                }
            }
            if (bignumByteStringCount > 0 && hasIntegerKey) {
                needsHashSet = true
                break
            }
        }
        if (!needsHashSet) {
            if (allStrictlyImmutable || map.hasRawWire) {
                val mask =
                    if (bignumByteStringCount == 0 &&
                        nanFloatCount <= 1 &&
                        !hasUnlockedCompositeKey &&
                        (!hasTaggedKey || normalizeBignums)
                    ) {
                        PLAIN_KEYS_BASIC or PLAIN_KEYS_NORMALIZED
                    } else if (!normalizeBignums && !canonicalizeNaN) {
                        PLAIN_KEYS_BASIC
                    } else {
                        0
                    }
                if (mask != 0) {
                    map.markPlainKeysVerified(mask)
                }
            }
            return
        }
    }
    validatePlainMapUniqueKeysSlow(backing, normalizeBignums, canonicalizeNaN, seenScratch)
}

@JvmSynthetic
internal fun validatePlainMapUniqueKeys(
    entries: Map<CborDataItem, CborDataItem>,
    normalizeBignums: Boolean,
    canonicalizeNaN: Boolean = false,
    seenScratch: HashSet<CborDataItem>? = null,
) {
    val rawBacking =
        if (entries is CborMap) {
            entries.ensureMaterializedForRead()
            entries.mapStorageOrNull() ?: entries
        } else {
            entries
        }
    val backing = (rawBacking as? LazySliceMutableMap)?.ensureMaterialized() ?: rawBacking
    if (backing is CanonicalMap && backing.isCleanForPlainUniqueKeys(canonicalizeNaN)) return
    val size = backing.size
    if (size <= 1) {
        if (normalizeBignums && size == 1) {
            val k = backing.keys.first()
            if (!k.isRawSliceLocked && k.tag != null) {
                CborBignum.validateNormalizableTagChain(k)
            }
        }
        return
    }
    val cls = backing.javaClass
    if (cls === LinkedHashMap::class.java || cls === HashMap::class.java) {
        var needsHashSet = false
        var hasIntegerKey = false
        var bignumByteStringCount = 0
        var nanFloatCount = 0
        for (entry in backing.entries) {
            val k = entry.key
            val kTag = k.tag
            if (kTag != null && normalizeBignums && !k.isRawSliceLocked) {
                CborBignum.validateNormalizableTagChain(k)
            }
            when (k) {
                is CborInteger -> {
                    hasIntegerKey = true
                }
                is CborSimpleValue -> {}
                is CborFloat -> {
                    if (canonicalizeNaN && k.value.isNaN()) {
                        nanFloatCount++
                        if (nanFloatCount > 1) {
                            needsHashSet = true
                            break
                        }
                    }
                }
                is CborTextString -> {
                    if (k.chunked) {
                        needsHashSet = true
                        break
                    }
                }
                is CborByteString -> {
                    if (k.chunked || k.rawChunks != null || !k.hasUnescapedBuffer) {
                        needsHashSet = true
                        break
                    }
                    if (normalizeBignums && kTag != null && (kTag.ulongValue == 2uL || kTag.ulongValue == 3uL)) {
                        bignumByteStringCount++
                        if (bignumByteStringCount > 1 || hasIntegerKey) {
                            needsHashSet = true
                            break
                        }
                    }
                }
                is CborArray -> {
                    if (!k.hasRawWire || (!k.isRawSliceLocked && (normalizeBignums || canonicalizeNaN))) {
                        needsHashSet = true
                        break
                    }
                }
                is CborMap -> {
                    if (k.isUnmodifiable || !k.hasRawWire || (!k.isRawSliceLocked && (normalizeBignums || canonicalizeNaN))) {
                        needsHashSet = true
                        break
                    }
                }
            }
            if (bignumByteStringCount > 0 && hasIntegerKey) {
                needsHashSet = true
                break
            }
        }
        if (!needsHashSet) return
    }
    validatePlainMapUniqueKeysSlow(backing, normalizeBignums, canonicalizeNaN, seenScratch)
}

private fun validatePlainMapUniqueKeysSlow(
    entries: Map<CborDataItem, CborDataItem>,
    normalizeBignums: Boolean,
    canonicalizeNaN: Boolean,
    seenScratch: HashSet<CborDataItem>? = null,
) {
    val seen = seenScratch?.also { it.clear() } ?: HashSet(entries.size * 2)
    try {
        for (k in entries.keys) {
            val effectiveKey = normalizePlainKeyForDuplicateCheck(k, normalizeBignums, canonicalizeNaN)
            if (!seen.add(effectiveKey)) {
                throw CborException("Duplicate map key ${previewCborItem(effectiveKey)}")
            }
        }
    } finally {
        seenScratch?.clear()
    }
}

@JvmSynthetic
internal fun CborMap.allowsDuplicateKeysUnder(config: CborEncoderConfig): Boolean =
    if (config.canonicalMode == CanonicalMode.NONE) {
        config.allowDuplicateMapKeys || allowDuplicateKeys
    } else {
        preserveEntryOrder && (config.allowDuplicateMapKeys || allowDuplicateKeys)
    }

private const val MAX_PLAIN_KEY_NORM_DEPTH: Int = 64

private sealed interface PlainKeyNormFrame {
    class ArrayFrame(
        val original: CborArray,
        val elements: List<CborDataItem>,
        var replacement: ArrayList<CborDataItem>? = null,
        var index: Int = 0,
    ) : PlainKeyNormFrame

    class MapFrame(
        val original: CborMap,
        val sourcePairs: List<Pair<CborDataItem, CborDataItem>>,
        val forcePairStorage: Boolean,
        var replacement: ArrayList<Pair<CborDataItem, CborDataItem>>? = null,
        var index: Int = 0,
        var origKey: CborDataItem? = null,
        var origVal: CborDataItem? = null,
        var normKey: CborDataItem? = null,
        var awaitingValue: Boolean = false,
    ) : PlainKeyNormFrame
}

@JvmSynthetic
internal fun normalizePlainKeyForDuplicateCheck(
    k: CborDataItem,
    normalizeBignums: Boolean,
    canonicalizeNaN: Boolean,
): CborDataItem {
    if ((!normalizeBignums && !canonicalizeNaN) || k.isRawSliceLocked) return k
    return normalizePlainKeyFast(k, normalizeBignums, canonicalizeNaN, 0)
        ?: normalizePlainKeyIterative(k, normalizeBignums, canonicalizeNaN)
}

private fun normalizePlainKeyFast(
    item: CborDataItem,
    normalizeBignums: Boolean,
    canonicalizeNaN: Boolean,
    depth: Int,
): CborDataItem? {
    if (item.isRawSliceLocked) return item
    if (normalizeBignums && item.tag != null) {
        CborBignum.validateNormalizableTagChain(item)
    }
    return when (item) {
        is CborByteString -> {
            if (normalizeBignums &&
                !(item.chunked && item.preserveChunkedFraming) &&
                item.tag != null &&
                (item.tag.ulongValue == 2uL || item.tag.ulongValue == 3uL)
            ) {
                normalizeBignumDataItemForPlainCheck(item)
            } else {
                item
            }
        }
        is CborFloat -> {
            if (canonicalizeNaN && item.value.isNaN()) {
                if (item.type == CborOtherType.IEEE_754_HALF_PRECISION_FLOAT &&
                    item.value.toRawBits() == 0x7ff8000000000000L &&
                    !item.hasRawWire
                ) {
                    item
                } else {
                    CborFloat(Double.NaN, CborOtherType.IEEE_754_HALF_PRECISION_FLOAT, item.tag)
                }
            } else {
                item
            }
        }
        is CborArray -> {
            if (depth >= MAX_PLAIN_KEY_NORM_DEPTH) return null
            val elems = item.readOnlyItems()
            val n = elems.size
            if (n == 0) return item
            var out: ArrayList<CborDataItem>? = null
            for (i in 0 until n) {
                val child = elems[i]
                val normChild = normalizePlainKeyFast(child, normalizeBignums, canonicalizeNaN, depth + 1) ?: return null
                if (out != null) {
                    out.add(normChild)
                } else if (normChild !== child) {
                    out = ArrayList(n)
                    for (j in 0 until i) out.add(elems[j])
                    out.add(normChild)
                }
            }
            if (out == null) item else CborArray.owned(items = out, tag = item.tag, chunked = false)
        }
        is CborMap -> {
            if (depth >= MAX_PLAIN_KEY_NORM_DEPTH) return null
            val rawPairs = item.materializeStreamingPairsForEncoding()
            if (rawPairs != null) {
                val n = rawPairs.size
                if (n == 0) return item
                var outPairs: ArrayList<Pair<CborDataItem, CborDataItem>>? = null
                for (i in 0 until n) {
                    val p = rawPairs[i]
                    val nk = normalizePlainKeyFast(p.first, normalizeBignums, canonicalizeNaN, depth + 1) ?: return null
                    val nv = normalizePlainKeyFast(p.second, normalizeBignums, canonicalizeNaN, depth + 1) ?: return null
                    if (outPairs != null) {
                        outPairs.add(nk to nv)
                    } else if (nk !== p.first || nv !== p.second) {
                        outPairs = ArrayList(n)
                        for (j in 0 until i) outPairs.add(rawPairs[j])
                        outPairs.add(nk to nv)
                    }
                }
                if (outPairs == null) item else buildNormalizedPlainKeyMap(item, outPairs, forcePairStorage = true)
            } else {
                item.ensureMaterializedForRead()
                val flatKvs = item.flatKvsOrNull()
                if (flatKvs != null) {
                    val len = flatKvs.size
                    if (len == 0) return item
                    var outPairs: ArrayList<Pair<CborDataItem, CborDataItem>>? = null
                    var i = 0
                    while (i < len) {
                        val rk = flatKvs[i]
                        val rv = flatKvs[i + 1]
                        val nk = normalizePlainKeyFast(rk, normalizeBignums, canonicalizeNaN, depth + 1) ?: return null
                        val nv = normalizePlainKeyFast(rv, normalizeBignums, canonicalizeNaN, depth + 1) ?: return null
                        if (outPairs != null) {
                            outPairs.add(nk to nv)
                        } else if (nk !== rk || nv !== rv) {
                            outPairs = ArrayList(len ushr 1)
                            var j = 0
                            while (j < i) {
                                outPairs.add(flatKvs[j] to flatKvs[j + 1])
                                j += 2
                            }
                            outPairs.add(nk to nv)
                        }
                        i += 2
                    }
                    if (outPairs == null) item else buildNormalizedPlainKeyMap(item, outPairs, forcePairStorage = false)
                } else {
                    val entries = item.mapStorageOrNull() ?: item.readOnlyItems()
                    if (entries.isEmpty()) return item
                    var outPairs: ArrayList<Pair<CborDataItem, CborDataItem>>? = null
                    var idx = 0
                    for ((rk, rv) in entries) {
                        val nk = normalizePlainKeyFast(rk, normalizeBignums, canonicalizeNaN, depth + 1) ?: return null
                        val nv = normalizePlainKeyFast(rv, normalizeBignums, canonicalizeNaN, depth + 1) ?: return null
                        if (outPairs != null) {
                            outPairs.add(nk to nv)
                        } else if (nk !== rk || nv !== rv) {
                            outPairs = ArrayList(entries.size)
                            var j = 0
                            for ((pk, pv) in entries) {
                                if (j == idx) break
                                outPairs.add(pk to pv)
                                j++
                            }
                            outPairs.add(nk to nv)
                        }
                        idx++
                    }
                    if (outPairs == null) item else buildNormalizedPlainKeyMap(item, outPairs, forcePairStorage = false)
                }
            }
        }
        else -> item
    }
}

private fun normalizePlainKeyIterative(
    root: CborDataItem,
    normalizeBignums: Boolean,
    canonicalizeNaN: Boolean,
): CborDataItem {
    val stack = ArrayDeque<PlainKeyNormFrame>()
    var current = root
    var completed: CborDataItem

    while (true) {
        val item = current
        if (item.isRawSliceLocked) {
            completed = item
        } else {
            if (normalizeBignums && item.tag != null) {
                CborBignum.validateNormalizableTagChain(item)
            }
            when (item) {
                is CborByteString -> {
                    completed =
                        if (normalizeBignums &&
                            !(item.chunked && item.preserveChunkedFraming) &&
                            item.tag != null &&
                            (item.tag.ulongValue == 2uL || item.tag.ulongValue == 3uL)
                        ) {
                            normalizeBignumDataItemForPlainCheck(item)
                        } else {
                            item
                        }
                }
                is CborFloat -> {
                    completed =
                        if (canonicalizeNaN && item.value.isNaN()) {
                            CborFloat(Double.NaN, CborOtherType.IEEE_754_HALF_PRECISION_FLOAT, item.tag)
                        } else {
                            item
                        }
                }
                is CborArray -> {
                    val elems = item.readOnlyItems()
                    if (elems.isEmpty()) {
                        completed = item
                    } else {
                        stack.addLast(PlainKeyNormFrame.ArrayFrame(original = item, elements = elems, index = 1))
                        current = elems[0]
                        continue
                    }
                }
                is CborMap -> {
                    val rawPairs = item.materializeStreamingPairsForEncoding()
                    val pairs: List<Pair<CborDataItem, CborDataItem>>
                    val forcePairs: Boolean
                    if (rawPairs != null) {
                        pairs = rawPairs
                        forcePairs = true
                    } else {
                        item.ensureMaterializedForRead()
                        val flatKvs = item.flatKvsOrNull()
                        if (flatKvs != null) {
                            val list = ArrayList<Pair<CborDataItem, CborDataItem>>(flatKvs.size ushr 1)
                            var i = 0
                            while (i < flatKvs.size) {
                                list.add(flatKvs[i] to flatKvs[i + 1])
                                i += 2
                            }
                            pairs = list
                        } else {
                            val entries = item.mapStorageOrNull() ?: item.readOnlyItems()
                            val list = ArrayList<Pair<CborDataItem, CborDataItem>>(entries.size)
                            for ((rk, rv) in entries) list.add(rk to rv)
                            pairs = list
                        }
                        forcePairs = false
                    }
                    if (pairs.isEmpty()) {
                        completed = item
                    } else {
                        val p0 = pairs[0]
                        stack.addLast(
                            PlainKeyNormFrame.MapFrame(
                                original = item,
                                sourcePairs = pairs,
                                forcePairStorage = forcePairs,
                                index = 1,
                                origKey = p0.first,
                                origVal = p0.second,
                                awaitingValue = false,
                            ),
                        )
                        current = p0.first
                        continue
                    }
                }
                else -> completed = item
            }
        }

        while (true) {
            val top = stack.lastOrNull() ?: return completed
            when (top) {
                is PlainKeyNormFrame.ArrayFrame -> {
                    val doneIdx = top.index - 1
                    val origChild = top.elements[doneIdx]
                    val rep = top.replacement
                    if (rep != null) {
                        rep.add(completed)
                    } else if (completed !== origChild) {
                        val newRep = ArrayList<CborDataItem>(top.elements.size)
                        for (j in 0 until doneIdx) newRep.add(top.elements[j])
                        newRep.add(completed)
                        top.replacement = newRep
                    }
                    if (top.index < top.elements.size) {
                        current = top.elements[top.index++]
                        break
                    }
                    stack.removeLast()
                    val finalList = top.replacement
                    completed =
                        if (finalList == null) {
                            top.original
                        } else {
                            CborArray.owned(items = finalList, tag = top.original.tag, chunked = false)
                        }
                }
                is PlainKeyNormFrame.MapFrame -> {
                    if (!top.awaitingValue) {
                        top.normKey = completed
                        top.awaitingValue = true
                        current = top.origVal!!
                        break
                    }
                    val doneIdx = top.index - 1
                    val nk = top.normKey!!
                    val nv = completed
                    val rep = top.replacement
                    if (rep != null) {
                        rep.add(nk to nv)
                    } else if (nk !== top.origKey || nv !== top.origVal) {
                        val newRep = ArrayList<Pair<CborDataItem, CborDataItem>>(top.sourcePairs.size)
                        for (j in 0 until doneIdx) newRep.add(top.sourcePairs[j])
                        newRep.add(nk to nv)
                        top.replacement = newRep
                    }
                    if (top.index < top.sourcePairs.size) {
                        val nextPair = top.sourcePairs[top.index++]
                        top.origKey = nextPair.first
                        top.origVal = nextPair.second
                        top.normKey = null
                        top.awaitingValue = false
                        current = nextPair.first
                        break
                    }
                    stack.removeLast()
                    val finalPairs = top.replacement
                    completed =
                        if (finalPairs == null) {
                            top.original
                        } else {
                            buildNormalizedPlainKeyMap(top.original, finalPairs, top.forcePairStorage)
                        }
                }
            }
        }
    }
}

private fun buildNormalizedPlainKeyMap(
    orig: CborMap,
    pairs: List<Pair<CborDataItem, CborDataItem>>,
    forcePairStorage: Boolean,
): CborMap {
    if (forcePairStorage) {
        return CborMap.fromEntries(
            entries = pairs,
            tag = orig.tag,
            chunked = false,
            preserveEntryOrder = orig.preserveEntryOrder,
            allowDuplicateKeys = orig.allowDuplicateKeys,
        )
    }
    val linked = LinkedHashMap<CborDataItem, CborDataItem>(pairs.size * 2)
    for (i in 0 until pairs.size) {
        val (k, v) = pairs[i]
        linked[k] = v
    }
    if (linked.size != pairs.size) {
        return CborMap.fromEntries(
            entries = pairs,
            tag = orig.tag,
            chunked = false,
            preserveEntryOrder = orig.preserveEntryOrder,
            allowDuplicateKeys = orig.allowDuplicateKeys,
        )
    }
    return CborMap(
        items = linked,
        tag = orig.tag,
        chunked = false,
        preserveEntryOrder = orig.preserveEntryOrder,
        allowDuplicateKeys = orig.allowDuplicateKeys,
    )
}

private fun normalizeBignumDataItemForPlainCheck(item: CborByteString): CborDataItem {
    val innerTag = item.tag ?: return item
    if (!item.chunked) {
        val rawArr = item.rawPayloadByteArrayOrNull()
        if (rawArr != null) {
            val start = item.rawPayloadByteArrayOffset()
            val end = start + item.rawPayloadByteArrayLength()
            var cur = start
            while (cur < end && rawArr[cur] == 0.toByte()) cur++
            val minLen = end - cur
            val negative = innerTag.ulongValue == 3uL
            if (minLen <= 8) {
                var u = 0uL
                while (cur < end) {
                    u = (u shl 8) or (rawArr[cur].toInt() and 0xff).toULong()
                    cur++
                }
                val m = if (negative) CborMajorType.NEGATIVE_INTEGER else CborMajorType.POSITIVE_INTEGER
                return CborInteger.trusted(ulongValue = u, majorType = m, tag = innerTag.tag, cbor = null)
            }
            if (cur == start) return item
            val trimmed = rawArr.copyOfRange(cur, end)
            return CborByteString.fromOwnedBuffer(LongByteBuffer.wrap(trimmed), tag = CborTag(innerTag.ulongValue, innerTag.tag))
        }
        val cached = item.cachedBufferOrNull()
        val seg: MemorySegment
        val baseOffset: Long
        val payloadLen: Long
        if (cached != null) {
            seg = cached.internalSegment()
            baseOffset = 0L
            payloadLen = cached.limit
        } else {
            when (val wire = item.rawWireOrNull()) {
                is MemorySegment -> {
                    val wireOff = item.rawWireOffset().toLong()
                    val wireLen = item.rawWireLength().let { if (it >= 0) it.toLong() else wire.byteSize() }
                    val hdr = definitePayloadOffsetInWireSegment(wire, wireOff, wireLen, "Invalid byte string header")
                    seg = wire
                    baseOffset = wireOff + hdr
                    payloadLen = wireLen - hdr
                }
                is MultiSlabSlice -> {
                    val hdr = definitePayloadOffsetInMultiSlab(wire, "Invalid byte string header")
                    val totalLen = wire.byteLength - hdr
                    if (totalLen <= Int.MAX_VALUE.toLong()) {
                        val copy = ByteArray(totalLen.toInt())
                        copyMultiSlabPayloadToArray(wire, hdr, copy, 0, copy.size)
                        var cur = 0
                        while (cur < copy.size && copy[cur] == 0.toByte()) cur++
                        val minLen = copy.size - cur
                        val negative = innerTag.ulongValue == 3uL
                        if (minLen <= 8) {
                            var u = 0uL
                            while (cur < copy.size) {
                                u = (u shl 8) or (copy[cur].toInt() and 0xff).toULong()
                                cur++
                            }
                            val m = if (negative) CborMajorType.NEGATIVE_INTEGER else CborMajorType.POSITIVE_INTEGER
                            return CborInteger.trusted(ulongValue = u, majorType = m, tag = innerTag.tag, cbor = null)
                        }
                        if (cur == 0) return item
                        val trimmed = copy.copyOfRange(cur, copy.size)
                        return CborByteString.fromOwnedBuffer(LongByteBuffer.wrap(trimmed), tag = CborTag(innerTag.ulongValue, innerTag.tag))
                    }
                    val b = item.longByteBuffer
                    seg = b.internalSegment()
                    baseOffset = 0L
                    payloadLen = b.limit
                }
                else -> return item
            }
        }
        var skip = 0L
        while (skip < payloadLen && seg.get(ValueLayout.JAVA_BYTE, baseOffset + skip) == 0.toByte()) {
            skip++
        }
        val minLen = payloadLen - skip
        val negative = innerTag.ulongValue == 3uL
        if (minLen <= 8L) {
            var u = 0uL
            for (i in 0L until minLen) {
                u = (u shl 8) or (seg.get(ValueLayout.JAVA_BYTE, baseOffset + skip + i).toInt() and 0xff).toULong()
            }
            val m = if (negative) CborMajorType.NEGATIVE_INTEGER else CborMajorType.POSITIVE_INTEGER
            return CborInteger.trusted(ulongValue = u, majorType = m, tag = innerTag.tag, cbor = null)
        }
        if (minLen > Int.MAX_VALUE.toLong()) {
            val trimmed = java.lang.foreign.Arena.ofAuto().allocate(minLen)
            MemorySegment.copy(seg, baseOffset + skip, trimmed, 0L, minLen)
            return CborByteString.fromOwnedBuffer(trimmed.asLongByteBuffer(), tag = CborTag(innerTag.ulongValue, innerTag.tag))
        }
        val trimmed = ByteArray(minLen.toInt())
        MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, baseOffset + skip, trimmed, 0, trimmed.size)
        return CborByteString.fromOwnedBuffer(LongByteBuffer.wrap(trimmed), tag = CborTag(innerTag.ulongValue, innerTag.tag))
    }
    val rawMag = CborBignum.extractByteStringBytes(item)
    var firstNonZero = 0
    while (firstNonZero < rawMag.size && rawMag[firstNonZero] == 0.toByte()) {
        firstNonZero++
    }
    val minLen = rawMag.size - firstNonZero
    val negative = innerTag.ulongValue == 3uL
    if (minLen <= 8) {
        var u = 0uL
        for (i in firstNonZero until rawMag.size) {
            u = (u shl 8) or (rawMag[i].toInt() and 0xff).toULong()
        }
        val m = if (negative) CborMajorType.NEGATIVE_INTEGER else CborMajorType.POSITIVE_INTEGER
        return CborInteger.trusted(ulongValue = u, majorType = m, tag = innerTag.tag, cbor = null)
    }
    return CborByteString(rawMag.copyOfRange(firstNonZero, rawMag.size), tag = CborTag(innerTag.ulongValue, innerTag.tag))
}

@JvmSynthetic
internal fun compareEncodedBytes(
    left: ByteArray,
    right: ByteArray,
    order: CanonicalSortOrder,
): Int {
    if (order == CanonicalSortOrder.LENGTH_FIRST && left.size != right.size) {
        return left.size.compareTo(right.size)
    }
    val minLen = minOf(left.size, right.size)
    for (i in 0 until minLen) {
        val a = left[i].toInt() and 0xff
        val b = right[i].toInt() and 0xff
        if (a != b) return a.compareTo(b)
    }
    return left.size.compareTo(right.size)
}

@JvmSynthetic
internal fun compareEncodedSlices(
    segment: MemorySegment,
    leftStart: Long,
    leftEnd: Long,
    rightStart: Long,
    rightEnd: Long,
    order: CanonicalSortOrder,
): Int = compareEncodedSlices(segment, leftStart, leftEnd, segment, rightStart, rightEnd, order)

@JvmSynthetic
internal fun compareEncodedSlices(
    leftSegment: MemorySegment,
    leftStart: Long,
    leftEnd: Long,
    rightSegment: MemorySegment,
    rightStart: Long,
    rightEnd: Long,
    order: CanonicalSortOrder,
): Int {
    val leftLen = leftEnd - leftStart
    val rightLen = rightEnd - rightStart
    if (order == CanonicalSortOrder.LENGTH_FIRST && leftLen != rightLen) {
        return leftLen.compareTo(rightLen)
    }
    val minLen = minOf(leftLen, rightLen)
    if (minLen > 0L) {
        val a0 = leftSegment.get(ValueLayout.JAVA_BYTE, leftStart).toInt() and 0xff
        val b0 = rightSegment.get(ValueLayout.JAVA_BYTE, rightStart).toInt() and 0xff
        if (a0 != b0) return a0.compareTo(b0)
        if (minLen > 1L) {
            val mismatch =
                MemorySegment.mismatch(
                    leftSegment,
                    leftStart + 1L,
                    leftStart + minLen,
                    rightSegment,
                    rightStart + 1L,
                    rightStart + minLen,
                )
            if (mismatch >= 0L) {
                val a = leftSegment.get(ValueLayout.JAVA_BYTE, leftStart + 1L + mismatch).toInt() and 0xff
                val b = rightSegment.get(ValueLayout.JAVA_BYTE, rightStart + 1L + mismatch).toInt() and 0xff
                return a.compareTo(b)
            }
        }
    }
    return leftLen.compareTo(rightLen)
}

@JvmSynthetic
internal fun singleBitsToDoublePreservingNaN(bits: Int): Double =
    if ((bits and 0x7fffffff) > 0x7f800000) {
        Double.fromBits(
            ((bits.toLong() and 0x80000000L) shl 32) or
                0x7ff0000000000000L or ((bits.toLong() and 0x7fffffL) shl 29),
        )
    } else {
        Float.fromBits(bits).toDouble()
    }

/**
 * Selects the shortest lossless IEEE 754 representation (`binary16`, `binary32`, or `binary64`)
 * for [value] under RFC 8949 section 4.1 / 4.2.1 rules (preserving `-0.0` sign and NaN sign/payload bits).
 * When [canonicalMode] is not [CanonicalMode.NONE] and [canonicalizeNaN] is `false`, rejects any NaN
 * whose shortest representation is not canonical `0xf97e00`.
 */
@JvmSynthetic
internal inline fun <R> selectShortestFloat(
    value: Double,
    canonicalizeNaN: Boolean = false,
    canonicalMode: CanonicalMode = CanonicalMode.NONE,
    onHalf: (Int) -> R,
    onSingle: (Int) -> R,
    onDouble: (Long) -> R,
): R {
    if (value.isNaN()) {
        if (canonicalizeNaN) {
            return onHalf(0x7e00)
        }
        val raw = value.toRawBits()
        val signBit = (raw ushr 63).toInt() and 1
        val frac52 = raw and 0x000fffffffffffffL
        if ((frac52 and ((1L shl 42) - 1L)) == 0L && (frac52 ushr 42) != 0L) {
            val half = (signBit shl 15) or 0x7c00 or (frac52 ushr 42).toInt()
            if (canonicalMode != CanonicalMode.NONE && (half and 0xffff) != 0x7e00) {
                throw CborException(
                    "Non-canonical NaN encoding is not permitted in $canonicalMode mode; only 0xf97e00 is valid",
                )
            }
            return onHalf(half)
        }
        if (canonicalMode != CanonicalMode.NONE) {
            throw CborException(
                "Non-canonical NaN encoding is not permitted in $canonicalMode mode; only 0xf97e00 is valid",
            )
        }
        if ((frac52 and ((1L shl 29) - 1L)) == 0L && (frac52 ushr 29) != 0L) {
            return onSingle((signBit shl 31) or 0x7f800000 or (frac52 ushr 29).toInt())
        }
        return onDouble(raw)
    }

    val raw = value.toRawBits()
    val single = value.toFloat()
    if (single.toDouble().toRawBits() != raw) {
        return onDouble(raw)
    }
    val sBits = single.toRawBits()
    val half = java.lang.Float.floatToFloat16(single)
    if (java.lang.Float.float16ToFloat(half).toRawBits() == sBits) {
        return onHalf(half.toInt() and 0xffff)
    }
    return onSingle(sBits)
}

/**
 * Returns the shortest lossless IEEE 754 byte width (`2`, `4`, or `8`) for [value]
 * under RFC 8949 section 4.1 / 4.2.1 rules (preserving `-0.0` sign and NaN sign/payload bits).
 */
@JvmSynthetic
internal fun shortestFloatByteWidth(
    value: Double,
    canonicalizeNaN: Boolean = false,
): Int =
    selectShortestFloat(
        value = value,
        canonicalizeNaN = canonicalizeNaN,
        onHalf = { 2 },
        onSingle = { 4 },
        onDouble = { 8 },
    )

@JvmSynthetic
internal fun floatBitsPreservingNaN(value: Double): Int {
    if (!value.isNaN()) return value.toFloat().toRawBits()
    val raw = value.toRawBits()
    val signBit = (raw ushr 63).toInt() and 1
    val frac23 = ((raw and 0x000fffffffffffffL) ushr 29).toInt().coerceAtLeast(1)
    return (signBit shl 31) or 0x7f800000 or frac23
}

@JvmSynthetic
internal fun halfBitsToDouble(bits: Int): Double {
    val sign = (bits and 0x8000).toLong() shl 48
    val exponent = (bits ushr 10) and 31
    val fraction = bits and 1023
    return when (exponent) {
        31 -> Double.fromBits(sign or 0x7ff0000000000000L or (fraction.toLong() shl 42))
        0 ->
            if (fraction == 0) {
                Double.fromBits(sign)
            } else {
                (if (sign == 0L) 1.0 else -1.0) * fraction * 5.9604644775390625e-8
            }
        else -> Double.fromBits(sign or ((exponent + 1008).toLong() shl 52) or (fraction.toLong() shl 42))
    }
}

@JvmSynthetic
internal fun doubleToHalfBits(value: Double): Int {
    val bits = value.toRawBits()
    val sign = ((bits ushr 48) and 0x8000).toInt()
    val exponent = ((bits ushr 52) and 0x7ff).toInt() - 1023
    val fraction = bits and 0x000fffffffffffffL
    if (exponent == 1024) {
        return sign or 0x7c00 or
            if (fraction == 0L) {
                0
            } else {
                (fraction ushr 42).toInt().coerceAtLeast(1)
            }
    }
    if (exponent > 15) return sign or 0x7c00
    if (exponent < -25) return sign
    val significand = fraction or (1L shl 52)
    val shift = if (exponent >= -14) 42 else 28 - exponent
    var rounded = significand ushr shift
    val remainder = significand and ((1L shl shift) - 1)
    val halfway = 1L shl (shift - 1)
    if (remainder > halfway || (remainder == halfway && (rounded and 1L) != 0L)) rounded++
    return sign or
        if (exponent >= -14) {
            ((exponent + 15) shl 10) + rounded.toInt() - 1024
        } else {
            rounded.toInt()
        }
}
