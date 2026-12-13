package technology.westberg.kotlinx.cbor.canonical

import technology.westberg.kotlinx.cbor.CanonicalMode
import technology.westberg.kotlinx.cbor.CanonicalSortOrder
import technology.westberg.kotlinx.cbor.CborEncoderConfig
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.doubleToHalfBits
import technology.westberg.kotlinx.cbor.ktx.readByte
import technology.westberg.kotlinx.cbor.model.AdditionalInfo
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborBignum
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborFloat
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborOther
import technology.westberg.kotlinx.cbor.model.CborOtherType
import technology.westberg.kotlinx.cbor.model.CborSimpleValue
import technology.westberg.kotlinx.cbor.model.CborSimpleValueType
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTextString
import technology.westberg.kotlinx.cbor.model.canEmitLockedRawSlice
import technology.westberg.kotlinx.cbor.model.isRawSliceLocked
import technology.westberg.kotlinx.cbor.model.previewCborItem
import technology.westberg.kotlinx.cbor.selectShortestFloat
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.util.Arrays
import java.util.Comparator
import java.util.function.BiConsumer

private const val MAX_RETAINED_SCRATCH_CAPACITY: Int = 256

private const val FRAME_SMALL_BYTES: Int = 1
private const val FRAME_ITEM: Int = 2
private const val FRAME_SLICE: Int = 3
private const val FRAME_STRING: Int = 4
private const val FRAME_ARRAY_RAW: Int = 5
private const val FRAME_ARRAY_LIST: Int = 6
private const val FRAME_MAP_ARENA: Int = 7
private const val FRAME_MAP_RAW_PAIRS: Int = 8
private const val FRAME_MAP_FLAT_KVS: Int = 9
private const val FRAME_BYTE_CHUNKS: Int = 10
private const val FRAME_TEXT_CHUNKS: Int = 11
private const val FRAME_BYTES: Int = 12

/**
 * Re-entrant thread-local pool of [CanonicalCompareScratch] instances so nested map-key sorting
 * and pre-sorted fast-path checks never clobber caller scratch state or allocate on the heap.
 */
private class CanonicalCompareScratchPool {
    private var slots: Array<CanonicalCompareScratch?> = arrayOfNulls(4)
    private var depth: Int = 0

    fun acquire(): CanonicalCompareScratch {
        val idx = depth
        if (idx == slots.size) {
            slots = slots.copyOf(idx shl 1)
        }
        var scratch = slots[idx]
        if (scratch == null) {
            scratch = CanonicalCompareScratch()
            slots[idx] = scratch
        }
        depth = idx + 1
        return scratch
    }

    fun release(scratch: CanonicalCompareScratch) {
        scratch.resetAndClearRefs()
        depth--
    }

    fun maxRetainedCapacity(): Int {
        var max = 0
        for (i in 0 until slots.size) {
            val s = slots[i] ?: continue
            val c = s.maxRetainedCapacity()
            if (c > max) max = c
        }
        return max
    }
}

/**
 * Scratch state for fused single-pass subtree validation/measurement, cached nested map sorting,
 * primitive canonical byte cursors, and iterative pre-sorted `CanonicalMap` checks.
 */
private class CanonicalCompareScratch {
    // Iterative validation / safety-check work stack
    var workItems: Array<CborDataItem?> = arrayOfNulls(16)
    var workCountRaw: BooleanArray = BooleanArray(16)
    var workTop: Int = 0

    // Tag chain scratch for rare chains deeper than 4
    var tagChainA: LongArray = LongArray(8)
    var tagChainB: LongArray = LongArray(8)

    // Flat arena for staged / sorted nested map entries (shared between validation and cursors)
    var sortedKeysArena: Array<CborDataItem?> = arrayOfNulls(32)
    var sortedValsArena: Array<CborDataItem?> = arrayOfNulls(32)
    var sortedArenaTop: Int = 0

    // Identity cache of staged/sorted nested CborMaps for this comparison
    var cachedMaps: Array<CborMap?> = arrayOfNulls(8)
    var cachedStarts: IntArray = IntArray(8)
    var cachedCounts: IntArray = IntArray(8)
    var cachedMapCount: Int = 0

    // Reusable merge-sort auxiliary buffers for > 32-entry nested maps
    var sortAuxKeys: Array<CborDataItem?> = arrayOfNulls(0)
    var sortAuxVals: Array<CborDataItem?> = arrayOfNulls(0)
    var sortAuxWatermark: Int = 0
    var sortRunStarts: IntArray = IntArray(0)

    // Reusable non-capturing comparator when comparatorName is neither standard singleton
    var boundSortOrder: CanonicalSortOrder = CanonicalSortOrder.CORE_DETERMINISTIC
    var boundComparatorName: String = ""
    var boundRequireCanonicalNaN: Boolean = true
    var lastValidatedFlags: Int = 0
    val fallbackComparator: Comparator<CborDataItem> =
        Comparator { a, b ->
            CanonicalKeyCompare.compare(a, b, boundSortOrder, boundComparatorName, boundRequireCanonicalNaN)
        }

    // Reusable BiConsumer copying Map entries into sortedKeysArena / sortedValsArena without Iterator allocation
    var arenaWritePos: Int = 0
    val arenaCopyConsumer: BiConsumer<CborDataItem, CborDataItem> =
        BiConsumer { k, v ->
            val pos = arenaWritePos
            ensureArenaCapacity(pos + 1)
            sortedKeysArena[pos] = k
            sortedValsArena[pos] = v
            arenaWritePos = pos + 1
            if (pos + 1 > sortedArenaTop) {
                sortedArenaTop = pos + 1
            }
        }

    val cursor1: CanonicalPrimitiveCursor = CanonicalPrimitiveCursor(this)
    val cursor2: CanonicalPrimitiveCursor = CanonicalPrimitiveCursor(this)

    fun pushWork(
        item: CborDataItem,
        countRaw: Boolean,
    ) {
        val top = workTop
        if (top == workItems.size) {
            val nextCap = top shl 1
            workItems = workItems.copyOf(nextCap)
            workCountRaw = workCountRaw.copyOf(nextCap)
        }
        workItems[top] = item
        workCountRaw[top] = countRaw
        workTop = top + 1
    }

    fun pushWorkItemOnly(item: CborDataItem) {
        val top = workTop
        if (top == workItems.size) {
            val nextCap = top shl 1
            workItems = workItems.copyOf(nextCap)
            workCountRaw = workCountRaw.copyOf(nextCap)
        }
        workItems[top] = item
        workTop = top + 1
    }

    fun ensureTagA(minSize: Int): LongArray {
        if (tagChainA.size < minSize) {
            var cap = tagChainA.size
            while (cap < minSize) cap = cap shl 1
            tagChainA = LongArray(cap)
        }
        return tagChainA
    }

    fun ensureTagB(minSize: Int): LongArray {
        if (tagChainB.size < minSize) {
            var cap = tagChainB.size
            while (cap < minSize) cap = cap shl 1
            tagChainB = LongArray(cap)
        }
        return tagChainB
    }

    fun ensureArenaCapacity(required: Int) {
        if (required <= sortedKeysArena.size) return
        var cap = maxOf(sortedKeysArena.size, 32)
        while (cap < required) cap = cap shl 1
        sortedKeysArena = sortedKeysArena.copyOf(cap)
        sortedValsArena = sortedValsArena.copyOf(cap)
    }

    fun reserveArena(count: Int): Int {
        val start = sortedArenaTop
        val end = start + count
        ensureArenaCapacity(end)
        sortedArenaTop = end
        return start
    }

    fun findCachedMap(map: CborMap): Int {
        val n = cachedMapCount
        val maps = cachedMaps
        for (i in 0 until n) {
            if (maps[i] === map) return i
        }
        return -1
    }

    fun recordCachedMap(
        map: CborMap,
        start: Int,
        count: Int,
    ): Int {
        val idx = cachedMapCount
        if (idx == cachedMaps.size) {
            val nextCap = idx shl 1
            cachedMaps = cachedMaps.copyOf(nextCap)
            cachedStarts = cachedStarts.copyOf(nextCap)
            cachedCounts = cachedCounts.copyOf(nextCap)
        }
        cachedMaps[idx] = map
        cachedStarts[idx] = start
        cachedCounts[idx] = count
        cachedMapCount = idx + 1
        return idx
    }

    fun ensureSortAux(
        count: Int,
        minRunStarts: Int,
    ) {
        if (sortAuxKeys.size < count) {
            var cap = maxOf(sortAuxKeys.size, 64)
            while (cap < count) cap = cap shl 1
            sortAuxKeys = arrayOfNulls(cap)
            sortAuxVals = arrayOfNulls(cap)
        }
        if (count > sortAuxWatermark) {
            sortAuxWatermark = count
        }
        if (sortRunStarts.size < minRunStarts) {
            var cap = maxOf(sortRunStarts.size, 16)
            while (cap < minRunStarts) cap = cap shl 1
            sortRunStarts = IntArray(cap)
        }
    }

    fun comparatorFor(
        sortOrder: CanonicalSortOrder,
        comparatorName: String,
        requireCanonicalNaN: Boolean = true,
    ): Comparator<CborDataItem> {
        if (requireCanonicalNaN) {
            if (sortOrder == CanonicalSortOrder.CORE_DETERMINISTIC && comparatorName == "CoreDeterministicComparator") {
                return CoreDeterministicComparator
            }
            if (sortOrder == CanonicalSortOrder.LENGTH_FIRST && comparatorName == "CanonicalComparator") {
                return CanonicalComparator
            }
        }
        boundSortOrder = sortOrder
        boundComparatorName = comparatorName
        boundRequireCanonicalNaN = requireCanonicalNaN
        return fallbackComparator
    }

    fun maxRetainedCapacity(): Int =
        maxOf(
            workItems.size,
            tagChainA.size,
            tagChainB.size,
            sortedKeysArena.size,
            cachedMaps.size,
            sortAuxKeys.size,
            sortRunStarts.size,
            cursor1.maxRetainedCapacity(),
            cursor2.maxRetainedCapacity(),
        )

    fun resetAndClearRefs() {
        if (workItems.size > MAX_RETAINED_SCRATCH_CAPACITY) {
            workItems = arrayOfNulls(16)
            workCountRaw = BooleanArray(16)
        } else if (workTop > 0) {
            Arrays.fill(workItems, 0, workTop, null)
        }
        workTop = 0

        if (sortedKeysArena.size > MAX_RETAINED_SCRATCH_CAPACITY) {
            sortedKeysArena = arrayOfNulls(32)
            sortedValsArena = arrayOfNulls(32)
        } else if (sortedArenaTop > 0) {
            Arrays.fill(sortedKeysArena, 0, sortedArenaTop, null)
            Arrays.fill(sortedValsArena, 0, sortedArenaTop, null)
        }
        sortedArenaTop = 0
        arenaWritePos = 0

        if (cachedMaps.size > MAX_RETAINED_SCRATCH_CAPACITY) {
            cachedMaps = arrayOfNulls(8)
            cachedStarts = IntArray(8)
            cachedCounts = IntArray(8)
        } else if (cachedMapCount > 0) {
            Arrays.fill(cachedMaps, 0, cachedMapCount, null)
        }
        cachedMapCount = 0

        if (sortAuxKeys.size > MAX_RETAINED_SCRATCH_CAPACITY) {
            sortAuxKeys = arrayOfNulls(0)
            sortAuxVals = arrayOfNulls(0)
            sortRunStarts = IntArray(0)
        } else if (sortAuxWatermark > 0) {
            Arrays.fill(sortAuxKeys, 0, sortAuxWatermark, null)
            Arrays.fill(sortAuxVals, 0, sortAuxWatermark, null)
        }
        sortAuxWatermark = 0

        if (tagChainA.size > MAX_RETAINED_SCRATCH_CAPACITY) {
            tagChainA = LongArray(8)
        }
        if (tagChainB.size > MAX_RETAINED_SCRATCH_CAPACITY) {
            tagChainB = LongArray(8)
        }

        boundComparatorName = ""
        boundRequireCanonicalNaN = true
        lastValidatedFlags = 0

        cursor1.resetAndClearRefs()
        cursor2.resetAndClearRefs()
    }
}

/**
 * Unboxed primitive-frame canonical CBOR byte cursor.
 * Stores all headers (1..9 bytes), slices, strings, and container indices in parallel primitive
 * arrays without allocating `CursorFrame` objects, `RawByte` wrappers, `LongArray` tag buffers,
 * or singleton `CborTextString` lists.
 */
