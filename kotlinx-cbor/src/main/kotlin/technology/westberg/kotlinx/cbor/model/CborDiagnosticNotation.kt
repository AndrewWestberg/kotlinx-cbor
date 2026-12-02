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
     * Formats [item] using RFC 8949 Section 8 and EDN Diagnostic Notation.
     *
     * Defaults to `interpretBignums = true` (formatting minimal `Tag 2`/`Tag 3` bignums as decimal
     * integers, unlike [CborDataItem.toDiagnosticString] which uses `interpretBignums = false`) and
     * `encodingIndicators = true` (preserving non-preferred width indicators).
     *
     * @param item CBOR data item to format.
     * @param interpretBignums Whether minimal `Tag 2`/`Tag 3` bignums are rendered as decimal integers.
     * @param encodingIndicators Whether RFC 8949 Section 8.1 width indicators are emitted.
     * @return Formatted diagnostic notation string.
     * @throws CborException If [item] contains invalid UTF-8 or otherwise cannot be formatted.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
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
     * Formats [items] as a comma-delimited RFC 8742 Section 4.2 CBOR Sequence in diagnostic notation.
     *
     * Preserves width indicators and interprets minimal bignums by default.
     *
     * @param items Zero or more CBOR data items to format.
     * @param interpretBignums Whether minimal `Tag 2`/`Tag 3` bignums are rendered as decimal integers.
     * @param encodingIndicators Whether RFC 8949 Section 8.1 width indicators are emitted.
     * @return Comma-separated diagnostic notation string, or an empty string if [items] is empty.
     * @throws CborException If any item cannot be formatted.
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
     * Parses a single [CborDataItem] from RFC 8949 Section 8 and RFC 8610 Appendix G diagnostic notation.
     *
     * @param diagnostic Diagnostic notation text representing one root CBOR data item.
     * @param maxNestingDepth Maximum container, tag, and embedded-CBOR nesting depth allowed.
     * @param duplicateMapKeyPolicy Policy applied when duplicate keys appear within a diagnostic map.
     * @return The parsed [CborDataItem].
     * @throws CborException On empty input, syntax errors, nesting depth overflow, duplicate map keys
     * under [DuplicateMapKeyPolicy.REJECT], or trailing tokens.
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
     * Parses an RFC 8742 CBOR Sequence from diagnostic notation.
     *
     * Accepts zero or more comma-separated or whitespace-separated root CBOR data items; empty or
     * comment-only input returns [emptyList]. Leading commas, consecutive duplicate commas, and
     * trailing commas are rejected with [CborException].
     *
     * @param diagnostic Diagnostic notation text representing zero or more root CBOR items.
     * @param maxNestingDepth Maximum container, tag, and embedded-CBOR nesting depth allowed.
     * @param duplicateMapKeyPolicy Policy applied when duplicate keys appear within a diagnostic map.
     * @return List of parsed root [CborDataItem] instances.
     * @throws CborException On syntax errors, leading/duplicate/trailing commas, nesting depth overflow,
     * or duplicate map keys under [DuplicateMapKeyPolicy.REJECT].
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
     *
     * When [duplicateMapKeyPolicy] is [DuplicateMapKeyPolicy.KEEP_ALL] and [encoderConfig] equals
     * [CborEncoderConfig.DEFAULT], automatically enables `allowDuplicateMapKeys = true` on the
     * effective encoder configuration so parsed duplicate-key maps can be encoded without extra boilerplate.
     * Custom non-default [encoderConfig] instances are respected as-is.
     *
     * @param diagnostic Diagnostic notation text representing one root CBOR data item.
     * @param encoderConfig Encoder configuration applied to the parsed item.
     * @param maxNestingDepth Maximum container, tag, and embedded-CBOR nesting depth allowed.
     * @param duplicateMapKeyPolicy Policy applied when duplicate keys appear within a diagnostic map.
     * @return Encoded CBOR wire bytes.
     * @throws CborException If parsing [diagnostic] or encoding the resulting item fails.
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

/**
 * Formats this [CborDataItem] in RFC 8949 Section 8 and EDN Diagnostic Notation via [CborDiagnosticNotation.format].
 *
 * Defaults to `interpretBignums = true` and `encodingIndicators = true`, whereas
 * [CborDataItem.toDiagnosticString] formats with `interpretBignums = false`.
 *
 * @param interpretBignums Whether minimal `Tag 2`/`Tag 3` bignums are rendered as decimal integers.
 * @param encodingIndicators Whether RFC 8949 Section 8.1 width indicators are emitted.
 * @return Formatted diagnostic notation string.
 * @throws CborException If this item cannot be formatted.
 */
@Throws(CborException::class)
public fun CborDataItem.toDiagnosticNotation(
    interpretBignums: Boolean = true,
    encodingIndicators: Boolean = true,
): String = CborDiagnosticNotation.format(this, interpretBignums = interpretBignums, encodingIndicators = encodingIndicators)

/**
 * Formats these [CborDataItem] items as a comma-delimited RFC 8742 Section 4.2 CBOR Sequence in Diagnostic Notation.
 *
 * Delegates to [CborDiagnosticNotation.formatSequence] with `interpretBignums = true` and
 * `encodingIndicators = true` by default.
 *
 * @param interpretBignums Whether minimal `Tag 2`/`Tag 3` bignums are rendered as decimal integers.
 * @param encodingIndicators Whether RFC 8949 Section 8.1 width indicators are emitted.
 * @return Comma-separated diagnostic notation string, or an empty string if this iterable is empty.
 * @throws CborException If any item cannot be formatted.
 */
@Throws(CborException::class)
public fun Iterable<CborDataItem>.toDiagnosticNotationSequence(
    interpretBignums: Boolean = true,
    encodingIndicators: Boolean = true,
): String = CborDiagnosticNotation.formatSequence(this, interpretBignums = interpretBignums, encodingIndicators = encodingIndicators)
