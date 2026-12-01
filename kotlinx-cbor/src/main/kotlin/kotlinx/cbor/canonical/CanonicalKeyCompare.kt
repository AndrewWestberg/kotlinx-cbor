package kotlinx.cbor.canonical

import kotlinx.cbor.CanonicalMode
import kotlinx.cbor.CanonicalSortOrder
import kotlinx.cbor.CborEncoderConfig
import kotlinx.cbor.CborException
import kotlinx.cbor.doubleToHalfBits
import kotlinx.cbor.ktx.readByte
import kotlinx.cbor.model.AdditionalInfo
import kotlinx.cbor.model.CborArray
import kotlinx.cbor.model.CborBignum
import kotlinx.cbor.model.CborByteString
import kotlinx.cbor.model.CborDataItem
import kotlinx.cbor.model.CborFloat
import kotlinx.cbor.model.CborInteger
import kotlinx.cbor.model.CborMajorType
import kotlinx.cbor.model.CborMap
import kotlinx.cbor.model.CborOtherType
import kotlinx.cbor.model.CborSimpleValue
import kotlinx.cbor.model.CborSimpleValueType
import kotlinx.cbor.model.CborTag
import kotlinx.cbor.model.CborTextString
import kotlinx.cbor.model.isRawSliceLocked
import kotlinx.cbor.model.previewCborItem
import kotlinx.cbor.selectShortestFloat
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.util.Comparator

/**
 * Zero-allocation iterative structural canonical key comparison, validation, batch sorting,
 * and pre-sorted [CanonicalMap] encoder fast-path checks.
 */
internal object CanonicalKeyCompare {
    @JvmSynthetic
    internal fun compare(
        o1: CborDataItem,
        o2: CborDataItem,
        sortOrder: CanonicalSortOrder,
        comparatorName: String,
        requireCanonicalNaN: Boolean = true,
    ): Int {
        // Tier 1: Zero-allocation scalar fast path for untagged, non-chunked, unlocked scalars.
        if (o1.tag == null && o2.tag == null && !o1.isRawSliceLocked && !o2.isRawSliceLocked) {
            if (o1 !is CborArray && o1 !is CborMap && o2 !is CborArray && o2 !is CborMap) {
                val fast = tryCompareSimpleScalars(o1, o2, sortOrder, comparatorName, requireCanonicalNaN)
                if (fast != UNHANDLED_FAST_PATH) {
                    return fast
                }
            }
        }

        // Tier 2: Full iterative validation, length measurement, and bytewise cursor comparison.
        val mode =
            if (sortOrder == CanonicalSortOrder.CORE_DETERMINISTIC) {
                CanonicalMode.CORE_DETERMINISTIC
            } else {
                CanonicalMode.LENGTH_FIRST
            }
        validateRawEncodedSizeLimit(o1, comparatorName)
        if (o2 !== o1) {
            validateRawEncodedSizeLimit(o2, comparatorName)
        }

        val len1 = validateAndMeasureCanonicalKey(o1, sortOrder, mode, comparatorName, requireCanonicalNaN)
        val len2 =
            if (o2 === o1) {
                len1
            } else {
                validateAndMeasureCanonicalKey(o2, sortOrder, mode, comparatorName, requireCanonicalNaN)
            }
        if (o1 === o2) return 0
        if (sortOrder == CanonicalSortOrder.LENGTH_FIRST && len1 != len2) {
            return len1.compareTo(len2)
        }
        return compareStreamingCanonicalBytes(o1, o2, sortOrder, mode, comparatorName, requireCanonicalNaN)
    }

    private const val UNHANDLED_FAST_PATH: Int = Int.MIN_VALUE

    private fun tryCompareSimpleScalars(
        o1: CborDataItem,
        o2: CborDataItem,
        sortOrder: CanonicalSortOrder,
        comparatorName: String,
        requireCanonicalNaN: Boolean,
    ): Int {
        if (o1 is CborTextString && o1.chunked) return UNHANDLED_FAST_PATH
        if (o2 is CborTextString && o2.chunked) return UNHANDLED_FAST_PATH
        if (o1 is CborByteString && o1.chunked) return UNHANDLED_FAST_PATH
        if (o2 is CborByteString && o2.chunked) return UNHANDLED_FAST_PATH

        val mode =
            if (sortOrder == CanonicalSortOrder.CORE_DETERMINISTIC) {
                CanonicalMode.CORE_DETERMINISTIC
            } else {
                CanonicalMode.LENGTH_FIRST
            }

        // Same-type fast paths (most common in TreeMap / batch sorting)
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

        // Validate both scalar operands and compute canonical wire lengths + major types
        val wireLen1 = scalarCanonicalWireLengthAndValidate(o1, mode, comparatorName, requireCanonicalNaN)
        val wireLen2 = if (o2 === o1) wireLen1 else scalarCanonicalWireLengthAndValidate(o2, mode, comparatorName, requireCanonicalNaN)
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
        extractOtherToken(o1, mode, requireCanonicalNaN) { init, bits ->
            init1 = init
            bits1 = bits
        }
        var init2 = 0
        var bits2 = 0uL
        extractOtherToken(o2, mode, requireCanonicalNaN) { init, bits ->
            init2 = init
            bits2 = bits
        }
        if (init1 != init2) return init1.compareTo(init2)
        return bits1.compareTo(bits2)
    }