private class CanonicalPrimitiveCursor(
    private val scratch: CanonicalCompareScratch,
) {
    private var frameKind: IntArray = IntArray(16)
    private var frameIntA: IntArray = IntArray(16)
    private var frameIntB: IntArray = IntArray(16)
    private var frameLongA: LongArray = LongArray(16)
    private var frameLongB: LongArray = LongArray(16)
    private var frameObj: Array<Any?> = arrayOfNulls(16)
    private var sp: Int = 0

    private var sortOrder: CanonicalSortOrder = CanonicalSortOrder.CORE_DETERMINISTIC
    private var mode: CanonicalMode = CanonicalMode.CORE_DETERMINISTIC
    private var comparatorName: String = ""

    // Active bytes state: smallRem in 0..9 (when 9, smallFirst holds initial byte and smallBits holds 8 trailing bytes)
    var smallFirst: Int = 0
    var smallBits: ULong = 0uL
    var smallRem: Int = 0

    var activeBytes: ByteArray? = null
    var bytesPos: Int = 0
    var bytesEnd: Int = 0

    var activeSeg: MemorySegment? = null
    var segPos: Long = 0L
    var segEnd: Long = 0L

    var activeStr: String? = null
    var strIdx: Int = 0
    var strLen: Int = 0

    fun reset(
        root: CborDataItem,
        sortOrder: CanonicalSortOrder,
        mode: CanonicalMode,
        comparatorName: String,
    ) {
        this.sortOrder = sortOrder
        this.mode = mode
        this.comparatorName = comparatorName
        this.smallFirst = 0
        this.smallBits = 0uL
        this.smallRem = 0
        this.activeBytes = null
        this.bytesPos = 0
        this.bytesEnd = 0
        this.activeSeg = null
        this.segPos = 0L
        this.segEnd = 0L
        this.activeStr = null
        this.strIdx = 0
        this.strLen = 0
        this.sp = 0
        pushFrame(FRAME_ITEM, 0, 0, 0L, 0L, root)
    }

    fun maxRetainedCapacity(): Int = frameObj.size

    fun resetAndClearRefs() {
        if (frameObj.size > MAX_RETAINED_SCRATCH_CAPACITY) {
            frameKind = IntArray(16)
            frameIntA = IntArray(16)
            frameIntB = IntArray(16)
            frameLongA = LongArray(16)
            frameLongB = LongArray(16)
            frameObj = arrayOfNulls(16)
        } else if (sp > 0) {
            Arrays.fill(frameObj, 0, sp, null)
        }
        sp = 0
        smallRem = 0
        activeBytes = null
        bytesPos = 0
        bytesEnd = 0
        activeSeg = null
        segPos = 0L
        segEnd = 0L
        activeStr = null
        strIdx = 0
        strLen = 0
        comparatorName = ""
    }

    private fun pushFrame(
        kind: Int,
        intA: Int,
        intB: Int,
        longA: Long,
        longB: Long,
        obj: Any?,
    ) {
        val top = sp
        if (top == frameKind.size) {
            val nextCap = top shl 1
            frameKind = frameKind.copyOf(nextCap)
            frameIntA = frameIntA.copyOf(nextCap)
            frameIntB = frameIntB.copyOf(nextCap)
            frameLongA = frameLongA.copyOf(nextCap)
            frameLongB = frameLongB.copyOf(nextCap)
            frameObj = frameObj.copyOf(nextCap)
        }
        frameKind[top] = kind
        frameIntA[top] = intA
        frameIntB[top] = intB
        frameLongA[top] = longA
        frameLongB[top] = longB
        frameObj[top] = obj
        sp = top + 1
    }

    private fun pushSingleByteFrame(byteVal: Int) {
        pushFrame(
            kind = FRAME_SMALL_BYTES,
            intA = 0,
            intB = 1,
            longA = ((byteVal.toULong() and 0xffuL) shl 56).toLong(),
            longB = 0L,
            obj = null,
        )
    }

    private fun pushHeaderFrame(
        major: Int,
        arg: ULong,
    ) {
        val prefix = major.toULong() shl 5
        when {
            arg < 24uL -> {
                pushFrame(FRAME_SMALL_BYTES, 0, 1, ((prefix or arg) shl 56).toLong(), 0L, null)
            }
            arg <= 0xffuL -> {
                val bits = ((prefix or 24uL) shl 56) or ((arg and 0xffuL) shl 48)
                pushFrame(FRAME_SMALL_BYTES, 0, 2, bits.toLong(), 0L, null)
            }
            arg <= 0xffffuL -> {
                val bits = ((prefix or 25uL) shl 56) or ((arg and 0xffffuL) shl 40)
                pushFrame(FRAME_SMALL_BYTES, 0, 3, bits.toLong(), 0L, null)
            }
            arg <= 0xffffffffuL -> {
                val bits = ((prefix or 26uL) shl 56) or ((arg and 0xffffffffuL) shl 24)
                pushFrame(FRAME_SMALL_BYTES, 0, 5, bits.toLong(), 0L, null)
            }
            else -> {
                pushFrame(FRAME_SMALL_BYTES, (prefix or 27uL).toInt(), 9, arg.toLong(), 0L, null)
            }
        }
    }

    private fun setHeaderSmallBytes(
        major: Int,
        arg: ULong,
    ) {
        val prefix = major.toULong() shl 5
        when {
            arg < 24uL -> {
                smallBits = (prefix or arg) shl 56
                smallRem = 1
            }
            arg <= 0xffuL -> {
                smallBits = ((prefix or 24uL) shl 56) or ((arg and 0xffuL) shl 48)
                smallRem = 2
            }
            arg <= 0xffffuL -> {
                smallBits = ((prefix or 25uL) shl 56) or ((arg and 0xffffuL) shl 40)
                smallRem = 3
            }
            arg <= 0xffffffffuL -> {
                smallBits = ((prefix or 26uL) shl 56) or ((arg and 0xffffffffuL) shl 24)
                smallRem = 5
            }
            else -> {
                smallFirst = (prefix or 27uL).toInt()
                smallBits = arg
                smallRem = 9
            }
        }
    }

    private fun pushFrameByWidthCode(
        major: Int,
        arg: ULong,
        widthCode: Int,
    ) {
        val prefix = major.toULong() shl 5
        when (widthCode) {
            1 -> pushFrame(FRAME_SMALL_BYTES, 0, 1, ((prefix or (arg and 0x1fuL)) shl 56).toLong(), 0L, null)
            2 -> pushFrame(FRAME_SMALL_BYTES, 0, 2, (((prefix or 24uL) shl 56) or ((arg and 0xffuL) shl 48)).toLong(), 0L, null)
            3 -> pushFrame(FRAME_SMALL_BYTES, 0, 3, (((prefix or 25uL) shl 56) or ((arg and 0xffffuL) shl 40)).toLong(), 0L, null)
            4 -> pushFrame(FRAME_SMALL_BYTES, 0, 5, (((prefix or 26uL) shl 56) or ((arg and 0xffffffffuL) shl 24)).toLong(), 0L, null)
            else -> pushFrame(FRAME_SMALL_BYTES, (prefix or 27uL).toInt(), 9, arg.toLong(), 0L, null)
        }
    }

    fun ensureAvailable(): Boolean {
        while (smallRem == 0 && bytesPos >= bytesEnd && segPos >= segEnd && strIdx >= strLen) {
            activeBytes = null
            activeSeg = null
            activeStr = null
            if (sp == 0) return false
            val top = sp - 1
            when (frameKind[top]) {
                FRAME_SMALL_BYTES -> {
                    sp = top
                    smallFirst = frameIntA[top]
                    smallRem = frameIntB[top]
                    smallBits = frameLongA[top].toULong()
                }
                FRAME_ITEM -> {
                    val item = frameObj[top] as CborDataItem
                    frameObj[top] = null
                    sp = top
                    expandItem(item)
                }
                FRAME_BYTES -> {
                    val arr = frameObj[top] as ByteArray
                    val start = frameIntA[top]
                    val end = frameIntB[top]
                    frameObj[top] = null
                    sp = top
                    if (start < end) {
                        activeBytes = arr
                        bytesPos = start
                        bytesEnd = end
                    }
                }
                FRAME_SLICE -> {
                    val seg = frameObj[top] as MemorySegment
                    val start = frameLongA[top]
                    val end = frameLongB[top]
                    frameObj[top] = null
                    sp = top
                    if (start < end) {
                        activeSeg = seg
                        segPos = start
                        segEnd = end
                    }
                }
                FRAME_STRING -> {
                    val s = frameObj[top] as String
                    frameObj[top] = null
                    sp = top
                    if (s.isNotEmpty()) {
                        activeStr = s
                        strIdx = 0
                        strLen = s.length
                    }
                }
                FRAME_ARRAY_RAW -> {
                    @Suppress("UNCHECKED_CAST")
                    val arr = frameObj[top] as Array<CborDataItem>
                    val idx = frameIntA[top]
                    val size = frameIntB[top]
                    val child = arr[idx]
                    val nextIdx = idx + 1
                    if (nextIdx < size) {
                        frameIntA[top] = nextIdx
                    } else {
                        frameObj[top] = null
                        sp = top
                    }
                    expandItem(child)
                }
                FRAME_ARRAY_LIST -> {
                    @Suppress("UNCHECKED_CAST")
                    val list = frameObj[top] as List<CborDataItem>
                    val idx = frameIntA[top]
                    val size = frameIntB[top]
                    val child = list[idx]
                    val nextIdx = idx + 1
                    if (nextIdx < size) {
                        frameIntA[top] = nextIdx
                    } else {
                        frameObj[top] = null
                        sp = top
                    }
                    expandItem(child)
                }
                FRAME_MAP_ARENA -> {
                    val pos = frameIntA[top]
                    val end = frameIntB[top]
                    val k = scratch.sortedKeysArena[pos]!!
                    val v = scratch.sortedValsArena[pos]!!
                    val nextPos = pos + 1
                    if (nextPos < end) {
                        frameIntA[top] = nextPos
                    } else {
                        sp = top
                    }
                    pushFrame(FRAME_ITEM, 0, 0, 0L, 0L, v)
                    expandItem(k)
                }
                FRAME_MAP_RAW_PAIRS -> {
                    @Suppress("UNCHECKED_CAST")
                    val pairs = frameObj[top] as List<Pair<CborDataItem, CborDataItem>>
                    val idx = frameIntA[top]
                    val size = frameIntB[top]
                    val (k, v) = pairs[idx]
                    val nextIdx = idx + 1
                    if (nextIdx < size) {
                        frameIntA[top] = nextIdx
                    } else {
                        frameObj[top] = null
                        sp = top
                    }
                    pushFrame(FRAME_ITEM, 0, 0, 0L, 0L, v)
                    expandItem(k)
                }
                FRAME_MAP_FLAT_KVS -> {
                    @Suppress("UNCHECKED_CAST")
                    val kvs = frameObj[top] as Array<CborDataItem>
                    val idx = frameIntA[top]
                    val end = frameIntB[top]
                    val k = kvs[idx]
                    val v = kvs[idx + 1]
                    val nextIdx = idx + 2
                    if (nextIdx < end) {
                        frameIntA[top] = nextIdx
                    } else {
                        frameObj[top] = null
                        sp = top
                    }
                    pushFrame(FRAME_ITEM, 0, 0, 0L, 0L, v)
                    expandItem(k)
                }
                FRAME_BYTE_CHUNKS -> {
                    @Suppress("UNCHECKED_CAST")
                    val chunks = frameObj[top] as List<CborByteString>
                    var idx = frameIntA[top]
                    var skipLeadingZeros = frameIntB[top] != 0
                    val size = chunks.size
                    var activated = false
                    while (idx < size) {
                        val chunk = chunks[idx++]
                        CanonicalKeyCompare.withUnchunkedByteStringPayload(
                            item = chunk,
                            onBytes = { arr, off, end ->
                                var p = off
                                if (skipLeadingZeros) {
                                    while (p < end && arr[p] == 0.toByte()) {
                                        p++
                                    }
                                    if (p < end) {
                                        skipLeadingZeros = false
                                    }
                                }
                                if (p < end) {
                                    if (idx < size) {
                                        frameIntA[top] = idx
                                        frameIntB[top] = if (skipLeadingZeros) 1 else 0
                                    } else {
                                        frameObj[top] = null
                                        sp = top
                                    }
                                    activeBytes = arr
                                    bytesPos = p
                                    bytesEnd = end
                                    activated = true
                                }
                            },
                            onSegment = { seg, off, end ->
                                var sPos = off
                                if (skipLeadingZeros) {
                                    while (sPos < end && seg.get(ValueLayout.JAVA_BYTE, sPos) == 0.toByte()) {
                                        sPos++
                                    }
                                    if (sPos < end) {
                                        skipLeadingZeros = false
                                    }
                                }
                                if (sPos < end) {
                                    if (idx < size) {
                                        frameIntA[top] = idx
                                        frameIntB[top] = if (skipLeadingZeros) 1 else 0
                                    } else {
                                        frameObj[top] = null
                                        sp = top
                                    }
                                    activeSeg = seg
                                    segPos = sPos
                                    segEnd = end
                                    activated = true
                                }
                            },
                        )
                        if (activated) break
                    }
                    if (!activated) {
                        frameObj[top] = null
                        sp = top
                    }
                }
                FRAME_TEXT_CHUNKS -> {
                    @Suppress("UNCHECKED_CAST")
                    val chunks = frameObj[top] as List<CborTextString>
                    var idx = frameIntA[top]
                    val size = chunks.size
                    var activated = false
                    while (idx < size) {
                        val chunk = chunks[idx++]
                        CanonicalKeyCompare.withUnchunkedTextPayload(
                            item = chunk,
                            onString = { s ->
                                if (s.isNotEmpty()) {
                                    if (idx < size) {
                                        frameIntA[top] = idx
                                    } else {
                                        frameObj[top] = null
                                        sp = top
                                    }
                                    activeStr = s
                                    strIdx = 0
                                    strLen = s.length
                                    activated = true
                                }
                            },
                            onBytes = { arr, off, end ->
                                if (off < end) {
                                    if (idx < size) {
                                        frameIntA[top] = idx
                                    } else {
                                        frameObj[top] = null
                                        sp = top
                                    }
                                    activeBytes = arr
                                    bytesPos = off
                                    bytesEnd = end
                                    activated = true
                                }
                            },
                            onSegment = { seg, off, end ->
                                if (off < end) {
                                    if (idx < size) {
                                        frameIntA[top] = idx
                                    } else {
                                        frameObj[top] = null
                                        sp = top
                                    }
                                    activeSeg = seg
                                    segPos = off
                                    segEnd = end
                                    activated = true
                                }
                            },
                        )
                        if (activated) break
                    }
                    if (!activated) {
                        frameObj[top] = null
                        sp = top
                    }
                }
            }
        }
        return true
    }

    fun readSingleByte(): Int {
        if (smallRem > 0) {
            if (smallRem == 9) {
                smallRem = 8
                return smallFirst
            }
            val b = ((smallBits shr 56) and 0xffuL).toInt()
            smallBits = smallBits shl 8
            smallRem--
            return b
        }
        val arr = activeBytes
        if (arr != null && bytesPos < bytesEnd) {
            return arr[bytesPos++].toInt() and 0xff
        }
        val seg = activeSeg
        if (seg != null && segPos < segEnd) {
            return seg.get(ValueLayout.JAVA_BYTE, segPos++).toInt() and 0xff
        }
        val str = activeStr!!
        val c = str[strIdx++].code
        if (c < 0x80) {
            return c
        } else if (c < 0x800) {
            val b0 = 0xc0 or (c ushr 6)
            val b1 = (0x80 or (c and 0x3f)).toULong()
            smallBits = b1 shl 56
            smallRem = 1
            return b0
        } else if (c < 0xD800 || c > 0xDFFF) {
            val b0 = 0xe0 or (c ushr 12)
            val b1 = (0x80 or ((c ushr 6) and 0x3f)).toULong()
            val b2 = (0x80 or (c and 0x3f)).toULong()
            smallBits = (b1 shl 56) or (b2 shl 48)
            smallRem = 2
            return b0
        } else {
            val cp = 0x10000 + ((c - 0xD800) shl 10) + (str[strIdx++].code - 0xDC00)
            val b0 = 0xf0 or (cp ushr 18)
            val b1 = (0x80 or ((cp ushr 12) and 0x3f)).toULong()
            val b2 = (0x80 or ((cp ushr 6) and 0x3f)).toULong()
            val b3 = (0x80 or (cp and 0x3f)).toULong()
            smallBits = (b1 shl 56) or (b2 shl 48) or (b3 shl 40)
            smallRem = 3
            return b0
        }
    }

    private fun expandItem(cur: CborDataItem) {
        if (cur.canEmitLockedRawSlice() && cur.hasCompleteRawSlice()) {
            when (cur) {
                is CborInteger -> pushFrameByWidthCode(cur.majorType.value, cur.ulongValue, cur.wireWidthCode)
                is CborSimpleValue -> pushFrameByWidthCode(7, cur.unsignedValue.toULong(), cur.wireWidthCode)
                is CborFloat -> {
                    val c = cur.wireWidthCode
                    val arg =
                        when (c) {
                            3 -> (doubleToHalfBits(cur.value) and 0xffff).toULong()
                            4 -> cur.floatRawBits().toUInt().toULong()
                            else -> cur.value.toRawBits().toULong()
                        }
                    pushFrameByWidthCode(7, arg, c)
                }
                else -> {
                    when (val w = cur.rawWireOrNull()) {
                        is ByteArray -> {
                            val off = cur.rawWireOffset()
                            val end = off + cur.rawWireLength()
                            if (off < end) {
                                pushFrame(FRAME_BYTES, off, end, 0L, 0L, w)
                            }
                        }
                        is MemorySegment -> {
                            val off = cur.rawWireOffset().toLong()
                            val end = if (cur.rawWireLength() >= 0) off + cur.rawWireLength().toLong() else w.byteSize()
                            if (off < end) {
                                pushFrame(FRAME_SLICE, 0, 0, off, end, w)
                            }
                        }
                        else -> {
                            val bodySeg = cur.cborSnapshot()!!
                            if (bodySeg.byteSize() > 0L) {
                                pushFrame(FRAME_SLICE, 0, 0, 0L, bodySeg.byteSize(), bodySeg)
                            }
                        }
                    }
                }
            }
            var t = cur.tag
            while (t != null) {
                pushFrameByWidthCode(6, t.ulongValue, t.wireWidthCodeInt())
                t = t.tag
            }
            return
        }

        val innerTag = cur.tag
        if (cur is CborByteString &&
            !(cur.chunked && cur.preserveChunkedFraming) &&
            innerTag != null &&
            (innerTag.ulongValue == 2uL || innerTag.ulongValue == 3uL)
        ) {
            expandNormalizedBignum(cur, innerTag)
            return
        }

        if (innerTag != null) {
            pushBodyFramesOntoStack(cur)
            emitTagChainOutermostFirst(innerTag)
            return
        }

        emitUntaggedBodyDirectly(cur)
    }

    private fun emitTagChainOutermostFirst(innermostTag: CborTag) {
        var t = innermostTag
        while (true) {
            val nextOuter = t.tag
            if (nextOuter == null) {
                setHeaderSmallBytes(6, t.ulongValue)
                return
            }
            pushHeaderFrame(6, t.ulongValue)
            t = nextOuter
        }
    }

    private fun expandNormalizedBignum(
        item: CborByteString,
        innerTag: CborTag,
    ) {
        var strippedLen = 0L
        var mag = 0uL
        var seenNonZero = false
        CanonicalKeyCompare.forEachByteStringPayload(
            item = item,
            onBytes = { arr, start, end ->
                var p = start
                if (!seenNonZero) {
                    while (p < end && arr[p] == 0.toByte()) {
                        p++
                    }
                    if (p < end) seenNonZero = true
                }
                if (seenNonZero) {
                    val prev = strippedLen
                    strippedLen += (end - p).toLong()
                    if (strippedLen <= 8L) {
                        var q = p
                        while (q < end) {
                            mag = (mag shl 8) or (arr[q].toULong() and 0xffuL)
                            q++
                        }
                    } else if (prev < 8L) {
                        mag = 0uL
                    }
                }
            },
            onSegment = { seg, start, end ->
                var p = start
                if (!seenNonZero) {
                    while (p < end && seg.get(ValueLayout.JAVA_BYTE, p) == 0.toByte()) {
                        p++
                    }
                    if (p < end) seenNonZero = true
                }
                if (seenNonZero) {
                    val prev = strippedLen
                    strippedLen += (end - p)
                    if (strippedLen <= 8L) {
                        var q = p
                        while (q < end) {
                            mag = (mag shl 8) or (seg.get(ValueLayout.JAVA_BYTE, q).toULong() and 0xffuL)
                            q++
                        }
                    } else if (prev < 8L) {
                        mag = 0uL
                    }
                }
            },
        )

        val outerTag = innerTag.tag
        if (strippedLen <= 8L) {
            val intMajor = if (innerTag.ulongValue == 2uL) 0 else 1
            if (outerTag == null) {
                setHeaderSmallBytes(intMajor, mag)
            } else {
                pushHeaderFrame(intMajor, mag)
                emitTagChainOutermostFirst(outerTag)
            }
        } else {
            pushByteStringPayloadOntoStack(item, skipLeadingZeros = true)
            pushHeaderFrame(2, strippedLen.toULong())
            emitTagChainOutermostFirst(innerTag)
        }
    }

    private fun pushOtherTokenFrame(
        init: Int,
        bits: ULong,
    ) {
        when (init) {
            in 0xe0..0xf7 -> pushSingleByteFrame(init)
            0xf8 -> {
                val packed = (0xf8uL shl 56) or ((bits and 0xffuL) shl 48)
                pushFrame(FRAME_SMALL_BYTES, 0, 2, packed.toLong(), 0L, null)
            }
            0xf9 -> {
                val packed = (0xf9uL shl 56) or ((bits and 0xffffuL) shl 40)
                pushFrame(FRAME_SMALL_BYTES, 0, 3, packed.toLong(), 0L, null)
            }
            0xfa -> {
                val packed = (0xfauL shl 56) or ((bits and 0xffffffffuL) shl 24)
                pushFrame(FRAME_SMALL_BYTES, 0, 5, packed.toLong(), 0L, null)
            }
            else -> {
                pushFrame(FRAME_SMALL_BYTES, 0xfb, 9, bits.toLong(), 0L, null)
            }
        }
    }

    private fun pushBodyFramesOntoStack(cur: CborDataItem) {
        when (cur) {
            is CborInteger -> pushHeaderFrame(cur.majorType.value, cur.ulongValue)
            is CborSimpleValue, is CborFloat -> {
                CanonicalKeyCompare.extractOtherToken(cur, mode) { init, bits ->
                    pushOtherTokenFrame(init, bits)
                }
            }
            is CborByteString -> {
                if (cur.chunked && cur.preserveChunkedFraming) {
                    val chunks = cur.previewChunks()
                    pushSingleByteFrame(0xff)
                    if (chunks.isNotEmpty()) {
                        pushFrame(FRAME_ARRAY_LIST, 0, chunks.size, 0L, 0L, chunks)
                    }
                    pushSingleByteFrame(0x5f)
                } else {
                    val len = CanonicalKeyCompare.byteStringTotalLengthNoValidate(cur)
                    pushByteStringPayloadOntoStack(cur, skipLeadingZeros = false)
                    pushHeaderFrame(2, len.toULong())
                }
            }
            is CborTextString -> {
                val len = CanonicalKeyCompare.textStringTotalUtf8LengthValidating(cur, comparatorName)
                pushTextStringPayloadOntoStack(cur)
                pushHeaderFrame(3, len.toULong())
            }
            is CborArray -> {
                val indefinite = cur.chunked && cur.preserveIndefiniteFraming
                val elems = cur.semanticItems()
                val rawArr = cur.rawArrayOrNull()
                val count = rawArr?.size ?: elems.size
                if (indefinite) {
                    pushSingleByteFrame(0xff)
                    if (count > 0) {
                        if (rawArr != null) {
                            pushFrame(FRAME_ARRAY_RAW, 0, count, 0L, 0L, rawArr)
                        } else {
                            pushFrame(FRAME_ARRAY_LIST, 0, count, 0L, 0L, elems)
                        }
                    }
                    pushSingleByteFrame(0x9f)
                } else {
                    if (count > 0) {
                        if (rawArr != null) {
                            pushFrame(FRAME_ARRAY_RAW, 0, count, 0L, 0L, rawArr)
                        } else {
                            pushFrame(FRAME_ARRAY_LIST, 0, count, 0L, 0L, elems)
                        }
                    }
                    pushHeaderFrame(4, count.toULong())
                }
            }
            is CborMap -> {
                val count = pushMapEntriesOntoStack(cur)
                pushHeaderFrame(5, count.toULong())
            }
        }
    }

    private fun emitUntaggedBodyDirectly(cur: CborDataItem) {
        when (cur) {
            is CborInteger -> setHeaderSmallBytes(cur.majorType.value, cur.ulongValue)
            is CborSimpleValue, is CborFloat -> {
                CanonicalKeyCompare.extractOtherToken(cur, mode) { init, bits ->
                    when (init) {
                        in 0xe0..0xf7 -> {
                            smallBits = init.toULong() shl 56
                            smallRem = 1
                        }
                        0xf8 -> {
                            smallBits = (0xf8uL shl 56) or ((bits and 0xffuL) shl 48)
                            smallRem = 2
                        }
                        0xf9 -> {
                            smallBits = (0xf9uL shl 56) or ((bits and 0xffffuL) shl 40)
                            smallRem = 3
                        }
                        0xfa -> {
                            smallBits = (0xfauL shl 56) or ((bits and 0xffffffffuL) shl 24)
                            smallRem = 5
                        }
                        else -> {
                            smallFirst = 0xfb
                            smallBits = bits
                            smallRem = 9
                        }
                    }
                }
            }
            is CborByteString -> {
                if (cur.chunked && cur.preserveChunkedFraming) {
                    val chunks = cur.previewChunks()
                    pushSingleByteFrame(0xff)
                    if (chunks.isNotEmpty()) {
                        pushFrame(FRAME_ARRAY_LIST, 0, chunks.size, 0L, 0L, chunks)
                    }
                    smallBits = 0x5fuL shl 56
                    smallRem = 1
                } else {
                    val len = CanonicalKeyCompare.byteStringTotalLengthNoValidate(cur)
                    pushByteStringPayloadOntoStack(cur, skipLeadingZeros = false)
                    setHeaderSmallBytes(2, len.toULong())
                }
            }
            is CborTextString -> {
                val len = CanonicalKeyCompare.textStringTotalUtf8LengthValidating(cur, comparatorName)
                pushTextStringPayloadOntoStack(cur)
                setHeaderSmallBytes(3, len.toULong())
            }
            is CborArray -> {
                val indefinite = cur.chunked && cur.preserveIndefiniteFraming
                val elems = cur.semanticItems()
                val rawArr = cur.rawArrayOrNull()
                val count = rawArr?.size ?: elems.size
                if (indefinite) {
                    pushSingleByteFrame(0xff)
                    if (count > 0) {
                        if (rawArr != null) {
                            pushFrame(FRAME_ARRAY_RAW, 0, count, 0L, 0L, rawArr)
                        } else {
                            pushFrame(FRAME_ARRAY_LIST, 0, count, 0L, 0L, elems)
                        }
                    }
                    smallBits = 0x9fuL shl 56
                    smallRem = 1
                } else {
                    if (count > 0) {
                        if (rawArr != null) {
                            pushFrame(FRAME_ARRAY_RAW, 0, count, 0L, 0L, rawArr)
                        } else {
                            pushFrame(FRAME_ARRAY_LIST, 0, count, 0L, 0L, elems)
                        }
                    }
                    setHeaderSmallBytes(4, count.toULong())
                }
            }
            is CborMap -> {
                val count = pushMapEntriesOntoStack(cur)
                setHeaderSmallBytes(5, count.toULong())
            }
        }
    }

    private fun pushByteStringPayloadOntoStack(
        item: CborByteString,
        skipLeadingZeros: Boolean,
    ) {
        if (!item.chunked) {
            CanonicalKeyCompare.withUnchunkedByteStringPayload(
                item = item,
                onBytes = { arr, off, end ->
                    var p = off
                    if (skipLeadingZeros) {
                        while (p < end && arr[p] == 0.toByte()) {
                            p++
                        }
                    }
                    if (p < end) {
                        pushFrame(FRAME_BYTES, p, end, 0L, 0L, arr)
                    }
                },
                onSegment = { seg, off, end ->
                    var sPos = off
                    if (skipLeadingZeros) {
                        while (sPos < end && seg.get(ValueLayout.JAVA_BYTE, sPos) == 0.toByte()) {
                            sPos++
                        }
                    }
                    if (sPos < end) {
                        pushFrame(FRAME_SLICE, 0, 0, sPos, end, seg)
                    }
                },
            )
        } else {
            val chunks = item.previewChunks()
            if (chunks.isNotEmpty()) {
                pushFrame(FRAME_BYTE_CHUNKS, 0, if (skipLeadingZeros) 1 else 0, 0L, 0L, chunks)
            }
        }
    }

    private fun pushTextStringPayloadOntoStack(item: CborTextString) {
        if (!item.chunked) {
            CanonicalKeyCompare.withUnchunkedTextPayload(
                item = item,
                onString = { s ->
                    if (s.isNotEmpty()) {
                        pushFrame(FRAME_STRING, 0, 0, 0L, 0L, s)
                    }
                },
                onBytes = { arr, off, end ->
                    if (off < end) {
                        pushFrame(FRAME_BYTES, off, end, 0L, 0L, arr)
                    }
                },
                onSegment = { seg, off, end ->
                    if (off < end) {
                        pushFrame(FRAME_SLICE, 0, 0, off, end, seg)
                    }
                },
            )
        } else {
            val chunks = item.previewChunks()
            if (chunks.isNotEmpty()) {
                pushFrame(FRAME_TEXT_CHUNKS, 0, 0, 0L, 0L, chunks)
            }
        }
    }

    private fun pushMapEntriesOntoStack(cur: CborMap): Int {
        // Fast O(1) hit for maps already staged/sorted during fused validation pass
        val cachedIdx = scratch.findCachedMap(cur)
        if (cachedIdx >= 0) {
            val start = scratch.cachedStarts[cachedIdx]
            val count = scratch.cachedCounts[cachedIdx]
            if (count > 0) {
                pushFrame(FRAME_MAP_ARENA, start, start + count, 0L, 0L, null)
            }
            return count
        }

        val rawPairs = cur.materializeStreamingPairsForEncoding()
        if (rawPairs != null) {
            val count = rawPairs.size
            if (count == 0) return 0
            if (count == 1) {
                val (k, v) = rawPairs[0]
                pushFrame(FRAME_ITEM, 0, 0, 0L, 0L, v)
                pushFrame(FRAME_ITEM, 0, 0, 0L, 0L, k)
                return 1
            }
            if (cur.preserveEntryOrder) {
                pushFrame(FRAME_MAP_RAW_PAIRS, 0, count, 0L, 0L, rawPairs)
                return count
            }
            val idx = prepareSortedMapFromRawPairs(scratch, cur, rawPairs, sortOrder, comparatorName, mode != CanonicalMode.NONE)
            val start = scratch.cachedStarts[idx]
            pushFrame(FRAME_MAP_ARENA, start, start + count, 0L, 0L, null)
            return count
        }

        cur.ensureMaterializedForRead()
        val flatKvs = cur.flatKvsOrNull()
        if (flatKvs != null) {
            val count = flatKvs.size ushr 1
            if (count == 0) return 0
            if (count == 1) {
                pushFrame(FRAME_ITEM, 0, 0, 0L, 0L, flatKvs[1])
                pushFrame(FRAME_ITEM, 0, 0, 0L, 0L, flatKvs[0])
                return 1
            }
            if (cur.preserveEntryOrder) {
                pushFrame(FRAME_MAP_FLAT_KVS, 0, flatKvs.size, 0L, 0L, flatKvs)
                return count
            }
            val idx = prepareSortedMapFromFlatKvs(scratch, cur, flatKvs, count, sortOrder, comparatorName, mode != CanonicalMode.NONE)
            val start = scratch.cachedStarts[idx]
            pushFrame(FRAME_MAP_ARENA, start, start + count, 0L, 0L, null)
            return count
        }

        val backingMap = cur.mapStorageOrNull()!!
        val expected = backingMap.size
        if (expected == 0) return 0
        val idx = stageBackingMapIntoArena(scratch, cur, backingMap, expected, sortOrder, comparatorName, mode != CanonicalMode.NONE)
        val start = scratch.cachedStarts[idx]
        val actualCount = scratch.cachedCounts[idx]
        if (actualCount > 0) {
            pushFrame(FRAME_MAP_ARENA, start, start + actualCount, 0L, 0L, null)
        }
        return actualCount
    }
}

