@file:JvmName("SegmentReadOps")

package technology.westberg.kotlinx.cbor.ktx

import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.ByteOrder

private val SHORT_BE_UNALIGNED: ValueLayout.OfShort =
    ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN)
private val INT_BE_UNALIGNED: ValueLayout.OfInt =
    ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN)
private val LONG_BE_UNALIGNED: ValueLayout.OfLong =
    ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN)

@JvmSynthetic
internal fun MemorySegment.readByte(readPos: Long): Byte = get(ValueLayout.JAVA_BYTE, readPos)

@JvmSynthetic
internal fun MemorySegment.readShort(readPos: Long): ULong = get(SHORT_BE_UNALIGNED, readPos).toUShort().toULong()

@JvmSynthetic
internal fun MemorySegment.readInt(readPos: Long): ULong = get(INT_BE_UNALIGNED, readPos).toUInt().toULong()

@JvmSynthetic
internal fun MemorySegment.readLong(readPos: Long): ULong = get(LONG_BE_UNALIGNED, readPos).toULong()
