package kotlinx.cbor

/**
 * Policy governing how [Cbor] and [CborChannel] handle duplicate keys within a CBOR map (RFC 8949 section 5.6).
 */
enum class DuplicateMapKeyPolicy {
    /** Reject duplicate map keys by throwing [CborException] (RFC 8949 generic data model default). */
    REJECT,

    /** Retain the first occurrence of a key and ignore subsequent duplicate entries. */
    KEEP_FIRST,

    /** Overwrite the previous entry with the last occurrence of a duplicate key (legacy permissive behavior). */
    OVERWRITE_WITH_LAST,
}

/**
 * Canonical map key ordering rules defined by RFC 8949 section 4.2.1 and section 4.2.3 (RFC 7049 section 3.9).
 */
enum class CanonicalSortOrder {
    /**
     * RFC 8949 section 4.2.1 Core Deterministic Encoding order:
     * unsigned bytewise lexicographic order of deterministically encoded map keys.
     */
    CORE_DETERMINISTIC,

    /**
     * RFC 8949 section 4.2.3 / RFC 7049 section 3.9 Canonical CBOR order:
     * shorter encoded key first, breaking ties by unsigned bytewise lexicographic order.
     */
    LENGTH_FIRST,
}

/**
 * Canonicalization mode applied when encoding CBOR items via [CborEncoderConfig].
 */
enum class CanonicalMode {
    /** Preserve original widths, indefinite chunking, retained slices, and map iteration order. */
    NONE,

    /** RFC 8949 section 4.2.1 Core Deterministic Encoding (shortest widths, definite lengths, bytewise sorted maps). */
    CORE_DETERMINISTIC,

    /** RFC 8949 section 4.2.3 / RFC 7049 length-first canonical encoding (shortest widths, definite lengths, length-first sorted maps). */
    LENGTH_FIRST,
}

/**
 * Policy governing how [CborParser] tracks map keys for duplicate detection during streaming token traversal.
 */
enum class MapKeyTracking {
    /** Track all keys within each open map to enforce full RFC 8949 semantic duplicate-key detection. */
    FULL,

    /** Track up to [CborDecoderConfig.maxTrackedMapKeys] keys per open map so giant maps stay bounded in memory. */
    BOUNDED,

    /** Skip duplicate-key set storage during token traversal for strictly O(1) constant-memory map streaming. */
    NONE,
}

/**
 * Configuration controlling CBOR decoding behavior, strictness, duplicate map key handling, and structural limits.
 */
