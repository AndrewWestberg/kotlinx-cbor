package kotlinx.cbor

import kotlinx.cbor.model.*
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.math.BigInteger

/**
 * Incremental CBOR generator that encodes streaming token events and [CborDataItem] trees
 * into bounded byte chunks flushed to a [CborBytePipe], honoring [CborEncoderConfig].
 */
class CborGenerator internal constructor(
    val config: CborEncoderConfig,
    chunkSize: Int,
    private val closePipeOnClose: Boolean,
    private val pipeOrNull: CborBytePipe?,
    private val sink: suspend (ByteArray, Int, Int) -> Unit,
) : AutoCloseable {
    @JvmOverloads
    constructor(
        pipe: CborBytePipe,
        config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
        chunkSize: Int = CborBytePipe.DEFAULT_CHUNK_SIZE,
        closePipeOnClose: Boolean = false,
    ) : this(
        config = config,
        chunkSize = chunkSize,
        closePipeOnClose = closePipeOnClose,
        pipeOrNull = pipe,
        sink = { bytes, offset, length -> pipe.write(bytes, offset, length) },
    )

    init {
        require(chunkSize >= MIN_CHUNK_SIZE) { "chunkSize must be at least $MIN_CHUNK_SIZE bytes, got $chunkSize" }
    }

    private val buffer = ByteArray(chunkSize)
    private var pos = 0
    private var closed = false
    private val frames = ArrayList<GenFrame>()
    private var pendingTagCount = 0
    private var remainingRawPayloadBytes = 0L

    var bytesWritten: Long = 0L
        private set

    val bufferedBytes: Int
        get() = pos

    val nestingDepth: Int
        get() = frames.size

    suspend fun writeUnsignedInteger(value: ULong) {
        prepareValueWrite(major = 0, indefinite = false)
        writeHeader(0, value)
        completeValueWrite()
    }

    /** Writes an unsigned 64-bit integer from raw unsigned `long` bits (convenient for Java callers). */
    suspend fun writeUnsignedLong(unsignedBits: Long) = writeUnsignedInteger(unsignedBits.toULong())

    /** Writes a Major Type 1 negative integer with wire argument [unsignedArg] representing `-1 - unsignedArg`. */
    suspend fun writeNegativeInteger(unsignedArg: ULong) {
        prepareValueWrite(major = 1, indefinite = false)
        writeHeader(1, unsignedArg)
        completeValueWrite()
    }

    suspend fun writeLong(value: Long) {
        if (value >= 0L) {
            writeUnsignedInteger(value.toULong())
        } else {
            writeNegativeInteger(value.inv().toULong())
        }
    }

    suspend fun writeInt(value: Int) = writeLong(value.toLong())

    suspend fun writeBigInteger(value: BigInteger) {
        if (value >= CborInteger.MIN_VALUE && value <= CborInteger.MAX_VALUE) {
            if (value.signum() >= 0) {
                writeUnsignedInteger(value.toLong().toULong())
            } else {
                writeNegativeInteger(value.not().toLong().toULong())
            }
            return
        }
        val negative = value.signum() < 0
        val magnitudeItem = if (negative) value.not() else value
        val rawMag = magnitudeItem.toByteArray()
        var firstNonZero = 0
        while (firstNonZero < rawMag.size && rawMag[firstNonZero] == 0.toByte()) {
            firstNonZero++
        }
        val magLen = rawMag.size - firstNonZero
        writeTag(if (negative) 3uL else 2uL)
        writeByteString(rawMag, firstNonZero, magLen)
    }

    @JvmOverloads
    suspend fun writeByteString(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ) {
        require(offset >= 0 && length >= 0 && offset <= bytes.size - length) {
            "Slice (offset=$offset, length=$length) out of bounds for array of size ${bytes.size}"
        }
        prepareValueWrite(major = 2, indefinite = false)
        writeHeader(2, length.toULong())
        writeRawBytes(bytes, offset, length)
        completeValueWrite()
    }

    /**
     * Begins a definite-length byte string of [length] bytes whose payload is streamed via [writeRawPayload].
     */
    suspend fun writeByteStringHeader(length: Long) {
        require(length >= 0L) { "Byte string length must be non-negative, got $length" }
        prepareValueWrite(major = 2, indefinite = false)
        writeHeader(2, length.toULong())
        if (length == 0L) {
            completeValueWrite()
        } else {
            remainingRawPayloadBytes = length
        }
    }

    /**
     * Streams payload bytes for an active [writeByteStringHeader] declaration.
     */
    @JvmOverloads
    suspend fun writeRawPayload(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ) {
        require(offset >= 0 && length >= 0 && offset <= bytes.size - length) {
            "Slice (offset=$offset, length=$length) out of bounds for array of size ${bytes.size}"
        }
        check(remainingRawPayloadBytes >= length.toLong()) {
            "Raw payload write ($length bytes) exceeds remaining declared payload ($remainingRawPayloadBytes bytes)"
        }
        if (length == 0) return
        writeRawBytes(bytes, offset, length)
        remainingRawPayloadBytes -= length
        if (remainingRawPayloadBytes == 0L) {
            completeValueWrite()
        }
    }

    suspend fun writeStartIndefiniteByteString() {
        ensureIndefiniteAllowed("byte string")
        prepareValueWrite(major = 2, indefinite = true)
        writeByte(0x5f)
        frames.add(GenFrame(major = 2, indefinite = true, remaining = -1L))
    }

    suspend fun writeEndIndefiniteByteString() {
        ensureNoPendingPayloadOrTag("end of indefinite byte string")
        val top = frames.lastOrNull()
        if (top == null || top.major != 2 || !top.indefinite) {
            throw CborException("Unmatched writeEndIndefiniteByteString")
        }
        frames.removeAt(frames.lastIndex)
        writeByte(0xff)
        completeValueWrite()
    }

    suspend fun writeTextString(text: String) {
        prepareValueWrite(major = 3, indefinite = false)
        val utf8Len = utf8ByteLength(text)
        writeHeader(3, utf8Len.toULong())
        writeUtf8Chunked(text)
        completeValueWrite()
    }

    suspend fun writeStartIndefiniteTextString() {
        ensureIndefiniteAllowed("text string")
        prepareValueWrite(major = 3, indefinite = true)
        writeByte(0x7f)
        frames.add(GenFrame(major = 3, indefinite = true, remaining = -1L))
    }

    suspend fun writeEndIndefiniteTextString() {
        ensureNoPendingPayloadOrTag("end of indefinite text string")
        val top = frames.lastOrNull()
        if (top == null || top.major != 3 || !top.indefinite) {
            throw CborException("Unmatched writeEndIndefiniteTextString")
        }
        frames.removeAt(frames.lastIndex)
        writeByte(0xff)
        completeValueWrite()
    }

    suspend fun writeStartArray(size: Long) {
        require(size >= 0L) { "Array size must be non-negative, got $size" }
        prepareValueWrite(major = 4, indefinite = false)
        writeHeader(4, size.toULong())
        frames.add(GenFrame(major = 4, indefinite = false, remaining = size))
    }

    suspend fun writeStartIndefiniteArray() {
        ensureIndefiniteAllowed("array")
        prepareValueWrite(major = 4, indefinite = true)
        writeByte(0x9f)
        frames.add(GenFrame(major = 4, indefinite = true, remaining = -1L))
    }

    suspend fun writeEndArray() {
        ensureNoPendingPayloadOrTag("end of array")
        val top = frames.lastOrNull()
        if (top == null || top.major != 4) {
            throw CborException("Unmatched writeEndArray")
        }
        if (!top.indefinite && top.remaining != 0L) {
            throw CborException("Definite array closed with ${top.remaining} remaining element(s)")
        }
        frames.removeAt(frames.lastIndex)
        if (top.indefinite) {
            writeByte(0xff)
        }
        completeValueWrite()
    }

    suspend fun writeStartMap(size: Long) {
        require(size >= 0L) { "Map size must be non-negative, got $size" }
        prepareValueWrite(major = 5, indefinite = false)
        writeHeader(5, size.toULong())
        frames.add(GenFrame(major = 5, indefinite = false, remaining = size))
    }

    suspend fun writeStartIndefiniteMap() {
        ensureIndefiniteAllowed("map")
        if (config.canonicalMode != CanonicalMode.NONE) {
            throw CborException("Indefinite-length maps are disallowed in ${config.canonicalMode} mode")
        }
        prepareValueWrite(major = 5, indefinite = true)
        writeByte(0xbf)
        frames.add(GenFrame(major = 5, indefinite = true, remaining = -1L))
    }

    suspend fun writeEndMap() {
        ensureNoPendingPayloadOrTag("end of map")
        val top = frames.lastOrNull()
        if (top == null || top.major != 5) {
            throw CborException("Unmatched writeEndMap")
        }
        if (top.inValue) {
            throw CborException("Cannot close map while value for current key is missing")
        }
        if (!top.indefinite && top.remaining != 0L) {
            throw CborException("Definite map closed with ${top.remaining} remaining entry/entries")
        }
        frames.removeAt(frames.lastIndex)
        if (top.indefinite) {
            writeByte(0xff)
        }
        completeValueWrite()
    }

    suspend fun writeTag(tag: ULong) {
        checkNotClosed()
        check(remainingRawPayloadBytes == 0L) {
            "Cannot write tag while $remainingRawPayloadBytes raw payload bytes remain"
        }
        val parent = frames.lastOrNull()
        if (parent != null && parent.major in 2..3) {
            throw CborException("Indefinite string chunks cannot be tagged")
        }
        if (parent != null && !parent.indefinite && parent.remaining == 0L && pendingTagCount == 0) {
            throw CborException("Definite container is already full")
        }
        writeHeader(6, tag)
        pendingTagCount++
    }

    /** Writes a 64-bit unsigned tag from raw unsigned `long` bits (convenient for Java callers). */
    suspend fun writeTagLong(unsignedBits: Long) = writeTag(unsignedBits.toULong())

    suspend fun writeBoolean(value: Boolean) {
        prepareValueWrite(major = 7, indefinite = false)
        writeByte(if (value) 0xf5 else 0xf4)
        completeValueWrite()
    }

    suspend fun writeNull() {
        prepareValueWrite(major = 7, indefinite = false)
        writeByte(0xf6)
        completeValueWrite()
    }

    suspend fun writeUndefined() {
        prepareValueWrite(major = 7, indefinite = false)
        writeByte(0xf7)
        completeValueWrite()
    }

    suspend fun writeSimpleValue(value: UByte) {
        val u = value.toInt()
        require(u !in 24..31) { "Simple values 24 through 31 are reserved" }
        prepareValueWrite(major = 7, indefinite = false)
        if (u <= 23) {
            writeByte(0xe0 or u)
        } else {
            writeByte(0xf8)
            writeByte(u)
        }
        completeValueWrite()
    }

    suspend fun writeSimpleByte(value: Byte) = writeSimpleValue(value.toUByte())

    suspend fun writeFloat16(value: Double) {
        if (config.narrowFloats) {
            writeNarrowedFloat(value)
            return
        }
        prepareValueWrite(major = 7, indefinite = false)
        val half = doubleToHalfBits(value)
        ensureSpace(3)
        buffer[pos++] = 0xf9.toByte()
        buffer[pos++] = ((half ushr 8) and 0xff).toByte()
        buffer[pos++] = (half and 0xff).toByte()
        bytesWritten += 3L
        completeValueWrite()
    }

    suspend fun writeFloat32(value: Float) {
        if (config.narrowFloats) {
            writeNarrowedFloat(value.toDouble())
            return
        }
        prepareValueWrite(major = 7, indefinite = false)
        val bits = value.toRawBits()
        writeHeaderWithFixedWidth(0xfa, bits.toUInt().toULong(), 4)
        completeValueWrite()
    }

    suspend fun writeFloat64(value: Double) {
        if (config.narrowFloats) {
            writeNarrowedFloat(value)
            return
        }
        prepareValueWrite(major = 7, indefinite = false)
        writeHeaderWithFixedWidth(0xfb, value.toRawBits().toULong(), 8)
        completeValueWrite()
    }

    suspend fun writeFloat(value: Double) {
        if (config.narrowFloats) {
            writeNarrowedFloat(value)
        } else {
            writeFloat64(value)
        }
    }

    /**
     * Copies [parser]'s current token (streaming large string payloads in bounded chunks).
     */
    suspend fun copyCurrentEvent(parser: CborParser) {
        val tok = parser.currentToken ?: throw CborException("Parser has no current token to copy")
        when (tok) {
            CborTokenType.UNSIGNED_INTEGER -> writeUnsignedInteger(parser.ulongValue)
            CborTokenType.NEGATIVE_INTEGER -> writeNegativeInteger(parser.ulongValue)
            CborTokenType.BYTE_STRING -> {
                val len = parser.remainingPayloadBytes
                writeByteStringHeader(len)
                val scratch = ByteArray(minOf(len, buffer.size.toLong()).toInt().coerceAtLeast(1))
                while (parser.remainingPayloadBytes > 0L) {
                    val n = parser.readPayloadBytes(scratch)
                    if (n <= 0) break
                    writeRawPayload(scratch, 0, n)
                }
            }
            CborTokenType.START_INDEFINITE_BYTE_STRING -> {
                if (config.definiteLengthsOnly) {
                    val bytes = parser.readBytes()
                    writeByteString(bytes)
                } else {
                    writeStartIndefiniteByteString()
                }
            }
            CborTokenType.END_INDEFINITE_BYTE_STRING -> writeEndIndefiniteByteString()
            CborTokenType.TEXT_STRING -> {
                if (parser.remainingPayloadBytes <= buffer.size) {
                    writeTextString(parser.readText())
                } else {
                    val len = parser.remainingPayloadBytes
                    prepareValueWrite(major = 3, indefinite = false)
                    writeHeader(3, len.toULong())
                    val scratch = ByteArray(buffer.size)
                    while (parser.remainingPayloadBytes > 0L) {
                        val n = parser.readPayloadBytes(scratch)
                        if (n <= 0) break
                        writeRawBytes(scratch, 0, n)
                    }
                    completeValueWrite()
                }
            }
            CborTokenType.START_INDEFINITE_TEXT_STRING -> {
                if (config.definiteLengthsOnly) {
                    writeTextString(parser.readText())
                } else {
                    writeStartIndefiniteTextString()
                }
            }
            CborTokenType.END_INDEFINITE_TEXT_STRING -> writeEndIndefiniteTextString()
            CborTokenType.START_ARRAY -> {
                if (parser.isCurrentIndefinite) {
                    if (config.definiteLengthsOnly) {
                        writeDataItem(parser.readCurrentDataItem())
                    } else {
                        writeStartIndefiniteArray()
                    }
                } else {
                    writeStartArray(parser.currentLength)
                }
            }
            CborTokenType.END_ARRAY -> writeEndArray()
            CborTokenType.START_MAP -> {
                if (config.canonicalMode != CanonicalMode.NONE || (parser.isCurrentIndefinite && config.definiteLengthsOnly)) {
                    writeDataItem(parser.readCurrentDataItem())
                } else if (parser.isCurrentIndefinite) {
                    writeStartIndefiniteMap()
                } else {
                    writeStartMap(parser.currentLength)
                }
            }
            CborTokenType.END_MAP -> writeEndMap()
            CborTokenType.TAG -> writeTag(parser.tagValue)
            CborTokenType.SIMPLE_VALUE -> writeSimpleValue(parser.simpleValue)
            CborTokenType.FLOAT -> {
                if (config.narrowFloats) {
                    writeNarrowedFloat(parser.floatValue)
                } else {
                    when (parser.floatWidthBytes) {
                        2 -> writeFloat16(parser.floatValue)
                        4 -> {
                            prepareValueWrite(major = 7, indefinite = false)
                            val bits = floatBitsPreservingNaNGenerator(parser.floatValue)
                            writeHeaderWithFixedWidth(0xfa, bits.toUInt().toULong(), 4)
                            completeValueWrite()
                        }
                        else -> writeFloat64(parser.floatValue)
                    }
                }
            }
        }
    }

    /**
     * Copies [parser]'s current token and, if positioned on a tag or structure start, all nested
     * tokens through the matching structure end in bounded chunks.
     */
    suspend fun copyCurrentStructure(parser: CborParser) {
        var tok = parser.currentToken ?: throw CborException("Parser has no current token to copy")
        while (tok == CborTokenType.TAG) {
            if (config.normalizeBignums && (parser.tagValue == 2uL || parser.tagValue == 3uL)) {
                writeDataItem(parser.readCurrentDataItem())
                return
            }
            writeTag(parser.tagValue)
            tok = parser.nextToken() ?: throw CborException("Truncated CBOR input after tag")
        }
        if (!tok.isStructureStart) {
            copyCurrentEvent(parser)
            return
        }
        if (config.canonicalMode != CanonicalMode.NONE ||
            (parser.isCurrentIndefinite && config.definiteLengthsOnly)
        ) {
            writeDataItem(parser.readCurrentDataItem())
            return
        }
        val baseDepth = parser.nestingDepth - 1
        copyCurrentEvent(parser)
        while (parser.nestingDepth > baseDepth) {
            parser.nextToken() ?: throw CborException("Truncated CBOR structure during copyCurrentStructure")
            copyCurrentEvent(parser)
        }
    }

    /**
     * Encodes [item] iteratively in bounded chunks according to [config] and flushes to the sink
     * whenever the chunk buffer fills, without allocating an unbounded pre-sized output buffer.
     */
    suspend fun writeDataItem(item: CborDataItem) {
        prepareValueWriteForItem(item)
        writeDataItemTree(item)
        completeValueWrite()
    }

    /** Flushes any buffered bytes in this generator to the underlying pipe/sink. */
    suspend fun flush() {
        checkNotClosed()
        flushBuffer()
    }

    /** Flushes remaining buffered bytes and marks this generator closed. */
    suspend fun closeSuspend() {
        if (closed) return
        ensureNoPendingPayloadOrTag("close")
        if (frames.isNotEmpty()) {
            throw CborException("Cannot close CborGenerator with ${frames.size} unclosed container(s)")
        }
        flushBuffer()
        closed = true
        if (closePipeOnClose) {
            pipeOrNull?.close()
        }
    }

    override fun close() = runBlocking { closeSuspend() }

    // Blocking Java wrappers
    fun writeUnsignedLongBlocking(unsignedBits: Long) = runBlocking { writeUnsignedLong(unsignedBits) }

    fun writeNegativeIntegerBlocking(unsignedBits: Long) = runBlocking { writeNegativeInteger(unsignedBits.toULong()) }

    fun writeLongBlocking(value: Long) = runBlocking { writeLong(value) }

    fun writeIntBlocking(value: Int) = runBlocking { writeInt(value) }

    fun writeBigIntegerBlocking(value: BigInteger) = runBlocking { writeBigInteger(value) }

    @JvmOverloads
    fun writeByteStringBlocking(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ) = runBlocking { writeByteString(bytes, offset, length) }

    fun writeByteStringHeaderBlocking(length: Long) = runBlocking { writeByteStringHeader(length) }

    @JvmOverloads
    fun writeRawPayloadBlocking(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ) = runBlocking { writeRawPayload(bytes, offset, length) }

    fun writeStartIndefiniteByteStringBlocking() = runBlocking { writeStartIndefiniteByteString() }

    fun writeEndIndefiniteByteStringBlocking() = runBlocking { writeEndIndefiniteByteString() }

    fun writeTextStringBlocking(text: String) = runBlocking { writeTextString(text) }

    fun writeStartIndefiniteTextStringBlocking() = runBlocking { writeStartIndefiniteTextString() }

    fun writeEndIndefiniteTextStringBlocking() = runBlocking { writeEndIndefiniteTextString() }

    fun writeStartArrayBlocking(size: Long) = runBlocking { writeStartArray(size) }

    fun writeStartIndefiniteArrayBlocking() = runBlocking { writeStartIndefiniteArray() }

    fun writeEndArrayBlocking() = runBlocking { writeEndArray() }

    fun writeStartMapBlocking(size: Long) = runBlocking { writeStartMap(size) }

    fun writeStartIndefiniteMapBlocking() = runBlocking { writeStartIndefiniteMap() }

    fun writeEndMapBlocking() = runBlocking { writeEndMap() }

    fun writeTagBlocking(unsignedBits: Long) = runBlocking { writeTagLong(unsignedBits) }

    fun writeBooleanBlocking(value: Boolean) = runBlocking { writeBoolean(value) }

    fun writeNullBlocking() = runBlocking { writeNull() }

    fun writeUndefinedBlocking() = runBlocking { writeUndefined() }

    fun writeSimpleByteBlocking(value: Byte) = runBlocking { writeSimpleByte(value) }

    fun writeFloat16Blocking(value: Double) = runBlocking { writeFloat16(value) }

    fun writeFloat32Blocking(value: Float) = runBlocking { writeFloat32(value) }

    fun writeFloat64Blocking(value: Double) = runBlocking { writeFloat64(value) }

    fun writeFloatBlocking(value: Double) = runBlocking { writeFloat(value) }

    fun copyCurrentEventBlocking(parser: CborParser) = runBlocking { copyCurrentEvent(parser) }

    fun copyCurrentStructureBlocking(parser: CborParser) = runBlocking { copyCurrentStructure(parser) }

    fun writeDataItemBlocking(item: CborDataItem) = runBlocking { writeDataItem(item) }

    fun flushBlocking() = runBlocking { flush() }

    private sealed interface WriteTask {
        data class Item(val item: CborDataItem) : WriteTask

        data object BreakByte : WriteTask

        class ArrayElements(val list: List<CborDataItem>, var index: Int = 0) : WriteTask

        class MapEntries(val entries: Iterator<Map.Entry<CborDataItem, CborDataItem>>) : WriteTask

        class CanonicalMapEntries(val sorted: List<Pair<ByteArray, CborDataItem>>, var index: Int = 0) : WriteTask

        class RawBytes(val bytes: ByteArray) : WriteTask
    }

    private suspend fun writeDataItemTree(root: CborDataItem) {
        val stack = ArrayDeque<WriteTask>()
        stack.addLast(WriteTask.Item(root))

        while (stack.isNotEmpty()) {
            when (val task = stack.removeLast()) {
                is WriteTask.BreakByte -> writeByte(0xff)
                is WriteTask.RawBytes -> writeRawBytes(task.bytes, 0, task.bytes.size)
                is WriteTask.ArrayElements -> {
                    if (task.index < task.list.size) {
                        val child = task.list[task.index++]
                        if (task.index < task.list.size) {
                            stack.addLast(task)
                        }
                        stack.addLast(WriteTask.Item(child))
                    }
                }
                is WriteTask.MapEntries -> {
                    if (task.entries.hasNext()) {
                        val entry = task.entries.next()
                        if (task.entries.hasNext()) {
                            stack.addLast(task)
                        }
                        stack.addLast(WriteTask.Item(entry.value))
                        stack.addLast(WriteTask.Item(entry.key))
                    }
                }
                is WriteTask.CanonicalMapEntries -> {
                    if (task.index < task.sorted.size) {
                        val (keyBytes, valueItem) = task.sorted[task.index++]
                        if (task.index < task.sorted.size) {
                            stack.addLast(task)
                        }
                        stack.addLast(WriteTask.Item(valueItem))
                        writeRawBytes(keyBytes, 0, keyBytes.size)
                    }
                }
                is WriteTask.Item -> {
                    val item = task.item
                    if (config.retainParsedSlices && hasCompleteRawChain(item)) {
                        writeTagChainSegmentsOrHeaders(item.tag, retainSlices = true)
                        writeSegmentChunked(item.cbor!!)
                        continue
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
                            writeTagChainSegmentsOrHeaders(innerTag.tag, retainSlices = config.retainParsedSlices)
                            if (minLen <= 8) {
                                var u = 0uL
                                for (i in firstNonZero until rawMag.size) {
                                    u = (u shl 8) or (rawMag[i].toInt() and 0xff).toULong()
                                }
                                writeHeader(if (negative) 1 else 0, u)
                            } else {
                                writeHeader(6, innerTag.ulongValue)
                                writeHeader(2, minLen.toULong())
                                writeRawBytes(rawMag, firstNonZero, minLen)
                            }
                            continue
                        }
                    }

                    if (item !is CborInteger &&
                        item !is CborByteString &&
                        item !is CborTextString &&
                        item !is CborArray &&
                        item !is CborMap &&
                        item !is CborSimpleValue &&
                        item !is CborFloat &&
                        item !is CborTag &&
                        !(item is CborOther && item.type == CborOtherType.BREAK)
                    ) {
                        val encoded = item.encodeCbor()
                        writeSegmentChunked(encoded.asSlice())
                        continue
                    }

                    if (item !is CborTag) {
                        writeTagChainSegmentsOrHeaders(item.tag, retainSlices = config.retainParsedSlices)
                    }

                    if (config.retainParsedSlices && item !is CborTag && item.cbor != null) {
                        writeSegmentChunked(item.cbor)
                        continue
                    }

                    when (item) {
                        is CborInteger -> writeHeader(item.majorType.value, item.ulongValue)
                        is CborByteString -> {
                            if (item.chunked && !config.definiteLengthsOnly) {
                                writeByte(0x5f)
                                val streamingFlow = item.streamingFlowOrNull()
                                val chunks = item.chunks
                                when {
                                    streamingFlow != null -> {
                                        streamingFlow.collect { chunk ->
                                            require(!chunk.chunked && chunk.tag == null) {
                                                "Byte string chunks must be untagged and definite"
                                            }
                                            val seg = chunk.longByteBuffer.contentSlice()
                                            writeHeader(2, seg.byteSize().toULong())
                                            writeSegmentChunked(seg)
                                        }
                                    }
                                    chunks != null -> {
                                        for (chunk in chunks) {
                                            require(!chunk.chunked && chunk.tag == null) {
                                                "Byte string chunks must be untagged and definite"
                                            }
                                            val seg = chunk.longByteBuffer.contentSlice()
                                            writeHeader(2, seg.byteSize().toULong())
                                            writeSegmentChunked(seg)
                                        }
                                    }
                                }
                                writeByte(0xff)
                            } else {
                                if (item.chunked) {
                                    val segs = item.previewSegments().toList()
                                    var total = 0L
                                    for (seg in segs) total += seg.byteSize()
                                    writeHeader(2, total.toULong())
                                    for (seg in segs) writeSegmentChunked(seg)
                                } else {
                                    val seg = item.longByteBuffer.contentSlice()
                                    writeHeader(2, seg.byteSize().toULong())
                                    writeSegmentChunked(seg)
                                }
                            }
                        }
                        is CborTextString -> {
                            if (item.chunked && !config.definiteLengthsOnly) {
                                writeByte(0x7f)
                                val streamingFlow = item.streamingFlowOrNull()
                                if (streamingFlow != null) {
                                    streamingFlow.collect { chunk ->
                                        require(!chunk.chunked && chunk.tag == null) {
                                            "Text string chunks must be untagged and definite"
                                        }
                                        val seg = chunk.longByteBuffer.contentSlice()
                                        writeHeader(3, seg.byteSize().toULong())
                                        writeSegmentChunked(seg)
                                    }
                                } else {
                                    for (chunk in item.previewChunks()) {
                                        require(!chunk.chunked && chunk.tag == null) {
                                            "Text string chunks must be untagged and definite"
                                        }
                                        val seg = chunk.longByteBuffer.contentSlice()
                                        writeHeader(3, seg.byteSize().toULong())
                                        writeSegmentChunked(seg)
                                    }
                                }
                                writeByte(0xff)
                            } else if (item.chunked) {
                                val text = item.value
                                writeHeader(3, utf8ByteLength(text).toULong())
                                writeUtf8Chunked(text)
                            } else {
                                val seg = item.longByteBuffer.contentSlice()
                                writeHeader(3, seg.byteSize().toULong())
                                writeSegmentChunked(seg)
                            }
                        }
                        is CborArray -> {
                            val streamingFlow = if (!config.definiteLengthsOnly) item.streamingFlowOrNull() else null
                            if (streamingFlow != null) {
                                writeByte(0x9f)
                                streamingFlow.collect { child -> writeDataItemTree(child) }
                                writeByte(0xff)
                            } else {
                                val elements = item.semanticItems()
                                if (item.chunked && !config.definiteLengthsOnly) {
                                    writeByte(0x9f)
                                    stack.addLast(WriteTask.BreakByte)
                                    if (elements.isNotEmpty()) {
                                        stack.addLast(WriteTask.ArrayElements(elements, 0))
                                    }
                                } else {
                                    writeHeader(4, elements.size.toULong())
                                    if (elements.isNotEmpty()) {
                                        stack.addLast(WriteTask.ArrayElements(elements, 0))
                                    }
                                }
                            }
                        }
                        is CborMap -> {
                            val streamingFlow =
                                if (config.canonicalMode == CanonicalMode.NONE && !config.definiteLengthsOnly) {
                                    item.streamingFlowOrNull()
                                } else {
                                    null
                                }
                            if (streamingFlow != null) {
                                writeByte(0xbf)
                                streamingFlow.collect { (k, v) ->
                                    writeDataItemTree(k)
                                    writeDataItemTree(v)
                                }
                                writeByte(0xff)
                            } else {
                                val entries = item.semanticItems()
                                if (config.canonicalMode == CanonicalMode.NONE) {
                                    if (item.chunked && !config.definiteLengthsOnly) {
                                        writeByte(0xbf)
                                        stack.addLast(WriteTask.BreakByte)
                                        if (entries.isNotEmpty()) {
                                            stack.addLast(WriteTask.MapEntries(entries.entries.iterator()))
                                        }
                                    } else {
                                        writeHeader(5, entries.size.toULong())
                                        if (entries.isNotEmpty()) {
                                            stack.addLast(WriteTask.MapEntries(entries.entries.iterator()))
                                        }
                                    }
                                } else {
                                    val encodedEntries = ArrayList<Pair<ByteArray, CborDataItem>>(entries.size)
                                    for ((k, v) in entries) {
                                        val keyOut = ByteArrayOutputStream(32)
                                        writeConfiguredItem(keyOut, k, config)
                                        encodedEntries.add(keyOut.toByteArray() to v)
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
                                    writeHeader(5, encodedEntries.size.toULong())
                                    if (encodedEntries.isNotEmpty()) {
                                        stack.addLast(WriteTask.CanonicalMapEntries(encodedEntries, 0))
                                    }
                                }
                            }
                        }
                        is CborSimpleValue -> {
                            val u = item.unsignedValue.toInt()
                            if (u <= 23) {
                                writeByte(0xe0 or u)
                            } else {
                                ensureSpace(2)
                                buffer[pos++] = 0xf8.toByte()
                                buffer[pos++] = u.toByte()
                                bytesWritten += 2L
                            }
                        }
                        is CborFloat -> {
                            if (config.narrowFloats) {
                                writeNarrowedFloatBody(item.value)
                            } else {
                                when (item.type) {
                                    CborOtherType.IEEE_754_HALF_PRECISION_FLOAT -> {
                                        val half = doubleToHalfBits(item.value)
                                        ensureSpace(3)
                                        buffer[pos++] = 0xf9.toByte()
                                        buffer[pos++] = ((half ushr 8) and 0xff).toByte()
                                        buffer[pos++] = (half and 0xff).toByte()
                                        bytesWritten += 3L
                                    }
                                    CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT -> {
                                        val bits = floatBitsPreservingNaNGenerator(item.value)
                                        writeHeaderWithFixedWidth(0xfa, bits.toUInt().toULong(), 4)
                                    }
                                    else -> {
                                        writeHeaderWithFixedWidth(0xfb, item.value.toRawBits().toULong(), 8)
                                    }
                                }
                            }
                        }
                        is CborTag -> writeTagChainSegmentsOrHeaders(item, retainSlices = config.retainParsedSlices)
                        is CborOther -> {
                            if (item.type == CborOtherType.BREAK) {
                                writeByte(0xff)
                            } else {
                                val encoded = item.encodeCbor()
                                writeSegmentChunked(encoded.asSlice())
                            }
                        }
                    }
                }
            }
        }
    }

    private fun hasCompleteRawChain(item: CborDataItem): Boolean {
        if (item.cbor == null) return false
        var cur = item.tag
        while (cur != null) {
            if (cur.cbor == null) return false
            cur = cur.tag
        }
        return true
    }

    private suspend fun writeTagChainSegmentsOrHeaders(
        tag: CborTag?,
        retainSlices: Boolean,
    ) {
        if (tag == null) return
        val chain = ArrayList<CborTag>(2)
        var cur = tag
        while (cur != null) {
            chain.add(cur)
            cur = cur.tag
        }
        for (i in chain.lastIndex downTo 0) {
            val t = chain[i]
            if (retainSlices && t.cbor != null) {
                writeSegmentChunked(t.cbor)
            } else {
                writeHeader(6, t.ulongValue)
            }
        }
    }

    private suspend fun writeNarrowedFloat(value: Double) {
        prepareValueWrite(major = 7, indefinite = false)
        writeNarrowedFloatBody(value)
        completeValueWrite()
    }

    private suspend fun writeNarrowedFloatBody(value: Double) {
        if (value.isNaN()) {
            if (config.canonicalizeNaN) {
                ensureSpace(3)
                buffer[pos++] = 0xf9.toByte()
                buffer[pos++] = 0x7e.toByte()
                buffer[pos++] = 0x00.toByte()
                bytesWritten += 3L
                return
            }
            val raw = value.toRawBits()
            val signBit = (raw ushr 63).toInt() and 1
            val frac52 = raw and 0x000fffffffffffffL
            if ((frac52 and ((1L shl 42) - 1L)) == 0L && (frac52 ushr 42) != 0L) {
                val half = (signBit shl 15) or 0x7c00 or (frac52 ushr 42).toInt()
                ensureSpace(3)
                buffer[pos++] = 0xf9.toByte()
                buffer[pos++] = ((half ushr 8) and 0xff).toByte()
                buffer[pos++] = (half and 0xff).toByte()
                bytesWritten += 3L
                return
            }
            if ((frac52 and ((1L shl 29) - 1L)) == 0L && (frac52 ushr 29) != 0L) {
                val single = (signBit shl 31) or 0x7f800000 or (frac52 ushr 29).toInt()
                writeHeaderWithFixedWidth(0xfa, single.toUInt().toULong(), 4)
                return
            }
            writeHeaderWithFixedWidth(0xfb, raw.toULong(), 8)
            return
        }

        val raw = value.toRawBits()
        val half = doubleToHalfBits(value)
        if (halfBitsToDouble(half).toRawBits() == raw) {
            ensureSpace(3)
            buffer[pos++] = 0xf9.toByte()
            buffer[pos++] = ((half ushr 8) and 0xff).toByte()
            buffer[pos++] = (half and 0xff).toByte()
            bytesWritten += 3L
            return
        }
        val single = value.toFloat()
        if (single.toDouble().toRawBits() == raw) {
            writeHeaderWithFixedWidth(0xfa, single.toRawBits().toUInt().toULong(), 4)
            return
        }
        writeHeaderWithFixedWidth(0xfb, raw.toULong(), 8)
    }

    private fun prepareValueWrite(
        major: Int,
        indefinite: Boolean,
    ) {
        checkNotClosed()
        check(remainingRawPayloadBytes == 0L) {
            "Cannot write new CBOR item while $remainingRawPayloadBytes raw payload bytes remain"
        }
        val parent = frames.lastOrNull()
        if (parent != null) {
            if (parent.major in 2..3 && (major != parent.major || indefinite || pendingTagCount > 0)) {
                throw CborException(
                    "Indefinite ${if (parent.major == 2) "byte" else "text"} string chunks must be untagged definite strings of the same type",
                )
            }
            if (!parent.indefinite && parent.remaining == 0L && !(parent.major == 5 && parent.inValue)) {
                throw CborException("Definite container has already received all declared items")
            }
        }
        pendingTagCount = 0
    }

    private fun prepareValueWriteForItem(item: CborDataItem) {
        val major = item.majorType.value
        val indef =
            when (item) {
                is CborByteString -> item.chunked && !config.definiteLengthsOnly && !config.retainParsedSlices
                is CborTextString -> item.chunked && !config.definiteLengthsOnly && !config.retainParsedSlices
                is CborArray -> item.chunked && !config.definiteLengthsOnly && !config.retainParsedSlices
                is CborMap -> item.chunked && !config.definiteLengthsOnly && config.canonicalMode == CanonicalMode.NONE && !config.retainParsedSlices
                else -> false
            }
        prepareValueWrite(major, indef)
    }

    private fun completeValueWrite() {
        val parent = frames.lastOrNull() ?: return
        when (parent.major) {
            4 -> if (!parent.indefinite) parent.remaining--
            5 -> {
                if (!parent.inValue) {
                    parent.inValue = true
                } else {
                    parent.inValue = false
                    if (!parent.indefinite) parent.remaining--
                }
            }
        }
    }

    private fun ensureIndefiniteAllowed(kind: String) {
        if (config.definiteLengthsOnly) {
            throw CborException("Indefinite-length encoding is disabled for $kind by CborEncoderConfig.definiteLengthsOnly")
        }
    }

    private fun ensureNoPendingPayloadOrTag(context: String) {
        checkNotClosed()
        if (remainingRawPayloadBytes != 0L) {
            throw CborException("Cannot write $context with $remainingRawPayloadBytes unwritten raw payload bytes")
        }
        if (pendingTagCount > 0) {
            throw CborException("Cannot write $context immediately after an unattached CBOR tag")
        }
    }

    private fun checkNotClosed() {
        check(!closed) { "Generator is closed" }
    }

    private suspend fun writeByte(b: Int) {
        if (pos == buffer.size) {
            flushBuffer()
        }
        buffer[pos++] = b.toByte()
        bytesWritten++
    }

    private suspend fun writeHeader(
        major: Int,
        arg: ULong,
    ) {
        val majorBits = major shl 5
        when {
            arg <= 23uL -> writeByte(majorBits or arg.toInt())
            arg <= 0xffuL -> {
                ensureSpace(2)
                buffer[pos++] = (majorBits or 24).toByte()
                buffer[pos++] = arg.toByte()
                bytesWritten += 2L
            }
            arg <= 0xffffuL -> writeHeaderWithFixedWidth(majorBits or 25, arg, 2)
            arg <= 0xffffffffuL -> writeHeaderWithFixedWidth(majorBits or 26, arg, 4)
            else -> writeHeaderWithFixedWidth(majorBits or 27, arg, 8)
        }
    }

    private suspend fun writeHeaderWithFixedWidth(
        initialByte: Int,
        value: ULong,
        width: Int,
    ) {
        ensureSpace(1 + width)
        buffer[pos++] = initialByte.toByte()
        for (shift in (width - 1) * 8 downTo 0 step 8) {
            buffer[pos++] = ((value shr shift) and 0xffuL).toByte()
        }
        bytesWritten += (1 + width).toLong()
    }

    private suspend fun writeRawBytes(
        src: ByteArray,
        offset: Int,
        length: Int,
    ) {
        var curOffset = offset
        var rem = length
        while (rem > 0) {
            if (pos == buffer.size) {
                flushBuffer()
            }
            val copyLen = minOf(rem, buffer.size - pos)
            src.copyInto(buffer, pos, curOffset, curOffset + copyLen)
            pos += copyLen
            curOffset += copyLen
            rem -= copyLen
            bytesWritten += copyLen
        }
    }

    private suspend fun writeSegmentChunked(seg: MemorySegment) {
        val total = seg.byteSize()
        var segPos = 0L
        while (segPos < total) {
            if (pos == buffer.size) {
                flushBuffer()
            }
            val copyLen = minOf(total - segPos, (buffer.size - pos).toLong()).toInt()
            MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, segPos, buffer, pos, copyLen)
            pos += copyLen
            segPos += copyLen
            bytesWritten += copyLen
        }
    }

    private suspend fun writeUtf8Chunked(text: String) {
        var i = 0
        val n = text.length
        while (i < n) {
            // Ensure at least 4 bytes for worst-case UTF-8 supplementary code point
            if (buffer.size - pos < 4) {
                flushBuffer()
            }
            val c = text[i++]
            val code = c.code
            when {
                code < 0x80 -> {
                    buffer[pos++] = code.toByte()
                    bytesWritten++
                }
                code < 0x800 -> {
                    buffer[pos++] = (0xc0 or (code ushr 6)).toByte()
                    buffer[pos++] = (0x80 or (code and 0x3f)).toByte()
                    bytesWritten += 2L
                }
                c.isHighSurrogate() -> {
                    if (i >= n || !text[i].isLowSurrogate()) {
                        throw CharacterCodingException()
                    }
                    val low = text[i++].code
                    val cp = 0x10000 + ((code - 0xd800) shl 10) + (low - 0xdc00)
                    buffer[pos++] = (0xf0 or (cp ushr 18)).toByte()
                    buffer[pos++] = (0x80 or ((cp ushr 12) and 0x3f)).toByte()
                    buffer[pos++] = (0x80 or ((cp ushr 6) and 0x3f)).toByte()
                    buffer[pos++] = (0x80 or (cp and 0x3f)).toByte()
                    bytesWritten += 4L
                }
                c.isLowSurrogate() -> throw CharacterCodingException()
                else -> {
                    buffer[pos++] = (0xe0 or (code ushr 12)).toByte()
                    buffer[pos++] = (0x80 or ((code ushr 6) and 0x3f)).toByte()
                    buffer[pos++] = (0x80 or (code and 0x3f)).toByte()
                    bytesWritten += 3L
                }
            }
        }
    }

    private suspend fun ensureSpace(required: Int) {
        if (buffer.size - pos < required) {
            flushBuffer()
        }
    }

    private suspend fun flushBuffer() {
        if (pos > 0) {
            val count = pos
            pos = 0
            sink(buffer, 0, count)
        }
    }

    private class GenFrame(
        val major: Int,
        val indefinite: Boolean,
        var remaining: Long,
    ) {
        var inValue: Boolean = false
    }

    companion object {
        const val MIN_CHUNK_SIZE: Int = 16

        private fun utf8ByteLength(text: String): Long {
            var bytes = 0L
            var i = 0
            val n = text.length
            while (i < n) {
                val c = text[i++]
                val code = c.code
                when {
                    code < 0x80 -> bytes += 1L
                    code < 0x800 -> bytes += 2L
                    c.isHighSurrogate() -> {
                        if (i >= n || !text[i].isLowSurrogate()) {
                            throw CharacterCodingException()
                        }
                        i++
                        bytes += 4L
                    }
                    c.isLowSurrogate() -> throw CharacterCodingException()
                    else -> bytes += 3L
                }
            }
            return bytes
        }

        private fun floatBitsPreservingNaNGenerator(value: Double): Int {
            if (!value.isNaN()) return value.toFloat().toRawBits()
            val raw = value.toRawBits()
            val signBit = (raw ushr 63).toInt() and 1
            val frac23 = ((raw and 0x000fffffffffffffL) ushr 29).toInt().coerceAtLeast(1)
            return (signBit shl 31) or 0x7f800000 or frac23
        }
    }
}
