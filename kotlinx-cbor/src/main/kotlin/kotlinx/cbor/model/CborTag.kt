package kotlinx.cbor.model

import kotlinx.cbor.CborException
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import java.lang.foreign.MemorySegment

/** [tag] is the enclosing tag; encoding therefore visits it first. */
class CborTag : CborDiscreteNumber {
    internal constructor(
        value: ULong? = null,
        tag: CborTag? = null,
        cbor: MemorySegment?,
    ) : super(value, CborMajorType.TAG, tag, cbor)

    internal constructor(
        trusted: TrustedSlice,
        ulongValue: ULong,
        tag: CborTag?,
        cbor: MemorySegment,
    ) : super(trusted, ulongValue, CborMajorType.TAG, tag, cbor)

    constructor(
        value: ULong?,
        tag: CborTag? = null,
    ) : super(requireNotNull(value) { "value must be non-null" }, CborMajorType.TAG, tag)

    @JvmOverloads
    constructor(
        value: Long,
        tag: CborTag? = null,
    ) : super(value.toULong(), CborMajorType.TAG, tag)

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

    companion object {
        const val STANDARD_DATE_TIME: Long = 0L
        const val EPOCH_DATE_TIME: Long = 1L
        const val UNSIGNED_BIGNUM: Long = 2L
        const val NEGATIVE_BIGNUM: Long = 3L
        const val DECIMAL_FRACTION: Long = 4L
        const val BIGFLOAT: Long = 5L
        const val ENCODED_CBOR: Long = 24L
        const val RATIONAL: Long = 30L
        const val URI: Long = 32L
        const val FINITE_SET: Long = 258L
        const val EXPLICIT_MAP: Long = 259L
        const val SELF_DESCRIBED_CBOR: Long = 55799L

        @JvmStatic
        fun outermostTag(item: CborDataItem): Long? = CborTags.outermostTag(item)

        @JvmStatic
        fun innermostTag(item: CborDataItem): Long? = CborTags.innermostTag(item)

        @JvmStatic
        fun allTags(item: CborDataItem): List<Long> = CborTags.allTags(item)

        @JvmStatic
        fun hasTag(
            item: CborDataItem,
            tagValue: Long,
        ): Boolean = CborTags.hasTag(item, tagValue)

        @JvmStatic
        fun hasOutermostTag(
            item: CborDataItem,
            tagValue: Long,
        ): Boolean = CborTags.hasOutermostTag(item, tagValue)

        @JvmStatic
        fun untag(item: CborDataItem): CborDataItem = CborTags.untag(item)

        @JvmStatic
        fun untag(
            item: CborDataItem,
            tagValue: Long,
        ): CborDataItem = CborTags.untag(item, tagValue)

        @JvmStatic
        fun untagAll(item: CborDataItem): CborDataItem = CborTags.untagAll(item)

        @JvmStatic
        fun untagAll(
            item: CborDataItem,
            tagValue: Long,
        ): CborDataItem = CborTags.untagAll(item, tagValue)
    }
}
