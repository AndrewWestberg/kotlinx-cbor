package kotlinx.cbor.model

/**
 * Formats [CborDataItem] trees using RFC 8949 section 8 Diagnostic Notation.
 */
object CborDiagnosticNotation {
    @JvmStatic
    @JvmOverloads
    fun format(
        item: CborDataItem,
        interpretBignums: Boolean = true,
        encodingIndicators: Boolean = false,
    ): String {
        val sb = StringBuilder()
        appendItem(sb, item, interpretBignums = interpretBignums, encodingIndicators = encodingIndicators)
        return sb.toString()
    }

    private fun appendItem(
        sb: StringBuilder,
        item: CborDataItem,
        interpretBignums: Boolean,
        encodingIndicators: Boolean,
    ) {
        if (interpretBignums && item is CborByteString) {
            val innerTag = item.tag
            if (innerTag != null && (innerTag.ulongValue == 2uL || innerTag.ulongValue == 3uL)) {
                val outerTags = collectTagsOuterFirst(innerTag.tag)
                for (t in outerTags) sb.append(t).append('(')
                val bytes = CborBignum.extractByteStringBytes(item)
                val unsigned = if (bytes.isEmpty()) java.math.BigInteger.ZERO else java.math.BigInteger(1, bytes)
                val value = if (innerTag.ulongValue == 3uL) unsigned.not() else unsigned
                sb.append(value)
                repeat(outerTags.size) { sb.append(')') }
                return
            }
        }

        val tags = collectTagsOuterFirst(item.tag)
        for (t in tags) sb.append(t).append('(')

        when (item) {
            is CborInteger -> sb.append(item.value)
            is CborByteString -> {
                if (item.chunked) {
                    sb.append("(_ ")
                    val chunks = item.chunks.orEmpty()
                    for (i in chunks.indices) {
                        if (i > 0) sb.append(", ")
                        appendHexBytes(sb, CborBignum.extractByteStringBytes(chunks[i]))
                    }
                    sb.append(')')
                } else {
                    appendHexBytes(sb, CborBignum.extractByteStringBytes(item))
                }
            }
            is CborTextString -> {
                if (item.chunked) {
                    sb.append("(_ ")
                    val chunks = item.previewChunks()
                    for (i in chunks.indices) {
                        if (i > 0) sb.append(", ")
                        appendEscapedString(sb, chunks[i].value)
                    }
                    sb.append(')')
                } else {
                    appendEscapedString(sb, item.value)
                }
            }
            is CborArray -> {
                val elements = item.semanticItems()
                if (item.chunked) {
                    sb.append("[_ ")
                    for (i in elements.indices) {
                        if (i > 0) sb.append(", ")
                        appendItem(sb, elements[i], interpretBignums, encodingIndicators)
                    }
                    sb.append(']')
                } else {
                    sb.append('[')
                    for (i in elements.indices) {
                        if (i > 0) sb.append(", ")
                        appendItem(sb, elements[i], interpretBignums, encodingIndicators)
                    }
                    sb.append(']')
                }
            }
            is CborMap -> {
                val entries = item.semanticItems()
                if (item.chunked) {
                    sb.append("{_ ")
                    var index = 0
                    for ((k, v) in entries) {
                        if (index++ > 0) sb.append(", ")
                        appendItem(sb, k, interpretBignums, encodingIndicators)
                        sb.append(": ")
                        appendItem(sb, v, interpretBignums, encodingIndicators)
                    }
                    sb.append('}')
                } else {
                    sb.append('{')
                    var index = 0
                    for ((k, v) in entries) {
                        if (index++ > 0) sb.append(", ")
                        appendItem(sb, k, interpretBignums, encodingIndicators)
                        sb.append(": ")
                        appendItem(sb, v, interpretBignums, encodingIndicators)
                    }
                    sb.append('}')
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
                when {
                    v.isNaN() -> sb.append("NaN")
                    v == Double.POSITIVE_INFINITY -> sb.append("Infinity")
                    v == Double.NEGATIVE_INFINITY -> sb.append("-Infinity")
                    v == 0.0 && v.toRawBits() == Long.MIN_VALUE -> sb.append("-0.0")
                    else -> sb.append(formatFiniteFloat(v))
                }
                if (encodingIndicators) {
                    when (item.type) {
                        CborOtherType.IEEE_754_HALF_PRECISION_FLOAT -> sb.append("_1")
                        CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT -> sb.append("_2")
                        CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT -> sb.append("_3")
                        else -> {}
                    }
                }
            }
            is CborTag -> sb.append(item.ulongValue)
            is CborOther -> sb.append(item.type.name.lowercase())
            else -> sb.append(item.toString())
        }

        repeat(tags.size) { sb.append(')') }
    }

    private fun collectTagsOuterFirst(tag: CborTag?): List<ULong> {
        if (tag == null) return emptyList()
        val list = ArrayList<ULong>(2)
        var current = tag
        while (current != null) {
            list.add(current.ulongValue)
            current = current.tag
        }
        list.reverse()
        return list
    }

    private fun appendHexBytes(
        sb: StringBuilder,
        bytes: ByteArray,
    ) {
        val digits = "0123456789abcdef"
        sb.append("h'")
        for (b in bytes) {
            val u = b.toInt() and 0xff
            sb.append(digits[u ushr 4]).append(digits[u and 0x0f])
        }
        sb.append('\'')
    }

    private fun appendEscapedString(
        sb: StringBuilder,
        text: String,
    ) {
        sb.append('"')
        for (ch in text) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000c' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else ->
                    if (ch.code < 0x20) {
                        sb.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        sb.append(ch)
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
            val plain = java.math.BigDecimal(raw).stripTrailingZeros().toPlainString()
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
}

/** Formats this [CborDataItem] in RFC 8949 section 8 Diagnostic Notation. */
fun CborDataItem.toDiagnosticNotation(
    interpretBignums: Boolean = true,
    encodingIndicators: Boolean = false,
): String = CborDiagnosticNotation.format(this, interpretBignums = interpretBignums, encodingIndicators = encodingIndicators)
