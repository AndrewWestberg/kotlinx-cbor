package kotlinx.cbor.model

import kotlinx.cbor.CborException
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import kotlinx.cbor.ktx.readByte
import java.lang.foreign.MemorySegment

/**
 * Represents an RFC 8949 major-type-6 semantic tag wrapper attached to a [CborDataItem].
 *
 * `CborTag` stands outside [CborDataItem] so bare tags cannot be added directly to containers.
 * [tag] points outward to any enclosing tag; encoding therefore visits outermost tags first.
 */
class CborTag private constructor(
    value: ULong?,
    val tag: CborTag?,
    @get:JvmSynthetic
    internal val cbor: MemorySegment?,
    trustedSlice: Boolean,
) {
    internal constructor(
        value: ULong? = null,
        tag: CborTag? = null,
        cbor: MemorySegment?,
    ) : this(value, tag, cbor, trustedSlice = false)

    internal constructor(
        trusted: TrustedSlice,
        ulongValue: ULong,
        tag: CborTag?,
        cbor: MemorySegment,
    ) : this(ulongValue, tag, cbor, trustedSlice = trusted === TrustedSlice)

    @JvmOverloads
    constructor(
        value: Long,
        tag: CborTag? = null,
    ) : this(value.toULong(), tag, null, trustedSlice = true)

    @JvmOverloads
    constructor(
        value: Int,
        tag: CborTag? = null,
    ) : this(value.toLong().toULong(), tag, null, trustedSlice = true)

    /** Unsigned 64-bit CBOR tag number (`0..2^64-1`). */
    val ulongValue: ULong = if (trustedSlice) value!! else decodeOrValidateTag(value, cbor)

    internal val additionalInfo: AdditionalInfo
        get() = AdditionalInfo.ofLength(ulongValue)

    private fun decodeOrValidateTag(
        explicitValue: ULong?,
        slice: MemorySegment?,
    ): ULong {
        if (slice != null) {
            val decoded = validateDiscreteNumberSlice(slice, CborMajorType.TAG, "CborTag")
            if (explicitValue != null && explicitValue != decoded) {
                val initial = slice.readByte(0L).toInt() and 0xff
                throw CborException(
                    "CborTag value ($explicitValue) does not match CBOR slice value ($decoded)",
                    offset = 0L,
                    offendingByte = initial,
                )
            }
            return explicitValue ?: decoded
        }
        return explicitValue ?: throw CborException("No CBOR slice provided for CborTag")
    }

    private fun ownEncodedSize(): ULong =
        cbor?.byteSize()?.toULong()
            ?: additionalInfo.headerSize(
                onIndefinite = { throw CborException("Indefinite length not supported for CborTag") },
            )

    fun encodedSize(): ULong {
        var length = 0uL
        var current: CborTag? = this
        while (current != null) {
            length += current.ownEncodedSize()
            current = current.tag
        }
        return length
    }

    suspend fun encodeCbor(buffer: LongByteBuffer? = null): LongByteBuffer {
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
                writeTagDefiniteHeader(buf, item.ulongValue, item.additionalInfo)
            }
        }
        return buf.flip()
    }

    private fun writeTagDefiniteHeader(
        buf: LongByteBuffer,
        argument: ULong,
        info: AdditionalInfo,
    ) {
        val majorBits = CborMajorType.TAG.value shl 5
        when (info) {
            AdditionalInfo.DIRECT -> buf.put((majorBits or (argument.toInt() and 0x1f)).toByte())
            AdditionalInfo.ONE_BYTE -> {
                buf.put((majorBits or AdditionalInfo.ONE_BYTE.value).toByte())
                buf.put(argument.toByte())
            }
            AdditionalInfo.TWO_BYTES -> {
                buf.put((majorBits or AdditionalInfo.TWO_BYTES.value).toByte())
                buf.putShort(argument.toShort())
            }
            AdditionalInfo.FOUR_BYTES -> {
                buf.put((majorBits or AdditionalInfo.FOUR_BYTES.value).toByte())
                buf.putInt(argument.toInt())
            }
            AdditionalInfo.EIGHT_BYTES -> {
                buf.put((majorBits or AdditionalInfo.EIGHT_BYTES.value).toByte())
                buf.putLong(argument.toLong())
            }
            AdditionalInfo.INDEFINITE,
            AdditionalInfo.RESERVED,
            -> throw CborException("Invalid additional info for CborTag")
        }
    }

    /**
     * Formats this tag chain in RFC 8949 Section 8 diagnostic notation with an empty body (`outer(inner())`).
     */
    @JvmOverloads
    fun toDiagnosticString(includeEncodingIndicators: Boolean = true): String =
        formatCborTagDiagnostic(this, includeEncodingIndicators = includeEncodingIndicators)

    override fun toString(): String = toDiagnosticString(includeEncodingIndicators = true)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CborTag) return false
        if (ulongValue != other.ulongValue) return false
        var left = tag
        var right = other.tag
        while (left != null && right != null) {
            if (left.ulongValue != right.ulongValue) return false
            left = left.tag
            right = right.tag
        }
        return left == null && right == null
    }

    override fun hashCode(): Int {
        var headerHash = CborMajorType.TAG.value
        var current = tag
        while (current != null) {
            headerHash = 31 * headerHash + current.ulongValue.hashCode()
            current = current.tag
        }
        return 31 * headerHash + ulongValue.hashCode()
    }

    companion object {
        operator fun invoke(
            value: ULong,
            tag: CborTag? = null,
        ): CborTag = CborTag(value.toLong(), tag)

        operator fun invoke(
            value: UInt,
            tag: CborTag? = null,
        ): CborTag = CborTag(value.toULong().toLong(), tag)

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
