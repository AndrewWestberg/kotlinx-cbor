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
        fun ofByte(value: UByte): AdditionalInfo {
            val additionalInfo = (value and 0x1fu).toUInt()
            return when (additionalInfo) {
                24u -> ONE_BYTE
                25u -> TWO_BYTES
                26u -> FOUR_BYTES
                27u -> EIGHT_BYTES
                28u, 29u, 30u -> RESERVED
                31u -> INDEFINITE
                else -> DIRECT
            }
        }
    }
}
