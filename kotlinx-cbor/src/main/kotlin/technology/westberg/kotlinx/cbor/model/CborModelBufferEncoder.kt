package technology.westberg.kotlinx.cbor.model

import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.canonical.CanonicalMap
import technology.westberg.kotlinx.cbor.doubleToHalfBits
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.ByteOrder
import java.util.Arrays
import java.util.function.BiConsumer

private val MODEL_SHORT_BE: ValueLayout.OfShort =
    ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN)
private val MODEL_INT_BE: ValueLayout.OfInt =
    ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN)
private val MODEL_LONG_BE: ValueLayout.OfLong =
    ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN)

private const val INITIAL_MODEL_STACK: Int = 64
private const val MAX_POOLED_MODEL_STACK: Int = 4096
private const val MAX_CAPTURED_MAP_ENTRIES: Int = 4096

private const val FRAME_RAW_BYTE: Int = 1
private const val FRAME_ITEM: Int = 2
private const val FRAME_ARRAY_ARR: Int = 3
private const val FRAME_ARRAY_LIST: Int = 4
private const val FRAME_BYTE_CHUNKS: Int = 5
private const val FRAME_TEXT_CHUNKS: Int = 6
private const val FRAME_MAP_PAIRS: Int = 7
private const val FRAME_MAP_FLAT: Int = 8
private const val FRAME_MAP_KV: Int = 9
private const val FRAME_MAP_SNAP: Int = 10
private const val FRAME_MAP_ITER: Int = 11

private class ModelCursor : BiConsumer<CborDataItem, CborDataItem> {
    var inUse: Boolean = false
    var pooled: Boolean = false
    var startPos: Long = 0L
    var limitPos: Long = 0L
    var currentPos: Long = 0L
    var activeFlowOwner: CborDataItem? = null

    var frameKind: IntArray = IntArray(INITIAL_MODEL_STACK)
    var frameIdx: IntArray = IntArray(INITIAL_MODEL_STACK)
    var frameEnd: IntArray = IntArray(INITIAL_MODEL_STACK)
    var frameObj1: Array<Any?> = arrayOfNulls(INITIAL_MODEL_STACK)
    var frameObj2: Array<Any?> = arrayOfNulls(INITIAL_MODEL_STACK)
    var top: Int = 0
    var topHighWater: Int = 0

    var kvStack: Array<CborDataItem?> = arrayOfNulls(128)
    var kvTop: Int = 0
    var kvHighWater: Int = 0

    var tagStack: Array<CborTag?> = arrayOfNulls(16)

    override fun accept(
        k: CborDataItem,
        v: CborDataItem,
    ) {
        val t = kvTop
        if (t + 2 > kvStack.size) {
            val doubled = kvStack.size shl 1
            kvStack = kvStack.copyOf(if (doubled >= t + 2) doubled else t + 2)
        }
        kvStack[t] = k
        kvStack[t + 1] = v
        val next = t + 2
        kvTop = next
        if (next > kvHighWater) {
            kvHighWater = next
        }
    }

    fun captureMapEntries(
        entries: Map<CborDataItem, CborDataItem>,
        expectedCount: Int,
    ): Int {
        val base = kvTop
        val needed = base + (expectedCount shl 1)
        if (needed > kvStack.size) {
            var newCap = kvStack.size
            while (newCap < needed) {
                val doubled = newCap shl 1
                newCap = if (doubled > 0) doubled else needed
            }
            kvStack = kvStack.copyOf(newCap)
        }
        val targetMap = if (entries is LazySliceMutableMap) entries.ensureMaterialized() else entries
        targetMap.forEach(this)
        return base
    }

    fun pushFrame(
        kind: Int,
        idx: Int,
        end: Int,
        obj1: Any?,
        obj2: Any?,
    ) {
        val t = top
        if (t == frameKind.size) {
            val doubled = frameKind.size shl 1
            val newCap = if (doubled > 0) doubled else t + 1
            frameKind = frameKind.copyOf(newCap)
            frameIdx = frameIdx.copyOf(newCap)
            frameEnd = frameEnd.copyOf(newCap)
            frameObj1 = frameObj1.copyOf(newCap)
            frameObj2 = frameObj2.copyOf(newCap)
        }
        frameKind[t] = kind
        frameIdx[t] = idx
        frameEnd[t] = end
        frameObj1[t] = obj1
        frameObj2[t] = obj2
        val next = t + 1
        top = next
        if (next > topHighWater) {
            topHighWater = next
        }
    }

    fun resetAndRelease() {
        activeFlowOwner = null
        val hw = maxOf(top, topHighWater)
        if (hw > 0) {
            Arrays.fill(frameObj1, 0, minOf(hw, frameObj1.size), null)
            Arrays.fill(frameObj2, 0, minOf(hw, frameObj2.size), null)
            top = 0
            topHighWater = 0
        }
        if (frameKind.size > MAX_POOLED_MODEL_STACK) {
            frameKind = IntArray(INITIAL_MODEL_STACK)
            frameIdx = IntArray(INITIAL_MODEL_STACK)
            frameEnd = IntArray(INITIAL_MODEL_STACK)
            frameObj1 = arrayOfNulls(INITIAL_MODEL_STACK)
            frameObj2 = arrayOfNulls(INITIAL_MODEL_STACK)
        }
        val kHw = maxOf(kvTop, kvHighWater)
        if (kHw > 0) {
            Arrays.fill(kvStack, 0, minOf(kHw, kvStack.size), null)
            kvTop = 0
            kvHighWater = 0
        }
        if (kvStack.size > MAX_POOLED_MODEL_STACK) {
            kvStack = arrayOfNulls(128)
        }
        if (tagStack.size > 64) {
            tagStack = arrayOfNulls(16)
        } else {
            Arrays.fill(tagStack, null)
        }
        if (pooled) {
            pooled = false
            inUse = false
        }
    }
}

private val MODEL_CURSOR_POOL: ThreadLocal<ModelCursor> = ThreadLocal.withInitial { ModelCursor() }

private fun acquireModelCursor(
    startPos: Long,
    limitPos: Long,
): ModelCursor {
    val candidate = MODEL_CURSOR_POOL.get()
    val cursor =
        if (!candidate.inUse) {
            candidate.inUse = true
            candidate.pooled = true
            candidate
        } else {
            ModelCursor()
        }
    cursor.startPos = startPos
    cursor.limitPos = limitPos
    cursor.currentPos = startPos
    return cursor
}

private fun throwOverflow(
    pos: Long,
    limitPos: Long,
    needed: Long,
): Nothing {
    throw CborException(
        "LongByteBuffer overflow: attempted to write $needed byte(s) with ${limitPos - pos} byte(s) remaining (position=$pos, limit=$limitPos)",
    )
}

private fun ensureSegmentRoom(
    pos: Long,
    limitPos: Long,
    needed: Long,
) {
    if (needed < 0L || limitPos - pos < needed) {
        throwOverflow(pos, limitPos, needed)
    }
}

