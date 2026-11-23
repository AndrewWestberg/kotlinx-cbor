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
class CborChannel
    @JvmOverloads
    constructor(
        bufferSize: Long,
        val decoderConfig: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        val encoderConfig: CborEncoderConfig = CborEncoderConfig.DEFAULT,
    ) {
        private val buffer = LongCircularByteBuffer.allocate(bufferSize)
        internal val readPos: Long get() = buffer.readPos
        internal val writePos: Long get() = buffer.writePos
        private var totalBytesRead = 0L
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

        suspend fun read(tag: CborTag? = null): CborDataItem =
            readItem(tag) ?: run {
                val (eofOffset, unread) = dataMutex.withLock { totalBytesRead to buffer.currentSize }
                throw CborException(
                    message = "End of CBOR input at offset $eofOffset (unread=$unread, capacity=${buffer.capacity})",
                    offset = eofOffset,
                    containerPath = "$",
                )
            }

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
                                val reader =
                                    parser ?: CborReader(
                                        input = input,
                                        pendingTag = tag,
                                        baseOffset = totalBytesRead,
                                        config = decoderConfig,
                                    ).also { parser = it }
                                reader.updateInput(input)
                                try {
                                    reader.read().also {
                                        val consumed = reader.position
                                        buffer.readSkip(consumed)
                                        totalBytesRead += consumed
                                    }
                                } catch (e: CborReader.Incomplete) {
                                    val streamOffset = reader.streamPosition
                                    val unread = buffer.currentSize
                                    val capacity = buffer.capacity
                                    val path = reader.currentContainerPath()
                                    if (closed) {
                                        throw CborException(
                                            message = "Truncated CBOR input at offset $streamOffset in $path (unread=$unread, capacity=$capacity)",
                                            offset = streamOffset,
                                            containerPath = path,
                                        )
                                    }
                                    if (unread == capacity) {
                                        throw CborException(
                                            message = "Encoded item exceeds channel capacity at offset $streamOffset in $path (unread=$unread, capacity=$capacity)",
                                            offset = streamOffset,
                                            containerPath = path,
                                        )
                                    }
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

        private suspend inline fun writeBytes(put: () -> Long) {
            val published =
                dataMutex.withLock {
                    check(!closed) { "Channel is closed" }
                    val start = buffer.writePos
                    val size = put()
                    changes.value++
                    if (byteBufferFlow.subscriptionCount.value > 0) buffer.asSlice(start, size).asLongByteBuffer() else null
                }
            published?.let { byteBufferFlow.emit(it) }
        }

        suspend fun write(cbor: LongByteBuffer) {
            writeBytes {
                cbor.remaining().also { buffer.put(cbor) }
            }
        }

        suspend fun write(cbor: ByteBuffer) {
            writeBytes {
                cbor.remaining().toLong().also { buffer.put(cbor) }
            }
        }

        suspend fun write(
            dataItem: CborDataItem,
            buffer: LongByteBuffer? = null
        ) {
            val encoded =
                if (encoderConfig == CborEncoderConfig.DEFAULT) {
                    dataItem.encodeCbor(buffer)
                } else {
                    Cbor.encode(dataItem, encoderConfig, buffer)
                }
            byteBufferFlow.subscriptionCount.first { it > 0 }
            write(encoded)
        }
    }
