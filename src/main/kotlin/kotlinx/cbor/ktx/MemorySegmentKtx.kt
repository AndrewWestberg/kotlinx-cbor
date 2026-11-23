package kotlinx.cbor.ktx

import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout

internal fun MemorySegment.readByte(readPos: Long): Byte = get(ValueLayout.OfByte.JAVA_BYTE, readPos)

internal fun MemorySegment.readShort(readPos: Long): ULong {
    val byte1 = get(ValueLayout.OfByte.JAVA_BYTE, readPos).toUByte().toULong()
    val byte2 = get(ValueLayout.OfByte.JAVA_BYTE, readPos + 1).toUByte().toULong()
    return (byte1 shl 8) or byte2
}

internal fun MemorySegment.readInt(readPos: Long): ULong {
    val byte1 = get(ValueLayout.OfByte.JAVA_BYTE, readPos).toUByte().toULong()
    val byte2 = get(ValueLayout.OfByte.JAVA_BYTE, readPos + 1).toUByte().toULong()
    val byte3 = get(ValueLayout.OfByte.JAVA_BYTE, readPos + 2).toUByte().toULong()
    val byte4 = get(ValueLayout.OfByte.JAVA_BYTE, readPos + 3).toUByte().toULong()
    return (byte1 shl 24) or (byte2 shl 16) or (byte3 shl 8) or byte4
}

internal fun MemorySegment.readLong(readPos: Long): ULong {
    val byte1 = get(ValueLayout.OfByte.JAVA_BYTE, readPos).toUByte().toULong()
    val byte2 = get(ValueLayout.OfByte.JAVA_BYTE, readPos + 1).toUByte().toULong()
    val byte3 = get(ValueLayout.OfByte.JAVA_BYTE, readPos + 2).toUByte().toULong()
    val byte4 = get(ValueLayout.OfByte.JAVA_BYTE, readPos + 3).toUByte().toULong()
    val byte5 = get(ValueLayout.OfByte.JAVA_BYTE, readPos + 4).toUByte().toULong()
    val byte6 = get(ValueLayout.OfByte.JAVA_BYTE, readPos + 5).toUByte().toULong()
    val byte7 = get(ValueLayout.OfByte.JAVA_BYTE, readPos + 6).toUByte().toULong()
    val byte8 = get(ValueLayout.OfByte.JAVA_BYTE, readPos + 7).toUByte().toULong()
    return (byte1 shl 56) or (byte2 shl 48) or (byte3 shl 40) or (byte4 shl 32) or (byte5 shl 24) or (byte6 shl 16) or (byte7 shl 8) or byte8
}
