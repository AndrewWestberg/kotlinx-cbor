package technology.westberg.kotlinx.cbor.model

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import java.math.BigInteger

/**
 * RFC 8949 Section 3.4.3 bignum codec (`Tag 2` unsigned bignums and `Tag 3` negative bignums)
 * with seamless promotion and demotion across the 64-bit [CborInteger] range.
 */
public object CborBignum {
    /** CBOR Tag `2` for unsigned arbitrary-precision bignums (RFC 8949 Section 3.4.3). */
    public const val UNSIGNED_TAG: Long = 2L

    /** CBOR Tag `3` for negative arbitrary-precision bignums encoding `-1 - value` (RFC 8949 Section 3.4.3). */
    public const val NEGATIVE_TAG: Long = 3L

    @get:JvmSynthetic
    internal val UNSIGNED_TAG_ULONG: ULong = 2uL

    @get:JvmSynthetic
    internal val NEGATIVE_TAG_ULONG: ULong = 3uL

    /**
     * Encodes an arbitrary-precision [value] as a CBOR data item.
     *
     * When [preferBasicInteger] is `true` (RFC 8949 Sections 3.4.3 and 4.2.1 preferred serialization),
     * values from `-2^64` through `2^64 - 1` are represented as [CborInteger]; larger magnitudes are
     * represented as `Tag 2` (`>= 0`) or `Tag 3` (`< 0`, encoding `-1 - value`) wrapping a minimal
     * big-endian [CborByteString].
     *
     * @param value Arbitrary-precision integer to encode.
     * @param enclosingTag Optional outer tag wrapping the resulting [CborInteger] or `Tag 2`/`Tag 3` bignum.
     * @param preferBasicInteger Whether to emit [CborInteger] when [value] fits in the 64-bit CBOR integer range.
     * @return The encoded [CborInteger] or tagged [CborByteString].
     */
    @JvmStatic
    @JvmOverloads
    public fun encode(
        value: BigInteger,
        enclosingTag: CborTag? = null,
        preferBasicInteger: Boolean = true,
    ): CborDataItem {
        if (preferBasicInteger && value >= CborInteger.MIN_VALUE && value <= CborInteger.MAX_VALUE) {
            return CborInteger(value, enclosingTag)
        }
        val negative = value.signum() < 0
        val magnitude = unsignedMagnitudeBytes(if (negative) value.not() else value)
        val bignumTag = CborTag(if (negative) NEGATIVE_TAG_ULONG else UNSIGNED_TAG_ULONG, enclosingTag)
        return CborByteString.fromOwnedBuffer(LongByteBuffer.wrap(magnitude), tag = bignumTag)
    }

    /**
     * Encodes an arbitrary-precision [value] as a CBOR data item, chunking bignum byte-string payloads exceeding [maxChunkBytes].
     *
     * When the minimal big-endian magnitude exceeds [maxChunkBytes], emits an indefinite-length
     * [CborByteString] of definite chunks each at most [maxChunkBytes] bytes long.
     *
     * @param value Arbitrary-precision integer to encode.
     * @param maxChunkBytes Maximum byte length per definite chunk; must be strictly positive (`> 0`).
     * @param enclosingTag Optional outer tag wrapping the resulting item.
     * @param preferBasicInteger Whether to emit [CborInteger] when [value] fits in the 64-bit CBOR integer range.
     * @param preserveChunkedFraming Whether deterministic encoders should preserve chunked framing and bypass bignum collapse when chunked.
     * @return The encoded [CborInteger] or tagged definite/chunked [CborByteString].
     * @throws IllegalArgumentException If [maxChunkBytes] is less than or equal to zero.
     */
    @JvmStatic
    @JvmOverloads
    public fun encodeChunked(
        value: BigInteger,
        maxChunkBytes: Int,
        enclosingTag: CborTag? = null,
        preferBasicInteger: Boolean = true,
        preserveChunkedFraming: Boolean = false,
    ): CborDataItem {
        require(maxChunkBytes > 0) { "maxChunkBytes must be positive, got $maxChunkBytes" }
        if (preferBasicInteger && value >= CborInteger.MIN_VALUE && value <= CborInteger.MAX_VALUE) {
            return CborInteger(value, enclosingTag)
        }
        val negative = value.signum() < 0
        val magnitude = unsignedMagnitudeBytes(if (negative) value.not() else value)
        val bignumTag = CborTag(if (negative) NEGATIVE_TAG_ULONG else UNSIGNED_TAG_ULONG, enclosingTag)
        if (magnitude.size <= maxChunkBytes) {
            return CborByteString.fromOwnedBuffer(LongByteBuffer.wrap(magnitude), tag = bignumTag)
        }
        val chunks = ArrayList<CborByteString>((magnitude.size + maxChunkBytes - 1) / maxChunkBytes)
        var offset = 0
        while (offset < magnitude.size) {
            val end = minOf(offset + maxChunkBytes, magnitude.size)
            chunks.add(CborByteString.fromOwnedBuffer(LongByteBuffer.wrap(magnitude.copyOfRange(offset, end))))
            offset = end
        }
        return CborByteString(
            tag = bignumTag,
            chunked = true,
            chunks = chunks,
            preserveChunkedFraming = preserveChunkedFraming,
        )
    }

