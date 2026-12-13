package technology.westberg.kotlinx.cbor.model

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborEncoderConfig
import technology.westberg.kotlinx.cbor.CborException
import java.net.URI
import java.net.URISyntaxException

/**
 * Bidirectional codec for RFC 8949 Section 3.4.5.3 (`Tag 32` RFC 3986 URI references).
 *
 * All validation methods enforce strict printable US-ASCII (`0x21` through `0x7E`) RFC 3986
 * grammar rules, rejecting whitespace, control characters, and non-ASCII characters.
 *
 * The [decode] and [decodeOrNull] methods additionally parse the validated string through [URI],
 * which enforces RFC 2396 and rejects valid RFC 3986 constructs such as empty `hier-part` values,
 * empty authorities, `IPvFuture` literals, and large numeric ports. Use [decodeString],
 * [decodeStringOrNull], [toUriString], or [toUriStringOrNull] to decode any RFC 3986-compliant
 * `Tag 32` payload without `java.net.URI` restrictions.
 */
public object CborUri {
    /** CBOR Tag `32` for RFC 3986 URI text strings (RFC 8949 Section 3.4.5.3). */
    public const val TAG: Long = CborTag.URI
    private val TAG_ULONG: ULong = CborTag.URI.toULong()

    /**
     * Validates and encodes [uri] as a `Tag 32` [CborTextString].
     *
     * Validates `uri.toString()` against strict US-ASCII (`0x21` through `0x7E`) RFC 3986
     * `URI-reference` grammar, or the `URI` production (requiring a scheme) when [requireScheme] is `true`.
     *
     * @param uri URI instance to encode.
     * @param enclosingTag Optional outer tag enclosing `Tag 32`.
     * @param requireScheme Whether to require a URI scheme component.
     * @return A `Tag 32` [CborTextString].
     * @throws CborException If [uri] contains characters outside `0x21` through `0x7E`, fails RFC 3986
     * grammar validation, or lacks a scheme when [requireScheme] is `true`.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun encode(
        uri: URI,
        enclosingTag: CborTag? = null,
        requireScheme: Boolean = false,
    ): CborTextString {
        val raw = uri.toString()
        validateRfc3986Uri(raw, requireScheme)
        return CborTextString(raw, tag = CborTag(TAG_ULONG, enclosingTag))
    }

    /**
     * Validates [uri] against strict US-ASCII (`0x21` through `0x7E`) RFC 3986 grammar and encodes it as a `Tag 32` [CborTextString].
     *
     * Accepts the `URI-reference` production by default, or requires a scheme (`URI` production)
     * when [requireScheme] is `true`.
     *
     * @param uri Candidate URI or URI reference string.
     * @param enclosingTag Optional outer tag enclosing `Tag 32`.
     * @param requireScheme Whether to require a URI scheme component.
     * @return A `Tag 32` [CborTextString].
     * @throws CborException If [uri] contains non-ASCII/control/whitespace characters, fails RFC 3986
     * syntax checks, or lacks a scheme when [requireScheme] is `true`.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun encode(
        uri: String,
        enclosingTag: CborTag? = null,
        requireScheme: Boolean = false,
    ): CborTextString {
        validateRfc3986Uri(uri, requireScheme)
        return CborTextString(uri, tag = CborTag(TAG_ULONG, enclosingTag))
    }

    /**
     * Encodes [uri] as `Tag 32` CBOR wire bytes according to [config].
     *
     * @param uri URI instance to encode.
     * @param config Encoder configuration.
     * @param enclosingTag Optional outer tag enclosing `Tag 32`.
     * @param requireScheme Whether to require a URI scheme component.
     * @return Encoded CBOR wire bytes.
     * @throws CborException If [uri] fails RFC 3986 validation or encoding fails.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun encodeToByteArray(
        uri: URI,
        config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
        enclosingTag: CborTag? = null,
        requireScheme: Boolean = false,
    ): ByteArray = Cbor.encodeToByteArray(encode(uri, enclosingTag, requireScheme), config)

    /**
     * Returns `true` if [item] is an unenclosed `Tag 32` [CborTextString] matching strict US-ASCII RFC 3986 `URI-reference` syntax.
     *
     * Note that this predicate validates the RFC 3986 US-ASCII (`0x21` through `0x7E`) grammar without
     * constructing a [URI].
     *
     * @param item CBOR data item to test.
     * @return `true` if [item] is an unenclosed `Tag 32` text string with valid RFC 3986 syntax.
     */
    @JvmStatic
    public fun isUri(item: CborDataItem): Boolean {
        val innerTag = item.tag ?: return false
        if (innerTag.ulongValue != TAG_ULONG || innerTag.tag != null) return false
        val textItem = item as? CborTextString ?: return false
        val raw =
            try {
                textItem.value
            } catch (_: CborException) {
                return false
            }
        return isValidRfc3986Uri(raw, requireScheme = false)
    }

