package technology.westberg.kotlinx.cbor

import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborFloat
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborOtherType
import technology.westberg.kotlinx.cbor.model.CborSimpleValue
import technology.westberg.kotlinx.cbor.model.CborSimpleValueType
import technology.westberg.kotlinx.cbor.model.CborTextString
import technology.westberg.kotlinx.cbor.model.MAX_CONTAINER_PATH_CHARS
import technology.westberg.kotlinx.cbor.model.MAX_CONTAINER_PATH_DEPTH
import technology.westberg.kotlinx.cbor.model.MultiSlabSlice
import technology.westberg.kotlinx.cbor.model.isRawSliceLocked
import technology.westberg.kotlinx.cbor.model.previewCborItem
import technology.westberg.kotlinx.cbor.model.simpleIdentifierOrNull
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout

internal class CanonicalKeyScratch private constructor() {
    companion object {
        private const val INITIAL_BYTE_CAPACITY: Int = 256
        private const val RETAINED_BYTE_CAP_LIMIT: Int = 65_536
        private const val INITIAL_SLOT_CAPACITY: Int = 16

        @JvmSynthetic
        internal fun create(): CanonicalKeyScratch = CanonicalKeyScratch()
    }

    @get:JvmSynthetic
    var buf: ByteArray = ByteArray(INITIAL_BYTE_CAPACITY)
        private set

    private var seg: MemorySegment = MemorySegment.ofArray(buf)

    @get:JvmSynthetic
    @set:JvmSynthetic
    var byteWatermark: Int = 0

    @get:JvmSynthetic
    var starts: IntArray = IntArray(INITIAL_SLOT_CAPACITY)
        private set

    @get:JvmSynthetic
    var ends: IntArray = IntArray(INITIAL_SLOT_CAPACITY)
        private set

    @get:JvmSynthetic
    var order: IntArray = IntArray(INITIAL_SLOT_CAPACITY)
        private set

    private var mergeTmp: IntArray = IntArray(INITIAL_SLOT_CAPACITY)

    @get:JvmSynthetic
    var values: Array<CborDataItem?> = arrayOfNulls(INITIAL_SLOT_CAPACITY)
        private set

    @get:JvmSynthetic
    @set:JvmSynthetic
    var slotWatermark: Int = 0

    private var complexKeyCtx: Any? = null
    private var complexKeyConfig: CborEncoderConfig? = null
    private var pendingDuplicatePreview: String? = null

    @JvmSynthetic
    fun popFrame(
        baseByte: Int,
        baseSlot: Int,
        count: Int,
    ) {
        val v = values
        val limit = minOf(baseSlot + count, v.size)
        for (i in baseSlot until limit) {
            v[i] = null
        }
        slotWatermark = baseSlot
        byteWatermark = baseByte
    }

    @JvmSynthetic
    fun reset() {
        if (slotWatermark > 0) {
            val v = values
            val limit = minOf(slotWatermark, v.size)
            for (i in 0 until limit) {
                v[i] = null
            }
            slotWatermark = 0
        }
        byteWatermark = 0
        if (buf.size > RETAINED_BYTE_CAP_LIMIT) {
            val shrunk = ByteArray(4096)
            buf = shrunk
            seg = MemorySegment.ofArray(shrunk)
        }
    }

    @JvmSynthetic
    fun throwPendingDuplicate(containerPath: String): Nothing {
        val preview = pendingDuplicatePreview ?: "<key>"
        pendingDuplicatePreview = null
        throw CborException("Duplicate canonical map key $preview in $containerPath")
    }

    @JvmSynthetic
    fun prepareMapFrame(
        config: CborEncoderConfig,
        item: CborMap,
        rawPairs: List<Pair<CborDataItem, CborDataItem>>?,
        flatKvs: Array<CborDataItem>?,
        entriesMap: Map<CborDataItem, CborDataItem>?,
        count: Int,
    ): Int {
        val baseByte = byteWatermark
        val baseSlot = slotWatermark
        var ok = false
        try {
            ensureSlots(baseSlot + count)
            slotWatermark = baseSlot + count

            if (rawPairs != null) {
                for (i in 0 until count) {
                    val pair = rawPairs[i]
                    encodeKeyIntoSlot(config, pair.first, pair.second, baseSlot + i)
                }
            } else if (flatKvs != null) {
                for (i in 0 until count) {
                    val base = i shl 1
                    encodeKeyIntoSlot(config, flatKvs[base], flatKvs[base + 1], baseSlot + i)
                }
            } else {
                var i = 0
                for ((k, v) in entriesMap!!) {
                    encodeKeyIntoSlot(config, k, v, baseSlot + i)
                    i++
                }
            }

            val allowDuplicates = item.allowsDuplicateKeysUnder(config)
            if (!item.preserveEntryOrder || !allowDuplicates) {
                val sortOrder =
                    if (config.canonicalMode == CanonicalMode.CORE_DETERMINISTIC) {
                        CanonicalSortOrder.CORE_DETERMINISTIC
                    } else {
                        CanonicalSortOrder.LENGTH_FIRST
                    }
                sortSlotRange(seg, starts, ends, order, mergeTmp, baseSlot, count, sortOrder)
                if (!allowDuplicates) {
                    val dupSlot = findAdjacentDuplicateSlot(seg, starts, ends, order, baseSlot, count)
                    if (dupSlot >= 0) {
                        pendingDuplicatePreview = formatDuplicateCanonicalKeyPreview(buf, starts[dupSlot], ends[dupSlot])
                        return -1
                    }
                }
            }
            ok = true
            return baseSlot
        } finally {
            if (!ok) {
                popFrame(baseByte, baseSlot, count)
            }
        }
    }

