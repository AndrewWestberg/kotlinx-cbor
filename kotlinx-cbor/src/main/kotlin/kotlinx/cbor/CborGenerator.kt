package kotlinx.cbor

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.model.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.OutputStream
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.math.BigInteger

/**
 * Incremental CBOR generator that encodes streaming token events and [CborDataItem] trees
 * into bounded byte chunks flushed to a synchronous target (`ByteArray`, [OutputStream],
 * or [LongByteBuffer]) or an asynchronous [CborBytePipe], honoring [CborEncoderConfig].
 */
public class CborGenerator private constructor(
    public val config: CborEncoderConfig,
    chunkSize: Int,
    private val closePipeOnClose: Boolean,
    private val pipeOrNull: CborBytePipe?,
    private val sink: (suspend (ByteArray, Int, Int) -> Unit)?,
    private val syncSink: ((ByteArray, Int, Int) -> Unit)? = null,
    private val byteArrayTarget: GrowableByteSink? = null,
    private val closeTargetAction: (() -> Unit)? = if (closePipeOnClose && pipeOrNull != null) ({ pipeOrNull.close() }) else null,
    private val pipeProvider: (() -> CborBytePipe?)? = null,
    deferBufferAllocation: Boolean = false,
) : Closeable {
    private val defaultChunkSize: Int = chunkSize

    /**
     * Creates a streaming generator backed by an asynchronous [CborBytePipe].
     */
    @JvmOverloads
    public constructor(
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
        syncSink = null,
        byteArrayTarget = null,
        closeTargetAction = if (closePipeOnClose) ({ pipe.close() }) else null,
    )

    /**
     * Creates a single-threaded synchronous generator backed by an in-memory growable byte buffer.
     * Retrieve the encoded bytes via [toByteArray].
     */
    @JvmOverloads
    public constructor(
        config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
        initialCapacity: Int = DEFAULT_INITIAL_CAPACITY,
        chunkSize: Int = CborBytePipe.DEFAULT_CHUNK_SIZE,
    ) : this(
        target = GrowableByteSink(initialCapacity),
        config = config,
        chunkSize = chunkSize,
    )

    private constructor(
        target: GrowableByteSink,
        config: CborEncoderConfig,
        chunkSize: Int,
    ) : this(
        config = config,
        chunkSize = chunkSize,
        closePipeOnClose = false,
        pipeOrNull = null,
        sink = null,
        syncSink = { bytes, offset, length -> target.write(bytes, offset, length) },
        byteArrayTarget = target,
        closeTargetAction = null,
    )

    /**
     * Creates a synchronous generator that flushes bounded chunks directly to [output] without `runBlocking`.
     */
    @JvmOverloads
    public constructor(
        output: OutputStream,
        config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
        chunkSize: Int = CborBytePipe.DEFAULT_CHUNK_SIZE,
        closeOutputOnClose: Boolean = false,
    ) : this(
        config = config,
        chunkSize = chunkSize,
        closePipeOnClose = closeOutputOnClose,
        pipeOrNull = null,
        sink = null,
        syncSink = { bytes, offset, length -> output.write(bytes, offset, length) },
        byteArrayTarget = null,
        closeTargetAction = if (closeOutputOnClose) ({ output.close() }) else null,
    )

    /**
     * Creates a synchronous generator that flushes bounded chunks directly into [buffer] without `runBlocking`.
     */
    @JvmOverloads
    public constructor(
        buffer: LongByteBuffer,
        config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
        chunkSize: Int = CborBytePipe.DEFAULT_CHUNK_SIZE,
    ) : this(
        config = config,
        chunkSize = chunkSize,
        closePipeOnClose = false,
        pipeOrNull = null,
        sink = null,
        syncSink = { bytes, offset, length -> buffer.put(bytes, offset, length) },
        byteArrayTarget = null,
        closeTargetAction = null,
    )

    init {
        require(chunkSize >= MIN_CHUNK_SIZE) { "chunkSize must be at least $MIN_CHUNK_SIZE bytes, got $chunkSize" }
    }

    private var defaultBuffer: ByteArray? = if (deferBufferAllocation) null else ByteArray(chunkSize)
    private var defaultBufferSegment: Any? = defaultBuffer?.let { MemorySegment.ofArray(it) }
    private var buffer: ByteArray = defaultBuffer ?: EMPTY_BYTES
    private var rawBufferSegment: Any = defaultBufferSegment ?: EMPTY_SEGMENT
    private var bufferLimit: Int = if (deferBufferAllocation) 0 else chunkSize
    private var pos = 0
    private var closed = false

    private val rootContext = CborWriteContext.create(parent = null, nestingDepth = 0)
    private val framePool = ArrayList<CborWriteContext>(8)
    private var depth = 0
    private var activeSpoolBuffer: ByteArrayOutputStream? = null
    private var activeComplexKeyCaptures = 0
    private val frameCaptureOffsets = IntArray(64)
    private var extraCaptureOffsets: IntArray? = null

    private var pendingTagCount = 0
    private var deferredBignumTag = 0 // 0, 2, or 3 when config.normalizeBignums is true
    private var remainingRawPayloadBytes = 0L

    // Streaming O(1) Tag 2 / Tag 3 bignum state for writeByteStringHeader + writeRawPayload
    private var activeBignumPayloadTag = 0
    private var activeBignumPayloadSawNonZero = false
    private var activeBignumPayloadEmittedHeader = false
    private var activeBignumPayloadMinLen = 0L
    private var activeBignumPayloadAccum = 0uL

    public var bytesWritten: Long = 0L
        private set

    public val bufferedBytes: Int
        get() = pos

    public val nestingDepth: Int
        get() = depth

    public val isClosed: Boolean
        get() = closed

    public val writeContext: CborWriteContext
        get() = if (depth == 0) rootContext else framePool[depth - 1]

    public val currentName: String?
        get() = writeContext.currentName

    @JvmSynthetic
    internal fun hasAllocatedDefaultBuffer(): Boolean = defaultBuffer != null

    @JvmSynthetic
    internal fun isDefaultBufferBound(): Boolean {
        val def = defaultBuffer
        return def != null && buffer === def
    }

    @JvmSynthetic
    internal fun bindChannelStagingBuffer(
        callerArray: ByteArray?,
        callerLimit: Int,
    ) {
        if (callerArray != null && callerLimit >= MIN_CHUNK_SIZE) {
            if (buffer !== callerArray) {
                buffer = callerArray
                rawBufferSegment = MemorySegment.ofArray(callerArray)
            }
            bufferLimit = minOf(callerLimit, callerArray.size)
        } else {
            var def = defaultBuffer
            var defSeg = defaultBufferSegment
            if (def == null || defSeg == null) {
                def = ByteArray(defaultChunkSize)
                defSeg = MemorySegment.ofArray(def)
                defaultBuffer = def
                defaultBufferSegment = defSeg
            }
            buffer = def
            rawBufferSegment = defSeg
            bufferLimit = def.size
        }
    }

    @JvmSynthetic
    internal fun detachCallerStagingBuffer() {
        val def = defaultBuffer
        val defSeg = defaultBufferSegment
        if (def != null && defSeg != null) {
            buffer = def
            rawBufferSegment = defSeg
            bufferLimit = def.size
        } else {
            buffer = EMPTY_BYTES
            rawBufferSegment = EMPTY_SEGMENT
            bufferLimit = 0
        }
    }

    @JvmSynthetic
    internal fun resetStateForChannelReuse(keepStagedPos: Int = 0) {
        pos = keepStagedPos
        if (keepStagedPos == 0) {
            bytesWritten = 0L
            byteArrayTarget?.reset()
        }
        closed = false
        val framesToClear = minOf(depth, framePool.size)
        for (i in 0 until framesToClear) {
            framePool[i].reset(
                major = CborWriteContext.ROOT_MAJOR,
                indefinite = false,
                size = -1L,
                useCanonicalSpool = false,
            )
        }
        depth = 0
        rootContext.reset(
            major = CborWriteContext.ROOT_MAJOR,
            indefinite = false,
            size = -1L,
            useCanonicalSpool = false,
        )
        activeSpoolBuffer = null
        activeComplexKeyCaptures = 0
        pendingTagCount = 0
        deferredBignumTag = 0
        remainingRawPayloadBytes = 0L
        activeBignumPayloadTag = 0
        activeBignumPayloadSawNonZero = false
        activeBignumPayloadEmittedHeader = false
        activeBignumPayloadMinLen = 0L
        activeBignumPayloadAccum = 0uL
    }

    /**
     * Returns the encoded CBOR bytes accumulated by an in-memory byte-array generator.
     * Can be called either before or after [close] once all open containers, tags, and payloads are complete.
     */
    @Throws(CborException::class)
    public fun toByteArray(): ByteArray {
        val target =
            byteArrayTarget
                ?: error("toByteArray() is only supported on in-memory byte-array CborGenerator instances")
        if (!closed) {
            validateCleanStateForSnapshot("toByteArray")
            flushBufferSync()
        }
        return target.toByteArray()
    }

    @JvmSynthetic
    @Throws(CborException::class)
    public suspend fun writeUnsignedInteger(value: ULong) {
        writeUnsignedIntegerInline(value) { flushBufferSuspend() }
    }

    /** Writes an unsigned 64-bit integer from raw unsigned `long` bits (convenient for Java callers). */
    @Throws(CborException::class)
    public suspend fun writeUnsignedLong(unsignedBits: Long): Unit = writeUnsignedInteger(unsignedBits.toULong())

    /** Writes a Major Type 1 negative integer with wire argument [unsignedArg] representing `-1 - unsignedArg`. */
    @JvmSynthetic
    @Throws(CborException::class)
    public suspend fun writeNegativeInteger(unsignedArg: ULong) {
        writeNegativeIntegerInline(unsignedArg) { flushBufferSuspend() }
    }

    @Throws(CborException::class)
    public suspend fun writeLong(value: Long) {
        if (value >= 0L) {
            writeUnsignedInteger(value.toULong())
        } else {
            writeNegativeInteger(value.inv().toULong())
        }
    }

    @Throws(CborException::class)
    public suspend fun writeInt(value: Int): Unit = writeLong(value.toLong())

    @Throws(CborException::class)
    public suspend fun writeBigInteger(value: BigInteger) {
        writeBigIntegerInline(value) { flushBufferSuspend() }
    }

    /**
     * Writes a CBOR map field name (`Major Type 3` text string), enforcing map key-value pairing
     * and rejecting duplicate map keys.
     */
    @Throws(CborException::class)
    public suspend fun writeFieldName(name: String) {
        writeFieldNameInline(name) { flushBufferSuspend() }
    }

    /**
     * Writes an integer CBOR map field ID (`Major Type 0` or `Major Type 1`), enforcing map
     * key-value pairing and rejecting duplicate map keys.
     */
    @Throws(CborException::class)
    public suspend fun writeFieldId(id: Long) {
        writeFieldIdInline(id) { flushBufferSuspend() }
    }

    @JvmOverloads
    @Throws(CborException::class)
    public suspend fun writeByteString(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ) {
        writeByteStringInline(bytes, offset, length) { flushBufferSuspend() }
    }

    /**
     * Begins a definite-length byte string of [length] bytes whose payload is streamed via [writeRawPayload].
     */
    @Throws(CborException::class)
    public suspend fun writeByteStringHeader(length: Long) {
        writeByteStringHeaderInline(length) { flushBufferSuspend() }
    }

    /**
     * Streams payload bytes for an active [writeByteStringHeader] declaration.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public suspend fun writeRawPayload(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ) {
        writeRawPayloadInline(bytes, offset, length) { flushBufferSuspend() }
    }

    @Throws(CborException::class)
    public suspend fun writeStartIndefiniteByteString() {
        writeStartIndefiniteByteStringInline { flushBufferSuspend() }
    }

    @Throws(CborException::class)
    public suspend fun writeEndIndefiniteByteString() {
        writeEndIndefiniteByteStringInline { flushBufferSuspend() }
    }

    @Throws(CborException::class)
    public suspend fun writeTextString(text: String) {
        writeTextStringInline(text) { flushBufferSuspend() }
    }

    @Throws(CborException::class)
    public suspend fun writeStartIndefiniteTextString() {
        writeStartIndefiniteTextStringInline { flushBufferSuspend() }
    }

    @Throws(CborException::class)
    public suspend fun writeEndIndefiniteTextString() {
        writeEndIndefiniteTextStringInline { flushBufferSuspend() }
    }

    @Throws(CborException::class)
    public suspend fun writeStartArray(size: Long) {
        writeStartArrayInline(size) { flushBufferSuspend() }
    }

    @Throws(CborException::class)
    public suspend fun writeStartIndefiniteArray() {
        writeStartIndefiniteArrayInline { flushBufferSuspend() }
    }

    @Throws(CborException::class)
    public suspend fun writeEndArray() {
        writeEndArrayInline { flushBufferSuspend() }
    }

    @Throws(CborException::class)
    public suspend fun writeStartMap(size: Long) {
        writeStartMapInline(size) { flushBufferSuspend() }
    }

    @Throws(CborException::class)
    public suspend fun writeStartIndefiniteMap() {
        writeStartIndefiniteMapInline { flushBufferSuspend() }
    }

    @Throws(CborException::class)
    public suspend fun writeEndMap() {
        writeEndMapInline { flushBufferSuspend() }
    }

    @JvmSynthetic
    @Throws(CborException::class)
    public suspend fun writeTag(tag: ULong) {
        writeTagInline(tag) { flushBufferSuspend() }
    }

    /** Writes a 64-bit unsigned tag from raw unsigned `long` bits (convenient for Java callers). */
    @Throws(CborException::class)
    public suspend fun writeTagLong(unsignedBits: Long): Unit = writeTag(unsignedBits.toULong())

    @Throws(CborException::class)
    public suspend fun writeBoolean(value: Boolean) {
        writeBooleanInline(value) { flushBufferSuspend() }
    }

    @Throws(CborException::class)
    public suspend fun writeNull() {
        writeNullInline { flushBufferSuspend() }
    }

    @Throws(CborException::class)
    public suspend fun writeUndefined() {
        writeUndefinedInline { flushBufferSuspend() }
    }

    @JvmSynthetic
    @Throws(CborException::class)
    public suspend fun writeSimpleValue(value: UByte) {
        writeSimpleValueInline(value) { flushBufferSuspend() }
    }

    @Throws(CborException::class)
    public suspend fun writeSimpleByte(value: Byte): Unit = writeSimpleValue(value.toUByte())

    @Throws(CborException::class)
    public suspend fun writeFloat16(value: Double) {
        writeFloat16Inline(value) { flushBufferSuspend() }
    }

    @Throws(CborException::class)
    public suspend fun writeFloat32(value: Float) {
        writeFloat32Inline(value) { flushBufferSuspend() }
    }

    @Throws(CborException::class)
    public suspend fun writeFloat64(value: Double) {
        writeFloat64Inline(value) { flushBufferSuspend() }
    }

    @Throws(CborException::class)
    public suspend fun writeFloat(value: Double) {
        if (config.narrowFloats) {
            writeNarrowedFloatInline(value) { flushBufferSuspend() }
        } else {
            writeFloat64(value)
        }
    }

    /**
     * Copies [parser]'s current token (streaming large string payloads in bounded chunks).
     */
    @Throws(CborException::class)
    public suspend fun copyCurrentEvent(parser: CborParser) {
        val tok = parser.currentToken ?: throw CborException("Parser has no current token to copy")
        when (tok) {
            CborTokenType.UNSIGNED_INTEGER -> writeUnsignedInteger(parser.ulongValue)
            CborTokenType.NEGATIVE_INTEGER -> writeNegativeInteger(parser.ulongValue)
            CborTokenType.BYTE_STRING -> {
                val len = parser.remainingPayloadBytes
                if (len == 0L && parser.hasCachedBytes()) {
                    writeByteString(parser.readBytes())
                } else {
                    writeByteStringHeader(len)
                    val scratch = ByteArray(minOf(len, buffer.size.toLong()).toInt().coerceAtLeast(1))
                    while (parser.remainingPayloadBytes > 0L) {
                        val n = parser.readPayloadBytes(scratch)
                        if (n <= 0) break
                        writeRawPayload(scratch, 0, n)
                    }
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
                if (parser.hasCachedText() || parser.remainingPayloadBytes <= buffer.size) {
                    writeTextString(parser.readText())
                } else {
                    val len = parser.remainingPayloadBytes
                    prepareValueWrite(major = 3, indefinite = false)
                    writeHeaderInline(3, len.toULong()) { flushBufferSuspend() }
                    val scratch = ByteArray(buffer.size)
                    while (parser.remainingPayloadBytes > 0L) {
                        val n = parser.readPayloadBytes(scratch)
                        if (n <= 0) break
                        writeRawBytesInline(scratch, 0, n) { flushBufferSuspend() }
                    }
                    completeValueWrite { flushBufferSuspend() }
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
                        writeDataItem(CborTags.untagAll(parser.readCurrentDataItem()))
                    } else {
                        writeStartIndefiniteArray()
                    }
                } else {
                    writeStartArray(parser.currentLength)
                }
            }
            CborTokenType.END_ARRAY -> writeEndArray()
            CborTokenType.START_MAP -> {
                if (parser.isCurrentIndefinite) {
                    if (config.canonicalMode != CanonicalMode.NONE || config.definiteLengthsOnly) {
                        writeDataItem(CborTags.untagAll(parser.readCurrentDataItem()))
                    } else {
                        writeStartIndefiniteMap()
                    }
                } else {
                    writeStartMap(parser.currentLength)
                }
            }
            CborTokenType.END_MAP -> writeEndMap()
            CborTokenType.TAG -> writeTag(parser.tagValue)
            CborTokenType.SIMPLE_VALUE -> writeSimpleValue(parser.simpleValue)
            CborTokenType.FLOAT -> {
                if (config.narrowFloats) {
                    writeNarrowedFloatInline(parser.floatValue) { flushBufferSuspend() }
                } else {
                    when (parser.floatWidthBytes) {
                        2 -> writeFloat16(parser.floatValue)
                        4 -> {
                            val effectiveFloat = normalizeDoubleZeroIfConfigured(parser.floatValue)
                            if (config.canonicalMode != CanonicalMode.NONE && effectiveFloat.isNaN()) {
                                throw CborException(
                                    "Non-canonical NaN encoding is not permitted in ${config.canonicalMode} mode; only 0xf97e00 is valid",
                                )
                            }
                            prepareValueWrite(major = 7, indefinite = false)
                            val bits = floatBitsPreservingNaN(effectiveFloat)
                            writeHeaderWithFixedWidthInline(0xfa, bits.toUInt().toULong(), 4) { flushBufferSuspend() }
                            completeValueWrite { flushBufferSuspend() }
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
    @Throws(CborException::class)
    public suspend fun copyCurrentStructure(parser: CborParser) {
        var tok = parser.currentToken ?: throw CborException("Parser has no current token to copy")
        while (tok == CborTokenType.TAG) {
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
            writeDataItem(CborTags.untagAll(parser.readCurrentDataItem()))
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
    @Throws(CborException::class)
    public suspend fun writeDataItem(item: CborDataItem) {
        if (!closed && depth == 0 && pendingTagCount == 0 && deferredBignumTag == 0 && remainingRawPayloadBytes == 0L) {
            if (!tryWriteDirectDataItemSuspend(item, false)) {
                writeDataItemTreeSuspend(item, false)
            }
            return
        }
        val effectiveItem = resolveDeferredBignumForDataItem(item) { flushBufferSuspend() }
        val parent = currentFrameOrNull()
        if (parent != null && parent.bignumIndefTag != 0) {
            appendDataItemToIndefiniteBignumSpool(parent, effectiveItem)
            return
        }
        prepareValueWriteForItem(effectiveItem)
        if (!tryWriteDirectDataItemSuspend(effectiveItem, isInsideMapKey())) {
            writeDataItemTreeSuspend(effectiveItem)
        }
        completeValueWrite { flushBufferSuspend() }
    }

    @JvmSynthetic
    @Throws(CborException::class)
    internal suspend fun writeChannelRootItem(item: CborDataItem) {
        if (!tryWriteDirectDataItemSuspend(item, false)) {
            writeDataItemTreeSuspend(item, false)
        }
    }

    @JvmSynthetic
    @Throws(CborException::class)
    internal fun tryWriteChannelRootItemNoFlush(item: CborDataItem): Boolean {
        val avail = bufferLimit - pos
        if (avail <= 0) return false

        val dstSeg = rawBufferSegment as MemorySegment
        val rawWire = item.rawWireOrNull()
        if (rawWire != null) {
            val retainSlices = config.retainParsedSlices && config.canonicalMode == CanonicalMode.NONE
            val bypassForZero =
                config.canonicalizeNegativeZero &&
                    when (item) {
                        is CborFloat -> item.value.toRawBits() == Long.MIN_VALUE
                        is CborArray, is CborMap -> true
                        else -> false
                    }
            val canUseRaw =
                if (item.isRawSliceLocked) {
                    hasCompleteRawChain(item)
                } else {
                    retainSlices && hasCompleteRawChain(item) && !bypassForZero
                }
            if (canUseRaw) {
                val outerTag = item.tag
                if (outerTag == null) {
                    val bodyLen = item.rawByteSizeOrNull()!!
                    if (bodyLen > avail.toLong()) return false
                    if (bodyLen > 0L) {
                        copyRawWireNoFlush(rawWire, dstSeg)
                        bytesWritten += bodyLen
                    }
                    return true
                } else if (outerTag.tag == null) {
                    val tagWire = outerTag.rawWireOrNull() ?: return false
                    val tagLen = outerTag.rawByteSizeOrNull()!!
                    val bodyLen = item.rawByteSizeOrNull()!!
                    if (tagLen > avail.toLong() || bodyLen > avail.toLong() - tagLen) return false
                    if (tagLen > 0L) {
                        copyRawWireNoFlush(tagWire, dstSeg)
                    }
                    if (bodyLen > 0L) {
                        copyRawWireNoFlush(rawWire, dstSeg)
                    }
                    bytesWritten += tagLen + bodyLen
                    return true
                }
                return false
            }
        }

        if (config.normalizeBignums && item is CborByteString) {
            val innerTag = item.tag
            if (innerTag != null && (innerTag.ulongValue == 2uL || innerTag.ulongValue == 3uL)) {
                return false
            }
        }

        val singleTag = item.tag
        if (singleTag != null && singleTag.tag != null) {
            return false
        }
        val tagReserve = if (singleTag != null) 9 else 0
        val retainSlices = config.retainParsedSlices && config.canonicalMode == CanonicalMode.NONE

        when (item) {
            is CborInteger -> {
                if (avail < tagReserve + 9) return false
                if (singleTag != null) writeSingleTagNoFlush(singleTag, retainSlices)
                writeHeaderNoFlush(item.majorType.value, item.ulongValue)
                return true
            }
            is CborSimpleValue -> {
                if (avail < tagReserve + 2) return false
                if (singleTag != null) writeSingleTagNoFlush(singleTag, retainSlices)
                emitSimpleValueItemInline(item) { error("Unreachable flush in pre-checked buffer") }
                return true
            }
            is CborFloat -> {
                if (avail < tagReserve + 9) return false
                if (singleTag != null) writeSingleTagNoFlush(singleTag, retainSlices)
                emitFloatItemInline(item, false) { error("Unreachable flush in pre-checked buffer") }
                return true
            }
            is CborByteString -> {
                if (item.chunked) return false
                val seg = item.longByteBuffer.contentSlice()
                val bodyLen = seg.byteSize()
                if (bodyLen > (avail - tagReserve - 9).toLong()) return false
                if (singleTag != null) writeSingleTagNoFlush(singleTag, retainSlices)
                writeHeaderNoFlush(2, bodyLen.toULong())
                if (bodyLen > 0L) {
                    MemorySegment.copy(seg, 0L, dstSeg, pos.toLong(), bodyLen)
                    pos += bodyLen.toInt()
                    bytesWritten += bodyLen
                }
                return true
            }
            is CborTextString -> {
                if (item.chunked) return false
                val seg = item.longByteBuffer.contentSlice()
                val bodyLen = seg.byteSize()
                if (bodyLen > (avail - tagReserve - 9).toLong()) return false
                if (singleTag != null) writeSingleTagNoFlush(singleTag, retainSlices)
                writeHeaderNoFlush(3, bodyLen.toULong())
                if (bodyLen > 0L) {
                    MemorySegment.copy(seg, 0L, dstSeg, pos.toLong(), bodyLen)
                    pos += bodyLen.toInt()
                    bytesWritten += bodyLen
                }
                return true
            }
            else -> return false
        }
    }

    private fun copyRawWireNoFlush(
        rawWire: Any,
        dstSeg: MemorySegment,
    ) {
        when (rawWire) {
            is MemorySegment -> {
                val len = rawWire.byteSize()
                if (len > 0L) {
                    MemorySegment.copy(rawWire, 0L, dstSeg, pos.toLong(), len)
                    pos += len.toInt()
                }
            }
            is MultiSlabSlice -> {
                for (seg in rawWire.segments) {
                    val len = seg.byteSize()
                    if (len > 0L) {
                        MemorySegment.copy(seg, 0L, dstSeg, pos.toLong(), len)
                        pos += len.toInt()
                    }
                }
            }
        }
    }

    private fun writeSingleTagNoFlush(
        tag: CborTag,
        retainSlices: Boolean,
    ) {
        val tagWire = tag.rawWireOrNull()
        val tagLen = tag.rawByteSizeOrNull()
        if (retainSlices && tagWire != null && tagLen != null && tagLen <= 9L) {
            copyRawWireNoFlush(tagWire, rawBufferSegment as MemorySegment)
            bytesWritten += tagLen
        } else {
            writeHeaderNoFlush(6, tag.ulongValue)
        }
    }

    private fun writeHeaderNoFlush(
        major: Int,
        arg: ULong,
    ) {
        val majorBits = major shl 5
        var p = pos
        val buf = buffer
        when {
            arg <= 23uL -> {
                buf[p++] = (majorBits or arg.toInt()).toByte()
                pos = p
                bytesWritten += 1L
            }
            arg <= 0xffuL -> {
                buf[p++] = (majorBits or 24).toByte()
                buf[p++] = arg.toByte()
                pos = p
                bytesWritten += 2L
            }
            arg <= 0xffffuL -> {
                buf[p++] = (majorBits or 25).toByte()
                val v = arg.toInt()
                buf[p++] = (v ushr 8).toByte()
                buf[p++] = v.toByte()
                pos = p
                bytesWritten += 3L
            }
            arg <= 0xffffffffuL -> {
                buf[p++] = (majorBits or 26).toByte()
                val v = arg.toInt()
                buf[p++] = (v ushr 24).toByte()
                buf[p++] = (v ushr 16).toByte()
                buf[p++] = (v ushr 8).toByte()
                buf[p++] = v.toByte()
                pos = p
                bytesWritten += 5L
            }
            else -> {
                buf[p++] = (majorBits or 27).toByte()
                val v = arg.toLong()
                buf[p++] = (v ushr 56).toByte()
                buf[p++] = (v ushr 48).toByte()
                buf[p++] = (v ushr 40).toByte()
                buf[p++] = (v ushr 32).toByte()
                buf[p++] = (v ushr 24).toByte()
                buf[p++] = (v ushr 16).toByte()
                buf[p++] = (v ushr 8).toByte()
                buf[p++] = v.toByte()
                pos = p
                bytesWritten += 9L
            }
        }
    }

    /** Flushes any buffered bytes in this generator to the underlying pipe/sink. */
    @Throws(CborException::class)
    public suspend fun flush() {
        checkNotClosed()
        flushBufferSuspend()
    }

    /**
     * Flushes remaining buffered bytes, marks this generator closed, and closes any managed target
     * (`closePipeOnClose` / `closeOutputOnClose`) in `finally` before propagating unclosed-scope errors.
     */
    @Throws(CborException::class)
    public suspend fun closeSuspend() {
        if (closed) return
        try {
            val scopeError = buildUnclosedScopeExceptionOrNull()
            if (scopeError != null) {
                flushBestEffortOnFailure()
                throw scopeError
            }
            flushBufferSuspend()
        } finally {
            closed = true
            closeTargetAction?.invoke()
        }
    }

    @Throws(CborException::class)
    override fun close() {
        if (closed) return
        try {
            val scopeError = buildUnclosedScopeExceptionOrNull()
            if (scopeError != null) {
                flushBestEffortOnFailure()
                throw scopeError
            }
            flushBufferSync()
        } finally {
            closed = true
            closeTargetAction?.invoke()
        }
    }

    // Synchronous / Blocking wrappers (execute directly without runBlocking on synchronous targets)
    @Throws(CborException::class)
    public fun writeUnsignedLongBlocking(unsignedBits: Long) {
        writeUnsignedIntegerInline(unsignedBits.toULong()) { flushBufferSync() }
    }

    @Throws(CborException::class)
    public fun writeNegativeIntegerBlocking(unsignedBits: Long) {
        writeNegativeIntegerInline(unsignedBits.toULong()) { flushBufferSync() }
    }

    @Throws(CborException::class)
    public fun writeLongBlocking(value: Long) {
        if (value >= 0L) {
            writeUnsignedIntegerInline(value.toULong()) { flushBufferSync() }
        } else {
            writeNegativeIntegerInline(value.inv().toULong()) { flushBufferSync() }
        }
    }

    @Throws(CborException::class)
    public fun writeIntBlocking(value: Int): Unit = writeLongBlocking(value.toLong())

    @Throws(CborException::class)
    public fun writeBigIntegerBlocking(value: BigInteger) {
        writeBigIntegerInline(value) { flushBufferSync() }
    }

    @Throws(CborException::class)
    public fun writeFieldNameBlocking(name: String) {
        writeFieldNameInline(name) { flushBufferSync() }
    }

    @Throws(CborException::class)
    public fun writeFieldIdBlocking(id: Long) {
        writeFieldIdInline(id) { flushBufferSync() }
    }

    @JvmOverloads
    @Throws(CborException::class)
    public fun writeByteStringBlocking(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ) {
        writeByteStringInline(bytes, offset, length) { flushBufferSync() }
    }

    @Throws(CborException::class)
    public fun writeByteStringHeaderBlocking(length: Long) {
        writeByteStringHeaderInline(length) { flushBufferSync() }
    }

    @JvmOverloads
    @Throws(CborException::class)
    public fun writeRawPayloadBlocking(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ) {
        writeRawPayloadInline(bytes, offset, length) { flushBufferSync() }
    }

    @Throws(CborException::class)
    public fun writeStartIndefiniteByteStringBlocking() {
        writeStartIndefiniteByteStringInline { flushBufferSync() }
    }

    @Throws(CborException::class)
    public fun writeEndIndefiniteByteStringBlocking() {
        writeEndIndefiniteByteStringInline { flushBufferSync() }
    }

    @Throws(CborException::class)
    public fun writeTextStringBlocking(text: String) {
        writeTextStringInline(text) { flushBufferSync() }
    }

    @Throws(CborException::class)
    public fun writeStartIndefiniteTextStringBlocking() {
        writeStartIndefiniteTextStringInline { flushBufferSync() }
    }

    @Throws(CborException::class)
    public fun writeEndIndefiniteTextStringBlocking() {
        writeEndIndefiniteTextStringInline { flushBufferSync() }
    }

    @Throws(CborException::class)
    public fun writeStartArrayBlocking(size: Long) {
        writeStartArrayInline(size) { flushBufferSync() }
    }

    @Throws(CborException::class)
    public fun writeStartIndefiniteArrayBlocking() {
        writeStartIndefiniteArrayInline { flushBufferSync() }
    }

    @Throws(CborException::class)
    public fun writeEndArrayBlocking() {
        writeEndArrayInline { flushBufferSync() }
    }

    @Throws(CborException::class)
    public fun writeStartMapBlocking(size: Long) {
        writeStartMapInline(size) { flushBufferSync() }
    }

    @Throws(CborException::class)
    public fun writeStartIndefiniteMapBlocking() {
        writeStartIndefiniteMapInline { flushBufferSync() }
    }

    @Throws(CborException::class)
    public fun writeEndMapBlocking() {
        writeEndMapInline { flushBufferSync() }
    }

    @Throws(CborException::class)
    public fun writeTagBlocking(unsignedBits: Long) {
        writeTagInline(unsignedBits.toULong()) { flushBufferSync() }
    }

    @Throws(CborException::class)
    public fun writeBooleanBlocking(value: Boolean) {
        writeBooleanInline(value) { flushBufferSync() }
    }

    @Throws(CborException::class)
    public fun writeNullBlocking() {
        writeNullInline { flushBufferSync() }
    }

    @Throws(CborException::class)
    public fun writeUndefinedBlocking() {
        writeUndefinedInline { flushBufferSync() }
    }

    @Throws(CborException::class)
    public fun writeSimpleByteBlocking(value: Byte) {
        writeSimpleValueInline(value.toUByte()) { flushBufferSync() }
    }

    @Throws(CborException::class)
    public fun writeFloat16Blocking(value: Double) {
        writeFloat16Inline(value) { flushBufferSync() }
    }

    @Throws(CborException::class)
    public fun writeFloat32Blocking(value: Float) {
        writeFloat32Inline(value) { flushBufferSync() }
    }

    @Throws(CborException::class)
    public fun writeFloat64Blocking(value: Double) {
        writeFloat64Inline(value) { flushBufferSync() }
    }

    @Throws(CborException::class)
    public fun writeFloatBlocking(value: Double) {
        if (config.narrowFloats) {
            writeNarrowedFloatInline(value) { flushBufferSync() }
        } else {
            writeFloat64Blocking(value)
        }
    }

    @Throws(CborException::class)
    public fun copyCurrentEventBlocking(parser: CborParser) {
        if (syncSink != null && parser.isInMemorySlice) {
            copyCurrentEventSync(parser)
        } else {
            runBlocking { copyCurrentEvent(parser) }
        }
    }

    @Throws(CborException::class)
    public fun copyCurrentStructureBlocking(parser: CborParser) {
        if (syncSink != null && parser.isInMemorySlice) {
            copyCurrentStructureSync(parser)
        } else {
            runBlocking { copyCurrentStructure(parser) }
        }
    }

    @Throws(CborException::class)
    public fun writeDataItemBlocking(item: CborDataItem) {
        if (syncSink != null && !containsStreamingFlow(item)) {
            val effectiveItem = resolveDeferredBignumForDataItem(item) { flushBufferSync() }
            val parent = currentFrameOrNull()
            if (parent != null && parent.bignumIndefTag != 0) {
                appendDataItemToIndefiniteBignumSpool(parent, effectiveItem)
                return
            }
            prepareValueWriteForItem(effectiveItem)
            writeDataItemTreeSync(effectiveItem)
            completeValueWrite { flushBufferSync() }
        } else {
            runBlocking { writeDataItem(item) }
        }
    }

    @Throws(CborException::class)
    public fun flushBlocking() {
        checkNotClosed()
        flushBufferSync()
    }

    private fun copyCurrentEventSync(parser: CborParser) {
        val tok = parser.currentToken ?: throw CborException("Parser has no current token to copy")
        when (tok) {
            CborTokenType.UNSIGNED_INTEGER -> writeUnsignedLongBlocking(parser.ulongValue.toLong())
            CborTokenType.NEGATIVE_INTEGER -> writeNegativeIntegerBlocking(parser.ulongValue.toLong())
            CborTokenType.BYTE_STRING -> {
                val len = parser.remainingPayloadBytes
                if (len == 0L && parser.hasCachedBytes()) {
                    writeByteStringBlocking(parser.readBytesBlocking())
                } else {
                    writeByteStringHeaderBlocking(len)
                    val scratch = ByteArray(minOf(len, buffer.size.toLong()).toInt().coerceAtLeast(1))
                    while (parser.remainingPayloadBytes > 0L) {
                        val n = parser.readPayloadBytesBlocking(scratch)
                        if (n <= 0) break
                        writeRawPayloadBlocking(scratch, 0, n)
                    }
                }
            }
            CborTokenType.START_INDEFINITE_BYTE_STRING -> {
                if (config.definiteLengthsOnly) {
                    writeByteStringBlocking(parser.readBytesBlocking())
                } else {
                    writeStartIndefiniteByteStringBlocking()
                }
            }
            CborTokenType.END_INDEFINITE_BYTE_STRING -> writeEndIndefiniteByteStringBlocking()
            CborTokenType.TEXT_STRING -> {
                if (parser.hasCachedText() || parser.remainingPayloadBytes <= buffer.size) {
                    writeTextStringBlocking(parser.readTextBlocking())
                } else {
                    val len = parser.remainingPayloadBytes
                    prepareValueWrite(major = 3, indefinite = false)
                    writeHeaderInline(3, len.toULong()) { flushBufferSync() }
                    val scratch = ByteArray(buffer.size)
                    while (parser.remainingPayloadBytes > 0L) {
                        val n = parser.readPayloadBytesBlocking(scratch)
                        if (n <= 0) break
                        writeRawBytesInline(scratch, 0, n) { flushBufferSync() }
                    }
                    completeValueWrite { flushBufferSync() }
                }
            }
            CborTokenType.START_INDEFINITE_TEXT_STRING -> {
                if (config.definiteLengthsOnly) {
                    writeTextStringBlocking(parser.readTextBlocking())
                } else {
                    writeStartIndefiniteTextStringBlocking()
                }
            }
            CborTokenType.END_INDEFINITE_TEXT_STRING -> writeEndIndefiniteTextStringBlocking()
            CborTokenType.START_ARRAY -> {
                if (parser.isCurrentIndefinite) {
                    if (config.definiteLengthsOnly) {
                        writeDataItemBlocking(CborTags.untagAll(parser.readCurrentDataItemBlocking()))
                    } else {
                        writeStartIndefiniteArrayBlocking()
                    }
                } else {
                    writeStartArrayBlocking(parser.currentLength)
                }
            }
            CborTokenType.END_ARRAY -> writeEndArrayBlocking()
            CborTokenType.START_MAP -> {
                if (parser.isCurrentIndefinite) {
                    if (config.canonicalMode != CanonicalMode.NONE || config.definiteLengthsOnly) {
                        writeDataItemBlocking(CborTags.untagAll(parser.readCurrentDataItemBlocking()))
                    } else {
                        writeStartIndefiniteMapBlocking()
                    }
                } else {
                    writeStartMapBlocking(parser.currentLength)
                }
            }
            CborTokenType.END_MAP -> writeEndMapBlocking()
            CborTokenType.TAG -> writeTagBlocking(parser.tagValue.toLong())
            CborTokenType.SIMPLE_VALUE -> writeSimpleByteBlocking(parser.simpleByteValue)
            CborTokenType.FLOAT -> {
                if (config.narrowFloats) {
                    writeNarrowedFloatInline(parser.floatValue) { flushBufferSync() }
                } else {
                    when (parser.floatWidthBytes) {
                        2 -> writeFloat16Blocking(parser.floatValue)
                        4 -> {
                            val effectiveFloat = normalizeDoubleZeroIfConfigured(parser.floatValue)
                            if (config.canonicalMode != CanonicalMode.NONE && effectiveFloat.isNaN()) {
                                throw CborException(
                                    "Non-canonical NaN encoding is not permitted in ${config.canonicalMode} mode; only 0xf97e00 is valid",
                                )
                            }
                            prepareValueWrite(major = 7, indefinite = false)
                            val bits = floatBitsPreservingNaN(effectiveFloat)
                            writeHeaderWithFixedWidthInline(0xfa, bits.toUInt().toULong(), 4) { flushBufferSync() }
                            completeValueWrite { flushBufferSync() }
                        }
                        else -> writeFloat64Blocking(parser.floatValue)
                    }
                }
            }
        }
    }

    private fun copyCurrentStructureSync(parser: CborParser) {
        var tok = parser.currentToken ?: throw CborException("Parser has no current token to copy")
        while (tok == CborTokenType.TAG) {
            writeTagBlocking(parser.tagValue.toLong())
            tok = parser.nextTokenBlocking() ?: throw CborException("Truncated CBOR input after tag")
        }
        if (!tok.isStructureStart) {
            copyCurrentEventSync(parser)
            return
        }
        if (config.canonicalMode != CanonicalMode.NONE ||
            (parser.isCurrentIndefinite && config.definiteLengthsOnly)
        ) {
            writeDataItemBlocking(CborTags.untagAll(parser.readCurrentDataItemBlocking()))
            return
        }
        val baseDepth = parser.nestingDepth - 1
        copyCurrentEventSync(parser)
        while (parser.nestingDepth > baseDepth) {
            parser.nextTokenBlocking() ?: throw CborException("Truncated CBOR structure during copyCurrentStructure")
            copyCurrentEventSync(parser)
        }
    }

    // --- Core inline token writers ---

    private inline fun writeUnsignedIntegerInline(
        value: ULong,
        flush: () -> Unit,
    ) {
        prepareValueWrite(
            major = 0,
            indefinite = false,
            keyKind = if (pendingTagCount == 0) KEY_UNTAGGED_INT else KEY_COMPLEX,
            rawKeyUArg = value,
        )
        writeHeaderInline(0, value, flush)
        completeValueWrite(flush)
    }

    private inline fun writeNegativeIntegerInline(
        unsignedArg: ULong,
        flush: () -> Unit,
    ) {
        prepareValueWrite(
            major = 1,
            indefinite = false,
            keyKind = if (pendingTagCount == 0) KEY_UNTAGGED_INT else KEY_COMPLEX,
            rawKeyUArg = unsignedArg,
        )
        writeHeaderInline(1, unsignedArg, flush)
        completeValueWrite(flush)
    }

    private inline fun writeBigIntegerInline(
        value: BigInteger,
        flush: () -> Unit,
    ) {
        if (value >= CborInteger.MIN_VALUE && value <= CborInteger.MAX_VALUE) {
            if (value.signum() >= 0) {
                writeUnsignedIntegerInline(value.toLong().toULong(), flush)
            } else {
                writeNegativeIntegerInline(value.not().toLong().toULong(), flush)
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
        writeTagInline(if (negative) 3uL else 2uL, flush)
        writeByteStringInline(rawMag, firstNonZero, magLen, flush)
    }

    private inline fun writeFieldNameInline(
        name: String,
        flush: () -> Unit,
    ) {
        checkNotClosed()
        check(remainingRawPayloadBytes == 0L) {
            "Cannot write field name while $remainingRawPayloadBytes raw payload bytes remain"
        }
        if (pendingTagCount > 0 || deferredBignumTag != 0) {
            throw CborException("Cannot call writeFieldName immediately after an unattached CBOR tag")
        }
        val top = currentFrameOrNull()
        if (top == null || top.major != 5) {
            throw CborException("Cannot write field name \"$name\" outside a CBOR map (context: ${writeContext.typeDesc()})")
        }
        if (top.inValue) {
            throw CborException("Cannot write field name \"$name\" when expecting a map value in ${top.pathAsString()}")
        }
        if (!top.indefinite && top.remaining == 0L) {
            throw CborException("Definite container has already received all declared items")
        }
        top.explicitFieldMode = true
        if (config.canonicalMode == CanonicalMode.NONE && !config.allowDuplicateMapKeys) {
            top.recordStringKey(name)
        } else {
            top.setStringKeyMetadataOnly(name)
        }
        val utf8Len = utf8ByteLength(name)
        writeHeaderInline(3, utf8Len.toULong(), flush)
        writeUtf8ChunkedInline(name, flush)
        completeValueWrite(flush)
    }

    private inline fun writeFieldIdInline(
        id: Long,
        flush: () -> Unit,
    ) {
        checkNotClosed()
        check(remainingRawPayloadBytes == 0L) {
            "Cannot write field ID while $remainingRawPayloadBytes raw payload bytes remain"
        }
        if (pendingTagCount > 0 || deferredBignumTag != 0) {
            throw CborException("Cannot call writeFieldId immediately after an unattached CBOR tag")
        }
        val top = currentFrameOrNull()
        if (top == null || top.major != 5) {
            throw CborException("Cannot write field ID $id outside a CBOR map (context: ${writeContext.typeDesc()})")
        }
        if (top.inValue) {
            throw CborException("Cannot write field ID $id when expecting a map value in ${top.pathAsString()}")
        }
        if (!top.indefinite && top.remaining == 0L) {
            throw CborException("Definite container has already received all declared items")
        }
        top.explicitFieldMode = true
        val major = if (id >= 0L) 0 else 1
        val uArg = if (id >= 0L) id.toULong() else id.inv().toULong()
        if (config.canonicalMode == CanonicalMode.NONE && !config.allowDuplicateMapKeys) {
            top.recordIntKey(major, uArg)
        } else {
            top.setIntKeyMetadataOnly(major, uArg)
        }
        writeHeaderInline(major, uArg, flush)
        completeValueWrite(flush)
    }

    private inline fun writeByteStringInline(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        flush: () -> Unit,
    ) {
        require(offset >= 0 && length >= 0 && offset <= bytes.size - length) {
            "Slice (offset=$offset, length=$length) out of bounds for array of size ${bytes.size}"
        }
        if (deferredBignumTag != 0) {
            writeNormalizedBignumBytesInline(bytes, offset, length, flush)
            return
        }
        val parent = currentFrameOrNull()
        if (parent != null && parent.bignumIndefTag != 0) {
            checkNotClosed()
            check(remainingRawPayloadBytes == 0L) {
                "Cannot write new CBOR item while $remainingRawPayloadBytes raw payload bytes remain"
            }
            if (pendingTagCount > 0) {
                throw CborException("Indefinite byte string chunks must be untagged definite strings of the same type")
            }
            val spool = parent.bignumIndefSpool!!
            if (length > 0) {
                spool.write(bytes, offset, length)
            }
            parent.completedCount++
            return
        }
        prepareValueWrite(major = 2, indefinite = false)
        writeHeaderInline(2, length.toULong(), flush)
        writeRawBytesInline(bytes, offset, length, flush)
        completeValueWrite(flush)
    }

    private inline fun writeNormalizedBignumBytesInline(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        flush: () -> Unit,
    ) {
        val bTag = deferredBignumTag
        val hadOuterTags = pendingTagCount > 1
        deferredBignumTag = 0
        val end = offset + length
        var firstNonZero = offset
        while (firstNonZero < end && bytes[firstNonZero] == 0.toByte()) {
            firstNonZero++
        }
        val minLen = end - firstNonZero
        if (minLen <= 8) {
            var u = 0uL
            for (i in firstNonZero until end) {
                u = (u shl 8) or (bytes[i].toInt() and 0xff).toULong()
            }
            val normMajor = if (bTag == 3) 1 else 0
            prepareValueWrite(
                major = normMajor,
                indefinite = false,
                keyKind = if (!hadOuterTags) KEY_UNTAGGED_INT else KEY_COMPLEX,
                rawKeyUArg = u,
            )
            writeHeaderInline(normMajor, u, flush)
            completeValueWrite(flush)
        } else {
            prepareValueWrite(major = 2, indefinite = false)
            writeHeaderInline(6, bTag.toULong(), flush)
            writeHeaderInline(2, minLen.toULong(), flush)
            writeRawBytesInline(bytes, firstNonZero, minLen, flush)
            completeValueWrite(flush)
        }
    }

    private inline fun writeByteStringHeaderInline(
        length: Long,
        flush: () -> Unit,
    ) {
        require(length >= 0L) { "Byte string length must be non-negative, got $length" }
        if (deferredBignumTag != 0) {
            if (length == 0L) {
                writeNormalizedBignumBytesInline(EMPTY_BYTES, 0, 0, flush)
            } else {
                val bTag = deferredBignumTag
                val hadOuterTags = pendingTagCount > 1
                deferredBignumTag = 0
                // Ensure non-canonical map key capture begins if this is a map key
                val top = currentFrameOrNull()
                if (top != null && top.major == 5 && !top.inValue && !top.explicitFieldMode &&
                    config.canonicalMode == CanonicalMode.NONE && !config.allowDuplicateMapKeys &&
                    !top.capturingComplexKey && !hadOuterTags
                ) {
                    beginComplexKeyCapture(top)
                }
                prepareValueWrite(major = 2, indefinite = false)
                activeBignumPayloadTag = bTag
                activeBignumPayloadSawNonZero = false
                activeBignumPayloadEmittedHeader = false
                activeBignumPayloadMinLen = 0L
                activeBignumPayloadAccum = 0uL
                remainingRawPayloadBytes = length
            }
            return
        }
        val parent = currentFrameOrNull()
        if (parent != null && parent.bignumIndefTag != 0) {
            checkNotClosed()
            check(remainingRawPayloadBytes == 0L) {
                "Cannot write new CBOR item while $remainingRawPayloadBytes raw payload bytes remain"
            }
            if (pendingTagCount > 0) {
                throw CborException("Indefinite byte string chunks must be untagged definite strings of the same type")
            }
            if (length == 0L) {
                parent.completedCount++
            } else {
                remainingRawPayloadBytes = length
            }
            return
        }
        prepareValueWrite(major = 2, indefinite = false)
        writeHeaderInline(2, length.toULong(), flush)
        if (length == 0L) {
            completeValueWrite(flush)
        } else {
            remainingRawPayloadBytes = length
        }
    }

    private inline fun writeRawPayloadInline(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        flush: () -> Unit,
    ) {
        require(offset >= 0 && length >= 0 && offset <= bytes.size - length) {
            "Slice (offset=$offset, length=$length) out of bounds for array of size ${bytes.size}"
        }
        check(remainingRawPayloadBytes >= length.toLong()) {
            "Raw payload write ($length bytes) exceeds remaining declared payload ($remainingRawPayloadBytes bytes)"
        }
        if (length == 0) return

        val parent = currentFrameOrNull()
        if (parent != null && parent.bignumIndefTag != 0) {
            parent.bignumIndefSpool!!.write(bytes, offset, length)
            remainingRawPayloadBytes -= length
            if (remainingRawPayloadBytes == 0L) {
                parent.completedCount++
            }
            return
        }

        if (activeBignumPayloadTag != 0) {
            writeBignumRawPayloadChunkInline(bytes, offset, length, flush)
            return
        }

        writeRawBytesInline(bytes, offset, length, flush)
        remainingRawPayloadBytes -= length
        if (remainingRawPayloadBytes == 0L) {
            completeValueWrite(flush)
        }
    }

    private inline fun writeBignumRawPayloadChunkInline(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        flush: () -> Unit,
    ) {
        var cur = offset
        val end = offset + length
        if (!activeBignumPayloadSawNonZero) {
            while (cur < end && bytes[cur] == 0.toByte()) {
                cur++
                remainingRawPayloadBytes--
            }
            if (cur < end) {
                activeBignumPayloadSawNonZero = true
                activeBignumPayloadMinLen = remainingRawPayloadBytes
                if (activeBignumPayloadMinLen > 8L) {
                    writeHeaderInline(6, activeBignumPayloadTag.toULong(), flush)
                    writeHeaderInline(2, activeBignumPayloadMinLen.toULong(), flush)
                    activeBignumPayloadEmittedHeader = true
                }
            }
        }
        if (cur < end) {
            val remChunk = end - cur
            if (activeBignumPayloadEmittedHeader) {
                writeRawBytesInline(bytes, cur, remChunk, flush)
            } else {
                for (i in cur until end) {
                    activeBignumPayloadAccum = (activeBignumPayloadAccum shl 8) or (bytes[i].toInt() and 0xff).toULong()
                }
            }
            remainingRawPayloadBytes -= remChunk
        }
        if (remainingRawPayloadBytes == 0L) {
            val bTag = activeBignumPayloadTag
            activeBignumPayloadTag = 0
            if (!activeBignumPayloadEmittedHeader) {
                val normMajor = if (bTag == 3) 1 else 0
                writeHeaderInline(normMajor, activeBignumPayloadAccum, flush)
            }
            completeValueWrite(flush)
        }
    }

    private inline fun writeStartIndefiniteByteStringInline(flush: () -> Unit) {
        ensureIndefiniteAllowed("byte string")
        if (deferredBignumTag != 0) {
            val bTag = deferredBignumTag
            val hadOuterTags = pendingTagCount > 1
            deferredBignumTag = 0
            val top = currentFrameOrNull()
            if (top != null && top.major == 5 && !top.inValue && !top.explicitFieldMode &&
                config.canonicalMode == CanonicalMode.NONE && !config.allowDuplicateMapKeys &&
                !top.capturingComplexKey && !hadOuterTags
            ) {
                beginComplexKeyCapture(top)
            }
            prepareValueWrite(major = 2, indefinite = false)
            val frame = pushFrame(major = 2, indefinite = true, size = -1L, useCanonicalSpool = false)
            frame.bignumIndefTag = bTag
            frame.bignumIndefHadOuterTags = hadOuterTags
            val spool = frame.bignumIndefSpool ?: ByteArrayOutputStream(64).also { frame.bignumIndefSpool = it }
            spool.reset()
            return
        }
        prepareValueWrite(major = 2, indefinite = true)
        writeByteInline(0x5f, flush)
        pushFrame(major = 2, indefinite = true, size = -1L, useCanonicalSpool = false)
    }

    private inline fun writeEndIndefiniteByteStringInline(flush: () -> Unit) {
        ensureNoPendingPayloadOrTag("end of indefinite byte string")
        val top = currentFrameOrNull()
        if (top == null || top.major != 2 || !top.indefinite) {
            throw CborException("Unmatched writeEndIndefiniteByteString")
        }
        val bTag = top.bignumIndefTag
        popFrame()
        if (bTag != 0) {
            val magBytes = top.bignumIndefSpool!!.toByteArray()
            top.bignumIndefSpool?.reset()
            top.bignumIndefTag = 0
            var firstNonZero = 0
            while (firstNonZero < magBytes.size && magBytes[firstNonZero] == 0.toByte()) {
                firstNonZero++
            }
            val minLen = magBytes.size - firstNonZero
            if (minLen <= 8) {
                var u = 0uL
                for (i in firstNonZero until magBytes.size) {
                    u = (u shl 8) or (magBytes[i].toInt() and 0xff).toULong()
                }
                writeHeaderInline(if (bTag == 3) 1 else 0, u, flush)
            } else {
                writeHeaderInline(6, bTag.toULong(), flush)
                writeHeaderInline(2, minLen.toULong(), flush)
                writeRawBytesInline(magBytes, firstNonZero, minLen, flush)
            }
            completeValueWrite(flush)
            return
        }
        writeByteInline(0xff, flush)
        completeValueWrite(flush)
    }

    private inline fun writeTextStringInline(
        text: String,
        flush: () -> Unit,
    ) {
        prepareValueWrite(
            major = 3,
            indefinite = false,
            keyKind = if (pendingTagCount == 0) KEY_UNTAGGED_STRING else KEY_COMPLEX,
            rawKeyString = text,
        )
        val utf8Len = utf8ByteLength(text)
        writeHeaderInline(3, utf8Len.toULong(), flush)
        writeUtf8ChunkedInline(text, flush)
        completeValueWrite(flush)
    }

    private inline fun writeStartIndefiniteTextStringInline(flush: () -> Unit) {
        ensureIndefiniteAllowed("text string")
        prepareValueWrite(major = 3, indefinite = true)
        writeByteInline(0x7f, flush)
        pushFrame(major = 3, indefinite = true, size = -1L, useCanonicalSpool = false)
    }

    private inline fun writeEndIndefiniteTextStringInline(flush: () -> Unit) {
        ensureNoPendingPayloadOrTag("end of indefinite text string")
        val top = currentFrameOrNull()
        if (top == null || top.major != 3 || !top.indefinite) {
            throw CborException("Unmatched writeEndIndefiniteTextString")
        }
        popFrame()
        writeByteInline(0xff, flush)
        completeValueWrite(flush)
    }

    private inline fun writeStartArrayInline(
        size: Long,
        flush: () -> Unit,
    ) {
        require(size >= 0L) { "Array size must be non-negative, got $size" }
        prepareValueWrite(major = 4, indefinite = false)
        writeHeaderInline(4, size.toULong(), flush)
        pushFrame(major = 4, indefinite = false, size = size, useCanonicalSpool = false)
    }

    private inline fun writeStartIndefiniteArrayInline(flush: () -> Unit) {
        ensureIndefiniteAllowed("array")
        prepareValueWrite(major = 4, indefinite = true)
        writeByteInline(0x9f, flush)
        pushFrame(major = 4, indefinite = true, size = -1L, useCanonicalSpool = false)
    }

    private inline fun writeEndArrayInline(flush: () -> Unit) {
        ensureNoPendingPayloadOrTag("end of array")
        val top = currentFrameOrNull()
        if (top == null || top.major != 4) {
            throw CborException("Unmatched writeEndArray")
        }
        if (!top.indefinite && top.remaining != 0L) {
            throw CborException("Definite array closed with ${top.remaining} remaining element(s)")
        }
        popFrame()
        if (top.indefinite) {
            writeByteInline(0xff, flush)
        }
        completeValueWrite(flush)
    }

    private inline fun writeStartMapInline(
        size: Long,
        flush: () -> Unit,
    ) {
        require(size >= 0L) { "Map size must be non-negative, got $size" }
        prepareValueWrite(major = 5, indefinite = false)
        writeHeaderInline(5, size.toULong(), flush)
        val useCanonical = config.canonicalMode != CanonicalMode.NONE && size > 0L
        if (useCanonical) {
            // Flush prefix (including map header) to the enclosing spool or outer sink before diverting buffer
            flush()
        }
        pushFrame(major = 5, indefinite = false, size = size, useCanonicalSpool = useCanonical)
        if (useCanonical) {
            refreshActiveSpoolBuffer()
        }
    }

    private inline fun writeStartIndefiniteMapInline(flush: () -> Unit) {
        ensureIndefiniteAllowed("map")
        if (config.canonicalMode != CanonicalMode.NONE) {
            prepareValueWrite(major = 5, indefinite = false)
            flush()
            pushFrame(major = 5, indefinite = true, size = -1L, useCanonicalSpool = true)
            refreshActiveSpoolBuffer()
        } else {
            prepareValueWrite(major = 5, indefinite = true)
            writeByteInline(0xbf, flush)
            pushFrame(major = 5, indefinite = true, size = -1L, useCanonicalSpool = false)
        }
    }

    private inline fun writeEndMapInline(flush: () -> Unit) {
        ensureNoPendingPayloadOrTag("end of map")
        val top = currentFrameOrNull()
        if (top == null || top.major != 5) {
            throw CborException("Unmatched writeEndMap")
        }
        if (top.inValue) {
            throw CborException("Cannot close map while value for current key is missing")
        }
        if (!top.indefinite && top.remaining != 0L) {
            throw CborException("Definite map closed with ${top.remaining} remaining entry/entries")
        }
        val wasCanonical = config.canonicalMode != CanonicalMode.NONE && (top.indefinite || top.declaredLength > 0L)
        val wasIndefinite = top.indefinite
        popFrame()
        if (wasCanonical) {
            refreshActiveSpoolBuffer()
            val spool = top.canonicalSpool!!
            if (wasIndefinite) {
                writeHeaderInline(5, spool.entries.size.toULong(), flush)
            }
            val sortOrder =
                if (config.canonicalMode == CanonicalMode.CORE_DETERMINISTIC) {
                    CanonicalSortOrder.CORE_DETERMINISTIC
                } else {
                    CanonicalSortOrder.LENGTH_FIRST
                }
            spool.entries.sortWith { a, b -> compareEncodedBytes(a.first, b.first, sortOrder) }
            for ((kBytes, vBytes) in spool.entries) {
                writePreCountedBytesInline(kBytes, 0, kBytes.size, flush)
                writePreCountedBytesInline(vBytes, 0, vBytes.size, flush)
            }
            spool.reset()
        } else if (wasIndefinite) {
            writeByteInline(0xff, flush)
        }
        completeValueWrite(flush)
    }

    private inline fun writeTagInline(
        tag: ULong,
        flush: () -> Unit,
    ) {
        checkNotClosed()
        check(remainingRawPayloadBytes == 0L) {
            "Cannot write tag while $remainingRawPayloadBytes raw payload bytes remain"
        }
        val parent = currentFrameOrNull()
        if (parent != null) {
            if (parent.major in 2..3) {
                throw CborException("Indefinite string chunks cannot be tagged")
            }
            if (parent.major == 5 && !parent.inValue) {
                if (parent.explicitFieldMode) {
                    throw CborException("Expected writeFieldName or writeFieldId before map value in ${parent.pathAsString()}")
                }
                if (config.canonicalMode == CanonicalMode.NONE && !config.allowDuplicateMapKeys && !parent.capturingComplexKey) {
                    beginComplexKeyCapture(parent)
                }
            }
            if (!parent.indefinite && parent.remaining == 0L && pendingTagCount == 0 && !(parent.major == 5 && parent.inValue)) {
                throw CborException("Definite container is already full")
            }
        }
        if (deferredBignumTag != 0) {
            val outerTag = deferredBignumTag.toULong()
            deferredBignumTag = 0
            writeHeaderInline(6, outerTag, flush)
        }
        if (config.normalizeBignums && (tag == 2uL || tag == 3uL)) {
            deferredBignumTag = tag.toInt()
        } else {
            writeHeaderInline(6, tag, flush)
        }
        pendingTagCount++
    }

    private inline fun writeBooleanInline(
        value: Boolean,
        flush: () -> Unit,
    ) {
        prepareValueWrite(major = 7, indefinite = false)
        writeByteInline(if (value) 0xf5 else 0xf4, flush)
        completeValueWrite(flush)
    }

    private inline fun writeNullInline(flush: () -> Unit) {
        prepareValueWrite(major = 7, indefinite = false)
        writeByteInline(0xf6, flush)
        completeValueWrite(flush)
    }

    private inline fun writeUndefinedInline(flush: () -> Unit) {
        prepareValueWrite(major = 7, indefinite = false)
        writeByteInline(0xf7, flush)
        completeValueWrite(flush)
    }

    private inline fun writeSimpleValueInline(
        value: UByte,
        flush: () -> Unit,
    ) {
        val u = value.toInt()
        require(u !in 24..31) { "Simple values 24 through 31 are reserved" }
        prepareValueWrite(major = 7, indefinite = false)
        if (u <= 23) {
            writeByteInline(0xe0 or u, flush)
        } else {
            ensureSpaceInline(2, flush)
            buffer[pos++] = 0xf8.toByte()
            buffer[pos++] = u.toByte()
            bytesWritten += 2L
        }
        completeValueWrite(flush)
    }

    private fun isInsideMapKey(): Boolean {
        for (i in 0 until depth) {
            val f = framePool[i]
            if (f.major == 5 && !f.inValue) return true
        }
        return false
    }

    private fun shouldCanonicalizeNegativeZero(extraInMapKey: Boolean = false): Boolean =
        config.canonicalizeNegativeZero ||
            (config.canonicalMode != CanonicalMode.NONE && (extraInMapKey || isInsideMapKey()))

    private fun normalizeDoubleZeroIfConfigured(
        value: Double,
        extraInMapKey: Boolean = false,
    ): Double =
        if ((value.toRawBits() and Long.MAX_VALUE) == 0L && shouldCanonicalizeNegativeZero(extraInMapKey)) {
            Double.fromBits(0L)
        } else {
            value
        }

    private inline fun writeFloat16Inline(
        value: Double,
        flush: () -> Unit,
    ) {
        val effectiveValue = normalizeDoubleZeroIfConfigured(value)
        if (config.narrowFloats) {
            writeNarrowedFloatInline(effectiveValue, flush)
            return
        }
        val half = doubleToHalfBits(effectiveValue)
        if (config.canonicalMode != CanonicalMode.NONE && effectiveValue.isNaN() && (half and 0xffff) != 0x7e00) {
            throw CborException(
                "Non-canonical NaN encoding is not permitted in ${config.canonicalMode} mode; only 0xf97e00 is valid",
            )
        }
        prepareValueWrite(major = 7, indefinite = false)
        ensureSpaceInline(3, flush)
        buffer[pos++] = 0xf9.toByte()
        buffer[pos++] = ((half ushr 8) and 0xff).toByte()
        buffer[pos++] = (half and 0xff).toByte()
        bytesWritten += 3L
        completeValueWrite(flush)
    }

    private inline fun writeFloat32Inline(
        value: Float,
        flush: () -> Unit,
    ) {
        val rawBits = value.toRawBits()
        val effectiveBits =
            if ((rawBits and 0x7fffffff) == 0 && shouldCanonicalizeNegativeZero()) {
                0
            } else {
                rawBits
            }
        if (config.narrowFloats) {
            writeNarrowedFloatInline(singleBitsToDoublePreservingNaN(effectiveBits), flush)
            return
        }
        if (config.canonicalMode != CanonicalMode.NONE && value.isNaN()) {
            throw CborException(
                "Non-canonical NaN encoding is not permitted in ${config.canonicalMode} mode; only 0xf97e00 is valid",
            )
        }
        prepareValueWrite(major = 7, indefinite = false)
        writeHeaderWithFixedWidthInline(0xfa, effectiveBits.toUInt().toULong(), 4, flush)
        completeValueWrite(flush)
    }

    private inline fun writeFloat64Inline(
        value: Double,
        flush: () -> Unit,
    ) {
        val effectiveValue = normalizeDoubleZeroIfConfigured(value)
        if (config.narrowFloats) {
            writeNarrowedFloatInline(effectiveValue, flush)
            return
        }
        if (config.canonicalMode != CanonicalMode.NONE && value.isNaN()) {
            throw CborException(
                "Non-canonical NaN encoding is not permitted in ${config.canonicalMode} mode; only 0xf97e00 is valid",
            )
        }
        prepareValueWrite(major = 7, indefinite = false)
        writeHeaderWithFixedWidthInline(0xfb, effectiveValue.toRawBits().toULong(), 8, flush)
        completeValueWrite(flush)
    }

    private inline fun writeNarrowedFloatInline(
        value: Double,
        flush: () -> Unit,
    ) {
        val effectiveValue = normalizeDoubleZeroIfConfigured(value)
        if (config.canonicalMode != CanonicalMode.NONE &&
            effectiveValue.isNaN() &&
            !config.canonicalizeNaN &&
            effectiveValue.toRawBits() != 0x7ff8000000000000L
        ) {
            throw CborException(
                "Non-canonical NaN encoding is not permitted in ${config.canonicalMode} mode; only 0xf97e00 is valid",
            )
        }
        prepareValueWrite(major = 7, indefinite = false)
        writeNarrowedFloatBodyInline(effectiveValue, flush)
        completeValueWrite(flush)
    }

    private inline fun writeNarrowedFloatBodyInline(
        value: Double,
        flush: () -> Unit,
    ) {
        selectShortestFloat(
            value = value,
            canonicalizeNaN = config.canonicalizeNaN,
            canonicalMode = config.canonicalMode,
            onHalf = { half ->
                ensureSpaceInline(3, flush)
                buffer[pos++] = 0xf9.toByte()
                buffer[pos++] = ((half ushr 8) and 0xff).toByte()
                buffer[pos++] = (half and 0xff).toByte()
                bytesWritten += 3L
            },
            onSingle = { single ->
                writeHeaderWithFixedWidthInline(0xfa, single.toUInt().toULong(), 4, flush)
            },
            onDouble = { raw ->
                writeHeaderWithFixedWidthInline(0xfb, raw.toULong(), 8, flush)
            },
        )
    }

    // --- Tree encoding (suspend & pure-sync variants) ---

    private sealed interface WriteTask {
        data class Item(
            val item: CborDataItem,
            val inMapKey: Boolean,
        ) : WriteTask

        data object BreakByte : WriteTask

        class ArrayElements(
            val list: List<CborDataItem>,
            val inMapKey: Boolean,
            var index: Int = 0,
        ) : WriteTask

        class MapEntries(
            val entries: Iterator<Map.Entry<CborDataItem, CborDataItem>>,
            val inMapKey: Boolean,
        ) : WriteTask

        class MapEntryPairs(
            val pairs: List<Pair<CborDataItem, CborDataItem>>,
            val inMapKey: Boolean,
            var index: Int = 0,
        ) : WriteTask

        class CanonicalMapEntries(
            val sorted: List<Pair<ByteArray, CborDataItem>>,
            val inMapKey: Boolean,
            var index: Int = 0,
        ) : WriteTask
    }

    private fun containsStreamingFlow(root: CborDataItem): Boolean {
        val stack = ArrayDeque<CborDataItem>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            when (val cur = stack.removeLast()) {
                is CborByteString -> if (cur.streamingFlowOrNull() != null) return true
                is CborTextString -> if (cur.streamingFlowOrNull() != null) return true
                is CborArray -> {
                    if (cur.streamingFlowOrNull() != null) return true
                    val elems = cur.semanticItems()
                    for (i in elems.indices) stack.addLast(elems[i])
                }
                is CborMap -> {
                    if (cur.streamingFlowOrNull() != null) return true
                    val rawPairs = cur.internalEntryPairs()
                    if (rawPairs != null) {
                        for ((k, v) in rawPairs) {
                            stack.addLast(k)
                            stack.addLast(v)
                        }
                    } else {
                        for ((k, v) in cur.semanticItems()) {
                            stack.addLast(k)
                            stack.addLast(v)
                        }
                    }
                }
                else -> {}
            }
        }
        return false
    }

    private suspend fun writeTagChainSuspend(
        outerTag: CborTag?,
        retainSlices: Boolean,
    ) {
        writeTagChainInline(outerTag, retainSlices = retainSlices) { flushBufferSuspend() }
    }

    private suspend fun writeSegmentChunkedSuspend(segment: Any) {
        writeSegmentChunkedInline(segment as MemorySegment) { flushBufferSuspend() }
    }

    private suspend fun writeHeaderSuspend(
        major: Int,
        arg: ULong,
    ) {
        writeHeaderInline(major, arg) { flushBufferSuspend() }
    }

    private suspend fun emitSimpleValueItemSuspend(item: CborSimpleValue) {
        emitSimpleValueItemInline(item) { flushBufferSuspend() }
    }

    private suspend fun emitFloatItemSuspend(
        item: CborFloat,
        curInMapKey: Boolean,
    ) {
        emitFloatItemInline(item, curInMapKey) { flushBufferSuspend() }
    }

    private suspend fun emitNormalizedBignumItemSuspend(
        item: CborByteString,
        innerTag: CborTag,
    ) {
        emitNormalizedBignumItemInline(item, innerTag) { flushBufferSuspend() }
    }

    private suspend fun tryWriteDirectDataItemSuspend(
        item: CborDataItem,
        curInMapKey: Boolean,
    ): Boolean {
        if (!curInMapKey && tryWriteChannelRootItemNoFlush(item)) {
            return true
        }
        val negZeroBypass =
            if (config.retainParsedSlices &&
                config.canonicalMode == CanonicalMode.NONE &&
                config.canonicalizeNegativeZero &&
                item.hasRawWire &&
                !item.isRawSliceLocked &&
                (item is CborArray || item is CborMap)
            ) {
                CborDirectEncoder.collectNegativeZeroBypassMap(item)
            } else {
                null
            }
        if (tryWriteFullRawSliceSuspend(item, negZeroBypass)) {
            return true
        }
        if (config.normalizeBignums && item is CborByteString) {
            val innerTag = item.tag
            if (innerTag != null && (innerTag.ulongValue == 2uL || innerTag.ulongValue == 3uL)) {
                emitNormalizedBignumItemSuspend(item, innerTag)
                return true
            }
        }
        val isScalarOrDefiniteString =
            when (item) {
                is CborInteger, is CborSimpleValue, is CborFloat -> true
                is CborByteString -> !item.chunked
                is CborTextString -> !item.chunked
                else -> false
            }
        if (!isScalarOrDefiniteString) {
            return false
        }
        val retainSlices = config.retainParsedSlices && config.canonicalMode == CanonicalMode.NONE
        writeTagChainSuspend(item.tag, retainSlices = retainSlices)
        val rawBody = item.rawWireOrNull()
        val bypassForZero =
            (config.canonicalizeNegativeZero || (curInMapKey && config.canonicalMode != CanonicalMode.NONE)) &&
                item is CborFloat &&
                item.value.toRawBits() == Long.MIN_VALUE
        if (retainSlices && rawBody != null && !bypassForZero) {
            writeRawWireInline(rawBody) { flushBufferSuspend() }
            return true
        }
        when (item) {
            is CborInteger -> writeHeaderSuspend(item.majorType.value, item.ulongValue)
            is CborSimpleValue -> emitSimpleValueItemSuspend(item)
            is CborFloat -> emitFloatItemSuspend(item, curInMapKey)
            is CborByteString -> {
                val seg = item.longByteBuffer.contentSlice()
                writeHeaderSuspend(2, seg.byteSize().toULong())
                writeSegmentChunkedSuspend(seg)
            }
            is CborTextString -> {
                val seg = item.longByteBuffer.contentSlice()
                writeHeaderSuspend(3, seg.byteSize().toULong())
                writeSegmentChunkedSuspend(seg)
            }
            else -> return false
        }
        return true
    }

    private suspend fun writeDataItemTreeSuspend(
        root: CborDataItem,
        initialInMapKey: Boolean = isInsideMapKey(),
    ) {
        val retainSlicesOuter = config.retainParsedSlices && config.canonicalMode == CanonicalMode.NONE
        val negZeroBypass =
            if (retainSlicesOuter && config.canonicalizeNegativeZero && !root.isRawSliceLocked) {
                CborDirectEncoder.collectNegativeZeroBypassMap(root)
            } else {
                null
            }
        val stack = ArrayDeque<WriteTask>()
        stack.addLast(WriteTask.Item(root, initialInMapKey))

        while (stack.isNotEmpty()) {
            when (val task = stack.removeLast()) {
                is WriteTask.BreakByte -> writeByteInline(0xff) { flushBufferSuspend() }
                is WriteTask.ArrayElements -> {
                    if (task.index < task.list.size) {
                        val child = task.list[task.index++]
                        if (task.index < task.list.size) {
                            stack.addLast(task)
                        }
                        stack.addLast(WriteTask.Item(child, task.inMapKey))
                    }
                }
                is WriteTask.MapEntries -> {
                    if (task.entries.hasNext()) {
                        val entry = task.entries.next()
                        if (task.entries.hasNext()) {
                            stack.addLast(task)
                        }
                        stack.addLast(WriteTask.Item(entry.value, task.inMapKey))
                        stack.addLast(WriteTask.Item(entry.key, true))
                    }
                }
                is WriteTask.MapEntryPairs -> {
                    if (task.index < task.pairs.size) {
                        val (keyItem, valueItem) = task.pairs[task.index++]
                        if (task.index < task.pairs.size) {
                            stack.addLast(task)
                        }
                        stack.addLast(WriteTask.Item(valueItem, task.inMapKey))
                        stack.addLast(WriteTask.Item(keyItem, true))
                    }
                }
                is WriteTask.CanonicalMapEntries -> {
                    if (task.index < task.sorted.size) {
                        val (keyBytes, valueItem) = task.sorted[task.index++]
                        if (task.index < task.sorted.size) {
                            stack.addLast(task)
                        }
                        stack.addLast(WriteTask.Item(valueItem, task.inMapKey))
                        writeRawBytesInline(keyBytes, 0, keyBytes.size) { flushBufferSuspend() }
                    }
                }
                is WriteTask.Item -> {
                    val item = task.item
                    val curInMapKey = task.inMapKey
                    if (tryWriteFullRawSliceSuspend(item, negZeroBypass)) {
                        continue
                    }

                    if (config.normalizeBignums && item is CborByteString) {
                        val innerTag = item.tag
                        if (innerTag != null && (innerTag.ulongValue == 2uL || innerTag.ulongValue == 3uL)) {
                            emitNormalizedBignumItemInline(item, innerTag) { flushBufferSuspend() }
                            continue
                        }
                    }

                    val retainSlices = config.retainParsedSlices && config.canonicalMode == CanonicalMode.NONE
                    writeTagChainInline(item.tag, retainSlices = retainSlices) { flushBufferSuspend() }

                    if (retainSlices && item.hasRawWire && !shouldBypassRetainedSliceForZero(item, negZeroBypass)) {
                        writeRawWireInline(item.rawWireOrNull()!!) { flushBufferSuspend() }
                        continue
                    }

                    when (item) {
                        is CborInteger -> writeHeaderInline(item.majorType.value, item.ulongValue) { flushBufferSuspend() }
                        is CborByteString -> emitByteStringTreeSuspend(item)
                        is CborTextString -> emitTextStringTreeSuspend(item)
                        is CborArray -> emitArrayTreeSuspend(item, curInMapKey, stack)
                        is CborMap -> emitMapTreeSuspend(item, curInMapKey, stack)
                        is CborSimpleValue -> emitSimpleValueItemInline(item) { flushBufferSuspend() }
                        is CborFloat -> emitFloatItemInline(item, curInMapKey) { flushBufferSuspend() }
                    }
                }
            }
        }
    }

    private suspend fun emitByteStringTreeSuspend(item: CborByteString) {
        if (item.chunked && !config.definiteLengthsOnly) {
            writeByteInline(0x5f) { flushBufferSuspend() }
            val streamingFlow = item.streamingFlowOrNull()
            if (streamingFlow != null) {
                streamingFlow.collect { chunk ->
                    if (chunk.chunked || chunk.tag != null) {
                        throw CborException("Byte string chunks must be untagged and definite")
                    }
                    if (config.retainParsedSlices && config.canonicalMode == CanonicalMode.NONE && chunk.hasRawWire) {
                        writeRawWireInline(chunk.rawWireOrNull()!!) { flushBufferSuspend() }
                    } else {
                        val seg = chunk.longByteBuffer.contentSlice()
                        writeHeaderInline(2, seg.byteSize().toULong()) { flushBufferSuspend() }
                        writeSegmentChunkedInline(seg) { flushBufferSuspend() }
                    }
                }
            } else {
                for (chunk in item.previewChunks()) {
                    if (chunk.chunked || chunk.tag != null) {
                        throw CborException("Byte string chunks must be untagged and definite")
                    }
                    if (config.retainParsedSlices && config.canonicalMode == CanonicalMode.NONE && chunk.hasRawWire) {
                        writeRawWireInline(chunk.rawWireOrNull()!!) { flushBufferSuspend() }
                    } else {
                        val seg = chunk.longByteBuffer.contentSlice()
                        writeHeaderInline(2, seg.byteSize().toULong()) { flushBufferSuspend() }
                        writeSegmentChunkedInline(seg) { flushBufferSuspend() }
                    }
                }
            }
            writeByteInline(0xff) { flushBufferSuspend() }
        } else if (item.chunked) {
            val segs = item.previewSegments().toList()
            var total = 0L
            for (seg in segs) total += seg.byteSize()
            writeHeaderInline(2, total.toULong()) { flushBufferSuspend() }
            for (seg in segs) writeSegmentChunkedInline(seg) { flushBufferSuspend() }
        } else {
            val seg = item.longByteBuffer.contentSlice()
            writeHeaderInline(2, seg.byteSize().toULong()) { flushBufferSuspend() }
            writeSegmentChunkedInline(seg) { flushBufferSuspend() }
        }
    }

    private suspend fun emitTextStringTreeSuspend(item: CborTextString) {
        if (item.chunked && !config.definiteLengthsOnly) {
            writeByteInline(0x7f) { flushBufferSuspend() }
            val streamingFlow = item.streamingFlowOrNull()
            if (streamingFlow != null) {
                streamingFlow.collect { chunk ->
                    if (chunk.chunked || chunk.tag != null) {
                        throw CborException("Text string chunks must be untagged and definite")
                    }
                    val seg = chunk.longByteBuffer.contentSlice()
                    writeHeaderInline(3, seg.byteSize().toULong()) { flushBufferSuspend() }
                    writeSegmentChunkedInline(seg) { flushBufferSuspend() }
                }
            } else {
                for (chunk in item.previewChunks()) {
                    if (chunk.chunked || chunk.tag != null) {
                        throw CborException("Text string chunks must be untagged and definite")
                    }
                    val seg = chunk.longByteBuffer.contentSlice()
                    writeHeaderInline(3, seg.byteSize().toULong()) { flushBufferSuspend() }
                    writeSegmentChunkedInline(seg) { flushBufferSuspend() }
                }
            }
            writeByteInline(0xff) { flushBufferSuspend() }
        } else if (item.chunked) {
            val text = item.value
            writeHeaderInline(3, utf8ByteLength(text).toULong()) { flushBufferSuspend() }
            writeUtf8ChunkedInline(text) { flushBufferSuspend() }
        } else {
            val seg = item.longByteBuffer.contentSlice()
            writeHeaderInline(3, seg.byteSize().toULong()) { flushBufferSuspend() }
            writeSegmentChunkedInline(seg) { flushBufferSuspend() }
        }
    }

    private fun shouldBypassRetainedSliceForZero(
        item: CborDataItem,
        negZeroBypass: java.util.IdentityHashMap<CborDataItem, Boolean>?,
    ): Boolean =
        CborDirectEncoder.shouldBypassSliceForNegZero(item, config.canonicalizeNegativeZero, negZeroBypass)

    private suspend fun tryWriteFullRawSliceSuspend(
        item: CborDataItem,
        negZeroBypass: java.util.IdentityHashMap<CborDataItem, Boolean>?,
    ): Boolean {
        if (!item.hasRawWire) return false
        if (item.isRawSliceLocked && hasCompleteRawChain(item)) {
            writeTagChainInline(item.tag, retainSlices = true) { flushBufferSuspend() }
            writeRawWireInline(item.rawWireOrNull()!!) { flushBufferSuspend() }
            return true
        }
        val retainSlices = config.retainParsedSlices && config.canonicalMode == CanonicalMode.NONE
        if (retainSlices && hasCompleteRawChain(item) && !shouldBypassRetainedSliceForZero(item, negZeroBypass)) {
            writeTagChainInline(item.tag, retainSlices = true) { flushBufferSuspend() }
            writeRawWireInline(item.rawWireOrNull()!!) { flushBufferSuspend() }
            return true
        }
        return false
    }

    private fun tryWriteFullRawSliceSync(
        item: CborDataItem,
        negZeroBypass: java.util.IdentityHashMap<CborDataItem, Boolean>?,
    ): Boolean {
        if (!item.hasRawWire) return false
        if (item.isRawSliceLocked && hasCompleteRawChain(item)) {
            writeTagChainInline(item.tag, retainSlices = true) { flushBufferSync() }
            writeRawWireInline(item.rawWireOrNull()!!) { flushBufferSync() }
            return true
        }
        val retainSlices = config.retainParsedSlices && config.canonicalMode == CanonicalMode.NONE
        if (retainSlices && hasCompleteRawChain(item) && !shouldBypassRetainedSliceForZero(item, negZeroBypass)) {
            writeTagChainInline(item.tag, retainSlices = true) { flushBufferSync() }
            writeRawWireInline(item.rawWireOrNull()!!) { flushBufferSync() }
            return true
        }
        return false
    }

    private suspend fun emitArrayTreeSuspend(
        item: CborArray,
        curInMapKey: Boolean,
        stack: ArrayDeque<WriteTask>,
    ) {
        val allowIndefinite = !config.definiteLengthsOnly || item.preserveIndefiniteFraming
        val streamingFlow = if (allowIndefinite) item.streamingFlowOrNull() else null
        if (streamingFlow != null) {
            emitStreamingArraySuspend(streamingFlow, curInMapKey)
        } else {
            pushArrayTasksSuspend(item, curInMapKey, stack)
        }
    }

    private suspend fun emitMapTreeSuspend(
        item: CborMap,
        curInMapKey: Boolean,
        stack: ArrayDeque<WriteTask>,
    ) {
        val streamingFlow =
            if (config.canonicalMode == CanonicalMode.NONE && !config.definiteLengthsOnly) {
                item.streamingFlowOrNull()
            } else {
                null
            }
        if (streamingFlow != null) {
            emitStreamingMapSuspend(streamingFlow, curInMapKey)
        } else {
            pushMapTasksSuspend(item, curInMapKey, stack)
        }
    }

    private suspend fun emitStreamingArraySuspend(
        streamingFlow: Flow<CborDataItem>,
        curInMapKey: Boolean,
    ) {
        writeByteInline(0x9f) { flushBufferSuspend() }
        streamingFlow.collect { child -> writeDataItemTreeSuspend(child, curInMapKey) }
        writeByteInline(0xff) { flushBufferSuspend() }
    }

    private suspend fun emitStreamingMapSuspend(
        streamingFlow: Flow<Pair<CborDataItem, CborDataItem>>,
        curInMapKey: Boolean,
    ) {
        writeByteInline(0xbf) { flushBufferSuspend() }
        val seenFlowKeys = if (config.allowDuplicateMapKeys) null else HashSet<CborDataItem>()
        streamingFlow.collect { (k, v) ->
            if (seenFlowKeys != null) {
                val checkKey =
                    if (!k.isRawSliceLocked && config.normalizeBignums && k is CborByteString &&
                        k.tag != null && (k.tag.ulongValue == 2uL || k.tag.ulongValue == 3uL)
                    ) {
                        normalizeBignumItemForKey(k)
                    } else {
                        k
                    }
                if (!seenFlowKeys.add(checkKey)) {
                    throw CborException("Duplicate map key ${previewCborItem(checkKey)}")
                }
            }
            writeDataItemTreeSuspend(k, true)
            writeDataItemTreeSuspend(v, curInMapKey)
        }
        writeByteInline(0xff) { flushBufferSuspend() }
    }

    private fun writeDataItemTreeSync(root: CborDataItem) {
        val retainSlicesOuter = config.retainParsedSlices && config.canonicalMode == CanonicalMode.NONE
        val negZeroBypass =
            if (retainSlicesOuter && config.canonicalizeNegativeZero && !root.isRawSliceLocked) {
                CborDirectEncoder.collectNegativeZeroBypassMap(root)
            } else {
                null
            }
        val stack = ArrayDeque<WriteTask>()
        stack.addLast(WriteTask.Item(root, isInsideMapKey()))

        while (stack.isNotEmpty()) {
            when (val task = stack.removeLast()) {
                is WriteTask.BreakByte -> writeByteInline(0xff) { flushBufferSync() }
                is WriteTask.ArrayElements -> {
                    if (task.index < task.list.size) {
                        val child = task.list[task.index++]
                        if (task.index < task.list.size) {
                            stack.addLast(task)
                        }
                        stack.addLast(WriteTask.Item(child, task.inMapKey))
                    }
                }
                is WriteTask.MapEntries -> {
                    if (task.entries.hasNext()) {
                        val entry = task.entries.next()
                        if (task.entries.hasNext()) {
                            stack.addLast(task)
                        }
                        stack.addLast(WriteTask.Item(entry.value, task.inMapKey))
                        stack.addLast(WriteTask.Item(entry.key, true))
                    }
                }
                is WriteTask.MapEntryPairs -> {
                    if (task.index < task.pairs.size) {
                        val (k, v) = task.pairs[task.index++]
                        if (task.index < task.pairs.size) {
                            stack.addLast(task)
                        }
                        stack.addLast(WriteTask.Item(v, task.inMapKey))
                        stack.addLast(WriteTask.Item(k, true))
                    }
                }
                is WriteTask.CanonicalMapEntries -> {
                    if (task.index < task.sorted.size) {
                        val (keyBytes, valueItem) = task.sorted[task.index++]
                        if (task.index < task.sorted.size) {
                            stack.addLast(task)
                        }
                        stack.addLast(WriteTask.Item(valueItem, task.inMapKey))
                        writeRawBytesInline(keyBytes, 0, keyBytes.size) { flushBufferSync() }
                    }
                }
                is WriteTask.Item -> {
                    val item = task.item
                    val curInMapKey = task.inMapKey
                    if (tryWriteFullRawSliceSync(item, negZeroBypass)) {
                        continue
                    }

                    if (config.normalizeBignums && item is CborByteString) {
                        val innerTag = item.tag
                        if (innerTag != null && (innerTag.ulongValue == 2uL || innerTag.ulongValue == 3uL)) {
                            emitNormalizedBignumItemInline(item, innerTag) { flushBufferSync() }
                            continue
                        }
                    }

                    val retainSlices = config.retainParsedSlices && config.canonicalMode == CanonicalMode.NONE
                    writeTagChainInline(item.tag, retainSlices = retainSlices) { flushBufferSync() }

                    if (retainSlices && item.hasRawWire && !shouldBypassRetainedSliceForZero(item, negZeroBypass)) {
                        writeRawWireInline(item.rawWireOrNull()!!) { flushBufferSync() }
                        continue
                    }

                    when (item) {
                        is CborInteger -> writeHeaderInline(item.majorType.value, item.ulongValue) { flushBufferSync() }
                        is CborByteString -> {
                            if (item.chunked && !config.definiteLengthsOnly) {
                                writeByteInline(0x5f) { flushBufferSync() }
                                for (chunk in item.previewChunks()) {
                                    if (chunk.chunked || chunk.tag != null) {
                                        throw CborException("Byte string chunks must be untagged and definite")
                                    }
                                    if (config.retainParsedSlices && chunk.hasRawWire) {
                                        writeRawWireInline(chunk.rawWireOrNull()!!) { flushBufferSync() }
                                    } else {
                                        val seg = chunk.longByteBuffer.contentSlice()
                                        writeHeaderInline(2, seg.byteSize().toULong()) { flushBufferSync() }
                                        writeSegmentChunkedInline(seg) { flushBufferSync() }
                                    }
                                }
                                writeByteInline(0xff) { flushBufferSync() }
                            } else if (item.chunked) {
                                val segs = item.previewSegments().toList()
                                var total = 0L
                                for (seg in segs) total += seg.byteSize()
                                writeHeaderInline(2, total.toULong()) { flushBufferSync() }
                                for (seg in segs) writeSegmentChunkedInline(seg) { flushBufferSync() }
                            } else {
                                val seg = item.longByteBuffer.contentSlice()
                                writeHeaderInline(2, seg.byteSize().toULong()) { flushBufferSync() }
                                writeSegmentChunkedInline(seg) { flushBufferSync() }
                            }
                        }
                        is CborTextString -> {
                            if (item.chunked && !config.definiteLengthsOnly) {
                                writeByteInline(0x7f) { flushBufferSync() }
                                for (chunk in item.previewChunks()) {
                                    if (chunk.chunked || chunk.tag != null) {
                                        throw CborException("Text string chunks must be untagged and definite")
                                    }
                                    val seg = chunk.longByteBuffer.contentSlice()
                                    writeHeaderInline(3, seg.byteSize().toULong()) { flushBufferSync() }
                                    writeSegmentChunkedInline(seg) { flushBufferSync() }
                                }
                                writeByteInline(0xff) { flushBufferSync() }
                            } else if (item.chunked) {
                                val text = item.value
                                writeHeaderInline(3, utf8ByteLength(text).toULong()) { flushBufferSync() }
                                writeUtf8ChunkedInline(text) { flushBufferSync() }
                            } else {
                                val seg = item.longByteBuffer.contentSlice()
                                writeHeaderInline(3, seg.byteSize().toULong()) { flushBufferSync() }
                                writeSegmentChunkedInline(seg) { flushBufferSync() }
                            }
                        }
                        is CborArray -> pushArrayTasksSync(item, curInMapKey, stack)
                        is CborMap -> pushMapTasksSync(item, curInMapKey, stack)
                        is CborSimpleValue -> emitSimpleValueItemInline(item) { flushBufferSync() }
                        is CborFloat -> emitFloatItemInline(item, curInMapKey) { flushBufferSync() }
                    }
                }
            }
        }
    }

    private inline fun emitNormalizedBignumItemInline(
        item: CborByteString,
        innerTag: CborTag,
        flush: () -> Unit,
    ) {
        val rawMag = CborBignum.extractByteStringBytes(item)
        var firstNonZero = 0
        while (firstNonZero < rawMag.size && rawMag[firstNonZero] == 0.toByte()) {
            firstNonZero++
        }
        val minLen = rawMag.size - firstNonZero
        val negative = innerTag.ulongValue == 3uL
        writeTagChainInline(innerTag.tag, retainSlices = config.retainParsedSlices, flush = flush)
        if (minLen <= 8) {
            var u = 0uL
            for (i in firstNonZero until rawMag.size) {
                u = (u shl 8) or (rawMag[i].toInt() and 0xff).toULong()
            }
            writeHeaderInline(if (negative) 1 else 0, u, flush)
        } else {
            writeHeaderInline(6, innerTag.ulongValue, flush)
            writeHeaderInline(2, minLen.toULong(), flush)
            writeRawBytesInline(rawMag, firstNonZero, minLen, flush)
        }
    }

    private suspend fun pushArrayTasksSuspend(
        item: CborArray,
        inMapKey: Boolean,
        stack: ArrayDeque<WriteTask>,
    ) {
        pushArrayTasksInline(item, inMapKey, stack) { flushBufferSuspend() }
    }

    private fun pushArrayTasksSync(
        item: CborArray,
        inMapKey: Boolean,
        stack: ArrayDeque<WriteTask>,
    ) {
        pushArrayTasksInline(item, inMapKey, stack) { flushBufferSync() }
    }

    private inline fun pushArrayTasksInline(
        item: CborArray,
        inMapKey: Boolean,
        stack: ArrayDeque<WriteTask>,
        flush: () -> Unit,
    ) {
        item.semanticItems()
        val elements = item.rawItems
        if (item.chunked && (!config.definiteLengthsOnly || item.preserveIndefiniteFraming)) {
            writeByteInline(0x9f, flush)
            stack.addLast(WriteTask.BreakByte)
            if (elements.isNotEmpty()) {
                stack.addLast(WriteTask.ArrayElements(elements, inMapKey, 0))
            }
        } else {
            writeHeaderInline(4, elements.size.toULong(), flush)
            if (elements.isNotEmpty()) {
                stack.addLast(WriteTask.ArrayElements(elements, inMapKey, 0))
            }
        }
    }

    private suspend fun pushMapTasksSuspend(
        item: CborMap,
        inMapKey: Boolean,
        stack: ArrayDeque<WriteTask>,
    ) {
        pushMapTasksInline(item, inMapKey, stack) { flushBufferSuspend() }
    }

    private fun pushMapTasksSync(
        item: CborMap,
        inMapKey: Boolean,
        stack: ArrayDeque<WriteTask>,
    ) {
        pushMapTasksInline(item, inMapKey, stack) { flushBufferSync() }
    }

    private fun buildCanonicalMapEntries(item: CborMap): ArrayList<Pair<ByteArray, CborDataItem>> {
        val entryPairs = item.entryPairs
        val encodedEntries = ArrayList<Pair<ByteArray, CborDataItem>>(entryPairs.size)
        for ((k, v) in entryPairs) {
            val keyOut = ByteArrayOutputStream(32)
            writeConfiguredItem(keyOut, k, config, inMapKey = true)
            encodedEntries.add(keyOut.toByteArray() to v)
        }
        if (item.preserveEntryOrder) {
            if (!config.allowDuplicateMapKeys && encodedEntries.size > 1) {
                val seen = HashSet<java.nio.ByteBuffer>(encodedEntries.size * 2)
                for ((keyBytes, _) in encodedEntries) {
                    if (!seen.add(java.nio.ByteBuffer.wrap(keyBytes))) {
                        throw CborException("Duplicate canonical map key produced during deterministic normalization")
                    }
                }
            }
        } else {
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
        }
        return encodedEntries
    }

    private inline fun pushMapTasksInline(
        item: CborMap,
        inMapKey: Boolean,
        stack: ArrayDeque<WriteTask>,
        flush: () -> Unit,
    ) {
        val rawPairs = item.internalEntryPairs()
        if (config.canonicalMode == CanonicalMode.NONE) {
            if (rawPairs != null) {
                if (!config.allowDuplicateMapKeys) {
                    validatePlainMapPairUniqueKeys(rawPairs, config.normalizeBignums)
                }
                if (item.chunked && !config.definiteLengthsOnly) {
                    writeByteInline(0xbf, flush)
                    stack.addLast(WriteTask.BreakByte)
                    if (rawPairs.isNotEmpty()) {
                        stack.addLast(WriteTask.MapEntryPairs(rawPairs, inMapKey, 0))
                    }
                } else {
                    writeHeaderInline(5, rawPairs.size.toULong(), flush)
                    if (rawPairs.isNotEmpty()) {
                        stack.addLast(WriteTask.MapEntryPairs(rawPairs, inMapKey, 0))
                    }
                }
            } else {
                item.semanticItems()
                val entries = item.rawItems
                if (!config.allowDuplicateMapKeys) {
                    validatePlainMapUniqueKeys(entries, config.normalizeBignums)
                }
                if (item.chunked && !config.definiteLengthsOnly) {
                    writeByteInline(0xbf, flush)
                    stack.addLast(WriteTask.BreakByte)
                    if (entries.isNotEmpty()) {
                        stack.addLast(WriteTask.MapEntries(entries.entries.iterator(), inMapKey))
                    }
                } else {
                    writeHeaderInline(5, entries.size.toULong(), flush)
                    if (entries.isNotEmpty()) {
                        stack.addLast(WriteTask.MapEntries(entries.entries.iterator(), inMapKey))
                    }
                }
            }
        } else {
            val encodedEntries = buildCanonicalMapEntries(item)
            writeHeaderInline(5, encodedEntries.size.toULong(), flush)
            if (encodedEntries.isNotEmpty()) {
                stack.addLast(WriteTask.CanonicalMapEntries(encodedEntries, inMapKey, 0))
            }
        }
    }

    private inline fun emitSimpleValueItemInline(
        item: CborSimpleValue,
        flush: () -> Unit,
    ) {
        if (item.cborSimpleValueType == CborSimpleValueType.RESERVED) {
            throw CborException("Reserved simple value type")
        }
        val u = item.unsignedValue.toInt()
        if (u <= 23) {
            writeByteInline(0xe0 or u, flush)
        } else {
            ensureSpaceInline(2, flush)
            buffer[pos++] = 0xf8.toByte()
            buffer[pos++] = u.toByte()
            bytesWritten += 2L
        }
    }

    private inline fun emitFloatItemInline(
        item: CborFloat,
        inMapKey: Boolean,
        flush: () -> Unit,
    ) {
        val effectiveValue = normalizeDoubleZeroIfConfigured(item.value, extraInMapKey = inMapKey)
        if (config.narrowFloats) {
            writeNarrowedFloatBodyInline(effectiveValue, flush)
        } else {
            if (config.canonicalMode != CanonicalMode.NONE && item.value.isNaN()) {
                if (item.type != CborOtherType.IEEE_754_HALF_PRECISION_FLOAT ||
                    (doubleToHalfBits(item.value) and 0xffff) != 0x7e00
                ) {
                    throw CborException(
                        "Non-canonical NaN encoding is not permitted in ${config.canonicalMode} mode; only 0xf97e00 is valid",
                    )
                }
            }
            when (item.type) {
                CborOtherType.IEEE_754_HALF_PRECISION_FLOAT -> {
                    val half = doubleToHalfBits(effectiveValue)
                    ensureSpaceInline(3, flush)
                    buffer[pos++] = 0xf9.toByte()
                    buffer[pos++] = ((half ushr 8) and 0xff).toByte()
                    buffer[pos++] = (half and 0xff).toByte()
                    bytesWritten += 3L
                }
                CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT -> {
                    val bits = floatBitsPreservingNaN(effectiveValue)
                    writeHeaderWithFixedWidthInline(0xfa, bits.toUInt().toULong(), 4, flush)
                }
                else -> {
                    writeHeaderWithFixedWidthInline(0xfb, effectiveValue.toRawBits().toULong(), 8, flush)
                }
            }
        }
    }

    private fun hasCompleteRawChain(item: CborDataItem): Boolean {
        if (!item.hasRawWire) return false
        var cur = item.tag
        while (cur != null) {
            if (!cur.hasRawWire) return false
            cur = cur.tag
        }
        return true
    }

    private inline fun writeRawWireInline(
        rawWire: Any,
        flush: () -> Unit,
    ) {
        when (rawWire) {
            is MemorySegment -> writeSegmentChunkedInline(rawWire, flush)
            is MultiSlabSlice -> {
                for (seg in rawWire.segments) {
                    writeSegmentChunkedInline(seg, flush)
                }
            }
        }
    }

    private inline fun writeTagChainInline(
        tag: CborTag?,
        retainSlices: Boolean,
        flush: () -> Unit,
    ) {
        if (tag == null) return
        if (tag.tag == null) {
            if (retainSlices && tag.hasRawWire) {
                writeRawWireInline(tag.rawWireOrNull()!!, flush)
            } else {
                writeHeaderInline(6, tag.ulongValue, flush)
            }
            return
        }
        val chain = ArrayList<CborTag>(2)
        var cur = tag
        while (cur != null) {
            chain.add(cur)
            cur = cur.tag
        }
        for (i in chain.lastIndex downTo 0) {
            val t = chain[i]
            if (retainSlices && t.hasRawWire) {
                writeRawWireInline(t.rawWireOrNull()!!, flush)
            } else {
                writeHeaderInline(6, t.ulongValue, flush)
            }
        }
    }

    private inline fun resolveDeferredBignumForDataItem(
        item: CborDataItem,
        flush: () -> Unit,
    ): CborDataItem {
        if (deferredBignumTag == 0) return item
        val bTag = deferredBignumTag
        if (item.tag != null) {
            deferredBignumTag = 0
            writeHeaderInline(6, bTag.toULong(), flush)
            return item
        }
        if (item !is CborByteString) {
            deferredBignumTag = 0
            throw CborException("Bignum tag $bTag requires a byte string payload, got ${item.majorType}")
        }
        deferredBignumTag = 0
        pendingTagCount--
        return CborTags.copyDataItemWithTag(item, CborTag(bTag.toULong()))
    }

    private fun appendDataItemToIndefiniteBignumSpool(
        parent: CborWriteContext,
        item: CborDataItem,
    ) {
        checkNotClosed()
        check(remainingRawPayloadBytes == 0L) {
            "Cannot write new CBOR item while $remainingRawPayloadBytes raw payload bytes remain"
        }
        val itemIndef =
            item is CborByteString && item.chunked &&
                (!config.definiteLengthsOnly || ((config.retainParsedSlices || item.isRawSliceLocked) && item.hasRawWire))
        if (item !is CborByteString || itemIndef || item.tag != null || pendingTagCount > 0) {
            throw CborException("Indefinite byte string chunks must be untagged definite strings of the same type")
        }
        val bytes = CborBignum.extractByteStringBytes(item)
        if (bytes.isNotEmpty()) {
            parent.bignumIndefSpool!!.write(bytes)
        }
        parent.completedCount++
    }

    // --- State validation & frame management ---

    private fun currentFrameOrNull(): CborWriteContext? = if (depth == 0) null else framePool[depth - 1]

    private fun pushFrame(
        major: Int,
        indefinite: Boolean,
        size: Long,
        useCanonicalSpool: Boolean,
    ): CborWriteContext {
        val idx = depth
        val frame =
            if (idx < framePool.size) {
                framePool[idx]
            } else {
                val parentCtx = if (idx == 0) rootContext else framePool[idx - 1]
                CborWriteContext.create(parent = parentCtx, nestingDepth = idx + 1).also { framePool.add(it) }
            }
        frame.reset(major = major, indefinite = indefinite, size = size, useCanonicalSpool = useCanonicalSpool)
        depth = idx + 1
        return frame
    }

    private fun popFrame() {
        depth--
    }

    private fun refreshActiveSpoolBuffer() {
        for (i in depth - 1 downTo 0) {
            val f = framePool[i]
            if (f.major == 5 && config.canonicalMode != CanonicalMode.NONE && (f.indefinite || f.declaredLength > 0L)) {
                val sp = f.canonicalSpool!!
                activeSpoolBuffer = if (!f.inValue) sp.keyBuf else sp.valBuf
                return
            }
        }
        activeSpoolBuffer = null
    }

    private fun beginComplexKeyCapture(frame: CborWriteContext) {
        frame.capturingComplexKey = true
        val spool = frame.complexKeySpool ?: ByteArrayOutputStream(32).also { frame.complexKeySpool = it }
        spool.reset()
        setCaptureOffset(frame.nestingDepth - 1, pos)
        activeComplexKeyCaptures++
    }

    private fun getCaptureOffset(frameIdx: Int): Int {
        if (frameIdx < frameCaptureOffsets.size) return frameCaptureOffsets[frameIdx]
        return extraCaptureOffsets?.getOrNull(frameIdx - frameCaptureOffsets.size) ?: 0
    }

    private fun setCaptureOffset(
        frameIdx: Int,
        offsetValue: Int,
    ) {
        if (frameIdx < frameCaptureOffsets.size) {
            frameCaptureOffsets[frameIdx] = offsetValue
            return
        }
        val extraIdx = frameIdx - frameCaptureOffsets.size
        var extra = extraCaptureOffsets
        if (extra == null || extraIdx >= extra.size) {
            val nextLen = maxOf(64, (extraIdx + 1) * 2)
            extra = extra?.copyOf(nextLen) ?: IntArray(nextLen)
            extraCaptureOffsets = extra
        }
        extra[extraIdx] = offsetValue
    }

    private fun captureBufferToActiveComplexKeys(limitPos: Int) {
        for (i in 0 until depth) {
            val f = framePool[i]
            if (f.capturingComplexKey) {
                val startOff = getCaptureOffset(i)
                if (limitPos > startOff) {
                    f.complexKeySpool!!.write(buffer, startOff, limitPos - startOff)
                }
                setCaptureOffset(i, 0)
            }
        }
    }

    private fun prepareValueWrite(
        major: Int,
        indefinite: Boolean,
        hasItemTag: Boolean = false,
        keyKind: Int = KEY_COMPLEX,
        rawKeyString: String? = null,
        rawKeyUArg: ULong = 0uL,
        rawKeyItem: CborDataItem? = null,
    ) {
        checkNotClosed()
        check(remainingRawPayloadBytes == 0L) {
            "Cannot write new CBOR item while $remainingRawPayloadBytes raw payload bytes remain"
        }
        if (deferredBignumTag != 0) {
            val badTag = deferredBignumTag
            deferredBignumTag = 0
            throw CborException("Bignum tag $badTag requires a byte string payload")
        }
        val parent = currentFrameOrNull()
        if (parent != null) {
            if (parent.major in 2..3 && (major != parent.major || indefinite || pendingTagCount > 0 || hasItemTag)) {
                throw CborException(
                    "Indefinite ${if (parent.major == 2) "byte" else "text"} string chunks must be untagged definite strings of the same type",
                )
            }
            if (!parent.indefinite && parent.remaining == 0L && !(parent.major == 5 && parent.inValue)) {
                throw CborException("Definite container has already received all declared items")
            }
            if (parent.major == 5 && !parent.inValue) {
                if (parent.explicitFieldMode) {
                    throw CborException("Expected writeFieldName or writeFieldId before writing map value in ${parent.pathAsString()}")
                }
                if (config.canonicalMode == CanonicalMode.NONE && !config.allowDuplicateMapKeys && !parent.capturingComplexKey) {
                    when (keyKind) {
                        KEY_UNTAGGED_STRING -> parent.recordStringKey(rawKeyString!!)
                        KEY_UNTAGGED_INT -> parent.recordIntKey(major, rawKeyUArg)
                        KEY_DATA_ITEM -> parent.recordDataItemKey(rawKeyItem!!)
                        else -> beginComplexKeyCapture(parent)
                    }
                } else if (config.canonicalMode == CanonicalMode.NONE && config.allowDuplicateMapKeys) {
                    when (keyKind) {
                        KEY_UNTAGGED_STRING -> parent.setStringKeyMetadataOnly(rawKeyString!!)
                        KEY_UNTAGGED_INT -> parent.setIntKeyMetadataOnly(major, rawKeyUArg)
                        KEY_DATA_ITEM -> parent.setDataItemKeyMetadataOnly(rawKeyItem!!)
                        else -> {}
                    }
                }
            }
        }
        pendingTagCount = 0
    }

    private fun prepareValueWriteForItem(item: CborDataItem) {
        val major = item.majorType.value
        val retainsRaw = (config.retainParsedSlices || item.isRawSliceLocked) && item.hasRawWire
        val indef =
            when (item) {
                is CborByteString -> item.chunked && (retainsRaw || !config.definiteLengthsOnly)
                is CborTextString -> item.chunked && (retainsRaw || !config.definiteLengthsOnly)
                is CborArray -> item.chunked && (retainsRaw || !config.definiteLengthsOnly || item.preserveIndefiniteFraming)
                is CborMap -> item.chunked && (retainsRaw || (!config.definiteLengthsOnly && config.canonicalMode == CanonicalMode.NONE))
                else -> false
            }
        val normalizedKeyItem =
            if (!item.isRawSliceLocked && pendingTagCount == 0 && config.normalizeBignums && item is CborByteString &&
                item.tag != null && (item.tag.ulongValue == 2uL || item.tag.ulongValue == 3uL)
            ) {
                normalizeBignumItemForKey(item)
            } else {
                item
            }
        prepareValueWrite(
            major = major,
            indefinite = indef,
            hasItemTag = item.tag != null,
            keyKind = if (pendingTagCount == 0) KEY_DATA_ITEM else KEY_COMPLEX,
            rawKeyItem = normalizedKeyItem,
        )
    }

    private fun normalizeBignumItemForKey(item: CborByteString): CborDataItem {
        val innerTag = item.tag ?: return item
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

    private inline fun completeValueWrite(flush: () -> Unit) {
        val parent = currentFrameOrNull() ?: return
        when (parent.major) {
            2, 3 -> parent.completedCount++
            4 -> {
                parent.completedCount++
                if (!parent.indefinite) parent.remaining--
            }
            5 -> {
                if (!parent.inValue) {
                    if (parent.capturingComplexKey) {
                        val frameIdx = parent.nestingDepth - 1
                        val startOff = getCaptureOffset(frameIdx)
                        if (pos > startOff) {
                            parent.complexKeySpool!!.write(buffer, startOff, pos - startOff)
                        }
                        parent.capturingComplexKey = false
                        activeComplexKeyCaptures--
                        val keyBytes = parent.complexKeySpool!!.toByteArray()
                        parent.complexKeySpool?.reset()
                        val keyItem = Cbor.decodeFull(keyBytes)
                        parent.recordDataItemKey(keyItem)
                    }
                    if (config.canonicalMode != CanonicalMode.NONE && (parent.indefinite || parent.declaredLength > 0L)) {
                        flush()
                        parent.canonicalSpool!!.finishKey { parent.pathAsString() }
                        parent.inValue = true
                        refreshActiveSpoolBuffer()
                    } else {
                        parent.inValue = true
                    }
                } else {
                    if (config.canonicalMode != CanonicalMode.NONE && (parent.indefinite || parent.declaredLength > 0L)) {
                        flush()
                        parent.canonicalSpool!!.finishValue()
                        parent.inValue = false
                        parent.clearActiveEntryMetadata()
                        parent.completedCount++
                        if (!parent.indefinite) parent.remaining--
                        refreshActiveSpoolBuffer()
                    } else {
                        parent.inValue = false
                        parent.clearActiveEntryMetadata()
                        parent.completedCount++
                        if (!parent.indefinite) parent.remaining--
                    }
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
        if (pendingTagCount > 0 || deferredBignumTag != 0) {
            throw CborException("Cannot write $context immediately after an unattached CBOR tag")
        }
    }

    private fun buildUnclosedScopeExceptionOrNull(): CborException? {
        if (remainingRawPayloadBytes != 0L) {
            return CborException("Cannot write close with $remainingRawPayloadBytes unwritten raw payload bytes")
        }
        if (pendingTagCount > 0 || deferredBignumTag != 0) {
            return CborException("Cannot write close immediately after an unattached CBOR tag")
        }
        if (depth > 0) {
            return CborException("Cannot close CborGenerator with $depth unclosed container(s)")
        }
        return null
    }

    private fun validateCleanStateForSnapshot(context: String) {
        if (remainingRawPayloadBytes != 0L) {
            throw CborException("Cannot call $context with $remainingRawPayloadBytes unwritten raw payload bytes")
        }
        if (pendingTagCount > 0 || deferredBignumTag != 0) {
            throw CborException("Cannot call $context immediately after an unattached CBOR tag")
        }
        if (depth > 0) {
            throw CborException("Cannot call $context with $depth unclosed container(s)")
        }
    }

    private fun flushBestEffortOnFailure() {
        val pipe = pipeOrNull ?: pipeProvider?.invoke() ?: return
        if (pos <= 0 || activeSpoolBuffer != null || pipe.isClosed) return
        val count = pos
        pos = 0
        runCatching { pipe.tryWriteAvailable(buffer, 0, count) }
    }

    private fun checkNotClosed() {
        check(!closed) { "Generator is closed" }
    }

    // --- Low-level chunked byte writers ---

    private inline fun writeByteInline(
        b: Int,
        flush: () -> Unit,
    ) {
        if (pos == bufferLimit) {
            flush()
        }
        buffer[pos++] = b.toByte()
        bytesWritten++
    }

    private inline fun writeHeaderInline(
        major: Int,
        arg: ULong,
        flush: () -> Unit,
    ) {
        val majorBits = major shl 5
        when {
            arg <= 23uL -> writeByteInline(majorBits or arg.toInt(), flush)
            arg <= 0xffuL -> {
                ensureSpaceInline(2, flush)
                buffer[pos++] = (majorBits or 24).toByte()
                buffer[pos++] = arg.toByte()
                bytesWritten += 2L
            }
            arg <= 0xffffuL -> writeHeaderWithFixedWidthInline(majorBits or 25, arg, 2, flush)
            arg <= 0xffffffffuL -> writeHeaderWithFixedWidthInline(majorBits or 26, arg, 4, flush)
            else -> writeHeaderWithFixedWidthInline(majorBits or 27, arg, 8, flush)
        }
    }

    private inline fun writeHeaderWithFixedWidthInline(
        initialByte: Int,
        value: ULong,
        width: Int,
        flush: () -> Unit,
    ) {
        ensureSpaceInline(1 + width, flush)
        buffer[pos++] = initialByte.toByte()
        for (shift in (width - 1) * 8 downTo 0 step 8) {
            buffer[pos++] = ((value shr shift) and 0xffuL).toByte()
        }
        bytesWritten += (1 + width).toLong()
    }

    private inline fun writeRawBytesInline(
        src: ByteArray,
        offset: Int,
        length: Int,
        flush: () -> Unit,
    ) {
        var curOffset = offset
        var rem = length
        while (rem > 0) {
            if (pos == bufferLimit) {
                flush()
            }
            val copyLen = minOf(rem, bufferLimit - pos)
            src.copyInto(buffer, pos, curOffset, curOffset + copyLen)
            pos += copyLen
            curOffset += copyLen
            rem -= copyLen
            bytesWritten += copyLen
        }
    }

    private inline fun writePreCountedBytesInline(
        src: ByteArray,
        offset: Int,
        length: Int,
        flush: () -> Unit,
    ) {
        var curOffset = offset
        var rem = length
        while (rem > 0) {
            if (pos == bufferLimit) {
                flush()
            }
            val copyLen = minOf(rem, bufferLimit - pos)
            src.copyInto(buffer, pos, curOffset, curOffset + copyLen)
            pos += copyLen
            curOffset += copyLen
            rem -= copyLen
        }
    }

    private inline fun writeSegmentChunkedInline(
        seg: MemorySegment,
        flush: () -> Unit,
    ) {
        val total = seg.byteSize()
        if (total <= (bufferLimit - pos).toLong()) {
            if (total > 0L) {
                MemorySegment.copy(seg, 0L, rawBufferSegment as MemorySegment, pos.toLong(), total)
                pos += total.toInt()
                bytesWritten += total
            }
            return
        }
        var segPos = 0L
        while (segPos < total) {
            if (pos == bufferLimit) {
                flush()
            }
            val copyLen = minOf(total - segPos, (bufferLimit - pos).toLong())
            MemorySegment.copy(seg, segPos, rawBufferSegment as MemorySegment, pos.toLong(), copyLen)
            val n = copyLen.toInt()
            pos += n
            segPos += copyLen
            bytesWritten += copyLen
        }
    }

    private inline fun writeUtf8ChunkedInline(
        text: String,
        flush: () -> Unit,
    ) {
        var i = 0
        val n = text.length
        while (i < n) {
            // Ensure at least 4 bytes for worst-case UTF-8 supplementary code point
            if (bufferLimit - pos < 4) {
                flush()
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

    private inline fun ensureSpaceInline(
        required: Int,
        flush: () -> Unit,
    ) {
        if (bufferLimit - pos < required) {
            flush()
        }
    }

    private suspend fun flushBufferSuspend() {
        if (pos <= 0) return
        val count = pos
        if (activeComplexKeyCaptures > 0) {
            captureBufferToActiveComplexKeys(count)
        }
        pos = 0
        val spool = activeSpoolBuffer
        if (spool != null) {
            spool.write(buffer, 0, count)
            return
        }
        val direct = syncSink
        if (direct != null) {
            direct.invoke(buffer, 0, count)
            return
        }
        sink!!.invoke(buffer, 0, count)
    }

    private fun flushBufferSync() {
        if (pos <= 0) return
        val count = pos
        if (activeComplexKeyCaptures > 0) {
            captureBufferToActiveComplexKeys(count)
        }
        pos = 0
        val spool = activeSpoolBuffer
        if (spool != null) {
            spool.write(buffer, 0, count)
            return
        }
        val direct = syncSink
        if (direct != null) {
            direct.invoke(buffer, 0, count)
            return
        }
        runBlocking { sink!!.invoke(buffer, 0, count) }
    }

    private class GrowableByteSink(initialCapacity: Int) : ByteArrayOutputStream(maxOf(16, initialCapacity))

    public companion object {
        public const val MIN_CHUNK_SIZE: Int = 16
        public const val DEFAULT_INITIAL_CAPACITY: Int = 256

        private val EMPTY_BYTES = ByteArray(0)
        private val EMPTY_SEGMENT: Any = MemorySegment.ofArray(EMPTY_BYTES)
        private const val KEY_COMPLEX: Int = 0
        private const val KEY_UNTAGGED_STRING: Int = 1
        private const val KEY_UNTAGGED_INT: Int = 2
        private const val KEY_DATA_ITEM: Int = 3

        /**
         * Creates a single-threaded synchronous [CborGenerator] backed by a growable in-memory byte array.
         * Retrieve the encoded CBOR bytes via [CborGenerator.toByteArray].
         */
        @JvmStatic
        @JvmOverloads
        public fun forByteArray(
            config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
            initialCapacity: Int = DEFAULT_INITIAL_CAPACITY,
            chunkSize: Int = CborBytePipe.DEFAULT_CHUNK_SIZE,
        ): CborGenerator = CborGenerator(config = config, initialCapacity = initialCapacity, chunkSize = chunkSize)

        /**
         * Alias for [forByteArray] creating a synchronous growable byte-array [CborGenerator].
         */
        @JvmStatic
        @JvmOverloads
        public fun toByteArrayGenerator(
            config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
            initialCapacity: Int = DEFAULT_INITIAL_CAPACITY,
            chunkSize: Int = CborBytePipe.DEFAULT_CHUNK_SIZE,
        ): CborGenerator = forByteArray(config = config, initialCapacity = initialCapacity, chunkSize = chunkSize)

        /**
         * Encodes CBOR events emitted inside [block] into a newly allocated [ByteArray] without `CborBytePipe` or `runBlocking`.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public inline fun toByteArray(
            config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
            initialCapacity: Int = DEFAULT_INITIAL_CAPACITY,
            chunkSize: Int = CborBytePipe.DEFAULT_CHUNK_SIZE,
            block: CborGenerator.() -> Unit,
        ): ByteArray {
            val gen = forByteArray(config = config, initialCapacity = initialCapacity, chunkSize = chunkSize)
            gen.use(block)
            return gen.toByteArray()
        }

        /**
         * Creates a synchronous [CborGenerator] that flushes directly to [output] without `runBlocking`.
         */
        @JvmStatic
        @JvmOverloads
        public fun toOutputStream(
            output: OutputStream,
            config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
            chunkSize: Int = CborBytePipe.DEFAULT_CHUNK_SIZE,
            closeOutputOnClose: Boolean = false,
        ): CborGenerator =
            CborGenerator(
                output = output,
                config = config,
                chunkSize = chunkSize,
                closeOutputOnClose = closeOutputOnClose,
            )

        /**
         * Creates a synchronous [CborGenerator] that flushes directly into [buffer] without `runBlocking`.
         */
        @JvmStatic
        @JvmOverloads
        public fun toBuffer(
            buffer: LongByteBuffer,
            config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
            chunkSize: Int = CborBytePipe.DEFAULT_CHUNK_SIZE,
        ): CborGenerator =
            CborGenerator(
                buffer = buffer,
                config = config,
                chunkSize = chunkSize,
            )

        @JvmSynthetic
        internal fun createChannelGenerator(
            config: CborEncoderConfig,
            chunkSize: Int,
            pipeOrNull: CborBytePipe? = null,
            pipeProvider: (() -> CborBytePipe?)? = null,
            deferBufferAllocation: Boolean = false,
            sink: suspend (ByteArray, Int, Int) -> Unit,
        ): CborGenerator =
            CborGenerator(
                config = config,
                chunkSize = chunkSize,
                closePipeOnClose = false,
                pipeOrNull = pipeOrNull,
                sink = sink,
                pipeProvider = pipeProvider,
                deferBufferAllocation = deferBufferAllocation,
            )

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
    }
}
