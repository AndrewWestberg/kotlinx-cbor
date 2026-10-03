package kotlinx.cbor

import kotlinx.cbor.model.*
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout

/** A cursor over owned input; no coroutine or recursive call per data item. */
internal class CborReader(private var input: MemorySegment, private var pendingTag: CborTag? = null) {
    var position = 0L
        private set
    private val frames = ArrayList<Frame>()

    fun updateInput(input: MemorySegment) {
        this.input = input
    }

    internal class Incomplete : RuntimeException(null, null, false, false)

    private fun byte(): Int {
        if (position == input.byteSize()) throw Incomplete()
        return input.get(ValueLayout.JAVA_BYTE, position++).toInt() and 255
    }

    private fun argument(
        info: Int,
        decode: Boolean
    ): Long {
        if (info < 24) return info.toLong()
        val count =
            when (info) {
                24 -> 1
                25 -> 2
                26 -> 4
                27 -> 8
                else -> throw CborException("Reserved additional information: $info")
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

    private class Frame(val major: Int, val start: Long, val tag: CborTag?, var remaining: Long) {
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

        fun add(item: CborDataItem) {
            when (major) {
                2 -> bytes!!.add(item as CborByteString)
                3 -> texts!!.add(item as CborTextString)
                4 -> items!!.add(item)
                5 -> {
                    val pending = key
                    if (pending == null) {
                        key = item
                    } else {
                        if (pairs!!.put(pending, item) != null) throw CborException("Duplicate map key")
                        key = null
                        if (!indefinite) remaining--
                    }
                }
            }
            if (major == 4 && !indefinite) remaining--
        }

        fun finish(encoded: MemorySegment): CborDataItem =
            when (major) {
                2 -> CborByteString(null, tag, encoded, chunked = true, chunks = bytes!!)
                3 -> CborTextString(null, tag, encoded, chunked = true, chunks = texts!!)
                4 -> CborArray(items!!, tag, encoded, chunked = indefinite)
                else -> CborMap(pairs!!, tag, encoded, chunked = indefinite)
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
                    if (pendingTag != null || parent == null || !parent.indefinite || parent.key != null) {
                        throw CborException("Break outside an indefinite-length item or in a map value")
                    }
                    frames.removeAt(frames.lastIndex)
                    completed = parent.finish(slice(parent.start))
                } else {
                    if (parent != null && parent.major in 2..3 && (major != parent.major || info == 31)) {
                        throw CborException("Indefinite string chunks must be untagged definite strings of the same type")
                    }
                    if (info == 31 && major !in 2..5) throw CborException("Indefinite length is invalid for major type $major")
                    val value = if (info == 31) -1L else argument(info, major in 2..5 || (major == 7 && info == 24))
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
                                if (value < 0) throw CborException("String length exceeds supported address space")
                                if (value > input.byteSize() - position) throw Incomplete()
                                val payload = position
                                position += value
                                if (major == 3) validateUtf8(payload, position)
                                if (major == 2) CborByteString(null, itemTag, slice(start)) else CborTextString(null, itemTag, slice(start))
                            }
                            4, 5 -> {
                                if (info != 31 && (value < 0 || value > Int.MAX_VALUE)) {
                                    throw CborException("Collection length exceeds supported Kotlin collection size")
                                }
                                val frame = Frame(major, start, itemTag, value)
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
                                        if (value < 32) throw CborException("Two-byte simple value must be at least 32")
                                        CborSimpleValue(value.toByte(), itemTag, slice(start))
                                    }
                                    25 -> CborFloat(null, CborOtherType.IEEE_754_HALF_PRECISION_FLOAT, itemTag, slice(start))
                                    26 -> CborFloat(null, CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT, itemTag, slice(start))
                                    27 -> CborFloat(null, CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT, itemTag, slice(start))
                                    else -> throw CborException("Invalid simple value")
                                }
                        }
                }
                while (true) {
                    val frame = frames.lastOrNull() ?: return completed
                    frame.add(completed)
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
        end: Long
    ) {
        var p = start

        fun at(offset: Long) = input.get(ValueLayout.JAVA_BYTE, offset).toInt() and 255
        while (p < end) {
            val first = at(p++)
            if (first < 128) continue
            val count =
                when (first) {
                    in 0xc2..0xdf -> 1
                    in 0xe0..0xef -> 2
                    in 0xf0..0xf4 -> 3
                    else -> throw CborException("Invalid UTF-8 leading byte")
                }
            if (end - p < count) throw CborException("Truncated UTF-8 code point")
            val second = at(p)
            if ((first == 0xe0 && second < 0xa0) || (first == 0xed && second >= 0xa0) ||
                (first == 0xf0 && second < 0x90) || (first == 0xf4 && second >= 0x90)
            ) {
                throw CborException("Invalid UTF-8 scalar value")
            }
            repeat(count) {
                if (at(p++) !in 0x80..0xbf) throw CborException("Invalid UTF-8 continuation byte")
            }
        }
    }
}
