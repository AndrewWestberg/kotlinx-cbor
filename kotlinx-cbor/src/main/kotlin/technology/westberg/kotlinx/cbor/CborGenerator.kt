package technology.westberg.kotlinx.cbor

import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.canonical.CanonicalKeyCompare
import technology.westberg.kotlinx.cbor.ktx.readByte
import technology.westberg.kotlinx.cbor.model.*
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
 * Incremental CBOR generator that encodes streaming token events and [CborDataItem] trees into bounded byte chunks.
 *
 * Flushes encoded chunks to a synchronous target (`ByteArray`, [OutputStream], or [LongByteBuffer]) or an
 * asynchronous [CborBytePipe], honoring [CborEncoderConfig].
 *
 * @property config Encoder configuration governing canonicalization, float narrowing, definite lengths, and duplicate map keys.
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
    deferBufferAllocation: Boolean = false,
    private val channelOwner: CborChannel? = null,
    private val markChannelItemFlushed: Boolean = false,
) : Closeable {
    /**
     * Creates a streaming generator backed by an asynchronous [CborBytePipe].
     *
     * @param pipe Bounded asynchronous byte pipe receiving encoded chunks.
     * @param config Encoder configuration applied to emitted CBOR items.
     * @param chunkSize Internal staging buffer size in bytes before flushing to `pipe`.
     * @param closePipeOnClose Whether closing this generator also closes `pipe`.
     * @throws IllegalArgumentException If `chunkSize` is smaller than [MIN_CHUNK_SIZE].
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
     *
     * Retrieve the encoded bytes via [toByteArray].
     *
     * @param config Encoder configuration applied to emitted CBOR items.
     * @param initialCapacity Initial staging buffer capacity hint in bytes.
     * @param chunkSize Maximum staging chunk size in bytes.
     * @throws IllegalArgumentException If `chunkSize` is smaller than [MIN_CHUNK_SIZE].
     */
    @JvmOverloads
    public constructor(
        config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
        initialCapacity: Int = DEFAULT_INITIAL_CAPACITY,
        chunkSize: Int = CborBytePipe.DEFAULT_CHUNK_SIZE,
    ) : this(
        target =
            SegmentedByteSink(
                poolStandardChunks =
                    chunkSize == CborBytePipe.DEFAULT_CHUNK_SIZE &&
                        initialCapacity <= CborBytePipe.DEFAULT_CHUNK_SIZE,
            ),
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
     * Creates a synchronous generator that flushes bounded chunks directly to `output` without `runBlocking`.
     *
     * @param output Destination stream receiving encoded CBOR bytes.
     * @param config Encoder configuration applied to emitted CBOR items.
     * @param chunkSize Internal staging buffer size in bytes before flushing to `output`.
     * @param closeOutputOnClose Whether closing this generator also closes `output`.
     * @throws IllegalArgumentException If `chunkSize` is smaller than [MIN_CHUNK_SIZE].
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
     * Creates a synchronous generator that flushes bounded chunks directly into `buffer` without `runBlocking`.
     *
     * @param buffer Writable destination buffer receiving encoded CBOR bytes at its current `position`.
     * @param config Encoder configuration applied to emitted CBOR items.
     * @param chunkSize Internal staging buffer size in bytes before flushing to `buffer`.
     * @throws IllegalArgumentException If `chunkSize` is smaller than [MIN_CHUNK_SIZE].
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
        } else if (
            maxChunkSize == CborBytePipe.DEFAULT_CHUNK_SIZE &&
            (
                pipeOrNull != null ||
                    outputTarget != null ||
                    bufferTarget != null ||
                    (byteArrayTarget != null && byteArrayTarget.poolStandardChunks)
            )
        ) {
            acquireStandardChunk()
        } else {
            ByteArray(initialBufferSize)
        }
    private var defaultBufferSegment: Any? = null
    private var buffer: ByteArray = defaultBuffer ?: EMPTY_BYTES
    private var rawBufferSegment: Any = EMPTY_SEGMENT
    private var bufferLimit: Int = buffer.size
    private var pos = 0
    private var closed = false

    private var lazyRootContext: CborWriteContext? = null
    private var framePool: ArrayList<CborWriteContext>? = null
    private var depth = 0
    private var canonicalSpool: CborWriteContext.CanonicalMapSpool? = null
    private var canonicalSpoolDepth = 0
    private var savedTargetBuffer: ByteArray = EMPTY_BYTES
    private var savedTargetSegment: Any = EMPTY_SEGMENT
    private var savedTargetLimit = 0
    private var savedTargetPos = 0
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

    /** Total number of encoded CBOR bytes flushed to the target sink so far. */
    public var bytesWritten: Long = 0L
        private set

    /** Number of encoded bytes currently buffered in the staging chunk awaiting a flush. */
    public val bufferedBytes: Int
        get() = if (canonicalSpoolDepth > 0) savedTargetPos else pos

    /** Current container nesting depth (`0` at the root outside any array, map, or indefinite string). */
    public val nestingDepth: Int
        get() = depth

    /** Whether this generator has been closed via [close] or [closeSuspend]. */
    public val isClosed: Boolean
        get() = closed

    /** Pooled [CborWriteContext] describing the innermost open container or root context. */
    public val writeContext: CborWriteContext
        get() = if (depth == 0) getOrCreateRootContext() else framePool!![depth - 1]

    /** Active map key name in the innermost open map when writing a map value, or `null` otherwise. */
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
                rawBufferSegment = MemorySegment.ofArray(callerArray)
            }
            bufferLimit = minOf(callerLimit, callerArray.size)
        } else {
            var def = defaultBuffer
            var defSeg = defaultBufferSegment
            if (def == null || defSeg == null) {
                def =
                    def ?: if (maxChunkSize == CborBytePipe.DEFAULT_CHUNK_SIZE) {
                        acquireStandardChunk()
                    } else {
                        ByteArray(maxChunkSize)
                    }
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
    internal fun hasPendingChannelCursor(): Boolean = pendingChannelCursor != null

    @JvmSynthetic
    internal fun stagedBufferArray(): ByteArray = buffer

    @JvmSynthetic
    internal fun consumeStagedBytes(consumed: Int) {
        if (consumed <= 0) return
        val rem = pos - consumed
        if (rem <= 0) {
            pos = 0
        } else {
            System.arraycopy(buffer, consumed, buffer, 0, rem)
            pos = rem
        }
    }

    @JvmSynthetic
    internal fun resetStateForChannelReuse(
        keepStagedPos: Int = 0,
        keepBytesWritten: Long = if (keepStagedPos == 0) 0L else bytesWritten,
    ) {
        val pending = pendingChannelCursor
        if (pending != null) {
            pendingChannelCursor = null
            pendingChannelStatus = DRAIN_DONE
            releaseTreeCursor(pending)
        }
        if (canonicalSpoolDepth > 0) {
            unwindCanonicalSpoolAbruptly()
        }
        pos = keepStagedPos
        bytesWritten = keepBytesWritten
        if (keepStagedPos == 0) {
            byteArrayTarget?.reset()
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
        canonicalSpool?.resetAfterOutermost()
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
     *
     * Can be called either before or after [close] once all open containers, tags, and payloads are complete.
     *
     * @return Newly allocated [ByteArray] containing all encoded CBOR bytes written so far.
     * @throws IllegalStateException If this generator is not backed by an in-memory byte array.
     * @throws CborException If called before [close] while containers, tags, or raw payloads remain open.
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

    /**
     * Kotlin-only suspending writer for a Major Type 0 unsigned 64-bit integer.
     *
     * Hidden from Java callers via `@JvmSynthetic`; Java callers should use [writeUnsignedLong] or [writeUnsignedLongBlocking].
     *
     * @param value Unsigned 64-bit integer value to encode.
     * @throws CborException If the generator is closed or in an invalid write state.
     */
    @JvmSynthetic
    @Throws(CborException::class)
    public suspend fun writeUnsignedInteger(value: ULong) {
        val uBits = value.toLong()
        prepareIntValueWrite(0, uBits)
        if (bufferLimit - pos >= 9) {
            putHeaderBits(0, uBits)
            completeValueWriteSync()
            return
        }
        return writePreparedHeaderTokenSlowSuspend(0, uBits)
    }

    /**
     * Writes a Major Type 0 unsigned 64-bit integer from raw unsigned `long` bits (convenient for Java callers).
     *
     * @param unsignedBits Raw 64-bit unsigned integer bit pattern.
     * @throws CborException If the generator is closed or in an invalid write state.
     */
    @Throws(CborException::class)
    public suspend fun writeUnsignedLong(unsignedBits: Long) {
        prepareIntValueWrite(0, unsignedBits)
        if (bufferLimit - pos >= 9) {
            putHeaderBits(0, unsignedBits)
            completeValueWriteSync()
            return
        }
        return writePreparedHeaderTokenSlowSuspend(0, unsignedBits)
    }

    /**
     * Kotlin-only suspending writer for a Major Type 1 negative integer representing `-1 - unsignedArg`.
     *
     * Hidden from Java callers via `@JvmSynthetic`; Java callers should use [writeNegativeIntegerBlocking] or [writeLong].
     *
     * @param unsignedArg Unsigned 64-bit wire argument `n` encoding `-1 - n`.
     * @throws CborException If the generator is closed or in an invalid write state.
     */
    @JvmSynthetic
    @Throws(CborException::class)
    public suspend fun writeNegativeInteger(unsignedArg: ULong) {
        val uBits = unsignedArg.toLong()
        prepareIntValueWrite(1, uBits)
        if (bufferLimit - pos >= 9) {
            putHeaderBits(1, uBits)
            completeValueWriteSync()
            return
        }
        return writePreparedHeaderTokenSlowSuspend(1, uBits)
    }

    /**
     * Writes a signed 64-bit [Long] as Major Type 0 (for `>= 0`) or Major Type 1 (for `< 0`).
     *
     * @param value Signed 64-bit integer to encode.
     * @throws CborException If the generator is closed or in an invalid write state.
     */
    @Throws(CborException::class)
    public suspend fun writeLong(value: Long) {
        val major = if (value >= 0L) 0 else 1
        val uBits = if (value >= 0L) value else value.inv()
        prepareIntValueWrite(major, uBits)
        if (bufferLimit - pos >= 9) {
            putHeaderBits(major, uBits)
            completeValueWriteSync()
            return
        }
        return writePreparedHeaderTokenSlowSuspend(major, uBits)
    }

    /**
     * Writes a signed 32-bit [Int] as Major Type 0 (for `>= 0`) or Major Type 1 (for `< 0`).
     *
     * @param value Signed 32-bit integer to encode.
     * @throws CborException If the generator is closed or in an invalid write state.
     */
    @Throws(CborException::class)
    public suspend fun writeInt(value: Int): Unit = writeLong(value.toLong())

    /**
     * Writes an arbitrary-precision [BigInteger] as a basic integer (within 64 bits) or a `Tag 2` / `Tag 3` bignum.
     *
     * @param value Arbitrary-precision integer to encode.
     * @throws CborException If the generator is closed or in an invalid write state.
     */
    @Throws(CborException::class)
    public suspend fun writeBigInteger(value: BigInteger) {
        if (value.bitLength() <= 64) {
            val major = if (value.signum() >= 0) 0 else 1
            val uBits = if (value.signum() >= 0) value.toLong() else value.toLong().inv()
            prepareIntValueWrite(major, uBits)
            if (bufferLimit - pos >= 9) {
                putHeaderBits(major, uBits)
                completeValueWriteSync()
                return
            }
            return writePreparedHeaderTokenSlowSuspend(major, uBits)
        }
        if (tryWriteLargeBigIntegerFast(value)) return
        return writeLargeBigIntegerSlowSuspend(value)
    }

    /**
     * Writes a CBOR map field name (`Major Type 3` text string) while enforcing map key-value pairing.
     *
     * Rejects duplicate map keys immediately by default. Setting [CborEncoderConfig.allowDuplicateMapKeys] to `true`
     * permits duplicate keys in non-canonical mode, while canonical encoding modes defer duplicate-key detection
     * until [writeEndMap] after keys are sorted.
     *
     * @param name Textual map key to write.
     * @throws CborException If not positioned at a map key, if a duplicate key is rejected, or if the generator is closed.
     */
    @Throws(CborException::class)
    public suspend fun writeFieldName(name: String) {
        prepareExplicitFieldName(name)
        val utf8Len = utf8ByteLength(name)
        if (utf8Len <= (bufferLimit - pos - 9).toLong()) {
            putHeaderBits(3, utf8Len)
            putUtf8BodyInBuffer(name, utf8Len)
            completeValueWriteSync()
            return
        }
        return writePreparedStringTokenSlowSuspend(name, utf8Len)
    }

    /**
     * Writes an integer CBOR map field ID (`Major Type 0` or `Major Type 1`) while enforcing map key-value pairing.
     *
     * Rejects duplicate map keys immediately by default. Setting [CborEncoderConfig.allowDuplicateMapKeys] to `true`
     * permits duplicate keys in non-canonical mode, while canonical encoding modes defer duplicate-key detection
     * until [writeEndMap] after keys are sorted.
     *
     * @param id Signed 64-bit integer map key to write.
     * @throws CborException If not positioned at a map key, if a duplicate key is rejected, or if the generator is closed.
     */
    @Throws(CborException::class)
    public suspend fun writeFieldId(id: Long) {
        val major = if (id >= 0L) 0 else 1
        val uBits = if (id >= 0L) id else id.inv()
        prepareExplicitFieldId(id, major, uBits)
        if (bufferLimit - pos >= 9) {
            putHeaderBits(major, uBits)
            completeValueWriteSync()
            return
        }
        return writePreparedHeaderTokenSlowSuspend(major, uBits)
    }

    /**
     * Writes a definite-length Major Type 2 byte string from a slice of [bytes].
     *
     * Encodes [length] bytes starting at [offset]. Normalizes `Tag 2` / `Tag 3` bignum payloads when [CborEncoderConfig.normalizeBignums] is enabled.
     *
     * @param bytes Source byte array.
     * @param offset Inclusive starting index within [bytes].
     * @param length Number of bytes to encode.
     * @throws IllegalArgumentException If [offset] and [length] are out of bounds for [bytes].
     * @throws CborException If the generator is closed or in an invalid write state.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public suspend fun writeByteString(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ) {
        validateByteArraySlice(bytes, offset, length)
        if (deferredBignumTag == 0 && !isParentIndefiniteBignum()) {
            prepareSimpleValueWrite(2, indefinite = false)
            if (length <= bufferLimit - pos - 9) {
                putHeaderBits(2, length.toLong())
                if (length > 0) {
                    System.arraycopy(bytes, offset, buffer, pos, length)
                    pos += length
                    bytesWritten += length.toLong()
                }
                completeValueWriteSync()
                return
            }
            return writePreparedByteStringSlowSuspend(bytes, offset, length)
        }
        return writeByteStringBignumColdSuspend(bytes, offset, length)
    }

    /**
     * Begins a definite-length byte string of [length] bytes whose payload is streamed via [writeRawPayload].
     *
     * @param length Exact byte length of the forthcoming payload.
     * @throws IllegalArgumentException If [length] is negative.
     * @throws CborException If the generator is closed or in an invalid write state.
     */
    @Throws(CborException::class)
    public suspend fun writeByteStringHeader(length: Long) {
        require(length >= 0L) { "Byte string length must be non-negative, got $length" }
        if (deferredBignumTag == 0 && !isParentIndefiniteBignum()) {
            prepareSimpleValueWrite(2, indefinite = false)
            if (bufferLimit - pos >= 9) {
                putHeaderBits(2, length)
                if (length == 0L) {
                    completeValueWriteSync()
                } else {
                    remainingRawPayloadBytes = length
                }
                return
            }
            return writePreparedByteStringHeaderSlowSuspend(length)
        }
        return writeByteStringHeaderBignumColdSuspend(length)
    }

    /**
     * Streams payload bytes for an active [writeByteStringHeader] declaration.
     *
     * Writes [length] bytes from [bytes] starting at [offset].
     *
     * @param bytes Source byte array containing the payload chunk.
     * @param offset Inclusive starting index within [bytes].
     * @param length Number of payload bytes to write.
     * @throws IllegalArgumentException If [offset] and [length] are out of bounds for [bytes].
     * @throws CborException If no byte-string header is active or [length] exceeds the remaining declared bytes.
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
        if (activeBignumPayloadTag == 0 && !isParentIndefiniteBignum()) {
            if (length <= bufferLimit - pos) {
                System.arraycopy(bytes, offset, buffer, pos, length)
                pos += length
                bytesWritten += length.toLong()
                remainingRawPayloadBytes -= length
                if (remainingRawPayloadBytes == 0L) {
                    completeValueWriteSync()
                }
                return
            }
            return writeRawPayloadSlowSuspend(bytes, offset, length)
        }
        return writeRawPayloadBignumColdSuspend(bytes, offset, length)
    }

    /**
     * Begins an indefinite-length Major Type 2 byte string (`0x5f`), closed later with [writeEndIndefiniteByteString].
     *
     * @throws CborException If [CborEncoderConfig.definiteLengthsOnly] is enabled or the generator is in an invalid state.
     */
    @Throws(CborException::class)
    public suspend fun writeStartIndefiniteByteString() {
        ensureIndefiniteAllowed("byte string")
        if (deferredBignumTag != 0) {
            startIndefiniteBignumSpool()
            return
        }
        prepareSimpleValueWrite(2, indefinite = true)
        if (pos < bufferLimit) {
            putByte(0x5f)
            pushFrame(major = 2, indefinite = true, size = -1L, useCanonicalSpool = false)
            return
        }
        return writeStartIndefiniteSlowSuspend(0x5f, 2)
    }

    /**
     * Closes the innermost open indefinite-length byte string by writing the break code (`0xff`).
     *
     * @throws CborException If not currently inside an indefinite-length byte string or a payload is unfinished.
     */
    @Throws(CborException::class)
    public suspend fun writeEndIndefiniteByteString() {
        val top = validateAndPopIndefiniteStringFrame(2, "end of indefinite byte string", "writeEndIndefiniteByteString")
        if (top.bignumIndefTag != 0) {
            return finishIndefiniteBignumSuspend(top)
        }
        if (pos < bufferLimit) {
            putByte(0xff)
            completeValueWriteSync()
            return
        }
        return writeBreakAndCompleteSlowSuspend()
    }

    /**
     * Writes a definite-length Major Type 3 UTF-8 text string.
     *
     * @param text String to encode as UTF-8.
     * @throws CborException If the generator is closed, in an invalid state, or rejects a duplicate map key.
     */
    @Throws(CborException::class)
    public suspend fun writeTextString(text: String) {
        prepareStringValueWrite(text)
        val utf8Len = utf8ByteLength(text)
        if (utf8Len <= (bufferLimit - pos - 9).toLong()) {
            putHeaderBits(3, utf8Len)
            putUtf8BodyInBuffer(text, utf8Len)
            completeValueWriteSync()
            return
        }
        return writePreparedStringTokenSlowSuspend(text, utf8Len)
    }

    /**
     * Begins an indefinite-length Major Type 3 text string (`0x7f`), closed later with [writeEndIndefiniteTextString].
     *
     * @throws CborException If [CborEncoderConfig.definiteLengthsOnly] is enabled or the generator is in an invalid state.
     */
    @Throws(CborException::class)
    public suspend fun writeStartIndefiniteTextString() {
        ensureIndefiniteAllowed("text string")
        prepareSimpleValueWrite(3, indefinite = true)
        if (pos < bufferLimit) {
            putByte(0x7f)
            pushFrame(major = 3, indefinite = true, size = -1L, useCanonicalSpool = false)
            return
        }
        return writeStartIndefiniteSlowSuspend(0x7f, 3)
    }

    /**
     * Closes the innermost open indefinite-length text string by writing the break code (`0xff`).
     *
     * @throws CborException If not currently inside an indefinite-length text string.
     */
    @Throws(CborException::class)
    public suspend fun writeEndIndefiniteTextString() {
        validateAndPopIndefiniteStringFrame(3, "end of indefinite text string", "writeEndIndefiniteTextString")
        if (pos < bufferLimit) {
            putByte(0xff)
            completeValueWriteSync()
            return
        }
        return writeBreakAndCompleteSlowSuspend()
    }

    /**
     * Begins a definite-length Major Type 4 array of [size] elements, closed later with [writeEndArray].
     *
     * @param size Exact number of elements to be written in this array.
     * @throws IllegalArgumentException If [size] is negative.
     * @throws CborException If the generator is closed or in an invalid write state.
     */
    @Throws(CborException::class)
    public suspend fun writeStartArray(size: Long) {
        require(size >= 0L) { "Array size must be non-negative, got $size" }
        prepareSimpleValueWrite(4, indefinite = false)
        if (bufferLimit - pos >= 9) {
            putHeaderBits(4, size)
            pushFrame(major = 4, indefinite = false, size = size, useCanonicalSpool = false)
            return
        }
        return writeStartArraySlowSuspend(size)
    }

    /**
     * Begins an indefinite-length Major Type 4 array (`0x9f`), closed later with [writeEndArray].
     *
     * @throws CborException If [CborEncoderConfig.definiteLengthsOnly] is enabled or the generator is in an invalid state.
     */
    @Throws(CborException::class)
    public suspend fun writeStartIndefiniteArray() {
        ensureIndefiniteAllowed("array")
        prepareSimpleValueWrite(4, indefinite = true)
        if (pos < bufferLimit) {
            putByte(0x9f)
            pushFrame(major = 4, indefinite = true, size = -1L, useCanonicalSpool = false)
            return
        }
        return writeStartIndefiniteSlowSuspend(0x9f, 4)
    }

    /**
     * Closes the innermost open array, verifying definite element count or writing the break code (`0xff`).
     *
     * @throws CborException If not currently inside an array or the written element count does not match its definite size.
     */
    @Throws(CborException::class)
    public suspend fun writeEndArray() {
        val wasIndefinite = validateAndPopArrayFrame()
        if (!wasIndefinite) {
            completeValueWriteSync()
            return
        }
        if (pos < bufferLimit) {
            putByte(0xff)
            completeValueWriteSync()
            return
        }
        return writeBreakAndCompleteSlowSuspend()
    }

    /**
     * Begins a definite-length Major Type 5 map of [size] key-value pairs, closed later with [writeEndMap].
     *
     * When [CborEncoderConfig.canonicalMode] is active, entries are spooled and canonically sorted on [writeEndMap].
     *
     * @param size Exact number of key-value pairs to be written in this map.
     * @throws IllegalArgumentException If [size] is negative.
     * @throws CborException If the generator is closed or in an invalid write state.
     */
    @Throws(CborException::class)
    public suspend fun writeStartMap(size: Long) {
        require(size >= 0L) { "Map size must be non-negative, got $size" }
        prepareSimpleValueWrite(5, indefinite = false)
        if (bufferLimit - pos >= 9) {
            putHeaderBits(5, size)
            val useCanonical = config.canonicalMode != CanonicalMode.NONE && size > 0L
            val frame = pushFrame(major = 5, indefinite = false, size = size, useCanonicalSpool = useCanonical)
            if (useCanonical) {
                enterCanonicalMapSpool(frame)
            }
            return
        }
        return writeStartMapSlowSuspend(size)
    }

    /**
     * Begins an indefinite-length Major Type 5 map (`0xbf`), closed later with [writeEndMap].
     *
     * @throws CborException If [CborEncoderConfig.definiteLengthsOnly] is enabled or the generator is in an invalid state.
     */
    @Throws(CborException::class)
    public suspend fun writeStartIndefiniteMap() {
        ensureIndefiniteAllowed("map")
        if (config.canonicalMode != CanonicalMode.NONE) {
            prepareSimpleValueWrite(5, indefinite = false)
            val frame = pushFrame(major = 5, indefinite = true, size = -1L, useCanonicalSpool = true)
            enterCanonicalMapSpool(frame)
            return
        }
        prepareSimpleValueWrite(5, indefinite = true)
        if (pos < bufferLimit) {
            putByte(0xbf)
            pushFrame(major = 5, indefinite = true, size = -1L, useCanonicalSpool = false)
            return
        }
        return writeStartIndefiniteSlowSuspend(0xbf, 5)
    }

    /**
     * Closes the innermost open map, sorting and checking canonical duplicates or writing the break code (`0xff`).
     *
     * @throws CborException If not inside a map, if a map key lacks a value, if definite pair count mismatches, or if canonical duplicate keys are detected.
     */
    @Throws(CborException::class)
    public suspend fun writeEndMap() {
        val top = validateAndPopMapFrame()
        val wasCanonical = config.canonicalMode != CanonicalMode.NONE && (top.indefinite || top.declaredLength > 0L)
        if (wasCanonical) {
            if (tryFinishCanonicalEndMapNoFlush(top)) {
                completeValueWriteSync()
                return
            }
            return finishCanonicalEndMapAndCompleteSlowSuspend(top)
        }
        if (!top.indefinite) {
            completeValueWriteSync()
            return
        }
        if (pos < bufferLimit) {
            putByte(0xff)
            completeValueWriteSync()
            return
        }
        return writeBreakAndCompleteSlowSuspend()
    }

    /**
     * Kotlin-only suspending writer for a Major Type 6 semantic tag header.
     *
     * Hidden from Java callers via `@JvmSynthetic`; Java callers should use [writeTagLong] or [writeTagBlocking].
     *
     * @param tag Unsigned 64-bit semantic tag number.
     * @throws CborException If the generator is closed or in an invalid write state.
     */
    @JvmSynthetic
    @Throws(CborException::class)
    public suspend fun writeTag(tag: ULong): Unit = writeTagLong(tag.toLong())

    /**
     * Writes a 64-bit unsigned semantic tag from raw unsigned `long` bits (convenient for Java callers).
     *
     * @param unsignedBits Raw 64-bit unsigned tag bit pattern.
     * @throws CborException If the generator is closed or in an invalid write state.
     */
    @Throws(CborException::class)
    public suspend fun writeTagLong(unsignedBits: Long) {
        prepareTagWrite()
        if (deferredBignumTag != 0) {
            abortDeferredBignumTag(
                "Bignum tag $deferredBignumTag requires a byte string payload, got nested tag ${unsignedBits.toULong()}",
            )
        }
        if (config.normalizeBignums && (unsignedBits == 2L || unsignedBits == 3L)) {
            deferredBignumTag = unsignedBits.toInt()
            pendingTagCount++
            return
        }
        if (bufferLimit - pos >= 9) {
            putHeaderBits(6, unsignedBits)
            pendingTagCount++
            return
        }
        return writePreparedTagSlowSuspend(unsignedBits)
    }

    /**
     * Writes a CBOR boolean simple value (`false` = `0xf4`, `true` = `0xf5`).
     *
     * @param value Boolean value to encode.
     * @throws CborException If the generator is closed or in an invalid write state.
     */
    @Throws(CborException::class)
    public suspend fun writeBoolean(value: Boolean) {
        prepareSimpleValueWrite(7, indefinite = false)
        val b = if (value) 0xf5 else 0xf4
        if (pos < bufferLimit) {
            putByte(b)
            completeValueWriteSync()
            return
        }
        return writePreparedSingleByteSlowSuspend(b)
    }

    /**
     * Writes the CBOR `null` simple value (`0xf6`).
     *
     * @throws CborException If the generator is closed or in an invalid write state.
     */
    @Throws(CborException::class)
    public suspend fun writeNull() {
        prepareSimpleValueWrite(7, indefinite = false)
        if (pos < bufferLimit) {
            putByte(0xf6)
            completeValueWriteSync()
            return
        }
        return writePreparedSingleByteSlowSuspend(0xf6)
    }

    /**
     * Writes the CBOR `undefined` simple value (`0xf7`).
     *
     * @throws CborException If the generator is closed or in an invalid write state.
     */
    @Throws(CborException::class)
    public suspend fun writeUndefined() {
        prepareSimpleValueWrite(7, indefinite = false)
        if (pos < bufferLimit) {
            putByte(0xf7)
            completeValueWriteSync()
            return
        }
        return writePreparedSingleByteSlowSuspend(0xf7)
    }

    /**
     * Kotlin-only suspending writer for a Major Type 7 simple value (`0` to `23` or `32` to `255`).
     *
     * Hidden from Java callers via `@JvmSynthetic`; Java callers should use [writeSimpleByte] or [writeSimpleByteBlocking].
     *
     * @param value Unsigned 8-bit simple value code (values `24` through `31` are reserved by RFC 8949).
     * @throws IllegalArgumentException If [value] is in the reserved range `24` to `31`.
     * @throws CborException If the generator is closed or in an invalid write state.
     */
    @JvmSynthetic
    @Throws(CborException::class)
    public suspend fun writeSimpleValue(value: UByte) {
        val u = value.toInt()
        require(u !in 24..31) { "Simple values 24 through 31 are reserved" }
        prepareSimpleValueWrite(7, indefinite = false)
        if (bufferLimit - pos >= 2) {
            putSimpleValueBody(u)
            completeValueWriteSync()
            return
        }
        return writePreparedSimpleValueSlowSuspend(u)
    }

    /**
     * Writes a Major Type 7 simple value from raw unsigned `byte` bits (convenient for Java callers).
     *
     * @param value Raw 8-bit unsigned simple value code (unsigned values `24` through `31` are reserved).
     * @throws IllegalArgumentException If the unsigned value is in the reserved range `24` to `31`.
     * @throws CborException If the generator is closed or in an invalid write state.
     */
    @Throws(CborException::class)
    public suspend fun writeSimpleByte(value: Byte): Unit = writeSimpleValue(value.toUByte())

    /**
     * Writes an IEEE 754 half-precision (`float16`, `0xf9`) floating-point value.
     *
     * Honors [CborEncoderConfig.narrowFloats], [CborEncoderConfig.canonicalizeNaN], and [CborEncoderConfig.canonicalizeNegativeZero].
     *
     * @param value Floating-point value to encode.
     * @throws CborException If a non-canonical NaN is rejected or the generator is in an invalid state.
     */
    @Throws(CborException::class)
    public suspend fun writeFloat16(value: Double) {
        val bits = prepareFloat16OrNarrow(value)
        if (bits == NARROW_SENTINEL) {
            val eff = validateNarrowedFloatValue(value)
            if (bufferLimit - pos >= 9) {
                putNarrowedFloatBody(eff)
                completeValueWriteSync()
                return
            }
            return writePreparedNarrowedFloatSlowSuspend(eff)
        }
        if (bufferLimit - pos >= 3) {
            putFixedWidth(0xf9, bits, 2)
            completeValueWriteSync()
            return
        }
        return writePreparedFixedFloatSlowSuspend(0xf9, bits, 2)
    }

    /**
     * Writes an IEEE 754 single-precision (`float32`, `0xfa`) floating-point value, narrowing if [CborEncoderConfig.narrowFloats] is enabled.
     *
     * @param value Single-precision floating-point value to encode.
     * @throws CborException If a non-canonical NaN is rejected or the generator is in an invalid state.
     */
    @Throws(CborException::class)
    public suspend fun writeFloat32(value: Float) {
        if (value.isNaN() && config.canonicalizeNaN) {
            prepareSimpleValueWrite(7, indefinite = false)
            if (bufferLimit - pos >= 3) {
                putFixedWidth(0xf9, 0x7e00L, 2)
                completeValueWriteSync()
                return
            }
            return writePreparedFixedFloatSlowSuspend(0xf9, 0x7e00L, 2)
        }
        val effectiveBits = normalizeFloat32ZeroIfConfigured(value)
        if (config.narrowFloats) {
            val eff = validateNarrowedFloatValue(singleBitsToDoublePreservingNaN(effectiveBits))
            if (bufferLimit - pos >= 9) {
                putNarrowedFloatBody(eff)
                completeValueWriteSync()
                return
            }
            return writePreparedNarrowedFloatSlowSuspend(eff)
        }
        if (config.canonicalMode != CanonicalMode.NONE && value.isNaN()) {
            throwNonCanonicalNaNError()
        }
        prepareSimpleValueWrite(7, indefinite = false)
        val raw = effectiveBits.toLong() and 0xffffffffL
        if (bufferLimit - pos >= 5) {
            putFixedWidth(0xfa, raw, 4)
            completeValueWriteSync()
            return
        }
        return writePreparedFixedFloatSlowSuspend(0xfa, raw, 4)
    }

    /**
     * Writes an IEEE 754 double-precision (`float64`, `0xfb`) floating-point value, narrowing if [CborEncoderConfig.narrowFloats] is enabled.
     *
     * @param value Double-precision floating-point value to encode.
     * @throws CborException If a non-canonical NaN is rejected or the generator is in an invalid state.
     */
    @Throws(CborException::class)
    public suspend fun writeFloat64(value: Double) {
        if (value.isNaN() && config.canonicalizeNaN) {
            prepareSimpleValueWrite(7, indefinite = false)
            if (bufferLimit - pos >= 3) {
                putFixedWidth(0xf9, 0x7e00L, 2)
                completeValueWriteSync()
                return
            }
            return writePreparedFixedFloatSlowSuspend(0xf9, 0x7e00L, 2)
        }
        val effectiveValue = normalizeDoubleZeroIfConfigured(value)
        if (config.narrowFloats) {
            val eff = validateNarrowedFloatValue(effectiveValue)
            if (bufferLimit - pos >= 9) {
                putNarrowedFloatBody(eff)
                completeValueWriteSync()
                return
            }
            return writePreparedNarrowedFloatSlowSuspend(eff)
        }
        if (config.canonicalMode != CanonicalMode.NONE && value.isNaN()) {
            throwNonCanonicalNaNError()
        }
        prepareSimpleValueWrite(7, indefinite = false)
        val raw = effectiveValue.toRawBits()
        if (bufferLimit - pos >= 9) {
            putFixedWidth(0xfb, raw, 8)
            completeValueWriteSync()
            return
        }
        return writePreparedFixedFloatSlowSuspend(0xfb, raw, 8)
    }

    /**
     * Writes a floating-point value using shortest lossless IEEE 754 width when [CborEncoderConfig.narrowFloats] is enabled, or `float64` otherwise.
     *
     * @param value Floating-point value to encode.
     * @throws CborException If a non-canonical NaN is rejected or the generator is in an invalid state.
     */
    @Throws(CborException::class)
    public suspend fun writeFloat(value: Double) {
        if (config.narrowFloats) {
            val eff = validateNarrowedFloatValue(value)
            if (bufferLimit - pos >= 9) {
                putNarrowedFloatBody(eff)
                completeValueWriteSync()
                return
            }
            return writePreparedNarrowedFloatSlowSuspend(eff)
        }
        return writeFloat64(value)
    }

    /**
     * Copies [parser]'s current token while streaming large definite string payloads in bounded chunks.
     *
     * When [CborEncoderConfig.definiteLengthsOnly] is enabled and [parser] is positioned on an indefinite byte string,
     * indefinite text string, indefinite array, or indefinite map (or when [CborEncoderConfig.canonicalMode] is active on
     * an indefinite map), this method materializes and consumes the entire indefinite item from [parser] and writes its
     * definite-length (or canonical) encoding.
     *
     * @param parser Source [CborParser] positioned on the token to copy.
     * @throws CborException If [parser] has no current token, reading fails, or encoding violates [config].
     */
    @Throws(CborException::class)
    public suspend fun copyCurrentEvent(parser: CborParser) {
        val tok = parser.currentToken ?: throw CborException("Parser has no current token to copy")
        when (tok) {
            CborTokenType.UNSIGNED_INTEGER -> writeUnsignedLong(parser.ulongValue.toLong())
            CborTokenType.NEGATIVE_INTEGER -> writeNegativeInteger(parser.ulongValue)
            CborTokenType.BYTE_STRING -> copyByteStringEventSuspend(parser)
            CborTokenType.START_INDEFINITE_BYTE_STRING -> {
                if (config.definiteLengthsOnly) {
                    writeByteString(parser.readBytes())
                } else {
                    writeStartIndefiniteByteString()
                }
            }
            CborTokenType.END_INDEFINITE_BYTE_STRING -> copyEndIndefiniteByteStringEventSuspend(parser)
            CborTokenType.TEXT_STRING -> copyTextStringEventSuspend(parser)
            CborTokenType.START_INDEFINITE_TEXT_STRING -> {
                if (config.definiteLengthsOnly) {
                    writeTextString(parser.readText())
                } else {
                    writeStartIndefiniteTextString()
                }
            }
            CborTokenType.END_INDEFINITE_TEXT_STRING -> copyEndIndefiniteTextStringEventSuspend(parser)
            CborTokenType.START_ARRAY -> copyStartArrayEventSuspend(parser)
            CborTokenType.END_ARRAY -> writeEndArray()
            CborTokenType.START_MAP -> copyStartMapEventSuspend(parser)
            CborTokenType.END_MAP -> writeEndMap()
            CborTokenType.TAG -> writeTag(parser.tagValue)
            CborTokenType.SIMPLE_VALUE -> writeSimpleValue(parser.simpleValue)
            CborTokenType.FLOAT -> copyFloatEventSuspend(parser)
        }
    }

    /**
     * Copies [parser]'s current token and, if positioned on a tag or structure start, all nested tokens through the matching structure end.
     *
     * Streams tokens in bounded chunks when neither canonicalization nor definite-length conversion applies. When
     * [CborEncoderConfig.canonicalMode] is not [CanonicalMode.NONE], or when [CborEncoderConfig.definiteLengthsOnly]
     * applies to an indefinite-length structure, materializes the full item via [CborParser.readCurrentDataItem] and
     * encodes it via [writeDataItem].
     *
     * @param parser Source [CborParser] positioned on the token, tag chain, or structure start to copy.
     * @throws CborException If [parser] has no current token, input is truncated, or encoding violates [config].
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
     * Encodes [item] iteratively in bounded chunks according to [config] and flushes whenever the chunk buffer fills.
     *
     * Avoids allocating an unbounded pre-sized output buffer.
     *
     * @param item CBOR data item tree to encode.
     * @throws CborException If encoding [item] violates [config] or the generator is in an invalid state.
     */
    @Throws(CborException::class)
    public suspend fun writeDataItem(item: CborDataItem) {
        if (!closed && depth == 0 && pendingTagCount == 0 && deferredBignumTag == 0 && remainingRawPayloadBytes == 0L) {
            if (tryWriteChannelRootItemNoFlush(item)) return
            if (tryDrainPendingOrRootItemNoSuspend(item)) return
            return writeRootDataItemSlowSuspend(item)
        }
        val effectiveItem = resolveDeferredBignumForDataItem(item)
        val parent = currentFrameOrNull()
        if (parent != null && parent.bignumIndefTag != 0) {
            appendDataItemToIndefiniteBignumSpool(parent, effectiveItem)
            return
        }
        prepareValueWriteForItem(effectiveItem)
        if (tryWritePreparedChildItemNoSuspend(effectiveItem)) {
            completeValueWriteSync()
            return
        }
        return writePreparedChildDataItemSlowSuspend(effectiveItem)
    }

    @JvmSynthetic
    @Throws(CborException::class)
    internal suspend fun writeChannelRootItem(item: CborDataItem) {
        if (pendingChannelCursor == null) {
            if (tryWriteChannelRootItemNoFlush(item)) return
        }
        if (tryDrainPendingOrRootItemNoSuspend(item)) return
        return writeRootDataItemSlowSuspend(item)
    }

    @JvmSynthetic
    @Throws(CborException::class)
    internal fun tryWriteChannelRootItemNoFlush(item: CborDataItem): Boolean {
        val avail = bufferLimit - pos
        if (avail <= 0) return false

        if ((rawBufferSegment as MemorySegment) === EMPTY_SEGMENT && buffer.isNotEmpty()) {
            rawBufferSegment = MemorySegment.ofArray(buffer)
        }
        if (item.hasRawWire) {
            val retainSlices = config.retainParsedSlices && config.canonicalMode == CanonicalMode.NONE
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
            if (canUseRaw) {
                val outerTag = item.tag
                if (outerTag == null) {
                    val bodyLen = item.rawByteSizeOrNull()!!
                    if (bodyLen > avail.toLong()) {
                        return tryWriteTreeRootNoFlush(item, allowPartialHandoff = true)
                    }
                    if (bodyLen > 0L) {
                        pos = item.writeRawWireToByteArray(buffer, pos)
                        bytesWritten += bodyLen
                    }
                    return true
                } else if (outerTag.tag == null) {
                    if (!outerTag.hasRawWire) {
                        return tryWriteTreeRootNoFlush(item, allowPartialHandoff = true)
                    }
                    val tagLen = outerTag.rawByteSizeOrNull()!!
                    val bodyLen = item.rawByteSizeOrNull()!!
                    if (tagLen > avail.toLong() || bodyLen > avail.toLong() - tagLen) {
                        return tryWriteTreeRootNoFlush(item, allowPartialHandoff = true)
                    }
                    if (tagLen > 0L) {
                        pos = outerTag.writeRawWireToByteArray(buffer, pos)
                    }
                    if (bodyLen > 0L) {
                        pos = item.writeRawWireToByteArray(buffer, pos)
                    }
                    bytesWritten += tagLen + bodyLen
                    return true
                }
                return tryWriteTreeRootNoFlush(item, allowPartialHandoff = true)
            }
        }

        val singleTag = item.tag
        if (config.normalizeBignums && singleTag != null && !item.isRawSliceLocked) {
            CborBignum.validateNormalizableTagChain(item)
            if (item is CborByteString &&
                !(item.chunked && item.preserveChunkedFraming) &&
                (singleTag.ulongValue == 2uL || singleTag.ulongValue == 3uL)
            ) {
                val retainSlices = config.retainParsedSlices && config.canonicalMode == CanonicalMode.NONE
                if (tryEmitNormalizedBignumNoFlush(item, singleTag, retainSlices)) {
                    return true
                }
                return tryWriteTreeRootNoFlush(item, allowPartialHandoff = true)
            }
        }

        if (singleTag != null && singleTag.tag != null) {
            return tryWriteTreeRootNoFlush(item, allowPartialHandoff = true)
        }
        val tagReserve = if (singleTag != null) 9 else 0
        val retainSlices = config.retainParsedSlices && config.canonicalMode == CanonicalMode.NONE

        when (item) {
            is CborInteger -> {
                if (avail < tagReserve + 9) return false
                if (singleTag != null) writeSingleTagNoFlush(singleTag, retainSlices)
                putHeaderBits(item.majorType.value, item.ulongValue.toLong())
                return true
            }
            is CborSimpleValue -> {
                if (avail < tagReserve + 2) return false
                val u = validateSimpleValueItem(item)
                if (singleTag != null) writeSingleTagNoFlush(singleTag, retainSlices)
                putSimpleValueBody(u)
                return true
            }
            is CborFloat -> {
                if (avail < tagReserve + 9) return false
                if (singleTag != null) writeSingleTagNoFlush(singleTag, retainSlices)
                putFloatItemBody(item, false)
                return true
            }
            is CborByteString -> {
                if (item.chunked || avail < tagReserve + 9) {
                    return tryWriteTreeRootNoFlush(item, allowPartialHandoff = true)
                }
                val rawArr = item.rawPayloadByteArrayOrNull()
                if (rawArr != null) {
                    val bodyLen = item.rawPayloadByteArrayLength()
                    if (bodyLen > avail - tagReserve - 9) {
                        return tryWriteTreeRootNoFlush(item, allowPartialHandoff = true)
                    }
                    if (singleTag != null) writeSingleTagNoFlush(singleTag, retainSlices)
                    putHeaderBits(2, bodyLen.toLong())
                    if (bodyLen > 0) {
                        System.arraycopy(rawArr, item.rawPayloadByteArrayOffset(), buffer, pos, bodyLen)
                        pos += bodyLen
                        bytesWritten += bodyLen.toLong()
                    }
                    return true
                }
                val cached = item.cachedBufferOrNull()
                if (cached != null) {
                    val bodyLen = cached.limit
                    if (bodyLen > (avail - tagReserve - 9).toLong()) {
                        return tryWriteTreeRootNoFlush(item, allowPartialHandoff = true)
                    }
                    if (singleTag != null) writeSingleTagNoFlush(singleTag, retainSlices)
                    putHeaderBits(2, bodyLen)
                    if (bodyLen > 0L) {
                        MemorySegment.copy(cached.rawMemorySegment(), ValueLayout.JAVA_BYTE, 0L, buffer, pos, bodyLen.toInt())
                        pos += bodyLen.toInt()
                        bytesWritten += bodyLen
                    }
                    return true
                }
                when (val wire = item.rawWireOrNull()) {
                    is MemorySegment -> {
                        val baseOff = item.rawWireOffset().toLong()
                        val wireLen = item.rawWireLength().let { if (it >= 0) it.toLong() else wire.byteSize() }
                        val hdr = definitePayloadOffsetInWireSegment(wire, baseOff, wireLen, "Invalid byte string header")
                        val bodyLen = wireLen - hdr
                        if (bodyLen > (avail - tagReserve - 9).toLong()) {
                            return tryWriteTreeRootNoFlush(item, allowPartialHandoff = true)
                        }
                        if (singleTag != null) writeSingleTagNoFlush(singleTag, retainSlices)
                        putHeaderBits(2, bodyLen)
                        if (bodyLen > 0L) {
                            MemorySegment.copy(wire, ValueLayout.JAVA_BYTE, baseOff + hdr, buffer, pos, bodyLen.toInt())
                            pos += bodyLen.toInt()
                            bytesWritten += bodyLen
                        }
                        return true
                    }
                    is MultiSlabSlice -> {
                        val hdr = definitePayloadOffsetInMultiSlab(wire, "Invalid byte string header")
                        val bodyLen = wire.byteLength - hdr
                        if (bodyLen > (avail - tagReserve - 9).toLong()) {
                            return tryWriteTreeRootNoFlush(item, allowPartialHandoff = true)
                        }
                        if (singleTag != null) writeSingleTagNoFlush(singleTag, retainSlices)
                        putHeaderBits(2, bodyLen)
                        if (bodyLen > 0L) {
                            copyMultiSlabPayloadToArray(wire, hdr, buffer, pos, bodyLen.toInt())
                            pos += bodyLen.toInt()
                            bytesWritten += bodyLen
                        }
                        return true
                    }
                    else -> {
                        val b = item.longByteBuffer
                        val bodyLen = b.limit
                        if (bodyLen > (avail - tagReserve - 9).toLong()) {
                            return tryWriteTreeRootNoFlush(item, allowPartialHandoff = true)
                        }
                        if (singleTag != null) writeSingleTagNoFlush(singleTag, retainSlices)
                        putHeaderBits(2, bodyLen)
                        if (bodyLen > 0L) {
                            MemorySegment.copy(b.rawMemorySegment(), ValueLayout.JAVA_BYTE, 0L, buffer, pos, bodyLen.toInt())
                            pos += bodyLen.toInt()
                            bytesWritten += bodyLen
                        }
                        return true
                    }
                }
            }
            is CborTextString -> {
                if (item.chunked || avail < tagReserve + 9) {
                    return tryWriteTreeRootNoFlush(item, allowPartialHandoff = true)
                }
                val rawArr = item.rawPayloadByteArrayOrNull()
                if (rawArr != null) {
                    val bodyLen = item.rawPayloadByteArrayLength()
                    if (bodyLen > avail - tagReserve - 9) {
                        return tryWriteTreeRootNoFlush(item, allowPartialHandoff = true)
                    }
                    if (singleTag != null) writeSingleTagNoFlush(singleTag, retainSlices)
                    putHeaderBits(3, bodyLen.toLong())
                    if (bodyLen > 0) {
                        System.arraycopy(rawArr, item.rawPayloadByteArrayOffset(), buffer, pos, bodyLen)
                        pos += bodyLen
                        bytesWritten += bodyLen.toLong()
                    }
                    return true
                }
                val cached = item.cachedBufferOrNull()
                if (cached != null) {
                    val bodyLen = cached.limit
                    if (bodyLen > (avail - tagReserve - 9).toLong()) {
                        return tryWriteTreeRootNoFlush(item, allowPartialHandoff = true)
                    }
                    if (singleTag != null) writeSingleTagNoFlush(singleTag, retainSlices)
                    putHeaderBits(3, bodyLen)
                    if (bodyLen > 0L) {
                        MemorySegment.copy(cached.rawMemorySegment(), ValueLayout.JAVA_BYTE, 0L, buffer, pos, bodyLen.toInt())
                        pos += bodyLen.toInt()
                        bytesWritten += bodyLen
                    }
                    return true
                }
                when (val wire = item.rawWireOrNull()) {
                    is MemorySegment -> {
                        val baseOff = item.rawWireOffset().toLong()
                        val wireLen = item.rawWireLength().let { if (it >= 0) it.toLong() else wire.byteSize() }
                        val hdr = definitePayloadOffsetInWireSegment(wire, baseOff, wireLen, "Invalid text string header")
                        val bodyLen = wireLen - hdr
                        if (bodyLen > (avail - tagReserve - 9).toLong()) {
                            return tryWriteTreeRootNoFlush(item, allowPartialHandoff = true)
                        }
                        if (singleTag != null) writeSingleTagNoFlush(singleTag, retainSlices)
                        putHeaderBits(3, bodyLen)
                        if (bodyLen > 0L) {
                            MemorySegment.copy(wire, ValueLayout.JAVA_BYTE, baseOff + hdr, buffer, pos, bodyLen.toInt())
                            pos += bodyLen.toInt()
                            bytesWritten += bodyLen
                        }
                        return true
                    }
                    is MultiSlabSlice -> {
                        val hdr = definitePayloadOffsetInMultiSlab(wire, "Invalid text string header")
                        val bodyLen = wire.byteLength - hdr
                        if (bodyLen > (avail - tagReserve - 9).toLong()) {
                            return tryWriteTreeRootNoFlush(item, allowPartialHandoff = true)
                        }
                        if (singleTag != null) writeSingleTagNoFlush(singleTag, retainSlices)
                        putHeaderBits(3, bodyLen)
                        if (bodyLen > 0L) {
                            copyMultiSlabPayloadToArray(wire, hdr, buffer, pos, bodyLen.toInt())
                            pos += bodyLen.toInt()
                            bytesWritten += bodyLen
                        }
                        return true
                    }
                }
                val text = item.cachedValueOrNull() ?: item.value
                val cachedUtf8 = item.cachedUtf8LengthOrNegative()
                val utf8Len = if (cachedUtf8 >= 0L) cachedUtf8 else utf8ByteLength(text).also { item.cacheUtf8Length(it) }
                if (utf8Len > (avail - tagReserve - 9).toLong()) {
                    return tryWriteTreeRootNoFlush(item, allowPartialHandoff = true)
                }
                if (singleTag != null) writeSingleTagNoFlush(singleTag, retainSlices)
                putHeaderBits(3, utf8Len)
                putUtf8BodyInBuffer(text, utf8Len)
                return true
            }
            is CborArray, is CborMap -> {
                return tryWriteTreeRootNoFlush(item, allowPartialHandoff = true)
            }
        }
    }

    private fun writeSingleTagNoFlush(
        tag: CborTag,
        retainSlices: Boolean,
    ) {
        val tagLen = if (retainSlices && tag.hasRawWire) tag.rawByteSizeOrNull() else null
        if (tagLen != null && tagLen <= 9L) {
            pos = tag.writeRawWireToByteArray(buffer, pos)
            bytesWritten += tagLen
        } else {
            putHeaderBits(6, tag.ulongValue.toLong())
        }
    }

    /**
     * Flushes any buffered bytes in this generator to the underlying pipe or synchronous sink.
     *
     * @throws CborException If this generator is closed or flushing to the target fails.
     */
    @Throws(CborException::class)
    public suspend fun flush() {
        checkNotClosed()
        if (canonicalSpoolDepth > 0) {
            if (tryFlushSavedTargetNoSuspend()) return
            return flushSavedTargetSuspend()
        }
        if (tryFlushBufferNoSuspend()) return
        return flushBufferSuspend()
    }

    /**
     * Flushes remaining buffered bytes, marks this generator closed, and closes any managed target.
     *
     * Closes managed targets (`closePipeOnClose` / `closeOutputOnClose`) in `finally` before propagating
     * unclosed-scope errors.
     *
     * @throws CborException If open containers, tags, or raw payloads remain unclosed, or flushing fails.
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
            if (byteArrayTarget != null && canonicalSpoolDepth == 0) {
                sealFinalByteArrayBuffer()
            } else {
                flushBufferSuspend()
            }
        } finally {
            closed = true
            if (canonicalSpoolDepth > 0) {
                unwindCanonicalSpoolAbruptly()
            }
            if (byteArrayTarget == null) {
                recycleDefaultBufferOnClose()
            }
            closeTargetAction?.invoke()
        }
    }

    /**
     * Synchronously flushes remaining buffered bytes, marks this generator closed, and closes any managed target.
     *
     * Closes managed targets (`closePipeOnClose` / `closeOutputOnClose`) in `finally` before propagating
     * unclosed-scope errors.
     *
     * @throws CborException If open containers, tags, or raw payloads remain unclosed, or flushing fails.
     */
    @Throws(CborException::class)
    override fun close() {
        if (closed) return
        try {
            val scopeError = buildUnclosedScopeExceptionOrNull()
            if (scopeError != null) {
                flushBestEffortOnFailure()
                throw scopeError
            }
            if (byteArrayTarget != null && canonicalSpoolDepth == 0) {
                sealFinalByteArrayBuffer()
            } else {
                flushBufferSync()
            }
        } finally {
            closed = true
            if (canonicalSpoolDepth > 0) {
                unwindCanonicalSpoolAbruptly()
            }
            if (byteArrayTarget == null) {
                recycleDefaultBufferOnClose()
            }
            closeTargetAction?.invoke()
        }
    }

    private fun recycleDefaultBufferOnClose() {
        val pending = pendingChannelCursor
        if (pending != null) {
            pendingChannelCursor = null
            pendingChannelStatus = DRAIN_DONE
            releaseTreeCursor(pending)
        }
        val def = defaultBuffer
        if (def != null) {
            releaseStandardChunkIfEligible(def)
            defaultBuffer = null
            defaultBufferSegment = null
        }
        buffer = EMPTY_BYTES
        rawBufferSegment = EMPTY_SEGMENT
        bufferLimit = 0
        pos = 0
    }

    // --- Synchronous / Blocking writers (zero coroutine stack frames on synchronous targets) ---

    /**
     * Blocking convenience wrapper around [writeUnsignedLong] for synchronous Java and Kotlin callers.
     *
     * @param unsignedBits Raw 64-bit unsigned integer bit pattern.
     * @throws CborException If the generator is closed or in an invalid write state.
     */
    @Throws(CborException::class)
    public fun writeUnsignedLongBlocking(unsignedBits: Long) {
        prepareIntValueWrite(0, unsignedBits)
        ensureHeaderSpaceSync()
        putHeaderBits(0, unsignedBits)
        completeValueWriteSync()
    }

    /**
     * Blocking convenience wrapper around `writeNegativeInteger` for synchronous Java and Kotlin callers.
     *
     * Encodes a Major Type 1 negative integer representing `-1 - unsignedBits` (interpreting [unsignedBits] as unsigned 64-bit).
     *
     * @param unsignedBits Raw 64-bit unsigned wire argument `n` encoding `-1 - n`.
     * @throws CborException If the generator is closed or in an invalid write state.
     */
    @Throws(CborException::class)
    public fun writeNegativeIntegerBlocking(unsignedBits: Long) {
        prepareIntValueWrite(1, unsignedBits)
        ensureHeaderSpaceSync()
        putHeaderBits(1, unsignedBits)
        completeValueWriteSync()
    }

    /**
     * Blocking convenience wrapper around [writeLong] for synchronous Java and Kotlin callers.
     *
     * @param value Signed 64-bit integer to encode.
     * @throws CborException If the generator is closed or in an invalid write state.
     */
    @Throws(CborException::class)
    public fun writeLongBlocking(value: Long) {
        val major = if (value >= 0L) 0 else 1
        val uBits = if (value >= 0L) value else value.inv()
        prepareIntValueWrite(major, uBits)
        ensureHeaderSpaceSync()
        putHeaderBits(major, uBits)
        completeValueWriteSync()
    }

    /**
     * Blocking convenience wrapper around [writeInt] for synchronous Java and Kotlin callers.
     *
     * @param value Signed 32-bit integer to encode.
     * @throws CborException If the generator is closed or in an invalid write state.
     */
    @Throws(CborException::class)
    public fun writeIntBlocking(value: Int): Unit = writeLongBlocking(value.toLong())

    /**
     * Blocking convenience wrapper around [writeBigInteger] for synchronous Java and Kotlin callers.
     *
     * @param value Arbitrary-precision integer to encode.
     * @throws CborException If the generator is closed or in an invalid write state.
     */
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

    /**
     * Blocking convenience wrapper around [writeFieldName] for synchronous Java and Kotlin callers.
     *
     * Permits duplicate keys when [CborEncoderConfig.allowDuplicateMapKeys] is `true`, and defers canonical
     * duplicate-key checks until [writeEndMapBlocking].
     *
     * @param name Textual map key to write.
     * @throws CborException If not positioned at a map key, if a duplicate key is rejected, or if the generator is closed.
     */
    @Throws(CborException::class)
    public fun writeFieldNameBlocking(name: String) {
        prepareExplicitFieldName(name)
        writeUtf8WithHeaderSync(name)
        completeValueWriteSync()
    }

    /**
     * Blocking convenience wrapper around [writeFieldId] for synchronous Java and Kotlin callers.
     *
     * Permits duplicate keys when [CborEncoderConfig.allowDuplicateMapKeys] is `true`, and defers canonical
     * duplicate-key checks until [writeEndMapBlocking].
     *
     * @param id Signed 64-bit integer map key to write.
     * @throws CborException If not positioned at a map key, if a duplicate key is rejected, or if the generator is closed.
     */
    @Throws(CborException::class)
    public fun writeFieldIdBlocking(id: Long) {
        val major = if (id >= 0L) 0 else 1
        val uBits = if (id >= 0L) id else id.inv()
        prepareExplicitFieldId(id, major, uBits)
        ensureHeaderSpaceSync()
        putHeaderBits(major, uBits)
        completeValueWriteSync()
    }

    /**
     * Blocking convenience wrapper around [writeByteString] for synchronous Java and Kotlin callers.
     *
     * @param bytes Source byte array.
     * @param offset Inclusive starting index within [bytes].
     * @param length Number of bytes to encode.
     * @throws IllegalArgumentException If [offset] and [length] are out of bounds for [bytes].
     * @throws CborException If the generator is closed or in an invalid write state.
     */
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

    /**
     * Blocking convenience wrapper around [writeByteStringHeader] for synchronous Java and Kotlin callers.
     *
     * @param length Exact byte length of the forthcoming payload streamed via [writeRawPayloadBlocking].
     * @throws IllegalArgumentException If [length] is negative.
     * @throws CborException If the generator is closed or in an invalid write state.
     */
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

    /**
     * Blocking convenience wrapper around [writeRawPayload] for synchronous Java and Kotlin callers.
     *
     * @param bytes Source byte array containing the payload chunk.
     * @param offset Inclusive starting index within [bytes].
     * @param length Number of payload bytes to write.
     * @throws IllegalArgumentException If [offset] and [length] are out of bounds for [bytes].
     * @throws CborException If no byte-string header is active or [length] exceeds remaining declared bytes.
     */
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

    /**
     * Blocking convenience wrapper around [writeStartIndefiniteByteString] for synchronous Java and Kotlin callers.
     *
     * @throws CborException If [CborEncoderConfig.definiteLengthsOnly] is enabled or the generator is in an invalid state.
     */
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

    /**
     * Blocking convenience wrapper around [writeEndIndefiniteByteString] for synchronous Java and Kotlin callers.
     *
     * @throws CborException If not currently inside an indefinite-length byte string or a payload is unfinished.
     */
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

    /**
     * Blocking convenience wrapper around [writeTextString] for synchronous Java and Kotlin callers.
     *
     * @param text String to encode as UTF-8.
     * @throws CborException If the generator is closed, in an invalid state, or rejects a duplicate map key.
     */
    @Throws(CborException::class)
    public fun writeTextStringBlocking(text: String) {
        prepareStringValueWrite(text)
        writeUtf8WithHeaderSync(text)
        completeValueWriteSync()
    }

    /**
     * Blocking convenience wrapper around [writeStartIndefiniteTextString] for synchronous Java and Kotlin callers.
     *
     * @throws CborException If [CborEncoderConfig.definiteLengthsOnly] is enabled or the generator is in an invalid state.
     */
    @Throws(CborException::class)
    public fun writeStartIndefiniteTextStringBlocking() {
        ensureIndefiniteAllowed("text string")
        prepareSimpleValueWrite(3, indefinite = true)
        if (pos == bufferLimit) flushBufferSync()
        putByte(0x7f)
        pushFrame(major = 3, indefinite = true, size = -1L, useCanonicalSpool = false)
    }

    /**
     * Blocking convenience wrapper around [writeEndIndefiniteTextString] for synchronous Java and Kotlin callers.
     *
     * @throws CborException If not currently inside an indefinite-length text string.
     */
    @Throws(CborException::class)
    public fun writeEndIndefiniteTextStringBlocking() {
        validateAndPopIndefiniteStringFrame(3, "end of indefinite text string", "writeEndIndefiniteTextString")
        if (pos == bufferLimit) flushBufferSync()
        putByte(0xff)
        completeValueWriteSync()
    }

    /**
     * Blocking convenience wrapper around [writeStartArray] for synchronous Java and Kotlin callers.
     *
     * @param size Exact number of elements to be written in this array.
     * @throws IllegalArgumentException If [size] is negative.
     * @throws CborException If the generator is closed or in an invalid write state.
     */
    @Throws(CborException::class)
    public fun writeStartArrayBlocking(size: Long) {
        require(size >= 0L) { "Array size must be non-negative, got $size" }
        prepareSimpleValueWrite(4, indefinite = false)
        ensureHeaderSpaceSync()
        putHeaderBits(4, size)
        pushFrame(major = 4, indefinite = false, size = size, useCanonicalSpool = false)
    }

    /**
     * Blocking convenience wrapper around [writeStartIndefiniteArray] for synchronous Java and Kotlin callers.
     *
     * @throws CborException If [CborEncoderConfig.definiteLengthsOnly] is enabled or the generator is in an invalid state.
     */
    @Throws(CborException::class)
    public fun writeStartIndefiniteArrayBlocking() {
        ensureIndefiniteAllowed("array")
        prepareSimpleValueWrite(4, indefinite = true)
        if (pos == bufferLimit) flushBufferSync()
        putByte(0x9f)
        pushFrame(major = 4, indefinite = true, size = -1L, useCanonicalSpool = false)
    }

    /**
     * Blocking convenience wrapper around [writeEndArray] for synchronous Java and Kotlin callers.
     *
     * @throws CborException If not currently inside an array or the written element count mismatches its definite size.
     */
    @Throws(CborException::class)
    public fun writeEndArrayBlocking() {
        val wasIndefinite = validateAndPopArrayFrame()
        if (wasIndefinite) {
            if (pos == bufferLimit) flushBufferSync()
            putByte(0xff)
        }
        completeValueWriteSync()
    }

    /**
     * Blocking convenience wrapper around [writeStartMap] for synchronous Java and Kotlin callers.
     *
     * @param size Exact number of key-value pairs to be written in this map.
     * @throws IllegalArgumentException If [size] is negative.
     * @throws CborException If the generator is closed or in an invalid write state.
     */
    @Throws(CborException::class)
    public fun writeStartMapBlocking(size: Long) {
        require(size >= 0L) { "Map size must be non-negative, got $size" }
        prepareSimpleValueWrite(5, indefinite = false)
        ensureHeaderSpaceSync()
        putHeaderBits(5, size)
        val useCanonical = config.canonicalMode != CanonicalMode.NONE && size > 0L
        val frame = pushFrame(major = 5, indefinite = false, size = size, useCanonicalSpool = useCanonical)
        if (useCanonical) {
            enterCanonicalMapSpool(frame)
        }
    }

    /**
     * Blocking convenience wrapper around [writeStartIndefiniteMap] for synchronous Java and Kotlin callers.
     *
     * @throws CborException If [CborEncoderConfig.definiteLengthsOnly] is enabled or the generator is in an invalid state.
     */
    @Throws(CborException::class)
    public fun writeStartIndefiniteMapBlocking() {
        ensureIndefiniteAllowed("map")
        if (config.canonicalMode != CanonicalMode.NONE) {
            prepareSimpleValueWrite(5, indefinite = false)
            val frame = pushFrame(major = 5, indefinite = true, size = -1L, useCanonicalSpool = true)
            enterCanonicalMapSpool(frame)
        } else {
            prepareSimpleValueWrite(5, indefinite = true)
            if (pos == bufferLimit) flushBufferSync()
            putByte(0xbf)
            pushFrame(major = 5, indefinite = true, size = -1L, useCanonicalSpool = false)
        }
    }

    /**
     * Blocking convenience wrapper around [writeEndMap] for synchronous Java and Kotlin callers.
     *
     * @throws CborException If not inside a map, if a key lacks a value, if definite pair count mismatches, or if canonical duplicate keys are detected.
     */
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

    /**
     * Blocking convenience wrapper around [writeTagLong] for synchronous Java and Kotlin callers.
     *
     * @param unsignedBits Raw 64-bit unsigned semantic tag bit pattern.
     * @throws CborException If the generator is closed or in an invalid write state.
     */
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

    /**
     * Blocking convenience wrapper around [writeBoolean] for synchronous Java and Kotlin callers.
     *
     * @param value Boolean value to encode.
     * @throws CborException If the generator is closed or in an invalid write state.
     */
    @Throws(CborException::class)
    public fun writeBooleanBlocking(value: Boolean) {
        prepareSimpleValueWrite(7, indefinite = false)
        if (pos == bufferLimit) flushBufferSync()
        putByte(if (value) 0xf5 else 0xf4)
        completeValueWriteSync()
    }

    /**
     * Blocking convenience wrapper around [writeNull] for synchronous Java and Kotlin callers.
     *
     * @throws CborException If the generator is closed or in an invalid write state.
     */
    @Throws(CborException::class)
    public fun writeNullBlocking() {
        prepareSimpleValueWrite(7, indefinite = false)
        if (pos == bufferLimit) flushBufferSync()
        putByte(0xf6)
        completeValueWriteSync()
    }

    /**
     * Blocking convenience wrapper around [writeUndefined] for synchronous Java and Kotlin callers.
     *
     * @throws CborException If the generator is closed or in an invalid write state.
     */
    @Throws(CborException::class)
    public fun writeUndefinedBlocking() {
        prepareSimpleValueWrite(7, indefinite = false)
        if (pos == bufferLimit) flushBufferSync()
        putByte(0xf7)
        completeValueWriteSync()
    }

    /**
     * Blocking convenience wrapper around [writeSimpleByte] for synchronous Java and Kotlin callers.
     *
     * @param value Raw 8-bit unsigned simple value code (unsigned values `24` through `31` are reserved).
     * @throws IllegalArgumentException If the unsigned value is in the reserved range `24` to `31`.
     * @throws CborException If the generator is closed or in an invalid write state.
     */
    @Throws(CborException::class)
    public fun writeSimpleByteBlocking(value: Byte) {
        val u = value.toInt() and 0xff
        require(u !in 24..31) { "Simple values 24 through 31 are reserved" }
        prepareSimpleValueWrite(7, indefinite = false)
        ensureHeaderSpaceSync()
        putSimpleValueBody(u)
        completeValueWriteSync()
    }

    /**
     * Blocking convenience wrapper around [writeFloat16] for synchronous Java and Kotlin callers.
     *
     * @param value Floating-point value to encode.
     * @throws CborException If a non-canonical NaN is rejected or the generator is in an invalid state.
     */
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

    /**
     * Blocking convenience wrapper around [writeFloat32] for synchronous Java and Kotlin callers.
     *
     * @param value Single-precision floating-point value to encode.
     * @throws CborException If a non-canonical NaN is rejected or the generator is in an invalid state.
     */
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

    /**
     * Blocking convenience wrapper around [writeFloat64] for synchronous Java and Kotlin callers.
     *
     * @param value Double-precision floating-point value to encode.
     * @throws CborException If a non-canonical NaN is rejected or the generator is in an invalid state.
     */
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

    /**
     * Blocking convenience wrapper around [writeFloat] for synchronous Java and Kotlin callers.
     *
     * @param value Floating-point value to encode.
     * @throws CborException If a non-canonical NaN is rejected or the generator is in an invalid state.
     */
    @Throws(CborException::class)
    public fun writeFloatBlocking(value: Double) {
        if (config.narrowFloats) {
            writeNarrowedFloatSync(value)
        } else {
            writeFloat64Blocking(value)
        }
    }

    /**
     * Blocking convenience wrapper around [copyCurrentEvent] for synchronous Java and Kotlin callers.
     *
     * Materializes full indefinite items when [CborEncoderConfig.definiteLengthsOnly] applies or when
     * [CborEncoderConfig.canonicalMode] applies to an indefinite map.
     *
     * @param parser Source [CborParser] positioned on the token to copy.
     * @throws CborException If [parser] has no current token, reading fails, or encoding violates [config].
     */
    @Throws(CborException::class)
    public fun copyCurrentEventBlocking(parser: CborParser) {
        if (hasSyncTarget && parser.isInMemorySlice) {
            copyCurrentEventSync(parser)
        } else {
            runBlocking { copyCurrentEvent(parser) }
        }
    }

    /**
     * Blocking convenience wrapper around [copyCurrentStructure] for synchronous Java and Kotlin callers.
     *
     * Materializes the full structure when [CborEncoderConfig.canonicalMode] is active or when
     * [CborEncoderConfig.definiteLengthsOnly] applies to an indefinite-length structure.
     *
     * @param parser Source [CborParser] positioned on the token, tag chain, or structure start to copy.
     * @throws CborException If [parser] has no current token, input is truncated, or encoding violates [config].
     */
    @Throws(CborException::class)
    public fun copyCurrentStructureBlocking(parser: CborParser) {
        if (hasSyncTarget && parser.isInMemorySlice) {
            copyCurrentStructureSync(parser)
        } else {
            runBlocking { copyCurrentStructure(parser) }
        }
    }

    /**
     * Blocking convenience wrapper around [writeDataItem] for synchronous Java and Kotlin callers.
     *
     * @param item CBOR data item tree to encode.
     * @throws CborException If encoding [item] violates [config] or the generator is in an invalid state.
     */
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

    /**
     * Blocking convenience wrapper around [flush] for synchronous Java and Kotlin callers.
     *
     * @throws CborException If this generator is closed or flushing to the target fails.
     */
    @Throws(CborException::class)
    public fun flushBlocking() {
        checkNotClosed()
        if (canonicalSpoolDepth > 0) {
            flushSavedTargetSync()
        } else {
            flushBufferSync()
        }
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
            CborTokenType.END_INDEFINITE_BYTE_STRING -> copyEndIndefiniteByteStringEventSync(parser)
            CborTokenType.TEXT_STRING -> copyTextStringEventSync(parser)
            CborTokenType.START_INDEFINITE_TEXT_STRING -> {
                if (config.definiteLengthsOnly) {
                    writeTextStringBlocking(parser.readTextBlocking())
                } else {
                    writeStartIndefiniteTextStringBlocking()
                }
            }
            CborTokenType.END_INDEFINITE_TEXT_STRING -> copyEndIndefiniteTextStringEventSync(parser)
            CborTokenType.START_ARRAY -> copyStartArrayEventSync(parser)
            CborTokenType.END_ARRAY -> writeEndArrayBlocking()
            CborTokenType.START_MAP -> copyStartMapEventSync(parser)
            CborTokenType.END_MAP -> writeEndMapBlocking()
            CborTokenType.TAG -> writeTagBlocking(parser.tagValue.toLong())
            CborTokenType.SIMPLE_VALUE -> writeSimpleByteBlocking(parser.simpleByteValue)
            CborTokenType.FLOAT -> copyFloatEventSync(parser)
        }
    }

    private fun isUntaggedMapKeyPosition(): Boolean =
        pendingTagCount == 0 &&
            deferredBignumTag == 0 &&
            depth > 0 &&
            framePool!![depth - 1].expectingFieldName

    private fun copyEndIndefiniteByteStringEventSync(parser: CborParser) {
        if (!writeContext.inIndefiniteByteString && parser.hasCachedBytes()) {
            val bytes = parser.readBytesBlocking()
            if (config.definiteLengthsOnly || deferredBignumTag != 0) {
                writeByteStringBlocking(bytes)
            } else {
                writeStartIndefiniteByteStringBlocking()
                if (bytes.isNotEmpty()) {
                    writeByteStringBlocking(bytes)
                }
                writeEndIndefiniteByteStringBlocking()
            }
            return
        }
        writeEndIndefiniteByteStringBlocking()
    }

    private suspend fun copyEndIndefiniteByteStringEventSuspend(parser: CborParser) {
        if (!writeContext.inIndefiniteByteString && parser.hasCachedBytes()) {
            val bytes = parser.readBytes()
            if (config.definiteLengthsOnly || deferredBignumTag != 0) {
                writeByteString(bytes)
            } else {
                writeStartIndefiniteByteString()
                if (bytes.isNotEmpty()) {
                    writeByteString(bytes)
                }
                writeEndIndefiniteByteString()
            }
            return
        }
        writeEndIndefiniteByteString()
    }

    private fun copyEndIndefiniteTextStringEventSync(parser: CborParser) {
        if (!writeContext.inIndefiniteTextString && parser.hasCachedText()) {
            val text = parser.readTextBlocking()
            if (config.definiteLengthsOnly) {
                writeTextStringBlocking(text)
            } else {
                val mapFrame = if (isUntaggedMapKeyPosition()) currentFrameOrNull() else null
                writeStartIndefiniteTextStringBlocking()
                if (text.isNotEmpty()) {
                    writeTextStringBlocking(text)
                }
                writeEndIndefiniteTextStringBlocking()
                mapFrame?.setStringKeyMetadataOnly(text)
            }
            return
        }
        writeEndIndefiniteTextStringBlocking()
    }

    private suspend fun copyEndIndefiniteTextStringEventSuspend(parser: CborParser) {
        if (!writeContext.inIndefiniteTextString && parser.hasCachedText()) {
            val text = parser.readText()
            if (config.definiteLengthsOnly) {
                writeTextString(text)
            } else {
                val mapFrame = if (isUntaggedMapKeyPosition()) currentFrameOrNull() else null
                writeStartIndefiniteTextString()
                if (text.isNotEmpty()) {
                    writeTextString(text)
                }
                writeEndIndefiniteTextString()
                mapFrame?.setStringKeyMetadataOnly(text)
            }
            return
        }
        writeEndIndefiniteTextString()
    }

    private fun copyByteStringEventSync(parser: CborParser) {
        checkNotClosed()
        if (parser.hasCachedBytes() || parser.hasCachedMaterializedBytes() || parser.hasCompletedStringInWindow()) {
            writeByteStringBlocking(parser.readBytesBlocking())
            return
        }
        parser.ensureUnreadDefinitePayload("byte string")
        parser.ensureInMemorySlicePayloadAvailable()
        val len = parser.currentLength
        writeByteStringHeaderBlocking(len)
        if (len == 0L) {
            parser.readPayloadBytesBlocking(EMPTY_BYTES)
            return
        }
        val scratch = ByteArray(minOf(len, maxChunkSize.toLong()).toInt())
        while (parser.remainingPayloadBytes > 0L) {
            val n = parser.readPayloadBytesBlocking(scratch)
            if (n <= 0) break
            writeRawPayloadBlocking(scratch, 0, n)
        }
    }

    private suspend fun copyByteStringEventSuspend(parser: CborParser) {
        checkNotClosed()
        if (parser.hasCachedBytes() || parser.hasCachedMaterializedBytes() || parser.hasCompletedStringInWindow()) {
            writeByteString(parser.readBytes())
            return
        }
        parser.ensureUnreadDefinitePayload("byte string")
        parser.ensureInMemorySlicePayloadAvailable()
        val len = parser.currentLength
        writeByteStringHeader(len)
        if (len == 0L) {
            parser.readPayloadBytes(EMPTY_BYTES)
            return
        }
        val scratch = ByteArray(minOf(len, maxChunkSize.toLong()).toInt())
        while (parser.remainingPayloadBytes > 0L) {
            val n = parser.readPayloadBytes(scratch)
            if (n <= 0) break
            writeRawPayload(scratch, 0, n)
        }
    }

    private fun copyTextStringEventSync(parser: CborParser) {
        checkNotClosed()
        if (parser.hasCachedText() || parser.hasCachedMaterializedText() || parser.hasCompletedStringInWindow()) {
            writeTextStringBlocking(parser.readTextBlocking())
            return
        }
        parser.ensureUnreadDefinitePayload("text string")
        val len = parser.currentLength
        if (len <= maxChunkSize || isUntaggedMapKeyPosition()) {
            writeTextStringBlocking(parser.readTextBlocking())
            return
        }
        if (parser.prevalidateDefiniteTextInWindowOrNull()) {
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
            return
        }
        val validated = parser.readValidatedDefiniteTextBytesBlocking()
        prepareSimpleValueWrite(3, indefinite = false)
        ensureHeaderSpaceSync()
        putHeaderBits(3, validated.size.toLong())
        writeRawBytesSync(validated, 0, validated.size)
        completeValueWriteSync()
    }

    private suspend fun copyTextStringEventSuspend(parser: CborParser) {
        checkNotClosed()
        if (parser.hasCachedText() || parser.hasCachedMaterializedText() || parser.hasCompletedStringInWindow()) {
            writeTextString(parser.readText())
            return
        }
        parser.ensureUnreadDefinitePayload("text string")
        val len = parser.currentLength
        if (len <= maxChunkSize || isUntaggedMapKeyPosition()) {
            writeTextString(parser.readText())
            return
        }
        if (parser.prevalidateDefiniteTextInWindowOrNull()) {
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
            return
        }
        val validated = parser.readValidatedDefiniteTextBytes()
        prepareSimpleValueWrite(3, indefinite = false)
        if (bufferLimit - pos < 9) flushBufferSuspend()
        putHeaderBits(3, validated.size.toLong())
        writeRawBytesSuspend(validated, 0, validated.size)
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

    // --- Shared non-inline suspend token slow-path helpers ---

    private suspend fun writePreparedHeaderTokenSlowSuspend(
        major: Int,
        unsignedBits: Long,
    ) {
        if (bufferLimit - pos < 9) flushBufferSuspend()
        putHeaderBits(major, unsignedBits)
        completeValueWriteSync()
    }

    private suspend fun writePreparedSingleByteSlowSuspend(initialByte: Int) {
        if (pos == bufferLimit) flushBufferSuspend()
        putByte(initialByte)
        completeValueWriteSync()
    }

    private suspend fun writePreparedSimpleValueSlowSuspend(u: Int) {
        if (bufferLimit - pos < 2) flushBufferSuspend()
        putSimpleValueBody(u)
        completeValueWriteSync()
    }

    private suspend fun writePreparedTagSlowSuspend(unsignedBits: Long) {
        if (bufferLimit - pos < 9) flushBufferSuspend()
        putHeaderBits(6, unsignedBits)
        pendingTagCount++
    }

    private suspend fun writePreparedStringTokenSlowSuspend(
        text: String,
        utf8Len: Long,
    ) {
        if (bufferLimit - pos < 9) flushBufferSuspend()
        putHeaderBits(3, utf8Len)
        if (utf8Len <= (bufferLimit - pos).toLong()) {
            putUtf8BodyInBuffer(text, utf8Len)
        } else {
            writeUtf8ChunkedSuspend(text)
        }
        completeValueWriteSync()
    }

    private suspend fun writePreparedByteStringSlowSuspend(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ) {
        if (bufferLimit - pos < 9) flushBufferSuspend()
        putHeaderBits(2, length.toLong())
        writeRawBytesSuspend(bytes, offset, length)
        completeValueWriteSync()
    }

    private suspend fun writePreparedByteStringHeaderSlowSuspend(length: Long) {
        if (bufferLimit - pos < 9) flushBufferSuspend()
        putHeaderBits(2, length)
        if (length == 0L) {
            completeValueWriteSync()
        } else {
            remainingRawPayloadBytes = length
        }
    }

    private suspend fun writeRawPayloadSlowSuspend(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ) {
        writeRawBytesSuspend(bytes, offset, length)
        remainingRawPayloadBytes -= length
        if (remainingRawPayloadBytes == 0L) {
            completeValueWriteSync()
        }
    }

    private suspend fun writeStartIndefiniteSlowSuspend(
        initialByte: Int,
        major: Int,
    ) {
        if (pos == bufferLimit) flushBufferSuspend()
        putByte(initialByte)
        pushFrame(major = major, indefinite = true, size = -1L, useCanonicalSpool = false)
    }

    private suspend fun writeBreakAndCompleteSlowSuspend() {
        if (pos == bufferLimit) flushBufferSuspend()
        putByte(0xff)
        completeValueWriteSync()
    }

    private suspend fun writeStartArraySlowSuspend(size: Long) {
        if (bufferLimit - pos < 9) flushBufferSuspend()
        putHeaderBits(4, size)
        pushFrame(major = 4, indefinite = false, size = size, useCanonicalSpool = false)
    }

    private suspend fun writeStartMapSlowSuspend(size: Long) {
        if (bufferLimit - pos < 9) flushBufferSuspend()
        putHeaderBits(5, size)
        val useCanonical = config.canonicalMode != CanonicalMode.NONE && size > 0L
        val frame = pushFrame(major = 5, indefinite = false, size = size, useCanonicalSpool = useCanonical)
        if (useCanonical) {
            enterCanonicalMapSpool(frame)
        }
    }

    private suspend fun writePreparedFixedFloatSlowSuspend(
        initialByte: Int,
        bits: Long,
        width: Int,
    ) {
        if (bufferLimit - pos < 9) flushBufferSuspend()
        putFixedWidth(initialByte, bits, width)
        completeValueWriteSync()
    }

    private suspend fun writePreparedNarrowedFloatSlowSuspend(effectiveValue: Double) {
        if (bufferLimit - pos < 9) flushBufferSuspend()
        putNarrowedFloatBody(effectiveValue)
        completeValueWriteSync()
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

    private fun tryWriteLargeBigIntegerFast(value: BigInteger): Boolean {
        if (closed || remainingRawPayloadBytes != 0L || deferredBignumTag != 0 || isParentIndefiniteBignum()) {
            return false
        }
        val negative = value.signum() < 0
        val magnitudeItem = if (negative) value.not() else value
        val rawMag = magnitudeItem.toByteArray()
        val firstNonZero = skipLeadingZeros(rawMag, 0, rawMag.size)
        val magLen = rawMag.size - firstNonZero
        if (magLen > bufferLimit - pos - 18) return false
        prepareTagWrite()
        val tagVal = if (negative) 3L else 2L
        putHeaderBits(6, tagVal)
        pendingTagCount++
        prepareSimpleValueWrite(2, indefinite = false)
        putHeaderBits(2, magLen.toLong())
        if (magLen > 0) {
            System.arraycopy(rawMag, firstNonZero, buffer, pos, magLen)
            pos += magLen
            bytesWritten += magLen.toLong()
        }
        completeValueWriteSync()
        return true
    }

    private suspend fun writeLargeBigIntegerSlowSuspend(value: BigInteger) {
        val negative = value.signum() < 0
        val magnitudeItem = if (negative) value.not() else value
        val rawMag = magnitudeItem.toByteArray()
        val firstNonZero = skipLeadingZeros(rawMag, 0, rawMag.size)
        val magLen = rawMag.size - firstNonZero
        writeTagLong(if (negative) 3L else 2L)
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

    private fun canonicalSortOrder(): CanonicalSortOrder =
        if (config.canonicalMode == CanonicalMode.CORE_DETERMINISTIC) {
            CanonicalSortOrder.CORE_DETERMINISTIC
        } else {
            CanonicalSortOrder.LENGTH_FIRST
        }

    private fun enterCanonicalMapSpool(frame: CborWriteContext) {
        val spool = canonicalSpool ?: CborWriteContext.CanonicalMapSpool.create().also { canonicalSpool = it }
        if (canonicalSpoolDepth == 0) {
            savedTargetBuffer = buffer
            savedTargetSegment = rawBufferSegment
            savedTargetLimit = bufferLimit
            savedTargetPos = pos
            buffer = spool.buf
            rawBufferSegment = spool.rawSegment()
            bufferLimit = spool.buf.size
            pos = 0
        }
        canonicalSpoolDepth++
        frame.spoolEntriesStart = pos
        frame.spoolBaseSlot = spool.slotWatermark
        frame.spoolEntryCount = 0
        frame.spoolCurKeyStart = pos
        frame.spoolCurKeyEnd = pos
    }

    private fun unwindCanonicalSpoolAbruptly() {
        if (canonicalSpoolDepth <= 0) return
        canonicalSpoolDepth = 0
        buffer = savedTargetBuffer
        rawBufferSegment = savedTargetSegment
        bufferLimit = savedTargetLimit
        pos = savedTargetPos
        savedTargetBuffer = EMPTY_BYTES
        savedTargetSegment = EMPTY_SEGMENT
        savedTargetLimit = 0
        savedTargetPos = 0
        canonicalSpool?.resetAfterOutermost()
    }

    private fun finishNestedCanonicalMapInPlace(
        spool: CborWriteContext.CanonicalMapSpool,
        top: CborWriteContext,
    ) {
        val baseSlot = top.spoolBaseSlot
        val count = top.spoolEntryCount
        canonicalSpoolDepth--
        try {
            spool.sortAndVerify(
                baseSlot = baseSlot,
                count = count,
                sortOrder = canonicalSortOrder(),
                checkDuplicates = !config.allowDuplicateMapKeys,
                frame = top,
            )
        } catch (t: Throwable) {
            spool.slotWatermark = baseSlot
            pos = top.spoolEntriesStart
            throw t
        }
        val newPos = spool.compactNestedInPlace(top, pos)
        buffer = spool.buf
        rawBufferSegment = spool.rawSegment()
        bufferLimit = spool.buf.size
        pos = newPos
        if (top.indefinite) {
            bytesWritten += cborHeaderByteLength(count.toLong()).toLong()
        }
    }

    private fun finishCanonicalEndMapSync(top: CborWriteContext) {
        val spool = canonicalSpool!!
        if (canonicalSpoolDepth > 1) {
            finishNestedCanonicalMapInPlace(spool, top)
            return
        }
        val baseSlot = top.spoolBaseSlot
        val count = top.spoolEntryCount
        unwindTargetBufferAfterOutermostSpool()
        try {
            spool.sortAndVerify(
                baseSlot = baseSlot,
                count = count,
                sortOrder = canonicalSortOrder(),
                checkDuplicates = !config.allowDuplicateMapKeys,
                frame = top,
            )
            if (top.indefinite) {
                ensureHeaderSpaceSync()
                putHeaderBits(5, count.toLong())
            }
            val order = spool.order
            val kStarts = spool.keyStarts
            val vEnds = spool.valEnds
            val spoolBuf = spool.buf
            var i = 0
            while (i < count) {
                val firstSlot = order[baseSlot + i]
                val runStart = kStarts[firstSlot]
                var runEnd = vEnds[firstSlot]
                i++
                while (i < count) {
                    val nextSlot = order[baseSlot + i]
                    if (kStarts[nextSlot] != runEnd) break
                    runEnd = vEnds[nextSlot]
                    i++
                }
                val runLen = runEnd - runStart
                if (runLen > 0) {
                    writePreCountedBytesSync(spoolBuf, runStart, runLen)
                }
            }
        } finally {
            spool.resetAfterOutermost()
        }
    }

    private fun tryFinishCanonicalEndMapNoFlush(top: CborWriteContext): Boolean {
        val spool = canonicalSpool!!
        if (canonicalSpoolDepth > 1) {
            finishNestedCanonicalMapInPlace(spool, top)
            return true
        }
        val count = top.spoolEntryCount
        val totalSpoolBytes = pos - top.spoolEntriesStart
        val needed = totalSpoolBytes + if (top.indefinite) 9 else 0
        if (needed > savedTargetLimit - savedTargetPos) {
            return false
        }
        val baseSlot = top.spoolBaseSlot
        unwindTargetBufferAfterOutermostSpool()
        try {
            spool.sortAndVerify(
                baseSlot = baseSlot,
                count = count,
                sortOrder = canonicalSortOrder(),
                checkDuplicates = !config.allowDuplicateMapKeys,
                frame = top,
            )
            if (top.indefinite) {
                putHeaderBits(5, count.toLong())
            }
            val order = spool.order
            val kStarts = spool.keyStarts
            val vEnds = spool.valEnds
            val spoolBuf = spool.buf
            var i = 0
            while (i < count) {
                val firstSlot = order[baseSlot + i]
                val runStart = kStarts[firstSlot]
                var runEnd = vEnds[firstSlot]
                i++
                while (i < count) {
                    val nextSlot = order[baseSlot + i]
                    if (kStarts[nextSlot] != runEnd) break
                    runEnd = vEnds[nextSlot]
                    i++
                }
                val runLen = runEnd - runStart
                if (runLen > 0) {
                    System.arraycopy(spoolBuf, runStart, buffer, pos, runLen)
                    pos += runLen
                }
            }
        } finally {
            spool.resetAfterOutermost()
        }
        return true
    }

    private suspend fun finishCanonicalEndMapAndCompleteSlowSuspend(top: CborWriteContext) {
        finishCanonicalEndMapSuspend(top)
        completeValueWriteSync()
    }

    private suspend fun finishCanonicalEndMapSuspend(top: CborWriteContext) {
        val spool = canonicalSpool!!
        if (canonicalSpoolDepth > 1) {
            finishNestedCanonicalMapInPlace(spool, top)
            return
        }
        val baseSlot = top.spoolBaseSlot
        val count = top.spoolEntryCount
        unwindTargetBufferAfterOutermostSpool()
        try {
            spool.sortAndVerify(
                baseSlot = baseSlot,
                count = count,
                sortOrder = canonicalSortOrder(),
                checkDuplicates = !config.allowDuplicateMapKeys,
                frame = top,
            )
            if (top.indefinite) {
                if (bufferLimit - pos < 9) flushBufferSuspend()
                putHeaderBits(5, count.toLong())
            }
            val order = spool.order
            val kStarts = spool.keyStarts
            val vEnds = spool.valEnds
            val spoolBuf = spool.buf
            var i = 0
            while (i < count) {
                val firstSlot = order[baseSlot + i]
                val runStart = kStarts[firstSlot]
                var runEnd = vEnds[firstSlot]
                i++
                while (i < count) {
                    val nextSlot = order[baseSlot + i]
                    if (kStarts[nextSlot] != runEnd) break
                    runEnd = vEnds[nextSlot]
                    i++
                }
                val runLen = runEnd - runStart
                if (runLen > 0) {
                    writePreCountedBytesSuspend(spoolBuf, runStart, runLen)
                }
            }
        } finally {
            spool.resetAfterOutermost()
        }
    }

    private fun unwindTargetBufferAfterOutermostSpool() {
        canonicalSpoolDepth = 0
        buffer = savedTargetBuffer
        rawBufferSegment = savedTargetSegment
        bufferLimit = savedTargetLimit
        pos = savedTargetPos
        savedTargetBuffer = EMPTY_BYTES
        savedTargetSegment = EMPTY_SEGMENT
        savedTargetLimit = 0
        savedTargetPos = 0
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

    private class TreeCursor : java.util.function.BiConsumer<CborDataItem, CborDataItem> {
        var containers: Array<Any?> = arrayOfNulls(16)
        var aux: Array<Any?> = arrayOfNulls(16)
        var indices: IntArray = IntArray(16)
        var sizes: IntArray = IntArray(16)
        var metaBytes: IntArray = IntArray(16)
        var metaSlots: IntArray = IntArray(16)
        var flags: ByteArray = ByteArray(16)
        var top: Int = 0
        var keyScratch: CanonicalKeyScratch? = null

        var kvStack: Array<CborDataItem?> = EMPTY_KV_STACK
        var kvTop: Int = 0

        var payloadKind: Int = PAYLOAD_NONE
        var payloadRef: Any? = null
        var payloadOffset: Long = 0L
        var payloadEnd: Long = 0L
        var payloadSlabIndex: Int = 0

        var activeFlowItem: CborDataItem? = null
        var activeFlowInMapKey: Boolean = false
        var activeFlowNormalizedBignum: Boolean = false
        var savedRetainSlices: Boolean = false
        var savedPrevNegZero: java.util.IdentityHashMap<CborDataItem, Boolean>? = null
        var hasSavedPrevNegZero: Boolean = false

        val bignumScanScratch: LongArray = LongArray(3)

        fun getOrCreateKeyScratch(): CanonicalKeyScratch =
            keyScratch ?: CanonicalKeyScratch.create().also { keyScratch = it }

        override fun accept(
            key: CborDataItem,
            value: CborDataItem,
        ) {
            val t = kvTop
            if (t + 2 > kvStack.size) {
                val nextCap = maxOf(32, maxOf(kvStack.size shl 1, t + 2))
                kvStack = kvStack.copyOf(nextCap)
            }
            kvStack[t] = key
            kvStack[t + 1] = value
            kvTop = t + 2
        }

        fun stageMapKv(
            entries: Map<CborDataItem, CborDataItem>,
            expectedCount: Int,
        ): Int {
            val base = kvTop
            val needed = base + (expectedCount shl 1)
            if (needed > kvStack.size) {
                var nextCap = maxOf(32, kvStack.size)
                while (nextCap < needed) {
                    val doubled = nextCap shl 1
                    nextCap = if (doubled > 0) doubled else needed
                    if (doubled <= 0) break
                }
                kvStack = kvStack.copyOf(nextCap)
            }
            try {
                entries.forEach(this)
            } catch (t: Throwable) {
                discardStagedMapKv(base)
                throw t
            }
            return base
        }

        fun discardStagedMapKv(base: Int) {
            val end = kvTop
            for (i in base until end) {
                kvStack[i] = null
            }
            kvTop = base
        }

        fun commitStagedMapKv(
            map: CborMap,
            base: Int,
            flag: Int,
        ): Boolean {
            val actualPairs = (kvTop - base) ushr 1
            if (actualPairs == 0) {
                kvTop = base
                return false
            }
            val t = top
            ensureCap(t)
            containers[t] = map
            aux[t] = null
            indices[t] = 0
            sizes[t] = actualPairs
            metaBytes[t] = 0
            metaSlots[t] = base
            flags[t] = flag.toByte()
            top = t + 1
            return true
        }

        fun popMapKv(slot: Int) {
            val base = metaSlots[slot]
            val spanEnd = base + (sizes[slot] shl 1)
            val clearEnd = minOf(kvTop, spanEnd)
            for (i in base until clearEnd) {
                kvStack[i] = null
            }
            if (kvTop == spanEnd) {
                kvTop = base
            }
            pop(slot)
        }

        fun startByteArrayPayload(
            arr: ByteArray,
            offset: Int,
            end: Int,
        ) {
            payloadKind = PAYLOAD_BYTE_ARRAY
            payloadRef = arr
            payloadOffset = offset.toLong()
            payloadEnd = end.toLong()
            payloadSlabIndex = 0
        }

        fun startSegmentPayload(
            segObj: Any,
            offset: Long,
            end: Long,
        ) {
            payloadKind = PAYLOAD_SEGMENT
            payloadRef = segObj
            payloadOffset = offset
            payloadEnd = end
            payloadSlabIndex = 0
        }

        fun startMultiSlabPayload(
            slab: MultiSlabSlice,
            skipBytes: Long,
            length: Long,
        ) {
            val segs = slab.segments
            var remSkip = skipBytes
            var sIdx = 0
            while (sIdx < segs.size) {
                val sLen = segs[sIdx].byteSize()
                if (remSkip < sLen) break
                remSkip -= sLen
                sIdx++
            }
            payloadKind = PAYLOAD_MULTI_SLAB
            payloadRef = slab
            payloadSlabIndex = sIdx
            payloadOffset = remSkip
            payloadEnd = length
        }

        fun startUtf8Payload(
            text: String,
            charIndex: Int,
            charEnd: Int,
            isAscii: Boolean,
        ) {
            payloadKind = PAYLOAD_UTF8
            payloadRef = text
            payloadOffset = charIndex.toLong()
            payloadEnd = charEnd.toLong()
            payloadSlabIndex = if (isAscii) 1 else 0
        }

        fun clearPayload() {
            payloadKind = PAYLOAD_NONE
            payloadRef = null
            payloadOffset = 0L
            payloadEnd = 0L
            payloadSlabIndex = 0
        }

        fun ensureCap(t: Int) {
            if (t == containers.size) {
                val newCap = t shl 1
                containers = containers.copyOf(newCap)
                aux = aux.copyOf(newCap)
                indices = indices.copyOf(newCap)
                sizes = sizes.copyOf(newCap)
                metaBytes = metaBytes.copyOf(newCap)
                metaSlots = metaSlots.copyOf(newCap)
                flags = flags.copyOf(newCap)
            }
        }

        fun push(
            container: Any,
            index: Int,
            flag: Int,
        ) {
            val t = top
            ensureCap(t)
            containers[t] = container
            aux[t] = null
            indices[t] = index
            sizes[t] = 0
            metaBytes[t] = 0
            metaSlots[t] = 0
            flags[t] = flag.toByte()
            top = t + 1
        }

        fun pushSized(
            container: Any,
            index: Int,
            size: Int,
            flag: Int,
        ) {
            val t = top
            ensureCap(t)
            containers[t] = container
            aux[t] = null
            indices[t] = index
            sizes[t] = size
            metaBytes[t] = 0
            metaSlots[t] = 0
            flags[t] = flag.toByte()
            top = t + 1
        }

        fun pushCanonicalMap(
            container: Any,
            count: Int,
            baseByte: Int,
            baseSlot: Int,
            flag: Int,
        ) {
            val t = top
            ensureCap(t)
            containers[t] = container
            aux[t] = null
            indices[t] = 0
            sizes[t] = count
            metaBytes[t] = baseByte
            metaSlots[t] = baseSlot
            flags[t] = flag.toByte()
            top = t + 1
        }

        fun pop(slot: Int) {
            containers[slot] = null
            aux[slot] = null
            top = slot
        }

        fun reset() {
            for (i in 0 until top) {
                containers[i] = null
                aux[i] = null
            }
            top = 0
            for (i in 0 until kvTop) {
                kvStack[i] = null
            }
            kvTop = 0
            if (kvStack.size > MAX_BI_CONSUMER_MAP_ENTRIES * 2) {
                kvStack = EMPTY_KV_STACK
            }
            clearPayload()
            activeFlowItem = null
            activeFlowInMapKey = false
            activeFlowNormalizedBignum = false
            savedRetainSlices = false
            savedPrevNegZero = null
            hasSavedPrevNegZero = false
            keyScratch?.reset()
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
                    CURSOR_KIND_ARRAY_RAW -> stepArrayRawCursorSync(cursor, slot, flag, inMapKey, retainSlices)
                    CURSOR_KIND_ARRAY -> {
                        @Suppress("UNCHECKED_CAST")
                        val list = cursor.containers[slot] as List<CborDataItem>
                        var idx = cursor.indices[slot]
                        val size = list.size
                        var descended = false
                        while (idx < size) {
                            val child = list[idx++]
                            cursor.indices[slot] = idx
                            if (emitOrPushTreeItemSync(cursor, child, inMapKey, retainSlices)) {
                                descended = true
                                break
                            }
                        }
                        if (!descended) {
                            popCursorContainerSync(cursor, slot, flag)
                        }
                    }
                    CURSOR_KIND_MAP_KV -> stepMapKvCursorSync(cursor, slot, flag, inMapKey, retainSlices)
                    CURSOR_KIND_MAP_ITER -> {
                        @Suppress("UNCHECKED_CAST")
                        val iter = cursor.containers[slot] as Iterator<Map.Entry<CborDataItem, CborDataItem>>
                        var descended = false
                        while (iter.hasNext()) {
                            val entry = iter.next()
                            val key = entry.key
                            val value = entry.value
                            cursor.aux[slot] = key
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
                    CURSOR_KIND_MAP_FLAT -> stepMapFlatCursorSync(cursor, slot, flag, inMapKey, retainSlices)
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

    private fun buildTreeCursorPath(cursor: TreeCursor): String =
        formatTreeCursorDiagnosticPath(
            basePath = if (depth == 0) "$" else writeContext.pathAsString(),
            containers = cursor.containers,
            aux = cursor.aux,
            indices = cursor.indices,
            flags = cursor.flags,
            metaBaseSlots = cursor.metaSlots,
            top = cursor.top,
            keyScratch = cursor.keyScratch,
            kindMask = CURSOR_KIND_MASK,
            kindArray = CURSOR_KIND_ARRAY,
            kindMapIter = CURSOR_KIND_MAP_ITER,
            kindMapPairs = CURSOR_KIND_MAP_PAIRS,
            kindCanonicalMap = CURSOR_KIND_CANONICAL_MAP,
            kindMapFlat = CURSOR_KIND_MAP_FLAT,
            preserveOrderBit = CURSOR_PRESERVE_ORDER_BIT,
            kvStack = cursor.kvStack,
            kindMapKv = CURSOR_KIND_MAP_KV,
            kindArrayRaw = CURSOR_KIND_ARRAY_RAW,
        )

    private fun insertPendingBelowTop(
        cursor: TreeCursor,
        pendingItem: CborDataItem,
        pendingFlag: Int,
    ) {
        insertPendingAt(cursor, cursor.top - 1, pendingItem, pendingFlag)
    }

    private fun insertPendingAt(
        cursor: TreeCursor,
        insertSlot: Int,
        pendingItem: CborDataItem,
        pendingFlag: Int,
    ) {
        val curTop = cursor.top
        if (insertSlot >= curTop) {
            cursor.push(pendingItem, 0, pendingFlag)
            return
        }
        cursor.ensureCap(curTop)
        var s = curTop
        while (s > insertSlot) {
            val prev = s - 1
            cursor.containers[s] = cursor.containers[prev]
            cursor.aux[s] = cursor.aux[prev]
            cursor.indices[s] = cursor.indices[prev]
            cursor.sizes[s] = cursor.sizes[prev]
            cursor.metaBytes[s] = cursor.metaBytes[prev]
            cursor.metaSlots[s] = cursor.metaSlots[prev]
            cursor.flags[s] = cursor.flags[prev]
            s = prev
        }
        cursor.containers[insertSlot] = pendingItem
        cursor.aux[insertSlot] = null
        cursor.indices[insertSlot] = 0
        cursor.sizes[insertSlot] = 0
        cursor.metaBytes[insertSlot] = 0
        cursor.metaSlots[insertSlot] = 0
        cursor.flags[insertSlot] = pendingFlag.toByte()
        cursor.top = curTop + 1
    }

    private fun stepArrayRawCursorSync(
        cursor: TreeCursor,
        slot: Int,
        flag: Int,
        inMapKey: Boolean,
        retainSlices: Boolean,
    ) {
        @Suppress("UNCHECKED_CAST")
        val arr = cursor.containers[slot] as Array<CborDataItem>
        var idx = cursor.indices[slot]
        val size = cursor.sizes[slot]
        while (idx < size) {
            val child = arr[idx++]
            cursor.indices[slot] = idx
            if (emitOrPushTreeItemSync(cursor, child, inMapKey, retainSlices)) {
                return
            }
        }
        popCursorContainerSync(cursor, slot, flag)
    }

    private fun stepMapKvCursorSync(
        cursor: TreeCursor,
        slot: Int,
        flag: Int,
        inMapKey: Boolean,
        retainSlices: Boolean,
    ) {
        val kvs = cursor.kvStack
        var idx = cursor.indices[slot]
        val size = cursor.sizes[slot]
        val baseSlot = cursor.metaSlots[slot]
        while (idx < size) {
            val off = baseSlot + (idx shl 1)
            val key = kvs[off]!!
            val value = kvs[off + 1]!!
            kvs[off + 1] = null
            idx++
            cursor.indices[slot] = idx
            val topBeforeKey = cursor.top
            if (emitOrPushTreeItemSync(cursor, key, true, retainSlices)) {
                val valFlag = CURSOR_KIND_PENDING_ITEM or (if (inMapKey) CURSOR_IN_MAP_KEY_BIT else 0)
                insertPendingAt(cursor, topBeforeKey, value, valFlag)
                return
            }
            if (emitOrPushTreeItemSync(cursor, value, inMapKey, retainSlices)) {
                return
            }
        }
        cursor.popMapKv(slot)
        if ((flag and CURSOR_WRITE_BREAK_BIT) != 0) {
            if (pos == bufferLimit) flushBufferSync()
            putByte(0xff)
        }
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
            cursor.indices[slot] = idx
            if (emitOrPushTreeItemSync(cursor, key, true, retainSlices)) {
                val valFlag = CURSOR_KIND_PENDING_ITEM or (if (inMapKey) CURSOR_IN_MAP_KEY_BIT else 0)
                insertPendingBelowTop(cursor, value, valFlag)
                return
            }
            if (emitOrPushTreeItemSync(cursor, value, inMapKey, retainSlices)) {
                return
            }
        }
        popCursorContainerSync(cursor, slot, flag)
    }

    private fun stepMapFlatCursorSync(
        cursor: TreeCursor,
        slot: Int,
        flag: Int,
        inMapKey: Boolean,
        retainSlices: Boolean,
    ) {
        @Suppress("UNCHECKED_CAST")
        val kvs = cursor.containers[slot] as Array<CborDataItem>
        var idx = cursor.indices[slot]
        val size = cursor.sizes[slot]
        while (idx < size) {
            val base = idx shl 1
            val key = kvs[base]
            val value = kvs[base + 1]
            idx++
            cursor.indices[slot] = idx
            if (emitOrPushTreeItemSync(cursor, key, true, retainSlices)) {
                val valFlag = CURSOR_KIND_PENDING_ITEM or (if (inMapKey) CURSOR_IN_MAP_KEY_BIT else 0)
                insertPendingBelowTop(cursor, value, valFlag)
                return
            }
            if (emitOrPushTreeItemSync(cursor, value, inMapKey, retainSlices)) {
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
        val scratch = cursor.keyScratch!!
        var idx = cursor.indices[slot]
        val count = cursor.sizes[slot]
        val baseByte = cursor.metaBytes[slot]
        val baseSlot = cursor.metaSlots[slot]
        val preserve = (flag and CURSOR_PRESERVE_ORDER_BIT) != 0
        while (idx < count) {
            val entrySlot = if (preserve) baseSlot + idx else scratch.order[baseSlot + idx]
            val kStart = scratch.starts[entrySlot]
            val kLen = scratch.ends[entrySlot] - kStart
            val valueItem = scratch.values[entrySlot]!!
            scratch.values[entrySlot] = null
            idx++
            cursor.indices[slot] = idx
            writeRawBytesSync(scratch.buf, kStart, kLen)
            if (emitOrPushTreeItemSync(cursor, valueItem, inMapKey, retainSlices)) {
                return
            }
        }
        scratch.popFrame(baseByte, baseSlot, count)
        popCursorContainerSync(cursor, slot, flag)
    }

    private fun emitOrPushTreeItemSync(
        cursor: TreeCursor,
        item: CborDataItem,
        inMapKey: Boolean,
        retainSlices: Boolean,
    ): Boolean {
        if (item.hasRawWire && (retainSlices || item.isRawSliceLocked)) {
            if (tryWriteFullRawSliceSync(item, inMapKey, retainSlices)) {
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
            if (item is CborByteString &&
                !(item.chunked && item.preserveChunkedFraming) &&
                (innerTag.ulongValue == 2uL || innerTag.ulongValue == 3uL)
            ) {
                emitNormalizedBignumItemSync(item, innerTag)
                return false
            }
        }
        writeTagChainSync(innerTag, retainSlices)
        if (retainSlices && item.hasRawWire && !shouldBypassRetainedSliceForZero(item, inMapKey)) {
            writeItemRawWireSync(item)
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
        item.ensureMaterializedForRead()
        val keyBit = if (inMapKey) CURSOR_IN_MAP_KEY_BIT else 0
        val rawArr = item.rawArrayOrNull()
        if (rawArr != null) {
            val count = rawArr.size
            if (item.chunked && allowIndefinite) {
                if (count == 0) {
                    ensureHeaderSpaceSync()
                    putByte(0x9f)
                    putByte(0xff)
                    return false
                }
                if (pos == bufferLimit) flushBufferSync()
                putByte(0x9f)
                cursor.pushSized(rawArr, 0, count, CURSOR_KIND_ARRAY_RAW or keyBit or CURSOR_WRITE_BREAK_BIT)
                return true
            }
            ensureHeaderSpaceSync()
            putContainerHeaderBits(4, count.toLong(), item.headerWidthIndicator)
            if (count == 0) return false
            cursor.pushSized(rawArr, 0, count, CURSOR_KIND_ARRAY_RAW or keyBit)
            return true
        }
        val elements = item.readOnlyItems()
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
        ensureHeaderSpaceSync()
        putContainerHeaderBits(4, elements.size.toLong(), item.headerWidthIndicator)
        if (elements.isEmpty()) return false
        cursor.push(elements, 0, CURSOR_KIND_ARRAY or keyBit)
        return true
    }

    private fun pushCanonicalMapContainerSync(
        cursor: TreeCursor,
        item: CborMap,
        inMapKey: Boolean,
        keyBit: Int,
    ): Boolean {
        val rawPairs = item.materializeStreamingPairsForEncoding()
        val flatKvs = if (rawPairs == null) item.flatKvsOrNull() else null
        val entriesMap = if (rawPairs == null && flatKvs == null) item.mapStorageOrNull() ?: item.readOnlyItems() else null
        val count = rawPairs?.size ?: if (flatKvs != null) flatKvs.size ushr 1 else entriesMap!!.size
        if (count == 0) {
            if (pos == bufferLimit) flushBufferSync()
            putByte(0xa0)
            return false
        }
        if (count == 1) {
            if (pos == bufferLimit) flushBufferSync()
            putByte(0xa1)
            val singleKey: CborDataItem
            val singleVal: CborDataItem
            if (rawPairs != null) {
                val p = rawPairs[0]
                singleKey = p.first
                singleVal = p.second
            } else if (flatKvs != null) {
                singleKey = flatKvs[0]
                singleVal = flatKvs[1]
            } else {
                val entry = entriesMap!!.entries.iterator().next()
                singleKey = entry.key
                singleVal = entry.value
            }
            if (singleVal is CborArray || singleVal is CborMap) {
                cursor.push(EMPTY_ENTRY_ITERATOR, 0, CURSOR_KIND_MAP_ITER or keyBit)
                val mapSlot = cursor.top - 1
                if (emitOrPushTreeItemSync(cursor, singleKey, true, false)) {
                    cursor.aux[mapSlot] = singleKey
                    insertPendingBelowTop(cursor, singleVal, CURSOR_KIND_PENDING_ITEM or keyBit)
                    return true
                }
                cursor.aux[mapSlot] = singleKey
                emitOrPushTreeItemSync(cursor, singleVal, inMapKey, false)
                return true
            }
            if (emitOrPushTreeItemSync(cursor, singleKey, true, false)) {
                insertPendingBelowTop(cursor, singleVal, CURSOR_KIND_PENDING_ITEM or keyBit)
                return true
            }
            return emitOrPushTreeItemSync(cursor, singleVal, inMapKey, false)
        }
        if (entriesMap != null && CanonicalKeyCompare.canStreamCanonicalMapDirectly(item, entriesMap, config)) {
            ensureHeaderSpaceSync()
            putHeaderBits(5, count.toLong())
            cursor.push(entriesMap.entries.iterator(), 0, CURSOR_KIND_MAP_ITER or keyBit)
            return true
        }
        val scratch = cursor.getOrCreateKeyScratch()
        val baseByte = scratch.byteWatermark
        val baseSlot = scratch.prepareMapFrame(config, item, rawPairs, flatKvs, entriesMap, count)
        if (baseSlot < 0) scratch.throwPendingDuplicate(buildTreeCursorPath(cursor))
        ensureHeaderSpaceSync()
        putHeaderBits(5, count.toLong())
        val preserveBit = if (item.preserveEntryOrder) CURSOR_PRESERVE_ORDER_BIT else 0
        cursor.pushCanonicalMap(item, count, baseByte, baseSlot, CURSOR_KIND_CANONICAL_MAP or keyBit or preserveBit)
        return true
    }

    private fun pushMapContainerSync(
        cursor: TreeCursor,
        item: CborMap,
        inMapKey: Boolean,
    ): Boolean {
        val keyBit = if (inMapKey) CURSOR_IN_MAP_KEY_BIT else 0
        if (config.canonicalMode != CanonicalMode.NONE) {
            return pushCanonicalMapContainerSync(cursor, item, inMapKey, keyBit)
        }
        val allowDuplicates = item.allowsDuplicateKeysUnder(config)
        if (!config.definiteLengthsOnly) {
            val streamingFlow = item.streamingFlowOrNull()
            if (streamingFlow != null) {
                emitStreamingMapSync(streamingFlow, inMapKey, allowDuplicates)
                return false
            }
        }
        val rawPairs = item.internalEntryPairs()
        if (rawPairs != null) {
            if (!allowDuplicates) {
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
            ensureHeaderSpaceSync()
            putContainerHeaderBits(5, rawPairs.size.toLong(), item.headerWidthIndicator)
            if (rawPairs.isEmpty()) return false
            cursor.push(rawPairs, 0, CURSOR_KIND_MAP_PAIRS or keyBit)
            return true
        }
        item.ensureMaterializedForRead()
        val flatKvs = item.flatKvsOrNull()
        if (flatKvs != null) {
            if (!allowDuplicates) {
                validatePlainCborMapUniqueKeysFlat(item, flatKvs, config.normalizeBignums, config.canonicalizeNaN)
            }
            val count = flatKvs.size ushr 1
            if (item.chunked && !config.definiteLengthsOnly) {
                if (count == 0) {
                    ensureHeaderSpaceSync()
                    putByte(0xbf)
                    putByte(0xff)
                    return false
                }
                if (pos == bufferLimit) flushBufferSync()
                putByte(0xbf)
                cursor.pushSized(flatKvs, 0, count, CURSOR_KIND_MAP_FLAT or keyBit or CURSOR_WRITE_BREAK_BIT)
                return true
            }
            ensureHeaderSpaceSync()
            putContainerHeaderBits(5, count.toLong(), item.headerWidthIndicator)
            if (count == 0) return false
            cursor.pushSized(flatKvs, 0, count, CURSOR_KIND_MAP_FLAT or keyBit)
            return true
        }
        val entries = item.mapStorageOrNull() ?: item.readOnlyItems()
        val entryCount = entries.size
        if (entryCount <= MAX_BI_CONSUMER_MAP_ENTRIES) {
            if (entryCount == 0) {
                if (!allowDuplicates) {
                    item.markPlainKeysVerified(3)
                }
                if (item.chunked && !config.definiteLengthsOnly) {
                    ensureHeaderSpaceSync()
                    putByte(0xbf)
                    putByte(0xff)
                } else {
                    ensureHeaderSpaceSync()
                    putContainerHeaderBits(5, 0L, item.headerWidthIndicator)
                }
                return false
            }
            val base = cursor.stageMapKv(entries, entryCount)
            val stagedPairs = (cursor.kvTop - base) ushr 1
            try {
                if (!allowDuplicates) {
                    validatePlainCborMapUniqueKeysKvSlice(
                        item,
                        entries,
                        cursor.kvStack,
                        base,
                        stagedPairs,
                        config.normalizeBignums,
                        config.canonicalizeNaN,
                    )
                }
                if (item.chunked && !config.definiteLengthsOnly) {
                    if (stagedPairs == 0) {
                        cursor.discardStagedMapKv(base)
                        ensureHeaderSpaceSync()
                        putByte(0xbf)
                        putByte(0xff)
                        return false
                    }
                    if (pos == bufferLimit) flushBufferSync()
                    putByte(0xbf)
                    return cursor.commitStagedMapKv(item, base, CURSOR_KIND_MAP_KV or keyBit or CURSOR_WRITE_BREAK_BIT)
                }
                ensureHeaderSpaceSync()
                putContainerHeaderBits(5, stagedPairs.toLong(), item.headerWidthIndicator)
                return cursor.commitStagedMapKv(item, base, CURSOR_KIND_MAP_KV or keyBit)
            } catch (t: Throwable) {
                cursor.discardStagedMapKv(base)
                throw t
            }
        }
        if (!allowDuplicates) {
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
        ensureHeaderSpaceSync()
        putContainerHeaderBits(5, entries.size.toLong(), item.headerWidthIndicator)
        if (entries.isEmpty()) return false
        cursor.push(entries.entries.iterator(), 0, CURSOR_KIND_MAP_ITER or keyBit)
        return true
    }

    private fun emitByteStringBodySync(
        item: CborByteString,
        retainSlices: Boolean,
    ) {
        if (!item.chunked) {
            val rawArr = item.rawPayloadByteArrayOrNull()
            if (rawArr != null) {
                val len = item.rawPayloadByteArrayLength()
                ensureHeaderSpaceSync()
                putHeaderBits(2, len.toLong())
                writeRawBytesSync(rawArr, item.rawPayloadByteArrayOffset(), len)
                return
            }
            val cached = item.cachedBufferOrNull()
            if (cached != null) {
                val len = cached.limit
                ensureHeaderSpaceSync()
                putHeaderBits(2, len)
                writeSegmentSync(cached.rawMemorySegment(), 0L, len)
                return
            }
            when (val wire = item.rawWireOrNull()) {
                is MemorySegment -> {
                    val baseOff = item.rawWireOffset().toLong()
                    val wireLen = item.rawWireLength().let { if (it >= 0) it.toLong() else wire.byteSize() }
                    val hdr = definitePayloadOffsetInWireSegment(wire, baseOff, wireLen, "Invalid byte string header")
                    val len = wireLen - hdr
                    ensureHeaderSpaceSync()
                    putHeaderBits(2, len)
                    writeSegmentSync(wire, baseOff + hdr, len)
                    return
                }
                is MultiSlabSlice -> {
                    val hdr = definitePayloadOffsetInMultiSlab(wire, "Invalid byte string header")
                    val len = wire.byteLength - hdr
                    ensureHeaderSpaceSync()
                    putHeaderBits(2, len)
                    writeMultiSlabRangeSync(wire, hdr, len)
                    return
                }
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

    private fun emitDefiniteByteChunkPayloadSync(chunk: CborByteString) {
        val rawArr = chunk.rawPayloadByteArrayOrNull()
        if (rawArr != null) {
            writeRawBytesSync(rawArr, chunk.rawPayloadByteArrayOffset(), chunk.rawPayloadByteArrayLength())
            return
        }
        val cached = chunk.cachedBufferOrNull()
        if (cached != null) {
            writeSegmentSync(cached.rawMemorySegment(), 0L, cached.limit)
            return
        }
        when (val wire = chunk.rawWireOrNull()) {
            is MemorySegment -> {
                val baseOff = chunk.rawWireOffset().toLong()
                val wireLen = chunk.rawWireLength().let { if (it >= 0) it.toLong() else wire.byteSize() }
                val hdr = definitePayloadOffsetInWireSegment(wire, baseOff, wireLen, "Invalid byte string header")
                writeSegmentSync(wire, baseOff + hdr, wireLen - hdr)
                return
            }
            is MultiSlabSlice -> {
                val hdr = definitePayloadOffsetInMultiSlab(wire, "Invalid byte string header")
                writeMultiSlabRangeSync(wire, hdr, wire.byteLength - hdr)
                return
            }
        }
        val buf = chunk.longByteBuffer
        writeSegmentSync(buf.rawMemorySegment(), 0L, buf.limit)
    }

    private fun emitChunkedByteStringSync(
        item: CborByteString,
        retainSlices: Boolean,
    ) {
        if (!config.definiteLengthsOnly || item.preserveChunkedFraming) {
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
            val total = computeChunkedByteStringLength(chunks)
            ensureHeaderSpaceSync()
            putHeaderBits(2, total)
            for (i in 0 until chunks.size) {
                emitDefiniteByteChunkPayloadSync(chunks[i])
            }
        }
    }

    private fun emitByteStringChunkSync(
        chunk: CborByteString,
        retainSlices: Boolean,
    ) {
        if (chunk.chunked || chunk.tag != null) {
            throw CborException("Byte string chunks must be untagged and definite")
        }
        if (retainSlices && chunk.hasRawWire) {
            writeItemRawWireSync(chunk)
        } else {
            emitByteStringBodySync(chunk, retainSlices = false)
        }
    }

    private fun emitTextStringBodySync(
        item: CborTextString,
        retainSlices: Boolean,
    ) {
        if (!item.chunked) {
            val rawArr = item.rawPayloadByteArrayOrNull()
            if (rawArr != null) {
                val len = item.rawPayloadByteArrayLength()
                ensureHeaderSpaceSync()
                putHeaderBits(3, len.toLong())
                writeRawBytesSync(rawArr, item.rawPayloadByteArrayOffset(), len)
                return
            }
            val cached = item.cachedBufferOrNull()
            if (cached != null) {
                val len = cached.limit
                ensureHeaderSpaceSync()
                putHeaderBits(3, len)
                writeSegmentSync(cached.rawMemorySegment(), 0L, len)
                return
            }
            when (val wire = item.rawWireOrNull()) {
                is MemorySegment -> {
                    val baseOff = item.rawWireOffset().toLong()
                    val wireLen = item.rawWireLength().let { if (it >= 0) it.toLong() else wire.byteSize() }
                    val hdr = definitePayloadOffsetInWireSegment(wire, baseOff, wireLen, "Invalid text string header")
                    val len = wireLen - hdr
                    ensureHeaderSpaceSync()
                    putHeaderBits(3, len)
                    writeSegmentSync(wire, baseOff + hdr, len)
                    return
                }
                is MultiSlabSlice -> {
                    val hdr = definitePayloadOffsetInMultiSlab(wire, "Invalid text string header")
                    val len = wire.byteLength - hdr
                    ensureHeaderSpaceSync()
                    putHeaderBits(3, len)
                    writeMultiSlabRangeSync(wire, hdr, len)
                    return
                }
            }
            val cachedStr = item.cachedValueOrNull()
            if (cachedStr != null) {
                val cachedUtf8 = item.cachedUtf8LengthOrNegative()
                val utf8Len = if (cachedUtf8 >= 0L) cachedUtf8 else utf8ByteLength(cachedStr).also { item.cacheUtf8Length(it) }
                ensureHeaderSpaceSync()
                putHeaderBits(3, utf8Len)
                if (utf8Len <= (bufferLimit - pos).toLong()) {
                    putUtf8BodyInBuffer(cachedStr, utf8Len)
                } else {
                    writeUtf8ChunkedSync(cachedStr)
                }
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

    private fun emitDefiniteTextChunkPayloadSync(chunk: CborTextString) {
        val rawArr = chunk.rawPayloadByteArrayOrNull()
        if (rawArr != null) {
            writeRawBytesSync(rawArr, chunk.rawPayloadByteArrayOffset(), chunk.rawPayloadByteArrayLength())
            return
        }
        val cached = chunk.cachedBufferOrNull()
        if (cached != null) {
            writeSegmentSync(cached.rawMemorySegment(), 0L, cached.limit)
            return
        }
        when (val wire = chunk.rawWireOrNull()) {
            is MemorySegment -> {
                val baseOff = chunk.rawWireOffset().toLong()
                val wireLen = chunk.rawWireLength().let { if (it >= 0) it.toLong() else wire.byteSize() }
                val hdr = definitePayloadOffsetInWireSegment(wire, baseOff, wireLen, "Invalid text string header")
                writeSegmentSync(wire, baseOff + hdr, wireLen - hdr)
                return
            }
            is MultiSlabSlice -> {
                val hdr = definitePayloadOffsetInMultiSlab(wire, "Invalid text string header")
                writeMultiSlabRangeSync(wire, hdr, wire.byteLength - hdr)
                return
            }
        }
        val str = chunk.cachedValueOrNull()
        if (str != null) {
            writeUtf8BodyOnlySync(str)
            return
        }
        val buf = chunk.longByteBuffer
        writeSegmentSync(buf.rawMemorySegment(), 0L, buf.limit)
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
            val chunks = item.previewChunks()
            val total = computeChunkedTextStringLengthOrNegative(chunks)
            if (total < 0L) {
                writeUtf8WithHeaderSync(item.value)
            } else {
                ensureHeaderSpaceSync()
                putHeaderBits(3, total)
                for (i in 0 until chunks.size) {
                    emitDefiniteTextChunkPayloadSync(chunks[i])
                }
            }
        }
    }

    private fun emitTextStringChunkSync(
        chunk: CborTextString,
        retainSlices: Boolean,
    ) {
        if (chunk.chunked || chunk.tag != null) {
            throw CborException("Text string chunks must be untagged and definite")
        }
        if (retainSlices && chunk.hasRawWire) {
            writeItemRawWireSync(chunk)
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
        allowDuplicates: Boolean,
    ) {
        if (pos == bufferLimit) flushBufferSync()
        putByte(0xbf)
        val seenFlowKeys = if (allowDuplicates) null else HashSet<CborDataItem>()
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
            if (!key.isRawSliceLocked &&
                config.normalizeBignums &&
                key is CborByteString &&
                !(key.chunked && key.preserveChunkedFraming) &&
                key.tag != null &&
                (key.tag.ulongValue == 2uL || key.tag.ulongValue == 3uL)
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

    // --- Compact suspend tree traversal (shares TreeCursor, < 1,500 bytes per method) ---

    private fun tryWriteTreeRootNoFlush(
        root: CborDataItem,
        allowPartialHandoff: Boolean = false,
    ): Boolean {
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
        val savedPos = pos
        val savedWritten = bytesWritten
        val cursor = acquireTreeCursor()
        try {
            var status = emitOrPushTreeItemDrain(cursor, root, false, retainSlices)
            if (status == DRAIN_DONE) {
                status = drainTreeCursorUntilSuspend(cursor, retainSlices)
            }
            if (status == DRAIN_DONE) {
                activeNegZeroBypass = prevNegZero
                releaseTreeCursor(cursor)
                return true
            }
            if (allowPartialHandoff) {
                if (status == DRAIN_NEED_FLUSH &&
                    cursor.payloadKind == PAYLOAD_NONE &&
                    cursor.top == 0 &&
                    cursor.activeFlowItem == null
                ) {
                    cursor.push(root, 0, CURSOR_KIND_PENDING_ITEM)
                }
                cursor.savedRetainSlices = retainSlices
                cursor.savedPrevNegZero = prevNegZero
                cursor.hasSavedPrevNegZero = true
                pendingChannelCursor = cursor
                pendingChannelStatus = status
                return false
            }
            pos = savedPos
            bytesWritten = savedWritten
            activeNegZeroBypass = prevNegZero
            releaseTreeCursor(cursor)
            return false
        } catch (t: Throwable) {
            pos = savedPos
            bytesWritten = savedWritten
            activeNegZeroBypass = prevNegZero
            releaseTreeCursor(cursor)
            throw t
        }
    }

    private fun tryDrainPendingOrRootItemNoSuspend(root: CborDataItem): Boolean {
        val existing = pendingChannelCursor
        val cursor: TreeCursor
        val retainSlices: Boolean
        val prevNegZero: java.util.IdentityHashMap<CborDataItem, Boolean>?
        var status: Int
        if (existing != null) {
            cursor = existing
            pendingChannelCursor = null
            status = pendingChannelStatus
            pendingChannelStatus = DRAIN_DONE
            retainSlices = cursor.savedRetainSlices
            prevNegZero = cursor.savedPrevNegZero
        } else {
            retainSlices = config.retainParsedSlices && config.canonicalMode == CanonicalMode.NONE
            prevNegZero = activeNegZeroBypass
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
            cursor = acquireTreeCursor()
            try {
                status = emitOrPushTreeItemDrain(cursor, root, false, retainSlices)
                if (status == DRAIN_DONE) {
                    status = drainTreeCursorUntilSuspend(cursor, retainSlices)
                }
                if (status == DRAIN_NEED_FLUSH &&
                    cursor.payloadKind == PAYLOAD_NONE &&
                    cursor.top == 0 &&
                    cursor.activeFlowItem == null
                ) {
                    cursor.push(root, 0, CURSOR_KIND_PENDING_ITEM)
                }
            } catch (t: Throwable) {
                activeNegZeroBypass = prevNegZero
                releaseTreeCursor(cursor)
                throw t
            }
        }
        try {
            while (status == DRAIN_NEED_FLUSH) {
                if (!tryFlushBufferNoSuspend()) {
                    cursor.savedRetainSlices = retainSlices
                    cursor.savedPrevNegZero = prevNegZero
                    cursor.hasSavedPrevNegZero = true
                    pendingChannelCursor = cursor
                    pendingChannelStatus = DRAIN_NEED_FLUSH
                    return false
                }
                status = drainTreeCursorUntilSuspend(cursor, retainSlices)
            }
            if (status == DRAIN_DONE) {
                activeNegZeroBypass = prevNegZero
                releaseTreeCursor(cursor)
                return true
            }
            cursor.savedRetainSlices = retainSlices
            cursor.savedPrevNegZero = prevNegZero
            cursor.hasSavedPrevNegZero = true
            pendingChannelCursor = cursor
            pendingChannelStatus = status
            return false
        } catch (t: Throwable) {
            activeNegZeroBypass = prevNegZero
            releaseTreeCursor(cursor)
            throw t
        }
    }

    private fun tryWritePreparedChildItemNoSuspend(item: CborDataItem): Boolean {
        val initialInMapKey = isInsideMapKey()
        val retainSlices = config.retainParsedSlices && config.canonicalMode == CanonicalMode.NONE
        val prevNegZero = activeNegZeroBypass
        if (retainSlices &&
            (config.canonicalizeNegativeZero || config.canonicalizeNaN) &&
            !item.isRawSliceLocked &&
            prevNegZero == null
        ) {
            activeNegZeroBypass =
                CborDirectEncoder.collectFloatNormalizationBypassMap(
                    item,
                    config.canonicalizeNegativeZero,
                    config.canonicalizeNaN,
                )
        }
        val cursor = acquireTreeCursor()
        try {
            var status = emitOrPushTreeItemDrain(cursor, item, initialInMapKey, retainSlices)
            if (status == DRAIN_DONE) {
                status = drainTreeCursorUntilSuspend(cursor, retainSlices)
            }
            if (status == DRAIN_NEED_FLUSH &&
                cursor.payloadKind == PAYLOAD_NONE &&
                cursor.top == 0 &&
                cursor.activeFlowItem == null
            ) {
                cursor.push(
                    item,
                    0,
                    CURSOR_KIND_PENDING_ITEM or (if (initialInMapKey) CURSOR_IN_MAP_KEY_BIT else 0),
                )
            }
            while (status == DRAIN_NEED_FLUSH) {
                if (!tryFlushBufferNoSuspend()) {
                    cursor.savedRetainSlices = retainSlices
                    cursor.savedPrevNegZero = prevNegZero
                    cursor.hasSavedPrevNegZero = true
                    pendingChannelCursor = cursor
                    pendingChannelStatus = DRAIN_NEED_FLUSH
                    return false
                }
                status = drainTreeCursorUntilSuspend(cursor, retainSlices)
            }
            if (status == DRAIN_DONE) {
                activeNegZeroBypass = prevNegZero
                releaseTreeCursor(cursor)
                return true
            }
            cursor.savedRetainSlices = retainSlices
            cursor.savedPrevNegZero = prevNegZero
            cursor.hasSavedPrevNegZero = true
            pendingChannelCursor = cursor
            pendingChannelStatus = status
            return false
        } catch (t: Throwable) {
            activeNegZeroBypass = prevNegZero
            releaseTreeCursor(cursor)
            throw t
        }
    }

    private suspend fun writeRootDataItemSlowSuspend(root: CborDataItem) {
        val pending = pendingChannelCursor
        if (pending != null) {
            pendingChannelCursor = null
            val status = pendingChannelStatus
            pendingChannelStatus = DRAIN_DONE
            return finishTreeCursorSlowSuspend(
                cursor = pending,
                initialStatus = status,
                retainSlices = pending.savedRetainSlices,
                prevNegZero = pending.savedPrevNegZero,
                completeValueOnDone = false,
            )
        }
        return writeDataItemTreeSuspend(root, false)
    }

    private suspend fun writePreparedChildDataItemSlowSuspend(item: CborDataItem) {
        val pending = pendingChannelCursor
        if (pending != null) {
            pendingChannelCursor = null
            val status = pendingChannelStatus
            pendingChannelStatus = DRAIN_DONE
            return finishTreeCursorSlowSuspend(
                cursor = pending,
                initialStatus = status,
                retainSlices = pending.savedRetainSlices,
                prevNegZero = pending.savedPrevNegZero,
                completeValueOnDone = true,
            )
        }
        writeDataItemTreeSuspend(item, isInsideMapKey())
        completeValueWriteSync()
    }

    private suspend fun writeDataItemTreeSuspend(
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
        val cursor = acquireTreeCursor()
        var status: Int
        try {
            status = emitOrPushTreeItemDrain(cursor, root, initialInMapKey, retainSlices)
            if (status == DRAIN_DONE) {
                status = drainTreeCursorUntilSuspend(cursor, retainSlices)
            }
            if (status == DRAIN_DONE) {
                activeNegZeroBypass = prevNegZero
                releaseTreeCursor(cursor)
                return
            }
            if (status == DRAIN_NEED_FLUSH &&
                cursor.payloadKind == PAYLOAD_NONE &&
                cursor.top == 0 &&
                cursor.activeFlowItem == null
            ) {
                cursor.push(
                    root,
                    0,
                    CURSOR_KIND_PENDING_ITEM or (if (initialInMapKey) CURSOR_IN_MAP_KEY_BIT else 0),
                )
            }
        } catch (t: Throwable) {
            activeNegZeroBypass = prevNegZero
            releaseTreeCursor(cursor)
            throw t
        }
        return finishTreeCursorSlowSuspend(
            cursor = cursor,
            initialStatus = status,
            retainSlices = retainSlices,
            prevNegZero = prevNegZero,
            completeValueOnDone = false,
        )
    }

    private suspend fun finishTreeCursorSlowSuspend(
        cursor: TreeCursor,
        initialStatus: Int,
        retainSlices: Boolean,
        prevNegZero: java.util.IdentityHashMap<CborDataItem, Boolean>?,
        completeValueOnDone: Boolean,
    ) {
        try {
            var status = initialStatus
            while (status != DRAIN_DONE) {
                if (status == DRAIN_NEED_FLUSH) {
                    flushBufferSuspend()
                } else {
                    emitActiveFlowTreeItemSuspend(cursor, retainSlices)
                }
                status = drainTreeCursorUntilSuspend(cursor, retainSlices)
            }
            if (completeValueOnDone) {
                completeValueWriteSync()
            }
        } finally {
            activeNegZeroBypass = prevNegZero
            releaseTreeCursor(cursor)
        }
    }

    private fun drainTreeCursorUntilSuspend(
        cursor: TreeCursor,
        retainSlices: Boolean,
    ): Int {
        if (cursor.payloadKind != PAYLOAD_NONE) {
            if (!drainResumablePayload(cursor)) {
                return DRAIN_NEED_FLUSH
            }
        }
        while (cursor.top > 0) {
            val slot = cursor.top - 1
            val flag = cursor.flags[slot].toInt() and 0xff
            val kind = flag and CURSOR_KIND_MASK
            val inMapKey = (flag and CURSOR_IN_MAP_KEY_BIT) != 0
            val st =
                when (kind) {
                    CURSOR_KIND_ARRAY_RAW -> drainArrayRawStep(cursor, slot, flag, inMapKey, retainSlices)
                    CURSOR_KIND_ARRAY -> drainArrayListStep(cursor, slot, flag, inMapKey, retainSlices)
                    CURSOR_KIND_MAP_KV -> drainMapKvStep(cursor, slot, flag, inMapKey, retainSlices)
                    CURSOR_KIND_MAP_FLAT -> drainMapFlatStep(cursor, slot, flag, inMapKey, retainSlices)
                    CURSOR_KIND_MAP_PAIRS -> drainMapPairsStep(cursor, slot, flag, inMapKey, retainSlices)
                    CURSOR_KIND_MAP_ITER -> drainMapIterStep(cursor, slot, flag, inMapKey, retainSlices)
                    CURSOR_KIND_CANONICAL_MAP -> drainCanonicalMapStep(cursor, slot, flag, inMapKey, retainSlices)
                    CURSOR_KIND_BYTE_CHUNKS -> drainByteChunksStep(cursor, slot, flag, retainSlices)
                    CURSOR_KIND_TEXT_CHUNKS -> drainTextChunksStep(cursor, slot, flag, retainSlices)
                    CURSOR_KIND_TAGGED_BODY -> drainTaggedBodyStep(cursor, slot, inMapKey, retainSlices)
                    else -> drainPendingItemStep(cursor, slot, flag, inMapKey, retainSlices)
                }
            if (st != DRAIN_DONE) return st
        }
        return DRAIN_DONE
    }

    private fun drainPendingItemStep(
        cursor: TreeCursor,
        slot: Int,
        flag: Int,
        inMapKey: Boolean,
        retainSlices: Boolean,
    ): Int {
        val item = cursor.containers[slot] as CborDataItem
        cursor.pop(slot)
        val itemSt = emitOrPushTreeItemDrain(cursor, item, inMapKey, retainSlices)
        if (itemSt == DRAIN_NEED_FLUSH && cursor.payloadKind == PAYLOAD_NONE && cursor.top == slot) {
            cursor.push(item, 0, flag)
        }
        return itemSt
    }

    private fun drainResumablePayload(cursor: TreeCursor): Boolean {
        return when (cursor.payloadKind) {
            PAYLOAD_NONE -> true
            PAYLOAD_BYTE_ARRAY -> {
                val arr = cursor.payloadRef as ByteArray
                val cur = cursor.payloadOffset.toInt()
                val end = cursor.payloadEnd.toInt()
                val rem = end - cur
                if (rem <= 0) {
                    cursor.clearPayload()
                    return true
                }
                val avail = bufferLimit - pos
                if (avail <= 0) return false
                val copyLen = minOf(rem, avail)
                System.arraycopy(arr, cur, buffer, pos, copyLen)
                pos += copyLen
                bytesWritten += copyLen.toLong()
                val next = cur + copyLen
                if (next >= end) {
                    cursor.clearPayload()
                    true
                } else {
                    cursor.payloadOffset = next.toLong()
                    false
                }
            }
            PAYLOAD_SEGMENT -> {
                val seg = cursor.payloadRef as MemorySegment
                val cur = cursor.payloadOffset
                val end = cursor.payloadEnd
                val rem = end - cur
                if (rem <= 0L) {
                    cursor.clearPayload()
                    return true
                }
                val avail = bufferLimit - pos
                if (avail <= 0) return false
                val copyLen = minOf(rem, avail.toLong()).toInt()
                MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, cur, buffer, pos, copyLen)
                pos += copyLen
                bytesWritten += copyLen.toLong()
                val next = cur + copyLen.toLong()
                if (next >= end) {
                    cursor.clearPayload()
                    true
                } else {
                    cursor.payloadOffset = next
                    false
                }
            }
            PAYLOAD_MULTI_SLAB -> {
                val slab = cursor.payloadRef as MultiSlabSlice
                val segs = slab.segments
                var rem = cursor.payloadEnd
                var sIdx = cursor.payloadSlabIndex
                var sOff = cursor.payloadOffset
                while (rem > 0L && sIdx < segs.size) {
                    val seg = segs[sIdx]
                    val segRem = seg.byteSize() - sOff
                    if (segRem <= 0L) {
                        sIdx++
                        sOff = 0L
                        continue
                    }
                    val avail = bufferLimit - pos
                    if (avail <= 0) {
                        cursor.payloadSlabIndex = sIdx
                        cursor.payloadOffset = sOff
                        cursor.payloadEnd = rem
                        return false
                    }
                    val copyLen = minOf(minOf(rem, segRem), avail.toLong()).toInt()
                    MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, sOff, buffer, pos, copyLen)
                    pos += copyLen
                    bytesWritten += copyLen.toLong()
                    rem -= copyLen.toLong()
                    sOff += copyLen.toLong()
                    if (sOff >= seg.byteSize()) {
                        sIdx++
                        sOff = 0L
                    }
                }
                cursor.clearPayload()
                true
            }
            PAYLOAD_UTF8 -> {
                val text = cursor.payloadRef as String
                var i = cursor.payloadOffset.toInt()
                val end = cursor.payloadEnd.toInt()
                if (cursor.payloadSlabIndex != 0) {
                    val rem = end - i
                    if (rem <= 0) {
                        cursor.clearPayload()
                        return true
                    }
                    val avail = bufferLimit - pos
                    if (avail <= 0) return false
                    val copyLen = minOf(rem, avail)
                    val buf = buffer
                    val p = pos
                    for (k in 0 until copyLen) {
                        buf[p + k] = text[i + k].code.toByte()
                    }
                    pos = p + copyLen
                    bytesWritten += copyLen.toLong()
                    val next = i + copyLen
                    if (next >= end) {
                        cursor.clearPayload()
                        return true
                    }
                    cursor.payloadOffset = next.toLong()
                    return false
                }
                while (i < end) {
                    val avail = bufferLimit - pos
                    if (avail < 4) {
                        val c = text[i]
                        val code = c.code
                        val need =
                            when {
                                code < 0x80 -> 1
                                code < 0x800 -> 2
                                c.isHighSurrogate() -> 4
                                else -> 3
                            }
                        if (avail < need) {
                            cursor.payloadOffset = i.toLong()
                            return false
                        }
                    }
                    i = putUtf8CodePoint(text, i, end)
                }
                cursor.clearPayload()
                true
            }
            else -> {
                cursor.clearPayload()
                true
            }
        }
    }

    private fun drainArrayRawStep(
        cursor: TreeCursor,
        slot: Int,
        flag: Int,
        inMapKey: Boolean,
        retainSlices: Boolean,
    ): Int {
        @Suppress("UNCHECKED_CAST")
        val arr = cursor.containers[slot] as Array<CborDataItem>
        var idx = cursor.indices[slot]
        val size = cursor.sizes[slot]
        while (idx < size) {
            val child = arr[idx]
            val topBefore = cursor.top
            cursor.indices[slot] = idx + 1
            val st = emitOrPushTreeItemDrain(cursor, child, inMapKey, retainSlices)
            if (st != DRAIN_DONE) {
                if (st == DRAIN_NEED_FLUSH && cursor.payloadKind == PAYLOAD_NONE && cursor.top == topBefore) {
                    cursor.indices[slot] = idx
                }
                return st
            }
            idx++
            if (cursor.top > topBefore) {
                return DRAIN_DONE
            }
        }
        if ((flag and CURSOR_WRITE_BREAK_BIT) != 0) {
            if (pos == bufferLimit) {
                cursor.indices[slot] = size
                return DRAIN_NEED_FLUSH
            }
            putByte(0xff)
        }
        cursor.pop(slot)
        return DRAIN_DONE
    }

    private fun drainArrayListStep(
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
            val child = list[idx]
            val topBefore = cursor.top
            cursor.indices[slot] = idx + 1
            val st = emitOrPushTreeItemDrain(cursor, child, inMapKey, retainSlices)
            if (st != DRAIN_DONE) {
                if (st == DRAIN_NEED_FLUSH && cursor.payloadKind == PAYLOAD_NONE && cursor.top == topBefore) {
                    cursor.indices[slot] = idx
                }
                return st
            }
            idx++
            if (cursor.top > topBefore) {
                return DRAIN_DONE
            }
        }
        if ((flag and CURSOR_WRITE_BREAK_BIT) != 0) {
            if (pos == bufferLimit) {
                cursor.indices[slot] = size
                return DRAIN_NEED_FLUSH
            }
            putByte(0xff)
        }
        cursor.pop(slot)
        return DRAIN_DONE
    }

    private fun drainMapKvStep(
        cursor: TreeCursor,
        slot: Int,
        flag: Int,
        inMapKey: Boolean,
        retainSlices: Boolean,
    ): Int {
        val kvs = cursor.kvStack
        var idx = cursor.indices[slot]
        val count = cursor.sizes[slot]
        val baseSlot = cursor.metaSlots[slot]
        val valFlag = CURSOR_KIND_PENDING_ITEM or (if (inMapKey) CURSOR_IN_MAP_KEY_BIT else 0)
        while (idx < count) {
            val off = baseSlot + (idx shl 1)
            val key = kvs[off]!!
            val value = kvs[off + 1]!!
            val topBeforeKey = cursor.top
            cursor.indices[slot] = idx + 1
            val kSt = emitOrPushTreeItemDrain(cursor, key, true, retainSlices)
            if (kSt != DRAIN_DONE) {
                if (kSt == DRAIN_NEED_FLUSH && cursor.payloadKind == PAYLOAD_NONE && cursor.top == topBeforeKey) {
                    cursor.indices[slot] = idx
                    return DRAIN_NEED_FLUSH
                }
                kvs[off + 1] = null
                insertPendingAt(cursor, topBeforeKey, value, valFlag)
                return kSt
            }
            kvs[off + 1] = null
            idx++
            if (cursor.top > topBeforeKey) {
                insertPendingAt(cursor, topBeforeKey, value, valFlag)
                return DRAIN_DONE
            }
            val topBeforeVal = cursor.top
            val vSt = emitOrPushTreeItemDrain(cursor, value, inMapKey, retainSlices)
            if (vSt != DRAIN_DONE) {
                if (vSt == DRAIN_NEED_FLUSH && cursor.payloadKind == PAYLOAD_NONE && cursor.top == topBeforeVal) {
                    cursor.push(value, 0, valFlag)
                }
                return vSt
            }
            if (cursor.top > topBeforeVal) {
                return DRAIN_DONE
            }
        }
        if ((flag and CURSOR_WRITE_BREAK_BIT) != 0) {
            if (pos == bufferLimit) {
                cursor.indices[slot] = count
                return DRAIN_NEED_FLUSH
            }
            putByte(0xff)
        }
        cursor.popMapKv(slot)
        return DRAIN_DONE
    }

    private fun drainMapFlatStep(
        cursor: TreeCursor,
        slot: Int,
        flag: Int,
        inMapKey: Boolean,
        retainSlices: Boolean,
    ): Int {
        @Suppress("UNCHECKED_CAST")
        val kvs = cursor.containers[slot] as Array<CborDataItem>
        var idx = cursor.indices[slot]
        val count = cursor.sizes[slot]
        val valFlag = CURSOR_KIND_PENDING_ITEM or (if (inMapKey) CURSOR_IN_MAP_KEY_BIT else 0)
        while (idx < count) {
            val base = idx shl 1
            val key = kvs[base]
            val value = kvs[base + 1]
            val topBeforeKey = cursor.top
            cursor.indices[slot] = idx + 1
            val kSt = emitOrPushTreeItemDrain(cursor, key, true, retainSlices)
            if (kSt != DRAIN_DONE) {
                if (kSt == DRAIN_NEED_FLUSH && cursor.payloadKind == PAYLOAD_NONE && cursor.top == topBeforeKey) {
                    cursor.indices[slot] = idx
                    return DRAIN_NEED_FLUSH
                }
                insertPendingAt(cursor, topBeforeKey, value, valFlag)
                return kSt
            }
            idx++
            if (cursor.top > topBeforeKey) {
                insertPendingAt(cursor, topBeforeKey, value, valFlag)
                return DRAIN_DONE
            }
            val topBeforeVal = cursor.top
            val vSt = emitOrPushTreeItemDrain(cursor, value, inMapKey, retainSlices)
            if (vSt != DRAIN_DONE) {
                if (vSt == DRAIN_NEED_FLUSH && cursor.payloadKind == PAYLOAD_NONE && cursor.top == topBeforeVal) {
                    cursor.push(value, 0, valFlag)
                }
                return vSt
            }
            if (cursor.top > topBeforeVal) {
                return DRAIN_DONE
            }
        }
        if ((flag and CURSOR_WRITE_BREAK_BIT) != 0) {
            if (pos == bufferLimit) {
                cursor.indices[slot] = count
                return DRAIN_NEED_FLUSH
            }
            putByte(0xff)
        }
        cursor.pop(slot)
        return DRAIN_DONE
    }

    private fun drainMapPairsStep(
        cursor: TreeCursor,
        slot: Int,
        flag: Int,
        inMapKey: Boolean,
        retainSlices: Boolean,
    ): Int {
        @Suppress("UNCHECKED_CAST")
        val pairs = cursor.containers[slot] as List<Pair<CborDataItem, CborDataItem>>
        var idx = cursor.indices[slot]
        val count = pairs.size
        val valFlag = CURSOR_KIND_PENDING_ITEM or (if (inMapKey) CURSOR_IN_MAP_KEY_BIT else 0)
        while (idx < count) {
            val (key, value) = pairs[idx]
            val topBeforeKey = cursor.top
            cursor.indices[slot] = idx + 1
            val kSt = emitOrPushTreeItemDrain(cursor, key, true, retainSlices)
            if (kSt != DRAIN_DONE) {
                if (kSt == DRAIN_NEED_FLUSH && cursor.payloadKind == PAYLOAD_NONE && cursor.top == topBeforeKey) {
                    cursor.indices[slot] = idx
                    return DRAIN_NEED_FLUSH
                }
                insertPendingAt(cursor, topBeforeKey, value, valFlag)
                return kSt
            }
            idx++
            if (cursor.top > topBeforeKey) {
                insertPendingAt(cursor, topBeforeKey, value, valFlag)
                return DRAIN_DONE
            }
            val topBeforeVal = cursor.top
            val vSt = emitOrPushTreeItemDrain(cursor, value, inMapKey, retainSlices)
            if (vSt != DRAIN_DONE) {
                if (vSt == DRAIN_NEED_FLUSH && cursor.payloadKind == PAYLOAD_NONE && cursor.top == topBeforeVal) {
                    cursor.push(value, 0, valFlag)
                }
                return vSt
            }
            if (cursor.top > topBeforeVal) {
                return DRAIN_DONE
            }
        }
        if ((flag and CURSOR_WRITE_BREAK_BIT) != 0) {
            if (pos == bufferLimit) {
                cursor.indices[slot] = count
                return DRAIN_NEED_FLUSH
            }
            putByte(0xff)
        }
        cursor.pop(slot)
        return DRAIN_DONE
    }

    private fun drainMapIterStep(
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
            if (bufferLimit - pos < minOf(18, bufferLimit)) {
                return DRAIN_NEED_FLUSH
            }
            val entry = iter.next()
            val key = entry.key
            val value = entry.value
            cursor.aux[slot] = key
            val topBeforeKey = cursor.top
            val kSt = emitOrPushTreeItemDrain(cursor, key, true, retainSlices)
            if (kSt != DRAIN_DONE) {
                if (kSt == DRAIN_NEED_FLUSH && cursor.payloadKind == PAYLOAD_NONE && cursor.top == topBeforeKey) {
                    cursor.push(value, 0, valFlag)
                    cursor.push(key, 0, CURSOR_KIND_PENDING_ITEM or CURSOR_IN_MAP_KEY_BIT)
                    return DRAIN_NEED_FLUSH
                }
                insertPendingAt(cursor, topBeforeKey, value, valFlag)
                return kSt
            }
            if (cursor.top > topBeforeKey) {
                insertPendingAt(cursor, topBeforeKey, value, valFlag)
                return DRAIN_DONE
            }
            val topBeforeVal = cursor.top
            val vSt = emitOrPushTreeItemDrain(cursor, value, inMapKey, retainSlices)
            if (vSt != DRAIN_DONE) {
                if (vSt == DRAIN_NEED_FLUSH && cursor.payloadKind == PAYLOAD_NONE && cursor.top == topBeforeVal) {
                    cursor.push(value, 0, valFlag)
                }
                return vSt
            }
            if (cursor.top > topBeforeVal) {
                return DRAIN_DONE
            }
        }
        if ((flag and CURSOR_WRITE_BREAK_BIT) != 0) {
            if (pos == bufferLimit) return DRAIN_NEED_FLUSH
            putByte(0xff)
        }
        cursor.pop(slot)
        return DRAIN_DONE
    }

    private fun drainCanonicalMapStep(
        cursor: TreeCursor,
        slot: Int,
        flag: Int,
        inMapKey: Boolean,
        retainSlices: Boolean,
    ): Int {
        val scratch = cursor.keyScratch!!
        var idx = cursor.indices[slot]
        val count = cursor.sizes[slot]
        val baseByte = cursor.metaBytes[slot]
        val baseSlot = cursor.metaSlots[slot]
        val preserve = (flag and CURSOR_PRESERVE_ORDER_BIT) != 0
        val valFlag = CURSOR_KIND_PENDING_ITEM or (if (inMapKey) CURSOR_IN_MAP_KEY_BIT else 0)
        while (idx < count) {
            val entrySlot = if (preserve) baseSlot + idx else scratch.order[baseSlot + idx]
            val kStart = scratch.starts[entrySlot]
            val kEnd = scratch.ends[entrySlot]
            val kLen = kEnd - kStart
            val valueItem = scratch.values[entrySlot]!!
            val avail = bufferLimit - pos
            if (kLen > avail) {
                if (avail > 0) {
                    System.arraycopy(scratch.buf, kStart, buffer, pos, avail)
                    pos += avail
                    bytesWritten += avail.toLong()
                }
                scratch.values[entrySlot] = null
                idx++
                cursor.indices[slot] = idx
                cursor.push(valueItem, 0, valFlag)
                cursor.startByteArrayPayload(scratch.buf, kStart + avail, kEnd)
                return DRAIN_NEED_FLUSH
            }
            if (kLen > 0) {
                System.arraycopy(scratch.buf, kStart, buffer, pos, kLen)
                pos += kLen
                bytesWritten += kLen.toLong()
            }
            scratch.values[entrySlot] = null
            idx++
            cursor.indices[slot] = idx
            val topBeforeVal = cursor.top
            val vSt = emitOrPushTreeItemDrain(cursor, valueItem, inMapKey, retainSlices)
            if (vSt != DRAIN_DONE) {
                if (vSt == DRAIN_NEED_FLUSH && cursor.payloadKind == PAYLOAD_NONE && cursor.top == topBeforeVal) {
                    cursor.push(valueItem, 0, valFlag)
                }
                return vSt
            }
            if (cursor.top > topBeforeVal) {
                return DRAIN_DONE
            }
        }
        scratch.popFrame(baseByte, baseSlot, count)
        cursor.pop(slot)
        return DRAIN_DONE
    }

    private fun drainByteChunksStep(
        cursor: TreeCursor,
        slot: Int,
        flag: Int,
        retainSlices: Boolean,
    ): Int {
        @Suppress("UNCHECKED_CAST")
        val chunks = cursor.containers[slot] as List<CborByteString>
        var idx = cursor.indices[slot]
        val count = cursor.sizes[slot]
        val definitePayloadOnly = (flag and CURSOR_DEFINITE_CHUNKS_BIT) != 0
        while (idx < count) {
            val ch = chunks[idx]
            if (definitePayloadOnly) {
                val skip = (cursor.aux[slot] as Long?) ?: 0L
                cursor.aux[slot] = null
                idx++
                cursor.indices[slot] = idx
                if (!startOrCopyBytePayloadDrain(cursor, ch, skip)) {
                    return DRAIN_NEED_FLUSH
                }
            } else {
                val topBefore = cursor.top
                cursor.indices[slot] = idx + 1
                val st = emitByteStringChunkDrain(cursor, ch, retainSlices)
                if (st != DRAIN_DONE) {
                    if (st == DRAIN_NEED_FLUSH && cursor.payloadKind == PAYLOAD_NONE && cursor.top == topBefore) {
                        cursor.indices[slot] = idx
                    }
                    return st
                }
                idx++
            }
        }
        if ((flag and CURSOR_WRITE_BREAK_BIT) != 0) {
            if (pos == bufferLimit) {
                cursor.indices[slot] = count
                return DRAIN_NEED_FLUSH
            }
            putByte(0xff)
        }
        cursor.pop(slot)
        return DRAIN_DONE
    }

    private fun drainTextChunksStep(
        cursor: TreeCursor,
        slot: Int,
        flag: Int,
        retainSlices: Boolean,
    ): Int {
        @Suppress("UNCHECKED_CAST")
        val chunks = cursor.containers[slot] as List<CborTextString>
        var idx = cursor.indices[slot]
        val count = cursor.sizes[slot]
        val definitePayloadOnly = (flag and CURSOR_DEFINITE_CHUNKS_BIT) != 0
        while (idx < count) {
            val ch = chunks[idx]
            if (definitePayloadOnly) {
                idx++
                cursor.indices[slot] = idx
                if (!startOrCopyTextChunkPayloadDrain(cursor, ch)) {
                    return DRAIN_NEED_FLUSH
                }
            } else {
                val topBefore = cursor.top
                cursor.indices[slot] = idx + 1
                val st = emitTextStringChunkDrain(cursor, ch, retainSlices)
                if (st != DRAIN_DONE) {
                    if (st == DRAIN_NEED_FLUSH && cursor.payloadKind == PAYLOAD_NONE && cursor.top == topBefore) {
                        cursor.indices[slot] = idx
                    }
                    return st
                }
                idx++
            }
        }
        if ((flag and CURSOR_WRITE_BREAK_BIT) != 0) {
            if (pos == bufferLimit) {
                cursor.indices[slot] = count
                return DRAIN_NEED_FLUSH
            }
            putByte(0xff)
        }
        cursor.pop(slot)
        return DRAIN_DONE
    }

    private fun drainTaggedBodyStep(
        cursor: TreeCursor,
        slot: Int,
        inMapKey: Boolean,
        retainSlices: Boolean,
    ): Int {
        @Suppress("UNCHECKED_CAST")
        val chain = cursor.aux[slot] as ArrayList<CborTag>
        val item = cursor.containers[slot] as CborDataItem
        var idx = cursor.indices[slot]
        while (idx >= 0) {
            if (bufferLimit - pos < 9) {
                cursor.indices[slot] = idx
                return DRAIN_NEED_FLUSH
            }
            val t = chain[idx]
            val tagLen = if (retainSlices && t.hasRawWire) t.rawByteSizeOrNull() else null
            if (tagLen != null) {
                pos = t.writeRawWireToByteArray(buffer, pos)
                bytesWritten += tagLen
            } else {
                putHeaderBits(6, t.ulongValue.toLong())
            }
            idx--
        }
        if (bufferLimit - pos < 9) {
            cursor.indices[slot] = -1
            return DRAIN_NEED_FLUSH
        }
        cursor.pop(slot)
        if (item.hasRawWire && (item.isRawSliceLocked || (retainSlices && !shouldBypassRetainedSliceForZero(item, inMapKey)))) {
            return emitItemRawWireBodyDrain(cursor, item)
        }
        return emitOrPushUntaggedTreeItemDrain(cursor, item, inMapKey, retainSlices)
    }

    private fun emitOrPushTreeItemDrain(
        cursor: TreeCursor,
        item: CborDataItem,
        curInMapKey: Boolean,
        retainSlices: Boolean,
    ): Int {
        if (item.hasRawWire && (retainSlices || item.isRawSliceLocked)) {
            val rawResult = tryEmitFullRawSliceDrain(cursor, item, curInMapKey, retainSlices)
            if (rawResult >= 0) return rawResult
        }
        val innerTag = item.tag
        if (innerTag != null) {
            return emitOrPushTaggedTreeItemDrain(cursor, item, innerTag, curInMapKey, retainSlices)
        }
        return emitOrPushUntaggedTreeItemDrain(cursor, item, curInMapKey, retainSlices)
    }

    private fun tryEmitFullRawSliceDrain(
        cursor: TreeCursor,
        item: CborDataItem,
        curInMapKey: Boolean,
        retainSlices: Boolean,
    ): Int {
        val usable =
            if (item.isRawSliceLocked) {
                hasCompleteRawChain(item)
            } else {
                retainSlices && hasCompleteRawChain(item) && !shouldBypassRetainedSliceForZero(item, curInMapKey)
            }
        if (!usable) return -1
        val bodyLen = item.rawByteSizeOrNull() ?: return -1
        val innerTag = item.tag
        if (innerTag == null) {
            val avail = bufferLimit - pos
            if (bodyLen <= avail.toLong()) {
                if (bodyLen > 0L) {
                    pos = item.writeRawWireToByteArray(buffer, pos)
                    bytesWritten += bodyLen
                }
                return DRAIN_DONE
            }
            if (item is CborInteger || item is CborSimpleValue || item is CborFloat) {
                return DRAIN_NEED_FLUSH
            }
            return emitItemRawWireBodyDrain(cursor, item)
        }
        var tagBytes = 0L
        var t: CborTag? = innerTag
        while (t != null) {
            tagBytes += t.rawByteSizeOrNull() ?: 9L
            t = t.tag
        }
        val avail = bufferLimit - pos
        if (bodyLen <= avail.toLong() - tagBytes) {
            writeTagChainSync(innerTag, retainSlices = true)
            if (bodyLen > 0L) {
                pos = item.writeRawWireToByteArray(buffer, pos)
                bytesWritten += bodyLen
            }
            return DRAIN_DONE
        }
        val minBodyNeed = if (item is CborInteger || item is CborSimpleValue || item is CborFloat) bodyLen else 0L
        if (tagBytes + minBodyNeed <= bufferLimit.toLong()) {
            if (avail.toLong() < tagBytes + minBodyNeed) {
                return DRAIN_NEED_FLUSH
            }
            writeTagChainSync(innerTag, retainSlices = true)
            return emitItemRawWireBodyDrain(cursor, item)
        }
        val chain = collectTagChain(innerTag)
        val flag = CURSOR_KIND_TAGGED_BODY or (if (curInMapKey) CURSOR_IN_MAP_KEY_BIT else 0)
        cursor.pushSized(item, chain.lastIndex, 0, flag)
        cursor.aux[cursor.top - 1] = chain
        return DRAIN_DONE
    }

    private fun emitItemRawWireBodyDrain(
        cursor: TreeCursor,
        item: CborDataItem,
    ): Int {
        if (item is CborInteger || item is CborSimpleValue || item is CborFloat) {
            val len = item.rawByteSizeOrNull() ?: return DRAIN_DONE
            if (bufferLimit - pos < len.toInt()) return DRAIN_NEED_FLUSH
            if (len > 0L) {
                pos = item.writeRawWireToByteArray(buffer, pos)
                bytesWritten += len
            }
            return DRAIN_DONE
        }
        when (val rawWire = item.rawWireOrNull()) {
            is ByteArray -> {
                val off = item.rawWireOffset()
                val len = item.rawWireLength()
                if (len <= 0) return DRAIN_DONE
                val copyLen = minOf(len, bufferLimit - pos)
                if (copyLen > 0) {
                    System.arraycopy(rawWire, off, buffer, pos, copyLen)
                    pos += copyLen
                    bytesWritten += copyLen.toLong()
                }
                if (copyLen >= len) return DRAIN_DONE
                cursor.startByteArrayPayload(rawWire, off + copyLen, off + len)
                return DRAIN_NEED_FLUSH
            }
            is MemorySegment -> {
                val off = item.rawWireOffset().toLong()
                val len = item.rawWireLength().let { if (it >= 0) it.toLong() else rawWire.byteSize() }
                if (len <= 0L) return DRAIN_DONE
                val copyLen = minOf(len, (bufferLimit - pos).toLong()).toInt()
                if (copyLen > 0) {
                    MemorySegment.copy(rawWire, ValueLayout.JAVA_BYTE, off, buffer, pos, copyLen)
                    pos += copyLen
                    bytesWritten += copyLen.toLong()
                }
                if (copyLen.toLong() >= len) return DRAIN_DONE
                cursor.startSegmentPayload(rawWire, off + copyLen.toLong(), off + len)
                return DRAIN_NEED_FLUSH
            }
            is MultiSlabSlice -> {
                val len = rawWire.byteLength
                if (len <= 0L) return DRAIN_DONE
                val avail = bufferLimit - pos
                if (len <= avail.toLong()) {
                    copyMultiSlabPayloadToArray(rawWire, 0L, buffer, pos, len.toInt())
                    pos += len.toInt()
                    bytesWritten += len
                    return DRAIN_DONE
                }
                cursor.startMultiSlabPayload(rawWire, 0L, len)
                return if (drainResumablePayload(cursor)) DRAIN_DONE else DRAIN_NEED_FLUSH
            }
            else -> return DRAIN_DONE
        }
    }

    private fun emitOrPushTaggedTreeItemDrain(
        cursor: TreeCursor,
        item: CborDataItem,
        innerTag: CborTag,
        curInMapKey: Boolean,
        retainSlices: Boolean,
    ): Int {
        if (config.normalizeBignums && !item.isRawSliceLocked) {
            CborBignum.validateNormalizableTagChain(item)
            if (item is CborByteString &&
                !(item.chunked && item.preserveChunkedFraming) &&
                (innerTag.ulongValue == 2uL || innerTag.ulongValue == 3uL)
            ) {
                return emitNormalizedBignumDrain(cursor, item, innerTag, retainSlices)
            }
        }
        var maxTagBytes = 0
        var cur: CborTag? = innerTag
        while (cur != null) {
            maxTagBytes += 9
            cur = cur.tag
        }
        if (maxTagBytes + 9 <= bufferLimit) {
            if (bufferLimit - pos < maxTagBytes + 9) return DRAIN_NEED_FLUSH
            val savedPos = pos
            val savedWritten = bytesWritten
            try {
                writeTagChainSync(innerTag, retainSlices)
                if (retainSlices && item.hasRawWire && !shouldBypassRetainedSliceForZero(item, curInMapKey)) {
                    return emitItemRawWireBodyDrain(cursor, item)
                }
                return emitOrPushUntaggedTreeItemDrain(cursor, item, curInMapKey, retainSlices)
            } catch (t: Throwable) {
                pos = savedPos
                bytesWritten = savedWritten
                throw t
            }
        }
        val chain = collectTagChain(innerTag)
        val flag = CURSOR_KIND_TAGGED_BODY or (if (curInMapKey) CURSOR_IN_MAP_KEY_BIT else 0)
        cursor.pushSized(item, chain.lastIndex, 0, flag)
        cursor.aux[cursor.top - 1] = chain
        return DRAIN_DONE
    }

    private fun emitNormalizedBignumDrain(
        cursor: TreeCursor,
        item: CborByteString,
        innerTag: CborTag,
        retainSlices: Boolean,
    ): Int {
        if (item.chunked && item.streamingFlowOrNull() != null) {
            cursor.activeFlowItem = item
            cursor.activeFlowInMapKey = false
            cursor.activeFlowNormalizedBignum = true
            return DRAIN_ACTIVE_FLOW
        }
        val negative = innerTag.ulongValue == 3uL
        var maxOuterTagBytes = 0
        var ct = innerTag.tag
        while (ct != null) {
            maxOuterTagBytes += 9
            ct = ct.tag
        }
        if (!item.chunked) {
            val scan = cursor.bignumScanScratch
            scanSingleBignumPayload(item, scan)
            val skip = scan[0]
            val minLen = scan[1]
            val uBits = scan[2]
            if (minLen <= 8L) {
                if (maxOuterTagBytes + 9 <= bufferLimit) {
                    if (bufferLimit - pos < maxOuterTagBytes + 9) return DRAIN_NEED_FLUSH
                    if (innerTag.tag != null) writeTagChainSync(innerTag.tag, retainSlices)
                    putHeaderBits(if (negative) 1 else 0, uBits)
                    return DRAIN_DONE
                }
                val normInt =
                    CborInteger.trusted(
                        ulongValue = uBits.toULong(),
                        majorType = if (negative) CborMajorType.NEGATIVE_INTEGER else CborMajorType.POSITIVE_INTEGER,
                        tag = innerTag.tag,
                        cbor = null,
                    )
                val chain = collectTagChain(innerTag.tag!!)
                cursor.pushSized(normInt, chain.lastIndex, 0, CURSOR_KIND_TAGGED_BODY)
                cursor.aux[cursor.top - 1] = chain
                return DRAIN_DONE
            }
            if (maxOuterTagBytes + 18 <= bufferLimit) {
                if (bufferLimit - pos < maxOuterTagBytes + 18) return DRAIN_NEED_FLUSH
                if (innerTag.tag != null) writeTagChainSync(innerTag.tag, retainSlices)
                putHeaderBits(6, innerTag.ulongValue.toLong())
                putHeaderBits(2, minLen)
                return if (startOrCopyBytePayloadDrain(cursor, item, skip)) DRAIN_DONE else DRAIN_NEED_FLUSH
            }
            val normBs =
                if (skip == 0L) {
                    CborTags.copyDataItemWithTag(item, CborTag(innerTag.ulongValue, innerTag.tag)) as CborByteString
                } else {
                    val trimmed = ByteArray(minLen.toInt())
                    copyBytePayloadRangeToArray(item, skip, trimmed, 0, trimmed.size)
                    CborByteString(trimmed, tag = CborTag(innerTag.ulongValue, innerTag.tag))
                }
            val chain = collectTagChain(normBs.tag!!)
            cursor.pushSized(normBs, chain.lastIndex, 0, CURSOR_KIND_TAGGED_BODY)
            cursor.aux[cursor.top - 1] = chain
            return DRAIN_DONE
        }
        val chunks = item.previewChunks()
        val scan = scanChunkedBignumPass(chunks)
        val firstChunk = scan[0].toInt()
        val firstSkip = scan[1]
        val minLen = scan[2]
        val smallAcc = scan[3]
        if (minLen <= 8L) {
            if (maxOuterTagBytes + 9 <= bufferLimit) {
                if (bufferLimit - pos < maxOuterTagBytes + 9) return DRAIN_NEED_FLUSH
                if (innerTag.tag != null) writeTagChainSync(innerTag.tag, retainSlices)
                putHeaderBits(if (negative) 1 else 0, smallAcc)
                return DRAIN_DONE
            }
            val normInt =
                CborInteger.trusted(
                    ulongValue = smallAcc.toULong(),
                    majorType = if (negative) CborMajorType.NEGATIVE_INTEGER else CborMajorType.POSITIVE_INTEGER,
                    tag = innerTag.tag,
                    cbor = null,
                )
            val chain = collectTagChain(innerTag.tag!!)
            cursor.pushSized(normInt, chain.lastIndex, 0, CURSOR_KIND_TAGGED_BODY)
            cursor.aux[cursor.top - 1] = chain
            return DRAIN_DONE
        }
        if (maxOuterTagBytes + 18 <= bufferLimit) {
            if (bufferLimit - pos < maxOuterTagBytes + 18) return DRAIN_NEED_FLUSH
            if (innerTag.tag != null) writeTagChainSync(innerTag.tag, retainSlices)
            putHeaderBits(6, innerTag.ulongValue.toLong())
            putHeaderBits(2, minLen)
            cursor.pushSized(chunks, firstChunk, chunks.size, CURSOR_KIND_BYTE_CHUNKS or CURSOR_DEFINITE_CHUNKS_BIT)
            if (firstSkip > 0L) {
                cursor.aux[cursor.top - 1] = firstSkip
            }
            return DRAIN_DONE
        }
        val out = ByteArray(minLen.toInt())
        var dst = 0
        for (i in firstChunk until chunks.size) {
            val ch = chunks[i]
            val start = if (i == firstChunk) firstSkip else 0L
            val copyLen = (definiteBytePayloadLength(ch) - start).toInt()
            if (copyLen > 0) {
                copyBytePayloadRangeToArray(ch, start, out, dst, copyLen)
                dst += copyLen
            }
        }
        val normBs = CborByteString(out, tag = CborTag(innerTag.ulongValue, innerTag.tag))
        val chain = collectTagChain(normBs.tag!!)
        cursor.pushSized(normBs, chain.lastIndex, 0, CURSOR_KIND_TAGGED_BODY)
        cursor.aux[cursor.top - 1] = chain
        return DRAIN_DONE
    }

    private fun emitOrPushUntaggedTreeItemDrain(
        cursor: TreeCursor,
        item: CborDataItem,
        curInMapKey: Boolean,
        retainSlices: Boolean,
    ): Int {
        val avail = bufferLimit - pos
        return when (item) {
            is CborInteger -> {
                if (avail < 9) return DRAIN_NEED_FLUSH
                putHeaderBits(item.majorType.value, item.ulongValue.toLong())
                DRAIN_DONE
            }
            is CborSimpleValue -> {
                val u = validateSimpleValueItem(item)
                if (avail < 2) return DRAIN_NEED_FLUSH
                putSimpleValueBody(u)
                DRAIN_DONE
            }
            is CborFloat -> {
                if (avail < 9) return DRAIN_NEED_FLUSH
                putFloatItemBody(item, curInMapKey)
                DRAIN_DONE
            }
            is CborByteString -> emitByteStringBodyDrain(cursor, item, retainSlices)
            is CborTextString -> emitTextStringBodyDrain(cursor, item, retainSlices)
            is CborArray -> pushArrayContainerDrain(cursor, item, curInMapKey)
            is CborMap -> pushMapContainerDrain(cursor, item, curInMapKey)
        }
    }

    private fun startOrCopyBytePayloadDrain(
        cursor: TreeCursor,
        item: CborByteString,
        skip: Long = 0L,
    ): Boolean {
        val rawArr = item.rawPayloadByteArrayOrNull()
        if (rawArr != null) {
            val s = skip.toInt()
            val start = item.rawPayloadByteArrayOffset() + s
            val len = item.rawPayloadByteArrayLength() - s
            if (len <= 0) return true
            val copyLen = minOf(len, bufferLimit - pos)
            if (copyLen > 0) {
                System.arraycopy(rawArr, start, buffer, pos, copyLen)
                pos += copyLen
                bytesWritten += copyLen.toLong()
            }
            if (copyLen >= len) return true
            cursor.startByteArrayPayload(rawArr, start + copyLen, start + len)
            return false
        }
        val cached = item.cachedBufferOrNull()
        if (cached != null) {
            val len = cached.limit - skip
            if (len <= 0L) return true
            val seg = cached.rawMemorySegment()
            val copyLen = minOf(len, (bufferLimit - pos).toLong()).toInt()
            if (copyLen > 0) {
                MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, skip, buffer, pos, copyLen)
                pos += copyLen
                bytesWritten += copyLen.toLong()
            }
            if (copyLen.toLong() >= len) return true
            cursor.startSegmentPayload(seg, skip + copyLen.toLong(), cached.limit)
            return false
        }
        when (val wire = item.rawWireOrNull()) {
            is MemorySegment -> {
                val baseOff = item.rawWireOffset().toLong()
                val wireLen = item.rawWireLength().let { if (it >= 0) it.toLong() else wire.byteSize() }
                val hdr = definitePayloadOffsetInWireSegment(wire, baseOff, wireLen, "Invalid byte string header")
                val start = baseOff + hdr + skip
                val end = baseOff + wireLen
                val len = end - start
                if (len <= 0L) return true
                val copyLen = minOf(len, (bufferLimit - pos).toLong()).toInt()
                if (copyLen > 0) {
                    MemorySegment.copy(wire, ValueLayout.JAVA_BYTE, start, buffer, pos, copyLen)
                    pos += copyLen
                    bytesWritten += copyLen.toLong()
                }
                if (copyLen.toLong() >= len) return true
                cursor.startSegmentPayload(wire, start + copyLen.toLong(), end)
                return false
            }
            is MultiSlabSlice -> {
                val hdr = definitePayloadOffsetInMultiSlab(wire, "Invalid byte string header")
                val start = hdr + skip
                val len = wire.byteLength - start
                if (len <= 0L) return true
                val avail = bufferLimit - pos
                if (len <= avail.toLong()) {
                    copyMultiSlabPayloadToArray(wire, start, buffer, pos, len.toInt())
                    pos += len.toInt()
                    bytesWritten += len
                    return true
                }
                cursor.startMultiSlabPayload(wire, start, len)
                return drainResumablePayload(cursor)
            }
            else -> {
                val buf = item.longByteBuffer
                val len = buf.limit - skip
                if (len <= 0L) return true
                val seg = buf.rawMemorySegment()
                val copyLen = minOf(len, (bufferLimit - pos).toLong()).toInt()
                if (copyLen > 0) {
                    MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, skip, buffer, pos, copyLen)
                    pos += copyLen
                    bytesWritten += copyLen.toLong()
                }
                if (copyLen.toLong() >= len) return true
                cursor.startSegmentPayload(seg, skip + copyLen.toLong(), buf.limit)
                return false
            }
        }
    }

    private fun emitByteStringBodyDrain(
        cursor: TreeCursor,
        item: CborByteString,
        retainSlices: Boolean,
    ): Int {
        if (!item.chunked) {
            if (bufferLimit - pos < 9) return DRAIN_NEED_FLUSH
            val len = definiteBytePayloadLength(item)
            putHeaderBits(2, len)
            if (len == 0L) return DRAIN_DONE
            return if (startOrCopyBytePayloadDrain(cursor, item, 0L)) DRAIN_DONE else DRAIN_NEED_FLUSH
        }
        if (!config.definiteLengthsOnly || item.preserveChunkedFraming) {
            if (item.streamingFlowOrNull() != null) {
                cursor.activeFlowItem = item
                cursor.activeFlowInMapKey = false
                cursor.activeFlowNormalizedBignum = false
                return DRAIN_ACTIVE_FLOW
            }
            val chunks = item.previewChunks()
            for (i in 0 until chunks.size) {
                val ch = chunks[i]
                if (ch.chunked || ch.tag != null) {
                    throw CborException("Byte string chunks must be untagged and definite")
                }
            }
            val avail = bufferLimit - pos
            if (chunks.isEmpty()) {
                if (avail < 2) return DRAIN_NEED_FLUSH
                putByte(0x5f)
                putByte(0xff)
                return DRAIN_DONE
            }
            if (avail < 1) return DRAIN_NEED_FLUSH
            putByte(0x5f)
            cursor.pushSized(chunks, 0, chunks.size, CURSOR_KIND_BYTE_CHUNKS or CURSOR_WRITE_BREAK_BIT)
            return DRAIN_DONE
        }
        if (item.streamingFlowOrNull() != null) {
            cursor.activeFlowItem = item
            cursor.activeFlowInMapKey = false
            cursor.activeFlowNormalizedBignum = false
            return DRAIN_ACTIVE_FLOW
        }
        val chunks = item.previewChunks()
        val total = computeChunkedByteStringLength(chunks)
        if (bufferLimit - pos < 9) return DRAIN_NEED_FLUSH
        putHeaderBits(2, total)
        if (total == 0L || chunks.isEmpty()) return DRAIN_DONE
        cursor.pushSized(chunks, 0, chunks.size, CURSOR_KIND_BYTE_CHUNKS or CURSOR_DEFINITE_CHUNKS_BIT)
        return DRAIN_DONE
    }

    private fun emitByteStringChunkDrain(
        cursor: TreeCursor,
        chunk: CborByteString,
        retainSlices: Boolean,
    ): Int {
        if (chunk.chunked || chunk.tag != null) {
            throw CborException("Byte string chunks must be untagged and definite")
        }
        if (retainSlices && chunk.hasRawWire) {
            val bodyLen = chunk.rawByteSizeOrNull()
            if (bodyLen != null && bodyLen <= (bufferLimit - pos).toLong()) {
                if (bodyLen > 0L) {
                    pos = chunk.writeRawWireToByteArray(buffer, pos)
                    bytesWritten += bodyLen
                }
                return DRAIN_DONE
            }
            if (bufferLimit - pos < 9) return DRAIN_NEED_FLUSH
            return emitItemRawWireBodyDrain(cursor, chunk)
        }
        if (bufferLimit - pos < 9) return DRAIN_NEED_FLUSH
        val len = definiteByteChunkPayloadLength(chunk)
        putHeaderBits(2, len)
        if (len == 0L) return DRAIN_DONE
        return if (startOrCopyBytePayloadDrain(cursor, chunk, 0L)) DRAIN_DONE else DRAIN_NEED_FLUSH
    }

    private fun startOrCopyTextChunkPayloadDrain(
        cursor: TreeCursor,
        chunk: CborTextString,
    ): Boolean {
        val rawArr = chunk.rawPayloadByteArrayOrNull()
        if (rawArr != null) {
            val start = chunk.rawPayloadByteArrayOffset()
            val len = chunk.rawPayloadByteArrayLength()
            if (len <= 0) return true
            val copyLen = minOf(len, bufferLimit - pos)
            if (copyLen > 0) {
                System.arraycopy(rawArr, start, buffer, pos, copyLen)
                pos += copyLen
                bytesWritten += copyLen.toLong()
            }
            if (copyLen >= len) return true
            cursor.startByteArrayPayload(rawArr, start + copyLen, start + len)
            return false
        }
        val cached = chunk.cachedBufferOrNull()
        if (cached != null) {
            val len = cached.limit
            if (len <= 0L) return true
            val seg = cached.rawMemorySegment()
            val copyLen = minOf(len, (bufferLimit - pos).toLong()).toInt()
            if (copyLen > 0) {
                MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, 0L, buffer, pos, copyLen)
                pos += copyLen
                bytesWritten += copyLen.toLong()
            }
            if (copyLen.toLong() >= len) return true
            cursor.startSegmentPayload(seg, copyLen.toLong(), len)
            return false
        }
        when (val wire = chunk.rawWireOrNull()) {
            is MemorySegment -> {
                val baseOff = chunk.rawWireOffset().toLong()
                val wireLen = chunk.rawWireLength().let { if (it >= 0) it.toLong() else wire.byteSize() }
                val hdr = definitePayloadOffsetInWireSegment(wire, baseOff, wireLen, "Invalid text string header")
                val start = baseOff + hdr
                val end = baseOff + wireLen
                val len = end - start
                if (len <= 0L) return true
                val copyLen = minOf(len, (bufferLimit - pos).toLong()).toInt()
                if (copyLen > 0) {
                    MemorySegment.copy(wire, ValueLayout.JAVA_BYTE, start, buffer, pos, copyLen)
                    pos += copyLen
                    bytesWritten += copyLen.toLong()
                }
                if (copyLen.toLong() >= len) return true
                cursor.startSegmentPayload(wire, start + copyLen.toLong(), end)
                return false
            }
            is MultiSlabSlice -> {
                val hdr = definitePayloadOffsetInMultiSlab(wire, "Invalid text string header")
                val len = wire.byteLength - hdr
                if (len <= 0L) return true
                val avail = bufferLimit - pos
                if (len <= avail.toLong()) {
                    copyMultiSlabPayloadToArray(wire, hdr, buffer, pos, len.toInt())
                    pos += len.toInt()
                    bytesWritten += len
                    return true
                }
                cursor.startMultiSlabPayload(wire, hdr, len)
                return drainResumablePayload(cursor)
            }
            else -> {
                val str = chunk.cachedValueOrNull()
                if (str != null) {
                    if (str.isEmpty()) return true
                    val cachedUtf8 = chunk.cachedUtf8LengthOrNegative()
                    val utf8Len = if (cachedUtf8 >= 0L) cachedUtf8 else utf8ByteLength(str).also { chunk.cacheUtf8Length(it) }
                    if (utf8Len <= (bufferLimit - pos).toLong()) {
                        putUtf8BodyInBuffer(str, utf8Len)
                        return true
                    }
                    cursor.startUtf8Payload(str, 0, str.length, utf8Len == str.length.toLong())
                    return drainResumablePayload(cursor)
                }
                val buf = chunk.longByteBuffer
                val len = buf.limit
                if (len <= 0L) return true
                val seg = buf.rawMemorySegment()
                val copyLen = minOf(len, (bufferLimit - pos).toLong()).toInt()
                if (copyLen > 0) {
                    MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, 0L, buffer, pos, copyLen)
                    pos += copyLen
                    bytesWritten += copyLen.toLong()
                }
                if (copyLen.toLong() >= len) return true
                cursor.startSegmentPayload(seg, copyLen.toLong(), len)
                return false
            }
        }
    }

    private fun emitTextStringBodyDrain(
        cursor: TreeCursor,
        item: CborTextString,
        retainSlices: Boolean,
    ): Int {
        if (!item.chunked) {
            if (bufferLimit - pos < 9) return DRAIN_NEED_FLUSH
            val rawArr = item.rawPayloadByteArrayOrNull()
            if (rawArr != null) {
                val start = item.rawPayloadByteArrayOffset()
                val len = item.rawPayloadByteArrayLength()
                putHeaderBits(3, len.toLong())
                if (len <= 0) return DRAIN_DONE
                val copyLen = minOf(len, bufferLimit - pos)
                if (copyLen > 0) {
                    System.arraycopy(rawArr, start, buffer, pos, copyLen)
                    pos += copyLen
                    bytesWritten += copyLen.toLong()
                }
                if (copyLen >= len) return DRAIN_DONE
                cursor.startByteArrayPayload(rawArr, start + copyLen, start + len)
                return DRAIN_NEED_FLUSH
            }
            val cached = item.cachedBufferOrNull()
            if (cached != null) {
                val len = cached.limit
                putHeaderBits(3, len)
                if (len <= 0L) return DRAIN_DONE
                val seg = cached.rawMemorySegment()
                val copyLen = minOf(len, (bufferLimit - pos).toLong()).toInt()
                if (copyLen > 0) {
                    MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, 0L, buffer, pos, copyLen)
                    pos += copyLen
                    bytesWritten += copyLen.toLong()
                }
                if (copyLen.toLong() >= len) return DRAIN_DONE
                cursor.startSegmentPayload(seg, copyLen.toLong(), len)
                return DRAIN_NEED_FLUSH
            }
            when (val wire = item.rawWireOrNull()) {
                is MemorySegment -> {
                    val baseOff = item.rawWireOffset().toLong()
                    val wireLen = item.rawWireLength().let { if (it >= 0) it.toLong() else wire.byteSize() }
                    val hdr = definitePayloadOffsetInWireSegment(wire, baseOff, wireLen, "Invalid text string header")
                    val start = baseOff + hdr
                    val end = baseOff + wireLen
                    val len = end - start
                    putHeaderBits(3, len)
                    if (len <= 0L) return DRAIN_DONE
                    val copyLen = minOf(len, (bufferLimit - pos).toLong()).toInt()
                    if (copyLen > 0) {
                        MemorySegment.copy(wire, ValueLayout.JAVA_BYTE, start, buffer, pos, copyLen)
                        pos += copyLen
                        bytesWritten += copyLen.toLong()
                    }
                    if (copyLen.toLong() >= len) return DRAIN_DONE
                    cursor.startSegmentPayload(wire, start + copyLen.toLong(), end)
                    return DRAIN_NEED_FLUSH
                }
                is MultiSlabSlice -> {
                    val hdr = definitePayloadOffsetInMultiSlab(wire, "Invalid text string header")
                    val len = wire.byteLength - hdr
                    putHeaderBits(3, len)
                    if (len <= 0L) return DRAIN_DONE
                    val avail = bufferLimit - pos
                    if (len <= avail.toLong()) {
                        copyMultiSlabPayloadToArray(wire, hdr, buffer, pos, len.toInt())
                        pos += len.toInt()
                        bytesWritten += len
                        return DRAIN_DONE
                    }
                    cursor.startMultiSlabPayload(wire, hdr, len)
                    return if (drainResumablePayload(cursor)) DRAIN_DONE else DRAIN_NEED_FLUSH
                }
            }
            val cachedStr = item.cachedValueOrNull()
            if (cachedStr != null) {
                val cachedUtf8 = item.cachedUtf8LengthOrNegative()
                val utf8Len =
                    if (cachedUtf8 >= 0L) {
                        cachedUtf8
                    } else {
                        utf8ByteLength(cachedStr).also { item.cacheUtf8Length(it) }
                    }
                putHeaderBits(3, utf8Len)
                if (utf8Len <= 0L) return DRAIN_DONE
                if (utf8Len <= (bufferLimit - pos).toLong()) {
                    putUtf8BodyInBuffer(cachedStr, utf8Len)
                    return DRAIN_DONE
                }
                cursor.startUtf8Payload(cachedStr, 0, cachedStr.length, utf8Len == cachedStr.length.toLong())
                return if (drainResumablePayload(cursor)) DRAIN_DONE else DRAIN_NEED_FLUSH
            }
            val buf = item.longByteBuffer
            val len = buf.limit
            putHeaderBits(3, len)
            if (len <= 0L) return DRAIN_DONE
            val seg = buf.rawMemorySegment()
            val copyLen = minOf(len, (bufferLimit - pos).toLong()).toInt()
            if (copyLen > 0) {
                MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, 0L, buffer, pos, copyLen)
                pos += copyLen
                bytesWritten += copyLen.toLong()
            }
            if (copyLen.toLong() >= len) return DRAIN_DONE
            cursor.startSegmentPayload(seg, copyLen.toLong(), len)
            return DRAIN_NEED_FLUSH
        }
        if (!config.definiteLengthsOnly) {
            if (item.streamingFlowOrNull() != null) {
                cursor.activeFlowItem = item
                cursor.activeFlowInMapKey = false
                cursor.activeFlowNormalizedBignum = false
                return DRAIN_ACTIVE_FLOW
            }
            val chunks = item.previewChunks()
            for (i in 0 until chunks.size) {
                val ch = chunks[i]
                if (ch.chunked || ch.tag != null) {
                    throw CborException("Text string chunks must be untagged and definite")
                }
            }
            val avail = bufferLimit - pos
            if (chunks.isEmpty()) {
                if (avail < 2) return DRAIN_NEED_FLUSH
                putByte(0x7f)
                putByte(0xff)
                return DRAIN_DONE
            }
            if (avail < 1) return DRAIN_NEED_FLUSH
            putByte(0x7f)
            cursor.pushSized(chunks, 0, chunks.size, CURSOR_KIND_TEXT_CHUNKS or CURSOR_WRITE_BREAK_BIT)
            return DRAIN_DONE
        }
        if (item.streamingFlowOrNull() != null) {
            cursor.activeFlowItem = item
            cursor.activeFlowInMapKey = false
            cursor.activeFlowNormalizedBignum = false
            return DRAIN_ACTIVE_FLOW
        }
        val chunks = item.previewChunks()
        val total = computeChunkedTextStringLengthOrNegative(chunks)
        if (bufferLimit - pos < 9) return DRAIN_NEED_FLUSH
        if (total < 0L) {
            val fullStr = item.value
            val utf8Len = utf8ByteLength(fullStr)
            putHeaderBits(3, utf8Len)
            if (utf8Len <= 0L) return DRAIN_DONE
            if (utf8Len <= (bufferLimit - pos).toLong()) {
                putUtf8BodyInBuffer(fullStr, utf8Len)
                return DRAIN_DONE
            }
            cursor.startUtf8Payload(fullStr, 0, fullStr.length, utf8Len == fullStr.length.toLong())
            return if (drainResumablePayload(cursor)) DRAIN_DONE else DRAIN_NEED_FLUSH
        }
        putHeaderBits(3, total)
        if (total == 0L || chunks.isEmpty()) return DRAIN_DONE
        cursor.pushSized(chunks, 0, chunks.size, CURSOR_KIND_TEXT_CHUNKS or CURSOR_DEFINITE_CHUNKS_BIT)
        return DRAIN_DONE
    }

    private fun emitTextStringChunkDrain(
        cursor: TreeCursor,
        chunk: CborTextString,
        retainSlices: Boolean,
    ): Int {
        if (chunk.chunked || chunk.tag != null) {
            throw CborException("Text string chunks must be untagged and definite")
        }
        if (retainSlices && chunk.hasRawWire) {
            val bodyLen = chunk.rawByteSizeOrNull()
            if (bodyLen != null && bodyLen <= (bufferLimit - pos).toLong()) {
                if (bodyLen > 0L) {
                    pos = chunk.writeRawWireToByteArray(buffer, pos)
                    bytesWritten += bodyLen
                }
                return DRAIN_DONE
            }
            if (bufferLimit - pos < 9) return DRAIN_NEED_FLUSH
            return emitItemRawWireBodyDrain(cursor, chunk)
        }
        return emitTextStringBodyDrain(cursor, chunk, retainSlices = false)
    }

    private fun pushArrayContainerDrain(
        cursor: TreeCursor,
        item: CborArray,
        inMapKey: Boolean,
    ): Int {
        val allowIndefinite = !config.definiteLengthsOnly || item.preserveIndefiniteFraming
        if (item.streamingFlowOrNull() != null) {
            cursor.activeFlowItem = item
            cursor.activeFlowInMapKey = inMapKey
            cursor.activeFlowNormalizedBignum = false
            return DRAIN_ACTIVE_FLOW
        }
        item.ensureMaterializedForRead()
        val avail = bufferLimit - pos
        val keyBit = if (inMapKey) CURSOR_IN_MAP_KEY_BIT else 0
        val rawArr = item.rawArrayOrNull()
        if (rawArr != null) {
            val count = rawArr.size
            if (item.chunked && allowIndefinite) {
                if (count == 0) {
                    if (avail < 2) return DRAIN_NEED_FLUSH
                    putByte(0x9f)
                    putByte(0xff)
                    return DRAIN_DONE
                }
                if (avail < 1) return DRAIN_NEED_FLUSH
                putByte(0x9f)
                cursor.pushSized(rawArr, 0, count, CURSOR_KIND_ARRAY_RAW or keyBit or CURSOR_WRITE_BREAK_BIT)
                return DRAIN_DONE
            }
            if (count == 0 && item.headerWidthIndicator < 0) {
                if (avail < 1) return DRAIN_NEED_FLUSH
                putByte(0x80)
                return DRAIN_DONE
            }
            if (avail < 9) return DRAIN_NEED_FLUSH
            putContainerHeaderBits(4, count.toLong(), item.headerWidthIndicator)
            if (count > 0) {
                cursor.pushSized(rawArr, 0, count, CURSOR_KIND_ARRAY_RAW or keyBit)
            }
            return DRAIN_DONE
        }
        val elements = item.readOnlyItems()
        if (item.chunked && allowIndefinite) {
            if (elements.isEmpty()) {
                if (avail < 2) return DRAIN_NEED_FLUSH
                putByte(0x9f)
                putByte(0xff)
                return DRAIN_DONE
            }
            if (avail < 1) return DRAIN_NEED_FLUSH
            putByte(0x9f)
            cursor.push(elements, 0, CURSOR_KIND_ARRAY or keyBit or CURSOR_WRITE_BREAK_BIT)
            return DRAIN_DONE
        }
        if (elements.isEmpty() && item.headerWidthIndicator < 0) {
            if (avail < 1) return DRAIN_NEED_FLUSH
            putByte(0x80)
            return DRAIN_DONE
        }
        if (avail < 9) return DRAIN_NEED_FLUSH
        putContainerHeaderBits(4, elements.size.toLong(), item.headerWidthIndicator)
        if (elements.isNotEmpty()) {
            cursor.push(elements, 0, CURSOR_KIND_ARRAY or keyBit)
        }
        return DRAIN_DONE
    }

    private fun pushMapContainerDrain(
        cursor: TreeCursor,
        item: CborMap,
        inMapKey: Boolean,
    ): Int {
        if (item.streamingFlowOrNull() != null) {
            cursor.activeFlowItem = item
            cursor.activeFlowInMapKey = inMapKey
            cursor.activeFlowNormalizedBignum = false
            return DRAIN_ACTIVE_FLOW
        }
        val avail = bufferLimit - pos
        val keyBit = if (inMapKey) CURSOR_IN_MAP_KEY_BIT else 0
        if (config.canonicalMode != CanonicalMode.NONE) {
            return pushCanonicalMapContainerDrain(cursor, item, inMapKey, keyBit, avail)
        }
        val allowDuplicates = item.allowsDuplicateKeysUnder(config)
        if (avail < 9) return DRAIN_NEED_FLUSH
        val rawPairs = item.internalEntryPairs()
        if (rawPairs != null) {
            if (!allowDuplicates) {
                validatePlainMapPairUniqueKeys(rawPairs, config.normalizeBignums, config.canonicalizeNaN)
            }
            if (item.chunked && !config.definiteLengthsOnly) {
                if (rawPairs.isEmpty()) {
                    putByte(0xbf)
                    putByte(0xff)
                    return DRAIN_DONE
                }
                putByte(0xbf)
                cursor.push(rawPairs, 0, CURSOR_KIND_MAP_PAIRS or keyBit or CURSOR_WRITE_BREAK_BIT)
                return DRAIN_DONE
            }
            putContainerHeaderBits(5, rawPairs.size.toLong(), item.headerWidthIndicator)
            if (rawPairs.isNotEmpty()) {
                cursor.push(rawPairs, 0, CURSOR_KIND_MAP_PAIRS or keyBit)
            }
            return DRAIN_DONE
        }
        item.ensureMaterializedForRead()
        val flatKvs = item.flatKvsOrNull()
        if (flatKvs != null) {
            if (!allowDuplicates) {
                validatePlainCborMapUniqueKeysFlat(item, flatKvs, config.normalizeBignums, config.canonicalizeNaN)
            }
            val count = flatKvs.size ushr 1
            if (item.chunked && !config.definiteLengthsOnly) {
                if (count == 0) {
                    putByte(0xbf)
                    putByte(0xff)
                    return DRAIN_DONE
                }
                putByte(0xbf)
                cursor.pushSized(flatKvs, 0, count, CURSOR_KIND_MAP_FLAT or keyBit or CURSOR_WRITE_BREAK_BIT)
                return DRAIN_DONE
            }
            putContainerHeaderBits(5, count.toLong(), item.headerWidthIndicator)
            if (count > 0) {
                cursor.pushSized(flatKvs, 0, count, CURSOR_KIND_MAP_FLAT or keyBit)
            }
            return DRAIN_DONE
        }
        val entries = item.mapStorageOrNull() ?: item.readOnlyItems()
        val entryCount = entries.size
        if (entryCount <= MAX_BI_CONSUMER_MAP_ENTRIES) {
            if (entryCount == 0) {
                if (!allowDuplicates) {
                    item.markPlainKeysVerified(3)
                }
                if (item.chunked && !config.definiteLengthsOnly) {
                    putByte(0xbf)
                    putByte(0xff)
                } else {
                    putContainerHeaderBits(5, 0L, item.headerWidthIndicator)
                }
                return DRAIN_DONE
            }
            val base = cursor.stageMapKv(entries, entryCount)
            val stagedPairs = (cursor.kvTop - base) ushr 1
            try {
                if (!allowDuplicates) {
                    validatePlainCborMapUniqueKeysKvSlice(
                        item,
                        entries,
                        cursor.kvStack,
                        base,
                        stagedPairs,
                        config.normalizeBignums,
                        config.canonicalizeNaN,
                    )
                }
                if (item.chunked && !config.definiteLengthsOnly) {
                    if (stagedPairs == 0) {
                        cursor.discardStagedMapKv(base)
                        putByte(0xbf)
                        putByte(0xff)
                        return DRAIN_DONE
                    }
                    putByte(0xbf)
                    cursor.commitStagedMapKv(item, base, CURSOR_KIND_MAP_KV or keyBit or CURSOR_WRITE_BREAK_BIT)
                    return DRAIN_DONE
                }
                putContainerHeaderBits(5, stagedPairs.toLong(), item.headerWidthIndicator)
                cursor.commitStagedMapKv(item, base, CURSOR_KIND_MAP_KV or keyBit)
                return DRAIN_DONE
            } catch (t: Throwable) {
                cursor.discardStagedMapKv(base)
                throw t
            }
        }
        if (!allowDuplicates) {
            validatePlainCborMapUniqueKeys(item, entries, config.normalizeBignums, config.canonicalizeNaN)
        }
        if (item.chunked && !config.definiteLengthsOnly) {
            if (entries.isEmpty()) {
                putByte(0xbf)
                putByte(0xff)
                return DRAIN_DONE
            }
            putByte(0xbf)
            cursor.push(entries.entries.iterator(), 0, CURSOR_KIND_MAP_ITER or keyBit or CURSOR_WRITE_BREAK_BIT)
            return DRAIN_DONE
        }
        putContainerHeaderBits(5, entries.size.toLong(), item.headerWidthIndicator)
        if (entries.isNotEmpty()) {
            cursor.push(entries.entries.iterator(), 0, CURSOR_KIND_MAP_ITER or keyBit)
        }
        return DRAIN_DONE
    }

    private fun pushCanonicalMapContainerDrain(
        cursor: TreeCursor,
        item: CborMap,
        inMapKey: Boolean,
        keyBit: Int,
        avail: Int,
    ): Int {
        if (avail < 9) return DRAIN_NEED_FLUSH
        val rawPairs = item.internalEntryPairs()
        val flatKvs = if (rawPairs == null) item.flatKvsOrNull() else null
        val entriesMap = if (rawPairs == null && flatKvs == null) item.mapStorageOrNull() ?: item.readOnlyItems() else null
        val count = rawPairs?.size ?: if (flatKvs != null) flatKvs.size ushr 1 else entriesMap!!.size
        if (count == 0) {
            putByte(0xa0)
            return DRAIN_DONE
        }
        if (count == 1) {
            val singleKey: CborDataItem
            val singleVal: CborDataItem
            if (rawPairs != null) {
                singleKey = rawPairs[0].first
                singleVal = rawPairs[0].second
            } else if (flatKvs != null) {
                singleKey = flatKvs[0]
                singleVal = flatKvs[1]
            } else {
                val e = entriesMap!!.entries.iterator().next()
                singleKey = e.key
                singleVal = e.value
            }
            putByte(0xa1)
            if (singleVal is CborArray || singleVal is CborMap) {
                cursor.push(EMPTY_ENTRY_ITERATOR, 0, CURSOR_KIND_MAP_ITER or keyBit)
                cursor.aux[cursor.top - 1] = singleKey
            }
            cursor.push(singleVal, 0, CURSOR_KIND_PENDING_ITEM or (if (inMapKey) CURSOR_IN_MAP_KEY_BIT else 0))
            cursor.push(singleKey, 0, CURSOR_KIND_PENDING_ITEM or CURSOR_IN_MAP_KEY_BIT)
            return DRAIN_DONE
        }
        if (entriesMap != null && CanonicalKeyCompare.canStreamCanonicalMapDirectly(item, entriesMap, config)) {
            putHeaderBits(5, count.toLong())
            cursor.push(entriesMap.entries.iterator(), 0, CURSOR_KIND_MAP_ITER or keyBit)
            return DRAIN_DONE
        }
        val scratch = cursor.getOrCreateKeyScratch()
        val baseByte = scratch.byteWatermark
        val baseSlot = scratch.prepareMapFrame(config, item, rawPairs, flatKvs, entriesMap, count)
        if (baseSlot < 0) scratch.throwPendingDuplicate(buildTreeCursorPath(cursor))
        putHeaderBits(5, count.toLong())
        val preserveBit = if (item.preserveEntryOrder) CURSOR_PRESERVE_ORDER_BIT else 0
        cursor.pushCanonicalMap(item, count, baseByte, baseSlot, CURSOR_KIND_CANONICAL_MAP or keyBit or preserveBit)
        return DRAIN_DONE
    }

    private suspend fun emitActiveFlowTreeItemSuspend(
        cursor: TreeCursor,
        retainSlices: Boolean,
    ) {
        val item = cursor.activeFlowItem ?: return
        val inMapKey = cursor.activeFlowInMapKey
        val normBignum = cursor.activeFlowNormalizedBignum
        cursor.activeFlowItem = null
        cursor.activeFlowInMapKey = false
        cursor.activeFlowNormalizedBignum = false
        when (item) {
            is CborByteString -> emitActiveFlowByteStringSuspend(cursor, item, normBignum, retainSlices)
            is CborTextString -> emitActiveFlowTextStringSuspend(cursor, item, retainSlices)
            is CborArray -> emitActiveFlowArraySuspend(cursor, item, inMapKey)
            is CborMap -> emitActiveFlowMapSuspend(cursor, item, inMapKey)
            else -> {}
        }
    }

    private suspend fun emitActiveFlowByteStringSuspend(
        cursor: TreeCursor,
        item: CborByteString,
        normBignum: Boolean,
        retainSlices: Boolean,
    ) {
        val flow = item.streamingFlowOrNull() ?: return
        if (normBignum) {
            val chunks = ArrayList<CborByteString>()
            flow.collect { ch ->
                if (ch.chunked || ch.tag != null) {
                    throw CborException("Byte string chunks must be untagged and definite")
                }
                chunks.add(ch)
            }
            val innerTag = item.tag!!
            val negative = innerTag.ulongValue == 3uL
            val scan = scanChunkedBignumPass(chunks)
            val firstChunk = scan[0].toInt()
            val firstSkip = scan[1]
            val minLen = scan[2]
            val smallAcc = scan[3]
            if (innerTag.tag != null) writeTagChainSuspend(innerTag.tag, retainSlices)
            if (minLen <= 8L) {
                if (bufferLimit - pos < 9) flushBufferSuspend()
                putHeaderBits(if (negative) 1 else 0, smallAcc)
            } else {
                if (bufferLimit - pos < 9) flushBufferSuspend()
                putHeaderBits(6, innerTag.ulongValue.toLong())
                if (bufferLimit - pos < 9) flushBufferSuspend()
                putHeaderBits(2, minLen)
                if (firstChunk in 0 until chunks.size) {
                    cursor.pushSized(chunks, firstChunk, chunks.size, CURSOR_KIND_BYTE_CHUNKS or CURSOR_DEFINITE_CHUNKS_BIT)
                    if (firstSkip > 0L) {
                        cursor.aux[cursor.top - 1] = firstSkip
                    }
                }
            }
            return
        }
        if (config.definiteLengthsOnly && !item.preserveChunkedFraming) {
            val chunks = ArrayList<CborByteString>()
            flow.collect { ch -> chunks.add(ch) }
            val total = computeChunkedByteStringLength(chunks)
            if (bufferLimit - pos < 9) flushBufferSuspend()
            putHeaderBits(2, total)
            if (total > 0L && chunks.isNotEmpty()) {
                cursor.pushSized(chunks, 0, chunks.size, CURSOR_KIND_BYTE_CHUNKS or CURSOR_DEFINITE_CHUNKS_BIT)
            }
            return
        }
        if (pos == bufferLimit) flushBufferSuspend()
        putByte(0x5f)
        flow.collect { chunk ->
            if (chunk.chunked || chunk.tag != null) {
                throw CborException("Byte string chunks must be untagged and definite")
            }
            writeSingleFlowByteChunkSuspend(chunk, retainSlices)
        }
        if (pos == bufferLimit) flushBufferSuspend()
        putByte(0xff)
    }

    private suspend fun emitActiveFlowTextStringSuspend(
        cursor: TreeCursor,
        item: CborTextString,
        retainSlices: Boolean,
    ) {
        val flow = item.streamingFlowOrNull() ?: return
        if (config.definiteLengthsOnly) {
            val chunks = ArrayList<CborTextString>()
            flow.collect { ch -> chunks.add(ch) }
            val total = computeChunkedTextStringLengthOrNegative(chunks)
            if (total < 0L) {
                val sb = StringBuilder()
                for (i in 0 until chunks.size) {
                    sb.append(chunks[i].value)
                }
                writeUtf8WithHeaderSuspend(sb.toString())
            } else {
                if (bufferLimit - pos < 9) flushBufferSuspend()
                putHeaderBits(3, total)
                if (total > 0L && chunks.isNotEmpty()) {
                    cursor.pushSized(chunks, 0, chunks.size, CURSOR_KIND_TEXT_CHUNKS or CURSOR_DEFINITE_CHUNKS_BIT)
                }
            }
            return
        }
        if (pos == bufferLimit) flushBufferSuspend()
        putByte(0x7f)
        flow.collect { chunk ->
            if (chunk.chunked || chunk.tag != null) {
                throw CborException("Text string chunks must be untagged and definite")
            }
            writeSingleFlowTextChunkSuspend(chunk, retainSlices)
        }
        if (pos == bufferLimit) flushBufferSuspend()
        putByte(0xff)
    }

    private suspend fun emitActiveFlowArraySuspend(
        cursor: TreeCursor,
        item: CborArray,
        inMapKey: Boolean,
    ) {
        val flow = item.streamingFlowOrNull() ?: return
        val allowIndefinite = !config.definiteLengthsOnly || item.preserveIndefiniteFraming
        if (!allowIndefinite) {
            val elems = ArrayList<CborDataItem>()
            flow.collect { child -> elems.add(child) }
            if (bufferLimit - pos < 9) flushBufferSuspend()
            putContainerHeaderBits(4, elems.size.toLong(), item.headerWidthIndicator)
            if (elems.isNotEmpty()) {
                cursor.push(elems, 0, CURSOR_KIND_ARRAY or (if (inMapKey) CURSOR_IN_MAP_KEY_BIT else 0))
            }
            return
        }
        if (pos == bufferLimit) flushBufferSuspend()
        putByte(0x9f)
        flow.collect { child -> writeDataItemTreeSuspend(child, inMapKey) }
        if (pos == bufferLimit) flushBufferSuspend()
        putByte(0xff)
    }

    private suspend fun emitActiveFlowMapSuspend(
        cursor: TreeCursor,
        item: CborMap,
        inMapKey: Boolean,
    ) {
        val flow = item.streamingFlowOrNull() ?: return
        val keyBit = if (inMapKey) CURSOR_IN_MAP_KEY_BIT else 0
        if (config.canonicalMode != CanonicalMode.NONE) {
            val pairs = ArrayList<Pair<CborDataItem, CborDataItem>>()
            flow.collect { pair -> pairs.add(pair) }
            val count = pairs.size
            if (count == 0) {
                if (pos == bufferLimit) flushBufferSuspend()
                putByte(0xa0)
                return
            }
            val scratch = cursor.getOrCreateKeyScratch()
            val baseByte = scratch.byteWatermark
            val baseSlot = scratch.prepareMapFrame(config, item, pairs, null, null, count)
            if (baseSlot < 0) scratch.throwPendingDuplicate(buildTreeCursorPath(cursor))
            if (bufferLimit - pos < 9) flushBufferSuspend()
            putHeaderBits(5, count.toLong())
            val preserveBit = if (item.preserveEntryOrder) CURSOR_PRESERVE_ORDER_BIT else 0
            cursor.pushCanonicalMap(item, count, baseByte, baseSlot, CURSOR_KIND_CANONICAL_MAP or keyBit or preserveBit)
            return
        }
        val allowDuplicates = item.allowsDuplicateKeysUnder(config)
        if (config.definiteLengthsOnly) {
            val pairs = ArrayList<Pair<CborDataItem, CborDataItem>>()
            flow.collect { pair -> pairs.add(pair) }
            if (!allowDuplicates) {
                validatePlainMapPairUniqueKeys(pairs, config.normalizeBignums, config.canonicalizeNaN)
            }
            if (bufferLimit - pos < 9) flushBufferSuspend()
            putContainerHeaderBits(5, pairs.size.toLong(), item.headerWidthIndicator)
            if (pairs.isNotEmpty()) {
                cursor.push(pairs, 0, CURSOR_KIND_MAP_PAIRS or keyBit)
            }
            return
        }
        if (pos == bufferLimit) flushBufferSuspend()
        putByte(0xbf)
        val seenFlowKeys = if (allowDuplicates) null else HashSet<CborDataItem>()
        flow.collect { (k, v) ->
            recordFlowMapKeyIfUnique(seenFlowKeys, k)
            writeDataItemTreeSuspend(k, true)
            writeDataItemTreeSuspend(v, inMapKey)
        }
        if (pos == bufferLimit) flushBufferSuspend()
        putByte(0xff)
    }

    private suspend fun writeSingleFlowByteChunkSuspend(
        chunk: CborByteString,
        retainSlices: Boolean,
    ) {
        val subCursor = acquireTreeCursor()
        try {
            var st = emitByteStringChunkDrain(subCursor, chunk, retainSlices)
            if (st == DRAIN_NEED_FLUSH && subCursor.payloadKind == PAYLOAD_NONE && subCursor.top == 0) {
                flushBufferSuspend()
                st = emitByteStringChunkDrain(subCursor, chunk, retainSlices)
            }
            while (st != DRAIN_DONE) {
                flushBufferSuspend()
                st = drainTreeCursorUntilSuspend(subCursor, retainSlices)
            }
        } finally {
            releaseTreeCursor(subCursor)
        }
    }

    private suspend fun writeSingleFlowTextChunkSuspend(
        chunk: CborTextString,
        retainSlices: Boolean,
    ) {
        val subCursor = acquireTreeCursor()
        try {
            var st = emitTextStringChunkDrain(subCursor, chunk, retainSlices)
            if (st == DRAIN_NEED_FLUSH && subCursor.payloadKind == PAYLOAD_NONE && subCursor.top == 0) {
                flushBufferSuspend()
                st = emitTextStringChunkDrain(subCursor, chunk, retainSlices)
            }
            while (st != DRAIN_DONE) {
                flushBufferSuspend()
                st = drainTreeCursorUntilSuspend(subCursor, retainSlices)
            }
        } finally {
            releaseTreeCursor(subCursor)
        }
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

    private fun writeItemRawWireSync(item: CborDataItem) {
        if (item is CborInteger || item is CborSimpleValue || item is CborFloat) {
            val len = item.rawByteSizeOrNull() ?: return
            ensureHeaderSpaceSync()
            pos = item.writeRawWireToByteArray(buffer, pos)
            bytesWritten += len
            return
        }
        when (val rawWire = item.rawWireOrNull()) {
            is ByteArray -> writeByteArraySliceSync(rawWire, item.rawWireOffset(), item.rawWireLength())
            is MemorySegment -> {
                val off = item.rawWireOffset().toLong()
                val len = item.rawWireLength().let { if (it >= 0) it.toLong() else rawWire.byteSize() }
                writeSegmentSync(rawWire, off, len)
            }
            is MultiSlabSlice -> {
                for (seg in rawWire.segments) {
                    writeSegmentSync(seg, 0L, seg.byteSize())
                }
            }
        }
    }

    private fun writeByteArraySliceSync(
        src: ByteArray,
        srcOffset: Int,
        length: Int,
    ) {
        if (length <= 0) return
        val avail = bufferLimit - pos
        if (length <= avail) {
            System.arraycopy(src, srcOffset, buffer, pos, length)
            pos += length
            bytesWritten += length.toLong()
            return
        }
        var curOff = srcOffset
        var rem = length
        while (rem > 0) {
            if (pos == bufferLimit) flushBufferSync()
            val copyLen = minOf(rem, bufferLimit - pos)
            System.arraycopy(src, curOff, buffer, pos, copyLen)
            pos += copyLen
            curOff += copyLen
            rem -= copyLen
            bytesWritten += copyLen.toLong()
        }
    }

    private fun writeMultiSlabRangeSync(
        slab: MultiSlabSlice,
        skipBytes: Long,
        length: Long,
    ) {
        if (length <= 0L) return
        val segs = slab.segments
        var remSkip = skipBytes
        var sIdx = 0
        while (sIdx < segs.size) {
            val sLen = segs[sIdx].byteSize()
            if (remSkip < sLen) break
            remSkip -= sLen
            sIdx++
        }
        var rem = length
        var sOff = remSkip
        while (rem > 0L && sIdx < segs.size) {
            val seg = segs[sIdx]
            val avail = seg.byteSize() - sOff
            val step = minOf(rem, avail)
            if (step > 0L) {
                writeSegmentSync(seg, sOff, step)
                rem -= step
            }
            sIdx++
            sOff = 0L
        }
    }

    private fun tryWriteFullRawSliceSync(
        item: CborDataItem,
        curInMapKey: Boolean,
        retainSlices: Boolean,
    ): Boolean {
        if (item.isRawSliceLocked && hasCompleteRawChain(item)) {
            if (item.tag != null) writeTagChainSync(item.tag, retainSlices = true)
            writeItemRawWireSync(item)
            return true
        }
        if (retainSlices && hasCompleteRawChain(item) && !shouldBypassRetainedSliceForZero(item, curInMapKey)) {
            if (item.tag != null) writeTagChainSync(item.tag, retainSlices = true)
            writeItemRawWireSync(item)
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

    private fun tryEmitNormalizedBignumNoFlush(
        item: CborByteString,
        innerTag: CborTag,
        retainSlices: Boolean,
    ): Boolean {
        if (item.chunked) return false
        var outerTagBytes = 0
        var curTag = innerTag.tag
        while (curTag != null) {
            outerTagBytes += 9
            curTag = curTag.tag
        }
        val negative = innerTag.ulongValue == 3uL
        val rawArr = item.rawPayloadByteArrayOrNull()
        if (rawArr != null) {
            val start = item.rawPayloadByteArrayOffset()
            val end = start + item.rawPayloadByteArrayLength()
            val firstNonZero = skipLeadingZeros(rawArr, start, end)
            val minLen = end - firstNonZero
            val needed = outerTagBytes + if (minLen <= 8) 9 else 18 + minLen
            if (bufferLimit - pos < needed) return false
            if (innerTag.tag != null) writeTagChainSync(innerTag.tag, retainSlices)
            if (minLen <= 8) {
                putHeaderBits(if (negative) 1 else 0, packBigEndianToLong(rawArr, firstNonZero, end))
            } else {
                putHeaderBits(6, innerTag.ulongValue.toLong())
                putHeaderBits(2, minLen.toLong())
                System.arraycopy(rawArr, firstNonZero, buffer, pos, minLen)
                pos += minLen
                bytesWritten += minLen.toLong()
            }
            return true
        }
        val cached = item.cachedBufferOrNull()
        val seg: MemorySegment
        val segStart: Long
        val segEnd: Long
        if (cached != null) {
            seg = cached.rawMemorySegment()
            segStart = 0L
            segEnd = cached.limit
        } else {
            when (val wire = item.rawWireOrNull()) {
                is MemorySegment -> {
                    val baseOff = item.rawWireOffset().toLong()
                    val wireLen = item.rawWireLength().let { if (it >= 0) it.toLong() else wire.byteSize() }
                    val hdr = definitePayloadOffsetInWireSegment(wire, baseOff, wireLen, "Invalid byte string header")
                    seg = wire
                    segStart = baseOff + hdr
                    segEnd = baseOff + wireLen
                }
                is MultiSlabSlice -> {
                    val hdr = definitePayloadOffsetInMultiSlab(wire, "Invalid byte string header")
                    val scan = LongArray(3)
                    scanMultiSlabBignumPayload(wire, hdr, wire.byteLength - hdr, scan)
                    val skip = scan[0]
                    val minLen = scan[1]
                    if (minLen <= 8L) {
                        if (bufferLimit - pos < outerTagBytes + 9) return false
                        if (innerTag.tag != null) writeTagChainSync(innerTag.tag, retainSlices)
                        putHeaderBits(if (negative) 1 else 0, scan[2])
                        return true
                    }
                    if (minLen > (bufferLimit - pos - outerTagBytes - 18).toLong()) return false
                    if (innerTag.tag != null) writeTagChainSync(innerTag.tag, retainSlices)
                    putHeaderBits(6, innerTag.ulongValue.toLong())
                    putHeaderBits(2, minLen)
                    val copyLen = minLen.toInt()
                    copyMultiSlabPayloadToArray(wire, hdr + skip, buffer, pos, copyLen)
                    pos += copyLen
                    bytesWritten += minLen
                    return true
                }
                else -> {
                    val b = item.longByteBuffer
                    seg = b.rawMemorySegment()
                    segStart = 0L
                    segEnd = b.limit
                }
            }
        }
        var cur = segStart
        while (cur < segEnd && seg.get(ValueLayout.JAVA_BYTE, cur) == 0.toByte()) {
            cur++
        }
        val minLen = segEnd - cur
        if (minLen <= 8L) {
            if (bufferLimit - pos < outerTagBytes + 9) return false
            var uBits = 0L
            while (cur < segEnd) {
                uBits = (uBits shl 8) or (seg.get(ValueLayout.JAVA_BYTE, cur).toLong() and 0xffL)
                cur++
            }
            if (innerTag.tag != null) writeTagChainSync(innerTag.tag, retainSlices)
            putHeaderBits(if (negative) 1 else 0, uBits)
            return true
        }
        if (minLen > (bufferLimit - pos - outerTagBytes - 18).toLong()) return false
        if (innerTag.tag != null) writeTagChainSync(innerTag.tag, retainSlices)
        putHeaderBits(6, innerTag.ulongValue.toLong())
        putHeaderBits(2, minLen)
        MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, cur, buffer, pos, minLen.toInt())
        pos += minLen.toInt()
        bytesWritten += minLen
        return true
    }

    private fun emitNormalizedBignumItemSync(
        item: CborByteString,
        innerTag: CborTag,
    ) {
        val negative = innerTag.ulongValue == 3uL
        val retainSlices = config.retainParsedSlices && config.canonicalMode == CanonicalMode.NONE
        if (!item.chunked) {
            val rawArr = item.rawPayloadByteArrayOrNull()
            if (rawArr != null) {
                val start = item.rawPayloadByteArrayOffset()
                val end = start + item.rawPayloadByteArrayLength()
                val firstNonZero = skipLeadingZeros(rawArr, start, end)
                val minLen = end - firstNonZero
                if (innerTag.tag != null) writeTagChainSync(innerTag.tag, retainSlices)
                if (minLen <= 8) {
                    val uBits = packBigEndianToLong(rawArr, firstNonZero, end)
                    ensureHeaderSpaceSync()
                    putHeaderBits(if (negative) 1 else 0, uBits)
                } else {
                    ensureHeaderSpaceSync()
                    putHeaderBits(6, innerTag.ulongValue.toLong())
                    ensureHeaderSpaceSync()
                    putHeaderBits(2, minLen.toLong())
                    writeRawBytesSync(rawArr, firstNonZero, minLen)
                }
                return
            }
            val scan = LongArray(3)
            scanSingleBignumPayload(item, scan)
            val skip = scan[0]
            val minLen = scan[1]
            if (innerTag.tag != null) writeTagChainSync(innerTag.tag, retainSlices)
            if (minLen <= 8L) {
                ensureHeaderSpaceSync()
                putHeaderBits(if (negative) 1 else 0, scan[2])
            } else {
                ensureHeaderSpaceSync()
                putHeaderBits(6, innerTag.ulongValue.toLong())
                ensureHeaderSpaceSync()
                putHeaderBits(2, minLen)
                emitDefiniteByteChunkFromOffsetSync(item, skip)
            }
            return
        }
        emitNormalizedChunkedBignumSync(item, innerTag, negative, retainSlices)
    }

    private fun scanSingleBignumPayload(
        item: CborByteString,
        out: LongArray,
    ) {
        val rawArr = item.rawPayloadByteArrayOrNull()
        if (rawArr != null) {
            val start = item.rawPayloadByteArrayOffset()
            val end = start + item.rawPayloadByteArrayLength()
            val nz = skipLeadingZeros(rawArr, start, end)
            val minLen = (end - nz).toLong()
            out[0] = (nz - start).toLong()
            out[1] = minLen
            out[2] = if (minLen <= 8L) packBigEndianToLong(rawArr, nz, end) else 0L
            return
        }
        val cached = item.cachedBufferOrNull()
        val seg: MemorySegment
        val segStart: Long
        val segEnd: Long
        if (cached != null) {
            seg = cached.rawMemorySegment()
            segStart = 0L
            segEnd = cached.limit
        } else {
            when (val wire = item.rawWireOrNull()) {
                is MemorySegment -> {
                    val baseOff = item.rawWireOffset().toLong()
                    val wireLen = item.rawWireLength().let { if (it >= 0) it.toLong() else wire.byteSize() }
                    val hdr = definitePayloadOffsetInWireSegment(wire, baseOff, wireLen, "Invalid byte string header")
                    seg = wire
                    segStart = baseOff + hdr
                    segEnd = baseOff + wireLen
                }
                is MultiSlabSlice -> {
                    val hdr = definitePayloadOffsetInMultiSlab(wire, "Invalid byte string header")
                    scanMultiSlabBignumPayload(wire, hdr, wire.byteLength - hdr, out)
                    return
                }
                else -> {
                    val b = item.longByteBuffer
                    seg = b.rawMemorySegment()
                    segStart = 0L
                    segEnd = b.limit
                }
            }
        }
        var cur = segStart
        while (cur < segEnd && seg.get(ValueLayout.JAVA_BYTE, cur) == 0.toByte()) {
            cur++
        }
        val minLen = segEnd - cur
        var uBits = 0L
        if (minLen <= 8L) {
            var p = cur
            while (p < segEnd) {
                uBits = (uBits shl 8) or (seg.get(ValueLayout.JAVA_BYTE, p).toLong() and 0xffL)
                p++
            }
        }
        out[0] = cur - segStart
        out[1] = minLen
        out[2] = uBits
    }

    private fun scanMultiSlabBignumPayload(
        slab: MultiSlabSlice,
        hdrBytes: Long,
        payloadLen: Long,
        out: LongArray,
    ) {
        val segs = slab.segments
        var remSkip = hdrBytes
        var sIdx = 0
        while (sIdx < segs.size) {
            val sLen = segs[sIdx].byteSize()
            if (remSkip < sLen) break
            remSkip -= sLen
            sIdx++
        }
        var skip = 0L
        var sOff = remSkip
        var foundNonZero = false
        while (skip < payloadLen && sIdx < segs.size) {
            val seg = segs[sIdx]
            val sLen = seg.byteSize()
            while (sOff < sLen && skip < payloadLen) {
                if (seg.get(ValueLayout.JAVA_BYTE, sOff) != 0.toByte()) {
                    foundNonZero = true
                    break
                }
                sOff++
                skip++
            }
            if (foundNonZero) break
            sIdx++
            sOff = 0L
        }
        val minLen = payloadLen - skip
        var uBits = 0L
        if (minLen in 1L..8L) {
            var rem = minLen
            while (rem > 0L && sIdx < segs.size) {
                val seg = segs[sIdx]
                val sLen = seg.byteSize()
                while (sOff < sLen && rem > 0L) {
                    uBits = (uBits shl 8) or (seg.get(ValueLayout.JAVA_BYTE, sOff).toLong() and 0xffL)
                    sOff++
                    rem--
                }
                sIdx++
                sOff = 0L
            }
        }
        out[0] = skip
        out[1] = minLen
        out[2] = uBits
    }

    private fun scanChunkedBignumPass(chunks: List<CborByteString>): LongArray {
        var firstChunk = -1
        var firstSkip = 0L
        var minLen = 0L
        var smallAcc = 0L
        var chunkScan: LongArray? = null
        for (i in 0 until chunks.size) {
            val ch = chunks[i]
            val cLen = definiteByteChunkPayloadLength(ch)
            if (cLen == 0L) continue
            val rawArr = ch.rawPayloadByteArrayOrNull()
            if (rawArr != null) {
                val start = ch.rawPayloadByteArrayOffset()
                val end = start + cLen.toInt()
                if (firstChunk < 0) {
                    val nz = skipLeadingZeros(rawArr, start, end)
                    if (nz < end) {
                        firstChunk = i
                        firstSkip = (nz - start).toLong()
                        minLen = (end - nz).toLong()
                        if (minLen <= 8L) {
                            smallAcc = packBigEndianToLong(rawArr, nz, end)
                        }
                    }
                } else {
                    val prev = minLen
                    minLen = Math.addExact(minLen, cLen)
                    if (minLen <= 8L) {
                        smallAcc = accumBigEndianBytes(smallAcc, rawArr, start, end)
                    } else if (prev <= 8L) {
                        smallAcc = 0L
                    }
                }
            } else {
                val cached = ch.cachedBufferOrNull()
                val wire = if (cached == null) ch.rawWireOrNull() else null
                if (wire is MultiSlabSlice) {
                    val hdr = definitePayloadOffsetInMultiSlab(wire, "Invalid byte string header")
                    if (firstChunk < 0) {
                        val cs = chunkScan ?: LongArray(3).also { chunkScan = it }
                        scanMultiSlabBignumPayload(wire, hdr, cLen, cs)
                        val cMin = cs[1]
                        if (cMin > 0L) {
                            firstChunk = i
                            firstSkip = cs[0]
                            minLen = cMin
                            smallAcc = if (cMin <= 8L) cs[2] else 0L
                        }
                    } else {
                        val prev = minLen
                        minLen = Math.addExact(minLen, cLen)
                        if (minLen <= 8L) {
                            val tmp = ByteArray(cLen.toInt())
                            copyMultiSlabPayloadToArray(wire, hdr, tmp, 0, tmp.size)
                            smallAcc = accumBigEndianBytes(smallAcc, tmp, 0, tmp.size)
                        } else if (prev <= 8L) {
                            smallAcc = 0L
                        }
                    }
                } else {
                    val seg: MemorySegment
                    val segOff: Long
                    if (cached != null) {
                        seg = cached.rawMemorySegment()
                        segOff = 0L
                    } else if (wire is MemorySegment) {
                        val baseOff = ch.rawWireOffset().toLong()
                        val wireLen = ch.rawWireLength().let { if (it >= 0) it.toLong() else wire.byteSize() }
                        val hdr = definitePayloadOffsetInWireSegment(wire, baseOff, wireLen, "Invalid byte string header")
                        seg = wire
                        segOff = baseOff + hdr
                    } else {
                        seg = ch.longByteBuffer.rawMemorySegment()
                        segOff = 0L
                    }
                    val segEnd = segOff + cLen
                    if (firstChunk < 0) {
                        var cur = segOff
                        while (cur < segEnd && seg.get(ValueLayout.JAVA_BYTE, cur) == 0.toByte()) cur++
                        if (cur < segEnd) {
                            firstChunk = i
                            firstSkip = cur - segOff
                            minLen = segEnd - cur
                            if (minLen <= 8L) {
                                while (cur < segEnd) {
                                    smallAcc = (smallAcc shl 8) or (seg.get(ValueLayout.JAVA_BYTE, cur).toLong() and 0xffL)
                                    cur++
                                }
                            }
                        }
                    } else {
                        val prev = minLen
                        minLen = Math.addExact(minLen, cLen)
                        if (minLen <= 8L) {
                            var cur = segOff
                            while (cur < segEnd) {
                                smallAcc = (smallAcc shl 8) or (seg.get(ValueLayout.JAVA_BYTE, cur).toLong() and 0xffL)
                                cur++
                            }
                        } else if (prev <= 8L) {
                            smallAcc = 0L
                        }
                    }
                }
            }
        }
        return longArrayOf(firstChunk.toLong(), firstSkip, minLen, smallAcc)
    }

    private fun emitNormalizedChunkedBignumSync(
        item: CborByteString,
        innerTag: CborTag,
        negative: Boolean,
        retainSlices: Boolean,
    ) {
        val chunks = item.previewChunks()
        val scan = scanChunkedBignumPass(chunks)
        val firstChunk = scan[0].toInt()
        val firstSkip = scan[1]
        val minLen = scan[2]
        val smallAcc = scan[3]
        if (innerTag.tag != null) writeTagChainSync(innerTag.tag, retainSlices)
        if (minLen <= 8L) {
            ensureHeaderSpaceSync()
            putHeaderBits(if (negative) 1 else 0, smallAcc)
            return
        }
        ensureHeaderSpaceSync()
        putHeaderBits(6, innerTag.ulongValue.toLong())
        ensureHeaderSpaceSync()
        putHeaderBits(2, minLen)
        for (i in firstChunk until chunks.size) {
            val ch = chunks[i]
            val skip = if (i == firstChunk) firstSkip else 0L
            emitDefiniteByteChunkFromOffsetSync(ch, skip)
        }
    }

    private fun emitDefiniteByteChunkFromOffsetSync(
        chunk: CborByteString,
        skip: Long,
    ) {
        if (skip == 0L) {
            emitDefiniteByteChunkPayloadSync(chunk)
            return
        }
        val rawArr = chunk.rawPayloadByteArrayOrNull()
        if (rawArr != null) {
            val s = skip.toInt()
            writeRawBytesSync(rawArr, chunk.rawPayloadByteArrayOffset() + s, chunk.rawPayloadByteArrayLength() - s)
            return
        }
        val cached = chunk.cachedBufferOrNull()
        if (cached != null) {
            writeSegmentSync(cached.rawMemorySegment(), skip, cached.limit - skip)
            return
        }
        when (val wire = chunk.rawWireOrNull()) {
            is MemorySegment -> {
                val baseOff = chunk.rawWireOffset().toLong()
                val wireLen = chunk.rawWireLength().let { if (it >= 0) it.toLong() else wire.byteSize() }
                val hdr = definitePayloadOffsetInWireSegment(wire, baseOff, wireLen, "Invalid byte string header")
                writeSegmentSync(wire, baseOff + hdr + skip, wireLen - hdr - skip)
                return
            }
            is MultiSlabSlice -> {
                val hdr = definitePayloadOffsetInMultiSlab(wire, "Invalid byte string header")
                writeMultiSlabRangeSync(wire, hdr + skip, wire.byteLength - hdr - skip)
                return
            }
        }
        val buf = chunk.longByteBuffer
        writeSegmentSync(buf.rawMemorySegment(), skip, buf.limit - skip)
    }

    private fun copyBytePayloadRangeToArray(
        item: CborByteString,
        skip: Long,
        dst: ByteArray,
        dstOffset: Int,
        length: Int,
    ) {
        if (length <= 0) return
        val rawArr = item.rawPayloadByteArrayOrNull()
        if (rawArr != null) {
            System.arraycopy(rawArr, item.rawPayloadByteArrayOffset() + skip.toInt(), dst, dstOffset, length)
            return
        }
        val cached = item.cachedBufferOrNull()
        if (cached != null) {
            MemorySegment.copy(cached.rawMemorySegment(), ValueLayout.JAVA_BYTE, skip, dst, dstOffset, length)
            return
        }
        when (val wire = item.rawWireOrNull()) {
            is MemorySegment -> {
                val baseOff = item.rawWireOffset().toLong()
                val wireLen = item.rawWireLength().let { if (it >= 0) it.toLong() else wire.byteSize() }
                val hdr = definitePayloadOffsetInWireSegment(wire, baseOff, wireLen, "Invalid byte string header")
                MemorySegment.copy(wire, ValueLayout.JAVA_BYTE, baseOff + hdr + skip, dst, dstOffset, length)
                return
            }
            is MultiSlabSlice -> {
                val hdr = definitePayloadOffsetInMultiSlab(wire, "Invalid byte string header")
                copyMultiSlabPayloadToArray(wire, hdr + skip, dst, dstOffset, length)
                return
            }
        }
        val buf = item.longByteBuffer
        MemorySegment.copy(buf.rawMemorySegment(), ValueLayout.JAVA_BYTE, skip, dst, dstOffset, length)
    }

    private fun writeBytePayloadToOutputStream(
        item: CborByteString,
        out: OutputStream,
    ) {
        val rawArr = item.rawPayloadByteArrayOrNull()
        if (rawArr != null) {
            val len = item.rawPayloadByteArrayLength()
            if (len > 0) {
                out.write(rawArr, item.rawPayloadByteArrayOffset(), len)
            }
            return
        }
        val totalLen = definiteBytePayloadLength(item)
        if (totalLen <= 0L) return
        val scratch = ByteArray(minOf(totalLen, 4096L).toInt())
        var off = 0L
        var rem = totalLen
        while (rem > 0L) {
            val step = minOf(rem, scratch.size.toLong()).toInt()
            copyBytePayloadRangeToArray(item, off, scratch, 0, step)
            out.write(scratch, 0, step)
            off += step.toLong()
            rem -= step.toLong()
        }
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
            val tagLen = if (retainSlices && tag.hasRawWire) tag.rawByteSizeOrNull() else null
            ensureHeaderSpaceSync()
            if (tagLen != null) {
                pos = tag.writeRawWireToByteArray(buffer, pos)
                bytesWritten += tagLen
            } else {
                putHeaderBits(6, tag.ulongValue.toLong())
            }
            return
        }
        val chain = collectTagChain(tag)
        for (i in chain.lastIndex downTo 0) {
            val t = chain[i]
            val tagLen = if (retainSlices && t.hasRawWire) t.rawByteSizeOrNull() else null
            ensureHeaderSpaceSync()
            if (tagLen != null) {
                pos = t.writeRawWireToByteArray(buffer, pos)
                bytesWritten += tagLen
            } else {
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
            val tagLen = if (retainSlices && tag.hasRawWire) tag.rawByteSizeOrNull() else null
            if (bufferLimit - pos < 9) flushBufferSuspend()
            if (tagLen != null) {
                pos = tag.writeRawWireToByteArray(buffer, pos)
                bytesWritten += tagLen
            } else {
                putHeaderBits(6, tag.ulongValue.toLong())
            }
            return
        }
        val chain = collectTagChain(tag)
        for (i in chain.lastIndex downTo 0) {
            val t = chain[i]
            val tagLen = if (retainSlices && t.hasRawWire) t.rawByteSizeOrNull() else null
            if (bufferLimit - pos < 9) flushBufferSuspend()
            if (tagLen != null) {
                pos = t.writeRawWireToByteArray(buffer, pos)
                bytesWritten += tagLen
            } else {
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
                (
                    !config.definiteLengthsOnly ||
                        item.preserveChunkedFraming ||
                        ((config.retainParsedSlices || item.isRawSliceLocked) && item.hasRawWire)
                )
        if (item !is CborByteString || itemIndef || item.tag != null || pendingTagCount > 0) {
            throw CborException("Indefinite byte string chunks must be untagged definite strings of the same type")
        }
        val spoolOut = parent.bignumIndefSpool!!
        writeBytePayloadToOutputStream(item, spoolOut)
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
                if (!parent.capturingComplexKey) {
                    if (config.canonicalMode == CanonicalMode.NONE && !config.allowDuplicateMapKeys) {
                        when (keyKind) {
                            KEY_UNTAGGED_STRING -> parent.recordStringKey(rawKeyString!!)
                            KEY_UNTAGGED_INT -> parent.recordIntKey(major, rawKeyUBits.toULong())
                            KEY_DATA_ITEM -> parent.recordDataItemKey(rawKeyItem!!)
                            else -> beginComplexKeyCapture(parent)
                        }
                    } else {
                        when (keyKind) {
                            KEY_UNTAGGED_STRING -> parent.setStringKeyMetadataOnly(rawKeyString!!)
                            KEY_UNTAGGED_INT -> parent.setIntKeyMetadataOnly(major, rawKeyUBits.toULong())
                            KEY_DATA_ITEM -> parent.setDataItemKeyMetadataOnly(rawKeyItem!!)
                            else -> {}
                        }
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
                is CborByteString -> item.chunked && (retainsRaw || !config.definiteLengthsOnly || item.preserveChunkedFraming)
                is CborTextString -> item.chunked && (retainsRaw || !config.definiteLengthsOnly)
                is CborArray -> item.chunked && (retainsRaw || !config.definiteLengthsOnly || item.preserveIndefiniteFraming)
                is CborMap -> item.chunked && (retainsRaw || (!config.definiteLengthsOnly && config.canonicalMode == CanonicalMode.NONE))
                else -> false
            }
        if (!item.isRawSliceLocked && config.normalizeBignums && item.tag != null) {
            CborBignum.validateNormalizableTagChain(item)
        }
        val normalizedKeyItem =
            if (!item.isRawSliceLocked &&
                pendingTagCount == 0 &&
                config.normalizeBignums &&
                item is CborByteString &&
                !(item.chunked && item.preserveChunkedFraming) &&
                item.tag != null &&
                (item.tag.ulongValue == 2uL || item.tag.ulongValue == 3uL)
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
        val negative = innerTag.ulongValue == 3uL
        if (!item.chunked) {
            val scan = LongArray(3)
            scanSingleBignumPayload(item, scan)
            val skip = scan[0]
            val minLen = scan[1]
            val uBits = scan[2]
            if (minLen <= 8L) {
                val m = if (negative) CborMajorType.NEGATIVE_INTEGER else CborMajorType.POSITIVE_INTEGER
                return CborInteger.trusted(ulongValue = uBits.toULong(), majorType = m, tag = innerTag.tag, cbor = null)
            }
            if (skip == 0L) return item
            val trimmed = ByteArray(minLen.toInt())
            copyBytePayloadRangeToArray(item, skip, trimmed, 0, trimmed.size)
            return CborByteString(trimmed, tag = CborTag(innerTag.ulongValue, innerTag.tag))
        }
        val chunks = item.previewChunks()
        val scan = scanChunkedBignumPass(chunks)
        val firstChunk = scan[0].toInt()
        val firstSkip = scan[1]
        val minLen = scan[2]
        val smallAcc = scan[3]
        if (minLen <= 8L) {
            val m = if (negative) CborMajorType.NEGATIVE_INTEGER else CborMajorType.POSITIVE_INTEGER
            return CborInteger.trusted(ulongValue = smallAcc.toULong(), majorType = m, tag = innerTag.tag, cbor = null)
        }
        val out = ByteArray(minLen.toInt())
        var dst = 0
        for (i in firstChunk until chunks.size) {
            val ch = chunks[i]
            val start = if (i == firstChunk) firstSkip else 0L
            val copyLen = (definiteBytePayloadLength(ch) - start).toInt()
            if (copyLen > 0) {
                copyBytePayloadRangeToArray(ch, start, out, dst, copyLen)
                dst += copyLen
            }
        }
        return CborByteString(out, tag = CborTag(innerTag.ulongValue, innerTag.tag))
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
                    if (parent.capturingComplexKey) {
                        finishComplexKeyCapture(parent)
                    }
                    if (parent.useCanonicalSpool) {
                        parent.spoolCurKeyEnd = pos
                    }
                    parent.inValue = true
                } else {
                    if (parent.useCanonicalSpool) {
                        canonicalSpool!!.finishValue(parent, pos)
                    }
                    parent.inValue = false
                    parent.clearActiveEntryMetadata()
                    parent.completedCount++
                    if (!parent.indefinite) parent.remaining--
                }
            }
            else -> parent.completedCount++
        }
    }

    private fun completeValueWriteSuspend() {
        completeValueWriteSync()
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
        if (pipe.isClosed) return
        if (canonicalSpoolDepth > 0) {
            val count = savedTargetPos
            if (count <= 0) return
            savedTargetPos = 0
            try {
                pipe.tryWriteAvailable(savedTargetBuffer, 0, count)
            } catch (_: Throwable) {
                // best-effort flush on failure
            }
            return
        }
        if (pos <= 0) return
        val count = pos
        pos = 0
        try {
            pipe.tryWriteAvailable(buffer, 0, count)
        } catch (_: Throwable) {
            // best-effort flush on failure
        }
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

    private fun putContainerHeaderBits(
        major: Int,
        count: Long,
        widthIndicator: Byte,
    ) {
        val w = widthIndicator.toInt()
        if (w in 0..3 && config.retainParsedSlices && config.canonicalMode == CanonicalMode.NONE) {
            val minWidth =
                when {
                    count < 0L || count > 0xffffffffL -> 3
                    count > 0xffffL -> 2
                    count > 0xffL -> 1
                    else -> 0
                }
            val eff = maxOf(w, minWidth)
            val prefix = major shl 5
            when (eff) {
                0 -> {
                    val buf = buffer
                    val p = pos
                    buf[p] = (prefix or 24).toByte()
                    buf[p + 1] = count.toByte()
                    pos = p + 2
                    bytesWritten += 2L
                }
                1 -> putFixedWidth(prefix or 25, count, 2)
                2 -> putFixedWidth(prefix or 26, count, 4)
                else -> putFixedWidth(prefix or 27, count, 8)
            }
            return
        }
        putHeaderBits(major, count)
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

    private fun writeUtf8WithHeaderSync(text: String) {
        val utf8Len = utf8ByteLength(text)
        ensureHeaderSpaceSync()
        putHeaderBits(3, utf8Len)
        if (utf8Len <= (bufferLimit - pos).toLong()) {
            putUtf8BodyInBuffer(text, utf8Len)
            return
        }
        writeUtf8ChunkedSync(text)
    }

    private suspend fun writeUtf8WithHeaderSuspend(text: String) {
        val utf8Len = utf8ByteLength(text)
        if (bufferLimit - pos < 9) flushBufferSuspend()
        putHeaderBits(3, utf8Len)
        if (utf8Len <= (bufferLimit - pos).toLong()) {
            putUtf8BodyInBuffer(text, utf8Len)
            return
        }
        writeUtf8ChunkedSuspend(text)
    }

    private fun writeUtf8BodyOnlySync(text: String) {
        val utf8Len = utf8ByteLength(text)
        if (utf8Len <= (bufferLimit - pos).toLong()) {
            putUtf8BodyInBuffer(text, utf8Len)
            return
        }
        writeUtf8ChunkedSync(text)
    }

    private fun putUtf8BodyInBuffer(
        text: String,
        utf8Len: Long,
    ) {
        val charLen = text.length
        val buf = buffer
        var p = pos
        if (utf8Len == charLen.toLong()) {
            for (i in 0 until charLen) {
                buf[p + i] = text[i].code.toByte()
            }
            pos = p + charLen
            bytesWritten += utf8Len
            return
        }
        var i = 0
        while (i < charLen) {
            val c = text[i++]
            val code = c.code
            when {
                code < 0x80 -> buf[p++] = code.toByte()
                code < 0x800 -> {
                    buf[p++] = (0xc0 or (code ushr 6)).toByte()
                    buf[p++] = (0x80 or (code and 0x3f)).toByte()
                }
                c.isHighSurrogate() -> {
                    val low = text[i++].code
                    val cp = 0x10000 + ((code - 0xd800) shl 10) + (low - 0xdc00)
                    buf[p++] = (0xf0 or (cp ushr 18)).toByte()
                    buf[p++] = (0x80 or ((cp ushr 12) and 0x3f)).toByte()
                    buf[p++] = (0x80 or ((cp ushr 6) and 0x3f)).toByte()
                    buf[p++] = (0x80 or (cp and 0x3f)).toByte()
                }
                else -> {
                    buf[p++] = (0xe0 or (code ushr 12)).toByte()
                    buf[p++] = (0x80 or ((code ushr 6) and 0x3f)).toByte()
                    buf[p++] = (0x80 or (code and 0x3f)).toByte()
                }
            }
        }
        pos = p
        bytesWritten += utf8Len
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
        if (activeComplexKeyCaptures > 0 && count > 0) {
            captureBufferToActiveComplexKeys(count)
        }
        pos = 0
        target.sealAndRecycleIfPooled(buffer, count)
        defaultBuffer = null
        defaultBufferSegment = null
        buffer = EMPTY_BYTES
        rawBufferSegment = EMPTY_SEGMENT
        bufferLimit = 0
    }

    private fun tryFlushAsyncChunkNoSuspend(
        buf: ByteArray,
        count: Int,
    ): Int {
        val ch = channelOwner
        if (ch != null) {
            return ch.tryFlushChunkFromGenerator(buf, 0, count, markChannelItemFlushed)
        }
        val pipe = pipeOrNull
        if (pipe != null) {
            return pipe.tryWriteAvailable(buf, 0, count)
        }
        return 0
    }

    private fun tryFlushSavedTargetNoSuspend(): Boolean {
        val count = savedTargetPos
        if (count <= 0) return true
        val byteTarget = byteArrayTarget
        if (byteTarget != null) {
            savedTargetPos = 0
            savedTargetBuffer = byteTarget.appendAndAllocateNext(savedTargetBuffer, count, maxChunkSize)
            savedTargetSegment = EMPTY_SEGMENT
            savedTargetLimit = savedTargetBuffer.size
            return true
        }
        val out = outputTarget
        if (out != null) {
            savedTargetPos = 0
            out.write(savedTargetBuffer, 0, count)
            return true
        }
        val bufTarget = bufferTarget
        if (bufTarget != null) {
            savedTargetPos = 0
            bufTarget.put(savedTargetBuffer, 0, count)
            return true
        }
        val written = tryFlushAsyncChunkNoSuspend(savedTargetBuffer, count)
        if (written >= count) {
            savedTargetPos = 0
            return true
        }
        if (written > 0) {
            val rem = count - written
            System.arraycopy(savedTargetBuffer, written, savedTargetBuffer, 0, rem)
            savedTargetPos = rem
        }
        return false
    }

    @JvmSynthetic
    internal fun tryFlushBufferNoSuspend(): Boolean {
        if (canonicalSpoolDepth > 0) {
            val spool = canonicalSpool!!
            val grown = spool.growForWrite(pos)
            buffer = grown
            rawBufferSegment = spool.rawSegment()
            bufferLimit = grown.size
            return true
        }
        val count = pos
        if (count <= 0) return true
        if (hasSyncTarget) {
            flushBufferSync()
            return true
        }
        if (activeComplexKeyCaptures > 0) {
            return false
        }
        val written = tryFlushAsyncChunkNoSuspend(buffer, count)
        if (written >= count) {
            pos = 0
            return true
        }
        if (written > 0) {
            val rem = count - written
            System.arraycopy(buffer, written, buffer, 0, rem)
            pos = rem
        }
        return false
    }

    private suspend fun flushSavedTargetSuspend() {
        if (tryFlushSavedTargetNoSuspend()) return
        val count = savedTargetPos
        if (count <= 0) return
        savedTargetPos = 0
        return sink!!.invoke(savedTargetBuffer, 0, count)
    }

    private fun flushSavedTargetSync() {
        val count = savedTargetPos
        if (count <= 0) return
        savedTargetPos = 0
        val byteTarget = byteArrayTarget
        if (byteTarget != null) {
            savedTargetBuffer = byteTarget.appendAndAllocateNext(savedTargetBuffer, count, maxChunkSize)
            savedTargetSegment = EMPTY_SEGMENT
            savedTargetLimit = savedTargetBuffer.size
            return
        }
        val out = outputTarget
        if (out != null) {
            out.write(savedTargetBuffer, 0, count)
            return
        }
        val bufTarget = bufferTarget
        if (bufTarget != null) {
            bufTarget.put(savedTargetBuffer, 0, count)
            return
        }
        val written = tryFlushAsyncChunkNoSuspend(savedTargetBuffer, count)
        if (written >= count) return
        runBlocking { sink!!.invoke(savedTargetBuffer, written, count - written) }
    }

    private suspend fun flushBufferSuspend() {
        if (tryFlushBufferNoSuspend()) return
        val count = pos
        if (count <= 0) return
        if (activeComplexKeyCaptures > 0) {
            captureBufferToActiveComplexKeys(count)
        }
        pos = 0
        val written = if (activeComplexKeyCaptures > 0) tryFlushAsyncChunkNoSuspend(buffer, count) else 0
        if (written >= count) return
        return sink!!.invoke(buffer, written, count - written)
    }

    @JvmSynthetic
    internal fun flushBufferSync() {
        if (canonicalSpoolDepth > 0) {
            val spool = canonicalSpool!!
            val grown = spool.growForWrite(pos)
            buffer = grown
            rawBufferSegment = spool.rawSegment()
            bufferLimit = grown.size
            return
        }
        val count = pos
        if (count <= 0) return
        if (activeComplexKeyCaptures > 0) {
            captureBufferToActiveComplexKeys(count)
        }
        pos = 0
        val byteTarget = byteArrayTarget
        if (byteTarget != null) {
            buffer = byteTarget.appendAndAllocateNext(buffer, count, maxChunkSize)
            rawBufferSegment = EMPTY_SEGMENT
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
        val written = tryFlushAsyncChunkNoSuspend(buffer, count)
        if (written >= count) return
        runBlocking { sink!!.invoke(buffer, written, count - written) }
    }

    // --- Segmented chunk sink (zero intermediate byte copies on growth) ---

    private class SegmentedByteSink(
        val poolStandardChunks: Boolean = false,
    ) {
        private var chunks: Array<ByteArray?>? = null
        private var lengths: IntArray? = null
        private var chunkCount: Int = 0
        private var flushedTotal: Long = 0L
        private var sealedSnapshot: ByteArray? = null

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
            sealedSnapshot = null
        }

        fun sealAndRecycleIfPooled(
            tailBuffer: ByteArray,
            tailLength: Int,
        ) {
            val totalLong = flushedTotal + tailLength.toLong()
            if (totalLong > Int.MAX_VALUE.toLong()) {
                throw CborException("Encoded CBOR exceeds JVM ByteArray limit (${Int.MAX_VALUE} bytes)")
            }
            if (totalLong == 0L) {
                sealedSnapshot = EMPTY_BYTES
                if (poolStandardChunks) {
                    recycleAll(tailBuffer)
                }
                return
            }
            if (poolStandardChunks && totalLong <= MAX_POOLED_SEAL_BYTES.toLong()) {
                sealedSnapshot = toByteArrayAndRecycle(tailBuffer, tailLength)
                return
            }
            if (tailLength > 0) {
                appendChunk(tailBuffer, tailLength)
            } else if (poolStandardChunks) {
                releaseStandardChunkIfEligible(tailBuffer)
            }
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
            val sealed = sealedSnapshot
            if (sealed != null) {
                return if (sealed.isEmpty()) EMPTY_BYTES else sealed.copyOf()
            }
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

    /** Default constants and synchronous factory methods for [CborGenerator]. */
    public companion object {
        /** Minimum supported internal staging chunk size in bytes (`16`). */
        public const val MIN_CHUNK_SIZE: Int = 16

        /** Default initial byte-array capacity hint in bytes (`256`) for in-memory generators. */
        public const val DEFAULT_INITIAL_CAPACITY: Int = 256

        private val EMPTY_BYTES = ByteArray(0)
        private val EMPTY_SEGMENT: Any = MemorySegment.ofArray(EMPTY_BYTES)
        private val EMPTY_KV_STACK: Array<CborDataItem?> = arrayOfNulls(0)
        private val EMPTY_ENTRY_ITERATOR: Iterator<Map.Entry<CborDataItem, CborDataItem>> =
            emptyMap<CborDataItem, CborDataItem>().entries.iterator()
        private const val NARROW_SENTINEL: Long = -1L
        private const val MAX_POOLED_STANDARD_CHUNKS: Int = 256
        private const val MAX_POOLED_SEAL_BYTES: Int = MAX_POOLED_STANDARD_CHUNKS * CborBytePipe.DEFAULT_CHUNK_SIZE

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

        private const val DRAIN_DONE: Int = 0
        private const val DRAIN_NEED_FLUSH: Int = 1
        private const val DRAIN_ACTIVE_FLOW: Int = 2

        private const val PAYLOAD_NONE: Int = 0
        private const val PAYLOAD_BYTE_ARRAY: Int = 1
        private const val PAYLOAD_SEGMENT: Int = 2
        private const val PAYLOAD_MULTI_SLAB: Int = 3
        private const val PAYLOAD_UTF8: Int = 4

        private const val MAX_BI_CONSUMER_MAP_ENTRIES: Int = 4096

        private const val CURSOR_KIND_MASK: Int = 0x0f
        private const val CURSOR_KIND_ARRAY: Int = 1
        private const val CURSOR_KIND_MAP_ITER: Int = 2
        private const val CURSOR_KIND_MAP_PAIRS: Int = 3
        private const val CURSOR_KIND_CANONICAL_MAP: Int = 4
        private const val CURSOR_KIND_PENDING_ITEM: Int = 5
        private const val CURSOR_KIND_MAP_FLAT: Int = 6
        private const val CURSOR_KIND_MAP_KV: Int = 7
        private const val CURSOR_KIND_ARRAY_RAW: Int = 8
        private const val CURSOR_KIND_BYTE_CHUNKS: Int = 9
        private const val CURSOR_KIND_TEXT_CHUNKS: Int = 10
        private const val CURSOR_KIND_TAGGED_BODY: Int = 11
        private const val CURSOR_IN_MAP_KEY_BIT: Int = 0x10
        private const val CURSOR_WRITE_BREAK_BIT: Int = 0x20
        private const val CURSOR_PRESERVE_ORDER_BIT: Int = 0x40
        private const val CURSOR_DEFINITE_CHUNKS_BIT: Int = 0x80

        /**
         * Creates a single-threaded synchronous [CborGenerator] backed by a growable in-memory byte array.
         *
         * Retrieve the encoded CBOR bytes via [CborGenerator.toByteArray].
         *
         * @param config Encoder configuration applied to emitted CBOR items.
         * @param initialCapacity Initial staging buffer capacity hint in bytes.
         * @param chunkSize Maximum staging chunk size in bytes.
         * @return A synchronous in-memory [CborGenerator].
         * @throws IllegalArgumentException If [chunkSize] is smaller than [MIN_CHUNK_SIZE].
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
         *
         * @param config Encoder configuration applied to emitted CBOR items.
         * @param initialCapacity Initial staging buffer capacity hint in bytes.
         * @param chunkSize Maximum staging chunk size in bytes.
         * @return A synchronous in-memory [CborGenerator].
         * @throws IllegalArgumentException If [chunkSize] is smaller than [MIN_CHUNK_SIZE].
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
         *
         * Because [block] is non-suspending, invoke synchronous `*Blocking` writer methods (such as
         * [CborGenerator.writeStartArrayBlocking], [CborGenerator.writeLongBlocking], and
         * [CborGenerator.writeEndArrayBlocking]) inside [block].
         *
         * @param config Encoder configuration applied to emitted CBOR items.
         * @param initialCapacity Initial staging buffer capacity hint in bytes.
         * @param chunkSize Maximum staging chunk size in bytes.
         * @param block Non-suspending builder lambda writing CBOR events via `*Blocking` methods on the receiver.
         * @return Newly allocated [ByteArray] containing the encoded CBOR output.
         * @throws IllegalArgumentException If [chunkSize] is smaller than [MIN_CHUNK_SIZE].
         * @throws CborException If encoding fails or open scopes remain when [block] completes.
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
         *
         * @param output Destination output stream receiving encoded CBOR bytes.
         * @param config Encoder configuration applied to emitted CBOR items.
         * @param chunkSize Internal staging buffer size in bytes before flushing to [output].
         * @param closeOutputOnClose Whether closing the generator also closes [output].
         * @return A synchronous [CborGenerator] targeting [output].
         * @throws IllegalArgumentException If [chunkSize] is smaller than [MIN_CHUNK_SIZE].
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
         *
         * @param buffer Writable destination buffer receiving encoded CBOR bytes at its current `position`.
         * @param config Encoder configuration applied to emitted CBOR items.
         * @param chunkSize Internal staging buffer size in bytes before flushing to [buffer].
         * @return A synchronous [CborGenerator] targeting [buffer].
         * @throws IllegalArgumentException If [chunkSize] is smaller than [MIN_CHUNK_SIZE].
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
            channelOwner: CborChannel? = null,
            markChannelItemFlushed: Boolean = false,
            sink: suspend (ByteArray, Int, Int) -> Unit,
        ): CborGenerator =
            CborGenerator(
                config = config,
                maxChunkSize = chunkSize,
                initialBufferSize = chunkSize,
                pipeOrNull = pipeOrNull,
                sink = sink,
                pipeProvider = pipeProvider,
                deferBufferAllocation = deferBufferAllocation,
                channelOwner = channelOwner,
                markChannelItemFlushed = markChannelItemFlushed,
            )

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
                    chunkSize = CborBytePipe.DEFAULT_CHUNK_SIZE,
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
