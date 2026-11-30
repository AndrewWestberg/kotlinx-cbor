package kotlinx.cbor.model

import kotlinx.cbor.doubleToHalfBits
import kotlinx.cbor.floatBitsPreservingNaN
import kotlinx.cbor.halfBitsToDouble
import kotlinx.cbor.shortestFloatByteWidth
import kotlinx.cbor.singleBitsToDoublePreservingNaN
import java.io.ByteArrayOutputStream
import java.lang.foreign.MemorySegment
import java.math.BigDecimal
import java.math.BigInteger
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
                    if (closeIdx < 0) {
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

    private fun skipHashComment(
        input: String,
        startPos: Int,
    ): Int {
        val len = input.length
        var pos = startPos + 1
        while (pos < len && input[pos] != '\n' && input[pos] != '\r') {
            pos++
        }
        return pos
    }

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