    private fun ensureSlots(required: Int) {
        if (required <= starts.size) return
        val doubled = starts.size shl 1
        val newCap = if (doubled > 0 && doubled >= required) doubled else required
        starts = starts.copyOf(newCap)
        ends = ends.copyOf(newCap)
        order = order.copyOf(newCap)
        mergeTmp = IntArray(newCap)
        values = values.copyOf(newCap)
    }

    private fun ensureHeadroom(maxBytes: Int): Int {
        val start = byteWatermark
        val required =
            try {
                Math.addExact(start, maxBytes)
            } catch (_: ArithmeticException) {
                throw CborException("Canonical key scratch arena overflow")
            }
        if (required > buf.size) {
            growBytes(required)
        }
        return start
    }

    private fun reserveBytes(len: Int): Int {
        val start = ensureHeadroom(len)
        byteWatermark = start + len
        return start
    }

    private fun growBytes(required: Int) {
        var cap = buf.size
        while (cap < required) {
            val doubled = cap shl 1
            cap = if (doubled > 0) doubled else required
            if (doubled <= 0) break
        }
        val grown = buf.copyOf(cap)
        buf = grown
        seg = MemorySegment.ofArray(grown)
    }

    private fun encodeKeyIntoSlot(
        config: CborEncoderConfig,
        key: CborDataItem,
        value: CborDataItem,
        slot: Int,
    ) {
        if (!key.isRawSliceLocked && key.tag == null) {
            when (key) {
                is CborInteger -> {
                    val kStart = ensureHeadroom(9)
                    val endPos = writeCborHeaderToArray(buf, kStart, key.majorType.value, key.ulongValue.toLong())
                    byteWatermark = endPos
                    starts[slot] = kStart
                    ends[slot] = endPos
                    order[slot] = slot
                    values[slot] = value
                    return
                }
                is CborSimpleValue -> {
                    if (key.cborSimpleValueType == CborSimpleValueType.RESERVED) {
                        throw CborException("Reserved simple value type")
                    }
                    val u = key.unsignedValue.toInt()
                    val kStart = ensureHeadroom(2)
                    val b = buf
                    val endPos =
                        if (u < 24) {
                            b[kStart] = (0xe0 or u).toByte()
                            kStart + 1
                        } else {
                            b[kStart] = 0xf8.toByte()
                            b[kStart + 1] = u.toByte()
                            kStart + 2
                        }
                    byteWatermark = endPos
                    starts[slot] = kStart
                    ends[slot] = endPos
                    order[slot] = slot
                    values[slot] = value
                    return
                }
                is CborFloat -> {
                    if (!key.value.isNaN()) {
                        val kStart = ensureHeadroom(9)
                        val endPos = encodeFiniteFloatKeyIntoArray(config, key, buf, kStart)
                        byteWatermark = endPos
                        starts[slot] = kStart
                        ends[slot] = endPos
                        order[slot] = slot
                        values[slot] = value
                        return
                    }
                }
                is CborTextString -> {
                    if (!key.chunked) {
                        val rawBytes = key.rawPayloadByteArrayOrNull()
                        if (rawBytes != null) {
                            val rawLen = key.rawPayloadByteArrayLength()
                            if (rawLen <= Int.MAX_VALUE - 9) {
                                val kStart = ensureHeadroom(9 + rawLen)
                                val p = writeCborHeaderToArray(buf, kStart, 3, rawLen.toLong())
                                if (rawLen > 0) {
                                    System.arraycopy(rawBytes, key.rawPayloadByteArrayOffset(), buf, p, rawLen)
                                }
                                val endPos = p + rawLen
                                byteWatermark = endPos
                                starts[slot] = kStart
                                ends[slot] = endPos
                                order[slot] = slot
                                values[slot] = value
                                return
                            }
                        }
                        val cached = key.cachedBufferOrNull()
                        if (cached != null) {
                            val pLenLong = cached.limit
                            if (pLenLong <= Int.MAX_VALUE - 9) {
                                val pLen = pLenLong.toInt()
                                val kStart = ensureHeadroom(9 + pLen)
                                val p = writeCborHeaderToArray(buf, kStart, 3, pLenLong)
                                if (pLen > 0) {
                                    MemorySegment.copy(cached.internalSegment(), ValueLayout.JAVA_BYTE, 0L, buf, p, pLen)
                                }
                                val endPos = p + pLen
                                byteWatermark = endPos
                                starts[slot] = kStart
                                ends[slot] = endPos
                                order[slot] = slot
                                values[slot] = value
                                return
                            }
                        }
                        when (val wire = key.rawWireOrNull()) {
                            is MemorySegment -> {
                                val baseOff = key.rawWireOffset().toLong()
                                val wireLen = key.rawWireLength().let { if (it >= 0) it.toLong() else wire.byteSize() }
                                val hdrOff = definitePayloadOffsetInWireSegment(wire, baseOff, wireLen, "Invalid text string header")
                                val pLenLong = wireLen - hdrOff
                                if (pLenLong <= Int.MAX_VALUE - 9) {
                                    val pLen = pLenLong.toInt()
                                    val kStart = ensureHeadroom(9 + pLen)
                                    val p = writeCborHeaderToArray(buf, kStart, 3, pLenLong)
                                    if (pLen > 0) {
                                        MemorySegment.copy(wire, ValueLayout.JAVA_BYTE, baseOff + hdrOff, buf, p, pLen)
                                    }
                                    val endPos = p + pLen
                                    byteWatermark = endPos
                                    starts[slot] = kStart
                                    ends[slot] = endPos
                                    order[slot] = slot
                                    values[slot] = value
                                    return
                                }
                            }
                            is MultiSlabSlice -> {
                                val hdrOff = definitePayloadOffsetInMultiSlab(wire, "Invalid text string header")
                                val pLenLong = wire.byteLength - hdrOff
                                if (pLenLong <= Int.MAX_VALUE - 9) {
                                    val pLen = pLenLong.toInt()
                                    val kStart = ensureHeadroom(9 + pLen)
                                    val p = writeCborHeaderToArray(buf, kStart, 3, pLenLong)
                                    if (pLen > 0) {
                                        copyMultiSlabPayloadToArray(wire, hdrOff, buf, p, pLen)
                                    }
                                    val endPos = p + pLen
                                    byteWatermark = endPos
                                    starts[slot] = kStart
                                    ends[slot] = endPos
                                    order[slot] = slot
                                    values[slot] = value
                                    return
                                }
                            }
                        }
                        val text = key.value
                        val charLen = text.length
                        if (charLen <= (Int.MAX_VALUE - 9) / 3) {
                            val kStart = ensureHeadroom(9 + charLen * 3)
                            val endPos = encodeUtf8StringKeyIntoArray(text, buf, kStart)
                            byteWatermark = endPos
                            starts[slot] = kStart
                            ends[slot] = endPos
                            order[slot] = slot
                            values[slot] = value
                            return
                        }
                    }
                }
                is CborByteString -> {
                    if (!key.chunked) {
                        val rawBytes = key.rawPayloadByteArrayOrNull()
                        if (rawBytes != null) {
                            val rawLen = key.rawPayloadByteArrayLength()
                            if (rawLen <= Int.MAX_VALUE - 9) {
                                val kStart = ensureHeadroom(9 + rawLen)
                                val p = writeCborHeaderToArray(buf, kStart, 2, rawLen.toLong())
                                if (rawLen > 0) {
                                    System.arraycopy(rawBytes, key.rawPayloadByteArrayOffset(), buf, p, rawLen)
                                }
                                val endPos = p + rawLen
                                byteWatermark = endPos
                                starts[slot] = kStart
                                ends[slot] = endPos
                                order[slot] = slot
                                values[slot] = value
                                return
                            }
                        }
                        val cached = key.cachedBufferOrNull()
                        if (cached != null) {
                            val pLenLong = cached.limit
                            if (pLenLong <= Int.MAX_VALUE - 9) {
                                val pLen = pLenLong.toInt()
                                val kStart = ensureHeadroom(9 + pLen)
                                val p = writeCborHeaderToArray(buf, kStart, 2, pLenLong)
                                if (pLen > 0) {
                                    MemorySegment.copy(cached.internalSegment(), ValueLayout.JAVA_BYTE, 0L, buf, p, pLen)
                                }
                                val endPos = p + pLen
                                byteWatermark = endPos
                                starts[slot] = kStart
                                ends[slot] = endPos
                                order[slot] = slot
                                values[slot] = value
                                return
                            }
                        }
                        when (val wire = key.rawWireOrNull()) {
                            is MemorySegment -> {
                                val baseOff = key.rawWireOffset().toLong()
                                val wireLen = key.rawWireLength().let { if (it >= 0) it.toLong() else wire.byteSize() }
                                val hdrOff = definitePayloadOffsetInWireSegment(wire, baseOff, wireLen, "Invalid byte string header")
                                val pLenLong = wireLen - hdrOff
                                if (pLenLong <= Int.MAX_VALUE - 9) {
                                    val pLen = pLenLong.toInt()
                                    val kStart = ensureHeadroom(9 + pLen)
                                    val p = writeCborHeaderToArray(buf, kStart, 2, pLenLong)
                                    if (pLen > 0) {
                                        MemorySegment.copy(wire, ValueLayout.JAVA_BYTE, baseOff + hdrOff, buf, p, pLen)
                                    }
                                    val endPos = p + pLen
                                    byteWatermark = endPos
                                    starts[slot] = kStart
                                    ends[slot] = endPos
                                    order[slot] = slot
                                    values[slot] = value
                                    return
                                }
                            }
                            is MultiSlabSlice -> {
                                val hdrOff = definitePayloadOffsetInMultiSlab(wire, "Invalid byte string header")
                                val pLenLong = wire.byteLength - hdrOff
                                if (pLenLong <= Int.MAX_VALUE - 9) {
                                    val pLen = pLenLong.toInt()
                                    val kStart = ensureHeadroom(9 + pLen)
                                    val p = writeCborHeaderToArray(buf, kStart, 2, pLenLong)
                                    if (pLen > 0) {
                                        copyMultiSlabPayloadToArray(wire, hdrOff, buf, p, pLen)
                                    }
                                    val endPos = p + pLen
                                    byteWatermark = endPos
                                    starts[slot] = kStart
                                    ends[slot] = endPos
                                    order[slot] = slot
                                    values[slot] = value
                                    return
                                }
                            }
                            else -> {
                                val b = key.longByteBuffer
                                val pLenLong = b.limit
                                if (pLenLong <= Int.MAX_VALUE - 9) {
                                    val pLen = pLenLong.toInt()
                                    val kStart = ensureHeadroom(9 + pLen)
                                    val p = writeCborHeaderToArray(buf, kStart, 2, pLenLong)
                                    if (pLen > 0) {
                                        MemorySegment.copy(b.internalSegment(), ValueLayout.JAVA_BYTE, 0L, buf, p, pLen)
                                    }
                                    val endPos = p + pLen
                                    byteWatermark = endPos
                                    starts[slot] = kStart
                                    ends[slot] = endPos
                                    order[slot] = slot
                                    values[slot] = value
                                    return
                                }
                            }
                        }
                    }
                }
                else -> {}
            }
        }
        val ctx = acquireComplexContext(config)
        val kLen = CborDirectEncoder.computeCanonicalKeyLength(ctx, key)
        val kStart = reserveBytes(kLen)
        val endPos = CborDirectEncoder.writeCanonicalKeySegment(ctx, key, seg, kStart.toLong())
        if (endPos - kStart.toLong() != kLen.toLong()) {
            throw CborException("Canonical key length mismatch: expected $kLen, wrote ${endPos - kStart.toLong()}")
        }
        starts[slot] = kStart
        ends[slot] = endPos.toInt()
        order[slot] = slot
        values[slot] = value
    }

