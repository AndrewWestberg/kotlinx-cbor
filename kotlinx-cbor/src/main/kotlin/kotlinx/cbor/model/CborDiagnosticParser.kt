package kotlinx.cbor.model

import kotlinx.cbor.CborDecoderConfig
import kotlinx.cbor.CborDirectEncoder
import kotlinx.cbor.CborException
import kotlinx.cbor.DuplicateMapKeyPolicy
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.canonical.CanonicalKeyCompare
import kotlinx.cbor.doubleToHalfBits
import kotlinx.cbor.floatBitsPreservingNaN
import kotlinx.cbor.halfBitsToDouble
import kotlinx.cbor.shortestFloatByteWidth
import kotlinx.cbor.singleBitsToDoublePreservingNaN
import java.io.ByteArrayOutputStream
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.math.BigInteger
import java.nio.charset.CharacterCodingException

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
        val tracksOuterMapKey: Boolean,
    ) : DiagFrame {
        val entries = LinkedHashMap<CborDataItem, CborDataItem>()
        val rawPairs: ArrayList<Pair<CborDataItem, CborDataItem>>? = if (keepAll) ArrayList() else null
        var sawDuplicateKeys: Boolean = false
        var pendingKey: CborDataItem? = null
        var hasPendingKey: Boolean = false
        var prevKey: CborDataItem? = null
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
        var chunkCount: Long = 0L
        var totalBytes: Long = 0L
    }

    class ConcatString(
        val parenthesized: Boolean,
        val tag: CborTag?,
        val openOffset: Int,
        var lastPartOffset: Int,
    ) : DiagFrame {
        val byteOut: ByteArrayOutputStream = ByteArrayOutputStream(32)
        var hasTextFragment: Boolean = false
        var partCount: Long = 0L
        var totalBytes: Long = 0L
    }

    class EmbeddedCbor(
        val tag: CborTag?,
        val openOffset: Int,
        val slotStart: Int,
        val headerSlotStart: Int,
        val payloadStart: Int,
        val tagFrameCount: Int,
    ) : DiagFrame {
        var itemCount: Long = 0L
    }
}

private class EmbeddedByteSpool {
    var buf: ByteArray = ByteArray(256)
    var seg: MemorySegment = MemorySegment.ofArray(buf)
    var writePos: Int = 0

    fun ensureAdditional(
        extra: Long,
        onOverflow: () -> Nothing,
    ) {
        if (extra < 0L || writePos.toLong() + extra > Int.MAX_VALUE.toLong()) {
            onOverflow()
        }
        val needed = writePos + extra.toInt()
        if (needed > buf.size) {
            var newCap = buf.size
            while (newCap < needed) {
                val doubled = newCap shl 1
                newCap = if (doubled > 0) doubled else needed
            }
            buf = buf.copyOf(newCap)
            seg = MemorySegment.ofArray(buf)
        }
    }
}

private class KeepAllSliceBuffer {
    var buf: ByteArray = ByteArray(512)
    var seg: MemorySegment = MemorySegment.ofArray(buf)
    var slabCommitted: Int = 0
    var activeMap: CborMap? = null
    var activeLeft: Int = 0
    var activeRight: Int = 0
    val pivotOffsetOut: LongArray = LongArray(1)
}

