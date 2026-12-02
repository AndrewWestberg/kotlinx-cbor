package kotlinx.cbor.canonical

import kotlinx.cbor.CanonicalMode
import kotlinx.cbor.CanonicalSortOrder
import kotlinx.cbor.CborEncoderConfig
import kotlinx.cbor.CborException
import kotlinx.cbor.ktx.readByte
import kotlinx.cbor.model.AdditionalInfo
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
import kotlinx.cbor.model.previewCborItem
import kotlinx.cbor.selectShortestFloat
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.util.Arrays
import java.util.Comparator

/**
 * Zero-allocation iterative structural canonical key comparison, validation, batch sorting,
 * and pre-sorted [CanonicalMap] encoder fast-path checks.
 */
internal object CanonicalKeyCompare {
    private const val UNHANDLED_FAST_PATH: Int = Int.MIN_VALUE
    private const val MAX_TAG_FAST_DEPTH: Int = 8
    private const val MAX_STRUCTURAL_DEPTH: Int = 6
    private const val MAX_RETAINED_CAPACITY: Int = 256

    @get:JvmSynthetic
    @set:JvmSynthetic
    @Volatile
    internal var debugCountComparisons: Boolean = false

    @get:JvmSynthetic
    internal val debugComparisonCount: java.util.concurrent.atomic.AtomicLong =
        java.util.concurrent.atomic.AtomicLong(0L)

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

        // Tier 1 & Tier 1.5: Zero-allocation fast paths for unlocked scalars, tagged scalars,
        // normalized bignums, shallow definite arrays, and clean CanonicalMap-backed maps.
        if (!o1.isRawSliceLocked && !o2.isRawSliceLocked) {
            if (o1 !is CborArray && o1 !is CborMap && o2 !is CborArray && o2 !is CborMap) {
                val fastScalar =
                    if (o1.tag == null && o2.tag == null) {
                        tryCompareSimpleScalars(o1, o2, sortOrder, mode, comparatorName)
                    } else {
                        tryCompareTaggedScalars(o1, o2, sortOrder, mode, comparatorName)
                    }
                if (fastScalar != UNHANDLED_FAST_PATH) {
                    return fastScalar
                }
            } else {
                val fastStructural = tryCompareShallowStructural(o1, o2, sortOrder, mode, comparatorName)
                if (fastStructural != UNHANDLED_FAST_PATH) {
                    return fastStructural
                }
            }
        }

