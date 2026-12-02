package technology.westberg.kotlinx.cbor

/**
 * Policy governing how [Cbor], [CborCodec], [CborParser], and [CborChannel] handle duplicate keys within a CBOR map (RFC 8949 section 5.6).
 */
public enum class DuplicateMapKeyPolicy {
    /** Reject duplicate map keys by throwing [CborException] (RFC 8949 generic data model default). */
    REJECT,

    /** Retain the first occurrence of a key and ignore subsequent duplicate entries. */
    KEEP_FIRST,

    /** Overwrite the previous entry with the last occurrence of a duplicate key (legacy permissive behavior). */
    OVERWRITE_WITH_LAST,

    /** Retain all entries in wire order on [technology.westberg.kotlinx.cbor.model.CborMap.entryPairs], including duplicate keys. */
    KEEP_ALL,
}

/**
 * Resource bounds enforced during CBOR token and tree decoding (RFC 8949 section 10).
 *
 * @constructor Creates a new [CborStreamConstraints] instance with the specified limits.
 * @property maxNestingDepth Maximum allowed container and tag nesting depth.
 * @property maxPreallocationBytes Upper bound in bytes on eager buffer preallocation before incremental growth.
 * @property maxCollectionLength Maximum allowed number of elements in a CBOR array or entries in a CBOR map.
 * @property maxStringBytes Maximum allowed byte length of a single definite or indefinite byte/text string.
 * @property maxChunks Maximum allowed number of chunks in an indefinite-length byte or text string.
 * @property maxDocumentBytes Maximum allowed total wire byte length of a single decoded CBOR document.
 * @throws IllegalArgumentException If any limit is negative or [maxPreallocationBytes] is not positive.
 */
