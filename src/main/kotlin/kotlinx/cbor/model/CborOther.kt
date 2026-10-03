package kotlinx.cbor.model

import kotlinx.cbor.CborException
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import java.lang.foreign.MemorySegment

/**
 * Represents a CBOR other value. This includes simple values, floats, and break.
 */
open class CborOther(
    val type: CborOtherType,
    tag: CborTag? = null,
    cbor: MemorySegment? = null,
) : CborDataItem(CborMajorType.OTHER, tag, cbor) {
    override val additionalInfo: AdditionalInfo
        get() =
            when (type) {
                CborOtherType.SIMPLE_VALUE -> AdditionalInfo.DIRECT
                CborOtherType.SIMPLE_VALUE_NEXT_BYTE -> AdditionalInfo.ONE_BYTE
                CborOtherType.IEEE_754_HALF_PRECISION_FLOAT -> AdditionalInfo.TWO_BYTES
                CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT -> AdditionalInfo.FOUR_BYTES
                CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT -> AdditionalInfo.EIGHT_BYTES
                CborOtherType.BREAK -> AdditionalInfo.DIRECT
            }

    override fun encodedSize(): ULong {
        val tagLength = tag?.encodedSize() ?: 0uL
        return (
            cbor?.byteSize()?.toULong() ?: run {
                val headerAndEncodedValueLength =
                    when (additionalInfo) {
                        AdditionalInfo.DIRECT -> 1uL
                        AdditionalInfo.ONE_BYTE -> 2uL
                        AdditionalInfo.TWO_BYTES -> 3uL
                        AdditionalInfo.FOUR_BYTES -> 5uL
                        AdditionalInfo.EIGHT_BYTES -> 9uL
                        AdditionalInfo.INDEFINITE -> 1uL
                        AdditionalInfo.RESERVED -> throw CborException("Reserved additional information")
                    }
                headerAndEncodedValueLength
            }
        ) + tagLength
    }

    override suspend fun encodeCbor(buffer: LongByteBuffer?): LongByteBuffer {
        val encodedTagByteBuffer = tag?.encodeCbor(buffer)

        if (buffer != null && encodedTagByteBuffer === buffer) {
            // prepare the buffer for writing
            buffer.position(buffer.limit())
            buffer.limit(buffer.capacity())
        }

        val buf = buffer ?: LongByteBuffer.allocate(encodedSize().toLong())

        if (buf !== encodedTagByteBuffer) {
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
                    val halfPrecisionFloatBits = fromDouble(cborFloat.value)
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

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        if (!super.equals(other)) return false

        other as CborOther

        return javaClass != CborOther::class.java || type == other.type
    }

    override fun hashCode(): Int = if (javaClass == CborOther::class.java) 31 * super.hashCode() + type.hashCode() else super.hashCode()

    private fun fromDouble(value: Double): Int {
        val bits = value.toRawBits()
        val sign = ((bits ushr 48) and 0x8000).toInt()
        val exponent = ((bits ushr 52) and 0x7ff).toInt() - 1023
        val fraction = bits and 0x000fffffffffffffL
        if (exponent == 1024) {
            return sign or 0x7c00 or
                if (fraction == 0L) {
                    0
                } else {
                    (fraction ushr 42).toInt().coerceAtLeast(1)
                }
        }
        if (exponent > 15) return sign or 0x7c00
        if (exponent < -25) return sign
        val significand = fraction or (1L shl 52)
        val shift = if (exponent >= -14) 42 else 28 - exponent
        var rounded = significand ushr shift
        val remainder = significand and ((1L shl shift) - 1)
        val halfway = 1L shl (shift - 1)
        if (remainder > halfway || (remainder == halfway && (rounded and 1L) != 0L)) rounded++
        return sign or
            if (exponent >= -14) {
                ((exponent + 15) shl 10) + rounded.toInt() - 1024
            } else {
                rounded.toInt()
            }
    }
}
