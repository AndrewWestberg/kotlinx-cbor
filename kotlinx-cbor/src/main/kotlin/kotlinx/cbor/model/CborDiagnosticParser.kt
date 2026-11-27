package kotlinx.cbor.model

import kotlinx.cbor.Cbor
import kotlinx.cbor.CborDecoderConfig
import kotlinx.cbor.CborEncoderConfig
import kotlinx.cbor.CborException
import kotlinx.cbor.DuplicateMapKeyPolicy
import kotlinx.cbor.doubleToHalfBits
import kotlinx.cbor.floatBitsPreservingNaN
import kotlinx.cbor.halfBitsToDouble
import kotlinx.cbor.shortestFloatByteWidth
import kotlinx.cbor.singleBitsToDoublePreservingNaN
import kotlinx.cbor.writeConfiguredItem
import kotlinx.cbor.buffer.LongByteBuffer
import java.io.ByteArrayOutputStream
import java.lang.foreign.MemorySegment
import java.math.BigInteger
import java.nio.charset.CharacterCodingException
import java.util.Base64

@JvmSynthetic
internal fun parseCborDiagnostic(
    diagnostic: String,
    config: CborDecoderConfig,
): CborDataItem = CborDiagnosticParser(diagnostic, config).parseSingle()

@JvmSynthetic
internal fun parseCborDiagnosticSequence(
    diagnostic: String,
    config: CborDecoderConfig,
): List<CborDataItem> = CborDiagnosticParser(diagnostic, config).parseSequence()

private sealed interface DiagFrame {
    class TagClose(
        val openOffset: Int,
    ) : DiagFrame

    class ArrayContainer(
        val tag: CborTag?,
        val chunked: Boolean,
        val widthIndicator: Int,
        val openOffset: Int,
    ) : DiagFrame {
        val items = ArrayList<CborDataItem>()
    }

    class MapContainer(
        val tag: CborTag?,
        val chunked: Boolean,
        val widthIndicator: Int,
        val openOffset: Int,
        keepAll: Boolean,
    ) : DiagFrame {
        val entries = LinkedHashMap<CborDataItem, CborDataItem>()
        val rawPairs: ArrayList<Pair<CborDataItem, CborDataItem>>? = if (keepAll) ArrayList() else null
        var sawDuplicateKeys: Boolean = false
        var pendingKey: CborDataItem? = null
        var hasPendingKey: Boolean = false
        var keyOffset: Int = openOffset
        var completedPairs: Long = 0L
    }

    class ChunkedString(
        val tag: CborTag?,
        val openOffset: Int,
        var lastChunkOffset: Int,
    ) : DiagFrame {
        var byteChunks: ArrayList<CborByteString>? = null
        var textChunks: ArrayList<CborTextString>? = null
        var hasChunkSlice: Boolean = false
        var chunkCount: Long = 0L
        var totalBytes: Long = 0L
    }

    class EmbeddedCbor(
        val tag: CborTag?,
        val openOffset: Int,
    ) : DiagFrame {
        val encodedBytes = ByteArrayOutputStream(32)
        var itemCount: Long = 0L
    }
}

