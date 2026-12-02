package kotlinx.cbor.model

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.doubleToHalfBits
import kotlinx.cbor.floatBitsPreservingNaN
import kotlinx.cbor.halfBitsToDouble
import kotlinx.cbor.shortestFloatByteWidth
import kotlinx.cbor.singleBitsToDoublePreservingNaN
import java.io.ByteArrayOutputStream
import java.lang.foreign.MemorySegment
import java.math.BigDecimal
import java.math.BigInteger
import java.time.DateTimeException
import java.time.LocalDate
import kotlin.math.abs

internal object CborDiagnosticLiterals {
    private const val HALF_OVERFLOW_MIDPOINT: Double = 65520.0
    private val HALF_MIN_SUBNORMAL_MIDPOINT: Double = Double.fromBits(0x3e60000000000000L) // 2^-25

    @JvmSynthetic
    internal fun parseQuotedUtf8Text(
        input: String,
        quoteChar: Char,
        cursor: IntArray,
        fail: (String, Int, Throwable?) -> Nothing,
    ): String {
        val len = input.length
        val startOffset = cursor[0]
        var pos = startOffset + 1 // opening quote
        val sb = StringBuilder()
        while (pos < len) {
            val ch = input[pos++]
            if (ch == quoteChar) {
                cursor[0] = pos
                return sb.toString()
            }
            if (ch == '\\') {
                if (pos >= len) {
                    fail("Unclosed string literal starting at offset $startOffset", startOffset, null)
                }
                when (val esc = input[pos++]) {
                    '"' -> sb.append('"')
                    '\'' ->
                        if (quoteChar == '\'') {
                            sb.append('\'')
                        } else {
                            fail("Invalid escape sequence \\' in double-quoted text string", pos - 2, null)
                        }
                    '\\' -> sb.append('\\')
                    '/' -> sb.append('/')
                    'b' -> sb.append('\b')
                    'f' -> sb.append('\u000c')
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    'u' -> {
                        val escOffset = pos - 2
                        val codeUnit = readFourHexDigits(input, pos, escOffset, fail)
                        pos += 4
                        if (codeUnit in 0xDC00..0xDFFF) {
                            fail(
                                "Lone UTF-16 low surrogate \\u${codeUnit.toString(16).padStart(4, '0')} in string",
                                escOffset,
                                null,
                            )
                        }
                        if (codeUnit in 0xD800..0xDBFF) {
                            if (pos + 2 > len || input[pos] != '\\' || input[pos + 1] != 'u') {
                                fail(
                                    "Unpaired UTF-16 high surrogate \\u${codeUnit.toString(16).padStart(4, '0')} in string",
                                    escOffset,
                                    null,
                                )
                            }
                            pos += 2 // "\u"
                            val lowUnit = readFourHexDigits(input, pos, pos - 2, fail)
                            pos += 4
                            if (lowUnit !in 0xDC00..0xDFFF) {
                                fail(
                                    "Expected UTF-16 low surrogate after \\u${codeUnit.toString(16).padStart(4, '0')}, " +
                                        "got \\u${lowUnit.toString(16).padStart(4, '0')}",
                                    pos - 6,
                                    null,
                                )
                            }
                            sb.append(codeUnit.toChar()).append(lowUnit.toChar())
                        } else {
                            sb.append(codeUnit.toChar())
                        }
                    }
                    else -> fail("Invalid string escape sequence '\\${previewChar(esc)}'", pos - 2, null)
                }
            } else if (ch.code < 0x20) {
                fail("Unescaped control character (0x${ch.code.toString(16).padStart(2, '0')}) in string literal", pos - 1, null)
            } else if (ch.isHighSurrogate()) {
                if (pos >= len || !input[pos].isLowSurrogate()) {
                    fail("Unpaired UTF-16 high surrogate in string literal", pos - 1, null)
                }
                sb.append(ch).append(input[pos++])
            } else if (ch.isLowSurrogate()) {
                fail("Unpaired UTF-16 low surrogate in string literal", pos - 1, null)
            } else {
                sb.append(ch)
            }
        }
        fail("Unclosed string literal starting at offset $startOffset", startOffset, null)
    }

    @JvmSynthetic
    internal fun decodeHexByteString(
        input: String,
        cursor: IntArray,
        maxStringBytes: Long,
        fail: (String, Int, Throwable?) -> Nothing,
    ): ByteArray {
        val len = input.length
        val startOffset = cursor[0]
        var pos = startOffset + 2 // h'
        val out = ByteArrayOutputStream()
        var highNibble = -1
        var closed = false

        while (pos < len) {
            val ch = input[pos]
            if (ch == '\'') {
                pos++
                closed = true
                break
            }
            if (isWhitespaceChar(ch) || ch == '/' || ch == '#') {
                pos = skipWhitespaceAndAllComments(input, pos, fail)
                continue
            }
            val nibble = hexDigitValue(ch)
            if (nibble < 0) {
                fail("Invalid hexadecimal character '${previewChar(ch)}' in h'...' byte string", pos, null)
            }
            pos++
            if (highNibble < 0) {
                highNibble = nibble
            } else {
                writeCheckedByte(out, (highNibble shl 4) or nibble, maxStringBytes, "Hex byte string", startOffset, fail)
                highNibble = -1
            }
        }

        if (!closed) {
            fail("Unclosed h'...' byte string literal starting at offset $startOffset", startOffset, null)
        }
        if (highNibble >= 0) {
            fail("Odd number of hexadecimal digits in h'...' byte string", startOffset, null)
        }
        cursor[0] = pos
        return out.toByteArray()
    }