private val SCRATCH_POOL: ThreadLocal<CanonicalCompareScratchPool> =
    ThreadLocal.withInitial { CanonicalCompareScratchPool() }

/**
 * Zero-allocation iterative structural canonical key comparison, validation, batch sorting,
 * and pre-sorted [CanonicalMap] encoder fast-path checks.
 */
internal object CanonicalKeyCompare {
    @Volatile
    @JvmField
    internal var debugCountComparisons: Boolean = false

    @JvmField
    internal val debugComparisonCount: java.util.concurrent.atomic.AtomicLong =
        java.util.concurrent.atomic.AtomicLong(0L)

    @JvmSynthetic
    internal fun debugCurrentThreadTier2MaxCapacity(): Int = SCRATCH_POOL.get().maxRetainedCapacity()

    @JvmSynthetic
    internal fun compare(
        o1: CborDataItem,
        o2: CborDataItem,
        sortOrder: CanonicalSortOrder,
        comparatorName: String,
        requireCanonicalNaN: Boolean = true,
    ): Int {
        if (debugCountComparisons) {
            debugComparisonCount.incrementAndGet()
        }

        val mode =
            if (!requireCanonicalNaN) {
                CanonicalMode.NONE
            } else if (sortOrder == CanonicalSortOrder.CORE_DETERMINISTIC) {
                CanonicalMode.CORE_DETERMINISTIC
            } else {
                CanonicalMode.LENGTH_FIRST
            }

        // Tier 1: Zero-allocation scalar fast path for unlocked scalars, bignums, and tag chains.
        if (!o1.isRawSliceLocked && !o2.isRawSliceLocked &&
            o1 !is CborArray && o1 !is CborMap &&
            o2 !is CborArray && o2 !is CborMap
        ) {
            val fast = tryCompareSimpleScalars(o1, o2, sortOrder, mode, comparatorName)
            if (fast != UNHANDLED_FAST_PATH) {
                return fast
            }
        }

        val pool = SCRATCH_POOL.get()
        val scratch = pool.acquire()
        try {
            val len1 = validateAndMeasureCanonicalKey(scratch, o1, sortOrder, mode, comparatorName)
            if (o1 === o2) return 0
            val len2 = validateAndMeasureCanonicalKey(scratch, o2, sortOrder, mode, comparatorName)
            if (sortOrder == CanonicalSortOrder.LENGTH_FIRST && len1 != len2) {
                return len1.compareTo(len2)
            }
            return compareStreamingCanonicalBytes(scratch, o1, o2, sortOrder, mode, comparatorName)
        } finally {
            pool.release(scratch)
        }
    }

    private const val UNHANDLED_FAST_PATH: Int = Int.MIN_VALUE

    private fun tryCompareSimpleScalars(
        o1: CborDataItem,
        o2: CborDataItem,
        sortOrder: CanonicalSortOrder,
        mode: CanonicalMode,
        comparatorName: String,
    ): Int {
        if (o1 is CborTextString && o1.chunked) return UNHANDLED_FAST_PATH
        if (o2 is CborTextString && o2.chunked) return UNHANDLED_FAST_PATH
        if (o1 is CborByteString && o1.chunked) return UNHANDLED_FAST_PATH
        if (o2 is CborByteString && o2.chunked) return UNHANDLED_FAST_PATH

        if (o1.tag != null || o2.tag != null) {
            return compareTaggedOrMixedScalars(o1, o2, sortOrder, mode, comparatorName)
        }

        // Same-type untagged fast paths (most common in TreeMap / batch sorting)
        if (o1 is CborInteger && o2 is CborInteger) {
            if (sortOrder == CanonicalSortOrder.LENGTH_FIRST) {
                val l1 = headerByteLength(o1.ulongValue)
                val l2 = headerByteLength(o2.ulongValue)
                if (l1 != l2) return l1.compareTo(l2)
            }
            val m1 = o1.majorType.value
            val m2 = o2.majorType.value
            if (m1 != m2) return m1.compareTo(m2)
            return o1.ulongValue.compareTo(o2.ulongValue)
        }

        if (o1 is CborTextString && o2 is CborTextString) {
            val len1 = unchunkedTextUtf8LengthAndValidate(o1, comparatorName)
            val len2 = if (o2 === o1) len1 else unchunkedTextUtf8LengthAndValidate(o2, comparatorName)
            if (o1 === o2) return 0
            if (len1 != len2) return len1.compareTo(len2)
            if (len1 == 0L) return 0
            return compareEqualLengthUnchunkedText(o1, o2, len1)
        }

        if (o1 is CborByteString && o2 is CborByteString) {
            val len1 = unchunkedByteStringLengthAndValidate(o1, comparatorName)
            val len2 = if (o2 === o1) len1 else unchunkedByteStringLengthAndValidate(o2, comparatorName)
            if (o1 === o2) return 0
            if (len1 != len2) return len1.compareTo(len2)
            if (len1 == 0L) return 0
            return compareUnchunkedByteStringEqualLength(o1, o2, len1)
        }

        // Validate both untagged scalar operands and compute canonical wire lengths + major types
        val wireLen1 = scalarCanonicalWireLengthAndValidate(o1, mode, comparatorName)
        val wireLen2 = if (o2 === o1) wireLen1 else scalarCanonicalWireLengthAndValidate(o2, mode, comparatorName)
        if (o1 === o2) return 0

        if (sortOrder == CanonicalSortOrder.LENGTH_FIRST && wireLen1 != wireLen2) {
            return wireLen1.compareTo(wireLen2)
        }

        val m1 = o1.majorType.value
        val m2 = o2.majorType.value
        if (m1 != m2) return m1.compareTo(m2)

        // Both have majorType == OTHER (7): CborSimpleValue or CborFloat
        var init1 = 0
        var bits1 = 0uL
        extractOtherToken(o1, mode) { init, bits ->
            init1 = init
            bits1 = bits
        }
        var init2 = 0
        var bits2 = 0uL
        extractOtherToken(o2, mode) { init, bits ->
            init2 = init
            bits2 = bits
        }
        if (init1 != init2) return init1.compareTo(init2)
        return bits1.compareTo(bits2)
    }

