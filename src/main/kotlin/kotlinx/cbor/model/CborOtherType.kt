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
        fun ofByte(byte: UByte): CborOtherType {
            return when ((byte and 0x1fu).toUInt()) {
                24u -> SIMPLE_VALUE_NEXT_BYTE
                25u -> IEEE_754_HALF_PRECISION_FLOAT
                26u -> IEEE_754_SINGLE_PRECISION_FLOAT
                27u -> IEEE_754_DOUBLE_PRECISION_FLOAT
                28u, 29u, 30u -> throw CborException("Not implemented OtherType: $byte")
                31u -> BREAK
                else -> SIMPLE_VALUE
            }
        }
    }
}
