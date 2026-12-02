package technology.westberg.kotlinx.cbor.model

public enum class CborSimpleValueType(public val value: Int) {
    FALSE(20),
    TRUE(21),
    NULL(22),
    UNDEFINED(23),
    RESERVED(24),
    UNALLOCATED(0);

    public companion object {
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
