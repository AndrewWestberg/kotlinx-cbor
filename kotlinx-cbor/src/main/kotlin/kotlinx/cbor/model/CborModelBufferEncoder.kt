package kotlinx.cbor.model

import kotlinx.cbor.CborException
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import kotlinx.cbor.doubleToHalfBits
import kotlinx.cbor.ktx.readByte
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException

internal object CborModelBufferEncoder {
    private val SHORT_BE_UNALIGNED: ValueLayout.OfShort =
        ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN)
    private val INT_BE_UNALIGNED: ValueLayout.OfInt =
        ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN)
    private val LONG_BE_UNALIGNED: ValueLayout.OfLong =
        ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN)

    private const val KIND_MASK: Int = 0x0f
    private const val KIND_ARRAY: Int = 1
    private const val KIND_MAP_PAIRS: Int = 2
    private const val KIND_MAP_ITER: Int = 3
    private const val KIND_BYTE_CHUNKS: Int = 4
    private const val KIND_TEXT_CHUNKS: Int = 5
    private const val KIND_PENDING_ITEM: Int = 6
    private const val FLAG_WRITE_BREAK: Int = 0x10
    private const val FLAG_TAG_WRITTEN: Int = 0x20

    private class ModelCursor {
        var containers: Array<Any?> = arrayOfNulls(16)
        var indices: IntArray = IntArray(16)
        var flags: ByteArray = ByteArray(16)
        var top: Int = 0
        var tagScratch: ArrayList<CborTag>? = null

        fun push(
            container: Any,
            index: Int,
            flag: Int,
        ) {
            val t = top
            if (t == containers.size) {
                grow()
            }
            containers[t] = container
            indices[t] = index
            flags[t] = flag.toByte()
            top = t + 1
        }

        fun insertAt(
            slotIndex: Int,
            container: Any,
            index: Int,
            flag: Int,
        ) {
            val t = top
            if (t == containers.size) {
                grow()
            }
            for (i in t downTo slotIndex + 1) {
                containers[i] = containers[i - 1]
                indices[i] = indices[i - 1]
                flags[i] = flags[i - 1]
            }
            containers[slotIndex] = container
            indices[slotIndex] = index
            flags[slotIndex] = flag.toByte()
            top = t + 1
        }

        fun pop(slot: Int) {
            containers[slot] = null
            top = slot
        }

        fun reset() {
            for (i in 0 until top) {
                containers[i] = null
            }
            top = 0
            tagScratch?.clear()
        }

        fun acquireTagScratch(): ArrayList<CborTag> =
            tagScratch?.also { it.clear() } ?: ArrayList<CborTag>(4).also { tagScratch = it }

        private fun grow() {
            val newCap = containers.size shl 1
            containers = containers.copyOf(newCap)
            indices = indices.copyOf(newCap)
            flags = flags.copyOf(newCap)
        }
    }

    private val cursorPool: ThreadLocal<ModelCursor> = ThreadLocal()

    private fun acquireCursor(): ModelCursor {
        val pooled = cursorPool.get()
        if (pooled != null) {
            cursorPool.set(null)
            return pooled
        }
        return ModelCursor()
    }

    private fun releaseCursor(cursor: ModelCursor) {
        cursor.reset()
        if (cursor.containers.size <= 256) {
            cursorPool.set(cursor)
        }
    }

    @JvmSynthetic
    internal fun utf8ByteLengthForTextString(text: String): Long {
        val len = utf8ByteLengthOrNegativeOnSurrogate(text)
        if (len < 0L) {
            throw CborException("Invalid UTF-8 string in CborTextString", CharacterCodingException())
        }
        return len
    }

    @JvmSynthetic
    internal fun encodeTag(
        tag: CborTag,
        buffer: LongByteBuffer?,
    ): LongByteBuffer {
        val buf = buffer ?: allocateForEncodedSize(tag.encodedSize())
        val dst = prepareWritableSegment(buf)
        val startPos = buf.position
        val limit = buf.limit
        val endPos = writeTagChain(tag, null, dst, startPos, limit)
        buf.position = endPos
        return buf.flip()
    }

    @JvmSynthetic
    internal fun encodeDiscreteNumber(
        item: CborDiscreteNumber,
        buffer: LongByteBuffer?,
    ): LongByteBuffer {
        val buf = buffer ?: allocateForEncodedSize(item.encodedSize())
        val dst = prepareWritableSegment(buf)
        var pos = buf.position
        val limit = buf.limit
        item.tag?.let { pos = writeTagChain(it, null, dst, pos, limit) }
        val raw = item.rawWireOrNull()
        pos =
            if (raw != null) {
                writeRawWire(raw, dst, pos, limit)
            } else {
                writeDiscreteNumberBody(item, dst, pos, limit)
            }
        buf.position = pos
        return buf.flip()
    }

    @JvmSynthetic
    internal fun encodeOther(
        item: CborOther,
        buffer: LongByteBuffer?,
    ): LongByteBuffer {
        val buf = buffer ?: allocateForEncodedSize(item.encodedSize())
        val dst = prepareWritableSegment(buf)
        var pos = buf.position
        val limit = buf.limit
        item.tag?.let { pos = writeTagChain(it, null, dst, pos, limit) }
        val raw = item.rawWireOrNull()
        pos =
            if (raw != null) {
                writeRawWire(raw, dst, pos, limit)
            } else {
                writeOtherBody(item, dst, pos, limit)
            }
        buf.position = pos
        return buf.flip()
    }

    @JvmSynthetic
    internal suspend fun encodeDataItem(
        root: CborDataItem,
        buffer: LongByteBuffer?,
    ): LongByteBuffer {
        val buf = buffer ?: allocateForEncodedSize(root.encodedSize())
        val dst = prepareWritableSegment(buf)
        val startPos = buf.position
        val limit = buf.limit

        if (isNonCompoundFastItem(root)) {
            val endPos = writeNonCompoundItem(root, null, dst, startPos, limit)
            buf.position = endPos
            return buf.flip()
        }

        val cursor = acquireCursor()
        var handedOffToFlow = false
        val syncResult: Long
        try {
            syncResult = drainCursorUntilFlow(cursor, root, dst, startPos, limit)
            if (syncResult >= 0L) {
                buf.position = syncResult
                return buf.flip()
            }
            handedOffToFlow = true
        } finally {
            if (!handedOffToFlow) {
                releaseCursor(cursor)
            }
        }
        return encodeDataItemFlowSlow(cursor, buf, dst, -(syncResult + 1L), limit)
    }

    private fun isNonCompoundFastItem(item: CborDataItem): Boolean {
        if (item.rawWireOrNull() != null) return true
        return when (item) {
            is CborDiscreteNumber, is CborOther -> true
            is CborByteString -> !item.chunked
            is CborTextString -> !item.chunked
            is CborArray, is CborMap -> false
        }
    }

    private fun writeNonCompoundItem(
        item: CborDataItem,
        cursor: ModelCursor?,
        dst: MemorySegment,
        startPos: Long,
        limit: Long,
    ): Long {
        var pos = startPos
        item.tag?.let { pos = writeTagChain(it, cursor, dst, pos, limit) }
        val raw = item.rawWireOrNull()
        if (raw != null) {
            return writeRawWire(raw, dst, pos, limit)
        }
        return when (item) {
            is CborDiscreteNumber -> writeDiscreteNumberBody(item, dst, pos, limit)
            is CborOther -> writeOtherBody(item, dst, pos, limit)
            is CborByteString -> writeDefiniteByteStringBody(item, dst, pos, limit)
            is CborTextString -> writeDefiniteTextStringBody(item, dst, pos, limit)
            else -> error("Unexpected compound item in writeNonCompoundItem")
        }
    }

    private fun drainCursorUntilFlow(
        cursor: ModelCursor,
        initialRoot: CborDataItem?,
        dst: MemorySegment,
        startPos: Long,
        limit: Long,
    ): Long {
        var pos = startPos
        if (initialRoot != null) {
            pos = emitOrPushItem(cursor, initialRoot, tagsAlreadyWritten = false, dst = dst, startPos = pos, limit = limit)
            if (pos < 0L) return pos
        }
        while (cursor.top > 0) {
            val slot = cursor.top - 1
            val flag = cursor.flags[slot].toInt() and 0xff
            when (flag and KIND_MASK) {
                KIND_ARRAY -> {
                    @Suppress("UNCHECKED_CAST")
                    val list = cursor.containers[slot] as List<CborDataItem>
                    var idx = cursor.indices[slot]
                    val size = list.size
                    var pausedOrDescended = false
                    while (idx < size) {
                        val child = list[idx++]
                        val prevTop = cursor.top
                        val nextPos = emitOrPushItem(cursor, child, tagsAlreadyWritten = false, dst = dst, startPos = pos, limit = limit)
                        if (nextPos < 0L) {
                            cursor.indices[slot] = idx
                            return nextPos
                        }
                        pos = nextPos
                        if (cursor.top > prevTop) {
                            cursor.indices[slot] = idx
                            pausedOrDescended = true
                            break
                        }
                    }
                    if (!pausedOrDescended) {
                        pos = popContainer(cursor, slot, flag, dst, pos, limit)
                    }
                }
                KIND_MAP_PAIRS -> {
                    @Suppress("UNCHECKED_CAST")
                    val pairs = cursor.containers[slot] as List<Pair<CborDataItem, CborDataItem>>
                    var idx = cursor.indices[slot]
                    val size = pairs.size
                    var pausedOrDescended = false
                    while (idx < size) {
                        val (k, v) = pairs[idx++]
                        val baseTop = cursor.top
                        val keyPos = emitOrPushItem(cursor, k, tagsAlreadyWritten = false, dst = dst, startPos = pos, limit = limit)
                        if (keyPos < 0L) {
                            cursor.indices[slot] = idx
                            cursor.insertAt(baseTop, v, 0, KIND_PENDING_ITEM)
                            return keyPos
                        }
                        pos = keyPos
                        if (cursor.top > baseTop) {
                            cursor.indices[slot] = idx
                            cursor.insertAt(baseTop, v, 0, KIND_PENDING_ITEM)
                            pausedOrDescended = true
                            break
                        }
                        val valPos = emitOrPushItem(cursor, v, tagsAlreadyWritten = false, dst = dst, startPos = pos, limit = limit)
                        if (valPos < 0L) {
                            cursor.indices[slot] = idx
                            return valPos
                        }
                        pos = valPos
                        if (cursor.top > baseTop) {
                            cursor.indices[slot] = idx
                            pausedOrDescended = true
                            break
                        }
                    }
                    if (!pausedOrDescended) {
                        pos = popContainer(cursor, slot, flag, dst, pos, limit)
                    }
                }
                KIND_MAP_ITER -> {
                    @Suppress("UNCHECKED_CAST")
                    val iter = cursor.containers[slot] as Iterator<Map.Entry<CborDataItem, CborDataItem>>
                    var pausedOrDescended = false
                    while (iter.hasNext()) {
                        val entry = iter.next()
                        val k = entry.key
                        val v = entry.value
                        val baseTop = cursor.top
                        val keyPos = emitOrPushItem(cursor, k, tagsAlreadyWritten = false, dst = dst, startPos = pos, limit = limit)
                        if (keyPos < 0L) {
                            cursor.insertAt(baseTop, v, 0, KIND_PENDING_ITEM)
                            return keyPos
                        }
                        pos = keyPos
                        if (cursor.top > baseTop) {
                            cursor.insertAt(baseTop, v, 0, KIND_PENDING_ITEM)
                            pausedOrDescended = true
                            break
                        }
                        val valPos = emitOrPushItem(cursor, v, tagsAlreadyWritten = false, dst = dst, startPos = pos, limit = limit)
                        if (valPos < 0L) {
                            return valPos
                        }
                        pos = valPos
                        if (cursor.top > baseTop) {
                            pausedOrDescended = true
                            break
                        }
                    }
                    if (!pausedOrDescended) {
                        pos = popContainer(cursor, slot, flag, dst, pos, limit)
                    }
                }
                KIND_BYTE_CHUNKS -> {
                    @Suppress("UNCHECKED_CAST")
                    val chunks = cursor.containers[slot] as List<CborByteString>
                    var idx = cursor.indices[slot]
                    val size = chunks.size
                    while (idx < size) {
                        val chunk = chunks[idx++]
                        pos = writeValidatedByteChunk(chunk, dst, pos, limit)
                    }
                    pos = popContainer(cursor, slot, flag, dst, pos, limit)
                }
                KIND_TEXT_CHUNKS -> {
                    @Suppress("UNCHECKED_CAST")
                    val chunks = cursor.containers[slot] as List<CborTextString>
                    var idx = cursor.indices[slot]
                    val size = chunks.size
                    while (idx < size) {
                        val chunk = chunks[idx++]
                        pos = writeValidatedTextChunk(chunk, dst, pos, limit)
                    }
                    pos = popContainer(cursor, slot, flag, dst, pos, limit)
                }
                else -> {
                    val item = cursor.containers[slot] as CborDataItem
                    val tagsDone = (flag and FLAG_TAG_WRITTEN) != 0
                    cursor.pop(slot)
                    val nextPos = emitOrPushItem(cursor, item, tagsAlreadyWritten = tagsDone, dst = dst, startPos = pos, limit = limit)
                    if (nextPos < 0L) return nextPos
                    pos = nextPos
                }
            }
        }
        return pos
    }

    private fun popContainer(
        cursor: ModelCursor,
        slot: Int,
        flag: Int,
        dst: MemorySegment,
        pos: Long,
        limit: Long,
    ): Long {
        cursor.pop(slot)
        return if ((flag and FLAG_WRITE_BREAK) != 0) {
            writeSingleByte(dst, pos, limit, 0xff)
        } else {
            pos
        }
    }

    private fun emitOrPushItem(
        cursor: ModelCursor,
        item: CborDataItem,
        tagsAlreadyWritten: Boolean,
        dst: MemorySegment,
        startPos: Long,
        limit: Long,
    ): Long {
        var pos = startPos
        if (!tagsAlreadyWritten) {
            item.tag?.let { pos = writeTagChain(it, cursor, dst, pos, limit) }
        }
        val raw = item.rawWireOrNull()
        if (raw != null) {
            return writeRawWire(raw, dst, pos, limit)
        }
        return when (item) {
            is CborDiscreteNumber -> writeDiscreteNumberBody(item, dst, pos, limit)
            is CborOther -> writeOtherBody(item, dst, pos, limit)
            is CborByteString -> {
                if (!item.chunked) {
                    writeDefiniteByteStringBody(item, dst, pos, limit)
                } else if (item.streamingFlowOrNull() != null) {
                    cursor.push(item, 0, KIND_PENDING_ITEM or FLAG_TAG_WRITTEN)
                    -(pos + 1L)
                } else {
                    pos = writeSingleByte(dst, pos, limit, 0x5f)
                    val chunks = item.materializedChunksOrNull()
                    if (chunks.isNullOrEmpty()) {
                        writeSingleByte(dst, pos, limit, 0xff)
                    } else {
                        cursor.push(chunks, 0, KIND_BYTE_CHUNKS or FLAG_WRITE_BREAK)
                        pos
                    }
                }
            }
            is CborTextString -> {
                if (!item.chunked) {
                    writeDefiniteTextStringBody(item, dst, pos, limit)
                } else if (item.streamingFlowOrNull() != null) {
                    cursor.push(item, 0, KIND_PENDING_ITEM or FLAG_TAG_WRITTEN)
                    -(pos + 1L)
                } else {
                    pos = writeSingleByte(dst, pos, limit, 0x7f)
                    val chunks = item.chunks
                    if (chunks.isEmpty()) {
                        writeSingleByte(dst, pos, limit, 0xff)
                    } else {
                        cursor.push(chunks, 0, KIND_TEXT_CHUNKS or FLAG_WRITE_BREAK)
                        pos
                    }
                }
            }
            is CborArray -> {
                if (item.chunked) {
                    if (item.streamingFlowOrNull() != null) {
                        cursor.push(item, 0, KIND_PENDING_ITEM or FLAG_TAG_WRITTEN)
                        return -(pos + 1L)
                    }
                    pos = writeSingleByte(dst, pos, limit, 0x9f)
                    val elements = item.rawItems
                    if (elements.isEmpty()) {
                        writeSingleByte(dst, pos, limit, 0xff)
                    } else {
                        cursor.push(elements, 0, KIND_ARRAY or FLAG_WRITE_BREAK)
                        pos
                    }
                } else {
                    val elements = item.rawItems
                    pos = writeMinimalHeader(dst, pos, limit, 4, elements.size.toULong())
                    if (elements.isNotEmpty()) {
                        cursor.push(elements, 0, KIND_ARRAY)
                    }
                    pos
                }
            }
            is CborMap -> {
                val pairs = item.internalEntryPairs()
                if (item.chunked) {
                    if (pairs == null && item.streamingFlowOrNull() != null) {
                        cursor.push(item, 0, KIND_PENDING_ITEM or FLAG_TAG_WRITTEN)
                        return -(pos + 1L)
                    }
                    pos = writeSingleByte(dst, pos, limit, 0xbf)
                    if (pairs != null) {
                        if (pairs.isEmpty()) {
                            writeSingleByte(dst, pos, limit, 0xff)
                        } else {
                            cursor.push(pairs, 0, KIND_MAP_PAIRS or FLAG_WRITE_BREAK)
                            pos
                        }
                    } else {
                        val entries = item.rawItems
                        if (entries.isEmpty()) {
                            writeSingleByte(dst, pos, limit, 0xff)
                        } else {
                            drainMapIterInlineOrPush(cursor, entries, writeBreak = true, dst = dst, startPos = pos, limit = limit)
                        }
                    }
                } else if (pairs != null) {
                    pos = writeMinimalHeader(dst, pos, limit, 5, pairs.size.toULong())
                    if (pairs.isNotEmpty()) {
                        cursor.push(pairs, 0, KIND_MAP_PAIRS)
                    }
                    pos
                } else {
                    val entries = item.rawItems
                    pos = writeMinimalHeader(dst, pos, limit, 5, entries.size.toULong())
                    if (entries.isEmpty()) {
                        pos
                    } else {
                        drainMapIterInlineOrPush(cursor, entries, writeBreak = false, dst = dst, startPos = pos, limit = limit)
                    }
                }
            }
        }
    }

    private fun drainMapIterInlineOrPush(
        cursor: ModelCursor,
        entries: Map<CborDataItem, CborDataItem>,
        writeBreak: Boolean,
        dst: MemorySegment,
        startPos: Long,
        limit: Long,
    ): Long {
        val mapFlag = KIND_MAP_ITER or (if (writeBreak) FLAG_WRITE_BREAK else 0)
        var pos = startPos
        val iter = entries.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            val k = entry.key
            val v = entry.value
            val baseTop = cursor.top
            val keyPos = emitNonMapOrPushMap(cursor, k, dst, pos, limit)
            if (keyPos < 0L) {
                if (iter.hasNext() || writeBreak) {
                    cursor.insertAt(baseTop, iter, 0, mapFlag)
                    cursor.insertAt(baseTop + 1, v, 0, KIND_PENDING_ITEM)
                } else {
                    cursor.insertAt(baseTop, v, 0, KIND_PENDING_ITEM)
                }
                return keyPos
            }
            pos = keyPos
            if (cursor.top > baseTop) {
                if (iter.hasNext() || writeBreak) {
                    cursor.insertAt(baseTop, iter, 0, mapFlag)
                    cursor.insertAt(baseTop + 1, v, 0, KIND_PENDING_ITEM)
                } else {
                    cursor.insertAt(baseTop, v, 0, KIND_PENDING_ITEM)
                }
                return pos
            }
            val valPos = emitNonMapOrPushMap(cursor, v, dst, pos, limit)
            if (valPos < 0L) {
                if (iter.hasNext() || writeBreak) {
                    cursor.insertAt(baseTop, iter, 0, mapFlag)
                }
                return valPos
            }
            pos = valPos
            if (cursor.top > baseTop) {
                if (iter.hasNext() || writeBreak) {
                    cursor.insertAt(baseTop, iter, 0, mapFlag)
                }
                return pos
            }
        }
        return if (writeBreak) writeSingleByte(dst, pos, limit, 0xff) else pos
    }

    private fun emitNonMapOrPushMap(
        cursor: ModelCursor,
        item: CborDataItem,
        dst: MemorySegment,
        startPos: Long,
        limit: Long,
    ): Long {
        if (item is CborMap && item.rawWireOrNull() == null) {
            cursor.push(item, 0, KIND_PENDING_ITEM)
            return startPos
        }
        return emitOrPushItem(cursor, item, tagsAlreadyWritten = false, dst = dst, startPos = startPos, limit = limit)
    }

    private suspend fun encodeDataItemFlowSlow(
        cursor: ModelCursor,
        buf: LongByteBuffer,
        dst: MemorySegment,
        initialPos: Long,
        limit: Long,
    ): LongByteBuffer {
        try {
            var pos = initialPos
            while (true) {
                val topSlot = cursor.top - 1
                val flowItem = cursor.containers[topSlot] as CborDataItem
                cursor.pop(topSlot)
                pos = drainActiveFlowItemSuspend(flowItem, dst, pos, limit)
                if (cursor.top == 0) break
                val resumed = drainCursorUntilFlow(cursor, null, dst, pos, limit)
                if (resumed >= 0L) {
                    pos = resumed
                    break
                }
                pos = -(resumed + 1L)
            }
            buf.position = pos
            return buf.flip()
        } finally {
            releaseCursor(cursor)
        }
    }

    private suspend fun drainActiveFlowItemSuspend(
        flowItem: CborDataItem,
        dst: MemorySegment,
        startPos: Long,
        limit: Long,
    ): Long {
        var pos = startPos
        when (flowItem) {
            is CborByteString -> {
                pos = writeSingleByte(dst, pos, limit, 0x5f)
                flowItem.streamingFlowOrNull()?.collect { chunk ->
                    pos = writeValidatedByteChunk(chunk, dst, pos, limit)
                }
                pos = writeSingleByte(dst, pos, limit, 0xff)
            }
            is CborTextString -> {
                pos = writeSingleByte(dst, pos, limit, 0x7f)
                flowItem.streamingFlowOrNull()?.collect { chunk ->
                    pos = writeValidatedTextChunk(chunk, dst, pos, limit)
                }
                pos = writeSingleByte(dst, pos, limit, 0xff)
            }
            is CborArray -> {
                pos = writeSingleByte(dst, pos, limit, 0x9f)
                flowItem.streamingFlowOrNull()?.collect { child ->
                    pos = encodeSubtreeIntoSegmentSuspend(child, dst, pos, limit)
                }
                pos = writeSingleByte(dst, pos, limit, 0xff)
            }
            is CborMap -> {
                pos = writeSingleByte(dst, pos, limit, 0xbf)
                flowItem.streamingFlowOrNull()?.collect { (k, v) ->
                    pos = encodeSubtreeIntoSegmentSuspend(k, dst, pos, limit)
                    pos = encodeSubtreeIntoSegmentSuspend(v, dst, pos, limit)
                }
                pos = writeSingleByte(dst, pos, limit, 0xff)
            }
            else -> error("Unexpected Flow item: $flowItem")
        }
        return pos
    }

    private suspend fun encodeSubtreeIntoSegmentSuspend(
        item: CborDataItem,
        dst: MemorySegment,
        startPos: Long,
        limit: Long,
    ): Long {
        if (isNonCompoundFastItem(item)) {
            return writeNonCompoundItem(item, null, dst, startPos, limit)
        }
        val childCursor = acquireCursor()
        try {
            val syncPos = drainCursorUntilFlow(childCursor, item, dst, startPos, limit)
            if (syncPos >= 0L) return syncPos
            var pos = -(syncPos + 1L)
            while (true) {
                val topSlot = childCursor.top - 1
                val flowNode = childCursor.containers[topSlot] as CborDataItem
                childCursor.pop(topSlot)
                pos = drainActiveFlowItemSuspend(flowNode, dst, pos, limit)
                if (childCursor.top == 0) return pos
                val resumed = drainCursorUntilFlow(childCursor, null, dst, pos, limit)
                if (resumed >= 0L) return resumed
                pos = -(resumed + 1L)
            }
        } finally {
            releaseCursor(childCursor)
        }
    }

    private fun writeValidatedByteChunk(
        chunk: CborByteString,
        dst: MemorySegment,
        pos: Long,
        limit: Long,
    ): Long {
        require(!chunk.chunked && chunk.tag == null) { "Byte string chunks must be untagged and definite" }
        val raw = chunk.rawWireOrNull()
        return if (raw != null) {
            writeRawWire(raw, dst, pos, limit)
        } else {
            writeDefiniteByteStringBody(chunk, dst, pos, limit)
        }
    }

    private fun writeValidatedTextChunk(
        chunk: CborTextString,
        dst: MemorySegment,
        pos: Long,
        limit: Long,
    ): Long {
        require(!chunk.chunked && chunk.tag == null) { "Text string chunks must be untagged and definite" }
        val raw = chunk.rawWireOrNull()
        return if (raw != null) {
            writeRawWire(raw, dst, pos, limit)
        } else {
            writeDefiniteTextStringBody(chunk, dst, pos, limit)
        }
    }

    private fun writeTagChain(
        innerTag: CborTag,
        cursor: ModelCursor?,
        dst: MemorySegment,
        startPos: Long,
        limit: Long,
    ): Long {
        val parent = innerTag.tag
        if (parent == null) {
            return writeSingleTag(innerTag, dst, startPos, limit)
        }
        val tags = cursor?.acquireTagScratch() ?: ArrayList(4)
        var cur: CborTag? = innerTag
        while (cur != null) {
            tags.add(cur)
            cur = cur.tag
        }
        var pos = startPos
        for (i in tags.lastIndex downTo 0) {
            pos = writeSingleTag(tags[i], dst, pos, limit)
        }
        return pos
    }

    private fun writeSingleTag(
        tag: CborTag,
        dst: MemorySegment,
        pos: Long,
        limit: Long,
    ): Long {
        val raw = tag.rawWireOrNull()
        if (raw != null) {
            return writeRawWire(raw, dst, pos, limit)
        }
        return writeMinimalHeader(dst, pos, limit, 6, tag.ulongValue)
    }

    private fun writeRawWire(
        raw: Any,
        dst: MemorySegment,
        pos: Long,
        limit: Long,
    ): Long =
        when (raw) {
            is MemorySegment -> {
                val len = raw.byteSize()
                ensureSpace(pos, limit, len)
                if (len > 0L) {
                    MemorySegment.copy(raw, 0L, dst, pos, len)
                }
                pos + len
            }
            is MultiSlabSlice -> {
                val totalLen = raw.byteLength
                ensureSpace(pos, limit, totalLen)
                var p = pos
                for (slab in raw.segments) {
                    val sLen = slab.byteSize()
                    if (sLen > 0L) {
                        MemorySegment.copy(slab, 0L, dst, p, sLen)
                        p += sLen
                    }
                }
                p
            }
            else -> error("Unsupported raw wire representation: ${raw.javaClass.name}")
        }

    private fun writeDiscreteNumberBody(
        item: CborDiscreteNumber,
        dst: MemorySegment,
        pos: Long,
        limit: Long,
    ): Long = writeMinimalHeader(dst, pos, limit, item.majorType.value, item.ulongValue)

    private fun writeOtherBody(
        item: CborOther,
        dst: MemorySegment,
        pos: Long,
        limit: Long,
    ): Long =
        when (item) {
            is CborSimpleValue -> {
                if (item.cborSimpleValueType == CborSimpleValueType.RESERVED) {
                    throw CborException("Reserved simple value type")
                }
                val u = item.unsignedValue.toInt() and 0xff
                when (item.type) {
                    CborOtherType.SIMPLE_VALUE -> writeSingleByte(dst, pos, limit, 0xe0 or (u and 0x1f))
                    CborOtherType.SIMPLE_VALUE_NEXT_BYTE -> {
                        ensureSpace(pos, limit, 2L)
                        dst.set(ValueLayout.JAVA_BYTE, pos, 0xf8.toByte())
                        dst.set(ValueLayout.JAVA_BYTE, pos + 1L, u.toByte())
                        pos + 2L
                    }
                    else -> throw CborException("Invalid simple value encoding type: ${item.type}")
                }
            }
            is CborFloat -> {
                when (item.type) {
                    CborOtherType.IEEE_754_HALF_PRECISION_FLOAT -> {
                        ensureSpace(pos, limit, 3L)
                        dst.set(ValueLayout.JAVA_BYTE, pos, 0xf9.toByte())
                        dst.set(SHORT_BE_UNALIGNED, pos + 1L, doubleToHalfBits(item.value).toShort())
                        pos + 3L
                    }
                    CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT -> {
                        ensureSpace(pos, limit, 5L)
                        dst.set(ValueLayout.JAVA_BYTE, pos, 0xfa.toByte())
                        dst.set(INT_BE_UNALIGNED, pos + 1L, item.floatRawBits())
                        pos + 5L
                    }
                    CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT -> {
                        ensureSpace(pos, limit, 9L)
                        dst.set(ValueLayout.JAVA_BYTE, pos, 0xfb.toByte())
                        dst.set(LONG_BE_UNALIGNED, pos + 1L, item.value.toRawBits())
                        pos + 9L
                    }
                    else -> throw CborException("Invalid float encoding type: ${item.type}")
                }
            }
        }

    private fun writeDefiniteByteStringBody(
        item: CborByteString,
        dst: MemorySegment,
        pos: Long,
        limit: Long,
    ): Long {
        val cached = item.cachedBufferOrNull()
        if (cached != null) {
            val len = cached.limit
            val hdrSize = headerSizeLong(len.toULong())
            ensureSpace(pos, limit, addExactLength(hdrSize, len))
            val p = writeMinimalHeaderUnchecked(dst, pos, 2, len.toULong())
            if (len > 0L) {
                MemorySegment.copy(cached.internalSegment(), 0L, dst, p, len)
            }
            return p + len
        }
        val encoded = requireNotNull(item.cbor) { "buffer or cbor must be non-null" }
        val offset =
            AdditionalInfo
                .ofByte(encoded.readByte(0))
                .definiteHeaderSize("Invalid byte string header")
                .toLong()
        val len = encoded.byteSize() - offset
        val hdrSize = headerSizeLong(len.toULong())
        ensureSpace(pos, limit, addExactLength(hdrSize, len))
        val p = writeMinimalHeaderUnchecked(dst, pos, 2, len.toULong())
        if (len > 0L) {
            MemorySegment.copy(encoded, offset, dst, p, len)
        }
        return p + len
    }

    private fun writeDefiniteTextStringBody(
        item: CborTextString,
        dst: MemorySegment,
        pos: Long,
        limit: Long,
    ): Long {
        val cached = item.cachedBufferOrNull()
        if (cached != null) {
            val len = cached.limit
            val hdrSize = headerSizeLong(len.toULong())
            ensureSpace(pos, limit, addExactLength(hdrSize, len))
            val p = writeMinimalHeaderUnchecked(dst, pos, 3, len.toULong())
            if (len > 0L) {
                MemorySegment.copy(cached.internalSegment(), 0L, dst, p, len)
            }
            return p + len
        }
        val encoded = item.cbor
        if (encoded != null) {
            val offset =
                AdditionalInfo
                    .ofByte(encoded.readByte(0))
                    .definiteHeaderSize("Invalid text string header")
                    .toLong()
            val len = encoded.byteSize() - offset
            val hdrSize = headerSizeLong(len.toULong())
            ensureSpace(pos, limit, addExactLength(hdrSize, len))
            val p = writeMinimalHeaderUnchecked(dst, pos, 3, len.toULong())
            if (len > 0L) {
                MemorySegment.copy(encoded, offset, dst, p, len)
            }
            return p + len
        }
        val text = requireNotNull(item.cachedValueOrNull()) { "value or cbor must be non-null" }
        val utf8Len = utf8ByteLengthForTextString(text)
        val hdrSize = headerSizeLong(utf8Len.toULong())
        ensureSpace(pos, limit, addExactLength(hdrSize, utf8Len))
        val p = writeMinimalHeaderUnchecked(dst, pos, 3, utf8Len.toULong())
        return writeUtf8ToSegment(text, dst, p)
    }

    private fun allocateForEncodedSize(size: ULong): LongByteBuffer {
        if (size > Long.MAX_VALUE.toULong()) {
            throw CborException("Encoded CBOR size $size exceeds Long.MAX_VALUE")
        }
        val exactLen = size.toLong()
        return if (exactLen <= Int.MAX_VALUE.toLong()) {
            LongByteBuffer.allocate(exactLen)
        } else {
            Arena.ofAuto().allocate(exactLen).asLongByteBuffer()
        }
    }

    private fun prepareWritableSegment(buf: LongByteBuffer): MemorySegment {
        val seg = buf.internalSegment()
        if (seg.isReadOnly) {
            throw CborException("Target LongByteBuffer is read-only")
        }
        val pos = buf.position
        val limit = buf.limit
        val segSize = seg.byteSize()
        if (pos < 0L || limit < pos || limit > segSize) {
            throw CborException(
                "Invalid LongByteBuffer bounds (position=$pos, limit=$limit, segmentSize=$segSize)",
            )
        }
        return seg
    }

    private fun ensureSpace(
        pos: Long,
        limit: Long,
        needed: Long,
    ) {
        val rem = limit - pos
        if (needed < 0L || rem < needed) {
            throw CborException(
                "LongByteBuffer overflow: attempted to write $needed byte(s) with $rem byte(s) remaining (position=$pos, limit=$limit)",
            )
        }
    }

    private fun addExactLength(
        a: Long,
        b: Long,
    ): Long {
        if (b < 0L || a > Long.MAX_VALUE - b) {
            throw CborException("Encoded CBOR size exceeds Long.MAX_VALUE")
        }
        return a + b
    }

    private fun headerSizeLong(arg: ULong): Long =
        when {
            arg <= 23uL -> 1L
            arg <= 0xffuL -> 2L
            arg <= 0xffffuL -> 3L
            arg <= 0xffffffffuL -> 5L
            else -> 9L
        }

    private fun writeSingleByte(
        dst: MemorySegment,
        pos: Long,
        limit: Long,
        byteValue: Int,
    ): Long {
        ensureSpace(pos, limit, 1L)
        dst.set(ValueLayout.JAVA_BYTE, pos, byteValue.toByte())
        return pos + 1L
    }

    private fun writeMinimalHeader(
        dst: MemorySegment,
        pos: Long,
        limit: Long,
        major: Int,
        arg: ULong,
    ): Long {
        ensureSpace(pos, limit, headerSizeLong(arg))
        return writeMinimalHeaderUnchecked(dst, pos, major, arg)
    }

    private fun writeMinimalHeaderUnchecked(
        dst: MemorySegment,
        pos: Long,
        major: Int,
        arg: ULong,
    ): Long {
        val majorBits = major shl 5
        return when {
            arg <= 23uL -> {
                dst.set(ValueLayout.JAVA_BYTE, pos, (majorBits or arg.toInt()).toByte())
                pos + 1L
            }
            arg <= 0xffuL -> {
                dst.set(ValueLayout.JAVA_BYTE, pos, (majorBits or 24).toByte())
                dst.set(ValueLayout.JAVA_BYTE, pos + 1L, arg.toByte())
                pos + 2L
            }
            arg <= 0xffffuL -> {
                dst.set(ValueLayout.JAVA_BYTE, pos, (majorBits or 25).toByte())
                dst.set(SHORT_BE_UNALIGNED, pos + 1L, arg.toShort())
                pos + 3L
            }
            arg <= 0xffffffffuL -> {
                dst.set(ValueLayout.JAVA_BYTE, pos, (majorBits or 26).toByte())
                dst.set(INT_BE_UNALIGNED, pos + 1L, arg.toInt())
                pos + 5L
            }
            else -> {
                dst.set(ValueLayout.JAVA_BYTE, pos, (majorBits or 27).toByte())
                dst.set(LONG_BE_UNALIGNED, pos + 1L, arg.toLong())
                pos + 9L
            }
        }
    }

    private fun utf8ByteLengthOrNegativeOnSurrogate(text: String): Long {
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
                    if (i >= n) return -1L
                    val low = text[i].code
                    if (low < 0xDC00 || low > 0xDFFF) return -1L
                    i++
                    bytes += 4L
                }
                else -> return -1L
            }
        }
        return bytes
    }

    private fun writeUtf8ToSegment(
        text: String,
        dst: MemorySegment,
        startPos: Long,
    ): Long {
        val n = text.length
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
}
