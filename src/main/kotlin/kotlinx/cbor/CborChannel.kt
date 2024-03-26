package kotlinx.cbor

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import kotlinx.cbor.ktx.readByte
import kotlinx.cbor.ktx.readInt
import kotlinx.cbor.ktx.readLong
import kotlinx.cbor.ktx.readShort
import kotlinx.cbor.model.AdditionalInfo
import kotlinx.cbor.model.CborArray
import kotlinx.cbor.model.CborByteString
import kotlinx.cbor.model.CborDataItem
import kotlinx.cbor.model.CborFloat
import kotlinx.cbor.model.CborInteger
import kotlinx.cbor.model.CborInteger.Companion.MINUS_ONE
import kotlinx.cbor.model.CborMajorType
import kotlinx.cbor.model.CborMap
import kotlinx.cbor.model.CborOther
import kotlinx.cbor.model.CborOtherType
import kotlinx.cbor.model.CborSimpleValue
import kotlinx.cbor.model.CborSimpleValueType
import kotlinx.cbor.model.CborTag
import kotlinx.cbor.model.CborTextString
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Semaphore
import org.jetbrains.annotations.VisibleForTesting
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.util.concurrent.atomic.AtomicLong

/**
 * A channel for reading and writing CBOR data items.
 *
 * @param bufferSize the size of the buffer to use for reading and writing CBOR data items.
 */
class CborChannel(bufferSize: Long) {
    private val log by lazy { KotlinLogging.logger { } }

    private val semaphore = Semaphore(1, 1)

    @VisibleForTesting
    internal var readPos = AtomicLong(0L)

    @VisibleForTesting
    internal var writePos = AtomicLong(0L)
    private val buffer: MemorySegment by lazy { Arena.ofAuto().allocate(bufferSize) }
    private val byteBufferFlow = MutableSharedFlow<LongByteBuffer>()

    suspend fun asCborDataItemFlow(): Flow<CborDataItem> {
        return flow {
            while (true) {
                emit(read())
            }
        }
    }

    fun asByteBufferFlow(): Flow<LongByteBuffer> = byteBufferFlow.asSharedFlow()

    /**
     * Reads a CBOR data item from the channel.
     */
    suspend fun read(tag: CborTag? = null): CborDataItem {
        awaitBytes(1)
        log.trace { "readPos: ${readPos.get()}" }
        log.trace { "writePos: ${writePos.get()}" }
        val initialByte = buffer.readByte(readPos.getAndIncrement())
        log.trace { "initialByte: ${initialByte.toHexString()}" }
        return when (CborMajorType.fromByte(initialByte)) {
            CborMajorType.POSITIVE_INTEGER -> readPositiveInteger(initialByte, tag)
            CborMajorType.NEGATIVE_INTEGER -> readNegativeInteger(initialByte, tag)
            CborMajorType.TAG -> readTag(initialByte, tag)
            CborMajorType.OTHER -> readOther(initialByte, tag)
            CborMajorType.BYTE_STRING -> readByteString(initialByte, tag)
            CborMajorType.TEXT_STRING -> readTextString(initialByte, tag)
            CborMajorType.ARRAY -> readArray(initialByte, tag)
            CborMajorType.MAP -> readMap(initialByte, tag)
        }
    }

    private suspend fun readPositiveInteger(
        initialByte: UByte,
        tag: CborTag?
    ): CborInteger {
        val additionalInfo = AdditionalInfo.ofByte(initialByte)
        return when (additionalInfo) {
            AdditionalInfo.DIRECT -> {
                CborInteger(
                    (initialByte.toULong() and 0x1fuL).toLong().toBigInteger(),
                    tag,
                    buffer.asSlice(readPos.get() - 1, 1)
                )
            }

            AdditionalInfo.ONE_BYTE -> {
                awaitBytes(1)
                CborInteger(null, tag, buffer.asSlice(readPos.getAndAdd(1) - 1, 2))
            }

            AdditionalInfo.TWO_BYTES -> {
                awaitBytes(2)
                CborInteger(null, tag, buffer.asSlice(readPos.getAndAdd(2) - 1, 3))
            }

            AdditionalInfo.FOUR_BYTES -> {
                awaitBytes(4)
                CborInteger(null, tag, buffer.asSlice(readPos.getAndAdd(4) - 1, 5))
            }

            AdditionalInfo.EIGHT_BYTES -> {
                awaitBytes(8)
                CborInteger(null, tag, buffer.asSlice(readPos.getAndAdd(8) - 1, 9))
            }

            AdditionalInfo.INDEFINITE -> {
                throw CborException("Indefinite length not supported for positive integers")
            }

            AdditionalInfo.RESERVED -> {
                throw CborException("Reserved additional information")
            }
        }
    }