public class CborStreamConstraints
    @JvmOverloads
    constructor(
        public val maxNestingDepth: Int = DEFAULT_MAX_NESTING_DEPTH,
        public val maxPreallocationBytes: Int = DEFAULT_MAX_PREALLOCATION_BYTES,
        public val maxCollectionLength: Long = DEFAULT_MAX_COLLECTION_LENGTH,
        public val maxStringBytes: Long = DEFAULT_MAX_STRING_BYTES,
        public val maxChunks: Long = DEFAULT_MAX_CHUNKS,
        public val maxDocumentBytes: Long = DEFAULT_MAX_DOCUMENT_BYTES,
    ) {
        init {
            require(maxNestingDepth >= 0) { "maxNestingDepth must be non-negative, got $maxNestingDepth" }
            require(maxPreallocationBytes > 0) { "maxPreallocationBytes must be positive, got $maxPreallocationBytes" }
            require(maxCollectionLength >= 0L) { "maxCollectionLength must be non-negative, got $maxCollectionLength" }
            require(maxStringBytes >= 0L) { "maxStringBytes must be non-negative, got $maxStringBytes" }
            require(maxChunks >= 0L) { "maxChunks must be non-negative, got $maxChunks" }
            require(maxDocumentBytes >= 0L) { "maxDocumentBytes must be non-negative, got $maxDocumentBytes" }
        }

        /**
         * Returns a copy of these constraints with the specified fields overridden.
         *
         * @param maxNestingDepth Replacement maximum nesting depth.
         * @param maxPreallocationBytes Replacement eager preallocation cap in bytes.
         * @param maxCollectionLength Replacement maximum array element or map entry count.
         * @param maxStringBytes Replacement maximum string payload size in bytes.
         * @param maxChunks Replacement maximum indefinite string chunk count.
         * @param maxDocumentBytes Replacement maximum single-document byte size.
         * @return A new [CborStreamConstraints] instance reflecting the requested overrides.
         * @throws IllegalArgumentException If any resulting limit is invalid.
         */
        @JvmOverloads
        public fun copy(
            maxNestingDepth: Int = this.maxNestingDepth,
            maxPreallocationBytes: Int = this.maxPreallocationBytes,
            maxCollectionLength: Long = this.maxCollectionLength,
            maxStringBytes: Long = this.maxStringBytes,
            maxChunks: Long = this.maxChunks,
            maxDocumentBytes: Long = this.maxDocumentBytes,
        ): CborStreamConstraints =
            CborStreamConstraints(
                maxNestingDepth = maxNestingDepth,
                maxPreallocationBytes = maxPreallocationBytes,
                maxCollectionLength = maxCollectionLength,
                maxStringBytes = maxStringBytes,
                maxChunks = maxChunks,
                maxDocumentBytes = maxDocumentBytes,
            )

        /**
         * Compares this instance with [other] for equality across all constraint fields.
         *
         * @param other Object to compare against.
         * @return `true` if [other] is a [CborStreamConstraints] with identical limit values.
         */
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is CborStreamConstraints) return false
            return maxNestingDepth == other.maxNestingDepth &&
                maxPreallocationBytes == other.maxPreallocationBytes &&
                maxCollectionLength == other.maxCollectionLength &&
                maxStringBytes == other.maxStringBytes &&
                maxChunks == other.maxChunks &&
                maxDocumentBytes == other.maxDocumentBytes
        }

        /**
         * Computes a hash code from all constraint fields of this instance.
         *
         * @return Hash code consistent with [equals].
         */
        override fun hashCode(): Int {
            var result = maxNestingDepth
            result = 31 * result + maxPreallocationBytes
            result = 31 * result + maxCollectionLength.hashCode()
            result = 31 * result + maxStringBytes.hashCode()
            result = 31 * result + maxChunks.hashCode()
            result = 31 * result + maxDocumentBytes.hashCode()
            return result
        }

        /**
         * Returns a human-readable string listing all configured stream constraint limits.
         *
         * @return String representation of this [CborStreamConstraints].
         */
        override fun toString(): String =
            "CborStreamConstraints(maxNestingDepth=$maxNestingDepth, maxPreallocationBytes=$maxPreallocationBytes, " +
                "maxCollectionLength=$maxCollectionLength, maxStringBytes=$maxStringBytes, " +
                "maxChunks=$maxChunks, maxDocumentBytes=$maxDocumentBytes)"

        /** Default constants and preset [CborStreamConstraints] instances. */
        public companion object {
            /** Default maximum nesting depth (`1_000`). */
            public const val DEFAULT_MAX_NESTING_DEPTH: Int = 1_000

            /** Default eager preallocation cap in bytes (`65_536`). */
            public const val DEFAULT_MAX_PREALLOCATION_BYTES: Int = 65_536

            /** Default maximum array length or map entry count (`33_554_432`). */
            public const val DEFAULT_MAX_COLLECTION_LENGTH: Long = 33_554_432L

            /** Default maximum byte or text string payload size in bytes (`134_217_728`). */
            public const val DEFAULT_MAX_STRING_BYTES: Long = 134_217_728L

            /** Default maximum chunk count for an indefinite-length byte or text string (`1_048_576`). */
            public const val DEFAULT_MAX_CHUNKS: Long = 1_048_576L

            /** Default maximum single-document wire byte length (`17_179_869_184`). */
            public const val DEFAULT_MAX_DOCUMENT_BYTES: Long = 17_179_869_184L

            /** Default RFC 8949 section 10 resource bounds for untrusted CBOR streams. */
            @JvmField
            public val DEFAULT: CborStreamConstraints = CborStreamConstraints()

            /** Unbounded nesting, collection, string, chunk, and document limits (retaining incremental 64 KiB preallocation). */
            @JvmField
            public val UNBOUNDED: CborStreamConstraints =
                CborStreamConstraints(
                    maxNestingDepth = Int.MAX_VALUE,
                    maxPreallocationBytes = DEFAULT_MAX_PREALLOCATION_BYTES,
                    maxCollectionLength = Long.MAX_VALUE,
                    maxStringBytes = Long.MAX_VALUE,
                    maxChunks = Long.MAX_VALUE,
                    maxDocumentBytes = Long.MAX_VALUE,
                )
        }
    }

/**
 * Canonical map key ordering rules defined by RFC 8949 section 4.2.1 and section 4.2.3 (RFC 7049 section 3.9).
 */
