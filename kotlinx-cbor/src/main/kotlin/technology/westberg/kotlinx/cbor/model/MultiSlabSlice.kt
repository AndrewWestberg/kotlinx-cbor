package technology.westberg.kotlinx.cbor.model

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.ByteOrder

private val WIRE_SHORT_BE: ValueLayout.OfShort = ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN)
private val WIRE_INT_BE: ValueLayout.OfInt = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN)
private val WIRE_LONG_BE: ValueLayout.OfLong = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN)

/**
 * Internal descriptor for a parsed CBOR wire slice that spans multiple fixed-size slabs.
 *
 * Keeps `encodedSize()` and header-width checks `O(1)` without copying, and lazily coalesces into a
 * contiguous [MemorySegment] (heap [ByteArray] up to ~2 GiB, auto-managed off-heap [Arena] above 2 GiB)
 * only when a caller inspects raw wire bytes.
 */
internal class MultiSlabSlice private constructor(
    rawSegments: Any,
    @get:JvmSynthetic val byteLength: Long,
    @get:JvmSynthetic val firstByte: Byte,
) {
    @Suppress("UNCHECKED_CAST")
    @get:JvmSynthetic
    val segments: Array<MemorySegment> = rawSegments as Array<MemorySegment>

    @JvmSynthetic
    fun coalesce(): MemorySegment {
        if (byteLength <= MAX_HEAP_SLICE_BYTES) {
            val len = byteLength.toInt()
            val out = ByteArray(len)
            var dstOff = 0
            for (seg in segments) {
                val n = seg.byteSize().toInt()
                if (n > 0) {
                    MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, 0L, out, dstOff, n)
                    dstOff += n
                }
            }
            return MemorySegment.ofArray(out)
        }
        val native = Arena.ofAuto().allocate(byteLength)
        var dstOff = 0L
        for (seg in segments) {
            val n = seg.byteSize()
            if (n > 0L) {
                MemorySegment.copy(seg, 0L, native, dstOff, n)
                dstOff += n
            }
        }
        return native
    }

    companion object {
        private const val MAX_HEAP_SLICE_BYTES: Long = (Int.MAX_VALUE - 8).toLong()

        @JvmSynthetic
        operator fun invoke(
            segments: Array<MemorySegment>,
            byteLength: Long,
            firstByte: Byte,
        ): MultiSlabSlice = MultiSlabSlice(segments, byteLength, firstByte)
    }
}

@JvmSynthetic
internal fun sanitizeRawWire(rawSlice: Any?): Any? =
    when (rawSlice) {
        is ByteArray, is MemorySegment, is MultiSlabSlice -> rawSlice
        else -> null
    }

@JvmSynthetic
internal fun wireWidthCodeFromLen(len: Int): Int =
    when (len) {
        1 -> 1
        2 -> 2
        3 -> 3
        5 -> 4
        9 -> 5
        else -> 0
    }

@JvmSynthetic
internal fun wireWidthCodeFromRawSlice(rawSlice: Any?): Int =
    when (rawSlice) {
        is MemorySegment -> wireWidthCodeFromLen(rawSlice.byteSize().toInt())
        is MultiSlabSlice -> wireWidthCodeFromLen(rawSlice.byteLength.toInt())
        else -> 0
    }

@JvmSynthetic
internal fun wireLenFromWidthCode(code: Int): Int =
    when (code) {
        1 -> 1
        2 -> 2
        3 -> 3
        4 -> 5
        5 -> 9
        else -> 0
    }

@JvmSynthetic
internal fun wireHeaderFirstByte(
    major: Int,
    argument: ULong,
    widthCode: Int,
): Byte {
    val majorBits = major shl 5
    return when (widthCode) {
        1 -> (majorBits or (argument.toInt() and 0x1f)).toByte()
        2 -> (majorBits or 24).toByte()
        3 -> (majorBits or 25).toByte()
        4 -> (majorBits or 26).toByte()
        5 -> (majorBits or 27).toByte()
        else -> 0
    }
}

@JvmSynthetic
internal fun writeHeaderByWidthCodeToByteArray(
    major: Int,
    argument: ULong,
    widthCode: Int,
    dst: ByteArray,
    pos: Int,
): Int {
    val majorBits = major shl 5
    return when (widthCode) {
        1 -> {
            dst[pos] = (majorBits or (argument.toInt() and 0x1f)).toByte()
            pos + 1
        }
        2 -> {
            dst[pos] = (majorBits or 24).toByte()
            dst[pos + 1] = argument.toByte()
            pos + 2
        }
        3 -> {
            val v = argument.toInt()
            dst[pos] = (majorBits or 25).toByte()
            dst[pos + 1] = (v ushr 8).toByte()
            dst[pos + 2] = v.toByte()
            pos + 3
        }
        4 -> {
            val v = argument.toInt()
            dst[pos] = (majorBits or 26).toByte()
            dst[pos + 1] = (v ushr 24).toByte()
            dst[pos + 2] = (v ushr 16).toByte()
            dst[pos + 3] = (v ushr 8).toByte()
            dst[pos + 4] = v.toByte()
            pos + 5
        }
        5 -> {
            val v = argument.toLong()
            dst[pos] = (majorBits or 27).toByte()
            dst[pos + 1] = (v ushr 56).toByte()
            dst[pos + 2] = (v ushr 48).toByte()
            dst[pos + 3] = (v ushr 40).toByte()
            dst[pos + 4] = (v ushr 32).toByte()
            dst[pos + 5] = (v ushr 24).toByte()
            dst[pos + 6] = (v ushr 16).toByte()
            dst[pos + 7] = (v ushr 8).toByte()
            dst[pos + 8] = v.toByte()
            pos + 9
        }
        else -> pos
    }
}