    @JvmSynthetic
    internal fun decodeBase64ByteString(
        input: String,
        cursor: IntArray,
        maxStringBytes: Long,
        fail: (String, Int, Throwable?) -> Nothing,
    ): ByteArray {
        val len = input.length
        val startOffset = cursor[0]
        var pos = startOffset + 4 // b64'
        val out = ByteArrayOutputStream()
        var sawStandard = false
        var sawUrlSafe = false
        var quantumLen = 0
        var quantumBits = 0
        var padCount = 0
        var closed = false

        while (pos < len) {
            val ch = input[pos]
            if (ch == '\'') {
                pos++
                closed = true
                break
            }
            if (isWhitespaceChar(ch)) {
                pos++
                continue
            }
            if (ch == '#') {
                pos = skipHashComment(input, pos)
                continue
            }
            if (ch == '=') {
                padCount++
                if (quantumLen < 2 || quantumLen + padCount > 4) {
                    fail("Invalid '=' padding in b64'...' byte string", startOffset, null)
                }
                pos++
                continue
            }
            if (padCount > 0) {
                fail("Invalid character after '=' padding in b64'...' byte string", startOffset, null)
            }
            val sextet =
                when (ch) {
                    in 'A'..'Z' -> ch - 'A'
                    in 'a'..'z' -> ch - 'a' + 26
                    in '0'..'9' -> ch - '0' + 52
                    '+' -> {
                        if (sawUrlSafe) {
                            fail("Mixed standard and URL-safe Base64 alphabets in b64'...' byte string", pos, null)
                        }
                        sawStandard = true
                        62
                    }
                    '/' -> {
                        if (sawUrlSafe) {
                            fail("Mixed standard and URL-safe Base64 alphabets in b64'...' byte string", pos, null)
                        }
                        sawStandard = true
                        63
                    }
                    '-' -> {
                        if (sawStandard) {
                            fail("Mixed standard and URL-safe Base64 alphabets in b64'...' byte string", pos, null)
                        }
                        sawUrlSafe = true
                        62
                    }
                    '_' -> {
                        if (sawStandard) {
                            fail("Mixed standard and URL-safe Base64 alphabets in b64'...' byte string", pos, null)
                        }
                        sawUrlSafe = true
                        63
                    }
                    else -> fail("Invalid Base64 character '${previewChar(ch)}' in b64'...' byte string", pos, null)
                }
            pos++
            quantumBits = (quantumBits shl 6) or sextet
            quantumLen++
            if (quantumLen == 4) {
                writeCheckedByte(out, (quantumBits ushr 16) and 0xff, maxStringBytes, "Base64 byte string", startOffset, fail)
                writeCheckedByte(out, (quantumBits ushr 8) and 0xff, maxStringBytes, "Base64 byte string", startOffset, fail)
                writeCheckedByte(out, quantumBits and 0xff, maxStringBytes, "Base64 byte string", startOffset, fail)
                quantumLen = 0
                quantumBits = 0
            }
        }

        if (!closed) {
            fail("Unclosed b64'...' byte string literal starting at offset $startOffset", startOffset, null)
        }

        if (padCount > 0) {
            if (quantumLen + padCount != 4) {
                fail("Invalid '=' padding in b64'...' byte string", startOffset, null)
            }
        } else if (quantumLen == 1) {
            fail("Invalid Base64 length in b64'...' byte string", startOffset, null)
        }

        when (quantumLen) {
            2 -> {
                writeCheckedByte(out, (quantumBits ushr 4) and 0xff, maxStringBytes, "Base64 byte string", startOffset, fail)
            }
            3 -> {
                writeCheckedByte(out, (quantumBits ushr 10) and 0xff, maxStringBytes, "Base64 byte string", startOffset, fail)
                writeCheckedByte(out, (quantumBits ushr 2) and 0xff, maxStringBytes, "Base64 byte string", startOffset, fail)
            }
        }

        cursor[0] = pos
        return out.toByteArray()
    }