public enum class CanonicalSortOrder {
    /**
     * RFC 8949 section 4.2.1 Core Deterministic Encoding order.
     *
     * Orders deterministically encoded map keys by unsigned bytewise lexicographic order.
     */
    CORE_DETERMINISTIC,

    /**
     * RFC 8949 section 4.2.3 and RFC 7049 section 3.9 Canonical CBOR order.
     *
     * Orders shorter encoded map keys first, breaking ties by unsigned bytewise lexicographic order.
     */
    LENGTH_FIRST,
}

/**
 * Canonicalization mode applied when encoding CBOR items via [CborEncoderConfig].
 */
public enum class CanonicalMode {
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
public enum class MapKeyTracking {
    /** Track all keys within each open map to enforce full RFC 8949 semantic duplicate-key detection. */
    FULL,

    /**
     * Track up to [CborDecoderConfig.maxTrackedMapKeys] keys per open map using a bounded 128-bit semantic-hash LRU table.
     *
     * When a map contains more unique keys than [CborDecoderConfig.maxTrackedMapKeys], the least recently
     * seen key hashes are evicted so giant maps stay bounded in memory while recent duplicates are still detected.
     */
    BOUNDED,

    /** Skip duplicate-key set storage during token traversal for strictly O(1) constant-memory map streaming. */
    NONE,
}

/**
 * Configuration controlling CBOR decoding behavior, strictness, duplicate map key handling, and structural limits.
 *
 * @constructor Creates a new [CborDecoderConfig], synchronizing `maxNestingDepth` with `streamConstraints`.
 * @property duplicateMapKeyPolicy Policy applied when duplicate map keys are encountered.
 * @property allowIndefiniteLength Whether indefinite-length byte strings, text strings, arrays, and maps are permitted.
 * @property requirePreferredSerialization Whether non-preferred integer, length, tag, or floating-point encodings are rejected.
 * @property mapOrderValidation Optional canonical map key sort order enforced on decoded maps, or `null` to skip order checks.
 * @property validateBignumTags Whether `Tag 2` and `Tag 3` bignums must wrap a byte string payload (and conform to preferred rules when enabled).
 * @param maxNestingDepth Maximum container and tag nesting depth; synchronized into `streamConstraints`.
 * @property mapKeyTracking Strategy used by [CborParser] to track map keys during streaming token traversal.
 * @property maxTrackedMapKeys Maximum number of 128-bit key hashes retained per open map when [mapKeyTracking] is [MapKeyTracking.BOUNDED].
 * @param streamConstraints Resource bounds enforced during decoding; its `maxNestingDepth` is synchronized with `maxNestingDepth`.
 * @property requireCanonicalNaN Whether non-canonical IEEE 754 NaN payloads are rejected on decode.
 * @throws IllegalArgumentException If `maxNestingDepth` or [maxTrackedMapKeys] is negative.
 */
public class CborDecoderConfig
    @JvmOverloads
    constructor(
        public val duplicateMapKeyPolicy: DuplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT,
        public val allowIndefiniteLength: Boolean = true,
        public val requirePreferredSerialization: Boolean = false,
        public val mapOrderValidation: CanonicalSortOrder? = null,
        public val validateBignumTags: Boolean = false,
        maxNestingDepth: Int = CborStreamConstraints.DEFAULT_MAX_NESTING_DEPTH,
        public val mapKeyTracking: MapKeyTracking = MapKeyTracking.FULL,
        public val maxTrackedMapKeys: Int = DEFAULT_MAX_TRACKED_MAP_KEYS,
        streamConstraints: CborStreamConstraints = CborStreamConstraints.DEFAULT,
        public val requireCanonicalNaN: Boolean = requirePreferredSerialization || mapOrderValidation != null,
    ) {
        /** Effective resource bounds enforced during decoding, synchronized with [maxNestingDepth]. */
        public val streamConstraints: CborStreamConstraints

        /** Effective maximum allowed container and tag nesting depth. */
        public val maxNestingDepth: Int

        init {
            require(maxNestingDepth >= 0) { "maxNestingDepth must be non-negative, got $maxNestingDepth" }
            require(maxTrackedMapKeys >= 0) { "maxTrackedMapKeys must be non-negative, got $maxTrackedMapKeys" }
            val syncedConstraints =
                when {
                    maxNestingDepth != CborStreamConstraints.DEFAULT_MAX_NESTING_DEPTH &&
                        streamConstraints.maxNestingDepth == CborStreamConstraints.DEFAULT_MAX_NESTING_DEPTH ->
                        streamConstraints.copy(maxNestingDepth = maxNestingDepth)
                    streamConstraints.maxNestingDepth != CborStreamConstraints.DEFAULT_MAX_NESTING_DEPTH &&
                        maxNestingDepth == CborStreamConstraints.DEFAULT_MAX_NESTING_DEPTH ->
                        streamConstraints
                    maxNestingDepth != streamConstraints.maxNestingDepth ->
                        streamConstraints.copy(maxNestingDepth = maxNestingDepth)
                    else -> streamConstraints
                }
            this.streamConstraints = syncedConstraints
            this.maxNestingDepth = syncedConstraints.maxNestingDepth
        }

        /**
         * Returns a copy of this decoder configuration with the specified fields overridden.
         *
         * @param duplicateMapKeyPolicy Replacement duplicate map key policy.
         * @param allowIndefiniteLength Replacement indefinite-length allowance flag.
         * @param requirePreferredSerialization Replacement preferred-serialization enforcement flag.
         * @param mapOrderValidation Replacement canonical map key ordering validation mode, or `null`.
         * @param validateBignumTags Replacement `Tag 2` / `Tag 3` bignum payload validation flag.
         * @param maxNestingDepth Replacement maximum nesting depth.
         * @param mapKeyTracking Replacement streaming map-key tracking policy.
         * @param maxTrackedMapKeys Replacement LRU key-hash capacity for [MapKeyTracking.BOUNDED].
         * @param streamConstraints Replacement resource bounds.
         * @param requireCanonicalNaN Replacement canonical NaN enforcement flag.
         * @return A new [CborDecoderConfig] instance with the requested overrides applied.
         * @throws IllegalArgumentException If [maxNestingDepth] or [maxTrackedMapKeys] is negative.
         */
        @JvmOverloads
        public fun copy(
            duplicateMapKeyPolicy: DuplicateMapKeyPolicy = this.duplicateMapKeyPolicy,
            allowIndefiniteLength: Boolean = this.allowIndefiniteLength,
            requirePreferredSerialization: Boolean = this.requirePreferredSerialization,
            mapOrderValidation: CanonicalSortOrder? = this.mapOrderValidation,
            validateBignumTags: Boolean = this.validateBignumTags,
            maxNestingDepth: Int = this.maxNestingDepth,
            mapKeyTracking: MapKeyTracking = this.mapKeyTracking,
            maxTrackedMapKeys: Int = this.maxTrackedMapKeys,
            streamConstraints: CborStreamConstraints = this.streamConstraints,
            requireCanonicalNaN: Boolean =
                if (requirePreferredSerialization != this.requirePreferredSerialization ||
                    mapOrderValidation != this.mapOrderValidation
                ) {
                    requirePreferredSerialization || mapOrderValidation != null
                } else {
                    this.requireCanonicalNaN
                },
        ): CborDecoderConfig {
            val syncedConstraints =
                if (streamConstraints !== this.streamConstraints && maxNestingDepth == this.maxNestingDepth) {
                    streamConstraints
                } else if (maxNestingDepth != streamConstraints.maxNestingDepth) {
                    streamConstraints.copy(maxNestingDepth = maxNestingDepth)
                } else {
                    streamConstraints
                }
            return CborDecoderConfig(
                duplicateMapKeyPolicy = duplicateMapKeyPolicy,
                allowIndefiniteLength = allowIndefiniteLength,
                requirePreferredSerialization = requirePreferredSerialization,
                mapOrderValidation = mapOrderValidation,
                validateBignumTags = validateBignumTags,
                maxNestingDepth = syncedConstraints.maxNestingDepth,
                mapKeyTracking = mapKeyTracking,
                maxTrackedMapKeys = maxTrackedMapKeys,
                streamConstraints = syncedConstraints,
                requireCanonicalNaN = requireCanonicalNaN,
            )
        }

        /**
         * Compares this decoder configuration with [other] for equality across all option fields.
         *
         * @param other Object to compare against.
         * @return `true` if [other] is a [CborDecoderConfig] with identical configuration values.
         */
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
                maxTrackedMapKeys == other.maxTrackedMapKeys &&
                streamConstraints == other.streamConstraints &&
                requireCanonicalNaN == other.requireCanonicalNaN
        }

