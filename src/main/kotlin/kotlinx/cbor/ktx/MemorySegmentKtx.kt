package kotlinx.cbor.ktx

import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout

internal fun MemorySegment.readByte(readPos: Long): Byte = get(ValueLayout.OfByte.JAVA_BYTE, readPos)

internal fun MemorySegment.readShort(readPos: Long): Short = get(ValueLayout.OfShort.JAVA_SHORT, readPos)

internal fun MemorySegment.readInt(readPos: Long): Int = get(ValueLayout.OfInt.JAVA_INT, readPos)

internal fun MemorySegment.readLong(readPos: Long): Long = get(ValueLayout.OfLong.JAVA_LONG, readPos)