    private fun acquireComplexContext(config: CborEncoderConfig): Any {
        val existing = complexKeyCtx
        if (existing != null && complexKeyConfig === config) return existing
        val created = CborDirectEncoder.newCanonicalKeyContext(config)
        complexKeyCtx = created
        complexKeyConfig = config
        return created
    }
}

@JvmSynthetic
internal fun cborHeaderByteLength(unsignedBits: Long): Int =
    when {
        unsignedBits in 0L..23L -> 1
        unsignedBits in 24L..0xffL -> 2
        unsignedBits in 0x100L..0xffffL -> 3
        unsignedBits in 0x10000L..0xffffffffL -> 5
        else -> 9
    }

@JvmSynthetic
internal fun writeCborHeaderToArray(
    dst: ByteArray,
    pos: Int,
    major: Int,
    unsignedBits: Long,
): Int {
    val majorBits = major shl 5
    return when {
        unsignedBits in 0L..23L -> {
            dst[pos] = (majorBits or unsignedBits.toInt()).toByte()
            pos + 1
        }
        unsignedBits in 24L..0xffL -> {
            dst[pos] = (majorBits or 24).toByte()
            dst[pos + 1] = unsignedBits.toByte()
            pos + 2
        }
        unsignedBits in 0x100L..0xffffL -> {
            val v = unsignedBits.toInt()
            dst[pos] = (majorBits or 25).toByte()
            dst[pos + 1] = (v ushr 8).toByte()
            dst[pos + 2] = v.toByte()
            pos + 3
        }
        unsignedBits in 0x10000L..0xffffffffL -> {
            val v = unsignedBits.toInt()
            dst[pos] = (majorBits or 26).toByte()
            dst[pos + 1] = (v ushr 24).toByte()
            dst[pos + 2] = (v ushr 16).toByte()
            dst[pos + 3] = (v ushr 8).toByte()
            dst[pos + 4] = v.toByte()
            pos + 5
        }
        else -> {
            val hi = (unsignedBits ushr 32).toInt()
            val lo = unsignedBits.toInt()
            dst[pos] = (majorBits or 27).toByte()
            dst[pos + 1] = (hi ushr 24).toByte()
            dst[pos + 2] = (hi ushr 16).toByte()
            dst[pos + 3] = (hi ushr 8).toByte()
            dst[pos + 4] = hi.toByte()
            dst[pos + 5] = (lo ushr 24).toByte()
            dst[pos + 6] = (lo ushr 16).toByte()
            dst[pos + 7] = (lo ushr 8).toByte()
            dst[pos + 8] = lo.toByte()
            pos + 9
        }
    }
}

