package kotlinx.cbor

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import kotlinx.cbor.buffer.LongCircularByteBuffer
import kotlinx.cbor.ktx.readByte
import kotlinx.cbor.model.*
import kotlinx.cbor.model.CborInteger.Companion.MINUS_ONE
import kotlinx.coroutines.flow.*
import java.nio.ByteBuffer
import kotlin.experimental.and

/**
 * A channel for reading and writing CBOR data items.
 *
 * @param bufferSize the size of the buffer to use for reading and writing CBOR data items.
 */
class CborChannel(bufferSize: Long) {
    private val log by lazy { KotlinLogging.logger { } }

    private val buffer: LongCircularByteBuffer = LongCircularByteBuffer.allocate(bufferSize)
    internal val readPos: Long get() = buffer.readPos
    internal val writePos: Long get() = buffer.writePos

    private val byteBufferFlow = MutableSharedFlow<LongByteBuffer>()

    suspend fun asCborDataItemFlow(): Flow<CborDataItem> {
        return flow {
            while (true) {
                emit(read())
            }
        }
    }

    fun asByteBufferFlow(): Flow<LongByteBuffer> = byteBufferFlow.asSharedFlow()

    private var lastLogTime = 0L

    /**
     * Reads a CBOR data item from the channel.
     */
    suspend fun read(tag: CborTag? = null): CborDataItem {
        log.trace { "readPos: ${buffer.readPos}" }
        log.trace { "writePos: ${buffer.writePos}" }
        val now = System.currentTimeMillis()
        if (now - lastLogTime > 1000) {
            log.info { "Reading from channel, bytes remaining: ${buffer.currentSize}" }
            lastLogTime = now
        }
        val startReadPos = buffer.readPos
        val initialByte = buffer.getByte()
        log.trace { "initialByte: ${initialByte.toHexString()}" }
        return when (CborMajorType.fromByte(initialByte)) {
            CborMajorType.POSITIVE_INTEGER -> readPositiveInteger(startReadPos, initialByte, tag)
            CborMajorType.NEGATIVE_INTEGER -> readNegativeInteger(startReadPos, initialByte, tag)
            CborMajorType.TAG -> readTag(startReadPos, initialByte, tag)
            CborMajorType.OTHER -> readOther(startReadPos, initialByte, tag)
            CborMajorType.BYTE_STRING -> readByteString(startReadPos, initialByte, tag)
            CborMajorType.TEXT_STRING -> readTextString(startReadPos, initialByte, tag)
            CborMajorType.ARRAY -> readArray(startReadPos, initialByte, tag)
            CborMajorType.MAP -> readMap(startReadPos, initialByte, tag)
        }
    }

