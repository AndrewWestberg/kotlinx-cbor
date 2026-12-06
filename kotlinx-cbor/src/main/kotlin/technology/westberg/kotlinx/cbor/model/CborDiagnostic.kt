package technology.westberg.kotlinx.cbor.model

import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.doubleToHalfBits
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.math.BigDecimal
import java.util.Collections
import java.util.IdentityHashMap

private const val HEX_DIGITS = "0123456789abcdef"
private const val CANONICAL_HALF_NAN_BITS: Int = 0x7e00
private const val CANONICAL_SINGLE_NAN_BITS: Int = 0x7fc00000
private const val CANONICAL_DOUBLE_NAN_BITS: Long = 0x7ff8000000000000L

@JvmSynthetic
internal fun formatCborDiagnostic(
    root: CborDataItem,
    includeEncodingIndicators: Boolean = true,
    interpretBignums: Boolean = false,
): String {
    val sb = StringBuilder()
    appendCborDiagnostic(
        sb = sb,
        root = root,
        includeEncodingIndicators = includeEncodingIndicators,
        interpretBignums = interpretBignums,
    )
    return sb.toString()
}

@JvmSynthetic
internal fun formatCborDiagnosticSequence(
    items: Iterable<CborDataItem>,
    includeEncodingIndicators: Boolean = true,
    interpretBignums: Boolean = true,
): String {
    val iterator = items.iterator()
    if (!iterator.hasNext()) return ""
    val sb = StringBuilder()
    var first = true
    while (iterator.hasNext()) {
        if (first) {
            first = false
        } else {
            sb.append(", ")
        }
        appendCborDiagnostic(
            sb = sb,
            root = iterator.next(),
            includeEncodingIndicators = includeEncodingIndicators,
            interpretBignums = interpretBignums,
        )
    }
    return sb.toString()
}

