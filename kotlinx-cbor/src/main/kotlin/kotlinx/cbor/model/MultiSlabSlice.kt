package kotlinx.cbor.model

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout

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
        is MemorySegment, is MultiSlabSlice -> rawSlice
        else -> null
    }
