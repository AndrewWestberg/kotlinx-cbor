package kotlinx.cbor.model

import kotlinx.cbor.buffer.LongByteBuffer
import java.lang.foreign.MemorySegment

/**
 * Represents a CBOR data item. This class is the base class for all CBOR data items. It contains the major type and
 * tag of the data item. The [encodeCbor] method is used to encode the data item to a CBOR byte array.
 */
abstract class CborDataItem(
    val majorType: CborMajorType,
    var tag: CborTag? = null,
    protected val cbor: MemorySegment? = null,
) {
    /**
     * Encodes the data item to a CBOR byte array. If a memory segment is provided, the data item will be encoded into
     * that segment. If no memory segment is provided, a new one will be allocated and re-allocated as needed. There
     * are performance benefits to providing a memory segment, so it is recommended to provide one if possible.
     */
    abstract suspend fun encodeCbor(buffer: LongByteBuffer? = null): LongByteBuffer

    /**
     * Returns the additional information for the data item. This method is used to calculate the additional information
     * in the cbor item header. Usually used to determine how many bytes are needed to encode the length of the data item.
     */
    abstract val additionalInfo: AdditionalInfo

    /**
     * Returns the length of the data item in bytes. This method is used to calculate the length of the data item when
     * encoding it to a CBOR byte array.
     */
    abstract fun encodedSize(): ULong

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CborDataItem) return false

        if (majorType != other.majorType) return false
        if (tag != other.tag) return false

        return true
    }

    override fun hashCode(): Int {
        var result = majorType.hashCode()
        result = 31 * result + (tag?.hashCode() ?: 0)
        return result
    }
}
