package kotlinx.cbor.model

import kotlinx.cbor.CborException
import kotlinx.cbor.floatBitsPreservingNaN
import kotlinx.cbor.halfBitsToDouble
import kotlinx.cbor.ktx.readInt
import kotlinx.cbor.ktx.readLong
import kotlinx.cbor.ktx.readShort
import kotlinx.cbor.singleBitsToDoublePreservingNaN
import java.lang.foreign.MemorySegment

/** Floating-point values compare across encoding widths; NaN payloads remain distinct. */
public class CborFloat private constructor(
    value: Double?,
    type: CborOtherType,
    tag: CborTag?,
    rawSlice: Any?,
    trustedSlice: Boolean,
) : CborOther(type, tag, rawSlice, trustedSlice) {
    @JvmOverloads
    public constructor(
        value: Double,
        type: CborOtherType = CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT,
        tag: CborTag? = null,
    ) : this(value, type, tag, null, trustedSlice = false)

    @JvmOverloads
    public constructor(
        value: Float,
        type: CborOtherType = CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT,
        tag: CborTag? = null,
    ) : this(singleBitsToDoublePreservingNaN(value.toRawBits()), type, tag, null, trustedSlice = false)

    init {
        if (!trustedSlice) {
            require(
                type == CborOtherType.IEEE_754_HALF_PRECISION_FLOAT ||
                    type == CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT ||
                    type == CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT,
            ) { "Invalid float type: $type" }
        }
    }

    public val value: Double =
        value ?: run {
            val encoded = cbor ?: throw CborException("No CBOR slice or value provided for CborFloat")
            when (type) {
                CborOtherType.IEEE_754_HALF_PRECISION_FLOAT -> halfBitsToDouble(encoded.readShort(1).toInt())
                CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT -> singleBitsToDoublePreservingNaN(encoded.readInt(1).toInt())
                else -> Double.fromBits(encoded.readLong(1).toLong())
            }
        }

    /** Single-precision IEEE 754 view of [value] (preserving NaN sign and payload bits). */
    public val floatValue: Float
        get() = Float.fromBits(floatRawBits())

    /** Double-precision IEEE 754 view of [value]. */
    public val doubleValue: Double
        get() = value

    @JvmSynthetic
    internal fun floatRawBits(): Int = floatBitsPreservingNaN(value)

    @JvmSynthetic
    internal fun copyWithTag(newTag: CborTag?): CborFloat {
        val slice = rawWireOrNull()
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

    internal companion object {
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
            cbor: Any?,
        ): CborFloat = CborFloat(value, type, tag, cbor, trustedSlice = true)
    }
}
