package technology.westberg.kotlinx.cbor.model

import technology.westberg.kotlinx.cbor.CborException

public enum class AdditionalInfo(public val value: Int) {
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

    @JvmSynthetic
    internal fun headerSize(): ULong =
        when (this) {
            DIRECT -> 1uL
            ONE_BYTE -> 2uL
            TWO_BYTES -> 3uL
            FOUR_BYTES -> 5uL
            EIGHT_BYTES -> 9uL
            INDEFINITE -> throw CborException("Indefinite length not supported")
            RESERVED -> throw CborException("Reserved additional information")
        }

    @JvmSynthetic
    internal inline fun headerSize(
        onIndefinite: () -> ULong,
    ): ULong =
        when (this) {
            DIRECT -> 1uL
            ONE_BYTE -> 2uL
            TWO_BYTES -> 3uL
            FOUR_BYTES -> 5uL
            EIGHT_BYTES -> 9uL
            INDEFINITE -> onIndefinite()
            RESERVED -> throw CborException("Reserved additional information")
        }

    @JvmSynthetic
    internal fun definiteHeaderSize(invalidMessage: String): ULong =
        when (this) {
            DIRECT -> 1uL
            ONE_BYTE -> 2uL
            TWO_BYTES -> 3uL
            FOUR_BYTES -> 5uL
            EIGHT_BYTES -> 9uL
            INDEFINITE, RESERVED -> throw CborException(invalidMessage)
        }

    public companion object {
        public fun ofByte(value: Byte): AdditionalInfo {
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

        @JvmSynthetic
        internal fun ofLength(length: ULong): AdditionalInfo =
            when (length) {
                in 0uL..23uL -> DIRECT
                in 24uL..255uL -> ONE_BYTE
                in 256uL..65535uL -> TWO_BYTES
                in 65536uL..4294967295uL -> FOUR_BYTES
                else -> EIGHT_BYTES
            }

        @JvmSynthetic
        internal fun ofWidthIndicator(
            widthIndicator: Int,
            length: ULong,
        ): AdditionalInfo {
            val minRequired = ofLength(length)
            val explicit =
                when (widthIndicator) {
                    0 -> ONE_BYTE
                    1 -> TWO_BYTES
                    2 -> FOUR_BYTES
                    3 -> EIGHT_BYTES
                    else -> return minRequired
                }
            return if (explicit.value >= minRequired.value) explicit else minRequired
        }
    }
}