    /**
     * Decodes a `Tag 32` [CborTextString] into a validated RFC 3986 URI [String].
     *
     * Validates `Tag 32`, outer tags, text string major type, and strict US-ASCII (`0x21` through `0x7E`)
     * RFC 3986 syntax without constructing a [URI]. This preserves valid RFC 3986 constructs that
     * `java.net.URI` (RFC 2396) rejects, such as empty `hier-part` values, empty authorities,
     * `IPvFuture` literals, and large numeric ports.
     *
     * @param item CBOR data item to decode.
     * @param ignoreOuterTags Whether to ignore outer tags enclosing `Tag 32`.
     * @param requireScheme Whether to require a URI scheme component.
     * @return Validated RFC 3986 URI string.
     * @throws CborException On missing or wrong tags, unexpected outer tags (when [ignoreOuterTags] is `false`),
     * non-text payloads, invalid RFC 3986 syntax, or missing required scheme.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeString(
        item: CborDataItem,
        ignoreOuterTags: Boolean = false,
        requireScheme: Boolean = false,
    ): String {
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
        val raw = textItem.value
        validateRfc3986Uri(raw, requireScheme)
        return raw
    }

    /**
     * Decodes `Tag 32` CBOR wire [bytes] into a validated RFC 3986 URI [String].
     *
     * Unlike [decode], this method validates strict RFC 3986 syntax without constructing a [URI].
     *
     * @param bytes Complete CBOR wire bytes of a `Tag 32` URI item.
     * @param config Decoder configuration.
     * @param ignoreOuterTags Whether to ignore outer tags enclosing `Tag 32`.
     * @param requireScheme Whether to require a URI scheme component.
     * @return Validated RFC 3986 URI string.
     * @throws CborException If [bytes] are malformed CBOR or not a valid `Tag 32` RFC 3986 URI string.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeString(
        bytes: ByteArray,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        ignoreOuterTags: Boolean = false,
        requireScheme: Boolean = false,
    ): String = decodeString(Cbor.decodeFull(bytes, config), ignoreOuterTags, requireScheme)

    /**
     * Decodes [item] as a validated RFC 3986 URI [String] if it is a valid `Tag 32` URI item, or returns `null`.
     *
     * Unlike [decodeOrNull], this method validates strict RFC 3986 syntax without constructing a [URI].
     *
     * @param item CBOR data item to decode.
     * @param ignoreOuterTags Whether to ignore outer tags enclosing `Tag 32`.
     * @param requireScheme Whether to require a URI scheme component.
     * @return Validated RFC 3986 URI string, or `null` if [item] is invalid.
     */
    @JvmStatic
    @JvmOverloads
    public fun decodeStringOrNull(
        item: CborDataItem,
        ignoreOuterTags: Boolean = false,
        requireScheme: Boolean = false,
    ): String? =
        try {
            decodeString(item, ignoreOuterTags, requireScheme)
        } catch (_: CborException) {
            null
        }