private fun validateWritableBuffer(buf: LongByteBuffer): MemorySegment {
    val seg = buf.internalSegment()
    if (seg.isReadOnly) {
        throw UnsupportedOperationException("LongByteBuffer is read-only")
    }
    val startPos = buf.position
    val limitPos = buf.limit
    if (startPos < 0L || limitPos < startPos || limitPos > seg.byteSize()) {
        throw CborException(
            "LongByteBuffer overflow: invalid bounds (position=$startPos, limit=$limitPos, segmentSize=${seg.byteSize()})",
        )
    }
    return seg
}

private fun allocateExactForModel(sizeU: ULong): LongByteBuffer =
    LongByteBuffer.allocate(if (sizeU > Long.MAX_VALUE.toULong()) -1L else sizeU.toLong())

private fun writeMinimalHeaderChecked(
    dst: MemorySegment,
    pos: Long,
    limitPos: Long,
    major: Int,
    argument: ULong,
): Long {
    val majorBits = major shl 5
    return when {
        argument < 24uL -> {
            ensureSegmentRoom(pos, limitPos, 1L)
            dst.set(ValueLayout.JAVA_BYTE, pos, (majorBits or argument.toInt()).toByte())
            pos + 1L
        }
        argument <= 0xFFuL -> {
            ensureSegmentRoom(pos, limitPos, 2L)
            dst.set(ValueLayout.JAVA_BYTE, pos, (majorBits or 24).toByte())
            dst.set(ValueLayout.JAVA_BYTE, pos + 1L, argument.toByte())
            pos + 2L
        }
        argument <= 0xFFFFuL -> {
            ensureSegmentRoom(pos, limitPos, 3L)
            dst.set(ValueLayout.JAVA_BYTE, pos, (majorBits or 25).toByte())
            dst.set(MODEL_SHORT_BE, pos + 1L, argument.toShort())
            pos + 3L
        }
        argument <= 0xFFFF_FFFFuL -> {
            ensureSegmentRoom(pos, limitPos, 5L)
            dst.set(ValueLayout.JAVA_BYTE, pos, (majorBits or 26).toByte())
            dst.set(MODEL_INT_BE, pos + 1L, argument.toInt())
            pos + 5L
        }
        else -> {
            ensureSegmentRoom(pos, limitPos, 9L)
            dst.set(ValueLayout.JAVA_BYTE, pos, (majorBits or 27).toByte())
            dst.set(MODEL_LONG_BE, pos + 1L, argument.toLong())
            pos + 9L
        }
    }
}

private fun writeDefiniteHeaderByInfoChecked(
    dst: MemorySegment,
    pos: Long,
    limitPos: Long,
    major: Int,
    argument: ULong,
    info: AdditionalInfo,
    ownerTypeName: String,
): Long {
    val majorBits = major shl 5
    return when (info) {
        AdditionalInfo.DIRECT -> {
            ensureSegmentRoom(pos, limitPos, 1L)
            dst.set(ValueLayout.JAVA_BYTE, pos, (majorBits or (argument.toInt() and 0x1f)).toByte())
            pos + 1L
        }
        AdditionalInfo.ONE_BYTE -> {
            ensureSegmentRoom(pos, limitPos, 2L)
            dst.set(ValueLayout.JAVA_BYTE, pos, (majorBits or 24).toByte())
            dst.set(ValueLayout.JAVA_BYTE, pos + 1L, argument.toByte())
            pos + 2L
        }
        AdditionalInfo.TWO_BYTES -> {
            ensureSegmentRoom(pos, limitPos, 3L)
            dst.set(ValueLayout.JAVA_BYTE, pos, (majorBits or 25).toByte())
            dst.set(MODEL_SHORT_BE, pos + 1L, argument.toShort())
            pos + 3L
        }
        AdditionalInfo.FOUR_BYTES -> {
            ensureSegmentRoom(pos, limitPos, 5L)
            dst.set(ValueLayout.JAVA_BYTE, pos, (majorBits or 26).toByte())
            dst.set(MODEL_INT_BE, pos + 1L, argument.toInt())
            pos + 5L
        }
        AdditionalInfo.EIGHT_BYTES -> {
            ensureSegmentRoom(pos, limitPos, 9L)
            dst.set(ValueLayout.JAVA_BYTE, pos, (majorBits or 27).toByte())
            dst.set(MODEL_LONG_BE, pos + 1L, argument.toLong())
            pos + 9L
        }
        AdditionalInfo.INDEFINITE,
        AdditionalInfo.RESERVED -> throw CborException("Invalid additional info for $ownerTypeName")
    }
}

private fun writeSingleTagChecked(
    tag: CborTag,
    dst: MemorySegment,
    pos: Long,
    limitPos: Long,
): Long {
    val code = tag.wireWidthCodeInt()
    if (code in 1..5) {
        val len = wireLenFromWidthCode(code).toLong()
        ensureSegmentRoom(pos, limitPos, len)
        return writeHeaderByWidthCodeToSegment(CborMajorType.TAG.value, tag.ulongValue, code, dst, pos)
    }
    return writeDefiniteHeaderByInfoChecked(
        dst = dst,
        pos = pos,
        limitPos = limitPos,
        major = CborMajorType.TAG.value,
        argument = tag.ulongValue,
        info = tag.additionalInfo,
        ownerTypeName = "CborTag",
    )
}

private fun writeTagChainStandaloneChecked(
    firstTag: CborTag?,
    dst: MemorySegment,
    pos: Long,
    limitPos: Long,
): Long {
    if (firstTag == null) return pos
    val second = firstTag.tag
    if (second == null) {
        return writeSingleTagChecked(firstTag, dst, pos, limitPos)
    }
    var arr = arrayOfNulls<CborTag>(8)
    var count = 0
    var cur: CborTag? = firstTag
    while (cur != null) {
        if (count == arr.size) {
            arr = arr.copyOf(arr.size shl 1)
        }
        arr[count++] = cur
        cur = cur.tag
    }
    var p = pos
    for (i in count - 1 downTo 0) {
        p = writeSingleTagChecked(arr[i]!!, dst, p, limitPos)
    }
    return p
}

private fun writeTagChainCursorChecked(
    cursor: ModelCursor,
    firstTag: CborTag?,
    dst: MemorySegment,
    pos: Long,
    limitPos: Long,
): Long {
    if (firstTag == null) return pos
    val second = firstTag.tag
    if (second == null) {
        return writeSingleTagChecked(firstTag, dst, pos, limitPos)
    }
    var arr = cursor.tagStack
    var count = 0
    var cur: CborTag? = firstTag
    while (cur != null) {
        if (count == arr.size) {
            arr = arr.copyOf(arr.size shl 1)
            cursor.tagStack = arr
        }
        arr[count++] = cur
        cur = cur.tag
    }
    var p = pos
    for (i in count - 1 downTo 0) {
        val t = arr[i]!!
        arr[i] = null
        p = writeSingleTagChecked(t, dst, p, limitPos)
    }
    return p
}