    @JvmSynthetic
    internal fun decodeBase32ByteString(
        input: String,
        cursor: IntArray,
        extendedHex: Boolean,
        maxStringBytes: Long,
        fail: (String, Int, Throwable?) -> Nothing,
    ): ByteArray {
        val len = input.length
        val startOffset = cursor[0]
        var pos = startOffset + 4 // b32' or h32'
        val label = if (extendedHex) "h32" else "b32"
        val desc = if (extendedHex) "Base32hex byte string" else "Base32 byte string"
        val out = ByteArrayOutputStream()
        var quantumLen = 0
        var quantumBits = 0L
        var padCount = 0
        var closed = false

        while (pos < len) {
            val ch = input[pos]
            if (ch == '\'') {
                pos++
                closed = true
                break
            }
            if (isWhitespaceChar(ch) || ch == '/' || ch == '#') {
                pos = skipWhitespaceAndAllComments(input, pos, fail)
                continue
            }
            if (ch == '=') {
                padCount++
                if ((quantumLen != 2 && quantumLen != 4 && quantumLen != 5 && quantumLen != 7) || quantumLen + padCount > 8) {
                    fail("Invalid '=' padding in $label'...' byte string", startOffset, null)
                }
                pos++
                continue
            }
            if (padCount > 0) {
                fail("Invalid character after '=' padding in $label'...' byte string", startOffset, null)
            }
            val quintet =
                if (extendedHex) {
                    when (ch) {
                        in '0'..'9' -> ch - '0'
                        in 'A'..'V' -> ch - 'A' + 10
                        in 'a'..'v' -> ch - 'a' + 10
                        else -> fail("Invalid Base32hex character '${previewChar(ch)}' in h32'...' byte string", pos, null)
                    }
                } else {
                    when (ch) {
                        in 'A'..'Z' -> ch - 'A'
                        in 'a'..'z' -> ch - 'a'
                        in '2'..'7' -> ch - '2' + 26
                        else -> fail("Invalid Base32 character '${previewChar(ch)}' in b32'...' byte string", pos, null)
                    }
                }
            pos++
            quantumBits = (quantumBits shl 5) or quintet.toLong()
            quantumLen++
            if (quantumLen == 8) {
                writeCheckedByte(out, ((quantumBits ushr 32) and 0xffL).toInt(), maxStringBytes, desc, startOffset, fail)
                writeCheckedByte(out, ((quantumBits ushr 24) and 0xffL).toInt(), maxStringBytes, desc, startOffset, fail)
                writeCheckedByte(out, ((quantumBits ushr 16) and 0xffL).toInt(), maxStringBytes, desc, startOffset, fail)
                writeCheckedByte(out, ((quantumBits ushr 8) and 0xffL).toInt(), maxStringBytes, desc, startOffset, fail)
                writeCheckedByte(out, (quantumBits and 0xffL).toInt(), maxStringBytes, desc, startOffset, fail)
                quantumLen = 0
                quantumBits = 0L
            }
        }

        if (!closed) {
            fail("Unclosed $label'...' byte string literal starting at offset $startOffset", startOffset, null)
        }

        if (padCount > 0) {
            if (quantumLen + padCount != 8) {
                fail("Incomplete '=' padding in $label'...' byte string", startOffset, null)
            }
        } else if (quantumLen == 1 || quantumLen == 3 || quantumLen == 6) {
            fail("Invalid Base32 quantum length ($quantumLen) in $label'...' byte string", startOffset, null)
        }

        when (quantumLen) {
            2 -> {
                writeCheckedByte(out, ((quantumBits ushr 2) and 0xffL).toInt(), maxStringBytes, desc, startOffset, fail)
            }
            4 -> {
                writeCheckedByte(out, ((quantumBits ushr 12) and 0xffL).toInt(), maxStringBytes, desc, startOffset, fail)
                writeCheckedByte(out, ((quantumBits ushr 4) and 0xffL).toInt(), maxStringBytes, desc, startOffset, fail)
            }
            5 -> {
                writeCheckedByte(out, ((quantumBits ushr 17) and 0xffL).toInt(), maxStringBytes, desc, startOffset, fail)
                writeCheckedByte(out, ((quantumBits ushr 9) and 0xffL).toInt(), maxStringBytes, desc, startOffset, fail)
                writeCheckedByte(out, ((quantumBits ushr 1) and 0xffL).toInt(), maxStringBytes, desc, startOffset, fail)
            }
            7 -> {
                writeCheckedByte(out, ((quantumBits ushr 27) and 0xffL).toInt(), maxStringBytes, desc, startOffset, fail)
                writeCheckedByte(out, ((quantumBits ushr 19) and 0xffL).toInt(), maxStringBytes, desc, startOffset, fail)
                writeCheckedByte(out, ((quantumBits ushr 11) and 0xffL).toInt(), maxStringBytes, desc, startOffset, fail)
                writeCheckedByte(out, ((quantumBits ushr 3) and 0xffL).toInt(), maxStringBytes, desc, startOffset, fail)
            }
        }

        cursor[0] = pos
        return out.toByteArray()
    }

    @JvmSynthetic
    internal fun decodeFloatHexLiteral(
        input: String,
        cursor: IntArray,
        tag: CborTag?,
        fail: (String, Int, Throwable?) -> Nothing,
    ): CborFloat {
        val len = input.length
        val startOffset = cursor[0]
        var pos = startOffset + 6 // float'
        val out = ByteArrayOutputStream(8)
        var highNibble = -1
        var closed = false

        while (pos < len) {
            val ch = input[pos]
            if (ch == '\'') {
                pos++
                closed = true
                break
            }
            if (isWhitespaceChar(ch) || ch == '/' || ch == '#') {
                pos = skipWhitespaceAndAllComments(input, pos, fail)
                continue
            }
            val nibble = hexDigitValue(ch)
            if (nibble < 0) {
                fail("Invalid hexadecimal character '${previewChar(ch)}' in float'...' literal", pos, null)
            }
            pos++
            if (highNibble < 0) {
                highNibble = nibble
            } else {
                if (out.size() >= 8) {
                    fail(
                        "Expected 4, 8, or 16 hexadecimal digits (2, 4, or 8 bytes) in float'...' literal",
                        startOffset,
                        null,
                    )
                }
                out.write((highNibble shl 4) or nibble)
                highNibble = -1
            }
        }

        if (!closed) {
            fail("Unclosed float'...' literal starting at offset $startOffset", startOffset, null)
        }
        if (highNibble >= 0) {
            fail("Odd number of hexadecimal digits in float'...' literal", startOffset, null)
        }
        cursor[0] = pos

        val bytes = out.toByteArray()
        return when (bytes.size) {
            2 -> {
                val halfBits = ((bytes[0].toInt() and 0xff) shl 8) or (bytes[1].toInt() and 0xff)
                val wire = byteArrayOf(0xf9.toByte(), bytes[0], bytes[1])
                CborFloat.trusted(
                    halfBitsToDouble(halfBits),
                    CborOtherType.IEEE_754_HALF_PRECISION_FLOAT,
                    tag,
                    MemorySegment.ofArray(wire),
                )
            }
            4 -> {
                val singleBits =
                    ((bytes[0].toInt() and 0xff) shl 24) or
                        ((bytes[1].toInt() and 0xff) shl 16) or
                        ((bytes[2].toInt() and 0xff) shl 8) or
                        (bytes[3].toInt() and 0xff)
                val wire = byteArrayOf(0xfa.toByte(), bytes[0], bytes[1], bytes[2], bytes[3])
                CborFloat.trusted(
                    singleBitsToDoublePreservingNaN(singleBits),
                    CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT,
                    tag,
                    MemorySegment.ofArray(wire),
                )
            }
            8 -> {
                var doubleBits = 0L
                for (b in bytes) {
                    doubleBits = (doubleBits shl 8) or (b.toLong() and 0xffL)
                }
                val wire = ByteArray(9)
                wire[0] = 0xfb.toByte()
                bytes.copyInto(wire, destinationOffset = 1)
                CborFloat.trusted(
                    Double.fromBits(doubleBits),
                    CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT,
                    tag,
                    MemorySegment.ofArray(wire),
                )
            }
            else ->
                fail(
                    "Expected 4, 8, or 16 hexadecimal digits (2, 4, or 8 bytes) in float'...' literal, got ${bytes.size} bytes",
                    startOffset,
                    null,
                )
        }
    }

