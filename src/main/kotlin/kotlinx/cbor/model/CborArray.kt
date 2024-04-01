package kotlinx.cbor.model

import kotlinx.cbor.CborException
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import java.lang.foreign.MemorySegment

class CborArray(
    private val items: MutableList<CborDataItem> = mutableListOf(),
    tag: CborTag? = null,
    cbor: MemorySegment? = null,
    val chunked: Boolean = false,
    private val chunkWriterFlow: Flow<CborDataItem> = flow {},
) : CborDataItem(CborMajorType.ARRAY, tag, cbor), MutableList<CborDataItem> by items {
    override val additionalInfo: AdditionalInfo by lazy {
        if (chunked) {
            AdditionalInfo.INDEFINITE
        } else {
            val length = items.size.toULong()
            when (length) {
                in 0uL..23uL -> AdditionalInfo.DIRECT
                in 24uL..255uL -> AdditionalInfo.ONE_BYTE
                in 256uL..65535uL -> AdditionalInfo.TWO_BYTES
                in 65536uL..4294967295uL -> AdditionalInfo.FOUR_BYTES
                else -> AdditionalInfo.EIGHT_BYTES
            }
        }
    }

    override fun encodedSize(): ULong {
        val tagLength = tag?.encodedSize() ?: 0uL
        return (
            cbor?.asLongByteBuffer()?.remaining()?.toULong() ?: run {
                val headerLength =
                    when (additionalInfo) {
                        AdditionalInfo.DIRECT -> 1uL
                        AdditionalInfo.ONE_BYTE -> 2uL
                        AdditionalInfo.TWO_BYTES -> 3uL
                        AdditionalInfo.FOUR_BYTES -> 5uL
                        AdditionalInfo.EIGHT_BYTES -> 9uL
                        // BREAK character to mark end of the chunks
                        AdditionalInfo.INDEFINITE -> 2uL
                        AdditionalInfo.RESERVED -> throw CborException("Reserved additional information")
                    }
                headerLength + items.sumOf { it.encodedSize() }
            }
        ) + tagLength
    }

    override suspend fun encodeCbor(buffer: LongByteBuffer?): LongByteBuffer {
        val encodedTagByteBuffer = tag?.encodeCbor(buffer)

        if (buffer != null && encodedTagByteBuffer == buffer) {
            // prepare the buffer for writing
            buffer.position(buffer.limit())
            buffer.limit(buffer.capacity())
        }

        if (chunked) {
            requireNotNull(buffer) { "You must provide a pre-allocated buffer for chunked encoding" }
        }

        val buf = buffer ?: LongByteBuffer.allocate(encodedSize().toLong())

        if (buf != encodedTagByteBuffer) {
            // copy/write the value of any tag(s) first if it's not already written (same buffer)
            encodedTagByteBuffer?.let { buf.put(it) }
        }

        cbor?.let {
            // write the encoded cbor value if it already exists
            buf.put(it.asLongByteBuffer())
        } ?: run {
            if (chunked) {
                buf.put(((majorType.value shl 5) or AdditionalInfo.INDEFINITE.value).toByte())
                val flow =
                    if (items.isEmpty()) {
                        chunkWriterFlow
                    } else {
                        items.asFlow()
                    }
                flow.collect { cborDataItem ->
                    cborDataItem.encodeCbor(buf)
                    // prepare the buffer for continued writing
                    buf.position(buf.limit())
                    buf.limit(buf.capacity())
                }
                // BREAK character to mark end of the chunks
                buf.put(((CborMajorType.OTHER.value shl 5) or AdditionalInfo.INDEFINITE.value).toByte())
            } else {
                // create the encoded cbor value if it doesn't exist
                val length = items.size
                when (additionalInfo) {
                    AdditionalInfo.DIRECT -> {
                        buf.put(((majorType.value shl 5) or (length and 0x1f)).toByte())
                    }

                    AdditionalInfo.ONE_BYTE -> {
                        buf.put(((majorType.value shl 5) or AdditionalInfo.ONE_BYTE.value).toByte())
                        buf.put(length.toByte())
                    }

                    AdditionalInfo.TWO_BYTES -> {
                        buf.put(((majorType.value shl 5) or AdditionalInfo.TWO_BYTES.value).toByte())
                        buf.putShort(length.toShort())
                    }

                    AdditionalInfo.FOUR_BYTES -> {
                        buf.put(((majorType.value shl 5) or AdditionalInfo.FOUR_BYTES.value).toByte())
                        buf.putInt(length.toInt())
                    }

                    AdditionalInfo.EIGHT_BYTES -> {
                        buf.put(((majorType.value shl 5) or AdditionalInfo.EIGHT_BYTES.value).toByte())
                        buf.putLong(length.toLong())
                    }

                    else -> throw CborException("Invalid additional info for CborArray")
                }
                items.forEach {
                    it.encodeCbor(buf)
                    // prepare the buffer for continued writing
                    buf.position(buf.limit())
                    buf.limit(buf.capacity())
                }
            }
        }
        return buf.flip()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        if (cbor != null && (other as CborArray).cbor != null) {
            // if both have cbor, compare them directly
            return cbor.mismatch(other.cbor) < 0L
        }
        if (!super.equals(other)) return false

        other as CborArray

        if (chunked != other.chunked) return false
        if (chunked) {
            val myList = items.ifEmpty { runBlocking { chunkWriterFlow.toList().also { items.addAll(it) } } }
            val otherList = other.items.ifEmpty { runBlocking { other.chunkWriterFlow.toList().also { other.items.addAll(it) } } }
            if (myList.size != otherList.size) return false
            myList.forEachIndexed { index, item ->
                if (item != otherList[index]) return false
            }
        } else {
            if (items.size != other.size) return false
            items.forEachIndexed { index, item ->
                if (item != other[index]) return false
            }
        }

        return true
    }

    private var hashCode: Int? = null

//    override fun hashCode(): Int {
//        if (hashCode != null) return hashCode!!
//        var result = super.hashCode()
//        result = 31 * result + chunked.hashCode()
//        if (chunked) {
//            val myList = items.ifEmpty { runBlocking { chunkWriterFlow.toList().also { items.addAll(it) } } }
//            myList.forEach {
//                result = 31 * result + it.hashCode()
//            }
//        } else {
//            items.forEach {
//                result = 31 * result + it.hashCode()
//            }
//        }
//        hashCode = result
//        return result
//    }

    override fun toString(): String {
        return "CborArray(items=$items, tag=$tag, chunked=$chunked)"
    }
}
