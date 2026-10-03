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

    override fun equals(other: Any?): Boolean = this === other || (other is CborDataItem && headerEquals(other))

    internal fun headerEquals(other: CborDataItem): Boolean {
        if (javaClass != other.javaClass || majorType != other.majorType) return false
        var left = tag
        var right = other.tag
        while (left != null && right != null) {
            if (left.ulongValue != right.ulongValue) return false
            left = left.tag
            right = right.tag
        }
        return left == null && right == null
    }

    override fun hashCode(): Int = headerHashCode()

    internal fun headerHashCode(): Int {
        var result = majorType.value
        var current = tag
        while (current != null) {
            result = 31 * result + current.ulongValue.hashCode()
            current = current.tag
        }
        return result
    }
}