@JvmSynthetic
internal fun definitePayloadOffsetInSegment(
    segObj: Any,
    errorMessage: String,
): Long {
    val seg = segObj as MemorySegment
    return definitePayloadOffsetInWireSegment(seg, 0L, seg.byteSize(), errorMessage)
}

@JvmSynthetic
internal fun definitePayloadOffsetInWireSegment(
    segObj: Any,
    baseOff: Long,
    wireLen: Long,
    errorMessage: String,
): Long {
    val seg = segObj as MemorySegment
    if (wireLen <= 0L) throw CborException(errorMessage)
    val off = definiteHeaderLengthFromInitialByte(seg.get(ValueLayout.JAVA_BYTE, baseOff), errorMessage)
    if (wireLen < off) throw CborException(errorMessage)
    return off
}

@JvmSynthetic
internal fun definitePayloadOffsetInMultiSlab(
    slab: MultiSlabSlice,
    errorMessage: String,
): Long {
    if (slab.byteLength <= 0L) throw CborException(errorMessage)
    val off = definiteHeaderLengthFromInitialByte(slab.firstByte, errorMessage)
    if (slab.byteLength < off) throw CborException(errorMessage)
    return off
}

private fun definiteHeaderLengthFromInitialByte(
    firstByte: Byte,
    errorMessage: String,
): Long {
    val ai = firstByte.toInt() and 0x1f
    return when {
        ai < 24 -> 1L
        ai == 24 -> 2L
        ai == 25 -> 3L
        ai == 26 -> 5L
        ai == 27 -> 9L
        else -> throw CborException(errorMessage)
    }
}

