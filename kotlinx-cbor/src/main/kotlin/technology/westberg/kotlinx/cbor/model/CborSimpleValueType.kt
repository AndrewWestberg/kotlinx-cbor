package technology.westberg.kotlinx.cbor.model

/**
 * Classifies RFC 8949 Section 3.3 CBOR simple values (major type 7).
 *
 * @property value Representative unsigned simple value code (`20` through `23` for assigned constants,
 * `24` for [RESERVED], or `0` for [UNALLOCATED]).
 */
public enum class CborSimpleValueType(public val value: Int) {
    /** CBOR boolean `false` (simple value `20`). */
    FALSE(20),

    /** CBOR boolean `true` (simple value `21`). */
    TRUE(21),

    /** CBOR `null` (simple value `22`). */
    NULL(22),

    /** CBOR `undefined` (simple value `23`). */
    UNDEFINED(23),

    /** Reserved simple values `24` through `31`, which are not well-formed in CBOR. */
    RESERVED(24),

    /** Unassigned simple values (`0` through `19` and `32` through `255`). */
    UNALLOCATED(0);

    /** Factory methods for classifying CBOR simple value bytes. */
    public companion object {
        /**
         * Classifies an unsigned simple value byte into its [CborSimpleValueType].
         *
         * @param byte Simple value byte interpreted as an unsigned integer from `0` through `255`.
         * @return The matching [CborSimpleValueType].
         */
        @JvmStatic
        public fun ofByte(byte: Byte): CborSimpleValueType {
            return when (byte.toUByte().toInt()) {
                20 -> FALSE
                21 -> TRUE
                22 -> NULL
                23 -> UNDEFINED
                24,
                25,
                26,
                27,
                28,
                29,
                30,
                31 -> RESERVED

                else -> UNALLOCATED
            }
        }
    }
}
