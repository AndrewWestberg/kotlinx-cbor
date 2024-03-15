package kotlinx.cbor.model

import kotlinx.cbor.CborException
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import java.lang.foreign.MemorySegment
import kotlin.experimental.and

/**
 * Represents a CBOR other value. This includes simple values, floats, and break.
 */
open class CborOther(
    val type: CborOtherType,
    tag: CborTag? = null,
    cbor: MemorySegment? = null,
) : CborDataItem(CborMajorType.OTHER, tag, cbor) {
    override suspend fun encodeCbor(buffer: LongByteBuffer?): LongByteBuffer {
        val encodedTagByteBuffer = tag?.encodeCbor(buffer)
        val encodedTagBufferSize = encodedTagByteBuffer?.remaining() ?: 0

        if (buffer != null && encodedTagByteBuffer == buffer) {
            // prepare the buffer for writing
            buffer.position(buffer.limit())
            buffer.limit(buffer.capacity())
        }

        val buf =
            buffer ?: LongByteBuffer.allocate(
                encodedTagBufferSize +
                    (
                        cbor?.asLongByteBuffer()?.remaining()
                            ?: when (type) {
                                CborOtherType.SIMPLE_VALUE -> 1
                                CborOtherType.SIMPLE_VALUE_NEXT_BYTE -> 2
                                CborOtherType.IEEE_754_HALF_PRECISION_FLOAT -> 3
                                CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT -> 5
                                CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT -> 9
                                CborOtherType.BREAK -> 1
                            }
                    )
            )

        if (buf != encodedTagByteBuffer) {
            // copy/write the value of any tag(s) first if it's not already written (same buffer)
            encodedTagByteBuffer?.let { buf.put(it) }
        }

        cbor?.let {
            // write the encoded cbor value if it already exists
            buf.put(it.asLongByteBuffer())
        } ?: run {
            // create the encoded cbor value if it doesn't exist
            when (type) {
                CborOtherType.SIMPLE_VALUE -> {
                    val cborSimpleValue = this as CborSimpleValue
                    when (cborSimpleValue.cborSimpleValueType) {
                        CborSimpleValueType.RESERVED -> throw CborException("Reserved simple value type")
                        else -> buf.put(((7 shl 5) or cborSimpleValue.value.toInt()).toByte())
                    }
                }

                CborOtherType.SIMPLE_VALUE_NEXT_BYTE -> {
                    val cborSimpleValueNextByte = this as CborSimpleValue
                    buf.put(((7 shl 5) or 24).toByte())
                    buf.put(cborSimpleValueNextByte.value.toByte())
                }
                CborOtherType.IEEE_754_HALF_PRECISION_FLOAT -> {
                    val cborFloat = this as CborFloat
                    val halfPrecisionFloatBits = fromFloat(cborFloat.value.toFloat())
                    buf.put(((7 shl 5) or 25).toByte())
                    buf.put(((halfPrecisionFloatBits ushr 8) and 0xff).toByte())
                    buf.put((halfPrecisionFloatBits and 0xff).toByte())
                }
                CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT -> {
                    val cborFloat = this as CborFloat
                    val singlePrecisionFloatBits = cborFloat.value.toFloat().toRawBits()
                    buf.put(((7 shl 5) or 26).toByte())
                    buf.put(((singlePrecisionFloatBits ushr 24) and 0xff).toByte())
                    buf.put(((singlePrecisionFloatBits ushr 16) and 0xff).toByte())
                    buf.put(((singlePrecisionFloatBits ushr 8) and 0xff).toByte())
                    buf.put((singlePrecisionFloatBits and 0xff).toByte())
                }
                CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT -> {
                    val cborFloat = this as CborFloat
                    val doublePrecisionFloatBits = cborFloat.value.toRawBits()
                    buf.put(((7 shl 5) or 27).toByte())
                    buf.put(((doublePrecisionFloatBits ushr 56) and 0xff).toByte())
                    buf.put(((doublePrecisionFloatBits ushr 48) and 0xff).toByte())
                    buf.put(((doublePrecisionFloatBits ushr 40) and 0xff).toByte())
                    buf.put(((doublePrecisionFloatBits ushr 32) and 0xff).toByte())
                    buf.put(((doublePrecisionFloatBits ushr 24) and 0xff).toByte())
                    buf.put(((doublePrecisionFloatBits ushr 16) and 0xff).toByte())
                    buf.put(((doublePrecisionFloatBits ushr 8) and 0xff).toByte())
                    buf.put((doublePrecisionFloatBits and 0xff).toByte())
                }
                CborOtherType.BREAK -> buf.put(((7 shl 5) or 0x1f).toByte())
            }
        }

        return buf.flip()
    }

    private fun fromFloat(floatValue: Float): Int {
        val floatBits = floatValue.toBits()
        val sign = floatBits ushr 16 and 0x8000
        var roundedValue = 0x1000 + floatBits and 0x7fffffff

        if (roundedValue >= 0x47800000) {
            if ((floatBits and 0x7fffffff) >= 0x47800000) {
                if (roundedValue < 0x7f800000) {
                    return sign or 0x7c00
                }
                return sign or 0x7c00 or (
                    (floatBits and 0x007fffff) ushr 13
                )
            }
            return sign or 0x7bff
        }
        if (roundedValue >= 0x38800000) {
            return sign or (roundedValue - 0x38000000 ushr 13)
        }
        if (roundedValue < 0x33000000) {
            return sign
        }
        roundedValue = (floatBits and 0x7fffffff) ushr 23
        return sign or (
            (floatBits and 0x7fffff or 0x800000) +
                (0x800000 ushr roundedValue - 102)
                ushr 126 - roundedValue
        )
    }
}