    private suspend fun readNegativeInteger(
        initialByte: UByte,
        tag: CborTag?
    ): CborInteger {
        val additionalInfo = AdditionalInfo.ofByte(initialByte)
        return when (additionalInfo) {
            AdditionalInfo.DIRECT -> {
                CborInteger(
                    MINUS_ONE - (initialByte.toULong() and 0x1fuL).toLong().toBigInteger(),
                    tag,
                    buffer.asSlice(readPos.get() - 1, 1)
                )
            }

            AdditionalInfo.ONE_BYTE -> {
                awaitBytes(1)
                CborInteger(null, tag, buffer.asSlice(readPos.getAndAdd(1) - 1, 2))
            }

            AdditionalInfo.TWO_BYTES -> {
                awaitBytes(2)
                CborInteger(null, tag, buffer.asSlice(readPos.getAndAdd(2) - 1, 3))
            }

            AdditionalInfo.FOUR_BYTES -> {
                awaitBytes(4)
                CborInteger(null, tag, buffer.asSlice(readPos.getAndAdd(4) - 1, 5))
            }

            AdditionalInfo.EIGHT_BYTES -> {
                awaitBytes(8)
                CborInteger(null, tag, buffer.asSlice(readPos.getAndAdd(8) - 1, 9))
            }

            AdditionalInfo.INDEFINITE -> {
                throw CborException("Indefinite length not supported for positive integers")
            }

            AdditionalInfo.RESERVED -> {
                throw CborException("Reserved additional information")
            }
        }
    }

    private suspend fun readTag(
        initialByte: UByte,
        tag: CborTag?
    ): CborDataItem {
        val additionalInfo = AdditionalInfo.ofByte(initialByte)
        return when (additionalInfo) {
            AdditionalInfo.DIRECT -> {
                val cborTag = CborTag(initialByte.toULong() and 0x1fuL, tag, buffer.asSlice(readPos.get() - 1, 1))
                read(cborTag)
            }

            AdditionalInfo.ONE_BYTE -> {
                awaitBytes(1)
                val cborTag = CborTag(null, tag, buffer.asSlice(readPos.getAndAdd(1) - 1, 2))
                read(cborTag)
            }

            AdditionalInfo.TWO_BYTES -> {
                awaitBytes(2)
                val cborTag = CborTag(null, tag, buffer.asSlice(readPos.getAndAdd(2) - 1, 3))
                read(cborTag)
            }

            AdditionalInfo.FOUR_BYTES -> {
                awaitBytes(4)
                val cborTag = CborTag(null, tag, buffer.asSlice(readPos.getAndAdd(4) - 1, 5))
                read(cborTag)
            }

            AdditionalInfo.EIGHT_BYTES -> {
                awaitBytes(8)
                val cborTag = CborTag(null, tag, buffer.asSlice(readPos.getAndAdd(8) - 1, 9))
                read(cborTag)
            }

            AdditionalInfo.INDEFINITE -> {
                throw CborException("Indefinite length not supported for tags")
            }

            AdditionalInfo.RESERVED -> {
                throw CborException("Reserved additional information")
            }
        }
    }