private fun writeOtherBodyChecked(
    self: CborOther,
    dst: MemorySegment,
    pos: Long,
    limitPos: Long,
): Long =
    when (self) {
        is CborSimpleValue -> {
            if (self.cborSimpleValueType == CborSimpleValueType.RESERVED) {
                throw CborException("Reserved simple value type")
            }
            val info =
                when (self.type) {
                    CborOtherType.SIMPLE_VALUE -> AdditionalInfo.DIRECT
                    CborOtherType.SIMPLE_VALUE_NEXT_BYTE -> AdditionalInfo.ONE_BYTE
                    else -> throw CborException("Invalid simple value encoding type: ${self.type}")
                }
            writeDefiniteHeaderByInfoChecked(
                dst = dst,
                pos = pos,
                limitPos = limitPos,
                major = CborMajorType.OTHER.value,
                argument = self.unsignedValue.toULong(),
                info = info,
                ownerTypeName = "CborSimpleValue",
            )
        }
        is CborFloat -> {
            when (self.type) {
                CborOtherType.IEEE_754_HALF_PRECISION_FLOAT ->
                    writeDefiniteHeaderByInfoChecked(
                        dst = dst,
                        pos = pos,
                        limitPos = limitPos,
                        major = CborMajorType.OTHER.value,
                        argument = doubleToHalfBits(self.value).toULong(),
                        info = AdditionalInfo.TWO_BYTES,
                        ownerTypeName = "CborFloat",
                    )
                CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT ->
                    writeDefiniteHeaderByInfoChecked(
                        dst = dst,
                        pos = pos,
                        limitPos = limitPos,
                        major = CborMajorType.OTHER.value,
                        argument = self.floatRawBits().toUInt().toULong(),
                        info = AdditionalInfo.FOUR_BYTES,
                        ownerTypeName = "CborFloat",
                    )
                CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT ->
                    writeDefiniteHeaderByInfoChecked(
                        dst = dst,
                        pos = pos,
                        limitPos = limitPos,
                        major = CborMajorType.OTHER.value,
                        argument = self.value.toRawBits().toULong(),
                        info = AdditionalInfo.EIGHT_BYTES,
                        ownerTypeName = "CborFloat",
                    )
                else -> throw CborException("Invalid float encoding type: ${self.type}")
            }
        }
    }

private fun copyMultiSlabPayloadChecked(
    slab: MultiSlabSlice,
    skipHeaderBytes: Long,
    payloadLen: Long,
    dst: MemorySegment,
    pos: Long,
    limitPos: Long,
): Long {
    ensureSegmentRoom(pos, limitPos, payloadLen)
    var skip = skipHeaderBytes
    var p = pos
    for (seg in slab.segments) {
        val segLen = seg.byteSize()
        if (skip >= segLen) {
            skip -= segLen
            continue
        }
        val copyLen = segLen - skip
        if (copyLen > 0L) {
            MemorySegment.copy(seg, skip, dst, p, copyLen)
            p += copyLen
        }
        skip = 0L
    }
    return p
}

private fun writeDefiniteByteStringChecked(
    item: CborByteString,
    dst: MemorySegment,
    heapArr: ByteArray?,
    pos: Long,
    limitPos: Long,
): Long {
    val cached = item.cachedBufferOrNull()
    if (cached != null) {
        val len = cached.limit
        val p = writeMinimalHeaderChecked(dst, pos, limitPos, 2, len.toULong())
        ensureSegmentRoom(p, limitPos, len)
        if (len > 0L) {
            MemorySegment.copy(cached.internalSegment(), 0L, dst, p, len)
        }
        return p + len
    }
    val rawArr = item.rawPayloadByteArrayOrNull()
    if (rawArr != null) {
        val len = item.rawPayloadByteArrayLength()
        val p = writeMinimalHeaderChecked(dst, pos, limitPos, 2, len.toULong())
        ensureSegmentRoom(p, limitPos, len.toLong())
        if (len > 0) {
            if (heapArr != null) {
                System.arraycopy(rawArr, item.rawPayloadByteArrayOffset(), heapArr, p.toInt(), len)
            } else {
                MemorySegment.copy(rawArr, item.rawPayloadByteArrayOffset(), dst, ValueLayout.JAVA_BYTE, p, len)
            }
        }
        return p + len.toLong()
    }
    when (val wire = item.rawWireOrNull()) {
        is MemorySegment -> {
            val baseOff = item.rawWireOffset().toLong()
            val totalLen = if (item.rawWireLength() >= 0) item.rawWireLength().toLong() else wire.byteSize()
            val hdr = definiteHeaderLengthFromFirstByte(wire.get(ValueLayout.JAVA_BYTE, baseOff), "Invalid byte string header")
            val len = totalLen - hdr
            val p = writeMinimalHeaderChecked(dst, pos, limitPos, 2, len.toULong())
            ensureSegmentRoom(p, limitPos, len)
            if (len > 0L) {
                MemorySegment.copy(wire, baseOff + hdr, dst, p, len)
            }
            return p + len
        }
        is MultiSlabSlice -> {
            val hdr = definiteHeaderLengthFromFirstByte(wire.firstByte, "Invalid byte string header")
            val len = wire.byteLength - hdr
            val p = writeMinimalHeaderChecked(dst, pos, limitPos, 2, len.toULong())
            return copyMultiSlabPayloadChecked(wire, hdr, len, dst, p, limitPos)
        }
    }
    val lb = item.longByteBuffer
    val len = lb.limit
    val p = writeMinimalHeaderChecked(dst, pos, limitPos, 2, len.toULong())
    ensureSegmentRoom(p, limitPos, len)
    if (len > 0L) {
        MemorySegment.copy(lb.internalSegment(), 0L, dst, p, len)
    }
    return p + len
}

private fun modelUtf8ByteLength(text: String): Long {
    val n = text.length
    var i = 0
    while (i < n && text[i].code < 0x80) {
        i++
    }
    if (i == n) return n.toLong()
    var bytes = i.toLong()
    while (i < n) {
        val code = text[i++].code
        when {
            code < 0x80 -> bytes += 1L
            code < 0x800 -> bytes += 2L
            code < 0xD800 || code > 0xDFFF -> bytes += 3L
            code <= 0xDBFF -> {
                if (i >= n) throw CborException("Invalid UTF-8 string in CborTextString")
                val low = text[i].code
                if (low < 0xDC00 || low > 0xDFFF) throw CborException("Invalid UTF-8 string in CborTextString")
                i++
                bytes += 4L
            }
            else -> throw CborException("Invalid UTF-8 string in CborTextString")
        }
    }
    return bytes
}

@Suppress("DEPRECATION", "PLATFORM_CLASS_MAPPED_TO_KOTLIN")
private fun writeModelAsciiToByteArray(
    text: String,
    dst: ByteArray,
    startPos: Int,
): Int {
    val n = text.length
    if (n > 0) {
        (text as java.lang.String).getBytes(0, n, dst, startPos)
    }
    return startPos + n
}

