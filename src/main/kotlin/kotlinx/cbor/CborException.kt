package kotlinx.cbor

import kotlinx.io.IOException

class CborException(message: String, cause: Throwable? = null) : IOException(message, cause)
