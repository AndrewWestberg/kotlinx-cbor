package kotlinx.cbor.model

import kotlinx.cbor.CborException
import kotlinx.cbor.buffer.LongByteBuffer

/**
 * Sealed base class for CBOR major-type-7 data items ([CborSimpleValue] and [CborFloat]).
 */
public sealed class CborOther protected constructor(
    public val type: CborOtherType,
    tag: CborTag?,
    rawSlice: Any?,
    trustedSlice: Boolean,
) : CborDataItem(CborMajorType.OTHER, tag, rawSlice) {
    init {
        if (!trustedSlice) {
            val slice = cbor
            if (slice != null) {
                validateOtherSlice(slice, type, cborTypeName("CborOther"))
            }
        }
    }

    override val additionalInfo: AdditionalInfo
        get() =
            when (type) {
                CborOtherType.SIMPLE_VALUE -> AdditionalInfo.DIRECT
                CborOtherType.SIMPLE_VALUE_NEXT_BYTE -> AdditionalInfo.ONE_BYTE
                CborOtherType.IEEE_754_HALF_PRECISION_FLOAT -> AdditionalInfo.TWO_BYTES
                CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT -> AdditionalInfo.FOUR_BYTES
                CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT -> AdditionalInfo.EIGHT_BYTES
                CborOtherType.BREAK -> AdditionalInfo.DIRECT
            }

    @JvmSynthetic
    override fun encodedSize(): ULong =
        encodedItemSize {
            additionalInfo.headerSize(onIndefinite = { 1uL })
        }

    @Throws(CborException::class)
    override suspend fun encodeCbor(buffer: LongByteBuffer?): LongByteBuffer =
        CborModelBufferEncoder.encodeOther(this, buffer)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        return super.equals(other)
    }

    override fun hashCode(): Int = super.hashCode()
}
