package kotlinx.cbor.model

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import java.lang.foreign.MemorySegment

/** [tag] is the enclosing tag; encoding therefore visits it first. */
class CborTag(
    value: ULong? = null,
    tag: CborTag? = null,
    cbor: MemorySegment? = null,
) : CborDiscreteNumber(value, CborMajorType.TAG, tag, cbor) {
    private fun ownEncodedSize(): ULong =
        cbor?.byteSize()?.toULong() ?: when (additionalInfo) {
            AdditionalInfo.DIRECT -> 1uL
            AdditionalInfo.ONE_BYTE -> 2uL
            AdditionalInfo.TWO_BYTES -> 3uL
            AdditionalInfo.FOUR_BYTES -> 5uL
            else -> 9uL
        }

    override fun encodedSize(): ULong {
        var length = 0uL
        var current: CborTag? = this
        while (current != null) {
            length += current.ownEncodedSize()
            current = current.tag
        }
        return length
    }

    override suspend fun encodeCbor(buffer: LongByteBuffer?): LongByteBuffer {
        val buf = buffer ?: LongByteBuffer.allocate(encodedSize().toLong())
        val tags = ArrayList<CborTag>()
        var current: CborTag? = this
        while (current != null) {
            tags.add(current)
            current = current.tag
        }
        for (i in tags.lastIndex downTo 0) {
            val item = tags[i]
            val encoded = item.cbor
            if (encoded != null) {
                buf.put(encoded.asLongByteBuffer())
            } else {
                val value = item.ulongValue
                when (item.additionalInfo) {
                    AdditionalInfo.DIRECT -> buf.put((0xc0 or value.toInt()).toByte())
                    AdditionalInfo.ONE_BYTE -> {
                        buf.put(0xd8.toByte())
                        buf.put(value.toByte())
                    }
                    AdditionalInfo.TWO_BYTES -> {
                        buf.put(0xd9.toByte())
                        buf.putShort(value.toShort())
                    }
                    AdditionalInfo.FOUR_BYTES -> {
                        buf.put(0xda.toByte())
                        buf.putInt(value.toInt())
                    }
                    else -> {
                        buf.put(0xdb.toByte())
                        buf.putLong(value.toLong())
                    }
                }
            }
        }
        return buf.flip()
    }

    override fun toString(): String = "CborTag(value=$ulongValue, tag=$tag)"
}