    /**
     * Zero-allocation comparison for unlocked unchunked scalars where at least one operand
     * carries a tag chain (including `Tag 2` / `Tag 3` bignum demotion and leading-zero stripping).
     */
    private fun compareTaggedOrMixedScalars(
        o1: CborDataItem,
        o2: CborDataItem,
        sortOrder: CanonicalSortOrder,
        mode: CanonicalMode,
        comparatorName: String,
    ): Int {
        // Validate and extract normalized representation of o1
        validateUnchunkedScalarRawEncodedSize(o1, comparatorName)
        val innerTag1 = o1.tag
        if (innerTag1 != null) {
            CborBignum.validateNormalizableTagChain(o1)
        }
        var effTag1: CborTag? = null
        var bodyMajor1 = 0
        var bodyArg1 = 0uL
        var arr1: ByteArray? = null
        var arrOff1 = 0
        var seg1: MemorySegment? = null
        var segOff1 = 0L
        var otherInit1 = 0
        var otherBits1 = 0uL
        var wireLen1 = 0L

        if (o1 is CborByteString && innerTag1 != null &&
            (innerTag1.ulongValue == 2uL || innerTag1.ulongValue == 3uL)
        ) {
            withUnchunkedByteStringPayload(
                item = o1,
                onBytes = { arr, off, end ->
                    var p = off
                    while (p < end && arr[p] == 0.toByte()) {
                        p++
                    }
                    val strippedLen = (end - p).toLong()
                    if (strippedLen <= 8L) {
                        var mag = 0uL
                        var q = p
                        while (q < end) {
                            mag = (mag shl 8) or (arr[q].toULong() and 0xffuL)
                            q++
                        }
                        effTag1 = innerTag1.tag
                        bodyMajor1 = if (innerTag1.ulongValue == 2uL) 0 else 1
                        bodyArg1 = mag
                        wireLen1 = addExactCanonicalLen(canonicalTagChainWireLength(effTag1), headerByteLength(mag).toLong())
                    } else {
                        effTag1 = innerTag1
                        bodyMajor1 = 2
                        bodyArg1 = strippedLen.toULong()
                        arr1 = arr
                        arrOff1 = p
                        val bodyBytes = headerByteLength(bodyArg1).toLong() + strippedLen
                        wireLen1 = addExactCanonicalLen(canonicalTagChainWireLength(effTag1), bodyBytes)
                    }
                },
                onSegment = { s, off, end ->
                    var p = off
                    while (p < end && s.get(ValueLayout.JAVA_BYTE, p) == 0.toByte()) {
                        p++
                    }
                    val strippedLen = end - p
                    if (strippedLen <= 8L) {
                        var mag = 0uL
                        var q = p
                        while (q < end) {
                            mag = (mag shl 8) or (s.get(ValueLayout.JAVA_BYTE, q).toULong() and 0xffuL)
                            q++
                        }
                        effTag1 = innerTag1.tag
                        bodyMajor1 = if (innerTag1.ulongValue == 2uL) 0 else 1
                        bodyArg1 = mag
                        wireLen1 = addExactCanonicalLen(canonicalTagChainWireLength(effTag1), headerByteLength(mag).toLong())
                    } else {
                        effTag1 = innerTag1
                        bodyMajor1 = 2
                        bodyArg1 = strippedLen.toULong()
                        seg1 = s
                        segOff1 = p
                        val bodyBytes = headerByteLength(bodyArg1).toLong() + strippedLen
                        wireLen1 = addExactCanonicalLen(canonicalTagChainWireLength(effTag1), bodyBytes)
                    }
                },
            )
        } else {
            effTag1 = innerTag1
            val outerTagLen = canonicalTagChainWireLength(effTag1)
            when (o1) {
                is CborInteger -> {
                    bodyMajor1 = o1.majorType.value
                    bodyArg1 = o1.ulongValue
                    wireLen1 = addExactCanonicalLen(outerTagLen, headerByteLength(bodyArg1).toLong())
                }
                is CborByteString -> {
                    withUnchunkedByteStringPayload(
                        item = o1,
                        onBytes = { arr, off, end ->
                            arr1 = arr
                            arrOff1 = off
                            bodyArg1 = (end - off).toULong()
                        },
                        onSegment = { s, off, end ->
                            seg1 = s
                            segOff1 = off
                            bodyArg1 = (end - off).toULong()
                        },
                    )
                    bodyMajor1 = 2
                    wireLen1 = addExactCanonicalLen(outerTagLen, headerByteLength(bodyArg1).toLong() + bodyArg1.toLong())
                }
                is CborTextString -> {
                    val utf8Len = unchunkedTextUtf8LengthNoRawCheck(o1)
                    bodyMajor1 = 3
                    bodyArg1 = utf8Len.toULong()
                    wireLen1 = addExactCanonicalLen(outerTagLen, headerByteLength(bodyArg1).toLong() + utf8Len)
                }
                is CborSimpleValue, is CborFloat -> {
                    extractOtherToken(o1, mode) { init, bits ->
                        otherInit1 = init
                        otherBits1 = bits
                    }
                    bodyMajor1 = 7
                    wireLen1 = addExactCanonicalLen(outerTagLen, otherTokenWireWidth(otherInit1))
                }
                else -> error("Expected scalar item")
            }
        }

        if (o1 === o2) return 0

        // Validate and extract normalized representation of o2
        validateUnchunkedScalarRawEncodedSize(o2, comparatorName)
        val innerTag2 = o2.tag
        if (innerTag2 != null) {
            CborBignum.validateNormalizableTagChain(o2)
        }
        var effTag2: CborTag? = null
        var bodyMajor2 = 0
        var bodyArg2 = 0uL
        var arr2: ByteArray? = null
        var arrOff2 = 0
        var seg2: MemorySegment? = null
        var segOff2 = 0L
        var otherInit2 = 0
        var otherBits2 = 0uL
        var wireLen2 = 0L

        if (o2 is CborByteString && innerTag2 != null &&
            (innerTag2.ulongValue == 2uL || innerTag2.ulongValue == 3uL)
        ) {
            withUnchunkedByteStringPayload(
                item = o2,
                onBytes = { arr, off, end ->
                    var p = off
                    while (p < end && arr[p] == 0.toByte()) {
                        p++
                    }
                    val strippedLen = (end - p).toLong()
                    if (strippedLen <= 8L) {
                        var mag = 0uL
                        var q = p
                        while (q < end) {
                            mag = (mag shl 8) or (arr[q].toULong() and 0xffuL)
                            q++
                        }
                        effTag2 = innerTag2.tag
                        bodyMajor2 = if (innerTag2.ulongValue == 2uL) 0 else 1
                        bodyArg2 = mag
                        wireLen2 = addExactCanonicalLen(canonicalTagChainWireLength(effTag2), headerByteLength(mag).toLong())
                    } else {
                        effTag2 = innerTag2
                        bodyMajor2 = 2
                        bodyArg2 = strippedLen.toULong()
                        arr2 = arr
                        arrOff2 = p
                        val bodyBytes = headerByteLength(bodyArg2).toLong() + strippedLen
                        wireLen2 = addExactCanonicalLen(canonicalTagChainWireLength(effTag2), bodyBytes)
                    }
                },
                onSegment = { s, off, end ->
                    var p = off
                    while (p < end && s.get(ValueLayout.JAVA_BYTE, p) == 0.toByte()) {
                        p++
                    }
                    val strippedLen = end - p
                    if (strippedLen <= 8L) {
                        var mag = 0uL
                        var q = p
                        while (q < end) {
                            mag = (mag shl 8) or (s.get(ValueLayout.JAVA_BYTE, q).toULong() and 0xffuL)
                            q++
                        }
                        effTag2 = innerTag2.tag
                        bodyMajor2 = if (innerTag2.ulongValue == 2uL) 0 else 1
                        bodyArg2 = mag
                        wireLen2 = addExactCanonicalLen(canonicalTagChainWireLength(effTag2), headerByteLength(mag).toLong())
                    } else {
                        effTag2 = innerTag2
                        bodyMajor2 = 2
                        bodyArg2 = strippedLen.toULong()
                        seg2 = s
                        segOff2 = p
                        val bodyBytes = headerByteLength(bodyArg2).toLong() + strippedLen
                        wireLen2 = addExactCanonicalLen(canonicalTagChainWireLength(effTag2), bodyBytes)
                    }
                },
            )
        } else {
            effTag2 = innerTag2
            val outerTagLen = canonicalTagChainWireLength(effTag2)
            when (o2) {
                is CborInteger -> {
                    bodyMajor2 = o2.majorType.value
                    bodyArg2 = o2.ulongValue
                    wireLen2 = addExactCanonicalLen(outerTagLen, headerByteLength(bodyArg2).toLong())
                }
                is CborByteString -> {
                    withUnchunkedByteStringPayload(
                        item = o2,
                        onBytes = { arr, off, end ->
                            arr2 = arr
                            arrOff2 = off
                            bodyArg2 = (end - off).toULong()
                        },
                        onSegment = { s, off, end ->
                            seg2 = s
                            segOff2 = off
                            bodyArg2 = (end - off).toULong()
                        },
                    )
                    bodyMajor2 = 2
                    wireLen2 = addExactCanonicalLen(outerTagLen, headerByteLength(bodyArg2).toLong() + bodyArg2.toLong())
                }
                is CborTextString -> {
                    val utf8Len = unchunkedTextUtf8LengthNoRawCheck(o2)
                    bodyMajor2 = 3
                    bodyArg2 = utf8Len.toULong()
                    wireLen2 = addExactCanonicalLen(outerTagLen, headerByteLength(bodyArg2).toLong() + utf8Len)
                }
                is CborSimpleValue, is CborFloat -> {
                    extractOtherToken(o2, mode) { init, bits ->
                        otherInit2 = init
                        otherBits2 = bits
                    }
                    bodyMajor2 = 7
                    wireLen2 = addExactCanonicalLen(outerTagLen, otherTokenWireWidth(otherInit2))
                }
                else -> error("Expected scalar item")
            }
        }

        if (sortOrder == CanonicalSortOrder.LENGTH_FIRST && wireLen1 != wireLen2) {
            return wireLen1.compareTo(wireLen2)
        }

        // Compare effective tag chains outermost-to-innermost
        if (effTag1 != null || effTag2 != null) {
            val tagCmp = compareEffectiveTagChains(effTag1, bodyMajor1, effTag2, bodyMajor2)
            if (tagCmp != 0) return tagCmp
        }

        // Tag chains matched completely; compare normalized scalar bodies
        if (bodyMajor1 != bodyMajor2) return bodyMajor1.compareTo(bodyMajor2)
        return when (bodyMajor1) {
            0, 1 -> bodyArg1.compareTo(bodyArg2)
            2 -> {
                if (bodyArg1 != bodyArg2) return bodyArg1.compareTo(bodyArg2)
                val len = bodyArg1.toLong()
                if (len == 0L) return 0
                compareEqualLengthBytesOrSegments(arr1, arrOff1, seg1, segOff1, arr2, arrOff2, seg2, segOff2, len)
            }
            3 -> {
                if (bodyArg1 != bodyArg2) return bodyArg1.compareTo(bodyArg2)
                val len = bodyArg1.toLong()
                if (len == 0L) return 0
                compareEqualLengthUnchunkedText(o1 as CborTextString, o2 as CborTextString, len)
            }
            else -> {
                if (otherInit1 != otherInit2) return otherInit1.compareTo(otherInit2)
                otherBits1.compareTo(otherBits2)
            }
        }
    }

    private fun compareEffectiveTagChains(
        tag1: CborTag?,
        bodyMajor1: Int,
        tag2: CborTag?,
        bodyMajor2: Int,
    ): Int {
        if (tag1 == null) return bodyMajor1.compareTo(6)
        if (tag2 == null) return 6.compareTo(bodyMajor2)

        // Common single-tag fast path (no depth loop needed)
        if (tag1.tag == null && tag2.tag == null) {
            return tag1.ulongValue.compareTo(tag2.ulongValue)
        }

        var depth1 = 0
        var t1: CborTag? = tag1
        while (t1 != null) {
            depth1++
            t1 = t1.tag
        }
        var depth2 = 0
        var t2: CborTag? = tag2
        while (t2 != null) {
            depth2++
            t2 = t2.tag
        }

        if (depth1 <= 4 && depth2 <= 4) {
            var a0 = 0uL
            var a1 = 0uL
            var a2 = 0uL
            var a3 = 0uL
            t1 = tag1
            var i = 0
            while (t1 != null) {
                val v = t1.ulongValue
                when (i) {
                    0 -> a0 = v
                    1 -> a1 = v
                    2 -> a2 = v
                    else -> a3 = v
                }
                i++
                t1 = t1.tag
            }

            var b0 = 0uL
            var b1 = 0uL
            var b2 = 0uL
            var b3 = 0uL
            t2 = tag2
            i = 0
            while (t2 != null) {
                val v = t2.ulongValue
                when (i) {
                    0 -> b0 = v
                    1 -> b1 = v
                    2 -> b2 = v
                    else -> b3 = v
                }
                i++
                t2 = t2.tag
            }

            var p1 = depth1 - 1
            var p2 = depth2 - 1
            while (p1 >= 0 && p2 >= 0) {
                val va =
                    when (p1) {
                        0 -> a0
                        1 -> a1
                        2 -> a2
                        else -> a3
                    }
                val vb =
                    when (p2) {
                        0 -> b0
                        1 -> b1
                        2 -> b2
                        else -> b3
                    }
                if (va != vb) return va.compareTo(vb)
                p1--
                p2--
            }
        } else {
            val pool = SCRATCH_POOL.get()
            val scratch = pool.acquire()
            try {
                val arr1 = scratch.ensureTagA(depth1)
                val arr2 = scratch.ensureTagB(depth2)
                t1 = tag1
                var i = 0
                while (t1 != null) {
                    arr1[i++] = t1.ulongValue.toLong()
                    t1 = t1.tag
                }
                t2 = tag2
                i = 0
                while (t2 != null) {
                    arr2[i++] = t2.ulongValue.toLong()
                    t2 = t2.tag
                }
                var p1 = depth1 - 1
                var p2 = depth2 - 1
                while (p1 >= 0 && p2 >= 0) {
                    val va = arr1[p1].toULong()
                    val vb = arr2[p2].toULong()
                    if (va != vb) return va.compareTo(vb)
                    p1--
                    p2--
                }
            } finally {
                pool.release(scratch)
            }
        }

        return when {
            depth1 < depth2 -> bodyMajor1.compareTo(6)
            depth1 > depth2 -> 6.compareTo(bodyMajor2)
            else -> 0
        }
    }

    private fun validateUnchunkedScalarRawEncodedSize(
        item: CborDataItem,
        comparatorName: String,
    ) {
        if (item.hasCompleteRawSlice()) {
            addCheckedEncodedSize(0uL, completeRawSliceSize(item), comparatorName)
            return
        }
        val tagBytes = nonSlicedTagChainSize(item.tag, comparatorName)
        val rawBody = item.rawByteSizeOrNull()
        if (rawBody != null) {
            addCheckedEncodedSize(tagBytes, rawBody.toULong(), comparatorName)
            return
        }
        val bodyBytes =
            when (item) {
                is CborInteger -> headerByteLength(item.ulongValue).toULong()
                is CborOther -> item.headerAdditionalInfo().headerSize(onIndefinite = { 1uL })
                is CborByteString -> {
                    val len = item.cachedBufferOrNull()!!.limit.toULong()
                    addCheckedEncodedSize(headerByteLength(len).toULong(), len, comparatorName)
                }
                is CborTextString -> {
                    val utf8Len =
                        item.cachedBufferOrNull()?.limit
                            ?: computeUtf8ByteLengthValidating(requireNotNull(item.cachedValueOrNull()))
                    val uLen = utf8Len.toULong()
                    addCheckedEncodedSize(headerByteLength(uLen).toULong(), uLen, comparatorName)
                }
                else -> error("Expected unchunked scalar item")
            }
        addCheckedEncodedSize(tagBytes, bodyBytes, comparatorName)
    }

    private fun otherTokenWireWidth(init: Int): Long =
        when (init) {
            in 0xe0..0xf7 -> 1L
            0xf8 -> 2L
            0xf9 -> 3L
            0xfa -> 5L
            else -> 9L
        }

    private fun scalarCanonicalWireLengthAndValidate(
        item: CborDataItem,
        mode: CanonicalMode,
        comparatorName: String,
    ): Long =
        when (item) {
            is CborInteger -> headerByteLength(item.ulongValue).toLong()
            is CborTextString -> {
                val utf8Len = unchunkedTextUtf8LengthAndValidate(item, comparatorName)
                headerByteLength(utf8Len.toULong()).toLong() + utf8Len
            }
            is CborByteString -> {
                val byteLen = unchunkedByteStringLengthAndValidate(item, comparatorName)
                headerByteLength(byteLen.toULong()).toLong() + byteLen
            }
            is CborSimpleValue, is CborFloat -> {
                var width = 0L
                extractOtherToken(item, mode) { init, _ ->
                    width = otherTokenWireWidth(init)
                }
                width
            }
            else -> error("Expected scalar item")
        }

    @JvmSynthetic
    internal inline fun extractOtherToken(
        item: CborDataItem,
        mode: CanonicalMode,
        onToken: (initialByte: Int, payloadBits: ULong) -> Unit,
    ) {
        when (item) {
            is CborSimpleValue -> {
                if (item.cborSimpleValueType == CborSimpleValueType.RESERVED || item.type == CborOtherType.BREAK) {
                    throw CborException("Reserved simple value type")
                }
                val u = item.unsignedValue.toInt() and 0xff
                if (u < 24) {
                    onToken(0xe0 or u, 0uL)
                } else {
                    onToken(0xf8, u.toULong())
                }
            }
            is CborFloat -> {
                val rawBits = item.value.toRawBits()
                val effective =
                    if ((rawBits and Long.MAX_VALUE) == 0L) {
                        0.0
                    } else {
                        item.value
                    }
                selectShortestFloat(
                    value = effective,
                    canonicalizeNaN = false,
                    canonicalMode = mode,
                    onHalf = { half -> onToken(0xf9, (half and 0xffff).toULong()) },
                    onSingle = { single -> onToken(0xfa, single.toUInt().toULong()) },
                    onDouble = { dbl -> onToken(0xfb, dbl.toULong()) },
                )
            }
            else -> error("Expected CborOther")
        }
    }

    private fun unchunkedTextUtf8LengthAndValidate(
        item: CborTextString,
        comparatorName: String,
    ): Long {
        val cachedBuf = item.cachedBufferOrNull()
        if (cachedBuf != null) {
            val len = cachedBuf.limit
            val totalRaw =
                if (item.hasCompleteRawSlice()) {
                    item.rawByteSizeOrNull()!!.toULong()
                } else {
                    headerByteLength(len.toULong()).toULong() + len.toULong()
                }
            if (totalRaw > Long.MAX_VALUE.toULong()) {
                throwOversizedKey(comparatorName, totalRaw)
            }
            return len
        }
        val text = item.cachedValueOrNull()
        if (text != null) {
            return computeUtf8ByteLengthValidating(text)
        }
        return unchunkedTextRawPayloadLength(item)
    }

    private fun unchunkedTextUtf8LengthNoRawCheck(item: CborTextString): Long {
        val cachedBuf = item.cachedBufferOrNull()
        if (cachedBuf != null) return cachedBuf.limit
        val text = item.cachedValueOrNull()
        if (text != null) return computeUtf8ByteLengthValidating(text)
        return unchunkedTextRawPayloadLength(item)
    }

    private fun unchunkedTextRawPayloadLength(item: CborTextString): Long {
        if (item.rawPayloadByteArrayOrNull() != null) {
            return item.rawPayloadByteArrayLength().toLong()
        }
        val w = item.rawWireOrNull()
        if (w is MemorySegment) {
            val wOff = item.rawWireOffset().toLong()
            val wLen = if (item.rawWireLength() >= 0) item.rawWireLength().toLong() else w.byteSize()
            val hdr = AdditionalInfo.ofByte(w.readByte(wOff)).definiteHeaderSize("Invalid text string header").toLong()
            return wLen - hdr
        }
        val slice = requireNotNull(item.cborSnapshot()) { "value or cbor must be non-null" }
        val hdr = AdditionalInfo.ofByte(slice.readByte(0L)).definiteHeaderSize("Invalid text string header").toLong()
        return slice.byteSize() - hdr
    }

    private fun unchunkedByteStringLengthAndValidate(
        item: CborByteString,
        comparatorName: String,
    ): Long {
        val cachedBuf = item.cachedBufferOrNull()
        if (cachedBuf != null) {
            val len = cachedBuf.limit
            val totalRaw =
                if (item.hasCompleteRawSlice()) {
                    item.rawByteSizeOrNull()!!.toULong()
                } else {
                    headerByteLength(len.toULong()).toULong() + len.toULong()
                }
            if (totalRaw > Long.MAX_VALUE.toULong()) {
                throwOversizedKey(comparatorName, totalRaw)
            }
            return len
        }
        return unchunkedByteStringPayloadLength(item)
    }

