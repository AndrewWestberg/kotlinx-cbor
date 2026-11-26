package kotlinx.cbor.model

import kotlinx.cbor.CborException
import kotlinx.cbor.buffer.LongByteBuffer
import java.lang.foreign.MemorySegment

/**
 * Sealed base class for CBOR major-type-7 data items ([CborSimpleValue] and [CborFloat]).
 */
sealed class CborOther protected constructor(
    val type: CborOtherType,
    tag: CborTag?,
    rawSlice: Any?,
    trustedSlice: Boolean,
) : CborDataItem(CborMajorType.OTHER, tag, rawSlice) {
    init {
        val slice = cbor
        if (!trustedSlice && slice != null) {
            validateOtherSlice(slice, type, cborTypeName("CborOther"))
        }
    }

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

    @JvmSynthetic
    override fun encodedSize(): ULong =
        encodedItemSize {
            additionalInfo.headerSize(onIndefinite = { 1uL })
        }

    @Throws(CborException::class)
    override suspend fun encodeCbor(buffer: LongByteBuffer?): LongByteBuffer =
        encodeItem(buffer) { buf ->
            when (val self = this) {
                is CborSimpleValue -> {
                    if (self.cborSimpleValueType == CborSimpleValueType.RESERVED) {
                        throw CborException("Reserved simple value type")
                    }
                    val info =
                        when (self.type) {
                            CborOtherType.SIMPLE_VALUE -> AdditionalInfo.DIRECT
                            CborOtherType.SIMPLE_VALUE_NEXT_BYTE -> AdditionalInfo.ONE_BYTE
                            else -> throw CborException("Invalid simple value encoding type: ${self.type}")
                        }
                    writeDefiniteHeader(buf, self.unsignedValue.toULong(), info)
                }
                is CborFloat -> {
                    when (self.type) {
                        CborOtherType.IEEE_754_HALF_PRECISION_FLOAT ->
                            writeDefiniteHeader(buf, fromDouble(self.value).toULong(), AdditionalInfo.TWO_BYTES)
                        CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT ->
                            writeDefiniteHeader(buf, self.floatRawBits().toUInt().toULong(), AdditionalInfo.FOUR_BYTES)
                        CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT ->
                            writeDefiniteHeader(buf, self.value.toRawBits().toULong(), AdditionalInfo.EIGHT_BYTES)
                        else -> throw CborException("Invalid float encoding type: ${self.type}")
                    }
                }
            }
        }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        return super.equals(other)
    }

    override fun hashCode(): Int = super.hashCode()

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
