package technology.westberg.kotlinx.cbor

import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import technology.westberg.kotlinx.cbor.buffer.LongCircularByteBuffer
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import java.lang.foreign.MemorySegment
import java.nio.ByteBuffer
import kotlin.coroutines.resume

/**
 * A bounded asynchronous byte pipe for streaming CBOR payloads in fixed memory.
 *
 * Writers advance caller buffer cursors by the exact byte count transferred and suspend whenever
 * unread buffered bytes reach [capacity]. Closing the pipe delivers all remaining buffered chunks
 * and completes active [asByteBufferFlow] collectors and readers deterministically.
 */
public class CborBytePipe
    @JvmOverloads
    constructor(
        capacity: Long = DEFAULT_CAPACITY,
    ) : AutoCloseable {
        private val ring = LongCircularByteBuffer.allocate(capacity)
        private val lock = Any()
        private var closed = false
        private var aborted = false
        private var abortCause: Throwable? = null
        private var bytesWrittenTotal = 0L
        private var bytesReadTotal = 0L
        private var pendingEmptyChunks = 0

        @Volatile
        @get:JvmSynthetic
        internal var readEpoch = 0L
            private set

        @Volatile
        @get:JvmSynthetic
        internal var clearedBytesTotal = 0L
            private set

        @Volatile
        @get:JvmSynthetic
        internal var clearEpoch = 0L
            private set

        // Lightweight continuation slots under `lock` (zero StateFlow/AbortFlowException overhead)
        private var singleWaiter: CancellableContinuation<Unit>? = null
        private var extraWaiters: ArrayList<CancellableContinuation<Unit>>? = null

        public val capacity: Long
            get() = ring.capacity

        public val unreadBytes: Long
            get() = synchronized(lock) { ring.currentSize }

        public val availableSpace: Long
            get() = synchronized(lock) { ring.availableSpace }

        public val totalBytesWritten: Long
            get() = synchronized(lock) { bytesWrittenTotal }

        public val totalBytesRead: Long
            get() = synchronized(lock) { bytesReadTotal }

        public val isClosed: Boolean
            get() = synchronized(lock) { closed }

        public val isAborted: Boolean
            get() = synchronized(lock) { aborted }

        @get:JvmSynthetic
        internal val readPos: Long
            get() = synchronized(lock) { ring.readPos }

        @get:JvmSynthetic
        internal val writePos: Long
            get() = synchronized(lock) { ring.writePos }

        @get:JvmSynthetic
        internal val ringReplacementCount: Int
            get() = synchronized(lock) { ring.arrayReplacementCount }

        /**
         * Writes all remaining bytes from [source] into the pipe in bounded chunks, advancing
         * `source.position()` on each transferred chunk and suspending whenever the pipe is full.
         */
        public suspend fun write(source: ByteBuffer) {
            if (!source.hasRemaining()) {
                recordZeroLengthWrite()
                return
            }
            while (source.hasRemaining()) {
                val wrote = tryWriteAvailable(source)
                if (wrote == 0) {
                    awaitWritableOrClosed()
                }
            }
        }

        /**
         * Writes all remaining bytes from [source] into the pipe in bounded chunks, advancing
         * `source.position()` on each transferred chunk and suspending whenever the pipe is full.
         */
        public suspend fun write(source: LongByteBuffer) {
            if (!source.hasRemaining()) {
                recordZeroLengthWrite()
                return
            }
            while (source.hasRemaining()) {
                val wrote = tryWriteAvailable(source)
                if (wrote == 0L) {
                    awaitWritableOrClosed()
                }
            }
        }

        /**
         * Writes `source[offset .. offset + length)` into the pipe in bounded chunks, suspending
         * whenever unread bytes fill [capacity].
         */
        @JvmOverloads
        public suspend fun write(
            source: ByteArray,
            offset: Int = 0,
            length: Int = source.size - offset,
        ) {
            validateBounds(source.size, offset, length)
            if (length == 0) {
                recordZeroLengthWrite()
                return
            }
            var curOffset = offset
            var rem = length
            while (rem > 0) {
                val written = tryWriteAvailable(source, curOffset, rem)
                if (written > 0) {
                    curOffset += written
                    rem -= written
                } else {
                    awaitWritableOrClosed()
                }
            }
        }

        /**
         * Transfers up to [availableSpace] bytes from [source], suspending only while the pipe is full,
         * advancing `source.position()` by the transferred byte count, and returning that count.
         */
        public suspend fun writeAvailable(source: ByteBuffer): Int {
            if (!source.hasRemaining()) {
                synchronized(lock) { checkOpenForWriteLocked() }
                return 0
            }
            while (true) {
                val written = tryWriteAvailable(source)
                if (written > 0) return written
                awaitWritableOrClosed()
            }
        }

        /**
         * Transfers up to [availableSpace] bytes from [source], suspending only while the pipe is full,
         * advancing `source.position()` by the transferred byte count, and returning that count.
         */
        public suspend fun writeAvailable(source: LongByteBuffer): Long {
            if (!source.hasRemaining()) {
                synchronized(lock) { checkOpenForWriteLocked() }
                return 0L
            }
            while (true) {
                val written = tryWriteAvailable(source)
                if (written > 0L) return written
                awaitWritableOrClosed()
            }
        }

        @JvmSynthetic
        internal fun tryWriteAvailable(source: ByteBuffer): Int {
            var wakeSingle: CancellableContinuation<Unit>? = null
            var wakeList: ArrayList<CancellableContinuation<Unit>>? = null
            val written: Int
            synchronized(lock) {
                checkOpenForWriteLocked()
                if (!source.hasRemaining() || ring.availableSpace == 0L) return 0
                written = ring.putAvailable(source)
                bytesWrittenTotal += written
                wakeSingle = singleWaiter
                singleWaiter = null
                wakeList = takeExtraWaitersLocked()
            }
            resumeWaiters(wakeSingle, wakeList)
            return written
        }

        @JvmSynthetic
        internal fun tryWriteAvailable(source: LongByteBuffer): Long {
            var wakeSingle: CancellableContinuation<Unit>? = null
            var wakeList: ArrayList<CancellableContinuation<Unit>>? = null
            val written: Long
            synchronized(lock) {
                checkOpenForWriteLocked()
                if (!source.hasRemaining() || ring.availableSpace == 0L) return 0L
                written = ring.putAvailable(source)
                bytesWrittenTotal += written
                wakeSingle = singleWaiter
                singleWaiter = null
                wakeList = takeExtraWaitersLocked()
            }
            resumeWaiters(wakeSingle, wakeList)
            return written
        }

        @JvmSynthetic
        internal fun tryWriteAvailable(
            source: ByteArray,
            offset: Int,
            length: Int,
        ): Int {
            var wakeSingle: CancellableContinuation<Unit>? = null
            var wakeList: ArrayList<CancellableContinuation<Unit>>? = null
            val written: Int
            synchronized(lock) {
                checkOpenForWriteLocked()
                if (length == 0 || ring.availableSpace == 0L) return 0
                written = ring.putAvailable(source, offset, length)
                bytesWrittenTotal += written
                wakeSingle = singleWaiter
                singleWaiter = null
                wakeList = takeExtraWaitersLocked()
            }
            resumeWaiters(wakeSingle, wakeList)
            return written
        }

        @JvmSynthetic
        internal suspend fun awaitWritableOrClosed() {
            suspendCancellableCoroutine { cont ->
                var readyNow = false
                synchronized(lock) {
                    if (closed || ring.availableSpace > 0L) {
                        readyNow = true
                    } else {
                        registerWaiterLocked(cont)
                    }
                }
                if (readyNow) {
                    cont.resume(Unit)
                } else {
                    cont.invokeOnCancellation { removeWaiter(cont) }
                }
            }
        }

        private fun recordZeroLengthWrite() {
            var wakeSingle: CancellableContinuation<Unit>? = null
            var wakeList: ArrayList<CancellableContinuation<Unit>>? = null
            synchronized(lock) {
                checkOpenForWriteLocked()
                pendingEmptyChunks++
                wakeSingle = singleWaiter
                singleWaiter = null
                wakeList = takeExtraWaitersLocked()
            }
            resumeWaiters(wakeSingle, wakeList)
        }

        @JvmSynthetic
        internal fun ensureOpenForWrite() {
            synchronized(lock) { checkOpenForWriteLocked() }
        }

        private fun checkOpenForWriteLocked() {
            if (closed) {
                val cause = abortCause
                if (aborted && cause != null) {
                    if (cause is CborException) {
                        throw CborException(
                            "Pipe aborted: ${cause.message ?: cause::class.simpleName}",
                            cause = cause,
                            offset = cause.offset,
                            offendingByte = cause.offendingByte,
                            containerPath = cause.containerPath,
                        )
                    }
                    throw IllegalStateException("Pipe aborted: ${cause.message ?: cause::class.simpleName}", cause)
                }
                throw IllegalStateException(if (aborted) "Pipe aborted" else "Channel is closed")
            }
        }

        /**
         * Reads up to [maxLength] available bytes into `dst[offset .. offset + maxLength)`, suspending
         * while the pipe is open and empty. Returns `-1` when the pipe is closed and all bytes have been read.
         */
        @JvmOverloads
        public suspend fun readAvailable(
            dst: ByteArray,
            offset: Int = 0,
            maxLength: Int = dst.size - offset,
        ): Int {
            validateBounds(dst.size, offset, maxLength)
            if (maxLength == 0) return 0
            while (true) {
                var wakeSingle: CancellableContinuation<Unit>? = null
                var wakeList: ArrayList<CancellableContinuation<Unit>>? = null
                val count =
                    synchronized(lock) {
                        if (ring.currentSize > 0L) {
                            val n = ring.readAvailable(dst, offset, maxLength)
                            bytesReadTotal += n
                            readEpoch++
                            wakeSingle = singleWaiter
                            singleWaiter = null
                            wakeList = takeExtraWaitersLocked()
                            n
                        } else if (closed) {
                            -1
                        } else {
                            0
                        }
                    }
                resumeWaiters(wakeSingle, wakeList)
                if (count != 0) return count
                awaitReadableOrClosed()
            }
        }

        /**
         * Reads the next buffered chunk (up to [maxBytes] bytes) as an independent [LongByteBuffer],
         * or returns `null` when the pipe is closed and all buffered chunks have been delivered.
         */
        @JvmOverloads
        public suspend fun readChunk(maxBytes: Int = DEFAULT_CHUNK_SIZE): LongByteBuffer? {
            require(maxBytes > 0) { "maxBytes must be positive, got $maxBytes" }
            while (true) {
                var emptyChunk = false
                var retainedChunk: LongByteBuffer? = null
                var wakeSingle: CancellableContinuation<Unit>? = null
                var wakeList: ArrayList<CancellableContinuation<Unit>>? = null
                val bytes: ByteArray? =
                    synchronized(lock) {
                        when {
                            ring.currentSize > 0L -> {
                                val size = minOf(ring.currentSize, maxBytes.toLong()).toInt()
                                if (closed) {
                                    val contiguous = ring.peekContiguousUnread(retainSlice = false)
                                    if (contiguous.byteSize() >= size.toLong()) {
                                        val slice =
                                            if (contiguous.byteSize() == size.toLong()) {
                                                contiguous
                                            } else {
                                                contiguous.asSlice(0L, size.toLong())
                                            }
                                        ring.retainAndReadSkip(size.toLong())
                                        bytesReadTotal += size
                                        readEpoch++
                                        wakeSingle = singleWaiter
                                        singleWaiter = null
                                        wakeList = takeExtraWaitersLocked()
                                        retainedChunk = slice.asLongByteBuffer()
                                        null
                                    } else {
                                        val out = ByteArray(size)
                                        ring.readAvailable(out, 0, size)
                                        bytesReadTotal += size
                                        readEpoch++
                                        wakeSingle = singleWaiter
                                        singleWaiter = null
                                        wakeList = takeExtraWaitersLocked()
                                        out
                                    }
                                } else {
                                    val out = ByteArray(size)
                                    ring.readAvailable(out, 0, size)
                                    bytesReadTotal += size
                                    readEpoch++
                                    wakeSingle = singleWaiter
                                    singleWaiter = null
                                    wakeList = takeExtraWaitersLocked()
                                    out
                                }
                            }
                            pendingEmptyChunks > 0 -> {
                                pendingEmptyChunks--
                                emptyChunk = true
                                wakeSingle = singleWaiter
                                singleWaiter = null
                                wakeList = takeExtraWaitersLocked()
                                null
                            }
                            closed -> return null
                            else -> null
                        }
                    }
                resumeWaiters(wakeSingle, wakeList)
                if (emptyChunk) return LongByteBuffer.allocate(0)
                if (retainedChunk != null) return retainedChunk
                if (bytes != null) return LongByteBuffer.wrap(bytes)
                awaitReadableOrClosedInternal(includeEmptyChunks = true)
            }
        }

        /**
         * Collects buffered chunks from this pipe as a cold [Flow] that suspends when empty
         * and completes once [close] is called and all buffered bytes are drained.
         */
        @JvmOverloads
        public fun asByteBufferFlow(maxChunkBytes: Int = DEFAULT_CHUNK_SIZE): Flow<LongByteBuffer> =
            flow {
                while (true) {
                    val chunk = readChunk(maxChunkBytes) ?: break
                    emit(chunk)
                }
            }

        @JvmSynthetic
        internal suspend fun awaitReadableOrClosed(): Boolean = awaitReadableOrClosedInternal(includeEmptyChunks = false)

        private suspend fun awaitReadableOrClosedInternal(includeEmptyChunks: Boolean): Boolean {
            while (true) {
                val status =
                    synchronized(lock) {
                        when {
                            ring.currentSize > 0L -> 1
                            includeEmptyChunks && pendingEmptyChunks > 0 -> 1
                            closed -> -1
                            else -> 0
                        }
                    }
                if (status == 1) return true
                if (status == -1) return false

                suspendCancellableCoroutine { cont ->
                    var readyNow = false
                    synchronized(lock) {
                        if (ring.currentSize > 0L || (includeEmptyChunks && pendingEmptyChunks > 0) || closed) {
                            readyNow = true
                        } else {
                            registerWaiterLocked(cont)
                        }
                    }
                    if (readyNow) {
                        cont.resume(Unit)
                    } else {
                        cont.invokeOnCancellation { removeWaiter(cont) }
                    }
                }
            }
        }

        @JvmSynthetic
        internal fun tryPeekContiguous(retainSlice: Boolean): MemorySegment? =
            synchronized(lock) {
                if (ring.currentSize == 0L) null else ring.peekContiguousUnread(retainSlice)
            }

        @JvmSynthetic
        internal fun tryPeekWindow(metaOut: LongArray): MemorySegment? =
            synchronized(lock) {
                metaOut[0] = readEpoch
                metaOut[1] = bytesReadTotal
                if (ring.currentSize == 0L) null else ring.peekContiguousUnread(retainSlice = false)
            }

        @JvmSynthetic
        internal fun consumeUnread(count: Long): Long {
            if (count == 0L) return readEpoch
            var wakeSingle: CancellableContinuation<Unit>? = null
            var wakeList: ArrayList<CancellableContinuation<Unit>>? = null
            val epoch: Long
            synchronized(lock) {
                ring.readSkip(count)
                bytesReadTotal += count
                epoch = ++readEpoch
                wakeSingle = singleWaiter
                singleWaiter = null
                wakeList = takeExtraWaitersLocked()
            }
            resumeWaiters(wakeSingle, wakeList)
            return epoch
        }

        @JvmSynthetic
        internal fun consumeUnreadRetainingOrDetaching(
            count: Long,
            metaOut: LongArray,
        ): Boolean {
            if (count == 0L) {
                metaOut[0] = readEpoch
                metaOut[1] = bytesReadTotal
                return false
            }
            var wakeSingle: CancellableContinuation<Unit>? = null
            var wakeList: ArrayList<CancellableContinuation<Unit>>? = null
            val detached: Boolean
            synchronized(lock) {
                detached = ring.consumeAndDetachOrRetain(count)
                bytesReadTotal += count
                val epoch = ++readEpoch
                metaOut[0] = epoch
                metaOut[1] = bytesReadTotal
                wakeSingle = singleWaiter
                singleWaiter = null
                wakeList = takeExtraWaitersLocked()
            }
            resumeWaiters(wakeSingle, wakeList)
            return detached
        }

        /**
         * Skips up to [maxBytes] unread bytes currently buffered in this pipe without copying,
         * waking any suspended writers and returning the exact number of bytes skipped.
         */
        public fun skipBytes(maxBytes: Long): Long {
            require(maxBytes >= 0L) { "maxBytes must be non-negative, got $maxBytes" }
            if (maxBytes == 0L) return 0L
            var wakeSingle: CancellableContinuation<Unit>? = null
            var wakeList: ArrayList<CancellableContinuation<Unit>>? = null
            val skipped: Long
            synchronized(lock) {
                skipped = minOf(maxBytes, ring.currentSize)
                if (skipped > 0L) {
                    ring.readSkip(skipped)
                    bytesReadTotal += skipped
                    readEpoch++
                    wakeSingle = singleWaiter
                    singleWaiter = null
                    wakeList = takeExtraWaitersLocked()
                }
            }
            resumeWaiters(wakeSingle, wakeList)
            return skipped
        }

        /**
         * Discards all unread bytes and pending empty chunks currently buffered in this pipe while
         * preserving zero-copy slice guards for previously materialized items, and wakes any waiters.
         */
        public fun clear() {
            var wakeSingle: CancellableContinuation<Unit>? = null
            var wakeList: ArrayList<CancellableContinuation<Unit>>? = null
            synchronized(lock) {
                val discarded = ring.currentSize
                ring.clear()
                pendingEmptyChunks = 0
                bytesReadTotal += discarded
                clearedBytesTotal += discarded
                clearEpoch++
                readEpoch++
                wakeSingle = singleWaiter
                singleWaiter = null
                wakeList = takeExtraWaitersLocked()
            }
            resumeWaiters(wakeSingle, wakeList)
        }

        /**
         * Discards all buffered bytes, resets read/write counters, and reopens this pipe if closed
         * while preserving zero-copy slice guards for previously materialized items.
         */
        public fun reset() {
            var wakeSingle: CancellableContinuation<Unit>? = null
            var wakeList: ArrayList<CancellableContinuation<Unit>>? = null
            synchronized(lock) {
                ring.clear()
                pendingEmptyChunks = 0
                closed = false
                aborted = false
                abortCause = null
                bytesWrittenTotal = 0L
                bytesReadTotal = 0L
                clearedBytesTotal = 0L
                clearEpoch = 0L
                readEpoch++
                wakeSingle = singleWaiter
                singleWaiter = null
                wakeList = takeExtraWaitersLocked()
            }
            resumeWaiters(wakeSingle, wakeList)
        }

        /** Blocking convenience wrapper around [write] for synchronous Java callers. */
        public fun writeBlocking(source: ByteBuffer): Unit = runBlocking { write(source) }

        /** Blocking convenience wrapper around [write] for synchronous Java callers. */
        public fun writeBlocking(source: LongByteBuffer): Unit = runBlocking { write(source) }

        /** Blocking convenience wrapper around [write] for synchronous Java callers. */
        @JvmOverloads
        public fun writeBlocking(
            source: ByteArray,
            offset: Int = 0,
            length: Int = source.size - offset,
        ): Unit = runBlocking { write(source, offset, length) }

        /** Blocking convenience wrapper around [readAvailable] for synchronous Java callers. */
        @JvmOverloads
        public fun readAvailableBlocking(
            dst: ByteArray,
            offset: Int = 0,
            maxLength: Int = dst.size - offset,
        ): Int = runBlocking { readAvailable(dst, offset, maxLength) }

        /** Blocking convenience wrapper around [readChunk] for synchronous Java callers. */
        @JvmOverloads
        public fun readChunkBlocking(maxBytes: Int = DEFAULT_CHUNK_SIZE): LongByteBuffer? =
            runBlocking { readChunk(maxBytes) }

        /** Marks end of input and wakes all suspended readers and writers. Buffered bytes remain readable. */
        override fun close() {
            var wakeSingle: CancellableContinuation<Unit>? = null
            var wakeList: ArrayList<CancellableContinuation<Unit>>? = null
            synchronized(lock) {
                if (!closed) {
                    closed = true
                    wakeSingle = singleWaiter
                    singleWaiter = null
                    wakeList = takeExtraWaitersLocked()
                }
            }
            resumeWaiters(wakeSingle, wakeList)
        }

        /**
         * Aborts the pipe from the reader side, discarding unread buffered bytes and immediately
         * waking all suspended readers and writers so writers fail fast instead of deadlocking.
         */
        @JvmOverloads
        public fun abort(cause: Throwable? = null) {
            var wakeSingle: CancellableContinuation<Unit>? = null
            var wakeList: ArrayList<CancellableContinuation<Unit>>? = null
            synchronized(lock) {
                aborted = true
                closed = true
                if (abortCause == null && cause != null) {
                    abortCause = cause
                }
                if (ring.currentSize > 0L) {
                    ring.readSkip(ring.currentSize)
                }
                pendingEmptyChunks = 0
                readEpoch++
                wakeSingle = singleWaiter
                singleWaiter = null
                wakeList = takeExtraWaitersLocked()
            }
            resumeWaiters(wakeSingle, wakeList)
        }

        private fun registerWaiterLocked(cont: CancellableContinuation<Unit>) {
            if (singleWaiter == null) {
                singleWaiter = cont
            } else {
                val list = extraWaiters ?: ArrayList<CancellableContinuation<Unit>>(2).also { extraWaiters = it }
                list.add(cont)
            }
        }

        private fun takeExtraWaitersLocked(): ArrayList<CancellableContinuation<Unit>>? {
            val list = extraWaiters
            if (list == null || list.isEmpty()) return null
            extraWaiters = null
            return list
        }

        private fun removeWaiter(cont: CancellableContinuation<Unit>) {
            synchronized(lock) {
                if (singleWaiter === cont) {
                    val list = extraWaiters
                    if (list != null && list.isNotEmpty()) {
                        singleWaiter = list.removeAt(list.lastIndex)
                    } else {
                        singleWaiter = null
                    }
                } else {
                    extraWaiters?.remove(cont)
                }
            }
        }

        private fun resumeWaiters(
            first: CancellableContinuation<Unit>?,
            rest: ArrayList<CancellableContinuation<Unit>>?,
        ) {
            first?.resume(Unit)
            if (rest != null) {
                for (i in 0 until rest.size) {
                    rest[i].resume(Unit)
                }
            }
        }

        public companion object {
            public const val DEFAULT_CAPACITY: Long = 16_384L
            public const val DEFAULT_CHUNK_SIZE: Int = 16_384

            private fun validateBounds(
                size: Int,
                offset: Int,
                length: Int,
            ) {
                require(offset >= 0 && length >= 0 && offset <= size - length) {
                    "Slice (offset=$offset, length=$length) out of bounds for array of size $size"
                }
            }
        }
    }