    /**
     * Returns `true` if [item] is a [CborByteString] whose innermost tag is `2` or `3` without enclosing bignum tags.
     *
     * Unlike [decode] and [decodeOrNull] with `ignoreOuterTags = false`, this predicate allows
     * non-bignum outer tags (such as `Tag 55799`) enclosing `Tag 2` or `Tag 3`; only nested bignum
     * tags (`2` or `3` outside `2` or `3`) are rejected.
     *
     * @param item CBOR data item to test.
     * @return `true` if [item] is a `Tag 2` or `Tag 3` byte string without enclosing bignum tags.
     */
    @JvmStatic
    public fun isBignum(item: CborDataItem): Boolean {
        val innerTag = item.tag ?: return false
        val tagValue = innerTag.ulongValue
        return item is CborByteString &&
            (tagValue == UNSIGNED_TAG_ULONG || tagValue == NEGATIVE_TAG_ULONG) &&
            !hasBignumTag(innerTag.tag)
    }

    /**
     * Decodes [item] as a [BigInteger] from either a [CborInteger] or a `Tag 2` or `Tag 3` [CborByteString].
     *
     * When [requireMinimal] is `true`, rejects indefinite-length bignum byte strings, leading `0x00` bytes,
     * and bignum payloads that fit within the basic `-2^64` through `2^64 - 1` CBOR integer range.
     * When [ignoreOuterTags] is `true`, enclosing non-bignum outer tags (such as `Tag 55799`) are ignored;
     * enclosing bignum tags (`2` or `3`) are always rejected.
     *
     * @param item CBOR data item to decode.
     * @param requireMinimal Whether to enforce RFC 8949 minimal bignum encoding rules.
     * @param allowBasicInteger Whether to accept [CborInteger] in addition to `Tag 2`/`Tag 3` bignums.
     * @param ignoreOuterTags Whether to ignore non-bignum outer tags enclosing [item].
     * @return Decoded [BigInteger] value.
     * @throws CborException If [item] is not a valid integer or bignum under the requested options.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decode(
        item: CborDataItem,
        requireMinimal: Boolean = false,
        allowBasicInteger: Boolean = true,
        ignoreOuterTags: Boolean = false,
    ): BigInteger {
        if (item is CborInteger) {
            val intTag = item.tag
            if (hasBignumTag(intTag)) {
                throw CborException("Bignum tag 2 or 3 requires a byte string payload, got ${item.majorType}")
            }
            if (intTag == null || ignoreOuterTags) {
                if (!allowBasicInteger) {
                    throw CborException("Expected Tag 2 or Tag 3 bignum, got CborInteger")
                }
                return item.value
            }
        }
        val innerTag =
            item.tag ?: throw CborException(
                "Expected CborInteger or Tag 2/3 bignum, got untagged ${item.majorType}",
            )
        val tagValue = innerTag.ulongValue
        if (tagValue != UNSIGNED_TAG_ULONG && tagValue != NEGATIVE_TAG_ULONG) {
            throw CborException("Expected bignum tag 2 or 3, got tag $tagValue on ${item.majorType}")
        }
        if (hasBignumTag(innerTag.tag)) {
            throw CborException("Unexpected outer bignum tag enclosing bignum tag $tagValue")
        }
        if (!ignoreOuterTags && innerTag.tag != null) {
            throw CborException("Unexpected outer tag ${innerTag.tag.ulongValue} enclosing bignum tag $tagValue")
        }
        if (item !is CborByteString) {
            throw CborException("Bignum tag $tagValue requires a byte string payload, got ${item.majorType}")
        }
        if (requireMinimal && item.chunked) {
            throw CborException("Indefinite-length bignum byte string is not minimal for tag $tagValue")
        }
        val magnitude = extractByteStringBytes(item)
        if (requireMinimal) {
            if (magnitude.isNotEmpty() && magnitude[0] == 0.toByte()) {
                throw CborException("Leading zero byte in bignum tag $tagValue payload is not minimal")
            }
            if (magnitude.size <= 8) {
                throw CborException("Bignum tag $tagValue payload (${magnitude.size} bytes) fits in basic 64-bit CBOR integer range")
            }
        }
        val unsigned = if (magnitude.isEmpty()) BigInteger.ZERO else BigInteger(1, magnitude)
        return if (tagValue == NEGATIVE_TAG_ULONG) unsigned.not() else unsigned
    }

    /**
     * Decodes CBOR wire [bytes] using [config] and then decodes the resulting item via [decode].
     *
     * @param bytes Complete CBOR wire encoding of a single integer or bignum item.
     * @param config Decoder configuration applied when parsing [bytes].
     * @param requireMinimal Whether to enforce RFC 8949 minimal bignum encoding rules.
     * @param allowBasicInteger Whether to accept [CborInteger] in addition to `Tag 2`/`Tag 3` bignums.
     * @param ignoreOuterTags Whether to ignore non-bignum outer tags enclosing the decoded item.
     * @return Decoded [BigInteger] value.
     * @throws CborException If [bytes] are malformed CBOR, contain trailing bytes, or do not represent a valid integer/bignum.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decode(
        bytes: ByteArray,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        requireMinimal: Boolean = false,
        allowBasicInteger: Boolean = true,
        ignoreOuterTags: Boolean = false,
    ): BigInteger = decode(Cbor.decodeFull(bytes, config), requireMinimal, allowBasicInteger, ignoreOuterTags)

    /**
     * Decodes [item] as a [BigInteger] if it is a valid [CborInteger] or `Tag 2`/`Tag 3` [CborByteString], or returns `null`.
     *
     * Rejects enclosing non-bignum outer tags unless [ignoreOuterTags] is `true`, and always returns
     * `null` for nested bignum tags or malformed payloads.
     *
     * @param item CBOR data item to decode.
     * @param ignoreOuterTags Whether to ignore non-bignum outer tags enclosing [item].
     * @return Decoded [BigInteger], or `null` if [item] is not a valid integer or bignum.
     */
    @JvmStatic
    @JvmOverloads
    public fun decodeOrNull(
        item: CborDataItem,
        ignoreOuterTags: Boolean = false,
    ): BigInteger? {
        if (item is CborInteger) {
            val intTag = item.tag
            if (hasBignumTag(intTag)) return null
            if (intTag == null || ignoreOuterTags) {
                return item.value
            }
            return null
        }
        val innerTag = item.tag ?: return null
        if (hasBignumTag(innerTag.tag)) return null
        if (!ignoreOuterTags && innerTag.tag != null) return null
        val tagValue = innerTag.ulongValue
        if ((tagValue != UNSIGNED_TAG_ULONG && tagValue != NEGATIVE_TAG_ULONG) || item !is CborByteString) {
            return null
        }
        val magnitude =
            try {
                extractByteStringBytes(item)
            } catch (_: CborException) {
                return null
            }
        val unsigned = if (magnitude.isEmpty()) BigInteger.ZERO else BigInteger(1, magnitude)
        return if (tagValue == NEGATIVE_TAG_ULONG) unsigned.not() else unsigned
    }

