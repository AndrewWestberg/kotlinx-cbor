package kotlinx.cbor.model

import kotlinx.cbor.CborException

/**
 * Major types are the high-order 3 bits of the initial byte of a CBOR data item.
 */
enum class CborMajorType(val value: ULong) {
    /**
     * Major type 0 is for an unsigned integer.
     */
    POSITIVE_INTEGER(0UL),

    /**
     * Major type 1 is for a negative integer.
     */
    NEGATIVE_INTEGER(1UL),

    /**
     * Major type 2 is for a byte string.
     */
    BYTE_STRING(2UL),

    /**
     * Major type 3 is for a unicode text string.
     */
    TEXT_STRING(3UL),

    /**
     * Major type 4 is for an array of data items.
     */
    ARRAY(4UL),

    /**
     * Major type 5 is for a map of pairs of data items.
     */
    MAP(5UL),

    /**
     * Major type 6 is for optional semantic tagging of other major types.
     */
    TAG(6UL),

    /**
     * Major type 7 is used for two types of data: simple values and floating-point numbers.
     */
    OTHER(7UL), ;

    companion object {
        fun fromByte(value: Byte): CborMajorType {
            val majorType = value.toUByte().toULong() shr 5
            return when (majorType) {
                0UL -> POSITIVE_INTEGER
                1UL -> NEGATIVE_INTEGER
                2UL -> BYTE_STRING
                3UL -> TEXT_STRING
                4UL -> ARRAY
                5UL -> MAP
                6UL -> TAG
                7UL -> OTHER
                else -> throw CborException("Invalid major type: $value")
            }
        }
    }
}