@JvmSynthetic
internal fun copyMultiSlabPayloadToArray(
    slab: MultiSlabSlice,
    skipBytes: Long,
    dst: ByteArray,
    dstPos: Int,
    copyLen: Int,
) {
    if (copyLen <= 0) return
    val segs = slab.segments
    var remSkip = skipBytes
    var sIdx = 0
    while (sIdx < segs.size) {
        val sLen = segs[sIdx].byteSize()
        if (remSkip < sLen) break
        remSkip -= sLen
        sIdx++
    }
    var curDst = dstPos
    var remCopy = copyLen
    var sOff = remSkip
    while (remCopy > 0 && sIdx < segs.size) {
        val seg = segs[sIdx]
        val avail = seg.byteSize() - sOff
        val step = minOf(remCopy.toLong(), avail).toInt()
        if (step > 0) {
            MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, sOff, dst, curDst, step)
            curDst += step
            remCopy -= step
        }
        sIdx++
        sOff = 0L
    }
}

private fun encodeFiniteFloatKeyIntoArray(
    config: CborEncoderConfig,
    key: CborFloat,
    dst: ByteArray,
    pos: Int,
): Int {
    val v = key.value
    val rawBits = v.toRawBits()
    val shouldCanonicalizeZero =
        config.canonicalizeNegativeZero || config.canonicalMode != CanonicalMode.NONE
    val normValue =
        if ((rawBits and Long.MAX_VALUE) == 0L && shouldCanonicalizeZero) {
            Double.fromBits(0L)
        } else {
            v
        }
    val normBits = normValue.toRawBits()
    if (config.narrowFloats) {
        val half = doubleToHalfBits(normValue)
        if (halfBitsToDouble(half).toRawBits() == normBits) {
            val h = half and 0xffff
            dst[pos] = 0xf9.toByte()
            dst[pos + 1] = (h ushr 8).toByte()
            dst[pos + 2] = h.toByte()
            return pos + 3
        }
        val single = normValue.toFloat()
        if (single.toDouble().toRawBits() == normBits) {
            return writeFixedFloatToArray(dst, pos, 0xfa, single.toRawBits().toLong(), 4)
        }
        return writeFixedFloatToArray(dst, pos, 0xfb, normBits, 8)
    }
    return when (key.type) {
        CborOtherType.IEEE_754_HALF_PRECISION_FLOAT -> {
            val h = doubleToHalfBits(normValue) and 0xffff
            dst[pos] = 0xf9.toByte()
            dst[pos + 1] = (h ushr 8).toByte()
            dst[pos + 2] = h.toByte()
            pos + 3
        }
        CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT ->
            writeFixedFloatToArray(dst, pos, 0xfa, normValue.toFloat().toRawBits().toLong(), 4)
        else -> writeFixedFloatToArray(dst, pos, 0xfb, normBits, 8)
    }
}

