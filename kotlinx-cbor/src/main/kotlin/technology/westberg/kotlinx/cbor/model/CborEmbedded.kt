package technology.westberg.kotlinx.cbor.model

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborDirectEncoder
import technology.westberg.kotlinx.cbor.CborEncoderConfig
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.CborSliceParsers
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer

/**
 * Bidirectional helpers for RFC 8949 Section 3.4.5.1 (`Tag 24` encoded CBOR data items).
 *
 * Supports both definite-length and chunked [CborByteString] payloads as well as embedded RFC 8742
 * CBOR sequences. Decoding propagates the enclosing byte string's parsed nesting depth plus its tag
 * count (at least `1`) as the initial nesting depth so nested `Tag 24` wrappers cannot bypass
 * [CborDecoderConfig.maxNestingDepth].
 */
public object CborEmbedded {
    /** CBOR Tag `24` for byte strings containing an encoded CBOR data item (RFC 8949 Section 3.4.5.1). */
    public const val TAG: Long = CborTag.ENCODED_CBOR
    private val TAG_ULONG: ULong = CborTag.ENCODED_CBOR.toULong()

    /**
     * Encodes [item] using [config] and wraps the encoded bytes in a `Tag 24` [CborByteString].
     *
     * @param item CBOR data item to serialize into the embedded payload.
     * @param config Encoder configuration for the inner item.
     * @param enclosingTag Optional outer tag enclosing `Tag 24`.
     * @return A `Tag 24` [CborByteString] holding the encoded bytes of [item].
     * @throws CborException If encoding [item] fails.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun encode(
        item: CborDataItem,
        config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
        enclosingTag: CborTag? = null,
    ): CborByteString {
        val innerBytes = Cbor.encodeToByteArray(item, config)
        return CborByteString.fromOwnedBuffer(LongByteBuffer.wrap(innerBytes), tag = CborTag(TAG_ULONG, enclosingTag))
    }

    /**
     * Wraps pre-encoded [rawCborBytes] in a `Tag 24` [CborByteString] without validating CBOR well-formedness.
     *
     * Makes a defensive copy of [rawCborBytes] so subsequent caller mutations do not affect the
     * returned byte string.
     *
     * @param rawCborBytes Pre-encoded byte payload to wrap.
     * @param enclosingTag Optional outer tag enclosing `Tag 24`.
     * @return A `Tag 24` [CborByteString] wrapping a copy of [rawCborBytes].
     */
    @JvmStatic
    @JvmOverloads
    public fun encodeBytes(
        rawCborBytes: ByteArray,
        enclosingTag: CborTag? = null,
    ): CborByteString =
        CborByteString.fromOwnedBuffer(LongByteBuffer.wrap(rawCborBytes.copyOf()), tag = CborTag(TAG_ULONG, enclosingTag))

    /**
     * Encodes [items] as a concatenated CBOR sequence using [config] and wraps the resulting bytes in a `Tag 24` [CborByteString].
     *
     * @param items Zero or more CBOR data items to serialize consecutively.
     * @param config Encoder configuration for the inner items.
     * @param enclosingTag Optional outer tag enclosing `Tag 24`.
     * @return A `Tag 24` [CborByteString] holding the encoded sequence bytes.
     * @throws CborException If encoding any item fails.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun encodeSequence(
        items: Iterable<CborDataItem>,
        config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
        enclosingTag: CborTag? = null,
    ): CborByteString = CborDirectEncoder.encodeSequenceToByteString(items, config, enclosingTag)

    /**
     * Returns `true` if [item] is an unenclosed `Tag 24` [CborByteString].
     *
     * Does not inspect or validate the embedded bytes inside [item].
     *
     * @param item CBOR data item to test.
     * @return `true` if [item] is a [CborByteString] with sole tag `24`.
     */
    @JvmStatic
    public fun isEmbeddedCbor(item: CborDataItem): Boolean {
        val innerTag = item.tag ?: return false
        return item is CborByteString && innerTag.ulongValue == TAG_ULONG && innerTag.tag == null
    }