    private fun unchunkedByteStringPayloadLength(item: CborByteString): Long {
        val cachedBuf = item.cachedBufferOrNull()
        if (cachedBuf != null) return cachedBuf.limit
        if (item.rawPayloadByteArrayOrNull() != null) {
            return item.rawPayloadByteArrayLength().toLong()
        }
        val w = item.rawWireOrNull()
        if (w is MemorySegment) {
            val wOff = item.rawWireOffset().toLong()
            val wLen = if (item.rawWireLength() >= 0) item.rawWireLength().toLong() else w.byteSize()
            val hdr = AdditionalInfo.ofByte(w.readByte(wOff)).definiteHeaderSize("Invalid byte string header").toLong()
            return wLen - hdr
        }
        val slice = requireNotNull(item.cborSnapshot()) { "buffer or cbor must be non-null" }
        val hdr = AdditionalInfo.ofByte(slice.readByte(0L)).definiteHeaderSize("Invalid byte string header").toLong()
        return slice.byteSize() - hdr
    }

    @JvmSynthetic
    internal fun computeUtf8ByteLengthValidating(text: String): Long {
        val n = text.length
        var bytes = 0L
        var i = 0
        while (i < n) {
            val c = text[i].code
            if (c < 0x80) {
                bytes += 1L
                i++
            } else if (c < 0x800) {
                bytes += 2L
                i++
            } else if (c < 0xD800 || c > 0xDFFF) {
                bytes += 3L
                i++
            } else {
                if (c <= 0xDBFF && i + 1 < n) {
                    val low = text[i + 1].code
                    if (low in 0xDC00..0xDFFF) {
                        bytes += 4L
                        i += 2
                        continue
                    }
                }
                throw CborException("Invalid UTF-8 surrogate sequence in CborTextString")
            }
        }
        return bytes
    }

    private fun compareEqualLengthUnchunkedText(
        a: CborTextString,
        b: CborTextString,
        byteLen: Long,
    ): Int {
        var strA: String? = null
        var arrA: ByteArray? = null
        var arrOffA = 0
        var segA: MemorySegment? = null
        var segOffA = 0L
        withUnchunkedTextPayload(
            item = a,
            onString = { s -> strA = s },
            onBytes = { arr, off, _ ->
                arrA = arr
                arrOffA = off
            },
            onSegment = { seg, off, _ ->
                segA = seg
                segOffA = off
            },
        )

        var strB: String? = null
        var arrB: ByteArray? = null
        var arrOffB = 0
        var segB: MemorySegment? = null
        var segOffB = 0L
        withUnchunkedTextPayload(
            item = b,
            onString = { s -> strB = s },
            onBytes = { arr, off, _ ->
                arrB = arr
                arrOffB = off
            },
            onSegment = { seg, off, _ ->
                segB = seg
                segOffB = off
            },
        )

        if (strA != null && strB != null) {
            return compareStringsByUtf8Bytes(strA, strB)
        }
        if (strA != null) {
            return if (arrB != null) {
                compareStringToBytesEqualLength(strA, arrB, arrOffB)
            } else {
                compareStringToSegmentEqualLength(strA, segB!!, segOffB)
            }
        }
        if (strB != null) {
            return if (arrA != null) {
                -compareStringToBytesEqualLength(strB, arrA, arrOffA)
            } else {
                -compareStringToSegmentEqualLength(strB, segA!!, segOffA)
            }
        }
        return compareEqualLengthBytesOrSegments(arrA, arrOffA, segA, segOffA, arrB, arrOffB, segB, segOffB, byteLen)
    }

    /**
     * Compares two valid UTF-16 [String]s according to unsigned UTF-8 byte order.
     * Because UTF-8 preserves Unicode scalar value (`0..0x10FFFF`) order monotonically,
     * decoding surrogate pairs to full 21-bit code points at the first mismatching position
     * yields the exact unsigned UTF-8 byte comparison result with zero allocations.
     */
    private fun compareStringsByUtf8Bytes(
        a: String,
        b: String,
    ): Int {
        if (a === b) return 0
        val lenA = a.length
        val lenB = b.length
        var ia = 0
        var ib = 0
        while (ia < lenA && ib < lenB) {
            val ca = a[ia].code
            val cb = b[ib].code
            if (ca == cb) {
                ia++
                ib++
                continue
            }
            val cpA =
                if (ca in 0xD800..0xDBFF && ia + 1 < lenA) {
                    0x10000 + ((ca - 0xD800) shl 10) + (a[ia + 1].code - 0xDC00)
                } else {
                    ca
                }
            val cpB =
                if (cb in 0xD800..0xDBFF && ib + 1 < lenB) {
                    0x10000 + ((cb - 0xD800) shl 10) + (b[ib + 1].code - 0xDC00)
                } else {
                    cb
                }
            return cpA.compareTo(cpB)
        }
        return (lenA - ia).compareTo(lenB - ib)
    }

    private fun compareStringToSegmentEqualLength(
        str: String,
        seg: MemorySegment,
        segStart: Long,
    ): Int {
        val n = str.length
        var i = 0
        var pos = segStart
        while (i < n) {
            val c = str[i].code
            if (c < 0x80) {
                val sb = seg.get(ValueLayout.JAVA_BYTE, pos).toInt() and 0xff
                if (c != sb) return c.compareTo(sb)
                pos += 1L
                i++
            } else if (c < 0x800) {
                val b0 = 0xc0 or (c ushr 6)
                val s0 = seg.get(ValueLayout.JAVA_BYTE, pos).toInt() and 0xff
                if (b0 != s0) return b0.compareTo(s0)
                val b1 = 0x80 or (c and 0x3f)
                val s1 = seg.get(ValueLayout.JAVA_BYTE, pos + 1L).toInt() and 0xff
                if (b1 != s1) return b1.compareTo(s1)
                pos += 2L
                i++
            } else if (c < 0xD800 || c > 0xDFFF) {
                val b0 = 0xe0 or (c ushr 12)
                val s0 = seg.get(ValueLayout.JAVA_BYTE, pos).toInt() and 0xff
                if (b0 != s0) return b0.compareTo(s0)
                val b1 = 0x80 or ((c ushr 6) and 0x3f)
                val s1 = seg.get(ValueLayout.JAVA_BYTE, pos + 1L).toInt() and 0xff
                if (b1 != s1) return b1.compareTo(s1)
                val b2 = 0x80 or (c and 0x3f)
                val s2 = seg.get(ValueLayout.JAVA_BYTE, pos + 2L).toInt() and 0xff
                if (b2 != s2) return b2.compareTo(s2)
                pos += 3L
                i++
            } else {
                val cp = 0x10000 + ((c - 0xD800) shl 10) + (str[i + 1].code - 0xDC00)
                val b0 = 0xf0 or (cp ushr 18)
                val s0 = seg.get(ValueLayout.JAVA_BYTE, pos).toInt() and 0xff
                if (b0 != s0) return b0.compareTo(s0)
                val b1 = 0x80 or ((cp ushr 12) and 0x3f)
                val s1 = seg.get(ValueLayout.JAVA_BYTE, pos + 1L).toInt() and 0xff
                if (b1 != s1) return b1.compareTo(s1)
                val b2 = 0x80 or ((cp ushr 6) and 0x3f)
                val s2 = seg.get(ValueLayout.JAVA_BYTE, pos + 2L).toInt() and 0xff
                if (b2 != s2) return b2.compareTo(s2)
                val b3 = 0x80 or (cp and 0x3f)
                val s3 = seg.get(ValueLayout.JAVA_BYTE, pos + 3L).toInt() and 0xff
                if (b3 != s3) return b3.compareTo(s3)
                pos += 4L
                i += 2
            }
        }
        return 0
    }

    private fun compareStringToBytesEqualLength(
        str: String,
        arr: ByteArray,
        arrStart: Int,
    ): Int {
        val n = str.length
        var i = 0
        var pos = arrStart
        while (i < n) {
            val c = str[i].code
            if (c < 0x80) {
                val sb = arr[pos].toInt() and 0xff
                if (c != sb) return c.compareTo(sb)
                pos += 1
                i++
            } else if (c < 0x800) {
                val b0 = 0xc0 or (c ushr 6)
                val s0 = arr[pos].toInt() and 0xff
                if (b0 != s0) return b0.compareTo(s0)
                val b1 = 0x80 or (c and 0x3f)
                val s1 = arr[pos + 1].toInt() and 0xff
                if (b1 != s1) return b1.compareTo(s1)
                pos += 2
                i++
            } else if (c < 0xD800 || c > 0xDFFF) {
                val b0 = 0xe0 or (c ushr 12)
                val s0 = arr[pos].toInt() and 0xff
                if (b0 != s0) return b0.compareTo(s0)
                val b1 = 0x80 or ((c ushr 6) and 0x3f)
                val s1 = arr[pos + 1].toInt() and 0xff
                if (b1 != s1) return b1.compareTo(s1)
                val b2 = 0x80 or (c and 0x3f)
                val s2 = arr[pos + 2].toInt() and 0xff
                if (b2 != s2) return b2.compareTo(s2)
                pos += 3
                i++
            } else {
                val cp = 0x10000 + ((c - 0xD800) shl 10) + (str[i + 1].code - 0xDC00)
                val b0 = 0xf0 or (cp ushr 18)
                val s0 = arr[pos].toInt() and 0xff
                if (b0 != s0) return b0.compareTo(s0)
                val b1 = 0x80 or ((cp ushr 12) and 0x3f)
                val s1 = arr[pos + 1].toInt() and 0xff
                if (b1 != s1) return b1.compareTo(s1)
                val b2 = 0x80 or ((cp ushr 6) and 0x3f)
                val s2 = arr[pos + 2].toInt() and 0xff
                if (b2 != s2) return b2.compareTo(s2)
                val b3 = 0x80 or (cp and 0x3f)
                val s3 = arr[pos + 3].toInt() and 0xff
                if (b3 != s3) return b3.compareTo(s3)
                pos += 4
                i += 2
            }
        }
        return 0
    }

    @JvmSynthetic
    internal inline fun withUnchunkedTextPayload(
        item: CborTextString,
        onString: (String) -> Unit,
        onBytes: (arr: ByteArray, off: Int, end: Int) -> Unit,
        onSegment: (seg: MemorySegment, off: Long, end: Long) -> Unit,
    ) {
        val s = item.cachedValueOrNull()
        if (s != null) {
            onString(s)
            return
        }
        val buf = item.cachedBufferOrNull()
        if (buf != null) {
            onSegment(buf.internalSegment(), 0L, buf.limit)
            return
        }
        val arr = item.rawPayloadByteArrayOrNull()
        if (arr != null) {
            val off = item.rawPayloadByteArrayOffset()
            val len = item.rawPayloadByteArrayLength()
            onBytes(arr, off, off + len)
            return
        }
        val w = item.rawWireOrNull()
        if (w is MemorySegment) {
            val wOff = item.rawWireOffset().toLong()
            val wLen = if (item.rawWireLength() >= 0) item.rawWireLength().toLong() else w.byteSize()
            val hdr = AdditionalInfo.ofByte(w.readByte(wOff)).definiteHeaderSize("Invalid text string header").toLong()
            onSegment(w, wOff + hdr, wOff + wLen)
            return
        }
        val raw = requireNotNull(item.cborSnapshot()) { "value or cbor must be non-null" }
        val hdr = AdditionalInfo.ofByte(raw.readByte(0L)).definiteHeaderSize("Invalid text string header").toLong()
        onSegment(raw, hdr, raw.byteSize())
    }

    @JvmSynthetic
    internal inline fun withUnchunkedByteStringPayload(
        item: CborByteString,
        onBytes: (arr: ByteArray, off: Int, end: Int) -> Unit,
        onSegment: (seg: MemorySegment, off: Long, end: Long) -> Unit,
    ) {
        val buf = item.cachedBufferOrNull()
        if (buf != null) {
            onSegment(buf.internalSegment(), 0L, buf.limit)
            return
        }
        val arr = item.rawPayloadByteArrayOrNull()
        if (arr != null) {
            val off = item.rawPayloadByteArrayOffset()
            val len = item.rawPayloadByteArrayLength()
            onBytes(arr, off, off + len)
            return
        }
        val w = item.rawWireOrNull()
        if (w is MemorySegment) {
            val wOff = item.rawWireOffset().toLong()
            val wLen = if (item.rawWireLength() >= 0) item.rawWireLength().toLong() else w.byteSize()
            val hdr = AdditionalInfo.ofByte(w.readByte(wOff)).definiteHeaderSize("Invalid byte string header").toLong()
            onSegment(w, wOff + hdr, wOff + wLen)
            return
        }
        val raw = requireNotNull(item.cborSnapshot()) { "buffer or cbor must be non-null" }
        val hdr = AdditionalInfo.ofByte(raw.readByte(0L)).definiteHeaderSize("Invalid byte string header").toLong()
        onSegment(raw, hdr, raw.byteSize())
    }

    private fun compareUnchunkedByteStringEqualLength(
        a: CborByteString,
        b: CborByteString,
        byteLen: Long,
    ): Int {
        var arrA: ByteArray? = null
        var arrOffA = 0
        var segA: MemorySegment? = null
        var segOffA = 0L
        withUnchunkedByteStringPayload(
            item = a,
            onBytes = { arr, off, _ ->
                arrA = arr
                arrOffA = off
            },
            onSegment = { seg, off, _ ->
                segA = seg
                segOffA = off
            },
        )

        var arrB: ByteArray? = null
        var arrOffB = 0
        var segB: MemorySegment? = null
        var segOffB = 0L
        withUnchunkedByteStringPayload(
            item = b,
            onBytes = { arr, off, _ ->
                arrB = arr
                arrOffB = off
            },
            onSegment = { seg, off, _ ->
                segB = seg
                segOffB = off
            },
        )

        return compareEqualLengthBytesOrSegments(arrA, arrOffA, segA, segOffA, arrB, arrOffB, segB, segOffB, byteLen)
    }

    private fun compareEqualLengthBytesOrSegments(
        arrA: ByteArray?,
        arrOffA: Int,
        segA: MemorySegment?,
        segOffA: Long,
        arrB: ByteArray?,
        arrOffB: Int,
        segB: MemorySegment?,
        segOffB: Long,
        len: Long,
    ): Int {
        if (len <= 0L) return 0
        if (arrA != null && arrB != null) {
            val n = len.toInt()
            return Arrays.compareUnsigned(arrA, arrOffA, arrOffA + n, arrB, arrOffB, arrOffB + n)
        }
        if (segA != null && segB != null) {
            return compareSegmentsEqualLength(segA, segOffA, segB, segOffB, len)
        }
        return if (arrA != null) {
            compareBytesToSegmentEqualLength(arrA, arrOffA, segB!!, segOffB, len.toInt())
        } else {
            -compareBytesToSegmentEqualLength(arrB!!, arrOffB, segA!!, segOffA, len.toInt())
        }
    }

    private fun compareBytesToSegmentEqualLength(
        arr: ByteArray,
        arrOff: Int,
        seg: MemorySegment,
        segOff: Long,
        len: Int,
    ): Int {
        for (i in 0 until len) {
            val ba = arr[arrOff + i].toInt() and 0xff
            val bb = seg.get(ValueLayout.JAVA_BYTE, segOff + i.toLong()).toInt() and 0xff
            if (ba != bb) return ba.compareTo(bb)
        }
        return 0
    }

    private fun compareSegmentsEqualLength(
        segA: MemorySegment,
        offA: Long,
        segB: MemorySegment,
        offB: Long,
        len: Long,
    ): Int {
        if (len <= 0L) return 0
        val b0A = segA.get(ValueLayout.JAVA_BYTE, offA).toInt() and 0xff
        val b0B = segB.get(ValueLayout.JAVA_BYTE, offB).toInt() and 0xff
        if (b0A != b0B) return b0A.compareTo(b0B)
        if (len > 1L) {
            val mismatch =
                MemorySegment.mismatch(
                    segA,
                    offA + 1L,
                    offA + len,
                    segB,
                    offB + 1L,
                    offB + len,
                )
            if (mismatch >= 0L) {
                val ba = segA.get(ValueLayout.JAVA_BYTE, offA + 1L + mismatch).toInt() and 0xff
                val bb = segB.get(ValueLayout.JAVA_BYTE, offB + 1L + mismatch).toInt() and 0xff
                return ba.compareTo(bb)
            }
        }
        return 0
    }

    private fun headerByteLength(arg: ULong): Int =
        when {
            arg < 24uL -> 1
            arg <= 0xffuL -> 2
            arg <= 0xffffuL -> 3
            arg <= 0xffffffffuL -> 5
            else -> 9
        }

    private fun rawContainerHeaderBytes(
        chunked: Boolean,
        count: Int,
        headerWidthIndicator: Byte,
    ): ULong {
        if (chunked) return 2uL
        val minBytes = headerByteLength(count.toULong()).toULong()
        val explicitBytes =
            when (headerWidthIndicator.toInt()) {
                0 -> 2uL
                1 -> 3uL
                2 -> 5uL
                3 -> 9uL
                else -> return minBytes
            }
        return maxOf(minBytes, explicitBytes)
    }

    private fun throwOversizedKey(
        comparatorName: String,
        invalidSize: ULong,
    ): Nothing {
        throw IllegalArgumentException(
            "$comparatorName key encodedSize() ($invalidSize) must not exceed Long.MAX_VALUE (${Long.MAX_VALUE})",
        )
    }

    private fun completeRawSliceSize(item: CborDataItem): ULong {
        var sum = item.rawByteSizeOrNull()!!.toULong()
        var t = item.tag
        while (t != null) {
            sum += t.rawByteSizeOrNull()!!.toULong()
            t = t.tag
        }
        return sum
    }

