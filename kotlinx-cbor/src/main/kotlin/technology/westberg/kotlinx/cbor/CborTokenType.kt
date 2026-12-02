package technology.westberg.kotlinx.cbor

/**
 * Sequential CBOR token kinds emitted by [CborParser].
 *
 * Definite and indefinite arrays both emit [START_ARRAY] followed by member tokens and [END_ARRAY].
 * Definite and indefinite maps both emit [START_MAP] followed by alternating key/value tokens and [END_MAP].
 * Indefinite byte/text strings emit [START_INDEFINITE_BYTE_STRING] / [START_INDEFINITE_TEXT_STRING],
 * zero or more definite [BYTE_STRING] / [TEXT_STRING] chunk tokens, and [END_INDEFINITE_BYTE_STRING] /
 * [END_INDEFINITE_TEXT_STRING].
 */
public enum class CborTokenType(
    public val isStructureStart: Boolean = false,
    public val isStructureEnd: Boolean = false,
    public val isScalar: Boolean = false,
) {
    UNSIGNED_INTEGER(isScalar = true),
    NEGATIVE_INTEGER(isScalar = true),
    BYTE_STRING(isScalar = true),
    START_INDEFINITE_BYTE_STRING(isStructureStart = true),
    END_INDEFINITE_BYTE_STRING(isStructureEnd = true),
    TEXT_STRING(isScalar = true),
    START_INDEFINITE_TEXT_STRING(isStructureStart = true),
    END_INDEFINITE_TEXT_STRING(isStructureEnd = true),
    START_ARRAY(isStructureStart = true),
    END_ARRAY(isStructureEnd = true),
    START_MAP(isStructureStart = true),
    END_MAP(isStructureEnd = true),
    TAG,
    SIMPLE_VALUE(isScalar = true),
    FLOAT(isScalar = true),
}