    /**
     * Unwraps a definite or chunked `Tag 24` [CborByteString] and decodes the single embedded CBOR item according to [config].
     *
     * Tag validation follows the ([requireTag], [ignoreOuterTags]) matrix:
     * - `requireTag = true, ignoreOuterTags = false`: requires an unenclosed `Tag 24` byte string.
     * - `requireTag = true, ignoreOuterTags = true`: requires innermost `Tag 24` and ignores outer tags.
     * - `requireTag = false, ignoreOuterTags = false`: accepts an untagged or unenclosed `Tag 24` byte string.
     * - `requireTag = false, ignoreOuterTags = true`: accepts any [CborByteString] regardless of tags.
     *
     * The outer byte string's parsed nesting depth plus its tag depth (at least `1`) is carried forward
     * as the initial nesting depth when enforcing [CborDecoderConfig.maxNestingDepth].
     *
     * @param item CBOR data item containing the embedded CBOR bytes.
     * @param config Decoder configuration for the embedded item.
     * @param requireTag Whether innermost `Tag 24` is required.
     * @param ignoreOuterTags Whether outer tags (or arbitrary tags when [requireTag] is `false`) are ignored.
     * @return The single decoded embedded [CborDataItem].
     * @throws CborException On tag/type mismatch, malformed embedded CBOR, nesting depth overflow, or trailing bytes.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decode(
        item: CborDataItem,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        requireTag: Boolean = true,
        ignoreOuterTags: Boolean = false,
    ): CborDataItem {
        val byteString = extractEmbeddedByteString(item, requireTag, ignoreOuterTags)
        val initialDepth = computeEmbeddedInitialDepth(byteString)
        return CborSliceParsers.decodeFullBuffer(byteString.toLongByteBuffer(), config, initialDepth = initialDepth)
    }

    /**
     * Decodes outer CBOR wire [bytes] with [config] and then decodes the embedded CBOR item via [decode].
     *
     * @param bytes Complete CBOR wire bytes of the outer byte string item.
     * @param config Decoder configuration applied to both the outer and embedded items.
     * @param requireTag Whether innermost `Tag 24` is required.
     * @param ignoreOuterTags Whether outer tags (or arbitrary tags when [requireTag] is `false`) are ignored.
     * @return The single decoded embedded [CborDataItem].
     * @throws CborException If either the outer item or embedded item fails decoding or tag validation.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decode(
        bytes: ByteArray,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        requireTag: Boolean = true,
        ignoreOuterTags: Boolean = false,
    ): CborDataItem = decode(Cbor.decodeFull(bytes, config), config, requireTag, ignoreOuterTags)

    /**
     * Unwraps a definite or chunked `Tag 24` [CborByteString] and decodes zero or more concatenated embedded CBOR items (RFC 8742).
     *
     * Applies the same ([requireTag], [ignoreOuterTags]) tag validation matrix and initial nesting depth
     * propagation as [decode].
     *
     * @param item CBOR data item containing the embedded CBOR sequence.
     * @param config Decoder configuration for the embedded sequence.
     * @param requireTag Whether innermost `Tag 24` is required.
     * @param ignoreOuterTags Whether outer tags (or arbitrary tags when [requireTag] is `false`) are ignored.
     * @return Decoded list of embedded [CborDataItem] values (empty if the payload is empty).
     * @throws CborException On tag/type mismatch, malformed embedded CBOR, or constraint violations.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeSequence(
        item: CborDataItem,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        requireTag: Boolean = true,
        ignoreOuterTags: Boolean = false,
    ): List<CborDataItem> {
        val byteString = extractEmbeddedByteString(item, requireTag, ignoreOuterTags)
        val initialDepth = computeEmbeddedInitialDepth(byteString)
        return CborSliceParsers.decodeSequenceBuffer(byteString.toLongByteBuffer(), config, initialDepth = initialDepth)
    }

    /**
     * Decodes outer CBOR wire [bytes] with [config] and then decodes the embedded CBOR sequence via [decodeSequence].
     *
     * @param bytes Complete CBOR wire bytes of the outer byte string item.
     * @param config Decoder configuration applied to both the outer item and embedded sequence.
     * @param requireTag Whether innermost `Tag 24` is required.
     * @param ignoreOuterTags Whether outer tags (or arbitrary tags when [requireTag] is `false`) are ignored.
     * @return Decoded list of embedded [CborDataItem] values.
     * @throws CborException If either the outer item or embedded sequence fails decoding or tag validation.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeSequence(
        bytes: ByteArray,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        requireTag: Boolean = true,
        ignoreOuterTags: Boolean = false,
    ): List<CborDataItem> = decodeSequence(Cbor.decodeFull(bytes, config), config, requireTag, ignoreOuterTags)

    private fun computeEmbeddedInitialDepth(byteString: CborByteString): Int {
        var tagCount = 0
        var cur = byteString.tag
        while (cur != null) {
            if (tagCount < Int.MAX_VALUE) tagCount++
            cur = cur.tag
        }
        val effectiveTags = if (tagCount == 0) 1 else tagCount
        val total = byteString.parsedDepth.toLong() + effectiveTags.toLong()
        return total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    private fun extractEmbeddedByteString(
        item: CborDataItem,
        requireTag: Boolean,
        ignoreOuterTags: Boolean,
    ): CborByteString {
        val innerTag = item.tag
        if (requireTag) {
            if (innerTag == null) {
                throw CborException("Expected CBOR Tag 24 (#6.24) embedded CBOR byte string, got untagged ${item.majorType}")
            }
            if (innerTag.ulongValue != TAG_ULONG) {
                throw CborException(
                    "Expected CBOR Tag 24 (#6.24) embedded CBOR byte string, got tag ${innerTag.ulongValue} on ${item.majorType}",
                )
            }
            if (!ignoreOuterTags && innerTag.tag != null) {
                throw CborException("Unexpected outer tag ${innerTag.tag.ulongValue} enclosing CBOR Tag 24 (#6.24)")
            }
        } else if (innerTag != null && !ignoreOuterTags) {
            if (innerTag.ulongValue != TAG_ULONG) {
                throw CborException(
                    "Expected untagged or CBOR Tag 24 (#6.24) embedded CBOR byte string, got tag ${innerTag.ulongValue} on ${item.majorType}",
                )
            }
            if (innerTag.tag != null) {
                throw CborException("Unexpected outer tag ${innerTag.tag.ulongValue} enclosing CBOR Tag 24 (#6.24)")
            }
        }
        return item as? CborByteString
            ?: throw CborException("CBOR Tag 24 (#6.24) embedded CBOR requires a byte string payload, got ${item.majorType}")
    }
}

/**
 * Encodes this [CborDataItem] as a `Tag 24` embedded CBOR [CborByteString] according to [config].
 *
 * @param config Encoder configuration for this item.
 * @param enclosingTag Optional outer tag enclosing `Tag 24`.
 * @return A `Tag 24` [CborByteString] holding the encoded bytes.
 * @throws CborException If encoding fails.
 */
@Throws(CborException::class)
public fun CborDataItem.encodeEmbeddedCbor(
    config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
    enclosingTag: CborTag? = null,
): CborByteString = CborEmbedded.encode(this, config, enclosingTag)

/**
 * Decodes a single embedded CBOR item from this definite or chunked `Tag 24` [CborDataItem] via [CborEmbedded.decode].
 *
 * @param config Decoder configuration for the embedded item.
 * @param requireTag Whether innermost `Tag 24` is required.
 * @param ignoreOuterTags Whether outer tags (or arbitrary tags when [requireTag] is `false`) are ignored.
 * @return The single decoded embedded [CborDataItem].
 * @throws CborException On tag/type mismatch, malformed embedded CBOR, nesting depth overflow, or trailing bytes.
 */
@Throws(CborException::class)
public fun CborDataItem.decodeEmbeddedCbor(
    config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
    requireTag: Boolean = true,
    ignoreOuterTags: Boolean = false,
): CborDataItem = CborEmbedded.decode(this, config, requireTag, ignoreOuterTags)

/**
 * Decodes an embedded CBOR sequence from this definite or chunked `Tag 24` [CborDataItem] via [CborEmbedded.decodeSequence].
 *
 * @param config Decoder configuration for the embedded sequence.
 * @param requireTag Whether innermost `Tag 24` is required.
 * @param ignoreOuterTags Whether outer tags (or arbitrary tags when [requireTag] is `false`) are ignored.
 * @return Decoded list of embedded [CborDataItem] values.
 * @throws CborException On tag/type mismatch, malformed embedded CBOR, or constraint violations.
 */
@Throws(CborException::class)
public fun CborDataItem.decodeEmbeddedCborSequence(
    config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
    requireTag: Boolean = true,
    ignoreOuterTags: Boolean = false,
): List<CborDataItem> = CborEmbedded.decodeSequence(this, config, requireTag, ignoreOuterTags)
