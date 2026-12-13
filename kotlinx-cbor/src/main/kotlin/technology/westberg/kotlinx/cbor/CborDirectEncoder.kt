package technology.westberg.kotlinx.cbor

import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import technology.westberg.kotlinx.cbor.canonical.CanonicalKeyCompare
import technology.westberg.kotlinx.cbor.canonical.CanonicalMap
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborBignum
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborFloat
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborOtherType
import technology.westberg.kotlinx.cbor.model.CborSimpleValue
import technology.westberg.kotlinx.cbor.model.CborSimpleValueType
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTextString
import technology.westberg.kotlinx.cbor.model.canEmitLockedRawSlice
import technology.westberg.kotlinx.cbor.model.hasDroppedDuplicateSliceHazard
import technology.westberg.kotlinx.cbor.model.isRawSliceLocked
import technology.westberg.kotlinx.cbor.model.resolveDroppedDuplicateSliceHazard
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandles
import java.lang.invoke.VarHandle
import java.nio.ByteOrder
import java.util.Arrays
import java.util.IdentityHashMap

private val SHORT_BE_UNALIGNED: ValueLayout.OfShort =
    ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN)
private val INT_BE_UNALIGNED: ValueLayout.OfInt =
    ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN)
private val LONG_BE_UNALIGNED: ValueLayout.OfLong =
    ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN)

private const val MAX_POOLED_SCRATCH_BYTES: Int = 65536
private const val INITIAL_SCRATCH_BYTES: Int = 4096
private const val MAX_POOLED_SCRATCH_SLOTS: Int = 2048
private const val INITIAL_SCRATCH_SLOTS: Int = 64
private const val MAX_POOLED_TAPE_LEN: Int = 8192
private const val INITIAL_TAPE_LEN: Int = 128
private const val MAX_POOLED_ITER_CAP: Int = 4096
private const val INITIAL_ITER_CAP: Int = 64
private const val MAX_POOLED_ORDER_CAP: Int = 4096
private const val MAX_POOLED_SEEN_KEYS: Int = 4096
private const val MAP_ITER_UNROLL_LIMIT: Int = 64

private const val ITER_RAW_BYTE: Int = 1
private const val ITER_ITEM: Int = 2
private const val ITER_ARRAY_ARR: Int = 3
private const val ITER_ARRAY_LIST: Int = 4
private const val ITER_MAP_PAIRS: Int = 5
private const val ITER_MAP_FLAT: Int = 6
private const val ITER_MAP_KV: Int = 7
private const val ITER_MAP_ITER: Int = 8
private const val ITER_CANON_LEN_NEXT: Int = 9
private const val ITER_CANON_LEN_AFTER_KEY: Int = 10
private const val ITER_CANON_CLEANUP: Int = 11
private const val ITER_CANON_EMIT: Int = 12
private const val ITER_CANON_LEN_KV: Int = 13
private const val ITER_CANON_LEN_AFTER_KV_KEY: Int = 14
private const val ITER_CANON_LEN_END: Int = 15

private val SCRATCH_LONG_BE_VH: VarHandle =
    MethodHandles.byteArrayViewVarHandle(LongArray::class.java, ByteOrder.BIG_ENDIAN)

private val CANON_FLAGS_FALSE_FALSE: Any = Any()
private val CANON_FLAGS_TRUE_FALSE: Any = Any()
private val CANON_FLAGS_FALSE_TRUE: Any = Any()
private val CANON_FLAGS_TRUE_TRUE: Any = Any()

private class CanonicalScratch {
    var buf: ByteArray = ByteArray(INITIAL_SCRATCH_BYTES)
    var seg: MemorySegment = MemorySegment.ofArray(buf)
    var byteWatermark: Int = 0

    var starts: IntArray = IntArray(INITIAL_SCRATCH_SLOTS)
    var ends: IntArray = IntArray(INITIAL_SCRATCH_SLOTS)
    var prefixes: LongArray = LongArray(INITIAL_SCRATCH_SLOTS)
    var order: IntArray = IntArray(INITIAL_SCRATCH_SLOTS)
    var mergeTmp: IntArray = IntArray(INITIAL_SCRATCH_SLOTS)
    var values: Array<CborDataItem?> = arrayOfNulls(INITIAL_SCRATCH_SLOTS)
    var slotWatermark: Int = 0
    var slotHighWater: Int = 0

    fun reserveSlots(required: Int) {
        if (required > starts.size) {
            ensureSlots(required)
        }
        slotWatermark = required
        if (required > slotHighWater) {
            slotHighWater = required
        }
    }

    fun ensureSlots(required: Int) {
        if (required <= starts.size) return
        val doubled = starts.size shl 1
        val newCap = if (doubled > 0 && doubled >= required) doubled else required
        starts = starts.copyOf(newCap)
        ends = ends.copyOf(newCap)
        prefixes = prefixes.copyOf(newCap)
        order = order.copyOf(newCap)
        mergeTmp = IntArray(newCap)
        values = values.copyOf(newCap)
    }

    fun ensureCapacity(required: Int) {
        if (required <= buf.size) return
        var newCap = buf.size
        while (newCap < required) {
            val doubled = newCap shl 1
            newCap = if (doubled > 0) doubled else required
        }
        buf = buf.copyOf(newCap)
        seg = MemorySegment.ofArray(buf)
    }

    fun ensureHeadroom(maxBytes: Int): Int {
        val start = byteWatermark
        if (maxBytes < 0 || start > Int.MAX_VALUE - maxBytes) {
            throw CborException("Canonical map key scratch buffer overflow")
        }
        ensureCapacity(start + maxBytes)
        return start
    }

    fun reserveBytes(length: Int): Int {
        val start = ensureHeadroom(length)
        byteWatermark = start + length
        return start
    }

    fun resetAndTrim() {
        val hw = maxOf(slotWatermark, slotHighWater)
        if (hw > 0) {
            Arrays.fill(values, 0, minOf(hw, values.size), null)
            slotWatermark = 0
            slotHighWater = 0
        }
        byteWatermark = 0
        if (buf.size > MAX_POOLED_SCRATCH_BYTES) {
            buf = ByteArray(INITIAL_SCRATCH_BYTES)
            seg = MemorySegment.ofArray(buf)
        }
        if (starts.size > MAX_POOLED_SCRATCH_SLOTS) {
            starts = IntArray(INITIAL_SCRATCH_SLOTS)
            ends = IntArray(INITIAL_SCRATCH_SLOTS)
            prefixes = LongArray(INITIAL_SCRATCH_SLOTS)
            order = IntArray(INITIAL_SCRATCH_SLOTS)
            mergeTmp = IntArray(INITIAL_SCRATCH_SLOTS)
            values = arrayOfNulls(INITIAL_SCRATCH_SLOTS)
        }
    }
}

private class EncoderContext : java.util.function.BiConsumer<CborDataItem, CborDataItem> {
    var inUse: Boolean = false
    var config: CborEncoderConfig = CborEncoderConfig.DEFAULT
    var retainSlices: Boolean = true
    var negZeroBypass: IdentityHashMap<CborDataItem, Boolean>? = null
    var replayPass: Boolean = false

    var scratch: CanonicalScratch? = null
    var tagBuffer: ArrayList<CborTag>? = null
    var seenKeys: HashSet<CborDataItem>? = null
    var seenKeysMaxHint: Int = 0
    var smallOrderStack: IntArray? = null
    var smallOrderTop: Int = 0

    var tape: LongArray = LongArray(INITIAL_TAPE_LEN)
    var tapeLen: Int = 0
    var tapePos: Int = 0

    var mapMeta: LongArray = LongArray(INITIAL_TAPE_LEN)
    var mapMetaLen: Int = 0
    var mapMetaPos: Int = 0

    var iterKind: IntArray = IntArray(INITIAL_ITER_CAP)
    var iterIdx: IntArray = IntArray(INITIAL_ITER_CAP)
    var iterCount: IntArray = IntArray(INITIAL_ITER_CAP)
    var iterExtra: LongArray = LongArray(INITIAL_ITER_CAP)
    var iterObj1: Array<Any?> = arrayOfNulls(INITIAL_ITER_CAP)
    var iterObj2: Array<Any?> = arrayOfNulls(INITIAL_ITER_CAP)
    var iterTop: Int = 0

    var kvStack: Array<CborDataItem?> = arrayOfNulls(128)
    var kvTop: Int = 0
    var kvHighWater: Int = 0

    override fun accept(
        k: CborDataItem,
        v: CborDataItem,
    ) {
        val top = kvTop
        if (top + 2 > kvStack.size) {
            val doubled = kvStack.size shl 1
            kvStack = kvStack.copyOf(if (doubled >= top + 2) doubled else top + 2)
        }
        kvStack[top] = k
        kvStack[top + 1] = v
        val nextTop = top + 2
        kvTop = nextTop
        if (nextTop > kvHighWater) {
            kvHighWater = nextTop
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
        if (entries is CanonicalMap) {
            val snapKeys = entries.cleanSnapshotKeysOrNull()
            val snapVals = entries.cleanSnapshotValuesOrNull()
            if (snapKeys != null && snapVals != null) {
                val n = entries.size
                val kvs = kvStack
                var t = kvTop
                for (i in 0 until n) {
                    kvs[t++] = snapKeys[i]
                    kvs[t++] = snapVals[i]
                }
                kvTop = t
                return base
            }
        }
        entries.forEach(this)
        return base
    }

    fun releaseMapEntries(base: Int) {
        kvTop = base
    }

    fun init(
        cfg: CborEncoderConfig,
        retain: Boolean,
        bypass: IdentityHashMap<CborDataItem, Boolean>?,
    ) {
        config = cfg
        retainSlices = retain
        negZeroBypass = bypass
        replayPass = false
        tapeLen = 0
        tapePos = 0
        mapMetaLen = 0
        mapMetaPos = 0
        smallOrderTop = 0
        iterTop = 0
        kvTop = 0
    }

    fun beginReplay() {
        replayPass = true
        tapePos = 0
        mapMetaPos = 0
    }

    fun acquireScratch(): CanonicalScratch = scratch ?: CanonicalScratch().also { scratch = it }

    fun acquireTagBuffer(): ArrayList<CborTag> =
        tagBuffer?.also { it.clear() } ?: ArrayList<CborTag>(8).also { tagBuffer = it }

    fun acquireSeenKeys(expectedCount: Int): HashSet<CborDataItem> {
        if (expectedCount > seenKeysMaxHint) {
            seenKeysMaxHint = expectedCount
        }
        return seenKeys ?: HashSet<CborDataItem>(maxOf(32, expectedCount * 2)).also { seenKeys = it }
    }

    fun reserveSmallOrder(count: Int): IntArray {
        val needed = smallOrderTop + count
        var arr = smallOrderStack
        if (arr == null) {
            arr = IntArray(maxOf(64, needed))
            smallOrderStack = arr
        } else if (needed > arr.size) {
            arr = arr.copyOf(maxOf(needed, arr.size shl 1))
            smallOrderStack = arr
        }
        return arr
    }

    fun writeTape(v: Long) {
        val idx = tapeLen
        if (idx == tape.size) {
            val doubled = tape.size shl 1
            tape = tape.copyOf(if (doubled > 0) doubled else idx + 1)
        }
        tape[idx] = v
        tapeLen = idx + 1
    }

    fun writeTape2(
        v0: Long,
        v1: Long,
    ) {
        val idx = tapeLen
        if (idx + 2 > tape.size) {
            val doubled = tape.size shl 1
            tape = tape.copyOf(if (doubled >= idx + 2) doubled else idx + 2)
        }
        tape[idx] = v0
        tape[idx + 1] = v1
        tapeLen = idx + 2
    }

    fun writeTape3(
        v0: Long,
        v1: Long,
        v2: Long,
    ) {
        val idx = tapeLen
        if (idx + 3 > tape.size) {
            val doubled = tape.size shl 1
            tape = tape.copyOf(if (doubled >= idx + 3) doubled else idx + 3)
        }
        tape[idx] = v0
        tape[idx + 1] = v1
        tape[idx + 2] = v2
        tapeLen = idx + 3
    }

    fun readTape(): Long = tape[tapePos++]

    fun allocMapMeta(words: Int): Int {
        val base = mapMetaLen
        if (words < 0 || base > Int.MAX_VALUE - words) {
            throw CborException("Canonical map metadata overflow")
        }
        val required = base + words
        if (required > mapMeta.size) {
            var newCap = mapMeta.size
            while (newCap < required) {
                val doubled = newCap shl 1
                newCap = if (doubled > 0) doubled else required
            }
            mapMeta = mapMeta.copyOf(newCap)
        }
        mapMetaLen = required
        return base
    }

    fun packCursors(): Long = ((tapeLen.toLong() and 0xffffffffL) shl 32) or (mapMetaLen.toLong() and 0xffffffffL)

    fun seekCursors(packed: Long) {
        tapePos = (packed ushr 32).toInt()
        mapMetaPos = packed.toInt()
    }

    fun pushIter(
        kind: Int,
        idx: Int,
        count: Int,
        extra: Long,
        obj1: Any?,
        obj2: Any?,
    ) {
        val top = iterTop
        if (top == iterKind.size) {
            val doubled = iterKind.size shl 1
            val newCap = if (doubled > 0) doubled else top + 1
            iterKind = iterKind.copyOf(newCap)
            iterIdx = iterIdx.copyOf(newCap)
            iterCount = iterCount.copyOf(newCap)
            iterExtra = iterExtra.copyOf(newCap)
            iterObj1 = iterObj1.copyOf(newCap)
            iterObj2 = iterObj2.copyOf(newCap)
        }
        iterKind[top] = kind
        iterIdx[top] = idx
        iterCount[top] = count
        iterExtra[top] = extra
        iterObj1[top] = obj1
        iterObj2[top] = obj2
        iterTop = top + 1
    }

    fun unwindIterTo(baseIterTop: Int) {
        var top = iterTop
        while (top > baseIterTop) {
            top--
            if (iterKind[top] == ITER_CANON_CLEANUP) {
                val sc = iterObj1[top] as CanonicalScratch
                val baseSlot = iterIdx[top]
                val limit = minOf(sc.slotWatermark, sc.values.size)
                if (baseSlot < limit) {
                    Arrays.fill(sc.values, baseSlot, limit, null)
                }
                sc.slotWatermark = baseSlot
                sc.byteWatermark = iterCount[top]
            }
            iterObj1[top] = null
            iterObj2[top] = null
        }
        iterTop = baseIterTop
    }

    fun resetAfterEncode() {
        config = CborEncoderConfig.DEFAULT
        negZeroBypass = null
        replayPass = false
        tapeLen = 0
        tapePos = 0
        if (tape.size > MAX_POOLED_TAPE_LEN) {
            tape = LongArray(INITIAL_TAPE_LEN)
        }
        mapMetaLen = 0
        mapMetaPos = 0
        if (mapMeta.size > MAX_POOLED_TAPE_LEN) {
            mapMeta = LongArray(INITIAL_TAPE_LEN)
        }
        smallOrderTop = 0
        val orderArr = smallOrderStack
        if (orderArr != null && orderArr.size > MAX_POOLED_ORDER_CAP) {
            smallOrderStack = IntArray(64)
        }
        val tags = tagBuffer
        if (tags != null) {
            tags.clear()
            if (tags.size > 64) tagBuffer = null
        }
        val seen = seenKeys
        if (seen != null) {
            seen.clear()
            if (seenKeysMaxHint > MAX_POOLED_SEEN_KEYS) {
                seenKeys = null
                seenKeysMaxHint = 0
            }
        }
        scratch?.resetAndTrim()
        if (iterTop > 0) {
            unwindIterTo(0)
        }
        if (iterKind.size > MAX_POOLED_ITER_CAP) {
            iterKind = IntArray(INITIAL_ITER_CAP)
            iterIdx = IntArray(INITIAL_ITER_CAP)
            iterCount = IntArray(INITIAL_ITER_CAP)
            iterExtra = LongArray(INITIAL_ITER_CAP)
            iterObj1 = arrayOfNulls(INITIAL_ITER_CAP)
            iterObj2 = arrayOfNulls(INITIAL_ITER_CAP)
        }
        val kvHw = maxOf(kvTop, kvHighWater)
        if (kvHw > 0) {
            Arrays.fill(kvStack, 0, minOf(kvHw, kvStack.size), null)
            kvTop = 0
            kvHighWater = 0
        }
        if (kvStack.size > MAX_POOLED_ORDER_CAP) {
            kvStack = arrayOfNulls(128)
        }
        inUse = false
    }
}

private class NegZeroFrame(
    val container: CborDataItem,
    val arrayArr: Array<CborDataItem>? = null,
    val arrayList: List<CborDataItem>? = null,
    val mapPairs: List<Pair<CborDataItem, CborDataItem>>? = null,
    val flatKvs: Array<CborDataItem>? = null,
    val mapIter: Iterator<Map.Entry<CborDataItem, CborDataItem>>? = null,
    var index: Int = 0,
    var pendingValue: CborDataItem? = null,
    var hasNegZero: Boolean = false,
)

private val CONTEXT_POOL: ThreadLocal<EncoderContext> = ThreadLocal.withInitial { EncoderContext() }

internal object CborDirectEncoder {
    private const val MAX_RECURSION_DEPTH: Int = 64

    @JvmSynthetic
    internal fun encodeToByteArray(
        root: CborDataItem,
        config: CborEncoderConfig,
        inMapKey: Boolean = false,
    ): ByteArray {
        if (!inMapKey && canCopyCompleteRawSliceAtRoot(root, config)) {
            return copyCompleteRawSliceToByteArray(root)
        }
        val pooledCandidate = CONTEXT_POOL.get()
        val pooled: Boolean
        val ctx: EncoderContext
        if (!pooledCandidate.inUse) {
            pooledCandidate.inUse = true
            pooled = true
            ctx = pooledCandidate
        } else {
            pooled = false
            ctx = EncoderContext()
        }
        try {
            initContextForRoot(ctx, root, config)
            val exactLen = computeLength(ctx, root, inMapKey, 0)
            if (exactLen > Int.MAX_VALUE.toLong()) {
                throw CborException("Encoded CBOR length $exactLen exceeds JVM ByteArray limit (${Int.MAX_VALUE})")
            }
            val out = ByteArray(exactLen.toInt())
            val outSeg = MemorySegment.ofArray(out)
            ctx.beginReplay()
            val endPos = writeByteArray(ctx, root, inMapKey, out, outSeg, 0, 0)
            if (endPos != out.size) {
                throw CborException("Encoded CBOR length mismatch: expected ${out.size} bytes, wrote $endPos")
            }
            return out
        } finally {
            if (pooled) {
                ctx.resetAfterEncode()
            }
        }
    }

    @JvmSynthetic
    internal fun encodeToBuffer(
        root: CborDataItem,
        config: CborEncoderConfig,
        buffer: LongByteBuffer?,
    ): LongByteBuffer = encodeToBuffer(root, config, buffer, Int.MAX_VALUE.toLong())

