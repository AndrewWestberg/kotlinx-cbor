package kotlinx.cbor

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.cbor.ktx.readByte
import kotlinx.cbor.model.AdditionalInfo
import kotlinx.cbor.model.CborDataItem
import kotlinx.cbor.model.CborMajorType
import kotlinx.cbor.model.CborTag
import kotlinx.cbor.model.NegativeInteger
import kotlinx.cbor.model.NegativeInteger.Companion.MINUS_ONE
import kotlinx.cbor.model.PositiveInteger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Semaphore
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong

class CborChannel(bufferSize: Long) {
    private val log by lazy { KotlinLogging.logger { } }

    private val semaphore = Semaphore(1, 1)

    private var readPos = AtomicLong(0L)
    private var writePos = AtomicLong(0L)
    private val buffer: MemorySegment by lazy { Arena.ofAuto().allocate(bufferSize) }
    private val byteBufferFlow = MutableStateFlow<ByteBuffer?>(null)

    suspend fun asCborDataItemFlow(): Flow<CborDataItem> {
        return flow {
            while (true) {
                emit(read())
            }
        }
    }

    fun asByteBufferFlow(): Flow<ByteBuffer> = byteBufferFlow.asStateFlow().filterNotNull()

    suspend fun read(tag: CborTag? = null): CborDataItem {
        awaitBytes(1)
        log.trace { "readPos: ${readPos.get()}" }
        log.trace { "writePos: ${writePos.get()}" }
        val initialByte = buffer.readByte(readPos.getAndIncrement())
        log.trace { "initialByte: ${initialByte.toHexString()}" }
        when (val majorType = CborMajorType.fromByte(initialByte)) {
            CborMajorType.POSITIVE_INTEGER -> {
                val additionalInfo = AdditionalInfo.ofByte(initialByte)
                when (additionalInfo) {
                    AdditionalInfo.DIRECT -> {
                        return PositiveInteger(
                            (initialByte.toULong() and 0x1fuL).toLong().toBigInteger(),
                            tag,
                            buffer.asSlice(readPos.get() - 1, 1)
                        )
                    }
                    AdditionalInfo.ONE_BYTE -> {
                        awaitBytes(1)
                        return PositiveInteger(null, tag, buffer.asSlice(readPos.getAndAdd(1) - 1, 2))
                    }
                    AdditionalInfo.TWO_BYTES -> {
                        awaitBytes(2)
                        return PositiveInteger(null, tag, buffer.asSlice(readPos.getAndAdd(2) - 1, 3))
                    }
                    AdditionalInfo.FOUR_BYTES -> {
                        awaitBytes(4)
                        return PositiveInteger(null, tag, buffer.asSlice(readPos.getAndAdd(4) - 1, 5))
                    }
                    AdditionalInfo.EIGHT_BYTES -> {
                        awaitBytes(8)
                        return PositiveInteger(null, tag, buffer.asSlice(readPos.getAndAdd(8) - 1, 9))
                    }
                    AdditionalInfo.INDEFINITE -> {
                        throw CborException("Indefinite length not supported for positive integers")
                    }
                    AdditionalInfo.RESERVED -> {
                        throw CborException("Reserved additional information")
                    }
                }
            }
            CborMajorType.NEGATIVE_INTEGER -> {
                val additionalInfo = AdditionalInfo.ofByte(initialByte)
                when (additionalInfo) {
                    AdditionalInfo.DIRECT -> {
                        return NegativeInteger(
                            MINUS_ONE - (initialByte.toULong() and 0x1fuL).toLong().toBigInteger(),
                            tag,
                            buffer.asSlice(readPos.get() - 1, 1)
                        )
                    }
                    AdditionalInfo.ONE_BYTE -> {
                        awaitBytes(1)
                        return NegativeInteger(null, tag, buffer.asSlice(readPos.getAndAdd(1) - 1, 2))
                    }
                    AdditionalInfo.TWO_BYTES -> {
                        awaitBytes(2)
                        return NegativeInteger(null, tag, buffer.asSlice(readPos.getAndAdd(2) - 1, 3))
                    }
                    AdditionalInfo.FOUR_BYTES -> {
                        awaitBytes(4)
                        return NegativeInteger(null, tag, buffer.asSlice(readPos.getAndAdd(4) - 1, 5))
                    }
                    AdditionalInfo.EIGHT_BYTES -> {
                        awaitBytes(8)
                        return NegativeInteger(null, tag, buffer.asSlice(readPos.getAndAdd(8) - 1, 9))
                    }
                    AdditionalInfo.INDEFINITE -> {
                        throw CborException("Indefinite length not supported for positive integers")
                    }
                    AdditionalInfo.RESERVED -> {
                        throw CborException("Reserved additional information")
                    }
                }
            }
            CborMajorType.TAG -> {
                val additionalInfo = AdditionalInfo.ofByte(initialByte)
                when (additionalInfo) {
                    AdditionalInfo.DIRECT -> {
                        val cborTag = CborTag(initialByte.toULong() and 0x1fuL, tag, buffer.asSlice(readPos.get() - 1, 1))
                        return read(cborTag)
                    }
                    AdditionalInfo.ONE_BYTE -> {
                        awaitBytes(1)
                        val cborTag = CborTag(null, tag, buffer.asSlice(readPos.getAndAdd(1) - 1, 2))
                        return read(cborTag)
                    }
                    AdditionalInfo.TWO_BYTES -> {
                        awaitBytes(2)
                        val cborTag = CborTag(null, tag, buffer.asSlice(readPos.getAndAdd(2) - 1, 3))
                        return read(cborTag)
                    }
                    AdditionalInfo.FOUR_BYTES -> {
                        awaitBytes(4)
                        val cborTag = CborTag(null, tag, buffer.asSlice(readPos.getAndAdd(4) - 1, 5))
                        return read(cborTag)
                    }
                    AdditionalInfo.EIGHT_BYTES -> {
                        awaitBytes(8)
                        val cborTag = CborTag(null, tag, buffer.asSlice(readPos.getAndAdd(8) - 1, 9))
                        return read(cborTag)
                    }
                    AdditionalInfo.INDEFINITE -> {
                        throw CborException("Indefinite length not supported for tags")
                    }
                    AdditionalInfo.RESERVED -> {
                        throw CborException("Reserved additional information")
                    }
                }
            }
            else -> throw UnsupportedOperationException("Unsupported major type: $majorType")
        }
    }

    private suspend fun awaitBytes(n: Long) {
        while (writePos.get() - readPos.get() < n) {
            // Not enough bytes available to read. Wait for more.
            log.trace { "Not enough bytes available to read ($n). Wait for more." }
            semaphore.acquire()
        }
    }

    /**
     * Writes the given CBOR data bytes to the channel.
     */
    fun write(cbor: ByteBuffer) {
        val bytesToWrite = cbor.remaining().toLong()
        buffer.asSlice(writePos.get()).asByteBuffer().put(cbor)
        val offset = writePos.getAndAdd(bytesToWrite)
        byteBufferFlow.tryEmit(buffer.asSlice(offset, bytesToWrite).asByteBuffer())
        try {
            semaphore.release()
        } catch (_: IllegalStateException) {
        }
    }

    /**
     * Converts the CborDataItem into CBOR bytes and writes it to the channel.
     */
    fun write(
        dataItem: CborDataItem,
        buffer: ByteBuffer? = null
    ) {
        val buf = dataItem.encodeCbor(buffer)
        write(buf)
    }
}