        // Tier 2: Pooled iterative validation, length measurement (LENGTH_FIRST only), and bytewise cursor comparison.
        val scratch = acquireTier2Scratch()
        try {
            if (sortOrder == CanonicalSortOrder.CORE_DETERMINISTIC) {
                scratch.validateCanonicalKeyOnly(o1, sortOrder, mode, comparatorName)
                if (o1 === o2) return 0
                scratch.validateCanonicalKeyOnly(o2, sortOrder, mode, comparatorName)
            } else {
                val len1 = scratch.validateAndMeasureFused(o1, sortOrder, mode, comparatorName)
                if (o1 === o2) return 0
                val len2 = scratch.validateAndMeasureFused(o2, sortOrder, mode, comparatorName)
                if (len1 != len2) {
                    return len1.compareTo(len2)
                }
            }
            return compareStreamingCanonicalBytes(scratch, o1, o2, sortOrder, mode, comparatorName)
        } finally {
            releaseTier2Scratch(scratch)
        }
    }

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

        // Same-type fast paths (most common in TreeMap / batch sorting)
        if (o1 is CborInteger && o2 is CborInteger) {
            if (o1.hasRawWire) validateCompleteRawSliceIfNeeded(o1, comparatorName)
            if (o2 !== o1 && o2.hasRawWire) validateCompleteRawSliceIfNeeded(o2, comparatorName)
            if (o1 === o2) return 0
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
            return compareUnchunkedByteStringEqualLength(o1, 0L, o2, 0L, len1)
        }

        // Validate both scalar operands and compute canonical wire lengths + major types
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

    private fun tryCompareTaggedScalars(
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

        val tagDepthCheck1 = countTagsMax(o1.tag)
        if (tagDepthCheck1 < 0) return UNHANDLED_FAST_PATH
        val tagDepthCheck2 = if (o2 === o1) tagDepthCheck1 else countTagsMax(o2.tag)
        if (tagDepthCheck2 < 0) return UNHANDLED_FAST_PATH

        val wireLen1 = validateAndMeasureUnlockedScalar(o1, mode, comparatorName)
        val wireLen2 = if (o2 === o1) wireLen1 else validateAndMeasureUnlockedScalar(o2, mode, comparatorName)
        if (o1 === o2) return 0

        if (sortOrder == CanonicalSortOrder.LENGTH_FIRST && wireLen1 != wireLen2) {
            return wireLen1.compareTo(wireLen2)
        }

        return compareValidatedUnlockedScalarsBytewise(o1, o2, mode)
    }

    private fun countTagsMax(tag: CborTag?): Int {
        var count = 0
        var cur = tag
        while (cur != null) {
            count++
            if (count > MAX_TAG_FAST_DEPTH) return -1
            cur = cur.tag
        }
        return count
    }

    private fun tagAtFromOutermost(
        innermost: CborTag?,
        totalDepth: Int,
        stepFromOutermost: Int,
    ): ULong {
        var hops = totalDepth - 1 - stepFromOutermost
        var cur = innermost!!
        while (hops > 0) {
            cur = cur.tag!!
            hops--
        }
        return cur.ulongValue
    }

    private fun validateCompleteRawSliceIfNeeded(
        item: CborDataItem,
        comparatorName: String,
    ) {
        if (item.hasCompleteRawSlice()) {
            val raw = completeRawSliceSize(item)
            if (raw > Long.MAX_VALUE.toULong()) {
                throwOversizedKey(comparatorName, raw)
            }
        }
    }

    private fun validateAndMeasureUnlockedScalar(
        item: CborDataItem,
        mode: CanonicalMode,
        comparatorName: String,
    ): Long {
        val innerTag = item.tag
        if (innerTag != null) {
            CborBignum.validateNormalizableTagChain(item)
        }
        if (item.hasCompleteRawSlice()) {
            val raw = completeRawSliceSize(item)
            if (raw > Long.MAX_VALUE.toULong()) {
                throwOversizedKey(comparatorName, raw)
            }
        }
        val rawTagSize = if (!item.hasCompleteRawSlice() && innerTag != null) nonSlicedTagChainSize(innerTag, comparatorName) else 0uL

        return when (item) {
            is CborInteger -> {
                if (!item.hasCompleteRawSlice() && innerTag != null) {
                    val rawBody = rawBodyBytesOr(item, headerByteLength(item.ulongValue).toULong())
                    addCheckedEncodedSize(rawTagSize, rawBody, comparatorName)
                }
                val outerWire = canonicalTagChainWireLength(innerTag)
                addExactCanonicalLen(outerWire, headerByteLength(item.ulongValue).toLong())
            }
            is CborByteString -> {
                val rawPayloadLen = unchunkedByteStringLengthAndValidate(item, comparatorName)
                if (!item.hasCompleteRawSlice() && innerTag != null) {
                    val rawBody =
                        rawBodyBytesOr(
                            item,
                            headerByteLength(rawPayloadLen.toULong()).toULong() + rawPayloadLen.toULong(),
                        )
                    addCheckedEncodedSize(rawTagSize, rawBody, comparatorName)
                }
                if (innerTag != null && (innerTag.ulongValue == 2uL || innerTag.ulongValue == 3uL)) {
                    unchunkedBignumCanonicalWireLength(item, innerTag)
                } else {
                    val outerWire = canonicalTagChainWireLength(innerTag)
                    val bodyWire = headerByteLength(rawPayloadLen.toULong()).toLong() + rawPayloadLen
                    addExactCanonicalLen(outerWire, bodyWire)
                }
            }
            is CborTextString -> {
                val utf8Len = unchunkedTextUtf8LengthAndValidate(item, comparatorName)
                if (!item.hasCompleteRawSlice() && innerTag != null) {
                    val rawBody =
                        rawBodyBytesOr(
                            item,
                            headerByteLength(utf8Len.toULong()).toULong() + utf8Len.toULong(),
                        )
                    addCheckedEncodedSize(rawTagSize, rawBody, comparatorName)
                }
                val outerWire = canonicalTagChainWireLength(innerTag)
                val bodyWire = headerByteLength(utf8Len.toULong()).toLong() + utf8Len
                addExactCanonicalLen(outerWire, bodyWire)
            }
            is CborSimpleValue, is CborFloat -> {
                val bodyWire = scalarCanonicalWireLengthAndValidate(item, mode, comparatorName)
                if (!item.hasCompleteRawSlice() && innerTag != null) {
                    val rawBody = rawBodyBytesOr(item, item.encodedSize())
                    addCheckedEncodedSize(rawTagSize, rawBody, comparatorName)
                }
                val outerWire = canonicalTagChainWireLength(innerTag)
                addExactCanonicalLen(outerWire, bodyWire)
            }
            else -> error("Expected scalar item")
        }
    }

    private fun unchunkedBignumCanonicalWireLength(
        item: CborByteString,
        innerTag: CborTag,
    ): Long {
        val outerWire = canonicalTagChainWireLength(innerTag.tag)
        val rawArr = item.rawPayloadByteArrayOrNull()
        if (rawArr != null) {
            val off = item.rawPayloadByteArrayOffset()
            val end = off + item.rawPayloadByteArrayLength()
            var p = off
            while (p < end && rawArr[p] == 0.toByte()) {
                p++
            }
            val strippedLen = (end - p).toLong()
            if (strippedLen <= 8L) {
                var mag = 0uL
                while (p < end) {
                    mag = (mag shl 8) or (rawArr[p].toULong() and 0xffuL)
                    p++
                }
                return addExactCanonicalLen(outerWire, headerByteLength(mag).toLong())
            }
            val bodyBytes = 1L + headerByteLength(strippedLen.toULong()).toLong() + strippedLen
            return addExactCanonicalLen(outerWire, bodyBytes)
        }

        val buf = item.cachedBufferOrNull()
        val seg: MemorySegment
        var p: Long
        val end: Long
        if (buf != null) {
            seg = buf.contentSlice()
            p = 0L
            end = seg.byteSize()
        } else {
            val raw = requireNotNull(item.cborSnapshot())
            seg = raw
            p = AdditionalInfo.ofByte(raw.readByte(0L)).definiteHeaderSize("Invalid byte string header").toLong()
            end = raw.byteSize()
        }
        while (p < end && seg.get(ValueLayout.JAVA_BYTE, p) == 0.toByte()) {
            p++
        }
        val strippedLen = end - p
        if (strippedLen <= 8L) {
            var mag = 0uL
            while (p < end) {
                mag = (mag shl 8) or (seg.get(ValueLayout.JAVA_BYTE, p).toULong() and 0xffuL)
                p++
            }
            return addExactCanonicalLen(outerWire, headerByteLength(mag).toLong())
        }
        val bodyBytes = 1L + headerByteLength(strippedLen.toULong()).toLong() + strippedLen
        return addExactCanonicalLen(outerWire, bodyBytes)
    }

    private inline fun inspectUnlockedScalarBody(
        item: CborDataItem,
        mode: CanonicalMode,
        onInspected: (
            effOuterTag: CborTag?,
            effMajor: Int,
            effArg: ULong,
            otherInit: Int,
            bstrSkipZeros: Long,
        ) -> Unit,
    ) {
        val innerTag = item.tag
        when (item) {
            is CborInteger -> {
                onInspected(innerTag, item.majorType.value, item.ulongValue, 0, 0L)
            }
            is CborByteString -> {
                if (innerTag != null && (innerTag.ulongValue == 2uL || innerTag.ulongValue == 3uL)) {
                    val rawArr = item.rawPayloadByteArrayOrNull()
                    if (rawArr != null) {
                        val off = item.rawPayloadByteArrayOffset()
                        val end = off + item.rawPayloadByteArrayLength()
                        var p = off
                        while (p < end && rawArr[p] == 0.toByte()) {
                            p++
                        }
                        val strippedLen = end - p
                        if (strippedLen <= 8) {
                            var mag = 0uL
                            var q = p
                            while (q < end) {
                                mag = (mag shl 8) or (rawArr[q].toULong() and 0xffuL)
                                q++
                            }
                            val demotedMajor = if (innerTag.ulongValue == 2uL) 0 else 1
                            onInspected(innerTag.tag, demotedMajor, mag, 0, 0L)
                        } else {
                            onInspected(innerTag, 2, strippedLen.toULong(), 0, (p - off).toLong())
                        }
                    } else {
                        val buf = item.cachedBufferOrNull()
                        val seg: MemorySegment
                        val start: Long
                        val end: Long
                        if (buf != null) {
                            seg = buf.contentSlice()
                            start = 0L
                            end = seg.byteSize()
                        } else {
                            val raw = requireNotNull(item.cborSnapshot())
                            seg = raw
                            start = AdditionalInfo.ofByte(raw.readByte(0L)).definiteHeaderSize("Invalid byte string header").toLong()
                            end = raw.byteSize()
                        }
                        var p = start
                        while (p < end && seg.get(ValueLayout.JAVA_BYTE, p) == 0.toByte()) {
                            p++
                        }
                        val strippedLen = end - p
                        if (strippedLen <= 8L) {
                            var mag = 0uL
                            var q = p
                            while (q < end) {
                                mag = (mag shl 8) or (seg.get(ValueLayout.JAVA_BYTE, q).toULong() and 0xffuL)
                                q++
                            }
                            val demotedMajor = if (innerTag.ulongValue == 2uL) 0 else 1
                            onInspected(innerTag.tag, demotedMajor, mag, 0, 0L)
                        } else {
                            onInspected(innerTag, 2, strippedLen.toULong(), 0, p - start)
                        }
                    }
                } else {
                    val len = unchunkedByteStringFastLength(item)
                    onInspected(innerTag, 2, len.toULong(), 0, 0L)
                }
            }
            is CborTextString -> {
                val len = unchunkedTextFastLength(item)
                onInspected(innerTag, 3, len.toULong(), 0, 0L)
            }
            is CborSimpleValue, is CborFloat -> {
                var initByte = 0
                var payloadBits = 0uL
                extractOtherToken(item, mode) { init, bits ->
                    initByte = init
                    payloadBits = bits
                }
                onInspected(innerTag, 7, payloadBits, initByte, 0L)
            }
            else -> error("Expected scalar item")
        }
    }

    private fun unchunkedByteStringFastLength(item: CborByteString): Long {
        val buf = item.cachedBufferOrNull()
        if (buf != null) return buf.limit
        val raw = requireNotNull(item.cborSnapshot())
        val hdr = AdditionalInfo.ofByte(raw.readByte(0L)).definiteHeaderSize("Invalid byte string header").toLong()
        return raw.byteSize() - hdr
    }

    private fun unchunkedTextFastLength(item: CborTextString): Long {
        val buf = item.cachedBufferOrNull()
        if (buf != null) return buf.limit
        val str = item.cachedValueOrNull()
        if (str != null) return computeUtf8ByteLengthValidating(str)
        val raw = requireNotNull(item.cborSnapshot())
        val hdr = AdditionalInfo.ofByte(raw.readByte(0L)).definiteHeaderSize("Invalid text string header").toLong()
        return raw.byteSize() - hdr
    }

    private fun compareOuterTagChainsAndBodyMajor(
        outerTag1: CborTag?,
        bodyMajor1: Int,
        outerTag2: CborTag?,
        bodyMajor2: Int,
    ): Int {
        if (outerTag1 === outerTag2) {
            return bodyMajor1.compareTo(bodyMajor2)
        }
        // Fast single-tag common case (e.g. Tag 32, Tag 0, Tag 1, Tag 2/3, Tag 121, Tag 102)
        if (outerTag1 != null && outerTag1.tag == null && outerTag2 != null && outerTag2.tag == null) {
            val c = outerTag1.ulongValue.compareTo(outerTag2.ulongValue)
            return if (c != 0) c else bodyMajor1.compareTo(bodyMajor2)
        }
        val d1 = countTagsExact(outerTag1)
        val d2 = countTagsExact(outerTag2)
        val common = minOf(d1, d2)
        var step = 0
        while (step < common) {
            val t1 = tagAtFromOutermost(outerTag1, d1, step)
            val t2 = tagAtFromOutermost(outerTag2, d2, step)
            if (t1 != t2) return t1.compareTo(t2)
            step++
        }
        if (d1 != d2) {
            return if (d1 > d2) {
                6.compareTo(bodyMajor2)
            } else {
                bodyMajor1.compareTo(6)
            }
        }
        return bodyMajor1.compareTo(bodyMajor2)
    }

    private fun countTagsExact(tag: CborTag?): Int {
        var count = 0
        var cur = tag
        while (cur != null) {
            count++
            cur = cur.tag
        }
        return count
    }

    private fun compareValidatedUnlockedScalarsBytewise(
        o1: CborDataItem,
        o2: CborDataItem,
        mode: CanonicalMode,
    ): Int {
        if (o1 === o2) return 0
        var tag1: CborTag? = null
        var major1 = 0
        var arg1 = 0uL
        var init1 = 0
        var skip1 = 0L
        inspectUnlockedScalarBody(o1, mode) { t, m, a, i, s ->
            tag1 = t
            major1 = m
            arg1 = a
            init1 = i
            skip1 = s
        }

        var tag2: CborTag? = null
        var major2 = 0
        var arg2 = 0uL
        var init2 = 0
        var skip2 = 0L
        inspectUnlockedScalarBody(o2, mode) { t, m, a, i, s ->
            tag2 = t
            major2 = m
            arg2 = a
            init2 = i
            skip2 = s
        }

        val prefixCmp = compareOuterTagChainsAndBodyMajor(tag1, major1, tag2, major2)
        if (prefixCmp != 0) return prefixCmp

        return when (major1) {
            0, 1 -> arg1.compareTo(arg2)
            2 -> {
                val lenCmp = arg1.compareTo(arg2)
                if (lenCmp != 0) return lenCmp
                val len = arg1.toLong()
                if (len == 0L) return 0
                compareUnchunkedByteStringEqualLength(o1 as CborByteString, skip1, o2 as CborByteString, skip2, len)
            }
            3 -> {
                val lenCmp = arg1.compareTo(arg2)
                if (lenCmp != 0) return lenCmp
                val len = arg1.toLong()
                if (len == 0L) return 0
                compareEqualLengthUnchunkedText(o1 as CborTextString, o2 as CborTextString, len)
            }
            7 -> {
                if (init1 != init2) return init1.compareTo(init2)
                arg1.compareTo(arg2)
            }
            else -> error("Unexpected scalar major type: $major1")
        }
    }

    // --- Tier 1.5: Zero-Allocation Shallow Structural Fast Path ---

    private const val SHALLOW_UNHANDLED: Long = -1L
    private const val SHALLOW_OVERSIZED_CHECK_THRESHOLD: Long = 1L shl 30

    private fun tryCompareShallowStructural(
        o1: CborDataItem,
        o2: CborDataItem,
        sortOrder: CanonicalSortOrder,
        mode: CanonicalMode,
        comparatorName: String,
    ): Int {
        val checkRawLimit1 = o1.hasRawWire
        val len1 = validateAndMeasureShallow(o1, sortOrder, mode, comparatorName, 0)
        if (len1 == SHALLOW_UNHANDLED) return UNHANDLED_FAST_PATH
        if (checkRawLimit1 || len1 >= SHALLOW_OVERSIZED_CHECK_THRESHOLD) {
            rawEncodedSizeValidating(o1, comparatorName)
        }
        if (o1 === o2) return 0

        val checkRawLimit2 = o2.hasRawWire
        val len2 = validateAndMeasureShallow(o2, sortOrder, mode, comparatorName, 0)
        if (len2 == SHALLOW_UNHANDLED) return UNHANDLED_FAST_PATH
        if (checkRawLimit2 || len2 >= SHALLOW_OVERSIZED_CHECK_THRESHOLD) {
            rawEncodedSizeValidating(o2, comparatorName)
        }

        if (sortOrder == CanonicalSortOrder.LENGTH_FIRST && len1 != len2) {
            return len1.compareTo(len2)
        }

        return compareShallowValidatedBytewise(o1, o2, mode)
    }

    private fun validateAndMeasureShallow(
        item: CborDataItem,
        sortOrder: CanonicalSortOrder,
        mode: CanonicalMode,
        comparatorName: String,
        depth: Int,
    ): Long {
        if (item.isRawSliceLocked) return SHALLOW_UNHANDLED
        if (countTagsMax(item.tag) < 0) return SHALLOW_UNHANDLED

        if (item !is CborArray && item !is CborMap) {
            if (item is CborTextString && item.chunked) return SHALLOW_UNHANDLED
            if (item is CborByteString && item.chunked) return SHALLOW_UNHANDLED
            if (item is CborByteString) {
                val buf = item.cachedBufferOrNull()
                if (buf != null && buf.limit >= SHALLOW_OVERSIZED_CHECK_THRESHOLD) {
                    return SHALLOW_UNHANDLED
                }
            }
            return validateAndMeasureUnlockedScalar(item, mode, comparatorName)
        }

        if (depth >= MAX_STRUCTURAL_DEPTH) return SHALLOW_UNHANDLED
        if (item.tag != null) {
            CborBignum.validateNormalizableTagChain(item)
        }
        val outerWire = canonicalTagChainWireLength(item.tag)

        when (item) {
            is CborArray -> {
                if (item.chunked && item.preserveIndefiniteFraming) return SHALLOW_UNHANDLED
                item.ensureMaterializedForRead()
                val arr = item.rawArrayOrNull()
                if (arr != null) {
                    val n = arr.size
                    var total = addExactCanonicalLen(outerWire, headerByteLength(n.toULong()).toLong())
                    for (i in 0 until n) {
                        val childLen = validateAndMeasureShallow(arr[i], sortOrder, mode, comparatorName, depth + 1)
                        if (childLen == SHALLOW_UNHANDLED) return SHALLOW_UNHANDLED
                        total = addExactCanonicalLen(total, childLen)
                    }
                    return total
                }
                val list = item.rawListOrNull() ?: return SHALLOW_UNHANDLED
                val n = list.size
                var total = addExactCanonicalLen(outerWire, headerByteLength(n.toULong()).toLong())
                for (i in 0 until n) {
                    val childLen = validateAndMeasureShallow(list[i], sortOrder, mode, comparatorName, depth + 1)
                    if (childLen == SHALLOW_UNHANDLED) return SHALLOW_UNHANDLED
                    total = addExactCanonicalLen(total, childLen)
                }
                return total
            }

            is CborMap -> {
                if (item.preserveEntryOrder || item.internalEntryPairs() != null) return SHALLOW_UNHANDLED
                item.ensureMaterializedForRead()
                val backing = item.mapStorageOrNull()
                if (backing == null) {
                    val flat = item.flatKvsOrNull() ?: return SHALLOW_UNHANDLED
                    if (flat.isEmpty()) {
                        return addExactCanonicalLen(outerWire, 1L)
                    }
                    if (flat.size == 2) {
                        var total = addExactCanonicalLen(outerWire, 1L)
                        val kLen = validateAndMeasureShallow(flat[0], sortOrder, mode, comparatorName, depth + 1)
                        if (kLen == SHALLOW_UNHANDLED) return SHALLOW_UNHANDLED
                        val vLen = validateAndMeasureShallow(flat[1], sortOrder, mode, comparatorName, depth + 1)
                        if (vLen == SHALLOW_UNHANDLED) return SHALLOW_UNHANDLED
                        total = addExactCanonicalLen(total, kLen)
                        return addExactCanonicalLen(total, vLen)
                    }
                    return SHALLOW_UNHANDLED
                }
                if (backing.isEmpty()) {
                    return addExactCanonicalLen(outerWire, 1L)
                }
                if (backing !is CanonicalMap) {
                    return SHALLOW_UNHANDLED
                }
                val sameOrder = backing.isCleanForSortOrder(sortOrder)
                if (!sameOrder && !backing.isCleanForAnyStandardSortOrder()) {
                    return SHALLOW_UNHANDLED
                }
                val n = backing.ensureCleanSnapshot()
                val ks = backing.cleanSnapshotKeysOrNull() ?: return SHALLOW_UNHANDLED
                val vs = backing.cleanSnapshotValuesOrNull() ?: return SHALLOW_UNHANDLED
                var total = addExactCanonicalLen(outerWire, headerByteLength(n.toULong()).toLong())
                var prevK: CborDataItem? = null
                var prevKLen = 0L
                for (i in 0 until n) {
                    val k = ks[i]!!
                    val kLen = validateAndMeasureShallow(k, sortOrder, mode, comparatorName, depth + 1)
                    if (kLen == SHALLOW_UNHANDLED) return SHALLOW_UNHANDLED
                    if (!sameOrder && prevK != null) {
                        val ord =
                            if (sortOrder == CanonicalSortOrder.LENGTH_FIRST && prevKLen != kLen) {
                                prevKLen.compareTo(kLen)
                            } else {
                                compareShallowValidatedBytewise(prevK, k, mode)
                            }
                        if (ord >= 0) return SHALLOW_UNHANDLED
                    }
                    val vLen = validateAndMeasureShallow(vs[i]!!, sortOrder, mode, comparatorName, depth + 1)
                    if (vLen == SHALLOW_UNHANDLED) return SHALLOW_UNHANDLED
                    total = addExactCanonicalLen(total, kLen)
                    total = addExactCanonicalLen(total, vLen)
                    prevK = k
                    prevKLen = kLen
                }
                return total
            }
        }
    }

    private fun compareShallowValidatedBytewise(
        a: CborDataItem,
        b: CborDataItem,
        mode: CanonicalMode,
    ): Int {
        if (a === b) return 0
        val aIsContainer = a is CborArray || a is CborMap
        val bIsContainer = b is CborArray || b is CborMap
        if (!aIsContainer && !bIsContainer) {
            return compareValidatedUnlockedScalarsBytewise(a, b, mode)
        }

        val outerTagA: CborTag?
        val majorA: Int
        if (aIsContainer) {
            outerTagA = a.tag
            majorA = if (a is CborArray) 4 else 5
        } else {
            var t: CborTag? = null
            var m = 0
            inspectUnlockedScalarBody(a, mode) { tag, maj, _, _, _ ->
                t = tag
                m = maj
            }
            outerTagA = t
            majorA = m
        }

        val outerTagB: CborTag?
        val majorB: Int
        if (bIsContainer) {
            outerTagB = b.tag
            majorB = if (b is CborArray) 4 else 5
        } else {
            var t: CborTag? = null
            var m = 0
            inspectUnlockedScalarBody(b, mode) { tag, maj, _, _, _ ->
                t = tag
                m = maj
            }
            outerTagB = t
            majorB = m
        }

        val prefixCmp = compareOuterTagChainsAndBodyMajor(outerTagA, majorA, outerTagB, majorB)
        if (prefixCmp != 0) return prefixCmp

        return when (majorA) {
            4 -> {
                val arrA = a as CborArray
                val arrB = b as CborArray
                val rawArrA = arrA.rawArrayOrNull()
                val rawArrB = arrB.rawArrayOrNull()
                val listA = if (rawArrA == null) arrA.rawListOrNull()!! else null
                val listB = if (rawArrB == null) arrB.rawListOrNull()!! else null
                val sizeA = rawArrA?.size ?: listA!!.size
                val sizeB = rawArrB?.size ?: listB!!.size
                if (sizeA != sizeB) return sizeA.toULong().compareTo(sizeB.toULong())
                for (i in 0 until sizeA) {
                    val elemA = rawArrA?.get(i) ?: listA!![i]
                    val elemB = rawArrB?.get(i) ?: listB!![i]
                    val cmp = compareShallowValidatedBytewise(elemA, elemB, mode)
                    if (cmp != 0) return cmp
                }
                0
            }
            5 -> {
                val mapA = a as CborMap
                val mapB = b as CborMap
                val countA = shallowMapCount(mapA)
                val countB = shallowMapCount(mapB)
                if (countA != countB) return countA.toULong().compareTo(countB.toULong())
                if (countA == 0) return 0
                if (countA == 1) {
                    val kA = shallowMapKeyAt(mapA, 0)
                    val kB = shallowMapKeyAt(mapB, 0)
                    val kc = compareShallowValidatedBytewise(kA, kB, mode)
                    if (kc != 0) return kc
                    val vA = shallowMapValAt(mapA, 0)
                    val vB = shallowMapValAt(mapB, 0)
                    return compareShallowValidatedBytewise(vA, vB, mode)
                }
                val ksA = (mapA.mapStorageOrNull() as CanonicalMap).cleanSnapshotKeysOrNull()!!
                val vsA = (mapA.mapStorageOrNull() as CanonicalMap).cleanSnapshotValuesOrNull()!!
                val ksB = (mapB.mapStorageOrNull() as CanonicalMap).cleanSnapshotKeysOrNull()!!
                val vsB = (mapB.mapStorageOrNull() as CanonicalMap).cleanSnapshotValuesOrNull()!!
                for (i in 0 until countA) {
                    val kc = compareShallowValidatedBytewise(ksA[i]!!, ksB[i]!!, mode)
                    if (kc != 0) return kc
                    val vc = compareShallowValidatedBytewise(vsA[i]!!, vsB[i]!!, mode)
                    if (vc != 0) return vc
                }
                0
            }
            else -> error("Unexpected container major type: $majorA")
        }
    }

    private fun shallowMapCount(map: CborMap): Int {
        val backing = map.mapStorageOrNull()
        if (backing != null) return backing.size
        return map.flatKvsOrNull()!!.size ushr 1
    }

    private fun shallowMapKeyAt(
        map: CborMap,
        index: Int,
    ): CborDataItem {
        val backing = map.mapStorageOrNull()
        if (backing is CanonicalMap) {
            return backing.cleanSnapshotKeysOrNull()!![index]!!
        }
        return map.flatKvsOrNull()!![index shl 1]
    }

    private fun shallowMapValAt(
        map: CborMap,
        index: Int,
    ): CborDataItem {
        val backing = map.mapStorageOrNull()
        if (backing is CanonicalMap) {
            return backing.cleanSnapshotValuesOrNull()!![index]!!
        }
        return map.flatKvsOrNull()!![(index shl 1) + 1]
    }

    // --- Scalar Validation Helpers for CanonicalMap Single-Pass Normalization ---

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
        skipA: Long,
        b: CborByteString,
        skipB: Long,
        byteLen: Long,
    ): Int {
        if (byteLen <= 0L) return 0
        val arrA = a.rawPayloadByteArrayOrNull()
        val arrB = b.rawPayloadByteArrayOrNull()
        if (arrA != null && arrB != null && byteLen <= Int.MAX_VALUE.toLong()) {
            val startA = a.rawPayloadByteArrayOffset() + skipA.toInt()
            val startB = b.rawPayloadByteArrayOffset() + skipB.toInt()
            val n = byteLen.toInt()
            val b0A = arrA[startA].toInt() and 0xff
            val b0B = arrB[startB].toInt() and 0xff
            if (b0A != b0B) return b0A.compareTo(b0B)
            if (n > 1) {
                val mismatch = Arrays.mismatch(arrA, startA + 1, startA + n, arrB, startB + 1, startB + n)
                if (mismatch >= 0) {
                    val ba = arrA[startA + 1 + mismatch].toInt() and 0xff
                    val bb = arrB[startB + 1 + mismatch].toInt() and 0xff
                    return ba.compareTo(bb)
                }
            }
            return 0
        }

        val segA: MemorySegment
        val offA: Long
        val bufA = a.cachedBufferOrNull()
        if (bufA != null) {
            segA = bufA.contentSlice()
            offA = skipA
        } else {
            val rawA = requireNotNull(a.cborSnapshot())
            segA = rawA
            offA = AdditionalInfo.ofByte(rawA.readByte(0L)).definiteHeaderSize("Invalid byte string header").toLong() + skipA
        }

        val segB: MemorySegment
        val offB: Long
        val bufB = b.cachedBufferOrNull()
        if (bufB != null) {
            segB = bufB.contentSlice()
            offB = skipB
        } else {
            val rawB = requireNotNull(b.cborSnapshot())
            segB = rawB
            offB = AdditionalInfo.ofByte(rawB.readByte(0L)).definiteHeaderSize("Invalid byte string header").toLong() + skipB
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

    // --- Tier 2 Pooled Validation & Length Measurement ---

    private val tier2Pool: ThreadLocal<Tier2Scratch> = ThreadLocal.withInitial { Tier2Scratch(pooled = true) }

    private fun acquireTier2Scratch(): Tier2Scratch {
        val tl = tier2Pool.get()
        if (!tl.inUse) {
            tl.inUse = true
            return tl
        }
        return Tier2Scratch(pooled = false).also { it.inUse = true }
    }

    private fun releaseTier2Scratch(scratch: Tier2Scratch) {
        scratch.resetAfterUse()
    }

    @JvmSynthetic
    internal fun debugCurrentThreadTier2MaxCapacity(): Int = tier2Pool.get().maxRetainedCapacity()

    @JvmSynthetic
    internal fun rawEncodedSizeValidating(
        root: CborDataItem,
        comparatorName: String,
    ): ULong {
        val scratch = acquireTier2Scratch()
        try {
            return scratch.validateRawEncodedSizeLimit(root, comparatorName)
        } finally {
            releaseTier2Scratch(scratch)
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
        val scratch = acquireTier2Scratch()
        try {
            return scratch.validateCanonicalKeyOnly(root, sortOrder, mode, comparatorName)
        } finally {
            releaseTier2Scratch(scratch)
        }
    }

    private class Tier2Scratch(
        val pooled: Boolean,
    ) {
        var inUse: Boolean = false
        private var valItems: Array<CborDataItem?> = arrayOfNulls(16)
        private var valCountRaw: BooleanArray = BooleanArray(16)
        private var valTop: Int = 0
        private var chunkPayloadLen: Long = 0L

        val cursor1: PooledByteCursor = PooledByteCursor()
        val cursor2: PooledByteCursor = PooledByteCursor()

        fun resetAfterUse() {
            if (valTop > 0) {
                Arrays.fill(valItems, 0, valTop, null)
                valTop = 0
            }
            if (pooled && valItems.size > MAX_RETAINED_CAPACITY) {
                valItems = arrayOfNulls(16)
                valCountRaw = BooleanArray(16)
            }
            cursor1.resetForPool(if (pooled) MAX_RETAINED_CAPACITY else 0)
            cursor2.resetForPool(if (pooled) MAX_RETAINED_CAPACITY else 0)
            inUse = false
        }

        fun maxRetainedCapacity(): Int = maxOf(valItems.size, cursor1.maxRetainedCapacity(), cursor2.maxRetainedCapacity())

        private fun pushVal(
            item: CborDataItem,
            countRaw: Boolean,
        ) {
            val idx = valTop
            if (idx == valItems.size) {
                val nextCap = valItems.size shl 1
                valItems = valItems.copyOf(nextCap)
                valCountRaw = valCountRaw.copyOf(nextCap)
            }
            valItems[idx] = item
            valCountRaw[idx] = countRaw
            valTop = idx + 1
        }

        private fun clearValFrom(savedTop: Int) {
            if (valTop > savedTop) {
                Arrays.fill(valItems, savedTop, valTop, null)
                valTop = savedTop
            }
        }

        fun validateRawEncodedSizeLimit(
            root: CborDataItem,
            comparatorName: String,
        ): ULong {
            val savedTop = valTop
            try {
                var total = 0uL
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
                                        pushVal(chunks[i], true)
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
                                        pushVal(chunks[i], true)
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
                                            pushVal(arr[i], true)
                                        }
                                    } else {
                                        val elems = cur.rawListOrNull()!!
                                        val hdr = rawContainerHeaderBytes(cur.chunked, elems.size, cur.headerWidthIndicator)
                                        total = addCheckedEncodedSize(total, hdr, comparatorName)
                                        for (i in elems.size - 1 downTo 0) {
                                            pushVal(elems[i], true)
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
                                        val hdr = rawContainerHeaderBytes(cur.chunked, pairs.size, cur.headerWidthIndicator)
                                        total = addCheckedEncodedSize(total, hdr, comparatorName)
                                        for (i in pairs.size - 1 downTo 0) {
                                            val (k, v) = pairs[i]
                                            pushVal(v, true)
                                            pushVal(k, true)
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
                                                pushVal(vs[i]!!, true)
                                                pushVal(ks[i]!!, true)
                                            }
                                        } else {
                                            val entries = cur.semanticItems()
                                            val hdr = rawContainerHeaderBytes(cur.chunked, entries.size, cur.headerWidthIndicator)
                                            total = addCheckedEncodedSize(total, hdr, comparatorName)
                                            for ((k, v) in entries) {
                                                pushVal(v, true)
                                                pushVal(k, true)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (valTop > savedTop) {
                        val nextIdx = --valTop
                        cur = valItems[nextIdx]
                        valItems[nextIdx] = null
                    } else {
                        cur = null
                    }
                }
                return total
            } finally {
                clearValFrom(savedTop)
            }
        }

        /**
         * Single-pass fused raw-size-limit + canonical-key validation for `CORE_DETERMINISTIC`
         * (skips canonical wire-length measurement, bignum leading-zero scanning, and tag wire-length sums).
         * Returns [SUBTREE_HAS_NAN] if any float NaN is encountered.
         */
        fun validateCanonicalKeyOnly(
            root: CborDataItem,
            sortOrder: CanonicalSortOrder,
            mode: CanonicalMode,
            comparatorName: String,
        ): Int {
            val savedTop = valTop
            try {
                var rawTotal = 0uL
                var outFlags = 0
                var cur: CborDataItem? = root
                var countRaw = true

                while (cur != null) {
                    var childCountRaw = false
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
                    }

                    if (cur is CborFloat && cur.value.isNaN()) {
                        outFlags = outFlags or SUBTREE_HAS_NAN
                    }

                    if (!(cur.isRawSliceLocked && cur.hasCompleteRawSlice())) {
                        val innerTag = cur.tag
                        if (innerTag != null) {
                            CborBignum.validateNormalizableTagChain(cur)
                        }
                        when (cur) {
                            is CborInteger -> {
                                if (childCountRaw) {
                                    rawTotal = addCheckedEncodedSize(rawTotal, headerByteLength(cur.ulongValue).toULong(), comparatorName)
                                }
                            }
                            is CborSimpleValue, is CborFloat -> {
                                if (childCountRaw) {
                                    rawTotal = addCheckedEncodedSize(rawTotal, cur.encodedSize(), comparatorName)
                                }
                                scalarCanonicalWireLengthAndValidate(cur, mode, comparatorName)
                            }
                            is CborByteString -> {
                                if (cur.chunked) {
                                    if (childCountRaw) {
                                        rawTotal = addCheckedEncodedSize(rawTotal, 2uL, comparatorName)
                                    }
                                    rawTotal = validateByteStringChunks(cur, childCountRaw, rawTotal, comparatorName)
                                    headerByteLength(chunkPayloadLen.toULong())
                                } else if (childCountRaw) {
                                    val len = cur.cachedBufferOrNull()!!.limit
                                    val sz = headerByteLength(len.toULong()).toULong() + len.toULong()
                                    rawTotal = addCheckedEncodedSize(rawTotal, sz, comparatorName)
                                }
                            }
                            is CborTextString -> {
                                if (cur.chunked) {
                                    if (childCountRaw) {
                                        rawTotal = addCheckedEncodedSize(rawTotal, 2uL, comparatorName)
                                    }
                                    rawTotal = validateTextStringChunks(cur, childCountRaw, rawTotal, comparatorName)
                                } else {
                                    val utf8Len = unchunkedTextUtf8LengthAndValidate(cur, comparatorName)
                                    if (childCountRaw) {
                                        val sz = headerByteLength(utf8Len.toULong()).toULong() + utf8Len.toULong()
                                        rawTotal = addCheckedEncodedSize(rawTotal, sz, comparatorName)
                                    }
                                }
                            }
                            is CborArray -> {
                                cur.ensureMaterializedForRead()
                                val arr = cur.rawArrayOrNull()
                                if (arr != null) {
                                    if (childCountRaw) {
                                        val hdr = rawContainerHeaderBytes(cur.chunked, arr.size, cur.headerWidthIndicator)
                                        rawTotal = addCheckedEncodedSize(rawTotal, hdr, comparatorName)
                                    }
                                    for (i in arr.size - 1 downTo 0) {
                                        pushVal(arr[i], childCountRaw)
                                    }
                                } else {
                                    val elems = cur.rawListOrNull()!!
                                    if (childCountRaw) {
                                        val hdr = rawContainerHeaderBytes(cur.chunked, elems.size, cur.headerWidthIndicator)
                                        rawTotal = addCheckedEncodedSize(rawTotal, hdr, comparatorName)
                                    }
                                    for (i in elems.size - 1 downTo 0) {
                                        pushVal(elems[i], childCountRaw)
                                    }
                                }
                            }
                            is CborMap -> {
                                val rawPairs = cur.internalEntryPairs()
                                if (rawPairs != null) {
                                    if (childCountRaw) {
                                        val hdr = rawContainerHeaderBytes(cur.chunked, rawPairs.size, cur.headerWidthIndicator)
                                        rawTotal = addCheckedEncodedSize(rawTotal, hdr, comparatorName)
                                    }
                                    if (rawPairs.size > 1 && !cur.preserveEntryOrder) {
                                        validateNestedMapUniqueCanonicalKeys(rawPairs, null, sortOrder, comparatorName, mode != CanonicalMode.NONE)
                                    }
                                    for (i in rawPairs.size - 1 downTo 0) {
                                        val (k, v) = rawPairs[i]
                                        pushVal(v, childCountRaw)
                                        pushVal(k, childCountRaw)
                                    }
                                } else {
                                    cur.ensureMaterializedForRead()
                                    val backing = cur.mapStorageOrNull()
                                    if (backing is CanonicalMap && isCleanNestedCanonicalMap(cur, backing, sortOrder)) {
                                        val n = backing.ensureCleanSnapshot()
                                        if (childCountRaw) {
                                            val hdr = rawContainerHeaderBytes(cur.chunked, n, cur.headerWidthIndicator)
                                            rawTotal = addCheckedEncodedSize(rawTotal, hdr, comparatorName)
                                        }
                                        val ks = backing.cleanSnapshotKeysOrNull()!!
                                        val vs = backing.cleanSnapshotValuesOrNull()!!
                                        for (i in n - 1 downTo 0) {
                                            pushVal(vs[i]!!, childCountRaw)
                                            pushVal(ks[i]!!, childCountRaw)
                                        }
                                    } else {
                                        val entries = cur.semanticItems()
                                        if (childCountRaw) {
                                            val hdr = rawContainerHeaderBytes(cur.chunked, entries.size, cur.headerWidthIndicator)
                                            rawTotal = addCheckedEncodedSize(rawTotal, hdr, comparatorName)
                                        }
                                        if (entries.size > 1 && !cur.preserveEntryOrder) {
                                            validateNestedMapUniqueCanonicalKeys(null, entries, sortOrder, comparatorName, mode != CanonicalMode.NONE)
                                        }
                                        for ((k, v) in entries) {
                                            pushVal(v, childCountRaw)
                                            pushVal(k, childCountRaw)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (valTop > savedTop) {
                        val nextIdx = --valTop
                        cur = valItems[nextIdx]
                        countRaw = valCountRaw[nextIdx]
                        valItems[nextIdx] = null
                    } else {
                        cur = null
                    }
                }
                return outFlags
            } finally {
                clearValFrom(savedTop)
            }
        }

        /**
         * Single-pass fused raw-size-limit + canonical-wire-length validator/measurer for `LENGTH_FIRST`.
         */
        fun validateAndMeasureFused(
            root: CborDataItem,
            sortOrder: CanonicalSortOrder,
            mode: CanonicalMode,
            comparatorName: String,
        ): Long {
            val savedTop = valTop
            try {
                var rawTotal = 0uL
                var total = 0L
                var cur: CborDataItem? = root
                var countRaw = true

                while (cur != null) {
                    var childCountRaw = false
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
                    }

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
                            if (childCountRaw) {
                                if (cur.chunked) {
                                    rawTotal = addCheckedEncodedSize(rawTotal, 2uL, comparatorName)
                                    rawTotal = validateByteStringChunks(cur, true, rawTotal, comparatorName)
                                } else {
                                    val len = cur.cachedBufferOrNull()!!.limit
                                    val sz = headerByteLength(len.toULong()).toULong() + len.toULong()
                                    rawTotal = addCheckedEncodedSize(rawTotal, sz, comparatorName)
                                }
                            }
                            val bignumLen = canonicalBignumWireLength(cur, innerTag)
                            total = addExactCanonicalLen(total, bignumLen)
                        } else {
                            if (innerTag != null) {
                                total = addExactCanonicalLen(total, canonicalTagChainWireLength(innerTag))
                            }
                            when (cur) {
                                is CborInteger -> {
                                    val hdr = headerByteLength(cur.ulongValue)
                                    if (childCountRaw) {
                                        rawTotal = addCheckedEncodedSize(rawTotal, hdr.toULong(), comparatorName)
                                    }
                                    total = addExactCanonicalLen(total, hdr.toLong())
                                }
                                is CborSimpleValue, is CborFloat -> {
                                    if (childCountRaw) {
                                        rawTotal = addCheckedEncodedSize(rawTotal, cur.encodedSize(), comparatorName)
                                    }
                                    total = addExactCanonicalLen(total, scalarCanonicalWireLengthAndValidate(cur, mode, comparatorName))
                                }
                                is CborByteString -> {
                                    val payloadLen =
                                        if (cur.chunked) {
                                            if (childCountRaw) {
                                                rawTotal = addCheckedEncodedSize(rawTotal, 2uL, comparatorName)
                                            }
                                            rawTotal = validateByteStringChunks(cur, childCountRaw, rawTotal, comparatorName)
                                            chunkPayloadLen
                                        } else {
                                            val len = unchunkedByteStringLengthAndValidate(cur, comparatorName)
                                            if (childCountRaw) {
                                                val sz = headerByteLength(len.toULong()).toULong() + len.toULong()
                                                rawTotal = addCheckedEncodedSize(rawTotal, sz, comparatorName)
                                            }
                                            len
                                        }
                                    total = addExactCanonicalLen(total, headerByteLength(payloadLen.toULong()).toLong() + payloadLen)
                                }
                                is CborTextString -> {
                                    val payloadLen =
                                        if (cur.chunked) {
                                            if (childCountRaw) {
                                                rawTotal = addCheckedEncodedSize(rawTotal, 2uL, comparatorName)
                                            }
                                            rawTotal = validateTextStringChunks(cur, childCountRaw, rawTotal, comparatorName)
                                            chunkPayloadLen
                                        } else {
                                            val utf8Len = unchunkedTextUtf8LengthAndValidate(cur, comparatorName)
                                            if (childCountRaw) {
                                                val sz = headerByteLength(utf8Len.toULong()).toULong() + utf8Len.toULong()
                                                rawTotal = addCheckedEncodedSize(rawTotal, sz, comparatorName)
                                            }
                                            utf8Len
                                        }
                                    total = addExactCanonicalLen(total, headerByteLength(payloadLen.toULong()).toLong() + payloadLen)
                                }
                                is CborArray -> {
                                    val indefinite = cur.chunked && cur.preserveIndefiniteFraming
                                    cur.ensureMaterializedForRead()
                                    val arr = cur.rawArrayOrNull()
                                    if (arr != null) {
                                        if (childCountRaw) {
                                            val rawHdr = rawContainerHeaderBytes(cur.chunked, arr.size, cur.headerWidthIndicator)
                                            rawTotal = addCheckedEncodedSize(rawTotal, rawHdr, comparatorName)
                                        }
                                        val hdr = if (indefinite) 2L else headerByteLength(arr.size.toULong()).toLong()
                                        total = addExactCanonicalLen(total, hdr)
                                        for (i in arr.size - 1 downTo 0) {
                                            pushVal(arr[i], childCountRaw)
                                        }
                                    } else {
                                        val elems = cur.rawListOrNull()!!
                                        if (childCountRaw) {
                                            val rawHdr = rawContainerHeaderBytes(cur.chunked, elems.size, cur.headerWidthIndicator)
                                            rawTotal = addCheckedEncodedSize(rawTotal, rawHdr, comparatorName)
                                        }
                                        val hdr = if (indefinite) 2L else headerByteLength(elems.size.toULong()).toLong()
                                        total = addExactCanonicalLen(total, hdr)
                                        for (i in elems.size - 1 downTo 0) {
                                            pushVal(elems[i], childCountRaw)
                                        }
                                    }
                                }
                                is CborMap -> {
                                    val rawPairs = cur.internalEntryPairs()
                                    if (rawPairs != null) {
                                        if (childCountRaw) {
                                            val rawHdr = rawContainerHeaderBytes(cur.chunked, rawPairs.size, cur.headerWidthIndicator)
                                            rawTotal = addCheckedEncodedSize(rawTotal, rawHdr, comparatorName)
                                        }
                                        total = addExactCanonicalLen(total, headerByteLength(rawPairs.size.toULong()).toLong())
                                        if (rawPairs.size > 1 && !cur.preserveEntryOrder) {
                                            validateNestedMapUniqueCanonicalKeys(rawPairs, null, sortOrder, comparatorName, mode != CanonicalMode.NONE)
                                        }
                                        for (i in rawPairs.size - 1 downTo 0) {
                                            val (k, v) = rawPairs[i]
                                            pushVal(v, childCountRaw)
                                            pushVal(k, childCountRaw)
                                        }
                                    } else {
                                        cur.ensureMaterializedForRead()
                                        val backing = cur.mapStorageOrNull()
                                        if (backing is CanonicalMap && isCleanNestedCanonicalMap(cur, backing, sortOrder)) {
                                            val n = backing.ensureCleanSnapshot()
                                            if (childCountRaw) {
                                                val rawHdr = rawContainerHeaderBytes(cur.chunked, n, cur.headerWidthIndicator)
                                                rawTotal = addCheckedEncodedSize(rawTotal, rawHdr, comparatorName)
                                            }
                                            total = addExactCanonicalLen(total, headerByteLength(n.toULong()).toLong())
                                            val ks = backing.cleanSnapshotKeysOrNull()!!
                                            val vs = backing.cleanSnapshotValuesOrNull()!!
                                            for (i in n - 1 downTo 0) {
                                                pushVal(vs[i]!!, childCountRaw)
                                                pushVal(ks[i]!!, childCountRaw)
                                            }
                                        } else {
                                            val entries = cur.semanticItems()
                                            if (childCountRaw) {
                                                val rawHdr = rawContainerHeaderBytes(cur.chunked, entries.size, cur.headerWidthIndicator)
                                                rawTotal = addCheckedEncodedSize(rawTotal, rawHdr, comparatorName)
                                            }
                                            total = addExactCanonicalLen(total, headerByteLength(entries.size.toULong()).toLong())
                                            if (entries.size > 1 && !cur.preserveEntryOrder) {
                                                validateNestedMapUniqueCanonicalKeys(null, entries, sortOrder, comparatorName, mode != CanonicalMode.NONE)
                                            }
                                            for ((k, v) in entries) {
                                                pushVal(v, childCountRaw)
                                                pushVal(k, childCountRaw)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (valTop > savedTop) {
                        val nextIdx = --valTop
                        cur = valItems[nextIdx]
                        countRaw = valCountRaw[nextIdx]
                        valItems[nextIdx] = null
                    } else {
                        cur = null
                    }
                }
                return total
            } finally {
                clearValFrom(savedTop)
            }
        }

        private fun validateByteStringChunks(
            item: CborByteString,
            countRaw: Boolean,
            initialRaw: ULong,
            comparatorName: String,
        ): ULong {
            var raw = initialRaw
            var sum = 0L
            val chunks = item.previewChunks()
            for (i in 0 until chunks.size) {
                val chunk = chunks[i]
                if (chunk.chunked || chunk.tag != null) {
                    throw CborException("Byte string chunks must be untagged and definite")
                }
                val chunkLen = unchunkedByteStringLengthAndValidate(chunk, comparatorName)
                sum = addExactCanonicalLen(sum, chunkLen)
                if (countRaw) {
                    val chunkRaw =
                        rawBodyBytesOr(
                            chunk,
                            headerByteLength(chunkLen.toULong()).toULong() + chunkLen.toULong(),
                        )
                    raw = addCheckedEncodedSize(raw, chunkRaw, comparatorName)
                }
            }
            chunkPayloadLen = sum
            return raw
        }

        private fun validateTextStringChunks(
            item: CborTextString,
            countRaw: Boolean,
            initialRaw: ULong,
            comparatorName: String,
        ): ULong {
            var raw = initialRaw
            var sum = 0L
            val chunks = item.previewChunks()
            for (i in 0 until chunks.size) {
                val chunk = chunks[i]
                if (chunk.chunked || chunk.tag != null) {
                    throw CborException("Text string chunks must be untagged and definite")
                }
                val chunkLen = unchunkedTextUtf8LengthAndValidate(chunk, comparatorName)
                sum = addExactCanonicalLen(sum, chunkLen)
                if (countRaw) {
                    val chunkRaw =
                        rawBodyBytesOr(
                            chunk,
                            headerByteLength(chunkLen.toULong()).toULong() + chunkLen.toULong(),
                        )
                    raw = addCheckedEncodedSize(raw, chunkRaw, comparatorName)
                }
            }
            chunkPayloadLen = sum
            return raw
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
            val rb = t.rawByteSizeOrNull()
            val sz = if (rb != null) rb.toULong() else headerByteLength(t.ulongValue).toULong()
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

    // --- Pooled Flat-Array Canonical Byte Cursor ---

    private const val FRAME_RAW_BYTE: Int = 1
    private const val FRAME_ITEM: Int = 2
    private const val FRAME_SLICE: Int = 3
    private const val FRAME_ARRAY_ARRAY: Int = 4
    private const val FRAME_ARRAY_LIST: Int = 5
    private const val FRAME_MAP_ITER: Int = 6
    private const val FRAME_MAP_SORTED_ARRAYS: Int = 7
    private const val FRAME_BYTE_CHUNKS: Int = 8
    private const val FRAME_TEXT_CHUNKS: Int = 9
    private const val FRAME_SINGLE_TEXT: Int = 10

    private class PooledByteCursor {
        private var frameKind: IntArray = IntArray(16)
        private var frameObj1: Array<Any?> = arrayOfNulls(16)
        private var frameObj2: Array<Any?> = arrayOfNulls(16)
        private var frameLong1: LongArray = LongArray(16)
        private var frameLong2: LongArray = LongArray(16)
        private var top: Int = 0
        private var tagScratch: LongArray = LongArray(8)

        fun maxRetainedCapacity(): Int = maxOf(frameKind.size, tagScratch.size)

        private var sortOrder: CanonicalSortOrder = CanonicalSortOrder.CORE_DETERMINISTIC
        private var mode: CanonicalMode = CanonicalMode.CORE_DETERMINISTIC
        private var comparatorName: String = ""

        var smallBits: ULong = 0uL
        var smallRem: Int = 0

        var activeSeg: MemorySegment? = null
        var segPos: Long = 0L
        var segEnd: Long = 0L

        var activeStr: String? = null
        var strIdx: Int = 0
        var strLen: Int = 0

        fun initForRoot(
            root: CborDataItem,
            sortOrder: CanonicalSortOrder,
            mode: CanonicalMode,
            comparatorName: String,
        ) {
            this.sortOrder = sortOrder
            this.mode = mode
            this.comparatorName = comparatorName
            this.smallBits = 0uL
            this.smallRem = 0
            this.activeSeg = null
            this.segPos = 0L
            this.segEnd = 0L
            this.activeStr = null
            this.strIdx = 0
            this.strLen = 0
            if (top > 0) {
                Arrays.fill(frameObj1, 0, top, null)
                Arrays.fill(frameObj2, 0, top, null)
                top = 0
            }
            pushFrame(FRAME_ITEM, root, null, 0L, 0L)
        }

        fun resetForPool(maxRetainedCapacity: Int) {
            activeSeg = null
            activeStr = null
            segPos = 0L
            segEnd = 0L
            strIdx = 0
            strLen = 0
            smallBits = 0uL
            smallRem = 0
            comparatorName = ""
            if (top > 0) {
                Arrays.fill(frameObj1, 0, top, null)
                Arrays.fill(frameObj2, 0, top, null)
                top = 0
            }
            if (maxRetainedCapacity > 0) {
                if (frameKind.size > maxRetainedCapacity) {
                    frameKind = IntArray(16)
                    frameObj1 = arrayOfNulls(16)
                    frameObj2 = arrayOfNulls(16)
                    frameLong1 = LongArray(16)
                    frameLong2 = LongArray(16)
                }
                if (tagScratch.size > maxRetainedCapacity) {
                    tagScratch = LongArray(8)
                }
            }
        }

        private fun pushFrame(
            kind: Int,
            obj1: Any?,
            obj2: Any?,
            long1: Long,
            long2: Long,
        ) {
            val idx = top
            if (idx == frameKind.size) {
                val nextCap = frameKind.size shl 1
                frameKind = frameKind.copyOf(nextCap)
                frameObj1 = frameObj1.copyOf(nextCap)
                frameObj2 = frameObj2.copyOf(nextCap)
                frameLong1 = frameLong1.copyOf(nextCap)
                frameLong2 = frameLong2.copyOf(nextCap)
            }
            frameKind[idx] = kind
            frameObj1[idx] = obj1
            frameObj2[idx] = obj2
            frameLong1[idx] = long1
            frameLong2[idx] = long2
            top = idx + 1
        }

        private fun pushRawByte(value: Int) {
            pushFrame(FRAME_RAW_BYTE, null, null, value.toLong(), 0L)
        }

        private fun pushItem(item: CborDataItem) {
            pushFrame(FRAME_ITEM, item, null, 0L, 0L)
        }

        @Suppress("UNCHECKED_CAST")
        fun ensureAvailable(): Boolean {
            while (smallRem == 0 && segPos >= segEnd && strIdx >= strLen) {
                activeSeg = null
                activeStr = null
                if (top == 0) return false
                val idx = top - 1
                when (frameKind[idx]) {
                    FRAME_RAW_BYTE -> {
                        val b = frameLong1[idx].toInt()
                        top = idx
                        smallBits = (b.toULong() and 0xffuL) shl 56
                        smallRem = 1
                    }
                    FRAME_SLICE -> {
                        val seg = frameObj1[idx] as MemorySegment
                        val start = frameLong1[idx]
                        val end = frameLong2[idx]
                        frameObj1[idx] = null
                        top = idx
                        if (start < end) {
                            activeSeg = seg
                            segPos = start
                            segEnd = end
                        }
                    }
                    FRAME_ARRAY_ARRAY -> {
                        val arr = frameObj1[idx] as Array<CborDataItem>
                        val elemIdx = frameLong1[idx].toInt()
                        if (elemIdx < arr.size) {
                            val child = arr[elemIdx]
                            val nextIdx = elemIdx + 1
                            if (nextIdx < arr.size) {
                                frameLong1[idx] = nextIdx.toLong()
                            } else {
                                frameObj1[idx] = null
                                top = idx
                            }
                            expandItem(child)
                        } else {
                            frameObj1[idx] = null
                            top = idx
                        }
                    }
                    FRAME_ARRAY_LIST -> {
                        val elems = frameObj1[idx] as List<CborDataItem>
                        val elemIdx = frameLong1[idx].toInt()
                        if (elemIdx < elems.size) {
                            val child = elems[elemIdx]
                            val nextIdx = elemIdx + 1
                            if (nextIdx < elems.size) {
                                frameLong1[idx] = nextIdx.toLong()
                            } else {
                                frameObj1[idx] = null
                                top = idx
                            }
                            expandItem(child)
                        } else {
                            frameObj1[idx] = null
                            top = idx
                        }
                    }
                    FRAME_MAP_ITER -> {
                        val iter = frameObj1[idx] as Iterator<Map.Entry<CborDataItem, CborDataItem>>
                        if (iter.hasNext()) {
                            val entry = iter.next()
                            if (!iter.hasNext()) {
                                frameObj1[idx] = null
                                top = idx
                            }
                            pushItem(entry.value)
                            expandItem(entry.key)
                        } else {
                            frameObj1[idx] = null
                            top = idx
                        }
                    }
                    FRAME_MAP_SORTED_ARRAYS -> {
                        val keys = frameObj1[idx] as Array<CborDataItem?>
                        val vals = frameObj2[idx] as Array<CborDataItem?>
                        val entryIdx = frameLong1[idx].toInt()
                        val count = frameLong2[idx].toInt()
                        if (entryIdx < count) {
                            val k = keys[entryIdx]!!
                            val v = vals[entryIdx]!!
                            val nextIdx = entryIdx + 1
                            if (nextIdx < count) {
                                frameLong1[idx] = nextIdx.toLong()
                            } else {
                                frameObj1[idx] = null
                                frameObj2[idx] = null
                                top = idx
                            }
                            pushItem(v)
                            expandItem(k)
                        } else {
                            frameObj1[idx] = null
                            frameObj2[idx] = null
                            top = idx
                        }
                    }
                    FRAME_BYTE_CHUNKS -> {
                        val chunks = frameObj1[idx] as List<CborByteString>
                        var cIdx = frameLong1[idx].toInt()
                        var skipZeros = frameLong2[idx] != 0L
                        var emitted = false
                        while (cIdx < chunks.size) {
                            val chunk = chunks[cIdx++]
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
                            if (skipZeros) {
                                while (sPos < sEnd && seg.get(ValueLayout.JAVA_BYTE, sPos) == 0.toByte()) {
                                    sPos++
                                }
                                if (sPos < sEnd) {
                                    skipZeros = false
                                }
                            }
                            if (sPos < sEnd) {
                                if (cIdx < chunks.size) {
                                    frameLong1[idx] = cIdx.toLong()
                                    frameLong2[idx] = if (skipZeros) 1L else 0L
                                } else {
                                    frameObj1[idx] = null
                                    top = idx
                                }
                                activeSeg = seg
                                segPos = sPos
                                segEnd = sEnd
                                emitted = true
                                break
                            }
                        }
                        if (!emitted) {
                            frameObj1[idx] = null
                            top = idx
                        }
                    }
                    FRAME_SINGLE_TEXT -> {
                        val item = frameObj1[idx] as CborTextString
                        frameObj1[idx] = null
                        top = idx
                        activateSingleTextChunk(item)
                    }
                    FRAME_TEXT_CHUNKS -> {
                        val chunks = frameObj1[idx] as List<CborTextString>
                        var cIdx = frameLong1[idx].toInt()
                        var emitted = false
                        while (cIdx < chunks.size) {
                            val chunk = chunks[cIdx++]
                            val s = chunk.cachedValueOrNull()
                            if (s != null) {
                                if (s.isNotEmpty()) {
                                    if (cIdx < chunks.size) {
                                        frameLong1[idx] = cIdx.toLong()
                                    } else {
                                        frameObj1[idx] = null
                                        top = idx
                                    }
                                    activeStr = s
                                    strIdx = 0
                                    strLen = s.length
                                    emitted = true
                                    break
                                }
                            } else {
                                val seg = requireNotNull(unchunkedTextSegmentOrNull(chunk))
                                val off = unchunkedTextSegmentOffset(chunk, seg)
                                val end = seg.byteSize()
                                if (off < end) {
                                    if (cIdx < chunks.size) {
                                        frameLong1[idx] = cIdx.toLong()
                                    } else {
                                        frameObj1[idx] = null
                                        top = idx
                                    }
                                    activeSeg = seg
                                    segPos = off
                                    segEnd = end
                                    emitted = true
                                    break
                                }
                            }
                        }
                        if (!emitted) {
                            frameObj1[idx] = null
                            top = idx
                        }
                    }
                    FRAME_ITEM -> {
                        val item = frameObj1[idx] as CborDataItem
                        frameObj1[idx] = null
                        top = idx
                        expandItem(item)
                    }
                }
            }
            return true
        }

        private fun activateSingleTextChunk(chunk: CborTextString) {
            val s = chunk.cachedValueOrNull()
            if (s != null) {
                if (s.isNotEmpty()) {
                    activeStr = s
                    strIdx = 0
                    strLen = s.length
                }
            } else {
                val seg = requireNotNull(unchunkedTextSegmentOrNull(chunk))
                val off = unchunkedTextSegmentOffset(chunk, seg)
                val end = seg.byteSize()
                if (off < end) {
                    activeSeg = seg
                    segPos = off
                    segEnd = end
                }
            }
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
                    pushBigEndian8BytesToStack(arg)
                    smallBits = (prefix or 27uL) shl 56
                    smallRem = 1
                }
            }
        }

        private fun pushBigEndian8BytesToStack(bits: ULong) {
            for (shift in 0..56 step 8) {
                pushRawByte(((bits shr shift) and 0xffuL).toInt())
            }
        }

        private fun expandItem(cur: CborDataItem) {
            if (cur.isRawSliceLocked && cur.hasCompleteRawSlice()) {
                expandLockedItem(cur)
                return
            }

            val innerTag = cur.tag
            if (cur is CborByteString && innerTag != null &&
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
                        pushFrame(FRAME_SLICE, bodySeg, null, 0L, bodySeg.byteSize())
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
                    pushFrame(FRAME_SLICE, bodySeg, null, 0L, bodySeg.byteSize())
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
                1 -> pushRawByte(prefix or (arg.toInt() and 0x1f))
                2 -> {
                    pushRawByte(arg.toInt() and 0xff)
                    pushRawByte(prefix or 24)
                }
                3 -> {
                    val v = arg.toInt()
                    pushRawByte(v and 0xff)
                    pushRawByte((v ushr 8) and 0xff)
                    pushRawByte(prefix or 25)
                }
                4 -> {
                    val v = arg.toLong()
                    for (shift in 0..24 step 8) {
                        pushRawByte(((v ushr shift) and 0xffL).toInt())
                    }
                    pushRawByte(prefix or 26)
                }
                else -> {
                    pushBigEndian8BytesToStack(arg)
                    pushRawByte(prefix or 27)
                }
            }
        }

        private fun emitTagChainOutermostFirst(innermostTag: CborTag) {
            val parent = innermostTag.tag
            if (parent == null) {
                setHeaderSmallBytes(6, innermostTag.ulongValue)
                return
            }
            var depth = 0
            var t: CborTag? = innermostTag
            while (t != null) {
                if (depth == tagScratch.size) {
                    tagScratch = tagScratch.copyOf(tagScratch.size shl 1)
                }
                tagScratch[depth++] = t.ulongValue.toLong()
                t = t.tag
            }
            for (i in 0 until depth - 1) {
                pushHeaderOntoStack(6, tagScratch[i].toULong())
            }
            setHeaderSmallBytes(6, tagScratch[depth - 1].toULong())
        }

        private fun pushHeaderOntoStack(
            major: Int,
            arg: ULong,
        ) {
            val prefix = (major shl 5)
            when {
                arg < 24uL -> {
                    pushRawByte(prefix or arg.toInt())
                }
                arg <= 0xffuL -> {
                    pushRawByte(arg.toInt() and 0xff)
                    pushRawByte(prefix or 24)
                }
                arg <= 0xffffuL -> {
                    val v = arg.toInt()
                    pushRawByte(v and 0xff)
                    pushRawByte((v ushr 8) and 0xff)
                    pushRawByte(prefix or 25)
                }
                arg <= 0xffffffffuL -> {
                    val v = arg.toLong()
                    for (shift in 0..24 step 8) {
                        pushRawByte(((v ushr shift) and 0xffL).toInt())
                    }
                    pushRawByte(prefix or 26)
                }
                else -> {
                    pushBigEndian8BytesToStack(arg)
                    pushRawByte(prefix or 27)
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
                pushByteStringPayloadOntoStack(item, skipLeadingZeros = true)
                pushHeaderOntoStack(2, strippedLen.toULong())
                emitTagChainOutermostFirst(innerTag)
            }
        }

        private fun pushBodyFramesOntoStack(cur: CborDataItem) {
            when (cur) {
                is CborInteger -> pushHeaderOntoStack(cur.majorType.value, cur.ulongValue)
                is CborSimpleValue, is CborFloat -> {
                    extractOtherToken(cur, mode) { init, bits ->
                        when (init) {
                            in 0xe0..0xf7 -> pushRawByte(init)
                            0xf8 -> {
                                pushRawByte(bits.toInt() and 0xff)
                                pushRawByte(0xf8)
                            }
                            0xf9 -> {
                                val v = bits.toInt()
                                pushRawByte(v and 0xff)
                                pushRawByte((v ushr 8) and 0xff)
                                pushRawByte(0xf9)
                            }
                            0xfa -> {
                                val v = bits.toLong()
                                for (shift in 0..24 step 8) {
                                    pushRawByte(((v ushr shift) and 0xffL).toInt())
                                }
                                pushRawByte(0xfa)
                            }
                            else -> {
                                pushBigEndian8BytesToStack(bits)
                                pushRawByte(0xfb)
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
                    cur.ensureMaterializedForRead()
                    val arr = cur.rawArrayOrNull()
                    if (arr != null) {
                        if (indefinite) {
                            pushRawByte(0xff)
                            if (arr.isNotEmpty()) pushFrame(FRAME_ARRAY_ARRAY, arr, null, 0L, 0L)
                            pushRawByte(0x9f)
                        } else {
                            if (arr.isNotEmpty()) pushFrame(FRAME_ARRAY_ARRAY, arr, null, 0L, 0L)
                            pushHeaderOntoStack(4, arr.size.toULong())
                        }
                    } else {
                        val elems = cur.rawListOrNull()!!
                        if (indefinite) {
                            pushRawByte(0xff)
                            if (elems.isNotEmpty()) pushFrame(FRAME_ARRAY_LIST, elems, null, 0L, 0L)
                            pushRawByte(0x9f)
                        } else {
                            if (elems.isNotEmpty()) pushFrame(FRAME_ARRAY_LIST, elems, null, 0L, 0L)
                            pushHeaderOntoStack(4, elems.size.toULong())
                        }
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
                    extractOtherToken(cur, mode) { init, bits ->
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
                    cur.ensureMaterializedForRead()
                    val arr = cur.rawArrayOrNull()
                    if (arr != null) {
                        if (indefinite) {
                            pushRawByte(0xff)
                            if (arr.isNotEmpty()) pushFrame(FRAME_ARRAY_ARRAY, arr, null, 0L, 0L)
                            smallBits = 0x9fuL shl 56
                            smallRem = 1
                        } else {
                            if (arr.isNotEmpty()) pushFrame(FRAME_ARRAY_ARRAY, arr, null, 0L, 0L)
                            setHeaderSmallBytes(4, arr.size.toULong())
                        }
                    } else {
                        val elems = cur.rawListOrNull()!!
                        if (indefinite) {
                            pushRawByte(0xff)
                            if (elems.isNotEmpty()) pushFrame(FRAME_ARRAY_LIST, elems, null, 0L, 0L)
                            smallBits = 0x9fuL shl 56
                            smallRem = 1
                        } else {
                            if (elems.isNotEmpty()) pushFrame(FRAME_ARRAY_LIST, elems, null, 0L, 0L)
                            setHeaderSmallBytes(4, elems.size.toULong())
                        }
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
                    pushFrame(FRAME_SLICE, seg, null, sPos, sEnd)
                }
            } else {
                val chunks = item.previewChunks()
                if (chunks.isNotEmpty()) {
                    pushFrame(FRAME_BYTE_CHUNKS, chunks, null, 0L, if (skipLeadingZeros) 1L else 0L)
                }
            }
        }

        private fun pushTextStringPayloadOntoStack(item: CborTextString) {
            if (!item.chunked) {
                pushFrame(FRAME_SINGLE_TEXT, item, null, 0L, 0L)
            } else {
                val chunks = item.previewChunks()
                if (chunks.isNotEmpty()) {
                    pushFrame(FRAME_TEXT_CHUNKS, chunks, null, 0L, 0L)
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
                    pushItem(v)
                    pushItem(k)
                    return 1
                }
                val keys = arrayOfNulls<CborDataItem>(count)
                val vals = arrayOfNulls<CborDataItem>(count)
                for (i in 0 until count) {
                    keys[i] = rawPairs[i].first
                    vals[i] = rawPairs[i].second
                }
                if (!cur.preserveEntryOrder) {
                    val cmp = Comparator<CborDataItem> { a, b -> compare(a, b, sortOrder, comparatorName, mode != CanonicalMode.NONE) }
                    sortAndRejectDuplicates(
                        keys = keys,
                        values = vals,
                        count = count,
                        comparator = cmp,
                        duplicateMessagePrefix = "Duplicate canonical map key produced during deterministic normalization",
                    )
                }
                pushFrame(FRAME_MAP_SORTED_ARRAYS, keys, vals, 0L, count.toLong())
                return count
            }

            cur.ensureMaterializedForRead()
            val backing = cur.mapStorageOrNull()
            if (backing is CanonicalMap && isCleanNestedCanonicalMap(cur, backing, sortOrder)) {
                val count = backing.ensureCleanSnapshot()
                if (count == 0) return 0
                val ks = backing.cleanSnapshotKeysOrNull()!!
                val vs = backing.cleanSnapshotValuesOrNull()!!
                pushFrame(FRAME_MAP_SORTED_ARRAYS, ks, vs, 0L, count.toLong())
                return count
            }

            val flat = if (backing == null) cur.flatKvsOrNull() else null
            if (flat != null) {
                val count = flat.size ushr 1
                if (count == 0) return 0
                if (count == 1) {
                    pushItem(flat[1])
                    pushItem(flat[0])
                    return 1
                }
                val keys = arrayOfNulls<CborDataItem>(count)
                val vals = arrayOfNulls<CborDataItem>(count)
                for (i in 0 until count) {
                    val base = i shl 1
                    keys[i] = flat[base]
                    vals[i] = flat[base + 1]
                }
                if (!cur.preserveEntryOrder) {
                    val cmp = Comparator<CborDataItem> { a, b -> compare(a, b, sortOrder, comparatorName, mode != CanonicalMode.NONE) }
                    sortAndRejectDuplicates(
                        keys = keys,
                        values = vals,
                        count = count,
                        comparator = cmp,
                        duplicateMessagePrefix = "Duplicate canonical map key produced during deterministic normalization",
                    )
                }
                pushFrame(FRAME_MAP_SORTED_ARRAYS, keys, vals, 0L, count.toLong())
                return count
            }

            val entries = backing!!
            val count = entries.size
            if (count == 0) return 0
            if (count == 1 || cur.preserveEntryOrder) {
                pushFrame(FRAME_MAP_ITER, entries.entries.iterator(), null, 0L, 0L)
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
            val cmp = Comparator<CborDataItem> { a, b -> compare(a, b, sortOrder, comparatorName, mode != CanonicalMode.NONE) }
            sortAndRejectDuplicates(
                keys = keys,
                values = vals,
                count = count,
                comparator = cmp,
                duplicateMessagePrefix = "Duplicate canonical map key produced during deterministic normalization",
            )
            pushFrame(FRAME_MAP_SORTED_ARRAYS, keys, vals, 0L, count.toLong())
            return count
        }
    }

    private fun compareStreamingCanonicalBytes(
        scratch: Tier2Scratch,
        o1: CborDataItem,
        o2: CborDataItem,
        sortOrder: CanonicalSortOrder,
        mode: CanonicalMode,
        comparatorName: String,
    ): Int {
        val c1 = scratch.cursor1
        val c2 = scratch.cursor2
        c1.initForRoot(o1, sortOrder, mode, comparatorName)
        c2.initForRoot(o2, sortOrder, mode, comparatorName)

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

    // --- O(1) Pre-Sorted CanonicalMap Encoder Fast Path & Nested Map Check ---

    @JvmSynthetic
    internal fun canStreamCanonicalMapDirectly(
        map: CborMap,
        entries: Map<CborDataItem, CborDataItem>?,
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
        return entries.isCleanForPreSortedEncoding(expectedOrder, disallowNaN = config.canonicalizeNaN)
    }

    private fun isCleanNestedCanonicalMap(
        map: CborMap,
        entries: Map<CborDataItem, CborDataItem>?,
        sortOrder: CanonicalSortOrder,
    ): Boolean {
        if (map.internalEntryPairs() != null) return false
        return entries is CanonicalMap && entries.isCleanForSortOrder(sortOrder)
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