    @JvmSynthetic
    internal fun encodeToBuffer(
        root: CborDataItem,
        config: CborEncoderConfig,
        buffer: LongByteBuffer?,
        autoAllocThreshold: Long,
    ): LongByteBuffer {
        if (
            autoAllocThreshold >= Int.MAX_VALUE.toLong() &&
            canCopyCompleteRawSliceAtRoot(root, config)
        ) {
            return copyCompleteRawSliceToBuffer(root, buffer)
        }
        val pooledCandidate = CONTEXT_POOL.get()
        val pooled: Boolean
        val ctx: EncoderContext
        if (!pooledCandidate.inUse) {
            pooledCandidate.inUse = true
            pooled = true
            ctx = pooledCandidate
        } else {
            pooled = false
            ctx = EncoderContext()
        }
        try {
            initContextForRoot(ctx, root, config)
            if (buffer == null) {
                val exactLen = computeLength(ctx, root, false, 0)
                ctx.beginReplay()
                if (exactLen <= autoAllocThreshold && exactLen <= Int.MAX_VALUE.toLong()) {
                    val out = ByteArray(exactLen.toInt())
                    val outSeg = MemorySegment.ofArray(out)
                    val endPos = writeByteArray(ctx, root, false, out, outSeg, 0, 0)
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

            val dstSeg = buffer.internalSegment()
            if (dstSeg.isReadOnly) {
                throw UnsupportedOperationException("LongByteBuffer is read-only")
            }
            buffer.validateCursorBounds()
            val startPos = buffer.position
            val limitPos = buffer.limit
            try {
                val endPos = writeSegmentChecked(ctx, root, false, dstSeg, startPos, limitPos, 0)
                buffer.position = endPos
                return buffer.flip()
            } catch (t: Throwable) {
                buffer.position = startPos
                throw t
            }
        } finally {
            if (pooled) {
                ctx.resetAfterEncode()
            }
        }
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
            return CborByteString.fromOwnedBuffer(LongByteBuffer.wrap(ByteArray(0)), tag = tag)
        }
        val retainSlices = config.retainParsedSlices && config.canonicalMode == CanonicalMode.NONE
        val pooledCandidate = CONTEXT_POOL.get()
        val pooled: Boolean
        val ctx: EncoderContext
        if (!pooledCandidate.inUse) {
            pooledCandidate.inUse = true
            pooled = true
            ctx = pooledCandidate
        } else {
            pooled = false
            ctx = EncoderContext()
        }
        try {
            var mergedBypass: IdentityHashMap<CborDataItem, Boolean>? = null
            if (retainSlices && (config.canonicalizeNegativeZero || config.canonicalizeNaN || !config.allowDuplicateMapKeys)) {
                for (item in list) {
                    if (!canCopyCompleteRawSliceAtRoot(item, config) &&
                        !item.canEmitLockedRawSlice()
                    ) {
                        val itemBypass =
                            collectFloatNormalizationBypassMap(
                                root = item,
                                canonicalizeNegativeZero = config.canonicalizeNegativeZero,
                                canonicalizeNaN = config.canonicalizeNaN,
                                allowDuplicateMapKeys = config.allowDuplicateMapKeys,
                            )
                        if (itemBypass != null) {
                            if (mergedBypass == null) {
                                mergedBypass = itemBypass
                            } else {
                                mergedBypass.putAll(itemBypass)
                            }
                        }
                    }
                }
            }
            ctx.init(config, retainSlices, mergedBypass)
            var totalLen = 0L
            for (item in list) {
                val itemLen =
                    if (canCopyCompleteRawSliceAtRoot(item, config)) {
                        rawCompleteSliceLength(item)
                    } else {
                        computeLength(ctx, item, false, 0)
                    }
                totalLen = addExactSize(totalLen, itemLen)
            }
            ctx.beginReplay()
            if (totalLen <= Int.MAX_VALUE.toLong()) {
                val out = ByteArray(totalLen.toInt())
                val outSeg = MemorySegment.ofArray(out)
                var pos = 0
                for (item in list) {
                    pos =
                        if (canCopyCompleteRawSliceAtRoot(item, config)) {
                            writeCompleteRawSliceToByteArray(item, out, outSeg, pos)
                        } else {
                            writeByteArray(ctx, item, false, out, outSeg, pos, 0)
                        }
                }
                if (pos != out.size) {
                    throw CborException("Encoded CBOR sequence length mismatch: expected ${out.size} bytes, wrote $pos")
                }
                return CborByteString.fromOwnedBuffer(LongByteBuffer.wrap(out), tag = tag)
            }
            val seg = Arena.ofAuto().allocate(totalLen)
            var pos = 0L
            for (item in list) {
                pos =
                    if (canCopyCompleteRawSliceAtRoot(item, config)) {
                        writeCompleteRawSliceToSegment(item, seg, pos)
                    } else {
                        writeSegment(ctx, item, false, seg, pos, 0)
                    }
            }
            if (pos != totalLen) {
                throw CborException("Encoded CBOR sequence length mismatch: expected $totalLen bytes, wrote $pos")
            }
            return CborByteString.fromOwnedBuffer(seg.asLongByteBuffer(), tag = tag)
        } finally {
            if (pooled) {
                ctx.resetAfterEncode()
            }
        }
    }

    private fun initContextForRoot(
        ctx: EncoderContext,
        root: CborDataItem,
        config: CborEncoderConfig,
    ) {
        val retainSlices = config.retainParsedSlices && config.canonicalMode == CanonicalMode.NONE
        val negZeroBypass =
            if (retainSlices &&
                (config.canonicalizeNegativeZero || config.canonicalizeNaN || !config.allowDuplicateMapKeys) &&
                !root.canEmitLockedRawSlice()
            ) {
                collectFloatNormalizationBypassMap(
                    root = root,
                    canonicalizeNegativeZero = config.canonicalizeNegativeZero,
                    canonicalizeNaN = config.canonicalizeNaN,
                    allowDuplicateMapKeys = config.allowDuplicateMapKeys,
                )
            } else {
                null
            }
        ctx.init(config, retainSlices, negZeroBypass)
    }

    private fun canCopyCompleteRawSliceAtRoot(
        item: CborDataItem,
        config: CborEncoderConfig,
    ): Boolean {
        if (!item.hasCompleteRawSlice()) return false
        if (item.resolveDroppedDuplicateSliceHazard()) return false
        if (item.isRawSliceLocked) return true
        if (config != CborEncoderConfig.DEFAULT) return false
        return !hasUnlockedDuplicateMapSliceHazard(item)
    }

    @JvmSynthetic
    internal fun hasUnlockedDuplicateMapSliceHazard(root: CborDataItem): Boolean {
        if (root.resolveDroppedDuplicateSliceHazard()) return true
        if (root.isRawSliceLocked) return false
        if (root is CborMap && !root.allowDuplicateKeys && root.hasDuplicateSliceHazard()) return true
        if (!subtreeMayHaveBypassTargetFast(root, false, false, checkDupMaps = true, depth = 0)) return false
        return collectFloatNormalizationBypassMap(root, false, false, allowDuplicateMapKeys = false) != null
    }

    private fun validateTargetBufferSpace(
        buffer: LongByteBuffer,
        exactLen: Long,
    ) {
        if (buffer.isReadOnly) {
            throw UnsupportedOperationException("LongByteBuffer is read-only")
        }
        buffer.validateCursorBounds()
        val pos = buffer.position
        val rem = buffer.remaining()
        if (rem < exactLen) {
            throw CborException(
                "LongByteBuffer overflow: attempted to write $exactLen byte(s) with $rem byte(s) remaining (position=$pos, limit=${buffer.limit})",
            )
        }
    }

    private fun ensureSegmentRoom(
        pos: Long,
        limitPos: Long,
        needed: Long,
    ) {
        if (needed < 0L || needed > limitPos - pos) {
            throw bufferOverflowException(pos, limitPos, needed)
        }
    }

    private fun bufferOverflowException(
        pos: Long,
        limitPos: Long,
        needed: Long,
    ): CborException =
        CborException(
            "LongByteBuffer overflow: attempted to write $needed byte(s) at position=$pos with ${limitPos - pos} byte(s) remaining (limit=$limitPos)",
        )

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
        writeCompleteRawSliceToByteArray(item, out, MemorySegment.ofArray(out), 0)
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
                writeCompleteRawSliceToByteArray(item, out, MemorySegment.ofArray(out), 0)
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
        dstSeg: MemorySegment,
        startPos: Int,
    ): Int {
        val pos = writeTagChainByteArray(null, item.tag, true, dst, dstSeg, startPos)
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

    private fun writeCompleteRawSliceToSegmentChecked(
        item: CborDataItem,
        dst: MemorySegment,
        startPos: Long,
        limitPos: Long,
    ): Long {
        val total = rawCompleteSliceLength(item)
        ensureSegmentRoom(startPos, limitPos, total)
        return writeCompleteRawSliceToSegment(item, dst, startPos)
    }

    // --- Linear O(N) bottom-up negative-zero / NaN slice-bypass pass ---

    private fun childMayHaveBypassTargetFast(
        child: CborDataItem,
        checkScalars: Boolean,
        canonicalizeNegativeZero: Boolean,
        canonicalizeNaN: Boolean,
        checkDupMaps: Boolean,
        nextDepth: Int,
    ): Boolean {
        if (child.hasDroppedDuplicateSliceHazard()) return true
        if (child.isRawSliceLocked) return false
        if (child is CborArray || child is CborMap) {
            return subtreeMayHaveBypassTargetFast(
                cur = child,
                canonicalizeNegativeZero = canonicalizeNegativeZero,
                canonicalizeNaN = canonicalizeNaN,
                checkDupMaps = checkDupMaps,
                depth = nextDepth,
            )
        }
        if (checkScalars && child is CborFloat) {
            return (canonicalizeNegativeZero && child.value.toRawBits() == Long.MIN_VALUE) ||
                (canonicalizeNaN && child.value.isNaN())
        }
        return false
    }

    private fun subtreeMayHaveBypassTargetFast(
        cur: CborDataItem,
        canonicalizeNegativeZero: Boolean,
        canonicalizeNaN: Boolean,
        checkDupMaps: Boolean,
        depth: Int,
    ): Boolean {
        if (cur.hasDroppedDuplicateSliceHazard()) return true
        if (cur.isRawSliceLocked) return false
        val anyFloatCheck = canonicalizeNegativeZero || canonicalizeNaN
        val checkScalars = anyFloatCheck && (depth > 0 || cur.hasRawWire)
        return when (cur) {
            is CborArray -> {
                if (cur.streamingFlowOrNull() != null) return false
                val lazy = cur.lazyStorageOrNull()
                if (lazy != null && !lazy.isMaterialized) {
                    return anyFloatCheck || lazy.mayContainDroppedDuplicates || (checkDupMaps && lazy.mayContainDuplicatePairs)
                }
                if (depth >= 4) return true
                val nextDepth = depth + 1
                val arr = cur.rawArrayOrNull()
                if (arr != null) {
                    for (i in 0 until arr.size) {
                        if (childMayHaveBypassTargetFast(
                                arr[i],
                                checkScalars,
                                canonicalizeNegativeZero,
                                canonicalizeNaN,
                                checkDupMaps,
                                nextDepth,
                            )
                        ) {
                            return true
                        }
                    }
                    return false
                }
                val list = cur.rawListOrNull() ?: return false
                for (i in 0 until list.size) {
                    if (childMayHaveBypassTargetFast(
                            list[i],
                            checkScalars,
                            canonicalizeNegativeZero,
                            canonicalizeNaN,
                            checkDupMaps,
                            nextDepth,
                        )
                    ) {
                        return true
                    }
                }
                false
            }
            is CborMap -> {
                if (cur.streamingFlowOrNull() != null) return false
                if (checkDupMaps && !cur.allowDuplicateKeys && cur.hasDuplicateSliceHazard()) {
                    if (depth > 0) return true
                }
                val lazy = cur.lazyStorageOrNull()
                if (lazy != null && !lazy.isMaterialized) {
                    return anyFloatCheck ||
                        lazy.mayContainDroppedDuplicates ||
                        (checkDupMaps && !cur.allowDuplicateKeys && lazy.mayContainDuplicatePairs)
                }
                if (depth >= 4) return true
                val nextDepth = depth + 1
                val pairs = cur.internalEntryPairs()
                if (pairs != null) {
                    for (i in 0 until pairs.size) {
                        val (k, v) = pairs[i]
                        if (childMayHaveBypassTargetFast(k, checkScalars, canonicalizeNegativeZero, canonicalizeNaN, checkDupMaps, nextDepth) ||
                            childMayHaveBypassTargetFast(v, checkScalars, canonicalizeNegativeZero, canonicalizeNaN, checkDupMaps, nextDepth)
                        ) {
                            return true
                        }
                    }
                    return false
                }
                val kvs = cur.flatKvsOrNull()
                if (kvs != null) {
                    for (i in 0 until kvs.size) {
                        if (childMayHaveBypassTargetFast(kvs[i], checkScalars, canonicalizeNegativeZero, canonicalizeNaN, checkDupMaps, nextDepth)) {
                            return true
                        }
                    }
                    return false
                }
                val map = cur.mapStorageOrNull() ?: return false
                for (entry in map.entries) {
                    if (childMayHaveBypassTargetFast(entry.key, checkScalars, canonicalizeNegativeZero, canonicalizeNaN, checkDupMaps, nextDepth) ||
                        childMayHaveBypassTargetFast(entry.value, checkScalars, canonicalizeNegativeZero, canonicalizeNaN, checkDupMaps, nextDepth)
                    ) {
                        return true
                    }
                }
                false
            }
            else -> false
        }
    }

    @JvmSynthetic
    internal fun collectFloatNormalizationBypassMap(
        root: CborDataItem,
        canonicalizeNegativeZero: Boolean,
        canonicalizeNaN: Boolean,
        allowDuplicateMapKeys: Boolean = true,
    ): IdentityHashMap<CborDataItem, Boolean>? {
        val checkDupMaps = !allowDuplicateMapKeys
        if ((!canonicalizeNegativeZero && !canonicalizeNaN && !checkDupMaps) ||
            (root.isRawSliceLocked && !root.hasDroppedDuplicateSliceHazard()) ||
            (root !is CborArray && root !is CborMap)
        ) {
            return null
        }
        val rootDirectHazard =
            root.hasDroppedDuplicateSliceHazard() ||
                (checkDupMaps && root is CborMap && !root.allowDuplicateKeys && root.hasDuplicateSliceHazard())
        if (!rootDirectHazard && !subtreeMayHaveBypassTargetFast(root, canonicalizeNegativeZero, canonicalizeNaN, checkDupMaps, depth = 0)) {
            return null
        }
        val onlyCheckDupMaps = !canonicalizeNegativeZero && !canonicalizeNaN
        val memo = IdentityHashMap<CborDataItem, Boolean>()
        val stack = ArrayDeque<NegZeroFrame>()
        var foundAnyBypassFloat = false
        val rootFrame = createNegZeroFrame(root)
        if (root.hasDroppedDuplicateSliceHazard() ||
            (checkDupMaps && root is CborMap && !root.allowDuplicateKeys && root.hasDuplicateSliceHazard())
        ) {
            rootFrame.hasNegZero = true
            foundAnyBypassFloat = true
        }
        stack.addLast(rootFrame)

        while (stack.isNotEmpty()) {
            val top = stack.last()
            val nextChild: CborDataItem? = nextNegZeroChild(top)
            if (nextChild == null) {
                stack.removeLast()
                memo[top.container] = top.hasNegZero
                if (top.hasNegZero && stack.isNotEmpty()) {
                    stack.last().hasNegZero = true
                }
                continue
            }
            if (nextChild.isRawSliceLocked && !nextChild.hasDroppedDuplicateSliceHazard()) continue
            when (nextChild) {
                is CborFloat -> {
                    if ((canonicalizeNegativeZero && nextChild.value.toRawBits() == Long.MIN_VALUE) ||
                        (canonicalizeNaN && nextChild.value.isNaN())
                    ) {
                        top.hasNegZero = true
                        foundAnyBypassFloat = true
                    }
                }
                is CborArray -> {
                    val cached = memo[nextChild]
                    if (cached != null) {
                        if (cached) top.hasNegZero = true
                    } else if (nextChild.streamingFlowOrNull() != null) {
                        memo[nextChild] = false
                    } else if (onlyCheckDupMaps) {
                        val lazy = nextChild.lazyStorageOrNull()
                        if (lazy != null && !lazy.isMaterialized && !lazy.mayContainDuplicatePairs && !lazy.mayContainDroppedDuplicates) {
                            memo[nextChild] = false
                        } else {
                            val childFrame = createNegZeroFrame(nextChild)
                            if (nextChild.hasDroppedDuplicateSliceHazard()) {
                                childFrame.hasNegZero = true
                                foundAnyBypassFloat = true
                            }
                            stack.addLast(childFrame)
                        }
                    } else {
                        val childFrame = createNegZeroFrame(nextChild)
                        if (nextChild.hasDroppedDuplicateSliceHazard()) {
                            childFrame.hasNegZero = true
                            foundAnyBypassFloat = true
                        }
                        stack.addLast(childFrame)
                    }
                }
                is CborMap -> {
                    val cached = memo[nextChild]
                    if (cached != null) {
                        if (cached) top.hasNegZero = true
                    } else if (nextChild.streamingFlowOrNull() != null) {
                        memo[nextChild] = false
                    } else if (onlyCheckDupMaps) {
                        val lazy = nextChild.lazyStorageOrNull()
                        if (lazy != null &&
                            !lazy.isMaterialized &&
                            !lazy.mayContainDroppedDuplicates &&
                            (nextChild.allowDuplicateKeys || !lazy.mayContainDuplicatePairs)
                        ) {
                            memo[nextChild] = false
                        } else {
                            val childFrame = createNegZeroFrame(nextChild)
                            if (nextChild.hasDroppedDuplicateSliceHazard() ||
                                (!nextChild.allowDuplicateKeys && nextChild.hasDuplicateSliceHazard())
                            ) {
                                childFrame.hasNegZero = true
                                foundAnyBypassFloat = true
                            }
                            stack.addLast(childFrame)
                        }
                    } else {
                        val childFrame = createNegZeroFrame(nextChild)
                        if (nextChild.hasDroppedDuplicateSliceHazard() ||
                            (checkDupMaps && !nextChild.allowDuplicateKeys && nextChild.hasDuplicateSliceHazard())
                        ) {
                            childFrame.hasNegZero = true
                            foundAnyBypassFloat = true
                        }
                        stack.addLast(childFrame)
                    }
                }
                else -> {}
            }
        }
        return if (foundAnyBypassFloat) memo else null
    }

    private fun nextNegZeroChild(top: NegZeroFrame): CborDataItem? {
        if (top.pendingValue != null) {
            val v = top.pendingValue
            top.pendingValue = null
            return v
        }
        if (top.arrayArr != null) {
            return if (top.index < top.arrayArr.size) top.arrayArr[top.index++] else null
        }
        if (top.arrayList != null) {
            return if (top.index < top.arrayList.size) top.arrayList[top.index++] else null
        }
        if (top.mapPairs != null) {
            if (top.index < top.mapPairs.size) {
                val pair = top.mapPairs[top.index++]
                top.pendingValue = pair.second
                return pair.first
            }
            return null
        }
        if (top.flatKvs != null) {
            if (top.index < top.flatKvs.size) {
                val k = top.flatKvs[top.index]
                top.pendingValue = top.flatKvs[top.index + 1]
                top.index += 2
                return k
            }
            return null
        }
        val iter = top.mapIter!!
        return if (iter.hasNext()) {
            val entry = iter.next()
            top.pendingValue = entry.value
            entry.key
        } else {
            null
        }
    }

    private fun createNegZeroFrame(container: CborDataItem): NegZeroFrame =
        when (container) {
            is CborArray -> {
                if (container.streamingFlowOrNull() != null) {
                    NegZeroFrame(container = container, mapPairs = emptyList())
                } else {
                    container.ensureMaterializedForRead()
                    val arr = container.rawArrayOrNull()
                    if (arr != null) {
                        NegZeroFrame(container = container, arrayArr = arr)
                    } else {
                        NegZeroFrame(container = container, arrayList = container.rawListOrNull()!!)
                    }
                }
            }
            is CborMap -> {
                if (container.streamingFlowOrNull() != null) {
                    NegZeroFrame(container = container, mapPairs = emptyList())
                } else {
                    val pairs = container.internalEntryPairs()
                    if (pairs != null) {
                        NegZeroFrame(container = container, mapPairs = pairs)
                    } else {
                        container.ensureMaterializedForRead()
                        val kvs = container.flatKvsOrNull()
                        if (kvs != null) {
                            NegZeroFrame(container = container, flatKvs = kvs)
                        } else {
                            NegZeroFrame(container = container, mapIter = container.mapStorageOrNull()!!.entries.iterator())
                        }
                    }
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
        allowDuplicateMapKeys: Boolean = true,
    ): Boolean {
        if (item.resolveDroppedDuplicateSliceHazard()) return true
        if (!canonicalizeNegativeZero && !canonicalizeNaN && allowDuplicateMapKeys) return false
        if (item is CborFloat) {
            return (canonicalizeNegativeZero && item.value.toRawBits() == Long.MIN_VALUE) ||
                (canonicalizeNaN && item.value.isNaN())
        }
        if (!allowDuplicateMapKeys &&
            item is CborMap &&
            !item.isRawSliceLocked &&
            !item.allowDuplicateKeys &&
            item.hasDuplicateSliceHazard()
        ) {
            return true
        }
        return bypassMap != null && bypassMap[item] == java.lang.Boolean.TRUE
    }

    // --- Pass 1: Exact 64-bit Wire Length + Memoization Tape Recording ---

    private fun computeLength(
        ctx: EncoderContext,
        cur: CborDataItem,
        curInMapKey: Boolean,
        depth: Int,
    ): Long {
        if (cur.hasRawWire || cur.tag != null) {
            return computeLengthSlicedOrTagged(ctx, cur, curInMapKey, depth)
        }
        return when (cur) {
            is CborInteger -> headerSizeLong(cur.ulongValue)
            is CborByteString -> computeByteStringBodyLength(ctx, cur, ctx.config, ctx.retainSlices)
            is CborTextString -> computeTextStringBodyLength(ctx, cur, ctx.config, ctx.retainSlices)
            is CborArray ->
                if (depth >= MAX_RECURSION_DEPTH) {
                    computeContainerBodyLengthIterative(ctx, cur, curInMapKey)
                } else {
                    computeArrayBodyLength(ctx, cur, curInMapKey, depth)
                }
            is CborMap ->
                if (depth >= MAX_RECURSION_DEPTH) {
                    computeContainerBodyLengthIterative(ctx, cur, curInMapKey)
                } else {
                    computeMapBodyLength(ctx, cur, curInMapKey, depth)
                }
            is CborSimpleValue -> computeSimpleValueBodyLength(cur)
            is CborFloat -> computeFloatBodyLength(ctx, cur, curInMapKey, ctx.config)
        }
    }

    private fun computeLengthSlicedOrTagged(
        ctx: EncoderContext,
        cur: CborDataItem,
        curInMapKey: Boolean,
        depth: Int,
    ): Long {
        if (cur.canEmitLockedRawSlice() && cur.hasCompleteRawSlice()) {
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
                    config.allowDuplicateMapKeys,
                )
        if (retainSlices && !bypassZero && cur.hasCompleteRawSlice()) {
            return rawCompleteSliceLength(cur)
        }

        if (config.normalizeBignums && cur.tag != null) {
            CborBignum.validateNormalizableTagChain(cur)
            if (
                cur is CborByteString &&
                !(cur.chunked && cur.preserveChunkedFraming) &&
                (cur.tag.ulongValue == 2uL || cur.tag.ulongValue == 3uL)
            ) {
                return computeNormalizedBignumLength(ctx, cur, cur.tag, retainSlices)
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
                is CborByteString -> computeByteStringBodyLength(ctx, cur, config, retainSlices)
                is CborTextString -> computeTextStringBodyLength(ctx, cur, config, retainSlices)
                is CborArray -> computeArrayBodyLength(ctx, cur, curInMapKey, depth)
                is CborMap -> computeMapBodyLength(ctx, cur, curInMapKey, depth)
                is CborSimpleValue -> computeSimpleValueBodyLength(cur)
                is CborFloat -> computeFloatBodyLength(ctx, cur, curInMapKey, config)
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
                    containerHeaderSizeLong(arr.size.toULong(), cur.headerWidthIndicator, ctx.retainSlices)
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
                containerHeaderSizeLong(elements.size.toULong(), cur.headerWidthIndicator, ctx.retainSlices)
            }
        if (elements is ArrayList<CborDataItem>) {
            for (i in 0 until elements.size) {
                total = addExactSize(total, computeLength(ctx, elements[i], curInMapKey, depth + 1))
            }
        } else {
            for (i in 0 until elements.size) {
                total = addExactSize(total, computeLength(ctx, elements[i], curInMapKey, depth + 1))
            }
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
            val allowDuplicates = cur.allowsDuplicateKeysUnder(config)
            if (rawPairs != null) {
                if (!allowDuplicates) {
                    validatePlainMapPairUniqueKeys(
                        rawPairs,
                        config.normalizeBignums,
                        config.canonicalizeNaN,
                        ctx.acquireSeenKeys(rawPairs.size),
                    )
                }
                var total = if (cur.chunked && !config.definiteLengthsOnly) 2L else containerHeaderSizeLong(rawPairs.size.toULong(), cur.headerWidthIndicator, ctx.retainSlices)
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
                val count = kvs.size ushr 1
                if (!allowDuplicates) {
                    validatePlainCborMapUniqueKeysFlat(
                        cur,
                        kvs,
                        config.normalizeBignums,
                        config.canonicalizeNaN,
                        ctx.acquireSeenKeys(count),
                    )
                }
                var total = if (cur.chunked && !config.definiteLengthsOnly) 2L else containerHeaderSizeLong(count.toULong(), cur.headerWidthIndicator, ctx.retainSlices)
                var i = 0
                while (i < kvs.size) {
                    total = addExactSize(total, computeLength(ctx, kvs[i], true, depth + 1))
                    total = addExactSize(total, computeLength(ctx, kvs[i + 1], curInMapKey, depth + 1))
                    i += 2
                }
                return total
            }
            val entries = cur.mapStorageOrNull()!!
            if (!allowDuplicates) {
                validatePlainCborMapUniqueKeys(
                    cur,
                    entries,
                    config.normalizeBignums,
                    config.canonicalizeNaN,
                    ctx.acquireSeenKeys(entries.size),
                )
            }
            var total = if (cur.chunked && !config.definiteLengthsOnly) 2L else containerHeaderSizeLong(entries.size.toULong(), cur.headerWidthIndicator, ctx.retainSlices)
            if (entries is CanonicalMap) {
                val snapKeys = entries.cleanSnapshotKeysOrNull()
                val snapVals = entries.cleanSnapshotValuesOrNull()
                if (snapKeys != null && snapVals != null) {
                    val n = entries.size
                    for (i in 0 until n) {
                        total = addExactSize(total, computeLength(ctx, snapKeys[i]!!, true, depth + 1))
                        total = addExactSize(total, computeLength(ctx, snapVals[i]!!, curInMapKey, depth + 1))
                    }
                    return total
                }
            }
            for ((k, v) in entries) {
                total = addExactSize(total, computeLength(ctx, k, true, depth + 1))
                total = addExactSize(total, computeLength(ctx, v, curInMapKey, depth + 1))
            }
            return total
        }

        val flatKvs =
            if (rawPairs == null) {
                cur.ensureMaterializedForRead()
                cur.flatKvsOrNull()
            } else {
                null
            }
        val entriesMap = if (rawPairs == null && flatKvs == null) cur.mapStorageOrNull() else null
        val count = rawPairs?.size ?: if (flatKvs != null) flatKvs.size ushr 1 else entriesMap!!.size
        if (count == 0) return 1L
        if (count == 1) {
            val k: CborDataItem
            val v: CborDataItem
            if (rawPairs != null) {
                val p = rawPairs[0]
                k = p.first
                v = p.second
            } else if (flatKvs != null) {
                k = flatKvs[0]
                v = flatKvs[1]
            } else if (entriesMap is CanonicalMap && entriesMap.hasCleanSnapshot()) {
                k = entriesMap.cleanSnapshotKeysOrNull()!![0]!!
                v = entriesMap.cleanSnapshotValuesOrNull()!![0]!!
            } else {
                val e = entriesMap!!.entries.iterator().next()
                k = e.key
                v = e.value
            }
            val kLen = computeLength(ctx, k, true, depth + 1)
            val vLen = computeLength(ctx, v, curInMapKey, depth + 1)
            return addExactSize(1L, addExactSize(kLen, vLen))
        }

        if (entriesMap != null && CanonicalKeyCompare.canStreamCanonicalMapDirectly(cur, entriesMap, config)) {
            var total = headerSizeLong(count.toULong())
            if (entriesMap is CanonicalMap) {
                val snapKeys = entriesMap.cleanSnapshotKeysOrNull()
                val snapVals = entriesMap.cleanSnapshotValuesOrNull()
                if (snapKeys != null && snapVals != null) {
                    for (i in 0 until count) {
                        total = addExactSize(total, computeLength(ctx, snapKeys[i]!!, true, depth + 1))
                        total = addExactSize(total, computeLength(ctx, snapVals[i]!!, curInMapKey, depth + 1))
                    }
                    return total
                }
            }
            for ((k, v) in entriesMap) {
                total = addExactSize(total, computeLength(ctx, k, true, depth + 1))
                total = addExactSize(total, computeLength(ctx, v, curInMapKey, depth + 1))
            }
            return total
        }

        if (!curInMapKey && flatKvs == null && count <= 1024) {
            val scratch = ctx.acquireScratch()
            if (scratch.byteWatermark <= 32768 && scratch.slotWatermark <= MAX_POOLED_SCRATCH_SLOTS - count) {
                val metaIdx = ctx.allocMapMeta(1)
                val baseSlot = scratch.slotWatermark
                prepareCanonicalMapInScratch(
                    ctx = ctx,
                    cur = cur,
                    rawPairs = rawPairs,
                    flatKvs = null,
                    entriesMap = entriesMap,
                    count = count,
                    scratch = scratch,
                    baseSlot = baseSlot,
                    depth = depth,
                    metaBase = -1,
                    hasSubtreeState = false,
                )
                ctx.mapMeta[metaIdx] = Long.MIN_VALUE or (baseSlot.toLong() shl 32) or count.toLong()
                var total = headerSizeLong(count.toULong())
                val preserveOrder = cur.preserveEntryOrder
                for (j in 0 until count) {
                    val slot = if (preserveOrder) baseSlot + j else scratch.order[baseSlot + j]
                    val kLen = (scratch.ends[slot] - scratch.starts[slot]).toLong()
                    val vLen = computeLength(ctx, scratch.values[slot]!!, false, depth + 1)
                    total = addExactSize(total, addExactSize(kLen, vLen))
                }
                return total
            }
        }

        val metaBase = ctx.allocMapMeta(1 + count * 3)
        var total = headerSizeLong(count.toULong())
        if (rawPairs != null) {
            for (i in 0 until count) {
                val pair = rawPairs[i]
                val entryMeta = metaBase + 1 + i * 3
                ctx.mapMeta[entryMeta + 1] = ctx.packCursors()
                val kLen = computeLength(ctx, pair.first, true, depth + 1)
                ctx.mapMeta[entryMeta] = kLen
                ctx.mapMeta[entryMeta + 2] = ctx.packCursors()
                val vLen = computeLength(ctx, pair.second, curInMapKey, depth + 1)
                total = addExactSize(total, addExactSize(kLen, vLen))
            }
        } else if (flatKvs != null) {
            for (i in 0 until count) {
                val kvIdx = i shl 1
                val entryMeta = metaBase + 1 + i * 3
                ctx.mapMeta[entryMeta + 1] = ctx.packCursors()
                val kLen = computeLength(ctx, flatKvs[kvIdx], true, depth + 1)
                ctx.mapMeta[entryMeta] = kLen
                ctx.mapMeta[entryMeta + 2] = ctx.packCursors()
                val vLen = computeLength(ctx, flatKvs[kvIdx + 1], curInMapKey, depth + 1)
                total = addExactSize(total, addExactSize(kLen, vLen))
            }
        } else if (count <= 256) {
            val kvBase = ctx.captureMapEntries(entriesMap!!, count)
            try {
                val kvs = ctx.kvStack
                for (i in 0 until count) {
                    val kvIdx = kvBase + (i shl 1)
                    val entryMeta = metaBase + 1 + i * 3
                    ctx.mapMeta[entryMeta + 1] = ctx.packCursors()
                    val kLen = computeLength(ctx, kvs[kvIdx]!!, true, depth + 1)
                    ctx.mapMeta[entryMeta] = kLen
                    ctx.mapMeta[entryMeta + 2] = ctx.packCursors()
                    val vLen = computeLength(ctx, kvs[kvIdx + 1]!!, curInMapKey, depth + 1)
                    total = addExactSize(total, addExactSize(kLen, vLen))
                }
            } finally {
                ctx.releaseMapEntries(kvBase)
            }
        } else {
            var i = 0
            for ((k, v) in entriesMap!!) {
                val entryMeta = metaBase + 1 + i * 3
                ctx.mapMeta[entryMeta + 1] = ctx.packCursors()
                val kLen = computeLength(ctx, k, true, depth + 1)
                ctx.mapMeta[entryMeta] = kLen
                ctx.mapMeta[entryMeta + 2] = ctx.packCursors()
                val vLen = computeLength(ctx, v, curInMapKey, depth + 1)
                total = addExactSize(total, addExactSize(kLen, vLen))
                i++
            }
        }
        ctx.mapMeta[metaBase] = ctx.packCursors()
        return total
    }

    // --- Iterative Length Pass (depth >= MAX_RECURSION_DEPTH, Flat Parallel-Array Stack) ---

    private fun computeContainerBodyLengthIterative(
        ctx: EncoderContext,
        rootContainer: CborDataItem,
        rootInMapKey: Boolean,
    ): Long {
        val baseIterTop = ctx.iterTop
        try {
            var total = enqueueContainerForLength(ctx, rootContainer, rootInMapKey)
            while (ctx.iterTop > baseIterTop) {
                val top = ctx.iterTop - 1
                val kind = ctx.iterKind[top]
                val idx = ctx.iterIdx[top]
                val count = ctx.iterCount[top]
                val extra = ctx.iterExtra[top]
                val obj1 = ctx.iterObj1[top]
                val obj2 = ctx.iterObj2[top]
                ctx.objClearAndPop(top)
                total = stepIterativeLength(ctx, kind, idx, count, extra, obj1, obj2, total)
            }
            return total
        } finally {
            if (ctx.iterTop > baseIterTop) {
                ctx.unwindIterTo(baseIterTop)
            }
        }
    }

    private fun EncoderContext.objClearAndPop(top: Int) {
        iterObj1[top] = null
        iterObj2[top] = null
        iterTop = top
    }

    @Suppress("UNCHECKED_CAST")
    private fun stepIterativeLength(
        ctx: EncoderContext,
        kind: Int,
        idx: Int,
        count: Int,
        extra: Long,
        obj1: Any?,
        obj2: Any?,
        currentTotal: Long,
    ): Long {
        var total = currentTotal
        when (kind) {
            ITER_ARRAY_ARR -> {
                val arr = obj1 as Array<CborDataItem>
                if (idx + 1 < count) {
                    ctx.pushIter(ITER_ARRAY_ARR, idx + 1, count, extra, arr, null)
                }
                ctx.pushIter(ITER_ITEM, extra.toInt(), 0, 0L, arr[idx], null)
            }
            ITER_ARRAY_LIST -> {
                val list = obj1 as List<CborDataItem>
                if (idx + 1 < count) {
                    ctx.pushIter(ITER_ARRAY_LIST, idx + 1, count, extra, list, null)
                }
                ctx.pushIter(ITER_ITEM, extra.toInt(), 0, 0L, list[idx], null)
            }
            ITER_MAP_PAIRS -> {
                val pairs = obj1 as List<Pair<CborDataItem, CborDataItem>>
                val pair = pairs[idx]
                if (idx + 1 < count) {
                    ctx.pushIter(ITER_MAP_PAIRS, idx + 1, count, extra, pairs, null)
                }
                ctx.pushIter(ITER_ITEM, extra.toInt(), 0, 0L, pair.second, null)
                ctx.pushIter(ITER_ITEM, 1, 0, 0L, pair.first, null)
            }
            ITER_MAP_FLAT -> {
                val kvs = obj1 as Array<CborDataItem>
                val kvIdx = idx shl 1
                if (idx + 1 < count) {
                    ctx.pushIter(ITER_MAP_FLAT, idx + 1, count, extra, kvs, null)
                }
                ctx.pushIter(ITER_ITEM, extra.toInt(), 0, 0L, kvs[kvIdx + 1], null)
                ctx.pushIter(ITER_ITEM, 1, 0, 0L, kvs[kvIdx], null)
            }
            ITER_MAP_KV -> {
                ctx.pushIter(ITER_ITEM, idx, 0, 0L, obj2 as CborDataItem, null)
                ctx.pushIter(ITER_ITEM, 1, 0, 0L, obj1 as CborDataItem, null)
            }
            ITER_MAP_ITER -> {
                val iter = obj1 as Iterator<Map.Entry<CborDataItem, CborDataItem>>
                if (iter.hasNext()) {
                    val entry = iter.next()
                    if (iter.hasNext()) {
                        ctx.pushIter(ITER_MAP_ITER, idx, 0, 0L, iter, null)
                    }
                    ctx.pushIter(ITER_ITEM, idx, 0, 0L, entry.value, null)
                    ctx.pushIter(ITER_ITEM, 1, 0, 0L, entry.key, null)
                }
            }
            ITER_CANON_LEN_NEXT -> {
                val totalEntries = ctx.mapMeta[count].toInt()
                if (idx == totalEntries) {
                    ctx.mapMeta[count] = ctx.packCursors()
                } else {
                    val k: CborDataItem
                    val v: CborDataItem
                    when (obj1) {
                        is List<*> -> {
                            val pair = (obj1 as List<Pair<CborDataItem, CborDataItem>>)[idx]
                            k = pair.first
                            v = pair.second
                        }
                        is Array<*> -> {
                            val kvs = obj1 as Array<CborDataItem>
                            val kvIdx = idx shl 1
                            k = kvs[kvIdx]
                            v = kvs[kvIdx + 1]
                        }
                        else -> {
                            val entry = (obj1 as Iterator<Map.Entry<CborDataItem, CborDataItem>>).next()
                            k = entry.key
                            v = entry.value
                        }
                    }
                    val entryMeta = count + 1 + idx * 3
                    ctx.mapMeta[entryMeta + 1] = ctx.packCursors()
                    val packedIdx = if (extra != 0L) idx or Int.MIN_VALUE else idx
                    ctx.pushIter(ITER_CANON_LEN_AFTER_KEY, packedIdx, count, total, obj1, v)
                    ctx.pushIter(ITER_ITEM, 1, 0, 0L, k, null)
                }
            }
            ITER_CANON_LEN_AFTER_KEY -> {
                val inMapKey = idx < 0
                val entryIdx = idx and Int.MAX_VALUE
                val kLen = total - extra
                val entryMeta = count + 1 + entryIdx * 3
                ctx.mapMeta[entryMeta] = kLen
                ctx.mapMeta[entryMeta + 2] = ctx.packCursors()
                ctx.pushIter(ITER_CANON_LEN_NEXT, entryIdx + 1, count, if (inMapKey) 1L else 0L, obj1, null)
                ctx.pushIter(ITER_ITEM, if (inMapKey) 1 else 0, 0, 0L, obj2 as CborDataItem, null)
            }
            ITER_CANON_LEN_KV -> {
                val entryIdx = idx and Int.MAX_VALUE
                val entryMeta = count + 1 + entryIdx * 3
                ctx.mapMeta[entryMeta + 1] = ctx.packCursors()
                ctx.pushIter(ITER_CANON_LEN_AFTER_KV_KEY, idx, count, total, obj2, null)
                ctx.pushIter(ITER_ITEM, 1, 0, 0L, obj1 as CborDataItem, null)
            }
            ITER_CANON_LEN_AFTER_KV_KEY -> {
                val inMapKey = idx < 0
                val entryIdx = idx and Int.MAX_VALUE
                val entryMeta = count + 1 + entryIdx * 3
                ctx.mapMeta[entryMeta] = total - extra
                ctx.mapMeta[entryMeta + 2] = ctx.packCursors()
                ctx.pushIter(ITER_ITEM, if (inMapKey) 1 else 0, 0, 0L, obj1 as CborDataItem, null)
            }
            ITER_CANON_LEN_END -> {
                ctx.mapMeta[count] = ctx.packCursors()
            }
            ITER_ITEM -> {
                total = addExactSize(total, measureIterativeItem(ctx, obj1 as CborDataItem, idx != 0))
            }
        }
        return total
    }

    private fun measureIterativeItem(
        ctx: EncoderContext,
        cur: CborDataItem,
        curInMapKey: Boolean,
    ): Long {
        if (cur.canEmitLockedRawSlice() && cur.hasCompleteRawSlice()) {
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
                    config.allowDuplicateMapKeys,
                )
        if (retainSlices && !bypassZero && cur.hasCompleteRawSlice()) {
            return rawCompleteSliceLength(cur)
        }
        if (config.normalizeBignums && cur.tag != null) {
            CborBignum.validateNormalizableTagChain(cur)
            if (
                cur is CborByteString &&
                !(cur.chunked && cur.preserveChunkedFraming) &&
                (cur.tag.ulongValue == 2uL || cur.tag.ulongValue == 3uL)
            ) {
                return computeNormalizedBignumLength(ctx, cur, cur.tag, retainSlices)
            }
        }
        val tagLen = computeTagChainLength(cur.tag, retainSlices)
        val bodyLenRaw = if (retainSlices && !bypassZero) cur.rawByteSizeOrNull() else null
        if (bodyLenRaw != null) {
            return addExactSize(tagLen, bodyLenRaw)
        }
        val bodyLen =
            when (cur) {
                is CborInteger -> headerSizeLong(cur.ulongValue)
                is CborByteString -> computeByteStringBodyLength(ctx, cur, config, retainSlices)
                is CborTextString -> computeTextStringBodyLength(ctx, cur, config, retainSlices)
                is CborSimpleValue -> computeSimpleValueBodyLength(cur)
                is CborFloat -> computeFloatBodyLength(ctx, cur, curInMapKey, config)
                is CborArray, is CborMap -> enqueueContainerForLength(ctx, cur, curInMapKey)
            }
        return addExactSize(tagLen, bodyLen)
    }

    private fun enqueueContainerForLength(
        ctx: EncoderContext,
        cur: CborDataItem,
        curInMapKey: Boolean,
    ): Long {
        val config = ctx.config
        val inKeyLong = if (curInMapKey) 1L else 0L
        return when (cur) {
            is CborArray -> {
                cur.ensureMaterializedForRead()
                val arr = cur.rawArrayOrNull()
                if (arr != null) {
                    if (arr.isNotEmpty()) {
                        ctx.pushIter(ITER_ARRAY_ARR, 0, arr.size, inKeyLong, arr, null)
                    }
                    if (cur.chunked && (!config.definiteLengthsOnly || cur.preserveIndefiniteFraming)) {
                        2L
                    } else {
                        containerHeaderSizeLong(arr.size.toULong(), cur.headerWidthIndicator, ctx.retainSlices)
                    }
                } else {
                    val elements = cur.rawListOrNull()!!
                    if (elements.isNotEmpty()) {
                        ctx.pushIter(ITER_ARRAY_LIST, 0, elements.size, inKeyLong, elements, null)
                    }
                    if (cur.chunked && (!config.definiteLengthsOnly || cur.preserveIndefiniteFraming)) {
                        2L
                    } else {
                        containerHeaderSizeLong(elements.size.toULong(), cur.headerWidthIndicator, ctx.retainSlices)
                    }
                }
            }
            is CborMap -> enqueueMapForLength(ctx, cur, curInMapKey)
            else -> error("Expected CborArray or CborMap")
        }
    }

    private fun enqueueMapForLength(
        ctx: EncoderContext,
        cur: CborMap,
        curInMapKey: Boolean,
    ): Long {
        val config = ctx.config
        val inKeyInt = if (curInMapKey) 1 else 0
        val inKeyLong = if (curInMapKey) 1L else 0L
        val rawPairs = cur.materializeStreamingPairsForEncoding()
        if (config.canonicalMode == CanonicalMode.NONE) {
            val indefinite = cur.chunked && !config.definiteLengthsOnly
            val allowDuplicates = cur.allowsDuplicateKeysUnder(config)
            if (rawPairs != null) {
                if (!allowDuplicates) {
                    validatePlainMapPairUniqueKeys(
                        rawPairs,
                        config.normalizeBignums,
                        config.canonicalizeNaN,
                        ctx.acquireSeenKeys(rawPairs.size),
                    )
                }
                if (rawPairs.isNotEmpty()) {
                    ctx.pushIter(ITER_MAP_PAIRS, 0, rawPairs.size, inKeyLong, rawPairs, null)
                }
                return if (indefinite) 2L else containerHeaderSizeLong(rawPairs.size.toULong(), cur.headerWidthIndicator, ctx.retainSlices)
            }
            cur.ensureMaterializedForRead()
            val kvs = cur.flatKvsOrNull()
            if (kvs != null) {
                val count = kvs.size ushr 1
                if (!allowDuplicates) {
                    validatePlainCborMapUniqueKeysFlat(
                        cur,
                        kvs,
                        config.normalizeBignums,
                        config.canonicalizeNaN,
                        ctx.acquireSeenKeys(count),
                    )
                }
                if (count > 0) {
                    ctx.pushIter(ITER_MAP_FLAT, 0, count, inKeyLong, kvs, null)
                }
                return if (indefinite) 2L else containerHeaderSizeLong(count.toULong(), cur.headerWidthIndicator, ctx.retainSlices)
            }
            val entries = cur.mapStorageOrNull()!!
            if (!allowDuplicates) {
                validatePlainCborMapUniqueKeys(
                    cur,
                    entries,
                    config.normalizeBignums,
                    config.canonicalizeNaN,
                    ctx.acquireSeenKeys(entries.size),
                )
            }
            pushPlainMapEntriesToStack(ctx, entries, inKeyInt)
            return if (indefinite) 2L else containerHeaderSizeLong(entries.size.toULong(), cur.headerWidthIndicator, ctx.retainSlices)
        }

        val flatKvs =
            if (rawPairs == null) {
                cur.ensureMaterializedForRead()
                cur.flatKvsOrNull()
            } else {
                null
            }
        val entriesMap = if (rawPairs == null && flatKvs == null) cur.mapStorageOrNull() else null
        val count = rawPairs?.size ?: if (flatKvs != null) flatKvs.size ushr 1 else entriesMap!!.size
        if (count == 0) return 1L
        if (count == 1) {
            pushSingleMapEntryToStack(ctx, rawPairs, flatKvs, entriesMap, inKeyInt)
            return 1L
        }
        if (entriesMap != null && CanonicalKeyCompare.canStreamCanonicalMapDirectly(cur, entriesMap, config)) {
            pushPlainMapEntriesToStack(ctx, entriesMap, inKeyInt)
            return headerSizeLong(count.toULong())
        }
        if (!curInMapKey && flatKvs == null && count <= 1024) {
            val scratch = ctx.acquireScratch()
            if (scratch.byteWatermark <= 32768 && scratch.slotWatermark <= MAX_POOLED_SCRATCH_SLOTS - count) {
                val metaIdx = ctx.allocMapMeta(1)
                val baseSlot = scratch.slotWatermark
                prepareCanonicalMapInScratch(
                    ctx = ctx,
                    cur = cur,
                    rawPairs = rawPairs,
                    flatKvs = null,
                    entriesMap = entriesMap,
                    count = count,
                    scratch = scratch,
                    baseSlot = baseSlot,
                    depth = MAX_RECURSION_DEPTH,
                    metaBase = -1,
                    hasSubtreeState = false,
                )
                ctx.mapMeta[metaIdx] = Long.MIN_VALUE or (baseSlot.toLong() shl 32) or count.toLong()
                var keyTotal = headerSizeLong(count.toULong())
                val preserveOrder = cur.preserveEntryOrder
                val starts = scratch.starts
                val ends = scratch.ends
                val order = scratch.order
                val vals = scratch.values
                for (j in 0 until count) {
                    val slot = if (preserveOrder) baseSlot + j else order[baseSlot + j]
                    keyTotal = addExactSize(keyTotal, (ends[slot] - starts[slot]).toLong())
                }
                for (j in count - 1 downTo 0) {
                    val slot = if (preserveOrder) baseSlot + j else order[baseSlot + j]
                    ctx.pushIter(ITER_ITEM, 0, 0, 0L, vals[slot]!!, null)
                }
                return keyTotal
            }
        }
        val metaBase = ctx.allocMapMeta(1 + count * 3)
        if (entriesMap != null && count <= MAP_ITER_UNROLL_LIMIT) {
            ctx.pushIter(ITER_CANON_LEN_END, 0, metaBase, 0L, null, null)
            val kvBase = ctx.captureMapEntries(entriesMap, count)
            try {
                val kvs = ctx.kvStack
                for (i in count - 1 downTo 0) {
                    val kvIdx = kvBase + (i shl 1)
                    val packedIdx = if (curInMapKey) i or Int.MIN_VALUE else i
                    ctx.pushIter(ITER_CANON_LEN_KV, packedIdx, metaBase, 0L, kvs[kvIdx], kvs[kvIdx + 1])
                }
            } finally {
                ctx.releaseMapEntries(kvBase)
            }
            return headerSizeLong(count.toULong())
        }
        ctx.mapMeta[metaBase] = count.toLong()
        val source: Any = rawPairs ?: flatKvs ?: entriesMap!!.entries.iterator()
        ctx.pushIter(ITER_CANON_LEN_NEXT, 0, metaBase, inKeyLong, source, null)
        return headerSizeLong(count.toULong())
    }

    private fun pushSingleMapEntryToStack(
        ctx: EncoderContext,
        rawPairs: List<Pair<CborDataItem, CborDataItem>>?,
        flatKvs: Array<CborDataItem>?,
        entriesMap: Map<CborDataItem, CborDataItem>?,
        inKeyInt: Int,
    ) {
        if (rawPairs != null) {
            val pair = rawPairs[0]
            ctx.pushIter(ITER_ITEM, inKeyInt, 0, 0L, pair.second, null)
            ctx.pushIter(ITER_ITEM, 1, 0, 0L, pair.first, null)
        } else if (flatKvs != null) {
            ctx.pushIter(ITER_ITEM, inKeyInt, 0, 0L, flatKvs[1], null)
            ctx.pushIter(ITER_ITEM, 1, 0, 0L, flatKvs[0], null)
        } else if (entriesMap is CanonicalMap && entriesMap.hasCleanSnapshot()) {
            ctx.pushIter(ITER_ITEM, inKeyInt, 0, 0L, entriesMap.cleanSnapshotValuesOrNull()!![0]!!, null)
            ctx.pushIter(ITER_ITEM, 1, 0, 0L, entriesMap.cleanSnapshotKeysOrNull()!![0]!!, null)
        } else {
            val entry = entriesMap!!.entries.iterator().next()
            ctx.pushIter(ITER_ITEM, inKeyInt, 0, 0L, entry.value, null)
            ctx.pushIter(ITER_ITEM, 1, 0, 0L, entry.key, null)
        }
    }

    private fun pushPlainMapEntriesToStack(
        ctx: EncoderContext,
        entries: Map<CborDataItem, CborDataItem>,
        inKeyInt: Int,
    ) {
        val sz = entries.size
        if (sz == 0) return
        if (sz <= MAP_ITER_UNROLL_LIMIT) {
            if (entries is CanonicalMap) {
                val snapKeys = entries.cleanSnapshotKeysOrNull()
                val snapVals = entries.cleanSnapshotValuesOrNull()
                if (snapKeys != null && snapVals != null) {
                    for (i in sz - 1 downTo 0) {
                        ctx.pushIter(ITER_MAP_KV, inKeyInt, 0, 0L, snapKeys[i]!!, snapVals[i]!!)
                    }
                    return
                }
            }
            val base = ctx.iterTop
            for ((k, v) in entries) {
                ctx.pushIter(ITER_MAP_KV, inKeyInt, 0, 0L, k, v)
            }
            var lo = base
            var hi = ctx.iterTop - 1
            while (lo < hi) {
                val tk = ctx.iterObj1[lo]
                val tv = ctx.iterObj2[lo]
                ctx.iterObj1[lo] = ctx.iterObj1[hi]
                ctx.iterObj2[lo] = ctx.iterObj2[hi]
                ctx.iterObj1[hi] = tk
                ctx.iterObj2[hi] = tv
                lo++
                hi--
            }
            return
        }
        ctx.pushIter(ITER_MAP_ITER, inKeyInt, 0, 0L, entries.entries.iterator(), null)
    }

    // --- Scalar & String Length Helpers (with Tape Memoization + UTF-8 Caching) ---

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
        ctx: EncoderContext,
        cur: CborByteString,
        config: CborEncoderConfig,
        retainSlices: Boolean,
    ): Long {
        if (!cur.chunked) {
            val len = definitePayloadLengthByteString(cur)
            return addExactSize(headerSizeLong(len.toULong()), len)
        }
        val chunks = cur.previewChunks()
        if (!config.definiteLengthsOnly || cur.preserveChunkedFraming) {
            var total = 2L
            for (i in 0 until chunks.size) {
                val chunk = chunks[i]
                if (chunk.chunked || chunk.tag != null) {
                    throw CborException("Byte string chunks must be untagged and definite")
                }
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
            if (chunk.chunked || chunk.tag != null) {
                throw CborException("Byte string chunks must be untagged and definite")
            }
            totalPayload = addExactSize(totalPayload, definitePayloadLengthByteString(chunk))
        }
        ctx.writeTape(totalPayload)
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
        val cachedUtf8 = cur.cachedUtf8LengthOrNegative()
        if (cachedUtf8 >= 0L) return cachedUtf8
        val text = requireNotNull(cur.cachedValueOrNull()) { "value or cbor must be non-null" }
        val len = utf8ByteLength(text)
        cur.cacheUtf8Length(len)
        return len
    }

    private fun computeTextStringBodyLength(
        ctx: EncoderContext,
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
                if (chunk.chunked || chunk.tag != null) {
                    throw CborException("Text string chunks must be untagged and definite")
                }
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
            if (chunk.chunked || chunk.tag != null) {
                throw CborException("Text string chunks must be untagged and definite")
            }
            val chunkLen = chunkTextPayloadLenOrNegativeOnSurrogate(chunk)
            if (chunkLen < 0L) {
                throw CborException("Invalid UTF-8 string in CborTextString chunk: unpaired surrogate")
            }
            totalPayload = addExactSize(totalPayload, chunkLen)
        }
        ctx.writeTape(totalPayload)
        return addExactSize(headerSizeLong(totalPayload.toULong()), totalPayload)
    }

    private fun chunkTextPayloadLenOrNegativeOnSurrogate(chunk: CborTextString): Long {
        val cached = chunk.cachedBufferOrNull()
        if (cached != null) return cached.limit
        val rawArr = chunk.rawPayloadByteArrayOrNull()
        if (rawArr != null) return chunk.rawPayloadByteArrayLength().toLong()
        val encoded = chunk.cbor
        if (encoded != null) {
            val offset = definiteStringPayloadOffset(encoded, "Invalid text string header")
            return encoded.byteSize() - offset
        }
        val cachedUtf8 = chunk.cachedUtf8LengthOrNegative()
        if (cachedUtf8 >= 0L) return cachedUtf8
        val text = requireNotNull(chunk.cachedValueOrNull()) { "value or cbor must be non-null" }
        val maybeLen = utf8ByteLengthOrNegativeOnSurrogate(text)
        if (maybeLen >= 0L) {
            chunk.cacheUtf8Length(maybeLen)
        }
        return maybeLen
    }

    private fun computeNormalizedBignumLength(
        ctx: EncoderContext,
        cur: CborByteString,
        innerTag: CborTag,
        retainSlices: Boolean,
    ): Long {
        val outerTagsLen = computeTagChainLength(innerTag.tag, retainSlices)
        if (!cur.chunked) {
            val cached = cur.cachedBufferOrNull()
            if (cached == null) {
                val rawArr = cur.rawPayloadByteArrayOrNull()
                if (rawArr != null) {
                    val baseOff = cur.rawPayloadByteArrayOffset()
                    val pLen = cur.rawPayloadByteArrayLength()
                    var skip = 0
                    while (skip < pLen && rawArr[baseOff + skip] == 0.toByte()) {
                        skip++
                    }
                    val minLen = (pLen - skip).toLong()
                    if (minLen <= 8L) {
                        var u = 0uL
                        for (i in 0 until minLen.toInt()) {
                            u = (u shl 8) or (rawArr[baseOff + skip + i].toInt() and 0xff).toULong()
                        }
                        ctx.writeTape2(minLen, u.toLong())
                        return addExactSize(outerTagsLen, headerSizeLong(u))
                    }
                    ctx.writeTape2(minLen, (baseOff + skip).toLong())
                    return addExactSize(outerTagsLen, addExactSize(1L + headerSizeLong(minLen.toULong()), minLen))
                }
            }
            val seg: MemorySegment
            val baseOffset: Long
            val payloadLen: Long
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
                ctx.writeTape2(minLen, u.toLong())
                return addExactSize(outerTagsLen, headerSizeLong(u))
            }
            ctx.writeTape2(minLen, baseOffset + skip)
            return addExactSize(outerTagsLen, addExactSize(1L + headerSizeLong(minLen.toULong()), minLen))
        }

        val chunks = cur.previewChunks()
        var firstNonZeroChunk = chunks.size
        var firstChunkSkip = 0L
        var minLen = 0L
        var smallAcc = 0uL
        for (i in 0 until chunks.size) {
            val chunk = chunks[i]
            if (chunk.chunked || chunk.tag != null) {
                throw CborException("Byte string chunks must be untagged and definite")
            }
            val cached = chunk.cachedBufferOrNull()
            val rawArr = if (cached == null) chunk.rawPayloadByteArrayOrNull() else null
            if (rawArr != null) {
                val baseOff = chunk.rawPayloadByteArrayOffset()
                val cLen = chunk.rawPayloadByteArrayLength()
                var offset = 0
                if (firstNonZeroChunk == chunks.size) {
                    while (offset < cLen && rawArr[baseOff + offset] == 0.toByte()) {
                        offset++
                    }
                    if (offset == cLen) continue
                    firstNonZeroChunk = i
                    firstChunkSkip = offset.toLong()
                }
                val rem = (cLen - offset).toLong()
                val prevMinLen = minLen
                minLen = addExactSize(minLen, rem)
                if (minLen <= 8L) {
                    for (j in 0 until rem.toInt()) {
                        smallAcc = (smallAcc shl 8) or (rawArr[baseOff + offset + j].toInt() and 0xff).toULong()
                    }
                } else if (prevMinLen <= 8L) {
                    smallAcc = 0uL
                }
                continue
            }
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
            ctx.writeTape2(minLen, smallAcc.toLong())
            return addExactSize(outerTagsLen, headerSizeLong(smallAcc))
        }
        ctx.writeTape3(minLen, firstNonZeroChunk.toLong(), firstChunkSkip)
        return addExactSize(outerTagsLen, addExactSize(1L + headerSizeLong(minLen.toULong()), minLen))
    }

    private fun computeSimpleValueBodyLength(cur: CborSimpleValue): Long {
        if (cur.cborSimpleValueType == CborSimpleValueType.RESERVED) {
            throw CborException("Reserved simple value type")
        }
        return if (cur.unsignedValue.toInt() <= 23) 1L else 2L
    }

    private fun computeFloatBodyLength(
        ctx: EncoderContext,
        cur: CborFloat,
        curInMapKey: Boolean,
        config: CborEncoderConfig,
    ): Long {
        if (!config.narrowFloats) {
            return computeFloatBodyLengthNonNarrowed(cur, curInMapKey, config)
        }
        val rawBits = cur.value.toRawBits()
        if ((rawBits and Long.MAX_VALUE) == 0L) {
            val shouldCanonicalizeZero =
                config.canonicalizeNegativeZero || (curInMapKey && config.canonicalMode != CanonicalMode.NONE)
            val halfZero = if (shouldCanonicalizeZero || rawBits == 0L) 0L else 0x8000L
            ctx.writeTape(3L or (halfZero shl 32))
            return 3L
        }
        val value = cur.value
        if (value.isNaN()) {
            return computeNarrowedNaNLength(ctx, value, config)
        }
        val single = value.toFloat()
        if (single.toDouble().toRawBits() != rawBits) {
            ctx.writeTape2(9L, rawBits)
            return 9L
        }
        val sBits = single.toRawBits()
        val half = java.lang.Float.floatToFloat16(single)
        if (java.lang.Float.float16ToFloat(half).toRawBits() == sBits) {
            ctx.writeTape(3L or ((half.toLong() and 0xffffL) shl 32))
            return 3L
        }
        ctx.writeTape(5L or ((sBits.toLong() and 0xffffffffL) shl 32))
        return 5L
    }

    private fun computeNarrowedNaNLength(
        ctx: EncoderContext,
        value: Double,
        config: CborEncoderConfig,
    ): Long {
        if (config.canonicalizeNaN) {
            ctx.writeTape(3L or (0x7e00L shl 32))
            return 3L
        }
        return selectShortestFloat(
            value = value,
            canonicalizeNaN = false,
            canonicalMode = config.canonicalMode,
            onHalf = { half ->
                ctx.writeTape(3L or ((half.toLong() and 0xffffL) shl 32))
                3L
            },
            onSingle = { single ->
                ctx.writeTape(5L or ((single.toLong() and 0xffffffffL) shl 32))
                5L
            },
            onDouble = { raw ->
                ctx.writeTape2(9L, raw)
                9L
            },
        )
    }

    private fun computeFloatBodyLengthNonNarrowed(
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
        validateCanonicalNonNarrowedFloat(cur, effectiveValue, config)
        return when (cur.type) {
            CborOtherType.IEEE_754_HALF_PRECISION_FLOAT -> 3L
            CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT -> 5L
            else -> 9L
        }
    }

    private fun validateCanonicalNonNarrowedFloat(
        cur: CborFloat,
        effectiveValue: Double,
        config: CborEncoderConfig,
    ) {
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
    }

    // --- Pass 2: Direct ByteArray Writer (Tape Replay + Unaligned BE Stores) ---

    private fun writeByteArray(
        ctx: EncoderContext,
        cur: CborDataItem,
        curInMapKey: Boolean,
        dst: ByteArray,
        dstSeg: MemorySegment,
        pos: Int,
        depth: Int,
    ): Int {
        if (cur.hasRawWire || cur.tag != null) {
            return writeByteArraySlicedOrTagged(ctx, cur, curInMapKey, dst, dstSeg, pos, depth)
        }
        return when (cur) {
            is CborInteger -> writeHeaderByteArray(dst, dstSeg, pos, cur.majorType.value, cur.ulongValue)
            is CborByteString -> writeByteStringBodyByteArray(ctx, cur, ctx.config, ctx.retainSlices, dst, dstSeg, pos)
            is CborTextString -> writeTextStringBodyByteArray(ctx, cur, ctx.config, ctx.retainSlices, dst, dstSeg, pos)
            is CborArray ->
                if (depth >= MAX_RECURSION_DEPTH) {
                    writeContainerBodyIterativeByteArray(ctx, cur, curInMapKey, dst, dstSeg, pos)
                } else {
                    writeArrayBodyByteArray(ctx, cur, curInMapKey, dst, dstSeg, pos, depth)
                }
            is CborMap ->
                if (depth >= MAX_RECURSION_DEPTH) {
                    writeContainerBodyIterativeByteArray(ctx, cur, curInMapKey, dst, dstSeg, pos)
                } else {
                    writeMapBodyByteArray(ctx, cur, curInMapKey, dst, dstSeg, pos, depth)
                }
            is CborSimpleValue -> writeSimpleValueBodyByteArray(cur, dst, pos)
            is CborFloat -> writeFloatBodyByteArray(ctx, cur, curInMapKey, ctx.config, dst, dstSeg, pos)
        }
    }

    private fun writeByteArraySlicedOrTagged(
        ctx: EncoderContext,
        cur: CborDataItem,
        curInMapKey: Boolean,
        dst: ByteArray,
        dstSeg: MemorySegment,
        pos: Int,
        depth: Int,
    ): Int {
        if (cur.canEmitLockedRawSlice() && cur.hasCompleteRawSlice()) {
            return writeCompleteRawSliceToByteArray(cur, dst, dstSeg, pos)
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
                    allowDuplicateMapKeys = config.allowDuplicateMapKeys,
                )
        if (retainSlices && !bypassZero && cur.hasCompleteRawSlice()) {
            return writeCompleteRawSliceToByteArray(cur, dst, dstSeg, pos)
        }

        if (config.normalizeBignums && cur.tag != null) {
            if (!ctx.replayPass) {
                CborBignum.validateNormalizableTagChain(cur)
            }
            if (cur is CborByteString &&
                !(cur.chunked && cur.preserveChunkedFraming) &&
                (cur.tag.ulongValue == 2uL || cur.tag.ulongValue == 3uL)
            ) {
                return writeNormalizedBignumByteArray(ctx, cur, cur.tag, retainSlices, dst, dstSeg, pos)
            }
        }

        val pAfterTags = writeTagChainByteArray(ctx, cur.tag, retainSlices, dst, dstSeg, pos)
        if (retainSlices && !bypassZero && cur.hasRawWire) {
            return cur.writeRawWireToByteArray(dst, pAfterTags)
        }

        if (depth >= MAX_RECURSION_DEPTH && (cur is CborArray || cur is CborMap)) {
            return writeContainerBodyIterativeByteArray(ctx, cur, curInMapKey, dst, dstSeg, pAfterTags)
        }

        return when (cur) {
            is CborInteger -> writeHeaderByteArray(dst, dstSeg, pAfterTags, cur.majorType.value, cur.ulongValue)
            is CborByteString -> writeByteStringBodyByteArray(ctx, cur, config, retainSlices, dst, dstSeg, pAfterTags)
            is CborTextString -> writeTextStringBodyByteArray(ctx, cur, config, retainSlices, dst, dstSeg, pAfterTags)
            is CborArray -> writeArrayBodyByteArray(ctx, cur, curInMapKey, dst, dstSeg, pAfterTags, depth)
            is CborMap -> writeMapBodyByteArray(ctx, cur, curInMapKey, dst, dstSeg, pAfterTags, depth)
            is CborSimpleValue -> writeSimpleValueBodyByteArray(cur, dst, pAfterTags)
            is CborFloat -> writeFloatBodyByteArray(ctx, cur, curInMapKey, config, dst, dstSeg, pAfterTags)
        }
    }

    private fun writeArrayBodyByteArray(
        ctx: EncoderContext,
        cur: CborArray,
        curInMapKey: Boolean,
        dst: ByteArray,
        dstSeg: MemorySegment,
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
                    writeContainerHeaderByteArray(dst, dstSeg, pos, 4, arr.size.toULong(), cur.headerWidthIndicator, ctx.retainSlices)
                }
            for (i in 0 until arr.size) {
                p = writeByteArray(ctx, arr[i], curInMapKey, dst, dstSeg, p, depth + 1)
            }
            if (indefinite) dst[p++] = 0xff.toByte()
            return p
        }
        val elements = cur.rawListOrNull()!!
        var p =
            if (indefinite) {
                dst[pos] = 0x9f.toByte()
                pos + 1
            } else {
                writeContainerHeaderByteArray(dst, dstSeg, pos, 4, elements.size.toULong(), cur.headerWidthIndicator, ctx.retainSlices)
            }
        if (elements is ArrayList<CborDataItem>) {
            for (i in 0 until elements.size) {
                p = writeByteArray(ctx, elements[i], curInMapKey, dst, dstSeg, p, depth + 1)
            }
        } else {
            for (i in 0 until elements.size) {
                p = writeByteArray(ctx, elements[i], curInMapKey, dst, dstSeg, p, depth + 1)
            }
        }
        if (indefinite) dst[p++] = 0xff.toByte()
        return p
    }

