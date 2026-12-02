package technology.westberg.kotlinx.cbor.model

import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.formatHexByte

/**
 * Major types are the high-order 3 bits of the initial byte of a CBOR data item.
 */
public enum class CborMajorType(public val value: Int) {
    /**
     * Major type 0 is for an unsigned integer.
     */
    POSITIVE_INTEGER(0),

    /**
     * Major type 1 is for a negative integer.
     */
    NEGATIVE_INTEGER(1),

    /**
     * Major type 2 is for a byte string.
     */
    BYTE_STRING(2),

    /**
     * Major type 3 is for a unicode text string.
     */
    TEXT_STRING(3),

    /**
     * Major type 4 is for an array of data items.
     */
    ARRAY(4),

    /**
     * Major type 5 is for a map of pairs of data items.
     */
    MAP(5),

    /**
     * Major type 6 is for optional semantic tagging of other major types.
     */
    TAG(6),

    /**
     * Major type 7 is used for two types of data: simple values and floating-point numbers.
     */
    OTHER(7), ;

    public companion object {
        private val BY_VALUE: Array<CborMajorType> = entries.toTypedArray()

        @JvmSynthetic
        internal fun byValue(value: Int): CborMajorType = BY_VALUE[value]

        @JvmStatic
        @Throws(CborException::class)
        public fun fromByte(value: Byte): CborMajorType {
            val majorType = value.toUByte().toInt() shr 5
            return when (majorType) {
                0 -> POSITIVE_INTEGER
                1 -> NEGATIVE_INTEGER
                2 -> BYTE_STRING
                3 -> TEXT_STRING
                4 -> ARRAY
                5 -> MAP
                6 -> TAG
                7 -> OTHER
                else -> {
                    val unsigned = value.toInt() and 0xff
                    throw CborException(
                        "Invalid major type $majorType in CborMajorType (${formatHexByte(unsigned)})",
                        offendingByte = unsigned,
                    )
                }
            }
        }
    }
}
