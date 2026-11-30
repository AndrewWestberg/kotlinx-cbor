package kotlinx.cbor

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.canonical.CanonicalKeyCompare
import kotlinx.cbor.ktx.readByte
import kotlinx.cbor.model.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.OutputStream
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.math.BigInteger
import java.nio.charset.CharacterCodingException

/**
 * Incremental CBOR generator that encodes streaming token events and [CborDataItem] trees
 * into bounded byte chunks flushed to a synchronous target (`ByteArray`, [OutputStream],
 * or [LongByteBuffer]) or an asynchronous [CborBytePipe], honoring [CborEncoderConfig].
 */
public class CborGenerator private constructor(
    public val config: CborEncoderConfig,
    private val maxChunkSize: Int,
    initialBufferSize: Int,
    private val pipeOrNull: CborBytePipe?,
    private val sink: (suspend (ByteArray, Int, Int) -> Unit)?,
    private val outputTarget: OutputStream? = null,
    private val bufferTarget: LongByteBuffer? = null,
    private val byteArrayTarget: SegmentedByteSink? = null,
    private val closeTargetAction: (() -> Unit)? = null,
    private val pipeProvider: (() -> CborBytePipe?)? = null,
    private val channelOwner: CborChannel? = null,
    deferBufferAllocation: Boolean = false,
) : Closeable {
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
        maxChunkSize = chunkSize,
        initialBufferSize = chunkSize,
        pipeOrNull = pipe,
        sink = { bytes, offset, length -> pipe.write(bytes, offset, length) },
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
        target = SegmentedByteSink(),
        config = config,
        initialCapacity = initialCapacity,
        chunkSize = chunkSize,
    )

    private constructor(
        target: SegmentedByteSink,
        config: CborEncoderConfig,
        initialCapacity: Int,
        chunkSize: Int,
    ) : this(
        config = config,
        maxChunkSize = chunkSize,
        initialBufferSize = minOf(maxOf(MIN_CHUNK_SIZE, chunkSize), maxOf(MIN_CHUNK_SIZE, initialCapacity)),
        pipeOrNull = null,
        sink = null,
        byteArrayTarget = target,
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
        maxChunkSize = chunkSize,
        initialBufferSize = chunkSize,
        pipeOrNull = null,
        sink = null,
        outputTarget = output,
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
        maxChunkSize = chunkSize,
        initialBufferSize = chunkSize,
        pipeOrNull = null,
        sink = null,
        bufferTarget = buffer,
    )

    init {
        require(maxChunkSize >= MIN_CHUNK_SIZE) { "chunkSize must be at least $MIN_CHUNK_SIZE bytes, got $maxChunkSize" }
    }

    private var defaultBuffer: ByteArray? =
        if (deferBufferAllocation) {
            null
        } else if (byteArrayTarget != null && byteArrayTarget.poolStandardChunks && maxChunkSize == CborBytePipe.DEFAULT_CHUNK_SIZE) {
            acquireStandardChunk()
        } else {
            ByteArray(initialBufferSize)
        }
    private var buffer: ByteArray = defaultBuffer ?: EMPTY_BYTES
    private var bufferLimit: Int = buffer.size
    private var pos = 0
    private var closed = false

    private var lazyRootContext: CborWriteContext? = null
    private var framePool: ArrayList<CborWriteContext>? = null
    private var depth = 0
    private var activeSpoolBuffer: ByteArrayOutputStream? = null
    private var activeComplexKeyCaptures = 0
    private var frameCaptureOffsets: IntArray? = null

    private var pendingTagCount = 0
    private var deferredBignumTag = 0
    private var remainingRawPayloadBytes = 0L

    private var activeBignumPayloadTag = 0
    private var activeBignumPayloadSawNonZero = false
    private var activeBignumPayloadEmittedHeader = false
    private var activeBignumPayloadMinLen = 0L
    private var activeBignumPayloadAccum = 0L

    private var primaryTreeCursor: TreeCursor? = null
    private var primaryTreeCursorInUse = false
    private var pendingChannelCursor: TreeCursor? = null
    private var pendingChannelStatus: Int = DRAIN_DONE
    private var activeNegZeroBypass: java.util.IdentityHashMap<CborDataItem, Boolean>? = null

    public var bytesWritten: Long = 0L
        private set

    public val bufferedBytes: Int
        get() = pos

    public val nestingDepth: Int
        get() = depth

    public val isClosed: Boolean
        get() = closed

    public val writeContext: CborWriteContext
        get() = if (depth == 0) getOrCreateRootContext() else framePool!![depth - 1]

    public val currentName: String?
        get() = if (depth == 0) null else framePool!![depth - 1].currentName

    private val hasSyncTarget: Boolean =
        byteArrayTarget != null || outputTarget != null || bufferTarget != null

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
            }
            bufferLimit = minOf(callerLimit, callerArray.size)
        } else {
            val def = defaultBuffer ?: ByteArray(maxChunkSize).also { defaultBuffer = it }
            buffer = def
            bufferLimit = def.size
        }
    }

    @JvmSynthetic
    internal fun detachCallerStagingBuffer() {
        val def = defaultBuffer
        if (def != null) {
            buffer = def
            bufferLimit = def.size
        } else {
            buffer = EMPTY_BYTES
            bufferLimit = 0
        }
    }

    @JvmSynthetic
    internal fun tryFlushToPipeNoSuspend(pipe: CborBytePipe): Boolean {
        val count = pos
        if (count <= 0) return true
        val written = pipe.tryWriteAvailable(buffer, 0, count)
        if (written >= count) {
            pos = 0
            return true
        }
        if (written > 0) {
            System.arraycopy(buffer, written, buffer, 0, count - written)
            pos = count - written
        }
        return false
    }

    @JvmSynthetic
    internal fun peekStagingBuffer(): ByteArray = buffer

    @JvmSynthetic
    internal fun clearBufferedPosAfterExternalSend() {
        pos = 0
    }

    @JvmSynthetic
    internal fun resetStateForChannelReuse(
        keepStagedPos: Int = 0,
        keepBytesWritten: Long = if (keepStagedPos == 0) 0L else maxOf(0L, bytesWritten - (pos - keepStagedPos).toLong()),
    ) {
        pos = keepStagedPos
        bytesWritten = keepBytesWritten
        if (keepStagedPos == 0 && keepBytesWritten == 0L) {
            byteArrayTarget?.reset()
        }
        val pending = pendingChannelCursor
        if (pending != null) {
            pendingChannelCursor = null
            pendingChannelStatus = DRAIN_DONE
            restoreAndReleaseTreeCursor(pending)
        }
        closed = false
        val pool = framePool
        if (pool != null) {
            val framesToClear = minOf(depth, pool.size)
            for (i in 0 until framesToClear) {
                pool[i].reset(
                    major = CborWriteContext.ROOT_MAJOR,
                    indefinite = false,
                    size = -1L,
                    useCanonicalSpool = false,
                )
            }
        }
        depth = 0
        lazyRootContext?.reset(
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
        activeBignumPayloadAccum = 0L
        activeNegZeroBypass = null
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
        }
        return target.toByteArray(buffer, pos)
    }

    @JvmSynthetic
    @Throws(CborException::class)
    public suspend fun writeUnsignedInteger(value: ULong) {
        val bits = value.toLong()
        if (tryWriteIntTokenFast(0, bits)) return
        return writeIntTokenSuspend(0, bits)
    }

    /** Writes an unsigned 64-bit integer from raw unsigned `long` bits (convenient for Java callers). */
    @Throws(CborException::class)
    public suspend fun writeUnsignedLong(unsignedBits: Long) {
        if (tryWriteIntTokenFast(0, unsignedBits)) return
        return writeIntTokenSuspend(0, unsignedBits)
    }

    /** Writes a Major Type 1 negative integer with wire argument [unsignedArg] representing `-1 - unsignedArg`. */
    @JvmSynthetic
    @Throws(CborException::class)
    public suspend fun writeNegativeInteger(unsignedArg: ULong) {
        val bits = unsignedArg.toLong()
        if (tryWriteIntTokenFast(1, bits)) return
        return writeIntTokenSuspend(1, bits)
    }

    @Throws(CborException::class)
    public suspend fun writeLong(value: Long) {
        val major = if (value >= 0L) 0 else 1
        val uBits = if (value >= 0L) value else value.inv()
        if (tryWriteIntTokenFast(major, uBits)) return
        return writeIntTokenSuspend(major, uBits)
    }

    @Throws(CborException::class)
    public suspend fun writeInt(value: Int) {
        val v = value.toLong()
        val major = if (v >= 0L) 0 else 1
        val uBits = if (v >= 0L) v else v.inv()
        if (tryWriteIntTokenFast(major, uBits)) return
        return writeIntTokenSuspend(major, uBits)
    }

    @Throws(CborException::class)
    public suspend fun writeBigInteger(value: BigInteger) {
        if (value.bitLength() <= 64) {
            val major = if (value.signum() >= 0) 0 else 1
            val uBits = if (value.signum() >= 0) value.toLong() else value.toLong().inv()
            if (tryWriteIntTokenFast(major, uBits)) return
            return writeIntTokenSuspend(major, uBits)
        }
        if (tryWriteLargeBigIntegerFast(value)) return
        return writeLargeBigIntegerSuspend(value)
    }

    /**
     * Writes a CBOR map field name (`Major Type 3` text string), enforcing map key-value pairing
     * and rejecting duplicate map keys.
     */
    @Throws(CborException::class)
    public suspend fun writeFieldName(name: String) {
        prepareExplicitFieldName(name)
        val utf8Len = utf8ByteLength(name)
        if (tryFinishTextAfterPrepareFast(name, utf8Len)) return
        return finishTextAfterPrepareSlowSuspend(name, utf8Len)
    }

    /**
     * Writes an integer CBOR map field ID (`Major Type 0` or `Major Type 1`), enforcing map
     * key-value pairing and rejecting duplicate map keys.
     */
    @Throws(CborException::class)
    public suspend fun writeFieldId(id: Long) {
        val major = if (id >= 0L) 0 else 1
        val uBits = if (id >= 0L) id else id.inv()
        if (bufferLimit - pos >= 9 && canCompleteValueSync()) {
            prepareExplicitFieldId(id, major, uBits)
            putHeaderBits(major, uBits)
            completeValueWriteSync()
            return
        }
        return writeFieldIdSlowSuspend(id, major, uBits)
    }

    @JvmOverloads
    @Throws(CborException::class)
    public suspend fun writeByteString(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ) {
        validateByteArraySlice(bytes, offset, length)
        if (deferredBignumTag == 0 && !isParentIndefiniteBignum() &&
            length <= bufferLimit - pos - 9 && canCompleteValueSync()
        ) {
            prepareSimpleValueWrite(2, indefinite = false)
            putHeaderBits(2, length.toLong())
            if (length > 0) {
                System.arraycopy(bytes, offset, buffer, pos, length)
                pos += length
                bytesWritten += length.toLong()
            }
            completeValueWriteSync()
            return
        }
        return writeByteStringSlowSuspend(bytes, offset, length)
    }

    /**
     * Begins a definite-length byte string of [length] bytes whose payload is streamed via [writeRawPayload].
     */
    @Throws(CborException::class)
    public suspend fun writeByteStringHeader(length: Long) {
        require(length >= 0L) { "Byte string length must be non-negative, got $length" }
        if (deferredBignumTag == 0 && !isParentIndefiniteBignum() &&
            bufferLimit - pos >= 9 && (length > 0L || canCompleteValueSync())
        ) {
            prepareSimpleValueWrite(2, indefinite = false)
            putHeaderBits(2, length)
            if (length == 0L) {
                completeValueWriteSync()
            } else {
                remainingRawPayloadBytes = length
            }
            return
        }
        return writeByteStringHeaderSlowSuspend(length)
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
        validateRawPayloadSlice(bytes, offset, length)
        if (length == 0) return
        if (activeBignumPayloadTag == 0 && !isParentIndefiniteBignum() &&
            length <= bufferLimit - pos && (remainingRawPayloadBytes > length.toLong() || canCompleteValueSync())
        ) {
            System.arraycopy(bytes, offset, buffer, pos, length)
            pos += length
            bytesWritten += length.toLong()
            remainingRawPayloadBytes -= length.toLong()
            if (remainingRawPayloadBytes == 0L) {
                completeValueWriteSync()
            }
            return
        }
        return writeRawPayloadSlowSuspend(bytes, offset, length)
    }

    @Throws(CborException::class)
    public suspend fun writeStartIndefiniteByteString() {
        ensureIndefiniteAllowed("byte string")
        if (deferredBignumTag != 0) {
            startIndefiniteBignumSpool()
            return
        }
        if (pos < bufferLimit) {
            prepareSimpleValueWrite(2, indefinite = true)
            putByte(0x5f)
            pushFrame(major = 2, indefinite = true, size = -1L, useCanonicalSpool = false)
            return
        }
        return writeStartIndefiniteByteStringSlowSuspend()
    }

    @Throws(CborException::class)
    public suspend fun writeEndIndefiniteByteString() {
        val top = validateAndPopIndefiniteStringFrame(2, "end of indefinite byte string", "writeEndIndefiniteByteString")
        if (top.bignumIndefTag == 0 && pos < bufferLimit && canCompleteValueSync()) {
            putByte(0xff)
            completeValueWriteSync()
            return
        }
        return finishEndIndefiniteByteStringSlowSuspend(top)
    }

    @Throws(CborException::class)
    public suspend fun writeTextString(text: String) {
        prepareStringValueWrite(text)
        val utf8Len = utf8ByteLength(text)
        if (tryFinishTextAfterPrepareFast(text, utf8Len)) return
        return finishTextAfterPrepareSlowSuspend(text, utf8Len)
    }

    @Throws(CborException::class)
    public suspend fun writeStartIndefiniteTextString() {
        ensureIndefiniteAllowed("text string")
        if (pos < bufferLimit) {
            prepareSimpleValueWrite(3, indefinite = true)
            putByte(0x7f)
            pushFrame(major = 3, indefinite = true, size = -1L, useCanonicalSpool = false)
            return
        }
        return writeStartIndefiniteTextStringSlowSuspend()
    }

    @Throws(CborException::class)
    public suspend fun writeEndIndefiniteTextString() {
        validateAndPopIndefiniteStringFrame(3, "end of indefinite text string", "writeEndIndefiniteTextString")
        if (pos < bufferLimit && canCompleteValueSync()) {
            putByte(0xff)
            completeValueWriteSync()
            return
        }
        return finishEndIndefiniteTextStringSlowSuspend()
    }

    @Throws(CborException::class)
    public suspend fun writeStartArray(size: Long) {
        require(size >= 0L) { "Array size must be non-negative, got $size" }
        if (bufferLimit - pos >= 9) {
            prepareSimpleValueWrite(4, indefinite = false)
            putHeaderBits(4, size)
            pushFrame(major = 4, indefinite = false, size = size, useCanonicalSpool = false)
            return
        }
        return writeStartArraySlowSuspend(size)
    }

    @Throws(CborException::class)
    public suspend fun writeStartIndefiniteArray() {
        ensureIndefiniteAllowed("array")
        if (pos < bufferLimit) {
            prepareSimpleValueWrite(4, indefinite = true)
            putByte(0x9f)
            pushFrame(major = 4, indefinite = true, size = -1L, useCanonicalSpool = false)
            return
        }
        return writeStartIndefiniteArraySlowSuspend()
    }

    @Throws(CborException::class)
    public suspend fun writeEndArray() {
        val wasIndefinite = validateAndPopArrayFrame()
        if ((!wasIndefinite || pos < bufferLimit) && canCompleteValueSync()) {
            if (wasIndefinite) putByte(0xff)
            completeValueWriteSync()
            return
        }
        return finishEndArraySlowSuspend(wasIndefinite)
    }

    @Throws(CborException::class)
    public suspend fun writeStartMap(size: Long) {
        require(size >= 0L) { "Map size must be non-negative, got $size" }
        val useCanonical = config.canonicalMode != CanonicalMode.NONE && size > 0L
        if (!useCanonical && bufferLimit - pos >= 9) {
            prepareSimpleValueWrite(5, indefinite = false)
            putHeaderBits(5, size)
            pushFrame(major = 5, indefinite = false, size = size, useCanonicalSpool = false)
            return
        }
        return writeStartMapSlowSuspend(size, useCanonical)
    }

    @Throws(CborException::class)
    public suspend fun writeStartIndefiniteMap() {
        ensureIndefiniteAllowed("map")
        if (config.canonicalMode == CanonicalMode.NONE && pos < bufferLimit) {
            prepareSimpleValueWrite(5, indefinite = true)
            putByte(0xbf)
            pushFrame(major = 5, indefinite = true, size = -1L, useCanonicalSpool = false)
            return
        }
        return writeStartIndefiniteMapSlowSuspend()
    }

    @Throws(CborException::class)
    public suspend fun writeEndMap() {
        val top = validateAndPopMapFrame()
        val wasCanonical = config.canonicalMode != CanonicalMode.NONE && (top.indefinite || top.declaredLength > 0L)
        if (!wasCanonical && (!top.indefinite || pos < bufferLimit) && canCompleteValueSync()) {
            if (top.indefinite) putByte(0xff)
            completeValueWriteSync()
            return
        }
        return finishEndMapSlowSuspend(top, wasCanonical)
    }

    @JvmSynthetic
    @Throws(CborException::class)
    public suspend fun writeTag(tag: ULong) {
        val bits = tag.toLong()
        if (tryWriteTagBitsFast(bits)) return
        return writeTagBitsSuspend(bits)
    }

    /** Writes a 64-bit unsigned tag from raw unsigned `long` bits (convenient for Java callers). */
    @Throws(CborException::class)
    public suspend fun writeTagLong(unsignedBits: Long) {
        if (tryWriteTagBitsFast(unsignedBits)) return
        return writeTagBitsSuspend(unsignedBits)
    }

    @Throws(CborException::class)
    public suspend fun writeBoolean(value: Boolean) {
        val b = if (value) 0xf5 else 0xf4
        if (tryWriteSingleByteMajor7Fast(b)) return
        return writeSingleByteMajor7Suspend(b)
    }

    @Throws(CborException::class)
    public suspend fun writeNull() {
        if (tryWriteSingleByteMajor7Fast(0xf6)) return
        return writeSingleByteMajor7Suspend(0xf6)
    }

    @Throws(CborException::class)
    public suspend fun writeUndefined() {
        if (tryWriteSingleByteMajor7Fast(0xf7)) return
        return writeSingleByteMajor7Suspend(0xf7)
    }

    @JvmSynthetic
    @Throws(CborException::class)
    public suspend fun writeSimpleValue(value: UByte) {
        val u = value.toInt()
        if (tryWriteSimpleValueFast(u)) return
        return writeSimpleValueSlowSuspend(u)
    }

    @Throws(CborException::class)
    public suspend fun writeSimpleByte(value: Byte) {
        val u = value.toInt() and 0xff
        if (tryWriteSimpleValueFast(u)) return
        return writeSimpleValueSlowSuspend(u)
    }

    @Throws(CborException::class)
    public suspend fun writeFloat16(value: Double) {
        if (bufferLimit - pos >= 9 && canCompleteValueSync()) {
            writeFloat16Blocking(value)
            return
        }
        return writeFloat16SlowSuspend(value)
    }

    @Throws(CborException::class)
    public suspend fun writeFloat32(value: Float) {
        if (bufferLimit - pos >= 9 && canCompleteValueSync()) {
            writeFloat32Blocking(value)
            return
        }
        return writeFloat32SlowSuspend(value)
    }

    @Throws(CborException::class)
    public suspend fun writeFloat64(value: Double) {
        if (bufferLimit - pos >= 9 && canCompleteValueSync()) {
            writeFloat64Blocking(value)
            return
        }
        return writeFloat64SlowSuspend(value)
    }

    @Throws(CborException::class)
    public suspend fun writeFloat(value: Double) {
        if (bufferLimit - pos >= 9 && canCompleteValueSync()) {
            writeFloatBlocking(value)
            return
        }
        return writeFloatSlowSuspend(value)
    }

    /**
     * Copies [parser]'s current token (streaming large string payloads in bounded chunks).
     */
    @Throws(CborException::class)
    public suspend fun copyCurrentEvent(parser: CborParser) {
        val tok = parser.currentToken ?: throw CborException("Parser has no current token to copy")
        return when (tok) {
            CborTokenType.UNSIGNED_INTEGER -> writeUnsignedLong(parser.ulongValue.toLong())
            CborTokenType.NEGATIVE_INTEGER -> writeNegativeInteger(parser.ulongValue)
            CborTokenType.BYTE_STRING -> copyByteStringEventSuspend(parser)
            CborTokenType.START_INDEFINITE_BYTE_STRING -> {
                if (config.definiteLengthsOnly) {
                    copyIndefiniteByteStringAsDefiniteSuspend(parser)
                } else {
                    writeStartIndefiniteByteString()
                }
            }
            CborTokenType.END_INDEFINITE_BYTE_STRING -> writeEndIndefiniteByteString()
            CborTokenType.TEXT_STRING -> copyTextStringEventSuspend(parser)
            CborTokenType.START_INDEFINITE_TEXT_STRING -> {
                if (config.definiteLengthsOnly) {
                    copyIndefiniteTextStringAsDefiniteSuspend(parser)
                } else {
                    writeStartIndefiniteTextString()
                }
            }
            CborTokenType.END_INDEFINITE_TEXT_STRING -> writeEndIndefiniteTextString()
            CborTokenType.START_ARRAY -> copyStartArrayEventSuspend(parser)
            CborTokenType.END_ARRAY -> writeEndArray()
            CborTokenType.START_MAP -> copyStartMapEventSuspend(parser)
            CborTokenType.END_MAP -> writeEndMap()
            CborTokenType.TAG -> writeTag(parser.tagValue)
            CborTokenType.SIMPLE_VALUE -> writeSimpleByte(parser.simpleByteValue)
            CborTokenType.FLOAT -> copyFloatEventSuspend(parser)
        }
    }

    private suspend fun copyIndefiniteByteStringAsDefiniteSuspend(parser: CborParser) {
        val bytes = parser.readBytes()
        writeByteString(bytes)
    }

    private suspend fun copyIndefiniteTextStringAsDefiniteSuspend(parser: CborParser) {
        val text = parser.readText()
        writeTextString(text)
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
            if (tryWriteChannelRootItemNoFlush(item)) {
                return
            }
            return resumeChannelRootItemSlowSuspend()
        }
        val effectiveItem = resolveDeferredBignumForDataItem(item)
        val parent = currentFrameOrNull()
        if (parent != null && parent.bignumIndefTag != 0) {
            appendDataItemToIndefiniteBignumSpool(parent, effectiveItem)
            return
        }
        prepareValueWriteForItem(effectiveItem)
        if (canCompleteValueSync() && tryWritePreparedSubtreeNoFlush(effectiveItem)) {
            completeValueWriteSync()
            return
        }
        return writePreparedSubtreeSlowSuspend(effectiveItem)
    }

    @JvmSynthetic
    @Throws(CborException::class)
    internal suspend fun writeChannelRootItem(item: CborDataItem) {
        if (pendingChannelCursor != null) {
            return resumeChannelRootItemSlowSuspend()
        }
        if (tryWriteChannelRootItemNoFlush(item)) {
            return
        }
        return resumeChannelRootItemSlowSuspend()
    }

    private suspend fun resumeChannelRootItemSlowSuspend() {
        val cursor = checkNotNull(pendingChannelCursor) { "Missing pendingChannelCursor on slow handoff" }
        val status = pendingChannelStatus
        pendingChannelCursor = null
        pendingChannelStatus = DRAIN_DONE
        return finishTreeCursorSlowSuspend(cursor, status, completeValueAfter = false)
    }

    private fun tryWritePreparedSubtreeNoFlush(item: CborDataItem): Boolean {
        val cursor = initTreeCursorForRoot(item)
        var handedOff = false
        try {
            val status = drainTreeCursorUntilSuspend(cursor, item, isInsideMapKey(), cursor.savedRetainSlices)
            if (status == DRAIN_DONE) {
                return true
            }
            pendingChannelCursor = cursor
            pendingChannelStatus = status
            handedOff = true
            return false
        } finally {
            if (!handedOff) {
                restoreAndReleaseTreeCursor(cursor)
            }
        }
    }

    private suspend fun writePreparedSubtreeSlowSuspend(item: CborDataItem) {
        val existing = pendingChannelCursor
        if (existing != null) {
            val status = pendingChannelStatus
            pendingChannelCursor = null
            pendingChannelStatus = DRAIN_DONE
            return finishTreeCursorSlowSuspend(existing, status, completeValueAfter = true)
        }
        val cursor = initTreeCursorForRoot(item)
        var handedOff = false
        val status: Int
        try {
            status = drainTreeCursorUntilSuspend(cursor, item, isInsideMapKey(), cursor.savedRetainSlices)
            if (status == DRAIN_DONE) {
                restoreAndReleaseTreeCursor(cursor)
                handedOff = true
                return completeValueWriteSuspend()
            }
            handedOff = true
        } finally {
            if (!handedOff) {
                restoreAndReleaseTreeCursor(cursor)
            }
        }
        return finishTreeCursorSlowSuspend(cursor, status, completeValueAfter = true)
    }

    @JvmSynthetic
    @Throws(CborException::class)
    internal fun tryWriteChannelRootItemNoFlush(item: CborDataItem): Boolean {
        val stale = pendingChannelCursor
        if (stale != null) {
            pendingChannelCursor = null
            pendingChannelStatus = DRAIN_DONE
            restoreAndReleaseTreeCursor(stale)
        }
        if (tryWriteScalarOrRawRootNoFlush(item)) {
            return true
        }
        val cursor = initTreeCursorForRoot(item)
        var handedOff = false
        try {
            val status = drainTreeCursorUntilSuspend(cursor, item, initialInMapKey = false, retainSlices = cursor.savedRetainSlices)
            if (status == DRAIN_DONE) {
                return true
            }
            pendingChannelCursor = cursor
            pendingChannelStatus = status
            handedOff = true
            return false
        } finally {
            if (!handedOff) {
                restoreAndReleaseTreeCursor(cursor)
            }
        }
    }

    private fun tryWriteScalarOrRawRootNoFlush(item: CborDataItem): Boolean {
        val avail = bufferLimit - pos
        if (avail <= 0) return false

        val retainSlices = config.retainParsedSlices && config.canonicalMode == CanonicalMode.NONE
        val rawWire = item.rawWireOrNull()
        if (rawWire != null && tryWriteRawRootSliceNoFlush(item, rawWire, avail, retainSlices)) {
            return true
        }

        if (config.normalizeBignums && item.tag != null) {
            return false
        }
        val singleTag = item.tag
        if (singleTag != null && singleTag.tag != null) {
            return false
        }
        val tagReserve = if (singleTag != null) 9 else 0

        return when (item) {
            is CborInteger -> {
                if (avail < tagReserve + 9) return false
                if (singleTag != null) writeSingleTagNoFlush(singleTag, retainSlices)
                putHeaderBits(item.majorType.value, item.ulongValue.toLong())
                true
            }
            is CborSimpleValue -> {
                val u = validateSimpleValueItem(item)
                if (avail < tagReserve + 2) return false
                if (singleTag != null) writeSingleTagNoFlush(singleTag, retainSlices)
                putSimpleValueBody(u)
                true
            }
            is CborFloat -> {
                if (avail < tagReserve + 9) return false
                if (singleTag != null) writeSingleTagNoFlush(singleTag, retainSlices)
                putFloatItemBody(item, false)
                true
            }
            is CborByteString -> tryWriteDefiniteByteStringRootNoFlush(item, singleTag, retainSlices, avail - tagReserve - 9)
            is CborTextString -> tryWriteDefiniteTextStringRootNoFlush(item, singleTag, retainSlices, avail - tagReserve - 9)
            else -> false
        }
    }

    private fun tryWriteRawRootSliceNoFlush(
        item: CborDataItem,
        rawWire: Any,
        avail: Int,
        retainSlices: Boolean,
    ): Boolean {
        val bypassForFloat =
            (
                config.canonicalizeNegativeZero &&
                    when (item) {
                        is CborFloat -> item.value.toRawBits() == Long.MIN_VALUE
                        is CborArray, is CborMap -> true
                        else -> false
                    }
            ) ||
                (
                    config.canonicalizeNaN &&
                        when (item) {
                            is CborFloat -> item.value.isNaN()
                            is CborArray, is CborMap -> true
                            else -> false
                        }
                )
        val canUseRaw =
            if (item.isRawSliceLocked) {
                hasCompleteRawChain(item)
            } else {
                retainSlices && hasCompleteRawChain(item) && !bypassForFloat
            }
        if (!canUseRaw) return false
        val outerTag = item.tag
        if (outerTag == null) {
            val bodyLen = item.rawByteSizeOrNull()!!
            if (bodyLen > avail.toLong()) return false
            if (bodyLen > 0L) {
                copyRawWireNoFlush(rawWire)
                bytesWritten += bodyLen
            }
            return true
        }
        if (outerTag.tag == null) {
            val tagWire = outerTag.rawWireOrNull() ?: return false
            val tagLen = outerTag.rawByteSizeOrNull()!!
            val bodyLen = item.rawByteSizeOrNull()!!
            if (tagLen > avail.toLong() || bodyLen > avail.toLong() - tagLen) return false
            if (tagLen > 0L) copyRawWireNoFlush(tagWire)
            if (bodyLen > 0L) copyRawWireNoFlush(rawWire)
            bytesWritten += tagLen + bodyLen
            return true
        }
        return false
    }

    private fun tryWriteDefiniteByteStringRootNoFlush(
        item: CborByteString,
        singleTag: CborTag?,
        retainSlices: Boolean,
        maxPayload: Int,
    ): Boolean {
        if (item.chunked || maxPayload < 0) return false
        val maxPayloadLong = maxPayload.toLong()
        val cached = item.cachedBufferOrNull()
        if (cached != null) {
            val bodyLen = cached.limit
            if (bodyLen > maxPayloadLong) return false
            if (singleTag != null) writeSingleTagNoFlush(singleTag, retainSlices)
            putHeaderBits(2, bodyLen)
            if (bodyLen > 0L) {
                copySegmentToBufferNoFlush(cached.rawMemorySegment(), 0L, bodyLen.toInt())
                bytesWritten += bodyLen
            }
            return true
        }
        val encoded = item.cbor
        if (encoded != null) {
            val hdr =
                AdditionalInfo
                    .ofByte(encoded.readByte(0))
                    .definiteHeaderSize("Invalid byte string header")
                    .toLong()
            val bodyLen = encoded.byteSize() - hdr
            if (bodyLen > maxPayloadLong) return false
            if (singleTag != null) writeSingleTagNoFlush(singleTag, retainSlices)
            putHeaderBits(2, bodyLen)
            if (bodyLen > 0L) {
                copySegmentToBufferNoFlush(encoded, hdr, bodyLen.toInt())
                bytesWritten += bodyLen
            }
            return true
        }
        val buf = item.longByteBuffer
        val bodyLen = buf.limit
        if (bodyLen > maxPayloadLong) return false
        if (singleTag != null) writeSingleTagNoFlush(singleTag, retainSlices)
        putHeaderBits(2, bodyLen)
        if (bodyLen > 0L) {
            copySegmentToBufferNoFlush(buf.rawMemorySegment(), 0L, bodyLen.toInt())
            bytesWritten += bodyLen
        }
        return true
    }

    private fun tryWriteDefiniteTextStringRootNoFlush(
        item: CborTextString,
        singleTag: CborTag?,
        retainSlices: Boolean,
        maxPayload: Int,
    ): Boolean {
        if (item.chunked || maxPayload < 0) return false
        val maxPayloadLong = maxPayload.toLong()
        val cached = item.cachedBufferOrNull()
        if (cached != null) {
            val bodyLen = cached.limit
            if (bodyLen > maxPayloadLong) return false
            if (singleTag != null) writeSingleTagNoFlush(singleTag, retainSlices)
            putHeaderBits(3, bodyLen)
            if (bodyLen > 0L) {
                copySegmentToBufferNoFlush(cached.rawMemorySegment(), 0L, bodyLen.toInt())
                bytesWritten += bodyLen
            }
            return true
        }
        val encoded = item.cbor
        if (encoded != null) {
            val hdr =
                AdditionalInfo
                    .ofByte(encoded.readByte(0))
                    .definiteHeaderSize("Invalid text string header")
                    .toLong()
            val bodyLen = encoded.byteSize() - hdr
            if (bodyLen > maxPayloadLong) return false
            if (singleTag != null) writeSingleTagNoFlush(singleTag, retainSlices)
            putHeaderBits(3, bodyLen)
            if (bodyLen > 0L) {
                copySegmentToBufferNoFlush(encoded, hdr, bodyLen.toInt())
                bytesWritten += bodyLen
            }
            return true
        }
        val text = item.cachedValueOrNull()
        if (text != null) {
            val utf8Len = utf8ByteLength(text)
            if (utf8Len > maxPayloadLong) return false
            if (singleTag != null) writeSingleTagNoFlush(singleTag, retainSlices)
            putHeaderBits(3, utf8Len)
            putUtf8KnownFit(text, utf8Len)
            return true
        }
        val buf = item.longByteBuffer
        val bodyLen = buf.limit
        if (bodyLen > maxPayloadLong) return false
        if (singleTag != null) writeSingleTagNoFlush(singleTag, retainSlices)
        putHeaderBits(3, bodyLen)
        if (bodyLen > 0L) {
            copySegmentToBufferNoFlush(buf.rawMemorySegment(), 0L, bodyLen.toInt())
            bytesWritten += bodyLen
        }
        return true
    }

    private fun copyRawWireNoFlush(rawWire: Any) {
        when (rawWire) {
            is MemorySegment -> {
                val len = rawWire.byteSize().toInt()
                if (len > 0) {
                    copySegmentToBufferNoFlush(rawWire, 0L, len)
                }
            }
            is MultiSlabSlice -> {
                for (seg in rawWire.segments) {
                    val len = seg.byteSize().toInt()
                    if (len > 0) {
                        copySegmentToBufferNoFlush(seg, 0L, len)
                    }
                }
            }
        }
    }

    private fun copySegmentToBufferNoFlush(
        seg: MemorySegment,
        srcOffset: Long,
        copyLen: Int,
    ) {
        val buf = buffer
        val p = pos
        when (copyLen) {
            1 -> buf[p] = seg.get(ValueLayout.JAVA_BYTE, srcOffset)
            2 -> {
                buf[p] = seg.get(ValueLayout.JAVA_BYTE, srcOffset)
                buf[p + 1] = seg.get(ValueLayout.JAVA_BYTE, srcOffset + 1L)
            }
            3 -> {
                buf[p] = seg.get(ValueLayout.JAVA_BYTE, srcOffset)
                buf[p + 1] = seg.get(ValueLayout.JAVA_BYTE, srcOffset + 1L)
                buf[p + 2] = seg.get(ValueLayout.JAVA_BYTE, srcOffset + 2L)
            }
            else -> MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, srcOffset, buf, p, copyLen)
        }
        pos = p + copyLen
    }

    private fun writeSingleTagNoFlush(
        tag: CborTag,
        retainSlices: Boolean,
    ) {
        val tagWire = tag.rawWireOrNull()
        val tagLen = tag.rawByteSizeOrNull()
        if (retainSlices && tagWire != null && tagLen != null && tagLen <= 9L) {
            copyRawWireNoFlush(tagWire)
            bytesWritten += tagLen
        } else {
            putHeaderBits(6, tag.ulongValue.toLong())
        }
    }

    /** Flushes any buffered bytes in this generator to the underlying pipe/sink. */
    @Throws(CborException::class)
    public suspend fun flush() {
        checkNotClosed()
        return flushBufferSuspend()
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
            if (byteArrayTarget != null && activeSpoolBuffer == null) {
                sealFinalByteArrayBuffer()
            } else {
                flushBufferSuspend()
            }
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
            if (byteArrayTarget != null && activeSpoolBuffer == null) {
                sealFinalByteArrayBuffer()
            } else {
                flushBufferSync()
            }
        } finally {
            closed = true
            closeTargetAction?.invoke()
        }
    }

    // --- Synchronous / Blocking writers (zero coroutine stack frames on synchronous targets) ---

    @Throws(CborException::class)
    public fun writeUnsignedLongBlocking(unsignedBits: Long) {
        prepareIntValueWrite(0, unsignedBits)
        ensureHeaderSpaceSync()
        putHeaderBits(0, unsignedBits)
        completeValueWriteSync()
    }

    @Throws(CborException::class)
    public fun writeNegativeIntegerBlocking(unsignedBits: Long) {
        prepareIntValueWrite(1, unsignedBits)
        ensureHeaderSpaceSync()
        putHeaderBits(1, unsignedBits)
        completeValueWriteSync()
    }

    @Throws(CborException::class)
    public fun writeLongBlocking(value: Long) {
        val major = if (value >= 0L) 0 else 1
        val uBits = if (value >= 0L) value else value.inv()
        prepareIntValueWrite(major, uBits)
        ensureHeaderSpaceSync()
        putHeaderBits(major, uBits)
        completeValueWriteSync()
    }

    @Throws(CborException::class)
    public fun writeIntBlocking(value: Int): Unit = writeLongBlocking(value.toLong())

    @Throws(CborException::class)
    public fun writeBigIntegerBlocking(value: BigInteger) {
        if (value.bitLength() <= 64) {
            val major = if (value.signum() >= 0) 0 else 1
            val uBits = if (value.signum() >= 0) value.toLong() else value.toLong().inv()
            prepareIntValueWrite(major, uBits)
            ensureHeaderSpaceSync()
            putHeaderBits(major, uBits)
            completeValueWriteSync()
            return
        }
        writeLargeBigIntegerSync(value)
    }

    @Throws(CborException::class)
    public fun writeFieldNameBlocking(name: String) {
        prepareExplicitFieldName(name)
        writeUtf8WithHeaderSync(name)
        completeValueWriteSync()
    }

    @Throws(CborException::class)
    public fun writeFieldIdBlocking(id: Long) {
        val major = if (id >= 0L) 0 else 1
        val uBits = if (id >= 0L) id else id.inv()
        prepareExplicitFieldId(id, major, uBits)
        ensureHeaderSpaceSync()
        putHeaderBits(major, uBits)
        completeValueWriteSync()
    }

    @JvmOverloads
    @Throws(CborException::class)
    public fun writeByteStringBlocking(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ) {
        validateByteArraySlice(bytes, offset, length)
        if (deferredBignumTag != 0 || isParentIndefiniteBignum()) {
            writeByteStringBignumColdSync(bytes, offset, length)
            return
        }
        prepareSimpleValueWrite(2, indefinite = false)
        ensureHeaderSpaceSync()
        putHeaderBits(2, length.toLong())
        writeRawBytesSync(bytes, offset, length)
        completeValueWriteSync()
    }

    @Throws(CborException::class)
    public fun writeByteStringHeaderBlocking(length: Long) {
        require(length >= 0L) { "Byte string length must be non-negative, got $length" }
        if (deferredBignumTag != 0 || isParentIndefiniteBignum()) {
            writeByteStringHeaderBignumColdSync(length)
            return
        }
        prepareSimpleValueWrite(2, indefinite = false)
        ensureHeaderSpaceSync()
        putHeaderBits(2, length)
        if (length == 0L) {
            completeValueWriteSync()
        } else {
            remainingRawPayloadBytes = length
        }
    }

    @JvmOverloads
    @Throws(CborException::class)
    public fun writeRawPayloadBlocking(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ) {
        validateRawPayloadSlice(bytes, offset, length)
        if (length == 0) return
        if (activeBignumPayloadTag != 0 || isParentIndefiniteBignum()) {
            writeRawPayloadBignumColdSync(bytes, offset, length)
            return
        }
        writeRawBytesSync(bytes, offset, length)
        remainingRawPayloadBytes -= length
        if (remainingRawPayloadBytes == 0L) {
            completeValueWriteSync()
        }
    }

    @Throws(CborException::class)
    public fun writeStartIndefiniteByteStringBlocking() {
        ensureIndefiniteAllowed("byte string")
        if (deferredBignumTag != 0) {
            startIndefiniteBignumSpool()
            return
        }
        prepareSimpleValueWrite(2, indefinite = true)
        if (pos == bufferLimit) flushBufferSync()
        putByte(0x5f)
        pushFrame(major = 2, indefinite = true, size = -1L, useCanonicalSpool = false)
    }

    @Throws(CborException::class)
    public fun writeEndIndefiniteByteStringBlocking() {
        val top = validateAndPopIndefiniteStringFrame(2, "end of indefinite byte string", "writeEndIndefiniteByteString")
        if (top.bignumIndefTag != 0) {
            finishIndefiniteBignumSync(top)
            return
        }
        if (pos == bufferLimit) flushBufferSync()
        putByte(0xff)
        completeValueWriteSync()
    }

    @Throws(CborException::class)
    public fun writeTextStringBlocking(text: String) {
        prepareStringValueWrite(text)
        writeUtf8WithHeaderSync(text)
        completeValueWriteSync()
    }

    @Throws(CborException::class)
    public fun writeStartIndefiniteTextStringBlocking() {
        ensureIndefiniteAllowed("text string")
        prepareSimpleValueWrite(3, indefinite = true)
        if (pos == bufferLimit) flushBufferSync()
        putByte(0x7f)
        pushFrame(major = 3, indefinite = true, size = -1L, useCanonicalSpool = false)
    }

    @Throws(CborException::class)
    public fun writeEndIndefiniteTextStringBlocking() {
        validateAndPopIndefiniteStringFrame(3, "end of indefinite text string", "writeEndIndefiniteTextString")
        if (pos == bufferLimit) flushBufferSync()
        putByte(0xff)
        completeValueWriteSync()
    }

    @Throws(CborException::class)
    public fun writeStartArrayBlocking(size: Long) {
        require(size >= 0L) { "Array size must be non-negative, got $size" }
        prepareSimpleValueWrite(4, indefinite = false)
        ensureHeaderSpaceSync()
        putHeaderBits(4, size)
        pushFrame(major = 4, indefinite = false, size = size, useCanonicalSpool = false)
    }

    @Throws(CborException::class)
    public fun writeStartIndefiniteArrayBlocking() {
        ensureIndefiniteAllowed("array")
        prepareSimpleValueWrite(4, indefinite = true)
        if (pos == bufferLimit) flushBufferSync()
        putByte(0x9f)
        pushFrame(major = 4, indefinite = true, size = -1L, useCanonicalSpool = false)
    }

    @Throws(CborException::class)
    public fun writeEndArrayBlocking() {
        val wasIndefinite = validateAndPopArrayFrame()
        if (wasIndefinite) {
            if (pos == bufferLimit) flushBufferSync()
            putByte(0xff)
        }
        completeValueWriteSync()
    }

    @Throws(CborException::class)
    public fun writeStartMapBlocking(size: Long) {
        require(size >= 0L) { "Map size must be non-negative, got $size" }
        prepareSimpleValueWrite(5, indefinite = false)
        ensureHeaderSpaceSync()
        putHeaderBits(5, size)
        val useCanonical = config.canonicalMode != CanonicalMode.NONE && size > 0L
        if (useCanonical) {
            flushBufferSync()
        }
        pushFrame(major = 5, indefinite = false, size = size, useCanonicalSpool = useCanonical)
        if (useCanonical) {
            refreshActiveSpoolBuffer()
        }
    }

    @Throws(CborException::class)
    public fun writeStartIndefiniteMapBlocking() {
        ensureIndefiniteAllowed("map")
        if (config.canonicalMode != CanonicalMode.NONE) {
            prepareSimpleValueWrite(5, indefinite = false)
            flushBufferSync()
            pushFrame(major = 5, indefinite = true, size = -1L, useCanonicalSpool = true)
            refreshActiveSpoolBuffer()
        } else {
            prepareSimpleValueWrite(5, indefinite = true)
            if (pos == bufferLimit) flushBufferSync()
            putByte(0xbf)
            pushFrame(major = 5, indefinite = true, size = -1L, useCanonicalSpool = false)
        }
    }

    @Throws(CborException::class)
    public fun writeEndMapBlocking() {
        val top = validateAndPopMapFrame()
        val wasCanonical = config.canonicalMode != CanonicalMode.NONE && (top.indefinite || top.declaredLength > 0L)
        if (wasCanonical) {
            finishCanonicalEndMapSync(top)
        } else if (top.indefinite) {
            if (pos == bufferLimit) flushBufferSync()
            putByte(0xff)
        }
        completeValueWriteSync()
    }

    @Throws(CborException::class)
    public fun writeTagBlocking(unsignedBits: Long) {
        prepareTagWrite()
        if (deferredBignumTag != 0) {
            abortDeferredBignumTag(
                "Bignum tag $deferredBignumTag requires a byte string payload, got nested tag ${unsignedBits.toULong()}",
            )
        }
        if (config.normalizeBignums && (unsignedBits == 2L || unsignedBits == 3L)) {
            deferredBignumTag = unsignedBits.toInt()
        } else {
            ensureHeaderSpaceSync()
            putHeaderBits(6, unsignedBits)
        }
        pendingTagCount++
    }

    @Throws(CborException::class)
    public fun writeBooleanBlocking(value: Boolean) {
        prepareSimpleValueWrite(7, indefinite = false)
        if (pos == bufferLimit) flushBufferSync()
        putByte(if (value) 0xf5 else 0xf4)
        completeValueWriteSync()
    }

    @Throws(CborException::class)
    public fun writeNullBlocking() {
        prepareSimpleValueWrite(7, indefinite = false)
        if (pos == bufferLimit) flushBufferSync()
        putByte(0xf6)
        completeValueWriteSync()
    }

    @Throws(CborException::class)
    public fun writeUndefinedBlocking() {
        prepareSimpleValueWrite(7, indefinite = false)
        if (pos == bufferLimit) flushBufferSync()
        putByte(0xf7)
        completeValueWriteSync()
    }

    @Throws(CborException::class)
    public fun writeSimpleByteBlocking(value: Byte) {
        val u = value.toInt() and 0xff
        require(u !in 24..31) { "Simple values 24 through 31 are reserved" }
        prepareSimpleValueWrite(7, indefinite = false)
        ensureHeaderSpaceSync()
        putSimpleValueBody(u)
        completeValueWriteSync()
    }

    @Throws(CborException::class)
    public fun writeFloat16Blocking(value: Double) {
        val bits = prepareFloat16OrNarrow(value)
        if (bits == NARROW_SENTINEL) {
            writeNarrowedFloatSync(value)
            return
        }
        ensureHeaderSpaceSync()
        putFixedWidth(0xf9, bits, 2)
        completeValueWriteSync()
    }

    @Throws(CborException::class)
    public fun writeFloat32Blocking(value: Float) {
        if (value.isNaN() && config.canonicalizeNaN) {
            writeCanonicalNaNSync()
            return
        }
        val effectiveBits = normalizeFloat32ZeroIfConfigured(value)
        if (config.narrowFloats) {
            writeNarrowedFloatSync(singleBitsToDoublePreservingNaN(effectiveBits))
            return
        }
        if (config.canonicalMode != CanonicalMode.NONE && value.isNaN()) {
            throwNonCanonicalNaNError()
        }
        prepareSimpleValueWrite(7, indefinite = false)
        ensureHeaderSpaceSync()
        putFixedWidth(0xfa, effectiveBits.toLong() and 0xffffffffL, 4)
        completeValueWriteSync()
    }

    @Throws(CborException::class)
    public fun writeFloat64Blocking(value: Double) {
        if (value.isNaN() && config.canonicalizeNaN) {
            writeCanonicalNaNSync()
            return
        }
        val effectiveValue = normalizeDoubleZeroIfConfigured(value)
        if (config.narrowFloats) {
            writeNarrowedFloatSync(effectiveValue)
            return
        }
        if (config.canonicalMode != CanonicalMode.NONE && value.isNaN()) {
            throwNonCanonicalNaNError()
        }
        prepareSimpleValueWrite(7, indefinite = false)
        ensureHeaderSpaceSync()
        putFixedWidth(0xfb, effectiveValue.toRawBits(), 8)
        completeValueWriteSync()
    }

    @Throws(CborException::class)
    public fun writeFloatBlocking(value: Double) {
        if (config.narrowFloats) {
            writeNarrowedFloatSync(value)
        } else {
            writeFloat64Blocking(value)
        }
    }

    @Throws(CborException::class)
    public fun copyCurrentEventBlocking(parser: CborParser) {
        if (hasSyncTarget && parser.isInMemorySlice) {
            copyCurrentEventSync(parser)
        } else {
            runBlocking { copyCurrentEvent(parser) }
        }
    }

    @Throws(CborException::class)
    public fun copyCurrentStructureBlocking(parser: CborParser) {
        if (hasSyncTarget && parser.isInMemorySlice) {
            copyCurrentStructureSync(parser)
        } else {
            runBlocking { copyCurrentStructure(parser) }
        }
    }

    @Throws(CborException::class)
    public fun writeDataItemBlocking(item: CborDataItem) {
        if (!hasSyncTarget) {
            writeDataItemBlockingOnAsyncTarget(item)
            return
        }
        val effectiveItem = resolveDeferredBignumForDataItem(item)
        val parent = currentFrameOrNull()
        if (parent != null && parent.bignumIndefTag != 0) {
            appendDataItemToIndefiniteBignumSpool(parent, effectiveItem)
            return
        }
        prepareValueWriteForItem(effectiveItem)
        writeDataItemTreeSync(effectiveItem)
        completeValueWriteSync()
    }

    private fun writeDataItemBlockingOnAsyncTarget(item: CborDataItem) {
        runBlocking { writeDataItem(item) }
    }

    @Throws(CborException::class)
    public fun flushBlocking() {
        checkNotClosed()
        flushBufferSync()
    }

    // --- Event copy helpers (extracted to keep copyCurrentEvent* compact) ---

    private fun copyCurrentEventSync(parser: CborParser) {
        val tok = parser.currentToken ?: throw CborException("Parser has no current token to copy")
        when (tok) {
            CborTokenType.UNSIGNED_INTEGER -> writeUnsignedLongBlocking(parser.ulongValue.toLong())
            CborTokenType.NEGATIVE_INTEGER -> writeNegativeIntegerBlocking(parser.ulongValue.toLong())
            CborTokenType.BYTE_STRING -> copyByteStringEventSync(parser)
            CborTokenType.START_INDEFINITE_BYTE_STRING -> {
                if (config.definiteLengthsOnly) {
                    writeByteStringBlocking(parser.readBytesBlocking())
                } else {
                    writeStartIndefiniteByteStringBlocking()
                }
            }
            CborTokenType.END_INDEFINITE_BYTE_STRING -> writeEndIndefiniteByteStringBlocking()
            CborTokenType.TEXT_STRING -> copyTextStringEventSync(parser)
            CborTokenType.START_INDEFINITE_TEXT_STRING -> {
                if (config.definiteLengthsOnly) {
                    writeTextStringBlocking(parser.readTextBlocking())
                } else {
                    writeStartIndefiniteTextStringBlocking()
                }
            }
            CborTokenType.END_INDEFINITE_TEXT_STRING -> writeEndIndefiniteTextStringBlocking()
            CborTokenType.START_ARRAY -> copyStartArrayEventSync(parser)
            CborTokenType.END_ARRAY -> writeEndArrayBlocking()
            CborTokenType.START_MAP -> copyStartMapEventSync(parser)
            CborTokenType.END_MAP -> writeEndMapBlocking()
            CborTokenType.TAG -> writeTagBlocking(parser.tagValue.toLong())
            CborTokenType.SIMPLE_VALUE -> writeSimpleByteBlocking(parser.simpleByteValue)
            CborTokenType.FLOAT -> copyFloatEventSync(parser)
        }
    }

    private fun copyByteStringEventSync(parser: CborParser) {
        val len = parser.remainingPayloadBytes
        if (len == 0L && parser.hasCachedBytes()) {
            writeByteStringBlocking(parser.readBytesBlocking())
            return
        }
        writeByteStringHeaderBlocking(len)
        val scratch = ByteArray(minOf(len, maxChunkSize.toLong()).toInt().coerceAtLeast(1))
        while (parser.remainingPayloadBytes > 0L) {
            val n = parser.readPayloadBytesBlocking(scratch)
            if (n <= 0) break
            writeRawPayloadBlocking(scratch, 0, n)
        }
    }

    private suspend fun copyByteStringEventSuspend(parser: CborParser) {
        val len = parser.remainingPayloadBytes
        if (len == 0L && parser.hasCachedBytes()) {
            writeByteString(parser.readBytes())
            return
        }
        writeByteStringHeader(len)
        val scratch = ByteArray(minOf(len, maxChunkSize.toLong()).toInt().coerceAtLeast(1))
        while (parser.remainingPayloadBytes > 0L) {
            val n = parser.readPayloadBytes(scratch)
            if (n <= 0) break
            writeRawPayload(scratch, 0, n)
        }
    }

    private fun copyTextStringEventSync(parser: CborParser) {
        if (parser.hasCachedText() || parser.remainingPayloadBytes <= maxChunkSize) {
            writeTextStringBlocking(parser.readTextBlocking())
            return
        }
        val len = parser.remainingPayloadBytes
        prepareSimpleValueWrite(3, indefinite = false)
        ensureHeaderSpaceSync()
        putHeaderBits(3, len)
        val scratch = ByteArray(maxChunkSize)
        while (parser.remainingPayloadBytes > 0L) {
            val n = parser.readPayloadBytesBlocking(scratch)
            if (n <= 0) break
            writeRawBytesSync(scratch, 0, n)
        }
        completeValueWriteSync()
    }

    private suspend fun copyTextStringEventSuspend(parser: CborParser) {
        if (parser.hasCachedText() || parser.remainingPayloadBytes <= maxChunkSize) {
            writeTextString(parser.readText())
            return
        }
        val len = parser.remainingPayloadBytes
        prepareSimpleValueWrite(3, indefinite = false)
        if (bufferLimit - pos < 9) flushBufferSuspend()
        putHeaderBits(3, len)
        val scratch = ByteArray(maxChunkSize)
        while (parser.remainingPayloadBytes > 0L) {
            val n = parser.readPayloadBytes(scratch)
            if (n <= 0) break
            writeRawBytesSuspend(scratch, 0, n)
        }
        completeValueWriteSuspend()
    }

    private fun copyStartArrayEventSync(parser: CborParser) {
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

    private suspend fun copyStartArrayEventSuspend(parser: CborParser) {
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

    private fun copyStartMapEventSync(parser: CborParser) {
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

    private suspend fun copyStartMapEventSuspend(parser: CborParser) {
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

    private fun copyFloatEventSync(parser: CborParser) {
        if (config.narrowFloats) {
            writeNarrowedFloatSync(parser.floatValue)
            return
        }
        when (parser.floatWidthBytes) {
            2 -> writeFloat16Blocking(parser.floatValue)
            4 -> {
                val effectiveFloat = normalizeDoubleZeroIfConfigured(parser.floatValue)
                if (effectiveFloat.isNaN() && config.canonicalizeNaN) {
                    writeCanonicalNaNSync()
                    return
                }
                if (config.canonicalMode != CanonicalMode.NONE && effectiveFloat.isNaN()) {
                    throwNonCanonicalNaNError()
                }
                prepareSimpleValueWrite(7, indefinite = false)
                val bits = floatBitsPreservingNaN(effectiveFloat)
                ensureHeaderSpaceSync()
                putFixedWidth(0xfa, bits.toLong() and 0xffffffffL, 4)
                completeValueWriteSync()
            }
            else -> writeFloat64Blocking(parser.floatValue)
        }
    }

    private suspend fun copyFloatEventSuspend(parser: CborParser) {
        if (config.narrowFloats) {
            writeNarrowedFloatSuspend(parser.floatValue)
            return
        }
        when (parser.floatWidthBytes) {
            2 -> writeFloat16(parser.floatValue)
            4 -> {
                val effectiveFloat = normalizeDoubleZeroIfConfigured(parser.floatValue)
                if (effectiveFloat.isNaN() && config.canonicalizeNaN) {
                    writeCanonicalNaNSuspend()
                    return
                }
                if (config.canonicalMode != CanonicalMode.NONE && effectiveFloat.isNaN()) {
                    throwNonCanonicalNaNError()
                }
                prepareSimpleValueWrite(7, indefinite = false)
                val bits = floatBitsPreservingNaN(effectiveFloat)
                if (bufferLimit - pos < 9) flushBufferSuspend()
                putFixedWidth(0xfa, bits.toLong() and 0xffffffffL, 4)
                completeValueWriteSuspend()
            }
            else -> writeFloat64(parser.floatValue)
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

    // --- Shared non-inline suspend token helpers & synchronous fast-path helpers ---

    private fun canCompleteValueSync(): Boolean {
        if (depth == 0) return true
        val parent = framePool!![depth - 1]
        return !(parent.major == 5 && config.canonicalMode != CanonicalMode.NONE && (parent.indefinite || parent.declaredLength > 0L))
    }

    private fun tryWriteIntTokenFast(
        major: Int,
        unsignedBits: Long,
    ): Boolean {
        if (bufferLimit - pos < 9 || !canCompleteValueSync()) return false
        prepareIntValueWrite(major, unsignedBits)
        putHeaderBits(major, unsignedBits)
        completeValueWriteSync()
        return true
    }

    private fun tryWriteLargeBigIntegerFast(value: BigInteger): Boolean {
        if (deferredBignumTag != 0 || isParentIndefiniteBignum() || !canCompleteValueSync()) return false
        val negative = value.signum() < 0
        val magnitudeItem = if (negative) value.not() else value
        val rawMag = magnitudeItem.toByteArray()
        val firstNonZero = skipLeadingZeros(rawMag, 0, rawMag.size)
        val magLen = rawMag.size - firstNonZero
        if (magLen > bufferLimit - pos - 10) return false
        writeTagBlocking(if (negative) 3L else 2L)
        writeByteStringBlocking(rawMag, firstNonZero, magLen)
        return true
    }

    private fun tryFinishTextAfterPrepareFast(
        text: String,
        utf8Len: Long,
    ): Boolean {
        val availAfterHeader = bufferLimit - pos - 9
        if (availAfterHeader < 0 || utf8Len > availAfterHeader.toLong() || !canCompleteValueSync()) {
            return false
        }
        putHeaderBits(3, utf8Len)
        putUtf8KnownFit(text, utf8Len)
        completeValueWriteSync()
        return true
    }

    private fun putUtf8KnownFit(
        text: String,
        utf8Len: Long,
    ) {
        val charLen = text.length
        val buf = buffer
        var p = pos
        var i = 0
        while (i < charLen) {
            val code = text[i].code
            if (code >= 0x80) break
            buf[p++] = code.toByte()
            i++
        }
        while (i < charLen) {
            val code = text[i++].code
            when {
                code < 0x80 -> buf[p++] = code.toByte()
                code < 0x800 -> {
                    buf[p++] = (0xc0 or (code ushr 6)).toByte()
                    buf[p++] = (0x80 or (code and 0x3f)).toByte()
                }
                code < 0xd800 || code > 0xdfff -> {
                    buf[p++] = (0xe0 or (code ushr 12)).toByte()
                    buf[p++] = (0x80 or ((code ushr 6) and 0x3f)).toByte()
                    buf[p++] = (0x80 or (code and 0x3f)).toByte()
                }
                else -> {
                    val low = text[i++].code
                    val cp = 0x10000 + ((code - 0xd800) shl 10) + (low - 0xdc00)
                    buf[p++] = (0xf0 or (cp ushr 18)).toByte()
                    buf[p++] = (0x80 or ((cp ushr 12) and 0x3f)).toByte()
                    buf[p++] = (0x80 or ((cp ushr 6) and 0x3f)).toByte()
                    buf[p++] = (0x80 or (cp and 0x3f)).toByte()
                }
            }
        }
        pos = p
        bytesWritten += utf8Len
    }

    private suspend fun finishTextAfterPrepareSlowSuspend(
        text: String,
        utf8Len: Long,
    ) {
        if (bufferLimit - pos < 9) flushBufferSuspend()
        putHeaderBits(3, utf8Len)
        if (utf8Len <= (bufferLimit - pos).toLong()) {
            putUtf8KnownFit(text, utf8Len)
        } else {
            writeUtf8ChunkedSuspend(text)
        }
        completeValueWriteSuspend()
    }

    private suspend fun writeFieldIdSlowSuspend(
        id: Long,
        major: Int,
        uBits: Long,
    ) {
        prepareExplicitFieldId(id, major, uBits)
        if (bufferLimit - pos < 9) flushBufferSuspend()
        putHeaderBits(major, uBits)
        completeValueWriteSuspend()
    }

    private suspend fun writeByteStringSlowSuspend(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ) {
        if (deferredBignumTag != 0 || isParentIndefiniteBignum()) {
            writeByteStringBignumColdSuspend(bytes, offset, length)
            return
        }
        prepareSimpleValueWrite(2, indefinite = false)
        if (bufferLimit - pos < 9) flushBufferSuspend()
        putHeaderBits(2, length.toLong())
        writeRawBytesSuspend(bytes, offset, length)
        completeValueWriteSuspend()
    }

    private suspend fun writeByteStringHeaderSlowSuspend(length: Long) {
        if (deferredBignumTag != 0 || isParentIndefiniteBignum()) {
            writeByteStringHeaderBignumColdSuspend(length)
            return
        }
        prepareSimpleValueWrite(2, indefinite = false)
        if (bufferLimit - pos < 9) flushBufferSuspend()
        putHeaderBits(2, length)
        if (length == 0L) {
            completeValueWriteSuspend()
        } else {
            remainingRawPayloadBytes = length
        }
    }

    private suspend fun writeRawPayloadSlowSuspend(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ) {
        if (activeBignumPayloadTag != 0 || isParentIndefiniteBignum()) {
            writeRawPayloadBignumColdSuspend(bytes, offset, length)
            return
        }
        writeRawBytesSuspend(bytes, offset, length)
        remainingRawPayloadBytes -= length
        if (remainingRawPayloadBytes == 0L) {
            completeValueWriteSuspend()
        }
    }

    private suspend fun writeStartIndefiniteByteStringSlowSuspend() {
        prepareSimpleValueWrite(2, indefinite = true)
        if (pos == bufferLimit) flushBufferSuspend()
        putByte(0x5f)
        pushFrame(major = 2, indefinite = true, size = -1L, useCanonicalSpool = false)
    }

    private suspend fun finishEndIndefiniteByteStringSlowSuspend(top: CborWriteContext) {
        if (top.bignumIndefTag != 0) {
            finishIndefiniteBignumSuspend(top)
            return
        }
        if (pos == bufferLimit) flushBufferSuspend()
        putByte(0xff)
        completeValueWriteSuspend()
    }

    private suspend fun writeStartIndefiniteTextStringSlowSuspend() {
        prepareSimpleValueWrite(3, indefinite = true)
        if (pos == bufferLimit) flushBufferSuspend()
        putByte(0x7f)
        pushFrame(major = 3, indefinite = true, size = -1L, useCanonicalSpool = false)
    }

    private suspend fun finishEndIndefiniteTextStringSlowSuspend() {
        if (pos == bufferLimit) flushBufferSuspend()
        putByte(0xff)
        completeValueWriteSuspend()
    }

    private suspend fun writeStartArraySlowSuspend(size: Long) {
        prepareSimpleValueWrite(4, indefinite = false)
        if (bufferLimit - pos < 9) flushBufferSuspend()
        putHeaderBits(4, size)
        pushFrame(major = 4, indefinite = false, size = size, useCanonicalSpool = false)
    }

    private suspend fun writeStartIndefiniteArraySlowSuspend() {
        prepareSimpleValueWrite(4, indefinite = true)
        if (pos == bufferLimit) flushBufferSuspend()
        putByte(0x9f)
        pushFrame(major = 4, indefinite = true, size = -1L, useCanonicalSpool = false)
    }

    private suspend fun finishEndArraySlowSuspend(wasIndefinite: Boolean) {
        if (wasIndefinite) {
            if (pos == bufferLimit) flushBufferSuspend()
            putByte(0xff)
        }
        completeValueWriteSuspend()
    }

    private suspend fun writeStartMapSlowSuspend(
        size: Long,
        useCanonical: Boolean,
    ) {
        prepareSimpleValueWrite(5, indefinite = false)
        if (bufferLimit - pos < 9) flushBufferSuspend()
        putHeaderBits(5, size)
        if (useCanonical) {
            flushBufferSuspend()
        }
        pushFrame(major = 5, indefinite = false, size = size, useCanonicalSpool = useCanonical)
        if (useCanonical) {
            refreshActiveSpoolBuffer()
        }
    }

    private suspend fun writeStartIndefiniteMapSlowSuspend() {
        if (config.canonicalMode != CanonicalMode.NONE) {
            prepareSimpleValueWrite(5, indefinite = false)
            flushBufferSuspend()
            pushFrame(major = 5, indefinite = true, size = -1L, useCanonicalSpool = true)
            refreshActiveSpoolBuffer()
        } else {
            prepareSimpleValueWrite(5, indefinite = true)
            if (pos == bufferLimit) flushBufferSuspend()
            putByte(0xbf)
            pushFrame(major = 5, indefinite = true, size = -1L, useCanonicalSpool = false)
        }
    }

    private suspend fun finishEndMapSlowSuspend(
        top: CborWriteContext,
        wasCanonical: Boolean,
    ) {
        if (wasCanonical) {
            finishCanonicalEndMapSuspend(top)
        } else if (top.indefinite) {
            if (pos == bufferLimit) flushBufferSuspend()
            putByte(0xff)
        }
        completeValueWriteSuspend()
    }

    private fun tryWriteTagBitsFast(unsignedBits: Long): Boolean {
        if (deferredBignumTag != 0) return false
        val deferBignum = config.normalizeBignums && (unsignedBits == 2L || unsignedBits == 3L)
        if (!deferBignum && bufferLimit - pos < 9) return false
        prepareTagWrite()
        if (deferBignum) {
            deferredBignumTag = unsignedBits.toInt()
        } else {
            putHeaderBits(6, unsignedBits)
        }
        pendingTagCount++
        return true
    }

    private fun tryWriteSingleByteMajor7Fast(initialByte: Int): Boolean {
        if (pos == bufferLimit || !canCompleteValueSync()) return false
        prepareSimpleValueWrite(7, indefinite = false)
        putByte(initialByte)
        completeValueWriteSync()
        return true
    }

    private fun tryWriteSimpleValueFast(u: Int): Boolean {
        require(u !in 24..31) { "Simple values 24 through 31 are reserved" }
        if (bufferLimit - pos < 2 || !canCompleteValueSync()) return false
        prepareSimpleValueWrite(7, indefinite = false)
        putSimpleValueBody(u)
        completeValueWriteSync()
        return true
    }

    private suspend fun writeSimpleValueSlowSuspend(u: Int) {
        prepareSimpleValueWrite(7, indefinite = false)
        if (bufferLimit - pos < 9) flushBufferSuspend()
        putSimpleValueBody(u)
        completeValueWriteSuspend()
    }

    private suspend fun writeFloat16SlowSuspend(value: Double) {
        val bits = prepareFloat16OrNarrow(value)
        if (bits == NARROW_SENTINEL) {
            writeNarrowedFloatSuspend(value)
            return
        }
        if (bufferLimit - pos < 9) flushBufferSuspend()
        putFixedWidth(0xf9, bits, 2)
        completeValueWriteSuspend()
    }

    private suspend fun writeFloat32SlowSuspend(value: Float) {
        if (value.isNaN() && config.canonicalizeNaN) {
            writeCanonicalNaNSuspend()
            return
        }
        val effectiveBits = normalizeFloat32ZeroIfConfigured(value)
        if (config.narrowFloats) {
            writeNarrowedFloatSuspend(singleBitsToDoublePreservingNaN(effectiveBits))
            return
        }
        if (config.canonicalMode != CanonicalMode.NONE && value.isNaN()) {
            throwNonCanonicalNaNError()
        }
        prepareSimpleValueWrite(7, indefinite = false)
        if (bufferLimit - pos < 9) flushBufferSuspend()
        putFixedWidth(0xfa, effectiveBits.toLong() and 0xffffffffL, 4)
        completeValueWriteSuspend()
    }

    private suspend fun writeFloat64SlowSuspend(value: Double) {
        if (value.isNaN() && config.canonicalizeNaN) {
            writeCanonicalNaNSuspend()
            return
        }
        val effectiveValue = normalizeDoubleZeroIfConfigured(value)
        if (config.narrowFloats) {
            writeNarrowedFloatSuspend(effectiveValue)
            return
        }
        if (config.canonicalMode != CanonicalMode.NONE && value.isNaN()) {
            throwNonCanonicalNaNError()
        }
        prepareSimpleValueWrite(7, indefinite = false)
        if (bufferLimit - pos < 9) flushBufferSuspend()
        putFixedWidth(0xfb, effectiveValue.toRawBits(), 8)
        completeValueWriteSuspend()
    }

    private suspend fun writeFloatSlowSuspend(value: Double) {
        if (config.narrowFloats) {
            writeNarrowedFloatSuspend(value)
        } else {
            writeFloat64SlowSuspend(value)
        }
    }

    private suspend fun writeIntTokenSuspend(
        major: Int,
        unsignedBits: Long,
    ) {
        prepareIntValueWrite(major, unsignedBits)
        if (bufferLimit - pos < 9) flushBufferSuspend()
        putHeaderBits(major, unsignedBits)
        completeValueWriteSuspend()
    }

    private suspend fun writeSingleByteMajor7Suspend(initialByte: Int) {
        prepareSimpleValueWrite(7, indefinite = false)
        if (pos == bufferLimit) flushBufferSuspend()
        putByte(initialByte)
        completeValueWriteSuspend()
    }

    private suspend fun writeTagBitsSuspend(unsignedBits: Long) {
        prepareTagWrite()
        if (deferredBignumTag != 0) {
            abortDeferredBignumTag(
                "Bignum tag $deferredBignumTag requires a byte string payload, got nested tag ${unsignedBits.toULong()}",
            )
        }
        if (config.normalizeBignums && (unsignedBits == 2L || unsignedBits == 3L)) {
            deferredBignumTag = unsignedBits.toInt()
        } else {
            if (bufferLimit - pos < 9) flushBufferSuspend()
            putHeaderBits(6, unsignedBits)
        }
        pendingTagCount++
    }

    // --- Cold bignum, canonical map, and float narrowing helpers ---

    private fun writeLargeBigIntegerSync(value: BigInteger) {
        val negative = value.signum() < 0
        val magnitudeItem = if (negative) value.not() else value
        val rawMag = magnitudeItem.toByteArray()
        val firstNonZero = skipLeadingZeros(rawMag, 0, rawMag.size)
        val magLen = rawMag.size - firstNonZero
        writeTagBlocking(if (negative) 3L else 2L)
        writeByteStringBlocking(rawMag, firstNonZero, magLen)
    }

    private suspend fun writeLargeBigIntegerSuspend(value: BigInteger) {
        val negative = value.signum() < 0
        val magnitudeItem = if (negative) value.not() else value
        val rawMag = magnitudeItem.toByteArray()
        val firstNonZero = skipLeadingZeros(rawMag, 0, rawMag.size)
        val magLen = rawMag.size - firstNonZero
        writeTagBitsSuspend(if (negative) 3L else 2L)
        writeByteString(rawMag, firstNonZero, magLen)
    }

    private fun isParentIndefiniteBignum(): Boolean =
        depth > 0 && framePool!![depth - 1].bignumIndefTag != 0

    private fun writeByteStringBignumColdSync(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ) {
        if (deferredBignumTag != 0) {
            writeNormalizedBignumBytesSync(bytes, offset, length)
            return
        }
        appendBytesToIndefiniteBignumSpool(bytes, offset, length)
    }

    private suspend fun writeByteStringBignumColdSuspend(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ) {
        if (deferredBignumTag != 0) {
            writeNormalizedBignumBytesSuspend(bytes, offset, length)
            return
        }
        appendBytesToIndefiniteBignumSpool(bytes, offset, length)
    }

    private fun appendBytesToIndefiniteBignumSpool(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ) {
        checkNotClosed()
        check(remainingRawPayloadBytes == 0L) {
            "Cannot write new CBOR item while $remainingRawPayloadBytes raw payload bytes remain"
        }
        if (pendingTagCount > 0) {
            throw CborException("Indefinite byte string chunks must be untagged definite strings of the same type")
        }
        val parent = framePool!![depth - 1]
        if (length > 0) {
            parent.bignumIndefSpool!!.write(bytes, offset, length)
        }
        parent.completedCount++
    }

    private fun writeNormalizedBignumBytesSync(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ) {
        val bTag = deferredBignumTag
        val hadOuterTags = pendingTagCount > 1
        deferredBignumTag = 0
        val end = offset + length
        val firstNonZero = skipLeadingZeros(bytes, offset, end)
        val minLen = end - firstNonZero
        if (minLen <= 8) {
            val uBits = packBigEndianToLong(bytes, firstNonZero, end)
            val normMajor = if (bTag == 3) 1 else 0
            prepareValueWriteGeneral(
                major = normMajor,
                indefinite = false,
                hasItemTag = false,
                keyKind = if (!hadOuterTags) KEY_UNTAGGED_INT else KEY_COMPLEX,
                rawKeyString = null,
                rawKeyUBits = uBits,
                rawKeyItem = null,
            )
            ensureHeaderSpaceSync()
            putHeaderBits(normMajor, uBits)
            completeValueWriteSync()
        } else {
            prepareSimpleValueWrite(2, indefinite = false)
            ensureHeaderSpaceSync()
            putHeaderBits(6, bTag.toLong())
            ensureHeaderSpaceSync()
            putHeaderBits(2, minLen.toLong())
            writeRawBytesSync(bytes, firstNonZero, minLen)
            completeValueWriteSync()
        }
    }

    private suspend fun writeNormalizedBignumBytesSuspend(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ) {
        val bTag = deferredBignumTag
        val hadOuterTags = pendingTagCount > 1
        deferredBignumTag = 0
        val end = offset + length
        val firstNonZero = skipLeadingZeros(bytes, offset, end)
        val minLen = end - firstNonZero
        if (minLen <= 8) {
            val uBits = packBigEndianToLong(bytes, firstNonZero, end)
            val normMajor = if (bTag == 3) 1 else 0
            prepareValueWriteGeneral(
                major = normMajor,
                indefinite = false,
                hasItemTag = false,
                keyKind = if (!hadOuterTags) KEY_UNTAGGED_INT else KEY_COMPLEX,
                rawKeyString = null,
                rawKeyUBits = uBits,
                rawKeyItem = null,
            )
            if (bufferLimit - pos < 9) flushBufferSuspend()
            putHeaderBits(normMajor, uBits)
            completeValueWriteSuspend()
        } else {
            prepareSimpleValueWrite(2, indefinite = false)
            if (bufferLimit - pos < 9) flushBufferSuspend()
            putHeaderBits(6, bTag.toLong())
            if (bufferLimit - pos < 9) flushBufferSuspend()
            putHeaderBits(2, minLen.toLong())
            writeRawBytesSuspend(bytes, firstNonZero, minLen)
            completeValueWriteSuspend()
        }
    }

    private fun writeByteStringHeaderBignumColdSync(length: Long) {
        if (deferredBignumTag != 0) {
            if (length == 0L) {
                writeNormalizedBignumBytesSync(EMPTY_BYTES, 0, 0)
            } else {
                initStreamingBignumHeader(length)
            }
            return
        }
        prepareIndefiniteBignumChunkHeader(length)
    }

    private suspend fun writeByteStringHeaderBignumColdSuspend(length: Long) {
        if (deferredBignumTag != 0) {
            if (length == 0L) {
                writeNormalizedBignumBytesSuspend(EMPTY_BYTES, 0, 0)
            } else {
                initStreamingBignumHeader(length)
            }
            return
        }
        prepareIndefiniteBignumChunkHeader(length)
    }

    private fun initStreamingBignumHeader(length: Long) {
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
        prepareSimpleValueWrite(2, indefinite = false)
        activeBignumPayloadTag = bTag
        activeBignumPayloadSawNonZero = false
        activeBignumPayloadEmittedHeader = false
        activeBignumPayloadMinLen = 0L
        activeBignumPayloadAccum = 0L
        remainingRawPayloadBytes = length
    }

    private fun prepareIndefiniteBignumChunkHeader(length: Long) {
        checkNotClosed()
        check(remainingRawPayloadBytes == 0L) {
            "Cannot write new CBOR item while $remainingRawPayloadBytes raw payload bytes remain"
        }
        if (pendingTagCount > 0) {
            throw CborException("Indefinite byte string chunks must be untagged definite strings of the same type")
        }
        val parent = framePool!![depth - 1]
        if (length == 0L) {
            parent.completedCount++
        } else {
            remainingRawPayloadBytes = length
        }
    }

    private fun writeRawPayloadBignumColdSync(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ) {
        val parent = currentFrameOrNull()
        if (parent != null && parent.bignumIndefTag != 0) {
            parent.bignumIndefSpool!!.write(bytes, offset, length)
            remainingRawPayloadBytes -= length
            if (remainingRawPayloadBytes == 0L) {
                parent.completedCount++
            }
            return
        }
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
                    ensureHeaderSpaceSync()
                    putHeaderBits(6, activeBignumPayloadTag.toLong())
                    ensureHeaderSpaceSync()
                    putHeaderBits(2, activeBignumPayloadMinLen)
                    activeBignumPayloadEmittedHeader = true
                }
            }
        }
        if (cur < end) {
            val remChunk = end - cur
            if (activeBignumPayloadEmittedHeader) {
                writeRawBytesSync(bytes, cur, remChunk)
            } else {
                activeBignumPayloadAccum = accumBigEndianBytes(activeBignumPayloadAccum, bytes, cur, end)
            }
            remainingRawPayloadBytes -= remChunk
        }
        if (remainingRawPayloadBytes == 0L) {
            val bTag = activeBignumPayloadTag
            activeBignumPayloadTag = 0
            if (!activeBignumPayloadEmittedHeader) {
                ensureHeaderSpaceSync()
                putHeaderBits(if (bTag == 3) 1 else 0, activeBignumPayloadAccum)
            }
            completeValueWriteSync()
        }
    }

    private suspend fun writeRawPayloadBignumColdSuspend(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ) {
        val parent = currentFrameOrNull()
        if (parent != null && parent.bignumIndefTag != 0) {
            parent.bignumIndefSpool!!.write(bytes, offset, length)
            remainingRawPayloadBytes -= length
            if (remainingRawPayloadBytes == 0L) {
                parent.completedCount++
            }
            return
        }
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
                    if (bufferLimit - pos < 9) flushBufferSuspend()
                    putHeaderBits(6, activeBignumPayloadTag.toLong())
                    if (bufferLimit - pos < 9) flushBufferSuspend()
                    putHeaderBits(2, activeBignumPayloadMinLen)
                    activeBignumPayloadEmittedHeader = true
                }
            }
        }
        if (cur < end) {
            val remChunk = end - cur
            if (activeBignumPayloadEmittedHeader) {
                writeRawBytesSuspend(bytes, cur, remChunk)
            } else {
                activeBignumPayloadAccum = accumBigEndianBytes(activeBignumPayloadAccum, bytes, cur, end)
            }
            remainingRawPayloadBytes -= remChunk
        }
        if (remainingRawPayloadBytes == 0L) {
            val bTag = activeBignumPayloadTag
            activeBignumPayloadTag = 0
            if (!activeBignumPayloadEmittedHeader) {
                if (bufferLimit - pos < 9) flushBufferSuspend()
                putHeaderBits(if (bTag == 3) 1 else 0, activeBignumPayloadAccum)
            }
            completeValueWriteSuspend()
        }
    }

    private fun startIndefiniteBignumSpool() {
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
        prepareSimpleValueWrite(2, indefinite = false)
        val frame = pushFrame(major = 2, indefinite = true, size = -1L, useCanonicalSpool = false)
        frame.bignumIndefTag = bTag
        frame.bignumIndefHadOuterTags = hadOuterTags
        val spool = frame.bignumIndefSpool ?: ByteArrayOutputStream(64).also { frame.bignumIndefSpool = it }
        spool.reset()
    }

    private fun finishIndefiniteBignumSync(top: CborWriteContext) {
        val bTag = top.bignumIndefTag
        val magBytes = top.bignumIndefSpool!!.toByteArray()
        top.bignumIndefSpool?.reset()
        top.bignumIndefTag = 0
        val firstNonZero = skipLeadingZeros(magBytes, 0, magBytes.size)
        val minLen = magBytes.size - firstNonZero
        if (minLen <= 8) {
            val uBits = packBigEndianToLong(magBytes, firstNonZero, magBytes.size)
            ensureHeaderSpaceSync()
            putHeaderBits(if (bTag == 3) 1 else 0, uBits)
        } else {
            ensureHeaderSpaceSync()
            putHeaderBits(6, bTag.toLong())
            ensureHeaderSpaceSync()
            putHeaderBits(2, minLen.toLong())
            writeRawBytesSync(magBytes, firstNonZero, minLen)
        }
        completeValueWriteSync()
    }

    private suspend fun finishIndefiniteBignumSuspend(top: CborWriteContext) {
        val bTag = top.bignumIndefTag
        val magBytes = top.bignumIndefSpool!!.toByteArray()
        top.bignumIndefSpool?.reset()
        top.bignumIndefTag = 0
        val firstNonZero = skipLeadingZeros(magBytes, 0, magBytes.size)
        val minLen = magBytes.size - firstNonZero
        if (minLen <= 8) {
            val uBits = packBigEndianToLong(magBytes, firstNonZero, magBytes.size)
            if (bufferLimit - pos < 9) flushBufferSuspend()
            putHeaderBits(if (bTag == 3) 1 else 0, uBits)
        } else {
            if (bufferLimit - pos < 9) flushBufferSuspend()
            putHeaderBits(6, bTag.toLong())
            if (bufferLimit - pos < 9) flushBufferSuspend()
            putHeaderBits(2, minLen.toLong())
            writeRawBytesSuspend(magBytes, firstNonZero, minLen)
        }
        completeValueWriteSuspend()
    }

    private fun finishCanonicalEndMapSync(top: CborWriteContext) {
        refreshActiveSpoolBuffer()
        val spool = top.canonicalSpool!!
        if (top.indefinite) {
            ensureHeaderSpaceSync()
            putHeaderBits(5, spool.entries.size.toLong())
        }
        sortCanonicalSpoolEntries(spool)
        for ((kBytes, vBytes) in spool.entries) {
            writePreCountedBytesSync(kBytes, 0, kBytes.size)
            writePreCountedBytesSync(vBytes, 0, vBytes.size)
        }
        spool.reset()
    }

    private suspend fun finishCanonicalEndMapSuspend(top: CborWriteContext) {
        refreshActiveSpoolBuffer()
        val spool = top.canonicalSpool!!
        if (top.indefinite) {
            if (bufferLimit - pos < 9) flushBufferSuspend()
            putHeaderBits(5, spool.entries.size.toLong())
        }
        sortCanonicalSpoolEntries(spool)
        for ((kBytes, vBytes) in spool.entries) {
            writePreCountedBytesSuspend(kBytes, 0, kBytes.size)
            writePreCountedBytesSuspend(vBytes, 0, vBytes.size)
        }
        spool.reset()
    }

    private fun sortCanonicalSpoolEntries(spool: CborWriteContext.CanonicalMapSpool) {
        val sortOrder =
            if (config.canonicalMode == CanonicalMode.CORE_DETERMINISTIC) {
                CanonicalSortOrder.CORE_DETERMINISTIC
            } else {
                CanonicalSortOrder.LENGTH_FIRST
            }
        spool.entries.sortWith { a, b -> compareEncodedBytes(a.first, b.first, sortOrder) }
    }

    private fun isInsideMapKey(): Boolean {
        val pool = framePool ?: return false
        for (i in 0 until depth) {
            val f = pool[i]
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

    private fun normalizeFloat32ZeroIfConfigured(value: Float): Int {
        val rawBits = value.toRawBits()
        return if ((rawBits and 0x7fffffff) == 0 && shouldCanonicalizeNegativeZero()) 0 else rawBits
    }

    private fun prepareFloat16OrNarrow(value: Double): Long {
        val effectiveValue = normalizeDoubleZeroIfConfigured(value)
        if (config.canonicalizeNaN && effectiveValue.isNaN()) {
            prepareSimpleValueWrite(7, indefinite = false)
            return 0x7e00L
        }
        if (config.narrowFloats) {
            return NARROW_SENTINEL
        }
        val half = doubleToHalfBits(effectiveValue) and 0xffff
        if (config.canonicalMode != CanonicalMode.NONE && effectiveValue.isNaN() && half != 0x7e00) {
            throwNonCanonicalNaNError()
        }
        prepareSimpleValueWrite(7, indefinite = false)
        return half.toLong()
    }

    private fun writeCanonicalNaNSync() {
        prepareSimpleValueWrite(7, indefinite = false)
        ensureHeaderSpaceSync()
        putFixedWidth(0xf9, 0x7e00L, 2)
        completeValueWriteSync()
    }

    private suspend fun writeCanonicalNaNSuspend() {
        prepareSimpleValueWrite(7, indefinite = false)
        if (bufferLimit - pos < 9) flushBufferSuspend()
        putFixedWidth(0xf9, 0x7e00L, 2)
        completeValueWriteSuspend()
    }

    private fun throwNonCanonicalNaNError(): Nothing {
        throw CborException(
            "Non-canonical NaN encoding is not permitted in ${config.canonicalMode} mode; only 0xf97e00 is valid",
        )
    }

    private fun validateNarrowedFloatValue(value: Double): Double {
        val effectiveValue = normalizeDoubleZeroIfConfigured(value)
        if (config.canonicalMode != CanonicalMode.NONE &&
            effectiveValue.isNaN() &&
            !config.canonicalizeNaN &&
            effectiveValue.toRawBits() != 0x7ff8000000000000L
        ) {
            throwNonCanonicalNaNError()
        }
        prepareSimpleValueWrite(7, indefinite = false)
        return effectiveValue
    }

    private fun writeNarrowedFloatSync(value: Double) {
        val effectiveValue = validateNarrowedFloatValue(value)
        ensureHeaderSpaceSync()
        putNarrowedFloatBody(effectiveValue)
        completeValueWriteSync()
    }

    private suspend fun writeNarrowedFloatSuspend(value: Double) {
        val effectiveValue = validateNarrowedFloatValue(value)
        if (bufferLimit - pos < 9) flushBufferSuspend()
        putNarrowedFloatBody(effectiveValue)
        completeValueWriteSuspend()
    }

    private fun putNarrowedFloatBody(value: Double) {
        if (value.isNaN()) {
            putNarrowedNaNBody(value)
            return
        }
        val raw = value.toRawBits()
        val half = doubleToHalfBits(value)
        if (halfBitsToDouble(half).toRawBits() == raw) {
            putFixedWidth(0xf9, (half and 0xffff).toLong(), 2)
            return
        }
        val single = value.toFloat()
        if (single.toDouble().toRawBits() == raw) {
            putFixedWidth(0xfa, single.toRawBits().toLong() and 0xffffffffL, 4)
            return
        }
        putFixedWidth(0xfb, raw, 8)
    }

    private fun putNarrowedNaNBody(value: Double) {
        if (config.canonicalizeNaN) {
            putFixedWidth(0xf9, 0x7e00L, 2)
            return
        }
        val raw = value.toRawBits()
        val signBit = (raw ushr 63).toInt() and 1
        val frac52 = raw and 0x000fffffffffffffL
        if ((frac52 and ((1L shl 42) - 1L)) == 0L && (frac52 ushr 42) != 0L) {
            val half = ((signBit shl 15) or 0x7c00 or (frac52 ushr 42).toInt()) and 0xffff
            if (config.canonicalMode != CanonicalMode.NONE && half != 0x7e00) {
                throwNonCanonicalNaNError()
            }
            putFixedWidth(0xf9, half.toLong(), 2)
            return
        }
        if (config.canonicalMode != CanonicalMode.NONE) {
            throwNonCanonicalNaNError()
        }
        if ((frac52 and ((1L shl 29) - 1L)) == 0L && (frac52 ushr 29) != 0L) {
            val single = (signBit shl 31) or 0x7f800000 or (frac52 ushr 29).toInt()
            putFixedWidth(0xfa, single.toLong() and 0xffffffffL, 4)
            return
        }
        putFixedWidth(0xfb, raw, 8)
    }

    // --- Pooled cursor stack & shared tree encoding (Sync & Suspend) ---

    private class TreeCursor {
        var containers: Array<Any?> = arrayOfNulls(16)
        var indices: IntArray = IntArray(16)
        var flags: ByteArray = ByteArray(16)
        var top: Int = 0

        var payloadKind: Int = PAYLOAD_NONE
        var payloadRef: Any? = null
        var payloadOffset: Long = 0L
        var payloadEnd: Long = 0L
        var payloadIndex: Int = 0

        var savedRetainSlices: Boolean = false
        var savedPrevNegZero: java.util.IdentityHashMap<CborDataItem, Boolean>? = null
        var hasSavedPrevNegZero: Boolean = false

        fun push(
            container: Any,
            index: Int,
            flag: Int,
        ) {
            val t = top
            if (t == containers.size) {
                grow()
            }
            containers[t] = container
            indices[t] = index
            flags[t] = flag.toByte()
            top = t + 1
        }

        fun insertAt(
            slotIndex: Int,
            container: Any,
            index: Int,
            flag: Int,
        ) {
            val t = top
            if (t == containers.size) {
                grow()
            }
            for (i in t downTo slotIndex + 1) {
                containers[i] = containers[i - 1]
                indices[i] = indices[i - 1]
                flags[i] = flags[i - 1]
            }
            containers[slotIndex] = container
            indices[slotIndex] = index
            flags[slotIndex] = flag.toByte()
            top = t + 1
        }

        fun pop(slot: Int) {
            containers[slot] = null
            top = slot
        }

        fun clearPayload() {
            payloadKind = PAYLOAD_NONE
            payloadRef = null
            payloadOffset = 0L
            payloadEnd = 0L
            payloadIndex = 0
        }

        fun reset() {
            for (i in 0 until top) {
                containers[i] = null
            }
            top = 0
            clearPayload()
            savedRetainSlices = false
            savedPrevNegZero = null
            hasSavedPrevNegZero = false
        }

        private fun grow() {
            val newCap = containers.size shl 1
            containers = containers.copyOf(newCap)
            indices = indices.copyOf(newCap)
            flags = flags.copyOf(newCap)
        }
    }

    private fun acquireTreeCursor(): TreeCursor {
        if (!primaryTreeCursorInUse) {
            primaryTreeCursorInUse = true
            val cur = primaryTreeCursor ?: TreeCursor().also { primaryTreeCursor = it }
            cur.top = 0
            return cur
        }
        return TreeCursor()
    }

    private fun releaseTreeCursor(cursor: TreeCursor) {
        cursor.reset()
        if (cursor === primaryTreeCursor) {
            primaryTreeCursorInUse = false
        }
    }

    private fun acquireSyncTreeCursor(): TreeCursor {
        val pooled = syncTreeCursorPool.get()
        if (pooled != null) {
            syncTreeCursorPool.set(null)
            return pooled
        }
        return TreeCursor()
    }

    private fun releaseSyncTreeCursor(cursor: TreeCursor) {
        cursor.reset()
        if (cursor.containers.size <= 256) {
            syncTreeCursorPool.set(cursor)
        }
    }

    @JvmSynthetic
    internal fun writeDataItemTreeSync(
        root: CborDataItem,
        initialInMapKey: Boolean = isInsideMapKey(),
    ) {
        val retainSlices = config.retainParsedSlices && config.canonicalMode == CanonicalMode.NONE
        val prevNegZero = activeNegZeroBypass
        if (retainSlices &&
            (config.canonicalizeNegativeZero || config.canonicalizeNaN) &&
            !root.isRawSliceLocked &&
            prevNegZero == null
        ) {
            activeNegZeroBypass =
                CborDirectEncoder.collectFloatNormalizationBypassMap(
                    root,
                    config.canonicalizeNegativeZero,
                    config.canonicalizeNaN,
                )
        }
        val cursor = acquireSyncTreeCursor()
        try {
            if (!emitOrPushTreeItemSync(cursor, root, initialInMapKey, retainSlices)) {
                return
            }
            while (cursor.top > 0) {
                val slot = cursor.top - 1
                val flag = cursor.flags[slot].toInt() and 0xff
                val kind = flag and CURSOR_KIND_MASK
                val inMapKey = (flag and CURSOR_IN_MAP_KEY_BIT) != 0
                when (kind) {
                    CURSOR_KIND_ARRAY -> {
                        @Suppress("UNCHECKED_CAST")
                        val list = cursor.containers[slot] as List<CborDataItem>
                        var idx = cursor.indices[slot]
                        val size = list.size
                        var descended = false
                        while (idx < size) {
                            val child = list[idx++]
                            if (emitOrPushTreeItemSync(cursor, child, inMapKey, retainSlices)) {
                                cursor.indices[slot] = idx
                                descended = true
                                break
                            }
                        }
                        if (!descended) {
                            popCursorContainerSync(cursor, slot, flag)
                        }
                    }
                    CURSOR_KIND_MAP_ITER -> {
                        @Suppress("UNCHECKED_CAST")
                        val iter = cursor.containers[slot] as Iterator<Map.Entry<CborDataItem, CborDataItem>>
                        var descended = false
                        while (iter.hasNext()) {
                            val entry = iter.next()
                            val key = entry.key
                            val value = entry.value
                            if (emitOrPushTreeItemSync(cursor, key, true, retainSlices)) {
                                val valFlag = CURSOR_KIND_PENDING_ITEM or (if (inMapKey) CURSOR_IN_MAP_KEY_BIT else 0)
                                insertPendingBelowTop(cursor, value, valFlag)
                                descended = true
                                break
                            }
                            if (emitOrPushTreeItemSync(cursor, value, inMapKey, retainSlices)) {
                                descended = true
                                break
                            }
                        }
                        if (!descended) {
                            popCursorContainerSync(cursor, slot, flag)
                        }
                    }
                    CURSOR_KIND_MAP_PAIRS -> stepMapPairsCursorSync(cursor, slot, flag, inMapKey, retainSlices)
                    CURSOR_KIND_CANONICAL_MAP -> stepCanonicalMapCursorSync(cursor, slot, flag, inMapKey, retainSlices)
                    else -> {
                        val item = cursor.containers[slot] as CborDataItem
                        cursor.pop(slot)
                        emitOrPushTreeItemSync(cursor, item, inMapKey, retainSlices)
                    }
                }
            }
        } finally {
            activeNegZeroBypass = prevNegZero
            releaseSyncTreeCursor(cursor)
        }
    }

    private fun insertPendingBelowTop(
        cursor: TreeCursor,
        pendingItem: CborDataItem,
        pendingFlag: Int,
    ) {
        val topSlot = cursor.top - 1
        val topContainer = cursor.containers[topSlot]!!
        val topIndex = cursor.indices[topSlot]
        val topFlag = cursor.flags[topSlot].toInt() and 0xff
        cursor.containers[topSlot] = pendingItem
        cursor.indices[topSlot] = 0
        cursor.flags[topSlot] = pendingFlag.toByte()
        cursor.push(topContainer, topIndex, topFlag)
    }

    private fun popCursorContainerSync(
        cursor: TreeCursor,
        slot: Int,
        flag: Int,
    ) {
        cursor.pop(slot)
        if ((flag and CURSOR_WRITE_BREAK_BIT) != 0) {
            if (pos == bufferLimit) flushBufferSync()
            putByte(0xff)
        }
    }

    private fun stepMapPairsCursorSync(
        cursor: TreeCursor,
        slot: Int,
        flag: Int,
        inMapKey: Boolean,
        retainSlices: Boolean,
    ) {
        @Suppress("UNCHECKED_CAST")
        val pairs = cursor.containers[slot] as List<Pair<CborDataItem, CborDataItem>>
        var idx = cursor.indices[slot]
        val size = pairs.size
        while (idx < size) {
            val (key, value) = pairs[idx++]
            if (emitOrPushTreeItemSync(cursor, key, true, retainSlices)) {
                cursor.indices[slot] = idx
                val valFlag = CURSOR_KIND_PENDING_ITEM or (if (inMapKey) CURSOR_IN_MAP_KEY_BIT else 0)
                insertPendingBelowTop(cursor, value, valFlag)
                return
            }
            if (emitOrPushTreeItemSync(cursor, value, inMapKey, retainSlices)) {
                cursor.indices[slot] = idx
                return
            }
        }
        popCursorContainerSync(cursor, slot, flag)
    }

    private fun stepCanonicalMapCursorSync(
        cursor: TreeCursor,
        slot: Int,
        flag: Int,
        inMapKey: Boolean,
        retainSlices: Boolean,
    ) {
        @Suppress("UNCHECKED_CAST")
        val sorted = cursor.containers[slot] as List<Pair<ByteArray, CborDataItem>>
        var idx = cursor.indices[slot]
        val size = sorted.size
        while (idx < size) {
            val (keyBytes, valueItem) = sorted[idx++]
            writeRawBytesSync(keyBytes, 0, keyBytes.size)
            if (emitOrPushTreeItemSync(cursor, valueItem, inMapKey, retainSlices)) {
                cursor.indices[slot] = idx
                return
            }
        }
        popCursorContainerSync(cursor, slot, flag)
    }

    private fun emitOrPushTreeItemSync(
        cursor: TreeCursor,
        item: CborDataItem,
        inMapKey: Boolean,
        retainSlices: Boolean,
    ): Boolean {
        val rawBody = item.rawWireOrNull()
        if (rawBody != null && (retainSlices || item.isRawSliceLocked)) {
            if (tryWriteFullRawSliceSync(item, rawBody, inMapKey, retainSlices)) {
                return false
            }
        }
        if (item.tag != null) {
            return emitOrPushTaggedItemSync(cursor, item, inMapKey, retainSlices)
        }
        return when (item) {
            is CborInteger -> {
                ensureHeaderSpaceSync()
                putHeaderBits(item.majorType.value, item.ulongValue.toLong())
                false
            }
            is CborByteString -> {
                emitByteStringBodySync(item, retainSlices)
                false
            }
            is CborTextString -> {
                emitTextStringBodySync(item, retainSlices)
                false
            }
            is CborSimpleValue -> {
                emitSimpleValueItemSync(item)
                false
            }
            is CborFloat -> {
                emitFloatItemSync(item, inMapKey)
                false
            }
            is CborArray -> pushArrayContainerSync(cursor, item, inMapKey)
            is CborMap -> pushMapContainerSync(cursor, item, inMapKey)
        }
    }

    private fun emitOrPushTaggedItemSync(
        cursor: TreeCursor,
        item: CborDataItem,
        inMapKey: Boolean,
        retainSlices: Boolean,
    ): Boolean {
        val innerTag = item.tag!!
        if (config.normalizeBignums && !item.isRawSliceLocked) {
            CborBignum.validateNormalizableTagChain(item)
            if (item is CborByteString && (innerTag.ulongValue == 2uL || innerTag.ulongValue == 3uL)) {
                emitNormalizedBignumItemSync(item, innerTag)
                return false
            }
        }
        writeTagChainSync(innerTag, retainSlices)
        val rawBody = item.rawWireOrNull()
        if (retainSlices && rawBody != null && !shouldBypassRetainedSliceForZero(item, inMapKey)) {
            writeRawWireSync(rawBody)
            return false
        }
        return when (item) {
            is CborInteger -> {
                ensureHeaderSpaceSync()
                putHeaderBits(item.majorType.value, item.ulongValue.toLong())
                false
            }
            is CborByteString -> {
                emitByteStringBodySync(item, retainSlices)
                false
            }
            is CborTextString -> {
                emitTextStringBodySync(item, retainSlices)
                false
            }
            is CborSimpleValue -> {
                emitSimpleValueItemSync(item)
                false
            }
            is CborFloat -> {
                emitFloatItemSync(item, inMapKey)
                false
            }
            is CborArray -> pushArrayContainerSync(cursor, item, inMapKey)
            is CborMap -> pushMapContainerSync(cursor, item, inMapKey)
        }
    }

    private fun pushArrayContainerSync(
        cursor: TreeCursor,
        item: CborArray,
        inMapKey: Boolean,
    ): Boolean {
        val allowIndefinite = !config.definiteLengthsOnly || item.preserveIndefiniteFraming
        val streamingFlow = if (allowIndefinite) item.streamingFlowOrNull() else null
        if (streamingFlow != null) {
            emitStreamingArraySync(streamingFlow, inMapKey)
            return false
        }
        val elements = item.readOnlyItems()
        val keyBit = if (inMapKey) CURSOR_IN_MAP_KEY_BIT else 0
        if (item.chunked && allowIndefinite) {
            if (elements.isEmpty()) {
                ensureHeaderSpaceSync()
                putByte(0x9f)
                putByte(0xff)
                return false
            }
            if (pos == bufferLimit) flushBufferSync()
            putByte(0x9f)
            cursor.push(elements, 0, CURSOR_KIND_ARRAY or keyBit or CURSOR_WRITE_BREAK_BIT)
            return true
        }
        if (elements.isEmpty()) {
            if (pos == bufferLimit) flushBufferSync()
            putByte(0x80)
            return false
        }
        ensureHeaderSpaceSync()
        putHeaderBits(4, elements.size.toLong())
        cursor.push(elements, 0, CURSOR_KIND_ARRAY or keyBit)
        return true
    }

    private fun pushMapContainerSync(
        cursor: TreeCursor,
        item: CborMap,
        inMapKey: Boolean,
    ): Boolean {
        val keyBit = if (inMapKey) CURSOR_IN_MAP_KEY_BIT else 0
        if (config.canonicalMode != CanonicalMode.NONE) {
            if (item.internalEntryPairs() == null) {
                val entries = item.readOnlyItems()
                if (CanonicalKeyCompare.canStreamCanonicalMapDirectly(item, entries, config)) {
                    if (entries.isEmpty()) {
                        if (pos == bufferLimit) flushBufferSync()
                        putByte(0xa0)
                        return false
                    }
                    ensureHeaderSpaceSync()
                    putHeaderBits(5, entries.size.toLong())
                    cursor.push(entries.entries.iterator(), 0, CURSOR_KIND_MAP_ITER or keyBit)
                    return true
                }
            }
            val encodedEntries = buildCanonicalMapEntries(item)
            ensureHeaderSpaceSync()
            putHeaderBits(5, encodedEntries.size.toLong())
            if (encodedEntries.isEmpty()) return false
            cursor.push(encodedEntries, 0, CURSOR_KIND_CANONICAL_MAP or keyBit)
            return true
        }
        if (!config.definiteLengthsOnly) {
            val streamingFlow = item.streamingFlowOrNull()
            if (streamingFlow != null) {
                emitStreamingMapSync(streamingFlow, inMapKey)
                return false
            }
        }
        val rawPairs = item.internalEntryPairs()
        if (rawPairs != null) {
            if (!config.allowDuplicateMapKeys) {
                validatePlainMapPairUniqueKeys(rawPairs, config.normalizeBignums, config.canonicalizeNaN)
            }
            if (item.chunked && !config.definiteLengthsOnly) {
                if (rawPairs.isEmpty()) {
                    ensureHeaderSpaceSync()
                    putByte(0xbf)
                    putByte(0xff)
                    return false
                }
                if (pos == bufferLimit) flushBufferSync()
                putByte(0xbf)
                cursor.push(rawPairs, 0, CURSOR_KIND_MAP_PAIRS or keyBit or CURSOR_WRITE_BREAK_BIT)
                return true
            }
            if (rawPairs.isEmpty()) {
                if (pos == bufferLimit) flushBufferSync()
                putByte(0xa0)
                return false
            }
            ensureHeaderSpaceSync()
            putHeaderBits(5, rawPairs.size.toLong())
            cursor.push(rawPairs, 0, CURSOR_KIND_MAP_PAIRS or keyBit)
            return true
        }
        val entries = item.readOnlyItems()
        if (!config.allowDuplicateMapKeys) {
            validatePlainCborMapUniqueKeys(item, entries, config.normalizeBignums, config.canonicalizeNaN)
        }
        if (item.chunked && !config.definiteLengthsOnly) {
            if (entries.isEmpty()) {
                ensureHeaderSpaceSync()
                putByte(0xbf)
                putByte(0xff)
                return false
            }
            if (pos == bufferLimit) flushBufferSync()
            putByte(0xbf)
            cursor.push(entries.entries.iterator(), 0, CURSOR_KIND_MAP_ITER or keyBit or CURSOR_WRITE_BREAK_BIT)
            return true
        }
        if (entries.isEmpty()) {
            if (pos == bufferLimit) flushBufferSync()
            putByte(0xa0)
            return false
        }
        ensureHeaderSpaceSync()
        putHeaderBits(5, entries.size.toLong())
        cursor.push(entries.entries.iterator(), 0, CURSOR_KIND_MAP_ITER or keyBit)
        return true
    }

    private fun emitByteStringBodySync(
        item: CborByteString,
        retainSlices: Boolean,
    ) {
        if (!item.chunked) {
            val cached = item.cachedBufferOrNull()
            if (cached != null) {
                val len = cached.limit
                ensureHeaderSpaceSync()
                putHeaderBits(2, len)
                writeSegmentSync(cached.rawMemorySegment(), 0L, len)
                return
            }
            val encoded = item.cbor
            if (encoded != null) {
                val hdr =
                    AdditionalInfo
                        .ofByte(encoded.readByte(0))
                        .definiteHeaderSize("Invalid byte string header")
                        .toLong()
                val len = encoded.byteSize() - hdr
                ensureHeaderSpaceSync()
                putHeaderBits(2, len)
                writeSegmentSync(encoded, hdr, len)
                return
            }
            val buf = item.longByteBuffer
            val len = buf.limit
            ensureHeaderSpaceSync()
            putHeaderBits(2, len)
            writeSegmentSync(buf.rawMemorySegment(), 0L, len)
            return
        }
        emitChunkedByteStringSync(item, retainSlices)
    }

    private fun emitChunkedByteStringSync(
        item: CborByteString,
        retainSlices: Boolean,
    ) {
        if (!config.definiteLengthsOnly) {
            val streamingFlow = item.streamingFlowOrNull()
            if (streamingFlow != null) {
                emitStreamingByteStringSync(streamingFlow, retainSlices)
                return
            }
            if (pos == bufferLimit) flushBufferSync()
            putByte(0x5f)
            for (chunk in item.previewChunks()) {
                emitByteStringChunkSync(chunk, retainSlices)
            }
            if (pos == bufferLimit) flushBufferSync()
            putByte(0xff)
        } else {
            val chunks = item.previewChunks()
            var total = 0L
            for (i in 0 until chunks.size) {
                total += definiteByteStringPayloadLength(chunks[i])
            }
            ensureHeaderSpaceSync()
            putHeaderBits(2, total)
            for (i in 0 until chunks.size) {
                writeDefiniteByteStringPayloadSync(chunks[i])
            }
        }
    }

    private fun definiteByteStringPayloadLength(chunk: CborByteString): Long {
        if (chunk.chunked || chunk.tag != null) {
            throw CborException("Byte string chunks must be untagged and definite")
        }
        val cached = chunk.cachedBufferOrNull()
        if (cached != null) return cached.limit
        val encoded = chunk.cbor
        if (encoded != null) {
            val hdr =
                AdditionalInfo
                    .ofByte(encoded.readByte(0))
                    .definiteHeaderSize("Invalid byte string header")
                    .toLong()
            return encoded.byteSize() - hdr
        }
        return chunk.longByteBuffer.limit
    }

    private fun writeDefiniteByteStringPayloadSync(chunk: CborByteString) {
        val cached = chunk.cachedBufferOrNull()
        if (cached != null) {
            writeSegmentSync(cached.rawMemorySegment(), 0L, cached.limit)
            return
        }
        val encoded = chunk.cbor
        if (encoded != null) {
            val hdr =
                AdditionalInfo
                    .ofByte(encoded.readByte(0))
                    .definiteHeaderSize("Invalid byte string header")
                    .toLong()
            writeSegmentSync(encoded, hdr, encoded.byteSize() - hdr)
            return
        }
        val buf = chunk.longByteBuffer
        writeSegmentSync(buf.rawMemorySegment(), 0L, buf.limit)
    }

    private fun emitByteStringChunkSync(
        chunk: CborByteString,
        retainSlices: Boolean,
    ) {
        if (chunk.chunked || chunk.tag != null) {
            throw CborException("Byte string chunks must be untagged and definite")
        }
        val chunkWire = chunk.rawWireOrNull()
        if (retainSlices && chunkWire != null) {
            writeRawWireSync(chunkWire)
        } else {
            emitByteStringBodySync(chunk, retainSlices = false)
        }
    }

    private fun emitTextStringBodySync(
        item: CborTextString,
        retainSlices: Boolean,
    ) {
        if (!item.chunked) {
            val cached = item.cachedBufferOrNull()
            if (cached != null) {
                val len = cached.limit
                ensureHeaderSpaceSync()
                putHeaderBits(3, len)
                writeSegmentSync(cached.rawMemorySegment(), 0L, len)
                return
            }
            val encoded = item.cbor
            if (encoded != null) {
                val hdr =
                    AdditionalInfo
                        .ofByte(encoded.readByte(0))
                        .definiteHeaderSize("Invalid text string header")
                        .toLong()
                val len = encoded.byteSize() - hdr
                ensureHeaderSpaceSync()
                putHeaderBits(3, len)
                writeSegmentSync(encoded, hdr, len)
                return
            }
            val cachedStr = item.cachedValueOrNull()
            if (cachedStr != null) {
                writeUtf8WithHeaderSync(cachedStr)
                return
            }
            val buf = item.longByteBuffer
            val len = buf.limit
            ensureHeaderSpaceSync()
            putHeaderBits(3, len)
            writeSegmentSync(buf.rawMemorySegment(), 0L, len)
            return
        }
        emitChunkedTextStringSync(item, retainSlices)
    }

    private fun emitChunkedTextStringSync(
        item: CborTextString,
        retainSlices: Boolean,
    ) {
        if (!config.definiteLengthsOnly) {
            val streamingFlow = item.streamingFlowOrNull()
            if (streamingFlow != null) {
                emitStreamingTextStringSync(streamingFlow, retainSlices)
                return
            }
            if (pos == bufferLimit) flushBufferSync()
            putByte(0x7f)
            for (chunk in item.previewChunks()) {
                emitTextStringChunkSync(chunk, retainSlices)
            }
            if (pos == bufferLimit) flushBufferSync()
            putByte(0xff)
        } else {
            writeUtf8WithHeaderSync(item.value)
        }
    }

    private fun emitTextStringChunkSync(
        chunk: CborTextString,
        retainSlices: Boolean,
    ) {
        if (chunk.chunked || chunk.tag != null) {
            throw CborException("Text string chunks must be untagged and definite")
        }
        val chunkWire = chunk.rawWireOrNull()
        if (retainSlices && chunkWire != null) {
            writeRawWireSync(chunkWire)
        } else {
            emitTextStringBodySync(chunk, retainSlices = false)
        }
    }

    // --- Lazy Flow draining helpers for rare Flow-backed nodes encountered in writeDataItemTreeSync ---

    private fun emitStreamingByteStringSync(
        streamingFlow: Flow<CborByteString>,
        retainSlices: Boolean,
    ) {
        if (pos == bufferLimit) flushBufferSync()
        putByte(0x5f)
        runBlocking {
            streamingFlow.collect { chunk -> emitByteStringChunkSync(chunk, retainSlices) }
        }
        if (pos == bufferLimit) flushBufferSync()
        putByte(0xff)
    }

    private fun emitStreamingTextStringSync(
        streamingFlow: Flow<CborTextString>,
        retainSlices: Boolean,
    ) {
        if (pos == bufferLimit) flushBufferSync()
        putByte(0x7f)
        runBlocking {
            streamingFlow.collect { chunk -> emitTextStringChunkSync(chunk, retainSlices) }
        }
        if (pos == bufferLimit) flushBufferSync()
        putByte(0xff)
    }

    private fun emitStreamingArraySync(
        streamingFlow: Flow<CborDataItem>,
        curInMapKey: Boolean,
    ) {
        if (pos == bufferLimit) flushBufferSync()
        putByte(0x9f)
        runBlocking {
            streamingFlow.collect { child -> writeDataItemTreeSync(child, curInMapKey) }
        }
        if (pos == bufferLimit) flushBufferSync()
        putByte(0xff)
    }

    private fun emitStreamingMapSync(
        streamingFlow: Flow<Pair<CborDataItem, CborDataItem>>,
        curInMapKey: Boolean,
    ) {
        if (pos == bufferLimit) flushBufferSync()
        putByte(0xbf)
        val seenFlowKeys = if (config.allowDuplicateMapKeys) null else HashSet<CborDataItem>()
        runBlocking {
            streamingFlow.collect { (k, v) ->
                recordFlowMapKeyIfUnique(seenFlowKeys, k)
                writeDataItemTreeSync(k, true)
                writeDataItemTreeSync(v, curInMapKey)
            }
        }
        if (pos == bufferLimit) flushBufferSync()
        putByte(0xff)
    }

    private fun recordFlowMapKeyIfUnique(
        seenFlowKeys: HashSet<CborDataItem>?,
        key: CborDataItem,
    ) {
        if (seenFlowKeys == null) return
        if (!key.isRawSliceLocked && config.normalizeBignums && key.tag != null) {
            CborBignum.validateNormalizableTagChain(key)
        }
        val checkKey =
            if (!key.isRawSliceLocked && config.normalizeBignums && key is CborByteString &&
                key.tag != null && (key.tag.ulongValue == 2uL || key.tag.ulongValue == 3uL)
            ) {
                normalizeBignumItemForKey(key)
            } else if (!key.isRawSliceLocked && config.canonicalizeNaN && key is CborFloat && key.value.isNaN()) {
                CborFloat(Double.NaN, CborOtherType.IEEE_754_HALF_PRECISION_FLOAT, key.tag)
            } else {
                key
            }
        if (!seenFlowKeys.add(checkKey)) {
            throw CborException("Duplicate map key ${previewCborItem(checkKey)}")
        }
    }

    // --- Resumable synchronous chunk cursor & suspend slow-path handoff (< 1,500 B per method) ---

    private fun initTreeCursorForRoot(root: CborDataItem): TreeCursor {
        val retainSlices = config.retainParsedSlices && config.canonicalMode == CanonicalMode.NONE
        val prevNegZero = activeNegZeroBypass
        if (retainSlices &&
            (config.canonicalizeNegativeZero || config.canonicalizeNaN) &&
            !root.isRawSliceLocked &&
            prevNegZero == null
        ) {
            activeNegZeroBypass =
                CborDirectEncoder.collectFloatNormalizationBypassMap(
                    root,
                    config.canonicalizeNegativeZero,
                    config.canonicalizeNaN,
                )
        }
        val cursor = acquireTreeCursor()
        cursor.savedRetainSlices = retainSlices
        cursor.savedPrevNegZero = prevNegZero
        cursor.hasSavedPrevNegZero = true
        return cursor
    }

    private fun restoreAndReleaseTreeCursor(cursor: TreeCursor) {
        if (cursor.hasSavedPrevNegZero) {
            activeNegZeroBypass = cursor.savedPrevNegZero
        }
        releaseTreeCursor(cursor)
    }

    private suspend fun writeDataItemTreeSuspend(
        root: CborDataItem,
        initialInMapKey: Boolean = isInsideMapKey(),
    ) {
        val cursor = initTreeCursorForRoot(root)
        var handedOff = false
        val status: Int
        try {
            status = drainTreeCursorUntilSuspend(cursor, root, initialInMapKey, cursor.savedRetainSlices)
            if (status == DRAIN_DONE) {
                return
            }
            handedOff = true
        } finally {
            if (!handedOff) {
                restoreAndReleaseTreeCursor(cursor)
            }
        }
        finishTreeCursorSlowSuspend(cursor, status, completeValueAfter = false)
    }

    private suspend fun finishTreeCursorSlowSuspend(
        cursor: TreeCursor,
        initialStatus: Int,
        completeValueAfter: Boolean,
    ) {
        try {
            val retainSlices = cursor.savedRetainSlices
            var status = initialStatus
            while (status != DRAIN_DONE) {
                if (status == DRAIN_NEED_FLUSH) {
                    flushBufferSuspend()
                    if (cursor.payloadKind == PAYLOAD_NONE && cursor.top > 0) {
                        handleOversizedPendingTagChainSuspend(cursor, retainSlices)
                    }
                    status = drainTreeCursorUntilSuspend(cursor, null, false, retainSlices)
                } else {
                    emitPendingActiveFlowItemSuspend(cursor, retainSlices)
                    status = drainTreeCursorUntilSuspend(cursor, null, false, retainSlices)
                }
            }
        } finally {
            restoreAndReleaseTreeCursor(cursor)
        }
        if (completeValueAfter) {
            completeValueWriteSuspend()
        }
    }

    private suspend fun handleOversizedPendingTagChainSuspend(
        cursor: TreeCursor,
        retainSlices: Boolean,
    ) {
        val slot = cursor.top - 1
        val flag = cursor.flags[slot].toInt() and 0xff
        if ((flag and CURSOR_PENDING_BREAK_BIT) != 0) return
        if ((flag and CURSOR_KIND_MASK) != CURSOR_KIND_PENDING_ITEM) return
        if ((flag and CURSOR_TAG_DONE_BIT) != 0) return
        val item = cursor.containers[slot] as CborDataItem
        val tag = item.tag ?: return
        if (canWriteTagChainNoFlush(tag, retainSlices, bufferLimit - pos - 9)) return
        if (config.normalizeBignums && !item.isRawSliceLocked) {
            CborBignum.validateNormalizableTagChain(item)
            if (item is CborByteString && (tag.ulongValue == 2uL || tag.ulongValue == 3uL)) {
                cursor.pop(slot)
                emitNormalizedBignumItemSuspend(item, tag)
                return
            }
        }
        writeTagChainSuspend(tag, retainSlices)
        cursor.flags[slot] = (flag or CURSOR_TAG_DONE_BIT).toByte()
    }

    private fun hasPendingFlowAtTop(cursor: TreeCursor): Boolean {
        val slot = cursor.top - 1
        val flag = cursor.flags[slot].toInt() and 0xff
        if ((flag and CURSOR_PENDING_BREAK_BIT) != 0) return false
        if ((flag and CURSOR_KIND_MASK) != CURSOR_KIND_PENDING_ITEM) return false
        val item = cursor.containers[slot] as CborDataItem
        return hasActiveStreamingFlow(item)
    }

    private fun hasActiveStreamingFlow(item: CborDataItem): Boolean =
        when (item) {
            is CborArray -> (!config.definiteLengthsOnly || item.preserveIndefiniteFraming) && item.streamingFlowOrNull() != null
            is CborMap -> config.canonicalMode == CanonicalMode.NONE && !config.definiteLengthsOnly && item.streamingFlowOrNull() != null
            is CborByteString -> !config.definiteLengthsOnly && item.streamingFlowOrNull() != null
            is CborTextString -> !config.definiteLengthsOnly && item.streamingFlowOrNull() != null
            else -> false
        }

    private suspend fun emitPendingActiveFlowItemSuspend(
        cursor: TreeCursor,
        retainSlices: Boolean,
    ) {
        val slot = cursor.top - 1
        val flag = cursor.flags[slot].toInt() and 0xff
        val inMapKey = (flag and CURSOR_IN_MAP_KEY_BIT) != 0
        val tagsDone = (flag and CURSOR_TAG_DONE_BIT) != 0
        val item = cursor.containers[slot] as CborDataItem
        cursor.pop(slot)
        if (!tagsDone && item.tag != null) {
            if (config.normalizeBignums && !item.isRawSliceLocked) {
                CborBignum.validateNormalizableTagChain(item)
            }
            writeTagChainSuspend(item.tag, retainSlices)
        }
        when (item) {
            is CborArray -> {
                if (pos == bufferLimit) flushBufferSuspend()
                putByte(0x9f)
                item.streamingFlowOrNull()!!.collect { child -> writeDataItemTreeSuspend(child, inMapKey) }
                if (pos == bufferLimit) flushBufferSuspend()
                putByte(0xff)
            }
            is CborMap -> emitStreamingMapSuspend(item.streamingFlowOrNull()!!, inMapKey)
            is CborByteString -> {
                if (pos == bufferLimit) flushBufferSuspend()
                putByte(0x5f)
                item.streamingFlowOrNull()!!.collect { chunk -> emitByteStringChunkFlowSuspend(chunk, retainSlices) }
                if (pos == bufferLimit) flushBufferSuspend()
                putByte(0xff)
            }
            is CborTextString -> {
                if (pos == bufferLimit) flushBufferSuspend()
                putByte(0x7f)
                item.streamingFlowOrNull()!!.collect { chunk -> emitTextStringChunkFlowSuspend(chunk, retainSlices) }
                if (pos == bufferLimit) flushBufferSuspend()
                putByte(0xff)
            }
            else -> error("Unexpected Flow item: $item")
        }
    }

    private suspend fun emitByteStringChunkFlowSuspend(
        chunk: CborByteString,
        retainSlices: Boolean,
    ) {
        if (chunk.chunked || chunk.tag != null) {
            throw CborException("Byte string chunks must be untagged and definite")
        }
        val chunkWire = chunk.rawWireOrNull()
        if (retainSlices && chunkWire != null) {
            writeRawWireSuspend(chunkWire)
            return
        }
        val cached = chunk.cachedBufferOrNull()
        if (cached != null) {
            val len = cached.limit
            if (bufferLimit - pos < 9) flushBufferSuspend()
            putHeaderBits(2, len)
            writeSegmentSuspend(cached.rawMemorySegment(), 0L, len)
            return
        }
        val encoded = chunk.cbor
        if (encoded != null) {
            val hdr =
                AdditionalInfo
                    .ofByte(encoded.readByte(0))
                    .definiteHeaderSize("Invalid byte string header")
                    .toLong()
            val len = encoded.byteSize() - hdr
            if (bufferLimit - pos < 9) flushBufferSuspend()
            putHeaderBits(2, len)
            writeSegmentSuspend(encoded, hdr, len)
            return
        }
        val buf = chunk.longByteBuffer
        if (bufferLimit - pos < 9) flushBufferSuspend()
        putHeaderBits(2, buf.limit)
        writeSegmentSuspend(buf.rawMemorySegment(), 0L, buf.limit)
    }

    private suspend fun emitTextStringChunkFlowSuspend(
        chunk: CborTextString,
        retainSlices: Boolean,
    ) {
        if (chunk.chunked || chunk.tag != null) {
            throw CborException("Text string chunks must be untagged and definite")
        }
        val chunkWire = chunk.rawWireOrNull()
        if (retainSlices && chunkWire != null) {
            writeRawWireSuspend(chunkWire)
            return
        }
        val cached = chunk.cachedBufferOrNull()
        if (cached != null) {
            val len = cached.limit
            if (bufferLimit - pos < 9) flushBufferSuspend()
            putHeaderBits(3, len)
            writeSegmentSuspend(cached.rawMemorySegment(), 0L, len)
            return
        }
        val encoded = chunk.cbor
        if (encoded != null) {
            val hdr =
                AdditionalInfo
                    .ofByte(encoded.readByte(0))
                    .definiteHeaderSize("Invalid text string header")
                    .toLong()
            val len = encoded.byteSize() - hdr
            if (bufferLimit - pos < 9) flushBufferSuspend()
            putHeaderBits(3, len)
            writeSegmentSuspend(encoded, hdr, len)
            return
        }
        val text = chunk.cachedValueOrNull()
        if (text != null) {
            val utf8Len = utf8ByteLength(text)
            if (bufferLimit - pos < 9) flushBufferSuspend()
            putHeaderBits(3, utf8Len)
            if (utf8Len <= (bufferLimit - pos).toLong()) {
                putUtf8KnownFit(text, utf8Len)
            } else {
                writeUtf8ChunkedSuspend(text)
            }
            return
        }
        val buf = chunk.longByteBuffer
        if (bufferLimit - pos < 9) flushBufferSuspend()
        putHeaderBits(3, buf.limit)
        writeSegmentSuspend(buf.rawMemorySegment(), 0L, buf.limit)
    }

    private fun drainTreeCursorUntilSuspend(
        cursor: TreeCursor,
        initialRoot: CborDataItem?,
        initialInMapKey: Boolean,
        retainSlices: Boolean,
    ): Int {
        if (cursor.payloadKind != PAYLOAD_NONE) {
            if (!drainResumablePayload(cursor)) {
                return DRAIN_NEED_FLUSH
            }
        }
        if (initialRoot != null) {
            when (emitOrPushTreeItemDrain(cursor, initialRoot, initialInMapKey, retainSlices, tagsAlreadyDone = false)) {
                EMIT_DONE_LEAF -> return DRAIN_DONE
                EMIT_DESCENDED -> {}
                EMIT_NEED_FLUSH -> return DRAIN_NEED_FLUSH
                else -> return DRAIN_ACTIVE_FLOW
            }
        }
        while (cursor.top > 0) {
            val slot = cursor.top - 1
            val flag = cursor.flags[slot].toInt() and 0xff
            if ((flag and CURSOR_PENDING_BREAK_BIT) != 0) {
                if (pos == bufferLimit) return DRAIN_NEED_FLUSH
                cursor.pop(slot)
                putByte(0xff)
                continue
            }
            val kind = flag and CURSOR_KIND_MASK
            val inMapKey = (flag and CURSOR_IN_MAP_KEY_BIT) != 0
            when (kind) {
                CURSOR_KIND_ARRAY -> {
                    val step = stepArrayCursorDrain(cursor, slot, flag, inMapKey, retainSlices)
                    if (step != DRAIN_DONE) return step
                }
                CURSOR_KIND_MAP_ITER -> {
                    val step = stepMapIterCursorDrain(cursor, slot, flag, inMapKey, retainSlices)
                    if (step != DRAIN_DONE) return step
                }
                CURSOR_KIND_MAP_PAIRS -> {
                    val step = stepMapPairsCursorDrain(cursor, slot, flag, inMapKey, retainSlices)
                    if (step != DRAIN_DONE) return step
                }
                CURSOR_KIND_CANONICAL_MAP -> {
                    val step = stepCanonicalMapCursorDrain(cursor, slot, flag, inMapKey, retainSlices)
                    if (step != DRAIN_DONE) return step
                }
                CURSOR_KIND_BYTE_CHUNKS -> {
                    val step = stepByteChunksCursorDrain(cursor, slot, flag, retainSlices)
                    if (step != DRAIN_DONE) return step
                }
                CURSOR_KIND_TEXT_CHUNKS -> {
                    val step = stepTextChunksCursorDrain(cursor, slot, flag, retainSlices)
                    if (step != DRAIN_DONE) return step
                }
                CURSOR_KIND_DEF_BYTE_CHUNKS -> {
                    val step = stepDefiniteByteChunksCursorDrain(cursor, slot, flag)
                    if (step != DRAIN_DONE) return step
                }
                else -> {
                    val item = cursor.containers[slot] as CborDataItem
                    val tagsDone = (flag and CURSOR_TAG_DONE_BIT) != 0
                    cursor.pop(slot)
                    val res = emitOrPushTreeItemDrain(cursor, item, inMapKey, retainSlices, tagsAlreadyDone = tagsDone)
                    if (res == EMIT_NEED_FLUSH) return DRAIN_NEED_FLUSH
                    if (res == EMIT_ACTIVE_FLOW) return DRAIN_ACTIVE_FLOW
                }
            }
        }
        return DRAIN_DONE
    }

    private fun popCursorContainerDrain(
        cursor: TreeCursor,
        slot: Int,
        flag: Int,
    ): Int {
        if ((flag and CURSOR_WRITE_BREAK_BIT) != 0) {
            if (pos == bufferLimit) {
                cursor.flags[slot] = CURSOR_PENDING_BREAK_BIT.toByte()
                return DRAIN_NEED_FLUSH
            }
            cursor.pop(slot)
            putByte(0xff)
            return DRAIN_DONE
        }
        cursor.pop(slot)
        return DRAIN_DONE
    }

    private fun stepArrayCursorDrain(
        cursor: TreeCursor,
        slot: Int,
        flag: Int,
        inMapKey: Boolean,
        retainSlices: Boolean,
    ): Int {
        @Suppress("UNCHECKED_CAST")
        val list = cursor.containers[slot] as List<CborDataItem>
        var idx = cursor.indices[slot]
        val size = list.size
        while (idx < size) {
            val child = list[idx++]
            val res = emitOrPushTreeItemDrain(cursor, child, inMapKey, retainSlices, tagsAlreadyDone = false)
            if (res != EMIT_DONE_LEAF) {
                cursor.indices[slot] = idx
                return when (res) {
                    EMIT_DESCENDED -> DRAIN_DONE
                    EMIT_NEED_FLUSH -> DRAIN_NEED_FLUSH
                    else -> DRAIN_ACTIVE_FLOW
                }
            }
        }
        return popCursorContainerDrain(cursor, slot, flag)
    }

    private fun stepMapIterCursorDrain(
        cursor: TreeCursor,
        slot: Int,
        flag: Int,
        inMapKey: Boolean,
        retainSlices: Boolean,
    ): Int {
        @Suppress("UNCHECKED_CAST")
        val iter = cursor.containers[slot] as Iterator<Map.Entry<CborDataItem, CborDataItem>>
        val valFlag = CURSOR_KIND_PENDING_ITEM or (if (inMapKey) CURSOR_IN_MAP_KEY_BIT else 0)
        while (iter.hasNext()) {
            val entry = iter.next()
            val key = entry.key
            val value = entry.value
            val keyRes = emitOrPushTreeItemDrain(cursor, key, true, retainSlices, tagsAlreadyDone = false)
            if (keyRes != EMIT_DONE_LEAF) {
                cursor.insertAt(slot + 1, value, 0, valFlag)
                return when (keyRes) {
                    EMIT_DESCENDED -> DRAIN_DONE
                    EMIT_NEED_FLUSH -> DRAIN_NEED_FLUSH
                    else -> DRAIN_ACTIVE_FLOW
                }
            }
            val valRes = emitOrPushTreeItemDrain(cursor, value, inMapKey, retainSlices, tagsAlreadyDone = false)
            if (valRes != EMIT_DONE_LEAF) {
                return when (valRes) {
                    EMIT_DESCENDED -> DRAIN_DONE
                    EMIT_NEED_FLUSH -> DRAIN_NEED_FLUSH
                    else -> DRAIN_ACTIVE_FLOW
                }
            }
        }
        return popCursorContainerDrain(cursor, slot, flag)
    }

    private fun stepMapPairsCursorDrain(
        cursor: TreeCursor,
        slot: Int,
        flag: Int,
        inMapKey: Boolean,
        retainSlices: Boolean,
    ): Int {
        @Suppress("UNCHECKED_CAST")
        val pairs = cursor.containers[slot] as List<Pair<CborDataItem, CborDataItem>>
        var idx = cursor.indices[slot]
        val size = pairs.size
        val valFlag = CURSOR_KIND_PENDING_ITEM or (if (inMapKey) CURSOR_IN_MAP_KEY_BIT else 0)
        while (idx < size) {
            val (key, value) = pairs[idx++]
            val keyRes = emitOrPushTreeItemDrain(cursor, key, true, retainSlices, tagsAlreadyDone = false)
            if (keyRes != EMIT_DONE_LEAF) {
                cursor.indices[slot] = idx
                cursor.insertAt(slot + 1, value, 0, valFlag)
                return when (keyRes) {
                    EMIT_DESCENDED -> DRAIN_DONE
                    EMIT_NEED_FLUSH -> DRAIN_NEED_FLUSH
                    else -> DRAIN_ACTIVE_FLOW
                }
            }
            val valRes = emitOrPushTreeItemDrain(cursor, value, inMapKey, retainSlices, tagsAlreadyDone = false)
            if (valRes != EMIT_DONE_LEAF) {
                cursor.indices[slot] = idx
                return when (valRes) {
                    EMIT_DESCENDED -> DRAIN_DONE
                    EMIT_NEED_FLUSH -> DRAIN_NEED_FLUSH
                    else -> DRAIN_ACTIVE_FLOW
                }
            }
        }
        return popCursorContainerDrain(cursor, slot, flag)
    }

    private fun stepCanonicalMapCursorDrain(
        cursor: TreeCursor,
        slot: Int,
        flag: Int,
        inMapKey: Boolean,
        retainSlices: Boolean,
    ): Int {
        @Suppress("UNCHECKED_CAST")
        val sorted = cursor.containers[slot] as List<Pair<ByteArray, CborDataItem>>
        var idx = cursor.indices[slot]
        val size = sorted.size
        val valFlag = CURSOR_KIND_PENDING_ITEM or (if (inMapKey) CURSOR_IN_MAP_KEY_BIT else 0)
        while (idx < size) {
            val (keyBytes, valueItem) = sorted[idx++]
            if (!tryDrainByteArrayPayload(cursor, keyBytes, 0, keyBytes.size)) {
                cursor.indices[slot] = idx
                cursor.insertAt(slot + 1, valueItem, 0, valFlag)
                return DRAIN_NEED_FLUSH
            }
            val valRes = emitOrPushTreeItemDrain(cursor, valueItem, inMapKey, retainSlices, tagsAlreadyDone = false)
            if (valRes != EMIT_DONE_LEAF) {
                cursor.indices[slot] = idx
                return when (valRes) {
                    EMIT_DESCENDED -> DRAIN_DONE
                    EMIT_NEED_FLUSH -> DRAIN_NEED_FLUSH
                    else -> DRAIN_ACTIVE_FLOW
                }
            }
        }
        return popCursorContainerDrain(cursor, slot, flag)
    }

    private fun stepByteChunksCursorDrain(
        cursor: TreeCursor,
        slot: Int,
        flag: Int,
        retainSlices: Boolean,
    ): Int {
        @Suppress("UNCHECKED_CAST")
        val chunks = cursor.containers[slot] as List<CborByteString>
        var idx = cursor.indices[slot]
        val size = chunks.size
        while (idx < size) {
            val chunk = chunks[idx]
            if (chunk.chunked || chunk.tag != null) {
                throw CborException("Byte string chunks must be untagged and definite")
            }
            val chunkWire = chunk.rawWireOrNull()
            if (retainSlices && chunkWire != null) {
                idx++
                if (!tryDrainRawWirePayload(cursor, chunkWire)) {
                    cursor.indices[slot] = idx
                    return DRAIN_NEED_FLUSH
                }
            } else {
                if (bufferLimit - pos < 9) {
                    cursor.indices[slot] = idx
                    return DRAIN_NEED_FLUSH
                }
                idx++
                if (!emitDefiniteByteStringHeaderAndDrain(cursor, chunk)) {
                    cursor.indices[slot] = idx
                    return DRAIN_NEED_FLUSH
                }
            }
        }
        return popCursorContainerDrain(cursor, slot, flag)
    }

    private fun stepTextChunksCursorDrain(
        cursor: TreeCursor,
        slot: Int,
        flag: Int,
        retainSlices: Boolean,
    ): Int {
        @Suppress("UNCHECKED_CAST")
        val chunks = cursor.containers[slot] as List<CborTextString>
        var idx = cursor.indices[slot]
        val size = chunks.size
        while (idx < size) {
            val chunk = chunks[idx]
            if (chunk.chunked || chunk.tag != null) {
                throw CborException("Text string chunks must be untagged and definite")
            }
            val chunkWire = chunk.rawWireOrNull()
            if (retainSlices && chunkWire != null) {
                idx++
                if (!tryDrainRawWirePayload(cursor, chunkWire)) {
                    cursor.indices[slot] = idx
                    return DRAIN_NEED_FLUSH
                }
            } else {
                if (bufferLimit - pos < 9) {
                    cursor.indices[slot] = idx
                    return DRAIN_NEED_FLUSH
                }
                idx++
                if (!emitDefiniteTextStringHeaderAndDrain(cursor, chunk)) {
                    cursor.indices[slot] = idx
                    return DRAIN_NEED_FLUSH
                }
            }
        }
        return popCursorContainerDrain(cursor, slot, flag)
    }

    private fun stepDefiniteByteChunksCursorDrain(
        cursor: TreeCursor,
        slot: Int,
        flag: Int,
    ): Int {
        @Suppress("UNCHECKED_CAST")
        val chunks = cursor.containers[slot] as List<CborByteString>
        var idx = cursor.indices[slot]
        val size = chunks.size
        while (idx < size) {
            val chunk = chunks[idx++]
            val cached = chunk.cachedBufferOrNull()
            val ok =
                if (cached != null) {
                    tryDrainSegmentPayload(cursor, cached.rawMemorySegment(), 0L, cached.limit)
                } else {
                    val encoded = chunk.cbor
                    if (encoded != null) {
                        val hdr =
                            AdditionalInfo
                                .ofByte(encoded.readByte(0))
                                .definiteHeaderSize("Invalid byte string header")
                                .toLong()
                        tryDrainSegmentPayload(cursor, encoded, hdr, encoded.byteSize() - hdr)
                    } else {
                        val buf = chunk.longByteBuffer
                        tryDrainSegmentPayload(cursor, buf.rawMemorySegment(), 0L, buf.limit)
                    }
                }
            if (!ok) {
                cursor.indices[slot] = idx
                return DRAIN_NEED_FLUSH
            }
        }
        return popCursorContainerDrain(cursor, slot, flag)
    }

    private fun emitOrPushTreeItemDrain(
        cursor: TreeCursor,
        item: CborDataItem,
        inMapKey: Boolean,
        retainSlices: Boolean,
        tagsAlreadyDone: Boolean,
    ): Int {
        val keyBit = if (inMapKey) CURSOR_IN_MAP_KEY_BIT else 0
        if (!tagsAlreadyDone) {
            val rawBody = item.rawWireOrNull()
            if (rawBody != null && (retainSlices || item.isRawSliceLocked)) {
                val canRaw =
                    (item.isRawSliceLocked && hasCompleteRawChain(item)) ||
                        (retainSlices && hasCompleteRawChain(item) && !shouldBypassRetainedSliceForZero(item, inMapKey))
                if (canRaw) {
                    val innerTag = item.tag
                    if (innerTag != null) {
                        if (!canWriteTagChainNoFlush(innerTag, retainSlices = true, maxBytes = bufferLimit - pos)) {
                            cursor.push(item, 0, CURSOR_KIND_PENDING_ITEM or keyBit)
                            return EMIT_NEED_FLUSH
                        }
                        writeTagChainNoFlush(innerTag, retainSlices = true)
                    }
                    return if (tryDrainRawWirePayload(cursor, rawBody)) EMIT_DONE_LEAF else EMIT_NEED_FLUSH
                }
            }
            if (hasActiveStreamingFlow(item)) {
                cursor.push(item, 0, CURSOR_KIND_PENDING_ITEM or keyBit)
                return EMIT_ACTIVE_FLOW
            }
            val innerTag = item.tag
            if (innerTag != null) {
                if (config.normalizeBignums && !item.isRawSliceLocked) {
                    CborBignum.validateNormalizableTagChain(item)
                    if (item is CborByteString && (innerTag.ulongValue == 2uL || innerTag.ulongValue == 3uL)) {
                        return emitNormalizedBignumItemDrain(cursor, item, innerTag, keyBit, retainSlices)
                    }
                }
                if (!canWriteTagChainNoFlush(innerTag, retainSlices, bufferLimit - pos - 9)) {
                    cursor.push(item, 0, CURSOR_KIND_PENDING_ITEM or keyBit)
                    return EMIT_NEED_FLUSH
                }
                writeTagChainNoFlush(innerTag, retainSlices)
                if (retainSlices && rawBody != null && !shouldBypassRetainedSliceForZero(item, inMapKey)) {
                    return if (tryDrainRawWirePayload(cursor, rawBody)) EMIT_DONE_LEAF else EMIT_NEED_FLUSH
                }
                return emitUntaggedItemBodyDrain(cursor, item, inMapKey, retainSlices, CURSOR_TAG_DONE_BIT)
            }
        } else {
            val rawBody = item.rawWireOrNull()
            if (retainSlices && rawBody != null && !shouldBypassRetainedSliceForZero(item, inMapKey)) {
                return if (tryDrainRawWirePayload(cursor, rawBody)) EMIT_DONE_LEAF else EMIT_NEED_FLUSH
            }
            if (hasActiveStreamingFlow(item)) {
                cursor.push(item, 0, CURSOR_KIND_PENDING_ITEM or keyBit or CURSOR_TAG_DONE_BIT)
                return EMIT_ACTIVE_FLOW
            }
        }
        return emitUntaggedItemBodyDrain(cursor, item, inMapKey, retainSlices, if (tagsAlreadyDone) CURSOR_TAG_DONE_BIT else 0)
    }

    private fun emitUntaggedItemBodyDrain(
        cursor: TreeCursor,
        item: CborDataItem,
        inMapKey: Boolean,
        retainSlices: Boolean,
        tagDoneBit: Int,
    ): Int {
        val keyBit = if (inMapKey) CURSOR_IN_MAP_KEY_BIT else 0
        return when (item) {
            is CborInteger -> {
                if (bufferLimit - pos < 9) {
                    cursor.push(item, 0, CURSOR_KIND_PENDING_ITEM or keyBit or tagDoneBit)
                    return EMIT_NEED_FLUSH
                }
                putHeaderBits(item.majorType.value, item.ulongValue.toLong())
                EMIT_DONE_LEAF
            }
            is CborSimpleValue -> {
                val u = validateSimpleValueItem(item)
                if (bufferLimit - pos < 2) {
                    cursor.push(item, 0, CURSOR_KIND_PENDING_ITEM or keyBit or tagDoneBit)
                    return EMIT_NEED_FLUSH
                }
                putSimpleValueBody(u)
                EMIT_DONE_LEAF
            }
            is CborFloat -> {
                if (bufferLimit - pos < 9) {
                    cursor.push(item, 0, CURSOR_KIND_PENDING_ITEM or keyBit or tagDoneBit)
                    return EMIT_NEED_FLUSH
                }
                putFloatItemBody(item, inMapKey)
                EMIT_DONE_LEAF
            }
            is CborByteString -> emitByteStringBodyDrain(cursor, item, keyBit or tagDoneBit)
            is CborTextString -> emitTextStringBodyDrain(cursor, item, keyBit or tagDoneBit)
            is CborArray -> pushArrayContainerDrain(cursor, item, inMapKey, tagDoneBit)
            is CborMap -> pushMapContainerDrain(cursor, item, inMapKey, tagDoneBit)
        }
    }

    private fun emitByteStringBodyDrain(
        cursor: TreeCursor,
        item: CborByteString,
        pendingFlags: Int,
    ): Int {
        if (!item.chunked) {
            if (bufferLimit - pos < 9) {
                cursor.push(item, 0, CURSOR_KIND_PENDING_ITEM or pendingFlags)
                return EMIT_NEED_FLUSH
            }
            return if (emitDefiniteByteStringHeaderAndDrain(cursor, item)) EMIT_DONE_LEAF else EMIT_NEED_FLUSH
        }
        if (!config.definiteLengthsOnly) {
            val chunks = item.previewChunks()
            if (chunks.isEmpty()) {
                if (bufferLimit - pos < 2) {
                    cursor.push(item, 0, CURSOR_KIND_PENDING_ITEM or pendingFlags)
                    return EMIT_NEED_FLUSH
                }
                putByte(0x5f)
                putByte(0xff)
                return EMIT_DONE_LEAF
            }
            if (pos == bufferLimit) {
                cursor.push(item, 0, CURSOR_KIND_PENDING_ITEM or pendingFlags)
                return EMIT_NEED_FLUSH
            }
            putByte(0x5f)
            cursor.push(chunks, 0, CURSOR_KIND_BYTE_CHUNKS or CURSOR_WRITE_BREAK_BIT)
            return EMIT_DESCENDED
        }
        val chunks = item.previewChunks()
        var total = 0L
        for (i in 0 until chunks.size) {
            total += definiteByteStringPayloadLength(chunks[i])
        }
        if (bufferLimit - pos < 9) {
            cursor.push(item, 0, CURSOR_KIND_PENDING_ITEM or pendingFlags)
            return EMIT_NEED_FLUSH
        }
        putHeaderBits(2, total)
        if (chunks.isEmpty()) return EMIT_DONE_LEAF
        cursor.push(chunks, 0, CURSOR_KIND_DEF_BYTE_CHUNKS)
        return EMIT_DESCENDED
    }

    private fun emitDefiniteByteStringHeaderAndDrain(
        cursor: TreeCursor,
        item: CborByteString,
    ): Boolean {
        val cached = item.cachedBufferOrNull()
        if (cached != null) {
            val len = cached.limit
            putHeaderBits(2, len)
            return tryDrainSegmentPayload(cursor, cached.rawMemorySegment(), 0L, len)
        }
        val encoded = item.cbor
        if (encoded != null) {
            val hdr =
                AdditionalInfo
                    .ofByte(encoded.readByte(0))
                    .definiteHeaderSize("Invalid byte string header")
                    .toLong()
            val len = encoded.byteSize() - hdr
            putHeaderBits(2, len)
            return tryDrainSegmentPayload(cursor, encoded, hdr, len)
        }
        val buf = item.longByteBuffer
        val len = buf.limit
        putHeaderBits(2, len)
        return tryDrainSegmentPayload(cursor, buf.rawMemorySegment(), 0L, len)
    }

    private fun emitTextStringBodyDrain(
        cursor: TreeCursor,
        item: CborTextString,
        pendingFlags: Int,
    ): Int {
        if (!item.chunked) {
            if (bufferLimit - pos < 9) {
                cursor.push(item, 0, CURSOR_KIND_PENDING_ITEM or pendingFlags)
                return EMIT_NEED_FLUSH
            }
            return if (emitDefiniteTextStringHeaderAndDrain(cursor, item)) EMIT_DONE_LEAF else EMIT_NEED_FLUSH
        }
        if (!config.definiteLengthsOnly) {
            val chunks = item.previewChunks()
            if (chunks.isEmpty()) {
                if (bufferLimit - pos < 2) {
                    cursor.push(item, 0, CURSOR_KIND_PENDING_ITEM or pendingFlags)
                    return EMIT_NEED_FLUSH
                }
                putByte(0x7f)
                putByte(0xff)
                return EMIT_DONE_LEAF
            }
            if (pos == bufferLimit) {
                cursor.push(item, 0, CURSOR_KIND_PENDING_ITEM or pendingFlags)
                return EMIT_NEED_FLUSH
            }
            putByte(0x7f)
            cursor.push(chunks, 0, CURSOR_KIND_TEXT_CHUNKS or CURSOR_WRITE_BREAK_BIT)
            return EMIT_DESCENDED
        }
        val merged = item.value
        val utf8Len = utf8ByteLength(merged)
        if (bufferLimit - pos < 9) {
            cursor.push(item, 0, CURSOR_KIND_PENDING_ITEM or pendingFlags)
            return EMIT_NEED_FLUSH
        }
        putHeaderBits(3, utf8Len)
        return if (tryDrainUtf8Payload(cursor, merged, utf8Len)) EMIT_DONE_LEAF else EMIT_NEED_FLUSH
    }

    private fun emitDefiniteTextStringHeaderAndDrain(
        cursor: TreeCursor,
        item: CborTextString,
    ): Boolean {
        val cached = item.cachedBufferOrNull()
        if (cached != null) {
            val len = cached.limit
            putHeaderBits(3, len)
            return tryDrainSegmentPayload(cursor, cached.rawMemorySegment(), 0L, len)
        }
        val encoded = item.cbor
        if (encoded != null) {
            val hdr =
                AdditionalInfo
                    .ofByte(encoded.readByte(0))
                    .definiteHeaderSize("Invalid text string header")
                    .toLong()
            val len = encoded.byteSize() - hdr
            putHeaderBits(3, len)
            return tryDrainSegmentPayload(cursor, encoded, hdr, len)
        }
        val cachedStr = item.cachedValueOrNull()
        if (cachedStr != null) {
            val utf8Len = utf8ByteLength(cachedStr)
            putHeaderBits(3, utf8Len)
            return tryDrainUtf8Payload(cursor, cachedStr, utf8Len)
        }
        val buf = item.longByteBuffer
        val len = buf.limit
        putHeaderBits(3, len)
        return tryDrainSegmentPayload(cursor, buf.rawMemorySegment(), 0L, len)
    }

    private fun pushArrayContainerDrain(
        cursor: TreeCursor,
        item: CborArray,
        inMapKey: Boolean,
        tagDoneBit: Int,
    ): Int {
        val allowIndefinite = !config.definiteLengthsOnly || item.preserveIndefiniteFraming
        val elements = item.readOnlyItems()
        val keyBit = if (inMapKey) CURSOR_IN_MAP_KEY_BIT else 0
        if (item.chunked && allowIndefinite) {
            if (elements.isEmpty()) {
                if (bufferLimit - pos < 2) {
                    cursor.push(item, 0, CURSOR_KIND_PENDING_ITEM or keyBit or tagDoneBit)
                    return EMIT_NEED_FLUSH
                }
                putByte(0x9f)
                putByte(0xff)
                return EMIT_DONE_LEAF
            }
            if (pos == bufferLimit) {
                cursor.push(item, 0, CURSOR_KIND_PENDING_ITEM or keyBit or tagDoneBit)
                return EMIT_NEED_FLUSH
            }
            putByte(0x9f)
            cursor.push(elements, 0, CURSOR_KIND_ARRAY or keyBit or CURSOR_WRITE_BREAK_BIT)
            return EMIT_DESCENDED
        }
        if (elements.isEmpty()) {
            if (pos == bufferLimit) {
                cursor.push(item, 0, CURSOR_KIND_PENDING_ITEM or keyBit or tagDoneBit)
                return EMIT_NEED_FLUSH
            }
            putByte(0x80)
            return EMIT_DONE_LEAF
        }
        if (bufferLimit - pos < 9) {
            cursor.push(item, 0, CURSOR_KIND_PENDING_ITEM or keyBit or tagDoneBit)
            return EMIT_NEED_FLUSH
        }
        putHeaderBits(4, elements.size.toLong())
        cursor.push(elements, 0, CURSOR_KIND_ARRAY or keyBit)
        return EMIT_DESCENDED
    }

    private fun pushMapContainerDrain(
        cursor: TreeCursor,
        item: CborMap,
        inMapKey: Boolean,
        tagDoneBit: Int,
    ): Int {
        val keyBit = if (inMapKey) CURSOR_IN_MAP_KEY_BIT else 0
        if (config.canonicalMode != CanonicalMode.NONE) {
            return pushCanonicalMapContainerDrain(cursor, item, keyBit, tagDoneBit)
        }
        val rawPairs = item.internalEntryPairs()
        if (rawPairs != null) {
            val indef = item.chunked && !config.definiteLengthsOnly
            val minNeeded =
                when {
                    indef && rawPairs.isEmpty() -> 2
                    indef || rawPairs.isEmpty() -> 1
                    else -> 9
                }
            if (bufferLimit - pos < minNeeded) {
                cursor.push(item, 0, CURSOR_KIND_PENDING_ITEM or keyBit or tagDoneBit)
                return EMIT_NEED_FLUSH
            }
            if (!config.allowDuplicateMapKeys) {
                validatePlainMapPairUniqueKeys(rawPairs, config.normalizeBignums, config.canonicalizeNaN)
            }
            if (indef) {
                putByte(0xbf)
                if (rawPairs.isEmpty()) {
                    putByte(0xff)
                    return EMIT_DONE_LEAF
                }
                cursor.push(rawPairs, 0, CURSOR_KIND_MAP_PAIRS or keyBit or CURSOR_WRITE_BREAK_BIT)
                return EMIT_DESCENDED
            }
            if (rawPairs.isEmpty()) {
                putByte(0xa0)
                return EMIT_DONE_LEAF
            }
            putHeaderBits(5, rawPairs.size.toLong())
            cursor.push(rawPairs, 0, CURSOR_KIND_MAP_PAIRS or keyBit)
            return EMIT_DESCENDED
        }
        val entries = item.readOnlyItems()
        val indef = item.chunked && !config.definiteLengthsOnly
        val minNeeded =
            when {
                indef && entries.isEmpty() -> 2
                indef || entries.isEmpty() -> 1
                else -> 9
            }
        if (bufferLimit - pos < minNeeded) {
            cursor.push(item, 0, CURSOR_KIND_PENDING_ITEM or keyBit or tagDoneBit)
            return EMIT_NEED_FLUSH
        }
        if (!config.allowDuplicateMapKeys) {
            validatePlainCborMapUniqueKeys(item, entries, config.normalizeBignums, config.canonicalizeNaN)
        }
        if (indef) {
            putByte(0xbf)
            if (entries.isEmpty()) {
                putByte(0xff)
                return EMIT_DONE_LEAF
            }
            return drainMapIterInlineOrPush(
                cursor = cursor,
                entries = entries,
                inMapKey = inMapKey,
                retainSlices = cursor.savedRetainSlices,
                mapFlags = CURSOR_KIND_MAP_ITER or keyBit or CURSOR_WRITE_BREAK_BIT,
            )
        }
        if (entries.isEmpty()) {
            putByte(0xa0)
            return EMIT_DONE_LEAF
        }
        putHeaderBits(5, entries.size.toLong())
        return drainMapIterInlineOrPush(
            cursor = cursor,
            entries = entries,
            inMapKey = inMapKey,
            retainSlices = cursor.savedRetainSlices,
            mapFlags = CURSOR_KIND_MAP_ITER or keyBit,
        )
    }

    private fun drainMapIterInlineOrPush(
        cursor: TreeCursor,
        entries: Map<CborDataItem, CborDataItem>,
        inMapKey: Boolean,
        retainSlices: Boolean,
        mapFlags: Int,
    ): Int {
        val valFlag = CURSOR_KIND_PENDING_ITEM or (if (inMapKey) CURSOR_IN_MAP_KEY_BIT else 0)
        val writeBreak = (mapFlags and CURSOR_WRITE_BREAK_BIT) != 0
        val iter = entries.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            val key = entry.key
            val value = entry.value
            val prevTop = cursor.top
            val keyRes = emitNonMapItemOrPushMapDrain(cursor, key, true, retainSlices)
            if (keyRes != EMIT_DONE_LEAF) {
                if (iter.hasNext() || writeBreak) {
                    cursor.insertAt(prevTop, iter, 0, mapFlags)
                    cursor.insertAt(prevTop + 1, value, 0, valFlag)
                } else {
                    cursor.insertAt(prevTop, value, 0, valFlag)
                }
                return keyRes
            }
            val valRes = emitNonMapItemOrPushMapDrain(cursor, value, inMapKey, retainSlices)
            if (valRes != EMIT_DONE_LEAF) {
                if (iter.hasNext() || writeBreak) {
                    cursor.insertAt(prevTop, iter, 0, mapFlags)
                }
                return valRes
            }
        }
        if (writeBreak) {
            if (pos == bufferLimit) {
                cursor.push(EMPTY_BYTES, 0, CURSOR_PENDING_BREAK_BIT)
                return EMIT_NEED_FLUSH
            }
            putByte(0xff)
        }
        return EMIT_DONE_LEAF
    }

    private fun emitNonMapItemOrPushMapDrain(
        cursor: TreeCursor,
        item: CborDataItem,
        inMapKey: Boolean,
        retainSlices: Boolean,
    ): Int {
        if (item is CborMap) {
            val rawBody = item.rawWireOrNull()
            val canRaw =
                rawBody != null &&
                    (
                        (item.isRawSliceLocked && hasCompleteRawChain(item)) ||
                            (retainSlices && hasCompleteRawChain(item) && !shouldBypassRetainedSliceForZero(item, inMapKey))
                    )
            if (!canRaw) {
                val keyBit = if (inMapKey) CURSOR_IN_MAP_KEY_BIT else 0
                cursor.push(item, 0, CURSOR_KIND_PENDING_ITEM or keyBit)
                return EMIT_DESCENDED
            }
        }
        return emitOrPushTreeItemDrain(cursor, item, inMapKey, retainSlices, tagsAlreadyDone = false)
    }

    private fun pushCanonicalMapContainerDrain(
        cursor: TreeCursor,
        item: CborMap,
        keyBit: Int,
        tagDoneBit: Int,
    ): Int {
        if (item.internalEntryPairs() == null) {
            val entries = item.readOnlyItems()
            if (CanonicalKeyCompare.canStreamCanonicalMapDirectly(item, entries, config)) {
                if (entries.isEmpty()) {
                    if (pos == bufferLimit) {
                        cursor.push(item, 0, CURSOR_KIND_PENDING_ITEM or keyBit or tagDoneBit)
                        return EMIT_NEED_FLUSH
                    }
                    putByte(0xa0)
                    return EMIT_DONE_LEAF
                }
                if (bufferLimit - pos < 9) {
                    cursor.push(item, 0, CURSOR_KIND_PENDING_ITEM or keyBit or tagDoneBit)
                    return EMIT_NEED_FLUSH
                }
                putHeaderBits(5, entries.size.toLong())
                cursor.push(entries.entries.iterator(), 0, CURSOR_KIND_MAP_ITER or keyBit)
                return EMIT_DESCENDED
            }
        }
        if (bufferLimit - pos < 9) {
            cursor.push(item, 0, CURSOR_KIND_PENDING_ITEM or keyBit or tagDoneBit)
            return EMIT_NEED_FLUSH
        }
        val encodedEntries = buildCanonicalMapEntries(item)
        putHeaderBits(5, encodedEntries.size.toLong())
        if (encodedEntries.isEmpty()) return EMIT_DONE_LEAF
        cursor.push(encodedEntries, 0, CURSOR_KIND_CANONICAL_MAP or keyBit)
        return EMIT_DESCENDED
    }

    private fun emitNormalizedBignumItemDrain(
        cursor: TreeCursor,
        item: CborByteString,
        innerTag: CborTag,
        keyBit: Int,
        retainSlices: Boolean,
    ): Int {
        if (!canWriteTagChainNoFlush(innerTag.tag, retainSlices, bufferLimit - pos - 18)) {
            cursor.push(item, 0, CURSOR_KIND_PENDING_ITEM or keyBit)
            return EMIT_NEED_FLUSH
        }
        val rawMag = CborBignum.extractByteStringBytes(item)
        val firstNonZero = skipLeadingZeros(rawMag, 0, rawMag.size)
        val minLen = rawMag.size - firstNonZero
        val negative = innerTag.ulongValue == 3uL
        if (innerTag.tag != null) writeTagChainNoFlush(innerTag.tag, retainSlices)
        if (minLen <= 8) {
            val uBits = packBigEndianToLong(rawMag, firstNonZero, rawMag.size)
            putHeaderBits(if (negative) 1 else 0, uBits)
            return EMIT_DONE_LEAF
        }
        putHeaderBits(6, innerTag.ulongValue.toLong())
        putHeaderBits(2, minLen.toLong())
        return if (tryDrainByteArrayPayload(cursor, rawMag, firstNonZero, minLen)) EMIT_DONE_LEAF else EMIT_NEED_FLUSH
    }

    private fun canWriteTagChainNoFlush(
        tag: CborTag?,
        retainSlices: Boolean,
        maxBytes: Int,
    ): Boolean {
        if (tag == null) return maxBytes >= 0
        if (maxBytes < 0) return false
        var needed = 0L
        var cur: CborTag? = tag
        while (cur != null) {
            val rawLen = if (retainSlices) cur.rawByteSizeOrNull() else null
            needed += rawLen ?: 9L
            if (needed > maxBytes.toLong()) return false
            cur = cur.tag
        }
        return true
    }

    private fun writeTagChainNoFlush(
        tag: CborTag,
        retainSlices: Boolean,
    ) {
        if (tag.tag == null) {
            val rawWire = if (retainSlices) tag.rawWireOrNull() else null
            if (rawWire != null) {
                val len = tag.rawByteSizeOrNull()!!
                copyRawWireNoFlush(rawWire)
                bytesWritten += len
            } else {
                putHeaderBits(6, tag.ulongValue.toLong())
            }
            return
        }
        val chain = collectTagChain(tag)
        for (i in chain.lastIndex downTo 0) {
            val t = chain[i]
            val rawWire = if (retainSlices) t.rawWireOrNull() else null
            if (rawWire != null) {
                val len = t.rawByteSizeOrNull()!!
                copyRawWireNoFlush(rawWire)
                bytesWritten += len
            } else {
                putHeaderBits(6, t.ulongValue.toLong())
            }
        }
    }

    private fun tryDrainRawWirePayload(
        cursor: TreeCursor,
        rawWire: Any,
    ): Boolean =
        when (rawWire) {
            is MemorySegment -> tryDrainSegmentPayload(cursor, rawWire, 0L, rawWire.byteSize())
            is MultiSlabSlice -> tryDrainMultiSlabPayload(cursor, rawWire, 0, 0L)
            else -> error("Unsupported raw wire type: ${rawWire.javaClass.name}")
        }

    private fun tryDrainSegmentPayload(
        cursor: TreeCursor,
        seg: MemorySegment,
        srcOffset: Long,
        length: Long,
    ): Boolean {
        if (length <= 0L) return true
        val avail = bufferLimit - pos
        if (length <= avail.toLong()) {
            val copyLen = length.toInt()
            val buf = buffer
            val p = pos
            when (copyLen) {
                1 -> buf[p] = seg.get(ValueLayout.JAVA_BYTE, srcOffset)
                2 -> {
                    buf[p] = seg.get(ValueLayout.JAVA_BYTE, srcOffset)
                    buf[p + 1] = seg.get(ValueLayout.JAVA_BYTE, srcOffset + 1L)
                }
                3 -> {
                    buf[p] = seg.get(ValueLayout.JAVA_BYTE, srcOffset)
                    buf[p + 1] = seg.get(ValueLayout.JAVA_BYTE, srcOffset + 1L)
                    buf[p + 2] = seg.get(ValueLayout.JAVA_BYTE, srcOffset + 2L)
                }
                else -> MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, srcOffset, buf, p, copyLen)
            }
            pos = p + copyLen
            bytesWritten += length
            return true
        }
        if (avail > 0) {
            MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, srcOffset, buffer, pos, avail)
            pos += avail
            bytesWritten += avail.toLong()
        }
        cursor.payloadKind = PAYLOAD_SEGMENT
        cursor.payloadRef = seg
        cursor.payloadOffset = srcOffset + avail.toLong()
        cursor.payloadEnd = srcOffset + length
        return false
    }

    private fun tryDrainMultiSlabPayload(
        cursor: TreeCursor,
        multi: MultiSlabSlice,
        startSlabIdx: Int,
        startSlabOffset: Long,
    ): Boolean {
        val slabs = multi.segments
        var idx = startSlabIdx
        var off = startSlabOffset
        while (idx < slabs.size) {
            val seg = slabs[idx]
            val rem = seg.byteSize() - off
            if (rem > 0L) {
                val avail = bufferLimit - pos
                if (rem <= avail.toLong()) {
                    val copyLen = rem.toInt()
                    MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, off, buffer, pos, copyLen)
                    pos += copyLen
                    bytesWritten += rem
                } else {
                    if (avail > 0) {
                        MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, off, buffer, pos, avail)
                        pos += avail
                        bytesWritten += avail.toLong()
                    }
                    cursor.payloadKind = PAYLOAD_MULTI_SLAB
                    cursor.payloadRef = multi
                    cursor.payloadIndex = idx
                    cursor.payloadOffset = off + avail.toLong()
                    return false
                }
            }
            idx++
            off = 0L
        }
        return true
    }

    private fun tryDrainUtf8Payload(
        cursor: TreeCursor,
        text: String,
        utf8Len: Long,
    ): Boolean {
        if (utf8Len == 0L) return true
        if (utf8Len <= (bufferLimit - pos).toLong()) {
            putUtf8KnownFit(text, utf8Len)
            return true
        }
        val charLen = text.length
        return continueDrainUtf8Payload(cursor, text, 0, charLen, utf8Len == charLen.toLong())
    }

    private fun continueDrainUtf8Payload(
        cursor: TreeCursor,
        text: String,
        startCharIdx: Int,
        charLen: Int,
        isAscii: Boolean,
    ): Boolean {
        if (isAscii) {
            val rem = charLen - startCharIdx
            val copyLen = minOf(rem, bufferLimit - pos)
            if (copyLen > 0) {
                val buf = buffer
                val p = pos
                for (j in 0 until copyLen) {
                    buf[p + j] = text[startCharIdx + j].code.toByte()
                }
                pos = p + copyLen
                bytesWritten += copyLen.toLong()
            }
            val nextIdx = startCharIdx + copyLen
            if (nextIdx >= charLen) return true
            cursor.payloadKind = PAYLOAD_UTF8
            cursor.payloadRef = text
            cursor.payloadOffset = nextIdx.toLong()
            cursor.payloadEnd = charLen.toLong()
            cursor.payloadIndex = 1
            return false
        }
        var i = startCharIdx
        while (i < charLen && bufferLimit - pos >= 4) {
            i = putUtf8CodePoint(text, i, charLen)
        }
        while (i < charLen) {
            val code = text[i].code
            val width =
                when {
                    code < 0x80 -> 1
                    code < 0x800 -> 2
                    code in 0xD800..0xDBFF -> 4
                    else -> 3
                }
            if (bufferLimit - pos < width) break
            i = putUtf8CodePoint(text, i, charLen)
        }
        if (i >= charLen) return true
        cursor.payloadKind = PAYLOAD_UTF8
        cursor.payloadRef = text
        cursor.payloadOffset = i.toLong()
        cursor.payloadEnd = charLen.toLong()
        cursor.payloadIndex = 0
        return false
    }

    private fun tryDrainByteArrayPayload(
        cursor: TreeCursor,
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ): Boolean {
        if (length <= 0) return true
        val avail = bufferLimit - pos
        if (length <= avail) {
            System.arraycopy(bytes, offset, buffer, pos, length)
            pos += length
            bytesWritten += length.toLong()
            return true
        }
        if (avail > 0) {
            System.arraycopy(bytes, offset, buffer, pos, avail)
            pos += avail
            bytesWritten += avail.toLong()
        }
        cursor.payloadKind = PAYLOAD_BYTE_ARRAY
        cursor.payloadRef = bytes
        cursor.payloadOffset = (offset + avail).toLong()
        cursor.payloadEnd = (offset + length).toLong()
        return false
    }

    private fun drainResumablePayload(cursor: TreeCursor): Boolean {
        val kind = cursor.payloadKind
        val ref = cursor.payloadRef
        val off = cursor.payloadOffset
        val end = cursor.payloadEnd
        val idx = cursor.payloadIndex
        cursor.clearPayload()
        return when (kind) {
            PAYLOAD_SEGMENT -> tryDrainSegmentPayload(cursor, ref as MemorySegment, off, end - off)
            PAYLOAD_MULTI_SLAB -> tryDrainMultiSlabPayload(cursor, ref as MultiSlabSlice, idx, off)
            PAYLOAD_UTF8 -> continueDrainUtf8Payload(cursor, ref as String, off.toInt(), end.toInt(), idx != 0)
            PAYLOAD_BYTE_ARRAY -> tryDrainByteArrayPayload(cursor, ref as ByteArray, off.toInt(), (end - off).toInt())
            else -> true
        }
    }

    private suspend fun emitStreamingMapSuspend(
        streamingFlow: Flow<Pair<CborDataItem, CborDataItem>>,
        curInMapKey: Boolean,
    ) {
        if (pos == bufferLimit) flushBufferSuspend()
        putByte(0xbf)
        val seenFlowKeys = if (config.allowDuplicateMapKeys) null else HashSet<CborDataItem>()
        streamingFlow.collect { (k, v) ->
            recordFlowMapKeyIfUnique(seenFlowKeys, k)
            writeDataItemTreeSuspend(k, true)
            writeDataItemTreeSuspend(v, curInMapKey)
        }
        if (pos == bufferLimit) flushBufferSuspend()
        putByte(0xff)
    }

    // --- Shared tree leaf, slice, tag, and canonical map helpers ---

    private fun shouldBypassRetainedSliceForZero(
        item: CborDataItem,
        curInMapKey: Boolean,
    ): Boolean =
        CborDirectEncoder.shouldBypassSliceForFloatNormalization(
            item = item,
            canonicalizeNegativeZero = shouldCanonicalizeNegativeZero(curInMapKey),
            canonicalizeNaN = config.canonicalizeNaN,
            bypassMap = activeNegZeroBypass,
        )

    private fun writeRawWireSync(rawWire: Any) {
        when (rawWire) {
            is MemorySegment -> writeSegmentSync(rawWire, 0L, rawWire.byteSize())
            is MultiSlabSlice -> {
                for (seg in rawWire.segments) {
                    writeSegmentSync(seg, 0L, seg.byteSize())
                }
            }
        }
    }

    private suspend fun writeRawWireSuspend(rawWire: Any) {
        when (rawWire) {
            is MemorySegment -> writeSegmentSuspend(rawWire, 0L, rawWire.byteSize())
            is MultiSlabSlice -> {
                for (seg in rawWire.segments) {
                    writeSegmentSuspend(seg, 0L, seg.byteSize())
                }
            }
        }
    }

    private fun tryWriteFullRawSliceSync(
        item: CborDataItem,
        rawBody: Any,
        curInMapKey: Boolean,
        retainSlices: Boolean,
    ): Boolean {
        if (item.isRawSliceLocked && hasCompleteRawChain(item)) {
            if (item.tag != null) writeTagChainSync(item.tag, retainSlices = true)
            writeRawWireSync(rawBody)
            return true
        }
        if (retainSlices && hasCompleteRawChain(item) && !shouldBypassRetainedSliceForZero(item, curInMapKey)) {
            if (item.tag != null) writeTagChainSync(item.tag, retainSlices = true)
            writeRawWireSync(rawBody)
            return true
        }
        return false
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

    private fun emitNormalizedBignumItemSync(
        item: CborByteString,
        innerTag: CborTag,
    ) {
        val rawMag = CborBignum.extractByteStringBytes(item)
        val firstNonZero = skipLeadingZeros(rawMag, 0, rawMag.size)
        val minLen = rawMag.size - firstNonZero
        val negative = innerTag.ulongValue == 3uL
        val retainSlices = config.retainParsedSlices && config.canonicalMode == CanonicalMode.NONE
        if (innerTag.tag != null) writeTagChainSync(innerTag.tag, retainSlices)
        if (minLen <= 8) {
            val uBits = packBigEndianToLong(rawMag, firstNonZero, rawMag.size)
            ensureHeaderSpaceSync()
            putHeaderBits(if (negative) 1 else 0, uBits)
        } else {
            ensureHeaderSpaceSync()
            putHeaderBits(6, innerTag.ulongValue.toLong())
            ensureHeaderSpaceSync()
            putHeaderBits(2, minLen.toLong())
            writeRawBytesSync(rawMag, firstNonZero, minLen)
        }
    }

    private suspend fun emitNormalizedBignumItemSuspend(
        item: CborByteString,
        innerTag: CborTag,
    ) {
        val rawMag = CborBignum.extractByteStringBytes(item)
        val firstNonZero = skipLeadingZeros(rawMag, 0, rawMag.size)
        val minLen = rawMag.size - firstNonZero
        val negative = innerTag.ulongValue == 3uL
        val retainSlices = config.retainParsedSlices && config.canonicalMode == CanonicalMode.NONE
        if (innerTag.tag != null) writeTagChainSuspend(innerTag.tag, retainSlices)
        if (minLen <= 8) {
            val uBits = packBigEndianToLong(rawMag, firstNonZero, rawMag.size)
            if (bufferLimit - pos < 9) flushBufferSuspend()
            putHeaderBits(if (negative) 1 else 0, uBits)
        } else {
            if (bufferLimit - pos < 9) flushBufferSuspend()
            putHeaderBits(6, innerTag.ulongValue.toLong())
            if (bufferLimit - pos < 9) flushBufferSuspend()
            putHeaderBits(2, minLen.toLong())
            writeRawBytesSuspend(rawMag, firstNonZero, minLen)
        }
    }

    private fun buildCanonicalMapEntries(item: CborMap): ArrayList<Pair<ByteArray, CborDataItem>> {
        val entryPairs = item.entryPairs
        val encodedEntries = ArrayList<Pair<ByteArray, CborDataItem>>(entryPairs.size)
        for ((k, v) in entryPairs) {
            encodedEntries.add(encodeItemToByteArray(k, config, inMapKey = true) to v)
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

    private fun validateSimpleValueItem(item: CborSimpleValue): Int {
        if (item.cborSimpleValueType == CborSimpleValueType.RESERVED) {
            throw CborException("Reserved simple value type")
        }
        return item.unsignedValue.toInt()
    }

    private fun emitSimpleValueItemSync(item: CborSimpleValue) {
        val u = validateSimpleValueItem(item)
        ensureHeaderSpaceSync()
        putSimpleValueBody(u)
    }

    private fun emitFloatItemSync(
        item: CborFloat,
        inMapKey: Boolean,
    ) {
        ensureHeaderSpaceSync()
        putFloatItemBody(item, inMapKey)
    }

    private fun putFloatItemBody(
        item: CborFloat,
        inMapKey: Boolean,
    ) {
        val effectiveValue = normalizeDoubleZeroIfConfigured(item.value, extraInMapKey = inMapKey)
        if (effectiveValue.isNaN() && config.canonicalizeNaN) {
            putFixedWidth(0xf9, 0x7e00L, 2)
            return
        }
        if (config.narrowFloats) {
            putNarrowedFloatBody(effectiveValue)
            return
        }
        if (config.canonicalMode != CanonicalMode.NONE && effectiveValue.isNaN()) {
            if (item.type != CborOtherType.IEEE_754_HALF_PRECISION_FLOAT ||
                effectiveValue.toRawBits() != 0x7ff8000000000000L ||
                (doubleToHalfBits(effectiveValue) and 0xffff) != 0x7e00
            ) {
                throwNonCanonicalNaNError()
            }
        }
        when (item.type) {
            CborOtherType.IEEE_754_HALF_PRECISION_FLOAT -> {
                putFixedWidth(0xf9, (doubleToHalfBits(effectiveValue) and 0xffff).toLong(), 2)
            }
            CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT -> {
                putFixedWidth(0xfa, floatBitsPreservingNaN(effectiveValue).toLong() and 0xffffffffL, 4)
            }
            else -> {
                putFixedWidth(0xfb, effectiveValue.toRawBits(), 8)
            }
        }
    }

    private fun writeTagChainSync(
        tag: CborTag?,
        retainSlices: Boolean,
    ) {
        if (tag == null) return
        if (tag.tag == null) {
            val rawWire = if (retainSlices) tag.rawWireOrNull() else null
            if (rawWire != null) {
                writeRawWireSync(rawWire)
            } else {
                ensureHeaderSpaceSync()
                putHeaderBits(6, tag.ulongValue.toLong())
            }
            return
        }
        val chain = collectTagChain(tag)
        for (i in chain.lastIndex downTo 0) {
            val t = chain[i]
            val rawWire = if (retainSlices) t.rawWireOrNull() else null
            if (rawWire != null) {
                writeRawWireSync(rawWire)
            } else {
                ensureHeaderSpaceSync()
                putHeaderBits(6, t.ulongValue.toLong())
            }
        }
    }

    private suspend fun writeTagChainSuspend(
        tag: CborTag?,
        retainSlices: Boolean,
    ) {
        if (tag == null) return
        if (tag.tag == null) {
            val rawWire = if (retainSlices) tag.rawWireOrNull() else null
            if (rawWire != null) {
                writeRawWireSuspend(rawWire)
            } else {
                if (bufferLimit - pos < 9) flushBufferSuspend()
                putHeaderBits(6, tag.ulongValue.toLong())
            }
            return
        }
        val chain = collectTagChain(tag)
        for (i in chain.lastIndex downTo 0) {
            val t = chain[i]
            val rawWire = if (retainSlices) t.rawWireOrNull() else null
            if (rawWire != null) {
                writeRawWireSuspend(rawWire)
            } else {
                if (bufferLimit - pos < 9) flushBufferSuspend()
                putHeaderBits(6, t.ulongValue.toLong())
            }
        }
    }

    private fun collectTagChain(tag: CborTag): ArrayList<CborTag> {
        val chain = ArrayList<CborTag>(2)
        var cur: CborTag? = tag
        while (cur != null) {
            chain.add(cur)
            cur = cur.tag
        }
        return chain
    }

    private fun resolveDeferredBignumForDataItem(item: CborDataItem): CborDataItem {
        if (deferredBignumTag == 0) return item
        checkNotClosed()
        check(remainingRawPayloadBytes == 0L) {
            "Cannot write new CBOR item while $remainingRawPayloadBytes raw payload bytes remain"
        }
        val bTag = deferredBignumTag
        if (item.tag != null) {
            abortDeferredBignumTag("Bignum tag $bTag requires an untagged byte string payload, got tagged ${item.majorType}")
        }
        if (item !is CborByteString) {
            abortDeferredBignumTag("Bignum tag $bTag requires a byte string payload, got ${item.majorType}")
        }
        deferredBignumTag = 0
        pendingTagCount--
        return CborTags.copyDataItemWithTag(item, CborTag(bTag.toULong()))
    }

    private fun abortDeferredBignumTag(reason: String): Nothing {
        val onlyDeferredTag = pendingTagCount <= 1
        deferredBignumTag = 0
        pendingTagCount = 0
        if (onlyDeferredTag) {
            val parent = currentFrameOrNull()
            if (parent != null && parent.capturingComplexKey) {
                parent.capturingComplexKey = false
                parent.complexKeySpool?.reset()
                if (activeComplexKeyCaptures > 0) activeComplexKeyCaptures--
            }
        }
        throw CborException(reason)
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

    private fun getOrCreateRootContext(): CborWriteContext =
        lazyRootContext ?: CborWriteContext.create(parent = null, nestingDepth = 0).also { lazyRootContext = it }

    private fun currentFrameOrNull(): CborWriteContext? = if (depth == 0) null else framePool!![depth - 1]

    private fun pushFrame(
        major: Int,
        indefinite: Boolean,
        size: Long,
        useCanonicalSpool: Boolean,
    ): CborWriteContext {
        val pool = framePool ?: ArrayList<CborWriteContext>(8).also { framePool = it }
        val idx = depth
        val frame =
            if (idx < pool.size) {
                pool[idx]
            } else {
                val parentCtx = if (idx == 0) getOrCreateRootContext() else pool[idx - 1]
                CborWriteContext.create(parent = parentCtx, nestingDepth = idx + 1).also { pool.add(it) }
            }
        frame.reset(major = major, indefinite = indefinite, size = size, useCanonicalSpool = useCanonicalSpool)
        depth = idx + 1
        return frame
    }

    private fun popFrame() {
        depth--
    }

    private fun validateAndPopIndefiniteStringFrame(
        expectedMajor: Int,
        scopeDesc: String,
        methodName: String,
    ): CborWriteContext {
        ensureNoPendingPayloadOrTag(scopeDesc)
        val top = currentFrameOrNull()
        if (top == null || top.major != expectedMajor || !top.indefinite) {
            throw CborException("Unmatched $methodName")
        }
        popFrame()
        return top
    }

    private fun validateAndPopArrayFrame(): Boolean {
        ensureNoPendingPayloadOrTag("end of array")
        val top = currentFrameOrNull()
        if (top == null || top.major != 4) {
            throw CborException("Unmatched writeEndArray")
        }
        if (!top.indefinite && top.remaining != 0L) {
            throw CborException("Definite array closed with ${top.remaining} remaining element(s)")
        }
        val wasIndefinite = top.indefinite
        popFrame()
        return wasIndefinite
    }

    private fun validateAndPopMapFrame(): CborWriteContext {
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
        popFrame()
        return top
    }

    private fun refreshActiveSpoolBuffer() {
        val pool = framePool
        if (pool != null) {
            for (i in depth - 1 downTo 0) {
                val f = pool[i]
                if (f.major == 5 && config.canonicalMode != CanonicalMode.NONE && (f.indefinite || f.declaredLength > 0L)) {
                    val sp = f.canonicalSpool!!
                    activeSpoolBuffer = if (!f.inValue) sp.keyBuf else sp.valBuf
                    return
                }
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
        val offsets = frameCaptureOffsets ?: return 0
        return if (frameIdx < offsets.size) offsets[frameIdx] else 0
    }

    private fun setCaptureOffset(
        frameIdx: Int,
        offsetValue: Int,
    ) {
        var offsets = frameCaptureOffsets
        if (offsets == null || frameIdx >= offsets.size) {
            val nextLen = maxOf(16, (frameIdx + 1) * 2)
            offsets = offsets?.copyOf(nextLen) ?: IntArray(nextLen)
            frameCaptureOffsets = offsets
        }
        offsets[frameIdx] = offsetValue
    }

    private fun captureBufferToActiveComplexKeys(limitPos: Int) {
        val pool = framePool ?: return
        for (i in 0 until depth) {
            val f = pool[i]
            if (f.capturingComplexKey) {
                val startOff = getCaptureOffset(i)
                if (limitPos > startOff) {
                    f.complexKeySpool!!.write(buffer, startOff, limitPos - startOff)
                }
                setCaptureOffset(i, 0)
            }
        }
    }

    private fun prepareSimpleValueWrite(
        major: Int,
        indefinite: Boolean,
    ) {
        if (!closed && remainingRawPayloadBytes == 0L && deferredBignumTag == 0 && pendingTagCount == 0) {
            if (depth == 0) return
            val parent = framePool!![depth - 1]
            val pm = parent.major
            if (pm == 4) {
                if (!parent.indefinite && parent.remaining == 0L) {
                    throw CborException("Definite container has already received all declared items")
                }
                return
            }
            if (pm == 5 && parent.inValue) return
        }
        prepareValueWriteGeneral(major, indefinite, false, KEY_COMPLEX, null, 0L, null)
    }

    private fun prepareIntValueWrite(
        major: Int,
        unsignedBits: Long,
    ) {
        if (!closed && remainingRawPayloadBytes == 0L && deferredBignumTag == 0 && pendingTagCount == 0) {
            if (depth == 0) return
            val parent = framePool!![depth - 1]
            val pm = parent.major
            if (pm == 4) {
                if (!parent.indefinite && parent.remaining == 0L) {
                    throw CborException("Definite container has already received all declared items")
                }
                return
            }
            if (pm == 5 && parent.inValue) return
        }
        val kind = if (pendingTagCount == 0) KEY_UNTAGGED_INT else KEY_COMPLEX
        prepareValueWriteGeneral(major, false, false, kind, null, unsignedBits, null)
    }

    private fun prepareStringValueWrite(text: String) {
        if (!closed && remainingRawPayloadBytes == 0L && deferredBignumTag == 0 && pendingTagCount == 0) {
            if (depth == 0) return
            val parent = framePool!![depth - 1]
            val pm = parent.major
            if (pm == 4) {
                if (!parent.indefinite && parent.remaining == 0L) {
                    throw CborException("Definite container has already received all declared items")
                }
                return
            }
            if (pm == 5 && parent.inValue) return
        }
        val kind = if (pendingTagCount == 0) KEY_UNTAGGED_STRING else KEY_COMPLEX
        prepareValueWriteGeneral(3, false, false, kind, text, 0L, null)
    }

    private fun prepareExplicitFieldName(name: String) {
        checkNotClosed()
        check(remainingRawPayloadBytes == 0L) {
            "Cannot write field name while $remainingRawPayloadBytes raw payload bytes remain"
        }
        if (pendingTagCount > 0 || deferredBignumTag != 0) {
            val msg = "Cannot call writeFieldName immediately after an unattached CBOR tag"
            if (deferredBignumTag != 0) abortDeferredBignumTag(msg)
            throw CborException(msg)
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
    }

    private fun prepareExplicitFieldId(
        id: Long,
        major: Int,
        uBits: Long,
    ) {
        checkNotClosed()
        check(remainingRawPayloadBytes == 0L) {
            "Cannot write field ID while $remainingRawPayloadBytes raw payload bytes remain"
        }
        if (pendingTagCount > 0 || deferredBignumTag != 0) {
            val msg = "Cannot call writeFieldId immediately after an unattached CBOR tag"
            if (deferredBignumTag != 0) abortDeferredBignumTag(msg)
            throw CborException(msg)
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
        val uArg = uBits.toULong()
        if (config.canonicalMode == CanonicalMode.NONE && !config.allowDuplicateMapKeys) {
            top.recordIntKey(major, uArg)
        } else {
            top.setIntKeyMetadataOnly(major, uArg)
        }
    }

    private fun prepareTagWrite() {
        checkNotClosed()
        check(remainingRawPayloadBytes == 0L) {
            "Cannot write tag while $remainingRawPayloadBytes raw payload bytes remain"
        }
        val parent = currentFrameOrNull() ?: return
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

    private fun prepareValueWriteGeneral(
        major: Int,
        indefinite: Boolean,
        hasItemTag: Boolean,
        keyKind: Int,
        rawKeyString: String?,
        rawKeyUBits: Long,
        rawKeyItem: CborDataItem?,
    ) {
        checkNotClosed()
        check(remainingRawPayloadBytes == 0L) {
            "Cannot write new CBOR item while $remainingRawPayloadBytes raw payload bytes remain"
        }
        if (deferredBignumTag != 0) {
            abortDeferredBignumTag("Bignum tag $deferredBignumTag requires a byte string payload")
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
                        KEY_UNTAGGED_INT -> parent.recordIntKey(major, rawKeyUBits.toULong())
                        KEY_DATA_ITEM -> parent.recordDataItemKey(rawKeyItem!!)
                        else -> beginComplexKeyCapture(parent)
                    }
                } else if (config.canonicalMode == CanonicalMode.NONE && config.allowDuplicateMapKeys) {
                    when (keyKind) {
                        KEY_UNTAGGED_STRING -> parent.setStringKeyMetadataOnly(rawKeyString!!)
                        KEY_UNTAGGED_INT -> parent.setIntKeyMetadataOnly(major, rawKeyUBits.toULong())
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
        if (!item.isRawSliceLocked && config.normalizeBignums && item.tag != null) {
            CborBignum.validateNormalizableTagChain(item)
        }
        val normalizedKeyItem =
            if (!item.isRawSliceLocked && pendingTagCount == 0 && config.normalizeBignums && item is CborByteString &&
                item.tag != null && (item.tag.ulongValue == 2uL || item.tag.ulongValue == 3uL)
            ) {
                normalizeBignumItemForKey(item)
            } else {
                item
            }
        prepareValueWriteGeneral(
            major = major,
            indefinite = indef,
            hasItemTag = item.tag != null,
            keyKind = if (pendingTagCount == 0) KEY_DATA_ITEM else KEY_COMPLEX,
            rawKeyString = null,
            rawKeyUBits = 0L,
            rawKeyItem = normalizedKeyItem,
        )
    }

    private fun normalizeBignumItemForKey(item: CborByteString): CborDataItem {
        val innerTag = item.tag ?: return item
        val rawMag = CborBignum.extractByteStringBytes(item)
        val firstNonZero = skipLeadingZeros(rawMag, 0, rawMag.size)
        val minLen = rawMag.size - firstNonZero
        val negative = innerTag.ulongValue == 3uL
        if (minLen <= 8) {
            val uBits = packBigEndianToLong(rawMag, firstNonZero, rawMag.size)
            val m = if (negative) CborMajorType.NEGATIVE_INTEGER else CborMajorType.POSITIVE_INTEGER
            return CborInteger.trusted(ulongValue = uBits.toULong(), majorType = m, tag = innerTag.tag, cbor = null)
        }
        return CborByteString(rawMag.copyOfRange(firstNonZero, rawMag.size), tag = CborTag(innerTag.ulongValue, innerTag.tag))
    }

    private fun completeValueWriteSync() {
        if (depth == 0) return
        val parent = framePool!![depth - 1]
        when (parent.major) {
            4 -> {
                parent.completedCount++
                if (!parent.indefinite) parent.remaining--
            }
            5 -> {
                if (!parent.inValue) {
                    if (parent.capturingComplexKey || config.canonicalMode != CanonicalMode.NONE) {
                        finishMapKeyColdSync(parent)
                    } else {
                        parent.inValue = true
                    }
                } else if (config.canonicalMode != CanonicalMode.NONE && (parent.indefinite || parent.declaredLength > 0L)) {
                    finishCanonicalMapValueSync(parent)
                } else {
                    parent.inValue = false
                    parent.clearActiveEntryMetadata()
                    parent.completedCount++
                    if (!parent.indefinite) parent.remaining--
                }
            }
            else -> parent.completedCount++
        }
    }

    private suspend fun completeValueWriteSuspend() {
        if (depth == 0) return
        val parent = framePool!![depth - 1]
        if (parent.major == 5 && config.canonicalMode != CanonicalMode.NONE && (parent.indefinite || parent.declaredLength > 0L)) {
            completeCanonicalMapEntrySuspend(parent)
            return
        }
        completeValueWriteSync()
    }

    private fun finishMapKeyColdSync(parent: CborWriteContext) {
        if (parent.capturingComplexKey) {
            finishComplexKeyCapture(parent)
        }
        if (config.canonicalMode != CanonicalMode.NONE && (parent.indefinite || parent.declaredLength > 0L)) {
            flushBufferSync()
            parent.canonicalSpool!!.finishKey { parent.pathAsString() }
            parent.inValue = true
            refreshActiveSpoolBuffer()
        } else {
            parent.inValue = true
        }
    }

    private fun finishCanonicalMapValueSync(parent: CborWriteContext) {
        flushBufferSync()
        parent.canonicalSpool!!.finishValue()
        parent.inValue = false
        parent.clearActiveEntryMetadata()
        parent.completedCount++
        if (!parent.indefinite) parent.remaining--
        refreshActiveSpoolBuffer()
    }

    private suspend fun completeCanonicalMapEntrySuspend(parent: CborWriteContext) {
        if (!parent.inValue) {
            if (parent.capturingComplexKey) {
                finishComplexKeyCapture(parent)
            }
            flushBufferSuspend()
            parent.canonicalSpool!!.finishKey { parent.pathAsString() }
            parent.inValue = true
            refreshActiveSpoolBuffer()
        } else {
            flushBufferSuspend()
            parent.canonicalSpool!!.finishValue()
            parent.inValue = false
            parent.clearActiveEntryMetadata()
            parent.completedCount++
            if (!parent.indefinite) parent.remaining--
            refreshActiveSpoolBuffer()
        }
    }

    private fun finishComplexKeyCapture(parent: CborWriteContext) {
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

    private fun validateByteArraySlice(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ) {
        require(offset >= 0 && length >= 0 && offset <= bytes.size - length) {
            "Slice (offset=$offset, length=$length) out of bounds for array of size ${bytes.size}"
        }
    }

    private fun validateRawPayloadSlice(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ) {
        validateByteArraySlice(bytes, offset, length)
        check(remainingRawPayloadBytes >= length.toLong()) {
            "Raw payload write ($length bytes) exceeds remaining declared payload ($remainingRawPayloadBytes bytes)"
        }
    }

    private fun ensureIndefiniteAllowed(kind: String) {
        if (config.definiteLengthsOnly) {
            val msg = "Indefinite-length encoding is disabled for $kind by CborEncoderConfig.definiteLengthsOnly"
            if (deferredBignumTag != 0) abortDeferredBignumTag(msg)
            throw CborException(msg)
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

    // --- Compact non-inline 9-byte upfront buffer & payload primitives ---

    private fun ensureHeaderSpaceSync() {
        if (bufferLimit - pos < 9) {
            flushBufferSync()
        }
    }

    private fun putByte(b: Int) {
        buffer[pos++] = b.toByte()
        bytesWritten++
    }

    private fun putSimpleValueBody(u: Int) {
        val buf = buffer
        var p = pos
        if (u <= 23) {
            buf[p++] = (0xe0 or u).toByte()
            pos = p
            bytesWritten++
        } else {
            buf[p++] = 0xf8.toByte()
            buf[p++] = u.toByte()
            pos = p
            bytesWritten += 2L
        }
    }

    private fun putHeaderBits(
        major: Int,
        unsignedBits: Long,
    ) {
        val prefix = major shl 5
        if (unsignedBits >= 0L && unsignedBits <= 0xffL) {
            val buf = buffer
            val p = pos
            if (unsignedBits < 24L) {
                buf[p] = (prefix or unsignedBits.toInt()).toByte()
                pos = p + 1
                bytesWritten++
            } else {
                buf[p] = (prefix or 24).toByte()
                buf[p + 1] = unsignedBits.toByte()
                pos = p + 2
                bytesWritten += 2L
            }
            return
        }
        putHeaderBitsWide(prefix, unsignedBits)
    }

    private fun putHeaderBitsWide(
        prefix: Int,
        unsignedBits: Long,
    ) {
        if (unsignedBits >= 0L) {
            if (unsignedBits <= 0xffffL) {
                putFixedWidth(prefix or 25, unsignedBits, 2)
                return
            }
            if (unsignedBits <= 0xffffffffL) {
                putFixedWidth(prefix or 26, unsignedBits, 4)
                return
            }
        }
        putFixedWidth(prefix or 27, unsignedBits, 8)
    }

    private fun putFixedWidth(
        initialByte: Int,
        bits: Long,
        width: Int,
    ) {
        val buf = buffer
        var p = pos
        buf[p++] = initialByte.toByte()
        when (width) {
            2 -> {
                val v = bits.toInt()
                buf[p++] = (v ushr 8).toByte()
                buf[p++] = v.toByte()
            }
            4 -> {
                val v = bits.toInt()
                buf[p++] = (v ushr 24).toByte()
                buf[p++] = (v ushr 16).toByte()
                buf[p++] = (v ushr 8).toByte()
                buf[p++] = v.toByte()
            }
            else -> {
                val hi = (bits ushr 32).toInt()
                val lo = bits.toInt()
                buf[p++] = (hi ushr 24).toByte()
                buf[p++] = (hi ushr 16).toByte()
                buf[p++] = (hi ushr 8).toByte()
                buf[p++] = hi.toByte()
                buf[p++] = (lo ushr 24).toByte()
                buf[p++] = (lo ushr 16).toByte()
                buf[p++] = (lo ushr 8).toByte()
                buf[p++] = lo.toByte()
            }
        }
        pos = p
        bytesWritten += (1 + width).toLong()
    }

    private fun writeRawBytesSync(
        src: ByteArray,
        offset: Int,
        length: Int,
    ) {
        val avail = bufferLimit - pos
        if (length <= avail) {
            if (length > 0) {
                System.arraycopy(src, offset, buffer, pos, length)
                pos += length
                bytesWritten += length.toLong()
            }
            return
        }
        writeRawBytesChunkedColdSync(src, offset, length)
    }

    private fun writeRawBytesChunkedColdSync(
        src: ByteArray,
        offset: Int,
        length: Int,
    ) {
        var curOffset = offset
        var rem = length
        while (rem > 0) {
            if (pos == bufferLimit) {
                flushBufferSync()
            }
            val copyLen = minOf(rem, bufferLimit - pos)
            System.arraycopy(src, curOffset, buffer, pos, copyLen)
            pos += copyLen
            curOffset += copyLen
            rem -= copyLen
            bytesWritten += copyLen.toLong()
        }
    }

    private suspend fun writeRawBytesSuspend(
        src: ByteArray,
        offset: Int,
        length: Int,
    ) {
        var curOffset = offset
        var rem = length
        while (rem > 0) {
            if (pos == bufferLimit) {
                flushBufferSuspend()
            }
            val copyLen = minOf(rem, bufferLimit - pos)
            System.arraycopy(src, curOffset, buffer, pos, copyLen)
            pos += copyLen
            curOffset += copyLen
            rem -= copyLen
            bytesWritten += copyLen.toLong()
        }
    }

    private fun writePreCountedBytesSync(
        src: ByteArray,
        offset: Int,
        length: Int,
    ) {
        var curOffset = offset
        var rem = length
        while (rem > 0) {
            if (pos == bufferLimit) {
                flushBufferSync()
            }
            val copyLen = minOf(rem, bufferLimit - pos)
            System.arraycopy(src, curOffset, buffer, pos, copyLen)
            pos += copyLen
            curOffset += copyLen
            rem -= copyLen
        }
    }

    private suspend fun writePreCountedBytesSuspend(
        src: ByteArray,
        offset: Int,
        length: Int,
    ) {
        var curOffset = offset
        var rem = length
        while (rem > 0) {
            if (pos == bufferLimit) {
                flushBufferSuspend()
            }
            val copyLen = minOf(rem, bufferLimit - pos)
            System.arraycopy(src, curOffset, buffer, pos, copyLen)
            pos += copyLen
            curOffset += copyLen
            rem -= copyLen
        }
    }

    private fun writeSegmentSync(
        seg: MemorySegment,
        srcOffset: Long,
        length: Long,
    ) {
        if (length <= 0L) return
        val avail = bufferLimit - pos
        if (length <= avail.toLong()) {
            val copyLen = length.toInt()
            val buf = buffer
            val p = pos
            when (copyLen) {
                1 -> buf[p] = seg.get(ValueLayout.JAVA_BYTE, srcOffset)
                2 -> {
                    buf[p] = seg.get(ValueLayout.JAVA_BYTE, srcOffset)
                    buf[p + 1] = seg.get(ValueLayout.JAVA_BYTE, srcOffset + 1L)
                }
                3 -> {
                    buf[p] = seg.get(ValueLayout.JAVA_BYTE, srcOffset)
                    buf[p + 1] = seg.get(ValueLayout.JAVA_BYTE, srcOffset + 1L)
                    buf[p + 2] = seg.get(ValueLayout.JAVA_BYTE, srcOffset + 2L)
                }
                else -> MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, srcOffset, buf, p, copyLen)
            }
            pos = p + copyLen
            bytesWritten += length
            return
        }
        writeSegmentChunkedColdSync(seg, srcOffset, length)
    }

    private fun writeSegmentChunkedColdSync(
        seg: MemorySegment,
        srcOffset: Long,
        length: Long,
    ) {
        val end = srcOffset + length
        var segPos = srcOffset
        while (segPos < end) {
            if (pos == bufferLimit) {
                flushBufferSync()
            }
            val copyLen = minOf(end - segPos, (bufferLimit - pos).toLong()).toInt()
            MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, segPos, buffer, pos, copyLen)
            pos += copyLen
            segPos += copyLen.toLong()
            bytesWritten += copyLen.toLong()
        }
    }

    private suspend fun writeSegmentSuspend(
        segObj: Any,
        srcOffset: Long,
        length: Long,
    ) {
        val seg = segObj as MemorySegment
        val end = srcOffset + length
        var segPos = srcOffset
        while (segPos < end) {
            if (pos == bufferLimit) {
                flushBufferSuspend()
            }
            val copyLen = minOf(end - segPos, (bufferLimit - pos).toLong()).toInt()
            MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, segPos, buffer, pos, copyLen)
            pos += copyLen
            segPos += copyLen.toLong()
            bytesWritten += copyLen.toLong()
        }
    }

    private fun writeUtf8WithHeaderSync(text: String) {
        val utf8Len = utf8ByteLength(text)
        ensureHeaderSpaceSync()
        putHeaderBits(3, utf8Len)
        if (utf8Len <= (bufferLimit - pos).toLong()) {
            putUtf8KnownFit(text, utf8Len)
            return
        }
        writeUtf8ChunkedSync(text)
    }

    private fun writeUtf8ChunkedSync(text: String) {
        var i = 0
        val n = text.length
        while (i < n) {
            if (bufferLimit - pos < 4) {
                flushBufferSync()
            }
            i = putUtf8CodePoint(text, i, n)
        }
    }

    private suspend fun writeUtf8ChunkedSuspend(text: String) {
        var i = 0
        val n = text.length
        while (i < n) {
            if (bufferLimit - pos < 4) {
                flushBufferSuspend()
            }
            i = putUtf8CodePoint(text, i, n)
        }
    }

    private fun putUtf8CodePoint(
        text: String,
        index: Int,
        len: Int,
    ): Int {
        var i = index
        val c = text[i++]
        val code = c.code
        val buf = buffer
        var p = pos
        when {
            code < 0x80 -> {
                buf[p++] = code.toByte()
                pos = p
                bytesWritten++
            }
            code < 0x800 -> {
                buf[p++] = (0xc0 or (code ushr 6)).toByte()
                buf[p++] = (0x80 or (code and 0x3f)).toByte()
                pos = p
                bytesWritten += 2L
            }
            c.isHighSurrogate() -> {
                if (i >= len || !text[i].isLowSurrogate()) {
                    invalidUtf8Surrogate()
                }
                val low = text[i++].code
                val cp = 0x10000 + ((code - 0xd800) shl 10) + (low - 0xdc00)
                buf[p++] = (0xf0 or (cp ushr 18)).toByte()
                buf[p++] = (0x80 or ((cp ushr 12) and 0x3f)).toByte()
                buf[p++] = (0x80 or ((cp ushr 6) and 0x3f)).toByte()
                buf[p++] = (0x80 or (cp and 0x3f)).toByte()
                pos = p
                bytesWritten += 4L
            }
            c.isLowSurrogate() -> invalidUtf8Surrogate()
            else -> {
                buf[p++] = (0xe0 or (code ushr 12)).toByte()
                buf[p++] = (0x80 or ((code ushr 6) and 0x3f)).toByte()
                buf[p++] = (0x80 or (code and 0x3f)).toByte()
                pos = p
                bytesWritten += 3L
            }
        }
        return i
    }

    private fun sealFinalByteArrayBuffer() {
        val target = byteArrayTarget ?: return
        val count = pos
        if (count <= 0) {
            if (target.poolStandardChunks) {
                releaseStandardChunkIfEligible(buffer)
            }
            buffer = EMPTY_BYTES
            bufferLimit = 0
            return
        }
        if (activeComplexKeyCaptures > 0) {
            captureBufferToActiveComplexKeys(count)
        }
        pos = 0
        target.appendChunk(buffer, count)
        buffer = EMPTY_BYTES
        bufferLimit = 0
    }

    private suspend fun flushBufferSuspend() {
        val count = pos
        if (count <= 0) return
        if (activeComplexKeyCaptures > 0) {
            captureBufferToActiveComplexKeys(count)
        }
        pos = 0
        val spool = activeSpoolBuffer
        if (spool != null) {
            spool.write(buffer, 0, count)
            return
        }
        val byteTarget = byteArrayTarget
        if (byteTarget != null) {
            buffer = byteTarget.appendAndAllocateNext(buffer, count, maxChunkSize)
            bufferLimit = buffer.size
            return
        }
        val out = outputTarget
        if (out != null) {
            out.write(buffer, 0, count)
            return
        }
        val bufTarget = bufferTarget
        if (bufTarget != null) {
            bufTarget.put(buffer, 0, count)
            return
        }
        val pipe = pipeOrNull
        var offset = 0
        if (pipe != null) {
            val written = pipe.tryWriteAvailable(buffer, 0, count)
            if (written >= count) return
            offset = written
        } else {
            val ch = channelOwner
            if (ch != null) {
                val written = ch.tryFlushChunkFromGenerator(buffer, count)
                if (written >= count) return
                offset = written
            }
        }
        return sink!!.invoke(buffer, offset, count - offset)
    }

    @JvmSynthetic
    internal fun flushBufferSync() {
        val count = pos
        if (count <= 0) return
        if (activeComplexKeyCaptures > 0) {
            captureBufferToActiveComplexKeys(count)
        }
        pos = 0
        val spool = activeSpoolBuffer
        if (spool != null) {
            spool.write(buffer, 0, count)
            return
        }
        val byteTarget = byteArrayTarget
        if (byteTarget != null) {
            buffer = byteTarget.appendAndAllocateNext(buffer, count, maxChunkSize)
            bufferLimit = buffer.size
            return
        }
        val out = outputTarget
        if (out != null) {
            out.write(buffer, 0, count)
            return
        }
        val bufTarget = bufferTarget
        if (bufTarget != null) {
            bufTarget.put(buffer, 0, count)
            return
        }
        runBlocking { sink!!.invoke(buffer, 0, count) }
    }

    // --- Segmented chunk sink (zero intermediate byte copies on growth) ---

    private class SegmentedByteSink(
        val poolStandardChunks: Boolean = false,
    ) {
        private var chunks: Array<ByteArray?>? = null
        private var lengths: IntArray? = null
        private var chunkCount: Int = 0
        private var flushedTotal: Long = 0L

        fun reset() {
            val c = chunks
            if (c != null) {
                for (i in 0 until chunkCount) {
                    val buf = c[i]
                    c[i] = null
                    if (poolStandardChunks && buf != null) {
                        releaseStandardChunkIfEligible(buf)
                    }
                }
            }
            chunkCount = 0
            flushedTotal = 0L
        }

        fun appendChunk(
            buf: ByteArray,
            len: Int,
        ) {
            if (len <= 0) return
            val nextTotal = flushedTotal + len.toLong()
            if (nextTotal > Int.MAX_VALUE.toLong()) {
                throw CborException("Encoded CBOR exceeds JVM ByteArray limit (${Int.MAX_VALUE} bytes)")
            }
            var c = chunks
            var l = lengths
            if (c == null || l == null) {
                c = arrayOfNulls(8)
                l = IntArray(8)
                chunks = c
                lengths = l
            } else if (chunkCount == c.size) {
                val nextCap = c.size shl 1
                c = c.copyOf(nextCap)
                l = l.copyOf(nextCap)
                chunks = c
                lengths = l
            }
            c[chunkCount] = buf
            l[chunkCount] = len
            chunkCount++
            flushedTotal = nextTotal
        }

        fun appendAndAllocateNext(
            current: ByteArray,
            len: Int,
            maxChunkSize: Int,
        ): ByteArray {
            appendChunk(current, len)
            if (poolStandardChunks && maxChunkSize == CborBytePipe.DEFAULT_CHUNK_SIZE) {
                return acquireStandardChunk()
            }
            val nextSize = minOf(maxChunkSize, maxOf(MIN_CHUNK_SIZE, current.size shl 2))
            return ByteArray(nextSize)
        }

        fun recycleAll(tailBuffer: ByteArray) {
            val c = chunks
            if (c != null) {
                for (i in 0 until chunkCount) {
                    val buf = c[i]
                    c[i] = null
                    if (buf != null) releaseStandardChunkIfEligible(buf)
                }
            }
            chunkCount = 0
            flushedTotal = 0L
            releaseStandardChunkIfEligible(tailBuffer)
        }

        fun toByteArrayAndRecycle(
            tailBuffer: ByteArray,
            tailLength: Int,
        ): ByteArray {
            val out = toByteArray(tailBuffer, tailLength)
            recycleAll(tailBuffer)
            return out
        }

        fun toByteArray(
            tailBuffer: ByteArray,
            tailLength: Int,
        ): ByteArray {
            val totalLong = flushedTotal + tailLength.toLong()
            if (totalLong > Int.MAX_VALUE.toLong()) {
                throw CborException("Encoded CBOR exceeds JVM ByteArray limit (${Int.MAX_VALUE} bytes)")
            }
            val total = totalLong.toInt()
            if (total == 0) return EMPTY_BYTES
            if (chunkCount == 0) {
                return tailBuffer.copyOf(tailLength)
            }
            val out = ByteArray(total)
            val c = chunks!!
            val l = lengths!!
            var destPos = 0
            for (i in 0 until chunkCount) {
                val len = l[i]
                System.arraycopy(c[i]!!, 0, out, destPos, len)
                destPos += len
            }
            if (tailLength > 0) {
                System.arraycopy(tailBuffer, 0, out, destPos, tailLength)
            }
            return out
        }
    }

    public companion object {
        public const val MIN_CHUNK_SIZE: Int = 16
        public const val DEFAULT_INITIAL_CAPACITY: Int = 256

        private val EMPTY_BYTES = ByteArray(0)
        private const val NARROW_SENTINEL: Long = -1L
        private const val MAX_POOLED_STANDARD_CHUNKS: Int = 256

        private class ChunkSlabPool {
            val slabs: Array<ByteArray?> = arrayOfNulls(MAX_POOLED_STANDARD_CHUNKS)
            var count: Int = 0
        }

        private val standardChunkPool = ThreadLocal.withInitial { ChunkSlabPool() }
        private val syncTreeCursorPool = ThreadLocal<TreeCursor>()

        private fun acquireStandardChunk(): ByteArray {
            val pool = standardChunkPool.get()
            val c = pool.count
            if (c > 0) {
                val idx = c - 1
                val buf = pool.slabs[idx]!!
                pool.slabs[idx] = null
                pool.count = idx
                return buf
            }
            return ByteArray(CborBytePipe.DEFAULT_CHUNK_SIZE)
        }

        private fun releaseStandardChunkIfEligible(buf: ByteArray) {
            if (buf.size != CborBytePipe.DEFAULT_CHUNK_SIZE) return
            val pool = standardChunkPool.get()
            val c = pool.count
            if (c < MAX_POOLED_STANDARD_CHUNKS) {
                pool.slabs[c] = buf
                pool.count = c + 1
            }
        }

        private const val KEY_COMPLEX: Int = 0
        private const val KEY_UNTAGGED_STRING: Int = 1
        private const val KEY_UNTAGGED_INT: Int = 2
        private const val KEY_DATA_ITEM: Int = 3

        private const val CURSOR_KIND_MASK: Int = 0x0f
        private const val CURSOR_KIND_ARRAY: Int = 1
        private const val CURSOR_KIND_MAP_ITER: Int = 2
        private const val CURSOR_KIND_MAP_PAIRS: Int = 3
        private const val CURSOR_KIND_CANONICAL_MAP: Int = 4
        private const val CURSOR_KIND_PENDING_ITEM: Int = 5
        private const val CURSOR_KIND_BYTE_CHUNKS: Int = 6
        private const val CURSOR_KIND_TEXT_CHUNKS: Int = 7
        private const val CURSOR_KIND_DEF_BYTE_CHUNKS: Int = 8
        private const val CURSOR_IN_MAP_KEY_BIT: Int = 0x10
        private const val CURSOR_WRITE_BREAK_BIT: Int = 0x20
        private const val CURSOR_TAG_DONE_BIT: Int = 0x40
        private const val CURSOR_PENDING_BREAK_BIT: Int = 0x80

        private const val PAYLOAD_NONE: Int = 0
        private const val PAYLOAD_SEGMENT: Int = 1
        private const val PAYLOAD_MULTI_SLAB: Int = 2
        private const val PAYLOAD_UTF8: Int = 3
        private const val PAYLOAD_BYTE_ARRAY: Int = 4

        private const val DRAIN_DONE: Int = 0
        private const val DRAIN_NEED_FLUSH: Int = 1
        private const val DRAIN_ACTIVE_FLOW: Int = 2

        private const val EMIT_DONE_LEAF: Int = 0
        private const val EMIT_DESCENDED: Int = 1
        private const val EMIT_NEED_FLUSH: Int = 2
        private const val EMIT_ACTIVE_FLOW: Int = 3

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
            channelOwner: CborChannel? = null,
            deferBufferAllocation: Boolean = false,
            sink: suspend (ByteArray, Int, Int) -> Unit,
        ): CborGenerator =
            CborGenerator(
                config = config,
                maxChunkSize = chunkSize,
                initialBufferSize = chunkSize,
                pipeOrNull = pipeOrNull,
                sink = sink,
                pipeProvider = pipeProvider,
                channelOwner = channelOwner,
                deferBufferAllocation = deferBufferAllocation,
            )

        @JvmSynthetic
        internal fun encodeItemToByteArray(
            item: CborDataItem,
            config: CborEncoderConfig,
            inMapKey: Boolean = false,
        ): ByteArray {
            val target = SegmentedByteSink(poolStandardChunks = true)
            val gen =
                CborGenerator(
                    target = target,
                    config = config,
                    initialCapacity = CborBytePipe.DEFAULT_CHUNK_SIZE,
                    chunkSize = CborBytePipe.DEFAULT_CHUNK_SIZE,
                )
            var succeeded = false
            try {
                gen.writeDataItemTreeSync(item, inMapKey)
                val out = target.toByteArrayAndRecycle(gen.buffer, gen.pos)
                succeeded = true
                return out
            } finally {
                if (!succeeded) {
                    target.recycleAll(gen.buffer)
                }
            }
        }

        @JvmSynthetic
        internal fun encodeItemToOutputStream(
            output: OutputStream,
            item: CborDataItem,
            config: CborEncoderConfig,
            inMapKey: Boolean = false,
        ) {
            val gen =
                CborGenerator(
                    output = output,
                    config = config,
                    chunkSize = 256,
                    closeOutputOnClose = false,
                )
            gen.writeDataItemTreeSync(item, inMapKey)
            gen.flushBufferSync()
        }

        private fun skipLeadingZeros(
            bytes: ByteArray,
            start: Int,
            end: Int,
        ): Int {
            var idx = start
            while (idx < end && bytes[idx] == 0.toByte()) {
                idx++
            }
            return idx
        }

        private fun packBigEndianToLong(
            bytes: ByteArray,
            start: Int,
            end: Int,
        ): Long = accumBigEndianBytes(0L, bytes, start, end)

        private fun accumBigEndianBytes(
            initial: Long,
            bytes: ByteArray,
            start: Int,
            end: Int,
        ): Long {
            var acc = initial
            for (i in start until end) {
                acc = (acc shl 8) or (bytes[i].toLong() and 0xffL)
            }
            return acc
        }

        private fun invalidUtf8Surrogate(): Nothing =
            throw CborException("Invalid UTF-8 string: unpaired surrogate", CharacterCodingException())

        private fun utf8ByteLength(text: String): Long {
            val n = text.length
            var i = 0
            while (i < n && text[i].code < 0x80) {
                i++
            }
            if (i == n) return n.toLong()
            var bytes = i.toLong()
            while (i < n) {
                val c = text[i++]
                val code = c.code
                when {
                    code < 0x80 -> bytes += 1L
                    code < 0x800 -> bytes += 2L
                    c.isHighSurrogate() -> {
                        if (i >= n || !text[i].isLowSurrogate()) {
                            invalidUtf8Surrogate()
                        }
                        i++
                        bytes += 4L
                    }
                    c.isLowSurrogate() -> invalidUtf8Surrogate()
                    else -> bytes += 3L
                }
            }
            return bytes
        }
    }
}
