package kotlinx.cbor

import java.io.IOException

/**
 * Represents an exception that occurred while encoding or decoding CBOR data.
 */
class CborException(message: String, cause: Throwable? = null) : IOException(message, cause)
