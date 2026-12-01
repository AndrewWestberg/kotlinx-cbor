package kotlinx.cbor

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import kotlinx.cbor.canonical.CanonicalKeyCompare
import kotlinx.cbor.model.CborArray
import kotlinx.cbor.model.CborBignum
import kotlinx.cbor.model.CborByteString
import kotlinx.cbor.model.CborDataItem
import kotlinx.cbor.model.CborFloat
import kotlinx.cbor.model.CborInteger
import kotlinx.cbor.model.CborMap
import kotlinx.cbor.model.CborOtherType
import kotlinx.cbor.model.CborSimpleValue
import kotlinx.cbor.model.CborSimpleValueType
import kotlinx.cbor.model.CborTag
import kotlinx.cbor.model.CborTextString
import kotlinx.cbor.model.isRawSliceLocked
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.ByteOrder
import java.util.Arrays
import java.util.Comparator
import java.util.IdentityHashMap

internal object CborDirectEncoder {
    private const val MAX_RECURSION_DEPTH: Int = 64

    private val SHORT_BE_UNALIGNED: ValueLayout.OfShort =
        ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN)
    private val INT_BE_UNALIGNED: ValueLayout.OfInt =
        ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN)
    private val LONG_BE_UNALIGNED: ValueLayout.OfLong =
        ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN)

    private class EncoderContext(
        val config: CborEncoderConfig,
        val retainSlices: Boolean,
        val negZeroBypass: IdentityHashMap<CborDataItem, Boolean>?,
    ) {
        var scratch: CanonicalScratch? = null
        var tagBuffer: ArrayList<CborTag>? = null
        var smallOrderStack: IntArray? = null
        var smallOrderTop: Int = 0

        fun acquireScratch(): CanonicalScratch = scratch ?: CanonicalScratch().also { scratch = it }

        fun acquireTagBuffer(): ArrayList<CborTag> =
            tagBuffer?.also { it.clear() } ?: ArrayList<CborTag>(8).also { tagBuffer = it }

        fun reserveSmallOrder(count: Int): IntArray {
            val needed = smallOrderTop + count
            var arr = smallOrderStack
            if (arr == null) {
                arr = IntArray(maxOf(32, needed))
                smallOrderStack = arr
            } else if (needed > arr.size) {
                arr = arr.copyOf(maxOf(needed, arr.size shl 1))
                smallOrderStack = arr
            }
            return arr
        }
    }

    private class CanonicalScratch {
        var buf: ByteArray = ByteArray(256)
        var seg: MemorySegment = MemorySegment.ofArray(buf)
        var byteWatermark: Int = 0

        var starts: IntArray = IntArray(16)
        var ends: IntArray = IntArray(16)
        var order: IntArray = IntArray(16)
        var mergeTmp: IntArray = IntArray(16)
        var values: Array<CborDataItem?> = arrayOfNulls(16)
        var slotWatermark: Int = 0

        fun ensureSlots(required: Int) {
            if (required <= starts.size) return
            val doubled = starts.size shl 1
            val newCap = if (doubled > 0 && doubled >= required) doubled else required
            starts = starts.copyOf(newCap)
            ends = ends.copyOf(newCap)
            order = order.copyOf(newCap)
            mergeTmp = IntArray(newCap)
            values = values.copyOf(newCap)
        }

        fun ensureHeadroom(maxBytes: Int): Int {
            val start = byteWatermark
            if (maxBytes < 0 || start > Int.MAX_VALUE - maxBytes) {
                throw CborException("Canonical map key scratch buffer overflow")
            }
            val required = start + maxBytes
            if (required > buf.size) {
                var newCap = buf.size
                while (newCap < required) {
                    val doubled = newCap shl 1
                    newCap = if (doubled > 0) doubled else required
                }
                buf = buf.copyOf(newCap)
                seg = MemorySegment.ofArray(buf)
            }
            return start
        }

        fun reserveBytes(length: Int): Int {
            val start = ensureHeadroom(length)
            byteWatermark = start + length
            return start
        }
    }

    @JvmSynthetic
    internal fun encodeToByteArray(
        root: CborDataItem,
        config: CborEncoderConfig,
        inMapKey: Boolean = false,
    ): ByteArray {
        if (!inMapKey && (config == CborEncoderConfig.DEFAULT || root.isRawSliceLocked) && root.hasCompleteRawSlice()) {
            return copyCompleteRawSliceToByteArray(root)
        }
        val ctx = createContext(root, config)
        val exactLen = computeLength(ctx, root, inMapKey, 0)
        if (exactLen > Int.MAX_VALUE.toLong()) {
            throw CborException("Encoded CBOR length $exactLen exceeds JVM ByteArray limit (${Int.MAX_VALUE})")
        }
        val out = ByteArray(exactLen.toInt())
        val endPos = writeByteArray(ctx, root, inMapKey, out, 0, 0)
        if (endPos != out.size) {
            throw CborException("Encoded CBOR length mismatch: expected ${out.size} bytes, wrote $endPos")
        }
        return out
    }

    @JvmSynthetic
    internal fun encodeToBuffer(
        root: CborDataItem,
        config: CborEncoderConfig,
        buffer: LongByteBuffer?,
    ): LongByteBuffer {
        if ((config == CborEncoderConfig.DEFAULT || root.isRawSliceLocked) && root.hasCompleteRawSlice()) {
            return copyCompleteRawSliceToBuffer(root, buffer)
        }
        val ctx = createContext(root, config)
        val exactLen = computeLength(ctx, root, false, 0)
        if (buffer == null) {
            if (exactLen <= Int.MAX_VALUE.toLong()) {
                val out = ByteArray(exactLen.toInt())
                val endPos = writeByteArray(ctx, root, false, out, 0, 0)
                if (endPos != out.size) {
                    throw CborException("Encoded CBOR length mismatch: expected ${out.size} bytes, wrote $endPos")
                }
                return LongByteBuffer.wrap(out)
            }
            val seg = Arena.ofAuto().allocate(exactLen)
            val endPos = writeSegment(ctx, root, false, seg, 0L, 0)
            if (endPos != exactLen) {
                throw CborException("Encoded CBOR length mismatch: expected $exactLen bytes, wrote $endPos")
            }
            return seg.asLongByteBuffer()
        }
        validateTargetBufferSpace(buffer, exactLen)
        val dstSeg = buffer.internalSegment()
        val startPos = buffer.position
        val endPos = writeSegment(ctx, root, false, dstSeg, startPos, 0)
        if (endPos - startPos != exactLen) {
            throw CborException("Encoded CBOR length mismatch: expected $exactLen bytes, wrote ${endPos - startPos}")
        }
        buffer.position = endPos
        return buffer.flip()
    }

    @JvmSynthetic
    internal fun encodeSequenceToByteString(
        items: Iterable<CborDataItem>,
        config: CborEncoderConfig,
        enclosingTag: CborTag?,
    ): CborByteString {
        val list = if (items is Collection<CborDataItem>) items else items.toList()
        val tag = CborTag(CborTag.ENCODED_CBOR.toULong(), enclosingTag)
        if (list.isEmpty()) {
            return CborByteString(LongByteBuffer.wrap(ByteArray(0)), tag = tag)
        }
        val retainSlices = config.retainParsedSlices && config.canonicalMode == CanonicalMode.NONE
        val contexts = arrayOfNulls<EncoderContext>(list.size)
        var totalLen = 0L
        var idx = 0
        for (item in list) {
            val itemLen =
                if ((config == CborEncoderConfig.DEFAULT || item.isRawSliceLocked) && item.hasCompleteRawSlice()) {
                    rawCompleteSliceLength(item)
                } else {
                    val negZero =
                        if (retainSlices &&
                            (config.canonicalizeNegativeZero || config.canonicalizeNaN) &&
                            !item.isRawSliceLocked
                        ) {
                            collectFloatNormalizationBypassMap(
                                root = item,
                                canonicalizeNegativeZero = config.canonicalizeNegativeZero,
                                canonicalizeNaN = config.canonicalizeNaN,
                            )
                        } else {
                            null
                        }
                    val ctx = EncoderContext(config, retainSlices, negZero)
                    contexts[idx] = ctx
                    computeLength(ctx, item, false, 0)
                }
            totalLen = addExactSize(totalLen, itemLen)
            idx++
        }
        if (totalLen <= Int.MAX_VALUE.toLong()) {
            val out = ByteArray(totalLen.toInt())
            var pos = 0
            var i = 0
            for (item in list) {
                val ctx = contexts[i]
                pos =
                    if (ctx == null) {
                        writeCompleteRawSliceToByteArray(item, out, pos)
                    } else {
                        writeByteArray(ctx, item, false, out, pos, 0)
                    }
                i++
            }
            if (pos != out.size) {
                throw CborException("Encoded CBOR sequence length mismatch: expected ${out.size} bytes, wrote $pos")
            }
            return CborByteString(LongByteBuffer.wrap(out), tag = tag)
        }
        val seg = Arena.ofAuto().allocate(totalLen)
        var pos = 0L
        var i = 0
        for (item in list) {
            val ctx = contexts[i]
            pos =
                if (ctx == null) {
                    writeCompleteRawSliceToSegment(item, seg, pos)
                } else {
                    writeSegment(ctx, item, false, seg, pos, 0)
                }
            i++
        }
        if (pos != totalLen) {
            throw CborException("Encoded CBOR sequence length mismatch: expected $totalLen bytes, wrote $pos")
        }
        return CborByteString(seg.asLongByteBuffer(), tag = tag)
    }

    private fun createContext(
        root: CborDataItem,
        config: CborEncoderConfig,
    ): EncoderContext {
        val retainSlices = config.retainParsedSlices && config.canonicalMode == CanonicalMode.NONE
        val negZeroBypass =
            if (retainSlices &&
                (config.canonicalizeNegativeZero || config.canonicalizeNaN) &&
                !root.isRawSliceLocked
            ) {
                collectFloatNormalizationBypassMap(
                    root = root,
                    canonicalizeNegativeZero = config.canonicalizeNegativeZero,
                    canonicalizeNaN = config.canonicalizeNaN,
                )
            } else {
                null
            }
        return EncoderContext(config, retainSlices, negZeroBypass)
    }

    private fun validateTargetBufferSpace(
        buffer: LongByteBuffer,
        exactLen: Long,
    ) {
        val pos = buffer.position
        val rem = buffer.remaining()
        val segSize = buffer.internalSegment().byteSize()
        if (pos < 0L || rem < exactLen || pos > segSize - exactLen) {
            throw CborException(
                "LongByteBuffer overflow: attempted to write $exactLen byte(s) with $rem byte(s) remaining (position=$pos, limit=${buffer.limit})",
            )
        }
    }

    private fun rawCompleteSliceLength(item: CborDataItem): Long {
        var total = item.rawByteSizeOrNull()!!
        var cur = item.tag
        while (cur != null) {
            total = addExactSize(total, cur.rawByteSizeOrNull()!!)
            cur = cur.tag
        }
        return total
    }

    private fun copyCompleteRawSliceToByteArray(item: CborDataItem): ByteArray {
        val total = rawCompleteSliceLength(item)
        if (total > Int.MAX_VALUE.toLong()) {
            throw CborException("Encoded CBOR length $total exceeds JVM ByteArray limit (${Int.MAX_VALUE})")
        }
        val out = ByteArray(total.toInt())
        writeCompleteRawSliceToByteArray(item, out, 0)
        return out
    }

    private fun copyCompleteRawSliceToBuffer(
        item: CborDataItem,
        buffer: LongByteBuffer?,
    ): LongByteBuffer {
        val total = rawCompleteSliceLength(item)
        if (buffer == null) {
            if (total <= Int.MAX_VALUE.toLong()) {
                val out = ByteArray(total.toInt())
                writeCompleteRawSliceToByteArray(item, out, 0)
                return LongByteBuffer.wrap(out)
            }
            val seg = Arena.ofAuto().allocate(total)
            writeCompleteRawSliceToSegment(item, seg, 0L)
            return seg.asLongByteBuffer()
        }
        validateTargetBufferSpace(buffer, total)
        val endPos = writeCompleteRawSliceToSegment(item, buffer.internalSegment(), buffer.position)
        buffer.position = endPos
        return buffer.flip()
    }

    private fun writeCompleteRawSliceToByteArray(
        item: CborDataItem,
        dst: ByteArray,
        startPos: Int,
    ): Int {
        val pos = writeTagChainByteArray(null, item.tag, true, dst, startPos)
        return item.writeRawWireToByteArray(dst, pos)
    }

    private fun writeCompleteRawSliceToSegment(
        item: CborDataItem,
        dst: MemorySegment,
        startPos: Long,
    ): Long {
        val pos = writeTagChainSegment(null, item.tag, true, dst, startPos)
        return item.writeRawWireToSegment(dst, pos)
    }

    // --- Requirement 8: Linear O(N) bottom-up negative-zero slice-bypass pass ---

    private class NegZeroFrame(
        val container: CborDataItem,
        val arrayItems: List<CborDataItem>? = null,
        val mapPairs: List<Pair<CborDataItem, CborDataItem>>? = null,
        val mapIter: Iterator<Map.Entry<CborDataItem, CborDataItem>>? = null,
        var index: Int = 0,
        var pendingValue: CborDataItem? = null,
        var hasNegZero: Boolean = false,
    )

    @JvmSynthetic
    internal fun collectFloatNormalizationBypassMap(
        root: CborDataItem,
        canonicalizeNegativeZero: Boolean,
        canonicalizeNaN: Boolean,
    ): IdentityHashMap<CborDataItem, Boolean>? {
        if ((!canonicalizeNegativeZero && !canonicalizeNaN) ||
            root.isRawSliceLocked ||
            (root !is CborArray && root !is CborMap)
        ) {
            return null
        }
        val memo = IdentityHashMap<CborDataItem, Boolean>()
        val stack = ArrayDeque<NegZeroFrame>()
        var foundAnyBypassFloat = false
        stack.addLast(createNegZeroFrame(root))

        while (stack.isNotEmpty()) {
            val top = stack.last()
            val nextChild: CborDataItem? =
                if (top.pendingValue != null) {
                    val v = top.pendingValue
                    top.pendingValue = null
                    v
                } else if (top.arrayItems != null) {
                    if (top.index < top.arrayItems.size) top.arrayItems[top.index++] else null
                } else if (top.mapPairs != null) {
                    if (top.index < top.mapPairs.size) {
                        val pair = top.mapPairs[top.index++]
                        top.pendingValue = pair.second
                        pair.first
                    } else {
                        null
                    }
                } else {
                    val iter = top.mapIter!!
                    if (iter.hasNext()) {
                        val entry = iter.next()
                        top.pendingValue = entry.value
                        entry.key
                    } else {
                        null
                    }
                }

            if (nextChild == null) {
                stack.removeLast()
                memo[top.container] = top.hasNegZero
                if (top.hasNegZero && stack.isNotEmpty()) {
                    stack.last().hasNegZero = true
                }
                continue
            }

            if (nextChild.isRawSliceLocked) continue
            when (nextChild) {
                is CborFloat -> {
                    if ((canonicalizeNegativeZero && nextChild.value.toRawBits() == Long.MIN_VALUE) ||
                        (canonicalizeNaN && nextChild.value.isNaN())
                    ) {
                        top.hasNegZero = true
                        foundAnyBypassFloat = true
                    }
                }
                is CborArray, is CborMap -> {
                    val cached = memo[nextChild]
                    if (cached != null) {
                        if (cached) top.hasNegZero = true
                    } else {
                        stack.addLast(createNegZeroFrame(nextChild))
                    }
                }
                else -> {}
            }
        }
        return if (foundAnyBypassFloat) memo else null
    }

    private fun createNegZeroFrame(container: CborDataItem): NegZeroFrame =
        when (container) {
            is CborArray -> {
                container.semanticItems()
                NegZeroFrame(container = container, arrayItems = container.rawItems)
            }
            is CborMap -> {
                val pairs = container.internalEntryPairs()
                if (pairs != null) {
                    NegZeroFrame(container = container, mapPairs = pairs)
                } else {
                    container.semanticItems()
                    NegZeroFrame(container = container, mapIter = container.rawItems.entries.iterator())
                }
            }
            else -> error("Unexpected non-container in createNegZeroFrame")
        }

    @JvmSynthetic
    internal fun shouldBypassSliceForFloatNormalization(
        item: CborDataItem,
        canonicalizeNegativeZero: Boolean,
        canonicalizeNaN: Boolean,
        bypassMap: IdentityHashMap<CborDataItem, Boolean>?,
    ): Boolean {
        if (!canonicalizeNegativeZero && !canonicalizeNaN) return false
        if (item is CborFloat) {
            return (canonicalizeNegativeZero && item.value.toRawBits() == Long.MIN_VALUE) ||
                (canonicalizeNaN && item.value.isNaN())
        }
        return bypassMap != null && bypassMap[item] == java.lang.Boolean.TRUE
    }

    // --- Requirement 1 & 4: Exact 64-bit wire length precomputation ---

    private fun computeLength(
        ctx: EncoderContext,
        cur: CborDataItem,
        curInMapKey: Boolean,
        depth: Int,
    ): Long {
        if (cur.isRawSliceLocked && cur.hasCompleteRawSlice()) {
            return rawCompleteSliceLength(cur)
        }
        val config = ctx.config
        val retainSlices = ctx.retainSlices
        val bypassZero =
            retainSlices &&
                shouldBypassSliceForFloatNormalization(
                    cur,
                    config.canonicalizeNegativeZero,
                    config.canonicalizeNaN,
                    ctx.negZeroBypass,
                )
        if (retainSlices && !bypassZero && cur.hasCompleteRawSlice()) {
            return rawCompleteSliceLength(cur)
        }

        if (config.normalizeBignums && cur.tag != null) {
            CborBignum.validateNormalizableTagChain(cur)
            if (cur is CborByteString && (cur.tag.ulongValue == 2uL || cur.tag.ulongValue == 3uL)) {
                return computeNormalizedBignumLength(cur, cur.tag, retainSlices)
            }
        }

        val tagLen = computeTagChainLength(cur.tag, retainSlices)
        val bodyLenRaw = if (retainSlices && !bypassZero) cur.rawByteSizeOrNull() else null
        if (bodyLenRaw != null) {
            return addExactSize(tagLen, bodyLenRaw)
        }

        if (depth >= MAX_RECURSION_DEPTH && (cur is CborArray || cur is CborMap)) {
            return addExactSize(tagLen, computeContainerBodyLengthIterative(ctx, cur, curInMapKey))
        }

        val bodyLen =
            when (cur) {
                is CborInteger -> headerSizeLong(cur.ulongValue)
                is CborByteString -> computeByteStringBodyLength(cur, config, retainSlices)
                is CborTextString -> computeTextStringBodyLength(cur, config, retainSlices)
                is CborArray -> computeArrayBodyLength(ctx, cur, curInMapKey, depth)
                is CborMap -> computeMapBodyLength(ctx, cur, curInMapKey, depth)
                is CborSimpleValue -> computeSimpleValueBodyLength(cur)
                is CborFloat -> computeFloatBodyLength(cur, curInMapKey, config)
            }
        return addExactSize(tagLen, bodyLen)
    }

    private fun computeArrayBodyLength(
        ctx: EncoderContext,
        cur: CborArray,
        curInMapKey: Boolean,
        depth: Int,
    ): Long {
        cur.ensureMaterializedForRead()
        val arr = cur.rawArrayOrNull()
        if (arr != null) {
            var total =
                if (cur.chunked && (!ctx.config.definiteLengthsOnly || cur.preserveIndefiniteFraming)) {
                    2L
                } else {
                    headerSizeLong(arr.size.toULong())
                }
            for (i in 0 until arr.size) {
                total = addExactSize(total, computeLength(ctx, arr[i], curInMapKey, depth + 1))
            }
            return total
        }
        val elements = cur.rawListOrNull()!!
        var total =
            if (cur.chunked && (!ctx.config.definiteLengthsOnly || cur.preserveIndefiniteFraming)) {
                2L
            } else {
                headerSizeLong(elements.size.toULong())
            }
        for (i in 0 until elements.size) {
            total = addExactSize(total, computeLength(ctx, elements[i], curInMapKey, depth + 1))
        }
        return total
    }

    private fun computeMapBodyLength(
        ctx: EncoderContext,
        cur: CborMap,
        curInMapKey: Boolean,
        depth: Int,
    ): Long {
        val config = ctx.config
        val rawPairs = cur.materializeStreamingPairsForEncoding()
        if (config.canonicalMode == CanonicalMode.NONE) {
            if (rawPairs != null) {
                if (!config.allowDuplicateMapKeys) {
                    validatePlainMapPairUniqueKeys(rawPairs, config.normalizeBignums, config.canonicalizeNaN)
                }
                var total =
                    if (cur.chunked && !config.definiteLengthsOnly) {
                        2L
                    } else {
                        headerSizeLong(rawPairs.size.toULong())
                    }
                for (i in 0 until rawPairs.size) {
                    val (k, v) = rawPairs[i]
                    total = addExactSize(total, computeLength(ctx, k, true, depth + 1))
                    total = addExactSize(total, computeLength(ctx, v, curInMapKey, depth + 1))
                }
                return total
            }
            cur.ensureMaterializedForRead()
            val kvs = cur.flatKvsOrNull()
            if (kvs != null) {
                if (!config.allowDuplicateMapKeys) {
                    validatePlainCborMapUniqueKeysFlat(cur, kvs, config.normalizeBignums, config.canonicalizeNaN)
                }
                var total =
                    if (cur.chunked && !config.definiteLengthsOnly) {
                        2L
                    } else {
                        headerSizeLong((kvs.size ushr 1).toULong())
                    }
                var i = 0
                while (i < kvs.size) {
                    total = addExactSize(total, computeLength(ctx, kvs[i], true, depth + 1))
                    total = addExactSize(total, computeLength(ctx, kvs[i + 1], curInMapKey, depth + 1))
                    i += 2
                }
                return total
            }
            val entries = cur.mapStorageOrNull()!!
            if (!config.allowDuplicateMapKeys) {
                validatePlainCborMapUniqueKeys(cur, entries, config.normalizeBignums, config.canonicalizeNaN)
            }
            var total =
                if (cur.chunked && !config.definiteLengthsOnly) {
                    2L
                } else {
                    headerSizeLong(entries.size.toULong())
                }
            for ((k, v) in entries) {
                total = addExactSize(total, computeLength(ctx, k, true, depth + 1))
                total = addExactSize(total, computeLength(ctx, v, curInMapKey, depth + 1))
            }
            return total
        }

        // Canonical mode: wire length is order-invariant (definite header + sum of encoded key and value lengths)
        if (rawPairs != null) {
            var total = headerSizeLong(rawPairs.size.toULong())
            for (i in 0 until rawPairs.size) {
                val (k, v) = rawPairs[i]
                total = addExactSize(total, computeLength(ctx, k, true, depth + 1))
                total = addExactSize(total, computeLength(ctx, v, curInMapKey, depth + 1))
            }
            return total
        }
        cur.ensureMaterializedForRead()
        val kvs = cur.flatKvsOrNull()
        if (kvs != null) {
            var total = headerSizeLong((kvs.size ushr 1).toULong())
            var i = 0
            while (i < kvs.size) {
                total = addExactSize(total, computeLength(ctx, kvs[i], true, depth + 1))
                total = addExactSize(total, computeLength(ctx, kvs[i + 1], curInMapKey, depth + 1))
                i += 2
            }
            return total
        }
        val entries = cur.mapStorageOrNull()!!
        var total = headerSizeLong(entries.size.toULong())
        for ((k, v) in entries) {
            total = addExactSize(total, computeLength(ctx, k, true, depth + 1))
            total = addExactSize(total, computeLength(ctx, v, curInMapKey, depth + 1))
        }
        return total
    }

    private sealed class LengthTask {
        class Item(
            val item: CborDataItem,
            val inMapKey: Boolean,
        ) : LengthTask()

        class ArrayItems(
            val elements: List<CborDataItem>,
            val inMapKey: Boolean,
            var index: Int = 0,
        ) : LengthTask()

        class MapPairs(
            val pairs: List<Pair<CborDataItem, CborDataItem>>,
            val inMapKey: Boolean,
            var index: Int = 0,
        ) : LengthTask()

        class MapIter(
            val iter: Iterator<Map.Entry<CborDataItem, CborDataItem>>,
            val inMapKey: Boolean,
        ) : LengthTask()
    }

    private fun computeContainerBodyLengthIterative(
        ctx: EncoderContext,
        rootContainer: CborDataItem,
        rootInMapKey: Boolean,
    ): Long {
        val stack = ArrayDeque<LengthTask>()
        var total = enqueueContainerBodyForLength(ctx, rootContainer, rootInMapKey, stack)
        val config = ctx.config
        val retainSlices = ctx.retainSlices

        while (stack.isNotEmpty()) {
            when (val task = stack.removeLast()) {
                is LengthTask.ArrayItems -> {
                    if (task.index < task.elements.size) {
                        val child = task.elements[task.index++]
                        if (task.index < task.elements.size) stack.addLast(task)
                        stack.addLast(LengthTask.Item(child, task.inMapKey))
                    }
                }
                is LengthTask.MapPairs -> {
                    if (task.index < task.pairs.size) {
                        val (k, v) = task.pairs[task.index++]
                        if (task.index < task.pairs.size) stack.addLast(task)
                        stack.addLast(LengthTask.Item(v, task.inMapKey))
                        stack.addLast(LengthTask.Item(k, true))
                    }
                }
                is LengthTask.MapIter -> {
                    if (task.iter.hasNext()) {
                        val entry = task.iter.next()
                        if (task.iter.hasNext()) stack.addLast(task)
                        stack.addLast(LengthTask.Item(entry.value, task.inMapKey))
                        stack.addLast(LengthTask.Item(entry.key, true))
                    }
                }
                is LengthTask.Item -> {
                    val cur = task.item
                    val curInMapKey = task.inMapKey
                    if (cur.isRawSliceLocked && cur.hasCompleteRawSlice()) {
                        total = addExactSize(total, rawCompleteSliceLength(cur))
                        continue
                    }
                    val bypassZero =
                        retainSlices &&
                            shouldBypassSliceForFloatNormalization(
                                cur,
                                config.canonicalizeNegativeZero,
                                config.canonicalizeNaN,
                                ctx.negZeroBypass,
                            )
                    if (retainSlices && !bypassZero && cur.hasCompleteRawSlice()) {
                        total = addExactSize(total, rawCompleteSliceLength(cur))
                        continue
                    }
                    if (config.normalizeBignums && cur.tag != null) {
                        CborBignum.validateNormalizableTagChain(cur)
                        if (cur is CborByteString && (cur.tag.ulongValue == 2uL || cur.tag.ulongValue == 3uL)) {
                            total = addExactSize(total, computeNormalizedBignumLength(cur, cur.tag, retainSlices))
                            continue
                        }
                    }
                    total = addExactSize(total, computeTagChainLength(cur.tag, retainSlices))
                    val bodyLenRaw = if (retainSlices && !bypassZero) cur.rawByteSizeOrNull() else null
                    if (bodyLenRaw != null) {
                        total = addExactSize(total, bodyLenRaw)
                        continue
                    }
                    val scalarOrHeaderLen =
                        when (cur) {
                            is CborInteger -> headerSizeLong(cur.ulongValue)
                            is CborByteString -> computeByteStringBodyLength(cur, config, retainSlices)
                            is CborTextString -> computeTextStringBodyLength(cur, config, retainSlices)
                            is CborSimpleValue -> computeSimpleValueBodyLength(cur)
                            is CborFloat -> computeFloatBodyLength(cur, curInMapKey, config)
                            is CborArray, is CborMap -> enqueueContainerBodyForLength(ctx, cur, curInMapKey, stack)
                        }
                    total = addExactSize(total, scalarOrHeaderLen)
                }
            }
        }
        return total
    }

    private fun enqueueContainerBodyForLength(
        ctx: EncoderContext,
        cur: CborDataItem,
        curInMapKey: Boolean,
        stack: ArrayDeque<LengthTask>,
    ): Long {
        val config = ctx.config
        return when (cur) {
            is CborArray -> {
                cur.semanticItems()
                val elements = cur.rawItems
                if (elements.isNotEmpty()) {
                    stack.addLast(LengthTask.ArrayItems(elements, curInMapKey, 0))
                }
                if (cur.chunked && (!config.definiteLengthsOnly || cur.preserveIndefiniteFraming)) {
                    2L
                } else {
                    headerSizeLong(elements.size.toULong())
                }
            }
            is CborMap -> {
                val rawPairs = cur.materializeStreamingPairsForEncoding()
                if (rawPairs != null) {
                    if (config.canonicalMode == CanonicalMode.NONE && !config.allowDuplicateMapKeys) {
                        validatePlainMapPairUniqueKeys(rawPairs, config.normalizeBignums, config.canonicalizeNaN)
                    }
                    if (rawPairs.isNotEmpty()) {
                        stack.addLast(LengthTask.MapPairs(rawPairs, curInMapKey, 0))
                    }
                    if (config.canonicalMode == CanonicalMode.NONE && cur.chunked && !config.definiteLengthsOnly) {
                        2L
                    } else {
                        headerSizeLong(rawPairs.size.toULong())
                    }
                } else {
                    cur.semanticItems()
                    val entries = cur.rawItems
                    if (config.canonicalMode == CanonicalMode.NONE && !config.allowDuplicateMapKeys) {
                        validatePlainCborMapUniqueKeys(cur, entries, config.normalizeBignums, config.canonicalizeNaN)
                    }
                    if (entries.isNotEmpty()) {
                        stack.addLast(LengthTask.MapIter(entries.entries.iterator(), curInMapKey))
                    }
                    if (config.canonicalMode == CanonicalMode.NONE && cur.chunked && !config.definiteLengthsOnly) {
                        2L
                    } else {
                        headerSizeLong(entries.size.toULong())
                    }
                }
            }
            else -> error("Expected CborArray or CborMap")
        }
    }

    // --- Scalar & String Length Helpers ---

    private fun computeTagChainLength(
        tag: CborTag?,
        retainSlices: Boolean,
    ): Long {
        if (tag == null) return 0L
        var total = 0L
        var cur = tag
        while (cur != null) {
            val tagRawLen = if (retainSlices) cur.rawByteSizeOrNull() else null
            val tLen = tagRawLen ?: headerSizeLong(cur.ulongValue)
            total = addExactSize(total, tLen)
            cur = cur.tag
        }
        return total
    }

    private fun definitePayloadLengthByteString(cur: CborByteString): Long {
        val cached = cur.cachedBufferOrNull()
        if (cached != null) return cached.limit
        val arr = cur.rawPayloadByteArrayOrNull()
        if (arr != null) return cur.rawPayloadByteArrayLength().toLong()
        val encoded = requireNotNull(cur.cbor) { "buffer or cbor must be non-null" }
        val offset = definiteStringPayloadOffset(encoded, "Invalid byte string header")
        return encoded.byteSize() - offset
    }

    private fun computeByteStringBodyLength(
        cur: CborByteString,
        config: CborEncoderConfig,
        retainSlices: Boolean,
    ): Long {
        if (!cur.chunked) {
            val len = definitePayloadLengthByteString(cur)
            return addExactSize(headerSizeLong(len.toULong()), len)
        }
        val chunks = cur.previewChunks()
        if (!config.definiteLengthsOnly) {
            var total = 2L
            for (i in 0 until chunks.size) {
                val chunk = chunks[i]
                require(!chunk.chunked && chunk.tag == null) { "Byte string chunks must be untagged and definite" }
                val chunkSlice = if (retainSlices) chunk.cbor else null
                val chunkWireLen =
                    if (chunkSlice != null) {
                        chunkSlice.byteSize()
                    } else {
                        val pLen = definitePayloadLengthByteString(chunk)
                        addExactSize(headerSizeLong(pLen.toULong()), pLen)
                    }
                total = addExactSize(total, chunkWireLen)
            }
            return total
        }
        var totalPayload = 0L
        for (i in 0 until chunks.size) {
            val chunk = chunks[i]
            require(!chunk.chunked && chunk.tag == null) { "Byte string chunks must be untagged and definite" }
            totalPayload = addExactSize(totalPayload, definitePayloadLengthByteString(chunk))
        }
        return addExactSize(headerSizeLong(totalPayload.toULong()), totalPayload)
    }

    private fun definitePayloadLengthTextString(cur: CborTextString): Long {
        val cached = cur.cachedBufferOrNull()
        if (cached != null) return cached.limit
        val arr = cur.rawPayloadByteArrayOrNull()
        if (arr != null) return cur.rawPayloadByteArrayLength().toLong()
        val encoded = cur.cbor
        if (encoded != null) {
            val offset = definiteStringPayloadOffset(encoded, "Invalid text string header")
            return encoded.byteSize() - offset
        }
        val text = requireNotNull(cur.cachedValueOrNull()) { "value or cbor must be non-null" }
        return utf8ByteLength(text)
    }

    private fun computeTextStringBodyLength(
        cur: CborTextString,
        config: CborEncoderConfig,
        retainSlices: Boolean,
    ): Long {
        if (!cur.chunked) {
            val len = definitePayloadLengthTextString(cur)
            return addExactSize(headerSizeLong(len.toULong()), len)
        }
        val chunks = cur.previewChunks()
        if (!config.definiteLengthsOnly) {
            var total = 2L
            for (i in 0 until chunks.size) {
                val chunk = chunks[i]
                require(!chunk.chunked && chunk.tag == null) { "Text string chunks must be untagged and definite" }
                val chunkSlice = if (retainSlices) chunk.cbor else null
                val chunkWireLen =
                    if (chunkSlice != null) {
                        chunkSlice.byteSize()
                    } else {
                        val pLen = definitePayloadLengthTextString(chunk)
                        addExactSize(headerSizeLong(pLen.toULong()), pLen)
                    }
                total = addExactSize(total, chunkWireLen)
            }
            return total
        }
        var totalPayload = 0L
        for (i in 0 until chunks.size) {
            val chunk = chunks[i]
            require(!chunk.chunked && chunk.tag == null) { "Text string chunks must be untagged and definite" }
            val cached = chunk.cachedBufferOrNull()
            val encoded = chunk.cbor
            val chunkLen =
                if (cached != null) {
                    cached.limit
                } else if (encoded != null) {
                    val offset = definiteStringPayloadOffset(encoded, "Invalid text string header")
                    encoded.byteSize() - offset
                } else {
                    val text = requireNotNull(chunk.cachedValueOrNull()) { "value or cbor must be non-null" }
                    val maybeLen = utf8ByteLengthOrNegativeOnSurrogate(text)
                    if (maybeLen < 0L) {
                        val merged = cur.value
                        val mergedLen = utf8ByteLength(merged)
                        return addExactSize(headerSizeLong(mergedLen.toULong()), mergedLen)
                    }
                    maybeLen
                }
            totalPayload = addExactSize(totalPayload, chunkLen)
        }
        return addExactSize(headerSizeLong(totalPayload.toULong()), totalPayload)
    }

    private fun computeNormalizedBignumLength(
        cur: CborByteString,
        innerTag: CborTag,
        retainSlices: Boolean,
    ): Long {
        val outerTagsLen = computeTagChainLength(innerTag.tag, retainSlices)
        if (!cur.chunked) {
            val seg: MemorySegment
            val baseOffset: Long
            val payloadLen: Long
            val cached = cur.cachedBufferOrNull()
            if (cached != null) {
                seg = cached.internalSegment()
                baseOffset = 0L
                payloadLen = cached.limit
            } else {
                val encoded = requireNotNull(cur.cbor) { "buffer or cbor must be non-null" }
                baseOffset = definiteStringPayloadOffset(encoded, "Invalid byte string header")
                seg = encoded
                payloadLen = encoded.byteSize() - baseOffset
            }
            var skip = 0L
            while (skip < payloadLen && seg.get(ValueLayout.JAVA_BYTE, baseOffset + skip) == 0.toByte()) {
                skip++
            }
            val minLen = payloadLen - skip
            if (minLen <= 8L) {
                var u = 0uL
                for (i in 0L until minLen) {
                    u = (u shl 8) or (seg.get(ValueLayout.JAVA_BYTE, baseOffset + skip + i).toInt() and 0xff).toULong()
                }
                return addExactSize(outerTagsLen, headerSizeLong(u))
            }
            return addExactSize(outerTagsLen, addExactSize(1L + headerSizeLong(minLen.toULong()), minLen))
        }

        val chunks = cur.previewChunks()
        var foundNonZero = false
        var minLen = 0L
        var smallAcc = 0uL
        for (i in 0 until chunks.size) {
            val chunk = chunks[i]
            require(!chunk.chunked && chunk.tag == null) { "Byte string chunks must be untagged and definite" }
            val seg: MemorySegment
            val baseOffset: Long
            val cLen: Long
            val cached = chunk.cachedBufferOrNull()
            if (cached != null) {
                seg = cached.internalSegment()
                baseOffset = 0L
                cLen = cached.limit
            } else {
                val encoded = requireNotNull(chunk.cbor) { "buffer or cbor must be non-null" }
                baseOffset = definiteStringPayloadOffset(encoded, "Invalid byte string header")
                seg = encoded
                cLen = encoded.byteSize() - baseOffset
            }
            var offset = 0L
            if (!foundNonZero) {
                while (offset < cLen && seg.get(ValueLayout.JAVA_BYTE, baseOffset + offset) == 0.toByte()) {
                    offset++
                }
                if (offset == cLen) continue
                foundNonZero = true
            }
            val rem = cLen - offset
            val prevMinLen = minLen
            minLen = addExactSize(minLen, rem)
            if (minLen <= 8L) {
                for (j in 0L until rem) {
                    smallAcc = (smallAcc shl 8) or (seg.get(ValueLayout.JAVA_BYTE, baseOffset + offset + j).toInt() and 0xff).toULong()
                }
            } else if (prevMinLen <= 8L) {
                smallAcc = 0uL
            }
        }
        if (minLen <= 8L) {
            return addExactSize(outerTagsLen, headerSizeLong(smallAcc))
        }
        return addExactSize(outerTagsLen, addExactSize(1L + headerSizeLong(minLen.toULong()), minLen))
    }

    private fun computeSimpleValueBodyLength(cur: CborSimpleValue): Long {
        if (cur.cborSimpleValueType == CborSimpleValueType.RESERVED) {
            throw CborException("Reserved simple value type")
        }
        return if (cur.unsignedValue.toInt() <= 23) 1L else 2L
    }

    private fun computeFloatBodyLength(
        cur: CborFloat,
        curInMapKey: Boolean,
        config: CborEncoderConfig,
    ): Long {
        val shouldCanonicalizeZero =
            config.canonicalizeNegativeZero ||
                (curInMapKey && config.canonicalMode != CanonicalMode.NONE)
        val rawBits = cur.value.toRawBits()
        val effectiveValue =
            if (shouldCanonicalizeZero && (rawBits and Long.MAX_VALUE) == 0L) {
                Double.fromBits(0L)
            } else {
                cur.value
            }
        if (effectiveValue.isNaN() && config.canonicalizeNaN) {
            return 3L
        }
        if (config.narrowFloats) {
            return selectShortestFloat(
                value = effectiveValue,
                canonicalizeNaN = config.canonicalizeNaN,
                canonicalMode = config.canonicalMode,
                onHalf = { 3L },
                onSingle = { 5L },
                onDouble = { 9L },
            )
        }
        if (config.canonicalMode != CanonicalMode.NONE && effectiveValue.isNaN()) {
            if (cur.type != CborOtherType.IEEE_754_HALF_PRECISION_FLOAT ||
                effectiveValue.toRawBits() != 0x7ff8000000000000L ||
                (doubleToHalfBits(effectiveValue) and 0xffff) != 0x7e00
            ) {
                throw CborException(
                    "Non-canonical NaN encoding is not permitted in ${config.canonicalMode} mode; only 0xf97e00 is valid",
                )
            }
        }
        return when (cur.type) {
            CborOtherType.IEEE_754_HALF_PRECISION_FLOAT -> 3L
            CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT -> 5L
            else -> 9L
        }
    }

    // --- Requirement 2, 4, 5, 7: Direct ByteArray Writer ---

    private fun writeByteArray(
        ctx: EncoderContext,
        cur: CborDataItem,
        curInMapKey: Boolean,
        dst: ByteArray,
        pos: Int,
        depth: Int,
    ): Int {
        if (cur.isRawSliceLocked && cur.hasCompleteRawSlice()) {
            return writeCompleteRawSliceToByteArray(cur, dst, pos)
        }
        val config = ctx.config
        val retainSlices = ctx.retainSlices
        val bypassZero =
            retainSlices &&
                shouldBypassSliceForFloatNormalization(
                    item = cur,
                    canonicalizeNegativeZero = config.canonicalizeNegativeZero,
                    canonicalizeNaN = config.canonicalizeNaN,
                    bypassMap = ctx.negZeroBypass,
                )
        if (retainSlices && !bypassZero && cur.hasCompleteRawSlice()) {
            return writeCompleteRawSliceToByteArray(cur, dst, pos)
        }

        if (config.normalizeBignums && cur.tag != null) {
            CborBignum.validateNormalizableTagChain(cur)
            if (cur is CborByteString && (cur.tag.ulongValue == 2uL || cur.tag.ulongValue == 3uL)) {
                return writeNormalizedBignumByteArray(ctx, cur, cur.tag, retainSlices, dst, pos)
            }
        }

        val pAfterTags = writeTagChainByteArray(ctx, cur.tag, retainSlices, dst, pos)
        if (retainSlices && !bypassZero && cur.hasRawWire) {
            return cur.writeRawWireToByteArray(dst, pAfterTags)
        }

        if (depth >= MAX_RECURSION_DEPTH && (cur is CborArray || cur is CborMap)) {
            return writeContainerBodyIterativeByteArray(ctx, cur, curInMapKey, dst, pAfterTags)
        }

        return when (cur) {
            is CborInteger -> writeHeaderByteArray(dst, pAfterTags, cur.majorType.value, cur.ulongValue)
            is CborByteString -> writeByteStringBodyByteArray(cur, config, retainSlices, dst, pAfterTags)
            is CborTextString -> writeTextStringBodyByteArray(cur, config, retainSlices, dst, pAfterTags)
            is CborArray -> writeArrayBodyByteArray(ctx, cur, curInMapKey, dst, pAfterTags, depth)
            is CborMap -> writeMapBodyByteArray(ctx, cur, curInMapKey, dst, pAfterTags, depth)
            is CborSimpleValue -> writeSimpleValueBodyByteArray(cur, dst, pAfterTags)
            is CborFloat -> writeFloatBodyByteArray(cur, curInMapKey, config, dst, pAfterTags)
        }
    }

    private fun writeArrayBodyByteArray(
        ctx: EncoderContext,
        cur: CborArray,
        curInMapKey: Boolean,
        dst: ByteArray,
        pos: Int,
        depth: Int,
    ): Int {
        val arr = cur.rawArrayOrNull()
        val indefinite = cur.chunked && (!ctx.config.definiteLengthsOnly || cur.preserveIndefiniteFraming)
        if (arr != null) {
            var p =
                if (indefinite) {
                    dst[pos] = 0x9f.toByte()
                    pos + 1
                } else {
                    writeHeaderByteArray(dst, pos, 4, arr.size.toULong())
                }
            for (i in 0 until arr.size) {
                p = writeByteArray(ctx, arr[i], curInMapKey, dst, p, depth + 1)
            }
            if (indefinite) {
                dst[p++] = 0xff.toByte()
            }
            return p
        }
        val elements = cur.rawListOrNull()!!
        var p =
            if (indefinite) {
                dst[pos] = 0x9f.toByte()
                pos + 1
            } else {
                writeHeaderByteArray(dst, pos, 4, elements.size.toULong())
            }
        for (i in 0 until elements.size) {
            p = writeByteArray(ctx, elements[i], curInMapKey, dst, p, depth + 1)
        }
        if (indefinite) {
            dst[p++] = 0xff.toByte()
        }
        return p
    }

    private fun writeMapBodyByteArray(
        ctx: EncoderContext,
        cur: CborMap,
        curInMapKey: Boolean,
        dst: ByteArray,
        pos: Int,
        depth: Int,
    ): Int {
        val config = ctx.config
        if (config.canonicalMode == CanonicalMode.NONE) {
            val rawPairs = cur.internalEntryPairs()
            val indefinite = cur.chunked && !config.definiteLengthsOnly
            if (rawPairs != null) {
                var p =
                    if (indefinite) {
                        dst[pos] = 0xbf.toByte()
                        pos + 1
                    } else {
                        writeHeaderByteArray(dst, pos, 5, rawPairs.size.toULong())
                    }
                for (i in 0 until rawPairs.size) {
                    val (k, v) = rawPairs[i]
                    p = writeByteArray(ctx, k, true, dst, p, depth + 1)
                    p = writeByteArray(ctx, v, curInMapKey, dst, p, depth + 1)
                }
                if (indefinite) dst[p++] = 0xff.toByte()
                return p
            }
            val kvs = cur.flatKvsOrNull()
            if (kvs != null) {
                var p =
                    if (indefinite) {
                        dst[pos] = 0xbf.toByte()
                        pos + 1
                    } else {
                        writeHeaderByteArray(dst, pos, 5, (kvs.size ushr 1).toULong())
                    }
                var i = 0
                while (i < kvs.size) {
                    p = writeByteArray(ctx, kvs[i], true, dst, p, depth + 1)
                    p = writeByteArray(ctx, kvs[i + 1], curInMapKey, dst, p, depth + 1)
                    i += 2
                }
                if (indefinite) dst[p++] = 0xff.toByte()
                return p
            }
            val entries = cur.mapStorageOrNull()!!
            var p =
                if (indefinite) {
                    dst[pos] = 0xbf.toByte()
                    pos + 1
                } else {
                    writeHeaderByteArray(dst, pos, 5, entries.size.toULong())
                }
            for ((k, v) in entries) {
                p = writeByteArray(ctx, k, true, dst, p, depth + 1)
                p = writeByteArray(ctx, v, curInMapKey, dst, p, depth + 1)
            }
            if (indefinite) dst[p++] = 0xff.toByte()
            return p
        }
        return writeCanonicalMapBodyByteArray(ctx, cur, curInMapKey, dst, pos, depth)
    }

    private fun writeCanonicalMapBodyByteArray(
        ctx: EncoderContext,
        cur: CborMap,
        curInMapKey: Boolean,
        dst: ByteArray,
        pos: Int,
        depth: Int,
    ): Int {
        val rawPairs = cur.internalEntryPairs()
        val flatKvs = if (rawPairs == null) cur.flatKvsOrNull() else null
        val entriesMap = if (rawPairs == null && flatKvs == null) cur.mapStorageOrNull() else null
        val count = rawPairs?.size ?: if (flatKvs != null) flatKvs.size ushr 1 else entriesMap!!.size
        if (count == 0) {
            dst[pos] = 0xa0.toByte()
            return pos + 1
        }
        if (count == 1) {
            dst[pos] = 0xa1.toByte()
            val pAfterKey: Int
            val singleVal: CborDataItem
            if (rawPairs != null) {
                val pair = rawPairs[0]
                pAfterKey = writeByteArray(ctx, pair.first, true, dst, pos + 1, depth + 1)
                singleVal = pair.second
            } else if (flatKvs != null) {
                pAfterKey = writeByteArray(ctx, flatKvs[0], true, dst, pos + 1, depth + 1)
                singleVal = flatKvs[1]
            } else {
                val entry = entriesMap!!.entries.iterator().next()
                pAfterKey = writeByteArray(ctx, entry.key, true, dst, pos + 1, depth + 1)
                singleVal = entry.value
            }
            return writeByteArray(ctx, singleVal, curInMapKey, dst, pAfterKey, depth + 1)
        }

        if (entriesMap != null && CanonicalKeyCompare.canStreamCanonicalMapDirectly(cur, entriesMap, ctx.config)) {
            var p = writeHeaderByteArray(dst, pos, 5, count.toULong())
            for ((k, v) in entriesMap) {
                p = writeByteArray(ctx, k, true, dst, p, depth + 1)
                p = writeByteArray(ctx, v, curInMapKey, dst, p, depth + 1)
            }
            return p
        }

        val sortOrder =
            if (ctx.config.canonicalMode == CanonicalMode.CORE_DETERMINISTIC) {
                CanonicalSortOrder.CORE_DETERMINISTIC
            } else {
                CanonicalSortOrder.LENGTH_FIRST
            }
        if (rawPairs == null && !cur.preserveEntryOrder) {
            val fastEnd =
                tryWriteFastCanonicalMapByteArray(
                    ctx = ctx,
                    flatKvs = flatKvs,
                    entriesMap = entriesMap,
                    count = count,
                    sortOrder = sortOrder,
                    curInMapKey = curInMapKey,
                    dst = dst,
                    pos = pos,
                    depth = depth,
                )
            if (fastEnd >= 0) return fastEnd
        }

        val scratch = ctx.acquireScratch()
        val baseByte = scratch.byteWatermark
        val baseSlot = scratch.slotWatermark
        var completed = false
        try {
            prepareCanonicalMapInScratch(ctx, cur, rawPairs, flatKvs, entriesMap, count, scratch, baseSlot, depth)
            var p = writeHeaderByteArray(dst, pos, 5, count.toULong())
            val preserveOrder = cur.preserveEntryOrder
            for (j in 0 until count) {
                val slot = if (preserveOrder) baseSlot + j else scratch.order[baseSlot + j]
                val kStart = scratch.starts[slot]
                val kLen = scratch.ends[slot] - kStart
                if (kLen > 0) {
                    System.arraycopy(scratch.buf, kStart, dst, p, kLen)
                    p += kLen
                }
                val v = scratch.values[slot]!!
                scratch.values[slot] = null
                p = writeByteArray(ctx, v, curInMapKey, dst, p, depth + 1)
            }
            completed = true
            return p
        } finally {
            if (!completed) {
                for (j in 0 until count) {
                    if (baseSlot + j < scratch.values.size) {
                        scratch.values[baseSlot + j] = null
                    }
                }
            }
            scratch.slotWatermark = baseSlot
            scratch.byteWatermark = baseByte
        }
    }

    private fun prepareCanonicalMapInScratch(
        ctx: EncoderContext,
        cur: CborMap,
        rawPairs: List<Pair<CborDataItem, CborDataItem>>?,
        flatKvs: Array<CborDataItem>?,
        entriesMap: Map<CborDataItem, CborDataItem>?,
        count: Int,
        scratch: CanonicalScratch,
        baseSlot: Int,
        depth: Int,
    ) {
        scratch.ensureSlots(baseSlot + count)
        scratch.slotWatermark = baseSlot + count

        if (rawPairs != null) {
            for (i in 0 until count) {
                val pair = rawPairs[i]
                encodeKeyIntoScratchSlot(ctx, pair.first, pair.second, scratch, baseSlot + i, depth)
            }
        } else if (flatKvs != null) {
            for (i in 0 until count) {
                val base = i shl 1
                encodeKeyIntoScratchSlot(ctx, flatKvs[base], flatKvs[base + 1], scratch, baseSlot + i, depth)
            }
        } else {
            var i = 0
            for ((k, v) in entriesMap!!) {
                encodeKeyIntoScratchSlot(ctx, k, v, scratch, baseSlot + i, depth)
                i++
            }
        }

        val config = ctx.config
        val sortOrder =
            if (config.canonicalMode == CanonicalMode.CORE_DETERMINISTIC) {
                CanonicalSortOrder.CORE_DETERMINISTIC
            } else {
                CanonicalSortOrder.LENGTH_FIRST
            }
        if (!cur.preserveEntryOrder || !config.allowDuplicateMapKeys) {
            sortKeySlots(scratch, baseSlot, count, sortOrder)
            checkSortedAdjacentDuplicates(scratch, baseSlot, count)
        }
    }

    private fun encodeKeyIntoScratchSlot(
        ctx: EncoderContext,
        key: CborDataItem,
        value: CborDataItem,
        scratch: CanonicalScratch,
        slot: Int,
        depth: Int,
    ) {
        if (!key.isRawSliceLocked && key.tag == null) {
            when (key) {
                is CborInteger -> {
                    val kStart = scratch.ensureHeadroom(9)
                    val endPos = writeHeaderByteArray(scratch.buf, kStart, key.majorType.value, key.ulongValue)
                    scratch.byteWatermark = endPos
                    scratch.starts[slot] = kStart
                    scratch.ends[slot] = endPos
                    scratch.order[slot] = slot
                    scratch.values[slot] = value
                    return
                }
                is CborTextString -> {
                    if (!key.chunked) {
                        val cached = key.cachedBufferOrNull()
                        if (cached != null) {
                            val pLenLong = cached.limit
                            if (pLenLong <= Int.MAX_VALUE - 9) {
                                val pLen = pLenLong.toInt()
                                val kStart = scratch.ensureHeadroom(9 + pLen)
                                val p = writeHeaderByteArray(scratch.buf, kStart, 3, pLenLong.toULong())
                                if (pLen > 0) {
                                    MemorySegment.copy(cached.internalSegment(), ValueLayout.JAVA_BYTE, 0L, scratch.buf, p, pLen)
                                }
                                val endPos = p + pLen
                                scratch.byteWatermark = endPos
                                scratch.starts[slot] = kStart
                                scratch.ends[slot] = endPos
                                scratch.order[slot] = slot
                                scratch.values[slot] = value
                                return
                            }
                        } else {
                            val rawArr = key.rawPayloadByteArrayOrNull()
                            if (rawArr != null) {
                                val pLen = key.rawPayloadByteArrayLength()
                                if (pLen <= Int.MAX_VALUE - 9) {
                                    val kStart = scratch.ensureHeadroom(9 + pLen)
                                    val p = writeHeaderByteArray(scratch.buf, kStart, 3, pLen.toULong())
                                    if (pLen > 0) {
                                        System.arraycopy(rawArr, key.rawPayloadByteArrayOffset(), scratch.buf, p, pLen)
                                    }
                                    val endPos = p + pLen
                                    scratch.byteWatermark = endPos
                                    scratch.starts[slot] = kStart
                                    scratch.ends[slot] = endPos
                                    scratch.order[slot] = slot
                                    scratch.values[slot] = value
                                    return
                                }
                            } else {
                                val encoded = key.cbor
                                if (encoded != null) {
                                    val offset = definiteStringPayloadOffset(encoded, "Invalid text string header")
                                    val pLenLong = encoded.byteSize() - offset
                                    if (pLenLong <= Int.MAX_VALUE - 9) {
                                        val pLen = pLenLong.toInt()
                                        val kStart = scratch.ensureHeadroom(9 + pLen)
                                        val p = writeHeaderByteArray(scratch.buf, kStart, 3, pLenLong.toULong())
                                        if (pLen > 0) {
                                            MemorySegment.copy(encoded, ValueLayout.JAVA_BYTE, offset, scratch.buf, p, pLen)
                                        }
                                        val endPos = p + pLen
                                        scratch.byteWatermark = endPos
                                        scratch.starts[slot] = kStart
                                        scratch.ends[slot] = endPos
                                        scratch.order[slot] = slot
                                        scratch.values[slot] = value
                                        return
                                    }
                                }
                            }
                        }
                    }
                }
                is CborByteString -> {
                    if (!key.chunked) {
                        val cached = key.cachedBufferOrNull()
                        if (cached == null) {
                            val rawArr = key.rawPayloadByteArrayOrNull()
                            if (rawArr != null) {
                                val pLen = key.rawPayloadByteArrayLength()
                                if (pLen <= Int.MAX_VALUE - 9) {
                                    val kStart = scratch.ensureHeadroom(9 + pLen)
                                    val p = writeHeaderByteArray(scratch.buf, kStart, 2, pLen.toULong())
                                    if (pLen > 0) {
                                        System.arraycopy(rawArr, key.rawPayloadByteArrayOffset(), scratch.buf, p, pLen)
                                    }
                                    val endPos = p + pLen
                                    scratch.byteWatermark = endPos
                                    scratch.starts[slot] = kStart
                                    scratch.ends[slot] = endPos
                                    scratch.order[slot] = slot
                                    scratch.values[slot] = value
                                    return
                                }
                            }
                        }
                        val pLenLong: Long
                        val srcSeg: MemorySegment
                        val srcOffset: Long
                        if (cached != null) {
                            srcSeg = cached.internalSegment()
                            srcOffset = 0L
                            pLenLong = cached.limit
                        } else {
                            val encoded = requireNotNull(key.cbor) { "buffer or cbor must be non-null" }
                            srcOffset = definiteStringPayloadOffset(encoded, "Invalid byte string header")
                            srcSeg = encoded
                            pLenLong = encoded.byteSize() - srcOffset
                        }
                        if (pLenLong <= Int.MAX_VALUE - 9) {
                            val pLen = pLenLong.toInt()
                            val kStart = scratch.ensureHeadroom(9 + pLen)
                            val p = writeHeaderByteArray(scratch.buf, kStart, 2, pLenLong.toULong())
                            if (pLen > 0) {
                                MemorySegment.copy(srcSeg, ValueLayout.JAVA_BYTE, srcOffset, scratch.buf, p, pLen)
                            }
                            val endPos = p + pLen
                            scratch.byteWatermark = endPos
                            scratch.starts[slot] = kStart
                            scratch.ends[slot] = endPos
                            scratch.order[slot] = slot
                            scratch.values[slot] = value
                            return
                        }
                    }
                }
                else -> {}
            }
        }
        val kLenLong = computeLength(ctx, key, true, depth + 1)
        if (kLenLong > Int.MAX_VALUE.toLong()) {
            throw CborException("Canonical map key length $kLenLong exceeds JVM ByteArray limit")
        }
        val kLen = kLenLong.toInt()
        val kStart = scratch.reserveBytes(kLen)
        val endPos =
            if (key is CborArray || key is CborMap) {
                val saved = ctx.scratch
                ctx.scratch = null
                try {
                    writeByteArray(ctx, key, true, scratch.buf, kStart, depth + 1)
                } finally {
                    ctx.scratch = saved
                }
            } else {
                writeByteArray(ctx, key, true, scratch.buf, kStart, depth + 1)
            }
        if (endPos - kStart != kLen) {
            throw CborException("Canonical key length mismatch: expected $kLen, wrote ${endPos - kStart}")
        }
        scratch.starts[slot] = kStart
        scratch.ends[slot] = endPos
        scratch.order[slot] = slot
        scratch.values[slot] = value
    }

    private fun sortKeySlots(
        scratch: CanonicalScratch,
        baseSlot: Int,
        count: Int,
        sortOrder: CanonicalSortOrder,
    ) {
        if (count <= 32) {
            insertionSortSlots(scratch.seg, scratch.starts, scratch.ends, scratch.order, baseSlot, baseSlot + count, sortOrder)
            return
        }
        mergeSortSlots(
            seg = scratch.seg,
            starts = scratch.starts,
            ends = scratch.ends,
            order = scratch.order,
            tmp = scratch.mergeTmp,
            left = baseSlot,
            right = baseSlot + count,
            sortOrder = sortOrder,
        )
    }

    private fun insertionSortSlots(
        seg: MemorySegment,
        starts: IntArray,
        ends: IntArray,
        order: IntArray,
        from: Int,
        to: Int,
        sortOrder: CanonicalSortOrder,
    ) {
        for (i in from + 1 until to) {
            val curSlot = order[i]
            val curStart = starts[curSlot].toLong()
            val curEnd = ends[curSlot].toLong()
            var j = i - 1
            while (j >= from) {
                val prevSlot = order[j]
                val cmp =
                    compareEncodedSlices(
                        seg,
                        starts[prevSlot].toLong(),
                        ends[prevSlot].toLong(),
                        curStart,
                        curEnd,
                        sortOrder,
                    )
                if (cmp <= 0) break
                order[j + 1] = prevSlot
                j--
            }
            order[j + 1] = curSlot
        }
    }

    private fun mergeSortSlots(
        seg: MemorySegment,
        starts: IntArray,
        ends: IntArray,
        order: IntArray,
        tmp: IntArray,
        left: Int,
        right: Int,
        sortOrder: CanonicalSortOrder,
    ) {
        if (right - left <= 24) {
            insertionSortSlots(seg, starts, ends, order, left, right, sortOrder)
            return
        }
        val mid = (left + right) ushr 1
        mergeSortSlots(seg, starts, ends, order, tmp, left, mid, sortOrder)
        mergeSortSlots(seg, starts, ends, order, tmp, mid, right, sortOrder)
        val lastLeft = order[mid - 1]
        val firstRight = order[mid]
        if (compareEncodedSlices(
                seg,
                starts[lastLeft].toLong(),
                ends[lastLeft].toLong(),
                starts[firstRight].toLong(),
                ends[firstRight].toLong(),
                sortOrder,
            ) <= 0
        ) {
            return
        }
        System.arraycopy(order, left, tmp, left, right - left)
        var p = left
        var q = mid
        var outIdx = left
        while (p < mid && q < right) {
            val sLeft = tmp[p]
            val sRight = tmp[q]
            val cmp =
                compareEncodedSlices(
                    seg,
                    starts[sLeft].toLong(),
                    ends[sLeft].toLong(),
                    starts[sRight].toLong(),
                    ends[sRight].toLong(),
                    sortOrder,
                )
            if (cmp <= 0) {
                order[outIdx++] = sLeft
                p++
            } else {
                order[outIdx++] = sRight
                q++
            }
        }
        while (p < mid) {
            order[outIdx++] = tmp[p++]
        }
        while (q < right) {
            order[outIdx++] = tmp[q++]
        }
    }

    private val FAST_ENTRY_CORE_COMPARATOR: Comparator<Map.Entry<CborDataItem, CborDataItem>?> =
        Comparator { a, b -> compareFastCanonicalKeyBytes(a!!.key, b!!.key) }

    private val FAST_ENTRY_LENGTH_COMPARATOR: Comparator<Map.Entry<CborDataItem, CborDataItem>?> =
        Comparator { a, b -> compareFastCanonicalKey(a!!.key, b!!.key, CanonicalSortOrder.LENGTH_FIRST) }

    private fun isFastCanonicalKey(
        item: CborDataItem,
        keyDepth: Int = 0,
    ): Boolean {
        if (item.tag != null || item.isRawSliceLocked) return false
        return when (item) {
            is CborInteger -> true
            is CborByteString ->
                !item.chunked && (item.rawPayloadByteArrayOrNull() != null || item.cachedBufferOrNull() != null)
            is CborTextString ->
                !item.chunked && (item.rawPayloadByteArrayOrNull() != null || item.cachedBufferOrNull() != null)
            is CborSimpleValue ->
                item.cborSimpleValueType != CborSimpleValueType.RESERVED && item.type != CborOtherType.BREAK
            is CborArray -> {
                if (keyDepth >= 4 || item.chunked || item.preserveIndefiniteFraming) return false
                val arr = item.rawArrayOrNull()
                if (arr != null) {
                    for (i in 0 until arr.size) {
                        if (!isFastCanonicalKey(arr[i], keyDepth + 1)) return false
                    }
                    true
                } else {
                    val list = item.rawListOrNull()!!
                    for (i in 0 until list.size) {
                        if (!isFastCanonicalKey(list[i], keyDepth + 1)) return false
                    }
                    true
                }
            }
            else -> false
        }
    }

    private fun fastKeyHeaderBytes(u: ULong): Long =
        when {
            u <= 23uL -> 1L
            u <= 0xffuL -> 2L
            u <= 0xffffuL -> 3L
            u <= 0xffffffffuL -> 5L
            else -> 9L
        }

    private fun fastByteStringLen(item: CborByteString): Long {
        val cached = item.cachedBufferOrNull()
        if (cached != null) return cached.limit
        return item.rawPayloadByteArrayLength().toLong()
    }

    private fun fastTextStringLen(item: CborTextString): Long {
        val cached = item.cachedBufferOrNull()
        if (cached != null) return cached.limit
        return item.rawPayloadByteArrayLength().toLong()
    }

    private fun fastCanonicalKeyLength(item: CborDataItem): Long =
        when (item) {
            is CborInteger -> fastKeyHeaderBytes(item.ulongValue)
            is CborByteString -> {
                val len = fastByteStringLen(item)
                fastKeyHeaderBytes(len.toULong()) + len
            }
            is CborTextString -> {
                val len = fastTextStringLen(item)
                fastKeyHeaderBytes(len.toULong()) + len
            }
            is CborSimpleValue -> if ((item.value.toInt() and 0xff) < 24) 1L else 2L
            is CborArray -> {
                val arr = item.rawArrayOrNull()
                if (arr != null) {
                    var total = fastKeyHeaderBytes(arr.size.toULong())
                    for (i in 0 until arr.size) total += fastCanonicalKeyLength(arr[i])
                    total
                } else {
                    val list = item.rawListOrNull()!!
                    var total = fastKeyHeaderBytes(list.size.toULong())
                    for (i in 0 until list.size) total += fastCanonicalKeyLength(list[i])
                    total
                }
            }
            else -> error("Unexpected fast canonical key: ${item.javaClass.simpleName}")
        }

    private fun compareFastBytePayloads(
        a: CborByteString,
        b: CborByteString,
    ): Int {
        val lenA = fastByteStringLen(a)
        val lenB = fastByteStringLen(b)
        if (lenA != lenB) return lenA.compareTo(lenB)
        if (lenA == 0L) return 0
        val cachedA = a.cachedBufferOrNull()
        val cachedB = b.cachedBufferOrNull()
        if (cachedA == null && cachedB == null) {
            val arrA = a.rawPayloadByteArrayOrNull()!!
            val arrB = b.rawPayloadByteArrayOrNull()!!
            val offA = a.rawPayloadByteArrayOffset()
            val offB = b.rawPayloadByteArrayOffset()
            val n = lenA.toInt()
            return Arrays.compareUnsigned(arrA, offA, offA + n, arrB, offB, offB + n)
        }
        val segA = cachedA?.internalSegment() ?: MemorySegment.ofArray(a.rawPayloadByteArrayOrNull()!!)
        val offA = if (cachedA != null) 0L else a.rawPayloadByteArrayOffset().toLong()
        val segB = cachedB?.internalSegment() ?: MemorySegment.ofArray(b.rawPayloadByteArrayOrNull()!!)
        val offB = if (cachedB != null) 0L else b.rawPayloadByteArrayOffset().toLong()
        val mm = MemorySegment.mismatch(segA, offA, offA + lenA, segB, offB, offB + lenA)
        if (mm < 0L) return 0
        val ba = segA.get(ValueLayout.JAVA_BYTE, offA + mm).toInt() and 0xff
        val bb = segB.get(ValueLayout.JAVA_BYTE, offB + mm).toInt() and 0xff
        return ba.compareTo(bb)
    }

    private fun compareFastTextPayloads(
        a: CborTextString,
        b: CborTextString,
    ): Int {
        val lenA = fastTextStringLen(a)
        val lenB = fastTextStringLen(b)
        if (lenA != lenB) return lenA.compareTo(lenB)
        if (lenA == 0L) return 0
        val cachedA = a.cachedBufferOrNull()
        val cachedB = b.cachedBufferOrNull()
        if (cachedA == null && cachedB == null) {
            val arrA = a.rawPayloadByteArrayOrNull()!!
            val arrB = b.rawPayloadByteArrayOrNull()!!
            val offA = a.rawPayloadByteArrayOffset()
            val offB = b.rawPayloadByteArrayOffset()
            val n = lenA.toInt()
            return Arrays.compareUnsigned(arrA, offA, offA + n, arrB, offB, offB + n)
        }
        val segA = cachedA?.internalSegment() ?: MemorySegment.ofArray(a.rawPayloadByteArrayOrNull()!!)
        val offA = if (cachedA != null) 0L else a.rawPayloadByteArrayOffset().toLong()
        val segB = cachedB?.internalSegment() ?: MemorySegment.ofArray(b.rawPayloadByteArrayOrNull()!!)
        val offB = if (cachedB != null) 0L else b.rawPayloadByteArrayOffset().toLong()
        val mm = MemorySegment.mismatch(segA, offA, offA + lenA, segB, offB, offB + lenA)
        if (mm < 0L) return 0
        val ba = segA.get(ValueLayout.JAVA_BYTE, offA + mm).toInt() and 0xff
        val bb = segB.get(ValueLayout.JAVA_BYTE, offB + mm).toInt() and 0xff
        return ba.compareTo(bb)
    }

    private fun compareFastCanonicalKeyBytes(
        a: CborDataItem,
        b: CborDataItem,
    ): Int {
        if (a === b) return 0
        val mA = a.majorType.value
        val mB = b.majorType.value
        if (mA != mB) return mA.compareTo(mB)
        return when (a) {
            is CborInteger -> a.ulongValue.compareTo((b as CborInteger).ulongValue)
            is CborByteString -> compareFastBytePayloads(a, b as CborByteString)
            is CborTextString -> compareFastTextPayloads(a, b as CborTextString)
            is CborSimpleValue -> (a.value.toInt() and 0xff).compareTo((b as CborSimpleValue).value.toInt() and 0xff)
            is CborArray -> {
                val other = b as CborArray
                val arrA = a.rawArrayOrNull()
                val arrB = other.rawArrayOrNull()
                if (arrA != null && arrB != null) {
                    val szA = arrA.size
                    val szB = arrB.size
                    if (szA != szB) return szA.compareTo(szB)
                    for (i in 0 until szA) {
                        val c = compareFastCanonicalKeyBytes(arrA[i], arrB[i])
                        if (c != 0) return c
                    }
                    0
                } else {
                    val szA = a.size
                    val szB = other.size
                    if (szA != szB) return szA.compareTo(szB)
                    for (i in 0 until szA) {
                        val c = compareFastCanonicalKeyBytes(a[i], other[i])
                        if (c != 0) return c
                    }
                    0
                }
            }
            else -> error("Unexpected fast canonical key: ${a.javaClass.simpleName}")
        }
    }

    private fun compareFastCanonicalKey(
        a: CborDataItem,
        b: CborDataItem,
        sortOrder: CanonicalSortOrder,
    ): Int {
        if (a === b) return 0
        if (sortOrder == CanonicalSortOrder.LENGTH_FIRST) {
            val lenA = fastCanonicalKeyLength(a)
            val lenB = fastCanonicalKeyLength(b)
            if (lenA != lenB) return lenA.compareTo(lenB)
        }
        return compareFastCanonicalKeyBytes(a, b)
    }

    private fun tryWriteFastCanonicalMapByteArray(
        ctx: EncoderContext,
        flatKvs: Array<CborDataItem>?,
        entriesMap: Map<CborDataItem, CborDataItem>?,
        count: Int,
        sortOrder: CanonicalSortOrder,
        curInMapKey: Boolean,
        dst: ByteArray,
        pos: Int,
        depth: Int,
    ): Int {
        if (flatKvs != null) {
            if (!isFastCanonicalKey(flatKvs[0])) return -1
            var prevKey = flatKvs[0]
            var sorted = true
            var i = 2
            while (i < flatKvs.size) {
                val k = flatKvs[i]
                if (!isFastCanonicalKey(k)) return -1
                if (sorted) {
                    val cmp = compareFastCanonicalKey(prevKey, k, sortOrder)
                    if (cmp == 0) {
                        throw CborException("Duplicate canonical map key produced during deterministic normalization")
                    }
                    if (cmp > 0) sorted = false
                }
                prevKey = k
                i += 2
            }
            if (sorted) {
                var p = writeHeaderByteArray(dst, pos, 5, count.toULong())
                var j = 0
                while (j < flatKvs.size) {
                    p = writeByteArray(ctx, flatKvs[j], true, dst, p, depth + 1)
                    p = writeByteArray(ctx, flatKvs[j + 1], curInMapKey, dst, p, depth + 1)
                    j += 2
                }
                return p
            }
            val base = ctx.smallOrderTop
            val orderArr = ctx.reserveSmallOrder(count)
            ctx.smallOrderTop = base + count
            try {
                for (j in 0 until count) orderArr[base + j] = j
                for (j in 1 until count) {
                    val curIdx = orderArr[base + j]
                    val curKey = flatKvs[curIdx shl 1]
                    var r = j - 1
                    while (r >= 0) {
                        val prevIdx = orderArr[base + r]
                        val cmp = compareFastCanonicalKey(flatKvs[prevIdx shl 1], curKey, sortOrder)
                        if (cmp == 0) {
                            throw CborException("Duplicate canonical map key produced during deterministic normalization")
                        }
                        if (cmp < 0) break
                        orderArr[base + r + 1] = prevIdx
                        r--
                    }
                    orderArr[base + r + 1] = curIdx
                }
                var p = writeHeaderByteArray(dst, pos, 5, count.toULong())
                for (j in 0 until count) {
                    val kvIdx = orderArr[base + j] shl 1
                    p = writeByteArray(ctx, flatKvs[kvIdx], true, dst, p, depth + 1)
                    p = writeByteArray(ctx, flatKvs[kvIdx + 1], curInMapKey, dst, p, depth + 1)
                }
                return p
            } finally {
                ctx.smallOrderTop = base
            }
        }

        val map = entriesMap ?: return -1
        var prevKey: CborDataItem? = null
        var sorted = true
        for ((k, _) in map) {
            if (!isFastCanonicalKey(k)) return -1
            if (prevKey != null && sorted) {
                val cmp = compareFastCanonicalKey(prevKey, k, sortOrder)
                if (cmp == 0) {
                    throw CborException("Duplicate canonical map key produced during deterministic normalization")
                }
                if (cmp > 0) sorted = false
            }
            prevKey = k
        }
        if (sorted) {
            var p = writeHeaderByteArray(dst, pos, 5, count.toULong())
            for ((k, v) in map) {
                p = writeByteArray(ctx, k, true, dst, p, depth + 1)
                p = writeByteArray(ctx, v, curInMapKey, dst, p, depth + 1)
            }
            return p
        }

        val entries = arrayOfNulls<Map.Entry<CborDataItem, CborDataItem>>(count)
        var idx = 0
        for (e in map.entries) {
            entries[idx++] = e
        }
        val comparator =
            if (sortOrder == CanonicalSortOrder.CORE_DETERMINISTIC) {
                FAST_ENTRY_CORE_COMPARATOR
            } else {
                FAST_ENTRY_LENGTH_COMPARATOR
            }
        Arrays.sort(entries, comparator)
        for (j in 1 until count) {
            if (compareFastCanonicalKey(entries[j - 1]!!.key, entries[j]!!.key, sortOrder) == 0) {
                throw CborException("Duplicate canonical map key produced during deterministic normalization")
            }
        }
        var p = writeHeaderByteArray(dst, pos, 5, count.toULong())
        for (j in 0 until count) {
            val e = entries[j]!!
            p = writeByteArray(ctx, e.key, true, dst, p, depth + 1)
            p = writeByteArray(ctx, e.value, curInMapKey, dst, p, depth + 1)
        }
        return p
    }

    private fun tryWriteFastCanonicalMapSegment(
        ctx: EncoderContext,
        flatKvs: Array<CborDataItem>?,
        entriesMap: Map<CborDataItem, CborDataItem>?,
        count: Int,
        sortOrder: CanonicalSortOrder,
        curInMapKey: Boolean,
        dst: MemorySegment,
        pos: Long,
        depth: Int,
    ): Long {
        if (flatKvs != null) {
            if (!isFastCanonicalKey(flatKvs[0])) return -1L
            var prevKey = flatKvs[0]
            var sorted = true
            var i = 2
            while (i < flatKvs.size) {
                val k = flatKvs[i]
                if (!isFastCanonicalKey(k)) return -1L
                if (sorted) {
                    val cmp = compareFastCanonicalKey(prevKey, k, sortOrder)
                    if (cmp == 0) {
                        throw CborException("Duplicate canonical map key produced during deterministic normalization")
                    }
                    if (cmp > 0) sorted = false
                }
                prevKey = k
                i += 2
            }
            if (sorted) {
                var p = writeHeaderSegment(dst, pos, 5, count.toULong())
                var j = 0
                while (j < flatKvs.size) {
                    p = writeSegment(ctx, flatKvs[j], true, dst, p, depth + 1)
                    p = writeSegment(ctx, flatKvs[j + 1], curInMapKey, dst, p, depth + 1)
                    j += 2
                }
                return p
            }
            val base = ctx.smallOrderTop
            val orderArr = ctx.reserveSmallOrder(count)
            ctx.smallOrderTop = base + count
            try {
                for (j in 0 until count) orderArr[base + j] = j
                for (j in 1 until count) {
                    val curIdx = orderArr[base + j]
                    val curKey = flatKvs[curIdx shl 1]
                    var r = j - 1
                    while (r >= 0) {
                        val prevIdx = orderArr[base + r]
                        val cmp = compareFastCanonicalKey(flatKvs[prevIdx shl 1], curKey, sortOrder)
                        if (cmp == 0) {
                            throw CborException("Duplicate canonical map key produced during deterministic normalization")
                        }
                        if (cmp < 0) break
                        orderArr[base + r + 1] = prevIdx
                        r--
                    }
                    orderArr[base + r + 1] = curIdx
                }
                var p = writeHeaderSegment(dst, pos, 5, count.toULong())
                for (j in 0 until count) {
                    val kvIdx = orderArr[base + j] shl 1
                    p = writeSegment(ctx, flatKvs[kvIdx], true, dst, p, depth + 1)
                    p = writeSegment(ctx, flatKvs[kvIdx + 1], curInMapKey, dst, p, depth + 1)
                }
                return p
            } finally {
                ctx.smallOrderTop = base
            }
        }

        val map = entriesMap ?: return -1L
        var prevKey: CborDataItem? = null
        var sorted = true
        for ((k, _) in map) {
            if (!isFastCanonicalKey(k)) return -1L
            if (prevKey != null && sorted) {
                val cmp = compareFastCanonicalKey(prevKey, k, sortOrder)
                if (cmp == 0) {
                    throw CborException("Duplicate canonical map key produced during deterministic normalization")
                }
                if (cmp > 0) sorted = false
            }
            prevKey = k
        }
        if (sorted) {
            var p = writeHeaderSegment(dst, pos, 5, count.toULong())
            for ((k, v) in map) {
                p = writeSegment(ctx, k, true, dst, p, depth + 1)
                p = writeSegment(ctx, v, curInMapKey, dst, p, depth + 1)
            }
            return p
        }

        val entries = arrayOfNulls<Map.Entry<CborDataItem, CborDataItem>>(count)
        var idx = 0
        for (e in map.entries) {
            entries[idx++] = e
        }
        val comparator =
            if (sortOrder == CanonicalSortOrder.CORE_DETERMINISTIC) {
                FAST_ENTRY_CORE_COMPARATOR
            } else {
                FAST_ENTRY_LENGTH_COMPARATOR
            }
        Arrays.sort(entries, comparator)
        for (j in 1 until count) {
            if (compareFastCanonicalKey(entries[j - 1]!!.key, entries[j]!!.key, sortOrder) == 0) {
                throw CborException("Duplicate canonical map key produced during deterministic normalization")
            }
        }
        var p = writeHeaderSegment(dst, pos, 5, count.toULong())
        for (j in 0 until count) {
            val e = entries[j]!!
            p = writeSegment(ctx, e.key, true, dst, p, depth + 1)
            p = writeSegment(ctx, e.value, curInMapKey, dst, p, depth + 1)
        }
        return p
    }

    private fun checkSortedAdjacentDuplicates(
        scratch: CanonicalScratch,
        baseSlot: Int,
        count: Int,
    ) {
        val seg = scratch.seg
        val starts = scratch.starts
        val ends = scratch.ends
        val order = scratch.order
        for (i in baseSlot + 1 until baseSlot + count) {
            val prev = order[i - 1]
            val curr = order[i]
            val prevStart = starts[prev].toLong()
            val prevEnd = ends[prev].toLong()
            val currStart = starts[curr].toLong()
            val currEnd = ends[curr].toLong()
            if (prevEnd - prevStart == currEnd - currStart &&
                MemorySegment.mismatch(seg, prevStart, prevEnd, seg, currStart, currEnd) < 0L
            ) {
                throw CborException("Duplicate canonical map key produced during deterministic normalization")
            }
        }
    }

    // --- Requirement 3, 4, 5, 7: Direct 64-bit MemorySegment Writer ---

    private fun writeSegment(
        ctx: EncoderContext,
        cur: CborDataItem,
        curInMapKey: Boolean,
        dst: MemorySegment,
        pos: Long,
        depth: Int,
    ): Long {
        if (cur.isRawSliceLocked && cur.hasCompleteRawSlice()) {
            return writeCompleteRawSliceToSegment(cur, dst, pos)
        }
        val config = ctx.config
        val retainSlices = ctx.retainSlices
        val bypassZero =
            retainSlices &&
                shouldBypassSliceForFloatNormalization(
                    item = cur,
                    canonicalizeNegativeZero = config.canonicalizeNegativeZero,
                    canonicalizeNaN = config.canonicalizeNaN,
                    bypassMap = ctx.negZeroBypass,
                )
        if (retainSlices && !bypassZero && cur.hasCompleteRawSlice()) {
            return writeCompleteRawSliceToSegment(cur, dst, pos)
        }

        if (config.normalizeBignums && cur.tag != null) {
            CborBignum.validateNormalizableTagChain(cur)
            if (cur is CborByteString && (cur.tag.ulongValue == 2uL || cur.tag.ulongValue == 3uL)) {
                return writeNormalizedBignumSegment(ctx, cur, cur.tag, retainSlices, dst, pos)
            }
        }

        val pAfterTags = writeTagChainSegment(ctx, cur.tag, retainSlices, dst, pos)
        if (retainSlices && !bypassZero && cur.hasRawWire) {
            return cur.writeRawWireToSegment(dst, pAfterTags)
        }

        if (depth >= MAX_RECURSION_DEPTH && (cur is CborArray || cur is CborMap)) {
            return writeContainerBodyIterativeSegment(ctx, cur, curInMapKey, dst, pAfterTags)
        }

        return when (cur) {
            is CborInteger -> writeHeaderSegment(dst, pAfterTags, cur.majorType.value, cur.ulongValue)
            is CborByteString -> writeByteStringBodySegment(cur, config, retainSlices, dst, pAfterTags)
            is CborTextString -> writeTextStringBodySegment(cur, config, retainSlices, dst, pAfterTags)
            is CborArray -> writeArrayBodySegment(ctx, cur, curInMapKey, dst, pAfterTags, depth)
            is CborMap -> writeMapBodySegment(ctx, cur, curInMapKey, dst, pAfterTags, depth)
            is CborSimpleValue -> writeSimpleValueBodySegment(cur, dst, pAfterTags)
            is CborFloat -> writeFloatBodySegment(cur, curInMapKey, config, dst, pAfterTags)
        }
    }

    private fun writeArrayBodySegment(
        ctx: EncoderContext,
        cur: CborArray,
        curInMapKey: Boolean,
        dst: MemorySegment,
        pos: Long,
        depth: Int,
    ): Long {
        val arr = cur.rawArrayOrNull()
        val indefinite = cur.chunked && (!ctx.config.definiteLengthsOnly || cur.preserveIndefiniteFraming)
        if (arr != null) {
            var p =
                if (indefinite) {
                    dst.set(ValueLayout.JAVA_BYTE, pos, 0x9f.toByte())
                    pos + 1L
                } else {
                    writeHeaderSegment(dst, pos, 4, arr.size.toULong())
                }
            for (i in 0 until arr.size) {
                p = writeSegment(ctx, arr[i], curInMapKey, dst, p, depth + 1)
            }
            if (indefinite) {
                dst.set(ValueLayout.JAVA_BYTE, p++, 0xff.toByte())
            }
            return p
        }
        val elements = cur.rawListOrNull()!!
        var p =
            if (indefinite) {
                dst.set(ValueLayout.JAVA_BYTE, pos, 0x9f.toByte())
                pos + 1L
            } else {
                writeHeaderSegment(dst, pos, 4, elements.size.toULong())
            }
        for (i in 0 until elements.size) {
            p = writeSegment(ctx, elements[i], curInMapKey, dst, p, depth + 1)
        }
        if (indefinite) {
            dst.set(ValueLayout.JAVA_BYTE, p++, 0xff.toByte())
        }
        return p
    }

    private fun writeMapBodySegment(
        ctx: EncoderContext,
        cur: CborMap,
        curInMapKey: Boolean,
        dst: MemorySegment,
        pos: Long,
        depth: Int,
    ): Long {
        val config = ctx.config
        if (config.canonicalMode == CanonicalMode.NONE) {
            val rawPairs = cur.internalEntryPairs()
            val indefinite = cur.chunked && !config.definiteLengthsOnly
            if (rawPairs != null) {
                var p =
                    if (indefinite) {
                        dst.set(ValueLayout.JAVA_BYTE, pos, 0xbf.toByte())
                        pos + 1L
                    } else {
                        writeHeaderSegment(dst, pos, 5, rawPairs.size.toULong())
                    }
                for (i in 0 until rawPairs.size) {
                    val (k, v) = rawPairs[i]
                    p = writeSegment(ctx, k, true, dst, p, depth + 1)
                    p = writeSegment(ctx, v, curInMapKey, dst, p, depth + 1)
                }
                if (indefinite) dst.set(ValueLayout.JAVA_BYTE, p++, 0xff.toByte())
                return p
            }
            val kvs = cur.flatKvsOrNull()
            if (kvs != null) {
                var p =
                    if (indefinite) {
                        dst.set(ValueLayout.JAVA_BYTE, pos, 0xbf.toByte())
                        pos + 1L
                    } else {
                        writeHeaderSegment(dst, pos, 5, (kvs.size ushr 1).toULong())
                    }
                var i = 0
                while (i < kvs.size) {
                    p = writeSegment(ctx, kvs[i], true, dst, p, depth + 1)
                    p = writeSegment(ctx, kvs[i + 1], curInMapKey, dst, p, depth + 1)
                    i += 2
                }
                if (indefinite) dst.set(ValueLayout.JAVA_BYTE, p++, 0xff.toByte())
                return p
            }
            val entries = cur.mapStorageOrNull()!!
            var p =
                if (indefinite) {
                    dst.set(ValueLayout.JAVA_BYTE, pos, 0xbf.toByte())
                    pos + 1L
                } else {
                    writeHeaderSegment(dst, pos, 5, entries.size.toULong())
                }
            for ((k, v) in entries) {
                p = writeSegment(ctx, k, true, dst, p, depth + 1)
                p = writeSegment(ctx, v, curInMapKey, dst, p, depth + 1)
            }
            if (indefinite) dst.set(ValueLayout.JAVA_BYTE, p++, 0xff.toByte())
            return p
        }

        val rawPairs = cur.internalEntryPairs()
        val flatKvs = if (rawPairs == null) cur.flatKvsOrNull() else null
        val entriesMap = if (rawPairs == null && flatKvs == null) cur.mapStorageOrNull() else null
        val count = rawPairs?.size ?: if (flatKvs != null) flatKvs.size ushr 1 else entriesMap!!.size
        if (count == 0) {
            dst.set(ValueLayout.JAVA_BYTE, pos, 0xa0.toByte())
            return pos + 1L
        }
        if (count == 1) {
            dst.set(ValueLayout.JAVA_BYTE, pos, 0xa1.toByte())
            val pAfterKey: Long
            val singleVal: CborDataItem
            if (rawPairs != null) {
                val pair = rawPairs[0]
                pAfterKey = writeSegment(ctx, pair.first, true, dst, pos + 1L, depth + 1)
                singleVal = pair.second
            } else if (flatKvs != null) {
                pAfterKey = writeSegment(ctx, flatKvs[0], true, dst, pos + 1L, depth + 1)
                singleVal = flatKvs[1]
            } else {
                val entry = entriesMap!!.entries.iterator().next()
                pAfterKey = writeSegment(ctx, entry.key, true, dst, pos + 1L, depth + 1)
                singleVal = entry.value
            }
            return writeSegment(ctx, singleVal, curInMapKey, dst, pAfterKey, depth + 1)
        }

        if (entriesMap != null && CanonicalKeyCompare.canStreamCanonicalMapDirectly(cur, entriesMap, config)) {
            var p = writeHeaderSegment(dst, pos, 5, count.toULong())
            for ((k, v) in entriesMap) {
                p = writeSegment(ctx, k, true, dst, p, depth + 1)
                p = writeSegment(ctx, v, curInMapKey, dst, p, depth + 1)
            }
            return p
        }

        val sortOrder =
            if (config.canonicalMode == CanonicalMode.CORE_DETERMINISTIC) {
                CanonicalSortOrder.CORE_DETERMINISTIC
            } else {
                CanonicalSortOrder.LENGTH_FIRST
            }
        if (rawPairs == null && !cur.preserveEntryOrder) {
            val fastEnd =
                tryWriteFastCanonicalMapSegment(
                    ctx = ctx,
                    flatKvs = flatKvs,
                    entriesMap = entriesMap,
                    count = count,
                    sortOrder = sortOrder,
                    curInMapKey = curInMapKey,
                    dst = dst,
                    pos = pos,
                    depth = depth,
                )
            if (fastEnd >= 0L) return fastEnd
        }

        val scratch = ctx.acquireScratch()
        val baseByte = scratch.byteWatermark
        val baseSlot = scratch.slotWatermark
        var completed = false
        try {
            prepareCanonicalMapInScratch(ctx, cur, rawPairs, flatKvs, entriesMap, count, scratch, baseSlot, depth)
            var p = writeHeaderSegment(dst, pos, 5, count.toULong())
            val preserveOrder = cur.preserveEntryOrder
            for (j in 0 until count) {
                val slot = if (preserveOrder) baseSlot + j else scratch.order[baseSlot + j]
                val kStart = scratch.starts[slot]
                val kLen = scratch.ends[slot] - kStart
                if (kLen > 0) {
                    MemorySegment.copy(scratch.buf, kStart, dst, ValueLayout.JAVA_BYTE, p, kLen)
                    p += kLen
                }
                val v = scratch.values[slot]!!
                scratch.values[slot] = null
                p = writeSegment(ctx, v, curInMapKey, dst, p, depth + 1)
            }
            completed = true
            return p
        } finally {
            if (!completed) {
                for (j in 0 until count) {
                    if (baseSlot + j < scratch.values.size) {
                        scratch.values[baseSlot + j] = null
                    }
                }
            }
            scratch.slotWatermark = baseSlot
            scratch.byteWatermark = baseByte
        }
    }

    // --- Iterative Deep Container Fallback (depth >= MAX_RECURSION_DEPTH, 100% Stack-Safe) ---

    private sealed class IterativeWriteFrame {
        class RawByte(val byteValue: Byte) : IterativeWriteFrame()

        class Item(
            val item: CborDataItem,
            val inMapKey: Boolean,
        ) : IterativeWriteFrame()

        class ArrayItems(
            val elements: List<CborDataItem>,
            val inMapKey: Boolean,
            var index: Int = 0,
        ) : IterativeWriteFrame()

        class PlainMapPairs(
            val pairs: List<Pair<CborDataItem, CborDataItem>>,
            val inMapKey: Boolean,
            var index: Int = 0,
        ) : IterativeWriteFrame()

        class PlainMapIter(
            val iter: Iterator<Map.Entry<CborDataItem, CborDataItem>>,
            val inMapKey: Boolean,
        ) : IterativeWriteFrame()

        class CanonicalCollectKeys(
            val savedArrayTarget: ByteArray?,
            val savedArrayPos: Int,
            val rawSavedSeg: Any?,
            val savedSegPos: Long,
            val keysBuf: ByteArray,
            val starts: IntArray,
            val ends: IntArray,
            val order: IntArray,
            val values: Array<CborDataItem>,
            val rawPairs: List<Pair<CborDataItem, CborDataItem>>?,
            val mapIter: Iterator<Map.Entry<CborDataItem, CborDataItem>>?,
            val parentInMapKey: Boolean,
            val preserveEntryOrder: Boolean,
            var nextKeyIndex: Int = 0,
            var awaitingKeyEnd: Boolean = false,
            var currentKeyStart: Int = 0,
        ) : IterativeWriteFrame()

        class CanonicalEmitEntries(
            val keysBuf: ByteArray,
            val starts: IntArray,
            val ends: IntArray,
            val order: IntArray,
            val values: Array<CborDataItem>,
            val parentInMapKey: Boolean,
            val preserveEntryOrder: Boolean,
            var index: Int = 0,
        ) : IterativeWriteFrame()
    }

    private fun writeContainerBodyIterativeByteArray(
        ctx: EncoderContext,
        rootContainer: CborDataItem,
        rootInMapKey: Boolean,
        mainDst: ByteArray,
        startPos: Int,
    ): Int =
        runIterativeWriter(
            ctx = ctx,
            rootContainer = rootContainer,
            rootInMapKey = rootInMapKey,
            initialArrayTarget = mainDst,
            initialArrayPos = startPos,
            initialSegTarget = null,
            initialSegPos = 0L,
        ).toInt()

    private fun writeContainerBodyIterativeSegment(
        ctx: EncoderContext,
        rootContainer: CborDataItem,
        rootInMapKey: Boolean,
        mainDst: MemorySegment,
        startPos: Long,
    ): Long =
        runIterativeWriter(
            ctx = ctx,
            rootContainer = rootContainer,
            rootInMapKey = rootInMapKey,
            initialArrayTarget = null,
            initialArrayPos = 0,
            initialSegTarget = mainDst,
            initialSegPos = startPos,
        )

    private fun runIterativeWriter(
        ctx: EncoderContext,
        rootContainer: CborDataItem,
        rootInMapKey: Boolean,
        initialArrayTarget: ByteArray?,
        initialArrayPos: Int,
        initialSegTarget: MemorySegment?,
        initialSegPos: Long,
    ): Long {
        var curArray: ByteArray? = initialArrayTarget
        var curArrayPos: Int = initialArrayPos
        var curSeg: MemorySegment? = initialSegTarget
        var curSegPos: Long = initialSegPos

        fun emitByte(b: Byte) {
            val arr = curArray
            if (arr != null) {
                arr[curArrayPos++] = b
            } else {
                curSeg!!.set(ValueLayout.JAVA_BYTE, curSegPos++, b)
            }
        }

        fun emitHeader(
            major: Int,
            arg: ULong,
        ) {
            val arr = curArray
            if (arr != null) {
                curArrayPos = writeHeaderByteArray(arr, curArrayPos, major, arg)
            } else {
                curSegPos = writeHeaderSegment(curSeg!!, curSegPos, major, arg)
            }
        }

        fun emitBytesFromArray(
            src: ByteArray,
            offset: Int,
            length: Int,
        ) {
            if (length <= 0) return
            val arr = curArray
            if (arr != null) {
                System.arraycopy(src, offset, arr, curArrayPos, length)
                curArrayPos += length
            } else {
                MemorySegment.copy(src, offset, curSeg!!, ValueLayout.JAVA_BYTE, curSegPos, length)
                curSegPos += length
            }
        }

        fun emitContainerBody(
            container: CborDataItem,
            inMapKey: Boolean,
            stack: ArrayDeque<IterativeWriteFrame>,
        ) {
            val config = ctx.config
            when (container) {
                is CborArray -> {
                    container.semanticItems()
                    val elements = container.rawItems
                    val indefinite = container.chunked && (!config.definiteLengthsOnly || container.preserveIndefiniteFraming)
                    if (indefinite) {
                        emitByte(0x9f.toByte())
                        stack.addLast(IterativeWriteFrame.RawByte(0xff.toByte()))
                    } else {
                        emitHeader(4, elements.size.toULong())
                    }
                    if (elements.isNotEmpty()) {
                        stack.addLast(IterativeWriteFrame.ArrayItems(elements, inMapKey, 0))
                    }
                }
                is CborMap -> {
                    val rawPairs = container.internalEntryPairs()
                    if (config.canonicalMode == CanonicalMode.NONE) {
                        val indefinite = container.chunked && !config.definiteLengthsOnly
                        if (rawPairs != null) {
                            if (indefinite) {
                                emitByte(0xbf.toByte())
                                stack.addLast(IterativeWriteFrame.RawByte(0xff.toByte()))
                            } else {
                                emitHeader(5, rawPairs.size.toULong())
                            }
                            if (rawPairs.isNotEmpty()) {
                                stack.addLast(IterativeWriteFrame.PlainMapPairs(rawPairs, inMapKey, 0))
                            }
                        } else {
                            container.semanticItems()
                            val entries = container.rawItems
                            if (indefinite) {
                                emitByte(0xbf.toByte())
                                stack.addLast(IterativeWriteFrame.RawByte(0xff.toByte()))
                            } else {
                                emitHeader(5, entries.size.toULong())
                            }
                            if (entries.isNotEmpty()) {
                                stack.addLast(IterativeWriteFrame.PlainMapIter(entries.entries.iterator(), inMapKey))
                            }
                        }
                    } else {
                        val entriesMap =
                            if (rawPairs == null) {
                                container.semanticItems()
                                container.rawItems
                            } else {
                                null
                            }
                        val count = rawPairs?.size ?: entriesMap!!.size
                        if (count == 0) {
                            emitByte(0xa0.toByte())
                        } else if (count == 1) {
                            emitByte(0xa1.toByte())
                            if (rawPairs != null) {
                                val pair = rawPairs[0]
                                stack.addLast(IterativeWriteFrame.Item(pair.second, inMapKey))
                                stack.addLast(IterativeWriteFrame.Item(pair.first, true))
                            } else {
                                val entry = entriesMap!!.entries.iterator().next()
                                stack.addLast(IterativeWriteFrame.Item(entry.value, inMapKey))
                                stack.addLast(IterativeWriteFrame.Item(entry.key, true))
                            }
                        } else if (entriesMap != null &&
                            CanonicalKeyCompare.canStreamCanonicalMapDirectly(container, entriesMap, config)
                        ) {
                            emitHeader(5, count.toULong())
                            stack.addLast(IterativeWriteFrame.PlainMapIter(entriesMap.entries.iterator(), inMapKey))
                        } else {
                            var totalKeysBytes = 0L
                            if (rawPairs != null) {
                                for (i in 0 until count) {
                                    totalKeysBytes = addExactSize(totalKeysBytes, computeLength(ctx, rawPairs[i].first, true, MAX_RECURSION_DEPTH))
                                }
                            } else {
                                for ((k, _) in entriesMap!!) {
                                    totalKeysBytes = addExactSize(totalKeysBytes, computeLength(ctx, k, true, MAX_RECURSION_DEPTH))
                                }
                            }
                            if (totalKeysBytes > Int.MAX_VALUE.toLong()) {
                                throw CborException("Canonical map keys total length $totalKeysBytes exceeds JVM ByteArray limit")
                            }
                            val keysBuf = ByteArray(totalKeysBytes.toInt())
                            val frame =
                                IterativeWriteFrame.CanonicalCollectKeys(
                                    savedArrayTarget = curArray,
                                    savedArrayPos = curArrayPos,
                                    rawSavedSeg = curSeg,
                                    savedSegPos = curSegPos,
                                    keysBuf = keysBuf,
                                    starts = IntArray(count),
                                    ends = IntArray(count),
                                    order = IntArray(count) { it },
                                    values = Array(count) { CborSimpleValue.NULL },
                                    rawPairs = rawPairs,
                                    mapIter = entriesMap?.entries?.iterator(),
                                    parentInMapKey = inMapKey,
                                    preserveEntryOrder = container.preserveEntryOrder,
                                )
                            curArray = keysBuf
                            curArrayPos = 0
                            curSeg = null
                            curSegPos = 0L
                            stack.addLast(frame)
                        }
                    }
                }
                else -> error("Expected container")
            }
        }

        val stack = ArrayDeque<IterativeWriteFrame>()
        emitContainerBody(rootContainer, rootInMapKey, stack)
        val config = ctx.config
        val retainSlices = ctx.retainSlices

        while (stack.isNotEmpty()) {
            when (val frame = stack.removeLast()) {
                is IterativeWriteFrame.RawByte -> emitByte(frame.byteValue)
                is IterativeWriteFrame.ArrayItems -> {
                    if (frame.index < frame.elements.size) {
                        val child = frame.elements[frame.index++]
                        if (frame.index < frame.elements.size) stack.addLast(frame)
                        stack.addLast(IterativeWriteFrame.Item(child, frame.inMapKey))
                    }
                }
                is IterativeWriteFrame.PlainMapPairs -> {
                    if (frame.index < frame.pairs.size) {
                        val (k, v) = frame.pairs[frame.index++]
                        if (frame.index < frame.pairs.size) stack.addLast(frame)
                        stack.addLast(IterativeWriteFrame.Item(v, frame.inMapKey))
                        stack.addLast(IterativeWriteFrame.Item(k, true))
                    }
                }
                is IterativeWriteFrame.PlainMapIter -> {
                    if (frame.iter.hasNext()) {
                        val entry = frame.iter.next()
                        if (frame.iter.hasNext()) stack.addLast(frame)
                        stack.addLast(IterativeWriteFrame.Item(entry.value, frame.inMapKey))
                        stack.addLast(IterativeWriteFrame.Item(entry.key, true))
                    }
                }
                is IterativeWriteFrame.CanonicalCollectKeys -> {
                    if (frame.awaitingKeyEnd) {
                        val doneIdx = frame.nextKeyIndex - 1
                        frame.starts[doneIdx] = frame.currentKeyStart
                        frame.ends[doneIdx] = curArrayPos
                        frame.awaitingKeyEnd = false
                    }
                    val count = frame.starts.size
                    if (frame.nextKeyIndex < count) {
                        val idx = frame.nextKeyIndex++
                        val k: CborDataItem
                        val v: CborDataItem
                        if (frame.rawPairs != null) {
                            val pair = frame.rawPairs[idx]
                            k = pair.first
                            v = pair.second
                        } else {
                            val entry = frame.mapIter!!.next()
                            k = entry.key
                            v = entry.value
                        }
                        frame.values[idx] = v
                        frame.currentKeyStart = curArrayPos
                        frame.awaitingKeyEnd = true
                        stack.addLast(frame)
                        stack.addLast(IterativeWriteFrame.Item(k, true))
                    } else {
                        curArray = frame.savedArrayTarget
                        curArrayPos = frame.savedArrayPos
                        curSeg = frame.rawSavedSeg as? MemorySegment
                        curSegPos = frame.savedSegPos

                        val sortOrder =
                            if (config.canonicalMode == CanonicalMode.CORE_DETERMINISTIC) {
                                CanonicalSortOrder.CORE_DETERMINISTIC
                            } else {
                                CanonicalSortOrder.LENGTH_FIRST
                            }
                        if (!frame.preserveEntryOrder || !config.allowDuplicateMapKeys) {
                            val keysSeg = MemorySegment.ofArray(frame.keysBuf)
                            if (count <= 32) {
                                insertionSortSlots(keysSeg, frame.starts, frame.ends, frame.order, 0, count, sortOrder)
                            } else {
                                mergeSortSlots(keysSeg, frame.starts, frame.ends, frame.order, IntArray(count), 0, count, sortOrder)
                            }
                            for (i in 1 until count) {
                                val prev = frame.order[i - 1]
                                val curr = frame.order[i]
                                val pStart = frame.starts[prev].toLong()
                                val pEnd = frame.ends[prev].toLong()
                                val cStart = frame.starts[curr].toLong()
                                val cEnd = frame.ends[curr].toLong()
                                if (pEnd - pStart == cEnd - cStart &&
                                    MemorySegment.mismatch(keysSeg, pStart, pEnd, keysSeg, cStart, cEnd) < 0L
                                ) {
                                    throw CborException("Duplicate canonical map key produced during deterministic normalization")
                                }
                            }
                        }
                        emitHeader(5, count.toULong())
                        stack.addLast(
                            IterativeWriteFrame.CanonicalEmitEntries(
                                keysBuf = frame.keysBuf,
                                starts = frame.starts,
                                ends = frame.ends,
                                order = frame.order,
                                values = frame.values,
                                parentInMapKey = frame.parentInMapKey,
                                preserveEntryOrder = frame.preserveEntryOrder,
                                index = 0,
                            ),
                        )
                    }
                }
                is IterativeWriteFrame.CanonicalEmitEntries -> {
                    val count = frame.starts.size
                    if (frame.index < count) {
                        val j = frame.index++
                        val slot = if (frame.preserveEntryOrder) j else frame.order[j]
                        val kStart = frame.starts[slot]
                        val kLen = frame.ends[slot] - kStart
                        emitBytesFromArray(frame.keysBuf, kStart, kLen)
                        val v = frame.values[slot]
                        if (frame.index < count) {
                            stack.addLast(frame)
                        }
                        stack.addLast(IterativeWriteFrame.Item(v, frame.parentInMapKey))
                    }
                }
                is IterativeWriteFrame.Item -> {
                    val cur = frame.item
                    val curInMapKey = frame.inMapKey
                    if (cur.isRawSliceLocked && cur.hasCompleteRawSlice()) {
                        val arr = curArray
                        if (arr != null) {
                            curArrayPos = writeCompleteRawSliceToByteArray(cur, arr, curArrayPos)
                        } else {
                            curSegPos = writeCompleteRawSliceToSegment(cur, curSeg!!, curSegPos)
                        }
                        continue
                    }
                    val bypassZero =
                        retainSlices &&
                            shouldBypassSliceForFloatNormalization(
                                item = cur,
                                canonicalizeNegativeZero = config.canonicalizeNegativeZero,
                                canonicalizeNaN = config.canonicalizeNaN,
                                bypassMap = ctx.negZeroBypass,
                            )
                    if (retainSlices && !bypassZero && cur.hasCompleteRawSlice()) {
                        val arr = curArray
                        if (arr != null) {
                            curArrayPos = writeCompleteRawSliceToByteArray(cur, arr, curArrayPos)
                        } else {
                            curSegPos = writeCompleteRawSliceToSegment(cur, curSeg!!, curSegPos)
                        }
                        continue
                    }
                    if (config.normalizeBignums && cur.tag != null) {
                        CborBignum.validateNormalizableTagChain(cur)
                        if (cur is CborByteString && (cur.tag.ulongValue == 2uL || cur.tag.ulongValue == 3uL)) {
                            val arr = curArray
                            if (arr != null) {
                                curArrayPos = writeNormalizedBignumByteArray(ctx, cur, cur.tag, retainSlices, arr, curArrayPos)
                            } else {
                                curSegPos = writeNormalizedBignumSegment(ctx, cur, cur.tag, retainSlices, curSeg!!, curSegPos)
                            }
                            continue
                        }
                    }
                    val arr = curArray
                    if (arr != null) {
                        curArrayPos = writeTagChainByteArray(ctx, cur.tag, retainSlices, arr, curArrayPos)
                    } else {
                        curSegPos = writeTagChainSegment(ctx, cur.tag, retainSlices, curSeg!!, curSegPos)
                    }
                    if (retainSlices && !bypassZero && cur.hasRawWire) {
                        if (arr != null) {
                            curArrayPos = cur.writeRawWireToByteArray(arr, curArrayPos)
                        } else {
                            curSegPos = cur.writeRawWireToSegment(curSeg!!, curSegPos)
                        }
                        continue
                    }
                    when (cur) {
                        is CborInteger -> emitHeader(cur.majorType.value, cur.ulongValue)
                        is CborByteString -> {
                            if (arr != null) {
                                curArrayPos = writeByteStringBodyByteArray(cur, config, retainSlices, arr, curArrayPos)
                            } else {
                                curSegPos = writeByteStringBodySegment(cur, config, retainSlices, curSeg!!, curSegPos)
                            }
                        }
                        is CborTextString -> {
                            if (arr != null) {
                                curArrayPos = writeTextStringBodyByteArray(cur, config, retainSlices, arr, curArrayPos)
                            } else {
                                curSegPos = writeTextStringBodySegment(cur, config, retainSlices, curSeg!!, curSegPos)
                            }
                        }
                        is CborSimpleValue -> {
                            if (arr != null) {
                                curArrayPos = writeSimpleValueBodyByteArray(cur, arr, curArrayPos)
                            } else {
                                curSegPos = writeSimpleValueBodySegment(cur, curSeg!!, curSegPos)
                            }
                        }
                        is CborFloat -> {
                            if (arr != null) {
                                curArrayPos = writeFloatBodyByteArray(cur, curInMapKey, config, arr, curArrayPos)
                            } else {
                                curSegPos = writeFloatBodySegment(cur, curInMapKey, config, curSeg!!, curSegPos)
                            }
                        }
                        is CborArray, is CborMap -> emitContainerBody(cur, curInMapKey, stack)
                    }
                }
            }
        }

        return if (initialArrayTarget != null) curArrayPos.toLong() else curSegPos
    }

    // --- Leaf & Primitive Writers (ByteArray & MemorySegment) ---

    private fun writeTagChainByteArray(
        ctx: EncoderContext?,
        tag: CborTag?,
        retainSlices: Boolean,
        dst: ByteArray,
        startPos: Int,
    ): Int {
        if (tag == null) return startPos
        val parent = tag.tag
        if (parent == null) {
            if (retainSlices && tag.hasRawWire) {
                return tag.writeRawWireToByteArray(dst, startPos)
            }
            return writeHeaderByteArray(dst, startPos, 6, tag.ulongValue)
        }
        val list = ctx?.acquireTagBuffer() ?: ArrayList(4)
        var cur = tag
        while (cur != null) {
            list.add(cur)
            cur = cur.tag
        }
        var p = startPos
        for (i in list.lastIndex downTo 0) {
            val t = list[i]
            p =
                if (retainSlices && t.hasRawWire) {
                    t.writeRawWireToByteArray(dst, p)
                } else {
                    writeHeaderByteArray(dst, p, 6, t.ulongValue)
                }
        }
        return p
    }

    private fun writeTagChainSegment(
        ctx: EncoderContext?,
        tag: CborTag?,
        retainSlices: Boolean,
        dst: MemorySegment,
        startPos: Long,
    ): Long {
        if (tag == null) return startPos
        val parent = tag.tag
        if (parent == null) {
            if (retainSlices && tag.hasRawWire) {
                return tag.writeRawWireToSegment(dst, startPos)
            }
            return writeHeaderSegment(dst, startPos, 6, tag.ulongValue)
        }
        val list = ctx?.acquireTagBuffer() ?: ArrayList(4)
        var cur = tag
        while (cur != null) {
            list.add(cur)
            cur = cur.tag
        }
        var p = startPos
        for (i in list.lastIndex downTo 0) {
            val t = list[i]
            p =
                if (retainSlices && t.hasRawWire) {
                    t.writeRawWireToSegment(dst, p)
                } else {
                    writeHeaderSegment(dst, p, 6, t.ulongValue)
                }
        }
        return p
    }

    private fun copyDefiniteByteStringPayloadToByteArray(
        cur: CborByteString,
        dst: ByteArray,
        pos: Int,
    ): Int {
        val cached = cur.cachedBufferOrNull()
        if (cached != null) {
            val len = cached.limit.toInt()
            if (len > 0) {
                MemorySegment.copy(cached.internalSegment(), ValueLayout.JAVA_BYTE, 0L, dst, pos, len)
            }
            return pos + len
        }
        val rawArr = cur.rawPayloadByteArrayOrNull()
        if (rawArr != null) {
            val len = cur.rawPayloadByteArrayLength()
            if (len > 0) {
                System.arraycopy(rawArr, cur.rawPayloadByteArrayOffset(), dst, pos, len)
            }
            return pos + len
        }
        val encoded = requireNotNull(cur.cbor) { "buffer or cbor must be non-null" }
        val offset = definiteStringPayloadOffset(encoded, "Invalid byte string header")
        val len = (encoded.byteSize() - offset).toInt()
        if (len > 0) {
            MemorySegment.copy(encoded, ValueLayout.JAVA_BYTE, offset, dst, pos, len)
        }
        return pos + len
    }

    private fun copyDefiniteByteStringPayloadToSegment(
        cur: CborByteString,
        dst: MemorySegment,
        pos: Long,
    ): Long {
        val cached = cur.cachedBufferOrNull()
        if (cached != null) {
            val len = cached.limit
            if (len > 0L) {
                MemorySegment.copy(cached.internalSegment(), 0L, dst, pos, len)
            }
            return pos + len
        }
        val rawArr = cur.rawPayloadByteArrayOrNull()
        if (rawArr != null) {
            val len = cur.rawPayloadByteArrayLength()
            if (len > 0) {
                MemorySegment.copy(rawArr, cur.rawPayloadByteArrayOffset(), dst, ValueLayout.JAVA_BYTE, pos, len)
            }
            return pos + len.toLong()
        }
        val encoded = requireNotNull(cur.cbor) { "buffer or cbor must be non-null" }
        val offset = definiteStringPayloadOffset(encoded, "Invalid byte string header")
        val len = encoded.byteSize() - offset
        if (len > 0L) {
            MemorySegment.copy(encoded, offset, dst, pos, len)
        }
        return pos + len
    }

    private fun writeDefiniteByteStringByteArray(
        cur: CborByteString,
        dst: ByteArray,
        pos: Int,
    ): Int {
        val cached = cur.cachedBufferOrNull()
        if (cached != null) {
            val lenLong = cached.limit
            val p = writeHeaderByteArray(dst, pos, 2, lenLong.toULong())
            val len = lenLong.toInt()
            if (len > 0) {
                MemorySegment.copy(cached.internalSegment(), ValueLayout.JAVA_BYTE, 0L, dst, p, len)
            }
            return p + len
        }
        val rawArr = cur.rawPayloadByteArrayOrNull()
        if (rawArr != null) {
            val len = cur.rawPayloadByteArrayLength()
            val p = writeHeaderByteArray(dst, pos, 2, len.toULong())
            if (len > 0) {
                System.arraycopy(rawArr, cur.rawPayloadByteArrayOffset(), dst, p, len)
            }
            return p + len
        }
        val encoded = requireNotNull(cur.cbor) { "buffer or cbor must be non-null" }
        val offset = definiteStringPayloadOffset(encoded, "Invalid byte string header")
        val lenLong = encoded.byteSize() - offset
        val p = writeHeaderByteArray(dst, pos, 2, lenLong.toULong())
        val len = lenLong.toInt()
        if (len > 0) {
            MemorySegment.copy(encoded, ValueLayout.JAVA_BYTE, offset, dst, p, len)
        }
        return p + len
    }

    private fun writeDefiniteByteStringSegment(
        cur: CborByteString,
        dst: MemorySegment,
        pos: Long,
    ): Long {
        val cached = cur.cachedBufferOrNull()
        if (cached != null) {
            val len = cached.limit
            val p = writeHeaderSegment(dst, pos, 2, len.toULong())
            if (len > 0L) {
                MemorySegment.copy(cached.internalSegment(), 0L, dst, p, len)
            }
            return p + len
        }
        val rawArr = cur.rawPayloadByteArrayOrNull()
        if (rawArr != null) {
            val len = cur.rawPayloadByteArrayLength()
            val p = writeHeaderSegment(dst, pos, 2, len.toULong())
            if (len > 0) {
                MemorySegment.copy(rawArr, cur.rawPayloadByteArrayOffset(), dst, ValueLayout.JAVA_BYTE, p, len)
            }
            return p + len.toLong()
        }
        val encoded = requireNotNull(cur.cbor) { "buffer or cbor must be non-null" }
        val offset = definiteStringPayloadOffset(encoded, "Invalid byte string header")
        val len = encoded.byteSize() - offset
        val p = writeHeaderSegment(dst, pos, 2, len.toULong())
        if (len > 0L) {
            MemorySegment.copy(encoded, offset, dst, p, len)
        }
        return p + len
    }

    private fun writeByteStringBodyByteArray(
        cur: CborByteString,
        config: CborEncoderConfig,
        retainSlices: Boolean,
        dst: ByteArray,
        pos: Int,
    ): Int {
        if (!cur.chunked) {
            return writeDefiniteByteStringByteArray(cur, dst, pos)
        }
        val chunks = cur.previewChunks()
        if (!config.definiteLengthsOnly) {
            var p = pos
            dst[p++] = 0x5f.toByte()
            for (i in 0 until chunks.size) {
                val chunk = chunks[i]
                val chunkSlice = if (retainSlices) chunk.cbor else null
                p =
                    if (chunkSlice != null) {
                        val cLen = chunkSlice.byteSize().toInt()
                        if (cLen > 0) MemorySegment.copy(chunkSlice, ValueLayout.JAVA_BYTE, 0L, dst, p, cLen)
                        p + cLen
                    } else {
                        writeDefiniteByteStringByteArray(chunk, dst, p)
                    }
            }
            dst[p++] = 0xff.toByte()
            return p
        }
        var totalPayload = 0L
        for (i in 0 until chunks.size) {
            totalPayload += definitePayloadLengthByteString(chunks[i])
        }
        var p = writeHeaderByteArray(dst, pos, 2, totalPayload.toULong())
        for (i in 0 until chunks.size) {
            p = copyDefiniteByteStringPayloadToByteArray(chunks[i], dst, p)
        }
        return p
    }

    private fun writeByteStringBodySegment(
        cur: CborByteString,
        config: CborEncoderConfig,
        retainSlices: Boolean,
        dst: MemorySegment,
        pos: Long,
    ): Long {
        if (!cur.chunked) {
            return writeDefiniteByteStringSegment(cur, dst, pos)
        }
        val chunks = cur.previewChunks()
        if (!config.definiteLengthsOnly) {
            var p = pos
            dst.set(ValueLayout.JAVA_BYTE, p++, 0x5f.toByte())
            for (i in 0 until chunks.size) {
                val chunk = chunks[i]
                val chunkSlice = if (retainSlices) chunk.cbor else null
                p =
                    if (chunkSlice != null) {
                        val cLen = chunkSlice.byteSize()
                        if (cLen > 0L) MemorySegment.copy(chunkSlice, 0L, dst, p, cLen)
                        p + cLen
                    } else {
                        writeDefiniteByteStringSegment(chunk, dst, p)
                    }
            }
            dst.set(ValueLayout.JAVA_BYTE, p++, 0xff.toByte())
            return p
        }
        var totalPayload = 0L
        for (i in 0 until chunks.size) {
            totalPayload += definitePayloadLengthByteString(chunks[i])
        }
        var p = writeHeaderSegment(dst, pos, 2, totalPayload.toULong())
        for (i in 0 until chunks.size) {
            p = copyDefiniteByteStringPayloadToSegment(chunks[i], dst, p)
        }
        return p
    }

    private fun writeDefiniteTextByteArray(
        cur: CborTextString,
        dst: ByteArray,
        pos: Int,
    ): Int {
        val cached = cur.cachedBufferOrNull()
        if (cached != null) {
            val lenLong = cached.limit
            val p = writeHeaderByteArray(dst, pos, 3, lenLong.toULong())
            val len = lenLong.toInt()
            if (len > 0) {
                MemorySegment.copy(cached.internalSegment(), ValueLayout.JAVA_BYTE, 0L, dst, p, len)
            }
            return p + len
        }
        val rawArr = cur.rawPayloadByteArrayOrNull()
        if (rawArr != null) {
            val len = cur.rawPayloadByteArrayLength()
            val p = writeHeaderByteArray(dst, pos, 3, len.toULong())
            if (len > 0) {
                System.arraycopy(rawArr, cur.rawPayloadByteArrayOffset(), dst, p, len)
            }
            return p + len
        }
        val encoded = cur.cbor
        if (encoded != null) {
            val offset = definiteStringPayloadOffset(encoded, "Invalid text string header")
            val lenLong = encoded.byteSize() - offset
            val p = writeHeaderByteArray(dst, pos, 3, lenLong.toULong())
            val len = lenLong.toInt()
            if (len > 0) {
                MemorySegment.copy(encoded, ValueLayout.JAVA_BYTE, offset, dst, p, len)
            }
            return p + len
        }
        val text = requireNotNull(cur.cachedValueOrNull()) { "value or cbor must be non-null" }
        val lenLong = utf8ByteLength(text)
        val p = writeHeaderByteArray(dst, pos, 3, lenLong.toULong())
        return writeUtf8ToByteArray(text, dst, p)
    }

    private fun writeDefiniteTextSegment(
        cur: CborTextString,
        dst: MemorySegment,
        pos: Long,
    ): Long {
        val cached = cur.cachedBufferOrNull()
        if (cached != null) {
            val len = cached.limit
            val p = writeHeaderSegment(dst, pos, 3, len.toULong())
            if (len > 0L) {
                MemorySegment.copy(cached.internalSegment(), 0L, dst, p, len)
            }
            return p + len
        }
        val rawArr = cur.rawPayloadByteArrayOrNull()
        if (rawArr != null) {
            val len = cur.rawPayloadByteArrayLength()
            val p = writeHeaderSegment(dst, pos, 3, len.toULong())
            if (len > 0) {
                MemorySegment.copy(rawArr, cur.rawPayloadByteArrayOffset(), dst, ValueLayout.JAVA_BYTE, p, len)
            }
            return p + len.toLong()
        }
        val encoded = cur.cbor
        if (encoded != null) {
            val offset = definiteStringPayloadOffset(encoded, "Invalid text string header")
            val len = encoded.byteSize() - offset
            val p = writeHeaderSegment(dst, pos, 3, len.toULong())
            if (len > 0L) {
                MemorySegment.copy(encoded, offset, dst, p, len)
            }
            return p + len
        }
        val text = requireNotNull(cur.cachedValueOrNull()) { "value or cbor must be non-null" }
        val len = utf8ByteLength(text)
        val p = writeHeaderSegment(dst, pos, 3, len.toULong())
        return writeUtf8ToSegment(text, dst, p)
    }

    private fun writeDefiniteTextPayloadToByteArray(
        cur: CborTextString,
        dst: ByteArray,
        pos: Int,
    ): Int {
        val cached = cur.cachedBufferOrNull()
        if (cached != null) {
            val len = cached.limit.toInt()
            if (len > 0) {
                MemorySegment.copy(cached.internalSegment(), ValueLayout.JAVA_BYTE, 0L, dst, pos, len)
            }
            return pos + len
        }
        val rawArr = cur.rawPayloadByteArrayOrNull()
        if (rawArr != null) {
            val len = cur.rawPayloadByteArrayLength()
            if (len > 0) {
                System.arraycopy(rawArr, cur.rawPayloadByteArrayOffset(), dst, pos, len)
            }
            return pos + len
        }
        val encoded = cur.cbor
        if (encoded != null) {
            val offset = definiteStringPayloadOffset(encoded, "Invalid text string header")
            val len = (encoded.byteSize() - offset).toInt()
            if (len > 0) {
                MemorySegment.copy(encoded, ValueLayout.JAVA_BYTE, offset, dst, pos, len)
            }
            return pos + len
        }
        val text = requireNotNull(cur.cachedValueOrNull()) { "value or cbor must be non-null" }
        return writeUtf8ToByteArray(text, dst, pos)
    }

    private fun writeDefiniteTextPayloadToSegment(
        cur: CborTextString,
        dst: MemorySegment,
        pos: Long,
    ): Long {
        val cached = cur.cachedBufferOrNull()
        if (cached != null) {
            val len = cached.limit
            if (len > 0L) {
                MemorySegment.copy(cached.internalSegment(), 0L, dst, pos, len)
            }
            return pos + len
        }
        val encoded = cur.cbor
        if (encoded != null) {
            val offset = definiteStringPayloadOffset(encoded, "Invalid text string header")
            val len = encoded.byteSize() - offset
            if (len > 0L) {
                MemorySegment.copy(encoded, offset, dst, pos, len)
            }
            return pos + len
        }
        val text = requireNotNull(cur.cachedValueOrNull()) { "value or cbor must be non-null" }
        return writeUtf8ToSegment(text, dst, pos)
    }

    private fun writeTextStringBodyByteArray(
        cur: CborTextString,
        config: CborEncoderConfig,
        retainSlices: Boolean,
        dst: ByteArray,
        pos: Int,
    ): Int {
        if (!cur.chunked) {
            return writeDefiniteTextByteArray(cur, dst, pos)
        }
        val chunks = cur.previewChunks()
        if (!config.definiteLengthsOnly) {
            var p = pos
            dst[p++] = 0x7f.toByte()
            for (i in 0 until chunks.size) {
                val chunk = chunks[i]
                val chunkSlice = if (retainSlices) chunk.cbor else null
                p =
                    if (chunkSlice != null) {
                        val cLen = chunkSlice.byteSize().toInt()
                        if (cLen > 0) MemorySegment.copy(chunkSlice, ValueLayout.JAVA_BYTE, 0L, dst, p, cLen)
                        p + cLen
                    } else {
                        writeDefiniteTextByteArray(chunk, dst, p)
                    }
            }
            dst[p++] = 0xff.toByte()
            return p
        }
        var totalPayload = 0L
        for (i in 0 until chunks.size) {
            val chunk = chunks[i]
            val cached = chunk.cachedBufferOrNull()
            val encoded = chunk.cbor
            val chunkLen =
                if (cached != null) {
                    cached.limit
                } else if (encoded != null) {
                    val offset = definiteStringPayloadOffset(encoded, "Invalid text string header")
                    encoded.byteSize() - offset
                } else {
                    val text = requireNotNull(chunk.cachedValueOrNull()) { "value or cbor must be non-null" }
                    val maybeLen = utf8ByteLengthOrNegativeOnSurrogate(text)
                    if (maybeLen < 0L) {
                        val merged = cur.value
                        val mergedLen = utf8ByteLength(merged)
                        val p = writeHeaderByteArray(dst, pos, 3, mergedLen.toULong())
                        return writeUtf8ToByteArray(merged, dst, p)
                    }
                    maybeLen
                }
            totalPayload += chunkLen
        }
        var p = writeHeaderByteArray(dst, pos, 3, totalPayload.toULong())
        for (i in 0 until chunks.size) {
            p = writeDefiniteTextPayloadToByteArray(chunks[i], dst, p)
        }
        return p
    }

    private fun writeTextStringBodySegment(
        cur: CborTextString,
        config: CborEncoderConfig,
        retainSlices: Boolean,
        dst: MemorySegment,
        pos: Long,
    ): Long {
        if (!cur.chunked) {
            return writeDefiniteTextSegment(cur, dst, pos)
        }
        val chunks = cur.previewChunks()
        if (!config.definiteLengthsOnly) {
            var p = pos
            dst.set(ValueLayout.JAVA_BYTE, p++, 0x7f.toByte())
            for (i in 0 until chunks.size) {
                val chunk = chunks[i]
                val chunkSlice = if (retainSlices) chunk.cbor else null
                p =
                    if (chunkSlice != null) {
                        val cLen = chunkSlice.byteSize()
                        if (cLen > 0L) MemorySegment.copy(chunkSlice, 0L, dst, p, cLen)
                        p + cLen
                    } else {
                        writeDefiniteTextSegment(chunk, dst, p)
                    }
            }
            dst.set(ValueLayout.JAVA_BYTE, p++, 0xff.toByte())
            return p
        }
        var totalPayload = 0L
        for (i in 0 until chunks.size) {
            val chunk = chunks[i]
            val cached = chunk.cachedBufferOrNull()
            val encoded = chunk.cbor
            val chunkLen =
                if (cached != null) {
                    cached.limit
                } else if (encoded != null) {
                    val offset = definiteStringPayloadOffset(encoded, "Invalid text string header")
                    encoded.byteSize() - offset
                } else {
                    val text = requireNotNull(chunk.cachedValueOrNull()) { "value or cbor must be non-null" }
                    val maybeLen = utf8ByteLengthOrNegativeOnSurrogate(text)
                    if (maybeLen < 0L) {
                        val merged = cur.value
                        val mergedLen = utf8ByteLength(merged)
                        val p = writeHeaderSegment(dst, pos, 3, mergedLen.toULong())
                        return writeUtf8ToSegment(merged, dst, p)
                    }
                    maybeLen
                }
            totalPayload += chunkLen
        }
        var p = writeHeaderSegment(dst, pos, 3, totalPayload.toULong())
        for (i in 0 until chunks.size) {
            p = writeDefiniteTextPayloadToSegment(chunks[i], dst, p)
        }
        return p
    }

    private fun writeNormalizedBignumByteArray(
        ctx: EncoderContext,
        cur: CborByteString,
        innerTag: CborTag,
        retainSlices: Boolean,
        dst: ByteArray,
        startPos: Int,
    ): Int {
        var p = writeTagChainByteArray(ctx, innerTag.tag, retainSlices, dst, startPos)
        val negative = innerTag.ulongValue == 3uL
        if (!cur.chunked) {
            val seg: MemorySegment
            val baseOffset: Long
            val payloadLen: Long
            val cached = cur.cachedBufferOrNull()
            if (cached != null) {
                seg = cached.internalSegment()
                baseOffset = 0L
                payloadLen = cached.limit
            } else {
                val encoded = requireNotNull(cur.cbor) { "buffer or cbor must be non-null" }
                baseOffset = definiteStringPayloadOffset(encoded, "Invalid byte string header")
                seg = encoded
                payloadLen = encoded.byteSize() - baseOffset
            }
            var skip = 0L
            while (skip < payloadLen && seg.get(ValueLayout.JAVA_BYTE, baseOffset + skip) == 0.toByte()) {
                skip++
            }
            val minLen = payloadLen - skip
            if (minLen <= 8L) {
                var u = 0uL
                for (i in 0L until minLen) {
                    u = (u shl 8) or (seg.get(ValueLayout.JAVA_BYTE, baseOffset + skip + i).toInt() and 0xff).toULong()
                }
                return writeHeaderByteArray(dst, p, if (negative) 1 else 0, u)
            }
            dst[p++] = (if (negative) 0xc3 else 0xc2).toByte()
            p = writeHeaderByteArray(dst, p, 2, minLen.toULong())
            val copyLen = minLen.toInt()
            MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, baseOffset + skip, dst, p, copyLen)
            return p + copyLen
        }

        val chunks = cur.previewChunks()
        var firstNonZeroChunk = chunks.size
        var firstChunkSkip = 0L
        var minLen = 0L
        var smallAcc = 0uL
        for (i in 0 until chunks.size) {
            val chunk = chunks[i]
            val cached = chunk.cachedBufferOrNull()
            val seg: MemorySegment
            val baseOffset: Long
            val cLen: Long
            if (cached != null) {
                seg = cached.internalSegment()
                baseOffset = 0L
                cLen = cached.limit
            } else {
                val encoded = requireNotNull(chunk.cbor) { "buffer or cbor must be non-null" }
                baseOffset = definiteStringPayloadOffset(encoded, "Invalid byte string header")
                seg = encoded
                cLen = encoded.byteSize() - baseOffset
            }
            var offset = 0L
            if (firstNonZeroChunk == chunks.size) {
                while (offset < cLen && seg.get(ValueLayout.JAVA_BYTE, baseOffset + offset) == 0.toByte()) {
                    offset++
                }
                if (offset == cLen) continue
                firstNonZeroChunk = i
                firstChunkSkip = offset
            }
            val rem = cLen - offset
            minLen += rem
            if (minLen <= 8L) {
                for (j in 0L until rem) {
                    smallAcc = (smallAcc shl 8) or (seg.get(ValueLayout.JAVA_BYTE, baseOffset + offset + j).toInt() and 0xff).toULong()
                }
            }
        }
        if (minLen <= 8L) {
            return writeHeaderByteArray(dst, p, if (negative) 1 else 0, smallAcc)
        }
        dst[p++] = (if (negative) 0xc3 else 0xc2).toByte()
        p = writeHeaderByteArray(dst, p, 2, minLen.toULong())
        for (i in firstNonZeroChunk until chunks.size) {
            val chunk = chunks[i]
            val skip = if (i == firstNonZeroChunk) firstChunkSkip else 0L
            val cached = chunk.cachedBufferOrNull()
            if (cached != null) {
                val copyLen = (cached.limit - skip).toInt()
                if (copyLen > 0) {
                    MemorySegment.copy(cached.internalSegment(), ValueLayout.JAVA_BYTE, skip, dst, p, copyLen)
                    p += copyLen
                }
            } else {
                val encoded = chunk.cbor!!
                val offset = definiteStringPayloadOffset(encoded, "Invalid byte string header") + skip
                val copyLen = (encoded.byteSize() - offset).toInt()
                if (copyLen > 0) {
                    MemorySegment.copy(encoded, ValueLayout.JAVA_BYTE, offset, dst, p, copyLen)
                    p += copyLen
                }
            }
        }
        return p
    }

    private fun writeNormalizedBignumSegment(
        ctx: EncoderContext,
        cur: CborByteString,
        innerTag: CborTag,
        retainSlices: Boolean,
        dst: MemorySegment,
        startPos: Long,
    ): Long {
        var p = writeTagChainSegment(ctx, innerTag.tag, retainSlices, dst, startPos)
        val negative = innerTag.ulongValue == 3uL
        if (!cur.chunked) {
            val seg: MemorySegment
            val baseOffset: Long
            val payloadLen: Long
            val cached = cur.cachedBufferOrNull()
            if (cached != null) {
                seg = cached.internalSegment()
                baseOffset = 0L
                payloadLen = cached.limit
            } else {
                val encoded = requireNotNull(cur.cbor) { "buffer or cbor must be non-null" }
                baseOffset = definiteStringPayloadOffset(encoded, "Invalid byte string header")
                seg = encoded
                payloadLen = encoded.byteSize() - baseOffset
            }
            var skip = 0L
            while (skip < payloadLen && seg.get(ValueLayout.JAVA_BYTE, baseOffset + skip) == 0.toByte()) {
                skip++
            }
            val minLen = payloadLen - skip
            if (minLen <= 8L) {
                var u = 0uL
                for (i in 0L until minLen) {
                    u = (u shl 8) or (seg.get(ValueLayout.JAVA_BYTE, baseOffset + skip + i).toInt() and 0xff).toULong()
                }
                return writeHeaderSegment(dst, p, if (negative) 1 else 0, u)
            }
            dst.set(ValueLayout.JAVA_BYTE, p++, (if (negative) 0xc3 else 0xc2).toByte())
            p = writeHeaderSegment(dst, p, 2, minLen.toULong())
            MemorySegment.copy(seg, baseOffset + skip, dst, p, minLen)
            return p + minLen
        }

        val chunks = cur.previewChunks()
        var firstNonZeroChunk = chunks.size
        var firstChunkSkip = 0L
        var minLen = 0L
        var smallAcc = 0uL
        for (i in 0 until chunks.size) {
            val chunk = chunks[i]
            val cached = chunk.cachedBufferOrNull()
            val seg: MemorySegment
            val baseOffset: Long
            val cLen: Long
            if (cached != null) {
                seg = cached.internalSegment()
                baseOffset = 0L
                cLen = cached.limit
            } else {
                val encoded = requireNotNull(chunk.cbor) { "buffer or cbor must be non-null" }
                baseOffset = definiteStringPayloadOffset(encoded, "Invalid byte string header")
                seg = encoded
                cLen = encoded.byteSize() - baseOffset
            }
            var offset = 0L
            if (firstNonZeroChunk == chunks.size) {
                while (offset < cLen && seg.get(ValueLayout.JAVA_BYTE, baseOffset + offset) == 0.toByte()) {
                    offset++
                }
                if (offset == cLen) continue
                firstNonZeroChunk = i
                firstChunkSkip = offset
            }
            val rem = cLen - offset
            minLen += rem
            if (minLen <= 8L) {
                for (j in 0L until rem) {
                    smallAcc = (smallAcc shl 8) or (seg.get(ValueLayout.JAVA_BYTE, baseOffset + offset + j).toInt() and 0xff).toULong()
                }
            }
        }
        if (minLen <= 8L) {
            return writeHeaderSegment(dst, p, if (negative) 1 else 0, smallAcc)
        }
        dst.set(ValueLayout.JAVA_BYTE, p++, (if (negative) 0xc3 else 0xc2).toByte())
        p = writeHeaderSegment(dst, p, 2, minLen.toULong())
        for (i in firstNonZeroChunk until chunks.size) {
            val chunk = chunks[i]
            val skip = if (i == firstNonZeroChunk) firstChunkSkip else 0L
            val cached = chunk.cachedBufferOrNull()
            if (cached != null) {
                val copyLen = cached.limit - skip
                if (copyLen > 0L) {
                    MemorySegment.copy(cached.internalSegment(), skip, dst, p, copyLen)
                    p += copyLen
                }
            } else {
                val encoded = chunk.cbor!!
                val offset = definiteStringPayloadOffset(encoded, "Invalid byte string header") + skip
                val copyLen = encoded.byteSize() - offset
                if (copyLen > 0L) {
                    MemorySegment.copy(encoded, offset, dst, p, copyLen)
                    p += copyLen
                }
            }
        }
        return p
    }

    private fun writeSimpleValueBodyByteArray(
        cur: CborSimpleValue,
        dst: ByteArray,
        pos: Int,
    ): Int {
        val u = cur.unsignedValue.toInt()
        return if (u <= 23) {
            dst[pos] = (0xe0 or u).toByte()
            pos + 1
        } else {
            dst[pos] = 0xf8.toByte()
            dst[pos + 1] = u.toByte()
            pos + 2
        }
    }

    private fun writeSimpleValueBodySegment(
        cur: CborSimpleValue,
        dst: MemorySegment,
        pos: Long,
    ): Long {
        val u = cur.unsignedValue.toInt()
        return if (u <= 23) {
            dst.set(ValueLayout.JAVA_BYTE, pos, (0xe0 or u).toByte())
            pos + 1L
        } else {
            dst.set(ValueLayout.JAVA_BYTE, pos, 0xf8.toByte())
            dst.set(ValueLayout.JAVA_BYTE, pos + 1L, u.toByte())
            pos + 2L
        }
    }

    private fun writeFloatBodyByteArray(
        cur: CborFloat,
        curInMapKey: Boolean,
        config: CborEncoderConfig,
        dst: ByteArray,
        pos: Int,
    ): Int {
        val shouldCanonicalizeZero =
            config.canonicalizeNegativeZero ||
                (curInMapKey && config.canonicalMode != CanonicalMode.NONE)
        val rawBits = cur.value.toRawBits()
        val effectiveValue =
            if (shouldCanonicalizeZero && (rawBits and Long.MAX_VALUE) == 0L) {
                Double.fromBits(0L)
            } else {
                cur.value
            }
        if (effectiveValue.isNaN() && config.canonicalizeNaN) {
            dst[pos] = 0xf9.toByte()
            dst[pos + 1] = 0x7e.toByte()
            dst[pos + 2] = 0x00.toByte()
            return pos + 3
        }
        if (config.narrowFloats) {
            return selectShortestFloat(
                value = effectiveValue,
                canonicalizeNaN = config.canonicalizeNaN,
                canonicalMode = config.canonicalMode,
                onHalf = { half ->
                    dst[pos] = 0xf9.toByte()
                    dst[pos + 1] = (half ushr 8).toByte()
                    dst[pos + 2] = half.toByte()
                    pos + 3
                },
                onSingle = { single ->
                    writeInt32WithPrefixByteArray(dst, pos, 0xfa, single)
                },
                onDouble = { raw ->
                    writeInt64WithPrefixByteArray(dst, pos, 0xfb, raw)
                },
            )
        }
        return when (cur.type) {
            CborOtherType.IEEE_754_HALF_PRECISION_FLOAT -> {
                val half = doubleToHalfBits(effectiveValue)
                dst[pos] = 0xf9.toByte()
                dst[pos + 1] = (half ushr 8).toByte()
                dst[pos + 2] = half.toByte()
                pos + 3
            }
            CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT -> {
                val bits = floatBitsPreservingNaN(effectiveValue)
                writeInt32WithPrefixByteArray(dst, pos, 0xfa, bits)
            }
            else -> writeInt64WithPrefixByteArray(dst, pos, 0xfb, effectiveValue.toRawBits())
        }
    }

    private fun writeFloatBodySegment(
        cur: CborFloat,
        curInMapKey: Boolean,
        config: CborEncoderConfig,
        dst: MemorySegment,
        pos: Long,
    ): Long {
        val shouldCanonicalizeZero =
            config.canonicalizeNegativeZero ||
                (curInMapKey && config.canonicalMode != CanonicalMode.NONE)
        val rawBits = cur.value.toRawBits()
        val effectiveValue =
            if (shouldCanonicalizeZero && (rawBits and Long.MAX_VALUE) == 0L) {
                Double.fromBits(0L)
            } else {
                cur.value
            }
        if (effectiveValue.isNaN() && config.canonicalizeNaN) {
            dst.set(ValueLayout.JAVA_BYTE, pos, 0xf9.toByte())
            dst.set(SHORT_BE_UNALIGNED, pos + 1L, 0x7e00.toShort())
            return pos + 3L
        }
        if (config.narrowFloats) {
            return selectShortestFloat(
                value = effectiveValue,
                canonicalizeNaN = config.canonicalizeNaN,
                canonicalMode = config.canonicalMode,
                onHalf = { half ->
                    dst.set(ValueLayout.JAVA_BYTE, pos, 0xf9.toByte())
                    dst.set(SHORT_BE_UNALIGNED, pos + 1L, half.toShort())
                    pos + 3L
                },
                onSingle = { single ->
                    dst.set(ValueLayout.JAVA_BYTE, pos, 0xfa.toByte())
                    dst.set(INT_BE_UNALIGNED, pos + 1L, single)
                    pos + 5L
                },
                onDouble = { raw ->
                    dst.set(ValueLayout.JAVA_BYTE, pos, 0xfb.toByte())
                    dst.set(LONG_BE_UNALIGNED, pos + 1L, raw)
                    pos + 9L
                },
            )
        }
        return when (cur.type) {
            CborOtherType.IEEE_754_HALF_PRECISION_FLOAT -> {
                val half = doubleToHalfBits(effectiveValue)
                dst.set(ValueLayout.JAVA_BYTE, pos, 0xf9.toByte())
                dst.set(SHORT_BE_UNALIGNED, pos + 1L, half.toShort())
                pos + 3L
            }
            CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT -> {
                val bits = floatBitsPreservingNaN(effectiveValue)
                dst.set(ValueLayout.JAVA_BYTE, pos, 0xfa.toByte())
                dst.set(INT_BE_UNALIGNED, pos + 1L, bits)
                pos + 5L
            }
            else -> {
                dst.set(ValueLayout.JAVA_BYTE, pos, 0xfb.toByte())
                dst.set(LONG_BE_UNALIGNED, pos + 1L, effectiveValue.toRawBits())
                pos + 9L
            }
        }
    }

    // --- Fast Unsynchronized Wire Header & UTF-8 Primitives ---

    private fun headerSizeLong(arg: ULong): Long =
        when {
            arg <= 23uL -> 1L
            arg <= 0xffuL -> 2L
            arg <= 0xffffuL -> 3L
            arg <= 0xffffffffuL -> 5L
            else -> 9L
        }

    private fun addExactSize(
        acc: Long,
        delta: Long,
    ): Long {
        if (delta < 0L || acc > Long.MAX_VALUE - delta) {
            throw CborException("Encoded CBOR size exceeds Long.MAX_VALUE")
        }
        return acc + delta
    }

    private fun definiteStringPayloadOffset(
        encoded: MemorySegment,
        errorMessage: String,
    ): Long {
        if (encoded.byteSize() == 0L) throw CborException(errorMessage)
        return when (encoded.get(ValueLayout.JAVA_BYTE, 0L).toInt() and 0x1f) {
            in 0..23 -> 1L
            24 -> 2L
            25 -> 3L
            26 -> 5L
            27 -> 9L
            else -> throw CborException(errorMessage)
        }
    }

    private fun writeHeaderByteArray(
        dst: ByteArray,
        pos: Int,
        major: Int,
        arg: ULong,
    ): Int {
        val majorBits = major shl 5
        return when {
            arg <= 23uL -> {
                dst[pos] = (majorBits or arg.toInt()).toByte()
                pos + 1
            }
            arg <= 0xffuL -> {
                dst[pos] = (majorBits or 24).toByte()
                dst[pos + 1] = arg.toByte()
                pos + 2
            }
            arg <= 0xffffuL -> {
                val v = arg.toInt()
                dst[pos] = (majorBits or 25).toByte()
                dst[pos + 1] = (v ushr 8).toByte()
                dst[pos + 2] = v.toByte()
                pos + 3
            }
            arg <= 0xffffffffuL -> writeInt32WithPrefixByteArray(dst, pos, majorBits or 26, arg.toInt())
            else -> writeInt64WithPrefixByteArray(dst, pos, majorBits or 27, arg.toLong())
        }
    }

    private fun writeInt32WithPrefixByteArray(
        dst: ByteArray,
        pos: Int,
        prefix: Int,
        v: Int,
    ): Int {
        dst[pos] = prefix.toByte()
        dst[pos + 1] = (v ushr 24).toByte()
        dst[pos + 2] = (v ushr 16).toByte()
        dst[pos + 3] = (v ushr 8).toByte()
        dst[pos + 4] = v.toByte()
        return pos + 5
    }

    private fun writeInt64WithPrefixByteArray(
        dst: ByteArray,
        pos: Int,
        prefix: Int,
        v: Long,
    ): Int {
        dst[pos] = prefix.toByte()
        dst[pos + 1] = (v ushr 56).toByte()
        dst[pos + 2] = (v ushr 48).toByte()
        dst[pos + 3] = (v ushr 40).toByte()
        dst[pos + 4] = (v ushr 32).toByte()
        dst[pos + 5] = (v ushr 24).toByte()
        dst[pos + 6] = (v ushr 16).toByte()
        dst[pos + 7] = (v ushr 8).toByte()
        dst[pos + 8] = v.toByte()
        return pos + 9
    }

    private fun writeHeaderSegment(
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

    private fun utf8ByteLength(text: String): Long {
        val len = utf8ByteLengthOrNegativeOnSurrogate(text)
        if (len < 0L) {
            throw CborException("Invalid UTF-8 string in CborTextString")
        }
        return len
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

    private fun writeUtf8ToByteArray(
        text: String,
        dst: ByteArray,
        startPos: Int,
    ): Int {
        val n = text.length
        var p = startPos
        var i = 0
        while (i < n) {
            val code = text[i].code
            if (code >= 0x80) break
            dst[p++] = code.toByte()
            i++
        }
        while (i < n) {
            val code = text[i++].code
            when {
                code < 0x80 -> dst[p++] = code.toByte()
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