    /**
     * Decodes a `Tag 32` [CborTextString] into a [URI].
     *
     * Validates strict US-ASCII (`0x21` through `0x7E`) RFC 3986 syntax and then parses the text
     * using [URI]. Because [URI] enforces RFC 2396, some valid RFC 3986 references (such as empty
     * `hier-part` values, empty authorities, `IPvFuture` literals, or large numeric ports) fail with
     * [CborException]; use [decodeString] to decode those payloads without `java.net.URI` restrictions.
     *
     * @param item CBOR data item to decode.
     * @param ignoreOuterTags Whether to ignore outer tags enclosing `Tag 32`.
     * @param requireScheme Whether to require a URI scheme component.
     * @return Parsed [URI] instance.
     * @throws CborException On missing or wrong tags, unexpected outer tags (when [ignoreOuterTags] is `false`),
     * non-text payloads, invalid RFC 3986 syntax, missing required scheme, or [URISyntaxException] from [URI].
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decode(
        item: CborDataItem,
        ignoreOuterTags: Boolean = false,
        requireScheme: Boolean = false,
    ): URI = parseUri(decodeString(item, ignoreOuterTags, requireScheme))

    /**
     * Decodes `Tag 32` CBOR wire [bytes] into a [URI].
     *
     * Because [URI] enforces RFC 2396, some valid RFC 3986 references fail with [CborException];
     * use [decodeString] to decode those payloads without `java.net.URI` restrictions.
     *
     * @param bytes Complete CBOR wire bytes of a `Tag 32` URI item.
     * @param config Decoder configuration.
     * @param ignoreOuterTags Whether to ignore outer tags enclosing `Tag 32`.
     * @param requireScheme Whether to require a URI scheme component.
     * @return Parsed [URI] instance.
     * @throws CborException If [bytes] are malformed CBOR or not a valid `Tag 32` [URI].
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decode(
        bytes: ByteArray,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        ignoreOuterTags: Boolean = false,
        requireScheme: Boolean = false,
    ): URI = decode(Cbor.decodeFull(bytes, config), ignoreOuterTags, requireScheme)

    /**
     * Decodes [item] as a [URI] if it is a valid `Tag 32` URI item, or returns `null`.
     *
     * Because [URI] enforces RFC 2396, some valid RFC 3986 references return `null`;
     * use [decodeStringOrNull] to decode those payloads without `java.net.URI` restrictions.
     *
     * @param item CBOR data item to decode.
     * @param ignoreOuterTags Whether to ignore outer tags enclosing `Tag 32`.
     * @param requireScheme Whether to require a URI scheme component.
     * @return Parsed [URI], or `null` if [item] is invalid.
     */
    @JvmStatic
    @JvmOverloads
    public fun decodeOrNull(
        item: CborDataItem,
        ignoreOuterTags: Boolean = false,
        requireScheme: Boolean = false,
    ): URI? =
        try {
            decode(item, ignoreOuterTags, requireScheme)
        } catch (_: CborException) {
            null
        }

    private fun parseUri(raw: String): URI =
        try {
            URI(raw)
        } catch (e: URISyntaxException) {
            throw CborException("Invalid Tag 32 URI '$raw': ${e.message}", e)
        }

    private fun validateRfc3986Uri(
        raw: String,
        requireScheme: Boolean,
    ) {
        if (!isValidRfc3986Uri(raw, requireScheme)) {
            val detail =
                if (requireScheme) {
                    "does not conform to US-ASCII RFC 3986 URI grammar (with scheme)"
                } else {
                    "does not conform to US-ASCII RFC 3986 URI-reference grammar"
                }
            throw CborException("Invalid Tag 32 URI '$raw': $detail")
        }
    }

    private fun isValidRfc3986Uri(
        s: String,
        requireScheme: Boolean,
    ): Boolean {
        for (i in s.indices) {
            val code = s[i].code
            if (code !in 0x21..0x7E) return false
        }

        var firstDelim = s.length
        for (i in s.indices) {
            val ch = s[i]
            if (ch == ':' || ch == '/' || ch == '?' || ch == '#') {
                firstDelim = i
                break
            }
        }

        val hierStart: Int
        val hasScheme: Boolean
        if (firstDelim < s.length && s[firstDelim] == ':') {
            if (!isValidScheme(s, 0, firstDelim)) return false
            hasScheme = true
            hierStart = firstDelim + 1
        } else {
            if (requireScheme) return false
            hasScheme = false
            hierStart = 0
        }

        var hierEnd = s.length
        for (i in hierStart until s.length) {
            val ch = s[i]
            if (ch == '?' || ch == '#') {
                hierEnd = i
                break
            }
        }

        if (!isValidHierOrRelativePart(s, hierStart, hierEnd, hasScheme)) return false

        var pos = hierEnd
        if (pos < s.length && s[pos] == '?') {
            val queryStart = pos + 1
            var queryEnd = s.length
            for (i in queryStart until s.length) {
                if (s[i] == '#') {
                    queryEnd = i
                    break
                }
            }
            if (!isValidQueryOrFragment(s, queryStart, queryEnd)) return false
            pos = queryEnd
        }

        if (pos < s.length) {
            if (s[pos] != '#') return false
            if (!isValidQueryOrFragment(s, pos + 1, s.length)) return false
        }

        return true
    }