    @JvmSynthetic
    internal fun parseDateTimeLiteral(
        input: String,
        cursor: IntArray,
        tagged: Boolean,
        tag: CborTag?,
        fail: (String, Int, Throwable?) -> Nothing,
    ): CborDataItem {
        val len = input.length
        val startOffset = cursor[0]
        val label = if (tagged) "DT" else "dt"
        var pos = startOffset + 3 // dt' or DT'

        pos = skipWhitespaceAndAllComments(input, pos, fail)
        val tokenStart = pos
        while (pos < len && input[pos] != '\'' && !isWhitespaceChar(input[pos]) && input[pos] != '/' && input[pos] != '#') {
            pos++
        }
        val token = input.substring(tokenStart, pos)
        pos = skipWhitespaceAndAllComments(input, pos, fail)
        if (pos >= len) {
            fail("Unclosed $label'...' date-time literal starting at offset $startOffset", startOffset, null)
        }
        if (input[pos] != '\'') {
            fail("Unexpected character '${previewChar(input[pos])}' in $label'...' date-time literal", pos, null)
        }
        pos++
        cursor[0] = pos

        if (token.length < 20) {
            fail("Invalid RFC 3339 date-time '$token' in $label'...' literal", tokenStart, null)
        }
        val year = parseFixedDigits(token, 0, 4, label, tokenStart, fail)
        if (token[4] != '-') {
            fail("Expected '-' at date-time index 4 in $label'...' literal", tokenStart + 4, null)
        }
        val month = parseFixedDigits(token, 5, 2, label, tokenStart, fail)
        if (token[7] != '-') {
            fail("Expected '-' at date-time index 7 in $label'...' literal", tokenStart + 7, null)
        }
        val day = parseFixedDigits(token, 8, 2, label, tokenStart, fail)
        if (token[10] != 'T' && token[10] != 't') {
            fail("Expected 'T' or 't' date-time separator in $label'...' literal", tokenStart + 10, null)
        }
        val hour = parseFixedDigits(token, 11, 2, label, tokenStart, fail)
        if (token[13] != ':') {
            fail("Expected ':' time separator at index 13 in $label'...' literal", tokenStart + 13, null)
        }
        val minute = parseFixedDigits(token, 14, 2, label, tokenStart, fail)
        if (token[16] != ':') {
            fail("Expected ':' time separator at index 16 in $label'...' literal", tokenStart + 16, null)
        }
        val second = parseFixedDigits(token, 17, 2, label, tokenStart, fail)
        if (hour !in 0..23 || minute !in 0..59 || second !in 0..60) {
            fail("Time field out of range in $label'...' date-time literal '$token'", tokenStart, null)
        }

        var idx = 19
        var fracStart = -1
        var fracEnd = -1
        if (idx < token.length && token[idx] == '.') {
            idx++
            fracStart = idx
            while (idx < token.length && token[idx] in '0'..'9') {
                idx++
            }
            fracEnd = idx
            if (fracEnd == fracStart) {
                fail("Fractional seconds require at least one digit in $label'...' literal", tokenStart + idx - 1, null)
            }
        }

        if (idx >= token.length) {
            fail("Missing UTC offset in $label'...' date-time literal '$token'", tokenStart + idx, null)
        }
        val offsetSeconds =
            when (val tzChar = token[idx]) {
                'Z', 'z' -> {
                    if (idx + 1 != token.length) {
                        fail("Trailing characters after '$tzChar' in $label'...' literal", tokenStart + idx + 1, null)
                    }
                    0
                }
                '+', '-' -> {
                    if (token.length - idx != 6 || token[idx + 3] != ':') {
                        fail("Invalid numeric UTC offset in $label'...' literal '$token'", tokenStart + idx, null)
                    }
                    val offHour = parseFixedDigits(token, idx + 1, 2, label, tokenStart, fail)
                    val offMin = parseFixedDigits(token, idx + 4, 2, label, tokenStart, fail)
                    if (offHour !in 0..23 || offMin !in 0..59) {
                        fail("Numeric UTC offset out of range in $label'...' literal '$token'", tokenStart + idx, null)
                    }
                    val sign = if (tzChar == '-') -1 else 1
                    sign * (offHour * 3_600 + offMin * 60)
                }
                else -> fail("Invalid UTC offset in $label'...' literal '$token'", tokenStart + idx, null)
            }

        val localDate =
            try {
                LocalDate.of(year, month, day)
            } catch (e: DateTimeException) {
                fail("Invalid calendar date in $label'...' literal '$token'", tokenStart, e)
            }

        val clampedSecond = if (second == 60) 59 else second
        if (second == 60) {
            val preLeapUtc =
                localDate.toEpochDay() * 86_400L +
                    hour * 3_600L +
                    minute * 60L +
                    59L -
                    offsetSeconds
            if (Math.floorMod(preLeapUtc, 86_400L) != 86_399L) {
                fail("Invalid leap second outside 23:59 UTC in $label'...' literal '$token'", tokenStart, null)
            }
        }

        val utcEpochSecond =
            localDate.toEpochDay() * 86_400L +
                hour * 3_600L +
                minute * 60L +
                clampedSecond -
                offsetSeconds
        val effectiveTag = if (tagged) CborTag(CborTag.EPOCH_DATE_TIME.toULong(), tag) else tag

        if (fracStart < 0) {
            return CborInteger(utcEpochSecond, tag = effectiveTag)
        }
        val fracDigits = token.substring(fracStart, fracEnd)
        if (fracDigits.all { it == '0' }) {
            return CborInteger(utcEpochSecond, tag = effectiveTag)
        }
        val parsedDouble =
            BigDecimal
                .valueOf(utcEpochSecond)
                .add(BigDecimal("0.$fracDigits"))
                .toDouble()
        if (!parsedDouble.isFinite()) {
            fail("Epoch timestamp overflows IEEE 754 binary64 in $label'...' literal", startOffset, null)
        }
        return when (shortestFloatByteWidth(parsedDouble, canonicalizeNaN = true)) {
            2 -> {
                val halfBits = doubleToHalfBits(parsedDouble)
                CborFloat(halfBitsToDouble(halfBits), CborOtherType.IEEE_754_HALF_PRECISION_FLOAT, effectiveTag)
            }
            4 -> {
                val singleBits = floatBitsPreservingNaN(parsedDouble)
                CborFloat(
                    singleBitsToDoublePreservingNaN(singleBits),
                    CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT,
                    effectiveTag,
                )
            }
            else -> CborFloat(parsedDouble, CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT, effectiveTag)
        }
    }