private fun writeFixedFloatToArray(
    dst: ByteArray,
    pos: Int,
    initialByte: Int,
    bits: Long,
    width: Int,
): Int {
    dst[pos] = initialByte.toByte()
    if (width == 4) {
        val v = bits.toInt()
        dst[pos + 1] = (v ushr 24).toByte()
        dst[pos + 2] = (v ushr 16).toByte()
        dst[pos + 3] = (v ushr 8).toByte()
        dst[pos + 4] = v.toByte()
        return pos + 5
    }
    val hi = (bits ushr 32).toInt()
    val lo = bits.toInt()
    dst[pos + 1] = (hi ushr 24).toByte()
    dst[pos + 2] = (hi ushr 16).toByte()
    dst[pos + 3] = (hi ushr 8).toByte()
    dst[pos + 4] = hi.toByte()
    dst[pos + 5] = (lo ushr 24).toByte()
    dst[pos + 6] = (lo ushr 16).toByte()
    dst[pos + 7] = (lo ushr 8).toByte()
    dst[pos + 8] = lo.toByte()
    return pos + 9
}

private fun encodeUtf8StringKeyIntoArray(
    text: String,
    dst: ByteArray,
    kStart: Int,
): Int {
    val n = text.length
    if (n < 24) {
        var p = kStart + 1
        var i = 0
        while (i < n) {
            val c = text[i].code
            if (c >= 0x80) break
            dst[p++] = c.toByte()
            i++
        }
        if (i == n) {
            dst[kStart] = (0x60 or n).toByte()
            return p
        }
    }
    val utf8Len = utf8LengthStrict(text)
    var p = writeCborHeaderToArray(dst, kStart, 3, utf8Len)
    var i = 0
    while (i < n) {
        val ch = text[i++]
        val code = ch.code
        when {
            code < 0x80 -> dst[p++] = code.toByte()
            code < 0x800 -> {
                dst[p++] = (0xc0 or (code ushr 6)).toByte()
                dst[p++] = (0x80 or (code and 0x3f)).toByte()
            }
            ch.isHighSurrogate() -> {
                if (i >= n || !text[i].isLowSurrogate()) {
                    throw CborException("Invalid unpaired UTF-16 surrogate in CborTextString")
                }
                val low = text[i++].code
                val cp = 0x10000 + ((code - 0xd800) shl 10) + (low - 0xdc00)
                dst[p++] = (0xf0 or (cp ushr 18)).toByte()
                dst[p++] = (0x80 or ((cp ushr 12) and 0x3f)).toByte()
                dst[p++] = (0x80 or ((cp ushr 6) and 0x3f)).toByte()
                dst[p++] = (0x80 or (cp and 0x3f)).toByte()
            }
            ch.isLowSurrogate() -> throw CborException("Invalid unpaired UTF-16 surrogate in CborTextString")
            else -> {
                dst[p++] = (0xe0 or (code ushr 12)).toByte()
                dst[p++] = (0x80 or ((code ushr 6) and 0x3f)).toByte()
                dst[p++] = (0x80 or (code and 0x3f)).toByte()
            }
        }
    }
    return p
}

@JvmSynthetic
internal fun sortSlotRange(
    segObj: Any,
    starts: IntArray,
    ends: IntArray,
    order: IntArray,
    mergeTmp: IntArray,
    baseSlot: Int,
    count: Int,
    sortOrder: CanonicalSortOrder,
) {
    if (count <= 1) return
    val seg = segObj as MemorySegment
    if (count <= 32) {
        insertionSortSlotRange(seg, starts, ends, order, baseSlot, baseSlot + count, sortOrder)
    } else {
        mergeSortSlotRange(seg, starts, ends, order, mergeTmp, baseSlot, baseSlot + count, sortOrder)
    }
}

@JvmSynthetic
internal fun findAdjacentDuplicateSlot(
    segObj: Any,
    starts: IntArray,
    ends: IntArray,
    order: IntArray,
    baseSlot: Int,
    count: Int,
): Int {
    if (count <= 1) return -1
    val seg = segObj as MemorySegment
    val endSlot = baseSlot + count
    for (i in baseSlot + 1 until endSlot) {
        val prev = order[i - 1]
        val curr = order[i]
        val startA = starts[prev]
        val endA = ends[prev]
        val startB = starts[curr]
        val endB = ends[curr]
        val lenA = endA - startA
        if (lenA == endB - startB) {
            val mismatch =
                if (lenA == 0) {
                    -1L
                } else {
                    MemorySegment.mismatch(
                        seg,
                        startA.toLong(),
                        endA.toLong(),
                        seg,
                        startB.toLong(),
                        endB.toLong(),
                    )
                }
            if (mismatch == -1L) {
                return curr
            }
        }
    }
    return -1
}

