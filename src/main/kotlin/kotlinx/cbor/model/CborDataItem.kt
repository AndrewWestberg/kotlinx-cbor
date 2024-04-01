package kotlinx.cbor.model

import kotlinx.cbor.buffer.LongByteBuffer
import java.lang.foreign.MemorySegment

/**
 * Represents a CBOR data item. This class is the base class for all CBOR data items. It contains the major type and
 * tag of the data item. The [encodeCbor] method is used to encode the data item to a CBOR byte array.
 */
abstract class CborDataItem(
    val majorType: CborMajorType,
    val tag: CborTag? = null,
    protected val cbor: MemorySegment? = null,
) {
    /**
     * Encodes the data item to a CBOR byte array. If a buffer is provided, the data item will be encoded into
     * that buffer. If no buffer is provided, a new one will be allocated and re-allocated as needed. There
     * are performance benefits to providing a memory segment, so it is recommended to provide one if possible.
     */
    abstract suspend fun encodeCbor(buffer: LongByteBuffer? = null): LongByteBuffer

    /**
     * Returns the additional information for the data item. This method is used to calculate the additional information
     * in the cbor item header. Usually used to determine how many bytes are needed to encode the length of the data item.
     */
    protected abstract val additionalInfo: AdditionalInfo

    /**
     * Returns the length of the data item in bytes. This method is used to calculate the length of the data item when
     * encoding it to a CBOR byte array.
     */
    abstract fun encodedSize(): ULong

//    override fun equals(other: Any?): Boolean {
//        if (this === other) return true
//        if (javaClass != other?.javaClass) return false
//
//        other as CborDataItem
//
//        if (majorType != other.majorType) return false
//        if (tag != other.tag) return false
//        if (cbor != null && other.cbor != null) {
//            if (cbor.mismatch(other.cbor) > -1L) return false
//        } else if (cbor != null || other.cbor != null) {
//            return false
//        }
//
//        return true
//    }
//
//    private var hashCode: Int? = null
//
//    override fun hashCode(): Int {
//        if (hashCode != null) return hashCode!!
//        var result = majorType.hashCode()
//        result = 31 * result + (tag?.hashCode() ?: 0)
//        val byteSize = cbor?.byteSize() ?: 0L
//        var i = 0L
//        while (i < byteSize) {
//            result = 31 * result + cbor!!.readByte(i).toInt()
//            i++
//        }
//        hashCode = result
//        return result
//    }
}