    @JvmSynthetic
    internal fun parseIpLiteral(
        input: String,
        cursor: IntArray,
        tagged: Boolean,
        tag: CborTag?,
        fail: (String, Int, Throwable?) -> Nothing,
    ): CborDataItem {
        val len = input.length
        val startOffset = cursor[0]
        val label = if (tagged) "IP" else "ip"
        var pos = startOffset + 3 // ip' or IP'

        pos = skipWhitespaceAndHashComments(input, pos)
        val tokenStart = pos
        while (pos < len && input[pos] != '\'' && !isWhitespaceChar(input[pos]) && input[pos] != '#') {
            pos++
        }
        val token = input.substring(tokenStart, pos)
        pos = skipWhitespaceAndHashComments(input, pos)
        if (pos >= len) {
            fail("Unclosed $label'...' IP literal starting at offset $startOffset", startOffset, null)
        }
        if (input[pos] != '\'') {
            fail("Unexpected character '${previewChar(input[pos])}' in $label'...' IP literal", pos, null)
        }
        pos++
        cursor[0] = pos

        if (token.isEmpty()) {
            fail("Empty $label'...' IP literal", startOffset, null)
        }
        val slashIdx = token.indexOf('/')
        if (slashIdx >= 0 && token.indexOf('/', slashIdx + 1) >= 0) {
            fail("Multiple '/' separators in $label'...' IP literal '$token'", tokenStart + slashIdx, null)
        }
        val addrStr = if (slashIdx < 0) token else token.substring(0, slashIdx)
        val prefixStr = if (slashIdx < 0) null else token.substring(slashIdx + 1)

        val isIpv6 = ':' in addrStr
        val addrBytes =
            if (isIpv6) {
                parseIpv6Bytes(addrStr, label, tokenStart, fail)
            } else {
                parseIpv4Bytes(addrStr, label, tokenStart, fail)
            }
        val ipTagNumber = if (isIpv6) IPV6_TAG_ULONG else IPV4_TAG_ULONG
        val effectiveTag = if (tagged) CborTag(ipTagNumber, tag) else tag

        if (prefixStr == null) {
            return CborByteString(LongByteBuffer.wrap(addrBytes), tag = effectiveTag)
        }

        val maxPrefix = if (isIpv6) 128 else 32
        val prefixOffset = tokenStart + slashIdx + 1
        val prefixLen = parseDecimalBound(prefixStr, maxPrefix, "CIDR prefix length in $label'...' literal", prefixOffset, fail)
        val fullBytes = prefixLen / 8
        val remBits = prefixLen % 8
        if (remBits != 0) {
            val hostMask = (1 shl (8 - remBits)) - 1
            if ((addrBytes[fullBytes].toInt() and hostMask) != 0) {
                fail("Non-zero host bits after /$prefixLen in $label'...' IP prefix '$token'", tokenStart, null)
            }
        }
        val zeroCheckStart = fullBytes + if (remBits != 0) 1 else 0
        for (i in zeroCheckStart until addrBytes.size) {
            if (addrBytes[i] != 0.toByte()) {
                fail("Non-zero host bits after /$prefixLen in $label'...' IP prefix '$token'", tokenStart, null)
            }
        }
        var trimLen = (prefixLen + 7) / 8
        while (trimLen > 0 && addrBytes[trimLen - 1] == 0.toByte()) {
            trimLen--
        }
        val trimmed = addrBytes.copyOf(trimLen)
        return CborArray(
            items = mutableListOf(CborInteger(prefixLen), CborByteString(LongByteBuffer.wrap(trimmed))),
            tag = effectiveTag,
        )
    }