    private fun scalarCanonicalWireLengthAndValidate(
        item: CborDataItem,
        mode: CanonicalMode,
        comparatorName: String,
        requireCanonicalNaN: Boolean = true,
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
                extractOtherToken(item, mode, requireCanonicalNaN) { init, _ ->
                    width =
                        when (init) {
                            in 0xe0..0xf7 -> 1L
                            0xf8 -> 2L
                            0xf9 -> 3L
                            0xfa -> 5L
                            else -> 9L
                        }
                }
                width
            }
            else -> error("Expected scalar item")
        }

    private inline fun extractOtherToken(
        item: CborDataItem,
        mode: CanonicalMode,
        requireCanonicalNaN: Boolean = true,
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
                    canonicalMode = if (requireCanonicalNaN) mode else CanonicalMode.NONE,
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
        val slice = requireNotNull(item.cborSnapshot()) { "value or cbor must be non-null" }
        val totalSliceBytes = slice.byteSize()
        val hdr = AdditionalInfo.ofByte(slice.readByte(0L)).definiteHeaderSize("Invalid text string header").toLong()
        return totalSliceBytes - hdr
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
        val slice = requireNotNull(item.cborSnapshot()) { "buffer or cbor must be non-null" }
        val totalSliceBytes = slice.byteSize()
        val hdr = AdditionalInfo.ofByte(slice.readByte(0L)).definiteHeaderSize("Invalid byte string header").toLong()
        return totalSliceBytes - hdr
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
        val strA = a.cachedValueOrNull()
        val strB = b.cachedValueOrNull()
        if (strA != null && strB != null) {
            return compareStringsByUtf8Bytes(strA, strB)
        }
        val segA = unchunkedTextSegmentOrNull(a)
        val segB = unchunkedTextSegmentOrNull(b)
        if (segA != null && segB != null) {
            val offA = unchunkedTextSegmentOffset(a, segA)
            val offB = unchunkedTextSegmentOffset(b, segB)
            return compareSegmentsEqualLength(segA, offA, segB, offB, byteLen)
        }
        if (strA != null && segB != null) {
            return compareStringToSegmentEqualLength(strA, segB, unchunkedTextSegmentOffset(b, segB))
        }
        if (segA != null && strB != null) {
            return -compareStringToSegmentEqualLength(strB, segA, unchunkedTextSegmentOffset(a, segA))
        }
        return compareStringsByUtf8Bytes(a.value, b.value)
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

    private fun unchunkedTextSegmentOrNull(item: CborTextString): MemorySegment? {
        val buf = item.cachedBufferOrNull()
        if (buf != null) return buf.contentSlice()
        return if (item.cachedValueOrNull() == null) item.cborSnapshot() else null
    }

    private fun unchunkedTextSegmentOffset(
        item: CborTextString,
        seg: MemorySegment,
    ): Long {
        if (item.cachedBufferOrNull() != null) return 0L
        return AdditionalInfo.ofByte(seg.readByte(0L)).definiteHeaderSize("Invalid text string header").toLong()
    }

    private fun compareUnchunkedByteStringEqualLength(
        a: CborByteString,
        b: CborByteString,
        byteLen: Long,
    ): Int {
        val segA: MemorySegment
        val offA: Long
        val bufA = a.cachedBufferOrNull()
        if (bufA != null) {
            segA = bufA.contentSlice()
            offA = 0L
        } else {
            val rawA = requireNotNull(a.cborSnapshot())
            segA = rawA
            offA = AdditionalInfo.ofByte(rawA.readByte(0L)).definiteHeaderSize("Invalid byte string header").toLong()
        }

        val segB: MemorySegment
        val offB: Long
        val bufB = b.cachedBufferOrNull()
        if (bufB != null) {
            segB = bufB.contentSlice()
            offB = 0L
        } else {
            val rawB = requireNotNull(b.cborSnapshot())
            segB = rawB
            offB = AdditionalInfo.ofByte(rawB.readByte(0L)).definiteHeaderSize("Invalid byte string header").toLong()
        }

        return compareSegmentsEqualLength(segA, offA, segB, offB, byteLen)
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

    private fun throwOversizedKey(
        comparatorName: String,
        invalidSize: ULong,
    ): Nothing {
        throw IllegalArgumentException(
            "$comparatorName key encodedSize() ($invalidSize) must not exceed Long.MAX_VALUE (${Long.MAX_VALUE})",
        )
    }

    /**
     * Validates `root.encodedSize() <= Long.MAX_VALUE` iteratively without materializing
     * `CborTextString.longByteBuffer` `ByteArray` allocations.
     */
    private fun validateRawEncodedSizeLimit(
        root: CborDataItem,
        comparatorName: String,
    ) {
        var total = 0uL
        var pending: ArrayList<CborDataItem>? = null
        var cur: CborDataItem? = root
        while (cur != null) {
            if (cur.hasCompleteRawSlice()) {
                val rawBytes = completeRawSliceSize(cur)
                total = addCheckedEncodedSize(total, rawBytes, comparatorName)
            } else {
                val tagBytes = nonSlicedTagChainSize(cur.tag, comparatorName)
                total = addCheckedEncodedSize(total, tagBytes, comparatorName)
                when (cur) {
                    is CborInteger -> {
                        val sz =
                            cur.rawByteSizeOrNull()?.toULong()
                                ?: headerByteLength(cur.ulongValue).toULong()
                        total = addCheckedEncodedSize(total, sz, comparatorName)
                    }
                    is CborSimpleValue, is CborFloat -> {
                        val sz = cur.rawByteSizeOrNull()?.toULong() ?: cur.encodedSize()
                        total = addCheckedEncodedSize(total, sz, comparatorName)
                    }
                    is CborTextString -> {
                        val rawBody = cur.rawByteSizeOrNull()
                        if (rawBody != null) {
                            total = addCheckedEncodedSize(total, rawBody.toULong(), comparatorName)
                        } else if (cur.chunked) {
                            total = addCheckedEncodedSize(total, 2uL, comparatorName)
                            val chunks = cur.previewChunks()
                            if (chunks.isNotEmpty()) {
                                val stack = pending ?: ArrayList<CborDataItem>(8).also { pending = it }
                                for (i in chunks.size - 1 downTo 0) {
                                    stack.add(chunks[i])
                                }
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
                            if (chunks.isNotEmpty()) {
                                val stack = pending ?: ArrayList<CborDataItem>(8).also { pending = it }
                                for (i in chunks.size - 1 downTo 0) {
                                    stack.add(chunks[i])
                                }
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
                            cur.semanticItems()
                            val elems = cur.rawItems
                            val hdr = if (cur.chunked) 2uL else headerByteLength(elems.size.toULong()).toULong()
                            total = addCheckedEncodedSize(total, hdr, comparatorName)
                            if (elems.isNotEmpty()) {
                                val stack = pending ?: ArrayList<CborDataItem>(8).also { pending = it }
                                for (i in elems.size - 1 downTo 0) {
                                    stack.add(elems[i])
                                }
                            }
                        }
                    }
                    is CborMap -> {
                        val rawBody = cur.rawByteSizeOrNull()
                        if (rawBody != null) {
                            total = addCheckedEncodedSize(total, rawBody.toULong(), comparatorName)
                        } else {
                            val pairs = cur.internalEntryPairs()
                            if (pairs != null) {
                                val hdr = if (cur.chunked) 2uL else headerByteLength(pairs.size.toULong()).toULong()
                                total = addCheckedEncodedSize(total, hdr, comparatorName)
                                if (pairs.isNotEmpty()) {
                                    val stack = pending ?: ArrayList<CborDataItem>(pairs.size * 2).also { pending = it }
                                    for (i in pairs.size - 1 downTo 0) {
                                        val (k, v) = pairs[i]
                                        stack.add(v)
                                        stack.add(k)
                                    }
                                }
                            } else {
                                val entries = cur.semanticItems()
                                val hdr = if (cur.chunked) 2uL else headerByteLength(entries.size.toULong()).toULong()
                                total = addCheckedEncodedSize(total, hdr, comparatorName)
                                if (entries.isNotEmpty()) {
                                    val stack = pending ?: ArrayList<CborDataItem>(entries.size * 2).also { pending = it }
                                    for ((k, v) in entries) {
                                        stack.add(v)
                                        stack.add(k)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            val stack = pending
            cur = if (stack != null && stack.isNotEmpty()) stack.removeAt(stack.size - 1) else null
        }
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
     * Validates all items inside [root] under canonical map-key rules (`inMapKey = true`)
     * and returns its exact canonical deterministic wire byte length.
     */
    private fun validateAndMeasureCanonicalKey(
        root: CborDataItem,
        sortOrder: CanonicalSortOrder,
        mode: CanonicalMode,
        comparatorName: String,
        requireCanonicalNaN: Boolean = true,
    ): Long {
        var total = 0L
        var pending: ArrayList<CborDataItem>? = null
        var cur: CborDataItem? = root
        while (cur != null) {
            if (cur.isRawSliceLocked && cur.hasCompleteRawSlice()) {
                total = addExactCanonicalLen(total, completeRawSliceSize(cur).toLong())
            } else {
                val innerTag = cur.tag
                if (innerTag != null) {
                    CborBignum.validateNormalizableTagChain(cur)
                }
                if (cur is CborByteString && innerTag != null &&
                    (innerTag.ulongValue == 2uL || innerTag.ulongValue == 3uL)
                ) {
                    val bignumLen = canonicalBignumWireLength(cur, innerTag)
                    total = addExactCanonicalLen(total, bignumLen)
                } else {
                    if (innerTag != null) {
                        total = addExactCanonicalLen(total, canonicalTagChainWireLength(innerTag))
                    }
                    when (cur) {
                        is CborInteger -> {
                            total = addExactCanonicalLen(total, headerByteLength(cur.ulongValue).toLong())
                        }
                        is CborSimpleValue, is CborFloat -> {
                            total = addExactCanonicalLen(total, scalarCanonicalWireLengthAndValidate(cur, mode, comparatorName, requireCanonicalNaN))
                        }
                        is CborByteString -> {
                            val payloadLen = byteStringTotalLengthValidatingChunks(cur)
                            total = addExactCanonicalLen(total, headerByteLength(payloadLen.toULong()).toLong() + payloadLen)
                        }
                        is CborTextString -> {
                            val payloadLen = textStringTotalUtf8LengthValidating(cur, comparatorName)
                            total = addExactCanonicalLen(total, headerByteLength(payloadLen.toULong()).toLong() + payloadLen)
                        }
                        is CborArray -> {
                            val indefinite = cur.chunked && cur.preserveIndefiniteFraming
                            cur.semanticItems()
                            val elems = cur.rawItems
                            val hdr = if (indefinite) 2L else headerByteLength(elems.size.toULong()).toLong()
                            total = addExactCanonicalLen(total, hdr)
                            if (elems.isNotEmpty()) {
                                val stack = pending ?: ArrayList<CborDataItem>(8).also { pending = it }
                                for (i in elems.size - 1 downTo 0) {
                                    stack.add(elems[i])
                                }
                            }
                        }
                        is CborMap -> {
                            val rawPairs = cur.internalEntryPairs()
                            if (rawPairs != null) {
                                total = addExactCanonicalLen(total, headerByteLength(rawPairs.size.toULong()).toLong())
                                if (rawPairs.size > 1 && !cur.preserveEntryOrder) {
                                    validateNestedMapUniqueCanonicalKeys(rawPairs, null, sortOrder, comparatorName, requireCanonicalNaN)
                                }
                                if (rawPairs.isNotEmpty()) {
                                    val stack = pending ?: ArrayList<CborDataItem>(rawPairs.size * 2).also { pending = it }
                                    for (i in rawPairs.size - 1 downTo 0) {
                                        val (k, v) = rawPairs[i]
                                        stack.add(v)
                                        stack.add(k)
                                    }
                                }
                            } else {
                                val entries = cur.semanticItems()
                                total = addExactCanonicalLen(total, headerByteLength(entries.size.toULong()).toLong())
                                if (entries.size > 1 && !cur.preserveEntryOrder && !isCleanNestedCanonicalMap(cur, entries, sortOrder)) {
                                    validateNestedMapUniqueCanonicalKeys(null, entries, sortOrder, comparatorName, requireCanonicalNaN)
                                }
                                if (entries.isNotEmpty()) {
                                    val stack = pending ?: ArrayList<CborDataItem>(entries.size * 2).also { pending = it }
                                    for ((k, v) in entries) {
                                        stack.add(v)
                                        stack.add(k)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            val stack = pending
            cur = if (stack != null && stack.isNotEmpty()) stack.removeAt(stack.size - 1) else null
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
        forEachByteStringSegment(item) { seg, start, end ->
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
        }
        return if (strippedLen <= 8L) {
            addExactCanonicalLen(outerLen, headerByteLength(mag).toLong())
        } else {
            // Tag 2 or Tag 3 is 1 byte (0xc2 or 0xc3) + byte string header + strippedLen
            val bodyBytes = 1L + headerByteLength(strippedLen.toULong()).toLong() + strippedLen
            addExactCanonicalLen(outerLen, bodyBytes)
        }
    }

    private fun byteStringTotalLengthValidatingChunks(item: CborByteString): Long {
        if (!item.chunked) {
            val buf = item.cachedBufferOrNull()
            if (buf != null) return buf.limit
            val raw = requireNotNull(item.cborSnapshot())
            val hdr = AdditionalInfo.ofByte(raw.readByte(0L)).definiteHeaderSize("Invalid byte string header").toLong()
            return raw.byteSize() - hdr
        }
        var sum = 0L
        for (chunk in item.previewChunks()) {
            if (chunk.chunked || chunk.tag != null) {
                throw CborException("Byte string chunks must be untagged and definite")
            }
            val chunkLen = byteStringTotalLengthValidatingChunks(chunk)
            sum = addExactCanonicalLen(sum, chunkLen)
        }
        return sum
    }

    private fun textStringTotalUtf8LengthValidating(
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

    private inline fun forEachByteStringSegment(
        item: CborByteString,
        action: (seg: MemorySegment, start: Long, end: Long) -> Unit,
    ) {
        if (!item.chunked) {
            val buf = item.cachedBufferOrNull()
            if (buf != null) {
                val seg = buf.contentSlice()
                action(seg, 0L, seg.byteSize())
            } else {
                val raw = requireNotNull(item.cborSnapshot())
                val hdr = AdditionalInfo.ofByte(raw.readByte(0L)).definiteHeaderSize("Invalid byte string header").toLong()
                action(raw, hdr, raw.byteSize())
            }
            return
        }
        for (chunk in item.previewChunks()) {
            if (chunk.chunked || chunk.tag != null) {
                throw CborException("Byte string chunks must be untagged and definite")
            }
            val buf = chunk.cachedBufferOrNull()
            if (buf != null) {
                val seg = buf.contentSlice()
                action(seg, 0L, seg.byteSize())
            } else {
                val raw = requireNotNull(chunk.cborSnapshot())
                val hdr = AdditionalInfo.ofByte(raw.readByte(0L)).definiteHeaderSize("Invalid byte string header").toLong()
                action(raw, hdr, raw.byteSize())
            }
        }
    }

    private fun validateNestedMapUniqueCanonicalKeys(
        rawPairs: List<Pair<CborDataItem, CborDataItem>>?,
        entries: Map<CborDataItem, CborDataItem>?,
        sortOrder: CanonicalSortOrder,
        comparatorName: String,
        requireCanonicalNaN: Boolean = true,
    ) {
        val count = rawPairs?.size ?: entries!!.size
        val keys = arrayOfNulls<CborDataItem>(count)
        val dummyVals = arrayOfNulls<CborDataItem>(count)
        if (rawPairs != null) {
            for (i in 0 until count) {
                keys[i] = rawPairs[i].first
                dummyVals[i] = rawPairs[i].second
            }
        } else {
            var i = 0
            for ((k, v) in entries!!) {
                keys[i] = k
                dummyVals[i] = v
                i++
            }
        }
        val cmp =
            Comparator<CborDataItem> { a, b ->
                compare(a, b, sortOrder, comparatorName, requireCanonicalNaN)
            }
        sortAndRejectDuplicates(
            keys = keys,
            values = dummyVals,
            count = count,
            comparator = cmp,
            duplicateMessagePrefix = "Duplicate canonical map key produced during deterministic normalization",
        )
    }

    // --- Iterative Zero-ByteArray Canonical Byte Cursor ---

    private sealed class CursorFrame {
        class RawByte(val value: Int) : CursorFrame()

        class Item(val item: CborDataItem) : CursorFrame()

        class Slice(
            val rawSeg: Any,
            val start: Long,
            val end: Long,
        ) : CursorFrame()

        class ArrayElements(
            val elements: List<CborDataItem>,
            var index: Int,
        ) : CursorFrame()

        class MapEntriesIter(
            val iter: Iterator<Map.Entry<CborDataItem, CborDataItem>>,
        ) : CursorFrame()

        class MapSortedArrays(
            val keys: Array<CborDataItem?>,
            val values: Array<CborDataItem?>,
            val count: Int,
            var index: Int,
        ) : CursorFrame()

        class ByteChunks(
            val chunks: List<CborByteString>,
            var index: Int,
            var skipLeadingZeros: Boolean,
        ) : CursorFrame()

        class TextChunks(
            val chunks: List<CborTextString>,
            var index: Int,
        ) : CursorFrame()
    }

    private class CanonicalByteCursor(
        root: CborDataItem,
        private val sortOrder: CanonicalSortOrder,
        private val mode: CanonicalMode,
        private val comparatorName: String,
        private val requireCanonicalNaN: Boolean = true,
    ) {
        private val stack = ArrayList<CursorFrame>(8)

        // Active chunk state (at most one active at a time: smallBytes, activeSeg, or activeStr)
        var smallBits: ULong = 0uL
        var smallRem: Int = 0

        var activeSeg: MemorySegment? = null
        var segPos: Long = 0L
        var segEnd: Long = 0L

        var activeStr: String? = null
        var strIdx: Int = 0
        var strLen: Int = 0

        init {
            stack.add(CursorFrame.Item(root))
        }

        fun ensureAvailable(): Boolean {
            while (smallRem == 0 && segPos >= segEnd && strIdx >= strLen) {
                activeSeg = null
                activeStr = null
                if (stack.isEmpty()) return false
                when (val frame = stack.removeAt(stack.size - 1)) {
                    is CursorFrame.RawByte -> {
                        smallBits = (frame.value.toULong() and 0xffuL) shl 56
                        smallRem = 1
                    }
                    is CursorFrame.Slice -> {
                        if (frame.start < frame.end) {
                            activeSeg = frame.rawSeg as MemorySegment
                            segPos = frame.start
                            segEnd = frame.end
                        }
                    }
                    is CursorFrame.ArrayElements -> {
                        if (frame.index < frame.elements.size) {
                            val child = frame.elements[frame.index++]
                            if (frame.index < frame.elements.size) stack.add(frame)
                            expandItem(child)
                        }
                    }
                    is CursorFrame.MapEntriesIter -> {
                        if (frame.iter.hasNext()) {
                            val entry = frame.iter.next()
                            if (frame.iter.hasNext()) stack.add(frame)
                            stack.add(CursorFrame.Item(entry.value))
                            expandItem(entry.key)
                        }
                    }
                    is CursorFrame.MapSortedArrays -> {
                        if (frame.index < frame.count) {
                            val i = frame.index++
                            if (frame.index < frame.count) stack.add(frame)
                            stack.add(CursorFrame.Item(frame.values[i]!!))
                            expandItem(frame.keys[i]!!)
                        }
                    }
                    is CursorFrame.ByteChunks -> {
                        while (frame.index < frame.chunks.size) {
                            val chunk = frame.chunks[frame.index++]
                            val seg: MemorySegment
                            var sPos: Long
                            val sEnd: Long
                            val buf = chunk.cachedBufferOrNull()
                            if (buf != null) {
                                seg = buf.contentSlice()
                                sPos = 0L
                                sEnd = seg.byteSize()
                            } else {
                                val raw = requireNotNull(chunk.cborSnapshot())
                                seg = raw
                                sPos = AdditionalInfo.ofByte(raw.readByte(0L)).definiteHeaderSize("Invalid byte string header").toLong()
                                sEnd = raw.byteSize()
                            }
                            if (frame.skipLeadingZeros) {
                                while (sPos < sEnd && seg.get(ValueLayout.JAVA_BYTE, sPos) == 0.toByte()) {
                                    sPos++
                                }
                                if (sPos < sEnd) {
                                    frame.skipLeadingZeros = false
                                }
                            }
                            if (sPos < sEnd) {
                                if (frame.index < frame.chunks.size) stack.add(frame)
                                activeSeg = seg
                                segPos = sPos
                                segEnd = sEnd
                                break
                            }
                        }
                    }
                    is CursorFrame.TextChunks -> {
                        while (frame.index < frame.chunks.size) {
                            val chunk = frame.chunks[frame.index++]
                            val s = chunk.cachedValueOrNull()
                            if (s != null) {
                                if (s.isNotEmpty()) {
                                    if (frame.index < frame.chunks.size) stack.add(frame)
                                    activeStr = s
                                    strIdx = 0
                                    strLen = s.length
                                    break
                                }
                            } else {
                                val seg = requireNotNull(unchunkedTextSegmentOrNull(chunk))
                                val off = unchunkedTextSegmentOffset(chunk, seg)
                                val end = seg.byteSize()
                                if (off < end) {
                                    if (frame.index < frame.chunks.size) stack.add(frame)
                                    activeSeg = seg
                                    segPos = off
                                    segEnd = end
                                    break
                                }
                            }
                        }
                    }
                    is CursorFrame.Item -> expandItem(frame.item)
                }
            }
            return true
        }

        fun readSingleByte(): Int {
            if (smallRem > 0) {
                val b = ((smallBits shr 56) and 0xffuL).toInt()
                smallBits = smallBits shl 8
                smallRem--
                return b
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

        private fun setHeaderSmallBytes(
            major: Int,
            arg: ULong,
        ) {
            val prefix = (major.toULong() shl 5)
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
                    // 9 bytes: emit initial byte now, push 8-byte payload via smallBits?
                    // Wait: smallBits holds up to 8 bytes! Read initial byte via smallBits after 1-byte?
                    // Even cleaner: push nothing; emit initial byte as smallRem=1? No, we need the 8 arg bytes AFTER initial byte!
                    // We can push the 8 bytes or handle 9-byte header by setting smallRem=1 ONLY if we push the remaining 8 bytes,
                    // OR store smallHighByte: Int + smallBits: ULong! Let's check: storing 1 byte in stack or having 9-byte support!
                    pushBigEndian8BytesToStack(arg)
                    smallBits = (prefix or 27uL) shl 56
                    smallRem = 1
                }
            }
        }

        private fun pushBigEndian8BytesToStack(bits: ULong) {
            // Push in reverse order onto stack so top of stack is most-significant byte
            for (shift in 0..56 step 8) {
                stack.add(CursorFrame.RawByte(((bits shr shift) and 0xffuL).toInt()))
            }
        }

        private fun expandItem(cur: CborDataItem) {
            if (cur.isRawSliceLocked && cur.hasCompleteRawSlice()) {
                expandLockedItem(cur)
                return
            }

            val innerTag = cur.tag
            if (innerTag != null) {
                CborBignum.validateNormalizableTagChain(cur)
            }
            if (cur is CborByteString && innerTag != null &&
                (innerTag.ulongValue == 2uL || innerTag.ulongValue == 3uL)
            ) {
                expandNormalizedBignum(cur, innerTag)
                return
            }

            if (innerTag != null) {
                // Push body without tags, or handle outermost tag now and push remaining tags + body?
                // Wait: cur has innerTag! If we push body emission frames onto LIFO stack FIRST,
                // then push tags innermost-to-outermost, outermost tag is emitted FIRST!
                pushBodyFramesOntoStack(cur)
                emitTagChainOutermostFirst(innerTag)
                return
            }

            emitUntaggedBodyDirectly(cur)
        }

        private fun expandLockedItem(cur: CborDataItem) {
            val firstTag = cur.tag
            if (firstTag == null) {
                when (cur) {
                    is CborInteger -> setHeaderByWidthCodeSmallBytes(cur.majorType.value, cur.ulongValue, cur.wireWidthCode)
                    is CborSimpleValue ->
                        setHeaderByWidthCodeSmallBytes(7, (cur.value.toInt() and 0xff).toULong(), cur.wireWidthCode)
                    is CborFloat -> {
                        val code = cur.wireWidthCode
                        setHeaderByWidthCodeSmallBytes(7, cur.rawWireArgumentBits(code), code)
                    }
                    else -> {
                        val bodySeg = cur.cborSnapshot()!!
                        stack.add(CursorFrame.Slice(bodySeg, 0L, bodySeg.byteSize()))
                    }
                }
                return
            }

            when (cur) {
                is CborInteger -> pushHeaderByWidthCodeOntoStack(cur.majorType.value, cur.ulongValue, cur.wireWidthCode)
                is CborSimpleValue ->
                    pushHeaderByWidthCodeOntoStack(7, (cur.value.toInt() and 0xff).toULong(), cur.wireWidthCode)
                is CborFloat -> {
                    val code = cur.wireWidthCode
                    pushHeaderByWidthCodeOntoStack(7, cur.rawWireArgumentBits(code), code)
                }
                else -> {
                    val bodySeg = cur.cborSnapshot()!!
                    stack.add(CursorFrame.Slice(bodySeg, 0L, bodySeg.byteSize()))
                }
            }

            // Push inner tags innermost-to-outermost onto LIFO stack, and emit outermost tag directly
            var t: CborTag = firstTag
            while (true) {
                val next = t.tag ?: break
                pushHeaderByWidthCodeOntoStack(6, t.ulongValue, t.wireWidthCodeInt())
                t = next
            }
            setHeaderByWidthCodeSmallBytes(6, t.ulongValue, t.wireWidthCodeInt())
        }

        private fun setHeaderByWidthCodeSmallBytes(
            major: Int,
            arg: ULong,
            widthCode: Int,
        ) {
            val prefix = major.toULong() shl 5
            when (widthCode) {
                1 -> {
                    smallBits = (prefix or (arg and 0x1fuL)) shl 56
                    smallRem = 1
                }
                2 -> {
                    smallBits = ((prefix or 24uL) shl 56) or ((arg and 0xffuL) shl 48)
                    smallRem = 2
                }
                3 -> {
                    smallBits = ((prefix or 25uL) shl 56) or ((arg and 0xffffuL) shl 40)
                    smallRem = 3
                }
                4 -> {
                    smallBits = ((prefix or 26uL) shl 56) or ((arg and 0xffffffffuL) shl 24)
                    smallRem = 5
                }
                else -> {
                    pushBigEndian8BytesToStack(arg)
                    smallBits = (prefix or 27uL) shl 56
                    smallRem = 1
                }
            }
        }

        private fun pushHeaderByWidthCodeOntoStack(
            major: Int,
            arg: ULong,
            widthCode: Int,
        ) {
            val prefix = major shl 5
            when (widthCode) {
                1 -> stack.add(CursorFrame.RawByte(prefix or (arg.toInt() and 0x1f)))
                2 -> {
                    stack.add(CursorFrame.RawByte(arg.toInt() and 0xff))
                    stack.add(CursorFrame.RawByte(prefix or 24))
                }
                3 -> {
                    val v = arg.toInt()
                    stack.add(CursorFrame.RawByte(v and 0xff))
                    stack.add(CursorFrame.RawByte((v ushr 8) and 0xff))
                    stack.add(CursorFrame.RawByte(prefix or 25))
                }
                4 -> {
                    val v = arg.toLong()
                    for (shift in 0..24 step 8) {
                        stack.add(CursorFrame.RawByte(((v ushr shift) and 0xffL).toInt()))
                    }
                    stack.add(CursorFrame.RawByte(prefix or 26))
                }
                else -> {
                    pushBigEndian8BytesToStack(arg)
                    stack.add(CursorFrame.RawByte(prefix or 27))
                }
            }
        }

        private fun emitTagChainOutermostFirst(innermostTag: CborTag) {
            val parent = innermostTag.tag
            if (parent == null) {
                setHeaderSmallBytes(6, innermostTag.ulongValue)
                return
            }
            // Count depth; push inner tags onto stack (innermost first) and emit outermost directly
            var depth = 0
            var t: CborTag? = innermostTag
            while (t != null) {
                depth++
                t = t.tag
            }
            val tags = LongArray(depth)
            var idx = 0
            t = innermostTag
            while (t != null) {
                tags[idx++] = t.ulongValue.toLong()
                t = t.tag
            }
            // tags[0] is innermost, tags[depth - 1] is outermost.
            // Push tags[0 .. depth - 2] as header bytes onto LIFO stack:
            for (i in 0 until depth - 1) {
                pushHeaderOntoStack(6, tags[i].toULong())
            }
            setHeaderSmallBytes(6, tags[depth - 1].toULong())
        }

        private fun pushHeaderOntoStack(
            major: Int,
            arg: ULong,
        ) {
            val prefix = (major shl 5)
            when {
                arg < 24uL -> {
                    stack.add(CursorFrame.RawByte(prefix or arg.toInt()))
                }
                arg <= 0xffuL -> {
                    stack.add(CursorFrame.RawByte(arg.toInt() and 0xff))
                    stack.add(CursorFrame.RawByte(prefix or 24))
                }
                arg <= 0xffffuL -> {
                    val v = arg.toInt()
                    stack.add(CursorFrame.RawByte(v and 0xff))
                    stack.add(CursorFrame.RawByte((v ushr 8) and 0xff))
                    stack.add(CursorFrame.RawByte(prefix or 25))
                }
                arg <= 0xffffffffuL -> {
                    val v = arg.toLong()
                    for (shift in 0..24 step 8) {
                        stack.add(CursorFrame.RawByte(((v ushr shift) and 0xffL).toInt()))
                    }
                    stack.add(CursorFrame.RawByte(prefix or 26))
                }
                else -> {
                    pushBigEndian8BytesToStack(arg)
                    stack.add(CursorFrame.RawByte(prefix or 27))
                }
            }
        }

        private fun expandNormalizedBignum(
            item: CborByteString,
            innerTag: CborTag,
        ) {
            var strippedLen = 0L
            var mag = 0uL
            var seenNonZero = false
            forEachByteStringSegment(item) { seg, start, end ->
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
            }

            val outerTag = innerTag.tag
            if (strippedLen <= 8L) {
                val intMajor = if (innerTag.ulongValue == 2uL) 0 else 1
                if (outerTag == null) {
                    setHeaderSmallBytes(intMajor, mag)
                } else {
                    pushHeaderOntoStack(intMajor, mag)
                    emitTagChainOutermostFirst(outerTag)
                }
            } else {
                // Push stripped byte-string payload onto stack, then byte-string header, then Tag 2/3 (+ outer tags)
                pushByteStringPayloadOntoStack(item, skipLeadingZeros = true)
                pushHeaderOntoStack(2, strippedLen.toULong())
                emitTagChainOutermostFirst(innerTag)
            }
        }

        private fun pushBodyFramesOntoStack(cur: CborDataItem) {
            when (cur) {
                is CborInteger -> pushHeaderOntoStack(cur.majorType.value, cur.ulongValue)
                is CborSimpleValue, is CborFloat -> {
                    extractOtherToken(cur, mode, requireCanonicalNaN) { init, bits ->
                        when (init) {
                            in 0xe0..0xf7 -> stack.add(CursorFrame.RawByte(init))
                            0xf8 -> {
                                stack.add(CursorFrame.RawByte(bits.toInt() and 0xff))
                                stack.add(CursorFrame.RawByte(0xf8))
                            }
                            0xf9 -> {
                                val v = bits.toInt()
                                stack.add(CursorFrame.RawByte(v and 0xff))
                                stack.add(CursorFrame.RawByte((v ushr 8) and 0xff))
                                stack.add(CursorFrame.RawByte(0xf9))
                            }
                            0xfa -> {
                                val v = bits.toLong()
                                for (shift in 0..24 step 8) {
                                    stack.add(CursorFrame.RawByte(((v ushr shift) and 0xffL).toInt()))
                                }
                                stack.add(CursorFrame.RawByte(0xfa))
                            }
                            else -> {
                                pushBigEndian8BytesToStack(bits)
                                stack.add(CursorFrame.RawByte(0xfb))
                            }
                        }
                    }
                }
                is CborByteString -> {
                    val len = byteStringTotalLengthValidatingChunks(cur)
                    pushByteStringPayloadOntoStack(cur, skipLeadingZeros = false)
                    pushHeaderOntoStack(2, len.toULong())
                }
                is CborTextString -> {
                    val len = textStringTotalUtf8LengthValidating(cur, comparatorName)
                    pushTextStringPayloadOntoStack(cur)
                    pushHeaderOntoStack(3, len.toULong())
                }
                is CborArray -> {
                    val indefinite = cur.chunked && cur.preserveIndefiniteFraming
                    cur.semanticItems()
                    val elems = cur.rawItems
                    if (indefinite) {
                        stack.add(CursorFrame.RawByte(0xff))
                        if (elems.isNotEmpty()) stack.add(CursorFrame.ArrayElements(elems, 0))
                        stack.add(CursorFrame.RawByte(0x9f))
                    } else {
                        if (elems.isNotEmpty()) stack.add(CursorFrame.ArrayElements(elems, 0))
                        pushHeaderOntoStack(4, elems.size.toULong())
                    }
                }
                is CborMap -> {
                    val count = pushMapEntriesOntoStack(cur)
                    pushHeaderOntoStack(5, count.toULong())
                }
            }
        }

        private fun emitUntaggedBodyDirectly(cur: CborDataItem) {
            when (cur) {
                is CborInteger -> setHeaderSmallBytes(cur.majorType.value, cur.ulongValue)
                is CborSimpleValue, is CborFloat -> {
                    extractOtherToken(cur, mode, requireCanonicalNaN) { init, bits ->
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
                                pushBigEndian8BytesToStack(bits)
                                smallBits = 0xfbuL shl 56
                                smallRem = 1
                            }
                        }
                    }
                }
                is CborByteString -> {
                    val len = byteStringTotalLengthValidatingChunks(cur)
                    pushByteStringPayloadOntoStack(cur, skipLeadingZeros = false)
                    setHeaderSmallBytes(2, len.toULong())
                }
                is CborTextString -> {
                    val len = textStringTotalUtf8LengthValidating(cur, comparatorName)
                    pushTextStringPayloadOntoStack(cur)
                    setHeaderSmallBytes(3, len.toULong())
                }
                is CborArray -> {
                    val indefinite = cur.chunked && cur.preserveIndefiniteFraming
                    cur.semanticItems()
                    val elems = cur.rawItems
                    if (indefinite) {
                        stack.add(CursorFrame.RawByte(0xff))
                        if (elems.isNotEmpty()) stack.add(CursorFrame.ArrayElements(elems, 0))
                        smallBits = 0x9fuL shl 56
                        smallRem = 1
                    } else {
                        if (elems.isNotEmpty()) stack.add(CursorFrame.ArrayElements(elems, 0))
                        setHeaderSmallBytes(4, elems.size.toULong())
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
                val seg: MemorySegment
                var sPos: Long
                val sEnd: Long
                val buf = item.cachedBufferOrNull()
                if (buf != null) {
                    seg = buf.contentSlice()
                    sPos = 0L
                    sEnd = seg.byteSize()
                } else {
                    val raw = requireNotNull(item.cborSnapshot())
                    seg = raw
                    sPos = AdditionalInfo.ofByte(raw.readByte(0L)).definiteHeaderSize("Invalid byte string header").toLong()
                    sEnd = raw.byteSize()
                }
                if (skipLeadingZeros) {
                    while (sPos < sEnd && seg.get(ValueLayout.JAVA_BYTE, sPos) == 0.toByte()) {
                        sPos++
                    }
                }
                if (sPos < sEnd) {
                    stack.add(CursorFrame.Slice(seg, sPos, sEnd))
                }
            } else {
                val chunks = item.previewChunks()
                if (chunks.isNotEmpty()) {
                    stack.add(CursorFrame.ByteChunks(chunks, 0, skipLeadingZeros))
                }
            }
        }

        private fun pushTextStringPayloadOntoStack(item: CborTextString) {
            if (!item.chunked) {
                stack.add(CursorFrame.TextChunks(listOf(item), 0))
            } else {
                val chunks = item.previewChunks()
                if (chunks.isNotEmpty()) {
                    stack.add(CursorFrame.TextChunks(chunks, 0))
                }
            }
        }

        private fun pushMapEntriesOntoStack(cur: CborMap): Int {
            val rawPairs = cur.internalEntryPairs()
            if (rawPairs != null) {
                val count = rawPairs.size
                if (count == 0) return 0
                if (count == 1) {
                    val (k, v) = rawPairs[0]
                    stack.add(CursorFrame.Item(v))
                    stack.add(CursorFrame.Item(k))
                    return 1
                }
                val keys = arrayOfNulls<CborDataItem>(count)
                val vals = arrayOfNulls<CborDataItem>(count)
                for (i in 0 until count) {
                    keys[i] = rawPairs[i].first
                    vals[i] = rawPairs[i].second
                }
                if (!cur.preserveEntryOrder) {
                    val cmp = Comparator<CborDataItem> { a, b -> compare(a, b, sortOrder, comparatorName) }
                    sortAndRejectDuplicates(
                        keys = keys,
                        values = vals,
                        count = count,
                        comparator = cmp,
                        duplicateMessagePrefix = "Duplicate canonical map key produced during deterministic normalization",
                    )
                }
                stack.add(CursorFrame.MapSortedArrays(keys, vals, count, 0))
                return count
            }

            val entries = cur.semanticItems()
            val count = entries.size
            if (count == 0) return 0
            if (count == 1 || cur.preserveEntryOrder || isCleanNestedCanonicalMap(cur, entries, sortOrder)) {
                stack.add(CursorFrame.MapEntriesIter(entries.entries.iterator()))
                return count
            }

            val keys = arrayOfNulls<CborDataItem>(count)
            val vals = arrayOfNulls<CborDataItem>(count)
            var idx = 0
            for ((k, v) in entries) {
                keys[idx] = k
                vals[idx] = v
                idx++
            }
            val cmp = Comparator<CborDataItem> { a, b -> compare(a, b, sortOrder, comparatorName) }
            sortAndRejectDuplicates(
                keys = keys,
                values = vals,
                count = count,
                comparator = cmp,
                duplicateMessagePrefix = "Duplicate canonical map key produced during deterministic normalization",
            )
            stack.add(CursorFrame.MapSortedArrays(keys, vals, count, 0))
            return count
        }
    }

    private fun compareStreamingCanonicalBytes(
        o1: CborDataItem,
        o2: CborDataItem,
        sortOrder: CanonicalSortOrder,
        mode: CanonicalMode,
        comparatorName: String,
        requireCanonicalNaN: Boolean = true,
    ): Int {
        val c1 = CanonicalByteCursor(o1, sortOrder, mode, comparatorName, requireCanonicalNaN)
        val c2 = CanonicalByteCursor(o2, sortOrder, mode, comparatorName, requireCanonicalNaN)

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

            // Vectorized bulk slice fast path when both cursors sit on MemorySegments
            if (c1.smallRem == 0 && c2.smallRem == 0) {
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
                if (str1 != null && str2 != null && c1.strIdx == 0 && c2.strIdx == 0 && c1.strLen == str1.length && c2.strLen == str2.length) {
                    if (str1 == str2) {
                        c1.strIdx = c1.strLen
                        c2.strIdx = c2.strLen
                        continue
                    }
                }
            }

            val b1 = c1.readSingleByte()
            val b2 = c2.readSingleByte()
            if (b1 != b2) return b1.compareTo(b2)
        }
    }

    // --- Pre-Sorted CanonicalMap Encoder Fast Path & Nested Map Check ---

    @JvmSynthetic
    internal fun canStreamCanonicalMapDirectly(
        map: CborMap,
        entries: Map<CborDataItem, CborDataItem>,
        config: CborEncoderConfig,
    ): Boolean {
        if (map.internalEntryPairs() != null) return false
        if (entries !is CanonicalMap) return false
        if (!config.narrowFloats || !config.definiteLengthsOnly || !config.normalizeBignums) return false

        val expectedOrder =
            when (config.canonicalMode) {
                CanonicalMode.CORE_DETERMINISTIC -> CanonicalSortOrder.CORE_DETERMINISTIC
                CanonicalMode.LENGTH_FIRST -> CanonicalSortOrder.LENGTH_FIRST
                CanonicalMode.NONE -> return false
            }
        val expectedComparator =
            if (expectedOrder == CanonicalSortOrder.CORE_DETERMINISTIC) {
                CoreDeterministicComparator
            } else {
                CanonicalComparator
            }
        if (entries.comparator() !== expectedComparator) return false
        if (entries.size <= 1) {
            if (entries.isEmpty()) return true
            val onlyKey = entries.keys.iterator().next()
            return isKeySafeForPreSortedFastPath(onlyKey, expectedOrder, disallowNaN = config.canonicalizeNaN)
        }

        val disallowNaN = config.canonicalizeNaN
        var prevKey: CborDataItem? = null
        var verifyOrderFromHere = false
        for (k in entries.keys) {
            if (!isKeySafeForPreSortedFastPath(k, expectedOrder, disallowNaN)) {
                return false
            }
            if (k is CborArray || k is CborMap) {
                verifyOrderFromHere = true
            }
            if (verifyOrderFromHere && prevKey != null) {
                if (expectedComparator.compare(prevKey, k) >= 0) {
                    return false
                }
            }
            prevKey = k
        }
        return true
    }

    private fun isCleanNestedCanonicalMap(
        map: CborMap,
        entries: Map<CborDataItem, CborDataItem>,
        sortOrder: CanonicalSortOrder,
    ): Boolean {
        if (map.internalEntryPairs() != null) return false
        if (entries !is CanonicalMap) return false
        val expectedComparator =
            if (sortOrder == CanonicalSortOrder.CORE_DETERMINISTIC) {
                CoreDeterministicComparator
            } else {
                CanonicalComparator
            }
        if (entries.comparator() !== expectedComparator) return false
        var prevKey: CborDataItem? = null
        var verifyOrder = false
        for (k in entries.keys) {
            if (!isKeySafeForPreSortedFastPath(k, sortOrder, disallowNaN = false)) {
                return false
            }
            if (k is CborArray || k is CborMap) {
                verifyOrder = true
            }
            if (verifyOrder && prevKey != null && expectedComparator.compare(prevKey, k) >= 0) {
                return false
            }
            prevKey = k
        }
        return true
    }

    private fun isKeySafeForPreSortedFastPath(
        rootKey: CborDataItem,
        expectedOrder: CanonicalSortOrder,
        disallowNaN: Boolean,
    ): Boolean {
        if (rootKey !is CborArray && rootKey !is CborMap) {
            return isCleanNormalizedScalarKey(rootKey, disallowNaN)
        }
        // Composite key: verify entire subtree is still clean/normalized (not mutated after insertion)
        val stack = ArrayList<CborDataItem>(8)
        stack.add(rootKey)
        while (stack.isNotEmpty()) {
            val cur = stack.removeAt(stack.size - 1)
            if (cur.hasRawWire || cur.isRawSliceLocked || !isCleanNormalizedTagChain(cur.tag)) {
                return false
            }
            when (cur) {
                is CborArray -> {
                    if (cur.chunked) return false
                    val elems = cur.rawItems
                    for (i in 0 until elems.size) {
                        stack.add(elems[i])
                    }
                }
                is CborMap -> {
                    if (cur.chunked || cur.internalEntryPairs() != null) return false
                    val nested = cur.rawItems
                    if (nested !is CanonicalMap) return false
                    val expectedComparator =
                        if (expectedOrder == CanonicalSortOrder.CORE_DETERMINISTIC) {
                            CoreDeterministicComparator
                        } else {
                            CanonicalComparator
                        }
                    if (nested.comparator() !== expectedComparator) return false
                    var prevNestedKey: CborDataItem? = null
                    for ((nk, nv) in nested) {
                        if (prevNestedKey != null && (nk is CborArray || nk is CborMap || prevNestedKey is CborArray || prevNestedKey is CborMap)) {
                            if (expectedComparator.compare(prevNestedKey, nk) >= 0) return false
                        }
                        prevNestedKey = nk
                        stack.add(nv)
                        stack.add(nk)
                    }
                }
                else -> {
                    if (!isCleanNormalizedScalarKey(cur, disallowNaN)) return false
                }
            }
        }
        return true
    }

    private fun isCleanNormalizedScalarKey(
        item: CborDataItem,
        disallowNaN: Boolean,
    ): Boolean {
        if (item.hasRawWire || item.isRawSliceLocked || !isCleanNormalizedTagChain(item.tag)) {
            return false
        }
        return when (item) {
            is CborInteger, is CborSimpleValue -> true
            is CborTextString -> !item.chunked
            is CborByteString -> {
                if (item.chunked || item.rawChunks != null) return false
                val tagVal = item.tag?.ulongValue
                if (tagVal == 2uL || tagVal == 3uL) {
                    val seg = item.cachedBufferOrNull()?.contentSlice() ?: return false
                    val len = seg.byteSize()
                    len > 8L && seg.get(ValueLayout.JAVA_BYTE, 0L) != 0.toByte()
                } else {
                    true
                }
            }
            is CborFloat -> {
                val bits = item.value.toRawBits()
                if (bits == Long.MIN_VALUE) return false // -0.0 in key is unnormalized
                if (item.value.isNaN()) {
                    if (disallowNaN) return false
                    item.type == CborOtherType.IEEE_754_HALF_PRECISION_FLOAT &&
                        bits == 0x7ff8000000000000L &&
                        (doubleToHalfBits(item.value) and 0xffff) == 0x7e00
                } else {
                    var expectedType: CborOtherType? = null
                    selectShortestFloat(
                        value = item.value,
                        onHalf = { expectedType = CborOtherType.IEEE_754_HALF_PRECISION_FLOAT },
                        onSingle = { expectedType = CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT },
                        onDouble = { expectedType = CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT },
                    )
                    item.type == expectedType
                }
            }
            else -> false
        }
    }

    private fun isCleanNormalizedTagChain(tag: CborTag?): Boolean {
        var t = tag
        while (t != null) {
            if (t.hasRawWire) return false
            t = t.tag
        }
        return true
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

        // Fast O(N) check for already-sorted runs (zero allocations when already sorted!)
        var sortedPrefix = 1
        while (sortedPrefix < count) {
            val prev = keys[sortedPrefix - 1]!!
            val curr = keys[sortedPrefix]!!
            val cmp = comparator.compare(prev, curr)
            if (cmp == 0) {
                throw CborException("$duplicateMessagePrefix: ${previewCborItem(curr)}")
            }
            if (cmp > 0) break
            sortedPrefix++
        }
        if (sortedPrefix == count) return

        if (count <= 32) {
            binaryInsertionSort(keys, values, sortedPrefix, 0, count, comparator, duplicateMessagePrefix)
            return
        }

        // Sort small runs with binary insertion sort, keeping [0, firstRunEnd) intact
        val runBlock = 32
        val firstRunEnd =
            if (sortedPrefix < runBlock) {
                binaryInsertionSort(keys, values, sortedPrefix, 0, runBlock, comparator, duplicateMessagePrefix)
                runBlock
            } else {
                sortedPrefix
            }

        var blockStart = firstRunEnd
        while (blockStart < count) {
            val blockEnd = minOf(blockStart + runBlock, count)
            binaryInsertionSort(keys, values, blockStart + 1, blockStart, blockEnd, comparator, duplicateMessagePrefix)
            blockStart = blockEnd
        }

        // Bottom-up merge starting from initial sorted runs
        val auxKeys = arrayOfNulls<CborDataItem>(count)
        val auxVals = arrayOfNulls<CborDataItem>(count)

        // Track explicit run boundaries so non-power-of-two `firstRunEnd` merges cleanly
        val maxRuns = (count - firstRunEnd + runBlock - 1) / runBlock + 1
        val runStarts = IntArray(maxRuns + 1)
        var numRuns = 0
        runStarts[numRuns++] = 0
        var pos = firstRunEnd
        while (pos < count) {
            runStarts[numRuns++] = pos
            pos = minOf(pos + runBlock, count)
        }
        runStarts[numRuns] = count

        var srcKeys = keys
        var srcVals = values
        var dstKeys = auxKeys
        var dstVals = auxVals

        while (numRuns > 1) {
            var nextRuns = 0
            var r = 0
            while (r < numRuns) {
                if (r + 1 < numRuns) {
                    val leftStart = runStarts[r]
                    val mid = runStarts[r + 1]
                    val rightEnd = runStarts[r + 2]
                    mergeSortedRuns(
                        srcKeys = srcKeys,
                        srcVals = srcVals,
                        dstKeys = dstKeys,
                        dstVals = dstVals,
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
                    System.arraycopy(srcKeys, start, dstKeys, start, len)
                    System.arraycopy(srcVals, start, dstVals, start, len)
                    runStarts[nextRuns++] = start
                    r += 1
                }
            }
            runStarts[nextRuns] = count
            numRuns = nextRuns

            val tmpK = srcKeys
            srcKeys = dstKeys
            dstKeys = tmpK
            val tmpV = srcVals
            srcVals = dstVals
            dstVals = tmpV
        }

        if (srcKeys !== keys) {
            System.arraycopy(srcKeys, 0, keys, 0, count)
            System.arraycopy(srcVals, 0, values, 0, count)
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

    private fun mergeSortedRuns(
        srcKeys: Array<CborDataItem?>,
        srcVals: Array<CborDataItem?>,
        dstKeys: Array<CborDataItem?>,
        dstVals: Array<CborDataItem?>,
        leftStart: Int,
        mid: Int,
        rightEnd: Int,
        comparator: Comparator<in CborDataItem>,
        duplicateMessagePrefix: String,
    ) {
        // Fast skip if already ordered across boundary
        val boundaryCmp = comparator.compare(srcKeys[mid - 1]!!, srcKeys[mid]!!)
        if (boundaryCmp == 0) {
            throw CborException("$duplicateMessagePrefix: ${previewCborItem(srcKeys[mid]!!)}")
        }
        if (boundaryCmp < 0) {
            val total = rightEnd - leftStart
            System.arraycopy(srcKeys, leftStart, dstKeys, leftStart, total)
            System.arraycopy(srcVals, leftStart, dstVals, leftStart, total)
            return
        }

        var p = leftStart
        var q = mid
        var out = leftStart
        while (p < mid && q < rightEnd) {
            val lk = srcKeys[p]!!
            val rk = srcKeys[q]!!
            val cmp = comparator.compare(lk, rk)
            when {
                cmp == 0 -> throw CborException("$duplicateMessagePrefix: ${previewCborItem(rk)}")
                cmp < 0 -> {
                    dstKeys[out] = lk
                    dstVals[out] = srcVals[p]
                    p++
                }
                else -> {
                    dstKeys[out] = rk
                    dstVals[out] = srcVals[q]
                    q++
                }
            }
            out++
        }
        if (p < mid) {
            val rem = mid - p
            System.arraycopy(srcKeys, p, dstKeys, out, rem)
            System.arraycopy(srcVals, p, dstVals, out, rem)
        } else if (q < rightEnd) {
            val rem = rightEnd - q
            System.arraycopy(srcKeys, q, dstKeys, out, rem)
            System.arraycopy(srcVals, q, dstVals, out, rem)
        }
    }
}