private class CborDiagnosticParser(
    private val input: String,
    private val config: CborDecoderConfig,
) {
    private val len: Int = input.length
    private var pos: Int = 0
    private val cursor = IntArray(1)
    private val stack = ArrayDeque<DiagFrame>()
    private var activeDepth: Long = 0L
    private var embeddedDepth: Int = 0
    private var activeMapKeyDepth: Int = 0

    private var directEncoderCtx: Any? = null
    private var embeddedSpool: EmbeddedByteSpool? = null
    private var keepAllBuffer: KeepAllSliceBuffer? = null

    private val maxDepth: Long = config.maxNestingDepth.toLong()
    private val maxCollectionLength: Long = config.streamConstraints.maxCollectionLength
    private val maxStringBytes: Long = config.streamConstraints.maxStringBytes
    private val maxChunks: Long = config.streamConstraints.maxChunks

    private fun acquireEncoderCtx(): Any =
        directEncoderCtx ?: CborDirectEncoder.createDiagnosticContext().also { directEncoderCtx = it }

    private fun acquireEmbeddedSpool(): EmbeddedByteSpool =
        embeddedSpool ?: EmbeddedByteSpool().also { embeddedSpool = it }

    private fun acquireKeepAllBuffer(): KeepAllSliceBuffer =
        keepAllBuffer ?: KeepAllSliceBuffer().also { keepAllBuffer = it }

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
            val itemOffset = pos
            if (results.size.toLong() + 1L > maxCollectionLength) {
                fail("CBOR diagnostic sequence length exceeds maxCollectionLength ($maxCollectionLength)", itemOffset)
            }
            val item = parseNextRootItem()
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

    private fun parseNextRootItem(): CborDataItem {
        var pendingTag: CborTag? = null
        var completed: CborDataItem? = null
        var completedOffset: Int = pos
        var completedIsStringFragment: Boolean = false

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
                                requireContainerHeaderDelimiter(openOffset, "array")
                            } else {
                                if (!config.allowIndefiniteLength) {
                                    fail("Indefinite-length arrays are disabled by CborDecoderConfig", openOffset)
                                }
                                chunked = true
                                requireContainerHeaderDelimiter(openOffset, "array")
                            }
                        }
                        skipWhitespaceAndComments()
                        if (pos < len && input[pos] == ']') {
                            pos++
                            rejectTrailingIndicator(pos, "']'")
                            activeDepth--
                            completed = buildArrayItem(ArrayList(0), itemTag, chunked, widthInd, openOffset)
                            completedOffset = openOffset
                            completedIsStringFragment = false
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
                                requireContainerHeaderDelimiter(openOffset, "map")
                            } else {
                                if (!config.allowIndefiniteLength) {
                                    fail("Indefinite-length maps are disabled by CborDecoderConfig", openOffset)
                                }
                                chunked = true
                                requireContainerHeaderDelimiter(openOffset, "map")
                            }
                        }
                        skipWhitespaceAndComments()
                        if (pos < len && input[pos] == '}') {
                            pos++
                            rejectTrailingIndicator(pos, "'}'")
                            activeDepth--
                            completed = buildEmptyMapItem(itemTag, chunked, widthInd, openOffset)
                            completedOffset = openOffset
                            completedIsStringFragment = false
                        } else {
                            val tracksOuterKey = embeddedDepth == 0
                            if (tracksOuterKey) {
                                activeMapKeyDepth++
                            }
                            val mapFrame =
                                DiagFrame.MapContainer(
                                    tag = itemTag,
                                    chunked = chunked,
                                    widthIndicator = widthInd,
                                    openOffset = openOffset,
                                    keepAll = config.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.KEEP_ALL,
                                    tracksOuterMapKey = tracksOuterKey,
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
                            completedOffset = openOffset
                            completedIsStringFragment = true
                        } else {
                            openEmbeddedCborFrame(itemTag, openOffset)
                        }
                    }

                    '(' -> {
                        val openOffset = pos
                        if (pos + 1 < len && input[pos + 1] == '_') {
                            if (!config.allowIndefiniteLength) {
                                fail("Indefinite-length strings are disabled by CborDecoderConfig", openOffset)
                            }
                            pos += 2 // "(_"
                            requireContainerHeaderDelimiter(openOffset, "indefinite string")
                            skipWhitespaceAndComments()
                            if (pos < len && input[pos] == ')') {
                                fail("Empty indefinite chunked string '(_ )' is invalid; use ''_ or \"\"_", openOffset)
                            }
                            val itemTag = pendingTag
                            pendingTag = null
                            enterNesting(openOffset, "indefinite string")
                            stack.addLast(DiagFrame.ChunkedString(itemTag, openOffset, pos))
                        } else {
                            val itemTag = pendingTag
                            pendingTag = null
                            enterNesting(openOffset, "concatenated string")
                            pos++ // '('
                            skipWhitespaceAndComments()
                            if (pos >= len) {
                                fail("Unclosed parenthesized string concatenation starting at offset $openOffset", pos)
                            }
                            if (input[pos] == ')') {
                                fail("Empty parenthesized string concatenation '()' is invalid", openOffset)
                            }
                            stack.addLast(
                                DiagFrame.ConcatString(
                                    parenthesized = true,
                                    tag = itemTag,
                                    openOffset = openOffset,
                                    lastPartOffset = pos,
                                ),
                            )
                        }
                    }

                    '"' -> {
                        val startOffset = pos
                        val itemTag = pendingTag
                        pendingTag = null
                        val parsedText = parseTextString(itemTag)
                        completed = parsedText
                        completedOffset = startOffset
                        completedIsStringFragment = !parsedText.chunked
                    }

                    '\'' -> {
                        val startOffset = pos
                        val itemTag = pendingTag
                        pendingTag = null
                        val parsedBytes = parseSingleQuotedByteString(itemTag)
                        completed = parsedBytes
                        completedOffset = startOffset
                        completedIsStringFragment = !parsedBytes.chunked
                    }

                    ')' -> {
                        if (pendingTag != null) {
                            fail("Empty CBOR tag body before ')'", pos)
                        }
                        fail("Unexpected ')'", pos)
                    }

                    else -> {
                        val appPrefixEnd = scanAppPrefixEndAtPos()
                        if (appPrefixEnd > pos) {
                            val startOffset = pos
                            val prefix = input.substring(startOffset, appPrefixEnd)
                            val itemTag = pendingTag
                            pendingTag = null
                            when (prefix) {
                                "h", "H" -> {
                                    completed = parseHexByteString(itemTag)
                                    completedIsStringFragment = true
                                }
                                "h32", "H32" -> {
                                    completed = parseBase32ByteString(itemTag, extendedHex = true)
                                    completedIsStringFragment = true
                                }
                                "b64", "B64" -> {
                                    completed = parseBase64ByteString(itemTag)
                                    completedIsStringFragment = true
                                }
                                "b32", "B32" -> {
                                    completed = parseBase32ByteString(itemTag, extendedHex = false)
                                    completedIsStringFragment = true
                                }
                                "float" -> {
                                    completed = parseFloatHexLiteral(itemTag)
                                    completedIsStringFragment = false
                                }
                                "dt" -> {
                                    completed = parseDateTimeLiteral(itemTag, tagged = false)
                                    completedIsStringFragment = false
                                }
                                "DT" -> {
                                    completed = parseDateTimeLiteral(itemTag, tagged = true)
                                    completedIsStringFragment = false
                                }
                                "ip" -> {
                                    completed = parseIpLiteral(itemTag, tagged = false)
                                    completedIsStringFragment = false
                                }
                                "IP" -> {
                                    completed = parseIpLiteral(itemTag, tagged = true)
                                    completedIsStringFragment = false
                                }
                                else -> fail("Unknown EDN application-oriented literal prefix '$prefix''", startOffset)
                            }
                            completedOffset = startOffset
                        } else if (ch == '-' || ch == '+' || ch in '0'..'9' || ch in 'a'..'z' || ch in 'A'..'Z') {
                            val tokenOffset = pos
                            val keywordOrFloat = tryParseKeywordOrSpecialFloat(pendingTag)
                            if (keywordOrFloat != null) {
                                pendingTag = null
                                completed = keywordOrFloat
                                completedOffset = tokenOffset
                                completedIsStringFragment = false
                            } else if (ch in 'a'..'z' || ch in 'A'..'Z') {
                                fail("Unexpected token starting with '$ch'", tokenOffset)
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
                                    completedOffset = tokenOffset
                                    completedIsStringFragment = false
                                }
                            }
                        } else {
                            fail("Unexpected character '${previewChar(ch)}'", pos)
                        }
                    }
                }
                continue
            }

            // AFTER_VALUE: handle adjacent / '+' string concatenation, unwind enclosing TagClose frames, then deliver item.
            var item: CborDataItem = completed
            var itemOffset: Int = completedOffset
            var isStringFragment: Boolean = completedIsStringFragment
            var closedTag = false
            completed = null
            completedIsStringFragment = false

            while (true) {
                if (!closedTag && isStringFragment && stack.lastOrNull() !is DiagFrame.ConcatString && canContinueAdjacentConcat()) {
                    pushAdjacentConcatFrame(item, itemOffset)
                    break
                }

                while (stack.lastOrNull() is DiagFrame.TagClose) {
                    val tagFrame = stack.removeLast() as DiagFrame.TagClose
                    skipWhitespaceAndComments()
                    if (pos >= len || input[pos] != ')') {
                        fail("Expected ')' to close CBOR tag", pos)
                    }
                    pos++ // ')'
                    rejectTrailingIndicator(pos, "')'")
                    activeDepth--
                    itemOffset = tagFrame.openOffset
                    isStringFragment = false
                    closedTag = true
                }

                if (embeddedDepth == 0 && item.tag != null) {
                    validateCompletedTaggedItemIfNeeded(item, itemOffset)
                }

                if (stack.isEmpty()) {
                    return item
                }

                when (val top = stack.last()) {
                    is DiagFrame.TagClose -> error("Unreachable: TagClose frames already unwound")

                    is DiagFrame.ConcatString -> {
                        if (!isStringFragment) {
                            fail(
                                "Concatenated string fragments must be definite byte or text strings, got ${item.majorType}",
                                top.lastPartOffset,
                            )
                        }
                        attachConcatFragment(top, item)
                        if (top.parenthesized) {
                            skipWhitespaceAndComments()
                            if (pos >= len) {
                                fail("Unclosed parenthesized string concatenation starting at offset ${top.openOffset}", pos)
                            }
                            if (input[pos] == ',') {
                                fail(
                                    "Unexpected ',' in parenthesized string concatenation; separate fragments with whitespace or '+'",
                                    pos,
                                )
                            }
                            if (input[pos] == ')') {
                                pos++
                                stack.removeLast()
                                activeDepth--
                                val widthInd = parseOptionalWidthIndicator(allowBareIndefinite = false)
                                item = buildConcatStringItem(top, widthInd)
                                itemOffset = top.openOffset
                                isStringFragment = true
                            } else {
                                if (input[pos] == '+' && !matchesPlusInfinityAtPos()) {
                                    val plusOffset = pos
                                    pos++ // '+'
                                    skipWhitespaceAndComments()
                                    if (pos >= len || !startsDefiniteAnyStringFragmentAtPos()) {
                                        fail(
                                            "Expected definite text or byte string fragment after '+' in string concatenation",
                                            plusOffset,
                                        )
                                    }
                                }
                                top.lastPartOffset = pos
                                break
                            }
                        } else {
                            if (canContinueAdjacentConcat()) {
                                top.lastPartOffset = pos
                                break
                            }
                            stack.removeLast()
                            item = buildConcatStringItem(top, widthIndicator = -1)
                            itemOffset = top.openOffset
                            isStringFragment = true
                        }
                    }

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
                            itemOffset = top.openOffset
                            isStringFragment = false
                        } else {
                            fail("Expected ',' or ']' in array", pos)
                        }
                    }

                    is DiagFrame.MapContainer -> {
                        if (!top.hasPendingKey) {
                            top.pendingKey = item
                            top.hasPendingKey = true
                            if (top.tracksOuterMapKey) {
                                activeMapKeyDepth--
                            }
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
                                if (top.tracksOuterMapKey) {
                                    activeMapKeyDepth++
                                }
                                top.keyOffset = pos
                                break
                            } else if (pos < len && input[pos] == '}') {
                                pos++
                                rejectTrailingIndicator(pos, "'}'")
                                stack.removeLast()
                                activeDepth--
                                item = buildMapItem(top)
                                itemOffset = top.openOffset
                                isStringFragment = false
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
                            itemOffset = top.openOffset
                            isStringFragment = false
                        } else {
                            fail("Expected ',' or ')' in indefinite string", pos)
                        }
                    }

                    is DiagFrame.EmbeddedCbor -> {
                        appendItemToEmbeddedSpool(top, item)
                        val finishedEmbedded = advanceOrCloseEmbeddedFrames(top)
                        if (finishedEmbedded == null) {
                            break
                        }
                        item = finishedEmbedded.first
                        itemOffset = finishedEmbedded.second
                        isStringFragment = true
                        closedTag = false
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
        containerKind: String,
    ) {
        if (pos >= len) {
            fail("Unclosed $containerKind starting at offset $openOffset", pos)
        }
        val next = input[pos]
        if (isAsciiAlnum(next) || next == '_') {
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
                return buildFloatItem(Double.POSITIVE_INFINITY, widthInd, tag, start)
            }
            matchFloatSpecial("+Infinity") -> {
                val widthInd = parseOptionalFloatWidthIndicator(start)
                return buildFloatItem(Double.POSITIVE_INFINITY, widthInd, tag, start)
            }
            matchFloatSpecial("-Infinity") -> {
                val widthInd = parseOptionalFloatWidthIndicator(start)
                return buildFloatItem(Double.NEGATIVE_INFINITY, widthInd, tag, start)
            }
            matchFloatSpecial("NaN") -> {
                val widthInd = parseOptionalFloatWidthIndicator(start)
                return buildFloatItem(Double.NaN, widthInd, tag, start)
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
        validatePreferredWidthIfNeeded(ulongValue, widthIndicator, "CBOR tag $ulongValue", offset)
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
            val parsedFloat =
                CborDiagnosticLiterals.parseFiniteFloat(
                    token = token,
                    radix = num.radix,
                    widthIndicator = num.widthIndicator,
                    tag = tag,
                    offset = offset,
                    fail = ::fail,
                )
            return validateFloatItemIfNeeded(parsedFloat, offset)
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
        validatePreferredWidthIfNeeded(ulongArg, widthIndicator, "CBOR integer wire argument $ulongArg", offset)
        val slice = encodeHeaderSlice(majorType.value, widthIndicator, ulongArg)
        return CborInteger.trusted(ulongArg, majorType, tag, slice)
    }

    private fun buildFloatItem(
        value: Double,
        widthIndicator: Int,
        tag: CborTag?,
        offset: Int,
    ): CborFloat {
        val built =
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
        return validateFloatItemIfNeeded(built, offset)
    }

    // --- Text Strings & Byte Strings ---

    private fun parseTextString(tag: CborTag?): CborTextString {
        val startOffset = pos
        cursor[0] = pos
        val text = CborDiagnosticLiterals.parseQuotedUtf8Text(input, '"', cursor, ::fail)
        pos = cursor[0]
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
        val utf8Len = utf8Bytes.size.toULong()
        validateWidthFitsArgument(utf8Len, indicator, "text string UTF-8 length ${utf8Bytes.size}", startOffset)
        validatePreferredWidthIfNeeded(utf8Len, indicator, "text string UTF-8 length ${utf8Bytes.size}", startOffset)
        val slice = encodePayloadSlice(CborMajorType.TEXT_STRING.value, indicator, utf8Bytes)
        return CborTextString.trusted(tag = tag, cbor = slice)
    }

    private fun parseSingleQuotedByteString(tag: CborTag?): CborByteString {
        val startOffset = pos
        cursor[0] = pos
        val text = CborDiagnosticLiterals.parseQuotedUtf8Text(input, '\'', cursor, ::fail)
        pos = cursor[0]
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
        cursor[0] = pos
        val decoded = CborDiagnosticLiterals.decodeHexByteString(input, cursor, maxStringBytes, ::fail)
        pos = cursor[0]
        val widthInd = parseOptionalWidthIndicator(allowBareIndefinite = false)
        return buildDefiniteByteString(decoded, tag, widthInd, startOffset)
    }

    private fun parseBase64ByteString(tag: CborTag?): CborByteString {
        val startOffset = pos
        cursor[0] = pos
        val decoded = CborDiagnosticLiterals.decodeBase64ByteString(input, cursor, maxStringBytes, ::fail)
        pos = cursor[0]
        val widthInd = parseOptionalWidthIndicator(allowBareIndefinite = false)
        return buildDefiniteByteString(decoded, tag, widthInd, startOffset)
    }

    private fun parseBase32ByteString(
        tag: CborTag?,
        extendedHex: Boolean,
    ): CborByteString {
        val startOffset = pos
        cursor[0] = pos
        val decoded = CborDiagnosticLiterals.decodeBase32ByteString(input, cursor, extendedHex, maxStringBytes, ::fail)
        pos = cursor[0]
        val widthInd = parseOptionalWidthIndicator(allowBareIndefinite = false)
        return buildDefiniteByteString(decoded, tag, widthInd, startOffset)
    }

    private fun parseFloatHexLiteral(tag: CborTag?): CborFloat {
        val startOffset = pos
        cursor[0] = pos
        val parsed = CborDiagnosticLiterals.decodeFloatHexLiteral(input, cursor, tag, ::fail)
        pos = cursor[0]
        rejectTrailingIndicator(pos, "float'...' literal")
        return validateFloatItemIfNeeded(parsed, startOffset)
    }

    private fun parseDateTimeLiteral(
        tag: CborTag?,
        tagged: Boolean,
    ): CborDataItem {
        val startOffset = pos
        cursor[0] = pos
        val parsed = CborDiagnosticLiterals.parseDateTimeLiteral(input, cursor, tagged, tag, ::fail)
        pos = cursor[0]
        rejectTrailingIndicator(pos, if (tagged) "DT'...' literal" else "dt'...' literal")
        if (parsed is CborFloat) {
            validateFloatItemIfNeeded(parsed, startOffset)
        }
        return parsed
    }

    private fun parseIpLiteral(
        tag: CborTag?,
        tagged: Boolean,
    ): CborDataItem {
        val startOffset = pos
        cursor[0] = pos
        val parsed = CborDiagnosticLiterals.parseIpLiteral(input, cursor, tagged, tag, ::fail)
        pos = cursor[0]
        rejectTrailingIndicator(pos, if (tagged) "IP'...' literal" else "ip'...' literal")
        if (parsed is CborByteString && parsed.byteLength > maxStringBytes) {
            fail("IP byte string length (${parsed.byteLength}) exceeds maxStringBytes ($maxStringBytes)", startOffset)
        }
        return parsed
    }

    private fun scanAppPrefixEndAtPos(): Int {
        if (pos >= len) return -1
        val first = input[pos]
        if (first !in 'a'..'z' && first !in 'A'..'Z') return -1
        var scan = pos + 1
        while (scan < len && isAsciiAlnum(input[scan])) {
            scan++
        }
        return if (scan < len && input[scan] == '\'') scan else -1
    }

    private fun matchesPlusInfinityAtPos(): Boolean {
        val word = "+Infinity"
        val end = pos + word.length
        if (end > len || !input.regionMatches(pos, word, 0, word.length, ignoreCase = false)) {
            return false
        }
        if (end < len) {
            val next = input[end]
            if (isAsciiAlnum(next) || next == '.') return false
        }
        return true
    }

    private fun canContinueAdjacentConcat(): Boolean {
        skipWhitespaceAndComments()
        if (pos >= len) return false
        if (input[pos] == '+' && !matchesPlusInfinityAtPos()) {
            val plusOffset = pos
            pos++ // '+'
            skipWhitespaceAndComments()
            if (pos >= len || !startsDefiniteAnyStringFragmentAtPos()) {
                fail("Expected definite text or byte string fragment after '+' in string concatenation", plusOffset)
            }
            return true
        }
        return startsDefiniteAnyStringFragmentAtPos()
    }

    private fun startsDefiniteAnyStringFragmentAtPos(): Boolean =
        startsDefiniteTextFragmentAtPos() || startsDefiniteByteFragmentAtPos()

    private fun startsDefiniteTextFragmentAtPos(): Boolean {
        val ch = input[pos]
        if (ch == '"') {
            return !(
                pos + 2 < len &&
                    input[pos + 1] == '"' &&
                    input[pos + 2] == '_' &&
                    (pos + 3 >= len || input[pos + 3] !in '0'..'3')
            )
        }
        return ch == '(' && (pos + 1 >= len || input[pos + 1] != '_')
    }

    private fun startsDefiniteByteFragmentAtPos(): Boolean =
        when (input[pos]) {
            '\'' ->
                !(
                    pos + 2 < len &&
                        input[pos + 1] == '\'' &&
                        input[pos + 2] == '_' &&
                        (pos + 3 >= len || input[pos + 3] !in '0'..'3')
                )
            'h', 'H' ->
                (pos + 1 < len && input[pos + 1] == '\'') ||
                    (pos + 3 < len && input[pos + 1] == '3' && input[pos + 2] == '2' && input[pos + 3] == '\'')
            'b', 'B' ->
                pos + 3 < len &&
                    ((input[pos + 1] == '6' && input[pos + 2] == '4') || (input[pos + 1] == '3' && input[pos + 2] == '2')) &&
                    input[pos + 3] == '\''
            '<' -> pos + 1 < len && input[pos + 1] == '<'
            '(' -> pos + 1 >= len || input[pos + 1] != '_'
            else -> false
        }

    private fun pushAdjacentConcatFrame(
        firstItem: CborDataItem,
        firstOffset: Int,
    ) {
        val frame =
            DiagFrame.ConcatString(
                parenthesized = false,
                tag = firstItem.tag,
                openOffset = firstOffset,
                lastPartOffset = firstOffset,
            )
        attachConcatFragment(frame, firstItem, allowInitialTag = true)
        frame.lastPartOffset = pos
        stack.addLast(frame)
    }

    private fun attachConcatFragment(
        frame: DiagFrame.ConcatString,
        item: CborDataItem,
        allowInitialTag: Boolean = false,
    ) {
        if (!allowInitialTag && item.tag != null) {
            fail("Concatenated string fragments must be untagged", frame.lastPartOffset)
        }
        if (item.hasRawWire) {
            fail("Encoding width indicator is not permitted on concatenated string fragment", frame.lastPartOffset)
        }
        if (frame.partCount + 1L > maxChunks) {
            fail("Concatenated string fragment count exceeds maxChunks ($maxChunks)", frame.lastPartOffset)
        }
        frame.partCount++
        when (item) {
            is CborByteString -> {
                if (item.chunked) {
                    fail("Indefinite-length byte string is not allowed in definite string concatenation", frame.lastPartOffset)
                }
                val bytes = item.toByteArray()
                if (bytes.size.toLong() > maxStringBytes - frame.totalBytes) {
                    fail("Concatenated string total length exceeds maxStringBytes ($maxStringBytes)", frame.lastPartOffset)
                }
                frame.totalBytes += bytes.size.toLong()
                frame.byteOut.write(bytes)
            }
            is CborTextString -> {
                if (item.chunked) {
                    fail("Indefinite-length text string is not allowed in definite string concatenation", frame.lastPartOffset)
                }
                val utf8Bytes = encodeStrictUtf8(item.value, frame.lastPartOffset)
                if (utf8Bytes.size.toLong() > maxStringBytes - frame.totalBytes) {
                    fail("Concatenated text string UTF-8 length exceeds maxStringBytes ($maxStringBytes)", frame.lastPartOffset)
                }
                frame.totalBytes += utf8Bytes.size.toLong()
                frame.hasTextFragment = true
                frame.byteOut.write(utf8Bytes)
            }
            else ->
                fail(
                    "Concatenated string fragments must be definite byte or text strings, got ${item.majorType}",
                    frame.lastPartOffset,
                )
        }
    }

    private fun buildConcatStringItem(
        frame: DiagFrame.ConcatString,
        widthIndicator: Int,
    ): CborDataItem {
        val bytes = frame.byteOut.toByteArray()
        if (!frame.hasTextFragment) {
            return buildDefiniteByteString(bytes, frame.tag, widthIndicator, frame.openOffset)
        }
        val text =
            try {
                bytes.decodeToString(throwOnInvalidSequence = true)
            } catch (e: CharacterCodingException) {
                fail("Invalid UTF-8 byte sequence in concatenated text string", frame.openOffset, e)
            }
        if (widthIndicator < 0) {
            return CborTextString(text, tag = frame.tag)
        }
        val utf8Len = bytes.size.toULong()
        validateWidthFitsArgument(
            utf8Len,
            widthIndicator,
            "text string UTF-8 length ${bytes.size}",
            frame.openOffset,
        )
        validatePreferredWidthIfNeeded(
            utf8Len,
            widthIndicator,
            "text string UTF-8 length ${bytes.size}",
            frame.openOffset,
        )
        val slice = encodePayloadSlice(CborMajorType.TEXT_STRING.value, widthIndicator, bytes)
        return CborTextString.trusted(tag = frame.tag, cbor = slice, value = text)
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
            return CborByteString.fromOwnedBuffer(LongByteBuffer.wrap(bytes), tag = tag)
        }
        val byteLen = bytes.size.toULong()
        validateWidthFitsArgument(byteLen, widthIndicator, "byte string length ${bytes.size}", offset)
        validatePreferredWidthIfNeeded(byteLen, widthIndicator, "byte string length ${bytes.size}", offset)
        val slice = encodePayloadSlice(CborMajorType.BYTE_STRING.value, widthIndicator, bytes)
        return CborByteString.trusted(tag = tag, cbor = slice)
    }

    // --- Embedded CBOR Spool Helpers ---

    private fun openEmbeddedCborFrame(
        itemTag: CborTag?,
        openOffset: Int,
    ) {
        val spool = acquireEmbeddedSpool()
        if (embeddedDepth == 0) {
            spool.writePos = 0
        }
        var tagCount = 0
        var t = itemTag
        while (t != null) {
            tagCount++
            t = t.tag
        }
        val parentIdx = stack.size - 1 - tagCount
        val parentFrame = if (parentIdx >= 0) stack[parentIdx] else null
        if (parentFrame is DiagFrame.EmbeddedCbor) {
            if (parentFrame.itemCount + 1L > maxCollectionLength) {
                fail("Embedded CBOR item count exceeds maxCollectionLength ($maxCollectionLength)", parentFrame.openOffset)
            }
            val slotStart = spool.writePos
            val tagBytes = CborDirectEncoder.computeDiagnosticTagChainLength(itemTag)
            spool.ensureAdditional(tagBytes + 9L) {
                fail("Embedded CBOR byte string exceeds JVM ByteArray limit", openOffset)
            }
            val hdrSlot =
                CborDirectEncoder.writeDiagnosticTagChainToSegment(
                    acquireEncoderCtx(),
                    itemTag,
                    spool.seg,
                    slotStart.toLong(),
                ).toInt()
            val payloadStart = hdrSlot + 9
            spool.writePos = payloadStart
            embeddedDepth++
            stack.addLast(
                DiagFrame.EmbeddedCbor(
                    tag = itemTag,
                    openOffset = openOffset,
                    slotStart = slotStart,
                    headerSlotStart = hdrSlot,
                    payloadStart = payloadStart,
                    tagFrameCount = tagCount,
                ),
            )
        } else {
            val payloadStart = spool.writePos
            embeddedDepth++
            stack.addLast(
                DiagFrame.EmbeddedCbor(
                    tag = itemTag,
                    openOffset = openOffset,
                    slotStart = -1,
                    headerSlotStart = -1,
                    payloadStart = payloadStart,
                    tagFrameCount = tagCount,
                ),
            )
        }
    }

    private fun appendItemToEmbeddedSpool(
        top: DiagFrame.EmbeddedCbor,
        item: CborDataItem,
    ) {
        if (top.itemCount + 1L > maxCollectionLength) {
            fail("Embedded CBOR item count exceeds maxCollectionLength ($maxCollectionLength)", top.openOffset)
        }
        val spool = embeddedSpool!!
        val ctx = acquireEncoderCtx()
        val itemLen = CborDirectEncoder.computeDiagnosticItemLength(ctx, item)
        val curPayloadLen = (spool.writePos - top.payloadStart).toLong()
        if (itemLen > maxStringBytes - curPayloadLen) {
            fail("Embedded CBOR byte string exceeds maxStringBytes ($maxStringBytes)", top.openOffset)
        }
        spool.ensureAdditional(itemLen) {
            fail("Embedded CBOR byte string exceeds JVM ByteArray limit", top.openOffset)
        }
        spool.writePos =
            CborDirectEncoder.writeDiagnosticItemToSegment(
                ctx,
                item,
                spool.seg,
                spool.writePos.toLong(),
            ).toInt()
        top.itemCount++
    }

    private fun advanceOrCloseEmbeddedFrames(initialTop: DiagFrame.EmbeddedCbor): Pair<CborByteString, Int>? {
        var cur = initialTop
        while (true) {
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
                return null
            }
            if (pos + 1 >= len || input[pos] != '>' || input[pos + 1] != '>') {
                fail("Expected ',' or '>>' in embedded CBOR byte string", pos)
            }
            pos += 2
            stack.removeLast()
            activeDepth--
            embeddedDepth--

            val spool = embeddedSpool!!
            val payloadLen = spool.writePos - cur.payloadStart
            if (payloadLen.toLong() > maxStringBytes) {
                fail("Embedded CBOR byte string exceeds maxStringBytes ($maxStringBytes)", cur.openOffset)
            }
            val widthInd = parseOptionalWidthIndicator(allowBareIndefinite = false)
            if (widthInd >= 0) {
                validateWidthFitsArgument(payloadLen.toULong(), widthInd, "byte string length $payloadLen", cur.openOffset)
            }

            if (cur.slotStart >= 0) {
                skipWhitespaceAndComments()
                val willConcat =
                    pos < len &&
                        ((input[pos] == '+' && !matchesPlusInfinityAtPos()) || startsDefiniteAnyStringFragmentAtPos())
                if (!willConcat) {
                    repeat(cur.tagFrameCount) {
                        val tagFrame = stack.removeLast() as DiagFrame.TagClose
                        skipWhitespaceAndComments()
                        if (pos >= len || input[pos] != ')') {
                            fail("Expected ')' to close CBOR tag", pos)
                        }
                        pos++ // ')'
                        rejectTrailingIndicator(pos, "')'")
                        activeDepth--
                    }
                    val payloadDest =
                        CborDirectEncoder.writeDiagnosticDefiniteHeaderToSegment(
                            spool.seg,
                            cur.headerSlotStart.toLong(),
                            CborMajorType.BYTE_STRING.value,
                            payloadLen.toULong(),
                            widthInd.toByte(),
                        ).toInt()
                    if (payloadDest != cur.payloadStart && payloadLen > 0) {
                        System.arraycopy(spool.buf, cur.payloadStart, spool.buf, payloadDest, payloadLen)
                    }
                    spool.writePos = payloadDest + payloadLen

                    val parent = stack.last() as DiagFrame.EmbeddedCbor
                    if (parent.itemCount + 1L > maxCollectionLength) {
                        fail("Embedded CBOR item count exceeds maxCollectionLength ($maxCollectionLength)", parent.openOffset)
                    }
                    if ((spool.writePos - parent.payloadStart).toLong() > maxStringBytes) {
                        fail("Embedded CBOR byte string exceeds maxStringBytes ($maxStringBytes)", parent.openOffset)
                    }
                    parent.itemCount++
                    cur = parent
                    continue
                }
                val bytes = spool.buf.copyOfRange(cur.payloadStart, spool.writePos)
                spool.writePos = cur.slotStart
                return buildDefiniteByteString(bytes, cur.tag, widthInd, cur.openOffset) to cur.openOffset
            }

            val bytes = spool.buf.copyOfRange(cur.payloadStart, spool.writePos)
            spool.writePos = cur.payloadStart
            return buildDefiniteByteString(bytes, cur.tag, widthInd, cur.openOffset) to cur.openOffset
        }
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
            return CborByteString(tag = frame.tag, chunked = true, chunks = byteChunks)
        }
        return CborTextString(tag = frame.tag, chunked = true, chunks = frame.textChunks!!)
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
        validatePreferredWidthIfNeeded(count, widthIndicator, "CBOR array length ${items.size}", offset)
        return CborArray(items = items, tag = tag, chunked = false).also {
            it.headerWidthIndicator = widthIndicator.toByte()
            it.registerCachedSubtree()
        }
    }

    private fun attachMapEntry(
        frame: DiagFrame.MapContainer,
        key: CborDataItem,
        value: CborDataItem,
    ) {
        if (frame.tracksOuterMapKey) {
            val sortOrder = config.mapOrderValidation
            if (sortOrder != null) {
                val prev = frame.prevKey
                if (prev != null) {
                    val cmp =
                        try {
                            CanonicalKeyCompare.compare(
                                o1 = prev,
                                o2 = key,
                                sortOrder = sortOrder,
                                comparatorName = "CborDiagnosticParser",
                                requireCanonicalNaN = config.requireCanonicalNaN,
                            )
                        } catch (e: CborException) {
                            fail(e.message ?: "Invalid canonical map key", frame.keyOffset, e)
                        }
                    if (cmp > 0) {
                        fail(
                            "Map key ${previewCborItem(key)} is out of $sortOrder canonical order after ${previewCborItem(prev)}",
                            frame.keyOffset,
                        )
                    }
                    if (cmp == 0) {
                        fail(
                            "Duplicate canonical map key ${previewCborItem(key)} under $sortOrder map order validation",
                            frame.keyOffset,
                        )
                    }
                }
                frame.prevKey = key
            }
        }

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
            return CborMap.owned(LinkedHashMap(0), tag = tag, chunked = chunked)
        }
        validateWidthFitsArgument(0uL, widthIndicator, "CBOR map length 0", offset)
        validatePreferredWidthIfNeeded(0uL, widthIndicator, "CBOR map length 0", offset)
        return CborMap.owned(LinkedHashMap(0), tag = tag, chunked = false).also {
            it.headerWidthIndicator = widthIndicator.toByte()
        }
    }

    private fun buildMapItem(frame: DiagFrame.MapContainer): CborMap {
        val keepAllPairs =
            if (config.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.KEEP_ALL && frame.sawDuplicateKeys) {
                frame.rawPairs
            } else {
                null
            }
        val entryCount = (keepAllPairs?.size ?: frame.entries.size).toULong()
        if (!frame.chunked && frame.widthIndicator >= 0) {
            validateWidthFitsArgument(entryCount, frame.widthIndicator, "CBOR map length $entryCount", frame.openOffset)
            validatePreferredWidthIfNeeded(entryCount, frame.widthIndicator, "CBOR map length $entryCount", frame.openOffset)
        }
        if (keepAllPairs == null) {
            return CborMap.owned(frame.entries, tag = frame.tag, chunked = frame.chunked).also {
                if (!frame.chunked && frame.widthIndicator >= 0) {
                    it.headerWidthIndicator = frame.widthIndicator.toByte()
                    it.registerCachedSubtree()
                }
            }
        }
        return buildKeepAllMapWithSlice(frame, keepAllPairs)
    }

    private fun buildKeepAllMapWithSlice(
        frame: DiagFrame.MapContainer,
        keepAllPairs: MutableList<Pair<CborDataItem, CborDataItem>>,
    ): CborMap {
        val wByte: Byte = if (!frame.chunked && frame.widthIndicator >= 0) frame.widthIndicator.toByte() else -1
        val ks = acquireKeepAllBuffer()
        val ctx = acquireEncoderCtx()
        val pivot = ks.activeMap
        val pivotLen = (ks.activeRight - ks.activeLeft).toLong()
        val exactLenLong =
            CborDirectEncoder.measureUntaggedKeepAllMapWithPivot(
                rawCtx = ctx,
                rootPairs = keepAllPairs,
                rootChunked = frame.chunked,
                rootWidthIndicator = wByte,
                pivotMap = pivot,
                pivotBodyLen = pivotLen,
                outPivotOffset = ks.pivotOffsetOut,
            )
        if (exactLenLong > Int.MAX_VALUE.toLong()) {
            fail("Encoded CBOR map length $exactLenLong exceeds JVM ByteArray limit", frame.openOffset)
        }
        val exactLen = exactLenLong.toInt()
        val pivotOffLong = ks.pivotOffsetOut[0]

        if (pivot != null && pivotOffLong >= 0L) {
            val prefixLen = pivotOffLong.toInt()
            val suffixLen = exactLen - prefixLen - pivotLen.toInt()
            if (ks.activeLeft - prefixLen >= ks.slabCommitted && ks.activeRight + suffixLen <= ks.buf.size) {
                val newLeft = ks.activeLeft - prefixLen
                val endPos =
                    CborDirectEncoder.writeUntaggedKeepAllMapSkippingPivot(
                        rawCtx = ctx,
                        rootPairs = keepAllPairs,
                        rootChunked = frame.chunked,
                        rootWidthIndicator = wByte,
                        dst = ks.seg,
                        startPos = newLeft.toLong(),
                        pivotMap = pivot,
                        pivotBodyLen = pivotLen,
                    ).toInt()
                check(endPos == newLeft + exactLen)
                ks.activeLeft = newLeft
                ks.activeRight = endPos
            } else {
                val doubled = if (ks.buf.size <= Int.MAX_VALUE ushr 1) ks.buf.size shl 1 else Int.MAX_VALUE
                val desired = if (exactLen <= Int.MAX_VALUE / 2) maxOf(doubled, exactLen * 2) else maxOf(doubled, exactLen)
                val newBuf = ByteArray(desired)
                val newLeft = (desired - exactLen) ushr 1
                val newPivotPos = newLeft + prefixLen
                System.arraycopy(ks.buf, ks.activeLeft, newBuf, newPivotPos, pivotLen.toInt())
                val newSeg = MemorySegment.ofArray(newBuf)
                val endPos =
                    CborDirectEncoder.writeUntaggedKeepAllMapSkippingPivot(
                        rawCtx = ctx,
                        rootPairs = keepAllPairs,
                        rootChunked = frame.chunked,
                        rootWidthIndicator = wByte,
                        dst = newSeg,
                        startPos = newLeft.toLong(),
                        pivotMap = pivot,
                        pivotBodyLen = pivotLen,
                    ).toInt()
                check(endPos == newLeft + exactLen)
                ks.buf = newBuf
                ks.seg = newSeg
                ks.slabCommitted = 0
                ks.activeLeft = newLeft
                ks.activeRight = endPos
            }
        } else {
            ks.slabCommitted = ks.activeRight
            val rem = ks.buf.size - ks.slabCommitted
            if (rem >= exactLen) {
                val newLeft = ks.slabCommitted + minOf((rem - exactLen) ushr 1, 256)
                val endPos =
                    CborDirectEncoder.writeUntaggedKeepAllMapSkippingPivot(
                        rawCtx = ctx,
                        rootPairs = keepAllPairs,
                        rootChunked = frame.chunked,
                        rootWidthIndicator = wByte,
                        dst = ks.seg,
                        startPos = newLeft.toLong(),
                        pivotMap = null,
                        pivotBodyLen = 0L,
                    ).toInt()
                check(endPos == newLeft + exactLen)
                ks.activeLeft = newLeft
                ks.activeRight = endPos
            } else {
                val doubled = if (ks.buf.size <= Int.MAX_VALUE ushr 1) ks.buf.size shl 1 else Int.MAX_VALUE
                val desired = if (exactLen <= Int.MAX_VALUE / 2) maxOf(doubled, exactLen * 2) else maxOf(doubled, exactLen)
                val newBuf = ByteArray(desired)
                val newSeg = MemorySegment.ofArray(newBuf)
                val newLeft = (desired - exactLen) ushr 1
                val endPos =
                    CborDirectEncoder.writeUntaggedKeepAllMapSkippingPivot(
                        rawCtx = ctx,
                        rootPairs = keepAllPairs,
                        rootChunked = frame.chunked,
                        rootWidthIndicator = wByte,
                        dst = newSeg,
                        startPos = newLeft.toLong(),
                        pivotMap = null,
                        pivotBodyLen = 0L,
                    ).toInt()
                check(endPos == newLeft + exactLen)
                ks.buf = newBuf
                ks.seg = newSeg
                ks.slabCommitted = 0
                ks.activeLeft = newLeft
                ks.activeRight = endPos
            }
        }

        val map =
            CborMap.trusted(
                items = frame.entries,
                tag = frame.tag,
                cbor = ks.buf,
                chunked = frame.chunked,
                rawEntryPairs = keepAllPairs,
                wireOffset = ks.activeLeft,
                wireLength = ks.activeRight - ks.activeLeft,
            )
        if (wByte >= 0) {
            map.headerWidthIndicator = wByte
        }
        ks.activeMap = map
        return map
    }

    // --- In-Flight Decoder Config Validation Helpers ---

    private fun validatePreferredWidthIfNeeded(
        arg: ULong,
        widthIndicator: Int,
        desc: String,
        offset: Int,
    ) {
        if (widthIndicator < 0 || embeddedDepth > 0 || !config.requirePreferredSerialization) return
        val preferredIndicator =
            when {
                arg < 24uL -> -1
                arg <= 0xffuL -> 0
                arg <= 0xffffuL -> 1
                arg <= 0xffffffffuL -> 2
                else -> 3
            }
        if (widthIndicator != preferredIndicator) {
            fail("Non-preferred encoding indicator '_$widthIndicator' for $desc", offset)
        }
    }

    private fun validateFloatItemIfNeeded(
        floatItem: CborFloat,
        offset: Int,
    ): CborFloat {
        if (embeddedDepth > 0) return floatItem
        val v = floatItem.value
        if (v.isNaN() && config.requireCanonicalNaN) {
            if (floatItem.type != CborOtherType.IEEE_754_HALF_PRECISION_FLOAT || v.toRawBits() != CANONICAL_NAN_RAW_BITS) {
                fail("Non-canonical NaN encoding (expected 0xf97e00)", offset)
            }
        }
        if (v.toRawBits() == Long.MIN_VALUE &&
            activeMapKeyDepth > 0 &&
            config.requirePreferredSerialization &&
            config.mapOrderValidation != null
        ) {
            fail("Negative zero (-0.0) is not permitted inside deterministic CBOR map keys", offset)
        }
        if (config.requirePreferredSerialization) {
            when (floatItem.type) {
                CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT -> {
                    if (shortestFloatByteWidth(v) < 4) {
                        fail("Non-preferred float32 encoding for $v", offset)
                    }
                }
                CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT -> {
                    if (shortestFloatByteWidth(v) < 8) {
                        fail("Non-preferred float64 encoding for $v", offset)
                    }
                }
                else -> {}
            }
        }
        return floatItem
    }

    private fun validateCompletedTaggedItemIfNeeded(
        item: CborDataItem,
        offset: Int,
    ) {
        if (!config.validateBignumTags && !config.requirePreferredSerialization) return
        val innerTag = item.tag ?: return
        var outer = innerTag.tag
        while (outer != null) {
            val tv = outer.ulongValue
            if (tv == 2uL || tv == 3uL) {
                fail("Bignum tag $tv requires a byte string payload, got tag", offset)
            }
            outer = outer.tag
        }
        val innerVal = innerTag.ulongValue
        if (innerVal == 2uL || innerVal == 3uL) {
            if (item !is CborByteString) {
                fail("Bignum tag $innerVal requires a byte string payload, got ${item.majorType}", offset)
            }
            if (config.requirePreferredSerialization) {
                if (item.chunked) {
                    fail("Non-preferred indefinite-length byte string in bignum tag $innerVal", offset)
                }
                val byteLen = item.byteLength
                if (byteLen > 0L && item.longByteBuffer.contentSlice().get(ValueLayout.JAVA_BYTE, 0L) == 0.toByte()) {
                    fail("Non-preferred leading zero byte in bignum tag $innerVal", offset)
                }
                if (byteLen <= 8L) {
                    fail("Non-preferred bignum tag $innerVal: payload ($byteLen bytes) fits in 64-bit integer", offset)
                }
            }
        }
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
            is DiagFrame.ConcatString -> sb.append("[concat ").append(frame.partCount).append(']')
            is DiagFrame.EmbeddedCbor -> sb.append("[embedded ").append(frame.itemCount).append(']')
            is DiagFrame.TagClose -> {}
        }
    }

    companion object {
        private const val BARE_INDEFINITE_INDICATOR = -2
        private const val CANONICAL_NAN_RAW_BITS = 0x7ff8000000000000L

        private fun isAsciiAlnum(ch: Char): Boolean = ch in '0'..'9' || ch in 'a'..'z' || ch in 'A'..'Z'

        private fun isHexDigit(ch: Char): Boolean = ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'

        private fun previewChar(ch: Char): String =
            if (ch.code in 0x20..0x7e) {
                ch.toString()
            } else {
                "\\u${ch.code.toString(16).padStart(4, '0')}"
            }
    }
}