@Suppress("DEPRECATION", "PLATFORM_CLASS_MAPPED_TO_KOTLIN")
private fun writeModelUtf8ToByteArray(
    text: String,
    dst: ByteArray,
    startPos: Int,
): Int {
    val n = text.length
    var i = 0
    while (i < n && text[i].code < 0x80) {
        i++
    }
    var p = startPos
    if (i > 0) {
        (text as java.lang.String).getBytes(0, i, dst, p)
        p += i
    }
    while (i < n) {
        val code = text[i++].code
        when {
            code < 0x80 -> {
                dst[p++] = code.toByte()
                if (i < n && text[i].code < 0x80) {
                    val runStart = i
                    i++
                    while (i < n && text[i].code < 0x80) {
                        i++
                    }
                    (text as java.lang.String).getBytes(runStart, i, dst, p)
                    p += i - runStart
                }
            }
            code < 0x800 -> {
                dst[p++] = (0xC0 or (code ushr 6)).toByte()
                dst[p++] = (0x80 or (code and 0x3F)).toByte()
            }
            code < 0xD800 || code > 0xDFFF -> {
                dst[p++] = (0xE0 or (code ushr 12)).toByte()
                dst[p++] = (0x80 or ((code ushr 6) and 0x3F)).toByte()
                dst[p++] = (0x80 or (code and 0x3F)).toByte()
            }
            else -> {
                val low = text[i++].code
                val cp = ((code - 0xD800) shl 10) + (low - 0xDC00) + 0x10000
                dst[p++] = (0xF0 or (cp ushr 18)).toByte()
                dst[p++] = (0x80 or ((cp ushr 12) and 0x3F)).toByte()
                dst[p++] = (0x80 or ((cp ushr 6) and 0x3F)).toByte()
                dst[p++] = (0x80 or (cp and 0x3F)).toByte()
            }
        }
    }
    return p
}

private fun writeModelUtf8ToSegment(
    text: String,
    dst: MemorySegment,
    startPos: Long,
    asciiOnly: Boolean,
): Long {
    val n = text.length
    if (asciiOnly) {
        for (i in 0 until n) {
            dst.set(ValueLayout.JAVA_BYTE, startPos + i.toLong(), text[i].code.toByte())
        }
        return startPos + n.toLong()
    }
    var p = startPos
    var i = 0
    while (i < n) {
        val code = text[i].code
        if (code >= 0x80) break
        dst.set(ValueLayout.JAVA_BYTE, p++, code.toByte())
        i++
    }
    while (i < n) {
        val code = text[i++].code
        when {
            code < 0x80 -> dst.set(ValueLayout.JAVA_BYTE, p++, code.toByte())
            code < 0x800 -> {
                dst.set(ValueLayout.JAVA_BYTE, p++, (0xC0 or (code ushr 6)).toByte())
                dst.set(ValueLayout.JAVA_BYTE, p++, (0x80 or (code and 0x3F)).toByte())
            }
            code < 0xD800 || code > 0xDFFF -> {
                dst.set(ValueLayout.JAVA_BYTE, p++, (0xE0 or (code ushr 12)).toByte())
                dst.set(ValueLayout.JAVA_BYTE, p++, (0x80 or ((code ushr 6) and 0x3F)).toByte())
                dst.set(ValueLayout.JAVA_BYTE, p++, (0x80 or (code and 0x3F)).toByte())
            }
            else -> {
                val low = text[i++].code
                val cp = ((code - 0xD800) shl 10) + (low - 0xDC00) + 0x10000
                dst.set(ValueLayout.JAVA_BYTE, p++, (0xF0 or (cp ushr 18)).toByte())
                dst.set(ValueLayout.JAVA_BYTE, p++, (0x80 or ((cp ushr 12) and 0x3F)).toByte())
                dst.set(ValueLayout.JAVA_BYTE, p++, (0x80 or ((cp ushr 6) and 0x3F)).toByte())
                dst.set(ValueLayout.JAVA_BYTE, p++, (0x80 or (cp and 0x3F)).toByte())
            }
        }
    }
    return p
}

private fun writeDefiniteTextStringChecked(
    item: CborTextString,
    dst: MemorySegment,
    heapArr: ByteArray?,
    pos: Long,
    limitPos: Long,
): Long {
    val cached = item.cachedBufferOrNull()
    if (cached != null) {
        val len = cached.limit
        val p = writeMinimalHeaderChecked(dst, pos, limitPos, 3, len.toULong())
        ensureSegmentRoom(p, limitPos, len)
        if (len > 0L) {
            MemorySegment.copy(cached.internalSegment(), 0L, dst, p, len)
        }
        return p + len
    }
    val rawArr = item.rawPayloadByteArrayOrNull()
    if (rawArr != null) {
        val len = item.rawPayloadByteArrayLength()
        val p = writeMinimalHeaderChecked(dst, pos, limitPos, 3, len.toULong())
        ensureSegmentRoom(p, limitPos, len.toLong())
        if (len > 0) {
            if (heapArr != null) {
                System.arraycopy(rawArr, item.rawPayloadByteArrayOffset(), heapArr, p.toInt(), len)
            } else {
                MemorySegment.copy(rawArr, item.rawPayloadByteArrayOffset(), dst, ValueLayout.JAVA_BYTE, p, len)
            }
        }
        return p + len.toLong()
    }
    when (val wire = item.rawWireOrNull()) {
        is MemorySegment -> {
            val baseOff = item.rawWireOffset().toLong()
            val totalLen = if (item.rawWireLength() >= 0) item.rawWireLength().toLong() else wire.byteSize()
            val hdr = definiteHeaderLengthFromFirstByte(wire.get(ValueLayout.JAVA_BYTE, baseOff), "Invalid text string header")
            val len = totalLen - hdr
            val p = writeMinimalHeaderChecked(dst, pos, limitPos, 3, len.toULong())
            ensureSegmentRoom(p, limitPos, len)
            if (len > 0L) {
                MemorySegment.copy(wire, baseOff + hdr, dst, p, len)
            }
            return p + len
        }
        is MultiSlabSlice -> {
            val hdr = definiteHeaderLengthFromFirstByte(wire.firstByte, "Invalid text string header")
            val len = wire.byteLength - hdr
            val p = writeMinimalHeaderChecked(dst, pos, limitPos, 3, len.toULong())
            return copyMultiSlabPayloadChecked(wire, hdr, len, dst, p, limitPos)
        }
    }
    val text = requireNotNull(item.cachedValueOrNull()) { "value or cbor must be non-null" }
    var utf8Len = item.cachedUtf8LengthOrNegative()
    if (utf8Len < 0L) {
        utf8Len = modelUtf8ByteLength(text)
        item.cacheUtf8Length(utf8Len)
    }
    val p = writeMinimalHeaderChecked(dst, pos, limitPos, 3, utf8Len.toULong())
    ensureSegmentRoom(p, limitPos, utf8Len)
    val asciiOnly = utf8Len == text.length.toLong()
    return if (heapArr != null) {
        if (asciiOnly) {
            writeModelAsciiToByteArray(text, heapArr, p.toInt()).toLong()
        } else {
            writeModelUtf8ToByteArray(text, heapArr, p.toInt()).toLong()
        }
    } else {
        writeModelUtf8ToSegment(text, dst, p, asciiOnly)
    }
}