    private suspend fun readOther(
        initialByte: UByte,
        tag: CborTag?
    ): CborOther {
        val cborOtherType = CborOtherType.ofByte(initialByte)
        return when (cborOtherType) {
            CborOtherType.SIMPLE_VALUE -> {
                when (val cborSimpleValueType = CborSimpleValueType.ofByte(initialByte)) {
                    CborSimpleValueType.RESERVED -> throw CborException("Reserved simple value type")
                    CborSimpleValueType.UNALLOCATED -> CborSimpleValue(initialByte and 0x1fu, tag)
                    else -> CborSimpleValue(cborSimpleValueType, tag)
                }
            }

            CborOtherType.SIMPLE_VALUE_NEXT_BYTE -> {
                awaitBytes(1)
                val cbor = buffer.asSlice(readPos.getAndAdd(1) - 1, 2)
                val nextByte = cbor.readByte(1L)
                CborSimpleValue(nextByte, tag, cbor)
            }

            CborOtherType.IEEE_754_HALF_PRECISION_FLOAT -> {
                awaitBytes(2)
                val cbor = buffer.asSlice(readPos.getAndAdd(2) - 1, 3)
                CborFloat(null, CborOtherType.IEEE_754_HALF_PRECISION_FLOAT, tag, cbor)
            }

            CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT -> {
                awaitBytes(4)
                val cbor = buffer.asSlice(readPos.getAndAdd(4) - 1, 5)
                CborFloat(null, CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT, tag, cbor)
            }

            CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT -> {
                awaitBytes(8)
                val cbor = buffer.asSlice(readPos.getAndAdd(8) - 1, 9)
                CborFloat(null, CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT, tag, cbor)
            }

            CborOtherType.BREAK -> {
                CborOther(CborOtherType.BREAK, tag)
            }
        }
    }

    private suspend fun readByteString(
        initialByte: UByte,
        tag: CborTag?
    ): CborByteString {
        val additionalInfo = AdditionalInfo.ofByte(initialByte)

        return when (additionalInfo) {
            AdditionalInfo.DIRECT -> {
                val length = (initialByte.toULong() and 0x1fuL).toLong()
                awaitBytes(length)
                CborByteString(null, tag, buffer.asSlice(readPos.getAndAdd(length) - 1, length + 1))
            }

            AdditionalInfo.ONE_BYTE -> {
                awaitBytes(1)
                val length = buffer.readByte(readPos.getAndAdd(1)).toLong()
                awaitBytes(length)
                CborByteString(null, tag, buffer.asSlice(readPos.getAndAdd(length) - 1, length + 2))
            }

            AdditionalInfo.TWO_BYTES -> {
                awaitBytes(2)
                val length = buffer.readShort(readPos.getAndAdd(2)).toLong()
                awaitBytes(length)
                CborByteString(null, tag, buffer.asSlice(readPos.getAndAdd(length) - 1, length + 3))
            }

            AdditionalInfo.FOUR_BYTES -> {
                awaitBytes(4)
                val length = buffer.readInt(readPos.getAndAdd(4)).toLong()
                awaitBytes(length)
                CborByteString(null, tag, buffer.asSlice(readPos.getAndAdd(length) - 1, length + 5))
            }

            AdditionalInfo.EIGHT_BYTES -> {
                awaitBytes(8)
                val length = buffer.readLong(readPos.getAndAdd(8)).toLong()
                awaitBytes(length)
                CborByteString(null, tag, buffer.asSlice(readPos.getAndAdd(length) - 1, length + 9))
            }

            AdditionalInfo.INDEFINITE -> {
                val sliceStart = readPos.get() - 1
                val chunks = mutableListOf<CborByteString>()
                while (true) {
                    awaitBytes(1)
                    val peekNextByte = buffer.readByte(readPos.getAndIncrement())
                    if (CborOtherType.ofByte(peekNextByte) == CborOtherType.BREAK) {
                        break
                    }
                    require(CborMajorType.fromByte(peekNextByte) == CborMajorType.BYTE_STRING) {
                        "Expected major type BYTE_STRING, but got ${CborMajorType.fromByte(peekNextByte)}"
                    }
                    chunks.add(readByteString(peekNextByte, null))
                }
                CborByteString(
                    null,
                    tag,
                    buffer.asSlice(sliceStart, readPos.get() - sliceStart),
                    chunked = true,
                    chunks = chunks
                )
            }

            AdditionalInfo.RESERVED -> {
                throw CborException("Reserved additional information")
            }
        }
    }