private fun appendCborDiagnostic(
    sb: StringBuilder,
    root: CborDataItem,
    includeEncodingIndicators: Boolean,
    interpretBignums: Boolean,
) {
    val stack = ArrayDeque<DiagnosticFrame>()
    var activeContainers: MutableSet<CborDataItem>? = null
    var current: CborDataItem? = root

    while (true) {
        if (current != null) {
            val item = current
            current = null

            if (interpretBignums && item is CborByteString && !item.chunked && CborBignum.isBignum(item)) {
                val innerTag = item.tag!!
                val slice = item.longByteBuffer.contentSlice()
                val byteLen = slice.byteSize()
                val hasWidthIndicator =
                    includeEncodingIndicators &&
                        (
                            nonPreferredWidthSuffix(innerTag, innerTag.ulongValue) != null ||
                                nonPreferredWidthSuffix(item, byteLen.toULong()) != null
                        )
                if (!hasWidthIndicator && byteLen > 8L && slice.get(ValueLayout.JAVA_BYTE, 0L) != 0.toByte()) {
                    val outerTagCount = appendTagChainPrefix(sb, innerTag.tag, includeEncodingIndicators)
                    val value = CborBignum.decode(item, requireMinimal = true, allowBasicInteger = false, ignoreOuterTags = true)
                    sb.append(value)
                    repeat(outerTagCount) { sb.append(')') }
                    current = advanceStack(stack, activeContainers, sb)
                    if (current == null) break
                    continue
                }
            }

            val outerTagCount = appendTagChainPrefix(sb, item.tag, includeEncodingIndicators)

            when (item) {
                is CborArray -> {
                    val active =
                        activeContainers
                            ?: Collections.newSetFromMap<CborDataItem>(IdentityHashMap()).also { activeContainers = it }
                    if (!active.add(item)) {
                        sb.append("[...]")
                        repeat(outerTagCount) { sb.append(')') }
                    } else {
                        val elements = item.semanticItems()
                        if (item.chunked) {
                            sb.append("[_ ")
                        } else {
                            val ind =
                                if (includeEncodingIndicators) {
                                    nonPreferredWidthSuffix(item, elements.size.toULong())
                                } else {
                                    null
                                }
                            if (ind != null) {
                                sb.append('[').append(ind).append(' ')
                            } else {
                                sb.append('[')
                            }
                        }
                        if (elements.isEmpty()) {
                            sb.append(']')
                            repeat(outerTagCount) { sb.append(')') }
                            active.remove(item)
                        } else {
                            val frame = DiagnosticFrame.forArray(item, outerTagCount, elements)
                            current = frame.nextChild(sb)
                            stack.addLast(frame)
                            continue
                        }
                    }
                }
                is CborMap -> {
                    val active =
                        activeContainers
                            ?: Collections.newSetFromMap<CborDataItem>(IdentityHashMap()).also { activeContainers = it }
                    if (!active.add(item)) {
                        sb.append("{...}")
                        repeat(outerTagCount) { sb.append(')') }
                    } else {
                        val rawPairs = item.materializeStreamingPairsForEncoding()
                        val entries = if (rawPairs == null) item.semanticItems() else null
                        val totalEntryCount = rawPairs?.size ?: entries!!.size
                        if (item.chunked) {
                            sb.append("{_ ")
                        } else {
                            val ind =
                                if (includeEncodingIndicators) {
                                    nonPreferredWidthSuffix(item, totalEntryCount.toULong())
                                } else {
                                    null
                                }
                            if (ind != null) {
                                sb.append('{').append(ind).append(' ')
                            } else {
                                sb.append('{')
                            }
                        }
                        if (totalEntryCount == 0) {
                            sb.append('}')
                            repeat(outerTagCount) { sb.append(')') }
                            active.remove(item)
                        } else {
                            val frame =
                                if (rawPairs != null) {
                                    DiagnosticFrame.forMapPairs(item, outerTagCount, rawPairs)
                                } else {
                                    DiagnosticFrame.forMap(item, outerTagCount, entries!!.entries.iterator())
                                }
                            current = frame.nextChild(sb)
                            stack.addLast(frame)
                            continue
                        }
                    }
                }
                is CborInteger,
                is CborByteString,
                is CborTextString,
                is CborSimpleValue,
                is CborFloat,
                -> {
                    appendScalarItem(sb, item, includeEncodingIndicators)
                    repeat(outerTagCount) { sb.append(')') }
                }
            }
        }

        current = advanceStack(stack, activeContainers, sb)
        if (current == null) break
    }
}

private fun advanceStack(
    stack: ArrayDeque<DiagnosticFrame>,
    activeContainers: MutableSet<CborDataItem>?,
    sb: StringBuilder,
): CborDataItem? {
    while (stack.isNotEmpty()) {
        val top = stack.last()
        val next = top.nextChild(sb)
        if (next != null) {
            return next
        }
        stack.removeLast()
        activeContainers?.remove(top.container)
        sb.append(top.closingChar)
        repeat(top.outerTagCount) { sb.append(')') }
    }
    return null
}