    private fun writeMapBodyByteArray(
        ctx: EncoderContext,
        cur: CborMap,
        curInMapKey: Boolean,
        dst: ByteArray,
        dstSeg: MemorySegment,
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
                        writeContainerHeaderByteArray(dst, dstSeg, pos, 5, rawPairs.size.toULong(), cur.headerWidthIndicator, ctx.retainSlices)
                    }
                for (i in 0 until rawPairs.size) {
                    val (k, v) = rawPairs[i]
                    p = writeByteArray(ctx, k, true, dst, dstSeg, p, depth + 1)
                    p = writeByteArray(ctx, v, curInMapKey, dst, dstSeg, p, depth + 1)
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
                        writeContainerHeaderByteArray(dst, dstSeg, pos, 5, (kvs.size ushr 1).toULong(), cur.headerWidthIndicator, ctx.retainSlices)
                    }
                var i = 0
                while (i < kvs.size) {
                    p = writeByteArray(ctx, kvs[i], true, dst, dstSeg, p, depth + 1)
                    p = writeByteArray(ctx, kvs[i + 1], curInMapKey, dst, dstSeg, p, depth + 1)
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
                    writeContainerHeaderByteArray(dst, dstSeg, pos, 5, entries.size.toULong(), cur.headerWidthIndicator, ctx.retainSlices)
                }
            if (entries is CanonicalMap) {
                val snapKeys = entries.cleanSnapshotKeysOrNull()
                val snapVals = entries.cleanSnapshotValuesOrNull()
                if (snapKeys != null && snapVals != null) {
                    val n = entries.size
                    for (i in 0 until n) {
                        p = writeByteArray(ctx, snapKeys[i]!!, true, dst, dstSeg, p, depth + 1)
                        p = writeByteArray(ctx, snapVals[i]!!, curInMapKey, dst, dstSeg, p, depth + 1)
                    }
                    if (indefinite) dst[p++] = 0xff.toByte()
                    return p
                }
            }
            for ((k, v) in entries) {
                p = writeByteArray(ctx, k, true, dst, dstSeg, p, depth + 1)
                p = writeByteArray(ctx, v, curInMapKey, dst, dstSeg, p, depth + 1)
            }
            if (indefinite) dst[p++] = 0xff.toByte()
            return p
        }
        return writeCanonicalMapBodyByteArray(ctx, cur, curInMapKey, dst, dstSeg, pos, depth)
    }

    private fun writeCanonicalMapBodyByteArray(
        ctx: EncoderContext,
        cur: CborMap,
        curInMapKey: Boolean,
        dst: ByteArray,
        dstSeg: MemorySegment,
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
                pAfterKey = writeByteArray(ctx, pair.first, true, dst, dstSeg, pos + 1, depth + 1)
                singleVal = pair.second
            } else if (flatKvs != null) {
                pAfterKey = writeByteArray(ctx, flatKvs[0], true, dst, dstSeg, pos + 1, depth + 1)
                singleVal = flatKvs[1]
            } else if (entriesMap is CanonicalMap && entriesMap.hasCleanSnapshot()) {
                pAfterKey = writeByteArray(ctx, entriesMap.cleanSnapshotKeysOrNull()!![0]!!, true, dst, dstSeg, pos + 1, depth + 1)
                singleVal = entriesMap.cleanSnapshotValuesOrNull()!![0]!!
            } else {
                val entry = entriesMap!!.entries.iterator().next()
                pAfterKey = writeByteArray(ctx, entry.key, true, dst, dstSeg, pos + 1, depth + 1)
                singleVal = entry.value
            }
            return writeByteArray(ctx, singleVal, curInMapKey, dst, dstSeg, pAfterKey, depth + 1)
        }

        if (entriesMap != null && CanonicalKeyCompare.canStreamCanonicalMapDirectly(cur, entriesMap, ctx.config)) {
            var p = writeHeaderByteArray(dst, dstSeg, pos, 5, count.toULong())
            if (entriesMap is CanonicalMap) {
                val snapKeys = entriesMap.cleanSnapshotKeysOrNull()
                val snapVals = entriesMap.cleanSnapshotValuesOrNull()
                if (snapKeys != null && snapVals != null) {
                    for (i in 0 until count) {
                        p = writeByteArray(ctx, snapKeys[i]!!, true, dst, dstSeg, p, depth + 1)
                        p = writeByteArray(ctx, snapVals[i]!!, curInMapKey, dst, dstSeg, p, depth + 1)
                    }
                    return p
                }
            }
            for ((k, v) in entriesMap) {
                p = writeByteArray(ctx, k, true, dst, dstSeg, p, depth + 1)
                p = writeByteArray(ctx, v, curInMapKey, dst, dstSeg, p, depth + 1)
            }
            return p
        }

        val metaBase = if (ctx.replayPass) ctx.mapMetaPos else -1
        val endPacked = if (metaBase >= 0) ctx.mapMeta[metaBase] else 0L
        if (metaBase >= 0 && endPacked < 0L) {
            ctx.mapMetaPos = metaBase + 1
            val stagedBaseSlot = ((endPacked ushr 32) and 0x7fffffffL).toInt()
            val scratch = ctx.scratch!!
            var p = writeHeaderByteArray(dst, dstSeg, pos, 5, count.toULong())
            val preserveOrder = cur.preserveEntryOrder
            for (j in 0 until count) {
                val slot = if (preserveOrder) stagedBaseSlot + j else scratch.order[stagedBaseSlot + j]
                val kStart = scratch.starts[slot]
                val kLen = scratch.ends[slot] - kStart
                if (kLen > 0) {
                    System.arraycopy(scratch.buf, kStart, dst, p, kLen)
                    p += kLen
                }
                val v = scratch.values[slot]!!
                scratch.values[slot] = null
                p = writeByteArray(ctx, v, curInMapKey, dst, dstSeg, p, depth + 1)
            }
            return p
        }
        val hasSubtreeState =
            metaBase >= 0 &&
                ((endPacked ushr 32).toInt() != ctx.tapePos || endPacked.toInt() != metaBase + 1 + count * 3)

        val sortOrder =
            if (ctx.config.canonicalMode == CanonicalMode.CORE_DETERMINISTIC) {
                CanonicalSortOrder.CORE_DETERMINISTIC
            } else {
                CanonicalSortOrder.LENGTH_FIRST
            }
        if (flatKvs != null && !cur.preserveEntryOrder) {
            val fastEnd =
                tryWriteFastCanonicalMapByteArray(
                    ctx = ctx,
                    flatKvs = flatKvs,
                    entriesMap = null,
                    count = count,
                    sortOrder = sortOrder,
                    curInMapKey = curInMapKey,
                    dst = dst,
                    dstSeg = dstSeg,
                    pos = pos,
                    depth = depth,
                    metaBase = metaBase,
                    endPacked = endPacked,
                    hasSubtreeState = hasSubtreeState,
                )
            if (fastEnd >= 0) return fastEnd
        }

        val scratch = ctx.acquireScratch()
        val baseByte = scratch.byteWatermark
        val baseSlot = scratch.slotWatermark
        try {
            prepareCanonicalMapInScratch(
                ctx = ctx,
                cur = cur,
                rawPairs = rawPairs,
                flatKvs = flatKvs,
                entriesMap = entriesMap,
                count = count,
                scratch = scratch,
                baseSlot = baseSlot,
                depth = depth,
                metaBase = metaBase,
                hasSubtreeState = hasSubtreeState,
            )
            var p = writeHeaderByteArray(dst, dstSeg, pos, 5, count.toULong())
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
                if (hasSubtreeState) {
                    val origIdx = slot - baseSlot
                    ctx.seekCursors(ctx.mapMeta[metaBase + 1 + origIdx * 3 + 2])
                }
                p = writeByteArray(ctx, v, curInMapKey, dst, dstSeg, p, depth + 1)
            }
            if (metaBase >= 0) {
                if (hasSubtreeState) {
                    ctx.seekCursors(endPacked)
                } else {
                    ctx.mapMetaPos = endPacked.toInt()
                }
            }
            return p
        } finally {
            scratch.slotWatermark = baseSlot
            scratch.byteWatermark = baseByte
        }
    }

    // --- Canonical Scratch Encoding & Sorting ---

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
        metaBase: Int,
        hasSubtreeState: Boolean,
    ) {
        scratch.reserveSlots(baseSlot + count)

        if (flatKvs != null) {
            for (i in 0 until count) {
                val kvIdx = i shl 1
                val entryMeta = if (metaBase >= 0) metaBase + 1 + i * 3 else -1
                encodeKeyIntoScratchSlot(ctx, flatKvs[kvIdx], flatKvs[kvIdx + 1], scratch, baseSlot + i, depth, entryMeta, hasSubtreeState)
            }
        } else if (rawPairs == null && count <= 256) {
            val kvBase = ctx.captureMapEntries(entriesMap!!, count)
            try {
                val kvs = ctx.kvStack
                for (i in 0 until count) {
                    val kvIdx = kvBase + (i shl 1)
                    val entryMeta = if (metaBase >= 0) metaBase + 1 + i * 3 else -1
                    encodeKeyIntoScratchSlot(ctx, kvs[kvIdx]!!, kvs[kvIdx + 1]!!, scratch, baseSlot + i, depth, entryMeta, hasSubtreeState)
                }
            } finally {
                ctx.releaseMapEntries(kvBase)
            }
        } else {
            populateCanonicalMapScratchSlow(ctx, rawPairs, entriesMap, count, scratch, baseSlot, depth, metaBase, hasSubtreeState)
        }

        val config = ctx.config
        val sortOrder =
            if (config.canonicalMode == CanonicalMode.CORE_DETERMINISTIC) {
                CanonicalSortOrder.CORE_DETERMINISTIC
            } else {
                CanonicalSortOrder.LENGTH_FIRST
            }
        val allowDuplicates = cur.allowsDuplicateKeysUnder(config)
        if (!cur.preserveEntryOrder || !allowDuplicates) {
            if (count == 2) {
                val cmp =
                    compareScratchSlots(
                        scratch.buf,
                        scratch.starts,
                        scratch.ends,
                        scratch.prefixes,
                        baseSlot,
                        baseSlot + 1,
                        sortOrder,
                    )
                if (!allowDuplicates && cmp == 0) {
                    throw CborException("Duplicate canonical map key produced during deterministic normalization")
                }
                if (cmp > 0) {
                    scratch.order[baseSlot] = baseSlot + 1
                    scratch.order[baseSlot + 1] = baseSlot
                }
            } else {
                sortKeySlots(scratch, baseSlot, count, sortOrder)
                if (!allowDuplicates) {
                    checkSortedAdjacentDuplicates(scratch, baseSlot, count)
                }
            }
        }
    }

    private fun populateCanonicalMapScratchSlow(
        ctx: EncoderContext,
        rawPairs: List<Pair<CborDataItem, CborDataItem>>?,
        entriesMap: Map<CborDataItem, CborDataItem>?,
        count: Int,
        scratch: CanonicalScratch,
        baseSlot: Int,
        depth: Int,
        metaBase: Int,
        hasSubtreeState: Boolean,
    ) {
        if (rawPairs != null) {
            for (i in 0 until count) {
                val pair = rawPairs[i]
                val entryMeta = if (metaBase >= 0) metaBase + 1 + i * 3 else -1
                encodeKeyIntoScratchSlot(ctx, pair.first, pair.second, scratch, baseSlot + i, depth, entryMeta, hasSubtreeState)
            }
        } else {
            var i = 0
            for ((k, v) in entriesMap!!) {
                val entryMeta = if (metaBase >= 0) metaBase + 1 + i * 3 else -1
                encodeKeyIntoScratchSlot(ctx, k, v, scratch, baseSlot + i, depth, entryMeta, hasSubtreeState)
                i++
            }
        }
    }

    private fun encodeKeyIntoScratchSlot(
        ctx: EncoderContext,
        key: CborDataItem,
        value: CborDataItem,
        scratch: CanonicalScratch,
        slot: Int,
        depth: Int,
        entryMeta: Int,
        hasSubtreeState: Boolean,
    ) {
        if (!key.isRawSliceLocked && key.tag == null) {
            when (key) {
                is CborInteger -> {
                    val kStart = scratch.ensureHeadroom(9)
                    val endPos = writeHeaderByteArray(scratch.buf, scratch.seg, kStart, key.majorType.value, key.ulongValue)
                    finishScratchSlot(scratch, slot, kStart, endPos, value)
                    return
                }
                is CborTextString -> {
                    if (!key.chunked && tryEncodeDefiniteTextKeyIntoScratch(key, value, scratch, slot)) {
                        return
                    }
                }
                is CborByteString -> {
                    if (!key.chunked && tryEncodeDefiniteByteKeyIntoScratch(key, value, scratch, slot)) {
                        return
                    }
                }
                is CborSimpleValue -> {
                    if (key.cborSimpleValueType == CborSimpleValueType.RESERVED) {
                        throw CborException("Reserved simple value type")
                    }
                    val kStart = scratch.ensureHeadroom(2)
                    val endPos = writeSimpleValueBodyByteArray(key, scratch.buf, kStart)
                    finishScratchSlot(scratch, slot, kStart, endPos, value)
                    return
                }
                else -> {}
            }
        }

        if (entryMeta >= 0) {
            val kLenLong = ctx.mapMeta[entryMeta]
            if (kLenLong > Int.MAX_VALUE.toLong()) {
                throw CborException("Canonical map key length $kLenLong exceeds JVM ByteArray limit")
            }
            if (hasSubtreeState) {
                ctx.seekCursors(ctx.mapMeta[entryMeta + 1])
            }
            val kLen = kLenLong.toInt()
            val kStart = scratch.reserveBytes(kLen)
            val endPos =
                if (key is CborArray || key is CborMap) {
                    val saved = ctx.scratch
                    ctx.scratch = null
                    try {
                        writeByteArray(ctx, key, true, scratch.buf, scratch.seg, kStart, depth + 1)
                    } finally {
                        ctx.scratch = saved
                    }
                } else {
                    writeByteArray(ctx, key, true, scratch.buf, scratch.seg, kStart, depth + 1)
                }
            if (endPos - kStart != kLen) {
                throw CborException("Canonical key length mismatch: expected $kLen, wrote ${endPos - kStart}")
            }
            finishScratchSlot(scratch, slot, kStart, endPos, value)
            return
        }

        // Single-pass LongByteBuffer mode (no Pass-1 mapMeta): write complex key dynamically into scratch
        val kStart = scratch.byteWatermark
        writeItemToScratchDynamic(ctx, key, true, scratch, depth + 1)
        val endPos = scratch.byteWatermark
        finishScratchSlot(scratch, slot, kStart, endPos, value)
    }

    private fun finishScratchSlot(
        scratch: CanonicalScratch,
        slot: Int,
        kStart: Int,
        endPos: Int,
        value: CborDataItem,
    ) {
        scratch.byteWatermark = endPos
        scratch.starts[slot] = kStart
        scratch.ends[slot] = endPos
        val kLen = endPos - kStart
        val buf = scratch.buf
        val rawPrefix =
            if (kLen >= 8) {
                SCRATCH_LONG_BE_VH.get(buf, kStart) as Long
            } else if (kLen > 0 && kStart + 8 <= buf.size) {
                (SCRATCH_LONG_BE_VH.get(buf, kStart) as Long) and (-1L shl ((8 - kLen) shl 3))
            } else {
                var acc = 0L
                for (b in 0 until kLen) {
                    acc = acc or ((buf[kStart + b].toLong() and 0xffL) shl ((7 - b) shl 3))
                }
                acc
            }
        scratch.prefixes[slot] = rawPrefix xor Long.MIN_VALUE
        scratch.order[slot] = slot
        scratch.values[slot] = value
    }

    private fun tryEncodeDefiniteTextKeyIntoScratch(
        key: CborTextString,
        value: CborDataItem,
        scratch: CanonicalScratch,
        slot: Int,
    ): Boolean {
        val cached = key.cachedBufferOrNull()
        if (cached != null) {
            val pLenLong = cached.limit
            if (pLenLong > Int.MAX_VALUE - 9) return false
            val pLen = pLenLong.toInt()
            val kStart = scratch.ensureHeadroom(9 + pLen)
            val p = writeHeaderByteArray(scratch.buf, scratch.seg, kStart, 3, pLenLong.toULong())
            if (pLen > 0) {
                MemorySegment.copy(cached.internalSegment(), ValueLayout.JAVA_BYTE, 0L, scratch.buf, p, pLen)
            }
            finishScratchSlot(scratch, slot, kStart, p + pLen, value)
            return true
        }
        val rawArr = key.rawPayloadByteArrayOrNull()
        if (rawArr != null) {
            val pLen = key.rawPayloadByteArrayLength()
            if (pLen > Int.MAX_VALUE - 9) return false
            val kStart = scratch.ensureHeadroom(9 + pLen)
            val p = writeHeaderByteArray(scratch.buf, scratch.seg, kStart, 3, pLen.toULong())
            if (pLen > 0) {
                System.arraycopy(rawArr, key.rawPayloadByteArrayOffset(), scratch.buf, p, pLen)
            }
            finishScratchSlot(scratch, slot, kStart, p + pLen, value)
            return true
        }
        val encoded = key.cbor
        if (encoded != null) {
            val offset = definiteStringPayloadOffset(encoded, "Invalid text string header")
            val pLenLong = encoded.byteSize() - offset
            if (pLenLong > Int.MAX_VALUE - 9) return false
            val pLen = pLenLong.toInt()
            val kStart = scratch.ensureHeadroom(9 + pLen)
            val p = writeHeaderByteArray(scratch.buf, scratch.seg, kStart, 3, pLenLong.toULong())
            if (pLen > 0) {
                MemorySegment.copy(encoded, ValueLayout.JAVA_BYTE, offset, scratch.buf, p, pLen)
            }
            finishScratchSlot(scratch, slot, kStart, p + pLen, value)
            return true
        }
        val text = requireNotNull(key.cachedValueOrNull()) { "value or cbor must be non-null" }
        val cachedUtf8 = key.cachedUtf8LengthOrNegative()
        if (cachedUtf8 >= 0L) {
            if (cachedUtf8 > Int.MAX_VALUE - 9L) return false
            val pLen = cachedUtf8.toInt()
            val kStart = scratch.ensureHeadroom(9 + pLen)
            val p = writeHeaderByteArray(scratch.buf, scratch.seg, kStart, 3, cachedUtf8.toULong())
            val endPos =
                if (pLen == text.length) {
                    writeAsciiToByteArray(text, scratch.buf, p)
                } else {
                    writeUtf8ToByteArray(text, scratch.buf, p)
                }
            finishScratchSlot(scratch, slot, kStart, endPos, value)
            return true
        }
        val endPos = writeStringToScratchSingleScan(key, text, scratch)
        finishScratchSlot(scratch, slot, endPos.first, endPos.second, value)
        return true
    }

    private fun writeStringToScratchSingleScan(
        key: CborTextString,
        text: String,
        scratch: CanonicalScratch,
    ): Pair<Int, Int> {
        val kStart = scratch.byteWatermark
        val endPos = appendTextCborSingleScanToScratch(key, text, scratch, kStart)
        return kStart to endPos
    }

    private fun appendTextCborSingleScanToScratch(
        key: CborTextString?,
        text: String,
        scratch: CanonicalScratch,
        kStart: Int,
    ): Int {
        val n = text.length
        val initHdr = headerSizeInt(n)
        val payloadStart =
            if (kStart > Int.MAX_VALUE - initHdr - n) {
                throw CborException("Canonical map key length exceeds JVM ByteArray limit")
            } else {
                kStart + initHdr
            }
        val maxWorstCase = 9L + n.toLong() * 3L
        if (maxWorstCase <= (Int.MAX_VALUE - kStart).toLong() && n <= 16384) {
            scratch.ensureCapacity(kStart + maxWorstCase.toInt())
            val buf = scratch.buf
            var i = 0
            while (i < n && text[i].code < 0x80) {
                i++
            }
            var p = payloadStart
            if (i > 0) {
                writeAsciiSliceToByteArray(text, 0, i, buf, p)
                p += i
            }
            while (i < n) {
                val code = text[i++].code
                when {
                    code < 0x80 -> {
                        buf[p++] = code.toByte()
                        if (i < n && text[i].code < 0x80) {
                            val runStart = i
                            i++
                            while (i < n && text[i].code < 0x80) {
                                i++
                            }
                            writeAsciiSliceToByteArray(text, runStart, i, buf, p)
                            p += i - runStart
                        }
                    }
                    code < 0x800 -> {
                        buf[p++] = (0xC0 or (code ushr 6)).toByte()
                        buf[p++] = (0x80 or (code and 0x3F)).toByte()
                    }
                    code < 0xD800 || code > 0xDFFF -> {
                        buf[p++] = (0xE0 or (code ushr 12)).toByte()
                        buf[p++] = (0x80 or ((code ushr 6) and 0x3F)).toByte()
                        buf[p++] = (0x80 or (code and 0x3F)).toByte()
                    }
                    code <= 0xDBFF -> {
                        if (i >= n) throw CborException("Invalid UTF-8 string in CborTextString")
                        val low = text[i++].code
                        if (low < 0xDC00 || low > 0xDFFF) throw CborException("Invalid UTF-8 string in CborTextString")
                        val cp = ((code - 0xD800) shl 10) + (low - 0xDC00) + 0x10000
                        buf[p++] = (0xF0 or (cp ushr 18)).toByte()
                        buf[p++] = (0x80 or ((cp ushr 12) and 0x3F)).toByte()
                        buf[p++] = (0x80 or ((cp ushr 6) and 0x3F)).toByte()
                        buf[p++] = (0x80 or (cp and 0x3F)).toByte()
                    }
                    else -> throw CborException("Invalid UTF-8 string in CborTextString")
                }
            }
            val utf8Len = p - payloadStart
            if (key != null && !key.chunked) {
                key.cacheUtf8Length(utf8Len.toLong())
            }
            val actualHdr = headerSizeInt(utf8Len)
            if (actualHdr > initHdr) {
                System.arraycopy(buf, payloadStart, buf, kStart + actualHdr, utf8Len)
            }
            writeHeaderByteArray(buf, scratch.seg, kStart, 3, utf8Len.toULong())
            val endPos = kStart + actualHdr + utf8Len
            scratch.byteWatermark = endPos
            return endPos
        }

        scratch.ensureCapacity(payloadStart + n)
        var p = payloadStart
        var i = 0
        while (i < n) {
            if (p > Int.MAX_VALUE - 9) {
                throw CborException("Canonical map key length exceeds JVM ByteArray limit")
            }
            if (p + 8 > scratch.buf.size) {
                scratch.ensureCapacity(p + maxOf(64, n - i))
            }
            val buf = scratch.buf
            val code = text[i++].code
            when {
                code < 0x80 -> buf[p++] = code.toByte()
                code < 0x800 -> {
                    buf[p++] = (0xC0 or (code ushr 6)).toByte()
                    buf[p++] = (0x80 or (code and 0x3F)).toByte()
                }
                code < 0xD800 || code > 0xDFFF -> {
                    buf[p++] = (0xE0 or (code ushr 12)).toByte()
                    buf[p++] = (0x80 or ((code ushr 6) and 0x3F)).toByte()
                    buf[p++] = (0x80 or (code and 0x3F)).toByte()
                }
                code <= 0xDBFF -> {
                    if (i >= n) throw CborException("Invalid UTF-8 string in CborTextString")
                    val low = text[i++].code
                    if (low < 0xDC00 || low > 0xDFFF) throw CborException("Invalid UTF-8 string in CborTextString")
                    val cp = ((code - 0xD800) shl 10) + (low - 0xDC00) + 0x10000
                    buf[p++] = (0xF0 or (cp ushr 18)).toByte()
                    buf[p++] = (0x80 or ((cp ushr 12) and 0x3F)).toByte()
                    buf[p++] = (0x80 or ((cp ushr 6) and 0x3F)).toByte()
                    buf[p++] = (0x80 or (cp and 0x3F)).toByte()
                }
                else -> throw CborException("Invalid UTF-8 string in CborTextString")
            }
        }
        val utf8Len = p - payloadStart
        if (key != null && !key.chunked) {
            key.cacheUtf8Length(utf8Len.toLong())
        }
        val actualHdr = headerSizeInt(utf8Len)
        if (kStart > Int.MAX_VALUE - actualHdr - utf8Len) {
            throw CborException("Canonical map key length exceeds JVM ByteArray limit")
        }
        val endPos = kStart + actualHdr + utf8Len
        scratch.ensureCapacity(endPos)
        if (actualHdr > initHdr) {
            System.arraycopy(scratch.buf, payloadStart, scratch.buf, kStart + actualHdr, utf8Len)
        }
        writeHeaderByteArray(scratch.buf, scratch.seg, kStart, 3, utf8Len.toULong())
        scratch.byteWatermark = endPos
        return endPos
    }

    private fun tryEncodeDefiniteByteKeyIntoScratch(
        key: CborByteString,
        value: CborDataItem,
        scratch: CanonicalScratch,
        slot: Int,
    ): Boolean {
        val cached = key.cachedBufferOrNull()
        if (cached == null) {
            val rawArr = key.rawPayloadByteArrayOrNull()
            if (rawArr != null) {
                val pLen = key.rawPayloadByteArrayLength()
                if (pLen > Int.MAX_VALUE - 9) return false
                val kStart = scratch.ensureHeadroom(9 + pLen)
                val p = writeHeaderByteArray(scratch.buf, scratch.seg, kStart, 2, pLen.toULong())
                if (pLen > 0) {
                    System.arraycopy(rawArr, key.rawPayloadByteArrayOffset(), scratch.buf, p, pLen)
                }
                finishScratchSlot(scratch, slot, kStart, p + pLen, value)
                return true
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
        if (pLenLong > Int.MAX_VALUE - 9) return false
        val pLen = pLenLong.toInt()
        val kStart = scratch.ensureHeadroom(9 + pLen)
        val p = writeHeaderByteArray(scratch.buf, scratch.seg, kStart, 2, pLenLong.toULong())
        if (pLen > 0) {
            MemorySegment.copy(srcSeg, ValueLayout.JAVA_BYTE, srcOffset, scratch.buf, p, pLen)
        }
        finishScratchSlot(scratch, slot, kStart, p + pLen, value)
        return true
    }

    private fun sortKeySlots(
        scratch: CanonicalScratch,
        baseSlot: Int,
        count: Int,
        sortOrder: CanonicalSortOrder,
    ) {
        if (count <= 32) {
            insertionSortSlots(scratch.buf, scratch.starts, scratch.ends, scratch.prefixes, scratch.order, baseSlot, baseSlot + count, sortOrder)
            return
        }
        mergeSortSlots(
            buf = scratch.buf,
            starts = scratch.starts,
            ends = scratch.ends,
            prefixes = scratch.prefixes,
            order = scratch.order,
            tmp = scratch.mergeTmp,
            left = baseSlot,
            right = baseSlot + count,
            sortOrder = sortOrder,
        )
    }

    private fun compareScratchSlots(
        buf: ByteArray,
        starts: IntArray,
        ends: IntArray,
        prefixes: LongArray,
        lSlot: Int,
        rSlot: Int,
        sortOrder: CanonicalSortOrder,
    ): Int {
        val lStart = starts[lSlot]
        val lEnd = ends[lSlot]
        val rStart = starts[rSlot]
        val rEnd = ends[rSlot]
        val lLen = lEnd - lStart
        val rLen = rEnd - rStart
        if (sortOrder == CanonicalSortOrder.LENGTH_FIRST && lLen != rLen) {
            return lLen.compareTo(rLen)
        }
        val lPref = prefixes[lSlot]
        val rPref = prefixes[rSlot]
        if (lPref != rPref) {
            return if (lPref < rPref) -1 else 1
        }
        if (lLen <= 8 || rLen <= 8) {
            return lLen.compareTo(rLen)
        }
        return Arrays.compareUnsigned(buf, lStart + 8, lEnd, buf, rStart + 8, rEnd)
    }

    private fun insertionSortSlots(
        buf: ByteArray,
        starts: IntArray,
        ends: IntArray,
        prefixes: LongArray,
        order: IntArray,
        from: Int,
        to: Int,
        sortOrder: CanonicalSortOrder,
    ) {
        for (i in from + 1 until to) {
            val curSlot = order[i]
            var j = i - 1
            while (j >= from) {
                val prevSlot = order[j]
                val cmp = compareScratchSlots(buf, starts, ends, prefixes, prevSlot, curSlot, sortOrder)
                if (cmp <= 0) break
                order[j + 1] = prevSlot
                j--
            }
            order[j + 1] = curSlot
        }
    }

    private fun mergeSortSlots(
        buf: ByteArray,
        starts: IntArray,
        ends: IntArray,
        prefixes: LongArray,
        order: IntArray,
        tmp: IntArray,
        left: Int,
        right: Int,
        sortOrder: CanonicalSortOrder,
    ) {
        if (right - left <= 24) {
            insertionSortSlots(buf, starts, ends, prefixes, order, left, right, sortOrder)
            return
        }
        val mid = (left + right) ushr 1
        mergeSortSlots(buf, starts, ends, prefixes, order, tmp, left, mid, sortOrder)
        mergeSortSlots(buf, starts, ends, prefixes, order, tmp, mid, right, sortOrder)
        if (compareScratchSlots(buf, starts, ends, prefixes, order[mid - 1], order[mid], sortOrder) <= 0) {
            return
        }
        System.arraycopy(order, left, tmp, left, right - left)
        var p = left
        var q = mid
        var outIdx = left
        while (p < mid && q < right) {
            val sLeft = tmp[p]
            val sRight = tmp[q]
            if (compareScratchSlots(buf, starts, ends, prefixes, sLeft, sRight, sortOrder) <= 0) {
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

    private fun checkSortedAdjacentDuplicates(
        scratch: CanonicalScratch,
        baseSlot: Int,
        count: Int,
    ) {
        val buf = scratch.buf
        val starts = scratch.starts
        val ends = scratch.ends
        val prefixes = scratch.prefixes
        val order = scratch.order
        for (i in baseSlot + 1 until baseSlot + count) {
            val prev = order[i - 1]
            val curr = order[i]
            if (prefixes[prev] == prefixes[curr]) {
                val prevStart = starts[prev]
                val prevEnd = ends[prev]
                val currStart = starts[curr]
                val currEnd = ends[curr]
                val len = prevEnd - prevStart
                if (len == currEnd - currStart &&
                    (len <= 8 || Arrays.equals(buf, prevStart + 8, prevEnd, buf, currStart + 8, currEnd))
                ) {
                    throw CborException("Duplicate canonical map key produced during deterministic normalization")
                }
            }
        }
    }

    // --- Fast Pre-Sorted / Flat Canonical Key Helpers ---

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
            is CborInteger -> headerSizeLong(item.ulongValue)
            is CborByteString -> {
                val len = fastByteStringLen(item)
                headerSizeLong(len.toULong()) + len
            }
            is CborTextString -> {
                val len = fastTextStringLen(item)
                headerSizeLong(len.toULong()) + len
            }
            is CborSimpleValue -> if ((item.value.toInt() and 0xff) < 24) 1L else 2L
            is CborArray -> {
                val arr = item.rawArrayOrNull()
                if (arr != null) {
                    var total = headerSizeLong(arr.size.toULong())
                    for (i in 0 until arr.size) total += fastCanonicalKeyLength(arr[i])
                    total
                } else {
                    val list = item.rawListOrNull()!!
                    var total = headerSizeLong(list.size.toULong())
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

    private fun sortFlatFastKeys(
        ctx: EncoderContext,
        flatKvs: Array<CborDataItem>,
        count: Int,
        sortOrder: CanonicalSortOrder,
        base: Int,
        orderArr: IntArray,
    ) {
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
    }

    private fun checkFastFlatSortedStatus(
        flatKvs: Array<CborDataItem>,
        sortOrder: CanonicalSortOrder,
    ): Int {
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
        return if (sorted) 1 else 0
    }

    private fun checkFastEntriesMapSorted(
        ctx: EncoderContext,
        map: Map<CborDataItem, CborDataItem>,
        count: Int,
        sortOrder: CanonicalSortOrder,
    ): Boolean {
        if (count <= 256) {
            val kvBase = ctx.captureMapEntries(map, count)
            try {
                val kvs = ctx.kvStack
                val firstKey = kvs[kvBase]!!
                if (!isFastCanonicalKey(firstKey)) return false
                var prevKey = firstKey
                for (i in 1 until count) {
                    val k = kvs[kvBase + (i shl 1)]!!
                    if (!isFastCanonicalKey(k)) return false
                    val cmp = compareFastCanonicalKey(prevKey, k, sortOrder)
                    if (cmp == 0) {
                        throw CborException("Duplicate canonical map key produced during deterministic normalization")
                    }
                    if (cmp > 0) return false
                    prevKey = k
                }
                return true
            } finally {
                ctx.releaseMapEntries(kvBase)
            }
        }
        var prevKey: CborDataItem? = null
        for ((k, _) in map) {
            if (!isFastCanonicalKey(k)) return false
            if (prevKey != null) {
                val cmp = compareFastCanonicalKey(prevKey, k, sortOrder)
                if (cmp == 0) {
                    throw CborException("Duplicate canonical map key produced during deterministic normalization")
                }
                if (cmp > 0) return false
            }
            prevKey = k
        }
        return true
    }

    private fun finishMapMetaReplay(
        ctx: EncoderContext,
        metaBase: Int,
        endPacked: Long,
        hasSubtreeState: Boolean,
    ) {
        if (metaBase >= 0) {
            if (hasSubtreeState) {
                ctx.seekCursors(endPacked)
            } else {
                ctx.mapMetaPos = endPacked.toInt()
            }
        }
    }

    private fun tryWriteFastCanonicalMapByteArray(
        ctx: EncoderContext,
        flatKvs: Array<CborDataItem>?,
        entriesMap: Map<CborDataItem, CborDataItem>?,
        count: Int,
        sortOrder: CanonicalSortOrder,
        curInMapKey: Boolean,
        dst: ByteArray,
        dstSeg: MemorySegment,
        pos: Int,
        depth: Int,
        metaBase: Int,
        endPacked: Long,
        hasSubtreeState: Boolean,
    ): Int {
        if (flatKvs != null) {
            val status = checkFastFlatSortedStatus(flatKvs, sortOrder)
            if (status < 0) return -1
            if (status == 1) {
                var p = writeHeaderByteArray(dst, dstSeg, pos, 5, count.toULong())
                for (origIdx in 0 until count) {
                    val kvIdx = origIdx shl 1
                    p = writeByteArray(ctx, flatKvs[kvIdx], true, dst, dstSeg, p, depth + 1)
                    if (hasSubtreeState) ctx.seekCursors(ctx.mapMeta[metaBase + 1 + origIdx * 3 + 2])
                    p = writeByteArray(ctx, flatKvs[kvIdx + 1], curInMapKey, dst, dstSeg, p, depth + 1)
                }
                finishMapMetaReplay(ctx, metaBase, endPacked, hasSubtreeState)
                return p
            }
            val base = ctx.smallOrderTop
            val orderArr = ctx.reserveSmallOrder(count)
            ctx.smallOrderTop = base + count
            try {
                sortFlatFastKeys(ctx, flatKvs, count, sortOrder, base, orderArr)
                var p = writeHeaderByteArray(dst, dstSeg, pos, 5, count.toULong())
                for (j in 0 until count) {
                    val origIdx = orderArr[base + j]
                    val kvIdx = origIdx shl 1
                    p = writeByteArray(ctx, flatKvs[kvIdx], true, dst, dstSeg, p, depth + 1)
                    if (hasSubtreeState) ctx.seekCursors(ctx.mapMeta[metaBase + 1 + origIdx * 3 + 2])
                    p = writeByteArray(ctx, flatKvs[kvIdx + 1], curInMapKey, dst, dstSeg, p, depth + 1)
                }
                finishMapMetaReplay(ctx, metaBase, endPacked, hasSubtreeState)
                return p
            } finally {
                ctx.smallOrderTop = base
            }
        }

        val map = entriesMap ?: return -1
        if (!checkFastEntriesMapSorted(ctx, map, count, sortOrder)) return -1
        if (count <= 256) {
            val kvBase = ctx.captureMapEntries(map, count)
            try {
                val kvs = ctx.kvStack
                var p = writeHeaderByteArray(dst, dstSeg, pos, 5, count.toULong())
                for (origIdx in 0 until count) {
                    val kvIdx = kvBase + (origIdx shl 1)
                    p = writeByteArray(ctx, kvs[kvIdx]!!, true, dst, dstSeg, p, depth + 1)
                    if (hasSubtreeState) ctx.seekCursors(ctx.mapMeta[metaBase + 1 + origIdx * 3 + 2])
                    p = writeByteArray(ctx, kvs[kvIdx + 1]!!, curInMapKey, dst, dstSeg, p, depth + 1)
                }
                finishMapMetaReplay(ctx, metaBase, endPacked, hasSubtreeState)
                return p
            } finally {
                ctx.releaseMapEntries(kvBase)
            }
        }
        var p = writeHeaderByteArray(dst, dstSeg, pos, 5, count.toULong())
        var origIdx = 0
        for ((k, v) in map) {
            p = writeByteArray(ctx, k, true, dst, dstSeg, p, depth + 1)
            if (hasSubtreeState) ctx.seekCursors(ctx.mapMeta[metaBase + 1 + origIdx * 3 + 2])
            p = writeByteArray(ctx, v, curInMapKey, dst, dstSeg, p, depth + 1)
            origIdx++
        }
        finishMapMetaReplay(ctx, metaBase, endPacked, hasSubtreeState)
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
        metaBase: Int,
        endPacked: Long,
        hasSubtreeState: Boolean,
    ): Long {
        if (flatKvs != null) {
            val status = checkFastFlatSortedStatus(flatKvs, sortOrder)
            if (status < 0) return -1L
            if (status == 1) {
                var p = writeHeaderSegment(dst, pos, 5, count.toULong())
                for (origIdx in 0 until count) {
                    val kvIdx = origIdx shl 1
                    p = writeSegment(ctx, flatKvs[kvIdx], true, dst, p, depth + 1)
                    if (hasSubtreeState) ctx.seekCursors(ctx.mapMeta[metaBase + 1 + origIdx * 3 + 2])
                    p = writeSegment(ctx, flatKvs[kvIdx + 1], curInMapKey, dst, p, depth + 1)
                }
                finishMapMetaReplay(ctx, metaBase, endPacked, hasSubtreeState)
                return p
            }
            val base = ctx.smallOrderTop
            val orderArr = ctx.reserveSmallOrder(count)
            ctx.smallOrderTop = base + count
            try {
                sortFlatFastKeys(ctx, flatKvs, count, sortOrder, base, orderArr)
                var p = writeHeaderSegment(dst, pos, 5, count.toULong())
                for (j in 0 until count) {
                    val origIdx = orderArr[base + j]
                    val kvIdx = origIdx shl 1
                    p = writeSegment(ctx, flatKvs[kvIdx], true, dst, p, depth + 1)
                    if (hasSubtreeState) ctx.seekCursors(ctx.mapMeta[metaBase + 1 + origIdx * 3 + 2])
                    p = writeSegment(ctx, flatKvs[kvIdx + 1], curInMapKey, dst, p, depth + 1)
                }
                finishMapMetaReplay(ctx, metaBase, endPacked, hasSubtreeState)
                return p
            } finally {
                ctx.smallOrderTop = base
            }
        }

        val map = entriesMap ?: return -1L
        if (!checkFastEntriesMapSorted(ctx, map, count, sortOrder)) return -1L
        if (count <= 256) {
            val kvBase = ctx.captureMapEntries(map, count)
            try {
                val kvs = ctx.kvStack
                var p = writeHeaderSegment(dst, pos, 5, count.toULong())
                for (origIdx in 0 until count) {
                    val kvIdx = kvBase + (origIdx shl 1)
                    p = writeSegment(ctx, kvs[kvIdx]!!, true, dst, p, depth + 1)
                    if (hasSubtreeState) ctx.seekCursors(ctx.mapMeta[metaBase + 1 + origIdx * 3 + 2])
                    p = writeSegment(ctx, kvs[kvIdx + 1]!!, curInMapKey, dst, p, depth + 1)
                }
                finishMapMetaReplay(ctx, metaBase, endPacked, hasSubtreeState)
                return p
            } finally {
                ctx.releaseMapEntries(kvBase)
            }
        }
        var p = writeHeaderSegment(dst, pos, 5, count.toULong())
        var origIdx = 0
        for ((k, v) in map) {
            p = writeSegment(ctx, k, true, dst, p, depth + 1)
            if (hasSubtreeState) ctx.seekCursors(ctx.mapMeta[metaBase + 1 + origIdx * 3 + 2])
            p = writeSegment(ctx, v, curInMapKey, dst, p, depth + 1)
            origIdx++
        }
        finishMapMetaReplay(ctx, metaBase, endPacked, hasSubtreeState)
        return p
    }

    // --- Pass 2: Direct 64-bit Unchecked MemorySegment Writer (for > 2 GiB Arena) ---

    private fun writeSegment(
        ctx: EncoderContext,
        cur: CborDataItem,
        curInMapKey: Boolean,
        dst: MemorySegment,
        pos: Long,
        depth: Int,
    ): Long {
        if (!cur.hasRawWire && cur.tag == null) {
            if (depth >= MAX_RECURSION_DEPTH && (cur is CborArray || cur is CborMap)) {
                return writeContainerBodyIterativeSegment(ctx, cur, curInMapKey, dst, pos)
            }
            val config = ctx.config
            val retainSlices = ctx.retainSlices
            return when (cur) {
                is CborInteger -> writeHeaderSegment(dst, pos, cur.majorType.value, cur.ulongValue)
                is CborByteString -> writeByteStringBodySegment(ctx, cur, config, retainSlices, dst, pos)
                is CborTextString -> writeTextStringBodySegment(ctx, cur, config, retainSlices, dst, pos)
                is CborArray -> writeArrayBodySegment(ctx, cur, curInMapKey, dst, pos, depth)
                is CborMap -> writeMapBodySegment(ctx, cur, curInMapKey, dst, pos, depth)
                is CborSimpleValue -> writeSimpleValueBodySegment(cur, dst, pos)
                is CborFloat -> writeFloatBodySegment(ctx, cur, curInMapKey, config, dst, pos)
            }
        }
        if (cur.canEmitLockedRawSlice() && cur.hasCompleteRawSlice()) {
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
                    allowDuplicateMapKeys = config.allowDuplicateMapKeys,
                )
        if (retainSlices && !bypassZero && cur.hasCompleteRawSlice()) {
            return writeCompleteRawSliceToSegment(cur, dst, pos)
        }

        if (config.normalizeBignums && cur.tag != null) {
            if (!ctx.replayPass) {
                CborBignum.validateNormalizableTagChain(cur)
            }
            if (cur is CborByteString &&
                !(cur.chunked && cur.preserveChunkedFraming) &&
                (cur.tag.ulongValue == 2uL || cur.tag.ulongValue == 3uL)
            ) {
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
            is CborByteString -> writeByteStringBodySegment(ctx, cur, config, retainSlices, dst, pAfterTags)
            is CborTextString -> writeTextStringBodySegment(ctx, cur, config, retainSlices, dst, pAfterTags)
            is CborArray -> writeArrayBodySegment(ctx, cur, curInMapKey, dst, pAfterTags, depth)
            is CborMap -> writeMapBodySegment(ctx, cur, curInMapKey, dst, pAfterTags, depth)
            is CborSimpleValue -> writeSimpleValueBodySegment(cur, dst, pAfterTags)
            is CborFloat -> writeFloatBodySegment(ctx, cur, curInMapKey, config, dst, pAfterTags)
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
                    writeContainerHeaderSegment(dst, pos, 4, arr.size.toULong(), cur.headerWidthIndicator, ctx.retainSlices)
                }
            for (i in 0 until arr.size) {
                p = writeSegment(ctx, arr[i], curInMapKey, dst, p, depth + 1)
            }
            if (indefinite) dst.set(ValueLayout.JAVA_BYTE, p++, 0xff.toByte())
            return p
        }
        val elements = cur.rawListOrNull()!!
        var p =
            if (indefinite) {
                dst.set(ValueLayout.JAVA_BYTE, pos, 0x9f.toByte())
                pos + 1L
            } else {
                writeContainerHeaderSegment(dst, pos, 4, elements.size.toULong(), cur.headerWidthIndicator, ctx.retainSlices)
            }
        for (i in 0 until elements.size) {
            p = writeSegment(ctx, elements[i], curInMapKey, dst, p, depth + 1)
        }
        if (indefinite) dst.set(ValueLayout.JAVA_BYTE, p++, 0xff.toByte())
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
                        writeContainerHeaderSegment(dst, pos, 5, rawPairs.size.toULong(), cur.headerWidthIndicator, ctx.retainSlices)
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
                        writeContainerHeaderSegment(dst, pos, 5, (kvs.size ushr 1).toULong(), cur.headerWidthIndicator, ctx.retainSlices)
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
                    writeContainerHeaderSegment(dst, pos, 5, entries.size.toULong(), cur.headerWidthIndicator, ctx.retainSlices)
                }
            if (entries is CanonicalMap) {
                val snapKeys = entries.cleanSnapshotKeysOrNull()
                val snapVals = entries.cleanSnapshotValuesOrNull()
                if (snapKeys != null && snapVals != null) {
                    val n = entries.size
                    for (i in 0 until n) {
                        p = writeSegment(ctx, snapKeys[i]!!, true, dst, p, depth + 1)
                        p = writeSegment(ctx, snapVals[i]!!, curInMapKey, dst, p, depth + 1)
                    }
                    if (indefinite) dst.set(ValueLayout.JAVA_BYTE, p++, 0xff.toByte())
                    return p
                }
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
            } else if (entriesMap is CanonicalMap && entriesMap.hasCleanSnapshot()) {
                pAfterKey = writeSegment(ctx, entriesMap.cleanSnapshotKeysOrNull()!![0]!!, true, dst, pos + 1L, depth + 1)
                singleVal = entriesMap.cleanSnapshotValuesOrNull()!![0]!!
            } else {
                val entry = entriesMap!!.entries.iterator().next()
                pAfterKey = writeSegment(ctx, entry.key, true, dst, pos + 1L, depth + 1)
                singleVal = entry.value
            }
            return writeSegment(ctx, singleVal, curInMapKey, dst, pAfterKey, depth + 1)
        }

        if (entriesMap != null && CanonicalKeyCompare.canStreamCanonicalMapDirectly(cur, entriesMap, config)) {
            var p = writeHeaderSegment(dst, pos, 5, count.toULong())
            if (entriesMap is CanonicalMap) {
                val snapKeys = entriesMap.cleanSnapshotKeysOrNull()
                val snapVals = entriesMap.cleanSnapshotValuesOrNull()
                if (snapKeys != null && snapVals != null) {
                    for (i in 0 until count) {
                        p = writeSegment(ctx, snapKeys[i]!!, true, dst, p, depth + 1)
                        p = writeSegment(ctx, snapVals[i]!!, curInMapKey, dst, p, depth + 1)
                    }
                    return p
                }
            }
            for ((k, v) in entriesMap) {
                p = writeSegment(ctx, k, true, dst, p, depth + 1)
                p = writeSegment(ctx, v, curInMapKey, dst, p, depth + 1)
            }
            return p
        }

        val metaBase = if (ctx.replayPass) ctx.mapMetaPos else -1
        val endPacked = if (metaBase >= 0) ctx.mapMeta[metaBase] else 0L
        if (metaBase >= 0 && endPacked < 0L) {
            ctx.mapMetaPos = metaBase + 1
            val stagedBaseSlot = ((endPacked ushr 32) and 0x7fffffffL).toInt()
            val scratch = ctx.scratch!!
            var p = writeHeaderSegment(dst, pos, 5, count.toULong())
            val preserveOrder = cur.preserveEntryOrder
            for (j in 0 until count) {
                val slot = if (preserveOrder) stagedBaseSlot + j else scratch.order[stagedBaseSlot + j]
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
            return p
        }
        val hasSubtreeState =
            metaBase >= 0 &&
                ((endPacked ushr 32).toInt() != ctx.tapePos || endPacked.toInt() != metaBase + 1 + count * 3)

        val sortOrder =
            if (config.canonicalMode == CanonicalMode.CORE_DETERMINISTIC) {
                CanonicalSortOrder.CORE_DETERMINISTIC
            } else {
                CanonicalSortOrder.LENGTH_FIRST
            }
        if (flatKvs != null && !cur.preserveEntryOrder) {
            val fastEnd =
                tryWriteFastCanonicalMapSegment(
                    ctx = ctx,
                    flatKvs = flatKvs,
                    entriesMap = null,
                    count = count,
                    sortOrder = sortOrder,
                    curInMapKey = curInMapKey,
                    dst = dst,
                    pos = pos,
                    depth = depth,
                    metaBase = metaBase,
                    endPacked = endPacked,
                    hasSubtreeState = hasSubtreeState,
                )
            if (fastEnd >= 0L) return fastEnd
        }

        val scratch = ctx.acquireScratch()
        val baseByte = scratch.byteWatermark
        val baseSlot = scratch.slotWatermark
        var completed = false
        try {
            prepareCanonicalMapInScratch(
                ctx = ctx,
                cur = cur,
                rawPairs = rawPairs,
                flatKvs = flatKvs,
                entriesMap = entriesMap,
                count = count,
                scratch = scratch,
                baseSlot = baseSlot,
                depth = depth,
                metaBase = metaBase,
                hasSubtreeState = hasSubtreeState,
            )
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
                if (hasSubtreeState) {
                    val origIdx = slot - baseSlot
                    ctx.seekCursors(ctx.mapMeta[metaBase + 1 + origIdx * 3 + 2])
                }
                p = writeSegment(ctx, v, curInMapKey, dst, p, depth + 1)
            }
            finishMapMetaReplay(ctx, metaBase, endPacked, hasSubtreeState)
            completed = true
            return p
        } finally {
            if (!completed && baseSlot < scratch.values.size) {
                Arrays.fill(scratch.values, baseSlot, minOf(baseSlot + count, scratch.values.size), null)
            }
            scratch.slotWatermark = baseSlot
            scratch.byteWatermark = baseByte
        }
    }

    // --- Single-Pass Bounds-Checked LongByteBuffer Writer (Requirement 1 & 3) ---

    private fun writeSegmentChecked(
        ctx: EncoderContext,
        cur: CborDataItem,
        curInMapKey: Boolean,
        dst: MemorySegment,
        pos: Long,
        limitPos: Long,
        depth: Int,
    ): Long {
        if (!cur.hasRawWire && cur.tag == null) {
            if (depth >= MAX_RECURSION_DEPTH && (cur is CborArray || cur is CborMap)) {
                return writeContainerBodyIterativeSegmentChecked(ctx, cur, curInMapKey, dst, pos, limitPos)
            }
            val config = ctx.config
            val retainSlices = ctx.retainSlices
            return when (cur) {
                is CborInteger -> writeHeaderSegmentChecked(dst, pos, limitPos, cur.majorType.value, cur.ulongValue)
                is CborByteString -> writeByteStringBodySegmentChecked(cur, config, retainSlices, dst, pos, limitPos)
                is CborTextString -> writeTextStringBodySegmentChecked(cur, config, retainSlices, dst, pos, limitPos)
                is CborArray -> writeArrayBodySegmentChecked(ctx, cur, curInMapKey, dst, pos, limitPos, depth)
                is CborMap -> writeMapBodySegmentChecked(ctx, cur, curInMapKey, dst, pos, limitPos, depth)
                is CborSimpleValue -> writeSimpleValueBodySegmentChecked(cur, dst, pos, limitPos)
                is CborFloat -> writeFloatBodySegmentChecked(cur, curInMapKey, config, dst, pos, limitPos)
            }
        }
        if (cur.canEmitLockedRawSlice() && cur.hasCompleteRawSlice()) {
            return writeCompleteRawSliceToSegmentChecked(cur, dst, pos, limitPos)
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
                    allowDuplicateMapKeys = config.allowDuplicateMapKeys,
                )
        if (retainSlices && !bypassZero && cur.hasCompleteRawSlice()) {
            return writeCompleteRawSliceToSegmentChecked(cur, dst, pos, limitPos)
        }

        if (config.normalizeBignums && cur.tag != null) {
            CborBignum.validateNormalizableTagChain(cur)
            if (
                cur is CborByteString &&
                !(cur.chunked && cur.preserveChunkedFraming) &&
                (cur.tag.ulongValue == 2uL || cur.tag.ulongValue == 3uL)
            ) {
                return writeNormalizedBignumSegmentChecked(ctx, cur, cur.tag, retainSlices, dst, pos, limitPos)
            }
        }

        val pAfterTags = writeTagChainSegmentChecked(ctx, cur.tag, retainSlices, dst, pos, limitPos)
        if (retainSlices && !bypassZero && cur.hasRawWire) {
            val rawLen = cur.rawByteSizeOrNull()!!
            ensureSegmentRoom(pAfterTags, limitPos, rawLen)
            return cur.writeRawWireToSegment(dst, pAfterTags)
        }

        if (depth >= MAX_RECURSION_DEPTH && (cur is CborArray || cur is CborMap)) {
            return writeContainerBodyIterativeSegmentChecked(ctx, cur, curInMapKey, dst, pAfterTags, limitPos)
        }

        return when (cur) {
            is CborInteger -> writeHeaderSegmentChecked(dst, pAfterTags, limitPos, cur.majorType.value, cur.ulongValue)
            is CborByteString -> writeByteStringBodySegmentChecked(cur, config, retainSlices, dst, pAfterTags, limitPos)
            is CborTextString -> writeTextStringBodySegmentChecked(cur, config, retainSlices, dst, pAfterTags, limitPos)
            is CborArray -> writeArrayBodySegmentChecked(ctx, cur, curInMapKey, dst, pAfterTags, limitPos, depth)
            is CborMap -> writeMapBodySegmentChecked(ctx, cur, curInMapKey, dst, pAfterTags, limitPos, depth)
            is CborSimpleValue -> writeSimpleValueBodySegmentChecked(cur, dst, pAfterTags, limitPos)
            is CborFloat -> writeFloatBodySegmentChecked(cur, curInMapKey, config, dst, pAfterTags, limitPos)
        }
    }

    private fun writeArrayBodySegmentChecked(
        ctx: EncoderContext,
        cur: CborArray,
        curInMapKey: Boolean,
        dst: MemorySegment,
        pos: Long,
        limitPos: Long,
        depth: Int,
    ): Long {
        cur.ensureMaterializedForRead()
        val arr = cur.rawArrayOrNull()
        val indefinite = cur.chunked && (!ctx.config.definiteLengthsOnly || cur.preserveIndefiniteFraming)
        if (arr != null) {
            var p =
                if (indefinite) {
                    ensureSegmentRoom(pos, limitPos, 1L)
                    dst.set(ValueLayout.JAVA_BYTE, pos, 0x9f.toByte())
                    pos + 1L
                } else {
                    writeContainerHeaderSegmentChecked(dst, pos, limitPos, 4, arr.size.toULong(), cur.headerWidthIndicator, ctx.retainSlices)
                }
            for (i in 0 until arr.size) {
                p = writeSegmentChecked(ctx, arr[i], curInMapKey, dst, p, limitPos, depth + 1)
            }
            if (indefinite) {
                ensureSegmentRoom(p, limitPos, 1L)
                dst.set(ValueLayout.JAVA_BYTE, p++, 0xff.toByte())
            }
            return p
        }
        val elements = cur.rawListOrNull()!!
        var p =
            if (indefinite) {
                ensureSegmentRoom(pos, limitPos, 1L)
                dst.set(ValueLayout.JAVA_BYTE, pos, 0x9f.toByte())
                pos + 1L
            } else {
                writeContainerHeaderSegmentChecked(dst, pos, limitPos, 4, elements.size.toULong(), cur.headerWidthIndicator, ctx.retainSlices)
            }
        for (i in 0 until elements.size) {
            p = writeSegmentChecked(ctx, elements[i], curInMapKey, dst, p, limitPos, depth + 1)
        }
        if (indefinite) {
            ensureSegmentRoom(p, limitPos, 1L)
            dst.set(ValueLayout.JAVA_BYTE, p++, 0xff.toByte())
        }
        return p
    }

    private fun writeMapBodySegmentChecked(
        ctx: EncoderContext,
        cur: CborMap,
        curInMapKey: Boolean,
        dst: MemorySegment,
        pos: Long,
        limitPos: Long,
        depth: Int,
    ): Long {
        val config = ctx.config
        val rawPairs = cur.materializeStreamingPairsForEncoding()
        if (config.canonicalMode == CanonicalMode.NONE) {
            val indefinite = cur.chunked && !config.definiteLengthsOnly
            val allowDuplicates = cur.allowsDuplicateKeysUnder(config)
            if (rawPairs != null) {
                if (!allowDuplicates) {
                    validatePlainMapPairUniqueKeys(
                        rawPairs,
                        config.normalizeBignums,
                        config.canonicalizeNaN,
                        ctx.acquireSeenKeys(rawPairs.size),
                    )
                }
                var p =
                    if (indefinite) {
                        ensureSegmentRoom(pos, limitPos, 1L)
                        dst.set(ValueLayout.JAVA_BYTE, pos, 0xbf.toByte())
                        pos + 1L
                    } else {
                        writeContainerHeaderSegmentChecked(dst, pos, limitPos, 5, rawPairs.size.toULong(), cur.headerWidthIndicator, ctx.retainSlices)
                    }
                for (i in 0 until rawPairs.size) {
                    val (k, v) = rawPairs[i]
                    p = writeSegmentChecked(ctx, k, true, dst, p, limitPos, depth + 1)
                    p = writeSegmentChecked(ctx, v, curInMapKey, dst, p, limitPos, depth + 1)
                }
                if (indefinite) {
                    ensureSegmentRoom(p, limitPos, 1L)
                    dst.set(ValueLayout.JAVA_BYTE, p++, 0xff.toByte())
                }
                return p
            }
            cur.ensureMaterializedForRead()
            val kvs = cur.flatKvsOrNull()
            if (kvs != null) {
                val count = kvs.size ushr 1
                if (!allowDuplicates) {
                    validatePlainCborMapUniqueKeysFlat(
                        cur,
                        kvs,
                        config.normalizeBignums,
                        config.canonicalizeNaN,
                        ctx.acquireSeenKeys(count),
                    )
                }
                var p =
                    if (indefinite) {
                        ensureSegmentRoom(pos, limitPos, 1L)
                        dst.set(ValueLayout.JAVA_BYTE, pos, 0xbf.toByte())
                        pos + 1L
                    } else {
                        writeContainerHeaderSegmentChecked(dst, pos, limitPos, 5, count.toULong(), cur.headerWidthIndicator, ctx.retainSlices)
                    }
                var i = 0
                while (i < kvs.size) {
                    p = writeSegmentChecked(ctx, kvs[i], true, dst, p, limitPos, depth + 1)
                    p = writeSegmentChecked(ctx, kvs[i + 1], curInMapKey, dst, p, limitPos, depth + 1)
                    i += 2
                }
                if (indefinite) {
                    ensureSegmentRoom(p, limitPos, 1L)
                    dst.set(ValueLayout.JAVA_BYTE, p++, 0xff.toByte())
                }
                return p
            }
            val entries = cur.mapStorageOrNull()!!
            if (!allowDuplicates) {
                validatePlainCborMapUniqueKeys(
                    cur,
                    entries,
                    config.normalizeBignums,
                    config.canonicalizeNaN,
                    ctx.acquireSeenKeys(entries.size),
                )
            }
            var p =
                if (indefinite) {
                    ensureSegmentRoom(pos, limitPos, 1L)
                    dst.set(ValueLayout.JAVA_BYTE, pos, 0xbf.toByte())
                    pos + 1L
                } else {
                    writeContainerHeaderSegmentChecked(dst, pos, limitPos, 5, entries.size.toULong(), cur.headerWidthIndicator, ctx.retainSlices)
                }
            if (entries is CanonicalMap) {
                val snapKeys = entries.cleanSnapshotKeysOrNull()
                val snapVals = entries.cleanSnapshotValuesOrNull()
                if (snapKeys != null && snapVals != null) {
                    val n = entries.size
                    for (i in 0 until n) {
                        p = writeSegmentChecked(ctx, snapKeys[i]!!, true, dst, p, limitPos, depth + 1)
                        p = writeSegmentChecked(ctx, snapVals[i]!!, curInMapKey, dst, p, limitPos, depth + 1)
                    }
                    if (indefinite) {
                        ensureSegmentRoom(p, limitPos, 1L)
                        dst.set(ValueLayout.JAVA_BYTE, p++, 0xff.toByte())
                    }
                    return p
                }
            }
            for ((k, v) in entries) {
                p = writeSegmentChecked(ctx, k, true, dst, p, limitPos, depth + 1)
                p = writeSegmentChecked(ctx, v, curInMapKey, dst, p, limitPos, depth + 1)
            }
            if (indefinite) {
                ensureSegmentRoom(p, limitPos, 1L)
                dst.set(ValueLayout.JAVA_BYTE, p++, 0xff.toByte())
            }
            return p
        }

        return writeCanonicalMapBodySegmentChecked(ctx, cur, rawPairs, curInMapKey, dst, pos, limitPos, depth)
    }

    private fun writeCanonicalMapBodySegmentChecked(
        ctx: EncoderContext,
        cur: CborMap,
        rawPairs: List<Pair<CborDataItem, CborDataItem>>?,
        curInMapKey: Boolean,
        dst: MemorySegment,
        pos: Long,
        limitPos: Long,
        depth: Int,
    ): Long {
        val flatKvs =
            if (rawPairs == null) {
                cur.ensureMaterializedForRead()
                cur.flatKvsOrNull()
            } else {
                null
            }
        val entriesMap = if (rawPairs == null && flatKvs == null) cur.mapStorageOrNull() else null
        val count = rawPairs?.size ?: if (flatKvs != null) flatKvs.size ushr 1 else entriesMap!!.size
        if (count == 0) {
            ensureSegmentRoom(pos, limitPos, 1L)
            dst.set(ValueLayout.JAVA_BYTE, pos, 0xa0.toByte())
            return pos + 1L
        }
        if (count == 1) {
            ensureSegmentRoom(pos, limitPos, 1L)
            dst.set(ValueLayout.JAVA_BYTE, pos, 0xa1.toByte())
            val pAfterKey: Long
            val singleVal: CborDataItem
            if (rawPairs != null) {
                val pair = rawPairs[0]
                pAfterKey = writeSegmentChecked(ctx, pair.first, true, dst, pos + 1L, limitPos, depth + 1)
                singleVal = pair.second
            } else if (flatKvs != null) {
                pAfterKey = writeSegmentChecked(ctx, flatKvs[0], true, dst, pos + 1L, limitPos, depth + 1)
                singleVal = flatKvs[1]
            } else if (entriesMap is CanonicalMap && entriesMap.hasCleanSnapshot()) {
                pAfterKey = writeSegmentChecked(ctx, entriesMap.cleanSnapshotKeysOrNull()!![0]!!, true, dst, pos + 1L, limitPos, depth + 1)
                singleVal = entriesMap.cleanSnapshotValuesOrNull()!![0]!!
            } else {
                val entry = entriesMap!!.entries.iterator().next()
                pAfterKey = writeSegmentChecked(ctx, entry.key, true, dst, pos + 1L, limitPos, depth + 1)
                singleVal = entry.value
            }
            return writeSegmentChecked(ctx, singleVal, curInMapKey, dst, pAfterKey, limitPos, depth + 1)
        }

        if (entriesMap != null && CanonicalKeyCompare.canStreamCanonicalMapDirectly(cur, entriesMap, ctx.config)) {
            var p = writeHeaderSegmentChecked(dst, pos, limitPos, 5, count.toULong())
            if (entriesMap is CanonicalMap) {
                val snapKeys = entriesMap.cleanSnapshotKeysOrNull()
                val snapVals = entriesMap.cleanSnapshotValuesOrNull()
                if (snapKeys != null && snapVals != null) {
                    for (i in 0 until count) {
                        p = writeSegmentChecked(ctx, snapKeys[i]!!, true, dst, p, limitPos, depth + 1)
                        p = writeSegmentChecked(ctx, snapVals[i]!!, curInMapKey, dst, p, limitPos, depth + 1)
                    }
                    return p
                }
            }
            for ((k, v) in entriesMap) {
                p = writeSegmentChecked(ctx, k, true, dst, p, limitPos, depth + 1)
                p = writeSegmentChecked(ctx, v, curInMapKey, dst, p, limitPos, depth + 1)
            }
            return p
        }

        val sortOrder =
            if (ctx.config.canonicalMode == CanonicalMode.CORE_DETERMINISTIC) {
                CanonicalSortOrder.CORE_DETERMINISTIC
            } else {
                CanonicalSortOrder.LENGTH_FIRST
            }
        if (flatKvs != null && !cur.preserveEntryOrder) {
            val fastEnd =
                tryWriteFastCanonicalMapSegmentChecked(
                    ctx,
                    flatKvs,
                    null,
                    count,
                    sortOrder,
                    curInMapKey,
                    dst,
                    pos,
                    limitPos,
                    depth,
                )
            if (fastEnd >= 0L) return fastEnd
        }

        val scratch = ctx.acquireScratch()
        val baseByte = scratch.byteWatermark
        val baseSlot = scratch.slotWatermark
        var completed = false
        try {
            prepareCanonicalMapInScratch(ctx, cur, rawPairs, flatKvs, entriesMap, count, scratch, baseSlot, depth, -1, false)
            var p = writeHeaderSegmentChecked(dst, pos, limitPos, 5, count.toULong())
            val preserveOrder = cur.preserveEntryOrder
            for (j in 0 until count) {
                val slot = if (preserveOrder) baseSlot + j else scratch.order[baseSlot + j]
                val kStart = scratch.starts[slot]
                val kLen = scratch.ends[slot] - kStart
                if (kLen > 0) {
                    ensureSegmentRoom(p, limitPos, kLen.toLong())
                    MemorySegment.copy(scratch.buf, kStart, dst, ValueLayout.JAVA_BYTE, p, kLen)
                    p += kLen.toLong()
                }
                val v = scratch.values[slot]!!
                scratch.values[slot] = null
                p = writeSegmentChecked(ctx, v, curInMapKey, dst, p, limitPos, depth + 1)
            }
            completed = true
            return p
        } finally {
            if (!completed && baseSlot < scratch.values.size) {
                Arrays.fill(scratch.values, baseSlot, minOf(baseSlot + count, scratch.values.size), null)
            }
            scratch.slotWatermark = baseSlot
            scratch.byteWatermark = baseByte
        }
    }

    private fun tryWriteFastCanonicalMapSegmentChecked(
        ctx: EncoderContext,
        flatKvs: Array<CborDataItem>?,
        entriesMap: Map<CborDataItem, CborDataItem>?,
        count: Int,
        sortOrder: CanonicalSortOrder,
        curInMapKey: Boolean,
        dst: MemorySegment,
        pos: Long,
        limitPos: Long,
        depth: Int,
    ): Long {
        if (flatKvs != null) {
            val status = checkFastFlatSortedStatus(flatKvs, sortOrder)
            if (status < 0) return -1L
            if (status == 1) {
                var p = writeHeaderSegmentChecked(dst, pos, limitPos, 5, count.toULong())
                var j = 0
                while (j < flatKvs.size) {
                    p = writeSegmentChecked(ctx, flatKvs[j], true, dst, p, limitPos, depth + 1)
                    p = writeSegmentChecked(ctx, flatKvs[j + 1], curInMapKey, dst, p, limitPos, depth + 1)
                    j += 2
                }
                return p
            }
            val base = ctx.smallOrderTop
            val orderArr = ctx.reserveSmallOrder(count)
            ctx.smallOrderTop = base + count
            try {
                sortFlatFastKeys(ctx, flatKvs, count, sortOrder, base, orderArr)
                var p = writeHeaderSegmentChecked(dst, pos, limitPos, 5, count.toULong())
                for (j in 0 until count) {
                    val kvIdx = orderArr[base + j] shl 1
                    p = writeSegmentChecked(ctx, flatKvs[kvIdx], true, dst, p, limitPos, depth + 1)
                    p = writeSegmentChecked(ctx, flatKvs[kvIdx + 1], curInMapKey, dst, p, limitPos, depth + 1)
                }
                return p
            } finally {
                ctx.smallOrderTop = base
            }
        }

        val map = entriesMap ?: return -1L
        if (!checkFastEntriesMapSorted(ctx, map, count, sortOrder)) return -1L
        if (count <= 256) {
            val kvBase = ctx.captureMapEntries(map, count)
            try {
                val kvs = ctx.kvStack
                var p = writeHeaderSegmentChecked(dst, pos, limitPos, 5, count.toULong())
                for (origIdx in 0 until count) {
                    val kvIdx = kvBase + (origIdx shl 1)
                    p = writeSegmentChecked(ctx, kvs[kvIdx]!!, true, dst, p, limitPos, depth + 1)
                    p = writeSegmentChecked(ctx, kvs[kvIdx + 1]!!, curInMapKey, dst, p, limitPos, depth + 1)
                }
                return p
            } finally {
                ctx.releaseMapEntries(kvBase)
            }
        }
        var p = writeHeaderSegmentChecked(dst, pos, limitPos, 5, count.toULong())
        for ((k, v) in map) {
            p = writeSegmentChecked(ctx, k, true, dst, p, limitPos, depth + 1)
            p = writeSegmentChecked(ctx, v, curInMapKey, dst, p, limitPos, depth + 1)
        }
        return p
    }

    // --- Dynamic Resizable Scratch Writer for Single-Pass Complex Canonical Keys ---

    private fun writeItemToScratchDynamic(
        ctx: EncoderContext,
        cur: CborDataItem,
        curInMapKey: Boolean,
        scratch: CanonicalScratch,
        depth: Int,
    ) {
        if (cur.canEmitLockedRawSlice() && cur.hasCompleteRawSlice()) {
            val total = rawCompleteSliceLength(cur)
            if (total > Int.MAX_VALUE.toLong()) throw CborException("Canonical map key length $total exceeds JVM ByteArray limit")
            val p = scratch.reserveBytes(total.toInt())
            writeCompleteRawSliceToByteArray(cur, scratch.buf, scratch.seg, p)
            return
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
                    config.allowDuplicateMapKeys,
                )
        if (retainSlices && !bypassZero && cur.hasCompleteRawSlice()) {
            val total = rawCompleteSliceLength(cur)
            if (total > Int.MAX_VALUE.toLong()) throw CborException("Canonical map key length $total exceeds JVM ByteArray limit")
            val p = scratch.reserveBytes(total.toInt())
            writeCompleteRawSliceToByteArray(cur, scratch.buf, scratch.seg, p)
            return
        }
        if (config.normalizeBignums && cur.tag != null) {
            CborBignum.validateNormalizableTagChain(cur)
            if (cur is CborByteString &&
                !(cur.chunked && cur.preserveChunkedFraming) &&
                (cur.tag.ulongValue == 2uL || cur.tag.ulongValue == 3uL)
            ) {
                writeNormalizedBignumToScratchDynamic(ctx, cur, cur.tag, retainSlices, scratch)
                return
            }
        }
        writeTagChainToScratchDynamic(ctx, cur.tag, retainSlices, scratch)
        if (retainSlices && !bypassZero && cur.hasRawWire) {
            val rawLen = cur.rawByteSizeOrNull()!!
            if (rawLen > Int.MAX_VALUE.toLong()) throw CborException("Canonical map key length $rawLen exceeds JVM ByteArray limit")
            val p = scratch.reserveBytes(rawLen.toInt())
            cur.writeRawWireToByteArray(scratch.buf, p)
            return
        }
        if (depth >= MAX_RECURSION_DEPTH && (cur is CborArray || cur is CborMap)) {
            writeContainerIterativeToScratchDynamic(ctx, cur, curInMapKey, scratch)
            return
        }
        writeBodyToScratchDynamic(ctx, cur, curInMapKey, scratch, depth)
    }

    private fun writeBodyToScratchDynamic(
        ctx: EncoderContext,
        cur: CborDataItem,
        curInMapKey: Boolean,
        scratch: CanonicalScratch,
        depth: Int,
    ) {
        val config = ctx.config
        val retainSlices = ctx.retainSlices
        when (cur) {
            is CborInteger -> {
                val p = scratch.ensureHeadroom(9)
                scratch.byteWatermark = writeHeaderByteArray(scratch.buf, scratch.seg, p, cur.majorType.value, cur.ulongValue)
            }
            is CborSimpleValue -> {
                if (cur.cborSimpleValueType == CborSimpleValueType.RESERVED) throw CborException("Reserved simple value type")
                val p = scratch.ensureHeadroom(2)
                scratch.byteWatermark = writeSimpleValueBodyByteArray(cur, scratch.buf, p)
            }
            is CborFloat -> {
                val p = scratch.ensureHeadroom(9)
                scratch.byteWatermark = writeFloatBodyByteArray(ctx, cur, curInMapKey, config, scratch.buf, scratch.seg, p)
            }
            is CborByteString -> writeByteStringBodyToScratchDynamic(cur, config, retainSlices, scratch)
            is CborTextString -> writeTextStringBodyToScratchDynamic(cur, config, retainSlices, scratch)
            is CborArray -> {
                cur.ensureMaterializedForRead()
                val indefinite = cur.chunked && (!config.definiteLengthsOnly || cur.preserveIndefiniteFraming)
                val arr = cur.rawArrayOrNull()
                if (arr != null) {
                    if (indefinite) {
                        scratch.buf[scratch.reserveBytes(1)] = 0x9f.toByte()
                    } else {
                        val p = scratch.ensureHeadroom(9)
                        scratch.byteWatermark = writeHeaderByteArray(scratch.buf, scratch.seg, p, 4, arr.size.toULong())
                    }
                    for (i in 0 until arr.size) writeItemToScratchDynamic(ctx, arr[i], curInMapKey, scratch, depth + 1)
                    if (indefinite) scratch.buf[scratch.reserveBytes(1)] = 0xff.toByte()
                } else {
                    val elements = cur.rawListOrNull()!!
                    if (indefinite) {
                        scratch.buf[scratch.reserveBytes(1)] = 0x9f.toByte()
                    } else {
                        val p = scratch.ensureHeadroom(9)
                        scratch.byteWatermark = writeHeaderByteArray(scratch.buf, scratch.seg, p, 4, elements.size.toULong())
                    }
                    for (i in 0 until elements.size) writeItemToScratchDynamic(ctx, elements[i], curInMapKey, scratch, depth + 1)
                    if (indefinite) scratch.buf[scratch.reserveBytes(1)] = 0xff.toByte()
                }
            }
            is CborMap -> writeMapBodyToScratchDynamic(ctx, cur, curInMapKey, scratch, depth)
        }
    }

    private fun writeMapBodyToScratchDynamic(
        ctx: EncoderContext,
        cur: CborMap,
        curInMapKey: Boolean,
        scratch: CanonicalScratch,
        depth: Int,
    ) {
        val config = ctx.config
        val rawPairs = cur.materializeStreamingPairsForEncoding()
        if (config.canonicalMode == CanonicalMode.NONE) {
            val indefinite = cur.chunked && !config.definiteLengthsOnly
            val allowDuplicates = cur.allowsDuplicateKeysUnder(config)
            if (rawPairs != null) {
                if (!allowDuplicates) {
                    validatePlainMapPairUniqueKeys(rawPairs, config.normalizeBignums, config.canonicalizeNaN, ctx.acquireSeenKeys(rawPairs.size))
                }
                if (indefinite) {
                    scratch.buf[scratch.reserveBytes(1)] = 0xbf.toByte()
                } else {
                    val p = scratch.ensureHeadroom(9)
                    scratch.byteWatermark = writeHeaderByteArray(scratch.buf, scratch.seg, p, 5, rawPairs.size.toULong())
                }
                for (i in 0 until rawPairs.size) {
                    val (k, v) = rawPairs[i]
                    writeItemToScratchDynamic(ctx, k, true, scratch, depth + 1)
                    writeItemToScratchDynamic(ctx, v, curInMapKey, scratch, depth + 1)
                }
                if (indefinite) scratch.buf[scratch.reserveBytes(1)] = 0xff.toByte()
                return
            }
            cur.ensureMaterializedForRead()
            val kvs = cur.flatKvsOrNull()
            if (kvs != null) {
                val count = kvs.size ushr 1
                if (!allowDuplicates) {
                    validatePlainCborMapUniqueKeysFlat(cur, kvs, config.normalizeBignums, config.canonicalizeNaN, ctx.acquireSeenKeys(count))
                }
                if (indefinite) {
                    scratch.buf[scratch.reserveBytes(1)] = 0xbf.toByte()
                } else {
                    val p = scratch.ensureHeadroom(9)
                    scratch.byteWatermark = writeHeaderByteArray(scratch.buf, scratch.seg, p, 5, count.toULong())
                }
                var i = 0
                while (i < kvs.size) {
                    writeItemToScratchDynamic(ctx, kvs[i], true, scratch, depth + 1)
                    writeItemToScratchDynamic(ctx, kvs[i + 1], curInMapKey, scratch, depth + 1)
                    i += 2
                }
                if (indefinite) scratch.buf[scratch.reserveBytes(1)] = 0xff.toByte()
                return
            }
            val entries = cur.mapStorageOrNull()!!
            if (!allowDuplicates) {
                validatePlainCborMapUniqueKeys(cur, entries, config.normalizeBignums, config.canonicalizeNaN, ctx.acquireSeenKeys(entries.size))
            }
            if (indefinite) {
                scratch.buf[scratch.reserveBytes(1)] = 0xbf.toByte()
            } else {
                val p = scratch.ensureHeadroom(9)
                scratch.byteWatermark = writeHeaderByteArray(scratch.buf, scratch.seg, p, 5, entries.size.toULong())
            }
            if (entries is CanonicalMap) {
                val snapKeys = entries.cleanSnapshotKeysOrNull()
                val snapVals = entries.cleanSnapshotValuesOrNull()
                if (snapKeys != null && snapVals != null) {
                    val n = entries.size
                    for (i in 0 until n) {
                        writeItemToScratchDynamic(ctx, snapKeys[i]!!, true, scratch, depth + 1)
                        writeItemToScratchDynamic(ctx, snapVals[i]!!, curInMapKey, scratch, depth + 1)
                    }
                    if (indefinite) scratch.buf[scratch.reserveBytes(1)] = 0xff.toByte()
                    return
                }
            }
            for ((k, v) in entries) {
                writeItemToScratchDynamic(ctx, k, true, scratch, depth + 1)
                writeItemToScratchDynamic(ctx, v, curInMapKey, scratch, depth + 1)
            }
            if (indefinite) scratch.buf[scratch.reserveBytes(1)] = 0xff.toByte()
            return
        }

        val flatKvs =
            if (rawPairs == null) {
                cur.ensureMaterializedForRead()
                cur.flatKvsOrNull()
            } else {
                null
            }
        val entriesMap = if (rawPairs == null && flatKvs == null) cur.mapStorageOrNull() else null
        val count = rawPairs?.size ?: if (flatKvs != null) flatKvs.size ushr 1 else entriesMap!!.size
        if (count == 0) {
            scratch.buf[scratch.reserveBytes(1)] = 0xa0.toByte()
            return
        }
        if (count == 1) {
            scratch.buf[scratch.reserveBytes(1)] = 0xa1.toByte()
            if (rawPairs != null) {
                writeItemToScratchDynamic(ctx, rawPairs[0].first, true, scratch, depth + 1)
                writeItemToScratchDynamic(ctx, rawPairs[0].second, curInMapKey, scratch, depth + 1)
            } else if (flatKvs != null) {
                writeItemToScratchDynamic(ctx, flatKvs[0], true, scratch, depth + 1)
                writeItemToScratchDynamic(ctx, flatKvs[1], curInMapKey, scratch, depth + 1)
            } else if (entriesMap is CanonicalMap && entriesMap.hasCleanSnapshot()) {
                writeItemToScratchDynamic(ctx, entriesMap.cleanSnapshotKeysOrNull()!![0]!!, true, scratch, depth + 1)
                writeItemToScratchDynamic(ctx, entriesMap.cleanSnapshotValuesOrNull()!![0]!!, curInMapKey, scratch, depth + 1)
            } else {
                val e = entriesMap!!.entries.iterator().next()
                writeItemToScratchDynamic(ctx, e.key, true, scratch, depth + 1)
                writeItemToScratchDynamic(ctx, e.value, curInMapKey, scratch, depth + 1)
            }
            return
        }
        if (entriesMap != null && CanonicalKeyCompare.canStreamCanonicalMapDirectly(cur, entriesMap, config)) {
            val p = scratch.ensureHeadroom(9)
            scratch.byteWatermark = writeHeaderByteArray(scratch.buf, scratch.seg, p, 5, count.toULong())
            if (entriesMap is CanonicalMap) {
                val snapKeys = entriesMap.cleanSnapshotKeysOrNull()
                val snapVals = entriesMap.cleanSnapshotValuesOrNull()
                if (snapKeys != null && snapVals != null) {
                    for (i in 0 until count) {
                        writeItemToScratchDynamic(ctx, snapKeys[i]!!, true, scratch, depth + 1)
                        writeItemToScratchDynamic(ctx, snapVals[i]!!, curInMapKey, scratch, depth + 1)
                    }
                    return
                }
            }
            for ((k, v) in entriesMap) {
                writeItemToScratchDynamic(ctx, k, true, scratch, depth + 1)
                writeItemToScratchDynamic(ctx, v, curInMapKey, scratch, depth + 1)
            }
            return
        }
        // Use an isolated CanonicalScratch so inner key collection never overlaps outer partial key bytes
        val nestedScratch = CanonicalScratch()
        prepareCanonicalMapInScratch(ctx, cur, rawPairs, flatKvs, entriesMap, count, nestedScratch, 0, depth, -1, false)
        val pHdr = scratch.ensureHeadroom(9)
        scratch.byteWatermark = writeHeaderByteArray(scratch.buf, scratch.seg, pHdr, 5, count.toULong())
        val preserveOrder = cur.preserveEntryOrder
        for (j in 0 until count) {
            val slot = if (preserveOrder) j else nestedScratch.order[j]
            val kStart = nestedScratch.starts[slot]
            val kLen = nestedScratch.ends[slot] - kStart
            if (kLen > 0) {
                val dstPos = scratch.reserveBytes(kLen)
                System.arraycopy(nestedScratch.buf, kStart, scratch.buf, dstPos, kLen)
            }
            val v = nestedScratch.values[slot]!!
            nestedScratch.values[slot] = null
            writeItemToScratchDynamic(ctx, v, curInMapKey, scratch, depth + 1)
        }
    }

    private fun writeTagChainToScratchDynamic(
        ctx: EncoderContext,
        tag: CborTag?,
        retainSlices: Boolean,
        scratch: CanonicalScratch,
    ) {
        if (tag == null) return
        if (tag.tag == null) {
            if (retainSlices && tag.hasRawWire) {
                val tLen = tag.rawByteSizeOrNull()!!.toInt()
                val p = scratch.reserveBytes(tLen)
                tag.writeRawWireToByteArray(scratch.buf, p)
            } else {
                val p = scratch.ensureHeadroom(9)
                scratch.byteWatermark = writeHeaderByteArray(scratch.buf, scratch.seg, p, 6, tag.ulongValue)
            }
            return
        }
        val list = ctx.acquireTagBuffer()
        var cur = tag
        while (cur != null) {
            list.add(cur)
            cur = cur.tag
        }
        for (i in list.lastIndex downTo 0) {
            val t = list[i]
            if (retainSlices && t.hasRawWire) {
                val tLen = t.rawByteSizeOrNull()!!.toInt()
                val p = scratch.reserveBytes(tLen)
                t.writeRawWireToByteArray(scratch.buf, p)
            } else {
                val p = scratch.ensureHeadroom(9)
                scratch.byteWatermark = writeHeaderByteArray(scratch.buf, scratch.seg, p, 6, t.ulongValue)
            }
        }
    }

    private fun writeByteStringBodyToScratchDynamic(
        cur: CborByteString,
        config: CborEncoderConfig,
        retainSlices: Boolean,
        scratch: CanonicalScratch,
    ) {
        if (!cur.chunked) {
            val lenLong = definitePayloadLengthByteString(cur)
            if (lenLong > Int.MAX_VALUE - 9L) throw CborException("Canonical map key length exceeds JVM ByteArray limit")
            val p = scratch.ensureHeadroom(9 + lenLong.toInt())
            scratch.byteWatermark = writeDefiniteByteStringByteArray(cur, scratch.buf, scratch.seg, p)
            return
        }
        val chunks = cur.previewChunks()
        if (!config.definiteLengthsOnly || cur.preserveChunkedFraming) {
            scratch.buf[scratch.reserveBytes(1)] = 0x5f.toByte()
            for (i in 0 until chunks.size) {
                val chunk = chunks[i]
                if (chunk.chunked || chunk.tag != null) {
                    throw CborException("Byte string chunks must be untagged and definite")
                }
                val chunkSlice = if (retainSlices) chunk.cbor else null
                if (chunkSlice != null) {
                    val cLen = chunkSlice.byteSize()
                    if (cLen > Int.MAX_VALUE.toLong()) throw CborException("Canonical map key length exceeds JVM ByteArray limit")
                    val p = scratch.reserveBytes(cLen.toInt())
                    if (cLen > 0L) MemorySegment.copy(chunkSlice, ValueLayout.JAVA_BYTE, 0L, scratch.buf, p, cLen.toInt())
                } else {
                    val cLen = definitePayloadLengthByteString(chunk)
                    if (cLen > Int.MAX_VALUE - 9L) throw CborException("Canonical map key length exceeds JVM ByteArray limit")
                    val p = scratch.ensureHeadroom(9 + cLen.toInt())
                    scratch.byteWatermark = writeDefiniteByteStringByteArray(chunk, scratch.buf, scratch.seg, p)
                }
            }
            scratch.buf[scratch.reserveBytes(1)] = 0xff.toByte()
            return
        }
        var totalPayload = 0L
        for (i in 0 until chunks.size) {
            val chunk = chunks[i]
            if (chunk.chunked || chunk.tag != null) {
                throw CborException("Byte string chunks must be untagged and definite")
            }
            totalPayload = addExactSize(totalPayload, definitePayloadLengthByteString(chunk))
        }
        if (totalPayload > Int.MAX_VALUE - 9L) throw CborException("Canonical map key length exceeds JVM ByteArray limit")
        val pHdr = scratch.ensureHeadroom(9 + totalPayload.toInt())
        var p = writeHeaderByteArray(scratch.buf, scratch.seg, pHdr, 2, totalPayload.toULong())
        for (i in 0 until chunks.size) {
            p = copyDefiniteByteStringPayloadToByteArray(chunks[i], scratch.buf, p)
        }
        scratch.byteWatermark = p
    }

    private fun writeTextStringBodyToScratchDynamic(
        cur: CborTextString,
        config: CborEncoderConfig,
        retainSlices: Boolean,
        scratch: CanonicalScratch,
    ) {
        if (!cur.chunked) {
            writeDefiniteTextToScratchDynamic(cur, scratch)
            return
        }
        val chunks = cur.previewChunks()
        if (!config.definiteLengthsOnly) {
            scratch.buf[scratch.reserveBytes(1)] = 0x7f.toByte()
            for (i in 0 until chunks.size) {
                val chunk = chunks[i]
                if (chunk.chunked || chunk.tag != null) {
                    throw CborException("Text string chunks must be untagged and definite")
                }
                val chunkSlice = if (retainSlices) chunk.cbor else null
                if (chunkSlice != null) {
                    val cLen = chunkSlice.byteSize()
                    if (cLen > Int.MAX_VALUE.toLong()) throw CborException("Canonical map key length exceeds JVM ByteArray limit")
                    val p = scratch.reserveBytes(cLen.toInt())
                    if (cLen > 0L) MemorySegment.copy(chunkSlice, ValueLayout.JAVA_BYTE, 0L, scratch.buf, p, cLen.toInt())
                } else {
                    writeDefiniteTextToScratchDynamic(chunk, scratch)
                }
            }
            scratch.buf[scratch.reserveBytes(1)] = 0xff.toByte()
            return
        }
        var totalPayload = 0L
        for (i in 0 until chunks.size) {
            val chunk = chunks[i]
            if (chunk.chunked || chunk.tag != null) {
                throw CborException("Text string chunks must be untagged and definite")
            }
            val chunkLen = chunkTextPayloadLenOrNegativeOnSurrogate(chunk)
            if (chunkLen < 0L) {
                throw CborException("Invalid UTF-8 string in CborTextString chunk: unpaired surrogate")
            }
            totalPayload = addExactSize(totalPayload, chunkLen)
        }
        if (totalPayload > Int.MAX_VALUE - 9L) throw CborException("Canonical map key length exceeds JVM ByteArray limit")
        val pHdr = scratch.ensureHeadroom(9 + totalPayload.toInt())
        var p = writeHeaderByteArray(scratch.buf, scratch.seg, pHdr, 3, totalPayload.toULong())
        for (i in 0 until chunks.size) {
            p = writeDefiniteTextPayloadToByteArray(chunks[i], scratch.buf, p)
        }
        scratch.byteWatermark = p
    }

    private fun writeDefiniteTextToScratchDynamic(
        cur: CborTextString,
        scratch: CanonicalScratch,
    ) {
        val cached = cur.cachedBufferOrNull()
        val rawArr = if (cached == null) cur.rawPayloadByteArrayOrNull() else null
        val encoded = if (cached == null && rawArr == null) cur.cbor else null
        if (cached != null || rawArr != null || encoded != null) {
            val lenLong = definitePayloadLengthTextString(cur)
            if (lenLong > Int.MAX_VALUE - 9L) throw CborException("Canonical map key length exceeds JVM ByteArray limit")
            val p = scratch.ensureHeadroom(9 + lenLong.toInt())
            scratch.byteWatermark = writeDefiniteTextByteArray(cur, scratch.buf, scratch.seg, p)
            return
        }
        val text = requireNotNull(cur.cachedValueOrNull()) { "value or cbor must be non-null" }
        val cachedUtf8 = cur.cachedUtf8LengthOrNegative()
        if (cachedUtf8 >= 0L) {
            if (cachedUtf8 > Int.MAX_VALUE - 9L) throw CborException("Canonical map key length exceeds JVM ByteArray limit")
            val pHdr = scratch.ensureHeadroom(9 + cachedUtf8.toInt())
            val p = writeHeaderByteArray(scratch.buf, scratch.seg, pHdr, 3, cachedUtf8.toULong())
            scratch.byteWatermark =
                if (cachedUtf8.toInt() == text.length) {
                    writeAsciiToByteArray(text, scratch.buf, p)
                } else {
                    writeUtf8ToByteArray(text, scratch.buf, p)
                }
            return
        }
        appendTextCborSingleScanToScratch(cur, text, scratch, scratch.byteWatermark)
    }

    private fun writeNormalizedBignumToScratchDynamic(
        ctx: EncoderContext,
        cur: CborByteString,
        innerTag: CborTag,
        retainSlices: Boolean,
        scratch: CanonicalScratch,
    ) {
        val savedTapeLen = ctx.tapeLen
        val savedTapePos = ctx.tapePos
        val savedReplay = ctx.replayPass
        try {
            val totalLen = computeNormalizedBignumLength(ctx, cur, innerTag, retainSlices)
            if (totalLen > Int.MAX_VALUE.toLong()) throw CborException("Canonical map key length exceeds JVM ByteArray limit")
            val p = scratch.reserveBytes(totalLen.toInt())
            ctx.tapePos = savedTapeLen
            ctx.replayPass = true
            writeNormalizedBignumByteArray(ctx, cur, innerTag, retainSlices, scratch.buf, scratch.seg, p)
        } finally {
            ctx.tapeLen = savedTapeLen
            ctx.tapePos = savedTapePos
            ctx.replayPass = savedReplay
        }
    }

    // --- Iterative Deep Container Writers (depth >= MAX_RECURSION_DEPTH, Flat Stack + Shared Scratch) ---

    private fun packCanonFlags(
        inMapKey: Boolean,
        preserveOrder: Boolean,
    ): Any =
        if (inMapKey) {
            if (preserveOrder) CANON_FLAGS_TRUE_TRUE else CANON_FLAGS_TRUE_FALSE
        } else {
            if (preserveOrder) CANON_FLAGS_FALSE_TRUE else CANON_FLAGS_FALSE_FALSE
        }

    private fun unpackCanonInMapKey(flagsObj: Any?): Boolean =
        flagsObj === CANON_FLAGS_TRUE_FALSE || flagsObj === CANON_FLAGS_TRUE_TRUE

    private fun unpackCanonPreserveOrder(flagsObj: Any?): Boolean =
        flagsObj === CANON_FLAGS_FALSE_TRUE || flagsObj === CANON_FLAGS_TRUE_TRUE

    private fun writeContainerBodyIterativeByteArray(
        ctx: EncoderContext,
        rootContainer: CborDataItem,
        rootInMapKey: Boolean,
        dst: ByteArray,
        dstSeg: MemorySegment,
        startPos: Int,
    ): Int {
        val baseIterTop = ctx.iterTop
        try {
            var p = enqueueContainerIterativeByteArray(ctx, rootContainer, rootInMapKey, dst, dstSeg, startPos)
            while (ctx.iterTop > baseIterTop) {
                val top = ctx.iterTop - 1
                val kind = ctx.iterKind[top]
                if (kind == ITER_CANON_EMIT) {
                    p = stepCanonEmitByteArray(ctx, top, dst, p)
                    continue
                }
                val idx = ctx.iterIdx[top]
                val count = ctx.iterCount[top]
                val extra = ctx.iterExtra[top]
                val obj1 = ctx.iterObj1[top]
                val obj2 = ctx.iterObj2[top]
                ctx.objClearAndPop(top)
                when (kind) {
                    ITER_RAW_BYTE -> dst[p++] = idx.toByte()
                    ITER_ITEM -> p = writeIterativeItemByteArray(ctx, obj1 as CborDataItem, idx != 0, dst, dstSeg, p)
                    else -> stepCommonIterativeFrame(ctx, kind, idx, count, extra, obj1, obj2)
                }
            }
            return p
        } finally {
            if (ctx.iterTop > baseIterTop) {
                ctx.unwindIterTo(baseIterTop)
            }
        }
    }

    private fun writeContainerBodyIterativeSegment(
        ctx: EncoderContext,
        rootContainer: CborDataItem,
        rootInMapKey: Boolean,
        dst: MemorySegment,
        startPos: Long,
    ): Long {
        val baseIterTop = ctx.iterTop
        try {
            var p = enqueueContainerIterativeSegment(ctx, rootContainer, rootInMapKey, dst, startPos)
            while (ctx.iterTop > baseIterTop) {
                val top = ctx.iterTop - 1
                val kind = ctx.iterKind[top]
                if (kind == ITER_CANON_EMIT) {
                    p = stepCanonEmitSegment(ctx, top, dst, p)
                    continue
                }
                val idx = ctx.iterIdx[top]
                val count = ctx.iterCount[top]
                val extra = ctx.iterExtra[top]
                val obj1 = ctx.iterObj1[top]
                val obj2 = ctx.iterObj2[top]
                ctx.objClearAndPop(top)
                when (kind) {
                    ITER_RAW_BYTE -> dst.set(ValueLayout.JAVA_BYTE, p++, idx.toByte())
                    ITER_ITEM -> p = writeIterativeItemSegment(ctx, obj1 as CborDataItem, idx != 0, dst, p)
                    else -> stepCommonIterativeFrame(ctx, kind, idx, count, extra, obj1, obj2)
                }
            }
            return p
        } finally {
            if (ctx.iterTop > baseIterTop) {
                ctx.unwindIterTo(baseIterTop)
            }
        }
    }

    private fun writeContainerBodyIterativeSegmentChecked(
        ctx: EncoderContext,
        rootContainer: CborDataItem,
        rootInMapKey: Boolean,
        dst: MemorySegment,
        startPos: Long,
        limitPos: Long,
    ): Long {
        val baseIterTop = ctx.iterTop
        try {
            var p = enqueueContainerIterativeSegmentChecked(ctx, rootContainer, rootInMapKey, dst, startPos, limitPos)
            while (ctx.iterTop > baseIterTop) {
                val top = ctx.iterTop - 1
                val kind = ctx.iterKind[top]
                if (kind == ITER_CANON_EMIT) {
                    p = stepCanonEmitSegmentChecked(ctx, top, dst, p, limitPos)
                    continue
                }
                val idx = ctx.iterIdx[top]
                val count = ctx.iterCount[top]
                val extra = ctx.iterExtra[top]
                val obj1 = ctx.iterObj1[top]
                val obj2 = ctx.iterObj2[top]
                ctx.objClearAndPop(top)
                when (kind) {
                    ITER_RAW_BYTE -> {
                        ensureSegmentRoom(p, limitPos, 1L)
                        dst.set(ValueLayout.JAVA_BYTE, p++, idx.toByte())
                    }
                    ITER_ITEM -> p = writeIterativeItemSegmentChecked(ctx, obj1 as CborDataItem, idx != 0, dst, p, limitPos)
                    else -> stepCommonIterativeFrame(ctx, kind, idx, count, extra, obj1, obj2)
                }
            }
            return p
        } finally {
            if (ctx.iterTop > baseIterTop) {
                ctx.unwindIterTo(baseIterTop)
            }
        }
    }

    private fun writeContainerIterativeToScratchDynamic(
        ctx: EncoderContext,
        rootContainer: CborDataItem,
        rootInMapKey: Boolean,
        scratch: CanonicalScratch,
    ) {
        val baseIterTop = ctx.iterTop
        try {
            enqueueContainerIterativeScratchDynamic(ctx, rootContainer, rootInMapKey, scratch)
            while (ctx.iterTop > baseIterTop) {
                val top = ctx.iterTop - 1
                val kind = ctx.iterKind[top]
                if (kind == ITER_CANON_EMIT) {
                    stepCanonEmitScratchDynamic(ctx, top, scratch)
                    continue
                }
                val idx = ctx.iterIdx[top]
                val count = ctx.iterCount[top]
                val extra = ctx.iterExtra[top]
                val obj1 = ctx.iterObj1[top]
                val obj2 = ctx.iterObj2[top]
                ctx.objClearAndPop(top)
                when (kind) {
                    ITER_RAW_BYTE -> scratch.buf[scratch.reserveBytes(1)] = idx.toByte()
                    ITER_ITEM -> writeIterativeItemScratchDynamic(ctx, obj1 as CborDataItem, idx != 0, scratch)
                    else -> stepCommonIterativeFrame(ctx, kind, idx, count, extra, obj1, obj2)
                }
            }
        } finally {
            if (ctx.iterTop > baseIterTop) {
                ctx.unwindIterTo(baseIterTop)
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun stepCommonIterativeFrame(
        ctx: EncoderContext,
        kind: Int,
        idx: Int,
        count: Int,
        extra: Long,
        obj1: Any?,
        obj2: Any?,
    ) {
        when (kind) {
            ITER_ARRAY_ARR -> {
                val arr = obj1 as Array<CborDataItem>
                if (idx + 1 < count) {
                    ctx.pushIter(ITER_ARRAY_ARR, idx + 1, count, extra, arr, null)
                }
                ctx.pushIter(ITER_ITEM, extra.toInt(), 0, 0L, arr[idx], null)
            }
            ITER_ARRAY_LIST -> {
                val list = obj1 as List<CborDataItem>
                if (idx + 1 < count) {
                    ctx.pushIter(ITER_ARRAY_LIST, idx + 1, count, extra, list, null)
                }
                ctx.pushIter(ITER_ITEM, extra.toInt(), 0, 0L, list[idx], null)
            }
            ITER_MAP_PAIRS -> {
                val pairs = obj1 as List<Pair<CborDataItem, CborDataItem>>
                val pair = pairs[idx]
                if (idx + 1 < count) {
                    ctx.pushIter(ITER_MAP_PAIRS, idx + 1, count, extra, pairs, null)
                }
                ctx.pushIter(ITER_ITEM, extra.toInt(), 0, 0L, pair.second, null)
                ctx.pushIter(ITER_ITEM, 1, 0, 0L, pair.first, null)
            }
            ITER_MAP_FLAT -> {
                val kvs = obj1 as Array<CborDataItem>
                val kvIdx = idx shl 1
                if (idx + 1 < count) {
                    ctx.pushIter(ITER_MAP_FLAT, idx + 1, count, extra, kvs, null)
                }
                ctx.pushIter(ITER_ITEM, extra.toInt(), 0, 0L, kvs[kvIdx + 1], null)
                ctx.pushIter(ITER_ITEM, 1, 0, 0L, kvs[kvIdx], null)
            }
            ITER_MAP_KV -> {
                ctx.pushIter(ITER_ITEM, idx, 0, 0L, obj2 as CborDataItem, null)
                ctx.pushIter(ITER_ITEM, 1, 0, 0L, obj1 as CborDataItem, null)
            }
            ITER_MAP_ITER -> {
                val iter = obj1 as Iterator<Map.Entry<CborDataItem, CborDataItem>>
                if (iter.hasNext()) {
                    val entry = iter.next()
                    if (iter.hasNext()) {
                        ctx.pushIter(ITER_MAP_ITER, idx, 0, 0L, iter, null)
                    }
                    ctx.pushIter(ITER_ITEM, idx, 0, 0L, entry.value, null)
                    ctx.pushIter(ITER_ITEM, 1, 0, 0L, entry.key, null)
                }
            }
            ITER_CANON_CLEANUP -> {
                val sc = obj1 as CanonicalScratch
                sc.slotWatermark = idx
                sc.byteWatermark = count
                if (extra != -1L) {
                    ctx.seekCursors(extra)
                }
            }
        }
    }

    private fun stepCanonEmitByteArray(
        ctx: EncoderContext,
        top: Int,
        dst: ByteArray,
        curPos: Int,
    ): Int {
        val j = ctx.iterIdx[top]
        val count = ctx.iterCount[top]
        val extra = ctx.iterExtra[top]
        val scratch = ctx.iterObj1[top] as CanonicalScratch
        val flagsObj = ctx.iterObj2[top]
        if (j + 1 >= count) {
            ctx.objClearAndPop(top)
        } else {
            ctx.iterIdx[top] = j + 1
        }
        val baseSlot = extra.toInt()
        val metaBase = (extra ushr 32).toInt()
        val slot = if (unpackCanonPreserveOrder(flagsObj)) baseSlot + j else scratch.order[baseSlot + j]
        val kStart = scratch.starts[slot]
        val kLen = scratch.ends[slot] - kStart
        var p = curPos
        if (kLen > 0) {
            System.arraycopy(scratch.buf, kStart, dst, p, kLen)
            p += kLen
        }
        val v = scratch.values[slot]!!
        scratch.values[slot] = null
        if (metaBase >= 0) {
            val origIdx = slot - baseSlot
            ctx.seekCursors(ctx.mapMeta[metaBase + 1 + origIdx * 3 + 2])
        }
        ctx.pushIter(ITER_ITEM, if (unpackCanonInMapKey(flagsObj)) 1 else 0, 0, 0L, v, null)
        return p
    }

    private fun stepCanonEmitSegment(
        ctx: EncoderContext,
        top: Int,
        dst: MemorySegment,
        curPos: Long,
    ): Long {
        val j = ctx.iterIdx[top]
        val count = ctx.iterCount[top]
        val extra = ctx.iterExtra[top]
        val scratch = ctx.iterObj1[top] as CanonicalScratch
        val flagsObj = ctx.iterObj2[top]
        if (j + 1 >= count) {
            ctx.objClearAndPop(top)
        } else {
            ctx.iterIdx[top] = j + 1
        }
        val baseSlot = extra.toInt()
        val metaBase = (extra ushr 32).toInt()
        val slot = if (unpackCanonPreserveOrder(flagsObj)) baseSlot + j else scratch.order[baseSlot + j]
        val kStart = scratch.starts[slot]
        val kLen = scratch.ends[slot] - kStart
        var p = curPos
        if (kLen > 0) {
            MemorySegment.copy(scratch.buf, kStart, dst, ValueLayout.JAVA_BYTE, p, kLen)
            p += kLen.toLong()
        }
        val v = scratch.values[slot]!!
        scratch.values[slot] = null
        if (metaBase >= 0) {
            val origIdx = slot - baseSlot
            ctx.seekCursors(ctx.mapMeta[metaBase + 1 + origIdx * 3 + 2])
        }
        ctx.pushIter(ITER_ITEM, if (unpackCanonInMapKey(flagsObj)) 1 else 0, 0, 0L, v, null)
        return p
    }

    private fun stepCanonEmitSegmentChecked(
        ctx: EncoderContext,
        top: Int,
        dst: MemorySegment,
        curPos: Long,
        limitPos: Long,
    ): Long {
        val j = ctx.iterIdx[top]
        val count = ctx.iterCount[top]
        val extra = ctx.iterExtra[top]
        val scratch = ctx.iterObj1[top] as CanonicalScratch
        val flagsObj = ctx.iterObj2[top]
        if (j + 1 >= count) {
            ctx.objClearAndPop(top)
        } else {
            ctx.iterIdx[top] = j + 1
        }
        val baseSlot = extra.toInt()
        val slot = if (unpackCanonPreserveOrder(flagsObj)) baseSlot + j else scratch.order[baseSlot + j]
        val kStart = scratch.starts[slot]
        val kLen = scratch.ends[slot] - kStart
        var p = curPos
        if (kLen > 0) {
            ensureSegmentRoom(p, limitPos, kLen.toLong())
            MemorySegment.copy(scratch.buf, kStart, dst, ValueLayout.JAVA_BYTE, p, kLen)
            p += kLen.toLong()
        }
        val v = scratch.values[slot]!!
        scratch.values[slot] = null
        ctx.pushIter(ITER_ITEM, if (unpackCanonInMapKey(flagsObj)) 1 else 0, 0, 0L, v, null)
        return p
    }

    private fun stepCanonEmitScratchDynamic(
        ctx: EncoderContext,
        top: Int,
        targetScratch: CanonicalScratch,
    ) {
        val j = ctx.iterIdx[top]
        val count = ctx.iterCount[top]
        val extra = ctx.iterExtra[top]
        val keyScratch = ctx.iterObj1[top] as CanonicalScratch
        val flagsObj = ctx.iterObj2[top]
        if (j + 1 >= count) {
            ctx.objClearAndPop(top)
        } else {
            ctx.iterIdx[top] = j + 1
        }
        val baseSlot = extra.toInt()
        val slot = if (unpackCanonPreserveOrder(flagsObj)) baseSlot + j else keyScratch.order[baseSlot + j]
        val kStart = keyScratch.starts[slot]
        val kLen = keyScratch.ends[slot] - kStart
        if (kLen > 0) {
            val dstPos = targetScratch.reserveBytes(kLen)
            System.arraycopy(keyScratch.buf, kStart, targetScratch.buf, dstPos, kLen)
        }
        val v = keyScratch.values[slot]!!
        keyScratch.values[slot] = null
        ctx.pushIter(ITER_ITEM, if (unpackCanonInMapKey(flagsObj)) 1 else 0, 0, 0L, v, null)
    }

    private fun writeIterativeItemByteArray(
        ctx: EncoderContext,
        cur: CborDataItem,
        curInMapKey: Boolean,
        dst: ByteArray,
        dstSeg: MemorySegment,
        pos: Int,
    ): Int {
        if (cur.canEmitLockedRawSlice() && cur.hasCompleteRawSlice()) {
            return writeCompleteRawSliceToByteArray(cur, dst, dstSeg, pos)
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
                    config.allowDuplicateMapKeys,
                )
        if (retainSlices && !bypassZero && cur.hasCompleteRawSlice()) {
            return writeCompleteRawSliceToByteArray(cur, dst, dstSeg, pos)
        }
        if (config.normalizeBignums && cur.tag != null) {
            if (!ctx.replayPass) CborBignum.validateNormalizableTagChain(cur)
            if (cur is CborByteString &&
                !(cur.chunked && cur.preserveChunkedFraming) &&
                (cur.tag.ulongValue == 2uL || cur.tag.ulongValue == 3uL)
            ) {
                return writeNormalizedBignumByteArray(ctx, cur, cur.tag, retainSlices, dst, dstSeg, pos)
            }
        }
        val pAfterTags = writeTagChainByteArray(ctx, cur.tag, retainSlices, dst, dstSeg, pos)
        if (retainSlices && !bypassZero && cur.hasRawWire) {
            return cur.writeRawWireToByteArray(dst, pAfterTags)
        }
        return when (cur) {
            is CborInteger -> writeHeaderByteArray(dst, dstSeg, pAfterTags, cur.majorType.value, cur.ulongValue)
            is CborByteString -> writeByteStringBodyByteArray(ctx, cur, config, retainSlices, dst, dstSeg, pAfterTags)
            is CborTextString -> writeTextStringBodyByteArray(ctx, cur, config, retainSlices, dst, dstSeg, pAfterTags)
            is CborSimpleValue -> writeSimpleValueBodyByteArray(cur, dst, pAfterTags)
            is CborFloat -> writeFloatBodyByteArray(ctx, cur, curInMapKey, config, dst, dstSeg, pAfterTags)
            is CborArray, is CborMap -> enqueueContainerIterativeByteArray(ctx, cur, curInMapKey, dst, dstSeg, pAfterTags)
        }
    }

    private fun writeIterativeItemSegment(
        ctx: EncoderContext,
        cur: CborDataItem,
        curInMapKey: Boolean,
        dst: MemorySegment,
        pos: Long,
    ): Long {
        if (cur.canEmitLockedRawSlice() && cur.hasCompleteRawSlice()) {
            return writeCompleteRawSliceToSegment(cur, dst, pos)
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
                    config.allowDuplicateMapKeys,
                )
        if (retainSlices && !bypassZero && cur.hasCompleteRawSlice()) {
            return writeCompleteRawSliceToSegment(cur, dst, pos)
        }
        if (config.normalizeBignums && cur.tag != null) {
            if (!ctx.replayPass) CborBignum.validateNormalizableTagChain(cur)
            if (cur is CborByteString &&
                !(cur.chunked && cur.preserveChunkedFraming) &&
                (cur.tag.ulongValue == 2uL || cur.tag.ulongValue == 3uL)
            ) {
                return writeNormalizedBignumSegment(ctx, cur, cur.tag, retainSlices, dst, pos)
            }
        }
        val pAfterTags = writeTagChainSegment(ctx, cur.tag, retainSlices, dst, pos)
        if (retainSlices && !bypassZero && cur.hasRawWire) {
            return cur.writeRawWireToSegment(dst, pAfterTags)
        }
        return when (cur) {
            is CborInteger -> writeHeaderSegment(dst, pAfterTags, cur.majorType.value, cur.ulongValue)
            is CborByteString -> writeByteStringBodySegment(ctx, cur, config, retainSlices, dst, pAfterTags)
            is CborTextString -> writeTextStringBodySegment(ctx, cur, config, retainSlices, dst, pAfterTags)
            is CborSimpleValue -> writeSimpleValueBodySegment(cur, dst, pAfterTags)
            is CborFloat -> writeFloatBodySegment(ctx, cur, curInMapKey, config, dst, pAfterTags)
            is CborArray, is CborMap -> enqueueContainerIterativeSegment(ctx, cur, curInMapKey, dst, pAfterTags)
        }
    }

    private fun writeIterativeItemSegmentChecked(
        ctx: EncoderContext,
        cur: CborDataItem,
        curInMapKey: Boolean,
        dst: MemorySegment,
        pos: Long,
        limitPos: Long,
    ): Long {
        if (cur.canEmitLockedRawSlice() && cur.hasCompleteRawSlice()) {
            return writeCompleteRawSliceToSegmentChecked(cur, dst, pos, limitPos)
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
                    config.allowDuplicateMapKeys,
                )
        if (retainSlices && !bypassZero && cur.hasCompleteRawSlice()) {
            return writeCompleteRawSliceToSegmentChecked(cur, dst, pos, limitPos)
        }
        if (config.normalizeBignums && cur.tag != null) {
            CborBignum.validateNormalizableTagChain(cur)
            if (
                cur is CborByteString &&
                !(cur.chunked && cur.preserveChunkedFraming) &&
                (cur.tag.ulongValue == 2uL || cur.tag.ulongValue == 3uL)
            ) {
                return writeNormalizedBignumSegmentChecked(ctx, cur, cur.tag, retainSlices, dst, pos, limitPos)
            }
        }
        val pAfterTags = writeTagChainSegmentChecked(ctx, cur.tag, retainSlices, dst, pos, limitPos)
        if (retainSlices && !bypassZero && cur.hasRawWire) {
            val rawLen = cur.rawByteSizeOrNull()!!
            ensureSegmentRoom(pAfterTags, limitPos, rawLen)
            return cur.writeRawWireToSegment(dst, pAfterTags)
        }
        return when (cur) {
            is CborInteger -> writeHeaderSegmentChecked(dst, pAfterTags, limitPos, cur.majorType.value, cur.ulongValue)
            is CborByteString -> writeByteStringBodySegmentChecked(cur, config, retainSlices, dst, pAfterTags, limitPos)
            is CborTextString -> writeTextStringBodySegmentChecked(cur, config, retainSlices, dst, pAfterTags, limitPos)
            is CborSimpleValue -> writeSimpleValueBodySegmentChecked(cur, dst, pAfterTags, limitPos)
            is CborFloat -> writeFloatBodySegmentChecked(cur, curInMapKey, config, dst, pAfterTags, limitPos)
            is CborArray, is CborMap -> enqueueContainerIterativeSegmentChecked(ctx, cur, curInMapKey, dst, pAfterTags, limitPos)
        }
    }

    private fun writeIterativeItemScratchDynamic(
        ctx: EncoderContext,
        cur: CborDataItem,
        curInMapKey: Boolean,
        scratch: CanonicalScratch,
    ) {
        if (cur is CborArray || cur is CborMap) {
            if (cur.canEmitLockedRawSlice() && cur.hasCompleteRawSlice()) {
                val total = rawCompleteSliceLength(cur)
                if (total > Int.MAX_VALUE.toLong()) throw CborException("Canonical map key length exceeds JVM ByteArray limit")
                val p = scratch.reserveBytes(total.toInt())
                writeCompleteRawSliceToByteArray(cur, scratch.buf, scratch.seg, p)
                return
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
                        config.allowDuplicateMapKeys,
                    )
            if (retainSlices && !bypassZero && cur.hasCompleteRawSlice()) {
                val total = rawCompleteSliceLength(cur)
                if (total > Int.MAX_VALUE.toLong()) throw CborException("Canonical map key length exceeds JVM ByteArray limit")
                val p = scratch.reserveBytes(total.toInt())
                writeCompleteRawSliceToByteArray(cur, scratch.buf, scratch.seg, p)
                return
            }
            writeTagChainToScratchDynamic(ctx, cur.tag, retainSlices, scratch)
            if (retainSlices && !bypassZero && cur.hasRawWire) {
                val rawLen = cur.rawByteSizeOrNull()!!
                if (rawLen > Int.MAX_VALUE.toLong()) throw CborException("Canonical map key length exceeds JVM ByteArray limit")
                val p = scratch.reserveBytes(rawLen.toInt())
                cur.writeRawWireToByteArray(scratch.buf, p)
                return
            }
            enqueueContainerIterativeScratchDynamic(ctx, cur, curInMapKey, scratch)
            return
        }
        writeItemToScratchDynamic(ctx, cur, curInMapKey, scratch, 0)
    }

    private fun enqueueContainerIterativeByteArray(
        ctx: EncoderContext,
        cur: CborDataItem,
        curInMapKey: Boolean,
        dst: ByteArray,
        dstSeg: MemorySegment,
        pos: Int,
    ): Int {
        val config = ctx.config
        val inKeyInt = if (curInMapKey) 1 else 0
        val inKeyLong = if (curInMapKey) 1L else 0L
        if (cur is CborArray) {
            cur.ensureMaterializedForRead()
            val indefinite = cur.chunked && (!config.definiteLengthsOnly || cur.preserveIndefiniteFraming)
            val arr = cur.rawArrayOrNull()
            val sz = arr?.size ?: cur.rawListOrNull()!!.size
            val p =
                if (indefinite) {
                    dst[pos] = 0x9f.toByte()
                    ctx.pushIter(ITER_RAW_BYTE, 0xff, 0, 0L, null, null)
                    pos + 1
                } else {
                    writeContainerHeaderByteArray(dst, dstSeg, pos, 4, sz.toULong(), cur.headerWidthIndicator, ctx.retainSlices)
                }
            if (sz > 0) {
                if (arr != null) {
                    ctx.pushIter(ITER_ARRAY_ARR, 0, sz, inKeyLong, arr, null)
                } else {
                    ctx.pushIter(ITER_ARRAY_LIST, 0, sz, inKeyLong, cur.rawListOrNull()!!, null)
                }
            }
            return p
        }
        val map = cur as CborMap
        val rawPairs = map.internalEntryPairs()
        if (config.canonicalMode == CanonicalMode.NONE) {
            val indefinite = map.chunked && !config.definiteLengthsOnly
            if (rawPairs != null) {
                val p =
                    if (indefinite) {
                        dst[pos] = 0xbf.toByte()
                        ctx.pushIter(ITER_RAW_BYTE, 0xff, 0, 0L, null, null)
                        pos + 1
                    } else {
                        writeContainerHeaderByteArray(dst, dstSeg, pos, 5, rawPairs.size.toULong(), map.headerWidthIndicator, ctx.retainSlices)
                    }
                if (rawPairs.isNotEmpty()) ctx.pushIter(ITER_MAP_PAIRS, 0, rawPairs.size, inKeyLong, rawPairs, null)
                return p
            }
            val kvs = map.flatKvsOrNull()
            if (kvs != null) {
                val count = kvs.size ushr 1
                val p =
                    if (indefinite) {
                        dst[pos] = 0xbf.toByte()
                        ctx.pushIter(ITER_RAW_BYTE, 0xff, 0, 0L, null, null)
                        pos + 1
                    } else {
                        writeContainerHeaderByteArray(dst, dstSeg, pos, 5, count.toULong(), map.headerWidthIndicator, ctx.retainSlices)
                    }
                if (count > 0) ctx.pushIter(ITER_MAP_FLAT, 0, count, inKeyLong, kvs, null)
                return p
            }
            val entries = map.mapStorageOrNull()!!
            val p =
                if (indefinite) {
                    dst[pos] = 0xbf.toByte()
                    ctx.pushIter(ITER_RAW_BYTE, 0xff, 0, 0L, null, null)
                    pos + 1
                } else {
                    writeContainerHeaderByteArray(dst, dstSeg, pos, 5, entries.size.toULong(), map.headerWidthIndicator, ctx.retainSlices)
                }
            pushPlainMapEntriesToStack(ctx, entries, inKeyInt)
            return p
        }
        val flatKvs = if (rawPairs == null) map.flatKvsOrNull() else null
        val entriesMap = if (rawPairs == null && flatKvs == null) map.mapStorageOrNull() else null
        val count = rawPairs?.size ?: if (flatKvs != null) flatKvs.size ushr 1 else entriesMap!!.size
        if (count == 0) {
            dst[pos] = 0xa0.toByte()
            return pos + 1
        }
        if (count == 1) {
            dst[pos] = 0xa1.toByte()
            pushSingleMapEntryToStack(ctx, rawPairs, flatKvs, entriesMap, inKeyInt)
            return pos + 1
        }
        if (entriesMap != null && CanonicalKeyCompare.canStreamCanonicalMapDirectly(map, entriesMap, config)) {
            val p = writeHeaderByteArray(dst, dstSeg, pos, 5, count.toULong())
            pushPlainMapEntriesToStack(ctx, entriesMap, inKeyInt)
            return p
        }
        pushCanonicalMapIterative(ctx, map, rawPairs, flatKvs, entriesMap, count, curInMapKey, ctx.acquireScratch())
        return writeHeaderByteArray(dst, dstSeg, pos, 5, count.toULong())
    }

    private fun enqueueContainerIterativeSegment(
        ctx: EncoderContext,
        cur: CborDataItem,
        curInMapKey: Boolean,
        dst: MemorySegment,
        pos: Long,
    ): Long {
        val config = ctx.config
        val inKeyInt = if (curInMapKey) 1 else 0
        val inKeyLong = if (curInMapKey) 1L else 0L
        if (cur is CborArray) {
            cur.ensureMaterializedForRead()
            val indefinite = cur.chunked && (!config.definiteLengthsOnly || cur.preserveIndefiniteFraming)
            val arr = cur.rawArrayOrNull()
            val sz = arr?.size ?: cur.rawListOrNull()!!.size
            val p =
                if (indefinite) {
                    dst.set(ValueLayout.JAVA_BYTE, pos, 0x9f.toByte())
                    ctx.pushIter(ITER_RAW_BYTE, 0xff, 0, 0L, null, null)
                    pos + 1L
                } else {
                    writeContainerHeaderSegment(dst, pos, 4, sz.toULong(), cur.headerWidthIndicator, ctx.retainSlices)
                }
            if (sz > 0) {
                if (arr != null) {
                    ctx.pushIter(ITER_ARRAY_ARR, 0, sz, inKeyLong, arr, null)
                } else {
                    ctx.pushIter(ITER_ARRAY_LIST, 0, sz, inKeyLong, cur.rawListOrNull()!!, null)
                }
            }
            return p
        }
        val map = cur as CborMap
        val rawPairs = map.internalEntryPairs()
        if (config.canonicalMode == CanonicalMode.NONE) {
            val indefinite = map.chunked && !config.definiteLengthsOnly
            if (rawPairs != null) {
                val p =
                    if (indefinite) {
                        dst.set(ValueLayout.JAVA_BYTE, pos, 0xbf.toByte())
                        ctx.pushIter(ITER_RAW_BYTE, 0xff, 0, 0L, null, null)
                        pos + 1L
                    } else {
                        writeContainerHeaderSegment(dst, pos, 5, rawPairs.size.toULong(), map.headerWidthIndicator, ctx.retainSlices)
                    }
                if (rawPairs.isNotEmpty()) ctx.pushIter(ITER_MAP_PAIRS, 0, rawPairs.size, inKeyLong, rawPairs, null)
                return p
            }
            val kvs = map.flatKvsOrNull()
            if (kvs != null) {
                val count = kvs.size ushr 1
                val p =
                    if (indefinite) {
                        dst.set(ValueLayout.JAVA_BYTE, pos, 0xbf.toByte())
                        ctx.pushIter(ITER_RAW_BYTE, 0xff, 0, 0L, null, null)
                        pos + 1L
                    } else {
                        writeContainerHeaderSegment(dst, pos, 5, count.toULong(), map.headerWidthIndicator, ctx.retainSlices)
                    }
                if (count > 0) ctx.pushIter(ITER_MAP_FLAT, 0, count, inKeyLong, kvs, null)
                return p
            }
            val entries = map.mapStorageOrNull()!!
            val p =
                if (indefinite) {
                    dst.set(ValueLayout.JAVA_BYTE, pos, 0xbf.toByte())
                    ctx.pushIter(ITER_RAW_BYTE, 0xff, 0, 0L, null, null)
                    pos + 1L
                } else {
                    writeContainerHeaderSegment(dst, pos, 5, entries.size.toULong(), map.headerWidthIndicator, ctx.retainSlices)
                }
            pushPlainMapEntriesToStack(ctx, entries, inKeyInt)
            return p
        }
        val flatKvs = if (rawPairs == null) map.flatKvsOrNull() else null
        val entriesMap = if (rawPairs == null && flatKvs == null) map.mapStorageOrNull() else null
        val count = rawPairs?.size ?: if (flatKvs != null) flatKvs.size ushr 1 else entriesMap!!.size
        if (count == 0) {
            dst.set(ValueLayout.JAVA_BYTE, pos, 0xa0.toByte())
            return pos + 1L
        }
        if (count == 1) {
            dst.set(ValueLayout.JAVA_BYTE, pos, 0xa1.toByte())
            pushSingleMapEntryToStack(ctx, rawPairs, flatKvs, entriesMap, inKeyInt)
            return pos + 1L
        }
        if (entriesMap != null && CanonicalKeyCompare.canStreamCanonicalMapDirectly(map, entriesMap, config)) {
            val p = writeHeaderSegment(dst, pos, 5, count.toULong())
            pushPlainMapEntriesToStack(ctx, entriesMap, inKeyInt)
            return p
        }
        pushCanonicalMapIterative(ctx, map, rawPairs, flatKvs, entriesMap, count, curInMapKey, ctx.acquireScratch())
        return writeHeaderSegment(dst, pos, 5, count.toULong())
    }

    private fun enqueueContainerIterativeSegmentChecked(
        ctx: EncoderContext,
        cur: CborDataItem,
        curInMapKey: Boolean,
        dst: MemorySegment,
        pos: Long,
        limitPos: Long,
    ): Long {
        val config = ctx.config
        val inKeyInt = if (curInMapKey) 1 else 0
        val inKeyLong = if (curInMapKey) 1L else 0L
        if (cur is CborArray) {
            cur.ensureMaterializedForRead()
            val indefinite = cur.chunked && (!config.definiteLengthsOnly || cur.preserveIndefiniteFraming)
            val arr = cur.rawArrayOrNull()
            val sz = arr?.size ?: cur.rawListOrNull()!!.size
            val p =
                if (indefinite) {
                    ensureSegmentRoom(pos, limitPos, 1L)
                    dst.set(ValueLayout.JAVA_BYTE, pos, 0x9f.toByte())
                    ctx.pushIter(ITER_RAW_BYTE, 0xff, 0, 0L, null, null)
                    pos + 1L
                } else {
                    writeContainerHeaderSegmentChecked(dst, pos, limitPos, 4, sz.toULong(), cur.headerWidthIndicator, ctx.retainSlices)
                }
            if (sz > 0) {
                if (arr != null) {
                    ctx.pushIter(ITER_ARRAY_ARR, 0, sz, inKeyLong, arr, null)
                } else {
                    ctx.pushIter(ITER_ARRAY_LIST, 0, sz, inKeyLong, cur.rawListOrNull()!!, null)
                }
            }
            return p
        }
        val map = cur as CborMap
        val rawPairs = map.materializeStreamingPairsForEncoding()
        if (config.canonicalMode == CanonicalMode.NONE) {
            val indefinite = map.chunked && !config.definiteLengthsOnly
            val allowDuplicates = map.allowsDuplicateKeysUnder(config)
            if (rawPairs != null) {
                if (!allowDuplicates) {
                    validatePlainMapPairUniqueKeys(rawPairs, config.normalizeBignums, config.canonicalizeNaN, ctx.acquireSeenKeys(rawPairs.size))
                }
                val p =
                    if (indefinite) {
                        ensureSegmentRoom(pos, limitPos, 1L)
                        dst.set(ValueLayout.JAVA_BYTE, pos, 0xbf.toByte())
                        ctx.pushIter(ITER_RAW_BYTE, 0xff, 0, 0L, null, null)
                        pos + 1L
                    } else {
                        writeContainerHeaderSegmentChecked(dst, pos, limitPos, 5, rawPairs.size.toULong(), map.headerWidthIndicator, ctx.retainSlices)
                    }
                if (rawPairs.isNotEmpty()) ctx.pushIter(ITER_MAP_PAIRS, 0, rawPairs.size, inKeyLong, rawPairs, null)
                return p
            }
            map.ensureMaterializedForRead()
            val kvs = map.flatKvsOrNull()
            if (kvs != null) {
                val count = kvs.size ushr 1
                if (!allowDuplicates) {
                    validatePlainCborMapUniqueKeysFlat(map, kvs, config.normalizeBignums, config.canonicalizeNaN, ctx.acquireSeenKeys(count))
                }
                val p =
                    if (indefinite) {
                        ensureSegmentRoom(pos, limitPos, 1L)
                        dst.set(ValueLayout.JAVA_BYTE, pos, 0xbf.toByte())
                        ctx.pushIter(ITER_RAW_BYTE, 0xff, 0, 0L, null, null)
                        pos + 1L
                    } else {
                        writeContainerHeaderSegmentChecked(dst, pos, limitPos, 5, count.toULong(), map.headerWidthIndicator, ctx.retainSlices)
                    }
                if (count > 0) ctx.pushIter(ITER_MAP_FLAT, 0, count, inKeyLong, kvs, null)
                return p
            }
            val entries = map.mapStorageOrNull()!!
            if (!allowDuplicates) {
                validatePlainCborMapUniqueKeys(map, entries, config.normalizeBignums, config.canonicalizeNaN, ctx.acquireSeenKeys(entries.size))
            }
            val p =
                if (indefinite) {
                    ensureSegmentRoom(pos, limitPos, 1L)
                    dst.set(ValueLayout.JAVA_BYTE, pos, 0xbf.toByte())
                    ctx.pushIter(ITER_RAW_BYTE, 0xff, 0, 0L, null, null)
                    pos + 1L
                } else {
                    writeContainerHeaderSegmentChecked(dst, pos, limitPos, 5, entries.size.toULong(), map.headerWidthIndicator, ctx.retainSlices)
                }
            pushPlainMapEntriesToStack(ctx, entries, inKeyInt)
            return p
        }
        val flatKvs =
            if (rawPairs == null) {
                map.ensureMaterializedForRead()
                map.flatKvsOrNull()
            } else {
                null
            }
        val entriesMap = if (rawPairs == null && flatKvs == null) map.mapStorageOrNull() else null
        val count = rawPairs?.size ?: if (flatKvs != null) flatKvs.size ushr 1 else entriesMap!!.size
        if (count == 0) {
            ensureSegmentRoom(pos, limitPos, 1L)
            dst.set(ValueLayout.JAVA_BYTE, pos, 0xa0.toByte())
            return pos + 1L
        }
        if (count == 1) {
            ensureSegmentRoom(pos, limitPos, 1L)
            dst.set(ValueLayout.JAVA_BYTE, pos, 0xa1.toByte())
            pushSingleMapEntryToStack(ctx, rawPairs, flatKvs, entriesMap, inKeyInt)
            return pos + 1L
        }
        if (entriesMap != null && CanonicalKeyCompare.canStreamCanonicalMapDirectly(map, entriesMap, config)) {
            val p = writeHeaderSegmentChecked(dst, pos, limitPos, 5, count.toULong())
            pushPlainMapEntriesToStack(ctx, entriesMap, inKeyInt)
            return p
        }
        val p = writeHeaderSegmentChecked(dst, pos, limitPos, 5, count.toULong())
        pushCanonicalMapIterative(ctx, map, rawPairs, flatKvs, entriesMap, count, curInMapKey, ctx.acquireScratch())
        return p
    }

    private fun enqueueContainerIterativeScratchDynamic(
        ctx: EncoderContext,
        cur: CborDataItem,
        curInMapKey: Boolean,
        targetScratch: CanonicalScratch,
    ) {
        val config = ctx.config
        val inKeyInt = if (curInMapKey) 1 else 0
        val inKeyLong = if (curInMapKey) 1L else 0L
        if (cur is CborArray) {
            cur.ensureMaterializedForRead()
            val indefinite = cur.chunked && (!config.definiteLengthsOnly || cur.preserveIndefiniteFraming)
            val arr = cur.rawArrayOrNull()
            val sz = arr?.size ?: cur.rawListOrNull()!!.size
            if (indefinite) {
                targetScratch.buf[targetScratch.reserveBytes(1)] = 0x9f.toByte()
                ctx.pushIter(ITER_RAW_BYTE, 0xff, 0, 0L, null, null)
            } else {
                val p = targetScratch.ensureHeadroom(9)
                targetScratch.byteWatermark = writeHeaderByteArray(targetScratch.buf, targetScratch.seg, p, 4, sz.toULong())
            }
            if (sz > 0) {
                if (arr != null) {
                    ctx.pushIter(ITER_ARRAY_ARR, 0, sz, inKeyLong, arr, null)
                } else {
                    ctx.pushIter(ITER_ARRAY_LIST, 0, sz, inKeyLong, cur.rawListOrNull()!!, null)
                }
            }
            return
        }
        val map = cur as CborMap
        val rawPairs = map.materializeStreamingPairsForEncoding()
        if (config.canonicalMode == CanonicalMode.NONE) {
            val indefinite = map.chunked && !config.definiteLengthsOnly
            val allowDuplicates = map.allowsDuplicateKeysUnder(config)
            if (rawPairs != null) {
                if (!allowDuplicates) {
                    validatePlainMapPairUniqueKeys(rawPairs, config.normalizeBignums, config.canonicalizeNaN, ctx.acquireSeenKeys(rawPairs.size))
                }
                if (indefinite) {
                    targetScratch.buf[targetScratch.reserveBytes(1)] = 0xbf.toByte()
                    ctx.pushIter(ITER_RAW_BYTE, 0xff, 0, 0L, null, null)
                } else {
                    val p = targetScratch.ensureHeadroom(9)
                    targetScratch.byteWatermark = writeHeaderByteArray(targetScratch.buf, targetScratch.seg, p, 5, rawPairs.size.toULong())
                }
                if (rawPairs.isNotEmpty()) ctx.pushIter(ITER_MAP_PAIRS, 0, rawPairs.size, inKeyLong, rawPairs, null)
                return
            }
            map.ensureMaterializedForRead()
            val kvs = map.flatKvsOrNull()
            if (kvs != null) {
                val count = kvs.size ushr 1
                if (!allowDuplicates) {
                    validatePlainCborMapUniqueKeysFlat(map, kvs, config.normalizeBignums, config.canonicalizeNaN, ctx.acquireSeenKeys(count))
                }
                if (indefinite) {
                    targetScratch.buf[targetScratch.reserveBytes(1)] = 0xbf.toByte()
                    ctx.pushIter(ITER_RAW_BYTE, 0xff, 0, 0L, null, null)
                } else {
                    val p = targetScratch.ensureHeadroom(9)
                    targetScratch.byteWatermark = writeHeaderByteArray(targetScratch.buf, targetScratch.seg, p, 5, count.toULong())
                }
                if (count > 0) ctx.pushIter(ITER_MAP_FLAT, 0, count, inKeyLong, kvs, null)
                return
            }
            val entries = map.mapStorageOrNull()!!
            if (!allowDuplicates) {
                validatePlainCborMapUniqueKeys(map, entries, config.normalizeBignums, config.canonicalizeNaN, ctx.acquireSeenKeys(entries.size))
            }
            if (indefinite) {
                targetScratch.buf[targetScratch.reserveBytes(1)] = 0xbf.toByte()
                ctx.pushIter(ITER_RAW_BYTE, 0xff, 0, 0L, null, null)
            } else {
                val p = targetScratch.ensureHeadroom(9)
                targetScratch.byteWatermark = writeHeaderByteArray(targetScratch.buf, targetScratch.seg, p, 5, entries.size.toULong())
            }
            pushPlainMapEntriesToStack(ctx, entries, inKeyInt)
            return
        }
        val flatKvs =
            if (rawPairs == null) {
                map.ensureMaterializedForRead()
                map.flatKvsOrNull()
            } else {
                null
            }
        val entriesMap = if (rawPairs == null && flatKvs == null) map.mapStorageOrNull() else null
        val count = rawPairs?.size ?: if (flatKvs != null) flatKvs.size ushr 1 else entriesMap!!.size
        if (count == 0) {
            targetScratch.buf[targetScratch.reserveBytes(1)] = 0xa0.toByte()
            return
        }
        if (count == 1) {
            targetScratch.buf[targetScratch.reserveBytes(1)] = 0xa1.toByte()
            pushSingleMapEntryToStack(ctx, rawPairs, flatKvs, entriesMap, inKeyInt)
            return
        }
        if (entriesMap != null && CanonicalKeyCompare.canStreamCanonicalMapDirectly(map, entriesMap, config)) {
            val p = targetScratch.ensureHeadroom(9)
            targetScratch.byteWatermark = writeHeaderByteArray(targetScratch.buf, targetScratch.seg, p, 5, count.toULong())
            pushPlainMapEntriesToStack(ctx, entriesMap, inKeyInt)
            return
        }
        val p = targetScratch.ensureHeadroom(9)
        targetScratch.byteWatermark = writeHeaderByteArray(targetScratch.buf, targetScratch.seg, p, 5, count.toULong())
        pushCanonicalMapIterative(ctx, map, rawPairs, flatKvs, entriesMap, count, curInMapKey, CanonicalScratch())
    }

    private fun pushCanonicalMapIterative(
        ctx: EncoderContext,
        map: CborMap,
        rawPairs: List<Pair<CborDataItem, CborDataItem>>?,
        flatKvs: Array<CborDataItem>?,
        entriesMap: Map<CborDataItem, CborDataItem>?,
        count: Int,
        curInMapKey: Boolean,
        scratch: CanonicalScratch,
    ) {
        val baseByte = scratch.byteWatermark
        val baseSlot = scratch.slotWatermark
        val metaBase = if (ctx.replayPass) ctx.mapMetaPos else -1
        val endPacked = if (metaBase >= 0) ctx.mapMeta[metaBase] else 0L
        if (metaBase >= 0 && endPacked < 0L) {
            ctx.mapMetaPos = metaBase + 1
            val stagedBaseSlot = ((endPacked ushr 32) and 0x7fffffffL).toInt()
            val emitExtra = (-1L shl 32) or (stagedBaseSlot.toLong() and 0xffffffffL)
            ctx.pushIter(ITER_CANON_EMIT, 0, count, emitExtra, scratch, packCanonFlags(curInMapKey, map.preserveEntryOrder))
            return
        }
        val hasSubtreeState =
            metaBase >= 0 &&
                ((endPacked ushr 32).toInt() != ctx.tapePos || endPacked.toInt() != metaBase + 1 + count * 3)
        var prepared = false
        try {
            prepareCanonicalMapInScratch(
                ctx = ctx,
                cur = map,
                rawPairs = rawPairs,
                flatKvs = flatKvs,
                entriesMap = entriesMap,
                count = count,
                scratch = scratch,
                baseSlot = baseSlot,
                depth = MAX_RECURSION_DEPTH,
                metaBase = metaBase,
                hasSubtreeState = hasSubtreeState,
            )
            prepared = true
        } finally {
            if (!prepared) {
                if (baseSlot < scratch.values.size) {
                    Arrays.fill(scratch.values, baseSlot, minOf(baseSlot + count, scratch.values.size), null)
                }
                scratch.slotWatermark = baseSlot
                scratch.byteWatermark = baseByte
            }
        }
        if (metaBase >= 0 && !hasSubtreeState) {
            ctx.mapMetaPos = endPacked.toInt()
        }
        val cleanupExtra = if (hasSubtreeState) endPacked else -1L
        val emitMeta = if (hasSubtreeState) metaBase else -1
        val emitExtra = ((emitMeta.toLong() and 0xffffffffL) shl 32) or (baseSlot.toLong() and 0xffffffffL)
        ctx.pushIter(ITER_CANON_CLEANUP, baseSlot, baseByte, cleanupExtra, scratch, null)
        ctx.pushIter(ITER_CANON_EMIT, 0, count, emitExtra, scratch, packCanonFlags(curInMapKey, map.preserveEntryOrder))
    }

    // --- Leaf & Primitive Writers (ByteArray, MemorySegment, & Checked MemorySegment) ---

    private fun writeTagChainByteArray(
        ctx: EncoderContext?,
        tag: CborTag?,
        retainSlices: Boolean,
        dst: ByteArray,
        dstSeg: MemorySegment,
        startPos: Int,
    ): Int {
        if (tag == null) return startPos
        val parent = tag.tag
        if (parent == null) {
            if (retainSlices && tag.hasRawWire) {
                return tag.writeRawWireToByteArray(dst, startPos)
            }
            return writeHeaderByteArray(dst, dstSeg, startPos, 6, tag.ulongValue)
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
                    writeHeaderByteArray(dst, dstSeg, p, 6, t.ulongValue)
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

    private fun writeTagChainSegmentChecked(
        ctx: EncoderContext?,
        tag: CborTag?,
        retainSlices: Boolean,
        dst: MemorySegment,
        startPos: Long,
        limitPos: Long,
    ): Long {
        if (tag == null) return startPos
        val parent = tag.tag
        if (parent == null) {
            if (retainSlices && tag.hasRawWire) {
                val tLen = tag.rawByteSizeOrNull()!!
                ensureSegmentRoom(startPos, limitPos, tLen)
                return tag.writeRawWireToSegment(dst, startPos)
            }
            return writeHeaderSegmentChecked(dst, startPos, limitPos, 6, tag.ulongValue)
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
                    val tLen = t.rawByteSizeOrNull()!!
                    ensureSegmentRoom(p, limitPos, tLen)
                    t.writeRawWireToSegment(dst, p)
                } else {
                    writeHeaderSegmentChecked(dst, p, limitPos, 6, t.ulongValue)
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
        dstSeg: MemorySegment,
        pos: Int,
    ): Int {
        val cached = cur.cachedBufferOrNull()
        if (cached != null) {
            val lenLong = cached.limit
            val p = writeHeaderByteArray(dst, dstSeg, pos, 2, lenLong.toULong())
            val len = lenLong.toInt()
            if (len > 0) {
                MemorySegment.copy(cached.internalSegment(), ValueLayout.JAVA_BYTE, 0L, dst, p, len)
            }
            return p + len
        }
        val rawArr = cur.rawPayloadByteArrayOrNull()
        if (rawArr != null) {
            val len = cur.rawPayloadByteArrayLength()
            val p = writeHeaderByteArray(dst, dstSeg, pos, 2, len.toULong())
            if (len > 0) {
                System.arraycopy(rawArr, cur.rawPayloadByteArrayOffset(), dst, p, len)
            }
            return p + len
        }
        val encoded = requireNotNull(cur.cbor) { "buffer or cbor must be non-null" }
        val offset = definiteStringPayloadOffset(encoded, "Invalid byte string header")
        val lenLong = encoded.byteSize() - offset
        val p = writeHeaderByteArray(dst, dstSeg, pos, 2, lenLong.toULong())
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

    private fun writeDefiniteByteStringSegmentChecked(
        cur: CborByteString,
        dst: MemorySegment,
        pos: Long,
        limitPos: Long,
    ): Long {
        val cached = cur.cachedBufferOrNull()
        if (cached != null) {
            val len = cached.limit
            val p = writeHeaderSegmentChecked(dst, pos, limitPos, 2, len.toULong())
            ensureSegmentRoom(p, limitPos, len)
            if (len > 0L) {
                MemorySegment.copy(cached.internalSegment(), 0L, dst, p, len)
            }
            return p + len
        }
        val rawArr = cur.rawPayloadByteArrayOrNull()
        if (rawArr != null) {
            val len = cur.rawPayloadByteArrayLength()
            val p = writeHeaderSegmentChecked(dst, pos, limitPos, 2, len.toULong())
            ensureSegmentRoom(p, limitPos, len.toLong())
            if (len > 0) {
                MemorySegment.copy(rawArr, cur.rawPayloadByteArrayOffset(), dst, ValueLayout.JAVA_BYTE, p, len)
            }
            return p + len.toLong()
        }
        val encoded = requireNotNull(cur.cbor) { "buffer or cbor must be non-null" }
        val offset = definiteStringPayloadOffset(encoded, "Invalid byte string header")
        val len = encoded.byteSize() - offset
        val p = writeHeaderSegmentChecked(dst, pos, limitPos, 2, len.toULong())
        ensureSegmentRoom(p, limitPos, len)
        if (len > 0L) {
            MemorySegment.copy(encoded, offset, dst, p, len)
        }
        return p + len
    }

    private fun writeByteStringBodyByteArray(
        ctx: EncoderContext,
        cur: CborByteString,
        config: CborEncoderConfig,
        retainSlices: Boolean,
        dst: ByteArray,
        dstSeg: MemorySegment,
        pos: Int,
    ): Int {
        if (!cur.chunked) {
            return writeDefiniteByteStringByteArray(cur, dst, dstSeg, pos)
        }
        val chunks = cur.previewChunks()
        if (!config.definiteLengthsOnly || cur.preserveChunkedFraming) {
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
                        writeDefiniteByteStringByteArray(chunk, dst, dstSeg, p)
                    }
            }
            dst[p++] = 0xff.toByte()
            return p
        }
        val totalPayload =
            if (ctx.replayPass) {
                ctx.readTape()
            } else {
                var sum = 0L
                for (i in 0 until chunks.size) sum += definitePayloadLengthByteString(chunks[i])
                sum
            }
        var p = writeHeaderByteArray(dst, dstSeg, pos, 2, totalPayload.toULong())
        for (i in 0 until chunks.size) {
            p = copyDefiniteByteStringPayloadToByteArray(chunks[i], dst, p)
        }
        return p
    }

    private fun writeByteStringBodySegment(
        ctx: EncoderContext,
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
        if (!config.definiteLengthsOnly || cur.preserveChunkedFraming) {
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
        val totalPayload =
            if (ctx.replayPass) {
                ctx.readTape()
            } else {
                var sum = 0L
                for (i in 0 until chunks.size) sum += definitePayloadLengthByteString(chunks[i])
                sum
            }
        var p = writeHeaderSegment(dst, pos, 2, totalPayload.toULong())
        for (i in 0 until chunks.size) {
            p = copyDefiniteByteStringPayloadToSegment(chunks[i], dst, p)
        }
        return p
    }

    private fun writeByteStringBodySegmentChecked(
        cur: CborByteString,
        config: CborEncoderConfig,
        retainSlices: Boolean,
        dst: MemorySegment,
        pos: Long,
        limitPos: Long,
    ): Long {
        if (!cur.chunked) {
            return writeDefiniteByteStringSegmentChecked(cur, dst, pos, limitPos)
        }
        val chunks = cur.previewChunks()
        if (!config.definiteLengthsOnly || cur.preserveChunkedFraming) {
            ensureSegmentRoom(pos, limitPos, 1L)
            var p = pos
            dst.set(ValueLayout.JAVA_BYTE, p++, 0x5f.toByte())
            for (i in 0 until chunks.size) {
                val chunk = chunks[i]
                if (chunk.chunked || chunk.tag != null) {
                    throw CborException("Byte string chunks must be untagged and definite")
                }
                val chunkSlice = if (retainSlices) chunk.cbor else null
                p =
                    if (chunkSlice != null) {
                        val cLen = chunkSlice.byteSize()
                        ensureSegmentRoom(p, limitPos, cLen)
                        if (cLen > 0L) MemorySegment.copy(chunkSlice, 0L, dst, p, cLen)
                        p + cLen
                    } else {
                        writeDefiniteByteStringSegmentChecked(chunk, dst, p, limitPos)
                    }
            }
            ensureSegmentRoom(p, limitPos, 1L)
            dst.set(ValueLayout.JAVA_BYTE, p++, 0xff.toByte())
            return p
        }
        var totalPayload = 0L
        for (i in 0 until chunks.size) {
            val chunk = chunks[i]
            if (chunk.chunked || chunk.tag != null) {
                throw CborException("Byte string chunks must be untagged and definite")
            }
            totalPayload = addExactSize(totalPayload, definitePayloadLengthByteString(chunk))
        }
        var p = writeHeaderSegmentChecked(dst, pos, limitPos, 2, totalPayload.toULong())
        ensureSegmentRoom(p, limitPos, totalPayload)
        for (i in 0 until chunks.size) {
            p = copyDefiniteByteStringPayloadToSegment(chunks[i], dst, p)
        }
        return p
    }

    private fun writeDefiniteTextByteArray(
        cur: CborTextString,
        dst: ByteArray,
        dstSeg: MemorySegment,
        pos: Int,
    ): Int {
        val cached = cur.cachedBufferOrNull()
        if (cached != null) {
            val lenLong = cached.limit
            val p = writeHeaderByteArray(dst, dstSeg, pos, 3, lenLong.toULong())
            val len = lenLong.toInt()
            if (len > 0) {
                MemorySegment.copy(cached.internalSegment(), ValueLayout.JAVA_BYTE, 0L, dst, p, len)
            }
            return p + len
        }
        val rawArr = cur.rawPayloadByteArrayOrNull()
        if (rawArr != null) {
            val len = cur.rawPayloadByteArrayLength()
            val p = writeHeaderByteArray(dst, dstSeg, pos, 3, len.toULong())
            if (len > 0) {
                System.arraycopy(rawArr, cur.rawPayloadByteArrayOffset(), dst, p, len)
            }
            return p + len
        }
        val encoded = cur.cbor
        if (encoded != null) {
            val offset = definiteStringPayloadOffset(encoded, "Invalid text string header")
            val lenLong = encoded.byteSize() - offset
            val p = writeHeaderByteArray(dst, dstSeg, pos, 3, lenLong.toULong())
            val len = lenLong.toInt()
            if (len > 0) {
                MemorySegment.copy(encoded, ValueLayout.JAVA_BYTE, offset, dst, p, len)
            }
            return p + len
        }
        val text = requireNotNull(cur.cachedValueOrNull()) { "value or cbor must be non-null" }
        var lenLong = cur.cachedUtf8LengthOrNegative()
        if (lenLong < 0L) {
            lenLong = utf8ByteLength(text)
            cur.cacheUtf8Length(lenLong)
        }
        val p = writeHeaderByteArray(dst, dstSeg, pos, 3, lenLong.toULong())
        return if (lenLong == text.length.toLong()) {
            writeAsciiToByteArray(text, dst, p)
        } else {
            writeUtf8ToByteArray(text, dst, p)
        }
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
        var len = cur.cachedUtf8LengthOrNegative()
        if (len < 0L) {
            len = utf8ByteLength(text)
            cur.cacheUtf8Length(len)
        }
        val p = writeHeaderSegment(dst, pos, 3, len.toULong())
        return if (len == text.length.toLong()) {
            writeAsciiToSegment(text, dst, p)
        } else {
            writeUtf8ToSegment(text, dst, p)
        }
    }

    private fun writeDefiniteTextSegmentChecked(
        cur: CborTextString,
        dst: MemorySegment,
        pos: Long,
        limitPos: Long,
    ): Long {
        val cached = cur.cachedBufferOrNull()
        if (cached != null) {
            val len = cached.limit
            val p = writeHeaderSegmentChecked(dst, pos, limitPos, 3, len.toULong())
            ensureSegmentRoom(p, limitPos, len)
            if (len > 0L) {
                MemorySegment.copy(cached.internalSegment(), 0L, dst, p, len)
            }
            return p + len
        }
        val rawArr = cur.rawPayloadByteArrayOrNull()
        if (rawArr != null) {
            val len = cur.rawPayloadByteArrayLength()
            val p = writeHeaderSegmentChecked(dst, pos, limitPos, 3, len.toULong())
            ensureSegmentRoom(p, limitPos, len.toLong())
            if (len > 0) {
                MemorySegment.copy(rawArr, cur.rawPayloadByteArrayOffset(), dst, ValueLayout.JAVA_BYTE, p, len)
            }
            return p + len.toLong()
        }
        val encoded = cur.cbor
        if (encoded != null) {
            val offset = definiteStringPayloadOffset(encoded, "Invalid text string header")
            val len = encoded.byteSize() - offset
            val p = writeHeaderSegmentChecked(dst, pos, limitPos, 3, len.toULong())
            ensureSegmentRoom(p, limitPos, len)
            if (len > 0L) {
                MemorySegment.copy(encoded, offset, dst, p, len)
            }
            return p + len
        }
        val text = requireNotNull(cur.cachedValueOrNull()) { "value or cbor must be non-null" }
        val cachedUtf8 = cur.cachedUtf8LengthOrNegative()
        if (cachedUtf8 >= 0L) {
            val p = writeHeaderSegmentChecked(dst, pos, limitPos, 3, cachedUtf8.toULong())
            ensureSegmentRoom(p, limitPos, cachedUtf8)
            return if (cachedUtf8 == text.length.toLong()) {
                writeAsciiToSegment(text, dst, p)
            } else {
                writeUtf8ToSegment(text, dst, p)
            }
        }
        return writeStringCborSingleScanToSegmentChecked(cur, text, dst, pos, limitPos)
    }

    private fun writeStringCborSingleScanToSegmentChecked(
        cur: CborTextString?,
        text: String,
        dst: MemorySegment,
        pos: Long,
        limitPos: Long,
    ): Long {
        val n = text.length
        val initHdr = headerSizeLong(n.toULong())
        val rem = limitPos - pos
        val worstCase = 9L + n.toLong() * 3L
        if (rem >= worstCase) {
            val payloadStart = pos + initHdr
            var p = payloadStart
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
                    code <= 0xDBFF -> {
                        if (i >= n) throw CborException("Invalid UTF-8 string in CborTextString")
                        val low = text[i++].code
                        if (low < 0xDC00 || low > 0xDFFF) throw CborException("Invalid UTF-8 string in CborTextString")
                        val cp = ((code - 0xD800) shl 10) + (low - 0xDC00) + 0x10000
                        dst.set(ValueLayout.JAVA_BYTE, p++, (0xF0 or (cp ushr 18)).toByte())
                        dst.set(ValueLayout.JAVA_BYTE, p++, (0x80 or ((cp ushr 12) and 0x3F)).toByte())
                        dst.set(ValueLayout.JAVA_BYTE, p++, (0x80 or ((cp ushr 6) and 0x3F)).toByte())
                        dst.set(ValueLayout.JAVA_BYTE, p++, (0x80 or (cp and 0x3F)).toByte())
                    }
                    else -> throw CborException("Invalid UTF-8 string in CborTextString")
                }
            }
            val utf8Len = p - payloadStart
            if (cur != null && !cur.chunked) {
                cur.cacheUtf8Length(utf8Len)
            }
            val actualHdr = headerSizeLong(utf8Len.toULong())
            if (actualHdr > initHdr) {
                MemorySegment.copy(dst, payloadStart, dst, pos + actualHdr, utf8Len)
            }
            writeHeaderSegment(dst, pos, 3, utf8Len.toULong())
            return pos + actualHdr + utf8Len
        }

        // Tight-buffer single-scan path with exact boundary backpatching (23->24, 255->256, 65535->65536, 4294967295->4294967296)
        ensureSegmentRoom(pos, limitPos, initHdr + n.toLong())
        var curHdr = initHdr
        var nextBoundary = maxPayloadForHeaderSize(curHdr)
        var utf8Len = 0L
        var p = pos + curHdr
        var i = 0
        while (i < n) {
            val code = text[i++].code
            if (code < 0x80) {
                val newLen = utf8Len + 1L
                if (newLen > nextBoundary) {
                    val newHdr = headerSizeLong(newLen.toULong())
                    ensureSegmentRoom(pos, limitPos, newHdr + newLen)
                    MemorySegment.copy(dst, pos + curHdr, dst, pos + newHdr, utf8Len)
                    p += newHdr - curHdr
                    curHdr = newHdr
                    nextBoundary = maxPayloadForHeaderSize(curHdr)
                } else {
                    ensureSegmentRoom(pos, limitPos, curHdr + newLen)
                }
                dst.set(ValueLayout.JAVA_BYTE, p++, code.toByte())
                utf8Len = newLen
            } else if (code < 0x800) {
                val newLen = utf8Len + 2L
                if (newLen > nextBoundary) {
                    val newHdr = headerSizeLong(newLen.toULong())
                    ensureSegmentRoom(pos, limitPos, newHdr + newLen)
                    MemorySegment.copy(dst, pos + curHdr, dst, pos + newHdr, utf8Len)
                    p += newHdr - curHdr
                    curHdr = newHdr
                    nextBoundary = maxPayloadForHeaderSize(curHdr)
                } else {
                    ensureSegmentRoom(pos, limitPos, curHdr + newLen)
                }
                dst.set(ValueLayout.JAVA_BYTE, p++, (0xC0 or (code ushr 6)).toByte())
                dst.set(ValueLayout.JAVA_BYTE, p++, (0x80 or (code and 0x3F)).toByte())
                utf8Len = newLen
            } else if (code < 0xD800 || code > 0xDFFF) {
                val newLen = utf8Len + 3L
                if (newLen > nextBoundary) {
                    val newHdr = headerSizeLong(newLen.toULong())
                    ensureSegmentRoom(pos, limitPos, newHdr + newLen)
                    MemorySegment.copy(dst, pos + curHdr, dst, pos + newHdr, utf8Len)
                    p += newHdr - curHdr
                    curHdr = newHdr
                    nextBoundary = maxPayloadForHeaderSize(curHdr)
                } else {
                    ensureSegmentRoom(pos, limitPos, curHdr + newLen)
                }
                dst.set(ValueLayout.JAVA_BYTE, p++, (0xE0 or (code ushr 12)).toByte())
                dst.set(ValueLayout.JAVA_BYTE, p++, (0x80 or ((code ushr 6) and 0x3F)).toByte())
                dst.set(ValueLayout.JAVA_BYTE, p++, (0x80 or (code and 0x3F)).toByte())
                utf8Len = newLen
            } else if (code <= 0xDBFF) {
                if (i >= n) throw CborException("Invalid UTF-8 string in CborTextString")
                val low = text[i++].code
                if (low < 0xDC00 || low > 0xDFFF) throw CborException("Invalid UTF-8 string in CborTextString")
                val cp = ((code - 0xD800) shl 10) + (low - 0xDC00) + 0x10000
                val newLen = utf8Len + 4L
                if (newLen > nextBoundary) {
                    val newHdr = headerSizeLong(newLen.toULong())
                    ensureSegmentRoom(pos, limitPos, newHdr + newLen)
                    MemorySegment.copy(dst, pos + curHdr, dst, pos + newHdr, utf8Len)
                    p += newHdr - curHdr
                    curHdr = newHdr
                    nextBoundary = maxPayloadForHeaderSize(curHdr)
                } else {
                    ensureSegmentRoom(pos, limitPos, curHdr + newLen)
                }
                dst.set(ValueLayout.JAVA_BYTE, p++, (0xF0 or (cp ushr 18)).toByte())
                dst.set(ValueLayout.JAVA_BYTE, p++, (0x80 or ((cp ushr 12) and 0x3F)).toByte())
                dst.set(ValueLayout.JAVA_BYTE, p++, (0x80 or ((cp ushr 6) and 0x3F)).toByte())
                dst.set(ValueLayout.JAVA_BYTE, p++, (0x80 or (cp and 0x3F)).toByte())
                utf8Len = newLen
            } else {
                throw CborException("Invalid UTF-8 string in CborTextString")
            }
        }
        if (cur != null && !cur.chunked) {
            cur.cacheUtf8Length(utf8Len)
        }
        writeHeaderSegment(dst, pos, 3, utf8Len.toULong())
        return p
    }

    private fun maxPayloadForHeaderSize(hdrSize: Long): Long =
        when (hdrSize) {
            1L -> 23L
            2L -> 0xffL
            3L -> 0xffffL
            5L -> 0xffffffffL
            else -> Long.MAX_VALUE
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
        val cachedUtf8 = cur.cachedUtf8LengthOrNegative()
        return if (cachedUtf8 == text.length.toLong()) {
            writeAsciiToByteArray(text, dst, pos)
        } else {
            writeUtf8ToByteArray(text, dst, pos)
        }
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
        val rawArr = cur.rawPayloadByteArrayOrNull()
        if (rawArr != null) {
            val len = cur.rawPayloadByteArrayLength()
            if (len > 0) {
                MemorySegment.copy(rawArr, cur.rawPayloadByteArrayOffset(), dst, ValueLayout.JAVA_BYTE, pos, len)
            }
            return pos + len.toLong()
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
        val cachedUtf8 = cur.cachedUtf8LengthOrNegative()
        return if (cachedUtf8 == text.length.toLong()) {
            writeAsciiToSegment(text, dst, pos)
        } else {
            writeUtf8ToSegment(text, dst, pos)
        }
    }

    private fun writeTextStringBodyByteArray(
        ctx: EncoderContext,
        cur: CborTextString,
        config: CborEncoderConfig,
        retainSlices: Boolean,
        dst: ByteArray,
        dstSeg: MemorySegment,
        pos: Int,
    ): Int {
        if (!cur.chunked) {
            return writeDefiniteTextByteArray(cur, dst, dstSeg, pos)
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
                        writeDefiniteTextByteArray(chunk, dst, dstSeg, p)
                    }
            }
            dst[p++] = 0xff.toByte()
            return p
        }
        if (ctx.replayPass) {
            val recorded = ctx.readTape()
            var p = writeHeaderByteArray(dst, dstSeg, pos, 3, recorded.toULong())
            for (i in 0 until chunks.size) {
                p = writeDefiniteTextPayloadToByteArray(chunks[i], dst, p)
            }
            return p
        }
        var totalPayload = 0L
        for (i in 0 until chunks.size) {
            val chunkLen = chunkTextPayloadLenOrNegativeOnSurrogate(chunks[i])
            if (chunkLen < 0L) {
                throw CborException("Invalid UTF-8 string in CborTextString chunk: unpaired surrogate")
            }
            totalPayload += chunkLen
        }
        var p = writeHeaderByteArray(dst, dstSeg, pos, 3, totalPayload.toULong())
        for (i in 0 until chunks.size) {
            p = writeDefiniteTextPayloadToByteArray(chunks[i], dst, p)
        }
        return p
    }

    private fun writeTextStringBodySegment(
        ctx: EncoderContext,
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
        if (ctx.replayPass) {
            val recorded = ctx.readTape()
            var p = writeHeaderSegment(dst, pos, 3, recorded.toULong())
            for (i in 0 until chunks.size) {
                p = writeDefiniteTextPayloadToSegment(chunks[i], dst, p)
            }
            return p
        }
        var totalPayload = 0L
        for (i in 0 until chunks.size) {
            val chunkLen = chunkTextPayloadLenOrNegativeOnSurrogate(chunks[i])
            if (chunkLen < 0L) {
                throw CborException("Invalid UTF-8 string in CborTextString chunk: unpaired surrogate")
            }
            totalPayload += chunkLen
        }
        var p = writeHeaderSegment(dst, pos, 3, totalPayload.toULong())
        for (i in 0 until chunks.size) {
            p = writeDefiniteTextPayloadToSegment(chunks[i], dst, p)
        }
        return p
    }

    private fun writeTextStringBodySegmentChecked(
        cur: CborTextString,
        config: CborEncoderConfig,
        retainSlices: Boolean,
        dst: MemorySegment,
        pos: Long,
        limitPos: Long,
    ): Long {
        if (!cur.chunked) {
            return writeDefiniteTextSegmentChecked(cur, dst, pos, limitPos)
        }
        val chunks = cur.previewChunks()
        if (!config.definiteLengthsOnly) {
            ensureSegmentRoom(pos, limitPos, 1L)
            var p = pos
            dst.set(ValueLayout.JAVA_BYTE, p++, 0x7f.toByte())
            for (i in 0 until chunks.size) {
                val chunk = chunks[i]
                if (chunk.chunked || chunk.tag != null) {
                    throw CborException("Text string chunks must be untagged and definite")
                }
                val chunkSlice = if (retainSlices) chunk.cbor else null
                p =
                    if (chunkSlice != null) {
                        val cLen = chunkSlice.byteSize()
                        ensureSegmentRoom(p, limitPos, cLen)
                        if (cLen > 0L) MemorySegment.copy(chunkSlice, 0L, dst, p, cLen)
                        p + cLen
                    } else {
                        writeDefiniteTextSegmentChecked(chunk, dst, p, limitPos)
                    }
            }
            ensureSegmentRoom(p, limitPos, 1L)
            dst.set(ValueLayout.JAVA_BYTE, p++, 0xff.toByte())
            return p
        }
        var totalPayload = 0L
        for (i in 0 until chunks.size) {
            val chunk = chunks[i]
            if (chunk.chunked || chunk.tag != null) {
                throw CborException("Text string chunks must be untagged and definite")
            }
            val chunkLen = chunkTextPayloadLenOrNegativeOnSurrogate(chunk)
            if (chunkLen < 0L) {
                throw CborException("Invalid UTF-8 string in CborTextString chunk: unpaired surrogate")
            }
            totalPayload = addExactSize(totalPayload, chunkLen)
        }
        var p = writeHeaderSegmentChecked(dst, pos, limitPos, 3, totalPayload.toULong())
        ensureSegmentRoom(p, limitPos, totalPayload)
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
        dstSeg: MemorySegment,
        startPos: Int,
    ): Int {
        var p = writeTagChainByteArray(ctx, innerTag.tag, retainSlices, dst, dstSeg, startPos)
        val negative = innerTag.ulongValue == 3uL
        if (ctx.replayPass) {
            val minLen = ctx.readTape()
            if (minLen <= 8L) {
                val u = ctx.readTape().toULong()
                return writeHeaderByteArray(dst, dstSeg, p, if (negative) 1 else 0, u)
            }
            if (!cur.chunked) {
                val srcStart = ctx.readTape()
                dst[p++] = (if (negative) 0xc3 else 0xc2).toByte()
                p = writeHeaderByteArray(dst, dstSeg, p, 2, minLen.toULong())
                val copyLen = minLen.toInt()
                val cached = cur.cachedBufferOrNull()
                if (cached != null) {
                    MemorySegment.copy(cached.internalSegment(), ValueLayout.JAVA_BYTE, srcStart, dst, p, copyLen)
                } else {
                    val rawArr = cur.rawPayloadByteArrayOrNull()
                    if (rawArr != null) {
                        System.arraycopy(rawArr, srcStart.toInt(), dst, p, copyLen)
                    } else {
                        MemorySegment.copy(cur.cbor!!, ValueLayout.JAVA_BYTE, srcStart, dst, p, copyLen)
                    }
                }
                return p + copyLen
            }
            val firstNonZeroChunk = ctx.readTape().toInt()
            val firstChunkSkip = ctx.readTape()
            dst[p++] = (if (negative) 0xc3 else 0xc2).toByte()
            p = writeHeaderByteArray(dst, dstSeg, p, 2, minLen.toULong())
            val chunks = cur.previewChunks()
            for (i in firstNonZeroChunk until chunks.size) {
                p = copyChunkSuffixToByteArray(chunks[i], if (i == firstNonZeroChunk) firstChunkSkip else 0L, dst, p)
            }
            return p
        }
        return writeNormalizedBignumByteArraySlow(ctx, cur, negative, dst, dstSeg, p)
    }

    private fun copyChunkSuffixToByteArray(
        chunk: CborByteString,
        skip: Long,
        dst: ByteArray,
        pos: Int,
    ): Int {
        val cached = chunk.cachedBufferOrNull()
        if (cached != null) {
            val copyLen = (cached.limit - skip).toInt()
            if (copyLen > 0) MemorySegment.copy(cached.internalSegment(), ValueLayout.JAVA_BYTE, skip, dst, pos, copyLen)
            return pos + copyLen
        }
        val rawArr = chunk.rawPayloadByteArrayOrNull()
        if (rawArr != null) {
            val off = chunk.rawPayloadByteArrayOffset() + skip.toInt()
            val copyLen = chunk.rawPayloadByteArrayLength() - skip.toInt()
            if (copyLen > 0) System.arraycopy(rawArr, off, dst, pos, copyLen)
            return pos + copyLen
        }
        val encoded = chunk.cbor!!
        val offset = definiteStringPayloadOffset(encoded, "Invalid byte string header") + skip
        val copyLen = (encoded.byteSize() - offset).toInt()
        if (copyLen > 0) MemorySegment.copy(encoded, ValueLayout.JAVA_BYTE, offset, dst, pos, copyLen)
        return pos + copyLen
    }

    private fun copyChunkSuffixToSegment(
        chunk: CborByteString,
        skip: Long,
        dst: MemorySegment,
        pos: Long,
    ): Long {
        val cached = chunk.cachedBufferOrNull()
        if (cached != null) {
            val copyLen = cached.limit - skip
            if (copyLen > 0L) MemorySegment.copy(cached.internalSegment(), skip, dst, pos, copyLen)
            return pos + copyLen
        }
        val rawArr = chunk.rawPayloadByteArrayOrNull()
        if (rawArr != null) {
            val off = chunk.rawPayloadByteArrayOffset() + skip.toInt()
            val copyLen = chunk.rawPayloadByteArrayLength() - skip.toInt()
            if (copyLen > 0) MemorySegment.copy(rawArr, off, dst, ValueLayout.JAVA_BYTE, pos, copyLen)
            return pos + copyLen.toLong()
        }
        val encoded = chunk.cbor!!
        val offset = definiteStringPayloadOffset(encoded, "Invalid byte string header") + skip
        val copyLen = encoded.byteSize() - offset
        if (copyLen > 0L) MemorySegment.copy(encoded, offset, dst, pos, copyLen)
        return pos + copyLen
    }

    private fun writeNormalizedBignumByteArraySlow(
        ctx: EncoderContext,
        cur: CborByteString,
        negative: Boolean,
        dst: ByteArray,
        dstSeg: MemorySegment,
        startPos: Int,
    ): Int {
        val savedTapeLen = ctx.tapeLen
        val savedTapePos = ctx.tapePos
        val savedReplay = ctx.replayPass
        try {
            computeNormalizedBignumLength(ctx, cur, CborTag(if (negative) 3uL else 2uL), false)
            ctx.tapePos = savedTapeLen
            ctx.replayPass = true
            var p = startPos
            val minLen = ctx.readTape()
            if (minLen <= 8L) {
                val u = ctx.readTape().toULong()
                return writeHeaderByteArray(dst, dstSeg, p, if (negative) 1 else 0, u)
            }
            if (!cur.chunked) {
                val srcStart = ctx.readTape()
                dst[p++] = (if (negative) 0xc3 else 0xc2).toByte()
                p = writeHeaderByteArray(dst, dstSeg, p, 2, minLen.toULong())
                val copyLen = minLen.toInt()
                val cached = cur.cachedBufferOrNull()
                if (cached != null) {
                    MemorySegment.copy(cached.internalSegment(), ValueLayout.JAVA_BYTE, srcStart, dst, p, copyLen)
                } else {
                    val rawArr = cur.rawPayloadByteArrayOrNull()
                    if (rawArr != null) {
                        System.arraycopy(rawArr, srcStart.toInt(), dst, p, copyLen)
                    } else {
                        MemorySegment.copy(cur.cbor!!, ValueLayout.JAVA_BYTE, srcStart, dst, p, copyLen)
                    }
                }
                return p + copyLen
            }
            val firstNonZeroChunk = ctx.readTape().toInt()
            val firstChunkSkip = ctx.readTape()
            dst[p++] = (if (negative) 0xc3 else 0xc2).toByte()
            p = writeHeaderByteArray(dst, dstSeg, p, 2, minLen.toULong())
            val chunks = cur.previewChunks()
            for (i in firstNonZeroChunk until chunks.size) {
                p = copyChunkSuffixToByteArray(chunks[i], if (i == firstNonZeroChunk) firstChunkSkip else 0L, dst, p)
            }
            return p
        } finally {
            ctx.tapeLen = savedTapeLen
            ctx.tapePos = savedTapePos
            ctx.replayPass = savedReplay
        }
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
        if (ctx.replayPass) {
            val minLen = ctx.readTape()
            if (minLen <= 8L) {
                val u = ctx.readTape().toULong()
                return writeHeaderSegment(dst, p, if (negative) 1 else 0, u)
            }
            if (!cur.chunked) {
                val srcStart = ctx.readTape()
                dst.set(ValueLayout.JAVA_BYTE, p++, (if (negative) 0xc3 else 0xc2).toByte())
                p = writeHeaderSegment(dst, p, 2, minLen.toULong())
                val cached = cur.cachedBufferOrNull()
                if (cached != null) {
                    MemorySegment.copy(cached.internalSegment(), srcStart, dst, p, minLen)
                } else {
                    val rawArr = cur.rawPayloadByteArrayOrNull()
                    if (rawArr != null) {
                        MemorySegment.copy(rawArr, srcStart.toInt(), dst, ValueLayout.JAVA_BYTE, p, minLen.toInt())
                    } else {
                        MemorySegment.copy(cur.cbor!!, srcStart, dst, p, minLen)
                    }
                }
                return p + minLen
            }
            val firstNonZeroChunk = ctx.readTape().toInt()
            val firstChunkSkip = ctx.readTape()
            dst.set(ValueLayout.JAVA_BYTE, p++, (if (negative) 0xc3 else 0xc2).toByte())
            p = writeHeaderSegment(dst, p, 2, minLen.toULong())
            val chunks = cur.previewChunks()
            for (i in firstNonZeroChunk until chunks.size) {
                p = copyChunkSuffixToSegment(chunks[i], if (i == firstNonZeroChunk) firstChunkSkip else 0L, dst, p)
            }
            return p
        }
        val savedTapeLen = ctx.tapeLen
        val savedTapePos = ctx.tapePos
        try {
            computeNormalizedBignumLength(ctx, cur, CborTag(innerTag.ulongValue), false)
            ctx.tapePos = savedTapeLen
            ctx.replayPass = true
            return writeNormalizedBignumSegment(ctx, cur, CborTag(innerTag.ulongValue), false, dst, p)
        } finally {
            ctx.tapeLen = savedTapeLen
            ctx.tapePos = savedTapePos
            ctx.replayPass = false
        }
    }

    private fun writeNormalizedBignumSegmentChecked(
        ctx: EncoderContext,
        cur: CborByteString,
        innerTag: CborTag,
        retainSlices: Boolean,
        dst: MemorySegment,
        startPos: Long,
        limitPos: Long,
    ): Long {
        val p = writeTagChainSegmentChecked(ctx, innerTag.tag, retainSlices, dst, startPos, limitPos)
        val negative = innerTag.ulongValue == 3uL
        val savedTapeLen = ctx.tapeLen
        val savedTapePos = ctx.tapePos
        try {
            val bodyLen = computeNormalizedBignumLength(ctx, cur, CborTag(innerTag.ulongValue), false)
            ensureSegmentRoom(p, limitPos, bodyLen)
            ctx.tapePos = savedTapeLen
            ctx.replayPass = true
            return writeNormalizedBignumSegment(ctx, cur, CborTag(innerTag.ulongValue), false, dst, p)
        } finally {
            ctx.tapeLen = savedTapeLen
            ctx.tapePos = savedTapePos
            ctx.replayPass = false
        }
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
            dst.set(SHORT_BE_UNALIGNED, pos, (0xf800 or (u and 0xff)).toShort())
            pos + 2L
        }
    }

    private fun writeSimpleValueBodySegmentChecked(
        cur: CborSimpleValue,
        dst: MemorySegment,
        pos: Long,
        limitPos: Long,
    ): Long {
        if (cur.cborSimpleValueType == CborSimpleValueType.RESERVED) {
            throw CborException("Reserved simple value type")
        }
        val u = cur.unsignedValue.toInt()
        return if (u <= 23) {
            ensureSegmentRoom(pos, limitPos, 1L)
            dst.set(ValueLayout.JAVA_BYTE, pos, (0xe0 or u).toByte())
            pos + 1L
        } else {
            ensureSegmentRoom(pos, limitPos, 2L)
            dst.set(SHORT_BE_UNALIGNED, pos, (0xf800 or (u and 0xff)).toShort())
            pos + 2L
        }
    }

    private fun writeFloatBodyByteArray(
        ctx: EncoderContext,
        cur: CborFloat,
        curInMapKey: Boolean,
        config: CborEncoderConfig,
        dst: ByteArray,
        dstSeg: MemorySegment,
        pos: Int,
    ): Int {
        if (config.narrowFloats && ctx.replayPass) {
            val w0 = ctx.readTape()
            return when (w0.toInt()) {
                3 -> {
                    dst[pos] = 0xf9.toByte()
                    dstSeg.set(SHORT_BE_UNALIGNED, pos + 1L, (w0 ushr 32).toShort())
                    pos + 3
                }
                5 -> writeInt32WithPrefixByteArray(dst, dstSeg, pos, 0xfa, (w0 ushr 32).toInt())
                else -> writeInt64WithPrefixByteArray(dst, dstSeg, pos, 0xfb, ctx.readTape())
            }
        }
        return writeFloatBodyByteArraySlow(ctx, cur, curInMapKey, config, dst, dstSeg, pos)
    }

    private fun writeFloatBodyByteArraySlow(
        ctx: EncoderContext,
        cur: CborFloat,
        curInMapKey: Boolean,
        config: CborEncoderConfig,
        dst: ByteArray,
        dstSeg: MemorySegment,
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
            dstSeg.set(SHORT_BE_UNALIGNED, pos + 1L, 0x7e00.toShort())
            return pos + 3
        }
        if (config.narrowFloats) {
            return selectShortestFloat(
                value = effectiveValue,
                canonicalizeNaN = config.canonicalizeNaN,
                canonicalMode = config.canonicalMode,
                onHalf = { half ->
                    dst[pos] = 0xf9.toByte()
                    dstSeg.set(SHORT_BE_UNALIGNED, pos + 1L, half.toShort())
                    pos + 3
                },
                onSingle = { single -> writeInt32WithPrefixByteArray(dst, dstSeg, pos, 0xfa, single) },
                onDouble = { raw -> writeInt64WithPrefixByteArray(dst, dstSeg, pos, 0xfb, raw) },
            )
        }
        if (!ctx.replayPass) {
            validateCanonicalNonNarrowedFloat(cur, effectiveValue, config)
        }
        return when (cur.type) {
            CborOtherType.IEEE_754_HALF_PRECISION_FLOAT -> {
                val half = doubleToHalfBits(effectiveValue)
                dst[pos] = 0xf9.toByte()
                dstSeg.set(SHORT_BE_UNALIGNED, pos + 1L, half.toShort())
                pos + 3
            }
            CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT -> {
                val bits = floatBitsPreservingNaN(effectiveValue)
                writeInt32WithPrefixByteArray(dst, dstSeg, pos, 0xfa, bits)
            }
            else -> writeInt64WithPrefixByteArray(dst, dstSeg, pos, 0xfb, effectiveValue.toRawBits())
        }
    }

    private fun writeFloatBodySegment(
        ctx: EncoderContext,
        cur: CborFloat,
        curInMapKey: Boolean,
        config: CborEncoderConfig,
        dst: MemorySegment,
        pos: Long,
    ): Long {
        if (config.narrowFloats && ctx.replayPass) {
            val w0 = ctx.readTape()
            return when (w0.toInt()) {
                3 -> {
                    dst.set(ValueLayout.JAVA_BYTE, pos, 0xf9.toByte())
                    dst.set(SHORT_BE_UNALIGNED, pos + 1L, (w0 ushr 32).toShort())
                    pos + 3L
                }
                5 -> {
                    dst.set(ValueLayout.JAVA_BYTE, pos, 0xfa.toByte())
                    dst.set(INT_BE_UNALIGNED, pos + 1L, (w0 ushr 32).toInt())
                    pos + 5L
                }
                else -> {
                    val raw = ctx.readTape()
                    dst.set(ValueLayout.JAVA_BYTE, pos, 0xfb.toByte())
                    dst.set(LONG_BE_UNALIGNED, pos + 1L, raw)
                    pos + 9L
                }
            }
        }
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

    private fun writeFloatBodySegmentChecked(
        cur: CborFloat,
        curInMapKey: Boolean,
        config: CborEncoderConfig,
        dst: MemorySegment,
        pos: Long,
        limitPos: Long,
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
            ensureSegmentRoom(pos, limitPos, 3L)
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
                    ensureSegmentRoom(pos, limitPos, 3L)
                    dst.set(ValueLayout.JAVA_BYTE, pos, 0xf9.toByte())
                    dst.set(SHORT_BE_UNALIGNED, pos + 1L, half.toShort())
                    pos + 3L
                },
                onSingle = { single ->
                    ensureSegmentRoom(pos, limitPos, 5L)
                    dst.set(ValueLayout.JAVA_BYTE, pos, 0xfa.toByte())
                    dst.set(INT_BE_UNALIGNED, pos + 1L, single)
                    pos + 5L
                },
                onDouble = { raw ->
                    ensureSegmentRoom(pos, limitPos, 9L)
                    dst.set(ValueLayout.JAVA_BYTE, pos, 0xfb.toByte())
                    dst.set(LONG_BE_UNALIGNED, pos + 1L, raw)
                    pos + 9L
                },
            )
        }
        validateCanonicalNonNarrowedFloat(cur, effectiveValue, config)
        return when (cur.type) {
            CborOtherType.IEEE_754_HALF_PRECISION_FLOAT -> {
                ensureSegmentRoom(pos, limitPos, 3L)
                val half = doubleToHalfBits(effectiveValue)
                dst.set(ValueLayout.JAVA_BYTE, pos, 0xf9.toByte())
                dst.set(SHORT_BE_UNALIGNED, pos + 1L, half.toShort())
                pos + 3L
            }
            CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT -> {
                ensureSegmentRoom(pos, limitPos, 5L)
                val bits = floatBitsPreservingNaN(effectiveValue)
                dst.set(ValueLayout.JAVA_BYTE, pos, 0xfa.toByte())
                dst.set(INT_BE_UNALIGNED, pos + 1L, bits)
                pos + 5L
            }
            else -> {
                ensureSegmentRoom(pos, limitPos, 9L)
                dst.set(ValueLayout.JAVA_BYTE, pos, 0xfb.toByte())
                dst.set(LONG_BE_UNALIGNED, pos + 1L, effectiveValue.toRawBits())
                pos + 9L
            }
        }
    }

    // --- Fast Unsynchronized Wire Header & UTF-8 Primitives (Requirement 5) ---

    private fun headerSizeInt(arg: Int): Int =
        when {
            arg <= 23 -> 1
            arg <= 0xff -> 2
            arg <= 0xffff -> 3
            else -> 5
        }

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

    // --- Canonical Scratch Key Helpers (used by CborCanonicalScratch) ---

    @JvmSynthetic
    internal fun newCanonicalKeyContext(config: CborEncoderConfig): Any =
        EncoderContext().also { it.init(config, retain = false, bypass = null) }

    @JvmSynthetic
    internal fun computeCanonicalKeyLength(
        ctxObj: Any,
        key: CborDataItem,
    ): Int {
        val ctx = ctxObj as EncoderContext
        val cfg = ctx.config
        ctx.init(cfg, retain = false, bypass = null)
        val kLenLong =
            try {
                computeLength(ctx, key, true, 0)
            } catch (t: Throwable) {
                ctx.resetAfterEncode()
                ctx.config = cfg
                throw t
            }
        if (kLenLong > Int.MAX_VALUE.toLong()) {
            ctx.resetAfterEncode()
            ctx.config = cfg
            throw CborException("Canonical map key length $kLenLong exceeds JVM ByteArray limit")
        }
        return kLenLong.toInt()
    }

    @JvmSynthetic
    internal fun writeCanonicalKeySegment(
        ctxObj: Any,
        key: CborDataItem,
        dstObj: Any,
        kStart: Long,
    ): Long {
        val ctx = ctxObj as EncoderContext
        val cfg = ctx.config
        val dst = dstObj as MemorySegment
        ctx.beginReplay()
        return try {
            writeSegment(ctx, key, true, dst, kStart, 0)
        } finally {
            ctx.resetAfterEncode()
            ctx.config = cfg
        }
    }

    // --- Overlong Container Header Width Helpers ---

    private fun containerHeaderSizeLong(
        count: ULong,
        widthIndicator: Byte,
        retainSlices: Boolean,
    ): Long {
        val minSize = headerSizeLong(count)
        if (!retainSlices) return minSize
        val explicitSize =
            when (widthIndicator.toInt()) {
                0 -> 2L
                1 -> 3L
                2 -> 5L
                3 -> 9L
                else -> return minSize
            }
        return maxOf(minSize, explicitSize)
    }

    private fun writeContainerHeaderByteArray(
        dst: ByteArray,
        dstSeg: MemorySegment,
        pos: Int,
        major: Int,
        count: ULong,
        widthIndicator: Byte,
        retainSlices: Boolean,
    ): Int {
        val w = widthIndicator.toInt()
        if (retainSlices && w in 0..3) {
            return writeContainerHeaderSegment(dstSeg, pos.toLong(), major, count, widthIndicator, true).toInt()
        }
        return writeHeaderByteArray(dst, dstSeg, pos, major, count)
    }

    private fun writeContainerHeaderSegment(
        dst: MemorySegment,
        pos: Long,
        major: Int,
        count: ULong,
        widthIndicator: Byte,
        retainSlices: Boolean,
    ): Long {
        val w = widthIndicator.toInt()
        if (retainSlices && w in 0..3) {
            val minWidth =
                when {
                    count > 0xffffffffuL -> 3
                    count > 0xffffuL -> 2
                    count > 0xffuL -> 1
                    else -> 0
                }
            val eff = maxOf(w, minWidth)
            val majorBits = major shl 5
            return when (eff) {
                0 -> {
                    dst.set(ValueLayout.JAVA_BYTE, pos, (majorBits or 24).toByte())
                    dst.set(ValueLayout.JAVA_BYTE, pos + 1L, count.toByte())
                    pos + 2L
                }
                1 -> {
                    dst.set(ValueLayout.JAVA_BYTE, pos, (majorBits or 25).toByte())
                    dst.set(SHORT_BE_UNALIGNED, pos + 1L, count.toShort())
                    pos + 3L
                }
                2 -> {
                    dst.set(ValueLayout.JAVA_BYTE, pos, (majorBits or 26).toByte())
                    dst.set(INT_BE_UNALIGNED, pos + 1L, count.toInt())
                    pos + 5L
                }
                else -> {
                    dst.set(ValueLayout.JAVA_BYTE, pos, (majorBits or 27).toByte())
                    dst.set(LONG_BE_UNALIGNED, pos + 1L, count.toLong())
                    pos + 9L
                }
            }
        }
        return writeHeaderSegment(dst, pos, major, count)
    }

    private fun writeContainerHeaderSegmentChecked(
        dst: MemorySegment,
        pos: Long,
        limitPos: Long,
        major: Int,
        count: ULong,
        widthIndicator: Byte,
        retainSlices: Boolean,
    ): Long {
        val w = widthIndicator.toInt()
        if (retainSlices && w in 0..3) {
            val need = containerHeaderSizeLong(count, widthIndicator, true)
            ensureSegmentRoom(pos, limitPos, need)
            return writeContainerHeaderSegment(dst, pos, major, count, widthIndicator, true)
        }
        return writeHeaderSegmentChecked(dst, pos, limitPos, major, count)
    }

    // --- Diagnostic Parser Shared Spool & KEEP_ALL Slice Helpers ---

    private val DIAGNOSTIC_SPOOL_CONFIG: CborEncoderConfig = CborEncoderConfig(allowDuplicateMapKeys = true)

    @JvmSynthetic
    internal fun createDiagnosticContext(): Any =
        EncoderContext().also { it.init(DIAGNOSTIC_SPOOL_CONFIG, retain = true, bypass = null) }

    @JvmSynthetic
    internal fun computeDiagnosticItemLength(
        rawCtx: Any,
        item: CborDataItem,
    ): Long {
        val ctx = rawCtx as EncoderContext
        ctx.init(DIAGNOSTIC_SPOOL_CONFIG, retain = true, bypass = null)
        return try {
            computeLength(ctx, item, false, 0)
        } finally {
            ctx.resetAfterEncode()
        }
    }

    @JvmSynthetic
    internal fun writeDiagnosticItemToSegment(
        rawCtx: Any,
        item: CborDataItem,
        dst: MemorySegment,
        pos: Long,
    ): Long {
        val ctx = rawCtx as EncoderContext
        ctx.init(DIAGNOSTIC_SPOOL_CONFIG, retain = true, bypass = null)
        return try {
            writeSegment(ctx, item, false, dst, pos, 0)
        } finally {
            ctx.resetAfterEncode()
        }
    }

    @JvmSynthetic
    internal fun computeDiagnosticTagChainLength(tag: CborTag?): Long =
        computeTagChainLength(tag, retainSlices = true)

    @JvmSynthetic
    internal fun writeDiagnosticTagChainToSegment(
        rawCtx: Any,
        tag: CborTag?,
        dst: MemorySegment,
        pos: Long,
    ): Long = writeTagChainSegment(rawCtx as EncoderContext, tag, true, dst, pos)

    @JvmSynthetic
    internal fun writeDiagnosticDefiniteHeaderToSegment(
        dst: MemorySegment,
        pos: Long,
        major: Int,
        count: ULong,
        widthIndicator: Byte,
    ): Long = writeContainerHeaderSegment(dst, pos, major, count, widthIndicator, retainSlices = true)

    private sealed class KeepAllSpliceTask {
        object BreakByte : KeepAllSpliceTask()

        class Item(val item: CborDataItem) : KeepAllSpliceTask()

        class ArrayItems(
            val elements: List<CborDataItem>,
            var index: Int,
        ) : KeepAllSpliceTask()

        class MapPairs(
            val pairs: List<Pair<CborDataItem, CborDataItem>>,
            var index: Int,
        ) : KeepAllSpliceTask()

        class MapIter(
            val iter: Iterator<Map.Entry<CborDataItem, CborDataItem>>,
        ) : KeepAllSpliceTask()
    }

    @JvmSynthetic
    internal fun measureUntaggedKeepAllMapWithPivot(
        rawCtx: Any,
        rootPairs: List<Pair<CborDataItem, CborDataItem>>,
        rootChunked: Boolean,
        rootWidthIndicator: Byte,
        pivotMap: CborMap?,
        pivotBodyLen: Long,
        outPivotOffset: LongArray,
    ): Long {
        val ctx = rawCtx as EncoderContext
        ctx.init(DIAGNOSTIC_SPOOL_CONFIG, retain = true, bypass = null)
        try {
            outPivotOffset[0] = -1L
            var offset =
                if (rootChunked) {
                    1L
                } else {
                    containerHeaderSizeLong(rootPairs.size.toULong(), rootWidthIndicator, true)
                }
            val stack = ArrayDeque<KeepAllSpliceTask>(8)
            if (rootChunked) {
                stack.addLast(KeepAllSpliceTask.BreakByte)
            }
            if (rootPairs.isNotEmpty()) {
                stack.addLast(KeepAllSpliceTask.MapPairs(rootPairs, 0))
            }
            while (stack.isNotEmpty()) {
                when (val task = stack.removeLast()) {
                    KeepAllSpliceTask.BreakByte -> offset = addExactSize(offset, 1L)
                    is KeepAllSpliceTask.ArrayItems -> {
                        if (task.index < task.elements.size) {
                            val child = task.elements[task.index++]
                            if (task.index < task.elements.size) stack.addLast(task)
                            stack.addLast(KeepAllSpliceTask.Item(child))
                        }
                    }
                    is KeepAllSpliceTask.MapPairs -> {
                        if (task.index < task.pairs.size) {
                            val (k, v) = task.pairs[task.index++]
                            if (task.index < task.pairs.size) stack.addLast(task)
                            stack.addLast(KeepAllSpliceTask.Item(v))
                            stack.addLast(KeepAllSpliceTask.Item(k))
                        }
                    }
                    is KeepAllSpliceTask.MapIter -> {
                        if (task.iter.hasNext()) {
                            val entry = task.iter.next()
                            if (task.iter.hasNext()) stack.addLast(task)
                            stack.addLast(KeepAllSpliceTask.Item(entry.value))
                            stack.addLast(KeepAllSpliceTask.Item(entry.key))
                        }
                    }
                    is KeepAllSpliceTask.Item -> {
                        val cur = task.item
                        if (pivotMap != null && cur === pivotMap && outPivotOffset[0] < 0L) {
                            offset = addExactSize(offset, computeTagChainLength(cur.tag, true))
                            outPivotOffset[0] = offset
                            offset = addExactSize(offset, pivotBodyLen)
                        } else if (cur.hasCompleteRawSlice()) {
                            offset = addExactSize(offset, rawCompleteSliceLength(cur))
                        } else if (cur.hasRawWire) {
                            offset =
                                addExactSize(
                                    offset,
                                    addExactSize(computeTagChainLength(cur.tag, true), cur.rawByteSizeOrNull()!!),
                                )
                        } else if (cur is CborArray) {
                            offset = addExactSize(offset, computeTagChainLength(cur.tag, true))
                            cur.semanticItems()
                            val elems = cur.rawItems
                            if (cur.chunked) {
                                offset = addExactSize(offset, 1L)
                                stack.addLast(KeepAllSpliceTask.BreakByte)
                            } else {
                                offset =
                                    addExactSize(
                                        offset,
                                        containerHeaderSizeLong(elems.size.toULong(), cur.headerWidthIndicator, true),
                                    )
                            }
                            if (elems.isNotEmpty()) {
                                stack.addLast(KeepAllSpliceTask.ArrayItems(elems, 0))
                            }
                        } else if (cur is CborMap) {
                            offset = addExactSize(offset, computeTagChainLength(cur.tag, true))
                            val mPairs = cur.internalEntryPairs()
                            if (mPairs != null) {
                                if (cur.chunked) {
                                    offset = addExactSize(offset, 1L)
                                    stack.addLast(KeepAllSpliceTask.BreakByte)
                                } else {
                                    offset =
                                        addExactSize(
                                            offset,
                                            containerHeaderSizeLong(mPairs.size.toULong(), cur.headerWidthIndicator, true),
                                        )
                                }
                                if (mPairs.isNotEmpty()) {
                                    stack.addLast(KeepAllSpliceTask.MapPairs(mPairs, 0))
                                }
                            } else {
                                cur.semanticItems()
                                val entries = cur.rawItems
                                if (cur.chunked) {
                                    offset = addExactSize(offset, 1L)
                                    stack.addLast(KeepAllSpliceTask.BreakByte)
                                } else {
                                    offset =
                                        addExactSize(
                                            offset,
                                            containerHeaderSizeLong(entries.size.toULong(), cur.headerWidthIndicator, true),
                                        )
                                }
                                if (entries.isNotEmpty()) {
                                    stack.addLast(KeepAllSpliceTask.MapIter(entries.entries.iterator()))
                                }
                            }
                        } else {
                            offset = addExactSize(offset, computeLength(ctx, cur, false, 0))
                        }
                    }
                }
            }
            return offset
        } finally {
            ctx.resetAfterEncode()
        }
    }

    @JvmSynthetic
    internal fun writeUntaggedKeepAllMapSkippingPivot(
        rawCtx: Any,
        rootPairs: List<Pair<CborDataItem, CborDataItem>>,
        rootChunked: Boolean,
        rootWidthIndicator: Byte,
        dst: MemorySegment,
        startPos: Long,
        pivotMap: CborMap?,
        pivotBodyLen: Long,
    ): Long {
        val ctx = rawCtx as EncoderContext
        ctx.init(DIAGNOSTIC_SPOOL_CONFIG, retain = true, bypass = null)
        try {
            var skippedPivot = false
            var p =
                if (rootChunked) {
                    dst.set(ValueLayout.JAVA_BYTE, startPos, 0xbf.toByte())
                    startPos + 1L
                } else {
                    writeContainerHeaderSegment(dst, startPos, 5, rootPairs.size.toULong(), rootWidthIndicator, true)
                }
            val stack = ArrayDeque<KeepAllSpliceTask>(8)
            if (rootChunked) {
                stack.addLast(KeepAllSpliceTask.BreakByte)
            }
            if (rootPairs.isNotEmpty()) {
                stack.addLast(KeepAllSpliceTask.MapPairs(rootPairs, 0))
            }
            while (stack.isNotEmpty()) {
                when (val task = stack.removeLast()) {
                    KeepAllSpliceTask.BreakByte -> dst.set(ValueLayout.JAVA_BYTE, p++, 0xff.toByte())
                    is KeepAllSpliceTask.ArrayItems -> {
                        if (task.index < task.elements.size) {
                            val child = task.elements[task.index++]
                            if (task.index < task.elements.size) stack.addLast(task)
                            stack.addLast(KeepAllSpliceTask.Item(child))
                        }
                    }
                    is KeepAllSpliceTask.MapPairs -> {
                        if (task.index < task.pairs.size) {
                            val (k, v) = task.pairs[task.index++]
                            if (task.index < task.pairs.size) stack.addLast(task)
                            stack.addLast(KeepAllSpliceTask.Item(v))
                            stack.addLast(KeepAllSpliceTask.Item(k))
                        }
                    }
                    is KeepAllSpliceTask.MapIter -> {
                        if (task.iter.hasNext()) {
                            val entry = task.iter.next()
                            if (task.iter.hasNext()) stack.addLast(task)
                            stack.addLast(KeepAllSpliceTask.Item(entry.value))
                            stack.addLast(KeepAllSpliceTask.Item(entry.key))
                        }
                    }
                    is KeepAllSpliceTask.Item -> {
                        val cur = task.item
                        if (pivotMap != null && cur === pivotMap && !skippedPivot) {
                            skippedPivot = true
                            p = writeTagChainSegment(ctx, cur.tag, true, dst, p)
                            p += pivotBodyLen
                        } else if (cur.hasRawWire || (cur !is CborArray && cur !is CborMap)) {
                            p = writeSegment(ctx, cur, false, dst, p, 0)
                        } else if (cur is CborArray) {
                            p = writeTagChainSegment(ctx, cur.tag, true, dst, p)
                            cur.semanticItems()
                            val elems = cur.rawItems
                            if (cur.chunked) {
                                dst.set(ValueLayout.JAVA_BYTE, p++, 0x9f.toByte())
                                stack.addLast(KeepAllSpliceTask.BreakByte)
                            } else {
                                p = writeContainerHeaderSegment(dst, p, 4, elems.size.toULong(), cur.headerWidthIndicator, true)
                            }
                            if (elems.isNotEmpty()) {
                                stack.addLast(KeepAllSpliceTask.ArrayItems(elems, 0))
                            }
                        } else if (cur is CborMap) {
                            p = writeTagChainSegment(ctx, cur.tag, true, dst, p)
                            val mPairs = cur.internalEntryPairs()
                            if (mPairs != null) {
                                if (cur.chunked) {
                                    dst.set(ValueLayout.JAVA_BYTE, p++, 0xbf.toByte())
                                    stack.addLast(KeepAllSpliceTask.BreakByte)
                                } else {
                                    p = writeContainerHeaderSegment(dst, p, 5, mPairs.size.toULong(), cur.headerWidthIndicator, true)
                                }
                                if (mPairs.isNotEmpty()) {
                                    stack.addLast(KeepAllSpliceTask.MapPairs(mPairs, 0))
                                }
                            } else {
                                cur.semanticItems()
                                val entries = cur.rawItems
                                if (cur.chunked) {
                                    dst.set(ValueLayout.JAVA_BYTE, p++, 0xbf.toByte())
                                    stack.addLast(KeepAllSpliceTask.BreakByte)
                                } else {
                                    p = writeContainerHeaderSegment(dst, p, 5, entries.size.toULong(), cur.headerWidthIndicator, true)
                                }
                                if (entries.isNotEmpty()) {
                                    stack.addLast(KeepAllSpliceTask.MapIter(entries.entries.iterator()))
                                }
                            }
                        }
                    }
                }
            }
            return p
        } finally {
            ctx.resetAfterEncode()
        }
    }

    private fun writeHeaderByteArray(
        dst: ByteArray,
        dstSeg: MemorySegment,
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
                dstSeg.set(
                    SHORT_BE_UNALIGNED,
                    pos.toLong(),
                    (((majorBits or 24) shl 8) or (arg.toInt() and 0xff)).toShort(),
                )
                pos + 2
            }
            arg <= 0xffffuL -> {
                dst[pos] = (majorBits or 25).toByte()
                dstSeg.set(SHORT_BE_UNALIGNED, pos + 1L, arg.toShort())
                pos + 3
            }
            arg <= 0xffffffffuL -> writeInt32WithPrefixByteArray(dst, dstSeg, pos, majorBits or 26, arg.toInt())
            else -> writeInt64WithPrefixByteArray(dst, dstSeg, pos, majorBits or 27, arg.toLong())
        }
    }

    private fun writeInt32WithPrefixByteArray(
        dst: ByteArray,
        dstSeg: MemorySegment,
        pos: Int,
        prefix: Int,
        v: Int,
    ): Int {
        dst[pos] = prefix.toByte()
        dstSeg.set(INT_BE_UNALIGNED, pos + 1L, v)
        return pos + 5
    }

    private fun writeInt64WithPrefixByteArray(
        dst: ByteArray,
        dstSeg: MemorySegment,
        pos: Int,
        prefix: Int,
        v: Long,
    ): Int {
        dst[pos] = prefix.toByte()
        dstSeg.set(LONG_BE_UNALIGNED, pos + 1L, v)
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
                dst.set(SHORT_BE_UNALIGNED, pos, (((majorBits or 24) shl 8) or (arg.toInt() and 0xff)).toShort())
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

    private fun writeHeaderSegmentChecked(
        dst: MemorySegment,
        pos: Long,
        limitPos: Long,
        major: Int,
        arg: ULong,
    ): Long {
        val majorBits = major shl 5
        return when {
            arg <= 23uL -> {
                ensureSegmentRoom(pos, limitPos, 1L)
                dst.set(ValueLayout.JAVA_BYTE, pos, (majorBits or arg.toInt()).toByte())
                pos + 1L
            }
            arg <= 0xffuL -> {
                ensureSegmentRoom(pos, limitPos, 2L)
                dst.set(SHORT_BE_UNALIGNED, pos, (((majorBits or 24) shl 8) or (arg.toInt() and 0xff)).toShort())
                pos + 2L
            }
            arg <= 0xffffuL -> {
                ensureSegmentRoom(pos, limitPos, 3L)
                dst.set(ValueLayout.JAVA_BYTE, pos, (majorBits or 25).toByte())
                dst.set(SHORT_BE_UNALIGNED, pos + 1L, arg.toShort())
                pos + 3L
            }
            arg <= 0xffffffffuL -> {
                ensureSegmentRoom(pos, limitPos, 5L)
                dst.set(ValueLayout.JAVA_BYTE, pos, (majorBits or 26).toByte())
                dst.set(INT_BE_UNALIGNED, pos + 1L, arg.toInt())
                pos + 5L
            }
            else -> {
                ensureSegmentRoom(pos, limitPos, 9L)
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

    @Suppress("DEPRECATION", "PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private fun writeAsciiSliceToByteArray(
        text: String,
        srcBegin: Int,
        srcEnd: Int,
        dst: ByteArray,
        dstBegin: Int,
    ) {
        (text as java.lang.String).getBytes(srcBegin, srcEnd, dst, dstBegin)
    }

    @Suppress("DEPRECATION", "PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private fun writeAsciiToByteArray(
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

    private fun writeAsciiToSegment(
        text: String,
        dst: MemorySegment,
        startPos: Long,
    ): Long {
        val n = text.length
        for (i in 0 until n) {
            dst.set(ValueLayout.JAVA_BYTE, startPos + i.toLong(), text[i].code.toByte())
        }
        return startPos + n.toLong()
    }

    private fun writeUtf8ToByteArray(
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
            writeAsciiSliceToByteArray(text, 0, i, dst, p)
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
                        writeAsciiSliceToByteArray(text, runStart, i, dst, p)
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