    private fun nonSlicedTagChainSize(
        tag: CborTag?,
        comparatorName: String,
    ): ULong {
        var sum = 0uL
        var t = tag
        while (t != null) {
            val sz = t.rawByteSizeOrNull()?.toULong() ?: headerByteLength(t.ulongValue).toULong()
            sum = addCheckedEncodedSize(sum, sz, comparatorName)
            t = t.tag
        }
        return sum
    }

    private fun addCheckedEncodedSize(
        acc: ULong,
        delta: ULong,
        comparatorName: String,
    ): ULong {
        val sum = acc + delta
        if (sum < acc || sum > Long.MAX_VALUE.toULong()) {
            throwOversizedKey(comparatorName, if (sum < acc) ULong.MAX_VALUE else sum)
        }
        return sum
    }

    private fun addExactCanonicalLen(
        acc: Long,
        delta: Long,
    ): Long {
        val sum = acc + delta
        if ((acc xor sum) and (delta xor sum) < 0L) {
            throw CborException("Canonical key wire length exceeds Long.MAX_VALUE")
        }
        return sum
    }

    /**
     * Fused single-pass validation and canonical length measurement:
     * 1. Enforces `root.encodedSize() <= Long.MAX_VALUE` without materializing `ByteArray`s,
     * 2. Validates all canonical map-key rules (`inMapKey = true`),
     * 3. Stages/sorts nested `CborMap`s at most once into [scratch]'s arena cache, and
     * 4. Returns exact canonical deterministic wire byte length.
     */
    private fun validateAndMeasureCanonicalKey(
        scratch: CanonicalCompareScratch,
        root: CborDataItem,
        sortOrder: CanonicalSortOrder,
        mode: CanonicalMode,
        comparatorName: String,
    ): Long {
        var rawTotal = 0uL
        var canonicalTotal = 0L
        scratch.lastValidatedFlags = 0
        scratch.pushWork(root, countRaw = true)

        while (scratch.workTop > 0) {
            val popIdx = scratch.workTop - 1
            scratch.workTop = popIdx
            val cur = scratch.workItems[popIdx]!!
            scratch.workItems[popIdx] = null
            val countRaw = scratch.workCountRaw[popIdx]

            if (cur is CborFloat && cur.value.isNaN()) {
                scratch.lastValidatedFlags = scratch.lastValidatedFlags or SUBTREE_HAS_NAN
            }

            if (cur.canEmitLockedRawSlice() && cur.hasCompleteRawSlice()) {
                val sliceBytes = completeRawSliceSize(cur)
                if (countRaw) {
                    rawTotal = addCheckedEncodedSize(rawTotal, sliceBytes, comparatorName)
                }
                canonicalTotal = addExactCanonicalLen(canonicalTotal, sliceBytes.toLong())
                continue
            }

            val childCountRaw: Boolean
            if (countRaw) {
                if (cur.hasCompleteRawSlice()) {
                    rawTotal = addCheckedEncodedSize(rawTotal, completeRawSliceSize(cur), comparatorName)
                    childCountRaw = false
                } else {
                    rawTotal = addCheckedEncodedSize(rawTotal, nonSlicedTagChainSize(cur.tag, comparatorName), comparatorName)
                    val rawBody = cur.rawByteSizeOrNull()
                    if (rawBody != null) {
                        rawTotal = addCheckedEncodedSize(rawTotal, rawBody.toULong(), comparatorName)
                        childCountRaw = false
                    } else {
                        childCountRaw = true
                    }
                }
            } else {
                childCountRaw = false
            }

            val innerTag = cur.tag
            if (innerTag != null) {
                CborBignum.validateNormalizableTagChain(cur)
            }

            if (cur is CborByteString &&
                !(cur.chunked && cur.preserveChunkedFraming) &&
                innerTag != null &&
                (innerTag.ulongValue == 2uL || innerTag.ulongValue == 3uL)
            ) {
                if (childCountRaw) {
                    rawTotal = addRawByteStringBodySize(scratch, rawTotal, cur, comparatorName)
                }
                val bignumLen = canonicalBignumWireLength(cur, innerTag)
                canonicalTotal = addExactCanonicalLen(canonicalTotal, bignumLen)
                continue
            }

            if (innerTag != null) {
                canonicalTotal = addExactCanonicalLen(canonicalTotal, canonicalTagChainWireLength(innerTag))
            }

            when (cur) {
                is CborInteger -> {
                    val hLen = headerByteLength(cur.ulongValue)
                    if (childCountRaw) {
                        rawTotal = addCheckedEncodedSize(rawTotal, hLen.toULong(), comparatorName)
                    }
                    canonicalTotal = addExactCanonicalLen(canonicalTotal, hLen.toLong())
                }
                is CborSimpleValue, is CborFloat -> {
                    if (childCountRaw) {
                        val rawBody = cur.headerAdditionalInfo().headerSize(onIndefinite = { 1uL })
                        rawTotal = addCheckedEncodedSize(rawTotal, rawBody, comparatorName)
                    }
                    canonicalTotal = addExactCanonicalLen(canonicalTotal, scalarCanonicalWireLengthAndValidate(cur, mode, comparatorName))
                }
                is CborByteString -> {
                    if (!cur.chunked) {
                        if (childCountRaw) {
                            val len = cur.cachedBufferOrNull()!!.limit
                            val uLen = len.toULong()
                            rawTotal = addCheckedEncodedSize(rawTotal, headerByteLength(uLen).toULong() + uLen, comparatorName)
                            canonicalTotal = addExactCanonicalLen(canonicalTotal, headerByteLength(uLen).toLong() + len)
                        } else {
                            val payloadLen = unchunkedByteStringPayloadLength(cur)
                            canonicalTotal =
                                addExactCanonicalLen(canonicalTotal, headerByteLength(payloadLen.toULong()).toLong() + payloadLen)
                        }
                    } else if (cur.preserveChunkedFraming) {
                        if (childCountRaw) {
                            rawTotal = addRawByteStringBodySize(scratch, rawTotal, cur, comparatorName)
                        }
                        val chunks = cur.previewChunks()
                        var chunkedWire = 2L
                        for (i in 0 until chunks.size) {
                            val chunk = chunks[i]
                            if (chunk.chunked || chunk.tag != null) {
                                throw CborException("Byte string chunks must be untagged and definite")
                            }
                            val cLen = unchunkedByteStringPayloadLength(chunk)
                            chunkedWire = addExactCanonicalLen(chunkedWire, headerByteLength(cLen.toULong()).toLong() + cLen)
                        }
                        canonicalTotal = addExactCanonicalLen(canonicalTotal, chunkedWire)
                    } else {
                        if (childCountRaw) {
                            rawTotal = addRawByteStringBodySize(scratch, rawTotal, cur, comparatorName)
                        }
                        val payloadLen = byteStringTotalLengthValidatingChunks(cur)
                        canonicalTotal = addExactCanonicalLen(canonicalTotal, headerByteLength(payloadLen.toULong()).toLong() + payloadLen)
                    }
                }
                is CborTextString -> {
                    if (!cur.chunked) {
                        if (childCountRaw) {
                            val utf8Len =
                                cur.cachedBufferOrNull()?.limit
                                    ?: computeUtf8ByteLengthValidating(requireNotNull(cur.cachedValueOrNull()))
                            val uLen = utf8Len.toULong()
                            rawTotal = addCheckedEncodedSize(rawTotal, headerByteLength(uLen).toULong() + uLen, comparatorName)
                            canonicalTotal = addExactCanonicalLen(canonicalTotal, headerByteLength(uLen).toLong() + utf8Len)
                        } else {
                            val payloadLen = unchunkedTextUtf8LengthNoRawCheck(cur)
                            canonicalTotal =
                                addExactCanonicalLen(canonicalTotal, headerByteLength(payloadLen.toULong()).toLong() + payloadLen)
                        }
                    } else {
                        if (childCountRaw) {
                            rawTotal = addRawTextStringBodySize(scratch, rawTotal, cur, comparatorName)
                        }
                        val payloadLen = textStringTotalUtf8LengthValidating(cur, comparatorName)
                        canonicalTotal = addExactCanonicalLen(canonicalTotal, headerByteLength(payloadLen.toULong()).toLong() + payloadLen)
                    }
                }
                is CborArray -> {
                    val indefinite = cur.chunked && cur.preserveIndefiniteFraming
                    val elems = cur.semanticItems()
                    val rawArr = cur.rawArrayOrNull()
                    val count = rawArr?.size ?: elems.size
                    if (childCountRaw) {
                        val rawHdr = rawContainerHeaderBytes(cur.chunked, count, cur.headerWidthIndicator)
                        rawTotal = addCheckedEncodedSize(rawTotal, rawHdr, comparatorName)
                    }
                    val canonHdr = if (indefinite) 2L else headerByteLength(count.toULong()).toLong()
                    canonicalTotal = addExactCanonicalLen(canonicalTotal, canonHdr)
                    if (rawArr != null) {
                        for (i in count - 1 downTo 0) {
                            scratch.pushWork(rawArr[i], childCountRaw)
                        }
                    } else {
                        for (i in count - 1 downTo 0) {
                            scratch.pushWork(elems[i], childCountRaw)
                        }
                    }
                }
                is CborMap -> {
                    val rawPairs = cur.materializeStreamingPairsForEncoding()
                    if (rawPairs != null) {
                        val count = rawPairs.size
                        if (childCountRaw) {
                            val rawHdr = rawContainerHeaderBytes(cur.chunked, count, cur.headerWidthIndicator)
                            rawTotal = addCheckedEncodedSize(rawTotal, rawHdr, comparatorName)
                        }
                        canonicalTotal = addExactCanonicalLen(canonicalTotal, headerByteLength(count.toULong()).toLong())
                        if (count > 1) {
                            if (!cur.preserveEntryOrder) {
                                prepareSortedMapFromRawPairs(scratch, cur, rawPairs, sortOrder, comparatorName, mode != CanonicalMode.NONE)
                            } else if (!cur.allowDuplicateKeys) {
                                validateUniqueKeysFromRawPairs(scratch, rawPairs, sortOrder, comparatorName, mode != CanonicalMode.NONE)
                            }
                        }
                        for (i in count - 1 downTo 0) {
                            val (k, v) = rawPairs[i]
                            scratch.pushWork(v, childCountRaw)
                            scratch.pushWork(k, childCountRaw)
                        }
                    } else {
                        cur.ensureMaterializedForRead()
                        val flatKvs = cur.flatKvsOrNull()
                        if (flatKvs != null) {
                            val count = flatKvs.size ushr 1
                            if (childCountRaw) {
                                val rawHdr = rawContainerHeaderBytes(cur.chunked, count, cur.headerWidthIndicator)
                                rawTotal = addCheckedEncodedSize(rawTotal, rawHdr, comparatorName)
                            }
                            canonicalTotal = addExactCanonicalLen(canonicalTotal, headerByteLength(count.toULong()).toLong())
                            if (count > 1) {
                                if (!cur.preserveEntryOrder) {
                                    prepareSortedMapFromFlatKvs(scratch, cur, flatKvs, count, sortOrder, comparatorName, mode != CanonicalMode.NONE)
                                } else if (!cur.allowDuplicateKeys) {
                                    validateUniqueKeysFromFlatKvs(scratch, flatKvs, count, sortOrder, comparatorName, mode != CanonicalMode.NONE)
                                }
                            }
                            var idx = flatKvs.size - 2
                            while (idx >= 0) {
                                scratch.pushWork(flatKvs[idx + 1], childCountRaw)
                                scratch.pushWork(flatKvs[idx], childCountRaw)
                                idx -= 2
                            }
                        } else {
                            val backingMap = cur.mapStorageOrNull()!!
                            val expected = backingMap.size
                            if (expected == 0) {
                                if (childCountRaw) {
                                    val rawHdr = rawContainerHeaderBytes(cur.chunked, 0, cur.headerWidthIndicator)
                                    rawTotal = addCheckedEncodedSize(rawTotal, rawHdr, comparatorName)
                                }
                                canonicalTotal = addExactCanonicalLen(canonicalTotal, 1L)
                            } else {
                                val cacheIdx =
                                    stageBackingMapIntoArena(scratch, cur, backingMap, expected, sortOrder, comparatorName, mode != CanonicalMode.NONE)
                                val start = scratch.cachedStarts[cacheIdx]
                                val actualCount = scratch.cachedCounts[cacheIdx]
                                if (childCountRaw) {
                                    val rawHdr = rawContainerHeaderBytes(cur.chunked, actualCount, cur.headerWidthIndicator)
                                    rawTotal = addCheckedEncodedSize(rawTotal, rawHdr, comparatorName)
                                }
                                canonicalTotal = addExactCanonicalLen(canonicalTotal, headerByteLength(actualCount.toULong()).toLong())
                                for (i in start + actualCount - 1 downTo start) {
                                    scratch.pushWork(scratch.sortedValsArena[i]!!, childCountRaw)
                                    scratch.pushWork(scratch.sortedKeysArena[i]!!, childCountRaw)
                                }
                            }
                        }
                    }
                }
            }
        }
        return canonicalTotal
    }

    private fun addRawByteStringBodySize(
        scratch: CanonicalCompareScratch,
        acc: ULong,
        item: CborByteString,
        comparatorName: String,
    ): ULong {
        if (!item.chunked) {
            val len = item.cachedBufferOrNull()!!.limit.toULong()
            val bodySz = addCheckedEncodedSize(headerByteLength(len).toULong(), len, comparatorName)
            return addCheckedEncodedSize(acc, bodySz, comparatorName)
        }
        var total = addCheckedEncodedSize(acc, 2uL, comparatorName)
        val savedTop = scratch.workTop
        val initialChunks = item.previewChunks()
        for (i in initialChunks.size - 1 downTo 0) {
            scratch.pushWorkItemOnly(initialChunks[i])
        }
        while (scratch.workTop > savedTop) {
            val idx = scratch.workTop - 1
            scratch.workTop = idx
            val chunk = scratch.workItems[idx] as CborByteString
            scratch.workItems[idx] = null
            if (chunk.hasCompleteRawSlice()) {
                total = addCheckedEncodedSize(total, completeRawSliceSize(chunk), comparatorName)
            } else {
                total = addCheckedEncodedSize(total, nonSlicedTagChainSize(chunk.tag, comparatorName), comparatorName)
                val rawBody = chunk.rawByteSizeOrNull()
                if (rawBody != null) {
                    total = addCheckedEncodedSize(total, rawBody.toULong(), comparatorName)
                } else if (chunk.chunked) {
                    total = addCheckedEncodedSize(total, 2uL, comparatorName)
                    val sub = chunk.previewChunks()
                    for (i in sub.size - 1 downTo 0) {
                        scratch.pushWorkItemOnly(sub[i])
                    }
                } else {
                    val len = chunk.cachedBufferOrNull()!!.limit.toULong()
                    val sz = addCheckedEncodedSize(headerByteLength(len).toULong(), len, comparatorName)
                    total = addCheckedEncodedSize(total, sz, comparatorName)
                }
            }
        }
        return total
    }

    private fun addRawTextStringBodySize(
        scratch: CanonicalCompareScratch,
        acc: ULong,
        item: CborTextString,
        comparatorName: String,
    ): ULong {
        var total = addCheckedEncodedSize(acc, 2uL, comparatorName)
        val savedTop = scratch.workTop
        val initialChunks = item.previewChunks()
        for (i in initialChunks.size - 1 downTo 0) {
            scratch.pushWorkItemOnly(initialChunks[i])
        }
        while (scratch.workTop > savedTop) {
            val idx = scratch.workTop - 1
            scratch.workTop = idx
            val chunk = scratch.workItems[idx] as CborTextString
            scratch.workItems[idx] = null
            if (chunk.hasCompleteRawSlice()) {
                total = addCheckedEncodedSize(total, completeRawSliceSize(chunk), comparatorName)
            } else {
                total = addCheckedEncodedSize(total, nonSlicedTagChainSize(chunk.tag, comparatorName), comparatorName)
                val rawBody = chunk.rawByteSizeOrNull()
                if (rawBody != null) {
                    total = addCheckedEncodedSize(total, rawBody.toULong(), comparatorName)
                } else if (chunk.chunked) {
                    total = addCheckedEncodedSize(total, 2uL, comparatorName)
                    val sub = chunk.previewChunks()
                    for (i in sub.size - 1 downTo 0) {
                        scratch.pushWorkItemOnly(sub[i])
                    }
                } else {
                    val utf8Len =
                        chunk.cachedBufferOrNull()?.limit
                            ?: computeUtf8ByteLengthValidating(requireNotNull(chunk.cachedValueOrNull()))
                    val uLen = utf8Len.toULong()
                    val sz = addCheckedEncodedSize(headerByteLength(uLen).toULong(), uLen, comparatorName)
                    total = addCheckedEncodedSize(total, sz, comparatorName)
                }
            }
        }
        return total
    }

    private fun canonicalTagChainWireLength(tag: CborTag?): Long {
        var len = 0L
        var t = tag
        while (t != null) {
            len = addExactCanonicalLen(len, headerByteLength(t.ulongValue).toLong())
            t = t.tag
        }
        return len
    }

    private fun canonicalBignumWireLength(
        item: CborByteString,
        innerTag: CborTag,
    ): Long {
        val outerLen = canonicalTagChainWireLength(innerTag.tag)
        var strippedLen = 0L
        var mag = 0uL
        var seenNonZero = false
        forEachByteStringPayload(
            item = item,
            onBytes = { arr, start, end ->
                var p = start
                if (!seenNonZero) {
                    while (p < end && arr[p] == 0.toByte()) {
                        p++
                    }
                    if (p < end) {
                        seenNonZero = true
                    }
                }
                if (seenNonZero) {
                    val rem = (end - p).toLong()
                    val prevLen = strippedLen
                    strippedLen = addExactCanonicalLen(strippedLen, rem)
                    if (strippedLen <= 8L) {
                        var q = p
                        while (q < end) {
                            mag = (mag shl 8) or (arr[q].toULong() and 0xffuL)
                            q++
                        }
                    } else if (prevLen < 8L) {
                        mag = 0uL
                    }
                }
            },
            onSegment = { seg, start, end ->
                var p = start
                if (!seenNonZero) {
                    while (p < end && seg.get(ValueLayout.JAVA_BYTE, p) == 0.toByte()) {
                        p++
                    }
                    if (p < end) {
                        seenNonZero = true
                    }
                }
                if (seenNonZero) {
                    val rem = end - p
                    val prevLen = strippedLen
                    strippedLen = addExactCanonicalLen(strippedLen, rem)
                    if (strippedLen <= 8L) {
                        var q = p
                        while (q < end) {
                            mag = (mag shl 8) or (seg.get(ValueLayout.JAVA_BYTE, q).toULong() and 0xffuL)
                            q++
                        }
                    } else if (prevLen < 8L) {
                        mag = 0uL
                    }
                }
            },
        )
        return if (strippedLen <= 8L) {
            addExactCanonicalLen(outerLen, headerByteLength(mag).toLong())
        } else {
            val bodyBytes = 1L + headerByteLength(strippedLen.toULong()).toLong() + strippedLen
            addExactCanonicalLen(outerLen, bodyBytes)
        }
    }