    @JvmSynthetic
    internal fun hasBignumTag(tag: CborTag?): Boolean {
        var cur = tag
        while (cur != null) {
            val v = cur.ulongValue
            if (v == UNSIGNED_TAG_ULONG || v == NEGATIVE_TAG_ULONG) return true
            cur = cur.tag
        }
        return false
    }

    @JvmSynthetic
    internal fun validateNormalizableTagChain(item: CborDataItem) {
        val innerTag = item.tag ?: return
        if (item is CborByteString) {
            val v = innerTag.ulongValue
            if (v == UNSIGNED_TAG_ULONG || v == NEGATIVE_TAG_ULONG) {
                if (hasBignumTag(innerTag.tag)) {
                    throw CborException("Nested bignum tag enclosing bignum tag $v")
                }
            } else if (hasBignumTag(innerTag.tag)) {
                throw CborException("Bignum tag 2 or 3 cannot enclose tag $v")
            }
        } else if (hasBignumTag(innerTag)) {
            throw CborException("Bignum tag 2 or 3 requires a byte string payload, got ${item.majorType}")
        }
    }

    @JvmSynthetic
    internal fun unsignedMagnitudeBytes(nonNegative: BigInteger): ByteArray {
        require(nonNegative.signum() >= 0) { "Magnitude must be non-negative" }
        if (nonNegative.signum() == 0) return ByteArray(0)
        val raw = nonNegative.toByteArray()
        return if (raw.size > 1 && raw[0] == 0.toByte()) raw.copyOfRange(1, raw.size) else raw
    }

    @JvmSynthetic
    internal fun extractByteStringBytes(item: CborByteString): ByteArray = item.toByteArray()
}

/**
 * Decodes this [CborDataItem] as a [BigInteger] via [CborBignum.decode].
 *
 * @param requireMinimal Whether to enforce RFC 8949 minimal bignum encoding rules.
 * @param ignoreOuterTags Whether to ignore non-bignum outer tags enclosing this item.
 * @return Decoded [BigInteger] value.
 * @throws CborException If this item is not a valid integer or bignum under the requested options.
 */
@Throws(CborException::class)
public fun CborDataItem.toBigInteger(
    requireMinimal: Boolean = false,
    ignoreOuterTags: Boolean = false,
): BigInteger = CborBignum.decode(this, requireMinimal = requireMinimal, ignoreOuterTags = ignoreOuterTags)

/**
 * Decodes this [CborDataItem] as a [BigInteger] or returns `null` via [CborBignum.decodeOrNull].
 *
 * @param ignoreOuterTags Whether to ignore non-bignum outer tags enclosing this item.
 * @return Decoded [BigInteger], or `null` if this item is not a valid integer or bignum.
 */
public fun CborDataItem.toBigIntegerOrNull(ignoreOuterTags: Boolean = false): BigInteger? =
    CborBignum.decodeOrNull(this, ignoreOuterTags = ignoreOuterTags)
