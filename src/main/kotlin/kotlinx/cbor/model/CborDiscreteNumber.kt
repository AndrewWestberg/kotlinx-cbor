package kotlinx.cbor.model

import kotlinx.cbor.CborException
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.ktx.readByte
import kotlinx.cbor.ktx.readInt
import kotlinx.cbor.ktx.readLong
import kotlinx.cbor.ktx.readShort
import java.lang.foreign.MemorySegment

/**
 * Represents an integer value either positive or negative.
 */
abstract class CborDiscreteNumber(
    private val value: ULong? = null,
    majorType: CborMajorType,
    tag: CborTag? = null,
    cbor: MemorySegment? = null,
) : CborDataItem(majorType, tag, cbor) {
    val ulongValue: ULong = value ?: decodeCbor()

    override val additionalInfo: AdditionalInfo
        get() = AdditionalInfo.ofLength(ulongValue)

    override fun encodedSize(): ULong =
        encodedItemSize {
            additionalInfo.headerSize(
                onIndefinite = { throw CborException("Indefinite length not supported for positive integers") }
            )
        }

    private fun decodeCbor(): ULong {
        cbor?.let { buffer ->
            val initialByte = buffer.readByte(0L)
            val additionalInfo = AdditionalInfo.ofByte(initialByte)
            return when (additionalInfo) {
                AdditionalInfo.DIRECT -> (initialByte.toUByte().toULong() and 0x1fuL)
                AdditionalInfo.ONE_BYTE -> buffer.readByte(1L).toUByte().toULong()
                AdditionalInfo.TWO_BYTES -> buffer.readShort(1L)
                AdditionalInfo.FOUR_BYTES -> buffer.readInt(1L)
                AdditionalInfo.EIGHT_BYTES -> buffer.readLong(1L)
                AdditionalInfo.INDEFINITE -> throw CborException("Indefinite length not supported for positive integers")
                AdditionalInfo.RESERVED -> throw CborException("Reserved additional information")
            }
        } ?: throw CborException("No cbor buffer to read from")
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