    private fun byteStringTotalLengthValidatingChunks(item: CborByteString): Long {
        if (!item.chunked) {
            return unchunkedByteStringPayloadLength(item)
        }
        var sum = 0L
        for (chunk in item.previewChunks()) {
            if (chunk.chunked || chunk.tag != null) {
                throw CborException("Byte string chunks must be untagged and definite")
            }
            val chunkLen = unchunkedByteStringPayloadLength(chunk)
            sum = addExactCanonicalLen(sum, chunkLen)
        }
        return sum
    }

    @JvmSynthetic
    internal fun byteStringTotalLengthNoValidate(item: CborByteString): Long {
        if (!item.chunked) {
            return unchunkedByteStringPayloadLength(item)
        }
        var sum = 0L
        for (chunk in item.previewChunks()) {
            sum += unchunkedByteStringPayloadLength(chunk)
        }
        return sum
    }

    @JvmSynthetic
    internal fun textStringTotalUtf8LengthValidating(
        item: CborTextString,
        comparatorName: String,
    ): Long {
        if (!item.chunked) {
            return unchunkedTextUtf8LengthAndValidate(item, comparatorName)
        }
        var sum = 0L
        for (chunk in item.previewChunks()) {
            if (chunk.chunked || chunk.tag != null) {
                throw CborException("Text string chunks must be untagged and definite")
            }
            val chunkLen = unchunkedTextUtf8LengthAndValidate(chunk, comparatorName)
            sum = addExactCanonicalLen(sum, chunkLen)
        }
        return sum
    }

    @JvmSynthetic
    internal inline fun forEachByteStringPayload(
        item: CborByteString,
        onBytes: (arr: ByteArray, start: Int, end: Int) -> Unit,
        onSegment: (seg: MemorySegment, start: Long, end: Long) -> Unit,
    ) {
        if (!item.chunked) {
            withUnchunkedByteStringPayload(item, onBytes, onSegment)
            return
        }
        for (chunk in item.previewChunks()) {
            if (chunk.chunked || chunk.tag != null) {
                throw CborException("Byte string chunks must be untagged and definite")
            }
            withUnchunkedByteStringPayload(chunk, onBytes, onSegment)
        }
    }

    private fun compareStreamingCanonicalBytes(
        scratch: CanonicalCompareScratch,
        o1: CborDataItem,
        o2: CborDataItem,
        sortOrder: CanonicalSortOrder,
        mode: CanonicalMode,
        comparatorName: String,
    ): Int {
        val c1 = scratch.cursor1
        val c2 = scratch.cursor2
        c1.reset(o1, sortOrder, mode, comparatorName)
        c2.reset(o2, sortOrder, mode, comparatorName)

        while (true) {
            val has1 = c1.ensureAvailable()
            val has2 = c2.ensureAvailable()
            if (!has1 || !has2) {
                return if (has1 == has2) {
                    0
                } else if (has1) {
                    1
                } else {
                    -1
                }
            }

            // Bulk fast paths when neither cursor has pending buffered header/UTF-8 continuation bytes
            if (c1.smallRem == 0 && c2.smallRem == 0) {
                val bytes1 = c1.activeBytes
                val bytes2 = c2.activeBytes
                if (bytes1 != null && bytes2 != null) {
                    val step = minOf(c1.bytesEnd - c1.bytesPos, c2.bytesEnd - c2.bytesPos)
                    val cmp = Arrays.compareUnsigned(bytes1, c1.bytesPos, c1.bytesPos + step, bytes2, c2.bytesPos, c2.bytesPos + step)
                    if (cmp != 0) return cmp
                    c1.bytesPos += step
                    c2.bytesPos += step
                    continue
                }
                val seg1 = c1.activeSeg
                val seg2 = c2.activeSeg
                if (seg1 != null && seg2 != null) {
                    val rem1 = c1.segEnd - c1.segPos
                    val rem2 = c2.segEnd - c2.segPos
                    val step = minOf(rem1, rem2)
                    val cmp = compareSegmentsEqualLength(seg1, c1.segPos, seg2, c2.segPos, step)
                    if (cmp != 0) return cmp
                    c1.segPos += step
                    c2.segPos += step
                    continue
                }

                val str1 = c1.activeStr
                val str2 = c2.activeStr
                if (str1 != null && str2 != null) {
                    var i1 = c1.strIdx
                    var i2 = c2.strIdx
                    val len1 = c1.strLen
                    val len2 = c2.strLen
                    while (i1 < len1 && i2 < len2) {
                        val ca = str1[i1].code
                        val cb = str2[i2].code
                        if (ca == cb) {
                            if (ca in 0xD800..0xDBFF) {
                                val la = str1[i1 + 1].code
                                val lb = str2[i2 + 1].code
                                if (la == lb) {
                                    i1 += 2
                                    i2 += 2
                                    continue
                                }
                            } else {
                                i1++
                                i2++
                                continue
                            }
                        }
                        val cpA =
                            if (ca in 0xD800..0xDBFF) {
                                0x10000 + ((ca - 0xD800) shl 10) + (str1[i1 + 1].code - 0xDC00)
                            } else {
                                ca
                            }
                        val cpB =
                            if (cb in 0xD800..0xDBFF) {
                                0x10000 + ((cb - 0xD800) shl 10) + (str2[i2 + 1].code - 0xDC00)
                            } else {
                                cb
                            }
                        return cpA.compareTo(cpB)
                    }
                    c1.strIdx = i1
                    c2.strIdx = i2
                    continue
                }
            }

            val b1 = c1.readSingleByte()
            val b2 = c2.readSingleByte()
            if (b1 != b2) return b1.compareTo(b2)
        }
    }

    // --- CanonicalMap Key-Validation Helpers ---

    @JvmSynthetic
    internal fun validateScalarTagChainSize(
        item: CborDataItem,
        comparatorName: String,
        bodyBytes: ULong,
    ) {
        if (item.hasCompleteRawSlice()) {
            val raw = completeRawSliceSize(item)
            if (raw > Long.MAX_VALUE.toULong()) {
                throwOversizedKey(comparatorName, raw)
            }
            return
        }
        val tagBytes = nonSlicedTagChainSize(item.tag, comparatorName)
        addCheckedEncodedSize(tagBytes, bodyBytes, comparatorName)
    }

    private fun rawBodyBytesOr(
        item: CborDataItem,
        fallback: ULong,
    ): ULong {
        val rb = item.rawByteSizeOrNull()
        return if (rb != null) rb.toULong() else fallback
    }

    @JvmSynthetic
    internal fun validateByteStringSizeForKey(
        item: CborByteString,
        comparatorName: String,
    ) {
        if (!item.chunked) {
            val payloadLen = unchunkedByteStringLengthAndValidate(item, comparatorName)
            if (!item.hasCompleteRawSlice() && item.tag != null) {
                val tagBytes = nonSlicedTagChainSize(item.tag, comparatorName)
                val bodyBytes =
                    rawBodyBytesOr(
                        item,
                        headerByteLength(payloadLen.toULong()).toULong() + payloadLen.toULong(),
                    )
                addCheckedEncodedSize(tagBytes, bodyBytes, comparatorName)
            }
            return
        }
        if (item.hasCompleteRawSlice()) {
            val raw = completeRawSliceSize(item)
            if (raw > Long.MAX_VALUE.toULong()) {
                throwOversizedKey(comparatorName, raw)
            }
        }
        var rawTotal =
            if (item.hasCompleteRawSlice()) {
                0uL
            } else {
                val tagBytes = nonSlicedTagChainSize(item.tag, comparatorName)
                addCheckedEncodedSize(tagBytes, rawBodyBytesOr(item, 2uL), comparatorName)
            }
        var canonicalPayload = 0L
        val chunks = item.previewChunks()
        for (i in 0 until chunks.size) {
            val chunk = chunks[i]
            if (chunk.chunked || chunk.tag != null) {
                throw CborException("Byte string chunks must be untagged and definite")
            }
            val chunkLen = unchunkedByteStringLengthAndValidate(chunk, comparatorName)
            canonicalPayload = addExactCanonicalLen(canonicalPayload, chunkLen)
            if (!item.hasCompleteRawSlice() && item.rawByteSizeOrNull() == null) {
                val chunkRaw =
                    rawBodyBytesOr(
                        chunk,
                        headerByteLength(chunkLen.toULong()).toULong() + chunkLen.toULong(),
                    )
                rawTotal = addCheckedEncodedSize(rawTotal, chunkRaw, comparatorName)
            }
        }
    }

    @JvmSynthetic
    internal fun validateTextStringForKey(
        item: CborTextString,
        comparatorName: String,
    ) {
        if (!item.chunked) {
            val utf8Len = unchunkedTextUtf8LengthAndValidate(item, comparatorName)
            if (!item.hasCompleteRawSlice() && item.tag != null) {
                val tagBytes = nonSlicedTagChainSize(item.tag, comparatorName)
                val bodyBytes =
                    rawBodyBytesOr(
                        item,
                        headerByteLength(utf8Len.toULong()).toULong() + utf8Len.toULong(),
                    )
                addCheckedEncodedSize(tagBytes, bodyBytes, comparatorName)
            }
            return
        }
        if (item.hasCompleteRawSlice()) {
            val raw = completeRawSliceSize(item)
            if (raw > Long.MAX_VALUE.toULong()) {
                throwOversizedKey(comparatorName, raw)
            }
        }
        var rawTotal =
            if (item.hasCompleteRawSlice()) {
                0uL
            } else {
                val tagBytes = nonSlicedTagChainSize(item.tag, comparatorName)
                addCheckedEncodedSize(tagBytes, rawBodyBytesOr(item, 2uL), comparatorName)
            }
        var canonicalPayload = 0L
        val chunks = item.previewChunks()
        for (i in 0 until chunks.size) {
            val chunk = chunks[i]
            if (chunk.chunked || chunk.tag != null) {
                throw CborException("Text string chunks must be untagged and definite")
            }
            val chunkLen = unchunkedTextUtf8LengthAndValidate(chunk, comparatorName)
            canonicalPayload = addExactCanonicalLen(canonicalPayload, chunkLen)
            if (!item.hasCompleteRawSlice() && item.rawByteSizeOrNull() == null) {
                val chunkRaw =
                    rawBodyBytesOr(
                        chunk,
                        headerByteLength(chunkLen.toULong()).toULong() + chunkLen.toULong(),
                    )
                rawTotal = addCheckedEncodedSize(rawTotal, chunkRaw, comparatorName)
            }
        }
    }

