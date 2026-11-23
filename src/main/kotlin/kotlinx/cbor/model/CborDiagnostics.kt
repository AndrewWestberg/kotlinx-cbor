package kotlinx.cbor.model

import kotlinx.cbor.CborException
import kotlinx.cbor.CborReader
import kotlinx.cbor.formatHexByte
import kotlinx.cbor.ktx.readByte
import kotlinx.cbor.ktx.readInt
import kotlinx.cbor.ktx.readLong
import kotlinx.cbor.ktx.readShort
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout

internal object TrustedSlice

internal const val MAX_CONTAINER_PATH_DEPTH = 16
internal const val MAX_CONTAINER_PATH_CHARS = 256
internal const val MAX_KEY_PREVIEW_DEPTH = 4
internal const val MAX_KEY_PREVIEW_ITEMS = 4
internal const val MAX_KEY_PREVIEW_STRING_CHARS = 32
internal const val MAX_KEY_PREVIEW_BYTES = 16
internal const val MAX_KEY_PREVIEW_CHARS = 96

internal fun Any.cborTypeName(fallback: String): String = javaClass.simpleName.ifEmpty { javaClass.superclass?.simpleName ?: fallback }

internal inline fun validateUtf8Slice(
    segment: MemorySegment,
    start: Long,
    end: Long,
    onError: (reason: String, localOffset: Long, offendingByte: Int) -> Nothing,
) {
    var p = start
    while (p < end) {
        val firstOffset = p
        val first = segment.get(ValueLayout.JAVA_BYTE, p++).toInt() and 0xff
        if (first < 0x80) continue
        val count =
            when (first) {
                in 0xc2..0xdf -> 1
                in 0xe0..0xef -> 2
                in 0xf0..0xf4 -> 3
                else -> onError("Invalid UTF-8 leading byte", firstOffset, first)
            }
        if (end - p < count) {
            onError("Truncated UTF-8 code point", firstOffset, first)
        }
        val second = segment.get(ValueLayout.JAVA_BYTE, p).toInt() and 0xff
        if (second !in 0x80..0xbf) {
            onError("Invalid UTF-8 continuation byte", p, second)
        }
        if ((first == 0xe0 && second < 0xa0) || (first == 0xed && second >= 0xa0) ||
            (first == 0xf0 && second < 0x90) || (first == 0xf4 && second >= 0x90)
        ) {
            onError("Invalid UTF-8 scalar value", p, second)
        }
        repeat(count) {
            val contOffset = p
            val cont = segment.get(ValueLayout.JAVA_BYTE, p++).toInt() and 0xff
            if (cont !in 0x80..0xbf) {
                onError("Invalid UTF-8 continuation byte", contOffset, cont)
            }
        }
    }
}

internal fun validateDiscreteNumberSlice(
    cbor: MemorySegment,
    expectedMajorType: CborMajorType,
    typeName: String,
): ULong {
    val size = cbor.byteSize()
    if (size == 0L) {
        throw CborException("Truncated $typeName slice: expected at least 1 byte, got 0", offset = 0L)
    }
    val initialByte = cbor.readByte(0L)
    val unsignedInitial = initialByte.toInt() and 0xff
    val actualMajor = CborMajorType.fromByte(initialByte)
    if (actualMajor != expectedMajorType) {
        throw CborException(
            "Expected $typeName major type $expectedMajorType, got $actualMajor (${formatHexByte(unsignedInitial)})",
            offset = 0L,
            offendingByte = unsignedInitial,
        )
    }
    val info = unsignedInitial and 0x1f
    val requiredSize =
        when (AdditionalInfo.ofByte(initialByte)) {
            AdditionalInfo.DIRECT -> 1L
            AdditionalInfo.ONE_BYTE -> 2L
            AdditionalInfo.TWO_BYTES -> 3L
            AdditionalInfo.FOUR_BYTES -> 5L
            AdditionalInfo.EIGHT_BYTES -> 9L
            AdditionalInfo.INDEFINITE ->
                throw CborException(
                    "Indefinite length not supported for $typeName (${formatHexByte(unsignedInitial)})",
                    offset = 0L,
                    offendingByte = unsignedInitial,
                )
            AdditionalInfo.RESERVED ->
                throw CborException(
                    "Reserved additional information $info for $typeName (${formatHexByte(unsignedInitial)})",
                    offset = 0L,
                    offendingByte = unsignedInitial,
                )
        }
    if (size < requiredSize) {
        throw CborException(
            "Truncated $typeName slice: expected $requiredSize bytes for header ${formatHexByte(unsignedInitial)}, got $size",
            offset = 0L,
            offendingByte = unsignedInitial,
        )
    }
    if (size > requiredSize) {
        val trailingByte = cbor.readByte(requiredSize).toInt() and 0xff
        throw CborException(
            "Invalid $typeName slice length: expected $requiredSize bytes for header ${formatHexByte(unsignedInitial)}, got $size",
            offset = requiredSize,
            offendingByte = trailingByte,
        )
    }
    return when (requiredSize) {
        1L -> (unsignedInitial and 0x1f).toULong()
        2L -> cbor.readByte(1L).toUByte().toULong()
        3L -> cbor.readShort(1L)
        5L -> cbor.readInt(1L)
        else -> cbor.readLong(1L)
    }
}