private class DiagnosticFrame private constructor(
    val container: CborDataItem,
    val closingChar: Char,
    val outerTagCount: Int,
    private val arrayElements: List<CborDataItem>?,
    private val mapEntries: Iterator<Map.Entry<CborDataItem, CborDataItem>>?,
    private val mapPairs: List<Pair<CborDataItem, CborDataItem>>?,
) {
    private var itemIndex: Int = 0
    private var currentValue: CborDataItem? = null
    private var expectingValue: Boolean = false
    private var firstEntry: Boolean = true

    fun nextChild(sb: StringBuilder): CborDataItem? {
        if (arrayElements != null) {
            if (itemIndex >= arrayElements.size) return null
            if (itemIndex > 0) sb.append(", ")
            return arrayElements[itemIndex++]
        }
        if (expectingValue) {
            expectingValue = false
            sb.append(": ")
            val value = currentValue!!
            currentValue = null
            return value
        }
        if (mapPairs != null) {
            if (itemIndex >= mapPairs.size) return null
            if (itemIndex > 0) sb.append(", ")
            val pair = mapPairs[itemIndex++]
            currentValue = pair.second
            expectingValue = true
            return pair.first
        }
        val entries = mapEntries!!
        if (!entries.hasNext()) return null
        if (firstEntry) {
            firstEntry = false
        } else {
            sb.append(", ")
        }
        val entry = entries.next()
        currentValue = entry.value
        expectingValue = true
        return entry.key
    }

    companion object {
        fun forArray(
            container: CborArray,
            outerTagCount: Int,
            elements: List<CborDataItem>,
        ): DiagnosticFrame =
            DiagnosticFrame(
                container = container,
                closingChar = ']',
                outerTagCount = outerTagCount,
                arrayElements = elements,
                mapEntries = null,
                mapPairs = null,
            )

        fun forMap(
            container: CborMap,
            outerTagCount: Int,
            entries: Iterator<Map.Entry<CborDataItem, CborDataItem>>,
        ): DiagnosticFrame =
            DiagnosticFrame(
                container = container,
                closingChar = '}',
                outerTagCount = outerTagCount,
                arrayElements = null,
                mapEntries = entries,
                mapPairs = null,
            )

        fun forMapPairs(
            container: CborMap,
            outerTagCount: Int,
            pairs: List<Pair<CborDataItem, CborDataItem>>,
        ): DiagnosticFrame =
            DiagnosticFrame(
                container = container,
                closingChar = '}',
                outerTagCount = outerTagCount,
                arrayElements = null,
                mapEntries = null,
                mapPairs = pairs,
            )
    }
}

private fun appendTagChainPrefix(
    sb: StringBuilder,
    tag: CborTag?,
    includeEncodingIndicators: Boolean,
): Int {
    if (tag == null) return 0
    if (tag.tag == null) {
        sb.append(tag.ulongValue)
        if (includeEncodingIndicators) {
            nonPreferredWidthSuffix(tag, tag.ulongValue)?.let(sb::append)
        }
        sb.append('(')
        return 1
    }
    val chain = ArrayDeque<CborTag>()
    var current = tag
    while (current != null) {
        chain.addLast(current)
        current = current.tag
    }
    val count = chain.size
    while (chain.isNotEmpty()) {
        val t = chain.removeLast()
        sb.append(t.ulongValue)
        if (includeEncodingIndicators) {
            nonPreferredWidthSuffix(t, t.ulongValue)?.let(sb::append)
        }
        sb.append('(')
    }
    return count
}

@JvmSynthetic
internal fun formatCborTagDiagnostic(
    tag: CborTag,
    includeEncodingIndicators: Boolean = true,
): String {
    val sb = StringBuilder()
    val outerCount = appendTagChainPrefix(sb, tag.tag, includeEncodingIndicators)
    sb.append(tag.ulongValue)
    if (includeEncodingIndicators) {
        nonPreferredWidthSuffix(tag, tag.ulongValue)?.let(sb::append)
    }
    sb.append("()")
    repeat(outerCount) { sb.append(')') }
    return sb.toString()
}

