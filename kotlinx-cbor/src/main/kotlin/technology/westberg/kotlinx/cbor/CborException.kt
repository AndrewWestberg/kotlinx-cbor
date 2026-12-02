package technology.westberg.kotlinx.cbor

import java.io.IOException

/**
 * Represents an exception that occurred while encoding or decoding CBOR data.
 *
 * @constructor Creates a new [CborException] with optional diagnostic location metadata.
 * @param message Human-readable description of the encoding or decoding failure.
 * @param cause Optional underlying cause of the failure.
 * @property offset Monotonic byte offset from stream or slice byte zero where the failure occurred, if known.
 * @property offendingByte Unsigned byte value in the range `0` to `255` at [offset] that triggered the failure, if known.
 * @property containerPath Bounded container path (such as `"$"`, `"$[0]"`, or `"$.items[2]"`) where the failure occurred, if known.
 * @throws IllegalArgumentException If [offendingByte] is non-null and outside the unsigned byte range `0` to `255`.
 */
public class CborException
    @JvmOverloads
    constructor(
        message: String,
        cause: Throwable? = null,
        public val offset: Long? = null,
        public val offendingByte: Int? = null,
        public val containerPath: String? = null,
    ) : IOException(message, cause) {
        init {
            require(offendingByte == null || offendingByte in 0..255) {
                "offendingByte must be an unsigned byte in 0..255, got $offendingByte"
            }
        }
    }

@JvmSynthetic
internal fun formatHexByte(byte: Int): String {
    val unsigned = byte and 0xff
    val digits = "0123456789abcdef"
    return buildString(4) {
        append("0x")
        append(digits[unsigned ushr 4])
        append(digits[unsigned and 0x0f])
    }
}
