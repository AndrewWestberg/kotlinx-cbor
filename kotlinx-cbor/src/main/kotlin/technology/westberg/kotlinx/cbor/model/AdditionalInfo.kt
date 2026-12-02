package technology.westberg.kotlinx.cbor.model

import technology.westberg.kotlinx.cbor.CborException

/**
 * Represents the low-order 5-bit additional information field of a CBOR initial byte (RFC 8949 Section 3).
 *
 * @property value Representative 5-bit additional information code (`0` for [DIRECT], `24` through `27` for
 * fixed-width arguments, `28` for [RESERVED], or `31` for [INDEFINITE]).
 */
public enum class AdditionalInfo(public val value: Int) {
    /** Inline argument values `0` through `23` encoded directly in the initial byte. */
    DIRECT(0),

    /** Additional information `24`, indicating a 1-byte unsigned argument follows the initial byte. */
    ONE_BYTE(24),

    /** Additional information `25`, indicating a 2-byte unsigned argument or IEEE 754 half-precision float follows. */
    TWO_BYTES(25),

    /** Additional information `26`, indicating a 4-byte unsigned argument or IEEE 754 single-precision float follows. */
    FOUR_BYTES(26),

    /** Additional information `27`, indicating an 8-byte unsigned argument or IEEE 754 double-precision float follows. */
    EIGHT_BYTES(27),

    /** Reserved additional information values `28`, `29`, and `30`, which are not well-formed in CBOR. */
    RESERVED(28),

    /** Additional information `31`, denoting an indefinite-length item or the major-type-7 break stop code. */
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

    /** Factory methods for decoding [AdditionalInfo] from a CBOR initial byte. */
    public companion object {
        /**
         * Decodes the [AdditionalInfo] category from the low-order 5 bits of a CBOR initial [value].
         *
         * @param value Initial byte of a CBOR data item.
         * @return The corresponding [AdditionalInfo] category.
         */
        @JvmStatic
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