        /**
         * Computes a hash code from all option fields of this decoder configuration.
         *
         * @return Hash code consistent with [equals].
         */
        override fun hashCode(): Int {
            var result = duplicateMapKeyPolicy.hashCode()
            result = 31 * result + allowIndefiniteLength.hashCode()
            result = 31 * result + requirePreferredSerialization.hashCode()
            result = 31 * result + (mapOrderValidation?.hashCode() ?: 0)
            result = 31 * result + validateBignumTags.hashCode()
            result = 31 * result + maxNestingDepth
            result = 31 * result + mapKeyTracking.hashCode()
            result = 31 * result + maxTrackedMapKeys
            result = 31 * result + streamConstraints.hashCode()
            result = 31 * result + requireCanonicalNaN.hashCode()
            return result
        }

        /**
         * Returns a human-readable string listing all configured decoder options.
         *
         * @return String representation of this [CborDecoderConfig].
         */
        override fun toString(): String =
            "CborDecoderConfig(duplicateMapKeyPolicy=$duplicateMapKeyPolicy, allowIndefiniteLength=$allowIndefiniteLength, " +
                "requirePreferredSerialization=$requirePreferredSerialization, mapOrderValidation=$mapOrderValidation, " +
                "validateBignumTags=$validateBignumTags, maxNestingDepth=$maxNestingDepth, " +
                "mapKeyTracking=$mapKeyTracking, maxTrackedMapKeys=$maxTrackedMapKeys, " +
                "streamConstraints=$streamConstraints, requireCanonicalNaN=$requireCanonicalNaN)"