    private fun isValidScheme(
        s: String,
        start: Int,
        end: Int,
    ): Boolean {
        if (end <= start || !isAsciiAlpha(s[start])) return false
        for (i in (start + 1) until end) {
            val ch = s[i]
            if (!isAsciiAlpha(ch) && !isAsciiDigit(ch) && ch != '+' && ch != '-' && ch != '.') {
                return false
            }
        }
        return true
    }

    private fun isValidHierOrRelativePart(
        s: String,
        start: Int,
        end: Int,
        hasScheme: Boolean,
    ): Boolean {
        if (start == end) return true
        if ((start + 1 < end) && (s[start] == '/') && (s[start + 1] == '/')) {
            val authStart = start + 2
            var authEnd = end
            for (i in authStart until end) {
                if (s[i] == '/') {
                    authEnd = i
                    break
                }
            }
            if (!isValidAuthority(s, authStart, authEnd)) return false
            return isValidPathChars(s, authEnd, end, allowColonInFirstSegment = true)
        }
        if (s[start] == '/') {
            return isValidPathChars(s, start + 1, end, allowColonInFirstSegment = true)
        }
        return isValidPathChars(s, start, end, allowColonInFirstSegment = hasScheme)
    }

    private fun isValidAuthority(
        s: String,
        start: Int,
        end: Int,
    ): Boolean {
        if (start == end) return true
        var atIdx = -1
        for (i in start until end) {
            if (s[i] == '@') {
                atIdx = i
                break
            }
        }
        val hostStart =
            if (atIdx >= 0) {
                if (!isValidUserInfo(s, start, atIdx)) return false
                atIdx + 1
            } else {
                start
            }
        if (hostStart == end) return true

        if (s[hostStart] == '[') {
            var closeBracket = -1
            for (i in (hostStart + 1) until end) {
                if (s[i] == ']') {
                    closeBracket = i
                    break
                }
            }
            if (closeBracket < 0) return false
            if (!isValidIpLiteralBody(s, hostStart + 1, closeBracket)) return false
            if (closeBracket + 1 == end) return true
            if (s[closeBracket + 1] != ':') return false
            return isValidPort(s, closeBracket + 2, end)
        }

        var colonIdx = -1
        for (i in hostStart until end) {
            if (s[i] == ':') {
                colonIdx = i
                break
            }
        }
        val hostEnd =
            if (colonIdx >= 0) {
                if (!isValidPort(s, colonIdx + 1, end)) return false
                colonIdx
            } else {
                end
            }
        return isValidRegName(s, hostStart, hostEnd)
    }

    private fun isValidUserInfo(
        s: String,
        start: Int,
        end: Int,
    ): Boolean {
        var i = start
        while (i < end) {
            val ch = s[i]
            if (ch == '%') {
                if ((i + 2 >= end) || !isAsciiHex(s[i + 1]) || !isAsciiHex(s[i + 2])) return false
                i += 3
            } else if (isUnreserved(ch) || isSubDelim(ch) || ch == ':') {
                i++
            } else {
                return false
            }
        }
        return true
    }

    private fun isValidRegName(
        s: String,
        start: Int,
        end: Int,
    ): Boolean {
        var i = start
        while (i < end) {
            val ch = s[i]
            if (ch == '%') {
                if ((i + 2 >= end) || !isAsciiHex(s[i + 1]) || !isAsciiHex(s[i + 2])) return false
                i += 3
            } else if (isUnreserved(ch) || isSubDelim(ch)) {
                i++
            } else {
                return false
            }
        }
        return true
    }

    private fun isValidPort(
        s: String,
        start: Int,
        end: Int,
    ): Boolean {
        for (i in start until end) {
            if (!isAsciiDigit(s[i])) return false
        }
        return true
    }

    private fun isValidIpLiteralBody(
        s: String,
        start: Int,
        end: Int,
    ): Boolean {
        if (end <= start) return false
        val first = s[start]
        if (first == 'v' || first == 'V') {
            return isValidIpvFuture(s, start, end)
        }
        return isValidIpv6Address(s, start, end)
    }

    private fun isValidIpvFuture(
        s: String,
        start: Int,
        end: Int,
    ): Boolean {
        if (end - start < 4) return false
        var dotIdx = -1
        for (i in (start + 1) until end) {
            if (s[i] == '.') {
                dotIdx = i
                break
            }
        }
        if (dotIdx <= start + 1 || dotIdx >= end - 1) return false
        for (i in (start + 1) until dotIdx) {
            if (!isAsciiHex(s[i])) return false
        }
        for (i in (dotIdx + 1) until end) {
            val ch = s[i]
            if (!isUnreserved(ch) && !isSubDelim(ch) && ch != ':') return false
        }
        return true
    }

