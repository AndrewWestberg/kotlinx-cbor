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
     * Encodes the data item to a CBOR byte array. If a buffer is provided, the data item will be encoded into
     * that buffer. If no buffer is provided, a new one will be allocated and re-allocated as needed. There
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

    /**
     * Compares the content of this data item to another data item. This method is used to compare the content of two
     * data items to determine if they are equal. This method should be overridden by subclasses to provide a
     * comparison of the content of the data item. We do not use the standard equals method because we want to
     * compare the content of the data item, not the object reference.
     */
    open suspend fun contentEquals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CborDataItem) return false

        if (majorType != other.majorType) return false
        if (tag == null && other.tag == null) return true
        if (tag != null && other.tag == null) return false
        if (tag == null) return false
        if (!tag!!.contentEquals(other.tag)) return false

        return true
    }
}
