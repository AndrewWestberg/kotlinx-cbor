package kotlinx.cbor.model

import kotlinx.cbor.Cbor
import kotlinx.cbor.CborDecoderConfig
import kotlinx.cbor.CborEncoderConfig
import kotlinx.cbor.CborException
import java.net.URI
import java.net.URISyntaxException

/**
 * RFC 8949 section 3.4.5.3 (`Tag 32` RFC 3986 URI) bidirectional codec.
 */
public object CborUri {
    public const val TAG: Long = CborTag.URI
    private val TAG_ULONG: ULong = CborTag.URI.toULong()

    /**
     * Encodes [uri] as a `Tag 32` [CborTextString], requiring a non-null scheme (`URI` production
     * in RFC 3986 section 3) when [requireScheme] is `true`.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun encode(
        uri: URI,
        enclosingTag: CborTag? = null,
        requireScheme: Boolean = true,
    ): CborTextString {
        validateUri(uri, requireScheme)
        return CborTextString(uri.toString(), tag = CborTag(TAG_ULONG, enclosingTag))
    }

    /**
     * Parses [uri] as an RFC 3986 [URI] and encodes it as a `Tag 32` [CborTextString],
     * throwing [CborException] if [uri] is syntactically invalid or lacks a scheme when [requireScheme] is `true`.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun encode(
        uri: String,
        enclosingTag: CborTag? = null,
        requireScheme: Boolean = true,
    ): CborTextString = encode(parseUri(uri, requireScheme), enclosingTag, requireScheme)

    /** Encodes [uri] as `Tag 32` CBOR wire bytes according to [config]. */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun encodeToByteArray(
        uri: URI,
        config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
        enclosingTag: CborTag? = null,
        requireScheme: Boolean = true,
    ): ByteArray = Cbor.encodeToByteArray(encode(uri, enclosingTag, requireScheme), config)

    /** Returns `true` if [item] is an unenclosed `Tag 32` [CborTextString] containing a valid RFC 3986 URI. */
    @JvmStatic
    public fun isUri(item: CborDataItem): Boolean = decodeOrNull(item) != null

    /**
     * Decodes a `Tag 32` [CborTextString] into a [URI], throwing [CborException] on missing/wrong tags,
     * unexpected outer tags (unless [ignoreOuterTags] is `true`), non-text payloads, or invalid URI syntax.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decode(
        item: CborDataItem,
        ignoreOuterTags: Boolean = false,
        requireScheme: Boolean = true,
    ): URI {
        val innerTag =
            item.tag ?: throw CborException("Expected Tag 32 URI item, got untagged ${item.majorType}")
        if (innerTag.ulongValue != TAG_ULONG) {
            throw CborException("Expected Tag 32 URI item, got tag ${innerTag.ulongValue} on ${item.majorType}")
        }
        if (!ignoreOuterTags && innerTag.tag != null) {
            throw CborException("Unexpected outer tag ${innerTag.tag.ulongValue} enclosing Tag 32 URI")
        }
        val textItem =
            item as? CborTextString
                ?: throw CborException("Tag 32 URI requires a text string payload, got ${item.majorType}")
        return parseUri(textItem.value, requireScheme)
    }

    /** Decodes `Tag 32` CBOR wire [bytes] into a [URI]. */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decode(
        bytes: ByteArray,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        ignoreOuterTags: Boolean = false,
        requireScheme: Boolean = true,
    ): URI = decode(Cbor.decodeFull(bytes, config), ignoreOuterTags, requireScheme)

    /** Decodes [item] as a [URI] if it is a valid `Tag 32` URI item, or returns `null`. */
    @JvmStatic
    @JvmOverloads
    public fun decodeOrNull(
        item: CborDataItem,
        ignoreOuterTags: Boolean = false,
        requireScheme: Boolean = true,
    ): URI? =
        try {
            decode(item, ignoreOuterTags, requireScheme)
        } catch (_: CborException) {
            null
        }

    private fun parseUri(
        raw: String,
        requireScheme: Boolean,
    ): URI {
        if (raw.isEmpty() && requireScheme) {
            throw CborException("Invalid Tag 32 URI: empty string has no URI scheme")
        }
        val parsed =
            try {
                URI(raw)
            } catch (e: URISyntaxException) {
                throw CborException("Invalid Tag 32 URI '$raw': ${e.message}", e)
            }
        validateUri(parsed, requireScheme)
        return parsed
    }

    private fun validateUri(
        uri: URI,
        requireScheme: Boolean,
    ) {
        if (requireScheme && !uri.isAbsolute) {
            throw CborException("Invalid Tag 32 URI '$uri': RFC 3986 URI requires a scheme")
        }
    }
}

/** Encodes this [URI] as a `Tag 32` [CborTextString]. */
@Throws(CborException::class)
public fun URI.toCborUri(
    enclosingTag: CborTag? = null,
    requireScheme: Boolean = true,
): CborTextString = CborUri.encode(this, enclosingTag, requireScheme)

/** Decodes this `Tag 32` [CborDataItem] into a [URI]. */
@Throws(CborException::class)
public fun CborDataItem.toUri(
    ignoreOuterTags: Boolean = false,
    requireScheme: Boolean = true,
): URI = CborUri.decode(this, ignoreOuterTags, requireScheme)

/** Decodes this `Tag 32` [CborDataItem] into a [URI], or returns `null` if invalid. */
public fun CborDataItem.toUriOrNull(
    ignoreOuterTags: Boolean = false,
    requireScheme: Boolean = true,
): URI? = CborUri.decodeOrNull(this, ignoreOuterTags, requireScheme)
