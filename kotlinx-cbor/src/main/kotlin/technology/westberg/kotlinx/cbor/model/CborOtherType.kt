package technology.westberg.kotlinx.cbor.model

import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.formatHexByte

/**
 * Classifies CBOR major-type-7 data items, covering simple values, IEEE 754 floating-point numbers, and the break stop code.
 */
public enum class CborOtherType {
    /** A 1-byte simple value with additional information `0` through `23`. */
    SIMPLE_VALUE,

    /** A 2-byte simple value with additional information `24` followed by a 1-byte unsigned value. */
    SIMPLE_VALUE_NEXT_BYTE,

    /** An IEEE 754 binary16 half-precision floating-point number (additional information `25`). */
    IEEE_754_HALF_PRECISION_FLOAT,

    /** An IEEE 754 binary32 single-precision floating-point number (additional information `26`). */
    IEEE_754_SINGLE_PRECISION_FLOAT,

    /** An IEEE 754 binary64 double-precision floating-point number (additional information `27`). */
    IEEE_754_DOUBLE_PRECISION_FLOAT,

    /** The indefinite-length break stop code (`0xff`, additional information `31`). */
    BREAK;

    /** Factory methods for classifying CBOR major-type-7 initial bytes. */
    public companion object {
        private val BY_ORDINAL: Array<CborOtherType> = entries.toTypedArray()

        @JvmSynthetic
        internal fun byOrdinal(ordinal: Int): CborOtherType = BY_ORDINAL[ordinal]

        /**
         * Classifies the major-type-7 [CborOtherType] from the low-order 5 bits of a CBOR initial [byte].
         *
         * @param byte Initial byte of a CBOR major-type-7 item.
         * @return The corresponding [CborOtherType].
         * @throws CborException If the low-order 5 bits are a reserved value (`28`, `29`, or `30`).
         */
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