    private suspend fun readTextString(
        initialByte: UByte,
        tag: CborTag?
    ): CborTextString {
        val additionalInfo = AdditionalInfo.ofByte(initialByte)

        return when (additionalInfo) {
            AdditionalInfo.DIRECT -> {
                val length = (initialByte.toULong() and 0x1fuL).toLong()
                awaitBytes(length)
                CborTextString(null, tag, buffer.asSlice(readPos.getAndAdd(length) - 1, length + 1))
            }

            AdditionalInfo.ONE_BYTE -> {
                awaitBytes(1)
                val length = buffer.readByte(readPos.getAndAdd(1)).toLong()
                awaitBytes(length)
                CborTextString(null, tag, buffer.asSlice(readPos.getAndAdd(length) - 1, length + 2))
            }

            AdditionalInfo.TWO_BYTES -> {
                awaitBytes(2)
                val length = buffer.readShort(readPos.getAndAdd(2)).toLong()
                awaitBytes(length)
                CborTextString(null, tag, buffer.asSlice(readPos.getAndAdd(length) - 1, length + 3))
            }

            AdditionalInfo.FOUR_BYTES -> {
                awaitBytes(4)
                val length = buffer.readInt(readPos.getAndAdd(4)).toLong()
                awaitBytes(length)
                CborTextString(null, tag, buffer.asSlice(readPos.getAndAdd(length) - 1, length + 5))
            }

            AdditionalInfo.EIGHT_BYTES -> {
                awaitBytes(8)
                val length = buffer.readLong(readPos.getAndAdd(8)).toLong()
                awaitBytes(length)
                CborTextString(null, tag, buffer.asSlice(readPos.getAndAdd(length) - 1, length + 9))
            }

            AdditionalInfo.INDEFINITE -> {
                val sliceStart = readPos.get() - 1
                val chunks = mutableListOf<CborTextString>()
                while (true) {
                    awaitBytes(1)
                    val peekNextByte = buffer.readByte(readPos.getAndIncrement())
                    if (CborOtherType.ofByte(peekNextByte) == CborOtherType.BREAK) {
                        break
                    }
                    require(CborMajorType.fromByte(peekNextByte) == CborMajorType.TEXT_STRING) {
                        "Expected major type TEXT_STRING, but got ${CborMajorType.fromByte(peekNextByte)}"
                    }
                    chunks.add(readTextString(peekNextByte, null))
                }
                CborTextString(
                    null,
                    tag,
                    buffer.asSlice(sliceStart, readPos.get() - sliceStart),
                    chunked = true,
                    chunks = chunks
                )
            }

            AdditionalInfo.RESERVED -> {
                throw CborException("Reserved additional information")
            }
        }
    }

    private suspend fun readArray(
        initialByte: UByte,
        tag: CborTag?
    ): CborArray {
        val additionalInfo = AdditionalInfo.ofByte(initialByte)
        return when (additionalInfo) {
            AdditionalInfo.DIRECT -> {
                val length = (initialByte.toULong() and 0x1fuL).toLong()
                val items = mutableListOf<CborDataItem>()
                for (i in 0 until length) {
                    items.add(read())
                }
                CborArray(items, tag)
            }

            AdditionalInfo.ONE_BYTE -> {
                awaitBytes(1)
                val length = buffer.readByte(readPos.getAndAdd(1)).toLong()
                val items = mutableListOf<CborDataItem>()
                for (i in 0 until length) {
                    items.add(read())
                }
                CborArray(items, tag)
            }

            AdditionalInfo.TWO_BYTES -> {
                awaitBytes(2)
                val length = buffer.readShort(readPos.getAndAdd(2)).toLong()
                val items = mutableListOf<CborDataItem>()
                for (i in 0 until length) {
                    items.add(read())
                }
                CborArray(items, tag)
            }

            AdditionalInfo.FOUR_BYTES -> {
                awaitBytes(4)
                val length = buffer.readInt(readPos.getAndAdd(4)).toLong()
                val items = mutableListOf<CborDataItem>()
                for (i in 0 until length) {
                    items.add(read())
                }
                CborArray(items, tag)
            }

            AdditionalInfo.EIGHT_BYTES -> {
                awaitBytes(8)
                val length = buffer.readLong(readPos.getAndAdd(8)).toLong()
                val items = mutableListOf<CborDataItem>()
                for (i in 0 until length) {
                    items.add(read())
                }
                CborArray(items, tag)
            }

            AdditionalInfo.INDEFINITE -> {
                val items = mutableListOf<CborDataItem>()
                while (true) {
                    val nextItem = read()
                    if (nextItem is CborOther && nextItem.type == CborOtherType.BREAK) {
                        break
                    }
                    items.add(nextItem)
                }
                CborArray(items, tag, chunked = true)
            }

            AdditionalInfo.RESERVED -> {
                throw CborException("Reserved additional information")
            }
        }
    }