    private fun isValidIpv6Address(
        s: String,
        start: Int,
        end: Int,
    ): Boolean {
        if (end - start < 2) return false
        var doubleColonIdx = -1
        var idx = start
        while (idx + 1 < end) {
            if (s[idx] == ':' && s[idx + 1] == ':') {
                doubleColonIdx = idx
                break
            }
            idx++
        }
        if (doubleColonIdx >= 0) {
            val leftGroups = countIpv6H16Groups(s, start, doubleColonIdx)
            if (leftGroups < 0) return false
            val rightGroups = countIpv6RightGroups(s, doubleColonIdx + 2, end)
            if (rightGroups < 0) return false
            return (leftGroups + rightGroups) <= 7
        }
        return countIpv6RightGroups(s, start, end) == 8
    }

    private fun countIpv6H16Groups(
        s: String,
        start: Int,
        end: Int,
    ): Int {
        if (start == end) return 0
        var count = 0
        var tokStart = start
        for (i in start..end) {
            if (i == end || s[i] == ':') {
                if (!isValidH16(s, tokStart, i)) return -1
                count++
                tokStart = i + 1
            }
        }
        return count
    }

    private fun countIpv6RightGroups(
        s: String,
        start: Int,
        end: Int,
    ): Int {
        if (start == end) return 0
        var count = 0
        var tokStart = start
        for (i in start..end) {
            if (i == end || s[i] == ':') {
                if (i == end && containsChar(s, tokStart, i, '.')) {
                    if (!isValidIpv4Address(s, tokStart, i)) return -1
                    count += 2
                } else {
                    if (!isValidH16(s, tokStart, i)) return -1
                    count++
                }
                tokStart = i + 1
            }
        }
        return count
    }

    private fun isValidH16(
        s: String,
        start: Int,
        end: Int,
    ): Boolean {
        val len = end - start
        if (len !in 1..4) return false
        for (i in start until end) {
            if (!isAsciiHex(s[i])) return false
        }
        return true
    }

    private fun isValidIpv4Address(
        s: String,
        start: Int,
        end: Int,
    ): Boolean {
        if (end <= start) return false
        var octets = 0
        var tokStart = start
        for (i in start..end) {
            if (i == end || s[i] == '.') {
                val len = i - tokStart
                if (len !in 1..3) return false
                if (len > 1 && s[tokStart] == '0') return false
                var value = 0
                for (j in tokStart until i) {
                    val ch = s[j]
                    if (!isAsciiDigit(ch)) return false
                    value = value * 10 + (ch - '0')
                }
                if (value > 255) return false
                octets++
                tokStart = i + 1
            }
        }
        return octets == 4
    }

    private fun isValidPathChars(
        s: String,
        start: Int,
        end: Int,
        allowColonInFirstSegment: Boolean,
    ): Boolean {
        var inFirstSegment = true
        var i = start
        while (i < end) {
            val ch = s[i]
            if (ch == '/') {
                inFirstSegment = false
                i++
            } else if (ch == '%') {
                if ((i + 2 >= end) || !isAsciiHex(s[i + 1]) || !isAsciiHex(s[i + 2])) return false
                i += 3
            } else if (ch == ':') {
                if (inFirstSegment && !allowColonInFirstSegment) return false
                i++
            } else if (isUnreserved(ch) || isSubDelim(ch) || ch == '@') {
                i++
            } else {
                return false
            }
        }
        return true
    }

    private fun isValidQueryOrFragment(
        s: String,
        start: Int,
        end: Int,
    ): Boolean {
        var i = start
        while (i < end) {
            val ch = s[i]
            if (ch == '%') {
                if ((i + 2 >= end) || !isAsciiHex(s[i + 1]) || !isAsciiHex(s[i + 2])) return false
                i += 3
            } else if (isUnreserved(ch) || isSubDelim(ch) || ch == ':' || ch == '@' || ch == '/' || ch == '?') {
                i++
            } else {
                return false
            }
        }
        return true
    }

    private fun containsChar(
        s: String,
        start: Int,
        end: Int,
        target: Char,
    ): Boolean {
        for (i in start until end) {
            if (s[i] == target) return true
        }
        return false
    }

    private fun isAsciiAlpha(ch: Char): Boolean = (ch in 'A'..'Z') || (ch in 'a'..'z')

    private fun isAsciiDigit(ch: Char): Boolean = ch in '0'..'9'

