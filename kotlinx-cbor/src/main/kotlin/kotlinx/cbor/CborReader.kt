package kotlinx.cbor

import kotlinx.cbor.model.*
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout

/** A cursor over owned input; no coroutine or recursive call per data item. */
internal class CborReader private constructor(
    rawInput: Any,
    private var pendingTag: CborTag?,
    private val baseOffset: Long,
    private val config: CborDecoderConfig,
) {
    private var input: MemorySegment = rawInput as MemorySegment

    @get:JvmSynthetic
    var position = 0L
        private set

    @get:JvmSynthetic
    internal val streamPosition: Long
        get() = baseOffset + position
    private val frames = ArrayList<Frame>()
    private var pendingTagDepth: Int = countTags(pendingTag)

    @JvmSynthetic
    fun updateInput(input: MemorySegment) {
        this.input = input
    }

    internal class Incomplete : RuntimeException(null, null, false, false)

    @JvmSynthetic
    internal fun currentContainerPath(frameCount: Int = frames.size): String {
        val count = frameCount.coerceIn(0, frames.size)
        if (count == 0) return "$"
        val sb = StringBuilder("$")
        if (count <= MAX_CONTAINER_PATH_DEPTH) {
            for (i in 0 until count) {
                appendFrameSegment(sb, frames[i])
                if (sb.length >= MAX_CONTAINER_PATH_CHARS) break
            }
        } else {
            val head = MAX_CONTAINER_PATH_DEPTH / 2
            val tail = MAX_CONTAINER_PATH_DEPTH - head
            for (i in 0 until head) {
                appendFrameSegment(sb, frames[i])
                if (sb.length >= MAX_CONTAINER_PATH_CHARS) break
            }
            if (sb.length < MAX_CONTAINER_PATH_CHARS) sb.append("...")
            for (i in count - tail until count) {
                if (sb.length >= MAX_CONTAINER_PATH_CHARS) break
                appendFrameSegment(sb, frames[i])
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
        frame: Frame,
    ) {
        when (frame.major) {
            2 -> sb.append("[chunk ").append(frame.bytes!!.size).append(']')
            3 -> sb.append("[chunk ").append(frame.texts!!.size).append(']')
            4 -> sb.append('[').append(frame.items!!.size).append(']')
            else -> {
                val pendingKey = frame.key
                if (pendingKey != null) {
                    val ident = (pendingKey as? CborTextString)?.let(::simpleIdentifierOrNull)
                    if (ident != null) {
                        sb.append('.').append(ident)
                    } else {
                        sb.append('[').append(previewCborItem(pendingKey, maxChars = 32)).append(']')
                    }
                } else {
                    sb.append("[key ").append(frame.pairs!!.size).append(']')
                }
            }
        }
    }

    private fun containerKind(major: Int): String =
        when (major) {
            2 -> "byte string"
            3 -> "text string"
            4 -> "array"
            else -> "map"
        }

    private fun fail(
        reason: String,
        localOffset: Long,
        offendingByte: Int,
        frameCount: Int = frames.size,
    ): Nothing {
        val streamOffset = baseOffset + localOffset
        val unsignedByte = offendingByte and 0xff
        val path = currentContainerPath(frameCount)
        throw CborException(
            message = "$reason at offset $streamOffset (${formatHexByte(unsignedByte)}) in $path",
            offset = streamOffset,
            offendingByte = unsignedByte,
            containerPath = path,
        )
    }

    private fun byte(): Int {
        if (position == input.byteSize()) throw Incomplete()
        return input.get(ValueLayout.JAVA_BYTE, position++).toInt() and 255
    }

    private fun argument(
        info: Int,
        decode: Boolean,
        start: Long,
        initial: Int,
        major: Int,
    ): Long {
        if (info < 24) return info.toLong()
        val count =
            when (info) {
                24 -> 1
                25 -> 2
                26 -> 4
                27 -> 8
                else -> fail("Reserved additional information $info", start, initial)
            }
        if (input.byteSize() - position < count) throw Incomplete()
        val mustDecode = decode || (config.requirePreferredSerialization && major != 7)
        if (!mustDecode) {
            position += count
            return 0
        }
        val result =
            when (count) {
                1 -> input.get(ValueLayout.JAVA_BYTE, position).toLong() and 0xffL
                2 -> java.lang.Short.reverseBytes(input.get(ValueLayout.JAVA_SHORT_UNALIGNED, position)).toLong() and 0xffffL
                4 -> Integer.reverseBytes(input.get(ValueLayout.JAVA_INT_UNALIGNED, position)).toLong() and 0xffffffffL
                else -> java.lang.Long.reverseBytes(input.get(ValueLayout.JAVA_LONG_UNALIGNED, position))
            }
        position += count
        if (config.requirePreferredSerialization && major != 7) {
            val unsigned = result.toULong()
            val preferred =
                when (info) {
                    24 -> unsigned >= 24uL
                    25 -> unsigned >= 256uL
                    26 -> unsigned >= 65536uL
                    else -> unsigned >= 4294967296uL
                }
            if (!preferred) {
                fail("Non-preferred encoding width for major type $major (value=$unsigned)", start, initial)
            }
        }
        return result
    }

    private fun slice(start: Long): MemorySegment = input.asSlice(start, position - start)

    private class Frame(
        val major: Int,
        val start: Long,
        val tag: CborTag?,
        var remaining: Long,
        var keyOffset: Long = 0L,
    ) {
        val indefinite = remaining == -1L
        val items =
            if (major == 4) {
                // Reserve only small arities; large declared lengths grow with actual parsed children.
                if (remaining in 0..23) ArrayList<CborDataItem>(remaining.toInt()) else ArrayList<CborDataItem>()
            } else {
                null
            }
        val pairs = if (major == 5) LinkedHashMap<CborDataItem, CborDataItem>() else null
        val bytes = if (major == 2) ArrayList<CborByteString>() else null
        val texts = if (major == 3) ArrayList<CborTextString>() else null
        var key: CborDataItem? = null
        var hasPrevKey: Boolean = false
        var prevKeyStart: Long = 0L
        var prevKeyEnd: Long = 0L

        fun finish(encoded: MemorySegment): CborDataItem =
            when (major) {
                2 -> CborByteString.trusted(tag, encoded, chunked = true, chunks = bytes!!)
                3 -> CborTextString.trusted(tag, encoded, chunked = true, chunks = texts!!)
                4 -> CborArray.trusted(items!!, tag, encoded, chunked = indefinite)
                else -> CborMap.trusted(pairs!!, tag, encoded, chunked = indefinite)
            }
    }

    @JvmSynthetic
    fun read(): CborDataItem {
        while (true) {
            val start = position
            val previousTag = pendingTag
            val previousTagDepth = pendingTagDepth
            try {
                val initial = byte()
                val major = initial ushr 5
                val info = initial and 31
                var completed: CborDataItem
                val parent = frames.lastOrNull()
                if (initial == 255) {
                    if (pendingTag != null) {
                        fail("Unexpected break after tag ${pendingTag!!.ulongValue}", start, initial)
                    }
                    if (parent == null) {
                        fail("Unexpected break at root", start, initial)
                    }
                    if (parent.key != null) {
                        fail("Unexpected break in map value", start, initial)
                    }
                    if (!parent.indefinite) {
                        fail("Unexpected break in definite-length ${containerKind(parent.major)}", start, initial)
                    }
                    frames.removeAt(frames.lastIndex)
                    if (parent.major == 2 &&
                        (config.validateBignumTags || config.requirePreferredSerialization) &&
                        parent.tag != null &&
                        (parent.tag.ulongValue == 2uL || parent.tag.ulongValue == 3uL)
                    ) {
                        var totalLen = 0L
                        var sawFirstByte = false
                        for (chunk in parent.bytes!!) {
                            val chunkSlice = chunk.longByteBuffer.asSlice()
                            val chunkLen = chunkSlice.byteSize()
                            if (chunkLen > 0 && !sawFirstByte) {
                                sawFirstByte = true
                                if ((chunkSlice.get(ValueLayout.JAVA_BYTE, 0L).toInt() and 0xff) == 0) {
                                    fail("Non-preferred leading zero byte in bignum tag ${parent.tag.ulongValue}", parent.start, initial)
                                }
                            }
                            totalLen += chunkLen
                        }
                        if (totalLen <= 8L) {
                            fail(
                                "Non-preferred bignum tag ${parent.tag.ulongValue}: payload ($totalLen bytes) fits in 64-bit integer",
                                parent.start,
                                initial,
                            )
                        }
                    }
                    completed = parent.finish(slice(parent.start))
                } else {
                    if (parent != null && parent.major in 2..3 && (major != parent.major || info == 31)) {
                        fail(
                            "Indefinite ${containerKind(parent.major)} chunks must be untagged definite strings of the same type",
                            start,
                            initial,
                        )
                    }
                    if (info == 31 && major !in 2..5) {
                        fail("Indefinite length is invalid for major type $major", start, initial)
                    }
                    if (info == 31 && !config.allowIndefiniteLength) {
                        fail("Indefinite-length encoding is disabled for ${containerKind(major)}", start, initial)
                    }
                    val value =
                        if (info == 31) {
                            -1L
                        } else {
                            argument(info, major != 7 || info == 24, start, initial, major)
                        }
                    if (major == 6) {
                        if (frames.size + pendingTagDepth + 1 > config.maxNestingDepth) {
                            fail("CBOR tag nesting depth exceeds maxNestingDepth (${config.maxNestingDepth})", start, initial)
                        }
                        pendingTag = CborTag.trusted(value.toULong(), pendingTag, slice(start))
                        pendingTagDepth++
                        continue
                    }
                    val itemTag = pendingTag
                    pendingTag = null
                    pendingTagDepth = 0
                    if ((config.validateBignumTags || config.requirePreferredSerialization) &&
                        itemTag != null &&
                        (itemTag.ulongValue == 2uL || itemTag.ulongValue == 3uL) &&
                        major != 2
                    ) {
                        fail("Bignum tag ${itemTag.ulongValue} requires a byte string, got major type $major", start, initial)
                    }
                    completed =
                        when (major) {
                            0 -> CborInteger.trusted(value.toULong(), CborMajorType.POSITIVE_INTEGER, itemTag, slice(start))
                            1 -> CborInteger.trusted(value.toULong(), CborMajorType.NEGATIVE_INTEGER, itemTag, slice(start))
                            2, 3 -> {
                                if (info == 31) {
                                    if (frames.size + 1 > config.maxNestingDepth) {
                                        fail(
                                            "CBOR container nesting depth exceeds maxNestingDepth (${config.maxNestingDepth})",
                                            start,
                                            initial,
                                        )
                                    }
                                    frames.add(Frame(major, start, itemTag, -1))
                                    continue
                                }
                                if (value < 0) {
                                    fail(
                                        "String length ${value.toULong()} exceeds supported address space",
                                        start,
                                        initial,
                                    )
                                }
                                if (value > input.byteSize() - position) throw Incomplete()
                                val payload = position
                                position += value
                                if (major == 3) validateUtf8(payload, position)
                                if (major == 2) {
                                    if ((config.validateBignumTags || config.requirePreferredSerialization) &&
                                        itemTag != null &&
                                        (itemTag.ulongValue == 2uL || itemTag.ulongValue == 3uL)
                                    ) {
                                        if (value > 0 && (input.get(ValueLayout.JAVA_BYTE, payload).toInt() and 0xff) == 0) {
                                            fail("Non-preferred leading zero byte in bignum tag ${itemTag.ulongValue}", payload, 0)
                                        }
                                        if (value <= 8) {
                                            fail(
                                                "Non-preferred bignum tag ${itemTag.ulongValue}: payload ($value bytes) fits in 64-bit integer",
                                                start,
                                                initial,
                                            )
                                        }
                                    }
                                    CborByteString.trusted(itemTag, slice(start))
                                } else {
                                    CborTextString.trusted(itemTag, slice(start))
                                }
                            }
                            4, 5 -> {
                                if (info != 31 && (value < 0 || value > Int.MAX_VALUE)) {
                                    fail(
                                        "Collection length ${value.toULong()} exceeds supported Kotlin collection size",
                                        start,
                                        initial,
                                    )
                                }
                                if (value != 0L && frames.size + 1 > config.maxNestingDepth) {
                                    fail(
                                        "CBOR container nesting depth exceeds maxNestingDepth (${config.maxNestingDepth})",
                                        start,
                                        initial,
                                    )
                                }
                                val frame = Frame(major, start, itemTag, value, keyOffset = position)
                                if (value != 0L) {
                                    frames.add(frame)
                                    continue
                                }
                                frame.finish(slice(start))
                            }
                            else ->
                                when (info) {
                                    in 0..23 ->
                                        CborSimpleValue.trusted(
                                            value.toByte(),
                                            CborOtherType.SIMPLE_VALUE,
                                            itemTag,
                                            slice(start),
                                        )
                                    24 -> {
                                        if (value < 32) {
                                            fail(
                                                "Two-byte simple value $value must be at least 32",
                                                start + 1,
                                                value.toInt(),
                                            )
                                        }
                                        CborSimpleValue.trusted(
                                            value.toByte(),
                                            CborOtherType.SIMPLE_VALUE_NEXT_BYTE,
                                            itemTag,
                                            slice(start),
                                        )
                                    }
                                    25 -> CborFloat.trusted(null, CborOtherType.IEEE_754_HALF_PRECISION_FLOAT, itemTag, slice(start))
                                    26 -> {
                                        val flt = CborFloat.trusted(null, CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT, itemTag, slice(start))
                                        if (config.requirePreferredSerialization && shortestFloatByteWidth(flt.value) < 4) {
                                            fail("Non-preferred float32 encoding for ${flt.value}", start, initial)
                                        }
                                        flt
                                    }
                                    27 -> {
                                        val dbl = CborFloat.trusted(null, CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT, itemTag, slice(start))
                                        if (config.requirePreferredSerialization && shortestFloatByteWidth(dbl.value) < 8) {
                                            fail("Non-preferred float64 encoding for ${dbl.value}", start, initial)
                                        }
                                        dbl
                                    }
                                    else -> fail("Invalid simple value", start, initial)
                                }
                        }
                }
                while (true) {
                    val frame = frames.lastOrNull() ?: return completed
                    when (frame.major) {
                        2 -> frame.bytes!!.add(completed as CborByteString)
                        3 -> frame.texts!!.add(completed as CborTextString)
                        4 -> {
                            frame.items!!.add(completed)
                            if (!frame.indefinite) frame.remaining--
                        }
                        5 -> {
                            val pending = frame.key
                            if (pending == null) {
                                val orderValidation = config.mapOrderValidation
                                if (orderValidation != null) {
                                    val keyStart = frame.keyOffset
                                    val keyEnd = position
                                    if (frame.hasPrevKey) {
                                        val cmp =
                                            compareEncodedSlices(
                                                input,
                                                frame.prevKeyStart,
                                                frame.prevKeyEnd,
                                                keyStart,
                                                keyEnd,
                                                orderValidation,
                                            )
                                        if (cmp >= 0) {
                                            val offending = input.get(ValueLayout.JAVA_BYTE, keyStart).toInt() and 0xff
                                            fail(
                                                reason = "Non-canonical map key order ($orderValidation) at key ${previewCborItem(completed)}",
                                                localOffset = keyStart,
                                                offendingByte = offending,
                                                frameCount = frames.size - 1,
                                            )
                                        }
                                    }
                                    frame.prevKeyStart = keyStart
                                    frame.prevKeyEnd = keyEnd
                                    frame.hasPrevKey = true
                                }
                                frame.key = completed
                            } else {
                                when (config.duplicateMapKeyPolicy) {
                                    DuplicateMapKeyPolicy.REJECT -> {
                                        if (frame.pairs!!.put(pending, completed) != null) {
                                            val keyPreview = previewCborItem(pending)
                                            val offending = input.get(ValueLayout.JAVA_BYTE, frame.keyOffset).toInt() and 0xff
                                            fail(
                                                reason = "Duplicate map key $keyPreview",
                                                localOffset = frame.keyOffset,
                                                offendingByte = offending,
                                                frameCount = frames.size - 1,
                                            )
                                        }
                                    }
                                    DuplicateMapKeyPolicy.KEEP_FIRST -> {
                                        frame.pairs!!.putIfAbsent(pending, completed)
                                    }
                                    DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST -> {
                                        frame.pairs!![pending] = completed
                                    }
                                }
                                frame.key = null
                                frame.keyOffset = position
                                if (!frame.indefinite) frame.remaining--
                            }
                        }
                    }
                    if (frame.indefinite || frame.remaining != 0L || frame.key != null) break
                    frames.removeAt(frames.lastIndex)
                    completed = frame.finish(slice(frame.start))
                }
            } catch (e: Incomplete) {
                position = start
                pendingTag = previousTag
                pendingTagDepth = previousTagDepth
                throw e
            }
        }
    }

    private fun validateUtf8(
        start: Long,
        end: Long,
    ) {
        validateUtf8Slice(input, start, end) { reason, localOffset, offendingByte ->
            fail(reason, localOffset, offendingByte)
        }
    }

    companion object {
        @JvmSynthetic
        internal operator fun invoke(
            input: MemorySegment,
            pendingTag: CborTag? = null,
            baseOffset: Long = 0L,
            config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        ): CborReader = CborReader(input, pendingTag, baseOffset, config)

        private fun countTags(tag: CborTag?): Int {
            var count = 0
            var current = tag
            while (current != null) {
                count++
                current = current.tag
            }
            return count
        }
    }
}