    private suspend fun readMap(
        initialByte: UByte,
        tag: CborTag?
    ): CborMap {
        val additionalInfo = AdditionalInfo.ofByte(initialByte)
        return when (additionalInfo) {
            AdditionalInfo.DIRECT -> {
                val length = (initialByte.toULong() and 0x1fuL).toLong()
                val items = mutableMapOf<CborDataItem, CborDataItem>()
                for (i in 0 until length) {
                    val key = read()
                    val value = read()
                    items[key] = value
                }
                CborMap(items, tag)
            }

            AdditionalInfo.ONE_BYTE -> {
                awaitBytes(1)
                val length = buffer.readByte(readPos.getAndAdd(1)).toLong()
                val items = mutableMapOf<CborDataItem, CborDataItem>()
                for (i in 0 until length) {
                    val key = read()
                    val value = read()
                    items[key] = value
                }
                CborMap(items, tag)
            }

            AdditionalInfo.TWO_BYTES -> {
                awaitBytes(2)
                val length = buffer.readShort(readPos.getAndAdd(2)).toLong()
                val items = mutableMapOf<CborDataItem, CborDataItem>()
                for (i in 0 until length) {
                    val key = read()
                    val value = read()
                    items[key] = value
                }
                CborMap(items, tag)
            }

            AdditionalInfo.FOUR_BYTES -> {
                awaitBytes(4)
                val length = buffer.readInt(readPos.getAndAdd(4)).toLong()
                val items = mutableMapOf<CborDataItem, CborDataItem>()
                for (i in 0 until length) {
                    val key = read()
                    val value = read()
                    items[key] = value
                }
                CborMap(items, tag)
            }

            AdditionalInfo.EIGHT_BYTES -> {
                awaitBytes(8)
                val length = buffer.readLong(readPos.getAndAdd(8)).toLong()
                val items = mutableMapOf<CborDataItem, CborDataItem>()
                for (i in 0 until length) {
                    val key = read()
                    val value = read()
                    items[key] = value
                }
                CborMap(items, tag)
            }

            AdditionalInfo.INDEFINITE -> {
                val items = mutableMapOf<CborDataItem, CborDataItem>()
                while (true) {
                    val nextKey = read()
                    if (nextKey is CborOther && nextKey.type == CborOtherType.BREAK) {
                        break
                    }
                    val nextValue = read()
                    items[nextKey] = nextValue
                }
                CborMap(items, tag, chunked = true)
            }

            AdditionalInfo.RESERVED -> {
                throw CborException("Reserved additional information")
            }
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
    suspend fun write(cbor: LongByteBuffer) {
        val bytesToWrite = cbor.remaining()
        buffer.asSlice(writePos.get()).asLongByteBuffer().put(cbor)
        val offset = writePos.getAndAdd(bytesToWrite)
        val longByteBuffer = buffer.asSlice(offset, bytesToWrite).asLongByteBuffer()
        log.trace { "Wrote $longByteBuffer to channel" }
        byteBufferFlow.emit(longByteBuffer)
        try {
            semaphore.release()
        } catch (_: IllegalStateException) {
        }
    }

    /**
     * Converts the CborDataItem into CBOR bytes and writes it to the channel.
     */
    suspend fun write(
        dataItem: CborDataItem,
        buffer: LongByteBuffer? = null
    ) {
        val buf = dataItem.encodeCbor(buffer)
        // await at least one subscriber
        byteBufferFlow.subscriptionCount.first { it > 0 }
        write(buf)
    }
}
