package kotlinx.cbor.model

/**
 * Formats [CborDataItem] trees using RFC 8949 section 8 Diagnostic Notation.
 */
object CborDiagnosticNotation {
    @JvmStatic
    @JvmOverloads
    fun format(
        item: CborDataItem,
        interpretBignums: Boolean = true,
        encodingIndicators: Boolean = false,
    ): String =
        formatCborDiagnostic(
            root = item,
            includeEncodingIndicators = encodingIndicators,
            interpretBignums = interpretBignums,
        )
}

/** Formats this [CborDataItem] in RFC 8949 section 8 Diagnostic Notation. */
fun CborDataItem.toDiagnosticNotation(
    interpretBignums: Boolean = true,
    encodingIndicators: Boolean = false,
): String = CborDiagnosticNotation.format(this, interpretBignums = interpretBignums, encodingIndicators = encodingIndicators)