internal fun resolveIntegerSliceMajorType(
    value: java.math.BigInteger?,
    cbor: MemorySegment?,
): CborMajorType {
    if (cbor != null) {
        if (cbor.byteSize() == 0L) {
            throw CborException("Truncated CborInteger slice: expected at least 1 byte, got 0", offset = 0L)
        }
        val initialByte = cbor.readByte(0L)
        val unsignedInitial = initialByte.toInt() and 0xff
        val sliceMajor = CborMajorType.fromByte(initialByte)
        if (sliceMajor != CborMajorType.POSITIVE_INTEGER && sliceMajor != CborMajorType.NEGATIVE_INTEGER) {
            throw CborException(
                "Expected CborInteger major type POSITIVE_INTEGER or NEGATIVE_INTEGER, got $sliceMajor (${formatHexByte(unsignedInitial)})",
                offset = 0L,
                offendingByte = unsignedInitial,
            )
        }
        if (value != null) {
            val valueMajor = if (value.signum() < 0) CborMajorType.NEGATIVE_INTEGER else CborMajorType.POSITIVE_INTEGER
            if (valueMajor != sliceMajor) {
                throw CborException(
                    "CborInteger value sign ($valueMajor) does not match slice major type $sliceMajor (${formatHexByte(unsignedInitial)})",
                    offset = 0L,
                    offendingByte = unsignedInitial,
                )
            }
        }
        return sliceMajor
    }
    val nonNullValue = value ?: throw CborException("No CBOR slice or value provided for CborInteger")
    return if (nonNullValue.signum() < 0) CborMajorType.NEGATIVE_INTEGER else CborMajorType.POSITIVE_INTEGER
}

internal fun validateOtherSlice(
    cbor: MemorySegment,
    expectedType: CborOtherType,
    typeName: String,
) {
    val size = cbor.byteSize()
    if (size == 0L) {
        throw CborException("Truncated $typeName slice: expected at least 1 byte, got 0", offset = 0L)
    }
    val initialByte = cbor.readByte(0L)
    val unsignedInitial = initialByte.toInt() and 0xff
    val actualMajor = CborMajorType.fromByte(initialByte)
    if (actualMajor != CborMajorType.OTHER) {
        throw CborException(
            "Expected $typeName major type OTHER, got $actualMajor (${formatHexByte(unsignedInitial)})",
            offset = 0L,
            offendingByte = unsignedInitial,
        )
    }
    val info = unsignedInitial and 0x1f
    if (info in 28..30) {
        throw CborException(
            "Reserved additional information $info for $typeName (${formatHexByte(unsignedInitial)})",
            offset = 0L,
            offendingByte = unsignedInitial,
        )
    }
    val actualOtherType = CborOtherType.fromByte(initialByte)
    if (actualOtherType != expectedType) {
        throw CborException(
            "Expected $typeName encoding $expectedType, got $actualOtherType (${formatHexByte(unsignedInitial)})",
            offset = 0L,
            offendingByte = unsignedInitial,
        )
    }
    val requiredSize =
        when (expectedType) {
            CborOtherType.SIMPLE_VALUE,
            CborOtherType.BREAK -> 1L
            CborOtherType.SIMPLE_VALUE_NEXT_BYTE -> 2L
            CborOtherType.IEEE_754_HALF_PRECISION_FLOAT -> 3L
            CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT -> 5L
            CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT -> 9L
        }
    if (size < requiredSize) {
        throw CborException(
            "Truncated $typeName slice for $expectedType: expected $requiredSize bytes, got $size",
            offset = 0L,
            offendingByte = unsignedInitial,
        )
    }
    if (size > requiredSize) {
        val trailing = cbor.readByte(requiredSize).toInt() and 0xff
        throw CborException(
            "Invalid $typeName slice length for $expectedType: expected $requiredSize bytes, got $size",
            offset = requiredSize,
            offendingByte = trailing,
        )
    }
    if (expectedType == CborOtherType.SIMPLE_VALUE_NEXT_BYTE) {
        val second = cbor.readByte(1L).toInt() and 0xff
        if (second < 32) {
            throw CborException(
                "Two-byte $typeName must be at least 32, got $second (${formatHexByte(second)})",
                offset = 1L,
                offendingByte = second,
            )
        }
    }
}