private fun writeChunkByteItemChecked(
    chunk: CborByteString,
    dst: MemorySegment,
    heapArr: ByteArray?,
    pos: Long,
    limitPos: Long,
): Long {
    require(!chunk.chunked && chunk.tag == null) { "Byte string chunks must be untagged and definite" }
    if (chunk.hasRawWire) {
        val rawLen = chunk.rawByteSizeOrNull()!!
        ensureSegmentRoom(pos, limitPos, rawLen)
        return chunk.writeRawWireToSegment(dst, pos)
    }
    return writeDefiniteByteStringChecked(chunk, dst, heapArr, pos, limitPos)
}

private fun writeChunkTextItemChecked(
    chunk: CborTextString,
    dst: MemorySegment,
    heapArr: ByteArray?,
    pos: Long,
    limitPos: Long,
): Long {
    require(!chunk.chunked && chunk.tag == null) { "Text string chunks must be untagged and definite" }
    if (chunk.hasRawWire) {
        val rawLen = chunk.rawByteSizeOrNull()!!
        ensureSegmentRoom(pos, limitPos, rawLen)
        return chunk.writeRawWireToSegment(dst, pos)
    }
    return writeDefiniteTextStringChecked(chunk, dst, heapArr, pos, limitPos)
}

private fun pushMapBodyToCursor(
    cursor: ModelCursor,
    map: CborMap,
    dst: MemorySegment,
    pos: Long,
    limitPos: Long,
): Long {
    val pairs = map.internalEntryPairs()
    if (map.chunked) {
        ensureSegmentRoom(pos, limitPos, 1L)
        dst.set(ValueLayout.JAVA_BYTE, pos, 0xbf.toByte())
        val p = pos + 1L
        cursor.pushFrame(FRAME_RAW_BYTE, 0xff, 0, null, null)
        if (pairs != null) {
            if (pairs.isNotEmpty()) {
                cursor.pushFrame(FRAME_MAP_PAIRS, 0, pairs.size, pairs, null)
            }
            return p
        }
        if (map.streamingFlowOrNull() != null) {
            cursor.activeFlowOwner = map
            return p
        }
        val kvs = map.flatKvsOrNull()
        if (kvs != null) {
            if (kvs.isNotEmpty()) {
                cursor.pushFrame(FRAME_MAP_FLAT, 0, kvs.size, kvs, null)
            }
            return p
        }
        val backing = map.mapStorageOrNull()!!
        return enqueueBackingMapEntries(cursor, backing, p)
    }

    if (pairs != null) {
        val count = pairs.size
        val info = AdditionalInfo.ofWidthIndicator(map.headerWidthIndicator.toInt(), count.toULong())
        val p = writeDefiniteHeaderByInfoChecked(dst, pos, limitPos, 5, count.toULong(), info, "CborMap")
        if (count > 0) {
            cursor.pushFrame(FRAME_MAP_PAIRS, 0, count, pairs, null)
        }
        return p
    }
    val kvs = map.flatKvsOrNull()
    if (kvs != null) {
        val count = kvs.size ushr 1
        val info = AdditionalInfo.ofWidthIndicator(map.headerWidthIndicator.toInt(), count.toULong())
        val p = writeDefiniteHeaderByInfoChecked(dst, pos, limitPos, 5, count.toULong(), info, "CborMap")
        if (kvs.isNotEmpty()) {
            cursor.pushFrame(FRAME_MAP_FLAT, 0, kvs.size, kvs, null)
        }
        return p
    }
    val backing = map.mapStorageOrNull()!!
    val count = backing.size
    val info = AdditionalInfo.ofWidthIndicator(map.headerWidthIndicator.toInt(), count.toULong())
    val p = writeDefiniteHeaderByInfoChecked(dst, pos, limitPos, 5, count.toULong(), info, "CborMap")
    if (count == 0) return p
    return enqueueBackingMapEntries(cursor, backing, p)
}

private fun enqueueBackingMapEntries(
    cursor: ModelCursor,
    backing: MutableMap<CborDataItem, CborDataItem>,
    pos: Long,
): Long {
    if (backing is CanonicalMap && backing.hasCleanSnapshot()) {
        val snapCount = backing.cleanSnapshotCount()
        if (snapCount > 0) {
            cursor.pushFrame(
                FRAME_MAP_SNAP,
                0,
                snapCount,
                backing.cleanSnapshotKeysOrNull()!!,
                backing.cleanSnapshotValuesOrNull()!!,
            )
        }
        return pos
    }
    val sz = backing.size
    if (sz == 0) return pos
    if (sz <= MAX_CAPTURED_MAP_ENTRIES) {
        val base = cursor.captureMapEntries(backing, sz)
        val end = cursor.kvTop
        if (end > base) {
            cursor.pushFrame(FRAME_MAP_KV, base, end, backing, null)
        }
    } else {
        cursor.pushFrame(FRAME_MAP_ITER, 0, 0, backing.entries.iterator(), null)
    }
    return pos
}

private fun emitOrExpandModelItem(
    cursor: ModelCursor,
    cur: CborDataItem,
    dst: MemorySegment,
    heapArr: ByteArray?,
    pos: Long,
    limitPos: Long,
): Long {
    val pAfterTags = writeTagChainCursorChecked(cursor, cur.tag, dst, pos, limitPos)
    if (cur.hasRawWire) {
        val rawLen = cur.rawByteSizeOrNull()!!
        ensureSegmentRoom(pAfterTags, limitPos, rawLen)
        return cur.writeRawWireToSegment(dst, pAfterTags)
    }
    return when (cur) {
        is CborDiscreteNumber ->
            writeMinimalHeaderChecked(dst, pAfterTags, limitPos, cur.majorType.value, cur.ulongValue)
        is CborOther ->
            writeOtherBodyChecked(cur, dst, pAfterTags, limitPos)
        is CborByteString -> {
            if (!cur.chunked) {
                writeDefiniteByteStringChecked(cur, dst, heapArr, pAfterTags, limitPos)
            } else {
                ensureSegmentRoom(pAfterTags, limitPos, 1L)
                dst.set(ValueLayout.JAVA_BYTE, pAfterTags, 0x5f.toByte())
                val p = pAfterTags + 1L
                cursor.pushFrame(FRAME_RAW_BYTE, 0xff, 0, null, null)
                if (cur.streamingFlowOrNull() != null) {
                    cursor.activeFlowOwner = cur
                    p
                } else {
                    val chunks = cur.nonStreamingChunksOrNull()
                    if (chunks != null && chunks.isNotEmpty()) {
                        cursor.pushFrame(FRAME_BYTE_CHUNKS, 0, chunks.size, chunks, null)
                    }
                    p
                }
            }
        }
        is CborTextString -> {
            if (!cur.chunked) {
                writeDefiniteTextStringChecked(cur, dst, heapArr, pAfterTags, limitPos)
            } else {
                ensureSegmentRoom(pAfterTags, limitPos, 1L)
                dst.set(ValueLayout.JAVA_BYTE, pAfterTags, 0x7f.toByte())
                val p = pAfterTags + 1L
                cursor.pushFrame(FRAME_RAW_BYTE, 0xff, 0, null, null)
                if (cur.streamingFlowOrNull() != null) {
                    cursor.activeFlowOwner = cur
                    p
                } else {
                    val chunks = cur.nonStreamingChunksOrNull()
                    if (chunks != null && chunks.isNotEmpty()) {
                        cursor.pushFrame(FRAME_TEXT_CHUNKS, 0, chunks.size, chunks, null)
                    }
                    p
                }
            }
        }
        is CborArray -> {
            if (cur.chunked) {
                ensureSegmentRoom(pAfterTags, limitPos, 1L)
                dst.set(ValueLayout.JAVA_BYTE, pAfterTags, 0x9f.toByte())
                val p = pAfterTags + 1L
                cursor.pushFrame(FRAME_RAW_BYTE, 0xff, 0, null, null)
                if (cur.streamingFlowOrNull() != null) {
                    cursor.activeFlowOwner = cur
                    p
                } else {
                    val arr = cur.rawArrayOrNull()
                    if (arr != null) {
                        if (arr.isNotEmpty()) {
                            cursor.pushFrame(FRAME_ARRAY_ARR, 0, arr.size, arr, null)
                        }
                    } else {
                        val list = cur.rawListOrNull()!!
                        if (list.isNotEmpty()) {
                            cursor.pushFrame(FRAME_ARRAY_LIST, 0, list.size, list, null)
                        }
                    }
                    p
                }
            } else {
                val arr = cur.rawArrayOrNull()
                if (arr != null) {
                    val sz = arr.size
                    val info = AdditionalInfo.ofWidthIndicator(cur.headerWidthIndicator.toInt(), sz.toULong())
                    val p = writeDefiniteHeaderByInfoChecked(dst, pAfterTags, limitPos, 4, sz.toULong(), info, "CborArray")
                    if (sz > 0) {
                        cursor.pushFrame(FRAME_ARRAY_ARR, 0, sz, arr, null)
                    }
                    p
                } else {
                    val list = cur.rawListOrNull()!!
                    val sz = list.size
                    val info = AdditionalInfo.ofWidthIndicator(cur.headerWidthIndicator.toInt(), sz.toULong())
                    val p = writeDefiniteHeaderByInfoChecked(dst, pAfterTags, limitPos, 4, sz.toULong(), info, "CborArray")
                    if (sz > 0) {
                        cursor.pushFrame(FRAME_ARRAY_LIST, 0, sz, list, null)
                    }
                    p
                }
            }
        }
        is CborMap -> pushMapBodyToCursor(cursor, cur, dst, pAfterTags, limitPos)
    }
}

