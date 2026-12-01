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
public class CborTag private constructor(
    explicitBits: Long,
    hasExplicitValue: Boolean,
    public val tag: CborTag?,
    rawSlice: Any?,
    wireLen: Int,
    trustedSlice: Boolean,
) {
    private val wireWidthCode: Byte =
        if (wireLen > 0) {
            wireWidthCodeFromLen(wireLen).toByte()
        } else {
            wireWidthCodeFromRawSlice(rawSlice).toByte()
        }

    @get:JvmSynthetic
    internal val hasRawWire: Boolean
        get() = wireWidthCode != 0.toByte()

    @JvmSynthetic
    internal fun isMultiSlabRawWire(): Boolean = false

    @JvmSynthetic
    internal fun wireWidthCodeInt(): Int = wireWidthCode.toInt()

    @JvmSynthetic
    internal fun rawWireOrNull(): Any? = cbor

    @JvmSynthetic
    internal fun rawByteSizeOrNull(): Long? {
        val c = wireWidthCode.toInt()
        return if (c == 0) null else wireLenFromWidthCode(c).toLong()
    }

    @JvmSynthetic
    internal fun rawFirstByteOrNull(): Byte? {
        val c = wireWidthCode.toInt()
        return if (c == 0) null else wireHeaderFirstByte(CborMajorType.TAG.value, ulongValue, c)
    }

    @get:JvmSynthetic
    internal val cbor: MemorySegment?
        get() {
            val c = wireWidthCode.toInt()
            return if (c == 0) null else synthesizeHeaderSegment(CborMajorType.TAG.value, ulongValue, c)
        }

    @JvmSynthetic
    internal fun writeRawWireToByteArray(
        dst: ByteArray,
        startPos: Int,
    ): Int = writeHeaderByWidthCodeToByteArray(CborMajorType.TAG.value, ulongValue, wireWidthCode.toInt(), dst, startPos)

    @JvmSynthetic
    internal fun writeRawWireToSegment(
        dst: MemorySegment,
        startPos: Long,
    ): Long = writeHeaderByWidthCodeToSegment(CborMajorType.TAG.value, ulongValue, wireWidthCode.toInt(), dst, startPos)

    @JvmOverloads
    public constructor(
        value: Long,
        tag: CborTag? = null,
    ) : this(value, true, tag, null, 0, trustedSlice = true)

    @JvmOverloads
    public constructor(
        value: Int,
        tag: CborTag? = null,
    ) : this(value.toLong(), true, tag, null, 0, trustedSlice = true)

    /** Unsigned 64-bit CBOR tag number (`0..2^64-1`). */
    @get:JvmName("getUlongValue")
    public val ulongValue: ULong =
        if (trustedSlice) {
            explicitBits.toULong()
        } else {
            decodeOrValidateTag(
                if (hasExplicitValue) explicitBits.toULong() else null,
                rawSlice as? MemorySegment,
            )
        }

    /** Signed 64-bit representation of [ulongValue] for Java interoperability (`Long.compareUnsigned` / `Long.toUnsignedString`). */
    public val tagNumber: Long
        get() = ulongValue.toLong()

    @get:JvmSynthetic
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
        rawByteSizeOrNull()?.toULong()
            ?: additionalInfo.headerSize(
                onIndefinite = { throw CborException("Indefinite length not supported for CborTag") },
            )

    @JvmName("encodedSize")
    @Throws(CborException::class)
    public fun encodedSize(): ULong {
        var length = 0uL
        var current: CborTag? = this
        while (current != null) {
            length += current.ownEncodedSize()
            current = current.tag
        }
        return length
    }

    @Throws(CborException::class)
    public suspend fun encodeCbor(buffer: LongByteBuffer? = null): LongByteBuffer {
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
    public fun toDiagnosticString(includeEncodingIndicators: Boolean = true): String =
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

    public companion object {
        @JvmSynthetic
        public operator fun invoke(
            value: ULong,
            tag: CborTag? = null,
        ): CborTag = CborTag(value.toLong(), tag)

        @JvmSynthetic
        public operator fun invoke(
            value: UInt,
            tag: CborTag? = null,
        ): CborTag = CborTag(value.toULong().toLong(), tag)

        @JvmSynthetic
        internal operator fun invoke(
            value: ULong? = null,
            tag: CborTag? = null,
            cbor: MemorySegment?,
        ): CborTag = CborTag(value?.toLong() ?: 0L, value != null, tag, cbor, 0, trustedSlice = false)

        @JvmSynthetic
        internal fun trusted(
            ulongValue: ULong,
            tag: CborTag?,
            cbor: Any,
        ): CborTag = CborTag(ulongValue.toLong(), true, tag, cbor, 0, trustedSlice = true)

        @JvmSynthetic
        internal fun trusted(
            ulongValue: ULong,
            tag: CborTag?,
            wireLen: Int,
        ): CborTag = CborTag(ulongValue.toLong(), true, tag, null, wireLen, trustedSlice = true)

        @JvmSynthetic
        internal fun trustedWithWidthCode(
            ulongValue: ULong,
            tag: CborTag?,
            widthCode: Int,
        ): CborTag = CborTag(ulongValue.toLong(), true, tag, null, wireLenFromWidthCode(widthCode), trustedSlice = true)

        public const val STANDARD_DATE_TIME: Long = 0L
        public const val EPOCH_DATE_TIME: Long = 1L
        public const val UNSIGNED_BIGNUM: Long = 2L
        public const val NEGATIVE_BIGNUM: Long = 3L
        public const val DECIMAL_FRACTION: Long = 4L
        public const val BIGFLOAT: Long = 5L
        public const val ENCODED_CBOR: Long = 24L
        public const val RATIONAL: Long = 30L
        public const val URI: Long = 32L
        public const val FINITE_SET: Long = 258L
        public const val EXPLICIT_MAP: Long = 259L
        public const val SELF_DESCRIBED_CBOR: Long = 55799L

        @JvmStatic
        public fun outermostTag(item: CborDataItem): Long? = CborTags.outermostTag(item)

        @JvmStatic
        public fun innermostTag(item: CborDataItem): Long? = CborTags.innermostTag(item)

        @JvmStatic
        public fun allTags(item: CborDataItem): List<Long> = CborTags.allTags(item)

        @JvmStatic
        public fun hasTag(
            item: CborDataItem,
            tagValue: Long,
        ): Boolean = CborTags.hasTag(item, tagValue)

        @JvmStatic
        public fun hasOutermostTag(
            item: CborDataItem,
            tagValue: Long,
        ): Boolean = CborTags.hasOutermostTag(item, tagValue)

        @JvmStatic
        public fun untag(item: CborDataItem): CborDataItem = CborTags.untag(item)

        @JvmStatic
        public fun untag(
            item: CborDataItem,
            tagValue: Long,
        ): CborDataItem = CborTags.untag(item, tagValue)

        @JvmStatic
        public fun untagAll(item: CborDataItem): CborDataItem = CborTags.untagAll(item)

        @JvmStatic
        public fun untagAll(
            item: CborDataItem,
            tagValue: Long,
        ): CborDataItem = CborTags.untagAll(item, tagValue)
    }
}
