package kotlinx.cbor

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.model.CborDataItem
import kotlinx.cbor.model.CborTag
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.lang.foreign.ValueLayout
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * A bounded streaming channel for CBOR bytes, tokens, and [CborDataItem]s.
 *
 * Raw byte writes (`write(ByteBuffer)` / `write(LongByteBuffer)`) advance caller cursors by the
 * exact byte count transferred and suspend when unread buffered bytes reach [bufferSize].
 * Item writes (`write(CborDataItem)`) stream bounded chunks via [CborGenerator] directly to active
 * consumers without waiting for missing [asByteBufferFlow] subscribers or filling unconsumed parser
 * storage during byte-only collection. Calling [close] delivers remaining buffered chunks and
 * completes all active item, token, and byte-stream collectors deterministically.
 */
public class CborChannel
    @JvmOverloads
    constructor(
        public val bufferSize: Long = DEFAULT_BUFFER_SIZE,
        public val decoderConfig: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        public val encoderConfig: CborEncoderConfig = CborEncoderConfig.DEFAULT,
    ) {
        public val bytePipe: CborBytePipe = CborBytePipe(bufferSize)
        private val sharedParser: CborParser = CborParser(bytePipe, decoderConfig)
        private val readerMutex = Mutex()
        private val subscriberLock = Any()
        private val byteSubscribers = CopyOnWriteArrayList<Channel<LongByteBuffer>>()
        private val activeItemReaders = AtomicInteger(0)
        private val explicitParserAccessed = AtomicBoolean(false)

        @Volatile
        private var closed = false

        @get:JvmSynthetic
        internal val readPos: Long
            get() = bytePipe.readPos

        @get:JvmSynthetic
        internal val writePos: Long
            get() = bytePipe.writePos

        /**
         * Returns the incremental [CborParser] bound to this channel's [bytePipe].
         */
        public fun parser(): CborParser {
            explicitParserAccessed.set(true)
            return sharedParser
        }

        /**
         * Creates an incremental [CborGenerator] that flushes bounded CBOR chunks directly to active
         * consumers of this channel.
         */
        @JvmOverloads
        public fun generator(
            chunkSize: Int = defaultGeneratorChunkSize(),
        ): CborGenerator =
            CborGenerator.createChannelGenerator(
                config = encoderConfig,
                chunkSize = chunkSize,
                pipeOrNull = bytePipe,
                sink = { bytes, offset, length -> publishGeneratedChunk(bytes, offset, length) },
            )

        /**
         * Streams sequential [CborTokenType] events decoded from this channel until [close] and EOF.
         */
        public fun asTokenFlow(): Flow<CborTokenType> =
            flow {
                activeItemReaders.incrementAndGet()
                try {
                    while (true) {
                        val tok = readerMutex.withLock { sharedParser.nextToken() } ?: break
                        emit(tok)
                    }
                } finally {
                    activeItemReaders.decrementAndGet()
                }
            }

        /**
         * Streams decoded root [CborDataItem]s from this channel until [close] and EOF.
         */
        public suspend fun asCborDataItemFlow(): Flow<CborDataItem> =
            flow {
                activeItemReaders.incrementAndGet()
                try {
                    while (true) {
                        val item =
                            readerMutex.withLock {
                                sharedParser.readRootWithPendingTag(null)
                            } ?: break
                        emit(item)
                    }
                } finally {
                    activeItemReaders.decrementAndGet()
                }
            }

        /**
         * Streams bounded [LongByteBuffer] chunks written to this channel and completes once [close]
         * is called and all buffered chunks have been delivered.
         */
        public fun asByteBufferFlow(): Flow<LongByteBuffer> =
            flow {
                val subChannel = Channel<LongByteBuffer>(capacity = BYTE_SUBSCRIBER_QUEUE_CAPACITY)
                val alreadyClosed =
                    synchronized(subscriberLock) {
                        if (closed) {
                            true
                        } else {
                            byteSubscribers.add(subChannel)
                            false
                        }
                    }
                if (alreadyClosed) {
                    subChannel.close()
                    return@flow
                }
                try {
                    for (chunk in subChannel) {
                        emit(chunk)
                    }
                } finally {
                    synchronized(subscriberLock) {
                        byteSubscribers.remove(subChannel)
                    }
                    subChannel.close()
                }
            }

        /**
         * Reads the next root [CborDataItem] from this channel, suspending until bytes arrive or
         * throwing [CborException] at EOF or malformed/truncated input.
         */
        @Throws(CborException::class)
        public suspend fun read(tag: CborTag? = null): CborDataItem {
            activeItemReaders.incrementAndGet()
            try {
                return readerMutex.withLock {
                    sharedParser.readRootWithPendingTag(tag) ?: run {
                        val eofOffset = sharedParser.streamOffset
                        val unread = bytePipe.unreadBytes
                        throw CborException(
                            message = "End of CBOR input at offset $eofOffset (unread=$unread, capacity=${bytePipe.capacity})",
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
         * Reads a single root [CborDataItem] from this channel and verifies clean stream exhaustion,
         * aborting [bytePipe] to wake blocked writers and throwing [CborException] on EOF, parse errors,
         * or trailing bytes after the root item.
         */
        @Throws(CborException::class)
        public suspend fun readFull(tag: CborTag? = null): CborDataItem {
            activeItemReaders.incrementAndGet()
            try {
                return readerMutex.withLock {
                    try {
                        sharedParser.readRootFullWithPendingTag(tag)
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
         * Skips up to [maxBytes] bytes from this channel's stream cursor under [readerMutex],
         * suspending across chunk refills until [maxBytes] bytes are skipped or EOF is reached.
         */
        public suspend fun skipBytes(maxBytes: Long): Long {
            require(maxBytes >= 0L) { "maxBytes must be non-negative, got $maxBytes" }
            activeItemReaders.incrementAndGet()
            try {
                return readerMutex.withLock {
                    sharedParser.skipBytes(maxBytes)
                }
            } finally {
                activeItemReaders.decrementAndGet()
            }
        }

        /**
         * Discards all unread bytes currently buffered in this channel and clears any partial
         * parser framing state under [readerMutex] while preserving zero-copy slice guards.
         */
        public suspend fun clear() {
            readerMutex.withLock {
                bytePipe.clear()
                sharedParser.clearBufferedState()
            }
        }

        /**
         * Clears buffered bytes, resets parser framing and stream offsets to zero, and reopens
         * this channel under [readerMutex] if previously closed.
         */
        public suspend fun reset() {
            readerMutex.withLock {
                synchronized(subscriberLock) {
                    closed = false
                    bytePipe.reset()
                }
                sharedParser.reset()
            }
        }

        private fun abortChannel(cause: Throwable) {
            val subscribersToClose: List<Channel<LongByteBuffer>>
            synchronized(subscriberLock) {
                closed = true
                bytePipe.abort(cause)
                subscribersToClose = byteSubscribers.toList()
                byteSubscribers.clear()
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
            val subscribersToClose: List<Channel<LongByteBuffer>>
            synchronized(subscriberLock) {
                closed = true
                bytePipe.close()
                subscribersToClose = byteSubscribers.toList()
                byteSubscribers.clear()
            }
            for (sub in subscribersToClose) {
                sub.close()
            }
        }

        /**
         * Writes all remaining bytes of [cbor] into this channel in bounded chunks, advancing
         * `cbor.position()` by the exact byte count transferred and suspending while the pipe is full.
         */
        public suspend fun write(cbor: LongByteBuffer) {
            ensureOpen()
            if (!cbor.hasRemaining()) {
                publishEmptyChunkToByteSubscribers()
                return
            }
            while (cbor.hasRemaining()) {
                ensureOpen()
                val subs = byteSubscribers
                if (subs.isEmpty()) {
                    bytePipe.writeAvailable(cbor)
                } else {
                    val stepMax = minOf(cbor.remaining(), CborBytePipe.DEFAULT_CHUNK_SIZE.toLong())
                    val sliceBefore = cbor.asSlice().asSlice(0L, stepMax)
                    val posBefore = cbor.position()
                    val limitBefore = cbor.limit()
                    cbor.limit(posBefore + stepMax)
                    val written: Long
                    try {
                        written = bytePipe.writeAvailable(cbor)
                    } finally {
                        cbor.limit(limitBefore)
                    }
                    if (written > 0L) {
                        val copy = ByteArray(written.toInt())
                        java.lang.foreign.MemorySegment.copy(
                            sliceBefore,
                            ValueLayout.JAVA_BYTE,
                            0L,
                            copy,
                            0,
                            written.toInt(),
                        )
                        publishToByteSubscribers(subs, copy)
                    }
                }
            }
        }

        /**
         * Writes all remaining bytes of [cbor] into this channel in bounded chunks, advancing
         * `cbor.position()` by the exact byte count transferred and suspending while the pipe is full.
         */
        public suspend fun write(cbor: ByteBuffer) {
            ensureOpen()
            if (!cbor.hasRemaining()) {
                publishEmptyChunkToByteSubscribers()
                return
            }
            while (cbor.hasRemaining()) {
                ensureOpen()
                val subs = byteSubscribers
                if (subs.isEmpty()) {
                    bytePipe.writeAvailable(cbor)
                } else {
                    val stepMax = minOf(cbor.remaining(), CborBytePipe.DEFAULT_CHUNK_SIZE)
                    val dup = cbor.duplicate().apply { limit(position() + stepMax) }
                    val posBefore = cbor.position()
                    val limitBefore = cbor.limit()
                    cbor.limit(posBefore + stepMax)
                    val written: Int
                    try {
                        written = bytePipe.writeAvailable(cbor)
                    } finally {
                        cbor.limit(limitBefore)
                    }
                    if (written > 0) {
                        dup.limit(dup.position() + written)
                        val copy = ByteArray(written)
                        dup.get(copy)
                        publishToByteSubscribers(subs, copy)
                    }
                }
            }
        }

        /**
         * Incrementally encodes [dataItem] in bounded chunks and flushes directly to active consumers
         * without waiting for missing [asByteBufferFlow] subscribers or filling unconsumed parser
         * storage during byte-only collection.
         */
        @Throws(CborException::class)
        public suspend fun write(
            dataItem: CborDataItem,
            @Suppress("UNUSED_PARAMETER")
            buffer: LongByteBuffer? = null,
        ) {
            ensureOpen()
            val gen = generator()
            gen.writeDataItem(dataItem)
            gen.closeSuspend()
        }

        private suspend fun publishGeneratedChunk(
            bytes: ByteArray,
            offset: Int,
            length: Int,
        ) {
            if (length <= 0) return
            ensureOpen()
            val subs = byteSubscribers
            val hasItemConsumer = activeItemReaders.get() > 0 || explicitParserAccessed.get()
            when {
                subs.isNotEmpty() && !hasItemConsumer -> {
                    // Byte-only collection: flush directly to byte-stream subscribers without filling parser storage
                    val chunkCopy = bytes.copyOfRange(offset, offset + length)
                    publishToByteSubscribers(subs, chunkCopy)
                }
                subs.isEmpty() -> {
                    // Item/token consumption (or buffered ahead of item read): flush directly to bounded bytePipe
                    bytePipe.write(bytes, offset, length)
                }
                else -> {
                    // Both byte subscribers and item readers active
                    val chunkCopy = bytes.copyOfRange(offset, offset + length)
                    publishToByteSubscribers(subs, chunkCopy)
                    bytePipe.write(bytes, offset, length)
                }
            }
        }

        private suspend fun publishEmptyChunkToByteSubscribers() {
            val subs = byteSubscribers
            if (subs.isEmpty()) return
            for (sub in subs) {
                runCatching { sub.send(LongByteBuffer.allocate(0)) }
            }
        }

        private suspend fun publishToByteSubscribers(
            subs: List<Channel<LongByteBuffer>>,
            chunkBytes: ByteArray,
        ) {
            for ((i, sub) in subs.withIndex()) {
                val buf = LongByteBuffer.wrap(if (i == 0) chunkBytes else chunkBytes.copyOf())
                runCatching { sub.send(buf) }
            }
        }

        private fun defaultGeneratorChunkSize(): Int =
            minOf(bufferSize, CborBytePipe.DEFAULT_CHUNK_SIZE.toLong())
                .toInt()
                .coerceAtLeast(CborGenerator.MIN_CHUNK_SIZE)

        private fun ensureOpen() {
            bytePipe.ensureOpenForWrite()
            check(!closed) { "Channel is closed" }
        }

        public companion object {
            public const val DEFAULT_BUFFER_SIZE: Long = CborBytePipe.DEFAULT_CAPACITY
            private const val BYTE_SUBSCRIBER_QUEUE_CAPACITY: Int = 4
        }
    }
