package kotlinx.cbor

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import kotlinx.cbor.buffer.LongCircularByteBuffer
import kotlinx.cbor.model.CborDataItem
import kotlinx.cbor.model.CborTag
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.ByteBuffer

/**
 * A bounded channel for CBOR items. [bufferSize] must hold one complete encoded item.
 * Call [close] after the final write so incomplete input is reported rather than awaited.
 * Parsed values and published byte slices remain valid when the channel is reused.
 *
 * Implements the RFC 8949 generic data model: malformed encodings, invalid UTF-8
 * (including within each text chunk), and duplicate map keys raise [CborException].
 * Nonpreferred widths, unassigned simple values, and all unsigned 64-bit tags are accepted.
 * Tags are preserved, not converted; their application-specific semantic validity is
 * the caller's responsibility (RFC 8949 sections 5.2 and 5.3.2).
 * Collections are limited to [Int.MAX_VALUE] members, and strings to available buffer capacity.
 * Buffers exceeding JVM array size use native memory; configure -XX:MaxDirectMemorySize
 * for their capacity and retained snapshots when reusing the ring.
 * NaN key equivalence includes payload and sign, following the verified section 5.6.1 erratum.
 * See https://www.rfc-editor.org/rfc/rfc8949 and https://www.rfc-editor.org/errata/rfc8949.
 */
class CborChannel(bufferSize: Long) {
    private val buffer = LongCircularByteBuffer.allocate(bufferSize)
    internal val readPos: Long get() = buffer.readPos
    internal val writePos: Long get() = buffer.writePos
    private val dataMutex = Mutex()
    private val readerMutex = Mutex()
    private val changes = MutableStateFlow(0L)
    private var closed = false
    private val byteBufferFlow = MutableSharedFlow<LongByteBuffer>()

    suspend fun asCborDataItemFlow(): Flow<CborDataItem> =
        flow {
            while (true) {
                emit(readItem(null) ?: break)
            }
        }

    fun asByteBufferFlow(): Flow<LongByteBuffer> = byteBufferFlow.asSharedFlow()

    suspend fun read(tag: CborTag? = null): CborDataItem = readItem(tag) ?: throw CborException("End of CBOR input")

    private suspend fun readItem(tag: CborTag?): CborDataItem? =
        readerMutex.withLock reader@{
            var parser: CborReader? = null
            while (true) {
                val version = changes.value
                val result =
                    dataMutex.withLock {
                        if (buffer.currentSize == 0L) {
                            if (closed) return@reader null
                            null
                        } else {
                            val input = buffer.asSlice(buffer.readPos, buffer.currentSize)
                            val reader = parser ?: CborReader(input, tag).also { parser = it }
                            reader.updateInput(input)
                            try {
                                reader.read().also { buffer.readSkip(reader.position) }
                            } catch (e: CborReader.Incomplete) {
                                if (closed) throw CborException("Truncated CBOR input")
                                if (buffer.currentSize == buffer.capacity) throw CborException("Encoded item exceeds channel capacity")
                                null
                            }
                        }
                    }
                if (result != null) return@reader result
                changes.first { it != version }
            }
            @Suppress("UNREACHABLE_CODE")
            error("Unreachable")
        }

    /** Marks end of input and wakes waiting readers. Buffered complete items remain readable. */
    suspend fun close() {
        dataMutex.withLock {
            closed = true
            changes.value++
        }
    }

    suspend fun write(cbor: LongByteBuffer) {
        val published =
            dataMutex.withLock {
                check(!closed) { "Channel is closed" }
                val start = buffer.writePos
                val size = cbor.remaining()
                buffer.put(cbor)
                changes.value++
                if (byteBufferFlow.subscriptionCount.value > 0) buffer.asSlice(start, size).asLongByteBuffer() else null
            }
        published?.let { byteBufferFlow.emit(it) }
    }

    suspend fun write(cbor: ByteBuffer) {
        val published =
            dataMutex.withLock {
                check(!closed) { "Channel is closed" }
                val start = buffer.writePos
                val size = cbor.remaining().toLong()
                buffer.put(cbor)
                changes.value++
                if (byteBufferFlow.subscriptionCount.value > 0) buffer.asSlice(start, size).asLongByteBuffer() else null
            }
        published?.let { byteBufferFlow.emit(it) }
    }

    suspend fun write(
        dataItem: CborDataItem,
        buffer: LongByteBuffer? = null
    ) {
        val encoded = dataItem.encodeCbor(buffer)
        byteBufferFlow.subscriptionCount.first { it > 0 }
        write(encoded)
    }
}
