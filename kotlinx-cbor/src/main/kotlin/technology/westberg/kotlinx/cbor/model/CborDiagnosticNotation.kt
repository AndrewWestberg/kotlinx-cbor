package technology.westberg.kotlinx.cbor.model

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborEncoderConfig
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.CborStreamConstraints
import technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy

/**
 * Two-way RFC 8949 Section 8 and RFC 8610 Appendix G Extended Diagnostic Notation (EDN)
 * formatter and parser (`cbor -> diag` and `diag -> cbor`).
 */
public object CborDiagnosticNotation {
    /**
     * Formats [item] using RFC 8949 Section 8 / EDN Diagnostic Notation, preserving width indicators
     * and non-preferred bignum tags by default.
     */
    @JvmStatic
    @JvmOverloads
    public fun format(
        item: CborDataItem,
        interpretBignums: Boolean = true,
        encodingIndicators: Boolean = true,
    ): String =
        formatCborDiagnostic(
            root = item,
            includeEncodingIndicators = encodingIndicators,
            interpretBignums = interpretBignums,
        )

    /**
     * Formats [items] as a comma-delimited RFC 8742 Section 4.2 CBOR Sequence in diagnostic notation,
     * preserving width indicators and non-preferred bignum tags by default.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun formatSequence(
        items: Iterable<CborDataItem>,
        interpretBignums: Boolean = true,
        encodingIndicators: Boolean = true,
    ): String =
        formatCborDiagnosticSequence(
            items = items,
            includeEncodingIndicators = encodingIndicators,
            interpretBignums = interpretBignums,
        )

    /**
     * Parses a single [CborDataItem] from RFC 8949 Section 8 / RFC 8610 Appendix G diagnostic notation,
     * throwing [CborException] on empty input, syntax errors, or trailing tokens.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun parse(
        diagnostic: String,
        maxNestingDepth: Int = CborStreamConstraints.DEFAULT_MAX_NESTING_DEPTH,
        duplicateMapKeyPolicy: DuplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT,
    ): CborDataItem {
        val config =
            CborDecoderConfig(
                duplicateMapKeyPolicy = duplicateMapKeyPolicy,
                maxNestingDepth = maxNestingDepth,
                streamConstraints = CborStreamConstraints.UNBOUNDED.copy(maxNestingDepth = maxNestingDepth),
            )
        return parseCborDiagnostic(diagnostic, config)
    }

    /**
     * Parses an RFC 8742 CBOR Sequence from diagnostic notation (zero or more comma-separated or
     * whitespace-separated root CBOR data items; empty or comment-only input returns [emptyList]).
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun parseSequence(
        diagnostic: String,
        maxNestingDepth: Int = CborStreamConstraints.DEFAULT_MAX_NESTING_DEPTH,
        duplicateMapKeyPolicy: DuplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT,
    ): List<CborDataItem> {
        val config =
            CborDecoderConfig(
                duplicateMapKeyPolicy = duplicateMapKeyPolicy,
                maxNestingDepth = maxNestingDepth,
                streamConstraints = CborStreamConstraints.UNBOUNDED.copy(maxNestingDepth = maxNestingDepth),
            )
        return parseCborDiagnosticSequence(diagnostic, config)
    }

    /**
     * Parses [diagnostic] into a [CborDataItem] and encodes it to CBOR wire bytes using [encoderConfig].
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun parseToByteArray(
        diagnostic: String,
        encoderConfig: CborEncoderConfig = CborEncoderConfig.DEFAULT,
        maxNestingDepth: Int = CborStreamConstraints.DEFAULT_MAX_NESTING_DEPTH,
        duplicateMapKeyPolicy: DuplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT,
    ): ByteArray {
        val parsed =
            parse(
                diagnostic = diagnostic,
                maxNestingDepth = maxNestingDepth,
                duplicateMapKeyPolicy = duplicateMapKeyPolicy,
            )
        val effectiveEncoderConfig =
            if (duplicateMapKeyPolicy == DuplicateMapKeyPolicy.KEEP_ALL &&
                encoderConfig == CborEncoderConfig.DEFAULT
            ) {
                encoderConfig.copy(allowDuplicateMapKeys = true)
            } else {
                encoderConfig
            }
        return Cbor.encodeToByteArray(parsed, effectiveEncoderConfig)
    }
}

/** Formats this [CborDataItem] in RFC 8949 section 8 / EDN Diagnostic Notation. */
public fun CborDataItem.toDiagnosticNotation(
    interpretBignums: Boolean = true,
    encodingIndicators: Boolean = true,
): String = CborDiagnosticNotation.format(this, interpretBignums = interpretBignums, encodingIndicators = encodingIndicators)

/** Formats these [CborDataItem] items as a comma-delimited RFC 8742 section 4.2 CBOR Sequence in Diagnostic Notation. */
public fun Iterable<CborDataItem>.toDiagnosticNotationSequence(
    interpretBignums: Boolean = true,
    encodingIndicators: Boolean = true,
): String = CborDiagnosticNotation.formatSequence(this, interpretBignums = interpretBignums, encodingIndicators = encodingIndicators)
