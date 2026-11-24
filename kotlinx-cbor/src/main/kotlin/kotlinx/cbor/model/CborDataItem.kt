package kotlinx.cbor.model

import kotlinx.cbor.CborException
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import java.lang.foreign.MemorySegment

/**
 * Represents a CBOR data item. This class is the base class for all CBOR data items. It contains the major type and
 * tag of the data item. The [encodeCbor] method is used to encode the data item to a CBOR byte array.
 */
abstract class CborDataItem internal constructor(
    val majorType: CborMajorType,
    val tag: CborTag? = null,
    @get:JvmSynthetic
    internal val cbor: MemorySegment?,
) {
    @JvmOverloads
    protected constructor(
        majorType: CborMajorType,
        tag: CborTag? = null,
    ) : this(majorType, tag, null)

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

    internal fun cborSnapshot(): MemorySegment? = cbor

    internal fun headerAdditionalInfo(): AdditionalInfo = additionalInfo

    internal inline fun encodedItemSize(bodySize: () -> ULong): ULong {
        val tagLength = tag?.encodedSize() ?: 0uL
        return (cborSnapshot()?.byteSize()?.toULong() ?: bodySize()) + tagLength
    }

    internal suspend inline fun encodeItem(
        buffer: LongByteBuffer?,
        requirePreallocatedBuffer: Boolean = false,
        encodeBody: (LongByteBuffer) -> Unit,
    ): LongByteBuffer {
        if (requirePreallocatedBuffer) {
            requireNotNull(buffer) { "You must provide a pre-allocated buffer for chunked encoding" }
        }
        val buf = buffer ?: LongByteBuffer.allocate(encodedSize().toLong())
        tag?.encodeCbor(buf)?.let { advanceWriteCursor(buf) }
        val snapshot = cborSnapshot()
        if (snapshot != null) {
            buf.put(snapshot.asLongByteBuffer())
        } else {
            encodeBody(buf)
        }
        return buf.flip()
    }

    internal fun writeDefiniteHeader(
        buf: LongByteBuffer,
        argument: ULong,
        info: AdditionalInfo = additionalInfo,
    ) {
        val majorBits = majorType.value shl 5
        when (info) {
            AdditionalInfo.DIRECT -> buf.put((majorBits or (argument.toInt() and 0x1f)).toByte())
            AdditionalInfo.ONE_BYTE -> {
                buf.put((majorBits or AdditionalInfo.ONE_BYTE.value).toByte())
                buf.put(argument.toByte())
            }
            AdditionalInfo.TWO_BYTES -> {
                buf.put((majorBits or AdditionalInfo.TWO_BYTES.value).toByte())
                buf.putShort(argument.toShort())
            }
            AdditionalInfo.FOUR_BYTES -> {
                buf.put((majorBits or AdditionalInfo.FOUR_BYTES.value).toByte())
                buf.putInt(argument.toInt())
            }
            AdditionalInfo.EIGHT_BYTES -> {
                buf.put((majorBits or AdditionalInfo.EIGHT_BYTES.value).toByte())
                buf.putLong(argument.toLong())
            }
            AdditionalInfo.INDEFINITE,
            AdditionalInfo.RESERVED -> {
                val typeName = javaClass.simpleName.ifEmpty { javaClass.superclass?.simpleName ?: "CborDataItem" }
                throw CborException("Invalid additional info for $typeName")
            }
        }
    }

    internal fun writeDefiniteBytes(
        buf: LongByteBuffer,
        payload: LongByteBuffer,
    ) {
        writeDefiniteHeader(buf, payload.limit.toULong())
        buf.put(payload.contentSlice().asLongByteBuffer())
    }

    internal fun advanceWriteCursor(buf: LongByteBuffer) {
        buf.position = buf.limit
        buf.limit = buf.capacity
    }

    internal suspend fun encodeChild(
        buf: LongByteBuffer,
        child: CborDataItem,
    ) {
        child.encodeCbor(buf)
        advanceWriteCursor(buf)
    }

    internal fun writeIndefiniteStart(buf: LongByteBuffer) {
        buf.put(((majorType.value shl 5) or AdditionalInfo.INDEFINITE.value).toByte())
    }

    internal fun writeBreak(buf: LongByteBuffer) {
        buf.put(((CborMajorType.OTHER.value shl 5) or AdditionalInfo.INDEFINITE.value).toByte())
    }

    internal inline fun writeIndefinite(
        buf: LongByteBuffer,
        writeItems: () -> Unit,
    ) {
        writeIndefiniteStart(buf)
        writeItems()
        writeBreak(buf)
    }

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

    /**
     * Formats this CBOR data item in RFC 8949 Section 8 diagnostic notation.
     *
     * When [includeEncodingIndicators] is `true`, emits RFC 8949 Section 8.1 encoding indicators
     * (`_0`..`_3` for non-preferred definite widths and `_1`..`_3` for IEEE 754 float widths).
     */
    @JvmOverloads
    fun toDiagnosticString(includeEncodingIndicators: Boolean = true): String =
        formatCborDiagnostic(this, includeEncodingIndicators = includeEncodingIndicators)

    override fun toString(): String = toDiagnosticString(includeEncodingIndicators = true)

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
