package kotlinx.cbor.model

import kotlinx.cbor.CborException
import kotlinx.cbor.ktx.readInt
import kotlinx.cbor.ktx.readLong
import kotlinx.cbor.ktx.readShort
import java.lang.foreign.MemorySegment
import kotlin.math.pow

/**
 * Represents a CBOR float value.
 */
class CborFloat(
    value: Double? = null,
    type: CborOtherType = CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT,
    tag: CborTag? = null,
    cbor: MemorySegment? = null,
) : CborOther(type, tag, cbor) {
    val value: Double by lazy {
        value ?: run {
            requireNotNull(cbor) { "value or cbor must be non-null" }
            when (type) {
                CborOtherType.IEEE_754_HALF_PRECISION_FLOAT -> cbor.readHalfPrecision()
                CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT -> cbor.readSinglePrecision()
                CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT -> cbor.readDoublePrecision()
                else -> throw CborException("Invalid type for CborFloat: $type")
            }
        }
    }

    private fun MemorySegment.readHalfPrecision(): Double {
        val bits = readShort(1).toInt() and 0xFFFF
        return toFloat(bits).toDouble()
    }

    private fun MemorySegment.readSinglePrecision(): Double {
        val bits = readInt(1).toInt()
        return Float.fromBits(bits).toDouble()
    }

    private fun MemorySegment.readDoublePrecision(): Double {
        val bits = readLong(1).toLong()
        return Double.fromBits(bits)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        if (!super.equals(other)) return false

        other as CborFloat

        return value == other.value
    }

    private var hashCode: Int? = null

//    override fun hashCode(): Int {
//        if (hashCode != null) return hashCode!!
//        var result = super.hashCode()
//        result = 31 * result + value.hashCode()
//        hashCode = result
//        return result
//    }

    override fun toString(): String {
        return "CborFloat(value=$value, tag=$tag)"
    }

    companion object {
        /**
         * @see http://stackoverflow.com/a/5684578
         */
        private fun toFloat(bits: Int): Float {
            val s = (bits and 0x8000) shr 15
            val e = (bits and 0x7C00) shr 10
            val f = bits and 0x03FF

            if (e == 0) {
                return ((if (s != 0) -1 else 1) * 2.0.pow(-14.0) * (f / 2.0.pow(10.0))).toFloat()
            } else if (e == 0x1F) {
                return if (f != 0) Float.NaN else (if (s != 0) -1 else 1) * Float.POSITIVE_INFINITY
            }

            return ((if (s != 0) -1 else 1) * 2.0.pow((e - 15).toDouble()) * (1 + f / 2.0.pow(10.0))).toFloat()
        }
    }
}