class CborDecoderConfig
    @JvmOverloads
    constructor(
        val duplicateMapKeyPolicy: DuplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT,
        val allowIndefiniteLength: Boolean = true,
        val requirePreferredSerialization: Boolean = false,
        val mapOrderValidation: CanonicalSortOrder? = null,
        val validateBignumTags: Boolean = false,
        val maxNestingDepth: Int = Int.MAX_VALUE,
        val mapKeyTracking: MapKeyTracking = MapKeyTracking.FULL,
        val maxTrackedMapKeys: Int = DEFAULT_MAX_TRACKED_MAP_KEYS,
    ) {
        init {
            require(maxNestingDepth >= 0) { "maxNestingDepth must be non-negative, got $maxNestingDepth" }
            require(maxTrackedMapKeys >= 0) { "maxTrackedMapKeys must be non-negative, got $maxTrackedMapKeys" }
        }

        @JvmOverloads
        fun copy(
            duplicateMapKeyPolicy: DuplicateMapKeyPolicy = this.duplicateMapKeyPolicy,
            allowIndefiniteLength: Boolean = this.allowIndefiniteLength,
            requirePreferredSerialization: Boolean = this.requirePreferredSerialization,
            mapOrderValidation: CanonicalSortOrder? = this.mapOrderValidation,
            validateBignumTags: Boolean = this.validateBignumTags,
            maxNestingDepth: Int = this.maxNestingDepth,
            mapKeyTracking: MapKeyTracking = this.mapKeyTracking,
            maxTrackedMapKeys: Int = this.maxTrackedMapKeys,
        ): CborDecoderConfig =
            CborDecoderConfig(
                duplicateMapKeyPolicy = duplicateMapKeyPolicy,
                allowIndefiniteLength = allowIndefiniteLength,
                requirePreferredSerialization = requirePreferredSerialization,
                mapOrderValidation = mapOrderValidation,
                validateBignumTags = validateBignumTags,
                maxNestingDepth = maxNestingDepth,
                mapKeyTracking = mapKeyTracking,
                maxTrackedMapKeys = maxTrackedMapKeys,
            )

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is CborDecoderConfig) return false
            return duplicateMapKeyPolicy == other.duplicateMapKeyPolicy &&
                allowIndefiniteLength == other.allowIndefiniteLength &&
                requirePreferredSerialization == other.requirePreferredSerialization &&
                mapOrderValidation == other.mapOrderValidation &&
                validateBignumTags == other.validateBignumTags &&
                maxNestingDepth == other.maxNestingDepth &&
                mapKeyTracking == other.mapKeyTracking &&
                maxTrackedMapKeys == other.maxTrackedMapKeys
        }

        override fun hashCode(): Int {
            var result = duplicateMapKeyPolicy.hashCode()
            result = 31 * result + allowIndefiniteLength.hashCode()
            result = 31 * result + requirePreferredSerialization.hashCode()
            result = 31 * result + (mapOrderValidation?.hashCode() ?: 0)
            result = 31 * result + validateBignumTags.hashCode()
            result = 31 * result + maxNestingDepth
            result = 31 * result + mapKeyTracking.hashCode()
            result = 31 * result + maxTrackedMapKeys
            return result
        }

        override fun toString(): String =
            "CborDecoderConfig(duplicateMapKeyPolicy=$duplicateMapKeyPolicy, allowIndefiniteLength=$allowIndefiniteLength, " +
                "requirePreferredSerialization=$requirePreferredSerialization, mapOrderValidation=$mapOrderValidation, " +
                "validateBignumTags=$validateBignumTags, maxNestingDepth=$maxNestingDepth, " +
                "mapKeyTracking=$mapKeyTracking, maxTrackedMapKeys=$maxTrackedMapKeys)"

        companion object {
            const val DEFAULT_MAX_TRACKED_MAP_KEYS: Int = 4096

            /** Default RFC 8949 generic data model decoder configuration. */
            @JvmField
            val DEFAULT = CborDecoderConfig()

            /** Strict RFC 8949 decoder rejecting duplicate map keys and invalid Tag 2/3 bignum payloads. */
            @JvmField
            val STRICT =
                CborDecoderConfig(
                    duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT,
                    validateBignumTags = true,
                )

            /** Verifies RFC 8949 section 4.2.1 Core Deterministic Encoding on input. */
            @JvmField
            val CORE_DETERMINISTIC =
                CborDecoderConfig(
                    duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT,
                    allowIndefiniteLength = false,
                    requirePreferredSerialization = true,
                    mapOrderValidation = CanonicalSortOrder.CORE_DETERMINISTIC,
                    validateBignumTags = true,
                )

            /** Verifies RFC 8949 section 4.2.3 / RFC 7049 length-first canonical encoding on input. */
            @JvmField
            val LENGTH_FIRST_CANONICAL =
                CborDecoderConfig(
                    duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT,
                    allowIndefiniteLength = false,
                    requirePreferredSerialization = true,
                    mapOrderValidation = CanonicalSortOrder.LENGTH_FIRST,
                    validateBignumTags = true,
                )
        }
    }

/**
 * Configuration controlling CBOR encoding, canonical map sorting, definite-length conversion,
 * bignum normalization, and IEEE 754 shortest floating-point narrowing.
 */