    private fun isAsciiHex(ch: Char): Boolean =
        (ch in '0'..'9') || (ch in 'A'..'F') || (ch in 'a'..'f')

    private fun isUnreserved(ch: Char): Boolean =
        isAsciiAlpha(ch) || isAsciiDigit(ch) || ch == '-' || ch == '.' || ch == '_' || ch == '~'

    private fun isSubDelim(ch: Char): Boolean =
        ch == '!' ||
            ch == '$' ||
            ch == '&' ||
            ch == '\'' ||
            ch == '(' ||
            ch == ')' ||
            ch == '*' ||
            ch == '+' ||
            ch == ',' ||
            ch == ';' ||
            ch == '='
}

/**
 * Encodes this [URI] as a `Tag 32` [CborTextString].
 *
 * @param enclosingTag Optional outer tag enclosing `Tag 32`.
 * @param requireScheme Whether to require a URI scheme component.
 * @return A `Tag 32` [CborTextString].
 * @throws CborException If this [URI] fails strict US-ASCII RFC 3986 validation or lacks a required scheme.
 */
@Throws(CborException::class)
public fun URI.toCborUri(
    enclosingTag: CborTag? = null,
    requireScheme: Boolean = false,
): CborTextString = CborUri.encode(this, enclosingTag, requireScheme)

/**
 * Decodes this `Tag 32` [CborDataItem] into a [URI].
 *
 * Because [URI] enforces RFC 2396, some valid RFC 3986 references (such as empty `hier-part` values,
 * empty authorities, `IPvFuture` literals, or large numeric ports) fail with [CborException];
 * use [toUriString] or [CborUri.decodeString] to decode those payloads without `java.net.URI` restrictions.
 *
 * @param ignoreOuterTags Whether to ignore outer tags enclosing `Tag 32`.
 * @param requireScheme Whether to require a URI scheme component.
 * @return Parsed [URI] instance.
 * @throws CborException If this item is not a valid `Tag 32` [URI].
 */
@Throws(CborException::class)
public fun CborDataItem.toUri(
    ignoreOuterTags: Boolean = false,
    requireScheme: Boolean = false,
): URI = CborUri.decode(this, ignoreOuterTags, requireScheme)

/**
 * Decodes this `Tag 32` [CborDataItem] into a [URI], or returns `null` if invalid.
 *
 * Because [URI] enforces RFC 2396, some valid RFC 3986 references return `null`;
 * use [toUriStringOrNull] or [CborUri.decodeStringOrNull] to decode those payloads without `java.net.URI` restrictions.
 *
 * @param ignoreOuterTags Whether to ignore outer tags enclosing `Tag 32`.
 * @param requireScheme Whether to require a URI scheme component.
 * @return Parsed [URI], or `null` if invalid.
 */
public fun CborDataItem.toUriOrNull(
    ignoreOuterTags: Boolean = false,
    requireScheme: Boolean = false,
): URI? = CborUri.decodeOrNull(this, ignoreOuterTags, requireScheme)

/**
 * Decodes this `Tag 32` [CborDataItem] into a validated RFC 3986 URI [String].
 *
 * Unlike [toUri], this method validates strict RFC 3986 syntax without constructing a [URI].
 *
 * @param ignoreOuterTags Whether to ignore outer tags enclosing `Tag 32`.
 * @param requireScheme Whether to require a URI scheme component.
 * @return Validated RFC 3986 URI string.
 * @throws CborException If this item is not a valid `Tag 32` RFC 3986 URI string.
 */
@Throws(CborException::class)
public fun CborDataItem.toUriString(
    ignoreOuterTags: Boolean = false,
    requireScheme: Boolean = false,
): String = CborUri.decodeString(this, ignoreOuterTags, requireScheme)

/**
 * Decodes this `Tag 32` [CborDataItem] into a validated RFC 3986 URI [String], or returns `null` if invalid.
 *
 * Unlike [toUriOrNull], this method validates strict RFC 3986 syntax without constructing a [URI].
 *
 * @param ignoreOuterTags Whether to ignore outer tags enclosing `Tag 32`.
 * @param requireScheme Whether to require a URI scheme component.
 * @return Validated RFC 3986 URI string, or `null` if invalid.
 */
public fun CborDataItem.toUriStringOrNull(
    ignoreOuterTags: Boolean = false,
    requireScheme: Boolean = false,
): String? = CborUri.decodeStringOrNull(this, ignoreOuterTags, requireScheme)
