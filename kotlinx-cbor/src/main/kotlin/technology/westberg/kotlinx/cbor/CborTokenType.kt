package technology.westberg.kotlinx.cbor

/**
 * Sequential CBOR token kinds emitted by [CborParser].
 *
 * Definite and indefinite arrays both emit [START_ARRAY] followed by member tokens and [END_ARRAY].
 * Definite and indefinite maps both emit [START_MAP] followed by alternating key/value tokens and [END_MAP].
 * Indefinite byte/text strings emit [START_INDEFINITE_BYTE_STRING] / [START_INDEFINITE_TEXT_STRING],
 * zero or more definite [BYTE_STRING] / [TEXT_STRING] chunk tokens, and [END_INDEFINITE_BYTE_STRING] /
 * [END_INDEFINITE_TEXT_STRING].
 *
 * @property isStructureStart `true` if this token opens a container or indefinite-length string.
 * @property isStructureEnd `true` if this token closes a container or indefinite-length string.
 * @property isScalar `true` if this token represents a scalar CBOR value or definite string chunk.
 */
public enum class CborTokenType(
    public val isStructureStart: Boolean = false,
    public val isStructureEnd: Boolean = false,
    public val isScalar: Boolean = false,
) {
    /** Major type 0 unsigned integer (`0` to `2^64 - 1`). */
    UNSIGNED_INTEGER(isScalar = true),

    /** Major type 1 negative integer (`-1` down to `-2^64`). */
    NEGATIVE_INTEGER(isScalar = true),

    /** Major type 2 definite-length byte string or a definite chunk inside an indefinite byte string. */
    BYTE_STRING(isScalar = true),

    /** Start marker (`0x5f`) of a major type 2 indefinite-length byte string. */
    START_INDEFINITE_BYTE_STRING(isStructureStart = true),

    /** Break stop code (`0xff`) closing an indefinite-length byte string. */
    END_INDEFINITE_BYTE_STRING(isStructureEnd = true),

    /** Major type 3 definite-length UTF-8 text string or a definite chunk inside an indefinite text string. */
    TEXT_STRING(isScalar = true),

    /** Start marker (`0x7f`) of a major type 3 indefinite-length text string. */
    START_INDEFINITE_TEXT_STRING(isStructureStart = true),

    /** Break stop code (`0xff`) closing an indefinite-length text string. */
    END_INDEFINITE_TEXT_STRING(isStructureEnd = true),

    /** Start of a major type 4 definite-length or indefinite-length CBOR array. */
    START_ARRAY(isStructureStart = true),

    /** End of a CBOR array (synthetic at definite count completion or from a `0xff` break code). */
    END_ARRAY(isStructureEnd = true),

    /** Start of a major type 5 definite-length or indefinite-length CBOR map. */
    START_MAP(isStructureStart = true),

    /** End of a CBOR map (synthetic at definite pair completion or from a `0xff` break code). */
    END_MAP(isStructureEnd = true),

    /** Major type 6 semantic tag header preceding a tagged data item. */
    TAG,

    /** Major type 7 simple value such as `false`, `true`, `null`, `undefined`, or an unassigned simple code. */
    SIMPLE_VALUE(isScalar = true),

    /** Major type 7 IEEE 754 half-, single-, or double-precision floating-point value. */
    FLOAT(isScalar = true),
}