        /** Default constants and preset [CborDecoderConfig] instances. */
        public companion object {
            /** Default maximum number of tracked map key hashes per open map in [MapKeyTracking.BOUNDED] mode (`4096`). */
            public const val DEFAULT_MAX_TRACKED_MAP_KEYS: Int = 4096

            /** Default RFC 8949 generic data model decoder configuration. */
            @JvmField
            public val DEFAULT: CborDecoderConfig = CborDecoderConfig()

            /** Strict RFC 8949 decoder rejecting duplicate map keys and invalid Tag 2/3 bignum payloads. */
            @JvmField
            public val STRICT: CborDecoderConfig =
                CborDecoderConfig(
                    duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT,
                    validateBignumTags = true,
                )

            /** Verifies RFC 8949 section 4.2.1 Core Deterministic Encoding on input. */
            @JvmField
            public val CORE_DETERMINISTIC: CborDecoderConfig =
                CborDecoderConfig(
                    duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT,
                    allowIndefiniteLength = false,
                    requirePreferredSerialization = true,
                    mapOrderValidation = CanonicalSortOrder.CORE_DETERMINISTIC,
                    validateBignumTags = true,
                )

            /** Verifies RFC 8949 section 4.2.3 / RFC 7049 length-first canonical encoding on input. */
            @JvmField
            public val LENGTH_FIRST_CANONICAL: CborDecoderConfig =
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
 *
 * @constructor Creates a new [CborEncoderConfig] with the specified encoding options.
 * @property canonicalMode Deterministic canonicalization mode applied to maps and scalar widths.
 * @property narrowFloats Whether IEEE 754 floats are narrowed to their shortest lossless width (half, single, or double).
 * @property definiteLengthsOnly Whether indefinite-length strings, arrays, and maps are converted to definite-length encodings.
 * @property normalizeBignums Whether `Tag 2` and `Tag 3` bignums are normalized by stripping leading zero bytes and demoting 64-bit values to basic integers.
 * @property retainParsedSlices Whether unchanged decoded items may emit their retained original wire slices verbatim.
 * @property canonicalizeNaN Whether IEEE 754 NaN values are encoded as canonical half-precision quiet NaN (`0xf97e00`).
 * @property canonicalizeNegativeZero Whether `-0.0` is canonicalized to `+0.0` when encoding floating-point values.
 * @property allowDuplicateMapKeys Whether [CborGenerator] permits duplicate keys within a map (only valid when [canonicalMode] is [CanonicalMode.NONE]).
 * @throws IllegalArgumentException If [allowDuplicateMapKeys] is `true` while [canonicalMode] is not [CanonicalMode.NONE].
 */
public class CborEncoderConfig
    @JvmOverloads
    constructor(
        public val canonicalMode: CanonicalMode = CanonicalMode.NONE,
        public val narrowFloats: Boolean = canonicalMode != CanonicalMode.NONE,
        public val definiteLengthsOnly: Boolean = canonicalMode != CanonicalMode.NONE,
        public val normalizeBignums: Boolean = canonicalMode != CanonicalMode.NONE,
        public val retainParsedSlices: Boolean =
            canonicalMode == CanonicalMode.NONE &&
                !narrowFloats &&
                !definiteLengthsOnly &&
                !normalizeBignums,
        public val canonicalizeNaN: Boolean = false,
        public val canonicalizeNegativeZero: Boolean = false,
        public val allowDuplicateMapKeys: Boolean = false,
    ) {
        init {
            require(!allowDuplicateMapKeys || canonicalMode == CanonicalMode.NONE) {
                "allowDuplicateMapKeys cannot be enabled in deterministic canonical encoding mode ($canonicalMode)"
            }
        }

        /**
         * Returns a copy of this encoder configuration with the specified fields overridden.
         *
         * Changing [canonicalMode] updates derived defaults for [narrowFloats], [definiteLengthsOnly],
         * [normalizeBignums], and [retainParsedSlices] unless those parameters are supplied explicitly.
         *
         * @param canonicalMode Replacement canonical encoding mode.
         * @param narrowFloats Replacement floating-point narrowing flag.
         * @param definiteLengthsOnly Replacement definite-length conversion flag.
         * @param normalizeBignums Replacement bignum normalization flag.
         * @param retainParsedSlices Replacement retained-slice reuse flag.
         * @param canonicalizeNaN Replacement canonical NaN encoding flag.
         * @param canonicalizeNegativeZero Replacement negative-zero canonicalization flag.
         * @param allowDuplicateMapKeys Replacement duplicate map key allowance flag.
         * @return A new [CborEncoderConfig] instance reflecting the requested overrides.
         * @throws IllegalArgumentException If [allowDuplicateMapKeys] is `true` while [canonicalMode] is not [CanonicalMode.NONE].
         */
        @JvmOverloads
        public fun copy(
            canonicalMode: CanonicalMode = this.canonicalMode,
            narrowFloats: Boolean =
                if (canonicalMode != this.canonicalMode) {
                    canonicalMode != CanonicalMode.NONE
                } else {
                    this.narrowFloats
                },
            definiteLengthsOnly: Boolean =
                if (canonicalMode != this.canonicalMode) {
                    canonicalMode != CanonicalMode.NONE
                } else {
                    this.definiteLengthsOnly
                },
            normalizeBignums: Boolean =
                if (canonicalMode != this.canonicalMode) {
                    canonicalMode != CanonicalMode.NONE
                } else {
                    this.normalizeBignums
                },
            retainParsedSlices: Boolean =
                if (canonicalMode != this.canonicalMode ||
                    narrowFloats != this.narrowFloats ||
                    definiteLengthsOnly != this.definiteLengthsOnly ||
                    normalizeBignums != this.normalizeBignums
                ) {
                    canonicalMode == CanonicalMode.NONE &&
                        !narrowFloats &&
                        !definiteLengthsOnly &&
                        !normalizeBignums
                } else {
                    this.retainParsedSlices
                },
            canonicalizeNaN: Boolean = this.canonicalizeNaN,
            canonicalizeNegativeZero: Boolean = this.canonicalizeNegativeZero,
            allowDuplicateMapKeys: Boolean = this.allowDuplicateMapKeys,
        ): CborEncoderConfig =
            CborEncoderConfig(
                canonicalMode = canonicalMode,
                narrowFloats = narrowFloats,
                definiteLengthsOnly = definiteLengthsOnly,
                normalizeBignums = normalizeBignums,
                retainParsedSlices = retainParsedSlices,
                canonicalizeNaN = canonicalizeNaN,
                canonicalizeNegativeZero = canonicalizeNegativeZero,
                allowDuplicateMapKeys = allowDuplicateMapKeys,
            )

        /**
         * Compares this encoder configuration with [other] for equality across all option fields.
         *
         * @param other Object to compare against.
         * @return `true` if [other] is a [CborEncoderConfig] with identical configuration values.
         */
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is CborEncoderConfig) return false
            return canonicalMode == other.canonicalMode &&
                narrowFloats == other.narrowFloats &&
                definiteLengthsOnly == other.definiteLengthsOnly &&
                normalizeBignums == other.normalizeBignums &&
                retainParsedSlices == other.retainParsedSlices &&
                canonicalizeNaN == other.canonicalizeNaN &&
                canonicalizeNegativeZero == other.canonicalizeNegativeZero &&
                allowDuplicateMapKeys == other.allowDuplicateMapKeys
        }