internal fun validateStringSlice(
    cbor: MemorySegment,
    expectedMajorType: CborMajorType,
    chunked: Boolean,
    typeName: String,
    validateUtf8: Boolean,
): Long {
    val size = cbor.byteSize()
    if (size == 0L) {
        throw CborException("Truncated $typeName slice: expected at least 1 byte, got 0", offset = 0L)
    }
    val initialByte = cbor.readByte(0L)
    val unsignedInitial = initialByte.toInt() and 0xff
    val actualMajor = CborMajorType.fromByte(initialByte)
    if (actualMajor != expectedMajorType) {
        throw CborException(
            "Expected $typeName major type $expectedMajorType, got $actualMajor (${formatHexByte(unsignedInitial)})",
            offset = 0L,
            offendingByte = unsignedInitial,
        )
    }
    val info = unsignedInitial and 0x1f
    if (!chunked) {
        val headerSize =
            when (AdditionalInfo.ofByte(initialByte)) {
                AdditionalInfo.DIRECT -> 1L
                AdditionalInfo.ONE_BYTE -> 2L
                AdditionalInfo.TWO_BYTES -> 3L
                AdditionalInfo.FOUR_BYTES -> 5L
                AdditionalInfo.EIGHT_BYTES -> 9L
                AdditionalInfo.INDEFINITE ->
                    throw CborException(
                        "Indefinite length header (${formatHexByte(unsignedInitial)}) requires chunked=true for $typeName",
                        offset = 0L,
                        offendingByte = unsignedInitial,
                    )
                AdditionalInfo.RESERVED ->
                    throw CborException(
                        "Reserved additional information $info for $typeName (${formatHexByte(unsignedInitial)})",
                        offset = 0L,
                        offendingByte = unsignedInitial,
                    )
            }
        if (size < headerSize) {
            throw CborException(
                "Truncated $typeName header: expected $headerSize bytes for ${formatHexByte(unsignedInitial)}, got $size",
                offset = 0L,
                offendingByte = unsignedInitial,
            )
        }
        val declaredLength =
            when (headerSize) {
                1L -> (unsignedInitial and 0x1f).toULong()
                2L -> cbor.readByte(1L).toUByte().toULong()
                3L -> cbor.readShort(1L)
                5L -> cbor.readInt(1L)
                else -> cbor.readLong(1L)
            }
        if (declaredLength > Long.MAX_VALUE.toULong()) {
            throw CborException(
                "$typeName length $declaredLength exceeds supported address space (${formatHexByte(unsignedInitial)})",
                offset = 0L,
                offendingByte = unsignedInitial,
            )
        }
        val payloadLength = declaredLength.toLong()
        val availablePayload = size - headerSize
        if (availablePayload < payloadLength) {
            throw CborException(
                "Truncated $typeName slice: declared $payloadLength payload bytes ($headerSize-byte header), got $availablePayload payload bytes ($size total)",
                offset = 0L,
                offendingByte = unsignedInitial,
            )
        }
        if (availablePayload > payloadLength) {
            val expectedTotal = headerSize + payloadLength
            val trailing = cbor.readByte(expectedTotal).toInt() and 0xff
            throw CborException(
                "Invalid $typeName slice length: expected $expectedTotal bytes, got $size",
                offset = expectedTotal,
                offendingByte = trailing,
            )
        }
        if (validateUtf8) {
            validateUtf8Slice(cbor, headerSize, size) { reason, localOffset, offendingByte ->
                throw CborException(
                    "$reason in $typeName at offset $localOffset (${formatHexByte(offendingByte)})",
                    offset = localOffset,
                    offendingByte = offendingByte,
                )
            }
        }
        return headerSize
    }

    if (info != AdditionalInfo.INDEFINITE.value) {
        throw CborException(
            "Definite length header (${formatHexByte(unsignedInitial)}) cannot be used with chunked=true for $typeName",
            offset = 0L,
            offendingByte = unsignedInitial,
        )
    }
    var pos = 1L
    var chunkIndex = 0
    while (true) {
        if (pos >= size) {
            throw CborException(
                "Truncated indefinite $typeName slice: missing 0xff break after $chunkIndex chunks ($size bytes)",
                offset = size,
                offendingByte = unsignedInitial,
            )
        }
        val chunkStart = pos
        val chunkByte = cbor.readByte(pos++)
        val chunkUnsigned = chunkByte.toInt() and 0xff
        if (chunkUnsigned == 0xff) {
            if (pos != size) {
                val trailing = cbor.readByte(pos).toInt() and 0xff
                throw CborException(
                    "Invalid indefinite $typeName slice: trailing byte ${formatHexByte(trailing)} at offset $pos ($size bytes)",
                    offset = pos,
                    offendingByte = trailing,
                )
            }
            return 1L
        }
        val chunkMajor = CborMajorType.fromByte(chunkByte)
        val chunkInfo = chunkUnsigned and 0x1f
        if (chunkMajor != expectedMajorType || chunkInfo == AdditionalInfo.INDEFINITE.value) {
            throw CborException(
                "Invalid chunk in indefinite $typeName at offset $chunkStart (${formatHexByte(chunkUnsigned)})",
                offset = chunkStart,
                offendingByte = chunkUnsigned,
                containerPath = "$[chunk $chunkIndex]",
            )
        }
        if (chunkInfo in 28..30) {
            throw CborException(
                "Reserved additional information $chunkInfo in $typeName chunk at offset $chunkStart (${formatHexByte(chunkUnsigned)})",
                offset = chunkStart,
                offendingByte = chunkUnsigned,
                containerPath = "$[chunk $chunkIndex]",
            )
        }
        val argBytes =
            when (chunkInfo) {
                in 0..23 -> 0L
                24 -> 1L
                25 -> 2L
                26 -> 4L
                else -> 8L
            }
        if (size - pos < argBytes) {
            throw CborException(
                "Truncated chunk header in $typeName at offset $chunkStart ($size bytes)",
                offset = chunkStart,
                offendingByte = chunkUnsigned,
                containerPath = "$[chunk $chunkIndex]",
            )
        }
        val chunkLen =
            when (argBytes) {
                0L -> chunkInfo.toULong()
                1L -> cbor.readByte(pos).toUByte().toULong()
                2L -> cbor.readShort(pos)
                4L -> cbor.readInt(pos)
                else -> cbor.readLong(pos)
            }
        pos += argBytes
        if (chunkLen > (size - pos).toULong()) {
            throw CborException(
                "Truncated chunk payload in $typeName at offset $chunkStart: declared $chunkLen bytes, got ${size - pos}",
                offset = chunkStart,
                offendingByte = chunkUnsigned,
                containerPath = "$[chunk $chunkIndex]",
            )
        }
        val payloadEnd = pos + chunkLen.toLong()
        if (validateUtf8) {
            validateUtf8Slice(cbor, pos, payloadEnd) { reason, localOffset, offendingByte ->
                throw CborException(
                    "$reason in $typeName at offset $localOffset (${formatHexByte(offendingByte)})",
                    offset = localOffset,
                    offendingByte = offendingByte,
                    containerPath = "$[chunk $chunkIndex]",
                )
            }
        }
        pos = payloadEnd
        chunkIndex++
    }
}