    @JvmSynthetic
    internal fun parseFiniteFloat(
        token: String,
        radix: Int,
        widthIndicator: Int,
        tag: CborTag?,
        offset: Int,
        fail: (String, Int, Throwable?) -> Nothing,
    ): CborFloat {
        when (widthIndicator) {
            1 -> {
                val parsed =
                    try {
                        java.lang.Double.parseDouble(token)
                    } catch (e: NumberFormatException) {
                        fail("Invalid floating-point literal '$token'", offset, e)
                    }
                if (parsed.isInfinite() || parsed.isNaN()) {
                    fail("Floating-point literal '$token' overflows IEEE 754 binary16 range", offset, null)
                }
                val absParsed = abs(parsed)
                if (absParsed > HALF_OVERFLOW_MIDPOINT) {
                    fail("Floating-point literal '$token' overflows IEEE 754 binary16 range", offset, null)
                }
                val halfBits =
                    if (absParsed < HALF_MIN_SUBNORMAL_MIDPOINT) {
                        doubleToHalfBits(parsed)
                    } else {
                        val raw = parsed.toRawBits()
                        val sign = ((raw ushr 48) and 0x8000).toInt()
                        val exponent = ((raw ushr 52) and 0x7ff).toInt() - 1023
                        val significand = (raw and 0x000fffffffffffffL) or (1L shl 52)
                        val shift = if (exponent >= -14) 42 else 28 - exponent
                        val remainder = significand and ((1L shl shift) - 1L)
                        val halfway = 1L shl (shift - 1)
                        if (remainder != halfway) {
                            doubleToHalfBits(parsed)
                        } else {
                            var rounded = significand ushr shift
                            val cmp = compareExactMagnitudeToMidpoint(token, radix, absParsed, significand, exponent - 52)
                            if (cmp > 0 || (cmp == 0 && (rounded and 1L) != 0L)) {
                                rounded++
                            }
                            val halfMag =
                                if (exponent >= -14) {
                                    ((exponent + 15) shl 10) + rounded.toInt() - 1024
                                } else {
                                    rounded.toInt()
                                }
                            if (halfMag >= 0x7c00) {
                                fail("Floating-point literal '$token' overflows IEEE 754 binary16 range", offset, null)
                            }
                            sign or halfMag
                        }
                    }
                if ((halfBits and 0x7fff) >= 0x7c00) {
                    fail("Floating-point literal '$token' overflows IEEE 754 binary16 range", offset, null)
                }
                val narrowed = halfBitsToDouble(halfBits)
                val bytes =
                    byteArrayOf(
                        0xf9.toByte(),
                        ((halfBits ushr 8) and 0xff).toByte(),
                        (halfBits and 0xff).toByte(),
                    )
                return CborFloat.trusted(
                    narrowed,
                    CborOtherType.IEEE_754_HALF_PRECISION_FLOAT,
                    tag,
                    MemorySegment.ofArray(bytes),
                )
            }

            2 -> {
                val parsed =
                    try {
                        java.lang.Float.parseFloat(token)
                    } catch (e: NumberFormatException) {
                        fail("Invalid floating-point literal '$token'", offset, e)
                    }
                if (parsed.isInfinite() || parsed.isNaN()) {
                    fail("Floating-point literal '$token' overflows IEEE 754 binary32 range", offset, null)
                }
                val singleBits = parsed.toRawBits()
                val narrowed = singleBitsToDoublePreservingNaN(singleBits)
                val bytes = ByteArray(5)
                bytes[0] = 0xfa.toByte()
                writeBigEndianToArray(bytes, 1, singleBits.toUInt().toULong(), 4)
                return CborFloat.trusted(
                    narrowed,
                    CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT,
                    tag,
                    MemorySegment.ofArray(bytes),
                )
            }

            3 -> {
                val parsed = parseCheckedDouble(token, offset, fail)
                val rawBits = parsed.toRawBits()
                val bytes = ByteArray(9)
                bytes[0] = 0xfb.toByte()
                writeBigEndianToArray(bytes, 1, rawBits.toULong(), 8)
                return CborFloat.trusted(
                    parsed,
                    CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT,
                    tag,
                    MemorySegment.ofArray(bytes),
                )
            }

            else -> {
                val parsed = parseCheckedDouble(token, offset, fail)
                return when (shortestFloatByteWidth(parsed, canonicalizeNaN = true)) {
                    2 -> {
                        val halfBits = doubleToHalfBits(parsed)
                        CborFloat(halfBitsToDouble(halfBits), CborOtherType.IEEE_754_HALF_PRECISION_FLOAT, tag)
                    }
                    4 -> {
                        val singleBits = floatBitsPreservingNaN(parsed)
                        CborFloat(
                            singleBitsToDoublePreservingNaN(singleBits),
                            CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT,
                            tag,
                        )
                    }
                    else -> CborFloat(parsed, CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT, tag)
                }
            }
        }
    }

    private fun parseCheckedDouble(
        token: String,
        offset: Int,
        fail: (String, Int, Throwable?) -> Nothing,
    ): Double {
        val parsed =
            try {
                java.lang.Double.parseDouble(token)
            } catch (e: NumberFormatException) {
                fail("Invalid floating-point literal '$token'", offset, e)
            }
        if (parsed.isInfinite() || parsed.isNaN()) {
            fail("Floating-point literal '$token' overflows IEEE 754 binary64 range", offset, null)
        }
        return parsed
    }

