package technology.westberg.kotlinx.cbor

import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborTag
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield
import java.lang.foreign.MemorySegment
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * A bounded streaming channel for CBOR bytes, tokens, and [CborDataItem]s.
 *
 * Raw byte writes (`write(ByteBuffer)` / `write(LongByteBuffer)`) advance caller cursors by the
 * exact byte count transferred and suspend when unread buffered bytes reach [bufferSize].
 * Item writes (`write(CborDataItem)`) stream bounded chunks via [CborGenerator] directly to active
 * consumers without waiting for missing [asByteBufferFlow] subscribers or filling unconsumed parser
 * storage during byte-only collection. Calling [close] delivers remaining buffered chunks and
 * completes all active item, token, and byte-stream collectors deterministically.
 *
 * @constructor Creates a new [CborChannel] with the specified buffer capacity and codec configurations.
 * @property bufferSize Maximum capacity in bytes of the backing [CborBytePipe].
 * @property decoderConfig Decoder configuration applied to [parser], [read], [readFull], [asTokenFlow], and [asCborDataItemFlow].
 * @property encoderConfig Encoder configuration applied to [generator] and `write(CborDataItem, LongByteBuffer?)`.
 * @throws IllegalArgumentException If [bufferSize] is not positive.
 */
public class CborChannel
    @JvmOverloads
    constructor(
        public val bufferSize: Long = DEFAULT_BUFFER_SIZE,
        public val decoderConfig: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        public val encoderConfig: CborEncoderConfig = CborEncoderConfig.DEFAULT,
    ) {
        init {
            require(bufferSize > 0L) { "Capacity must be positive" }
        }

        @Volatile
        private var lazyPipe: CborBytePipe? = null

        @Volatile
        private var lazyParser: CborParser? = null

        /**
         * Lazily allocated bounded [CborBytePipe] backing raw-byte and parser operations on this channel.
         */
        public val bytePipe: CborBytePipe
            get() = getOrCreateBytePipe()

        private val readerMutex = Mutex()
        private val writerMutex = Mutex()
        private val subscriberLock = Any()
        private val byteSubscribersList = ArrayList<ByteSubscriber>(2)

        @Volatile
        private var byteSubscribersSnapshot: Array<ByteSubscriber> = EMPTY_SUBSCRIBERS
        private val activeItemReaders = AtomicInteger(0)
        private val explicitParserAccessed = AtomicBoolean(false)

        private var channelGenerator: CborGenerator? = null
        private var currentItemFlushed = false

        @Volatile
        private var stagedGeneratorBytes = false

        @Volatile
        private var closed = false

        @Volatile
        private var abortCause: Throwable? = null

        @get:JvmSynthetic
        internal val readPos: Long
            get() = lazyPipe?.readPos ?: 0L

        @get:JvmSynthetic
        internal val writePos: Long
            get() = lazyPipe?.writePos ?: 0L

        @JvmSynthetic
        internal fun hasAllocatedBytePipe(): Boolean = lazyPipe != null

        @JvmSynthetic
        internal fun hasAllocatedParser(): Boolean = lazyParser != null

        @JvmSynthetic
        internal fun hasAllocatedGeneratorDefaultBuffer(): Boolean = channelGenerator?.hasAllocatedDefaultBuffer() == true

        /**
         * Returns the incremental [CborParser] bound to this channel's [bytePipe].
         *
         * @return The channel's lazily initialized [CborParser] configured with [decoderConfig].
         */
        public fun parser(): CborParser {
            explicitParserAccessed.set(true)
            val parser = getOrCreateParser()
            if (stagedGeneratorBytes && writerMutex.tryLock()) {
                try {
                    tryFlushStagedGeneratorSliceLocked()
                } finally {
                    writerMutex.unlock()
                }
            }
            return parser
        }

        /**
         * Creates an incremental [CborGenerator] that flushes bounded CBOR chunks directly to active consumers of this channel.
         *
         * @param chunkSize Internal staging buffer size in bytes before flushing chunks to this channel.
         * @return A new [CborGenerator] configured with [encoderConfig].
         * @throws IllegalArgumentException If [chunkSize] is smaller than [CborGenerator.MIN_CHUNK_SIZE].
         */
        @JvmOverloads
        public fun generator(
            chunkSize: Int = defaultGeneratorChunkSize(),
        ): CborGenerator =
            CborGenerator.createChannelGenerator(
                config = encoderConfig,
                chunkSize = chunkSize,
                pipeProvider = { lazyPipe },
                channelOwner = this,
                markChannelItemFlushed = false,
                sink = { bytes, offset, length -> publishGeneratedChunk(bytes, offset, length) },
            )

        /**
         * Streams sequential [CborTokenType] events decoded from this channel until [close] and EOF.
         *
         * @return A [Flow] emitting each decoded [CborTokenType] until clean stream completion.
         */
        public fun asTokenFlow(): Flow<CborTokenType> =
            flow {
                activeItemReaders.incrementAndGet()
                try {
                    val parser = getOrCreateParser()
                    while (true) {
                        if (stagedGeneratorBytes) {
                            flushStagedGeneratorSliceBeforeRead()
                        }
                        val tok = readerMutex.withLock { parser.nextToken() } ?: break
                        emit(tok)
                    }
                } finally {
                    activeItemReaders.decrementAndGet()
                }
            }

        /**
         * Returns a [Flow] that streams decoded root [CborDataItem]s from this channel until [close] and EOF.
         *
         * Declared `suspend` for coroutine API consistency; collection itself drives incremental reading from the channel.
         *
         * @return A [Flow] emitting each decoded root [CborDataItem] until clean stream completion.
         */
        public suspend fun asCborDataItemFlow(): Flow<CborDataItem> =
            flow {
                activeItemReaders.incrementAndGet()
                try {
                    val parser = getOrCreateParser()
                    while (true) {
                        if (stagedGeneratorBytes) {
                            flushStagedGeneratorSliceBeforeRead()
                        }
                        val item =
                            readerMutex.withLock {
                                parser.readRootWithPendingTag(null)
                            } ?: break
                        emit(item)
                    }
                } finally {
                    activeItemReaders.decrementAndGet()
                }
            }

        /**
         * Subscribes to bounded [LongByteBuffer] chunks published to this channel after collection starts.
         *
         * Uses hot-subscription semantics: bytes written before a collector subscribes are not replayed.
         * Completes cleanly once [close] is called and all queued post-subscription chunks are delivered.
         * If the channel was already aborted before subscription begins (or is aborted during collection),
         * immediately rethrows the abort cause.
         *
         * @return A [Flow] emitting post-subscription [LongByteBuffer] chunks until channel closure.
         */
        public fun asByteBufferFlow(): Flow<LongByteBuffer> =
            flow {
                val sub = ByteSubscriber(coalesceCap = defaultGeneratorChunkSize())
                val alreadyClosed =
                    synchronized(subscriberLock) {
                        if (closed) {
                            true
                        } else {
                            byteSubscribersList.add(sub)
                            byteSubscribersSnapshot = byteSubscribersList.toTypedArray()
                            false
                        }
                    }
                if (alreadyClosed) {
                    sub.close(abortCause)
                    if (abortCause != null) {
                        throw abortCause!!
                    }
                    return@flow
                }
                try {
                    while (true) {
                        val chunk = sub.receiveNext(this@CborChannel) ?: break
                        emit(chunk)
                    }
                } finally {
                    synchronized(subscriberLock) {
                        if (byteSubscribersList.remove(sub)) {
                            byteSubscribersSnapshot =
                                if (byteSubscribersList.isEmpty()) {
                                    EMPTY_SUBSCRIBERS
                                } else {
                                    byteSubscribersList.toTypedArray()
                                }
                        }
                    }
                    sub.close(null)
                }
            }

        /**
         * Reads the next root [CborDataItem] from this channel, suspending until bytes arrive.
         *
         * Throws [CborException] at EOF or on malformed or truncated input.
         *
         * @param tag Optional enclosing [CborTag] chain to attach to the decoded root item.
         * @return The decoded root [CborDataItem].
         * @throws CborException If EOF is reached before an item starts or if decoding fails under [decoderConfig].
         */
        @Throws(CborException::class)
        public suspend fun read(tag: CborTag? = null): CborDataItem {
            activeItemReaders.incrementAndGet()
            try {
                if (stagedGeneratorBytes) {
                    flushStagedGeneratorSliceBeforeRead()
                }
                val parser = getOrCreateParser()
                val pipe = getOrCreateBytePipe()
                return readerMutex.withLock {
                    parser.readRootWithPendingTag(tag) ?: run {
                        val eofOffset = parser.streamOffset
                        val unread = pipe.unreadBytes
                        throw CborException(
                            message = "End of CBOR input at offset $eofOffset (unread=$unread, capacity=${pipe.capacity})",
                            offset = eofOffset,
                            containerPath = "$",
                        )
                    }
                }
            } finally {
                activeItemReaders.decrementAndGet()
            }
        }

        /**
         * Reads a single root [CborDataItem] from this channel and verifies clean stream exhaustion.
         *
         * Aborts [bytePipe] and active byte subscribers on failure to wake blocked writers and throws
         * [CborException] on EOF, parse errors, or trailing bytes after the root item.
         *
         * @param tag Optional enclosing [CborTag] chain to attach to the decoded root item.
         * @return The decoded root [CborDataItem].
         * @throws CborException If EOF is reached, decoding fails under [decoderConfig], or trailing bytes remain.
         */
        @Throws(CborException::class)
        public suspend fun readFull(tag: CborTag? = null): CborDataItem {
            activeItemReaders.incrementAndGet()
            try {
                if (stagedGeneratorBytes) {
                    flushStagedGeneratorSliceBeforeRead()
                }
                val parser = getOrCreateParser()
                return readerMutex.withLock {
                    try {
                        parser.readRootFullWithPendingTag(tag)
                    } catch (e: Throwable) {
                        abortChannel(e)
                        throw e
                    }
                }
            } finally {
                activeItemReaders.decrementAndGet()
            }
        }

        /**
         * Skips up to [maxBytes] bytes from this channel's stream cursor, suspending across chunk refills until satisfied or EOF.
         *
         * Serializes with other read operations using the channel's internal reader synchronization.
         *
         * @param maxBytes Maximum number of bytes to skip.
         * @return Exact number of bytes skipped before reaching [maxBytes] or EOF.
         * @throws IllegalArgumentException If [maxBytes] is negative.
         */
        public suspend fun skipBytes(maxBytes: Long): Long {
            require(maxBytes >= 0L) { "maxBytes must be non-negative, got $maxBytes" }
            activeItemReaders.incrementAndGet()
            try {
                if (stagedGeneratorBytes) {
                    flushStagedGeneratorSliceBeforeRead()
                }
                val parser = getOrCreateParser()
                return readerMutex.withLock {
                    parser.skipBytes(maxBytes)
                }
            } finally {
                activeItemReaders.decrementAndGet()
            }
        }

        /**
         * Discards all unread bytes currently buffered in this channel and clears partial parser framing state.
         *
         * Coordinates with active writers and readers using the channel's internal writer and reader synchronization
         * while preserving zero-copy slice guards for previously materialized items.
         */
        public suspend fun clear() {
            val cleanedBeforePipeClear =
                if (writerMutex.tryLock()) {
                    try {
                        stagedGeneratorBytes = false
                        channelGenerator?.resetStateForChannelReuse(0)
                    } finally {
                        writerMutex.unlock()
                    }
                    true
                } else {
                    false
                }
            readerMutex.withLock {
                lazyPipe?.clear()
                lazyParser?.clearBufferedState()
            }
            if (!cleanedBeforePipeClear) {
                writerMutex.withLock {
                    stagedGeneratorBytes = false
                    channelGenerator?.resetStateForChannelReuse(0)
                }
            }
        }

        /**
         * Clears buffered bytes, resets parser framing and stream offsets to zero, and reopens this channel if previously closed.
         *
         * Coordinates with active writers and readers using the channel's internal writer and reader synchronization.
         */
        public suspend fun reset() {
            writerMutex.withLock {
                stagedGeneratorBytes = false
                channelGenerator?.resetStateForChannelReuse(0)
            }
            readerMutex.withLock {
                synchronized(subscriberLock) {
                    closed = false
                    abortCause = null
                    lazyPipe?.reset()
                }
                lazyParser?.reset()
            }
        }

        private fun abortChannel(cause: Throwable) {
            val subscribersToClose: Array<ByteSubscriber>
            synchronized(subscriberLock) {
                closed = true
                if (abortCause == null) {
                    abortCause = cause
                }
                stagedGeneratorBytes = false
                lazyPipe?.abort(cause)
                subscribersToClose = byteSubscribersSnapshot
                byteSubscribersList.clear()
                byteSubscribersSnapshot = EMPTY_SUBSCRIBERS
            }
            for (sub in subscribersToClose) {
                sub.close(cause)
            }
        }

        /**
         * Marks end of input, delivers remaining buffered chunks, and completes all active readers and
         * [asByteBufferFlow] collectors.
         */
        public suspend fun close() {
            writerMutex.withLock {
                val gen = channelGenerator
                if (gen != null) {
                    if (stagedGeneratorBytes && !closed) {
                        stagedGeneratorBytes = false
                        gen.flush()
                    }
                    stagedGeneratorBytes = false
                    gen.resetStateForChannelReuse(0)
                }
            }
            val subscribersToClose: Array<ByteSubscriber>
            synchronized(subscriberLock) {
                closed = true
                lazyPipe?.close()
                subscribersToClose = byteSubscribersSnapshot
                byteSubscribersList.clear()
                byteSubscribersSnapshot = EMPTY_SUBSCRIBERS
            }
            for (sub in subscribersToClose) {
                sub.close(null)
            }
        }

        /**
         * Writes all remaining bytes of [cbor] into this channel in bounded chunks.
         *
         * Advances `cbor.position()` by the exact byte count transferred and suspends while the pipe is full.
         *
         * @param cbor Buffer supplying raw CBOR wire bytes.
         * @throws CborException If this channel was aborted with a [CborException] cause.
         * @throws IllegalStateException If this channel is closed.
         */
        public suspend fun write(cbor: LongByteBuffer) {
            ensureOpen()
            writerMutex.withLock {
                ensureOpen()
                if (stagedGeneratorBytes) {
                    flushStagedGeneratorBytesLocked()
                }
                if (!cbor.hasRemaining()) {
                    publishEmptyChunkToByteSubscribers()
                    return
                }
                while (cbor.hasRemaining()) {
                    ensureOpen()
                    val subs = byteSubscribersSnapshot
                    val hasItemConsumer = activeItemReaders.get() > 0 || explicitParserAccessed.get()
                    when {
                        subs.isNotEmpty() && !hasItemConsumer -> {
                            val chunkLen = minOf(cbor.remaining(), defaultGeneratorChunkSize().toLong()).toInt()
                            val posBefore = cbor.position()
                            val copy = cbor.copyRange(posBefore, chunkLen)
                            cbor.position(posBefore + chunkLen.toLong())
                            publishToByteSubscribers(subs, copy, 0, copy.size, allowCoalesce = false)
                            if (abortCause != null) {
                                ensureOpen()
                            }
                        }
                        subs.isEmpty() -> {
                            getOrCreateBytePipe().writeAvailable(cbor)
                        }
                        else -> {
                            val pipe = getOrCreateBytePipe()
                            val stepMax = minOf(cbor.remaining(), CborBytePipe.DEFAULT_CHUNK_SIZE.toLong())
                            val posBefore = cbor.position()
                            val limitBefore = cbor.limit()
                            cbor.limit(posBefore + stepMax)
                            val written: Long
                            try {
                                written = pipe.writeAvailable(cbor)
                            } finally {
                                cbor.limit(limitBefore)
                            }
                            if (written > 0L) {
                                val copy = cbor.copyRange(posBefore, written.toInt())
                                publishToByteSubscribers(subs, copy, 0, copy.size, allowCoalesce = false)
                                if (abortCause != null) {
                                    ensureOpen()
                                }
                            }
                        }
                    }
                }
            }
        }

        /**
         * Writes all remaining bytes of [cbor] into this channel in bounded chunks.
         *
         * Advances `cbor.position()` by the exact byte count transferred and suspends while the pipe is full.
         *
         * @param cbor Buffer supplying raw CBOR wire bytes.
         * @throws CborException If this channel was aborted with a [CborException] cause.
         * @throws IllegalStateException If this channel is closed.
         */
        public suspend fun write(cbor: ByteBuffer) {
            ensureOpen()
            writerMutex.withLock {
                ensureOpen()
                if (stagedGeneratorBytes) {
                    flushStagedGeneratorBytesLocked()
                }
                if (!cbor.hasRemaining()) {
                    publishEmptyChunkToByteSubscribers()
                    return
                }
                while (cbor.hasRemaining()) {
                    ensureOpen()
                    val subs = byteSubscribersSnapshot
                    val hasItemConsumer = activeItemReaders.get() > 0 || explicitParserAccessed.get()
                    when {
                        subs.isNotEmpty() && !hasItemConsumer -> {
                            val chunkLen = minOf(cbor.remaining(), defaultGeneratorChunkSize())
                            val copy = ByteArray(chunkLen)
                            cbor.get(copy)
                            publishToByteSubscribers(subs, copy, 0, copy.size, allowCoalesce = false)
                            if (abortCause != null) {
                                ensureOpen()
                            }
                        }
                        subs.isEmpty() -> {
                            getOrCreateBytePipe().writeAvailable(cbor)
                        }
                        else -> {
                            val pipe = getOrCreateBytePipe()
                            val stepMax = minOf(cbor.remaining(), CborBytePipe.DEFAULT_CHUNK_SIZE)
                            val dup = cbor.duplicate().apply { limit(position() + stepMax) }
                            val posBefore = cbor.position()
                            val limitBefore = cbor.limit()
                            cbor.limit(posBefore + stepMax)
                            val written: Int
                            try {
                                written = pipe.writeAvailable(cbor)
                            } finally {
                                cbor.limit(limitBefore)
                            }
                            if (written > 0) {
                                dup.limit(dup.position() + written)
                                val copy = ByteArray(written)
                                dup.get(copy)
                                publishToByteSubscribers(subs, copy, 0, copy.size, allowCoalesce = false)
                                if (abortCause != null) {
                                    ensureOpen()
                                }
                            }
                        }
                    }
                }
            }
        }

        /**
         * Incrementally encodes [dataItem] in bounded chunks and flushes directly to active consumers.
         *
         * Avoids waiting for missing [asByteBufferFlow] subscribers or filling unconsumed parser storage during
         * byte-only collection. When [buffer] is non-null, it is reused as internal staging scratch space without
         * updating its cursor (`position`, `limit`, or `mark`) only if it is a full, un-sliced, heap-backed writable
         * [LongByteBuffer] with `capacity() >= CborGenerator.MIN_CHUNK_SIZE`; otherwise an internal staging array is used.
         *
         * @param dataItem CBOR data item to encode according to [encoderConfig].
         * @param buffer Optional full, un-sliced, heap-backed writable scratch [LongByteBuffer] (`capacity >= CborGenerator.MIN_CHUNK_SIZE`).
         * @throws CborException If encoding [dataItem] fails or this channel was aborted with a [CborException] cause.
         * @throws IllegalStateException If this channel is closed.
         */
        @Throws(CborException::class)
        public suspend fun write(
            dataItem: CborDataItem,
            buffer: LongByteBuffer? = null,
        ) {
            if (buffer == null && writerMutex.tryLock()) {
                var handoffFlush = false
                var handoffSlow = false
                var posBefore = 0
                var bytesWrittenBefore = 0L
                try {
                    ensureOpen()
                    val gen = channelGenerator ?: getOrCreateChannelGeneratorLocked()
                    val wasStaged = stagedGeneratorBytes
                    stagedGeneratorBytes = false
                    if (!wasStaged && gen.bufferedBytes > 0) {
                        gen.resetStateForChannelReuse(0)
                    }
                    if (!gen.isDefaultBufferBound()) {
                        gen.bindChannelStagingBuffer(null, 0)
                    }
                    posBefore = gen.bufferedBytes
                    bytesWrittenBefore = gen.bytesWritten
                    val wroteNoFlush =
                        try {
                            gen.tryWriteChannelRootItemNoFlush(dataItem)
                        } catch (t: Throwable) {
                            gen.resetStateForChannelReuse(keepStagedPos = posBefore, keepBytesWritten = bytesWrittenBefore)
                            stagedGeneratorBytes = posBefore > 0
                            throw t
                        }
                    if (wroteNoFlush) {
                        stagedGeneratorBytes = true
                        if (canKeepBytesStaged()) {
                            return
                        }
                        stagedGeneratorBytes = false
                        if (gen.tryFlushBufferNoSuspend()) {
                            return
                        }
                        handoffFlush = true
                    } else {
                        handoffSlow = true
                    }
                } finally {
                    if (!handoffFlush && !handoffSlow) {
                        writerMutex.unlock()
                    }
                }
                if (handoffFlush) {
                    return flushOwnedLockAfterSyncWrite()
                }
                return writeOwnedLockSlow(
                    dataItem = dataItem,
                    buffer = null,
                    preserveBufferBytes = true,
                    hasPreCapturedRollback = true,
                    initialPosBeforeItem = posBefore,
                    initialBytesWrittenBeforeItem = bytesWrittenBefore,
                )
            }
            ensureOpen()
            return writeAcquireLockSlow(dataItem, buffer)
        }

        private suspend fun flushOwnedLockAfterSyncWrite() {
            try {
                val gen = channelGenerator ?: return
                stagedGeneratorBytes = false
                if (gen.bufferedBytes > 0) {
                    gen.flush()
                }
            } catch (t: Throwable) {
                stagedGeneratorBytes = false
                channelGenerator?.resetStateForChannelReuse(keepStagedPos = 0)
                throw t
            } finally {
                writerMutex.unlock()
            }
        }

        private suspend fun writeAcquireLockSlow(
            dataItem: CborDataItem,
            buffer: LongByteBuffer?,
        ) {
            writerMutex.lock()
            writeOwnedLockSlow(dataItem, buffer, preserveBufferBytes = false)
        }

        private suspend fun writeOwnedLockSlow(
            dataItem: CborDataItem,
            buffer: LongByteBuffer?,
            preserveBufferBytes: Boolean,
            hasPreCapturedRollback: Boolean = false,
            initialPosBeforeItem: Int = 0,
            initialBytesWrittenBeforeItem: Long = 0L,
        ) {
            try {
                ensureOpen()
                val gen = getOrCreateChannelGeneratorLocked()
                val hadValidStaged = preserveBufferBytes || stagedGeneratorBytes
                stagedGeneratorBytes = false
                if (!hadValidStaged && (gen.bufferedBytes > 0 || gen.hasPendingChannelCursor())) {
                    gen.resetStateForChannelReuse(0)
                }
                val callerArray =
                    if (buffer != null && buffer.capacity() >= CborGenerator.MIN_CHUNK_SIZE.toLong()) {
                        buffer.writableHeapArrayOrNull()
                    } else {
                        null
                    }
                val usingCallerBuffer = callerArray != null && callerArray.size >= CborGenerator.MIN_CHUNK_SIZE
                if (usingCallerBuffer) {
                    if (hadValidStaged && gen.bufferedBytes > 0) {
                        gen.flush()
                    }
                    gen.bindChannelStagingBuffer(callerArray, callerArray.size)
                } else {
                    if (!gen.isDefaultBufferBound()) {
                        gen.bindChannelStagingBuffer(null, 0)
                    }
                }

                val posBeforeItem = if (hasPreCapturedRollback) initialPosBeforeItem else gen.bufferedBytes
                val bytesWrittenBeforeItem = if (hasPreCapturedRollback) initialBytesWrittenBeforeItem else gen.bytesWritten
                currentItemFlushed = false
                try {
                    gen.writeChannelRootItem(dataItem)
                    if (usingCallerBuffer) {
                        stagedGeneratorBytes = false
                        gen.flush()
                    } else if (gen.bufferedBytes > 0) {
                        // Dekker StoreLoad order: publish stagedGeneratorBytes = true before checking consumers
                        stagedGeneratorBytes = true
                        if (!canKeepBytesStaged()) {
                            stagedGeneratorBytes = false
                            if (!gen.tryFlushBufferNoSuspend()) {
                                gen.flush()
                            }
                        }
                    } else {
                        stagedGeneratorBytes = false
                    }
                } catch (t: Throwable) {
                    if (usingCallerBuffer || currentItemFlushed) {
                        stagedGeneratorBytes = false
                        gen.resetStateForChannelReuse(keepStagedPos = 0)
                    } else {
                        gen.resetStateForChannelReuse(
                            keepStagedPos = posBeforeItem,
                            keepBytesWritten = bytesWrittenBeforeItem,
                        )
                        stagedGeneratorBytes = posBeforeItem > 0
                    }
                    throw t
                } finally {
                    if (usingCallerBuffer) {
                        gen.detachCallerStagingBuffer()
                    }
                }
            } finally {
                writerMutex.unlock()
            }
        }

        private fun getOrCreateChannelGeneratorLocked(): CborGenerator {
            channelGenerator?.let { return it }
            return CborGenerator
                .createChannelGenerator(
                    config = encoderConfig,
                    chunkSize = defaultGeneratorChunkSize(),
                    pipeProvider = { lazyPipe },
                    deferBufferAllocation = true,
                    channelOwner = this,
                    markChannelItemFlushed = true,
                    sink = { bytes, offset, length ->
                        currentItemFlushed = true
                        publishGeneratedChunk(bytes, offset, length)
                    },
                ).also { channelGenerator = it }
        }

        @JvmSynthetic
        internal fun tryFlushChunkFromGenerator(
            bytes: ByteArray,
            offset: Int,
            length: Int,
            markInternalItemFlushed: Boolean,
        ): Int {
            if (length <= 0) return 0
            ensureOpen()
            val subs = byteSubscribersSnapshot
            val hasItemConsumer = activeItemReaders.get() > 0 || explicitParserAccessed.get()
            return when {
                subs.isNotEmpty() && !hasItemConsumer -> {
                    if (subs.size == 1 && subs[0].trySendNoSuspend(bytes, offset, length, allowCoalesce = true)) {
                        if (markInternalItemFlushed) {
                            currentItemFlushed = true
                        }
                        length
                    } else {
                        0
                    }
                }
                subs.isEmpty() -> {
                    val written = getOrCreateBytePipe().tryWriteAvailable(bytes, offset, length)
                    if (written > 0 && markInternalItemFlushed) {
                        currentItemFlushed = true
                    }
                    written
                }
                else -> 0
            }
        }

        private fun canKeepBytesStaged(): Boolean {
            if (closed || activeItemReaders.get() > 0 || explicitParserAccessed.get()) {
                return false
            }
            val subs = byteSubscribersSnapshot
            val n = subs.size
            if (n == 0) {
                return false
            }
            for (i in 0 until n) {
                if (!subs[i].hasQueuedChunks()) {
                    return false
                }
            }
            return !closed && activeItemReaders.get() == 0 && !explicitParserAccessed.get()
        }

        private fun hasStagedGeneratorBytes(): Boolean = stagedGeneratorBytes

        private suspend fun flushStagedGeneratorSliceBeforeRead() {
            while (stagedGeneratorBytes) {
                if (writerMutex.tryLock()) {
                    try {
                        tryFlushStagedGeneratorSliceLocked()
                    } finally {
                        writerMutex.unlock()
                    }
                    return
                }
                if (stagedGeneratorBytes) {
                    yield()
                }
            }
        }

        private fun tryFlushStagedGeneratorSliceLocked() {
            val gen =
                channelGenerator ?: run {
                    stagedGeneratorBytes = false
                    return
                }
            val count = gen.bufferedBytes
            if (!stagedGeneratorBytes || count <= 0 || closed) {
                stagedGeneratorBytes = false
                if (closed) {
                    gen.resetStateForChannelReuse(keepStagedPos = 0)
                }
                return
            }
            val pipe = getOrCreateBytePipe()
            if (pipe.isClosed) {
                stagedGeneratorBytes = false
                gen.resetStateForChannelReuse(keepStagedPos = 0)
                return
            }
            val buf = gen.stagedBufferArray()
            val written =
                try {
                    pipe.tryWriteAvailable(buf, 0, count)
                } catch (_: Throwable) {
                    stagedGeneratorBytes = false
                    gen.resetStateForChannelReuse(keepStagedPos = 0)
                    return
                }
            if (written > 0) {
                val subs = byteSubscribersSnapshot
                for (i in subs.indices) {
                    subs[i].enqueueStagedNoSuspend(buf, 0, written)
                }
                gen.consumeStagedBytes(written)
            }
            stagedGeneratorBytes = !closed && gen.bufferedBytes > 0
        }

        private suspend fun flushStagedGeneratorBytes() {
            while (stagedGeneratorBytes) {
                var waitOnPipe: CborBytePipe? = null
                if (writerMutex.tryLock()) {
                    try {
                        val hasItemConsumer = activeItemReaders.get() > 0 || explicitParserAccessed.get()
                        if (!hasItemConsumer) {
                            flushStagedGeneratorBytesLocked()
                            return
                        }
                        tryFlushStagedGeneratorSliceLocked()
                        if (!stagedGeneratorBytes) {
                            return
                        }
                        val pipe = getOrCreateBytePipe()
                        if (pipe.availableSpace == 0L && !closed && !pipe.isClosed) {
                            waitOnPipe = pipe
                        }
                    } finally {
                        writerMutex.unlock()
                    }
                    if (waitOnPipe != null) {
                        waitOnPipe.awaitWritableOrClosed()
                    }
                } else if (stagedGeneratorBytes) {
                    yield()
                }
            }
        }

        private suspend fun flushStagedGeneratorBytesLocked() {
            val gen =
                channelGenerator ?: run {
                    stagedGeneratorBytes = false
                    return
                }
            if (stagedGeneratorBytes && gen.bufferedBytes > 0 && !closed) {
                stagedGeneratorBytes = false
                try {
                    gen.flush()
                } catch (t: Throwable) {
                    stagedGeneratorBytes = false
                    gen.resetStateForChannelReuse(keepStagedPos = 0)
                    throw t
                }
            } else {
                stagedGeneratorBytes = false
            }
        }

        private suspend fun publishGeneratedChunk(
            bytes: ByteArray,
            offset: Int,
            length: Int,
        ) {
            if (length <= 0) return
            ensureOpen()
            val subs = byteSubscribersSnapshot
            val hasItemConsumer = activeItemReaders.get() > 0 || explicitParserAccessed.get()
            when {
                subs.isNotEmpty() && !hasItemConsumer -> {
                    // Byte-only collection: flush directly to byte-stream subscribers without filling parser storage
                    publishToByteSubscribers(subs, bytes, offset, length, allowCoalesce = true)
                }
                subs.isEmpty() -> {
                    // Item/token consumption (or buffered ahead of item read): flush directly to bounded bytePipe
                    getOrCreateBytePipe().write(bytes, offset, length)
                }
                else -> {
                    // Both byte subscribers and item readers active
                    publishToByteSubscribers(subs, bytes, offset, length, allowCoalesce = true)
                    getOrCreateBytePipe().write(bytes, offset, length)
                }
            }
        }

        private suspend fun publishEmptyChunkToByteSubscribers() {
            val subs = byteSubscribersSnapshot
            if (subs.isEmpty()) return
            for (i in subs.indices) {
                subs[i].send(EMPTY_CHUNK_BYTES, 0, 0, allowCoalesce = false)
            }
        }

        private suspend fun publishToByteSubscribers(
            subs: Array<ByteSubscriber>,
            bytes: ByteArray,
            offset: Int,
            length: Int,
            allowCoalesce: Boolean,
        ) {
            for (i in subs.indices) {
                subs[i].send(bytes, offset, length, allowCoalesce = allowCoalesce)
            }
        }

        private fun getOrCreateBytePipe(): CborBytePipe {
            lazyPipe?.let { return it }
            return synchronized(subscriberLock) {
                lazyPipe ?: CborBytePipe(bufferSize).also { pipe ->
                    pipe.beforeAwaitReadable = { flushStagedGeneratorSliceBeforeRead() }
                    val cause = abortCause
                    if (cause != null) {
                        pipe.abort(cause)
                    } else if (closed) {
                        pipe.close()
                    }
                    lazyPipe = pipe
                }
            }
        }

        private fun getOrCreateParser(): CborParser {
            lazyParser?.let { return it }
            val pipe = getOrCreateBytePipe()
            return synchronized(subscriberLock) {
                lazyParser ?: CborParser(pipe, decoderConfig).also { lazyParser = it }
            }
        }

        private fun defaultGeneratorChunkSize(): Int =
            minOf(bufferSize, CborBytePipe.DEFAULT_CHUNK_SIZE.toLong())
                .toInt()
                .coerceAtLeast(CborGenerator.MIN_CHUNK_SIZE)

        private fun ensureOpen() {
            val pipe = lazyPipe
            if (pipe != null) {
                pipe.ensureOpenForWrite()
            } else {
                abortCause?.let { throw it }
            }
            check(!closed) { "Channel is closed" }
        }

        private class QueuedChunk(
            var bytes: ByteArray,
            var size: Int,
            var coalescable: Boolean,
        ) {
            fun toLongByteBuffer(): LongByteBuffer =
                LongByteBuffer(
                    mark = -1L,
                    position = 0L,
                    limit = size.toLong(),
                    capacity = bytes.size.toLong(),
                    memorySegment = MemorySegment.ofArray(bytes),
                )
        }

        private class PendingSender(
            val chunk: QueuedChunk,
            val cont: CancellableContinuation<Unit>,
        )

        private class ByteSubscriber(
            private val coalesceCap: Int,
        ) {
            private val lock = Any()
            private val queue = ArrayDeque<QueuedChunk>(BYTE_SUBSCRIBER_QUEUE_CAPACITY)
            private val pendingSenders = ArrayDeque<PendingSender>()
            private var receiverCont: CancellableContinuation<LongByteBuffer?>? = null
            private var closed = false
            private var closeCause: Throwable? = null

            @Volatile
            private var hasQueuedState = false

            private fun refreshQueuedStateLocked() {
                hasQueuedState = !closed && queue.isNotEmpty() && receiverCont == null
            }

            fun hasQueuedChunks(): Boolean = hasQueuedState

            @JvmSynthetic
            fun enqueueStagedNoSuspend(
                src: ByteArray,
                offset: Int,
                length: Int,
            ) {
                if (length <= 0) return
                var wakeReceiver: CancellableContinuation<LongByteBuffer?>? = null
                var directBuf: LongByteBuffer? = null
                synchronized(lock) {
                    if (closed) return
                    val waiting = receiverCont
                    if (waiting != null) {
                        receiverCont = null
                        wakeReceiver = waiting
                        val copy = src.copyOfRange(offset, offset + length)
                        directBuf = LongByteBuffer.wrap(copy)
                        refreshQueuedStateLocked()
                    } else {
                        if (queue.isNotEmpty()) {
                            val tail = queue.last()
                            if (tail.coalescable && tail.size + length <= coalesceCap) {
                                if (tail.bytes.size < coalesceCap) {
                                    tail.bytes = tail.bytes.copyOf(coalesceCap)
                                }
                                src.copyInto(tail.bytes, tail.size, offset, offset + length)
                                tail.size += length
                                if (tail.size >= coalesceCap) {
                                    tail.coalescable = false
                                }
                                return
                            }
                        }
                        val copy = src.copyOfRange(offset, offset + length)
                        queue.addLast(QueuedChunk(copy, length, coalescable = length < coalesceCap))
                        refreshQueuedStateLocked()
                        return
                    }
                }
                wakeReceiver?.resume(directBuf)
            }

            fun trySendNoSuspend(
                src: ByteArray,
                offset: Int,
                length: Int,
                allowCoalesce: Boolean,
            ): Boolean {
                var wakeReceiver: CancellableContinuation<LongByteBuffer?>? = null
                var directBuf: LongByteBuffer? = null
                synchronized(lock) {
                    if (closed) return true
                    val waiting = receiverCont
                    if (waiting != null) {
                        receiverCont = null
                        wakeReceiver = waiting
                        val copy = if (length == 0) EMPTY_CHUNK_BYTES else src.copyOfRange(offset, offset + length)
                        directBuf = LongByteBuffer.wrap(copy)
                        refreshQueuedStateLocked()
                    } else if (allowCoalesce && length > 0 && queue.isNotEmpty()) {
                        val tail = queue.last()
                        if (tail.coalescable && tail.size + length <= coalesceCap) {
                            if (tail.bytes.size < coalesceCap) {
                                tail.bytes = tail.bytes.copyOf(coalesceCap)
                            }
                            src.copyInto(tail.bytes, tail.size, offset, offset + length)
                            tail.size += length
                            if (tail.size >= coalesceCap) {
                                tail.coalescable = false
                            }
                            return true
                        }
                        if (queue.size >= BYTE_SUBSCRIBER_QUEUE_CAPACITY) {
                            return false
                        }
                        val copy = src.copyOfRange(offset, offset + length)
                        queue.addLast(QueuedChunk(copy, length, coalescable = length < coalesceCap))
                        refreshQueuedStateLocked()
                        return true
                    } else {
                        if (queue.size >= BYTE_SUBSCRIBER_QUEUE_CAPACITY) {
                            return false
                        }
                        val copy = if (length == 0) EMPTY_CHUNK_BYTES else src.copyOfRange(offset, offset + length)
                        queue.addLast(
                            QueuedChunk(copy, length, coalescable = allowCoalesce && length > 0 && length < coalesceCap),
                        )
                        refreshQueuedStateLocked()
                        return true
                    }
                }
                wakeReceiver?.resume(directBuf)
                return true
            }

            suspend fun send(
                src: ByteArray,
                offset: Int,
                length: Int,
                allowCoalesce: Boolean,
            ) {
                var wakeReceiver: CancellableContinuation<LongByteBuffer?>? = null
                var directBuf: LongByteBuffer? = null
                var needSuspendChunk: QueuedChunk? = null

                synchronized(lock) {
                    if (closed) return
                    val waiting = receiverCont
                    if (waiting != null) {
                        receiverCont = null
                        wakeReceiver = waiting
                        val copy = if (length == 0) EMPTY_CHUNK_BYTES else src.copyOfRange(offset, offset + length)
                        directBuf = LongByteBuffer.wrap(copy)
                    } else if (allowCoalesce && length > 0 && queue.isNotEmpty()) {
                        val tail = queue.last()
                        if (tail.coalescable && tail.size + length <= coalesceCap) {
                            if (tail.bytes.size < coalesceCap) {
                                tail.bytes = tail.bytes.copyOf(coalesceCap)
                            }
                            src.copyInto(tail.bytes, tail.size, offset, offset + length)
                            tail.size += length
                            if (tail.size >= coalesceCap) {
                                tail.coalescable = false
                            }
                            return
                        }
                        val copy = src.copyOfRange(offset, offset + length)
                        val chunk = QueuedChunk(copy, length, coalescable = length < coalesceCap)
                        if (queue.size < BYTE_SUBSCRIBER_QUEUE_CAPACITY) {
                            queue.addLast(chunk)
                            refreshQueuedStateLocked()
                            return
                        }
                        needSuspendChunk = chunk
                    } else {
                        val copy = if (length == 0) EMPTY_CHUNK_BYTES else src.copyOfRange(offset, offset + length)
                        val chunk = QueuedChunk(copy, length, coalescable = allowCoalesce && length > 0 && length < coalesceCap)
                        if (queue.size < BYTE_SUBSCRIBER_QUEUE_CAPACITY) {
                            queue.addLast(chunk)
                            refreshQueuedStateLocked()
                            return
                        }
                        needSuspendChunk = chunk
                    }
                    refreshQueuedStateLocked()
                }

                if (wakeReceiver != null) {
                    wakeReceiver.resume(directBuf)
                    return
                }

                val pendingChunk = needSuspendChunk ?: return
                suspendCancellableCoroutine { cont ->
                    var resumeNow = false
                    var directWake: CancellableContinuation<LongByteBuffer?>? = null
                    var directPayload: LongByteBuffer? = null
                    synchronized(lock) {
                        when {
                            closed -> resumeNow = true
                            receiverCont != null -> {
                                directWake = receiverCont
                                receiverCont = null
                                directPayload = pendingChunk.toLongByteBuffer()
                                resumeNow = true
                            }
                            queue.size < BYTE_SUBSCRIBER_QUEUE_CAPACITY -> {
                                queue.addLast(pendingChunk)
                                refreshQueuedStateLocked()
                                resumeNow = true
                            }
                            else -> {
                                val entry = PendingSender(pendingChunk, cont)
                                pendingSenders.addLast(entry)
                                cont.invokeOnCancellation {
                                    synchronized(lock) {
                                        pendingSenders.remove(entry)
                                    }
                                }
                            }
                        }
                        refreshQueuedStateLocked()
                    }
                    directWake?.resume(directPayload)
                    if (resumeNow) {
                        cont.resume(Unit)
                    }
                }
            }

            suspend fun receiveNext(channel: CborChannel): LongByteBuffer? {
                while (true) {
                    var wakeSender: CancellableContinuation<Unit>? = null
                    var polled: LongByteBuffer? = null
                    var done = false
                    var err: Throwable? = null
                    synchronized(lock) {
                        if (queue.isNotEmpty()) {
                            val head = queue.removeFirst()
                            if (queue.size < BYTE_SUBSCRIBER_QUEUE_CAPACITY && pendingSenders.isNotEmpty()) {
                                val nextSender = pendingSenders.removeFirst()
                                queue.addLast(nextSender.chunk)
                                wakeSender = nextSender.cont
                            }
                            refreshQueuedStateLocked()
                            polled = head.toLongByteBuffer()
                        } else if (closed) {
                            refreshQueuedStateLocked()
                            err = closeCause
                            done = true
                        } else {
                            refreshQueuedStateLocked()
                        }
                    }
                    wakeSender?.resume(Unit)
                    if (polled != null) return polled
                    if (done) {
                        if (err != null) throw err
                        return null
                    }

                    if (channel.hasStagedGeneratorBytes()) {
                        channel.flushStagedGeneratorBytes()
                        continue
                    }

                    val awaited: LongByteBuffer? =
                        suspendCancellableCoroutine { cont ->
                            var immediateBuf: LongByteBuffer? = null
                            var immediateWakeSender: CancellableContinuation<Unit>? = null
                            var immediateDone = false
                            var immediateErr: Throwable? = null
                            var retryStaged = false
                            synchronized(lock) {
                                when {
                                    queue.isNotEmpty() -> {
                                        val head = queue.removeFirst()
                                        if (queue.size < BYTE_SUBSCRIBER_QUEUE_CAPACITY && pendingSenders.isNotEmpty()) {
                                            val nextSender = pendingSenders.removeFirst()
                                            queue.addLast(nextSender.chunk)
                                            immediateWakeSender = nextSender.cont
                                        }
                                        immediateBuf = head.toLongByteBuffer()
                                    }
                                    closed -> {
                                        immediateErr = closeCause
                                        immediateDone = true
                                    }
                                    channel.hasStagedGeneratorBytes() -> {
                                        retryStaged = true
                                    }
                                    else -> {
                                        receiverCont = cont
                                    }
                                }
                                refreshQueuedStateLocked()
                            }
                            immediateWakeSender?.resume(Unit)
                            when {
                                immediateBuf != null -> cont.resume(immediateBuf)
                                immediateDone -> {
                                    if (immediateErr != null) {
                                        cont.resumeWithException(immediateErr)
                                    } else {
                                        cont.resume(null)
                                    }
                                }
                                retryStaged -> cont.resume(RETRY_FLUSH_SENTINEL)
                                else -> {
                                    cont.invokeOnCancellation {
                                        synchronized(lock) {
                                            if (receiverCont === cont) {
                                                receiverCont = null
                                                refreshQueuedStateLocked()
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    if (awaited === RETRY_FLUSH_SENTINEL) {
                        channel.flushStagedGeneratorBytes()
                        continue
                    }
                    return awaited
                }
            }

            fun close(cause: Throwable?) {
                val wakeReceiver: CancellableContinuation<LongByteBuffer?>?
                val sendersToWake: List<CancellableContinuation<Unit>>
                synchronized(lock) {
                    if (closed) return
                    closed = true
                    closeCause = cause
                    wakeReceiver = receiverCont
                    receiverCont = null
                    hasQueuedState = false
                    sendersToWake =
                        if (pendingSenders.isEmpty()) {
                            emptyList()
                        } else {
                            pendingSenders.map { it.cont }.also { pendingSenders.clear() }
                        }
                }
                if (wakeReceiver != null) {
                    if (cause != null) {
                        wakeReceiver.resumeWithException(cause)
                    } else {
                        wakeReceiver.resume(null)
                    }
                }
                for (sender in sendersToWake) {
                    sender.resume(Unit)
                }
            }
        }

        /** Default constants for [CborChannel]. */
        public companion object {
            /** Default backing [CborBytePipe] capacity in bytes (`16_384`). */
            public const val DEFAULT_BUFFER_SIZE: Long = CborBytePipe.DEFAULT_CAPACITY
            private const val BYTE_SUBSCRIBER_QUEUE_CAPACITY: Int = 4
            private val EMPTY_SUBSCRIBERS: Array<ByteSubscriber> = emptyArray()
            private val EMPTY_CHUNK_BYTES: ByteArray = ByteArray(0)
            private val RETRY_FLUSH_SENTINEL: LongByteBuffer = LongByteBuffer.wrap(EMPTY_CHUNK_BYTES)
        }
    }