@Suppress("UNCHECKED_CAST")
private fun drainCursorUntilBaseOrFlow(
    cursor: ModelCursor,
    baseTop: Int,
    dst: MemorySegment,
    heapArr: ByteArray?,
    limitPos: Long,
): Boolean {
    var p = cursor.currentPos
    while (cursor.top > baseTop) {
        if (cursor.activeFlowOwner != null) {
            cursor.currentPos = p
            return false
        }
        val t = cursor.top - 1
        when (cursor.frameKind[t]) {
            FRAME_RAW_BYTE -> {
                val b = cursor.frameIdx[t].toByte()
                cursor.top = t
                ensureSegmentRoom(p, limitPos, 1L)
                dst.set(ValueLayout.JAVA_BYTE, p++, b)
            }
            FRAME_ITEM -> {
                val item = cursor.frameObj1[t] as CborDataItem
                cursor.frameObj1[t] = null
                cursor.top = t
                p = emitOrExpandModelItem(cursor, item, dst, heapArr, p, limitPos)
            }
            FRAME_ARRAY_ARR -> {
                val idx = cursor.frameIdx[t]
                val end = cursor.frameEnd[t]
                val arr = cursor.frameObj1[t] as Array<CborDataItem>
                val nextIdx = idx + 1
                if (nextIdx >= end) {
                    cursor.frameObj1[t] = null
                    cursor.top = t
                } else {
                    cursor.frameIdx[t] = nextIdx
                }
                p = emitOrExpandModelItem(cursor, arr[idx], dst, heapArr, p, limitPos)
            }
            FRAME_ARRAY_LIST -> {
                val idx = cursor.frameIdx[t]
                val end = cursor.frameEnd[t]
                val list = cursor.frameObj1[t] as List<CborDataItem>
                val nextIdx = idx + 1
                if (nextIdx >= end) {
                    cursor.frameObj1[t] = null
                    cursor.top = t
                } else {
                    cursor.frameIdx[t] = nextIdx
                }
                p = emitOrExpandModelItem(cursor, list[idx], dst, heapArr, p, limitPos)
            }
            FRAME_BYTE_CHUNKS -> {
                val idx = cursor.frameIdx[t]
                val end = cursor.frameEnd[t]
                val list = cursor.frameObj1[t] as List<CborByteString>
                val nextIdx = idx + 1
                if (nextIdx >= end) {
                    cursor.frameObj1[t] = null
                    cursor.top = t
                } else {
                    cursor.frameIdx[t] = nextIdx
                }
                p = writeChunkByteItemChecked(list[idx], dst, heapArr, p, limitPos)
            }
            FRAME_TEXT_CHUNKS -> {
                val idx = cursor.frameIdx[t]
                val end = cursor.frameEnd[t]
                val list = cursor.frameObj1[t] as List<CborTextString>
                val nextIdx = idx + 1
                if (nextIdx >= end) {
                    cursor.frameObj1[t] = null
                    cursor.top = t
                } else {
                    cursor.frameIdx[t] = nextIdx
                }
                p = writeChunkTextItemChecked(list[idx], dst, heapArr, p, limitPos)
            }
            FRAME_MAP_PAIRS -> {
                val idx = cursor.frameIdx[t]
                val end = cursor.frameEnd[t]
                val pairs = cursor.frameObj1[t] as List<Pair<CborDataItem, CborDataItem>>
                val (k, v) = pairs[idx]
                val nextIdx = idx + 1
                if (nextIdx >= end) {
                    cursor.frameObj1[t] = null
                    cursor.top = t
                } else {
                    cursor.frameIdx[t] = nextIdx
                }
                cursor.pushFrame(FRAME_ITEM, 0, 0, v, null)
                p = emitOrExpandModelItem(cursor, k, dst, heapArr, p, limitPos)
            }
            FRAME_MAP_FLAT -> {
                val idx = cursor.frameIdx[t]
                val end = cursor.frameEnd[t]
                val kvs = cursor.frameObj1[t] as Array<CborDataItem>
                val k = kvs[idx]
                val v = kvs[idx + 1]
                val nextIdx = idx + 2
                if (nextIdx >= end) {
                    cursor.frameObj1[t] = null
                    cursor.top = t
                } else {
                    cursor.frameIdx[t] = nextIdx
                }
                cursor.pushFrame(FRAME_ITEM, 0, 0, v, null)
                p = emitOrExpandModelItem(cursor, k, dst, heapArr, p, limitPos)
            }
            FRAME_MAP_KV -> {
                val idx = cursor.frameIdx[t]
                val end = cursor.frameEnd[t]
                val kvs = cursor.kvStack
                val k = kvs[idx]!!
                val v = kvs[idx + 1]!!
                kvs[idx] = null
                kvs[idx + 1] = null
                val nextIdx = idx + 2
                if (nextIdx >= end) {
                    cursor.kvTop = if (t > 0) cursor.kvTop.coerceAtMost(idx) else 0
                    cursor.frameObj1[t] = null
                    cursor.top = t
                } else {
                    cursor.frameIdx[t] = nextIdx
                }
                cursor.pushFrame(FRAME_ITEM, 0, 0, v, null)
                p = emitOrExpandModelItem(cursor, k, dst, heapArr, p, limitPos)
            }
            FRAME_MAP_SNAP -> {
                val idx = cursor.frameIdx[t]
                val end = cursor.frameEnd[t]
                val keys = cursor.frameObj1[t] as Array<CborDataItem?>
                val vals = cursor.frameObj2[t] as Array<CborDataItem?>
                val k = keys[idx]!!
                val v = vals[idx]!!
                val nextIdx = idx + 1
                if (nextIdx >= end) {
                    cursor.frameObj1[t] = null
                    cursor.frameObj2[t] = null
                    cursor.top = t
                } else {
                    cursor.frameIdx[t] = nextIdx
                }
                cursor.pushFrame(FRAME_ITEM, 0, 0, v, null)
                p = emitOrExpandModelItem(cursor, k, dst, heapArr, p, limitPos)
            }
            FRAME_MAP_ITER -> {
                val iter = cursor.frameObj1[t] as Iterator<Map.Entry<CborDataItem, CborDataItem>>
                if (!iter.hasNext()) {
                    cursor.frameObj1[t] = null
                    cursor.top = t
                } else {
                    val entry = iter.next()
                    val k = entry.key
                    val v = entry.value
                    if (!iter.hasNext()) {
                        cursor.frameObj1[t] = null
                        cursor.top = t
                    }
                    cursor.pushFrame(FRAME_ITEM, 0, 0, v, null)
                    p = emitOrExpandModelItem(cursor, k, dst, heapArr, p, limitPos)
                }
            }
        }
    }
    cursor.currentPos = p
    return cursor.activeFlowOwner == null
}

