package kotlinx.cbor

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import kotlinx.cbor.canonical.CanonicalMap
import kotlinx.cbor.model.*
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

/**
 * Result of [Cbor.decodeFirst] over a byte array slice, pairing the decoded [item] with [bytesConsumed].
 */
public data class CborDecodeResult(
    val item: CborDataItem,
    val bytesConsumed: Long,
)

/**
 * Configured instance RFC 8949 CBOR codec pairing a [CborDecoderConfig] with a [CborEncoderConfig]
 * (including Core Deterministic and length-first canonical modes).
 */
public class CborCodec
    @JvmOverloads
    constructor(
        public val decoderConfig: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        public val encoderConfig: CborEncoderConfig = CborEncoderConfig.DEFAULT,
    ) {
        /**
         * Decodes a single CBOR data item from [bytes] and fails with [CborException] if trailing bytes remain.
         */
        @Throws(CborException::class)
        public fun decodeFull(bytes: ByteArray): CborDataItem = Cbor.decodeFull(bytes, 0, bytes.size, decoderConfig)

        /**
         * Decodes a single CBOR data item from `bytes[offset .. offset + length)` and fails with [CborException]
         * if trailing bytes remain.
         */
        @Throws(CborException::class)
        public fun decodeFull(
            bytes: ByteArray,
            offset: Int,
            length: Int,
        ): CborDataItem = Cbor.decodeFull(bytes, offset, length, decoderConfig)

        /**
         * Decodes a single CBOR data item from [buffer] (`position..limit`), advancing `position` to `limit`,
         * and fails with [CborException] if trailing bytes remain.
         */
        @Throws(CborException::class)
        public fun decodeFull(buffer: LongByteBuffer): CborDataItem = Cbor.decodeFull(buffer, decoderConfig)

        /**
         * Decodes a single CBOR data item from [buffer] (`position..limit`), advancing `position` to `limit`,
         * and fails with [CborException] if trailing bytes remain.
         */
        @Throws(CborException::class)
        public fun decodeFull(buffer: ByteBuffer): CborDataItem = Cbor.decodeFull(buffer, decoderConfig)

        /**
         * Decodes the first CBOR data item from `bytes[offset .. offset + length)` and returns both
         * the decoded item and the number of bytes consumed without rejecting trailing bytes.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirst(
            bytes: ByteArray,
            offset: Int = 0,
            length: Int = bytes.size - offset,
        ): CborDecodeResult = Cbor.decodeFirst(bytes, offset, length, decoderConfig)

        /**
         * Decodes the first CBOR data item from [buffer] (`position..limit`), advancing `buffer.position`
         * by the exact number of bytes consumed while leaving any trailing bytes unread.
         */
        @Throws(CborException::class)
        public fun decodeFirst(buffer: LongByteBuffer): CborDataItem = Cbor.decodeFirst(buffer, decoderConfig)

        /**
         * Decodes the first CBOR data item from [buffer] (`position..limit`), advancing `buffer.position`
         * by the exact number of bytes consumed while leaving any trailing bytes unread.
         */
        @Throws(CborException::class)
        public fun decodeFirst(buffer: ByteBuffer): CborDataItem = Cbor.decodeFirst(buffer, decoderConfig)

        /**
         * Decodes an RFC 8742 CBOR Sequence (zero or more concatenated root CBOR data items) from [bytes].
         */
        @Throws(CborException::class)
        public fun decodeSequence(bytes: ByteArray): List<CborDataItem> = Cbor.decodeSequence(bytes, decoderConfig)

        /**
         * Decodes an RFC 8742 CBOR Sequence (zero or more concatenated root CBOR data items) from [buffer].
         */
        @Throws(CborException::class)
        public fun decodeSequence(buffer: LongByteBuffer): List<CborDataItem> = Cbor.decodeSequence(buffer, decoderConfig)

        /**
         * Encodes [item] according to [encoderConfig], writing into [buffer] if provided or allocating a new [LongByteBuffer].
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun encode(
            item: CborDataItem,
            buffer: LongByteBuffer? = null,
        ): LongByteBuffer = Cbor.encode(item, encoderConfig, buffer)

        /**
         * Encodes [item] according to [encoderConfig] into a newly allocated [ByteArray].
         */
        @Throws(CborException::class)
        public fun encodeToByteArray(item: CborDataItem): ByteArray = Cbor.encodeToByteArray(item, encoderConfig)

        /**
         * Parses a single [CborDataItem] from RFC 8949 / RFC 8610 diagnostic notation using [decoderConfig].
         */
        @Throws(CborException::class)
        public fun parseDiagnostic(diagnostic: String): CborDataItem = Cbor.parseDiagnostic(diagnostic, decoderConfig)

        /**
         * Parses an RFC 8742 CBOR Sequence from diagnostic notation using [decoderConfig].
         */
        @Throws(CborException::class)
        public fun parseDiagnosticSequence(diagnostic: String): List<CborDataItem> =
            Cbor.parseDiagnosticSequence(diagnostic, decoderConfig)

        /**
         * Formats [item] in RFC 8949 Section 8 diagnostic notation.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun formatDiagnostic(
            item: CborDataItem,
            interpretBignums: Boolean = true,
            encodingIndicators: Boolean = false,
        ): String = Cbor.formatDiagnostic(item, interpretBignums, encodingIndicators)

        /**
         * Encodes [item] according to [encoderConfig] and wraps the encoded bytes in a `Tag 24` [CborByteString].
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun encodeEmbeddedCbor(
            item: CborDataItem,
            enclosingTag: CborTag? = null,
        ): CborByteString = CborEmbedded.encode(item, encoderConfig, enclosingTag)

        /**
         * Encodes [items] as a concatenated CBOR sequence according to [encoderConfig] and wraps the bytes
         * in a `Tag 24` [CborByteString].
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun encodeEmbeddedCborSequence(
            items: Iterable<CborDataItem>,
            enclosingTag: CborTag? = null,
        ): CborByteString = CborEmbedded.encodeSequence(items, encoderConfig, enclosingTag)

        /**
         * Unwraps a definite or chunked `Tag 24` [CborByteString] and decodes the single embedded CBOR item
         * according to [decoderConfig].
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
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeEmbeddedCbor(
            bytes: ByteArray,
            requireTag: Boolean = true,
            ignoreOuterTags: Boolean = false,
        ): CborDataItem = CborEmbedded.decode(bytes, decoderConfig, requireTag, ignoreOuterTags)

        /**
         * Unwraps a definite or chunked `Tag 24` [CborByteString] and decodes zero or more concatenated
         * embedded CBOR items according to [decoderConfig].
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
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeEmbeddedCborSequence(
            bytes: ByteArray,
            requireTag: Boolean = true,
            ignoreOuterTags: Boolean = false,
        ): List<CborDataItem> = CborEmbedded.decodeSequence(bytes, decoderConfig, requireTag, ignoreOuterTags)

        /**
         * Creates a zero-copy [CborParser] configured with [decoderConfig] over `bytes[offset .. offset + length)`.
         */
        @JvmOverloads
        public fun createParser(
            bytes: ByteArray,
            offset: Int = 0,
            length: Int = bytes.size - offset,
        ): CborParser = CborParser.fromBytes(bytes, offset, length, decoderConfig)

        /**
         * Creates a zero-copy [CborParser] configured with [decoderConfig] over [buffer]'s remaining bytes.
         */
        public fun createParser(buffer: LongByteBuffer): CborParser = CborParser.fromBuffer(buffer, decoderConfig)

        /**
         * Creates a zero-copy [CborParser] configured with [decoderConfig] over [buffer]'s remaining bytes.
         */
        public fun createParser(buffer: ByteBuffer): CborParser = CborParser.fromBuffer(buffer, decoderConfig)

        /**
         * Creates a streaming [CborParser] configured with [decoderConfig] over [pipe].
         */
        @JvmOverloads
        public fun createParser(
            pipe: CborBytePipe,
            closePipeOnClose: Boolean = false,
        ): CborParser = CborParser(pipe, decoderConfig, closePipeOnClose)

        /**
         * Creates a synchronous growable byte-array [CborGenerator] configured with [encoderConfig].
         */
        @JvmOverloads
        public fun createGenerator(
            initialCapacity: Int = CborGenerator.DEFAULT_INITIAL_CAPACITY,
            chunkSize: Int = CborBytePipe.DEFAULT_CHUNK_SIZE,
        ): CborGenerator = CborGenerator.forByteArray(encoderConfig, initialCapacity, chunkSize)

        /**
         * Creates a synchronous [CborGenerator] configured with [encoderConfig] writing to [output].
         */
        @JvmOverloads
        public fun createGenerator(
            output: OutputStream,
            chunkSize: Int = CborBytePipe.DEFAULT_CHUNK_SIZE,
            closeOutputOnClose: Boolean = false,
        ): CborGenerator = CborGenerator.toOutputStream(output, encoderConfig, chunkSize, closeOutputOnClose)

        /**
         * Creates a synchronous [CborGenerator] configured with [encoderConfig] writing into [buffer].
         */
        @JvmOverloads
        public fun createGenerator(
            buffer: LongByteBuffer,
            chunkSize: Int = CborBytePipe.DEFAULT_CHUNK_SIZE,
        ): CborGenerator = CborGenerator.toBuffer(buffer, encoderConfig, chunkSize)

        /**
         * Creates an asynchronous [CborGenerator] configured with [encoderConfig] writing into [pipe].
         */
        @JvmOverloads
        public fun createGenerator(
            pipe: CborBytePipe,
            chunkSize: Int = CborBytePipe.DEFAULT_CHUNK_SIZE,
            closePipeOnClose: Boolean = false,
        ): CborGenerator = CborGenerator(pipe, encoderConfig, chunkSize, closePipeOnClose)

        /**
         * Returns a deep-cloned copy of [item] whose retained CBOR wire slices and byte-string buffers own a
         * compact [ByteArray] and hold no parent links to any enclosing container.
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
     */
    @JvmStatic
    @JvmOverloads
    public fun configured(
        decoderConfig: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        encoderConfig: CborEncoderConfig = CborEncoderConfig.DEFAULT,
    ): CborCodec = CborCodec(decoderConfig, encoderConfig)

    @JvmSynthetic
    public operator fun invoke(
        decoderConfig: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        encoderConfig: CborEncoderConfig = CborEncoderConfig.DEFAULT,
    ): CborCodec = CborCodec(decoderConfig, encoderConfig)

    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeFull(
        bytes: ByteArray,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
    ): CborDataItem = decodeFull(bytes, 0, bytes.size, config)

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

    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeFull(
        buffer: LongByteBuffer,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
    ): CborDataItem {
        val slice = buffer.asSlice()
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

    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeFirst(
        bytes: ByteArray,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
    ): CborDecodeResult = decodeFirst(bytes, 0, bytes.size, config)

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

    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeFirst(
        buffer: LongByteBuffer,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
    ): CborDataItem {
        val slice = buffer.asSlice()
        val (item, consumed) = decodeSegmentFirst(slice, baseOffset = 0L, config = config)
        buffer.position(buffer.position() + consumed)
        return item
    }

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

    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeSequence(
        buffer: LongByteBuffer,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
    ): List<CborDataItem> {
        if (!buffer.hasRemaining()) return emptyList()
        val slice = buffer.asSlice()
        val items = CborSliceParsers.decodeSequenceSegment(slice, config, initialDepth = 0)
        buffer.position(buffer.position() + slice.byteSize())
        return items
    }

    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun encode(
        item: CborDataItem,
        config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
        buffer: LongByteBuffer? = null,
    ): LongByteBuffer = CborDirectEncoder.encodeToBuffer(item, config, buffer)

    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun encodeToByteArray(
        item: CborDataItem,
        config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
    ): ByteArray = CborDirectEncoder.encodeToByteArray(item, config)

    /**
     * Parses a single [CborDataItem] from RFC 8949 Section 8 / RFC 8610 Appendix G diagnostic notation,
     * applying [config] constraints and validation rules.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun parseDiagnostic(
        diagnostic: String,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
    ): CborDataItem = parseCborDiagnostic(diagnostic, config)

    /**
     * Parses an RFC 8742 CBOR Sequence from diagnostic notation (zero or more comma-separated or
     * whitespace-separated root CBOR data items), applying [config] constraints and validation rules.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun parseDiagnosticSequence(
        diagnostic: String,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
    ): List<CborDataItem> = parseCborDiagnosticSequence(diagnostic, config)

    /**
     * Formats [item] in RFC 8949 Section 8 diagnostic notation.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun formatDiagnostic(
        item: CborDataItem,
        interpretBignums: Boolean = true,
        encodingIndicators: Boolean = false,
    ): String = CborDiagnosticNotation.format(item, interpretBignums = interpretBignums, encodingIndicators = encodingIndicators)

    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun encodeEmbeddedCbor(
        item: CborDataItem,
        config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
        enclosingTag: CborTag? = null,
    ): CborByteString = CborEmbedded.encode(item, config, enclosingTag)

    @JvmStatic
    @JvmOverloads
    public fun encodeEmbeddedCborBytes(
        rawCborBytes: ByteArray,
        enclosingTag: CborTag? = null,
    ): CborByteString = CborEmbedded.encodeBytes(rawCborBytes, enclosingTag)

    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun encodeEmbeddedCborSequence(
        items: Iterable<CborDataItem>,
        config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
        enclosingTag: CborTag? = null,
    ): CborByteString = CborEmbedded.encodeSequence(items, config, enclosingTag)

    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeEmbeddedCbor(
        item: CborDataItem,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        requireTag: Boolean = true,
        ignoreOuterTags: Boolean = false,
    ): CborDataItem = CborEmbedded.decode(item, config, requireTag, ignoreOuterTags)

    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeEmbeddedCbor(
        bytes: ByteArray,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        requireTag: Boolean = true,
        ignoreOuterTags: Boolean = false,
    ): CborDataItem = CborEmbedded.decode(bytes, config, requireTag, ignoreOuterTags)

    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeEmbeddedCborSequence(
        item: CborDataItem,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        requireTag: Boolean = true,
        ignoreOuterTags: Boolean = false,
    ): List<CborDataItem> = CborEmbedded.decodeSequence(item, config, requireTag, ignoreOuterTags)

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
     * Returns a read-only [LongByteBuffer] over the exact parsed CBOR bytes of [item] (including any
     * enclosing tags) if [item] and its tag chain were decoded from wire input, or `null` if constructed in memory.
     */
    @JvmStatic
    public fun rawSliceOrNull(item: CborDataItem): LongByteBuffer? {
        val body = item.cbor ?: return null
        val firstTag = item.tag ?: return body.asLongByteBuffer()
        val tagSegments = ArrayList<MemorySegment>(2)
        var current: CborTag? = firstTag
        var totalBytes = body.byteSize()
        while (current != null) {
            val tagSeg = current.cbor ?: return null
            tagSegments.add(tagSeg)
            totalBytes += tagSeg.byteSize()
            current = current.tag
        }
        if (totalBytes > Int.MAX_VALUE) {
            val combined = java.lang.foreign.Arena.ofAuto().allocate(totalBytes)
            var pos = 0L
            for (i in tagSegments.lastIndex downTo 0) {
                val seg = tagSegments[i]
                MemorySegment.copy(seg, 0L, combined, pos, seg.byteSize())
                pos += seg.byteSize()
            }
            MemorySegment.copy(body, 0L, combined, pos, body.byteSize())
            return combined.asLongByteBuffer()
        }
        val combined = ByteArray(totalBytes.toInt())
        var pos = 0
        for (i in tagSegments.lastIndex downTo 0) {
            val seg = tagSegments[i]
            val len = seg.byteSize().toInt()
            MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, 0L, combined, pos, len)
            pos += len
        }
        val bodyLen = body.byteSize().toInt()
        MemorySegment.copy(body, ValueLayout.JAVA_BYTE, 0L, combined, pos, bodyLen)
        return LongByteBuffer.wrap(combined)
    }

    /**
     * Returns a [ByteArray] copy of the exact parsed CBOR bytes of [item] (including enclosing tags)
     * if [item] was decoded from wire input, or `null` if constructed in memory.
     */
    @JvmStatic
    public fun rawBytesOrNull(item: CborDataItem): ByteArray? = rawSliceOrNull(item)?.toByteArray()

    /**
     * Locks [item]'s retained wire slice so encoders ([Cbor] and [CborGenerator]) emit its exact parsed CBOR bytes
     * verbatim even when `retainParsedSlices = false` or canonical mode is active, until invalidated by container mutation.
     *
     * Has no effect if [item] was constructed in memory without a complete parsed wire slice.
     */
    @JvmStatic
    public fun <T : CborDataItem> lockRawSlice(item: T): T {
        item.markRawSliceLocked()
        return item
    }

    /**
     * Returns `true` if [item] holds a complete parsed wire slice that has been locked via [lockRawSlice]
     * and has not been invalidated by container mutation.
     */
    @JvmStatic
    public fun isRawSliceLocked(item: CborDataItem): Boolean = item.checkRawSliceLocked()

    /**
     * Returns a deep-cloned copy of [item] whose retained CBOR wire slices and byte-string buffers own a
     * compact [ByteArray] and hold no parent links (`cachedParents`) to any enclosing [CborArray] or [CborMap],
     * without re-parsing CBOR wire bytes.
     */
    @JvmStatic
    public fun <T : CborDataItem> detachRawSlice(item: T): T = detachDataItemTree(item, unmodifiableMaps = false)

    @JvmSynthetic
    public fun <T : CborDataItem> detachRawSliceUnmodifiable(item: T): T = detachDataItemTree(item, unmodifiableMaps = true)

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

private fun <T : CborDataItem> detachDataItemTree(
    root: T,
    unmodifiableMaps: Boolean = false,
): T {
    var spanHeapBase: ByteArray? = null
    var spanStartAddr = 0L
    var spanEndAddr = 0L
    var compactBytes: ByteArray? = null

    val rootRaw = root.rawWireOrNull()
    if (rootRaw is ByteArray) {
        val off = root.rawWireOffset()
        val len = root.rawWireLength()
        spanHeapBase = rootRaw
        spanStartAddr = off.toLong()
        spanEndAddr = (off + len).toLong()
        compactBytes = rootRaw.copyOfRange(off, off + len)
    } else if (root !is CborInteger && root !is CborSimpleValue && root !is CborFloat) {
        val rootBody = root.cbor
        if (rootBody != null) {
            val hb = rootBody.heapBase().orElse(null) as? ByteArray
            if (hb != null) {
                val minAddr = rootBody.address()
                val maxAddr = minAddr + rootBody.byteSize()
                val spanLen = maxAddr - minAddr
                if (minAddr >= 0L && maxAddr <= hb.size.toLong() && spanLen in 0L..Int.MAX_VALUE.toLong()) {
                    spanHeapBase = hb
                    spanStartAddr = minAddr
                    spanEndAddr = maxAddr
                    compactBytes = hb.copyOfRange(minAddr.toInt(), maxAddr.toInt())
                }
            }
        }
    }

    var detachedWireObj: Any? = null
    var detachedWireOff = 0
    var detachedWireLen = -1

    fun detachNonScalarWire(item: CborDataItem) {
        detachedWireObj = null
        detachedWireOff = 0
        detachedWireLen = -1
        if (!item.hasRawWire) return
        val raw = item.rawWireOrNull()
        val cBytes = compactBytes
        val hb = spanHeapBase
        if (raw is ByteArray) {
            val off = item.rawWireOffset()
            val len = item.rawWireLength()
            if (cBytes != null && hb != null && raw === hb &&
                off.toLong() >= spanStartAddr && (off + len).toLong() <= spanEndAddr
            ) {
                detachedWireObj = cBytes
                detachedWireOff = (off.toLong() - spanStartAddr).toInt()
                detachedWireLen = len
            } else {
                val copy = raw.copyOfRange(off, off + len)
                detachedWireObj = copy
                detachedWireOff = 0
                detachedWireLen = len
            }
            return
        }
        val seg = item.cbor ?: return
        if (cBytes != null && hb != null && seg.heapBase().orElse(null) === hb) {
            val addr = seg.address()
            val len = seg.byteSize()
            if (addr >= spanStartAddr && addr + len <= spanEndAddr) {
                detachedWireObj = cBytes
                detachedWireOff = (addr - spanStartAddr).toInt()
                detachedWireLen = len.toInt()
                return
            }
        }
        val size = seg.byteSize()
        if (size <= Int.MAX_VALUE.toLong()) {
            val copy = seg.toArray(ValueLayout.JAVA_BYTE)
            detachedWireObj = copy
            detachedWireOff = 0
            detachedWireLen = copy.size
            return
        }
        val copy = java.lang.foreign.Arena.ofAuto().allocate(size)
        MemorySegment.copy(seg, 0L, copy, 0L, size)
        detachedWireObj = copy
        detachedWireOff = 0
        detachedWireLen = -1
    }

    fun detachTagChain(tag: CborTag?): CborTag? {
        if (tag == null) return null
        if (tag.tag == null) {
            val code = tag.wireWidthCodeInt()
            return if (code != 0) CborTag.trustedWithWidthCode(tag.ulongValue, null, code) else CborTag(tag.ulongValue, null)
        }
        val chain = ArrayList<CborTag>(4)
        var cur: CborTag? = tag
        while (cur != null) {
            chain.add(cur)
            cur = cur.tag
        }
        var acc: CborTag? = null
        for (i in chain.lastIndex downTo 0) {
            val t = chain[i]
            val code = t.wireWidthCodeInt()
            acc = if (code != 0) CborTag.trustedWithWidthCode(t.ulongValue, acc, code) else CborTag(t.ulongValue, acc)
        }
        return acc
    }

    fun isLeaf(item: CborDataItem): Boolean =
        when (item) {
            is CborInteger, is CborSimpleValue, is CborFloat -> true
            is CborByteString -> !item.chunked && item.rawChunks == null
            is CborTextString -> !item.chunked
            is CborArray, is CborMap -> false
        }

    fun finishFlags(
        orig: CborDataItem,
        cloned: CborDataItem,
    ): CborDataItem {
        cloned.parsedDepth = orig.parsedDepth
        if (orig.rawSliceLocked && cloned.hasCompleteRawSlice()) {
            cloned.rawSliceLocked = true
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
                    detachNonScalarWire(item)
                    val w = detachedWireObj
                    if (w != null) {
                        CborByteString.trustedSlice(newTag, w, detachedWireOff, detachedWireLen)
                    } else {
                        CborByteString.fromOwnedBuffer(LongByteBuffer.wrap(item.toByteArray()), tag = newTag)
                    }
                }
                is CborTextString -> {
                    detachNonScalarWire(item)
                    val w = detachedWireObj
                    if (w != null) {
                        CborTextString.trustedSlice(newTag, w, detachedWireOff, detachedWireLen, value = item.cachedValueOrNull())
                    } else {
                        CborTextString(item.value, tag = newTag)
                    }
                }
                else -> error("Expected leaf CborDataItem, got ${item.javaClass.simpleName}")
            }
        return finishFlags(item, cloned)
    }

    if (isLeaf(root)) {
        @Suppress("UNCHECKED_CAST")
        return detachLeaf(root) as T
    }

    class DetachStep(
        val orig: CborDataItem,
        val childList: List<CborDataItem>? =
            when (orig) {
                is CborArray -> orig.semanticItems()
                is CborByteString -> if (orig.chunked) orig.chunkItems() else orig.rawChunks
                is CborTextString -> orig.previewChunks()
                else -> null
            },
        val sourcePairs: List<Pair<CborDataItem, CborDataItem>>? =
            if (orig is CborMap) {
                orig.internalEntryPairs() ?: orig.semanticItems().entries.map { it.key to it.value }
            } else {
                null
            },
        val retainExplicitPairs: Boolean = orig is CborMap && orig.internalEntryPairs() != null,
        var index: Int = 0,
        var inMapValue: Boolean = false,
        var builtKey: CborDataItem? = null,
        val byteChunks: ArrayList<CborByteString>? =
            if (orig is CborByteString) ArrayList(childList?.size ?: 0) else null,
        val textChunks: ArrayList<CborTextString>? =
            if (orig is CborTextString) ArrayList(childList?.size ?: 0) else null,
        val arrayItems: ArrayList<CborDataItem>? =
            if (orig is CborArray) ArrayList(childList?.size ?: 0) else null,
        val mapItems: LinkedHashMap<CborDataItem, CborDataItem>? =
            if (orig is CborMap) LinkedHashMap(maxOf(4, sourcePairs?.size ?: 0)) else null,
        val rawPairs: ArrayList<Pair<CborDataItem, CborDataItem>>? =
            if (orig is CborMap && orig.internalEntryPairs() != null) ArrayList(sourcePairs?.size ?: 0) else null,
    )

    val work = ArrayList<DetachStep>(8)
    work.add(DetachStep(root))

    while (true) {
        val top = work[work.lastIndex]
        val container = top.orig
        if (container !is CborMap) {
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
        } else {
            val pairs = top.sourcePairs!!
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
                        if (top.retainExplicitPairs) {
                            top.rawPairs!!.add(kBuilt to vBuilt)
                        }
                    }
                    continue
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
                        CborByteString.trustedSlice(newTag, newBody, newOff, newLen, chunked = container.chunked, chunks = top.byteChunks!!)
                    } else if (container.chunked) {
                        CborByteString(buffer = null, tag = newTag, chunked = true, chunks = top.byteChunks!!)
                    } else {
                        CborByteString(
                            buffer = LongByteBuffer.wrap(container.toByteArray()),
                            tag = newTag,
                            chunked = false,
                            chunks = top.byteChunks!!,
                        )
                    }
                is CborTextString ->
                    if (newBody != null) {
                        CborTextString.trustedSlice(newTag, newBody, newOff, newLen, chunked = true, chunks = top.textChunks!!)
                    } else {
                        CborTextString(value = null, tag = newTag, chunked = true, chunks = top.textChunks!!)
                    }
                is CborArray ->
                    CborArray.trusted(
                        items = top.arrayItems!!,
                        tag = newTag,
                        cbor = newBody,
                        chunked = container.chunked,
                        preserveIndefiniteFraming = container.preserveIndefiniteFraming,
                        wireOffset = newOff,
                        wireLength = newLen,
                    )
                is CborMap ->
                    if (unmodifiableMaps) {
                        CborMap.trustedUnmodifiable(
                            items = top.mapItems!!,
                            tag = newTag,
                            cbor = newBody,
                            chunked = container.chunked,
                            rawEntryPairs = top.rawPairs,
                            preserveEntryOrder = container.preserveEntryOrder,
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
            is CborArray -> parent.arrayItems!!.add(finished)
            is CborMap -> {
                if (parent.inMapValue) {
                    parent.builtKey = finished
                } else {
                    val kBuilt = parent.builtKey!!
                    parent.builtKey = null
                    parent.mapItems!![kBuilt] = finished
                    if (parent.retainExplicitPairs) {
                        parent.rawPairs!!.add(kBuilt to finished)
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
                if (!k.hasRawWire) {
                    needsHashSet = true
                    break
                }
                allStrictlyImmutable = false
            }
            is CborMap -> {
                if (k.isUnmodifiable || !k.hasRawWire) {
                    needsHashSet = true
                    break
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
                if (bignumByteStringCount == 0 && nanFloatCount == 0 && (!hasTaggedKey || normalizeBignums)) {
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
internal fun validatePlainCborMapUniqueKeys(
    map: CborMap,
    entries: Map<CborDataItem, CborDataItem>,
    normalizeBignums: Boolean,
    canonicalizeNaN: Boolean = false,
    seenScratch: HashSet<CborDataItem>? = null,
) {
    if (map.hasVerifiedPlainKeys(normalizeBignums, canonicalizeNaN)) return
    if (entries is CanonicalMap) return
    val size = entries.size
    if (size == 0) {
        map.markPlainKeysVerified(PLAIN_KEYS_BASIC or PLAIN_KEYS_NORMALIZED)
        return
    }
    if (size == 1) {
        if (normalizeBignums) {
            val k = entries.keys.first()
            if (!k.isRawSliceLocked && k.tag != null) {
                CborBignum.validateNormalizableTagChain(k)
            }
        }
        return
    }
    if (entries is java.util.HashMap<*, *>) {
        var needsHashSet = false
        var allStrictlyImmutable = true
        var hasIntegerKey = false
        var bignumByteStringCount = 0
        var nanFloatCount = 0
        var hasTaggedKey = false
        for (entry in entries.entries) {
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
                    if (!k.hasRawWire) {
                        needsHashSet = true
                        break
                    }
                    allStrictlyImmutable = false
                }
                is CborMap -> {
                    if (k.isUnmodifiable || !k.hasRawWire) {
                        needsHashSet = true
                        break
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
                    if (bignumByteStringCount == 0 && nanFloatCount == 0 && (!hasTaggedKey || normalizeBignums)) {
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
    validatePlainMapUniqueKeysSlow(entries, normalizeBignums, canonicalizeNaN, seenScratch)
}

@JvmSynthetic
internal fun validatePlainMapUniqueKeys(
    entries: Map<CborDataItem, CborDataItem>,
    normalizeBignums: Boolean,
    canonicalizeNaN: Boolean = false,
    seenScratch: HashSet<CborDataItem>? = null,
) {
    if (entries is CanonicalMap) return
    val size = entries.size
    if (size <= 1) {
        if (normalizeBignums && size == 1) {
            val k = entries.keys.first()
            if (!k.isRawSliceLocked && k.tag != null) {
                CborBignum.validateNormalizableTagChain(k)
            }
        }
        return
    }
    val cls = entries.javaClass
    if (cls === LinkedHashMap::class.java || cls === HashMap::class.java) {
        var needsHashSet = false
        var hasIntegerKey = false
        var bignumByteStringCount = 0
        var nanFloatCount = 0
        for (entry in entries.entries) {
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
                    if (!k.hasRawWire) {
                        needsHashSet = true
                        break
                    }
                }
                is CborMap -> {
                    if (k.isUnmodifiable || !k.hasRawWire) {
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
    validatePlainMapUniqueKeysSlow(entries, normalizeBignums, canonicalizeNaN, seenScratch)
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

private fun normalizePlainKeyForDuplicateCheck(
    k: CborDataItem,
    normalizeBignums: Boolean,
    canonicalizeNaN: Boolean,
): CborDataItem {
    if (k.isRawSliceLocked) return k
    if (normalizeBignums && k.tag != null) {
        CborBignum.validateNormalizableTagChain(k)
    }
    if (normalizeBignums &&
        k is CborByteString &&
        k.tag != null &&
        (k.tag.ulongValue == 2uL || k.tag.ulongValue == 3uL)
    ) {
        return normalizeBignumDataItemForPlainCheck(k)
    }
    if (canonicalizeNaN && k is CborFloat && k.value.isNaN()) {
        return CborFloat(Double.NaN, CborOtherType.IEEE_754_HALF_PRECISION_FLOAT, k.tag)
    }
    return k
}

private fun normalizeBignumDataItemForPlainCheck(item: CborByteString): CborDataItem {
    val innerTag = item.tag ?: return item
    if (!item.chunked) {
        val cached = item.cachedBufferOrNull()
        val seg: MemorySegment
        val baseOffset: Long
        val payloadLen: Long
        if (cached != null) {
            seg = cached.internalSegment()
            baseOffset = 0L
            payloadLen = cached.limit
        } else {
            val encoded = item.cbor ?: return item
            val info = encoded.get(ValueLayout.JAVA_BYTE, 0L).toInt() and 0x1f
            baseOffset =
                when (info) {
                    in 0..23 -> 1L
                    24 -> 2L
                    25 -> 3L
                    26 -> 5L
                    27 -> 9L
                    else -> throw CborException("Invalid byte string header")
                }
            seg = encoded
            payloadLen = encoded.byteSize() - baseOffset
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
