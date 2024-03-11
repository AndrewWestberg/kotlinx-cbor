package kotlinx.cbor.model

import kotlin.experimental.and

enum class SimpleValueType(val value: UByte) {
    FALSE(20.toUByte()),
    TRUE(21.toUByte()),
    NULL(22.toUByte()),
    UNDEFINED(23.toUByte()),
    RESERVED(0.toUByte()),
    UNALLOCATED(0.toUByte());

    companion object {
        fun ofByte(byte: UByte): SimpleValueType {
            return when (byte and 0x1f.toUByte()) {
                20.toUByte() -> FALSE
                21.toUByte() -> TRUE
                22.toUByte() -> NULL
                23.toUByte() -> UNDEFINED
                24.toUByte(),
                25.toUByte(),
                26.toUByte(),
                27.toUByte(),
                28.toUByte(),
                29.toUByte(),
                30.toUByte(),
                31.toUByte() -> RESERVED
                else -> UNALLOCATED
            }
        }
    }
}