    private fun compareExactMagnitudeToMidpoint(
        token: String,
        radix: Int,
        absMidpoint: Double,
        midpointSignificand: Long,
        midpointBinExp: Int,
    ): Int {
        if (radix == 10) {
            val absToken = if (token.startsWith('-')) token.substring(1) else token
            return BigDecimal(absToken).compareTo(BigDecimal(absMidpoint))
        }
        val start = if (token.startsWith('-')) 3 else 2
        val pIdx = token.indexOfFirst { it == 'p' || it == 'P' }
        val mantissaPart = token.substring(start, pIdx)
        val expPart = token.substring(pIdx + 1)
        val dotIdx = mantissaPart.indexOf('.')
        val hexDigits: String
        val fracNibbles: Int
        if (dotIdx < 0) {
            hexDigits = mantissaPart
            fracNibbles = 0
        } else {
            hexDigits = mantissaPart.substring(0, dotIdx) + mantissaPart.substring(dotIdx + 1)
            fracNibbles = mantissaPart.length - dotIdx - 1
        }
        val mag = BigInteger(hexDigits, 16)
        val binExp = expPart.toLong() - fracNibbles.toLong() * 4L
        val delta = midpointBinExp.toLong() - binExp
        return when {
            delta == 0L -> mag.compareTo(BigInteger.valueOf(midpointSignificand))
            delta < 0L -> {
                val shiftLeft = (-delta).toInt()
                if (mag.bitLength().toLong() + (-delta) > 64L) {
                    1
                } else {
                    mag.shiftLeft(shiftLeft).compareTo(BigInteger.valueOf(midpointSignificand))
                }
            }
            else -> {
                val targetBitLen = 53L + delta
                val actualBitLen = mag.bitLength().toLong()
                when {
                    actualBitLen < targetBitLen -> -1
                    actualBitLen > targetBitLen -> 1
                    else -> {
                        val shiftRight = delta.toInt()
                        val top53 = mag.shiftRight(shiftRight).toLong()
                        when {
                            top53 < midpointSignificand -> -1
                            top53 > midpointSignificand -> 1
                            mag.lowestSetBit < shiftRight -> 1
                            else -> 0
                        }
                    }
                }
            }
        }
    }

    private fun readFourHexDigits(
        input: String,
        pos: Int,
        escapeOffset: Int,
        fail: (String, Int, Throwable?) -> Nothing,
    ): Int {
        if (pos + 4 > input.length) {
            fail("Truncated \\uXXXX escape in string literal", escapeOffset, null)
        }
        var value = 0
        for (i in 0 until 4) {
            val d = hexDigitValue(input[pos + i])
            if (d < 0) {
                fail("Invalid hex digit in \\uXXXX escape", pos + i, null)
            }
            value = (value shl 4) or d
        }
        return value
    }

    private fun writeCheckedByte(
        out: ByteArrayOutputStream,
        byteVal: Int,
        maxStringBytes: Long,
        desc: String,
        startOffset: Int,
        fail: (String, Int, Throwable?) -> Nothing,
    ) {
        if (out.size().toLong() + 1L > maxStringBytes) {
            fail("$desc exceeds maxStringBytes ($maxStringBytes)", startOffset, null)
        }
        out.write(byteVal)
    }

    private fun skipWhitespaceAndAllComments(
        input: String,
        startPos: Int,
        fail: (String, Int, Throwable?) -> Nothing,
    ): Int {
        val len = input.length
        var pos = startPos
        while (pos < len) {
            when (input[pos]) {
                ' ', '\t', '\r', '\n' -> pos++
                '/' -> {
                    val commentStart = pos
                    pos++
                    val closeIdx = input.indexOf('/', pos)
                    val quoteIdx = input.indexOf('\'', pos)
                    if (closeIdx < 0 || (quoteIdx in 0 until closeIdx)) {
                        fail("Unclosed '/' comment starting at offset $commentStart", commentStart, null)
                    }
                    pos = closeIdx + 1
                }
                '#' -> pos = skipHashComment(input, pos)
                else -> return pos
            }
        }
        return pos
    }

    private fun skipWhitespaceAndHashComments(
        input: String,
        startPos: Int,
    ): Int {
        val len = input.length
        var pos = startPos
        while (pos < len) {
            when (input[pos]) {
                ' ', '\t', '\r', '\n' -> pos++
                '#' -> pos = skipHashComment(input, pos)
                else -> return pos
            }
        }
        return pos
    }

    private fun skipHashComment(
        input: String,
        startPos: Int,
    ): Int {
        val len = input.length
        var pos = startPos + 1
        while (pos < len && input[pos] != '\n' && input[pos] != '\r' && input[pos] != '\'') {
            pos++
        }
        return pos
    }

    private fun parseFixedDigits(
        text: String,
        start: Int,
        count: Int,
        label: String,
        baseOffset: Int,
        fail: (String, Int, Throwable?) -> Nothing,
    ): Int {
        if (start + count > text.length) {
            fail("Truncated numeric field in $label'...' date-time literal '$text'", baseOffset + start, null)
        }
        var acc = 0
        for (i in start until start + count) {
            val ch = text[i]
            if (ch !in '0'..'9') {
                fail("Expected ASCII digit in $label'...' date-time literal '$text'", baseOffset + i, null)
            }
            acc = acc * 10 + (ch - '0')
        }
        return acc
    }

    private fun parseDecimalBound(
        part: String,
        maxVal: Int,
        desc: String,
        offset: Int,
        fail: (String, Int, Throwable?) -> Nothing,
    ): Int {
        if (part.isEmpty() || part.length > 3) {
            fail("Invalid $desc '$part'", offset, null)
        }
        if (part.length > 1 && part[0] == '0') {
            fail("Leading zeros are not permitted in $desc '$part'", offset, null)
        }
        var acc = 0
        for (ch in part) {
            if (ch !in '0'..'9') {
                fail("Invalid character '${previewChar(ch)}' in $desc '$part'", offset, null)
            }
            acc = acc * 10 + (ch - '0')
        }
        if (acc > maxVal) {
            fail("$desc $acc exceeds maximum $maxVal", offset, null)
        }
        return acc
    }

    private fun parseIpv4Bytes(
        addr: String,
        label: String,
        offset: Int,
        fail: (String, Int, Throwable?) -> Nothing,
    ): ByteArray {
        val out = ByteArray(4)
        var partIdx = 0
        var segStart = 0
        for (i in 0..addr.length) {
            if (i == addr.length || addr[i] == '.') {
                if (partIdx >= 4) {
                    fail("Invalid IPv4 address '$addr' in $label'...' literal", offset, null)
                }
                val seg = addr.substring(segStart, i)
                out[partIdx++] =
                    parseDecimalBound(
                        seg,
                        255,
                        "IPv4 octet in $label'...' literal",
                        offset + segStart,
                        fail,
                    ).toByte()
                segStart = i + 1
            }
        }
        if (partIdx != 4) {
            fail("Invalid IPv4 address '$addr' in $label'...' literal", offset, null)
        }
        return out
    }

