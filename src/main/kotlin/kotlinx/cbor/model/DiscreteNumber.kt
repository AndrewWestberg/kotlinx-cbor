package kotlinx.cbor.model

import kotlinx.cbor.CborException
import kotlinx.cbor.ktx.readByte
import kotlinx.cbor.ktx.readInt
import kotlinx.cbor.ktx.readLong
import kotlinx.cbor.ktx.readShort
import java.lang.foreign.MemorySegment

/**
 * Represents an integer value either positive or negative. It mostsly exists as a holder for value so math can be done..
 */
abstract class DiscreteNumber(
    value: ULong? = null,
    majorType: CborMajorType,
    tag: CborTag? = null,
    cbor: MemorySegment? = null,
) : CborDataItem(majorType, tag, cbor) {
    val value: ULong by lazy { value ?: getValueFromCbor() }

    private fun getValueFromCbor(): ULong {
        cbor?.let { buffer ->
            val initialByte = buffer.readByte(0L)
            val additionalInfo = AdditionalInfo.ofByte(initialByte)
            return when (additionalInfo) {
                AdditionalInfo.DIRECT -> (initialByte.toULong() and 0x1fuL)
                AdditionalInfo.ONE_BYTE -> buffer.readByte(1L).toULong()
                AdditionalInfo.TWO_BYTES -> buffer.readShort(1L).toUShort().toULong()
                AdditionalInfo.FOUR_BYTES -> buffer.readInt(1L).toUInt().toULong()
                AdditionalInfo.EIGHT_BYTES -> buffer.readLong(1L).toULong()
                AdditionalInfo.INDEFINITE -> throw CborException("Indefinite length not supported for positive integers")
                AdditionalInfo.RESERVED -> throw CborException("Reserved additional information")
            }
        } ?: throw CborException("No cbor buffer to read from")
    }
}