private fun appendScalarItem(
    sb: StringBuilder,
    item: CborDataItem,
    includeEncodingIndicators: Boolean,
) {
    when (item) {
        is CborInteger -> {
            sb.append(item.toDecimalString())
            if (includeEncodingIndicators) {
                nonPreferredWidthSuffix(item, item.ulongValue)?.let(sb::append)
            }
        }
        is CborByteString -> {
            if (item.chunked) {
                val chunks = item.previewChunks()
                if (chunks.isEmpty()) {
                    sb.append("''_")
                } else {
                    sb.append("(_ ")
                    for (i in chunks.indices) {
                        if (i > 0) sb.append(", ")
                        appendDefiniteByteString(sb, chunks[i], includeEncodingIndicators)
                    }
                    sb.append(')')
                }
            } else {
                appendDefiniteByteString(sb, item, includeEncodingIndicators)
            }
        }
        is CborTextString -> {
            if (item.chunked) {
                val chunks = item.previewChunks()
                if (chunks.isEmpty()) {
                    sb.append("\"\"_")
                } else {
                    sb.append("(_ ")
                    for (i in chunks.indices) {
                        if (i > 0) sb.append(", ")
                        appendDefiniteTextString(sb, chunks[i], includeEncodingIndicators)
                    }
                    sb.append(')')
                }
            } else {
                appendDefiniteTextString(sb, item, includeEncodingIndicators)
            }
        }
        is CborSimpleValue -> {
            when (item.cborSimpleValueType) {
                CborSimpleValueType.FALSE -> sb.append("false")
                CborSimpleValueType.TRUE -> sb.append("true")
                CborSimpleValueType.NULL -> sb.append("null")
                CborSimpleValueType.UNDEFINED -> sb.append("undefined")
                else -> sb.append("simple(").append(item.unsignedValue).append(')')
            }
        }
        is CborFloat -> {
            val v = item.value
            if (v.isNaN()) {
                when (item.type) {
                    CborOtherType.IEEE_754_HALF_PRECISION_FLOAT -> {
                        val halfBits = doubleToHalfBits(v) and 0xffff
                        if (halfBits != CANONICAL_HALF_NAN_BITS) {
                            appendFloatHexLiteral(sb, halfBits.toULong(), 2)
                            return
                        }
                    }
                    CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT -> {
                        val singleBits = item.floatRawBits()
                        if (singleBits != CANONICAL_SINGLE_NAN_BITS) {
                            appendFloatHexLiteral(sb, singleBits.toUInt().toULong(), 4)
                            return
                        }
                    }
                    CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT -> {
                        val doubleBits = v.toRawBits()
                        if (doubleBits != CANONICAL_DOUBLE_NAN_BITS) {
                            appendFloatHexLiteral(sb, doubleBits.toULong(), 8)
                            return
                        }
                    }
                    else -> {}
                }
                sb.append("NaN")
            } else if (v == Double.POSITIVE_INFINITY) {
                sb.append("Infinity")
            } else if (v == Double.NEGATIVE_INFINITY) {
                sb.append("-Infinity")
            } else if (v == 0.0 && v.toRawBits() == Long.MIN_VALUE) {
                sb.append("-0.0")
            } else {
                sb.append(formatFiniteFloat(v))
            }
            if (includeEncodingIndicators) {
                when (item.type) {
                    CborOtherType.IEEE_754_HALF_PRECISION_FLOAT -> sb.append("_1")
                    CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT -> sb.append("_2")
                    CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT -> sb.append("_3")
                    else -> {}
                }
            }
        }
        is CborArray,
        is CborMap,
        -> error("Containers handled by formatCborDiagnostic stack")
    }
}

private fun appendDefiniteByteString(
    sb: StringBuilder,
    item: CborByteString,
    includeEncodingIndicators: Boolean,
) {
    val slice = item.longByteBuffer.contentSlice()
    appendHexSegment(sb, slice)
    if (includeEncodingIndicators) {
        nonPreferredWidthSuffix(item, slice.byteSize().toULong())?.let(sb::append)
    }
}

private fun appendDefiniteTextString(
    sb: StringBuilder,
    item: CborTextString,
    includeEncodingIndicators: Boolean,
) {
    appendEscapedString(sb, item.value)
    if (includeEncodingIndicators) {
        val encodedLen = item.rawByteSizeOrNull()
        val firstByte = item.rawFirstByteOrNull()
        if (encodedLen != null && encodedLen > 0L && firstByte != null) {
            val actualInfo = AdditionalInfo.ofByte(firstByte)
            val headerLen = actualInfo.definiteHeaderSize("Invalid text string header").toLong()
            val utf8Length = (encodedLen - headerLen).toULong()
            widthIndicatorFor(actualInfo, AdditionalInfo.ofLength(utf8Length))?.let(sb::append)
        }
    }
}

