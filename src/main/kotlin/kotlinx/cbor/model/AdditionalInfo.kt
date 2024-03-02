package kotlinx.cbor.model

enum class AdditionalInfo(val value: ULong) {
    // 0-23
    DIRECT(0uL),

    // 24
    ONE_BYTE(24uL),

    // 25
    TWO_BYTES(25uL),

    // 26
    FOUR_BYTES(26uL),

    // 27
    EIGHT_BYTES(27uL),

    // 28, 29, 30
    RESERVED(28uL),

    // 31
    INDEFINITE(31uL), ;

    companion object {
        fun ofByte(value: Byte): AdditionalInfo {
            val additionalInfo = value.toUByte().toULong() and 0x1fUL
            return when (additionalInfo) {
                24UL -> ONE_BYTE
                25UL -> TWO_BYTES
                26UL -> FOUR_BYTES
                27UL -> EIGHT_BYTES
                28uL, 29uL, 30uL -> RESERVED
                31UL -> INDEFINITE
                else -> DIRECT
            }
        }
    }
}
