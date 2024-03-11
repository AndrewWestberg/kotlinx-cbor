package kotlinx.cbor.ktx

import io.github.oshai.kotlinlogging.KotlinLogging
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout

private val log by lazy { KotlinLogging.logger { } }

internal fun MemorySegment.readByte(readPos: Long): UByte = get(ValueLayout.OfByte.JAVA_BYTE, readPos).toUByte()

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
    val byte1 = get(ValueLayout.OfByte.JAVA_BYTE, readPos).toULong()
    val byte2 = get(ValueLayout.OfByte.JAVA_BYTE, readPos + 1).toUByte().toULong()
    val byte3 = get(ValueLayout.OfByte.JAVA_BYTE, readPos + 2).toUByte().toULong()
    val byte4 = get(ValueLayout.OfByte.JAVA_BYTE, readPos + 3).toUByte().toULong()
    val byte5 = get(ValueLayout.OfByte.JAVA_BYTE, readPos + 4).toUByte().toULong()
    val byte6 = get(ValueLayout.OfByte.JAVA_BYTE, readPos + 5).toUByte().toULong()
    val byte7 = get(ValueLayout.OfByte.JAVA_BYTE, readPos + 6).toUByte().toULong()
    val byte8 = get(ValueLayout.OfByte.JAVA_BYTE, readPos + 7).toUByte().toULong()
    return (byte1 shl 56) or (byte2 shl 48) or (byte3 shl 40) or (byte4 shl 32) or (byte5 shl 24) or (byte6 shl 16) or (byte7 shl 8) or byte8
}

internal fun MemorySegment.writeByte(
    writePos: Long,
    value: Byte
) {
    set(ValueLayout.OfByte.JAVA_BYTE, writePos, value)
}

internal fun MemorySegment.writeShort(
    writePos: Long,
    value: ULong
) {
    set(ValueLayout.OfByte.JAVA_BYTE, writePos, ((value shr 8) and 0xffuL).toByte())
    set(ValueLayout.OfByte.JAVA_BYTE, writePos + 1, (value and 0xffuL).toByte())
}

internal fun MemorySegment.writeInt(
    writePos: Long,
    value: ULong
) {
    set(ValueLayout.OfByte.JAVA_BYTE, writePos, ((value shr 24) and 0xffuL).toByte())
    set(ValueLayout.OfByte.JAVA_BYTE, writePos + 1, ((value shr 16) and 0xffuL).toByte())
    set(ValueLayout.OfByte.JAVA_BYTE, writePos + 2, ((value shr 8) and 0xffuL).toByte())
    set(ValueLayout.OfByte.JAVA_BYTE, writePos + 3, (value and 0xffuL).toByte())
}

internal fun MemorySegment.writeLong(
    writePos: Long,
    value: ULong
) {
    set(ValueLayout.OfByte.JAVA_BYTE, writePos, ((value shr 56) and 0xffuL).toByte())
    set(ValueLayout.OfByte.JAVA_BYTE, writePos + 1, ((value shr 48) and 0xffuL).toByte())
    set(ValueLayout.OfByte.JAVA_BYTE, writePos + 2, ((value shr 40) and 0xffuL).toByte())
    set(ValueLayout.OfByte.JAVA_BYTE, writePos + 3, ((value shr 32) and 0xffuL).toByte())
    set(ValueLayout.OfByte.JAVA_BYTE, writePos + 4, ((value shr 24) and 0xffuL).toByte())
    set(ValueLayout.OfByte.JAVA_BYTE, writePos + 5, ((value shr 16) and 0xffuL).toByte())
    set(ValueLayout.OfByte.JAVA_BYTE, writePos + 6, ((value shr 8) and 0xffuL).toByte())
    set(ValueLayout.OfByte.JAVA_BYTE, writePos + 7, (value and 0xffuL).toByte())
}