@JvmSynthetic
internal fun writeHeaderByWidthCodeToSegment(
    major: Int,
    argument: ULong,
    widthCode: Int,
    dst: MemorySegment,
    pos: Long,
): Long {
    val majorBits = major shl 5
    return when (widthCode) {
        1 -> {
            dst.set(ValueLayout.JAVA_BYTE, pos, (majorBits or (argument.toInt() and 0x1f)).toByte())
            pos + 1L
        }
        2 -> {
            dst.set(ValueLayout.JAVA_BYTE, pos, (majorBits or 24).toByte())
            dst.set(ValueLayout.JAVA_BYTE, pos + 1L, argument.toByte())
            pos + 2L
        }
        3 -> {
            dst.set(ValueLayout.JAVA_BYTE, pos, (majorBits or 25).toByte())
            dst.set(WIRE_SHORT_BE, pos + 1L, argument.toShort())
            pos + 3L
        }
        4 -> {
            dst.set(ValueLayout.JAVA_BYTE, pos, (majorBits or 26).toByte())
            dst.set(WIRE_INT_BE, pos + 1L, argument.toInt())
            pos + 5L
        }
        5 -> {
            dst.set(ValueLayout.JAVA_BYTE, pos, (majorBits or 27).toByte())
            dst.set(WIRE_LONG_BE, pos + 1L, argument.toLong())
            pos + 9L
        }
        else -> pos
    }
}

@JvmSynthetic
internal fun synthesizeHeaderSegment(
    major: Int,
    argument: ULong,
    widthCode: Int,
): MemorySegment {
    val len = wireLenFromWidthCode(widthCode)
    val bytes = ByteArray(len)
    writeHeaderByWidthCodeToByteArray(major, argument, widthCode, bytes, 0)
    return MemorySegment.ofArray(bytes)
}

@JvmSynthetic
internal fun compactWireByteSizeOrNull(
    rawWire: Any?,
    wireLength: Int,
): Long? =
    when (rawWire) {
        null -> null
        is ByteArray -> wireLength.toLong()
        is MemorySegment -> if (wireLength >= 0) wireLength.toLong() else rawWire.byteSize()
        is MultiSlabSlice -> rawWire.byteLength
        else -> null
    }

@JvmSynthetic
internal fun compactWireFirstByteOrNull(
    rawWire: Any?,
    wireOffset: Int,
    wireLength: Int,
): Byte? =
    when (rawWire) {
        null -> null
        is ByteArray -> if (wireLength > 0) rawWire[wireOffset] else null
        is MemorySegment -> {
            val len = if (wireLength >= 0) wireLength.toLong() else rawWire.byteSize()
            if (len > 0L) rawWire.get(ValueLayout.JAVA_BYTE, wireOffset.toLong()) else null
        }
        is MultiSlabSlice -> if (rawWire.byteLength > 0L) rawWire.firstByte else null
        else -> null
    }

@JvmSynthetic
internal fun compactWireToSegment(
    rawWire: Any?,
    wireOffset: Int,
    wireLength: Int,
): MemorySegment? =
    when (rawWire) {
        null -> null
        is ByteArray -> {
            val seg = MemorySegment.ofArray(rawWire)
            if (wireOffset == 0 && wireLength == rawWire.size) seg else seg.asSlice(wireOffset.toLong(), wireLength.toLong())
        }
        is MemorySegment -> {
            if (wireLength >= 0) {
                if (wireOffset == 0 && wireLength.toLong() == rawWire.byteSize()) {
                    rawWire
                } else {
                    rawWire.asSlice(wireOffset.toLong(), wireLength.toLong())
                }
            } else {
                rawWire
            }
        }
        is MultiSlabSlice -> rawWire.coalesce()
        else -> null
    }

@JvmSynthetic
internal fun writeCompactWireToByteArray(
    rawWire: Any?,
    wireOffset: Int,
    wireLength: Int,
    dst: ByteArray,
    startPos: Int,
): Int =
    when (rawWire) {
        is ByteArray -> {
            if (wireLength > 0) {
                System.arraycopy(rawWire, wireOffset, dst, startPos, wireLength)
            }
            startPos + wireLength
        }
        is MemorySegment -> {
            val len = if (wireLength >= 0) wireLength else rawWire.byteSize().toInt()
            if (len > 0) {
                MemorySegment.copy(rawWire, ValueLayout.JAVA_BYTE, wireOffset.toLong(), dst, startPos, len)
            }
            startPos + len
        }
        is MultiSlabSlice -> {
            var pos = startPos
            for (seg in rawWire.segments) {
                val len = seg.byteSize().toInt()
                if (len > 0) {
                    MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, 0L, dst, pos, len)
                    pos += len
                }
            }
            pos
        }
        else -> startPos
    }

@JvmSynthetic
internal fun writeCompactWireToSegment(
    rawWire: Any?,
    wireOffset: Int,
    wireLength: Int,
    dst: MemorySegment,
    startPos: Long,
): Long =
    when (rawWire) {
        is ByteArray -> {
            if (wireLength > 0) {
                MemorySegment.copy(rawWire, wireOffset, dst, ValueLayout.JAVA_BYTE, startPos, wireLength)
            }
            startPos + wireLength.toLong()
        }
        is MemorySegment -> {
            val len = if (wireLength >= 0) wireLength.toLong() else rawWire.byteSize()
            if (len > 0L) {
                MemorySegment.copy(rawWire, wireOffset.toLong(), dst, startPos, len)
            }
            startPos + len
        }
        is MultiSlabSlice -> {
            var pos = startPos
            for (seg in rawWire.segments) {
                val len = seg.byteSize()
                if (len > 0L) {
                    MemorySegment.copy(seg, 0L, dst, pos, len)
                    pos += len
                }
            }
            pos
        }
        else -> startPos
    }
