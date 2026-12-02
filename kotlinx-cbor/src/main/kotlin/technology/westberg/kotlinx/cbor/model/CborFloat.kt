package technology.westberg.kotlinx.cbor.model

import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.doubleToHalfBits
import technology.westberg.kotlinx.cbor.floatBitsPreservingNaN
import technology.westberg.kotlinx.cbor.halfBitsToDouble
import technology.westberg.kotlinx.cbor.ktx.readInt
import technology.westberg.kotlinx.cbor.ktx.readLong
import technology.westberg.kotlinx.cbor.ktx.readShort
import technology.westberg.kotlinx.cbor.singleBitsToDoublePreservingNaN
import java.lang.foreign.MemorySegment

/** Floating-point values compare across encoding widths; NaN payloads remain distinct. */
public class CborFloat private constructor(
    public val value: Double,
    type: CborOtherType,
    tag: CborTag?,
    wireWidthCode: Int,
    trustedSlice: Boolean,
) : CborOther(type, tag, null, trustedSlice = true) {
    @JvmOverloads
    public constructor(
        value: Double,
        type: CborOtherType = CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT,
        tag: CborTag? = null,
    ) : this(value, type, tag, 0, trustedSlice = false)

    @JvmOverloads
    public constructor(
        value: Float,
        type: CborOtherType = CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT,
        tag: CborTag? = null,
    ) : this(singleBitsToDoublePreservingNaN(value.toRawBits()), type, tag, 0, trustedSlice = false)

    init {
        if (wireWidthCode != 0) {
            flags = (flags and WIRE_WIDTH_MASK.inv()) or (wireWidthCode shl WIRE_WIDTH_SHIFT)
        }
        if (!trustedSlice) {
            require(
                type == CborOtherType.IEEE_754_HALF_PRECISION_FLOAT ||
                    type == CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT ||
                    type == CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT,
            ) { "Invalid float type: $type" }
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
    internal fun rawWireArgumentBits(code: Int): ULong =
        when (code) {
            3 -> (doubleToHalfBits(value) and 0xffff).toULong()
            4 -> floatRawBits().toUInt().toULong()
            else -> value.toRawBits().toULong()
        }

    @JvmSynthetic
    override fun rawFirstByteOrNull(): Byte? =
        when (wireWidthCode) {
            3 -> 0xf9.toByte()
            4 -> 0xfa.toByte()
            5 -> 0xfb.toByte()
            else -> null
        }

    @get:JvmSynthetic
    override val cbor: MemorySegment?
        get() {
            val c = wireWidthCode
            if (c == 0) return null
            return synthesizeHeaderSegment(CborMajorType.OTHER.value, rawWireArgumentBits(c), c)
        }

    @JvmSynthetic
    override fun writeRawWireToByteArray(
        dst: ByteArray,
        startPos: Int,
    ): Int {
        val c = wireWidthCode
        return writeHeaderByWidthCodeToByteArray(CborMajorType.OTHER.value, rawWireArgumentBits(c), c, dst, startPos)
    }

    @JvmSynthetic
    override fun writeRawWireToSegment(
        dst: MemorySegment,
        startPos: Long,
    ): Long {
        val c = wireWidthCode
        return writeHeaderByWidthCodeToSegment(CborMajorType.OTHER.value, rawWireArgumentBits(c), c, dst, startPos)
    }

    @JvmSynthetic
    internal fun copyWithTag(newTag: CborTag?): CborFloat {
        val code = wireWidthCode
        return if (code != 0) {
            trustedWithWidthCode(value, type, newTag, code)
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
        ): CborFloat {
            if (cbor != null) {
                validateOtherSlice(cbor, type, "CborFloat")
            }
            require(
                type == CborOtherType.IEEE_754_HALF_PRECISION_FLOAT ||
                    type == CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT ||
                    type == CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT,
            ) { "Invalid float type: $type" }
            val resolved: Double =
                value ?: run {
                    val encoded = cbor ?: throw CborException("No CBOR slice or value provided for CborFloat")
                    when (type) {
                        CborOtherType.IEEE_754_HALF_PRECISION_FLOAT -> halfBitsToDouble(encoded.readShort(1).toInt())
                        CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT -> singleBitsToDoublePreservingNaN(encoded.readInt(1).toInt())
                        else -> Double.fromBits(encoded.readLong(1).toLong())
                    }
                }
            return CborFloat(resolved, type, tag, wireWidthCodeFromRawSlice(cbor), trustedSlice = true)
        }

        @JvmSynthetic
        internal fun trusted(
            value: Double,
            type: CborOtherType,
            tag: CborTag?,
            cbor: Any?,
        ): CborFloat = CborFloat(value, type, tag, wireWidthCodeFromRawSlice(cbor), trustedSlice = true)

        @JvmSynthetic
        internal fun trusted(
            value: Double,
            type: CborOtherType,
            tag: CborTag?,
            wireLen: Int,
        ): CborFloat = CborFloat(value, type, tag, wireWidthCodeFromLen(wireLen), trustedSlice = true)

        @JvmSynthetic
        internal fun trustedWithWidthCode(
            value: Double,
            type: CborOtherType,
            tag: CborTag?,
            widthCode: Int,
        ): CborFloat = CborFloat(value, type, tag, widthCode, trustedSlice = true)
    }
}
