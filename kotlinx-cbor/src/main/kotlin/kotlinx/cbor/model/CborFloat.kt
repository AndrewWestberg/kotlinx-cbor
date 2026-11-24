package kotlinx.cbor.model

import kotlinx.cbor.CborException
import kotlinx.cbor.ktx.readInt
import kotlinx.cbor.ktx.readLong
import kotlinx.cbor.ktx.readShort
import java.lang.foreign.MemorySegment

/** Floating-point values compare across encoding widths; NaN payloads remain distinct. */
class CborFloat private constructor(
    value: Double?,
    type: CborOtherType,
    tag: CborTag?,
    cbor: MemorySegment?,
    trustedSlice: Boolean,
) : CborOther(type, tag, cbor, trustedSlice) {
    internal constructor(
        value: Double? = null,
        type: CborOtherType = CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT,
        tag: CborTag? = null,
        cbor: MemorySegment?,
    ) : this(value, type, tag, cbor, trustedSlice = false)

    internal constructor(
        trusted: TrustedSlice,
        value: Double?,
        type: CborOtherType,
        tag: CborTag?,
        cbor: MemorySegment?,
    ) : this(value, type, tag, cbor, trustedSlice = trusted === TrustedSlice)

    @JvmOverloads
    constructor(
        value: Double,
        type: CborOtherType = CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT,
        tag: CborTag? = null,
    ) : this(value, type, tag, null, trustedSlice = false)

    init {
        if (!trustedSlice) {
            require(
                type == CborOtherType.IEEE_754_HALF_PRECISION_FLOAT ||
                    type == CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT ||
                    type == CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT
            ) { "Invalid float type: $type" }
        }
    }

    val value: Double =
        value ?: run {
            val encoded = cbor ?: throw CborException("No CBOR slice or value provided for CborFloat")
            when (type) {
                CborOtherType.IEEE_754_HALF_PRECISION_FLOAT -> {
                    val bits = encoded.readShort(1).toInt()
                    val sign = (bits and 0x8000).toLong() shl 48
                    val exponent = (bits ushr 10) and 31
                    val fraction = bits and 1023
                    when (exponent) {
                        31 -> Double.fromBits(sign or 0x7ff0000000000000L or (fraction.toLong() shl 42))
                        0 ->
                            if (fraction == 0) {
                                Double.fromBits(sign)
                            } else {
                                (if (sign == 0L) 1.0 else -1.0) * fraction * 5.9604644775390625e-8
                            }
                        else -> Double.fromBits(sign or ((exponent + 1008).toLong() shl 52) or (fraction.toLong() shl 42))
                    }
                }
                CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT -> {
                    val bits = encoded.readInt(1).toInt()
                    if ((bits and 0x7fffffff) > 0x7f800000) {
                        Double.fromBits(
                            ((bits.toLong() and 0x80000000L) shl 32) or
                                0x7ff0000000000000L or ((bits.toLong() and 0x7fffffL) shl 29)
                        )
                    } else {
                        Float.fromBits(bits).toDouble()
                    }
                }
                else -> Double.fromBits(encoded.readLong(1).toLong())
            }
        }

    private fun equalityBits(): Long =
        when {
            value == 0.0 -> 0L
            else -> value.toRawBits()
        }

    override fun equals(other: Any?): Boolean =
        this === other ||
            (
                other is CborFloat && super.equals(other) &&
                    (value == other.value || (value.isNaN() && other.value.isNaN() && equalityBits() == other.equalityBits()))
            )

    override fun hashCode(): Int = 31 * super.hashCode() + equalityBits().hashCode()

    override fun toString(): String = "CborFloat(value=$value, tag=$tag)"
}