@JvmSynthetic
internal fun formatDuplicateCanonicalKeyPreview(
    buf: ByteArray,
    start: Int,
    end: Int,
): String {
    val dupBytes = buf.copyOfRange(start, end)
    return runCatching { previewCborItem(Cbor.decodeFull(dupBytes)) }
        .getOrDefault("h'${dupBytes.toHexString()}'")
}

private fun insertionSortSlotRange(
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

private fun mergeSortSlotRange(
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
        insertionSortSlotRange(seg, starts, ends, order, left, right, sortOrder)
        return
    }
    val mid = (left + right) ushr 1
    mergeSortSlotRange(seg, starts, ends, order, tmp, left, mid, sortOrder)
    mergeSortSlotRange(seg, starts, ends, order, tmp, mid, right, sortOrder)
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

@JvmSynthetic
internal fun utf8LengthStrict(text: String): Long {
    var bytes = 0L
    var i = 0
    val n = text.length
    while (i < n) {
        val c = text[i++]
        val code = c.code
        when {
            code < 0x80 -> bytes += 1L
            code < 0x800 -> bytes += 2L
            c.isHighSurrogate() -> {
                if (i >= n || !text[i].isLowSurrogate()) {
                    throw CborException("Invalid UTF-8 string: unpaired surrogate", CharacterCodingException())
                }
                i++
                bytes += 4L
            }
            c.isLowSurrogate() -> {
                throw CborException("Invalid UTF-8 string: unpaired surrogate", CharacterCodingException())
            }
            else -> bytes += 3L
        }
    }
    return bytes
}

@JvmSynthetic
internal fun utf8LengthOrNegativeOnSurrogate(text: String): Long {
    var bytes = 0L
    var i = 0
    val n = text.length
    while (i < n) {
        val c = text[i++]
        val code = c.code
        when {
            code < 0x80 -> bytes += 1L
            code < 0x800 -> bytes += 2L
            c.isHighSurrogate() -> {
                if (i >= n || !text[i].isLowSurrogate()) return -1L
                i++
                bytes += 4L
            }
            c.isLowSurrogate() -> return -1L
            else -> bytes += 3L
        }
    }
    return bytes
}

@JvmSynthetic
internal fun definiteBytePayloadLength(item: CborByteString): Long {
    if (item.rawPayloadByteArrayOrNull() != null) {
        return item.rawPayloadByteArrayLength().toLong()
    }
    val cached = item.cachedBufferOrNull()
    if (cached != null) return cached.limit
    when (val wire = item.rawWireOrNull()) {
        is MemorySegment -> {
            val baseOff = item.rawWireOffset().toLong()
            val wireLen = item.rawWireLength().let { if (it >= 0) it.toLong() else wire.byteSize() }
            val hdr = definitePayloadOffsetInWireSegment(wire, baseOff, wireLen, "Invalid byte string header")
            return wireLen - hdr
        }
        is MultiSlabSlice -> {
            val hdr = definitePayloadOffsetInMultiSlab(wire, "Invalid byte string header")
            return wire.byteLength - hdr
        }
    }
    return item.longByteBuffer.limit
}

@JvmSynthetic
internal fun definiteByteChunkPayloadLength(chunk: CborByteString): Long {
    if (chunk.chunked || chunk.tag != null) {
        throw CborException("Byte string chunks must be untagged and definite")
    }
    return definiteBytePayloadLength(chunk)
}

@JvmSynthetic
internal fun computeChunkedByteStringLength(chunks: List<CborByteString>): Long {
    var total = 0L
    for (i in 0 until chunks.size) {
        val len = definiteByteChunkPayloadLength(chunks[i])
        total =
            try {
                Math.addExact(total, len)
            } catch (_: ArithmeticException) {
                throw CborException("Chunked byte string total length overflows Long.MAX_VALUE")
            }
    }
    return total
}

@JvmSynthetic
internal fun computeChunkedTextStringLengthOrNegative(chunks: List<CborTextString>): Long {
    var total = 0L
    for (i in 0 until chunks.size) {
        val chunk = chunks[i]
        if (chunk.chunked || chunk.tag != null) {
            throw CborException("Text string chunks must be untagged and definite")
        }
        val chunkLen: Long =
            if (chunk.rawPayloadByteArrayOrNull() != null) {
                chunk.rawPayloadByteArrayLength().toLong()
            } else {
                val cached = chunk.cachedBufferOrNull()
                if (cached != null) {
                    cached.limit
                } else {
                    when (val wire = chunk.rawWireOrNull()) {
                        is MemorySegment -> {
                            val baseOff = chunk.rawWireOffset().toLong()
                            val wireLen = chunk.rawWireLength().let { if (it >= 0) it.toLong() else wire.byteSize() }
                            wireLen - definitePayloadOffsetInWireSegment(wire, baseOff, wireLen, "Invalid text string header")
                        }
                        is MultiSlabSlice -> {
                            wire.byteLength - definitePayloadOffsetInMultiSlab(wire, "Invalid text string header")
                        }
                        else -> {
                            val str = chunk.cachedValueOrNull()
                            if (str != null) {
                                val uLen = utf8LengthOrNegativeOnSurrogate(str)
                                if (uLen < 0L) return -1L
                                uLen
                            } else {
                                chunk.longByteBuffer.limit
                            }
                        }
                    }
                }
            }
        total =
            try {
                Math.addExact(total, chunkLen)
            } catch (_: ArithmeticException) {
                throw CborException("Chunked text string total length overflows Long.MAX_VALUE")
            }
    }
    return total
}

@JvmSynthetic
internal fun formatTreeCursorDiagnosticPath(
    basePath: String,
    containers: Array<Any?>,
    aux: Array<Any?>,
    indices: IntArray,
    flags: ByteArray,
    metaBaseSlots: IntArray,
    top: Int,
    keyScratch: CanonicalKeyScratch?,
    kindMask: Int,
    kindArray: Int,
    kindMapIter: Int,
    kindMapPairs: Int,
    kindCanonicalMap: Int,
    kindMapFlat: Int,
    preserveOrderBit: Int,
    kvStack: Array<CborDataItem?>? = null,
    kindMapKv: Int = -1,
    kindArrayRaw: Int = -1,
): String {
    if (top <= 0) return basePath
    val sb = StringBuilder(basePath.length + 32)
    sb.append(basePath)
    val limit = minOf(top, MAX_CONTAINER_PATH_DEPTH)
    for (i in 0 until limit) {
        if (sb.length >= MAX_CONTAINER_PATH_CHARS) {
            sb.append("…")
            return sb.toString()
        }
        val flag = flags[i].toInt() and 0xff
        when (flag and kindMask) {
            kindArray, kindArrayRaw -> {
                val idx = maxOf(0, indices[i] - 1)
                sb.append('[').append(idx).append(']')
            }
            kindMapPairs -> {
                @Suppress("UNCHECKED_CAST")
                val pairs = containers[i] as List<Pair<CborDataItem, CborDataItem>>
                val idx = maxOf(0, indices[i] - 1)
                if (idx < pairs.size) {
                    appendMapKeyPathSegment(sb, pairs[idx].first)
                }
            }
            kindMapFlat -> {
                @Suppress("UNCHECKED_CAST")
                val kvs = containers[i] as Array<CborDataItem>
                val idx = maxOf(0, indices[i] - 1)
                val base = idx shl 1
                if (base < kvs.size) {
                    appendMapKeyPathSegment(sb, kvs[base])
                }
            }
            kindMapKv -> {
                val kvs = kvStack
                if (kvs != null) {
                    val idx = maxOf(0, indices[i] - 1)
                    val base = metaBaseSlots[i] + (idx shl 1)
                    if (base >= 0 && base < kvs.size) {
                        val k = kvs[base]
                        if (k != null) {
                            appendMapKeyPathSegment(sb, k)
                        }
                    }
                }
            }
            kindCanonicalMap -> {
                val scratch = keyScratch
                if (scratch != null) {
                    val idx = maxOf(0, indices[i] - 1)
                    val baseSlot = metaBaseSlots[i]
                    val preserve = (flag and preserveOrderBit) != 0
                    val slotIdx = if (preserve) baseSlot + idx else scratch.order[baseSlot + idx]
                    val s = scratch.starts[slotIdx]
                    val e = scratch.ends[slotIdx]
                    val keyBytes = scratch.buf.copyOfRange(s, e)
                    val decoded = runCatching { Cbor.decodeFull(keyBytes) }.getOrNull()
                    if (decoded != null) {
                        appendMapKeyPathSegment(sb, decoded)
                    } else {
                        sb.append("[h'").append(keyBytes.toHexString()).append("']")
                    }
                }
            }
            kindMapIter -> {
                val lastKey = aux[i] as? CborDataItem
                if (lastKey != null) {
                    appendMapKeyPathSegment(sb, lastKey)
                }
            }
            else -> {}
        }
    }
    if (top > limit) {
        sb.append("…")
    }
    return sb.toString()
}

private fun appendMapKeyPathSegment(
    sb: StringBuilder,
    key: CborDataItem,
) {
    if (key is CborTextString) {
        val ident = simpleIdentifierOrNull(key)
        if (ident != null) {
            sb.append('.').append(ident)
            return
        }
    }
    sb.append('[').append(previewCborItem(key)).append(']')
}
