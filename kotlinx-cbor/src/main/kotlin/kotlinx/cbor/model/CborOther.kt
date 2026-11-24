package kotlinx.cbor.model

import kotlinx.cbor.CborException
import kotlinx.cbor.buffer.LongByteBuffer
import java.lang.foreign.MemorySegment

/**
 * Represents a CBOR other value. This includes simple values, floats, and break.
 */
open class CborOther internal constructor(
    val type: CborOtherType,
    tag: CborTag?,
    cbor: MemorySegment?,
    trustedSlice: Boolean,
) : CborDataItem(CborMajorType.OTHER, tag, cbor) {
    internal constructor(
        type: CborOtherType,
        tag: CborTag? = null,
        cbor: MemorySegment?,
    ) : this(type, tag, cbor, trustedSlice = false)

    internal constructor(
        trusted: TrustedSlice,
        type: CborOtherType,
        tag: CborTag?,
        cbor: MemorySegment,
    ) : this(type, tag, cbor, trustedSlice = trusted === TrustedSlice)

    init {
        if (!trustedSlice && cbor != null) {
            validateOtherSlice(cbor, type, cborTypeName("CborOther"))
        }
    }

    @JvmOverloads
    protected constructor(
        type: CborOtherType,
        tag: CborTag? = null,
    ) : this(type, tag, null, trustedSlice = true)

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

    override fun encodedSize(): ULong =
        encodedItemSize {
            additionalInfo.headerSize(onIndefinite = { 1uL })
        }

    override suspend fun encodeCbor(buffer: LongByteBuffer?): LongByteBuffer =
        encodeItem(buffer) { buf ->
            when (type) {
                CborOtherType.SIMPLE_VALUE -> {
                    val cborSimpleValue = this as CborSimpleValue
                    if (cborSimpleValue.cborSimpleValueType == CborSimpleValueType.RESERVED) {
                        throw CborException("Reserved simple value type")
                    }
                    writeDefiniteHeader(buf, cborSimpleValue.unsignedValue.toULong(), AdditionalInfo.DIRECT)
                }
                CborOtherType.SIMPLE_VALUE_NEXT_BYTE -> {
                    val cborSimpleValueNextByte = this as CborSimpleValue
                    if (cborSimpleValueNextByte.cborSimpleValueType == CborSimpleValueType.RESERVED) {
                        throw CborException("Reserved simple value type")
                    }
                    writeDefiniteHeader(buf, cborSimpleValueNextByte.unsignedValue.toULong(), AdditionalInfo.ONE_BYTE)
                }
                CborOtherType.IEEE_754_HALF_PRECISION_FLOAT -> {
                    val cborFloat = this as CborFloat
                    writeDefiniteHeader(buf, fromDouble(cborFloat.value).toULong(), AdditionalInfo.TWO_BYTES)
                }
                CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT -> {
                    val cborFloat = this as CborFloat
                    writeDefiniteHeader(buf, cborFloat.value.toFloat().toRawBits().toUInt().toULong(), AdditionalInfo.FOUR_BYTES)
                }
                CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT -> {
                    val cborFloat = this as CborFloat
                    writeDefiniteHeader(buf, cborFloat.value.toRawBits().toULong(), AdditionalInfo.EIGHT_BYTES)
                }
                CborOtherType.BREAK -> writeBreak(buf)
            }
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