private fun encodeRootSyncOrPause(
    root: CborDataItem,
    buf: LongByteBuffer,
): ModelCursor? {
    val dst = validateWritableBuffer(buf)
    val startPos = buf.position
    val limitPos = buf.limit
    val heapArr = buf.writableHeapArrayOrNull()

    // Leaf / raw-wire fast path without touching ModelCursor pool
    if (root.hasCompleteRawSlice()) {
        var p = writeTagChainStandaloneChecked(root.tag, dst, startPos, limitPos)
        val rawLen = root.rawByteSizeOrNull()!!
        ensureSegmentRoom(p, limitPos, rawLen)
        p = root.writeRawWireToSegment(dst, p)
        buf.position = p
        buf.flip()
        return null
    }
    if (root !is CborArray && root !is CborMap) {
        val isChunkedString =
            (root is CborByteString && root.chunked) ||
                (root is CborTextString && root.chunked)
        if (!isChunkedString) {
            val pAfterTags = writeTagChainStandaloneChecked(root.tag, dst, startPos, limitPos)
            val endPos =
                if (root.hasRawWire) {
                    val rawLen = root.rawByteSizeOrNull()!!
                    ensureSegmentRoom(pAfterTags, limitPos, rawLen)
                    root.writeRawWireToSegment(dst, pAfterTags)
                } else {
                    when (root) {
                        is CborDiscreteNumber ->
                            writeMinimalHeaderChecked(dst, pAfterTags, limitPos, root.majorType.value, root.ulongValue)
                        is CborOther ->
                            writeOtherBodyChecked(root, dst, pAfterTags, limitPos)
                        is CborByteString ->
                            writeDefiniteByteStringChecked(root, dst, heapArr, pAfterTags, limitPos)
                        is CborTextString ->
                            writeDefiniteTextStringChecked(root, dst, heapArr, pAfterTags, limitPos)
                        else -> error("Unreachable")
                    }
                }
            buf.position = endPos
            buf.flip()
            return null
        }
    }

    val cursor = acquireModelCursor(startPos, limitPos)
    var handedOff = false
    try {
        cursor.currentPos = emitOrExpandModelItem(cursor, root, dst, heapArr, startPos, limitPos)
        if (drainCursorUntilBaseOrFlow(cursor, 0, dst, heapArr, limitPos)) {
            buf.position = cursor.currentPos
            buf.flip()
            return null
        }
        handedOff = true
        return cursor
    } finally {
        if (!handedOff) {
            cursor.resetAndRelease()
        }
    }
}

private suspend fun drainSubtreeWithFlows(
    cursor: ModelCursor,
    baseTop: Int,
    dst: MemorySegment,
    heapArr: ByteArray?,
    limitPos: Long,
) {
    while (true) {
        if (drainCursorUntilBaseOrFlow(cursor, baseTop, dst, heapArr, limitPos)) {
            return
        }
        val owner = cursor.activeFlowOwner ?: return
        cursor.activeFlowOwner = null
        when (owner) {
            is CborByteString -> {
                val flow = owner.streamingFlowOrNull()
                if (flow != null) {
                    flow.collect { chunk ->
                        cursor.currentPos = writeChunkByteItemChecked(chunk, dst, heapArr, cursor.currentPos, limitPos)
                    }
                }
            }
            is CborTextString -> {
                val flow = owner.streamingFlowOrNull()
                if (flow != null) {
                    flow.collect { chunk ->
                        cursor.currentPos = writeChunkTextItemChecked(chunk, dst, heapArr, cursor.currentPos, limitPos)
                    }
                }
            }
            is CborArray -> {
                val flow = owner.streamingFlowOrNull()
                if (flow != null) {
                    val childBase = cursor.top
                    flow.collect { child ->
                        cursor.currentPos = emitOrExpandModelItem(cursor, child, dst, heapArr, cursor.currentPos, limitPos)
                        if (cursor.top > childBase || cursor.activeFlowOwner != null) {
                            drainSubtreeWithFlows(cursor, childBase, dst, heapArr, limitPos)
                        }
                    }
                }
            }
            is CborMap -> {
                val flow = owner.streamingFlowOrNull()
                if (flow != null) {
                    val childBase = cursor.top
                    flow.collect { (k, v) ->
                        cursor.pushFrame(FRAME_ITEM, 0, 0, v, null)
                        cursor.currentPos = emitOrExpandModelItem(cursor, k, dst, heapArr, cursor.currentPos, limitPos)
                        if (cursor.top > childBase || cursor.activeFlowOwner != null) {
                            drainSubtreeWithFlows(cursor, childBase, dst, heapArr, limitPos)
                        }
                    }
                }
            }
            else -> {}
        }
    }
}

private suspend fun encodeDataItemFlowSlow(
    buf: LongByteBuffer,
    cursor: ModelCursor,
): LongByteBuffer {
    val dst = buf.internalSegment()
    val heapArr = buf.writableHeapArrayOrNull()
    val startPos = cursor.startPos
    val limitPos = cursor.limitPos
    try {
        drainSubtreeWithFlows(cursor, 0, dst, heapArr, limitPos)
        buf.position = cursor.currentPos
        return buf.flip()
    } catch (t: Throwable) {
        buf.position = startPos
        throw t
    } finally {
        cursor.resetAndRelease()
    }
}