    private suspend fun readPositiveInteger(
        startReadPos: Long,
        initialByte: Byte,
        tag: CborTag?
    ): CborInteger {
        val additionalInfo = AdditionalInfo.ofByte(initialByte)
        return when (additionalInfo) {
            AdditionalInfo.DIRECT -> {
                CborInteger(
                    (initialByte and 0x1f).toLong().toBigInteger(),
                    tag,
                    buffer.asSlice(startReadPos, 1)
                )
            }

            AdditionalInfo.ONE_BYTE -> {
                buffer.readSkip(1)
                CborInteger(null, tag, buffer.asSlice(startReadPos, 2))
            }

            AdditionalInfo.TWO_BYTES -> {
                buffer.readSkip(2)
                CborInteger(null, tag, buffer.asSlice(startReadPos, 3))
            }

            AdditionalInfo.FOUR_BYTES -> {
                buffer.readSkip(4)
                CborInteger(null, tag, buffer.asSlice(startReadPos, 5))
            }

            AdditionalInfo.EIGHT_BYTES -> {
                buffer.readSkip(8)
                CborInteger(null, tag, buffer.asSlice(startReadPos, 9))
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
        startReadPos: Long,
        initialByte: Byte,
        tag: CborTag?
    ): CborInteger {
        val additionalInfo = AdditionalInfo.ofByte(initialByte)
        return when (additionalInfo) {
            AdditionalInfo.DIRECT -> {
                CborInteger(
                    MINUS_ONE - (initialByte and 0x1f).toLong().toBigInteger(),
                    tag,
                    buffer.asSlice(startReadPos, 1)
                )
            }

            AdditionalInfo.ONE_BYTE -> {
                buffer.readSkip(1)
                CborInteger(null, tag, buffer.asSlice(startReadPos, 2))
            }

            AdditionalInfo.TWO_BYTES -> {
                buffer.readSkip(2)
                CborInteger(null, tag, buffer.asSlice(startReadPos, 3))
            }

            AdditionalInfo.FOUR_BYTES -> {
                buffer.readSkip(4)
                CborInteger(null, tag, buffer.asSlice(startReadPos, 5))
            }

            AdditionalInfo.EIGHT_BYTES -> {
                buffer.readSkip(8)
                CborInteger(null, tag, buffer.asSlice(startReadPos, 9))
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
        startReadPos: Long,
        initialByte: Byte,
        tag: CborTag?
    ): CborDataItem {
        val additionalInfo = AdditionalInfo.ofByte(initialByte)
        return when (additionalInfo) {
            AdditionalInfo.DIRECT -> {
                val cborTag = CborTag(initialByte.toUByte().toULong() and 0x1fuL, tag, buffer.asSlice(startReadPos, 1))
                read(cborTag)
            }

            AdditionalInfo.ONE_BYTE -> {
                buffer.readSkip(1)
                val cborTag = CborTag(null, tag, buffer.asSlice(startReadPos, 2))
                read(cborTag)
            }

            AdditionalInfo.TWO_BYTES -> {
                buffer.readSkip(2)
                val cborTag = CborTag(null, tag, buffer.asSlice(startReadPos, 3))
                read(cborTag)
            }

            AdditionalInfo.FOUR_BYTES -> {
                buffer.readSkip(4)
                val cborTag = CborTag(null, tag, buffer.asSlice(startReadPos, 5))
                read(cborTag)
            }

            AdditionalInfo.EIGHT_BYTES -> {
                buffer.readSkip(8)
                val cborTag = CborTag(null, tag, buffer.asSlice(startReadPos, 9))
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
        startReadPos: Long,
        initialByte: Byte,
        tag: CborTag?
    ): CborOther {
        val cborOtherType = CborOtherType.fromByte(initialByte)
        return when (cborOtherType) {
            CborOtherType.SIMPLE_VALUE -> {
                when (val cborSimpleValueType = CborSimpleValueType.ofByte(initialByte)) {
                    CborSimpleValueType.RESERVED -> throw CborException("Reserved simple value type")
                    CborSimpleValueType.UNALLOCATED -> CborSimpleValue((initialByte.toInt() and 0x1f).toByte(), tag)
                    else -> CborSimpleValue(cborSimpleValueType, tag)
                }
            }

            CborOtherType.SIMPLE_VALUE_NEXT_BYTE -> {
                buffer.readSkip(1)
                val cbor = buffer.asSlice(startReadPos, 2)
                val nextByte = cbor.readByte(1L).toByte()
                CborSimpleValue(nextByte, tag, cbor)
            }

            CborOtherType.IEEE_754_HALF_PRECISION_FLOAT -> {
                buffer.readSkip(2)
                val cbor = buffer.asSlice(startReadPos, 3)
                CborFloat(null, CborOtherType.IEEE_754_HALF_PRECISION_FLOAT, tag, cbor)
            }

            CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT -> {
                buffer.readSkip(4)
                val cbor = buffer.asSlice(startReadPos, 5)
                CborFloat(null, CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT, tag, cbor)
            }

            CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT -> {
                buffer.readSkip(8)
                val cbor = buffer.asSlice(startReadPos, 9)
                CborFloat(null, CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT, tag, cbor)
            }

            CborOtherType.BREAK -> {
                CborOther(CborOtherType.BREAK, tag)
            }
        }
    }

    private suspend fun readByteString(
        startReadPos: Long,
        initialByte: Byte,
        tag: CborTag?
    ): CborByteString {
        val additionalInfo = AdditionalInfo.ofByte(initialByte)

        return when (additionalInfo) {
            AdditionalInfo.DIRECT -> {
                val length = (initialByte and 0x1f).toLong()
                buffer.readSkip(length)
                CborByteString(null, tag, buffer.asSlice(startReadPos, length + 1))
            }

            AdditionalInfo.ONE_BYTE -> {
                val length = buffer.getByte().toUByte().toLong()
                buffer.readSkip(length)
                CborByteString(null, tag, buffer.asSlice(startReadPos, length + 2))
            }

            AdditionalInfo.TWO_BYTES -> {
                val length = buffer.getShort().toUShort().toLong()
                buffer.readSkip(length)
                CborByteString(null, tag, buffer.asSlice(startReadPos, length + 3))
            }

            AdditionalInfo.FOUR_BYTES -> {
                val length = buffer.getInt().toUInt().toLong()
                buffer.readSkip(length)
                CborByteString(null, tag, buffer.asSlice(startReadPos, length + 5))
            }

            AdditionalInfo.EIGHT_BYTES -> {
                val length = buffer.getLong()
                buffer.readSkip(length)
                CborByteString(null, tag, buffer.asSlice(startReadPos, length + 9))
            }

            AdditionalInfo.INDEFINITE -> {
                val chunks = mutableListOf<CborByteString>()
                while (true) {
                    val nextStartReadPos = buffer.readPos
                    val peekNextByte = buffer.getByte()
                    if (CborOtherType.fromByte(peekNextByte) == CborOtherType.BREAK) {
                        break
                    }
                    require(CborMajorType.fromByte(peekNextByte) == CborMajorType.BYTE_STRING) {
                        "Expected major type BYTE_STRING, but got ${CborMajorType.fromByte(peekNextByte)}"
                    }
                    chunks.add(readByteString(nextStartReadPos, peekNextByte, null))
                }
                CborByteString(
                    null,
                    tag,
                    buffer.asSlice(startReadPos, buffer.readPos - startReadPos),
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
        startReadPos: Long,
        initialByte: Byte,
        tag: CborTag?
    ): CborTextString {
        val additionalInfo = AdditionalInfo.ofByte(initialByte)

        return when (additionalInfo) {
            AdditionalInfo.DIRECT -> {
                val length = (initialByte and 0x1f).toLong()
                buffer.readSkip(length)
                CborTextString(null, tag, buffer.asSlice(startReadPos, length + 1))
            }

            AdditionalInfo.ONE_BYTE -> {
                val length = buffer.getByte().toUByte().toLong()
                buffer.readSkip(length)
                CborTextString(null, tag, buffer.asSlice(startReadPos, length + 2))
            }

            AdditionalInfo.TWO_BYTES -> {
                val length = buffer.getShort().toUShort().toLong()
                buffer.readSkip(length)
                CborTextString(null, tag, buffer.asSlice(startReadPos, length + 3))
            }

            AdditionalInfo.FOUR_BYTES -> {
                val length = buffer.getInt().toUInt().toLong()
                buffer.readSkip(length)
                CborTextString(null, tag, buffer.asSlice(startReadPos, length + 5))
            }

            AdditionalInfo.EIGHT_BYTES -> {
                val length = buffer.getLong()
                buffer.readSkip(length)
                CborTextString(null, tag, buffer.asSlice(startReadPos, length + 9))
            }

            AdditionalInfo.INDEFINITE -> {
                val chunks = mutableListOf<CborTextString>()
                while (true) {
                    val nextStartReadPos = buffer.readPos
                    val peekNextByte = buffer.getByte()
                    if (CborOtherType.fromByte(peekNextByte) == CborOtherType.BREAK) {
                        break
                    }
                    require(CborMajorType.fromByte(peekNextByte) == CborMajorType.TEXT_STRING) {
                        "Expected major type TEXT_STRING, but got ${CborMajorType.fromByte(peekNextByte)}"
                    }
                    chunks.add(readTextString(nextStartReadPos, peekNextByte, null))
                }
                CborTextString(
                    null,
                    tag,
                    buffer.asSlice(startReadPos, buffer.readPos - startReadPos),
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
        startReadPos: Long,
        initialByte: Byte,
        tag: CborTag?
    ): CborArray {
        val additionalInfo = AdditionalInfo.ofByte(initialByte)
        return when (additionalInfo) {
            AdditionalInfo.DIRECT -> {
                val length = (initialByte and 0x1f).toLong()
                val items = mutableListOf<CborDataItem>()
                for (i in 0 until length) {
                    items.add(read())
                }
                val newSize =
                    if (buffer.readPos < startReadPos) {
                        buffer.currentSize - startReadPos + buffer.readPos
                    } else {
                        buffer.readPos - startReadPos
                    }
                CborArray(items, tag, buffer.asSlice(startReadPos, newSize))
            }

            AdditionalInfo.ONE_BYTE -> {
                val length = buffer.getByte().toUByte().toLong()
                val items = mutableListOf<CborDataItem>()
                for (i in 0 until length) {
                    items.add(read())
                }
                val newSize =
                    if (buffer.readPos < startReadPos) {
                        buffer.currentSize - startReadPos + buffer.readPos
                    } else {
                        buffer.readPos - startReadPos
                    }
                CborArray(items, tag, buffer.asSlice(startReadPos, newSize))
            }

            AdditionalInfo.TWO_BYTES -> {
                val length = buffer.getShort().toUShort().toLong()
                val items = mutableListOf<CborDataItem>()
                for (i in 0 until length) {
                    items.add(read())
                }
                val newSize =
                    if (buffer.readPos < startReadPos) {
                        buffer.currentSize - startReadPos + buffer.readPos
                    } else {
                        buffer.readPos - startReadPos
                    }
                CborArray(items, tag, buffer.asSlice(startReadPos, newSize))
            }

            AdditionalInfo.FOUR_BYTES -> {
                val length = buffer.getInt().toUInt().toLong()
                val items = mutableListOf<CborDataItem>()
                for (i in 0 until length) {
                    items.add(read())
                }
                val newSize =
                    if (buffer.readPos < startReadPos) {
                        buffer.currentSize - startReadPos + buffer.readPos
                    } else {
                        buffer.readPos - startReadPos
                    }
                CborArray(items, tag, buffer.asSlice(startReadPos, newSize))
            }

            AdditionalInfo.EIGHT_BYTES -> {
                val length = buffer.getLong()
                val items = mutableListOf<CborDataItem>()
                for (i in 0 until length) {
                    items.add(read())
                }
                val newSize =
                    if (buffer.readPos < startReadPos) {
                        buffer.currentSize - startReadPos + buffer.readPos
                    } else {
                        buffer.readPos - startReadPos
                    }
                CborArray(items, tag, buffer.asSlice(startReadPos, newSize))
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
                val newSize =
                    if (buffer.readPos < startReadPos) {
                        buffer.currentSize - startReadPos + buffer.readPos
                    } else {
                        buffer.readPos - startReadPos
                    }
                CborArray(items, tag, buffer.asSlice(startReadPos, newSize), chunked = true)
            }

            AdditionalInfo.RESERVED -> {
                throw CborException("Reserved additional information")
            }
        }
    }

    private suspend fun readMap(
        startReadPos: Long,
        initialByte: Byte,
        tag: CborTag?
    ): CborMap {
        val additionalInfo = AdditionalInfo.ofByte(initialByte)
        return when (additionalInfo) {
            AdditionalInfo.DIRECT -> {
                val length = (initialByte and 0x1f).toLong()
                val items = mutableMapOf<CborDataItem, CborDataItem>()
                for (i in 0 until length) {
                    val key = read()
                    val value = read()
                    items[key] = value
                }
                val newSize =
                    if (buffer.readPos < startReadPos) {
                        buffer.currentSize - startReadPos + buffer.readPos
                    } else {
                        buffer.readPos - startReadPos
                    }
                CborMap(items, tag, buffer.asSlice(startReadPos, newSize))
            }

            AdditionalInfo.ONE_BYTE -> {
                val length = buffer.getByte().toUByte().toLong()
                val items = mutableMapOf<CborDataItem, CborDataItem>()
                for (i in 0 until length) {
                    val key = read()
                    val value = read()
                    items[key] = value
                }
                CborMap(items, tag)
                val newSize =
                    if (buffer.readPos < startReadPos) {
                        buffer.currentSize - startReadPos + buffer.readPos
                    } else {
                        buffer.readPos - startReadPos
                    }
                CborMap(items, tag, buffer.asSlice(startReadPos, newSize))
            }

            AdditionalInfo.TWO_BYTES -> {
                val length = buffer.getShort().toUShort().toLong()
                val items = mutableMapOf<CborDataItem, CborDataItem>()
                for (i in 0 until length) {
                    val key = read()
                    val value = read()
                    items[key] = value
                }
                val newSize =
                    if (buffer.readPos < startReadPos) {
                        buffer.currentSize - startReadPos + buffer.readPos
                    } else {
                        buffer.readPos - startReadPos
                    }
                CborMap(items, tag, buffer.asSlice(startReadPos, newSize))
            }

            AdditionalInfo.FOUR_BYTES -> {
                val length = buffer.getInt().toUInt().toLong()
                val items = mutableMapOf<CborDataItem, CborDataItem>()
                for (i in 0 until length) {
                    val key = read()
                    val value = read()
                    items[key] = value
                }
                val newSize =
                    if (buffer.readPos < startReadPos) {
                        buffer.currentSize - startReadPos + buffer.readPos
                    } else {
                        buffer.readPos - startReadPos
                    }
                CborMap(items, tag, buffer.asSlice(startReadPos, newSize))
            }

            AdditionalInfo.EIGHT_BYTES -> {
                val length = buffer.getLong()
                val items = mutableMapOf<CborDataItem, CborDataItem>()
                for (i in 0 until length) {
                    val key = read()
                    val value = read()
                    items[key] = value
                }
                val newSize =
                    if (buffer.readPos < startReadPos) {
                        buffer.currentSize - startReadPos + buffer.readPos
                    } else {
                        buffer.readPos - startReadPos
                    }
                CborMap(items, tag, buffer.asSlice(startReadPos, newSize))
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
                val newSize =
                    if (buffer.readPos < startReadPos) {
                        buffer.currentSize - startReadPos + buffer.readPos
                    } else {
                        buffer.readPos - startReadPos
                    }
                CborMap(items, tag, buffer.asSlice(startReadPos, newSize), chunked = true)
            }

            AdditionalInfo.RESERVED -> {
                throw CborException("Reserved additional information")
            }
        }
    }

    /**
     * Writes the given CBOR data bytes to the channel.
     */
    suspend fun write(cbor: LongByteBuffer) {
        val bytesToWrite = cbor.remaining()
        val startWritePos = buffer.writePos
        buffer.put(cbor)
        val longByteBuffer = buffer.asSlice(startWritePos, bytesToWrite).asLongByteBuffer()
        log.trace { "Wrote $longByteBuffer to channel" }
        byteBufferFlow.emit(longByteBuffer)
    }

    /**
     * Writes the given CBOR data bytes to the channel.
     */
    suspend fun write(cbor: ByteBuffer) {
        val bytesToWrite = cbor.remaining().toLong()
        val startWritePos = buffer.writePos
        buffer.put(cbor)
        val longByteBuffer = buffer.asSlice(startWritePos, bytesToWrite).asLongByteBuffer()
        log.trace { "Wrote $longByteBuffer to channel" }
        byteBufferFlow.emit(longByteBuffer)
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
