package kotlinx.cbor.model

enum class AdditionalInfo(val value: Int) {
    // 0-23
    DIRECT(0),

    // 24
    ONE_BYTE(24),

    // 25
    TWO_BYTES(25),

    // 26
    FOUR_BYTES(26),

    // 27
    EIGHT_BYTES(27),

    // 28, 29, 30
    RESERVED(28),

    // 31
    INDEFINITE(31), ;

    companion object {
        fun ofByte(value: Byte): AdditionalInfo {
            val additionalInfo = (value.toInt() and 0x1f)
            return when (additionalInfo) {
                24 -> ONE_BYTE
                25 -> TWO_BYTES
                26 -> FOUR_BYTES
                27 -> EIGHT_BYTES
                28, 29, 30 -> RESERVED
                31 -> INDEFINITE
                else -> DIRECT
            }
        }
    }
}
