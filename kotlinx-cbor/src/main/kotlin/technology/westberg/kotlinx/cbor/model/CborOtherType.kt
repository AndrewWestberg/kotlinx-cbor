package technology.westberg.kotlinx.cbor.model

import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.formatHexByte

/**
 * Represents a CBOR other value. This includes simple values, floats, and break.
 */
public enum class CborOtherType {
    SIMPLE_VALUE,
    SIMPLE_VALUE_NEXT_BYTE,
    IEEE_754_HALF_PRECISION_FLOAT,
    IEEE_754_SINGLE_PRECISION_FLOAT,
    IEEE_754_DOUBLE_PRECISION_FLOAT,
    BREAK;

    public companion object {
        private val BY_ORDINAL: Array<CborOtherType> = entries.toTypedArray()

        @JvmSynthetic
        internal fun byOrdinal(ordinal: Int): CborOtherType = BY_ORDINAL[ordinal]

        @JvmStatic
        @Throws(CborException::class)
        public fun fromByte(byte: Byte): CborOtherType {
            val unsigned = byte.toInt() and 0xff
            val info = unsigned and 0x1f
            return when (info) {
                24 -> SIMPLE_VALUE_NEXT_BYTE
                25 -> IEEE_754_HALF_PRECISION_FLOAT
                26 -> IEEE_754_SINGLE_PRECISION_FLOAT
                27 -> IEEE_754_DOUBLE_PRECISION_FLOAT
                28, 29, 30 ->
                    throw CborException(
                        "Reserved additional information $info for CborOtherType (${formatHexByte(unsigned)})",
                        offendingByte = unsigned,
                    )
                31 -> BREAK
                else -> SIMPLE_VALUE
            }
        }
    }
}
