package technology.westberg.kotlinx.cbor.model

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import java.math.BigInteger

/**
 * RFC 8949 section 3.4.3 bignum codec (`Tag 2` unsigned bignums and `Tag 3` negative bignums)
 * with seamless promotion/demotion across the 64-bit [CborInteger] range.
 */
public object CborBignum {
    public const val UNSIGNED_TAG: Long = 2L
    public const val NEGATIVE_TAG: Long = 3L

    @get:JvmSynthetic
    internal val UNSIGNED_TAG_ULONG: ULong = 2uL

    @get:JvmSynthetic
    internal val NEGATIVE_TAG_ULONG: ULong = 3uL

    /**
     * Encodes an arbitrary-precision [value] as a CBOR data item.
     *
     * When [preferBasicInteger] is `true` (RFC 8949 section 3.4.3 / 4.2.1 preferred serialization),
     * values in `-2^64 .. 2^64 - 1` are represented as [CborInteger]; larger magnitudes are represented
     * as `Tag 2` (`>= 0`) or `Tag 3` (`< 0`, encoding `-1 - value`) wrapping a minimal big-endian [CborByteString].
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
     * Encodes an arbitrary-precision [value] as a CBOR data item, chunking bignum byte-string payloads
     * exceeding [maxChunkBytes] into an indefinite-length [CborByteString] of definite chunks `<= maxChunkBytes`.
     */
    @JvmStatic
    @JvmOverloads
    public fun encodeChunked(
        value: BigInteger,
        maxChunkBytes: Int,
        enclosingTag: CborTag? = null,
        preferBasicInteger: Boolean = true,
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
        return CborByteString(tag = bignumTag, chunked = true, chunks = chunks)
    }

    /** Returns `true` if [item] is a [CborByteString] whose innermost tag is `2` or `3` without enclosing bignum tags. */
    @JvmStatic
    public fun isBignum(item: CborDataItem): Boolean {
        val innerTag = item.tag ?: return false
        val tagValue = innerTag.ulongValue
        return item is CborByteString &&
            (tagValue == UNSIGNED_TAG_ULONG || tagValue == NEGATIVE_TAG_ULONG) &&
            !hasBignumTag(innerTag.tag)
    }

    /**
     * Decodes [item] as a [BigInteger] from either a [CborInteger] (when [allowBasicInteger] is `true`)
     * or a `Tag 2` / `Tag 3` [CborByteString].
     *
     * When [requireMinimal] is `true`, rejects indefinite-length bignum byte strings, leading `0x00` bytes,
     * and bignum payloads that fit within the basic `-2^64 .. 2^64 - 1` CBOR integer range.
     * When [ignoreOuterTags] is `true`, enclosing non-bignum outer tags (such as `Tag 55799`) are ignored.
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
     * Returns the [BigInteger] value of [item] if it is an untagged [CborInteger] or an unenclosed
     * `Tag 2` / `Tag 3` [CborByteString] (ignoring non-bignum outer tags when [ignoreOuterTags] is `true`), or `null` otherwise.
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

/** Decodes this [CborDataItem] as a [BigInteger] via [CborBignum.decode]. */
@Throws(CborException::class)
public fun CborDataItem.toBigInteger(
    requireMinimal: Boolean = false,
    ignoreOuterTags: Boolean = false,
): BigInteger = CborBignum.decode(this, requireMinimal = requireMinimal, ignoreOuterTags = ignoreOuterTags)

/** Decodes this [CborDataItem] as a [BigInteger] or returns `null` via [CborBignum.decodeOrNull]. */
public fun CborDataItem.toBigIntegerOrNull(ignoreOuterTags: Boolean = false): BigInteger? =
    CborBignum.decodeOrNull(this, ignoreOuterTags = ignoreOuterTags)