    private fun parseIpv6Bytes(
        addr: String,
        label: String,
        offset: Int,
        fail: (String, Int, Throwable?) -> Nothing,
    ): ByteArray {
        if (addr.length < 2 || '%' in addr) {
            fail("Invalid IPv6 address '$addr' in $label'...' literal", offset, null)
        }
        val dblIdx = addr.indexOf("::")
        if (dblIdx >= 0 && addr.indexOf("::", dblIdx + 2) >= 0) {
            fail("Multiple '::' compressions in $label'...' IPv6 literal '$addr'", offset, null)
        }
        val leftStr: String
        val rightStr: String?
        if (dblIdx >= 0) {
            leftStr = addr.substring(0, dblIdx)
            rightStr = addr.substring(dblIdx + 2)
            if (leftStr.startsWith(':') || leftStr.endsWith(':') || rightStr.startsWith(':') || rightStr.endsWith(':')) {
                fail("Invalid ':' placement in $label'...' IPv6 literal '$addr'", offset, null)
            }
        } else {
            leftStr = addr
            rightStr = null
            if (leftStr.startsWith(':') || leftStr.endsWith(':')) {
                fail("Invalid leading or trailing ':' in $label'...' IPv6 literal '$addr'", offset, null)
            }
        }

        val leftWords = ArrayList<Int>(8)
        val rightWords = ArrayList<Int>(8)
        if (rightStr == null) {
            parseIpv6SegmentList(leftStr, allowTrailingIpv4 = true, leftWords, label, offset, fail)
            if (leftWords.size != 8) {
                fail("Expected 8 16-bit groups in $label'...' IPv6 literal '$addr', got ${leftWords.size}", offset, null)
            }
        } else {
            if (leftStr.isNotEmpty()) {
                parseIpv6SegmentList(leftStr, allowTrailingIpv4 = false, leftWords, label, offset, fail)
            }
            if (rightStr.isNotEmpty()) {
                parseIpv6SegmentList(rightStr, allowTrailingIpv4 = true, rightWords, label, offset + dblIdx + 2, fail)
            }
            if (leftWords.size + rightWords.size > 7) {
                fail("Too many 16-bit groups with '::' in $label'...' IPv6 literal '$addr'", offset, null)
            }
        }

        val out = ByteArray(16)
        var outPos = 0
        for (w in leftWords) {
            out[outPos++] = ((w ushr 8) and 0xff).toByte()
            out[outPos++] = (w and 0xff).toByte()
        }
        if (rightStr != null) {
            val zeroGroups = 8 - leftWords.size - rightWords.size
            outPos += zeroGroups * 2
            for (w in rightWords) {
                out[outPos++] = ((w ushr 8) and 0xff).toByte()
                out[outPos++] = (w and 0xff).toByte()
            }
        }
        return out
    }

    private fun parseIpv6SegmentList(
        part: String,
        allowTrailingIpv4: Boolean,
        dest: MutableList<Int>,
        label: String,
        baseOffset: Int,
        fail: (String, Int, Throwable?) -> Nothing,
    ) {
        var segStart = 0
        while (segStart <= part.length) {
            val colonIdx = part.indexOf(':', segStart)
            val segEnd = if (colonIdx < 0) part.length else colonIdx
            val seg = part.substring(segStart, segEnd)
            val isLast = colonIdx < 0
            if ('.' in seg) {
                if (!allowTrailingIpv4 || !isLast) {
                    fail("Embedded IPv4 address must appear at end of $label'...' IPv6 literal", baseOffset + segStart, null)
                }
                val v4 = parseIpv4Bytes(seg, label, baseOffset + segStart, fail)
                dest.add(((v4[0].toInt() and 0xff) shl 8) or (v4[1].toInt() and 0xff))
                dest.add(((v4[2].toInt() and 0xff) shl 8) or (v4[3].toInt() and 0xff))
            } else {
                if (seg.isEmpty() || seg.length > 4) {
                    fail("Invalid 16-bit hex group '$seg' in $label'...' IPv6 literal", baseOffset + segStart, null)
                }
                var word = 0
                for (i in seg.indices) {
                    val d = hexDigitValue(seg[i])
                    if (d < 0) {
                        fail(
                            "Invalid hex digit '${previewChar(seg[i])}' in $label'...' IPv6 literal",
                            baseOffset + segStart + i,
                            null,
                        )
                    }
                    word = (word shl 4) or d
                }
                dest.add(word)
            }
            if (isLast) break
            segStart = colonIdx + 1
        }
    }

    private const val IPV4_TAG_ULONG: ULong = 52uL
    private const val IPV6_TAG_ULONG: ULong = 54uL

    private fun writeBigEndianToArray(
        dest: ByteArray,
        offset: Int,
        value: ULong,
        byteCount: Int,
    ) {
        for (i in 0 until byteCount) {
            val shift = (byteCount - 1 - i) * 8
            dest[offset + i] = ((value shr shift) and 0xffuL).toByte()
        }
    }

    private fun isWhitespaceChar(ch: Char): Boolean = ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n'

    private fun hexDigitValue(ch: Char): Int =
        when (ch) {
            in '0'..'9' -> ch - '0'
            in 'a'..'f' -> ch - 'a' + 10
            in 'A'..'F' -> ch - 'A' + 10
            else -> -1
        }

    private fun previewChar(ch: Char): String =
        if (ch.code in 0x20..0x7e) {
            ch.toString()
        } else {
            "\\u${ch.code.toString(16).padStart(4, '0')}"
        }
}