private fun nonPreferredWidthSuffix(
    item: CborDataItem,
    argument: ULong,
): String? {
    val preferred = AdditionalInfo.ofLength(argument)
    val firstByte = item.rawFirstByteOrNull()
    val actual =
        if (firstByte != null) {
            AdditionalInfo.ofByte(firstByte)
        } else {
            item.headerAdditionalInfo()
        }
    return widthIndicatorFor(actual, preferred)
}

private fun nonPreferredWidthSuffix(
    tag: CborTag,
    argument: ULong,
): String? {
    val preferred = AdditionalInfo.ofLength(argument)
    val firstByte = tag.rawFirstByteOrNull()
    val actual =
        if (firstByte != null) {
            AdditionalInfo.ofByte(firstByte)
        } else {
            tag.additionalInfo
        }
    return widthIndicatorFor(actual, preferred)
}

private fun widthIndicatorFor(
    actual: AdditionalInfo,
    preferred: AdditionalInfo,
): String? {
    if (actual.ordinal <= preferred.ordinal) return null
    return when (actual) {
        AdditionalInfo.ONE_BYTE -> "_0"
        AdditionalInfo.TWO_BYTES -> "_1"
        AdditionalInfo.FOUR_BYTES -> "_2"
        AdditionalInfo.EIGHT_BYTES -> "_3"
        else -> null
    }
}

private fun appendFloatHexLiteral(
    sb: StringBuilder,
    bits: ULong,
    byteCount: Int,
) {
    sb.append("float'")
    for (i in (byteCount - 1) downTo 0) {
        val u = ((bits shr (i * 8)) and 0xffuL).toInt()
        sb.append(HEX_DIGITS[u ushr 4]).append(HEX_DIGITS[u and 0x0f])
    }
    sb.append('\'')
}

private fun appendHexSegment(
    sb: StringBuilder,
    segment: MemorySegment,
) {
    sb.append("h'")
    val size = segment.byteSize()
    var i = 0L
    while (i < size) {
        val u = segment.get(ValueLayout.JAVA_BYTE, i++).toInt() and 0xff
        sb.append(HEX_DIGITS[u ushr 4]).append(HEX_DIGITS[u and 0x0f])
    }
    sb.append('\'')
}

private fun appendEscapedString(
    sb: StringBuilder,
    text: String,
) {
    sb.append('"')
    var i = 0
    val len = text.length
    while (i < len) {
        val ch = text[i++]
        when (ch) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\b' -> sb.append("\\b")
            '\u000c' -> sb.append("\\f")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else ->
                when {
                    ch.code < 0x20 -> sb.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                    ch.isHighSurrogate() -> {
                        if (i >= len || !text[i].isLowSurrogate()) {
                            throw CborException("Invalid UTF-8 string in CborTextString: unpaired UTF-16 high surrogate")
                        }
                        sb.append(ch).append(text[i++])
                    }
                    ch.isLowSurrogate() -> {
                        throw CborException("Invalid UTF-8 string in CborTextString: unpaired UTF-16 low surrogate")
                    }
                    else -> sb.append(ch)
                }
        }
    }
    sb.append('"')
}

private fun formatFiniteFloat(v: Double): String {
    val raw = v.toString()
    val expIdx = raw.indexOf('E')
    if (expIdx < 0) return raw
    val expNum = raw.substring(expIdx + 1).toInt()
    if (expNum in -6..20) {
        val plain = BigDecimal(raw).stripTrailingZeros().toPlainString()
        return if ('.' in plain) plain else "$plain.0"
    }
    val mantissa = raw.substring(0, expIdx)
    val exp = raw.substring(expIdx + 1)
    return if (exp.startsWith('-')) {
        "${mantissa}e$exp"
    } else {
        "${mantissa}e+$exp"
    }
}
