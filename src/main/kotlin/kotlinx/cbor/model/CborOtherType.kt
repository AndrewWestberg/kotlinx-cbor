package kotlinx.cbor.model

import kotlinx.cbor.CborException

/**
 * Represents a CBOR other value. This includes simple values, floats, and break.
 */
enum class CborOtherType {
    SIMPLE_VALUE,
    SIMPLE_VALUE_NEXT_BYTE,
    IEEE_754_HALF_PRECISION_FLOAT,
    IEEE_754_SINGLE_PRECISION_FLOAT,
    IEEE_754_DOUBLE_PRECISION_FLOAT,
    BREAK;

    companion object {
        fun fromByte(byte: Byte): CborOtherType {
            return when (byte.toUByte().toInt() and 0x1f) {
                24 -> SIMPLE_VALUE_NEXT_BYTE
                25 -> IEEE_754_HALF_PRECISION_FLOAT
                26 -> IEEE_754_SINGLE_PRECISION_FLOAT
                27 -> IEEE_754_DOUBLE_PRECISION_FLOAT
                28, 29, 30 -> throw CborException("Not implemented OtherType: $byte")
                31 -> BREAK
                else -> SIMPLE_VALUE
            }
        }
    }
}