internal fun validateContainerSlice(
    cbor: MemorySegment,
    expectedMajorType: CborMajorType,
    chunked: Boolean,
    typeName: String,
) {
    val size = cbor.byteSize()
    if (size == 0L) {
        throw CborException("Truncated $typeName slice: expected at least 1 byte, got 0", offset = 0L)
    }
    val initialByte = cbor.readByte(0L)
    val unsignedInitial = initialByte.toInt() and 0xff
    val actualMajor = CborMajorType.fromByte(initialByte)
    if (actualMajor != expectedMajorType) {
        throw CborException(
            "Expected $typeName major type $expectedMajorType, got $actualMajor (${formatHexByte(unsignedInitial)})",
            offset = 0L,
            offendingByte = unsignedInitial,
        )
    }
    val info = unsignedInitial and 0x1f
    if (chunked && info != AdditionalInfo.INDEFINITE.value) {
        throw CborException(
            "Definite length header (${formatHexByte(unsignedInitial)}) cannot be used with chunked=true for $typeName",
            offset = 0L,
            offendingByte = unsignedInitial,
        )
    }
    if (!chunked && info == AdditionalInfo.INDEFINITE.value) {
        throw CborException(
            "Indefinite length header (${formatHexByte(unsignedInitial)}) requires chunked=true for $typeName",
            offset = 0L,
            offendingByte = unsignedInitial,
        )
    }
    val reader = CborReader(cbor)
    try {
        reader.read()
    } catch (_: CborReader.Incomplete) {
        throw CborException(
            "Truncated $typeName slice at offset ${reader.position} ($size bytes)",
            offset = reader.position,
            offendingByte = unsignedInitial,
            containerPath = reader.currentContainerPath(),
        )
    }
    if (reader.position != size) {
        val trailing = cbor.readByte(reader.position).toInt() and 0xff
        throw CborException(
            "Invalid $typeName slice length: item ended at offset ${reader.position}, got $size bytes",
            offset = reader.position,
            offendingByte = trailing,
        )
    }
}

