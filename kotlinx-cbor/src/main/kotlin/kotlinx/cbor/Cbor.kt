package kotlinx.cbor

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import kotlinx.cbor.model.*
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.ByteBuffer

/**
 * Result of [Cbor.decodeFirst] over a byte array slice, pairing the decoded [item] with [bytesConsumed].
 */
data class CborDecodeResult(
    val item: CborDataItem,
    val bytesConsumed: Long,
)

/**
 * Synchronous and buffer-oriented RFC 8949 CBOR codec supporting configurable [CborDecoderConfig]
 * and [CborEncoderConfig] (including Core Deterministic and length-first canonical modes).
 */
class Cbor
    @JvmOverloads
    constructor(
        val decoderConfig: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        val encoderConfig: CborEncoderConfig = CborEncoderConfig.DEFAULT,
    ) {
        /**
         * Decodes a single CBOR data item from [bytes] and fails with [CborException] if trailing bytes remain.
         */
        fun decodeFull(bytes: ByteArray): CborDataItem = decodeFull(bytes, 0, bytes.size, decoderConfig)

        /**
         * Decodes a single CBOR data item from [buffer] (`position..limit`), advancing `position` to `limit`,
         * and fails with [CborException] if trailing bytes remain.
         */
        fun decodeFull(buffer: LongByteBuffer): CborDataItem = decodeFull(buffer, decoderConfig)

        /**
         * Decodes a single CBOR data item from [buffer] (`position..limit`), advancing `position` to `limit`,
         * and fails with [CborException] if trailing bytes remain.
         */
        fun decodeFull(buffer: ByteBuffer): CborDataItem = decodeFull(buffer, decoderConfig)

        /**
         * Decodes the first CBOR data item from `bytes[offset .. offset + length)` and returns both
         * the decoded item and the number of bytes consumed without rejecting trailing bytes.
         */
        @JvmOverloads
        fun decodeFirst(
            bytes: ByteArray,
            offset: Int = 0,
            length: Int = bytes.size - offset,
        ): CborDecodeResult = decodeFirst(bytes, offset, length, decoderConfig)

        /**
         * Decodes the first CBOR data item from [buffer] (`position..limit`), advancing `buffer.position`
         * by the exact number of bytes consumed while leaving any trailing bytes unread.
         */
        fun decodeFirst(buffer: LongByteBuffer): CborDataItem = decodeFirst(buffer, decoderConfig)

        /**
         * Decodes the first CBOR data item from [buffer] (`position..limit`), advancing `buffer.position`
         * by the exact number of bytes consumed while leaving any trailing bytes unread.
         */
        fun decodeFirst(buffer: ByteBuffer): CborDataItem = decodeFirst(buffer, decoderConfig)

        /**
         * Decodes an RFC 8742 CBOR Sequence (zero or more concatenated root CBOR data items) from [bytes].
         */
        fun decodeSequence(bytes: ByteArray): List<CborDataItem> = decodeSequence(bytes, decoderConfig)

        /**
         * Decodes an RFC 8742 CBOR Sequence (zero or more concatenated root CBOR data items) from [buffer].
         */
        fun decodeSequence(buffer: LongByteBuffer): List<CborDataItem> = decodeSequence(buffer, decoderConfig)

        /**
         * Encodes [item] according to [encoderConfig], writing into [buffer] if provided or allocating a new [LongByteBuffer].
         */
        @JvmOverloads
        fun encode(
            item: CborDataItem,
            buffer: LongByteBuffer? = null,
        ): LongByteBuffer = encode(item, encoderConfig, buffer)

        /**
         * Encodes [item] according to [encoderConfig] into a newly allocated [ByteArray].
         */
        fun encodeToByteArray(item: CborDataItem): ByteArray = encodeToByteArray(item, encoderConfig)

        /**
         * Encodes [item] according to [encoderConfig] and wraps the encoded bytes in a `Tag 24` [CborByteString].
         */
        @JvmOverloads
        fun encodeEmbeddedCbor(
            item: CborDataItem,
            enclosingTag: CborTag? = null,
        ): CborByteString = CborEmbedded.encode(item, encoderConfig, enclosingTag)

        /**
         * Encodes [items] as a concatenated CBOR sequence according to [encoderConfig] and wraps the bytes
         * in a `Tag 24` [CborByteString].
         */
        @JvmOverloads
        fun encodeEmbeddedCborSequence(
            items: Iterable<CborDataItem>,
            enclosingTag: CborTag? = null,
        ): CborByteString = CborEmbedded.encodeSequence(items, encoderConfig, enclosingTag)

        /**
         * Unwraps a definite or chunked `Tag 24` [CborByteString] and decodes the single embedded CBOR item
         * according to [decoderConfig].
         */
        @JvmOverloads
        fun decodeEmbeddedCbor(
            item: CborDataItem,
            requireTag: Boolean = true,
            ignoreOuterTags: Boolean = false,
        ): CborDataItem = CborEmbedded.decode(item, decoderConfig, requireTag, ignoreOuterTags)

        /**
         * Decodes outer CBOR wire [bytes] and the enclosed `Tag 24` embedded CBOR item according to [decoderConfig].
         */
        @JvmOverloads
        fun decodeEmbeddedCbor(
            bytes: ByteArray,
            requireTag: Boolean = true,
            ignoreOuterTags: Boolean = false,
        ): CborDataItem = CborEmbedded.decode(bytes, decoderConfig, requireTag, ignoreOuterTags)

        /**
         * Unwraps a definite or chunked `Tag 24` [CborByteString] and decodes zero or more concatenated
         * embedded CBOR items according to [decoderConfig].
         */
        @JvmOverloads
        fun decodeEmbeddedCborSequence(
            item: CborDataItem,
            requireTag: Boolean = true,
            ignoreOuterTags: Boolean = false,
        ): List<CborDataItem> = CborEmbedded.decodeSequence(item, decoderConfig, requireTag, ignoreOuterTags)

        /**
         * Decodes outer CBOR wire [bytes] and the enclosed `Tag 24` embedded CBOR sequence according to [decoderConfig].
         */
        @JvmOverloads
        fun decodeEmbeddedCborSequence(
            bytes: ByteArray,
            requireTag: Boolean = true,
            ignoreOuterTags: Boolean = false,
        ): List<CborDataItem> = CborEmbedded.decodeSequence(bytes, decoderConfig, requireTag, ignoreOuterTags)

        /**
         * Creates a zero-copy [CborParser] configured with [decoderConfig] over `bytes[offset .. offset + length)`.
         */
        @JvmOverloads
        fun createParser(
            bytes: ByteArray,
            offset: Int = 0,
            length: Int = bytes.size - offset,
        ): CborParser = CborParser.fromBytes(bytes, offset, length, decoderConfig)

        /**
         * Creates a zero-copy [CborParser] configured with [decoderConfig] over [buffer]'s remaining bytes.
         */
        fun createParser(buffer: LongByteBuffer): CborParser = CborParser.fromBuffer(buffer, decoderConfig)

        /**
         * Creates a [CborParser] configured with [decoderConfig] over [buffer]'s remaining bytes.
         */
        fun createParser(buffer: ByteBuffer): CborParser = CborParser.fromBuffer(buffer, decoderConfig)

        /**
         * Creates a streaming [CborParser] configured with [decoderConfig] over [pipe].
         */
        @JvmOverloads
        fun createParser(
            pipe: CborBytePipe,
            closePipeOnClose: Boolean = false,
        ): CborParser = CborParser(pipe, decoderConfig, closePipeOnClose)

        /**
         * Creates a synchronous growable byte-array [CborGenerator] configured with [encoderConfig].
         */
        @JvmOverloads
        fun createGenerator(
            initialCapacity: Int = CborGenerator.DEFAULT_INITIAL_CAPACITY,
            chunkSize: Int = CborBytePipe.DEFAULT_CHUNK_SIZE,
        ): CborGenerator = CborGenerator.forByteArray(encoderConfig, initialCapacity, chunkSize)

        /**
         * Creates a synchronous [CborGenerator] configured with [encoderConfig] writing to [output].
         */
        @JvmOverloads
        fun createGenerator(
            output: OutputStream,
            chunkSize: Int = CborBytePipe.DEFAULT_CHUNK_SIZE,
            closeOutputOnClose: Boolean = false,
        ): CborGenerator = CborGenerator.toOutputStream(output, encoderConfig, chunkSize, closeOutputOnClose)

        /**
         * Creates a synchronous [CborGenerator] configured with [encoderConfig] writing into [buffer].
         */
        @JvmOverloads
        fun createGenerator(
            buffer: LongByteBuffer,
            chunkSize: Int = CborBytePipe.DEFAULT_CHUNK_SIZE,
        ): CborGenerator = CborGenerator.toBuffer(buffer, encoderConfig, chunkSize)

        /**
         * Creates an asynchronous [CborGenerator] configured with [encoderConfig] writing into [pipe].
         */
        @JvmOverloads
        fun createGenerator(
            pipe: CborBytePipe,
            chunkSize: Int = CborBytePipe.DEFAULT_CHUNK_SIZE,
            closePipeOnClose: Boolean = false,
        ): CborGenerator = CborGenerator(pipe, encoderConfig, chunkSize, closePipeOnClose)

        companion object {
            /** Default RFC 8949 generic codec instance. */
            @JvmField
            val DEFAULT = Cbor(CborDecoderConfig.DEFAULT, CborEncoderConfig.DEFAULT)

            /** RFC 8949 Core Deterministic codec instance (Section 4.2.1). */
            @JvmField
            val CORE_DETERMINISTIC = Cbor(CborDecoderConfig.CORE_DETERMINISTIC, CborEncoderConfig.CORE_DETERMINISTIC)

            /** RFC 8949 Section 4.2.3 / RFC 7049 length-first canonical codec instance. */
            @JvmField
            val LENGTH_FIRST_CANONICAL =
                Cbor(CborDecoderConfig.LENGTH_FIRST_CANONICAL, CborEncoderConfig.LENGTH_FIRST_CANONICAL)

            @JvmStatic
            fun decodeFull(
                bytes: ByteArray,
                config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
            ): CborDataItem = decodeFull(bytes, 0, bytes.size, config)

            @JvmStatic
            fun decodeFull(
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
            fun decodeFull(
                buffer: LongByteBuffer,
                config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
            ): CborDataItem {
                val slice = copyIndependentSegment(buffer.asSlice())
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
            fun decodeFull(
                buffer: ByteBuffer,
                config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
            ): CborDataItem {
                val remaining = buffer.remaining()
                val copy = ByteArray(remaining)
                buffer.duplicate().get(copy)
                val item = decodeFull(copy, 0, copy.size, config)
                buffer.position(buffer.limit())
                return item
            }

            @JvmStatic
            fun decodeFirst(
                bytes: ByteArray,
                config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
            ): CborDecodeResult = decodeFirst(bytes, 0, bytes.size, config)

            @JvmStatic
            fun decodeFirst(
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
            fun decodeFirst(
                buffer: LongByteBuffer,
                config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
            ): CborDataItem {
                val slice = copyIndependentSegment(buffer.asSlice())
                val (item, consumed) = decodeSegmentFirst(slice, baseOffset = 0L, config = config)
                buffer.position(buffer.position() + consumed)
                return item
            }

            @JvmStatic
            fun decodeFirst(
                buffer: ByteBuffer,
                config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
            ): CborDataItem {
                val remaining = buffer.remaining()
                val copy = ByteArray(remaining)
                buffer.duplicate().get(copy)
                val result = decodeFirst(copy, 0, copy.size, config)
                buffer.position(buffer.position() + result.bytesConsumed.toInt())
                return result.item
            }

            @JvmStatic
            fun decodeSequence(
                bytes: ByteArray,
                config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
            ): List<CborDataItem> {
                if (bytes.isEmpty()) return emptyList()
                val total = bytes.size.toLong()
                val fullSegment = MemorySegment.ofArray(bytes)
                val items = ArrayList<CborDataItem>()
                var cursor = 0L
                while (cursor < total) {
                    val slice = fullSegment.asSlice(cursor, total - cursor)
                    val (item, consumed) = decodeSegmentFirst(slice, baseOffset = cursor, config = config)
                    items.add(item)
                    cursor += consumed
                }
                return items
            }

            @JvmStatic
            fun decodeSequence(
                buffer: LongByteBuffer,
                config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
            ): List<CborDataItem> {
                if (!buffer.hasRemaining()) return emptyList()
                val baseSegment = copyIndependentSegment(buffer.asSlice())
                val total = baseSegment.byteSize()
                val items = ArrayList<CborDataItem>()
                var cursor = 0L
                while (cursor < total) {
                    val slice = baseSegment.asSlice(cursor, total - cursor)
                    val (item, consumed) = decodeSegmentFirst(slice, baseOffset = cursor, config = config)
                    items.add(item)
                    cursor += consumed
                }
                buffer.position(buffer.position() + total)
                return items
            }

            @JvmStatic
            fun encode(
                item: CborDataItem,
                config: CborEncoderConfig,
            ): LongByteBuffer = encode(item, config, null)

            @JvmStatic
            fun encode(
                item: CborDataItem,
                config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
                buffer: LongByteBuffer? = null,
            ): LongByteBuffer {
                val encodedBytes = encodeToByteArray(item, config)
                if (buffer == null) {
                    return LongByteBuffer.wrap(encodedBytes)
                }
                buffer.put(LongByteBuffer.wrap(encodedBytes))
                return buffer.flip()
            }

            @JvmStatic
            fun encodeToByteArray(
                item: CborDataItem,
                config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
            ): ByteArray {
                if (config == CborEncoderConfig.DEFAULT) {
                    rawBytesOrNull(item)?.let { return it }
                }
                val out = ByteArrayOutputStream(64)
                writeConfiguredItem(out, item, config)
                return out.toByteArray()
            }

            @JvmStatic
            fun encodeEmbeddedCbor(
                item: CborDataItem,
                config: CborEncoderConfig,
            ): CborByteString = CborEmbedded.encode(item, config, null)

            @JvmStatic
            fun encodeEmbeddedCbor(
                item: CborDataItem,
                config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
                enclosingTag: CborTag? = null,
            ): CborByteString = CborEmbedded.encode(item, config, enclosingTag)

            @JvmStatic
            @JvmOverloads
            fun encodeEmbeddedCborBytes(
                rawCborBytes: ByteArray,
                enclosingTag: CborTag? = null,
            ): CborByteString = CborEmbedded.encodeBytes(rawCborBytes, enclosingTag)

            @JvmStatic
            fun encodeEmbeddedCborSequence(
                items: Iterable<CborDataItem>,
                config: CborEncoderConfig,
            ): CborByteString = CborEmbedded.encodeSequence(items, config, null)

            @JvmStatic
            fun encodeEmbeddedCborSequence(
                items: Iterable<CborDataItem>,
                config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
                enclosingTag: CborTag? = null,
            ): CborByteString = CborEmbedded.encodeSequence(items, config, enclosingTag)

            @JvmStatic
            fun decodeEmbeddedCbor(
                item: CborDataItem,
                config: CborDecoderConfig,
            ): CborDataItem = CborEmbedded.decode(item, config)

            @JvmStatic
            fun decodeEmbeddedCbor(
                item: CborDataItem,
                config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
                requireTag: Boolean = true,
                ignoreOuterTags: Boolean = false,
            ): CborDataItem = CborEmbedded.decode(item, config, requireTag, ignoreOuterTags)

            @JvmStatic
            fun decodeEmbeddedCbor(
                bytes: ByteArray,
                config: CborDecoderConfig,
            ): CborDataItem = CborEmbedded.decode(bytes, config)

            @JvmStatic
            fun decodeEmbeddedCbor(
                bytes: ByteArray,
                config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
                requireTag: Boolean = true,
                ignoreOuterTags: Boolean = false,
            ): CborDataItem = CborEmbedded.decode(bytes, config, requireTag, ignoreOuterTags)

            @JvmStatic
            fun decodeEmbeddedCborSequence(
                item: CborDataItem,
                config: CborDecoderConfig,
            ): List<CborDataItem> = CborEmbedded.decodeSequence(item, config)

            @JvmStatic
            fun decodeEmbeddedCborSequence(
                item: CborDataItem,
                config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
                requireTag: Boolean = true,
                ignoreOuterTags: Boolean = false,
            ): List<CborDataItem> = CborEmbedded.decodeSequence(item, config, requireTag, ignoreOuterTags)

            @JvmStatic
            fun decodeEmbeddedCborSequence(
                bytes: ByteArray,
                config: CborDecoderConfig,
            ): List<CborDataItem> = CborEmbedded.decodeSequence(bytes, config)

            @JvmStatic
            fun decodeEmbeddedCborSequence(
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
            fun rawSliceOrNull(item: CborDataItem): LongByteBuffer? {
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
            fun rawBytesOrNull(item: CborDataItem): ByteArray? = rawSliceOrNull(item)?.toByteArray()

            private fun validateArrayBounds(
                size: Int,
                offset: Int,
                length: Int,
            ) {
                require(offset >= 0 && length >= 0 && offset <= size - length) {
                    "Slice (offset=$offset, length=$length) out of bounds for array of size $size"
                }
            }

            private fun copyIndependentSegment(slice: MemorySegment): MemorySegment {
                val size = slice.byteSize()
                if (size == 0L) return MemorySegment.ofArray(ByteArray(0))
                if (size <= Int.MAX_VALUE) {
                    return MemorySegment.ofArray(slice.toArray(ValueLayout.JAVA_BYTE))
                }
                val copy = java.lang.foreign.Arena.ofAuto().allocate(size)
                MemorySegment.copy(slice, 0L, copy, 0L, size)
                return copy
            }

            private fun decodeSegmentFirst(
                segment: MemorySegment,
                baseOffset: Long,
                config: CborDecoderConfig,
            ): CborDecodeResult {
                if (segment.byteSize() == 0L) {
                    throw CborException(
                        message = "End of CBOR input at offset $baseOffset",
                        offset = baseOffset,
                        containerPath = "$",
                    )
                }
                val reader = CborReader(segment, baseOffset = baseOffset, config = config)
                val item =
                    try {
                        reader.read()
                    } catch (_: CborReader.Incomplete) {
                        val streamOffset = baseOffset + segment.byteSize()
                        val path = reader.currentContainerPath()
                        val offending =
                            if (reader.position < segment.byteSize()) {
                                segment.get(ValueLayout.JAVA_BYTE, reader.position).toInt() and 0xff
                            } else {
                                null
                            }
                        throw CborException(
                            message = "Truncated CBOR input at offset $streamOffset in $path",
                            offset = streamOffset,
                            offendingByte = offending,
                            containerPath = path,
                        )
                    }
                return CborDecodeResult(item, reader.position)
            }
        }
    }

private sealed interface ConfiguredWriteTask {
    data object BreakByte : ConfiguredWriteTask

    class Item(
        val item: CborDataItem,
    ) : ConfiguredWriteTask

    class ByteChunks(
        val chunks: List<CborByteString>,
        var index: Int,
    ) : ConfiguredWriteTask

    class ArrayElements(
        val list: List<CborDataItem>,
        var index: Int,
    ) : ConfiguredWriteTask

    class MapEntries(
        val entries: Iterator<Map.Entry<CborDataItem, CborDataItem>>,
    ) : ConfiguredWriteTask
}

internal fun writeConfiguredItem(
    out: ByteArrayOutputStream,
    root: CborDataItem,
    config: CborEncoderConfig,
) {
    if (config.retainParsedSlices) {
        val raw = Cbor.rawBytesOrNull(root)
        if (raw != null) {
            out.write(raw)
            return
        }
    }

    val stack = ArrayDeque<ConfiguredWriteTask>()
    stack.addLast(ConfiguredWriteTask.Item(root))

    while (stack.isNotEmpty()) {
        when (val task = stack.removeLast()) {
            ConfiguredWriteTask.BreakByte -> out.write(0xff)
            is ConfiguredWriteTask.ByteChunks -> {
                if (task.index < task.chunks.size) {
                    val chunk = task.chunks[task.index++]
                    require(!chunk.chunked && chunk.tag == null) { "Byte string chunks must be untagged and definite" }
                    if (task.index < task.chunks.size) {
                        stack.addLast(task)
                    }
                    stack.addLast(ConfiguredWriteTask.Item(chunk))
                }
            }
            is ConfiguredWriteTask.ArrayElements -> {
                if (task.index < task.list.size) {
                    val child = task.list[task.index++]
                    if (task.index < task.list.size) {
                        stack.addLast(task)
                    }
                    stack.addLast(ConfiguredWriteTask.Item(child))
                }
            }
            is ConfiguredWriteTask.MapEntries -> {
                if (task.entries.hasNext()) {
                    val entry = task.entries.next()
                    if (task.entries.hasNext()) {
                        stack.addLast(task)
                    }
                    stack.addLast(ConfiguredWriteTask.Item(entry.value))
                    stack.addLast(ConfiguredWriteTask.Item(entry.key))
                }
            }
            is ConfiguredWriteTask.Item -> {
                val item = task.item
                if (config.retainParsedSlices) {
                    val raw = Cbor.rawBytesOrNull(item)
                    if (raw != null) {
                        out.write(raw)
                        continue
                    }
                }

                if (config.normalizeBignums && item is CborByteString) {
                    val innerTag = item.tag
                    if (innerTag != null && (innerTag.ulongValue == 2uL || innerTag.ulongValue == 3uL)) {
                        val rawMag = CborBignum.extractByteStringBytes(item)
                        var firstNonZero = 0
                        while (firstNonZero < rawMag.size && rawMag[firstNonZero] == 0.toByte()) {
                            firstNonZero++
                        }
                        val minLen = rawMag.size - firstNonZero
                        val negative = innerTag.ulongValue == 3uL
                        writeTagChain(out, innerTag.tag, retainSlices = config.retainParsedSlices)
                        if (minLen <= 8) {
                            var u = 0uL
                            for (i in firstNonZero until rawMag.size) {
                                u = (u shl 8) or (rawMag[i].toInt() and 0xff).toULong()
                            }
                            writeHeader(out, if (negative) 1 else 0, u)
                        } else {
                            writeHeader(out, 6, innerTag.ulongValue)
                            writeHeader(out, 2, minLen.toULong())
                            out.write(rawMag, firstNonZero, minLen)
                        }
                        continue
                    }
                }

                writeTagChain(out, item.tag, retainSlices = config.retainParsedSlices)

                val bodySlice = item.cbor
                if (config.retainParsedSlices && bodySlice != null) {
                    val bodyBytes = bodySlice.toArray(ValueLayout.JAVA_BYTE)
                    out.write(bodyBytes)
                    continue
                }

                when (item) {
                    is CborInteger -> writeHeader(out, item.majorType.value, item.ulongValue)
                    is CborByteString -> {
                        if (item.chunked && !config.definiteLengthsOnly) {
                            out.write(0x5f)
                            val chunks = item.previewChunks()
                            stack.addLast(ConfiguredWriteTask.BreakByte)
                            if (chunks.isNotEmpty()) {
                                stack.addLast(ConfiguredWriteTask.ByteChunks(chunks, 0))
                            }
                        } else {
                            val bytes = CborBignum.extractByteStringBytes(item)
                            writeHeader(out, 2, bytes.size.toULong())
                            out.write(bytes)
                        }
                    }
                    is CborTextString -> {
                        if (item.chunked && !config.definiteLengthsOnly) {
                            out.write(0x7f)
                            for (chunk in item.previewChunks()) {
                                require(!chunk.chunked && chunk.tag == null) { "Text string chunks must be untagged and definite" }
                                val utf8 = chunk.longByteBuffer.toByteArray()
                                writeHeader(out, 3, utf8.size.toULong())
                                out.write(utf8)
                            }
                            out.write(0xff)
                        } else {
                            val utf8 =
                                if (item.chunked) {
                                    item.value.encodeToByteArray(throwOnInvalidSequence = true)
                                } else {
                                    item.longByteBuffer.toByteArray()
                                }
                            writeHeader(out, 3, utf8.size.toULong())
                            out.write(utf8)
                        }
                    }
                    is CborArray -> {
                        val elements = item.semanticItems()
                        if (item.chunked && !config.definiteLengthsOnly) {
                            out.write(0x9f)
                            stack.addLast(ConfiguredWriteTask.BreakByte)
                            if (elements.isNotEmpty()) {
                                stack.addLast(ConfiguredWriteTask.ArrayElements(elements, 0))
                            }
                        } else {
                            writeHeader(out, 4, elements.size.toULong())
                            if (elements.isNotEmpty()) {
                                stack.addLast(ConfiguredWriteTask.ArrayElements(elements, 0))
                            }
                        }
                    }
                    is CborMap -> {
                        val entries = item.semanticItems()
                        if (config.canonicalMode == CanonicalMode.NONE) {
                            if (item.chunked && !config.definiteLengthsOnly) {
                                out.write(0xbf)
                                stack.addLast(ConfiguredWriteTask.BreakByte)
                                if (entries.isNotEmpty()) {
                                    stack.addLast(ConfiguredWriteTask.MapEntries(entries.entries.iterator()))
                                }
                            } else {
                                writeHeader(out, 5, entries.size.toULong())
                                if (entries.isNotEmpty()) {
                                    stack.addLast(ConfiguredWriteTask.MapEntries(entries.entries.iterator()))
                                }
                            }
                        } else {
                            val encodedEntries = ArrayList<Pair<ByteArray, ByteArray>>(entries.size)
                            for ((k, v) in entries) {
                                val keyOut = ByteArrayOutputStream(32)
                                writeConfiguredItem(keyOut, k, config)
                                val valOut = ByteArrayOutputStream(32)
                                writeConfiguredItem(valOut, v, config)
                                encodedEntries.add(keyOut.toByteArray() to valOut.toByteArray())
                            }
                            val sortOrder =
                                if (config.canonicalMode == CanonicalMode.CORE_DETERMINISTIC) {
                                    CanonicalSortOrder.CORE_DETERMINISTIC
                                } else {
                                    CanonicalSortOrder.LENGTH_FIRST
                                }
                            encodedEntries.sortWith { a, b -> compareEncodedBytes(a.first, b.first, sortOrder) }
                            for (i in 1 until encodedEntries.size) {
                                if (encodedEntries[i - 1].first.contentEquals(encodedEntries[i].first)) {
                                    throw CborException("Duplicate canonical map key produced during deterministic normalization")
                                }
                            }
                            writeHeader(out, 5, encodedEntries.size.toULong())
                            for ((kBytes, vBytes) in encodedEntries) {
                                out.write(kBytes)
                                out.write(vBytes)
                            }
                        }
                    }
                    is CborSimpleValue -> {
                        if (item.cborSimpleValueType == CborSimpleValueType.RESERVED) {
                            throw CborException("Reserved simple value type")
                        }
                        val u = item.unsignedValue.toInt()
                        if (u <= 23) {
                            out.write(0xe0 or u)
                        } else {
                            out.write(0xf8)
                            out.write(u)
                        }
                    }
                    is CborFloat -> {
                        if (config.narrowFloats) {
                            writeShortestFloat(out, item.value, canonicalizeNaN = config.canonicalizeNaN)
                        } else {
                            when (item.type) {
                                CborOtherType.IEEE_754_HALF_PRECISION_FLOAT -> {
                                    val half = doubleToHalfBits(item.value)
                                    out.write(0xf9)
                                    out.write((half ushr 8) and 0xff)
                                    out.write(half and 0xff)
                                }
                                CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT -> {
                                    val bits = floatBitsPreservingNaN(item.value)
                                    out.write(0xfa)
                                    writeFixedBigEndian(out, bits.toUInt().toULong(), 4)
                                }
                                else -> {
                                    out.write(0xfb)
                                    writeFixedBigEndian(out, item.value.toRawBits().toULong(), 8)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun writeTagChain(
    out: ByteArrayOutputStream,
    tag: CborTag?,
    retainSlices: Boolean,
) {
    if (tag == null) return
    val chain = ArrayList<CborTag>(2)
    var current = tag
    while (current != null) {
        chain.add(current)
        current = current.tag
    }
    for (i in chain.lastIndex downTo 0) {
        val t = chain[i]
        if (retainSlices && t.cbor != null) {
            out.write(t.cbor.toArray(ValueLayout.JAVA_BYTE))
        } else {
            writeHeader(out, 6, t.ulongValue)
        }
    }
}

private fun writeHeader(
    out: ByteArrayOutputStream,
    major: Int,
    arg: ULong,
) {
    val majorBits = major shl 5
    when {
        arg <= 23uL -> out.write(majorBits or arg.toInt())
        arg <= 0xffuL -> {
            out.write(majorBits or 24)
            out.write(arg.toInt())
        }
        arg <= 0xffffuL -> {
            out.write(majorBits or 25)
            writeFixedBigEndian(out, arg, 2)
        }
        arg <= 0xffffffffuL -> {
            out.write(majorBits or 26)
            writeFixedBigEndian(out, arg, 4)
        }
        else -> {
            out.write(majorBits or 27)
            writeFixedBigEndian(out, arg, 8)
        }
    }
}

private fun writeFixedBigEndian(
    out: ByteArrayOutputStream,
    value: ULong,
    byteCount: Int,
) {
    for (shift in (byteCount - 1) * 8 downTo 0 step 8) {
        out.write(((value shr shift) and 0xffuL).toInt())
    }
}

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

internal fun compareEncodedSlices(
    segment: MemorySegment,
    leftStart: Long,
    leftEnd: Long,
    rightStart: Long,
    rightEnd: Long,
    order: CanonicalSortOrder,
): Int = compareEncodedSlices(segment, leftStart, leftEnd, segment, rightStart, rightEnd, order)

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
    val mismatch =
        MemorySegment.mismatch(leftSegment, leftStart, leftStart + minLen, rightSegment, rightStart, rightStart + minLen)
    if (mismatch >= 0L) {
        val a = leftSegment.get(ValueLayout.JAVA_BYTE, leftStart + mismatch).toInt() and 0xff
        val b = rightSegment.get(ValueLayout.JAVA_BYTE, rightStart + mismatch).toInt() and 0xff
        return a.compareTo(b)
    }
    return leftLen.compareTo(rightLen)
}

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
 * Returns the shortest lossless IEEE 754 byte width (`2`, `4`, or `8`) for [value]
 * under RFC 8949 section 4.1 / 4.2.1 rules (preserving `-0.0` sign and NaN sign/payload bits).
 */
internal fun shortestFloatByteWidth(
    value: Double,
    canonicalizeNaN: Boolean = false,
): Int {
    if (value.isNaN()) {
        if (canonicalizeNaN) return 2
        val raw = value.toRawBits()
        val frac52 = raw and 0x000fffffffffffffL
        if ((frac52 and ((1L shl 42) - 1L)) == 0L && (frac52 ushr 42) != 0L) return 2
        if ((frac52 and ((1L shl 29) - 1L)) == 0L && (frac52 ushr 29) != 0L) return 4
        return 8
    }
    val raw = value.toRawBits()
    val half = doubleToHalfBits(value)
    if (halfBitsToDouble(half).toRawBits() == raw) return 2
    val single = value.toFloat()
    if (!single.isNaN() && single.toDouble().toRawBits() == raw) return 4
    return 8
}

private fun writeShortestFloat(
    out: ByteArrayOutputStream,
    value: Double,
    canonicalizeNaN: Boolean,
) {
    if (value.isNaN()) {
        if (canonicalizeNaN) {
            out.write(0xf9)
            out.write(0x7e)
            out.write(0x00)
            return
        }
        val raw = value.toRawBits()
        val signBit = (raw ushr 63).toInt() and 1
        val frac52 = raw and 0x000fffffffffffffL
        if ((frac52 and ((1L shl 42) - 1L)) == 0L && (frac52 ushr 42) != 0L) {
            val half = (signBit shl 15) or 0x7c00 or (frac52 ushr 42).toInt()
            out.write(0xf9)
            out.write((half ushr 8) and 0xff)
            out.write(half and 0xff)
            return
        }
        if ((frac52 and ((1L shl 29) - 1L)) == 0L && (frac52 ushr 29) != 0L) {
            val single = (signBit shl 31) or 0x7f800000 or (frac52 ushr 29).toInt()
            out.write(0xfa)
            writeFixedBigEndian(out, single.toUInt().toULong(), 4)
            return
        }
        out.write(0xfb)
        writeFixedBigEndian(out, raw.toULong(), 8)
        return
    }

    val raw = value.toRawBits()
    val half = doubleToHalfBits(value)
    if (halfBitsToDouble(half).toRawBits() == raw) {
        out.write(0xf9)
        out.write((half ushr 8) and 0xff)
        out.write(half and 0xff)
        return
    }
    val single = value.toFloat()
    if (single.toDouble().toRawBits() == raw) {
        out.write(0xfa)
        writeFixedBigEndian(out, single.toRawBits().toUInt().toULong(), 4)
        return
    }
    out.write(0xfb)
    writeFixedBigEndian(out, raw.toULong(), 8)
}

private fun floatBitsPreservingNaN(value: Double): Int {
    if (!value.isNaN()) return value.toFloat().toRawBits()
    val raw = value.toRawBits()
    val signBit = (raw ushr 63).toInt() and 1
    val frac23 = ((raw and 0x000fffffffffffffL) ushr 29).toInt().coerceAtLeast(1)
    return (signBit shl 31) or 0x7f800000 or frac23
}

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