private class SizeWorklist {
    var items: Array<CborDataItem?> = arrayOfNulls(32)
    var top: Int = 0

    fun push(item: CborDataItem) {
        val t = top
        if (t == items.size) {
            items = items.copyOf(items.size shl 1)
        }
        items[t] = item
        top = t + 1
    }

    fun pop(): CborDataItem {
        val t = top - 1
        val item = items[t]!!
        items[t] = null
        top = t
        return item
    }
}

private inline fun addChildSizeOrPush(
    child: CborDataItem,
    currentTotal: ULong,
    getWork: () -> SizeWorklist,
): ULong {
    val raw = child.rawByteSizeOrNull()
    if (raw != null) {
        return currentTotal + raw.toULong() + (child.tag?.encodedSize() ?: 0uL)
    }
    if (child is CborArray || child is CborMap) {
        getWork().push(child)
        return currentTotal
    }
    return currentTotal + child.encodedSize()
}

internal object CborModelBufferEncoder {
    @JvmSynthetic
    internal fun computeContainerEncodedSize(root: CborDataItem): ULong {
        val rootRaw = root.rawByteSizeOrNull()
        if (rootRaw != null) {
            return rootRaw.toULong() + (root.tag?.encodedSize() ?: 0uL)
        }
        var total = 0uL
        var work: SizeWorklist? = null
        var cur: CborDataItem? = root
        while (cur != null) {
            total += cur.tag?.encodedSize() ?: 0uL
            when (cur) {
                is CborArray -> {
                    cur.ensureMaterializedForRead()
                    total += cur.headerAdditionalInfo().headerSize(onIndefinite = { 2uL })
                    val arr = cur.rawArrayOrNull()
                    if (arr != null) {
                        for (i in 0 until arr.size) {
                            total = addChildSizeOrPush(arr[i], total) { work ?: SizeWorklist().also { work = it } }
                        }
                    } else {
                        val list = cur.rawListOrNull()!!
                        for (i in 0 until list.size) {
                            total = addChildSizeOrPush(list[i], total) { work ?: SizeWorklist().also { work = it } }
                        }
                    }
                }
                is CborMap -> {
                    val pairs = cur.internalEntryPairs()
                    if (pairs != null) {
                        total += cur.headerAdditionalInfo().headerSize(onIndefinite = { 2uL })
                        for (i in 0 until pairs.size) {
                            val (k, v) = pairs[i]
                            total = addChildSizeOrPush(k, total) { work ?: SizeWorklist().also { work = it } }
                            total = addChildSizeOrPush(v, total) { work ?: SizeWorklist().also { work = it } }
                        }
                    } else {
                        cur.ensureMaterializedForRead()
                        total += cur.headerAdditionalInfo().headerSize(onIndefinite = { 2uL })
                        val kvs = cur.flatKvsOrNull()
                        if (kvs != null) {
                            var i = 0
                            while (i < kvs.size) {
                                total = addChildSizeOrPush(kvs[i], total) { work ?: SizeWorklist().also { work = it } }
                                total = addChildSizeOrPush(kvs[i + 1], total) { work ?: SizeWorklist().also { work = it } }
                                i += 2
                            }
                        } else {
                            for ((k, v) in cur.mapStorageOrNull()!!) {
                                total = addChildSizeOrPush(k, total) { work ?: SizeWorklist().also { work = it } }
                                total = addChildSizeOrPush(v, total) { work ?: SizeWorklist().also { work = it } }
                            }
                        }
                    }
                }
                else -> {}
            }
            val w = work
            cur = if (w != null && w.top > 0) w.pop() else null
        }
        return total
    }

    @JvmSynthetic
    internal fun writeDefiniteHeaderToBuffer(
        buf: LongByteBuffer,
        major: Int,
        argument: ULong,
        info: AdditionalInfo,
        owner: CborDataItem,
    ) {
        val typeName = owner.javaClass.simpleName.ifEmpty { owner.javaClass.superclass?.simpleName ?: "CborDataItem" }
        if (info == AdditionalInfo.INDEFINITE || info == AdditionalInfo.RESERVED) {
            throw CborException("Invalid additional info for $typeName")
        }
        val dst = validateWritableBuffer(buf)
        val endPos = writeDefiniteHeaderByInfoChecked(dst, buf.position, buf.limit, major, argument, info, typeName)
        buf.position = endPos
    }

    @JvmSynthetic
    internal fun encodeDiscreteNumber(
        item: CborDiscreteNumber,
        buffer: LongByteBuffer?,
    ): LongByteBuffer {
        val buf = buffer ?: allocateExactForModel(item.encodedSize())
        val dst = validateWritableBuffer(buf)
        val startPos = buf.position
        val limitPos = buf.limit
        val pAfterTags = writeTagChainStandaloneChecked(item.tag, dst, startPos, limitPos)
        val endPos =
            if (item.hasRawWire) {
                val rawLen = item.rawByteSizeOrNull()!!
                ensureSegmentRoom(pAfterTags, limitPos, rawLen)
                item.writeRawWireToSegment(dst, pAfterTags)
            } else {
                writeMinimalHeaderChecked(dst, pAfterTags, limitPos, item.majorType.value, item.ulongValue)
            }
        buf.position = endPos
        return buf.flip()
    }

    @JvmSynthetic
    internal fun encodeOther(
        item: CborOther,
        buffer: LongByteBuffer?,
    ): LongByteBuffer {
        val buf = buffer ?: allocateExactForModel(item.encodedSize())
        val dst = validateWritableBuffer(buf)
        val startPos = buf.position
        val limitPos = buf.limit
        val pAfterTags = writeTagChainStandaloneChecked(item.tag, dst, startPos, limitPos)
        val endPos =
            if (item.hasRawWire) {
                val rawLen = item.rawByteSizeOrNull()!!
                ensureSegmentRoom(pAfterTags, limitPos, rawLen)
                item.writeRawWireToSegment(dst, pAfterTags)
            } else {
                writeOtherBodyChecked(item, dst, pAfterTags, limitPos)
            }
        buf.position = endPos
        return buf.flip()
    }

    @JvmSynthetic
    internal fun encodeTag(
        tag: CborTag,
        buffer: LongByteBuffer?,
    ): LongByteBuffer {
        val buf = buffer ?: allocateExactForModel(tag.encodedSize())
        val dst = validateWritableBuffer(buf)
        val startPos = buf.position
        val limitPos = buf.limit
        val endPos = writeTagChainStandaloneChecked(tag, dst, startPos, limitPos)
        buf.position = endPos
        return buf.flip()
    }

    @JvmSynthetic
    internal suspend fun encodeDataItem(
        root: CborDataItem,
        buffer: LongByteBuffer?,
    ): LongByteBuffer {
        val buf = buffer ?: allocateExactForModel(root.encodedSize())
        val pausedCursor = encodeRootSyncOrPause(root, buf) ?: return buf
        return encodeDataItemFlowSlow(buf, pausedCursor)
    }
}
