package kotlinx.cbor.model

import kotlinx.cbor.CborException
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.ktx.readByte
import java.lang.foreign.MemorySegment

/**
 * Represents an integer value either positive or negative.
 */
abstract class CborDiscreteNumber private constructor(
    value: ULong?,
    majorType: CborMajorType,
    tag: CborTag?,
    cbor: MemorySegment?,
    trustedSlice: Boolean,
) : CborDataItem(majorType, tag, cbor) {
    internal constructor(
        value: ULong? = null,
        majorType: CborMajorType,
        tag: CborTag? = null,
        cbor: MemorySegment?,
    ) : this(value, majorType, tag, cbor, trustedSlice = false)

    internal constructor(
        trusted: TrustedSlice,
        ulongValue: ULong,
        majorType: CborMajorType,
        tag: CborTag?,
        cbor: MemorySegment,
    ) : this(ulongValue, majorType, tag, cbor, trustedSlice = trusted === TrustedSlice)

    protected constructor(
        value: ULong?,
        majorType: CborMajorType,
        tag: CborTag? = null,
    ) : this(requireNotNull(value) { "value must be non-null" }, majorType, tag, null, trustedSlice = true)

    @JvmOverloads
    protected constructor(
        value: Long,
        majorType: CborMajorType,
        tag: CborTag? = null,
    ) : this(value.toULong(), majorType, tag, null, trustedSlice = true)

    val ulongValue: ULong = if (trustedSlice) value!! else decodeOrValidate(value, cbor)

    override val additionalInfo: AdditionalInfo
        get() = AdditionalInfo.ofLength(ulongValue)

    override fun encodedSize(): ULong =
        encodedItemSize {
            val typeName = cborTypeName("CborDiscreteNumber")
            additionalInfo.headerSize(
                onIndefinite = { throw CborException("Indefinite length not supported for $typeName") }
            )
        }

    private fun decodeOrValidate(
        explicitValue: ULong?,
        slice: MemorySegment?,
    ): ULong {
        val typeName = cborTypeName("CborDiscreteNumber")
        if (slice != null) {
            val decoded = validateDiscreteNumberSlice(slice, majorType, typeName)
            if (explicitValue != null && explicitValue != decoded) {
                val initial = slice.readByte(0L).toInt() and 0xff
                throw CborException(
                    "$typeName value ($explicitValue) does not match CBOR slice value ($decoded)",
                    offset = 0L,
                    offendingByte = initial,
                )
            }
            return explicitValue ?: decoded
        }
        return explicitValue ?: throw CborException("No CBOR slice provided for $typeName")
    }

    override suspend fun encodeCbor(buffer: LongByteBuffer?): LongByteBuffer =
        encodeItem(buffer) { buf ->
            writeDefiniteHeader(buf, ulongValue)
        }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        if (!super.equals(other)) return false

        other as CborDiscreteNumber

        return ulongValue == other.ulongValue
    }

    override fun hashCode(): Int = 31 * super.hashCode() + ulongValue.hashCode()
}
