package kotlinx.cbor.model

import kotlinx.cbor.CborException
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import java.lang.foreign.MemorySegment

/** [tag] is the enclosing tag; encoding therefore visits it first. */
class CborTag internal constructor(
    value: ULong? = null,
    tag: CborTag? = null,
    cbor: MemorySegment?,
) : CborDiscreteNumber(value, CborMajorType.TAG, tag, cbor) {
    constructor(
        value: ULong?,
        tag: CborTag? = null,
    ) : this(requireNotNull(value) { "value must be non-null" }, tag, null)

    @JvmOverloads
    constructor(
        value: Long,
        tag: CborTag? = null,
    ) : this(value.toULong(), tag, null)

    private fun ownEncodedSize(): ULong =
        cbor?.byteSize()?.toULong()
            ?: additionalInfo.headerSize(
                onIndefinite = { throw CborException("Indefinite length not supported for CborTag") }
            )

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
                item.writeDefiniteHeader(buf, item.ulongValue)
            }
        }
        return buf.flip()
    }

    override fun toString(): String = "CborTag(value=$ulongValue, tag=$tag)"
}