internal fun previewCborItem(
    item: CborDataItem,
    maxChars: Int = MAX_KEY_PREVIEW_CHARS,
): String {
    val sb = StringBuilder()
    appendItemPreview(sb, item, depth = 0, maxChars = maxChars)
    if (sb.length > maxChars) {
        sb.setLength(maxOf(0, maxChars - 3))
        sb.append("...")
    }
    return sb.toString()
}

internal fun simpleIdentifierOrNull(text: CborTextString): String? {
    if (text.tag != null) return null
    val sample = sampleTextString(text, maxChars = MAX_KEY_PREVIEW_STRING_CHARS + 1)
    if (sample.truncated || sample.text.isEmpty() || sample.text.length > MAX_KEY_PREVIEW_STRING_CHARS) return null
    val s = sample.text
    val first = s[0]
    if (!(first in 'a'..'z' || first in 'A'..'Z' || first == '_')) return null
    for (i in 1 until s.length) {
        val c = s[i]
        if (!(c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_')) return null
    }
    return s
}

private data class TextSample(val text: String, val truncated: Boolean)

private fun sampleTextString(
    item: CborTextString,
    maxChars: Int,
): TextSample {
    item.cachedValueOrNull()?.let { s ->
        return if (s.length <= maxChars) TextSample(s, false) else TextSample(s.substring(0, maxChars), true)
    }
    if (item.chunked) {
        val sb = StringBuilder()
        for (chunk in item.previewChunks()) {
            val part = sampleTextString(chunk, maxChars - sb.length)
            sb.append(part.text)
            if (part.truncated || sb.length >= maxChars) {
                val extra = part.truncated || sb.length > maxChars
                val capped = if (sb.length > maxChars) sb.substring(0, maxChars) else sb.toString()
                return TextSample(capped, extra)
            }
        }
        return TextSample(sb.toString(), false)
    }
    val slice = item.longByteBuffer.contentSlice()
    val totalBytes = slice.byteSize()
    if (totalBytes == 0L) return TextSample("", false)
    // At most 4 UTF-8 bytes per Unicode code point; read a bounded byte prefix.
    val maxBytes = minOf(totalBytes, (maxChars.toLong() + 1L) * 4L)
    var safeEnd = maxBytes
    if (safeEnd < totalBytes) {
        // Trim any incomplete multi-byte UTF-8 sequence at the cut boundary.
        var back = safeEnd - 1
        while (back >= 0 && safeEnd - back <= 4 && (slice.readByte(back).toInt() and 0xc0) == 0x80) {
            back--
        }
        if (back >= 0) {
            val lead = slice.readByte(back).toInt() and 0xff
            val seqLen =
                when (lead) {
                    in 0x00..0x7f -> 1
                    in 0xc2..0xdf -> 2
                    in 0xe0..0xef -> 3
                    in 0xf0..0xf4 -> 4
                    else -> 1
                }
            if (back + seqLen > safeEnd) {
                safeEnd = back
            }
        }
    }
    val decoded = slice.asSlice(0, safeEnd).toArray(ValueLayout.JAVA_BYTE).decodeToString()
    return if (decoded.length <= maxChars && safeEnd == totalBytes) {
        TextSample(decoded, false)
    } else {
        TextSample(decoded.take(maxChars), true)
    }
}

private fun appendItemPreview(
    sb: StringBuilder,
    item: CborDataItem,
    depth: Int,
    maxChars: Int,
) {
    if (sb.length >= maxChars) return
    var tagCount = 0
    var currentTag = item.tag
    val tags = if (currentTag != null) ArrayList<ULong>(4) else null
    var tagsTruncated = false
    while (currentTag != null) {
        if (tagCount < MAX_KEY_PREVIEW_DEPTH) {
            tags!!.add(currentTag.ulongValue)
            tagCount++
            currentTag = currentTag.tag
        } else {
            tagsTruncated = true
            break
        }
    }
    if (tags != null) {
        // Outermost tag is stored at the tail of the enclosing-tag chain.
        for (i in tags.lastIndex downTo 0) {
            sb.append(tags[i]).append('(')
        }
        if (tagsTruncated) {
            sb.append("...(")
        }
    }

    when (item) {
        is CborInteger -> sb.append(item.value)
        is CborTextString -> {
            val sample = sampleTextString(item, MAX_KEY_PREVIEW_STRING_CHARS)
            sb.append('"')
            for (ch in sample.text) {
                when (ch) {
                    '"' -> sb.append("\\\"")
                    '\\' -> sb.append("\\\\")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else ->
                        if (ch.code < 0x20) {
                            sb.append("\\u")
                            sb.append(ch.code.toString(16).padStart(4, '0'))
                        } else {
                            sb.append(ch)
                        }
                }
                if (sb.length >= maxChars) break
            }
            if (sample.truncated) sb.append("...")
            sb.append('"')
        }
        is CborByteString -> {
            sb.append("h'")
            var remainingBytes = MAX_KEY_PREVIEW_BYTES
            var moreBytes = false
            val digits = "0123456789abcdef"
            for (segment in item.previewSegments()) {
                val len = segment.byteSize()
                var idx = 0L
                while (idx < len) {
                    if (remainingBytes == 0) {
                        moreBytes = true
                        break
                    }
                    val b = segment.readByte(idx++).toInt() and 0xff
                    sb.append(digits[b ushr 4]).append(digits[b and 0x0f])
                    remainingBytes--
                }
                if (moreBytes) break
            }
            if (moreBytes) sb.append("...")
            sb.append('\'')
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
            if (v == 0.0 && v.toRawBits() == Long.MIN_VALUE) {
                sb.append("-0.0")
            } else {
                sb.append(v)
            }
        }
        is CborArray -> {
            val list = item.semanticItems()
            if (list.isEmpty()) {
                sb.append("[]")
            } else if (depth >= MAX_KEY_PREVIEW_DEPTH) {
                sb.append("[...]")
            } else {
                sb.append('[')
                val limit = minOf(list.size, MAX_KEY_PREVIEW_ITEMS)
                for (i in 0 until limit) {
                    if (i > 0) sb.append(", ")
                    appendItemPreview(sb, list[i], depth + 1, maxChars)
                    if (sb.length >= maxChars) break
                }
                if (list.size > limit) sb.append(", ...")
                sb.append(']')
            }
        }
        is CborMap -> {
            val entries = item.semanticItems()
            if (entries.isEmpty()) {
                sb.append("{}")
            } else if (depth >= MAX_KEY_PREVIEW_DEPTH) {
                sb.append("{...}")
            } else {
                sb.append('{')
                var index = 0
                for ((k, v) in entries) {
                    if (index >= MAX_KEY_PREVIEW_ITEMS) {
                        sb.append(", ...")
                        break
                    }
                    if (index > 0) sb.append(", ")
                    appendItemPreview(sb, k, depth + 1, maxChars)
                    sb.append(": ")
                    appendItemPreview(sb, v, depth + 1, maxChars)
                    index++
                    if (sb.length >= maxChars) break
                }
                sb.append('}')
            }
        }
        is CborTag -> sb.append("tag(").append(item.ulongValue).append(')')
        is CborOther -> sb.append(item.type.name.lowercase())
        else -> sb.append(item.cborTypeName("CborDataItem"))
    }

    if (tags != null) {
        if (tagsTruncated) sb.append(')')
        repeat(tags.size) { sb.append(')') }
    }
}
