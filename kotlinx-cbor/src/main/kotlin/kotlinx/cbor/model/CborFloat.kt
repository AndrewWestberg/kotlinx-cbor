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
    rawSlice: Any?,
    trustedSlice: Boolean,
) : CborOther(type, tag, rawSlice, trustedSlice) {
    @JvmOverloads
    constructor(
        value: Double,
        type: CborOtherType = CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT,
        tag: CborTag? = null,
    ) : this(value, type, tag, null, trustedSlice = false)

    @JvmOverloads
    constructor(
        value: Float,
        type: CborOtherType = CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT,
        tag: CborTag? = null,
    ) : this(floatBitsToDoublePreservingNaN(value.toRawBits()), type, tag, null, trustedSlice = false)

    init {
        if (!trustedSlice) {
            require(
                type == CborOtherType.IEEE_754_HALF_PRECISION_FLOAT ||
                    type == CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT ||
                    type == CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT,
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
                CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT -> floatBitsToDoublePreservingNaN(encoded.readInt(1).toInt())
                else -> Double.fromBits(encoded.readLong(1).toLong())
            }
        }

    /** Single-precision IEEE 754 view of [value] (preserving NaN sign and payload bits). */
    val floatValue: Float
        get() = Float.fromBits(floatRawBits())

    /** Double-precision IEEE 754 view of [value]. */
    val doubleValue: Double
        get() = value

    @JvmSynthetic
    internal fun floatRawBits(): Int {
        if (!value.isNaN()) return value.toFloat().toRawBits()
        val bits = value.toRawBits()
        val sign = ((bits ushr 32) and 0x80000000L).toInt()
        val payload = ((bits and 0x000fffffffffffffL) ushr 29).toInt().coerceAtLeast(1)
        return sign or 0x7f800000 or payload
    }

    @JvmSynthetic
    internal fun copyWithTag(newTag: CborTag?): CborFloat {
        val slice = cbor
        return if (slice != null) {
            trusted(value, type, newTag, slice)
        } else {
            CborFloat(value, type, newTag)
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

    companion object {
        @JvmSynthetic
        internal operator fun invoke(
            value: Double? = null,
            type: CborOtherType = CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT,
            tag: CborTag? = null,
            cbor: MemorySegment?,
        ): CborFloat = CborFloat(value, type, tag, cbor, trustedSlice = false)

        @JvmSynthetic
        internal fun trusted(
            value: Double?,
            type: CborOtherType,
            tag: CborTag?,
            cbor: MemorySegment?,
        ): CborFloat = CborFloat(value, type, tag, cbor, trustedSlice = true)

        private fun floatBitsToDoublePreservingNaN(bits: Int): Double =
            if ((bits and 0x7fffffff) > 0x7f800000) {
                Double.fromBits(
                    ((bits.toLong() and 0x80000000L) shl 32) or
                        0x7ff0000000000000L or ((bits.toLong() and 0x7fffffL) shl 29),
                )
            } else {
                Float.fromBits(bits).toDouble()
            }
    }
}