private class CborDiagnosticParser(
    private val input: String,
    private val config: CborDecoderConfig,
) {
    private val len: Int = input.length
    private var pos: Int = 0
    private val stack = ArrayDeque<DiagFrame>()
    private var activeDepth: Long = 0L

    private val maxDepth: Long = config.maxNestingDepth.toLong()
    private val maxCollectionLength: Long = config.streamConstraints.maxCollectionLength
    private val maxStringBytes: Long = config.streamConstraints.maxStringBytes
    private val maxChunks: Long = config.streamConstraints.maxChunks
    private val needsWireConfigValidation: Boolean =
        config.requirePreferredSerialization ||
            config.mapOrderValidation != null ||
            config.validateBignumTags ||
            config.requireCanonicalNaN

    fun parseSingle(): CborDataItem {
        skipWhitespaceAndComments()
        if (pos >= len) {
            fail("Empty CBOR diagnostic input", pos)
        }
        val item = parseNextRootItem()
        skipWhitespaceAndComments()
        if (pos < len) {
            fail("Trailing diagnostic characters starting with '${previewChar(input[pos])}'", pos)
        }
        validateWithDecoderConfigIfNeeded(item)
        return item
    }

    fun parseSequence(): List<CborDataItem> {
        skipWhitespaceAndComments()
        if (pos >= len) return emptyList()
        val results = ArrayList<CborDataItem>()
        while (true) {
            if (input[pos] == ',') {
                fail("Unexpected leading or duplicate ',' in CBOR diagnostic sequence", pos)
            }
            val item = parseNextRootItem()
            validateWithDecoderConfigIfNeeded(item)
            results.add(item)
            skipWhitespaceAndComments()
            if (pos >= len) break
            if (input[pos] == ',') {
                val commaOffset = pos
                pos++
                skipWhitespaceAndComments()
                if (pos >= len) {
                    fail("Trailing ',' at end of CBOR diagnostic sequence", commaOffset)
                }
            }
        }
        return results
    }

    private fun validateWithDecoderConfigIfNeeded(item: CborDataItem) {
        if (!needsWireConfigValidation) return
        val keepAll = config.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.KEEP_ALL
        val encoderCfg =
            if (keepAll) {
                CborEncoderConfig.DEFAULT.copy(allowDuplicateMapKeys = true)
            } else {
                CborEncoderConfig.DEFAULT
            }
        val wire = Cbor.encodeToByteArray(item, encoderCfg)
        val validationCfg =
            if (config.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.REJECT) {
                config
            } else {
                config.copy(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL)
            }
        Cbor.decodeFull(wire, validationCfg)
    }

    private fun parseNextRootItem(): CborDataItem {
        var pendingTag: CborTag? = null
        var completed: CborDataItem? = null

        while (true) {
            if (completed == null) {
                skipWhitespaceAndComments()
                if (pos >= len) {
                    if (pendingTag != null) {
                        fail("Unexpected end of input after CBOR tag '('", pos)
                    }
                    fail("Unexpected end of CBOR diagnostic input", pos)
                }

                when (val ch = input[pos]) {
                    '[' -> {
                        val openOffset = pos
                        val itemTag = pendingTag
                        pendingTag = null
                        enterNesting(openOffset, "array")
                        pos++ // '['
                        var chunked = false
                        var widthInd = -1
                        if (pos < len && input[pos] == '_') {
                            pos++ // '_'
                            if (pos < len && input[pos] in '0'..'3') {
                                widthInd = input[pos] - '0'
                                pos++
                                requireContainerHeaderDelimiter(openOffset, ']', "array")
                            } else {
                                if (!config.allowIndefiniteLength) {
                                    fail("Indefinite-length arrays are disabled by CborDecoderConfig", openOffset)
                                }
                                chunked = true
                                requireContainerHeaderDelimiter(openOffset, ']', "array")
                            }
                        }
                        skipWhitespaceAndComments()
                        if (pos < len && input[pos] == ']') {
                            pos++
                            rejectTrailingIndicator(pos, "']'")
                            activeDepth--
                            completed = buildArrayItem(ArrayList(0), itemTag, chunked, widthInd, openOffset)
                        } else {
                            stack.addLast(DiagFrame.ArrayContainer(itemTag, chunked, widthInd, openOffset))
                        }
                    }

                    '{' -> {
                        val openOffset = pos
                        val itemTag = pendingTag
                        pendingTag = null
                        enterNesting(openOffset, "map")
                        pos++ // '{'
                        var chunked = false
                        var widthInd = -1
                        if (pos < len && input[pos] == '_') {
                            pos++ // '_'
                            if (pos < len && input[pos] in '0'..'3') {
                                widthInd = input[pos] - '0'
                                pos++
                                requireContainerHeaderDelimiter(openOffset, '}', "map")
                            } else {
                                if (!config.allowIndefiniteLength) {
                                    fail("Indefinite-length maps are disabled by CborDecoderConfig", openOffset)
                                }
                                chunked = true
                                requireContainerHeaderDelimiter(openOffset, '}', "map")
                            }
                        }
                        skipWhitespaceAndComments()
                        if (pos < len && input[pos] == '}') {
                            pos++
                            rejectTrailingIndicator(pos, "'}'")
                            activeDepth--
                            completed = buildEmptyMapItem(itemTag, chunked, widthInd, openOffset)
                        } else {
                            val mapFrame =
                                DiagFrame.MapContainer(
                                    tag = itemTag,
                                    chunked = chunked,
                                    widthIndicator = widthInd,
                                    openOffset = openOffset,
                                    keepAll = config.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.KEEP_ALL,
                                )
                            mapFrame.keyOffset = pos
                            stack.addLast(mapFrame)
                        }
                    }

                    '<' -> {
                        val openOffset = pos
                        if (pos + 1 >= len || input[pos + 1] != '<') {
                            fail("Unexpected '<'; expected '<<' for embedded CBOR byte string", openOffset)
                        }
                        val itemTag = pendingTag
                        pendingTag = null
                        enterNesting(openOffset, "embedded CBOR")
                        pos += 2 // "<<"
                        skipWhitespaceAndComments()
                        if (pos + 1 < len && input[pos] == '>' && input[pos + 1] == '>') {
                            pos += 2
                            activeDepth--
                            val widthInd = parseOptionalWidthIndicator(allowBareIndefinite = false)
                            completed = buildDefiniteByteString(ByteArray(0), itemTag, widthInd, openOffset)
                        } else {
                            stack.addLast(DiagFrame.EmbeddedCbor(itemTag, openOffset))
                        }
                    }

                    '(' -> {
                        val openOffset = pos
                        if (pos + 1 >= len || input[pos + 1] != '_') {
                            fail("Unexpected '('; expected '(_' for indefinite-length chunked string", openOffset)
                        }
                        if (!config.allowIndefiniteLength) {
                            fail("Indefinite-length strings are disabled by CborDecoderConfig", openOffset)
                        }
                        pos += 2 // "(_"
                        requireContainerHeaderDelimiter(openOffset, ')', "indefinite string")
                        skipWhitespaceAndComments()
                        if (pos < len && input[pos] == ')') {
                            fail("Empty indefinite chunked string '(_ )' is invalid; use ''_ or \"\"_", openOffset)
                        }
                        val itemTag = pendingTag
                        pendingTag = null
                        enterNesting(openOffset, "indefinite string")
                        stack.addLast(DiagFrame.ChunkedString(itemTag, openOffset, pos))
                    }

                    '"' -> {
                        val itemTag = pendingTag
                        pendingTag = null
                        completed = parseTextString(itemTag)
                    }

                    '\'' -> {
                        val itemTag = pendingTag
                        pendingTag = null
                        completed = parseSingleQuotedByteString(itemTag)
                    }

                    'h', 'H' -> {
                        if (pos + 1 < len && input[pos + 1] == '\'') {
                            val itemTag = pendingTag
                            pendingTag = null
                            completed = parseHexByteString(itemTag)
                        } else {
                            fail("Unexpected token starting with '$ch'", pos)
                        }
                    }

                    'b', 'B' -> {
                        if (pos + 3 < len && input[pos + 1] == '6' && input[pos + 2] == '4' && input[pos + 3] == '\'') {
                            val itemTag = pendingTag
                            pendingTag = null
                            completed = parseBase64ByteString(itemTag)
                        } else {
                            fail("Unexpected token starting with '$ch'", pos)
                        }
                    }

                    ')' -> {
                        if (pendingTag != null) {
                            fail("Empty CBOR tag body before ')'", pos)
                        }
                        fail("Unexpected ')'", pos)
                    }

                    else -> {
                        if (ch == '-' || ch == '+' || ch in '0'..'9' || ch in 'a'..'z' || ch in 'A'..'Z') {
                            val tokenOffset = pos
                            val keywordOrFloat = tryParseKeywordOrSpecialFloat(pendingTag)
                            if (keywordOrFloat != null) {
                                pendingTag = null
                                completed = keywordOrFloat
                            } else {
                                val parsedNum = scanNumberToken(tokenOffset)
                                if (!parsedNum.negative && !parsedNum.isFloat && pos < len && input[pos] == '(') {
                                    val tagVal = parseUnsignedTagValue(parsedNum, tokenOffset)
                                    enterNesting(tokenOffset, "tag")
                                    pos++ // '('
                                    pendingTag = buildCborTag(tagVal, parsedNum.widthIndicator, pendingTag, tokenOffset)
                                    stack.addLast(DiagFrame.TagClose(tokenOffset))
                                } else {
                                    val itemTag = pendingTag
                                    pendingTag = null
                                    completed = buildNumberDataItem(parsedNum, itemTag, tokenOffset)
                                }
                            }
                        } else {
                            fail("Unexpected character '${previewChar(ch)}'", pos)
                        }
                    }
                }
                continue
            }

            // AFTER_VALUE: unwind any enclosing TagClose frames first, then deliver item to parent frame.
            var item: CborDataItem = completed
            completed = null

            while (true) {
                while (stack.lastOrNull() is DiagFrame.TagClose) {
                    stack.removeLast()
                    skipWhitespaceAndComments()
                    if (pos >= len || input[pos] != ')') {
                        fail("Expected ')' to close CBOR tag", pos)
                    }
                    pos++ // ')'
                    rejectTrailingIndicator(pos, "')'")
                    activeDepth--
                }

                if (stack.isEmpty()) {
                    return item
                }

                when (val top = stack.last()) {
                    is DiagFrame.TagClose -> error("Unreachable: TagClose frames already unwound")

                    is DiagFrame.ArrayContainer -> {
                        if (top.items.size.toLong() + 1L > maxCollectionLength) {
                            fail("CBOR array length exceeds maxCollectionLength ($maxCollectionLength)", top.openOffset)
                        }
                        top.items.add(item)
                        skipWhitespaceAndComments()
                        if (pos < len && input[pos] == ',') {
                            val commaPos = pos
                            pos++
                            skipWhitespaceAndComments()
                            if (pos >= len) {
                                fail("Unexpected end of input after ',' in array", commaPos)
                            }
                            if (input[pos] == ']') {
                                fail("Trailing ',' before ']' in array", commaPos)
                            }
                            break
                        } else if (pos < len && input[pos] == ']') {
                            pos++
                            rejectTrailingIndicator(pos, "']'")
                            stack.removeLast()
                            activeDepth--
                            item = buildArrayItem(top.items, top.tag, top.chunked, top.widthIndicator, top.openOffset)
                        } else {
                            fail("Expected ',' or ']' in array", pos)
                        }
                    }

                    is DiagFrame.MapContainer -> {
                        if (!top.hasPendingKey) {
                            top.pendingKey = item
                            top.hasPendingKey = true
                            skipWhitespaceAndComments()
                            if (pos >= len || input[pos] != ':') {
                                fail("Expected ':' after map key", pos)
                            }
                            pos++ // ':'
                            break
                        } else {
                            val key = top.pendingKey!!
                            top.pendingKey = null
                            top.hasPendingKey = false
                            if (top.completedPairs + 1L > maxCollectionLength) {
                                fail("CBOR map entry count exceeds maxCollectionLength ($maxCollectionLength)", top.openOffset)
                            }
                            top.completedPairs++
                            attachMapEntry(top, key, item)

                            skipWhitespaceAndComments()
                            if (pos < len && input[pos] == ',') {
                                val commaPos = pos
                                pos++
                                skipWhitespaceAndComments()
                                if (pos >= len) {
                                    fail("Unexpected end of input after ',' in map", commaPos)
                                }
                                if (input[pos] == '}') {
                                    fail("Trailing ',' before '}' in map", commaPos)
                                }
                                top.keyOffset = pos
                                break
                            } else if (pos < len && input[pos] == '}') {
                                pos++
                                rejectTrailingIndicator(pos, "'}'")
                                stack.removeLast()
                                activeDepth--
                                item = buildMapItem(top)
                            } else {
                                fail("Expected ',' or '}' in map", pos)
                            }
                        }
                    }

                    is DiagFrame.ChunkedString -> {
                        attachStringChunk(top, item)
                        skipWhitespaceAndComments()
                        if (pos < len && input[pos] == ',') {
                            val commaPos = pos
                            pos++
                            skipWhitespaceAndComments()
                            if (pos >= len) {
                                fail("Unexpected end of input after ',' in indefinite string", commaPos)
                            }
                            if (input[pos] == ')') {
                                fail("Trailing ',' before ')' in indefinite string", commaPos)
                            }
                            top.lastChunkOffset = pos
                            break
                        } else if (pos < len && input[pos] == ')') {
                            pos++
                            rejectTrailingIndicator(pos, "')'")
                            stack.removeLast()
                            activeDepth--
                            item = buildChunkedStringItem(top)
                        } else {
                            fail("Expected ',' or ')' in indefinite string", pos)
                        }
                    }

                    is DiagFrame.EmbeddedCbor -> {
                        val encCfg =
                            if (config.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.KEEP_ALL) {
                                CborEncoderConfig.DEFAULT.copy(allowDuplicateMapKeys = true)
                            } else {
                                CborEncoderConfig.DEFAULT
                            }
                        writeConfiguredItem(top.encodedBytes, item, encCfg)
                        if (top.encodedBytes.size().toLong() > maxStringBytes) {
                            fail("Embedded CBOR byte string exceeds maxStringBytes ($maxStringBytes)", top.openOffset)
                        }
                        top.itemCount++
                        skipWhitespaceAndComments()
                        if (pos < len && input[pos] == ',') {
                            val commaPos = pos
                            pos++
                            skipWhitespaceAndComments()
                            if (pos >= len) {
                                fail("Unexpected end of input after ',' in embedded CBOR", commaPos)
                            }
                            if (pos + 1 < len && input[pos] == '>' && input[pos + 1] == '>') {
                                fail("Trailing ',' before '>>' in embedded CBOR", commaPos)
                            }
                            break
                        } else if (pos + 1 < len && input[pos] == '>' && input[pos + 1] == '>') {
                            pos += 2
                            stack.removeLast()
                            activeDepth--
                            val widthInd = parseOptionalWidthIndicator(allowBareIndefinite = false)
                            item = buildDefiniteByteString(top.encodedBytes.toByteArray(), top.tag, widthInd, top.openOffset)
                        } else {
                            fail("Expected ',' or '>>' in embedded CBOR byte string", pos)
                        }
                    }
                }
            }
        }
    }

    private fun enterNesting(
        offset: Int,
        constructName: String,
    ) {
        if (activeDepth + 1L > maxDepth) {
            fail("CBOR $constructName nesting depth exceeds maxNestingDepth ($maxDepth)", offset)
        }
        activeDepth++
    }

    private fun requireContainerHeaderDelimiter(
        openOffset: Int,
        closingChar: Char,
        containerKind: String,
    ) {
        if (pos >= len) {
            fail("Unclosed $containerKind starting at offset $openOffset", pos)
        }
        val next = input[pos]
        if (next != closingChar && !isWhitespaceChar(next) && next != '/' && next != '#') {
            fail("Invalid encoding indicator in $containerKind header near '${previewChar(next)}'", pos)
        }
    }

    private fun rejectTrailingIndicator(
        afterPos: Int,
        delimiterDesc: String,
    ) {
        if (afterPos < len && input[afterPos] == '_') {
            fail("Unexpected encoding indicator '_' after $delimiterDesc", afterPos)
        }
    }

    private fun skipWhitespaceAndComments() {
        while (pos < len) {
            when (input[pos]) {
                ' ', '\t', '\r', '\n' -> pos++
                '/' -> {
                    val commentStart = pos
                    pos++
                    val closeIdx = input.indexOf('/', pos)
                    if (closeIdx < 0) {
                        fail("Unclosed '/' comment starting at offset $commentStart", commentStart)
                    }
                    pos = closeIdx + 1
                }
                '#' -> {
                    pos++
                    while (pos < len && input[pos] != '\n' && input[pos] != '\r') {
                        pos++
                    }
                }
                else -> return
            }
        }
    }

    // --- Keyword, Simple Value, and Special Float Lexing ---

    private fun tryParseKeywordOrSpecialFloat(tag: CborTag?): CborDataItem? {
        val start = pos
        when {
            matchWord("false") -> {
                rejectSimpleValueIndicator()
                return if (tag == null) CborSimpleValue.FALSE else CborSimpleValue(false, tag)
            }
            matchWord("true") -> {
                rejectSimpleValueIndicator()
                return if (tag == null) CborSimpleValue.TRUE else CborSimpleValue(true, tag)
            }
            matchWord("null") -> {
                rejectSimpleValueIndicator()
                return if (tag == null) CborSimpleValue.NULL else CborSimpleValue(CborSimpleValueType.NULL, tag)
            }
            matchWord("undefined") -> {
                rejectSimpleValueIndicator()
                return if (tag == null) CborSimpleValue.UNDEFINED else CborSimpleValue(CborSimpleValueType.UNDEFINED, tag)
            }
            matchPrefix("simple(") -> {
                skipWhitespaceAndComments()
                if (pos >= len || input[pos] !in '0'..'9') {
                    fail("Expected unsigned integer inside simple(...)", pos)
                }
                val numStart = pos
                if (input[pos] == '0' && pos + 1 < len && input[pos + 1] in '0'..'9') {
                    fail("Leading zeros are not permitted in simple(...) argument", numStart)
                }
                var acc = 0
                while (pos < len && input[pos] in '0'..'9') {
                    acc = acc * 10 + (input[pos] - '0')
                    if (acc > 255) {
                        fail("CBOR simple value out of range 0..255", numStart)
                    }
                    pos++
                }
                skipWhitespaceAndComments()
                if (pos >= len || input[pos] != ')') {
                    fail("Expected ')' after simple($acc", pos)
                }
                pos++ // ')'
                rejectSimpleValueIndicator()
                if (acc in 24..31) {
                    fail("Simple values 24 through 31 are reserved (got $acc)", numStart)
                }
                return CborSimpleValue.ofUnsigned(acc, tag)
            }
            matchFloatSpecial("Infinity") -> {
                val widthInd = parseOptionalFloatWidthIndicator(start)
                return buildFloatItem(Double.POSITIVE_INFINITY, widthInd, tag)
            }
            matchFloatSpecial("+Infinity") -> {
                val widthInd = parseOptionalFloatWidthIndicator(start)
                return buildFloatItem(Double.POSITIVE_INFINITY, widthInd, tag)
            }
            matchFloatSpecial("-Infinity") -> {
                val widthInd = parseOptionalFloatWidthIndicator(start)
                return buildFloatItem(Double.NEGATIVE_INFINITY, widthInd, tag)
            }
            matchFloatSpecial("NaN") -> {
                val widthInd = parseOptionalFloatWidthIndicator(start)
                return buildFloatItem(Double.NaN, widthInd, tag)
            }
            else -> return null
        }
    }

    private fun matchWord(word: String): Boolean {
        val end = pos + word.length
        if (end > len || !input.regionMatches(pos, word, 0, word.length, ignoreCase = false)) {
            return false
        }
        if (end < len) {
            val next = input[end]
            if (isAsciiAlnum(next) || next == '.') return false
            if (next == '_') {
                // Allow caller to reject '_' explicitly as an invalid encoding indicator on simple values.
                pos = end
                return true
            }
        }
        pos = end
        return true
    }

    private fun matchFloatSpecial(word: String): Boolean {
        val end = pos + word.length
        if (end > len || !input.regionMatches(pos, word, 0, word.length, ignoreCase = false)) {
            return false
        }
        if (end < len) {
            val next = input[end]
            if (isAsciiAlnum(next) || next == '.') return false
        }
        pos = end
        return true
    }

    private fun matchPrefix(prefix: String): Boolean {
        val end = pos + prefix.length
        if (end > len || !input.regionMatches(pos, prefix, 0, prefix.length, ignoreCase = false)) {
            return false
        }
        pos = end
        return true
    }

    private fun rejectSimpleValueIndicator() {
        if (pos < len && input[pos] == '_') {
            fail("Encoding width indicators are not supported on CBOR simple values", pos)
        }
    }

    // --- Number Lexing & Parsing (Integers, Bignums, Floats, Tags) ---

    private class ScannedNumber(
        val negative: Boolean,
        val radix: Int,
        val digitsStart: Int,
        val digitsEnd: Int,
        val tokenStart: Int,
        val tokenEnd: Int,
        val isFloat: Boolean,
        val widthIndicator: Int,
    )

    private fun scanNumberToken(tokenStart: Int): ScannedNumber {
        var negative = false
        if (input[pos] == '+') {
            fail("Leading '+' is not valid in CBOR diagnostic numbers", pos)
        }
        if (input[pos] == '-') {
            negative = true
            pos++
            if (pos >= len || input[pos] !in '0'..'9') {
                fail("Expected digit after '-' in numeric literal", tokenStart)
            }
        }

        var radix = 10
        var isFloat = false

        if (input[pos] == '0' && pos + 1 < len) {
            when (input[pos + 1]) {
                'x', 'X' -> {
                    radix = 16
                    pos += 2
                    val hexStart = pos
                    while (pos < len && isHexDigit(input[pos])) pos++
                    val intDigits = pos - hexStart
                    if (pos < len && input[pos] == '.') {
                        isFloat = true
                        pos++
                        val fracStart = pos
                        while (pos < len && isHexDigit(input[pos])) pos++
                        if (intDigits == 0 && pos == fracStart) {
                            fail("Expected hexadecimal digits in hex float literal", tokenStart)
                        }
                    } else if (intDigits == 0) {
                        fail("Expected hexadecimal digits after '0x'", tokenStart)
                    }
                    if (pos < len && (input[pos] == 'p' || input[pos] == 'P')) {
                        isFloat = true
                        pos++
                        if (pos < len && (input[pos] == '+' || input[pos] == '-')) pos++
                        val expStart = pos
                        while (pos < len && input[pos] in '0'..'9') pos++
                        if (pos == expStart) {
                            fail("Expected binary exponent digits after 'p' in hex float", tokenStart)
                        }
                    } else if (isFloat) {
                        fail("Hexadecimal floating-point literal requires a 'p' binary exponent", tokenStart)
                    }
                    val tokenEnd = pos
                    val widthInd =
                        if (isFloat) {
                            parseOptionalFloatWidthIndicator(tokenStart)
                        } else {
                            parseOptionalNumberOrTagIndicator()
                        }
                    ensureValidNumberBoundary(tokenStart)
                    return ScannedNumber(
                        negative = negative,
                        radix = radix,
                        digitsStart = hexStart,
                        digitsEnd = tokenEnd,
                        tokenStart = tokenStart,
                        tokenEnd = tokenEnd,
                        isFloat = isFloat,
                        widthIndicator = widthInd,
                    )
                }

                'o', 'O' -> {
                    radix = 8
                    pos += 2
                    val octStart = pos
                    while (pos < len && input[pos] in '0'..'7') pos++
                    if (pos == octStart) {
                        fail("Expected octal digits after '0o'", tokenStart)
                    }
                    val tokenEnd = pos
                    val widthInd = parseOptionalNumberOrTagIndicator()
                    ensureValidNumberBoundary(tokenStart)
                    return ScannedNumber(
                        negative = negative,
                        radix = radix,
                        digitsStart = octStart,
                        digitsEnd = tokenEnd,
                        tokenStart = tokenStart,
                        tokenEnd = tokenEnd,
                        isFloat = false,
                        widthIndicator = widthInd,
                    )
                }

                'b', 'B' -> {
                    radix = 2
                    pos += 2
                    val binStart = pos
                    while (pos < len && (input[pos] == '0' || input[pos] == '1')) pos++
                    if (pos == binStart) {
                        fail("Expected binary digits after '0b'", tokenStart)
                    }
                    val tokenEnd = pos
                    val widthInd = parseOptionalNumberOrTagIndicator()
                    ensureValidNumberBoundary(tokenStart)
                    return ScannedNumber(
                        negative = negative,
                        radix = radix,
                        digitsStart = binStart,
                        digitsEnd = tokenEnd,
                        tokenStart = tokenStart,
                        tokenEnd = tokenEnd,
                        isFloat = false,
                        widthIndicator = widthInd,
                    )
                }
            }
        }

        // Decimal integer or decimal float
        val decStart = pos
        if (input[pos] == '0' && pos + 1 < len && input[pos + 1] in '0'..'9') {
            fail("Leading zeros are not permitted in decimal CBOR diagnostic numbers", tokenStart)
        }
        while (pos < len && input[pos] in '0'..'9') pos++
        if (pos == decStart) {
            fail("Expected decimal digits", tokenStart)
        }
        if (pos < len && input[pos] == '.') {
            isFloat = true
            pos++
            val fracStart = pos
            while (pos < len && input[pos] in '0'..'9') pos++
            if (pos == fracStart) {
                fail("Expected fractional digits after '.' in float literal", tokenStart)
            }
        }
        if (pos < len && (input[pos] == 'e' || input[pos] == 'E')) {
            isFloat = true
            pos++
            if (pos < len && (input[pos] == '+' || input[pos] == '-')) pos++
            val expStart = pos
            while (pos < len && input[pos] in '0'..'9') pos++
            if (pos == expStart) {
                fail("Expected exponent digits after 'e' in float literal", tokenStart)
            }
        }
        val tokenEnd = pos
        val widthInd =
            if (isFloat) {
                parseOptionalFloatWidthIndicator(tokenStart)
            } else {
                parseOptionalNumberOrTagIndicator()
            }
        ensureValidNumberBoundary(tokenStart)
        return ScannedNumber(
            negative = negative,
            radix = 10,
            digitsStart = decStart,
            digitsEnd = tokenEnd,
            tokenStart = tokenStart,
            tokenEnd = tokenEnd,
            isFloat = isFloat,
            widthIndicator = widthInd,
        )
    }

    private fun parseOptionalNumberOrTagIndicator(): Int {
        if (pos >= len || input[pos] != '_') return -1
        val indOffset = pos
        pos++
        if (pos >= len || input[pos] !in '0'..'3') {
            fail("Invalid encoding indicator after numeric literal (expected _0, _1, _2, or _3)", indOffset)
        }
        val w = input[pos] - '0'
        pos++
        return w
    }

    private fun parseOptionalFloatWidthIndicator(floatStart: Int): Int {
        if (pos >= len || input[pos] != '_') return -1
        val indOffset = pos
        pos++
        if (pos >= len) {
            fail("Incomplete float encoding indicator '_' at end of input", indOffset)
        }
        when (val c = input[pos]) {
            '0' -> fail("Encoding indicator '_0' is not valid on floating-point values (expected _1, _2, or _3)", indOffset)
            '1', '2', '3' -> {
                pos++
                if (pos < len && (isAsciiAlnum(input[pos]) || input[pos] == '_' || input[pos] == '.')) {
                    fail("Invalid trailing characters after float encoding indicator '_$c'", floatStart)
                }
                return c - '0'
            }
            else -> fail("Invalid float encoding indicator '_${previewChar(c)}' (expected _1, _2, or _3)", indOffset)
        }
    }

    private fun ensureValidNumberBoundary(tokenStart: Int) {
        if (pos < len) {
            val next = input[pos]
            if (isAsciiAlnum(next) || next == '_' || next == '.') {
                fail("Invalid numeric literal near '${previewChar(next)}'", tokenStart)
            }
        }
    }

    private fun parseUnsignedTagValue(
        num: ScannedNumber,
        tokenOffset: Int,
    ): ULong {
        val digits = input.substring(num.digitsStart, num.digitsEnd)
        if (num.radix == 10 && digits.length <= 18) {
            var acc = 0L
            for (c in digits) {
                acc = acc * 10L + (c - '0')
            }
            return acc.toULong()
        }
        val big = BigInteger(digits, num.radix)
        if (big > CborInteger.MAX_VALUE) {
            fail("CBOR tag number $big exceeds unsigned 64-bit range (0..18446744073709551615)", tokenOffset)
        }
        return big.toLong().toULong()
    }

    private fun buildCborTag(
        ulongValue: ULong,
        widthIndicator: Int,
        outerTag: CborTag?,
        offset: Int,
    ): CborTag {
        if (widthIndicator < 0) {
            return CborTag(ulongValue, outerTag)
        }
        validateWidthFitsArgument(ulongValue, widthIndicator, "CBOR tag $ulongValue", offset)
        val slice = encodeHeaderSlice(CborMajorType.TAG.value, widthIndicator, ulongValue)
        return CborTag.trusted(ulongValue, outerTag, slice)
    }

    private fun buildNumberDataItem(
        num: ScannedNumber,
        tag: CborTag?,
        offset: Int,
    ): CborDataItem {
        if (num.isFloat) {
            val token = input.substring(num.tokenStart, num.tokenEnd)
            val parsed =
                try {
                    java.lang.Double.parseDouble(token)
                } catch (e: NumberFormatException) {
                    fail("Invalid floating-point literal '$token'", offset, e)
                }
            if (parsed.isInfinite() || parsed.isNaN()) {
                fail("Floating-point literal '$token' overflows IEEE 754 binary64 range", offset)
            }
            return buildFloatItem(parsed, num.widthIndicator, tag)
        }

        // Fast path for <= 18-digit decimal integers (zero BigInteger allocation)
        val digitLen = num.digitsEnd - num.digitsStart
        if (num.radix == 10 && digitLen <= 18) {
            var mag = 0L
            for (i in num.digitsStart until num.digitsEnd) {
                mag = mag * 10L + (input[i] - '0')
            }
            if (!num.negative || mag == 0L) {
                val uArg = mag.toULong()
                return buildBasicInteger(uArg, CborMajorType.POSITIVE_INTEGER, num.widthIndicator, tag, offset)
            }
            val uArg = (mag - 1L).toULong()
            return buildBasicInteger(uArg, CborMajorType.NEGATIVE_INTEGER, num.widthIndicator, tag, offset)
        }

        val digits = input.substring(num.digitsStart, num.digitsEnd)
        val unsignedMag = BigInteger(digits, num.radix)
        val signedVal = if (num.negative && unsignedMag.signum() != 0) unsignedMag.negate() else unsignedMag

        if (signedVal >= CborInteger.MIN_VALUE && signedVal <= CborInteger.MAX_VALUE) {
            val major = if (signedVal.signum() < 0) CborMajorType.NEGATIVE_INTEGER else CborMajorType.POSITIVE_INTEGER
            val uArg = if (signedVal.signum() < 0) signedVal.not().toLong().toULong() else signedVal.toLong().toULong()
            return buildBasicInteger(uArg, major, num.widthIndicator, tag, offset)
        }

        if (num.widthIndicator >= 0) {
            fail(
                "Encoding width indicator '_${num.widthIndicator}' is not valid on bignum outside 64-bit CBOR integer range",
                offset,
            )
        }
        val bignumItem = CborBignum.encode(signedVal, enclosingTag = tag, preferBasicInteger = false) as CborByteString
        if (bignumItem.byteLength > maxStringBytes) {
            fail("Bignum byte string length (${bignumItem.byteLength}) exceeds maxStringBytes ($maxStringBytes)", offset)
        }
        return bignumItem
    }

    private fun buildBasicInteger(
        ulongArg: ULong,
        majorType: CborMajorType,
        widthIndicator: Int,
        tag: CborTag?,
        offset: Int,
    ): CborInteger {
        if (widthIndicator < 0) {
            return CborInteger.trusted(ulongArg, majorType, tag, null)
        }
        validateWidthFitsArgument(ulongArg, widthIndicator, "CBOR integer wire argument $ulongArg", offset)
        val slice = encodeHeaderSlice(majorType.value, widthIndicator, ulongArg)
        return CborInteger.trusted(ulongArg, majorType, tag, slice)
    }

    private fun buildFloatItem(
        value: Double,
        widthIndicator: Int,
        tag: CborTag?,
    ): CborFloat =
        when (widthIndicator) {
            1 -> {
                val halfBits = if (value.isNaN()) 0x7e00 else doubleToHalfBits(value)
                val narrowed = halfBitsToDouble(halfBits)
                val bytes =
                    byteArrayOf(
                        0xf9.toByte(),
                        ((halfBits ushr 8) and 0xff).toByte(),
                        (halfBits and 0xff).toByte(),
                    )
                CborFloat.trusted(
                    narrowed,
                    CborOtherType.IEEE_754_HALF_PRECISION_FLOAT,
                    tag,
                    MemorySegment.ofArray(bytes),
                )
            }
            2 -> {
                val singleBits = if (value.isNaN()) 0x7fc00000 else floatBitsPreservingNaN(value)
                val narrowed = singleBitsToDoublePreservingNaN(singleBits)
                val bytes = ByteArray(5)
                bytes[0] = 0xfa.toByte()
                writeBigEndianToArray(bytes, 1, singleBits.toUInt().toULong(), 4)
                CborFloat.trusted(
                    narrowed,
                    CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT,
                    tag,
                    MemorySegment.ofArray(bytes),
                )
            }
            3 -> {
                val rawBits = if (value.isNaN()) 0x7ff8000000000000L else value.toRawBits()
                val bytes = ByteArray(9)
                bytes[0] = 0xfb.toByte()
                writeBigEndianToArray(bytes, 1, rawBits.toULong(), 8)
                CborFloat.trusted(
                    Double.fromBits(rawBits),
                    CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT,
                    tag,
                    MemorySegment.ofArray(bytes),
                )
            }
            else -> {
                when (shortestFloatByteWidth(value, canonicalizeNaN = true)) {
                    2 -> {
                        val halfBits = if (value.isNaN()) 0x7e00 else doubleToHalfBits(value)
                        CborFloat(halfBitsToDouble(halfBits), CborOtherType.IEEE_754_HALF_PRECISION_FLOAT, tag)
                    }
                    4 -> {
                        val singleBits = floatBitsPreservingNaN(value)
                        CborFloat(
                            singleBitsToDoublePreservingNaN(singleBits),
                            CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT,
                            tag,
                        )
                    }
                    else -> CborFloat(value, CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT, tag)
                }
            }
        }

    // --- Text Strings & Byte Strings ---

    private fun parseTextString(tag: CborTag?): CborTextString {
        val startOffset = pos
        val text = parseQuotedUtf8Text(quoteChar = '"')
        val isEmpty = text.isEmpty()
        val indicator = parseOptionalWidthIndicator(allowBareIndefinite = isEmpty)
        if (indicator == BARE_INDEFINITE_INDICATOR) {
            if (!config.allowIndefiniteLength) {
                fail("Indefinite-length text strings are disabled by CborDecoderConfig", startOffset)
            }
            return CborTextString(tag = tag, chunked = true, chunks = mutableListOf())
        }
        val utf8Bytes = encodeStrictUtf8(text, startOffset)
        if (utf8Bytes.size.toLong() > maxStringBytes) {
            fail("Text string UTF-8 byte length (${utf8Bytes.size}) exceeds maxStringBytes ($maxStringBytes)", startOffset)
        }
        if (indicator < 0) {
            return CborTextString(text, tag = tag)
        }
        validateWidthFitsArgument(utf8Bytes.size.toULong(), indicator, "text string UTF-8 length ${utf8Bytes.size}", startOffset)
        val slice = encodePayloadSlice(CborMajorType.TEXT_STRING.value, indicator, utf8Bytes)
        return CborTextString.trusted(tag = tag, cbor = slice)
    }

    private fun parseSingleQuotedByteString(tag: CborTag?): CborByteString {
        val startOffset = pos
        val text = parseQuotedUtf8Text(quoteChar = '\'')
        val isEmpty = text.isEmpty()
        val indicator = parseOptionalWidthIndicator(allowBareIndefinite = isEmpty)
        if (indicator == BARE_INDEFINITE_INDICATOR) {
            if (!config.allowIndefiniteLength) {
                fail("Indefinite-length byte strings are disabled by CborDecoderConfig", startOffset)
            }
            return CborByteString(tag = tag, chunked = true, chunks = mutableListOf())
        }
        val utf8Bytes = encodeStrictUtf8(text, startOffset)
        return buildDefiniteByteString(utf8Bytes, tag, indicator, startOffset)
    }

    private fun parseQuotedUtf8Text(quoteChar: Char): String {
        val startOffset = pos
        pos++ // opening quote
        val sb = StringBuilder()
        while (pos < len) {
            val ch = input[pos++]
            if (ch == quoteChar) {
                return sb.toString()
            }
            if (ch == '\\') {
                if (pos >= len) {
                    fail("Unclosed string literal starting at offset $startOffset", startOffset)
                }
                when (val esc = input[pos++]) {
                    '"' ->
                        if (quoteChar == '"') {
                            sb.append('"')
                        } else {
                            sb.append('"')
                        }
                    '\'' ->
                        if (quoteChar == '\'') {
                            sb.append('\'')
                        } else {
                            fail("Invalid escape sequence \\' in double-quoted text string", pos - 2)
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
                        val codeUnit = readFourHexDigits(escOffset)
                        if (codeUnit in 0xDC00..0xDFFF) {
                            fail("Lone UTF-16 low surrogate \\u${codeUnit.toString(16).padStart(4, '0')} in string", escOffset)
                        }
                        if (codeUnit in 0xD800..0xDBFF) {
                            if (pos + 2 > len || input[pos] != '\\' || input[pos + 1] != 'u') {
                                fail("Unpaired UTF-16 high surrogate \\u${codeUnit.toString(16).padStart(4, '0')} in string", escOffset)
                            }
                            pos += 2 // "\u"
                            val lowUnit = readFourHexDigits(pos - 2)
                            if (lowUnit !in 0xDC00..0xDFFF) {
                                fail(
                                    "Expected UTF-16 low surrogate after \\u${codeUnit.toString(16).padStart(4, '0')}, " +
                                        "got \\u${lowUnit.toString(16).padStart(4, '0')}",
                                    pos - 6,
                                )
                            }
                            sb.append(codeUnit.toChar()).append(lowUnit.toChar())
                        } else {
                            sb.append(codeUnit.toChar())
                        }
                    }
                    else -> fail("Invalid string escape sequence '\\${previewChar(esc)}'", pos - 2)
                }
            } else if (ch.code < 0x20) {
                fail("Unescaped control character (0x${ch.code.toString(16).padStart(2, '0')}) in string literal", pos - 1)
            } else if (ch.isHighSurrogate()) {
                if (pos >= len || !input[pos].isLowSurrogate()) {
                    fail("Unpaired UTF-16 high surrogate in string literal", pos - 1)
                }
                sb.append(ch).append(input[pos++])
            } else if (ch.isLowSurrogate()) {
                fail("Unpaired UTF-16 low surrogate in string literal", pos - 1)
            } else {
                sb.append(ch)
            }
        }
        fail("Unclosed string literal starting at offset $startOffset", startOffset)
    }

    private fun readFourHexDigits(escapeOffset: Int): Int {
        if (pos + 4 > len) {
            fail("Truncated \\uXXXX escape in string literal", escapeOffset)
        }
        var value = 0
        repeat(4) {
            val d = hexDigitValue(input[pos++])
            if (d < 0) {
                fail("Invalid hex digit in \\uXXXX escape", pos - 1)
            }
            value = (value shl 4) or d
        }
        return value
    }

    private fun encodeStrictUtf8(
        text: String,
        offset: Int,
    ): ByteArray =
        try {
            text.encodeToByteArray(throwOnInvalidSequence = true)
        } catch (e: CharacterCodingException) {
            fail("Invalid UTF-8 character sequence in diagnostic string", offset, e)
        }

    private fun parseHexByteString(tag: CborTag?): CborByteString {
        val startOffset = pos
        pos += 2 // h'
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
                skipWhitespaceAndComments()
                continue
            }
            val nibble = hexDigitValue(ch)
            if (nibble < 0) {
                fail("Invalid hexadecimal character '${previewChar(ch)}' in h'...' byte string", pos)
            }
            pos++
            if (highNibble < 0) {
                highNibble = nibble
            } else {
                if (out.size().toLong() + 1L > maxStringBytes) {
                    fail("Hex byte string exceeds maxStringBytes ($maxStringBytes)", startOffset)
                }
                out.write((highNibble shl 4) or nibble)
                highNibble = -1
            }
        }

        if (!closed) {
            fail("Unclosed h'...' byte string literal starting at offset $startOffset", startOffset)
        }
        if (highNibble >= 0) {
            fail("Odd number of hexadecimal digits in h'...' byte string", startOffset)
        }
        val widthInd = parseOptionalWidthIndicator(allowBareIndefinite = false)
        return buildDefiniteByteString(out.toByteArray(), tag, widthInd, startOffset)
    }

    private fun parseBase64ByteString(tag: CborTag?): CborByteString {
        val startOffset = pos
        pos += 4 // b64'
        val cleaned = StringBuilder()
        var closed = false

        while (pos < len) {
            val ch = input[pos]
            if (ch == '\'') {
                pos++
                closed = true
                break
            }
            if (isWhitespaceChar(ch) || (ch == '/' && isSlashCommentInBase64())) {
                skipWhitespaceAndComments()
                continue
            }
            if (ch == '#') {
                skipWhitespaceAndComments()
                continue
            }
            when {
                ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '+' || ch == '/' || ch == '=' -> cleaned.append(ch)
                ch == '-' -> cleaned.append('+')
                ch == '_' -> cleaned.append('/')
                else -> fail("Invalid Base64 character '${previewChar(ch)}' in b64'...' byte string", pos)
            }
            pos++
        }

        if (!closed) {
            fail("Unclosed b64'...' byte string literal starting at offset $startOffset", startOffset)
        }

        val widthInd = parseOptionalWidthIndicator(allowBareIndefinite = false)
        if (cleaned.isEmpty()) {
            return buildDefiniteByteString(ByteArray(0), tag, widthInd, startOffset)
        }

        val firstEq = cleaned.indexOf("=")
        if (firstEq >= 0) {
            if (cleaned.length % 4 != 0 || firstEq < cleaned.length - 2) {
                fail("Invalid '=' padding in b64'...' byte string", startOffset)
            }
            for (i in firstEq until cleaned.length) {
                if (cleaned[i] != '=') {
                    fail("Invalid character after '=' padding in b64'...' byte string", startOffset)
                }
            }
        } else {
            if (cleaned.length % 4 == 1) {
                fail("Invalid Base64 length (${cleaned.length}) in b64'...' byte string", startOffset)
            }
            while (cleaned.length % 4 != 0) {
                cleaned.append('=')
            }
        }

        val decoded =
            try {
                Base64.getDecoder().decode(cleaned.toString())
            } catch (e: IllegalArgumentException) {
                fail("Invalid Base64 payload in b64'...' byte string", startOffset, e)
            }
        return buildDefiniteByteString(decoded, tag, widthInd, startOffset)
    }

    /**
     * Distinguishes RFC 4648 standard Base64 `'/'` data characters (index 63) from EDN `/ ... /`
     * inline comments inside `b64'...'` literals by treating `'/'` followed by whitespace and a
     * matching closing `'/'` before `'` as an inline comment.
     */
    private fun isSlashCommentInBase64(): Boolean {
        if (pos + 1 >= len) return false
        if (!isWhitespaceChar(input[pos + 1])) return false
        val closeSlash = input.indexOf('/', pos + 2)
        val closeQuote = input.indexOf('\'', pos + 2)
        return closeSlash > 0 && (closeQuote < 0 || closeSlash < closeQuote)
    }

    private fun parseOptionalWidthIndicator(allowBareIndefinite: Boolean): Int {
        if (pos >= len || input[pos] != '_') return -1
        val indOffset = pos
        pos++ // '_'
        if (pos < len && input[pos] in '0'..'3') {
            val w = input[pos] - '0'
            pos++
            if (pos < len && (isAsciiAlnum(input[pos]) || input[pos] == '_')) {
                fail("Invalid encoding indicator suffix", indOffset)
            }
            return w
        }
        if (allowBareIndefinite) {
            if (pos < len && (isAsciiAlnum(input[pos]) || input[pos] == '_')) {
                fail("Invalid indefinite indicator suffix", indOffset)
            }
            return BARE_INDEFINITE_INDICATOR
        }
        fail("Invalid encoding indicator '_' (expected _0, _1, _2, or _3)", indOffset)
    }

    private fun buildDefiniteByteString(
        bytes: ByteArray,
        tag: CborTag?,
        widthIndicator: Int,
        offset: Int,
    ): CborByteString {
        if (bytes.size.toLong() > maxStringBytes) {
            fail("Byte string length (${bytes.size}) exceeds maxStringBytes ($maxStringBytes)", offset)
        }
        if (widthIndicator < 0) {
            return CborByteString(LongByteBuffer.wrap(bytes), tag = tag)
        }
        validateWidthFitsArgument(bytes.size.toULong(), widthIndicator, "byte string length ${bytes.size}", offset)
        val slice = encodePayloadSlice(CborMajorType.BYTE_STRING.value, widthIndicator, bytes)
        return CborByteString.trusted(tag = tag, cbor = slice)
    }

    // --- Container & Chunk Builders ---

    private fun attachStringChunk(
        frame: DiagFrame.ChunkedString,
        item: CborDataItem,
    ) {
        if (item.tag != null) {
            fail("Indefinite string chunks must be untagged", frame.lastChunkOffset)
        }
        if (frame.chunkCount + 1L > maxChunks) {
            fail("Indefinite string chunk count exceeds maxChunks ($maxChunks)", frame.lastChunkOffset)
        }
        frame.chunkCount++
        when (item) {
            is CborByteString -> {
                if (item.chunked) {
                    fail("Nested indefinite-length byte string chunk is not allowed", frame.lastChunkOffset)
                }
                if (frame.textChunks != null) {
                    fail("Mixed chunk types in indefinite string: expected text string, got byte string", frame.lastChunkOffset)
                }
                val chunks = frame.byteChunks ?: ArrayList<CborByteString>().also { frame.byteChunks = it }
                frame.totalBytes += item.byteLength
                if (frame.totalBytes > maxStringBytes) {
                    fail("Indefinite byte string total length exceeds maxStringBytes ($maxStringBytes)", frame.lastChunkOffset)
                }
                if (item.cbor != null) frame.hasChunkSlice = true
                chunks.add(item)
            }
            is CborTextString -> {
                if (item.chunked) {
                    fail("Nested indefinite-length text string chunk is not allowed", frame.lastChunkOffset)
                }
                if (frame.byteChunks != null) {
                    fail("Mixed chunk types in indefinite string: expected byte string, got text string", frame.lastChunkOffset)
                }
                val chunks = frame.textChunks ?: ArrayList<CborTextString>().also { frame.textChunks = it }
                frame.totalBytes += item.longByteBuffer.limit
                if (frame.totalBytes > maxStringBytes) {
                    fail("Indefinite text string total length exceeds maxStringBytes ($maxStringBytes)", frame.lastChunkOffset)
                }
                if (item.cbor != null) frame.hasChunkSlice = true
                chunks.add(item)
            }
            else ->
                fail(
                    "Indefinite string chunks must be definite byte or text strings, got ${item.majorType}",
                    frame.lastChunkOffset,
                )
        }
    }

    private fun buildChunkedStringItem(frame: DiagFrame.ChunkedString): CborDataItem {
        val byteChunks = frame.byteChunks
        if (byteChunks != null) {
            if (!frame.hasChunkSlice) {
                return CborByteString(tag = frame.tag, chunked = true, chunks = byteChunks)
            }
            val out = ByteArrayOutputStream()
            out.write(0x5f)
            for (chunk in byteChunks) {
                writeConfiguredItem(out, chunk, CborEncoderConfig.DEFAULT)
            }
            out.write(0xff)
            return CborByteString.trusted(
                tag = frame.tag,
                cbor = MemorySegment.ofArray(out.toByteArray()),
                chunked = true,
                chunks = byteChunks,
            )
        }
        val textChunks = frame.textChunks!!
        if (!frame.hasChunkSlice) {
            return CborTextString(tag = frame.tag, chunked = true, chunks = textChunks)
        }
        val out = ByteArrayOutputStream()
        out.write(0x7f)
        for (chunk in textChunks) {
            writeConfiguredItem(out, chunk, CborEncoderConfig.DEFAULT)
        }
        out.write(0xff)
        return CborTextString.trusted(
            tag = frame.tag,
            cbor = MemorySegment.ofArray(out.toByteArray()),
            chunked = true,
            chunks = textChunks,
        )
    }

    private fun buildArrayItem(
        items: MutableList<CborDataItem>,
        tag: CborTag?,
        chunked: Boolean,
        widthIndicator: Int,
        offset: Int,
    ): CborArray {
        if (chunked || widthIndicator < 0) {
            return CborArray(items = items, tag = tag, chunked = chunked)
        }
        val count = items.size.toULong()
        validateWidthFitsArgument(count, widthIndicator, "CBOR array length ${items.size}", offset)
        val out = ByteArrayOutputStream()
        writeHeaderWithIndicator(out, CborMajorType.ARRAY.value, widthIndicator, count)
        val encCfg =
            if (config.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.KEEP_ALL) {
                CborEncoderConfig.DEFAULT.copy(allowDuplicateMapKeys = true)
            } else {
                CborEncoderConfig.DEFAULT
            }
        for (child in items) {
            writeConfiguredItem(out, child, encCfg)
        }
        return CborArray.trusted(
            items = items,
            tag = tag,
            cbor = MemorySegment.ofArray(out.toByteArray()),
            chunked = false,
        )
    }

    private fun attachMapEntry(
        frame: DiagFrame.MapContainer,
        key: CborDataItem,
        value: CborDataItem,
    ) {
        when (config.duplicateMapKeyPolicy) {
            DuplicateMapKeyPolicy.REJECT -> {
                if (frame.entries.put(key, value) != null) {
                    fail("Duplicate map key ${previewCborItem(key)}", frame.keyOffset)
                }
            }
            DuplicateMapKeyPolicy.KEEP_FIRST -> {
                frame.entries.putIfAbsent(key, value)
            }
            DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST -> {
                frame.entries[key] = value
            }
            DuplicateMapKeyPolicy.KEEP_ALL -> {
                if (frame.entries.put(key, value) != null) {
                    frame.sawDuplicateKeys = true
                }
                frame.rawPairs!!.add(key to value)
            }
        }
    }

    private fun buildEmptyMapItem(
        tag: CborTag?,
        chunked: Boolean,
        widthIndicator: Int,
        offset: Int,
    ): CborMap {
        if (chunked || widthIndicator < 0) {
            return CborMap(LinkedHashMap(0), tag = tag, chunked = chunked)
        }
        validateWidthFitsArgument(0uL, widthIndicator, "CBOR map length 0", offset)
        val slice = encodeHeaderSlice(CborMajorType.MAP.value, widthIndicator, 0uL)
        return CborMap.trusted(
            items = LinkedHashMap(0),
            tag = tag,
            cbor = slice,
            chunked = false,
            rawEntryPairs = null,
        )
    }

    private fun buildMapItem(frame: DiagFrame.MapContainer): CborMap {
        val keepAllPairs =
            if (config.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.KEEP_ALL && frame.sawDuplicateKeys) {
                frame.rawPairs
            } else {
                null
            }
        if (frame.chunked || frame.widthIndicator < 0) {
            if (keepAllPairs != null) {
                return CborMap.fromEntries(keepAllPairs, tag = frame.tag, chunked = frame.chunked)
            }
            return CborMap(frame.entries, tag = frame.tag, chunked = frame.chunked)
        }

        val entryCount = (keepAllPairs?.size ?: frame.entries.size).toULong()
        validateWidthFitsArgument(entryCount, frame.widthIndicator, "CBOR map length $entryCount", frame.openOffset)
        val out = ByteArrayOutputStream()
        writeHeaderWithIndicator(out, CborMajorType.MAP.value, frame.widthIndicator, entryCount)
        val encCfg =
            if (config.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.KEEP_ALL) {
                CborEncoderConfig.DEFAULT.copy(allowDuplicateMapKeys = true)
            } else {
                CborEncoderConfig.DEFAULT
            }
        if (keepAllPairs != null) {
            for ((k, v) in keepAllPairs) {
                writeConfiguredItem(out, k, encCfg, inMapKey = true)
                writeConfiguredItem(out, v, encCfg, inMapKey = false)
            }
        } else {
            for ((k, v) in frame.entries) {
                writeConfiguredItem(out, k, encCfg, inMapKey = true)
                writeConfiguredItem(out, v, encCfg, inMapKey = false)
            }
        }
        return CborMap.trusted(
            items = frame.entries,
            tag = frame.tag,
            cbor = MemorySegment.ofArray(out.toByteArray()),
            chunked = false,
            rawEntryPairs = keepAllPairs,
        )
    }

    // --- Wire Header & Slice Encoding Helpers ---

    private fun validateWidthFitsArgument(
        arg: ULong,
        widthIndicator: Int,
        desc: String,
        offset: Int,
    ) {
        val fits =
            when (widthIndicator) {
                0 -> arg <= 0xffuL
                1 -> arg <= 0xffffuL
                2 -> arg <= 0xffffffffuL
                3 -> true
                else -> false
            }
        if (!fits) {
            fail("Encoding indicator '_$widthIndicator' is too narrow for $desc", offset)
        }
    }

    private fun encodeHeaderSlice(
        major: Int,
        widthIndicator: Int,
        arg: ULong,
    ): MemorySegment {
        val argBytes = 1 shl widthIndicator
        val bytes = ByteArray(1 + argBytes)
        bytes[0] = ((major shl 5) or (24 + widthIndicator)).toByte()
        writeBigEndianToArray(bytes, 1, arg, argBytes)
        return MemorySegment.ofArray(bytes)
    }

    private fun encodePayloadSlice(
        major: Int,
        widthIndicator: Int,
        payload: ByteArray,
    ): MemorySegment {
        val argBytes = 1 shl widthIndicator
        val bytes = ByteArray(1 + argBytes + payload.size)
        bytes[0] = ((major shl 5) or (24 + widthIndicator)).toByte()
        writeBigEndianToArray(bytes, 1, payload.size.toULong(), argBytes)
        payload.copyInto(bytes, destinationOffset = 1 + argBytes)
        return MemorySegment.ofArray(bytes)
    }

    private fun writeHeaderWithIndicator(
        out: ByteArrayOutputStream,
        major: Int,
        widthIndicator: Int,
        arg: ULong,
    ) {
        val argBytes = 1 shl widthIndicator
        out.write((major shl 5) or (24 + widthIndicator))
        for (shift in (argBytes - 1) * 8 downTo 0 step 8) {
            out.write(((arg shr shift) and 0xffuL).toInt())
        }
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

    // --- Error Reporting & Bounded Container Path ---

    private fun fail(
        reason: String,
        charOffset: Int,
        cause: Throwable? = null,
    ): Nothing {
        val path = buildContainerPath()
        throw CborException(
            message = "$reason at character offset $charOffset in $path",
            cause = cause,
            offset = charOffset.toLong(),
            containerPath = path,
        )
    }

    private fun buildContainerPath(): String {
        val containers = stack.filter { it !is DiagFrame.TagClose }
        if (containers.isEmpty()) return "$"
        val count = containers.size
        val sb = StringBuilder("$")
        if (count <= MAX_CONTAINER_PATH_DEPTH) {
            for (i in 0 until count) {
                appendFrameSegment(sb, containers[i])
                if (sb.length >= MAX_CONTAINER_PATH_CHARS) break
            }
        } else {
            val head = MAX_CONTAINER_PATH_DEPTH / 2
            val tail = MAX_CONTAINER_PATH_DEPTH - head
            for (i in 0 until head) {
                appendFrameSegment(sb, containers[i])
                if (sb.length >= MAX_CONTAINER_PATH_CHARS) break
            }
            if (sb.length < MAX_CONTAINER_PATH_CHARS) sb.append("...")
            for (i in count - tail until count) {
                if (sb.length >= MAX_CONTAINER_PATH_CHARS) break
                appendFrameSegment(sb, containers[i])
            }
        }
        if (sb.length > MAX_CONTAINER_PATH_CHARS) {
            sb.setLength(MAX_CONTAINER_PATH_CHARS - 3)
            sb.append("...")
        }
        return sb.toString()
    }

    private fun appendFrameSegment(
        sb: StringBuilder,
        frame: DiagFrame,
    ) {
        when (frame) {
            is DiagFrame.ArrayContainer -> sb.append('[').append(frame.items.size).append(']')
            is DiagFrame.MapContainer -> {
                if (!frame.hasPendingKey) {
                    sb.append("[key ").append(frame.completedPairs).append(']')
                } else {
                    val key = frame.pendingKey!!
                    val ident = (key as? CborTextString)?.let(::simpleIdentifierOrNull)
                    if (ident != null) {
                        sb.append('.').append(ident)
                    } else if (key is CborInteger && key.tag == null) {
                        sb.append('[').append(key.toDecimalString()).append(']')
                    } else {
                        sb.append('[').append(previewCborItem(key, 32)).append(']')
                    }
                }
            }
            is DiagFrame.ChunkedString -> sb.append("[chunk ").append(frame.chunkCount).append(']')
            is DiagFrame.EmbeddedCbor -> sb.append("[embedded ").append(frame.itemCount).append(']')
            is DiagFrame.TagClose -> {}
        }
    }

    companion object {
        private const val BARE_INDEFINITE_INDICATOR = -2

        private fun isWhitespaceChar(ch: Char): Boolean = ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n'

        private fun isAsciiAlnum(ch: Char): Boolean = ch in '0'..'9' || ch in 'a'..'z' || ch in 'A'..'Z'

        private fun isHexDigit(ch: Char): Boolean = ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'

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
}