class CborEncoderConfig
    @JvmOverloads
    constructor(
        val canonicalMode: CanonicalMode = CanonicalMode.NONE,
        val narrowFloats: Boolean = canonicalMode != CanonicalMode.NONE,
        val definiteLengthsOnly: Boolean = canonicalMode != CanonicalMode.NONE,
        val normalizeBignums: Boolean = canonicalMode != CanonicalMode.NONE,
        val retainParsedSlices: Boolean =
            canonicalMode == CanonicalMode.NONE &&
                !narrowFloats &&
                !definiteLengthsOnly &&
                !normalizeBignums,
        val canonicalizeNaN: Boolean = false,
        val canonicalizeNegativeZero: Boolean = false,
    ) {
        @JvmOverloads
        fun copy(
            canonicalMode: CanonicalMode = this.canonicalMode,
            narrowFloats: Boolean = this.narrowFloats,
            definiteLengthsOnly: Boolean = this.definiteLengthsOnly,
            normalizeBignums: Boolean = this.normalizeBignums,
            retainParsedSlices: Boolean = this.retainParsedSlices,
            canonicalizeNaN: Boolean = this.canonicalizeNaN,
            canonicalizeNegativeZero: Boolean = this.canonicalizeNegativeZero,
        ): CborEncoderConfig =
            CborEncoderConfig(
                canonicalMode = canonicalMode,
                narrowFloats = narrowFloats,
                definiteLengthsOnly = definiteLengthsOnly,
                normalizeBignums = normalizeBignums,
                retainParsedSlices = retainParsedSlices,
                canonicalizeNaN = canonicalizeNaN,
                canonicalizeNegativeZero = canonicalizeNegativeZero,
            )

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is CborEncoderConfig) return false
            return canonicalMode == other.canonicalMode &&
                narrowFloats == other.narrowFloats &&
                definiteLengthsOnly == other.definiteLengthsOnly &&
                normalizeBignums == other.normalizeBignums &&
                retainParsedSlices == other.retainParsedSlices &&
                canonicalizeNaN == other.canonicalizeNaN &&
                canonicalizeNegativeZero == other.canonicalizeNegativeZero
        }

        override fun hashCode(): Int {
            var result = canonicalMode.hashCode()
            result = 31 * result + narrowFloats.hashCode()
            result = 31 * result + definiteLengthsOnly.hashCode()
            result = 31 * result + normalizeBignums.hashCode()
            result = 31 * result + retainParsedSlices.hashCode()
            result = 31 * result + canonicalizeNaN.hashCode()
            result = 31 * result + canonicalizeNegativeZero.hashCode()
            return result
        }

        override fun toString(): String =
            "CborEncoderConfig(canonicalMode=$canonicalMode, narrowFloats=$narrowFloats, " +
                "definiteLengthsOnly=$definiteLengthsOnly, normalizeBignums=$normalizeBignums, " +
                "retainParsedSlices=$retainParsedSlices, canonicalizeNaN=$canonicalizeNaN, " +
                "canonicalizeNegativeZero=$canonicalizeNegativeZero)"

        companion object {
            /** Default encoder preserving parsed wire snapshots, chunking, float widths, and map order. */
            @JvmField
            val DEFAULT = CborEncoderConfig()

            /** RFC 8949 section 4.2.1 Core Deterministic Encoding preset. */
            @JvmField
            val CORE_DETERMINISTIC =
                CborEncoderConfig(
                    canonicalMode = CanonicalMode.CORE_DETERMINISTIC,
                    narrowFloats = true,
                    definiteLengthsOnly = true,
                    normalizeBignums = true,
                    retainParsedSlices = false,
                )

            /** RFC 8949 section 4.2.3 / RFC 7049 length-first canonical encoding preset. */
            @JvmField
            val LENGTH_FIRST_CANONICAL =
                CborEncoderConfig(
                    canonicalMode = CanonicalMode.LENGTH_FIRST,
                    narrowFloats = true,
                    definiteLengthsOnly = true,
                    normalizeBignums = true,
                    retainParsedSlices = false,
                )
        }
    }