    @JvmSynthetic
    internal fun rawEncodedSizeValidating(
        root: CborDataItem,
        comparatorName: String,
    ): ULong {
        val pool = SCRATCH_POOL.get()
        val scratch = pool.acquire()
        try {
            var total = 0uL
            scratch.pushWork(root, countRaw = true)
            while (scratch.workTop > 0) {
                val popIdx = scratch.workTop - 1
                scratch.workTop = popIdx
                val cur = scratch.workItems[popIdx]!!
                scratch.workItems[popIdx] = null
                if (cur.hasCompleteRawSlice()) {
                    total = addCheckedEncodedSize(total, completeRawSliceSize(cur), comparatorName)
                    continue
                }
                total = addCheckedEncodedSize(total, nonSlicedTagChainSize(cur.tag, comparatorName), comparatorName)
                when (cur) {
                    is CborInteger -> {
                        val sz = rawBodyBytesOr(cur, headerByteLength(cur.ulongValue).toULong())
                        total = addCheckedEncodedSize(total, sz, comparatorName)
                    }
                    is CborSimpleValue, is CborFloat -> {
                        val sz = rawBodyBytesOr(cur, cur.encodedSize())
                        total = addCheckedEncodedSize(total, sz, comparatorName)
                    }
                    is CborTextString -> {
                        val rawBody = cur.rawByteSizeOrNull()
                        if (rawBody != null) {
                            total = addCheckedEncodedSize(total, rawBody.toULong(), comparatorName)
                        } else if (cur.chunked) {
                            total = addCheckedEncodedSize(total, 2uL, comparatorName)
                            val chunks = cur.previewChunks()
                            for (i in chunks.size - 1 downTo 0) {
                                scratch.pushWork(chunks[i], countRaw = true)
                            }
                        } else {
                            val utf8Len =
                                cur.cachedBufferOrNull()?.limit
                                    ?: computeUtf8ByteLengthValidating(requireNotNull(cur.cachedValueOrNull()))
                            val sz = headerByteLength(utf8Len.toULong()).toULong() + utf8Len.toULong()
                            total = addCheckedEncodedSize(total, sz, comparatorName)
                        }
                    }
                    is CborByteString -> {
                        val rawBody = cur.rawByteSizeOrNull()
                        if (rawBody != null) {
                            total = addCheckedEncodedSize(total, rawBody.toULong(), comparatorName)
                        } else if (cur.chunked) {
                            total = addCheckedEncodedSize(total, 2uL, comparatorName)
                            val chunks = cur.previewChunks()
                            for (i in chunks.size - 1 downTo 0) {
                                scratch.pushWork(chunks[i], countRaw = true)
                            }
                        } else {
                            val len = cur.cachedBufferOrNull()!!.limit
                            val sz = headerByteLength(len.toULong()).toULong() + len.toULong()
                            total = addCheckedEncodedSize(total, sz, comparatorName)
                        }
                    }
                    is CborArray -> {
                        val rawBody = cur.rawByteSizeOrNull()
                        if (rawBody != null) {
                            total = addCheckedEncodedSize(total, rawBody.toULong(), comparatorName)
                        } else {
                            cur.ensureMaterializedForRead()
                            val arr = cur.rawArrayOrNull()
                            if (arr != null) {
                                val hdr = rawContainerHeaderBytes(cur.chunked, arr.size, cur.headerWidthIndicator)
                                total = addCheckedEncodedSize(total, hdr, comparatorName)
                                for (i in arr.size - 1 downTo 0) {
                                    scratch.pushWork(arr[i], countRaw = true)
                                }
                            } else {
                                val elems = cur.rawListOrNull()!!
                                val hdr = rawContainerHeaderBytes(cur.chunked, elems.size, cur.headerWidthIndicator)
                                total = addCheckedEncodedSize(total, hdr, comparatorName)
                                for (i in elems.size - 1 downTo 0) {
                                    scratch.pushWork(elems[i], countRaw = true)
                                }
                            }
                        }
                    }
                    is CborMap -> {
                        val rawBody = cur.rawByteSizeOrNull()
                        if (rawBody != null) {
                            total = addCheckedEncodedSize(total, rawBody.toULong(), comparatorName)
                        } else {
                            val pairs = cur.materializeStreamingPairsForEncoding()
                            if (pairs != null) {
                                val hdr = rawContainerHeaderBytes(cur.chunked, pairs.size, cur.headerWidthIndicator)
                                total = addCheckedEncodedSize(total, hdr, comparatorName)
                                for (i in pairs.size - 1 downTo 0) {
                                    val (k, v) = pairs[i]
                                    scratch.pushWork(v, countRaw = true)
                                    scratch.pushWork(k, countRaw = true)
                                }
                            } else {
                                cur.ensureMaterializedForRead()
                                val backing = cur.mapStorageOrNull()
                                if (backing is CanonicalMap && backing.hasCleanSnapshot()) {
                                    val n = backing.cleanSnapshotCount()
                                    val hdr = rawContainerHeaderBytes(cur.chunked, n, cur.headerWidthIndicator)
                                    total = addCheckedEncodedSize(total, hdr, comparatorName)
                                    val ks = backing.cleanSnapshotKeysOrNull()!!
                                    val vs = backing.cleanSnapshotValuesOrNull()!!
                                    for (i in n - 1 downTo 0) {
                                        scratch.pushWork(vs[i]!!, countRaw = true)
                                        scratch.pushWork(ks[i]!!, countRaw = true)
                                    }
                                } else {
                                    val entries = cur.semanticItems()
                                    val hdr = rawContainerHeaderBytes(cur.chunked, entries.size, cur.headerWidthIndicator)
                                    total = addCheckedEncodedSize(total, hdr, comparatorName)
                                    for ((k, v) in entries) {
                                        scratch.pushWork(v, countRaw = true)
                                        scratch.pushWork(k, countRaw = true)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            return total
        } finally {
            pool.release(scratch)
        }
    }

    @JvmSynthetic
    internal fun validateSingleCanonicalKey(
        root: CborDataItem,
        sortOrder: CanonicalSortOrder,
        comparatorName: String,
    ): Int {
        val mode =
            if (sortOrder == CanonicalSortOrder.CORE_DETERMINISTIC) {
                CanonicalMode.CORE_DETERMINISTIC
            } else {
                CanonicalMode.LENGTH_FIRST
            }
        val pool = SCRATCH_POOL.get()
        val scratch = pool.acquire()
        try {
            validateAndMeasureCanonicalKey(scratch, root, sortOrder, mode, comparatorName)
            return scratch.lastValidatedFlags
        } finally {
            pool.release(scratch)
        }
    }

    // --- O(1) Pre-Sorted CanonicalMap Encoder Fast Path & Nested Map Check ---

    @JvmSynthetic
    internal fun canStreamCanonicalMapDirectly(
        map: CborMap,
        entries: Map<CborDataItem, CborDataItem>?,
        config: CborEncoderConfig,
    ): Boolean {
        if (map.materializeStreamingPairsForEncoding() != null) return false
        val canonical: CanonicalMap =
            if (entries is CanonicalMap) {
                entries
            } else {
                map.ensureMaterializedForRead()
                map.mapStorageOrNull() as? CanonicalMap ?: return false
            }
        if (!config.narrowFloats || !config.definiteLengthsOnly || !config.normalizeBignums) return false

        val expectedOrder =
            when (config.canonicalMode) {
                CanonicalMode.CORE_DETERMINISTIC -> CanonicalSortOrder.CORE_DETERMINISTIC
                CanonicalMode.LENGTH_FIRST -> CanonicalSortOrder.LENGTH_FIRST
                CanonicalMode.NONE -> return false
            }
        return canonical.isCleanForPreSortedEncoding(expectedOrder, disallowNaN = config.canonicalizeNaN)
    }

    // --- Flat Parallel-Array Sort & Duplicate Detection ---

    @JvmSynthetic
    internal fun sortAndRejectDuplicates(
        keys: Array<CborDataItem?>,
        values: Array<CborDataItem?>,
        count: Int,
        comparator: Comparator<in CborDataItem>,
        duplicateMessagePrefix: String = "Duplicate canonical map key after deterministic normalization",
    ) {
        if (count <= 0) return
        if (count == 1) {
            val k0 = keys[0]!!
            comparator.compare(k0, k0)
            return
        }
        val pool = SCRATCH_POOL.get()
        val scratch = pool.acquire()
        try {
            sortAndRejectDuplicatesRange(scratch, keys, values, 0, count, comparator, duplicateMessagePrefix)
        } finally {
            pool.release(scratch)
        }
    }
}

private fun prepareSortedMapFromRawPairs(
    scratch: CanonicalCompareScratch,
    map: CborMap,
    rawPairs: List<Pair<CborDataItem, CborDataItem>>,
    sortOrder: CanonicalSortOrder,
    comparatorName: String,
    requireCanonicalNaN: Boolean = true,
): Int {
    val existing = scratch.findCachedMap(map)
    if (existing >= 0) return existing
    val count = rawPairs.size
    val start = scratch.reserveArena(count)
    val keys = scratch.sortedKeysArena
    val vals = scratch.sortedValsArena
    for (i in 0 until count) {
        val pair = rawPairs[i]
        keys[start + i] = pair.first
        vals[start + i] = pair.second
    }
    sortAndRejectDuplicatesRange(
        scratch = scratch,
        keys = keys,
        values = vals,
        offset = start,
        count = count,
        comparator = scratch.comparatorFor(sortOrder, comparatorName, requireCanonicalNaN),
        duplicateMessagePrefix = "Duplicate canonical map key produced during deterministic normalization",
    )
    return scratch.recordCachedMap(map, start, count)
}

private fun prepareSortedMapFromFlatKvs(
    scratch: CanonicalCompareScratch,
    map: CborMap,
    flatKvs: Array<CborDataItem>,
    count: Int,
    sortOrder: CanonicalSortOrder,
    comparatorName: String,
    requireCanonicalNaN: Boolean = true,
): Int {
    val existing = scratch.findCachedMap(map)
    if (existing >= 0) return existing
    val start = scratch.reserveArena(count)
    val keys = scratch.sortedKeysArena
    val vals = scratch.sortedValsArena
    var src = 0
    for (i in 0 until count) {
        keys[start + i] = flatKvs[src]
        vals[start + i] = flatKvs[src + 1]
        src += 2
    }
    sortAndRejectDuplicatesRange(
        scratch = scratch,
        keys = keys,
        values = vals,
        offset = start,
        count = count,
        comparator = scratch.comparatorFor(sortOrder, comparatorName, requireCanonicalNaN),
        duplicateMessagePrefix = "Duplicate canonical map key produced during deterministic normalization",
    )
    return scratch.recordCachedMap(map, start, count)
}

private fun stageBackingMapIntoArena(
    scratch: CanonicalCompareScratch,
    map: CborMap,
    backingMap: Map<CborDataItem, CborDataItem>,
    expectedCount: Int,
    sortOrder: CanonicalSortOrder,
    comparatorName: String,
    requireCanonicalNaN: Boolean = true,
): Int {
    val existing = scratch.findCachedMap(map)
    if (existing >= 0) return existing

    if (backingMap is CanonicalMap && !map.preserveEntryOrder && backingMap.isCleanForSortOrder(sortOrder)) {
        val n = backingMap.ensureCleanSnapshot()
        val start = scratch.reserveArena(n)
        if (n > 0) {
            System.arraycopy(backingMap.cleanSnapshotKeysOrNull()!!, 0, scratch.sortedKeysArena, start, n)
            System.arraycopy(backingMap.cleanSnapshotValuesOrNull()!!, 0, scratch.sortedValsArena, start, n)
        }
        return scratch.recordCachedMap(map, start, n)
    }

    val start = scratch.sortedArenaTop
    scratch.ensureArenaCapacity(start + expectedCount)
    scratch.arenaWritePos = start
    backingMap.forEach(scratch.arenaCopyConsumer)
    val actualCount = scratch.arenaWritePos - start
    scratch.sortedArenaTop = start + actualCount

    if (actualCount > 1 && (!map.preserveEntryOrder || !map.allowDuplicateKeys)) {
        if (!map.preserveEntryOrder) {
            sortAndRejectDuplicatesRange(
                scratch = scratch,
                keys = scratch.sortedKeysArena,
                values = scratch.sortedValsArena,
                offset = start,
                count = actualCount,
                comparator = scratch.comparatorFor(sortOrder, comparatorName, requireCanonicalNaN),
                duplicateMessagePrefix = "Duplicate canonical map key produced during deterministic normalization",
            )
        } else {
            validateUniqueKeysInArenaCopy(
                scratch = scratch,
                sourceOffset = start,
                count = actualCount,
                sortOrder = sortOrder,
                comparatorName = comparatorName,
                requireCanonicalNaN = requireCanonicalNaN,
            )
        }
    }
    return scratch.recordCachedMap(map, start, actualCount)
}

private fun validateUniqueKeysFromRawPairs(
    scratch: CanonicalCompareScratch,
    rawPairs: List<Pair<CborDataItem, CborDataItem>>,
    sortOrder: CanonicalSortOrder,
    comparatorName: String,
    requireCanonicalNaN: Boolean,
) {
    val count = rawPairs.size
    val savedTop = scratch.sortedArenaTop
    val start = scratch.reserveArena(count)
    try {
        val keys = scratch.sortedKeysArena
        val vals = scratch.sortedValsArena
        for (i in 0 until count) {
            val pair = rawPairs[i]
            keys[start + i] = pair.first
            vals[start + i] = pair.second
        }
        sortAndRejectDuplicatesRange(
            scratch = scratch,
            keys = keys,
            values = vals,
            offset = start,
            count = count,
            comparator = scratch.comparatorFor(sortOrder, comparatorName, requireCanonicalNaN),
            duplicateMessagePrefix = "Duplicate canonical map key produced during deterministic normalization",
        )
    } finally {
        java.util.Arrays.fill(scratch.sortedKeysArena, start, start + count, null)
        java.util.Arrays.fill(scratch.sortedValsArena, start, start + count, null)
        scratch.sortedArenaTop = savedTop
    }
}

private fun validateUniqueKeysFromFlatKvs(
    scratch: CanonicalCompareScratch,
    flatKvs: Array<CborDataItem>,
    count: Int,
    sortOrder: CanonicalSortOrder,
    comparatorName: String,
    requireCanonicalNaN: Boolean,
) {
    val savedTop = scratch.sortedArenaTop
    val start = scratch.reserveArena(count)
    try {
        val keys = scratch.sortedKeysArena
        val vals = scratch.sortedValsArena
        var src = 0
        for (i in 0 until count) {
            keys[start + i] = flatKvs[src]
            vals[start + i] = flatKvs[src + 1]
            src += 2
        }
        sortAndRejectDuplicatesRange(
            scratch = scratch,
            keys = keys,
            values = vals,
            offset = start,
            count = count,
            comparator = scratch.comparatorFor(sortOrder, comparatorName, requireCanonicalNaN),
            duplicateMessagePrefix = "Duplicate canonical map key produced during deterministic normalization",
        )
    } finally {
        java.util.Arrays.fill(scratch.sortedKeysArena, start, start + count, null)
        java.util.Arrays.fill(scratch.sortedValsArena, start, start + count, null)
        scratch.sortedArenaTop = savedTop
    }
}

private fun validateUniqueKeysInArenaCopy(
    scratch: CanonicalCompareScratch,
    sourceOffset: Int,
    count: Int,
    sortOrder: CanonicalSortOrder,
    comparatorName: String,
    requireCanonicalNaN: Boolean,
) {
    val savedTop = scratch.sortedArenaTop
    val start = scratch.reserveArena(count)
    try {
        System.arraycopy(scratch.sortedKeysArena, sourceOffset, scratch.sortedKeysArena, start, count)
        System.arraycopy(scratch.sortedValsArena, sourceOffset, scratch.sortedValsArena, start, count)
        sortAndRejectDuplicatesRange(
            scratch = scratch,
            keys = scratch.sortedKeysArena,
            values = scratch.sortedValsArena,
            offset = start,
            count = count,
            comparator = scratch.comparatorFor(sortOrder, comparatorName, requireCanonicalNaN),
            duplicateMessagePrefix = "Duplicate canonical map key produced during deterministic normalization",
        )
    } finally {
        java.util.Arrays.fill(scratch.sortedKeysArena, start, start + count, null)
        java.util.Arrays.fill(scratch.sortedValsArena, start, start + count, null)
        scratch.sortedArenaTop = savedTop
    }
}

private fun sortAndRejectDuplicatesRange(
    scratch: CanonicalCompareScratch,
    keys: Array<CborDataItem?>,
    values: Array<CborDataItem?>,
    offset: Int,
    count: Int,
    comparator: Comparator<in CborDataItem>,
    duplicateMessagePrefix: String,
) {
    if (count <= 0) return
    val end = offset + count
    if (count == 1) {
        val k0 = keys[offset]!!
        comparator.compare(k0, k0)
        return
    }

    // Fast O(N) check for already-sorted runs (zero work when already sorted)
    var sortedEnd = offset + 1
    while (sortedEnd < end) {
        val prev = keys[sortedEnd - 1]!!
        val curr = keys[sortedEnd]!!
        val cmp = comparator.compare(prev, curr)
        if (cmp == 0) {
            throw CborException("$duplicateMessagePrefix: ${previewCborItem(curr)}")
        }
        if (cmp > 0) break
        sortedEnd++
    }
    if (sortedEnd == end) return

    if (count <= 32) {
        binaryInsertionSort(keys, values, sortedEnd, offset, end, comparator, duplicateMessagePrefix)
        return
    }

    // Sort small runs with binary insertion sort, keeping [offset, firstRunEnd) intact
    val runBlock = 32
    val firstRunEnd =
        if (sortedEnd - offset < runBlock) {
            val rEnd = offset + runBlock
            binaryInsertionSort(keys, values, sortedEnd, offset, rEnd, comparator, duplicateMessagePrefix)
            rEnd
        } else {
            sortedEnd
        }

    var blockStart = firstRunEnd
    while (blockStart < end) {
        val blockEnd = minOf(blockStart + runBlock, end)
        binaryInsertionSort(keys, values, blockStart + 1, blockStart, blockEnd, comparator, duplicateMessagePrefix)
        blockStart = blockEnd
    }

    // Bottom-up merge using pooled scratch buffers (zero per-sort array allocations)
    val maxRuns = (end - firstRunEnd + runBlock - 1) / runBlock + 1
    scratch.ensureSortAux(count, maxRuns + 1)
    val auxKeys = scratch.sortAuxKeys
    val auxVals = scratch.sortAuxVals
    val runStarts = scratch.sortRunStarts

    // Normalize runStarts to 0-based relative indices [0 .. count]
    var numRuns = 0
    runStarts[numRuns++] = 0
    var pos = firstRunEnd - offset
    while (pos < count) {
        runStarts[numRuns++] = pos
        pos = minOf(pos + runBlock, count)
    }
    runStarts[numRuns] = count

    // First merge pass: read from keys[offset + ...], write to auxKeys[0 .. count)
    var nextRuns = 0
    var r = 0
    while (r < numRuns) {
        if (r + 1 < numRuns) {
            val leftStart = runStarts[r]
            val mid = runStarts[r + 1]
            val rightEnd = runStarts[r + 2]
            mergeSortedRunsWithOffsets(
                srcKeys = keys,
                srcVals = values,
                srcBase = offset,
                dstKeys = auxKeys,
                dstVals = auxVals,
                dstBase = 0,
                leftStart = leftStart,
                mid = mid,
                rightEnd = rightEnd,
                comparator = comparator,
                duplicateMessagePrefix = duplicateMessagePrefix,
            )
            runStarts[nextRuns++] = leftStart
            r += 2
        } else {
            val start = runStarts[r]
            val len = count - start
            System.arraycopy(keys, offset + start, auxKeys, start, len)
            System.arraycopy(values, offset + start, auxVals, start, len)
            runStarts[nextRuns++] = start
            r += 1
        }
    }
    runStarts[nextRuns] = count
    numRuns = nextRuns

    var inAux = true
    while (numRuns > 1) {
        nextRuns = 0
        r = 0
        val sKeys = if (inAux) auxKeys else keys
        val sVals = if (inAux) auxVals else values
        val sBase = if (inAux) 0 else offset
        val dKeys = if (inAux) keys else auxKeys
        val dVals = if (inAux) values else auxVals
        val dBase = if (inAux) offset else 0

        while (r < numRuns) {
            if (r + 1 < numRuns) {
                val leftStart = runStarts[r]
                val mid = runStarts[r + 1]
                val rightEnd = runStarts[r + 2]
                mergeSortedRunsWithOffsets(
                    srcKeys = sKeys,
                    srcVals = sVals,
                    srcBase = sBase,
                    dstKeys = dKeys,
                    dstVals = dVals,
                    dstBase = dBase,
                    leftStart = leftStart,
                    mid = mid,
                    rightEnd = rightEnd,
                    comparator = comparator,
                    duplicateMessagePrefix = duplicateMessagePrefix,
                )
                runStarts[nextRuns++] = leftStart
                r += 2
            } else {
                val start = runStarts[r]
                val len = count - start
                System.arraycopy(sKeys, sBase + start, dKeys, dBase + start, len)
                System.arraycopy(sVals, sBase + start, dVals, dBase + start, len)
                runStarts[nextRuns++] = start
                r += 1
            }
        }
        runStarts[nextRuns] = count
        numRuns = nextRuns
        inAux = !inAux
    }

    if (inAux) {
        System.arraycopy(auxKeys, 0, keys, offset, count)
        System.arraycopy(auxVals, 0, values, offset, count)
    }
}

private fun binaryInsertionSort(
    keys: Array<CborDataItem?>,
    values: Array<CborDataItem?>,
    startUnsorted: Int,
    lo: Int,
    hi: Int,
    comparator: Comparator<in CborDataItem>,
    duplicateMessagePrefix: String,
) {
    if (hi - lo == 1) {
        val single = keys[lo]!!
        comparator.compare(single, single)
        return
    }
    var i = startUnsorted
    while (i < hi) {
        val key = keys[i]!!
        val value = values[i]
        var left = lo
        var right = i
        while (left < right) {
            val mid = (left + right) ushr 1
            val cmp = comparator.compare(key, keys[mid]!!)
            when {
                cmp == 0 -> throw CborException("$duplicateMessagePrefix: ${previewCborItem(key)}")
                cmp < 0 -> right = mid
                else -> left = mid + 1
            }
        }
        val n = i - left
        if (n > 0) {
            System.arraycopy(keys, left, keys, left + 1, n)
            System.arraycopy(values, left, values, left + 1, n)
            keys[left] = key
            values[left] = value
        }
        i++
    }
}

private fun mergeSortedRunsWithOffsets(
    srcKeys: Array<CborDataItem?>,
    srcVals: Array<CborDataItem?>,
    srcBase: Int,
    dstKeys: Array<CborDataItem?>,
    dstVals: Array<CborDataItem?>,
    dstBase: Int,
    leftStart: Int,
    mid: Int,
    rightEnd: Int,
    comparator: Comparator<in CborDataItem>,
    duplicateMessagePrefix: String,
) {
    val boundaryRight = srcKeys[srcBase + mid]!!
    val boundaryCmp = comparator.compare(srcKeys[srcBase + mid - 1]!!, boundaryRight)
    if (boundaryCmp == 0) {
        throw CborException("$duplicateMessagePrefix: ${previewCborItem(boundaryRight)}")
    }
    if (boundaryCmp < 0) {
        val total = rightEnd - leftStart
        System.arraycopy(srcKeys, srcBase + leftStart, dstKeys, dstBase + leftStart, total)
        System.arraycopy(srcVals, srcBase + leftStart, dstVals, dstBase + leftStart, total)
        return
    }

    var p = leftStart
    var q = mid
    var out = dstBase + leftStart
    while (p < mid && q < rightEnd) {
        val lk = srcKeys[srcBase + p]!!
        val rk = srcKeys[srcBase + q]!!
        val cmp = comparator.compare(lk, rk)
        when {
            cmp == 0 -> throw CborException("$duplicateMessagePrefix: ${previewCborItem(rk)}")
            cmp < 0 -> {
                dstKeys[out] = lk
                dstVals[out] = srcVals[srcBase + p]
                p++
            }
            else -> {
                dstKeys[out] = rk
                dstVals[out] = srcVals[srcBase + q]
                q++
            }
        }
        out++
    }
    if (p < mid) {
        val rem = mid - p
        System.arraycopy(srcKeys, srcBase + p, dstKeys, out, rem)
        System.arraycopy(srcVals, srcBase + p, dstVals, out, rem)
    } else if (q < rightEnd) {
        val rem = rightEnd - q
        System.arraycopy(srcKeys, srcBase + q, dstKeys, out, rem)
        System.arraycopy(srcVals, srcBase + q, dstVals, out, rem)
    }
}