        /**
         * Computes a hash code from all option fields of this encoder configuration.
         *
         * @return Hash code consistent with [equals].
         */
        override fun hashCode(): Int {
            var result = canonicalMode.hashCode()
            result = 31 * result + narrowFloats.hashCode()
            result = 31 * result + definiteLengthsOnly.hashCode()
            result = 31 * result + normalizeBignums.hashCode()
            result = 31 * result + retainParsedSlices.hashCode()
            result = 31 * result + canonicalizeNaN.hashCode()
            result = 31 * result + canonicalizeNegativeZero.hashCode()
            result = 31 * result + allowDuplicateMapKeys.hashCode()
            return result
        }

        /**
         * Returns a human-readable string listing all configured encoder options.
         *
         * @return String representation of this [CborEncoderConfig].
         */
        override fun toString(): String =
            "CborEncoderConfig(canonicalMode=$canonicalMode, narrowFloats=$narrowFloats, " +
                "definiteLengthsOnly=$definiteLengthsOnly, normalizeBignums=$normalizeBignums, " +
                "retainParsedSlices=$retainParsedSlices, canonicalizeNaN=$canonicalizeNaN, " +
                "canonicalizeNegativeZero=$canonicalizeNegativeZero, allowDuplicateMapKeys=$allowDuplicateMapKeys)"

        /** Preset [CborEncoderConfig] instances. */
        public companion object {
            /** Default encoder preserving parsed wire snapshots, chunking, float widths, and map order. */
            @JvmField
            public val DEFAULT: CborEncoderConfig = CborEncoderConfig()

            /** RFC 8949 section 4.2.1 Core Deterministic Encoding preset. */
            @JvmField
            public val CORE_DETERMINISTIC: CborEncoderConfig =
                CborEncoderConfig(
                    canonicalMode = CanonicalMode.CORE_DETERMINISTIC,
                    narrowFloats = true,
                    definiteLengthsOnly = true,
                    normalizeBignums = true,
                    retainParsedSlices = false,
                )

            /** RFC 8949 section 4.2.3 / RFC 7049 length-first canonical encoding preset. */
            @JvmField
            public val LENGTH_FIRST_CANONICAL: CborEncoderConfig =
                CborEncoderConfig(
                    canonicalMode = CanonicalMode.LENGTH_FIRST,
                    narrowFloats = true,
                    definiteLengthsOnly = true,
                    normalizeBignums = true,
                    retainParsedSlices = false,
                )
        }
    }
