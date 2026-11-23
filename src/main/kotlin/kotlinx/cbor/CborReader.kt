package kotlinx.cbor

import kotlinx.cbor.model.*
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout

/** A cursor over owned input; no coroutine or recursive call per data item. */
internal class CborReader(
    private var input: MemorySegment,
    private var pendingTag: CborTag? = null,
    private val baseOffset: Long = 0L,
) {
    var position = 0L
        private set
    internal val streamPosition: Long
        get() = baseOffset + position
    private val frames = ArrayList<Frame>()

    fun updateInput(input: MemorySegment) {
        this.input = input
    }

    internal class Incomplete : RuntimeException(null, null, false, false)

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
        // Scalar models decode their slices once; the cursor only needs lengths and extended simple values.
        if (!decode) {
            position += count
            return 0
        }
        var result = 0L
        repeat(count) { result = (result shl 8) or byte().toLong() }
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

        fun finish(encoded: MemorySegment): CborDataItem =
            when (major) {
                2 -> CborByteString(TrustedSlice, tag, encoded, chunked = true, chunks = bytes!!)
                3 -> CborTextString(TrustedSlice, tag, encoded, chunked = true, chunks = texts!!)
                4 -> CborArray(TrustedSlice, items!!, tag, encoded, chunked = indefinite)
                else -> CborMap(TrustedSlice, pairs!!, tag, encoded, chunked = indefinite)
            }
    }

    fun read(): CborDataItem {
        while (true) {
            val start = position
            val previousTag = pendingTag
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
                    val value =
                        if (info == 31) {
                            -1L
                        } else {
                            argument(info, major in 2..5 || (major == 7 && info == 24), start, initial)
                        }
                    if (major == 6) {
                        pendingTag = CborTag(null, pendingTag, slice(start))
                        continue
                    }
                    val itemTag = pendingTag
                    pendingTag = null
                    completed =
                        when (major) {
                            0, 1 -> CborInteger(null, itemTag, slice(start))
                            2, 3 -> {
                                if (info == 31) {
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
                                    CborByteString(TrustedSlice, itemTag, slice(start))
                                } else {
                                    CborTextString(TrustedSlice, itemTag, slice(start))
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
                                val frame = Frame(major, start, itemTag, value, keyOffset = position)
                                if (value != 0L) {
                                    frames.add(frame)
                                    continue
                                }
                                frame.finish(slice(start))
                            }
                            else ->
                                when (info) {
                                    in 0..23 -> CborSimpleValue(value.toByte(), itemTag, slice(start))
                                    24 -> {
                                        if (value < 32) {
                                            fail(
                                                "Two-byte simple value $value must be at least 32",
                                                start + 1,
                                                value.toInt(),
                                            )
                                        }
                                        CborSimpleValue(value.toByte(), itemTag, slice(start))
                                    }
                                    25 -> CborFloat(null, CborOtherType.IEEE_754_HALF_PRECISION_FLOAT, itemTag, slice(start))
                                    26 -> CborFloat(null, CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT, itemTag, slice(start))
                                    27 -> CborFloat(null, CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT, itemTag, slice(start))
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
                                frame.key = completed
                            } else {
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
}
