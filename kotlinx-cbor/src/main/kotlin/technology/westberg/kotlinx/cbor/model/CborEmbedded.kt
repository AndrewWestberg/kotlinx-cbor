package technology.westberg.kotlinx.cbor.model

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborDirectEncoder
import technology.westberg.kotlinx.cbor.CborEncoderConfig
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.CborSliceParsers
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer

/**
 * RFC 8949 section 3.4.5.1 (`Tag 24` encoded CBOR data item) bidirectional helpers supporting
 * both definite-length and chunked [CborByteString] payloads as well as embedded CBOR sequences.
 */
public object CborEmbedded {
    public const val TAG: Long = CborTag.ENCODED_CBOR
    private val TAG_ULONG: ULong = CborTag.ENCODED_CBOR.toULong()

    /**
     * Encodes [item] using [config] and wraps the encoded bytes in a `Tag 24` [CborByteString].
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
     * Wraps pre-encoded [rawCborBytes] in a `Tag 24` [CborByteString] (making a defensive copy of [rawCborBytes]).
     */
    @JvmStatic
    @JvmOverloads
    public fun encodeBytes(
        rawCborBytes: ByteArray,
        enclosingTag: CborTag? = null,
    ): CborByteString =
        CborByteString.fromOwnedBuffer(LongByteBuffer.wrap(rawCborBytes.copyOf()), tag = CborTag(TAG_ULONG, enclosingTag))

    /**
     * Encodes [items] as a concatenated CBOR sequence using [config] and wraps the resulting bytes
     * in a `Tag 24` [CborByteString].
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun encodeSequence(
        items: Iterable<CborDataItem>,
        config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
        enclosingTag: CborTag? = null,
    ): CborByteString = CborDirectEncoder.encodeSequenceToByteString(items, config, enclosingTag)

    /** Returns `true` if [item] is an unenclosed `Tag 24` [CborByteString]. */
    @JvmStatic
    public fun isEmbeddedCbor(item: CborDataItem): Boolean {
        val innerTag = item.tag ?: return false
        return item is CborByteString && innerTag.ulongValue == TAG_ULONG && innerTag.tag == null
    }

    /**
     * Unwraps a definite or chunked `Tag 24` [CborByteString] and decodes the single embedded CBOR item
     * according to [config], failing with [CborException] if trailing bytes remain inside the byte string.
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
     * Decodes outer CBOR wire [bytes] with [config] and then decodes the `Tag 24` embedded CBOR item.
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
     * Unwraps a definite or chunked `Tag 24` [CborByteString] and decodes zero or more concatenated
     * embedded CBOR items (an RFC 8742 CBOR Sequence) according to [config].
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
     * Decodes outer CBOR wire [bytes] with [config] and then decodes the `Tag 24` embedded CBOR sequence.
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

/** Encodes this [CborDataItem] as a `Tag 24` embedded CBOR [CborByteString] according to [config]. */
@Throws(CborException::class)
public fun CborDataItem.encodeEmbeddedCbor(
    config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
    enclosingTag: CborTag? = null,
): CborByteString = CborEmbedded.encode(this, config, enclosingTag)

/** Decodes a single embedded CBOR item from this definite or chunked `Tag 24` [CborDataItem]. */
@Throws(CborException::class)
public fun CborDataItem.decodeEmbeddedCbor(
    config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
    requireTag: Boolean = true,
    ignoreOuterTags: Boolean = false,
): CborDataItem = CborEmbedded.decode(this, config, requireTag, ignoreOuterTags)

/** Decodes an embedded CBOR sequence from this definite or chunked `Tag 24` [CborDataItem]. */
@Throws(CborException::class)
public fun CborDataItem.decodeEmbeddedCborSequence(
    config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
    requireTag: Boolean = true,
    ignoreOuterTags: Boolean = false,
): List<CborDataItem> = CborEmbedded.decodeSequence(this, config, requireTag, ignoreOuterTags)
